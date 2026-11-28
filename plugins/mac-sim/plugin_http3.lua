-------------------------------------------------------------------------------
-- plugin_http3.lua
-- Универсальный канонический Lua-модуль плагина plugin.http3 для Solar2D.
--
-- АРХИТЕКТУРА И ВОЗМОЖНОСТИ:
--   1. Полная совместимость с API network.request() Solar2D:
--      http3.request(url, method, listener [, params])
--      Поддерживает различные формы вызова аргументов и табличные слушатели (:http3Response).
--   2. Поддержка всех платформ (iOS, macOS, Android, Windows, CLI/Standalone):
--      - Push-режим (iOS/macOS/Android): нативное асинхронное событие ("http3").
--      - Polling-режим (Windows): опрос результатов через enterFrame и checkRequest(id).
--   3. Прозрачный фоллбэк на встроенный стек network.request:
--      Срабатывает при отсутствии нативной библиотеки или сигнале NATIVE_TRANSPORT_FAILED.
--   4. Расширенные функции управления и диагностики:
--      - http3.cancel(requestId)
--      - http3.getMemoryStats()
--      - http3.collectGarbage()
--      - http3.pumpEvents(seconds)
--      - http3.setPins{ hosts, pins, expires } — привязка ключей (по желанию)
--      - http3.setLogLevel("off" | "info" | "debug") — журнал (по желанию)
-------------------------------------------------------------------------------

local M = {}

-- Таблица для хранения активных слушателей в режиме опроса (polling), защищает их от GC
local activeListeners = {}

-- Кэшированная ссылка на нативную C-библиотеку
local nativeLib = nil

-- ЖУРНАЛ — ТОЛЬКО ПО ПРОСЬБЕ ПРИЛОЖЕНИЯ (http3.setLogLevel). Без вызова
-- плагин молчит на всех платформах: и эта обёртка, и нативный слой.
--   "off"   — 0, молчит (так и по умолчанию);
--   "info"  — 1, строка итога на каждый запрос: путь, ответ, время, протокол,
--             новое или повторное соединение и сколько ушло на DNS, соединение
--             и TLS (где платформа это сообщает), а также отказы и откаты;
--   "debug" — 2, всё, что плагин умеет рассказать: ход гонки, пул
--             соединений, события транспорта.
-- Уровень меняется на ходу, без пересборки. Куда пишет: обёртка — print
-- (консоль Solar2D, logcat «Corona», журнал устройства Apple); нативный слой
-- — logcat с меткой HTTP3_Cronet (Android), журнал устройства «[HTTP3]»
-- (iOS, macOS), %TEMP%\plugin_http3.log и отладочный вывод (Windows).
local UROVNI = { off = 0, info = 1, debug = 2 }
local IMENA_UROVNEY = { [0] = "off", [1] = "info", [2] = "debug" }
local urovenZhurnala = 0

local function zhurnal(uroven, ...)
    if urovenZhurnala >= uroven then
        print("[plugin.http3]", ...)
    end
end

-- Адрес для журнала — без строки запроса: в ней бывают ключи и токены.
local function bezZaprosa(url)
    return (tostring(url):gsub("[?#].*$", ""))
end

--- Динамический поиск и загрузка нативного модуля C/C++
-- @return table|nil Экземпляр нативной библиотеки или nil
local function loadNativeLibrary()
    if nativeLib then
        return nativeLib
    end

    -- ИМЕНА НАТИВНОГО МОДУЛЯ, по порядку предпочтения.
    --   plugin.http3.ntv    — новое имя. Solar2D ищет загрузчик по имени
    --     модуля (require("a.b.c") -> класс a.b.c.LuaLoader), а пакет с
    --     сегментом native javac собрать не может: это ключевое слово Java.
    --     Из-за него загрузчик держали на Kotlin и тащили в AAR весь
    --     kotlin-stdlib. Пакет переименован, Kotlin убран.
    --   plugin.http3.native — прежнее имя. ОСТАВЛЕНО НАМЕРЕННО: готовые
    --     бинарники Apple и Windows экспортируют luaopen_plugin_http3_native,
    --     и до их пересборки модуль доступен только под этим именем. Когда
    --     они будут пересобраны с alias luaopen_plugin_http3_ntv (он уже
    --     добавлен в shared/SimulatorPluginLibrary.cpp и .mm), эту строку
    --     можно убрать.
    --
    -- САМОГО «plugin.http3» в списке НЕТ. Под этим именем живёт ЭТА обёртка:
    -- на Android она обязана лежать файлом приложения (lua/plugin/http3.lua),
    -- потому что Lua-часть плагина из data.tgz в APK не попадает вовсе — так
    -- устроена сборка Solar2D, и официальные Android-плагины Lua-файлов в
    -- архивах не держат. А раз имя занято обёрткой, require по нему из этой же
    -- функции загружал бы файл повторно: loadNativeLibrary зовётся ещё на
    -- этапе загрузки модуля, когда package.loaded['plugin.http3'] пуст, и
    -- рекурсия упиралась бы в переполнение стека (её гасил pcall, но ценой
    -- многократного выполнения файла).
    local imena = { "plugin.http3.ntv", "plugin.http3.native" }

    -- Вариант 1: Зарегистрированный предзагрузчик в package.preload
    if package and package.preload then
        for i = 1, #imena do
            local preload = package.preload[imena[i]]
            if preload then
                local status, lib = pcall(preload)
                if status and type(lib) == "table" and (lib.request or lib.initiateRequest) then
                    nativeLib = lib
                    return nativeLib
                end
            end
        end
    end

    -- Вариант 2: Прямой require нативного модуля
    for i = 1, #imena do
        local status, lib = pcall(require, imena[i])
        if status and type(lib) == "table" and (lib.request or lib.initiateRequest) and lib ~= M then
            nativeLib = lib
            return nativeLib
        end
    end

    -- Вариант 4: Динамическая подгрузка бинарных библиотек (.dylib / .so / .dll)
    if package and package.loadlib then
        local libPath = (system and system.pathForFile) and system.pathForFile("plugin/http3.dylib", system.ResourceDirectory) or "./plugin/http3.dylib"
        local appData = (os.getenv and os.getenv("APPDATA")) or ""
        local coronaPluginsDir = (appData ~= "") and (appData .. "\\Corona Labs\\Corona Simulator\\Plugins\\plugin_http3_native.dll") or ""
        local solar2dSimDir = (appData ~= "") and (appData .. "\\Solar2DPlugins\\ovh.azi\\plugin.http3\\win32-sim\\plugin_http3_native.dll") or ""
        local solar2dWinDir = (appData ~= "") and (appData .. "\\Solar2DPlugins\\ovh.azi\\plugin.http3\\win32\\plugin_http3_native.dll") or ""

        local dllPaths = {
            libPath,
            "./plugin_http3_native.dll",
            "../win32/Release/plugin_http3_native.dll",
            "../plugins/win32-sim/plugin_http3_native.dll",
            "../plugins/win32/plugin_http3_native.dll",
            "./plugins/win32-sim/plugin_http3_native.dll",
            "./Release/plugin_http3_native.dll",
            coronaPluginsDir,
            solar2dSimDir,
            solar2dWinDir,
            "./plugin/http3.dylib",
            "./plugin_http3.dylib",
            "./plugin/http3.so",
        }

        for _, path in ipairs(dllPaths) do
            if path and path ~= "" then
                local loader = package.loadlib(path, "luaopen_plugin_http3_native")
                if not loader then
                    loader = package.loadlib(path, "luaopen_plugin_http3")
                end
                if loader then
                    local loadStatus, loadedLib = pcall(loader)
                    if loadStatus and type(loadedLib) == "table" and (loadedLib.request or loadedLib.initiateRequest) then
                        zhurnal(2, "нативный модуль загружен:", path)
                        nativeLib = loadedLib
                        return nativeLib
                    end
                end
            end
        end
    end

    zhurnal(1, "нативный модуль не найден — запросы идут через network.request")
    return nil
end

-- Инициализируем при загрузке модуля
nativeLib = loadNativeLibrary()

-------------------------------------------------------------------------------
-- Основная функция запроса: http3.request( url, method, listener [, params] )
-------------------------------------------------------------------------------
--- Вызов слушателя в обеих формах, которые допускает Solar2D: функция и
-- таблица с методом. Вынесено, чтобы download/upload не повторяли разбор.
local function vyzvat_slushatelya(listener, event)
    if type(listener) == "function" then
        return listener(event)
    elseif type(listener) == "table" and type(listener.http3Response) == "function" then
        return listener:http3Response(event)
    end
end

function M.request(url, method, listener, params)
    if not url then
        error("HTTP3 Error: url является обязательным параметром", 2)
    end

    -- Нормализация аргументов при различных вариантах вызова API
    local httpMethod = "GET"
    local callbackListener = nil
    local requestParams = {}

    if type(method) == "string" then
        -- Стандартная сигнатура Solar2D: (url, method, listener [, params])
        httpMethod = string.upper(method)
        callbackListener = listener
        requestParams = params or {}
    elseif type(method) == "function" or (type(method) == "table" and method.http3Response) then
        -- Сигнатура с пропущенным методом: (url, listener [, params])
        callbackListener = method
        if type(listener) == "table" then
            requestParams = listener
            httpMethod = string.upper(requestParams.method or "GET")
        end
    elseif type(method) == "table" then
        -- Сигнатура с передачей таблицы параметров 2-м аргументом: (url, params, listener)
        requestParams = method
        httpMethod = string.upper(requestParams.method or "GET")
        callbackListener = listener
    end

    local headers = requestParams.headers
    local body = requestParams.body
    -- Умолчание таймаута — 3 секунды, и это НЕ описка и не наследие: у
    -- network.request в Solar2D стоит 30с, но сценария, где такое ожидание
    -- осмысленно, попросту нет — даже спутниковый канал отвечает много раньше.
    -- В iOS/macOS 3 секунды приняты стандартом для HTTP/3. Не возвращать к 30с.
    local timeout = requestParams.timeout or 3.0

    -- ПАРАМЕТРЫ ОТКАТА собираем ПОЛНОСТЬЮ, копией исходной таблицы, а не из
    -- трёх избранных полей. У network.request их больше: bodyType, progress,
    -- response, handleRedirects. Пересборка из headers/body/timeout молча
    -- теряла остальные, и опаснее всего терялся bodyType="binary" — без него
    -- Solar2D отправляет тело как текст UTF-8 и портит любые двоичные данные
    -- (MessagePack, Protobuf, сырые файлы).
    local function params_dlya_otkata()
        local p = {}
        for k, v in pairs(requestParams) do p[k] = v end
        p.headers = headers
        p.body = body
        p.timeout = timeout
        return p
    end

    -- Обёртка над слушателем для перехвата ошибок транспорта и аннотации события.
    -- Повтор через network.request — ТОЛЬКО при NATIVE_TRANSPORT_FAILED. Отказ
    -- привязки ключей (reason = "PIN_FAILED", http3.setPins) доходит до
    -- вызывающего как есть: повтор мимо привязки её бы обошёл.
    local function wrapperListener(event)
        if event and event.isError and event.reason == "NATIVE_TRANSPORT_FAILED" then
            -- Адрес и настоящая причина: нативный слой кладёт текст ошибки в
            -- response (см. RaceFinish/AddResult), а reason всегда одна и та же
            -- константа. Без адреса сообщение не говорит даже того, какой запрос
            -- сорвался, и по журналу игры разобрать нечего.
            local prichina = event.response
            if prichina == nil or prichina == "" then prichina = "причина не передана" end
            zhurnal(1, "нативный транспорт недоступен (" .. bezZaprosa(url) .. "): "
                  .. tostring(prichina) .. " — повтор через network.request")
            if network and network.request then
                network.request(url, httpMethod, callbackListener, params_dlya_otkata())
            end
        else
            if event then
                event.name = event.name or "http3"
                -- ФАЗА ЕСТЬ ВСЕГДА. Промежуточные события её несут (began /
                -- progress), а завершение приходит без неё от слоёв, которые
                -- шлют только готовый результат (опрос в Windows). Вызывающий
                -- же разбирает ответ по phase == "ended" — ровно так написан
                -- код в играх на network.request, — и без этой строки
                -- завершение у него просто не наступало бы.
                if event.phase == nil then event.phase = "ended" end
                event.transport = event.transport or (nativeLib and "Native HTTP/3" or "Solar2D network.request (Fallback)")
                event.protocol = event.protocol or (nativeLib and "HTTP/3 (QUIC / h3)" or "HTTP/2.0 (Fallback)")
                event.isNative = (nativeLib ~= nil)
                if event.phase == "ended" then
                    zhurnal(2, "ответ " .. httpMethod .. " " .. bezZaprosa(url) .. ": status " .. tostring(event.status)
                        .. (event.isError and (", ошибка " .. tostring(event.reason or event.error)) or ""))
                end
            end
            if callbackListener then
                if type(callbackListener) == "function" then
                    callbackListener(event)
                elseif type(callbackListener) == "table" and type(callbackListener.http3Response) == "function" then
                    callbackListener:http3Response(event)
                end
            end
        end
    end

    zhurnal(2, "запрос " .. httpMethod .. " " .. bezZaprosa(url) .. ", таймаут " .. tostring(timeout) .. " с")

    -- 1. Вызов нативного C/C++/Java модуля
    local cLib = loadNativeLibrary()
    if cLib then
        local nativeParams = {
            method = httpMethod,
            headers = headers,
            body = body,
            bodyType = requestParams.bodyType, -- см. params_dlya_otkata выше
            timeout = timeout,
            listener = wrapperListener
        }
        requestParams.timeout = timeout

        local result = nil
        if cLib.request then
            result = cLib.request(url, httpMethod, wrapperListener, requestParams)
        elseif cLib.initiateRequest then
            result = cLib.initiateRequest(url, nativeParams)
        end

        -- Возвращаемое значение плагина: всегда числовой requestId
        if type(result) == "number" and result > 0 then
            local reqId = result

            -- Обратная совместимость с legacу-модулями, использующими checkRequest (polling)
            if cLib.checkRequest then
                local startTime = (system and system.getTimer) and system.getTimer() or (os.time() * 1000)
                local maxWaitMs = (timeout + 2.0) * 1000

                -- ПРОГРЕСС В ОПРОСНОМ СЛОЕ. Событий там нет по устройству, есть
                -- состояние: нативная часть ведёт счётчики, а фазы
                -- began/progress/ended делаются здесь. Для вызывающего это тот
                -- же контракт, что на Android и Apple, где события приходят
                -- сами, — разница остаётся только внутри плагина.
                local napravlenie = params and params.progress
                local nuzhen_priyom, nuzhna_otpravka = false, false
                if napravlenie == true then
                    nuzhen_priyom, nuzhna_otpravka = true, true
                elseif type(napravlenie) == "string" then
                    local n = napravlenie:lower()
                    nuzhen_priyom = (n == "download")
                    nuzhna_otpravka = (n == "upload")
                end
                local sledim = (nuzhen_priyom or nuzhna_otpravka) and cLib.checkProgress ~= nil
                local nachalo_poslano, poslednee_sobytie = false, 0
                -- Сколько было передано на ПРОШЛОМ отданном событии. Нужно,
                -- чтобы не отдавать progress, когда ничего не сдвинулось.
                local peredano_na_proshlom = -1
                -- Итог выгрузки запоминаем, ПОКА СЛОТ ЖИВ: нативный слой
                -- освобождает его в момент публикации результата, и к
                -- завершению checkProgress уже отдаёт nil.
                local vsego_otpravki = nil
                -- Порог тот же, что на Android и Apple: не чаще раза в
                -- полсекунды. Опрос идёт на КАЖДОМ кадре, то есть до
                -- шестидесяти раз в секунду, и без порога слушатель получал бы
                -- событие на каждый кадр.
                local PAUZA_MS = 500

                local function otdat_progress(faza, peredano, vsego)
                    vyzvat_slushatelya(listener, {
                        name = "http3", requestId = reqId, phase = faza,
                        isError = false, isNative = true,
                        bytesTransferred = peredano, bytesEstimated = vsego,
                    })
                end

                local function proverit_progress(now)
                    if not sledim then return end
                    local pr = cLib.checkProgress(reqId)
                    if not pr then return end
                    -- Отправку показываем, пока она не закончилась, дальше —
                    -- приём. Так вызывающий видит одну непрерывную полосу, а не
                    -- две наперегонки.
                    local peredano, vsego
                    if nuzhna_otpravka and pr.bytesTotalSend and pr.bytesTotalSend > 0
                            and pr.bytesSent < pr.bytesTotalSend then
                        peredano, vsego = pr.bytesSent, pr.bytesTotalSend
                    elseif nuzhen_priyom then
                        peredano, vsego = pr.bytesReceived, pr.bytesTotalReceive
                    elseif nuzhna_otpravka then
                        peredano, vsego = pr.bytesSent, pr.bytesTotalSend
                    else
                        return
                    end
                    -- ФАЗЫ НАЧИНАЮТСЯ ТОЛЬКО С САМОЙ ПЕРЕДАЧЕЙ. Слот прогресса
                    -- появляется сразу при создании запроса, и по одному его
                    -- наличию began уходил немедленно, а дальше progress шёл по
                    -- таймеру с нулями. На Windows перед передачей стоит гонка
                    -- Happy Eyeballs: пока QUIC не сдался, не передаётся ВООБЩЕ
                    -- ничего, и вызывающий две с лишним секунды видел замерший
                    -- на нуле индикатор с неизвестным итогом — хуже, чем
                    -- никаких событий. Замерено: began на 0 мс, четыре progress
                    -- с 0/-1 до 2000 мс, и только на 2500 мс честное
                    -- 86016/102400.
                    --
                    -- Признак начала — любой из двух: байты пошли либо стал
                    -- известен итог. Оба приходят от нативного слоя и означают,
                    -- что передача уже идёт. У выгрузки итог известен сразу
                    -- (длина тела), поэтому began уходит немедленно — так и
                    -- надо: отправка начинается тут же.
                    if nuzhna_otpravka and pr.bytesTotalSend and pr.bytesTotalSend > 0 then
                        vsego_otpravki = pr.bytesTotalSend
                    end
                    local peredacha_poshla = (peredano or 0) > 0 or (vsego or -1) >= 0
                    if not nachalo_poslano then
                        if not peredacha_poshla then return end
                        nachalo_poslano = true
                        poslednee_sobytie = now
                        peredano_na_proshlom = peredano or 0
                        otdat_progress("began", 0, vsego or -1)
                        return
                    end
                    -- Порог по времени — НЕОБХОДИМОЕ условие, но не достаточное:
                    -- событие отдаётся только если с прошлого раза действительно
                    -- прибавилось. Иначе полоса «дышит» на месте.
                    if now - poslednee_sobytie >= PAUZA_MS
                            and (peredano or 0) > peredano_na_proshlom then
                        poslednee_sobytie = now
                        peredano_na_proshlom = peredano or 0
                        otdat_progress("progress", peredano or 0, vsego or -1)
                    end
                end

                local function check(evt)
                    local pollResult = cLib.checkRequest(reqId)
                    if pollResult then
                        -- У ВЫГРУЗКИ завершение должно мерить выгруженное, а не
                        -- ответ. Нативный слой кладёт в bytesTransferred длину
                        -- ТЕЛА ОТВЕТА — для скачивания это верно, а для выгрузки
                        -- полоса прыгала с масштаба тела запроса на масштаб
                        -- ответа: began говорил 0/262144, а ended — 125959/125959.
                        -- Подменяем только когда запрос выгрузочный И не просил
                        -- приём: при progress = true вызывающему нужны оба, и
                        -- там счёт по ответу остаётся прежним.
                        if nuzhna_otpravka and not nuzhen_priyom and vsego_otpravki then
                            pollResult.bytesTransferred = vsego_otpravki
                            pollResult.bytesEstimated = vsego_otpravki
                        end
                        if Runtime and Runtime.removeEventListener and activeListeners[reqId] then
                            Runtime:removeEventListener("enterFrame", activeListeners[reqId])
                        end
                        activeListeners[reqId] = nil
                        wrapperListener(pollResult)
                    else
                        -- Предохранитель от утечки памяти: если нативный модуль завис или не вернул статус
                        local now = (system and system.getTimer) and system.getTimer() or (os.time() * 1000)
                        proverit_progress(now)
                        if (now - startTime) > maxWaitMs then
                            if Runtime and Runtime.removeEventListener and activeListeners[reqId] then
                                Runtime:removeEventListener("enterFrame", activeListeners[reqId])
                            end
                            activeListeners[reqId] = nil
                            if cLib and cLib.cancel then
                                cLib.cancel(reqId)
                            end
                            wrapperListener({ isError = true, error = "Request Timeout", reason = "Timeout" })
                        end
                    end
                end

                activeListeners[reqId] = check
                if Runtime and Runtime.addEventListener then
                    Runtime:addEventListener("enterFrame", check)
                end
            end

            return reqId
        elseif result then
            -- Если нативный слой вернул boolean/другое истинное значение, логируем и возвращаем результат
            return result
        end
    end

    -- 2. Резервный вызов стандартного сетевого стека Solar2D network.request
    if network and network.request then
        return network.request(url, httpMethod, function(evt)
            evt.name = "http3"
            evt.transport = "Solar2D network.request (Fallback)"
            evt.protocol = "HTTP/2.0 (Fallback)"
            evt.isNative = false
            if callbackListener then
                if type(callbackListener) == "function" then
                    callbackListener(evt)
                elseif type(callbackListener) == "table" and type(callbackListener.http3Response) == "function" then
                    callbackListener:http3Response(evt)
                end
            end
        end, params_dlya_otkata())
    end

    zhurnal(1, "ни нативного слоя, ни network.request — запрос не отправлен: " .. bezZaprosa(url))
    return nil
end

-------------------------------------------------------------------------------
-- Вспомогательные функции управления задачами и диагностикой
-------------------------------------------------------------------------------

--- Отмена выполняющегося запроса по ID
-- @param requestId ID запроса
-- @return boolean Успешность отмены
function M.cancel(requestId)
    if not requestId then return false end
    if activeListeners[requestId] and Runtime then
        Runtime:removeEventListener("enterFrame", activeListeners[requestId])
        activeListeners[requestId] = nil
    end

    local cLib = loadNativeLibrary()
    if cLib and cLib.cancel then
        return cLib.cancel(requestId)
    elseif network and network.cancel then
        return network.cancel(requestId)
    end
    return false
end

--- Получение системных метрик использования памяти
-- @return table Таблица со статистикой памяти и активности
function M.getMemoryStats()
    local cLib = loadNativeLibrary()
    if cLib and cLib.getMemoryStats then
        return cLib.getMemoryStats()
    end
    return {
        nativeRSSMB = collectgarbage("count") / 1024.0,
        nativeRSSBytes = collectgarbage("count") * 1024,
        activeTasks = 0,
        totalCompleted = 0,
        totalFailed = 0,
        isHTTP3Configured = false,
        stackName = "Solar2D network.request (Fallback)",
        buildTimestamp = "Fallback (Pure Lua)"
    }
end

--- Запуск очистки мусора Lua и нативной памяти
-- @return boolean Успешность операции
function M.collectGarbage()
    if activeListeners then
        for reqId, listenerFunc in pairs(activeListeners) do
            if Runtime and Runtime.removeEventListener then
                Runtime:removeEventListener("enterFrame", listenerFunc)
            end
            activeListeners[reqId] = nil
        end
    end

    local cLib = loadNativeLibrary()
    if cLib and cLib.collectGarbage then
        cLib.collectGarbage()
    end

    collectgarbage("collect")
    collectgarbage("collect")
    return true
end

--- Вызов цикла обработки событий для изолированного CLI-тестирования
-- @param seconds Время прокачки событий в секундах
function M.pumpEvents(seconds)
    local cLib = loadNativeLibrary()
    if cLib and cLib.pumpEvents then
        cLib.pumpEvents(seconds)
    end
    -- В CLI-режиме без Solar2D Runtime опрашиваем активные polling-слушатели вручную.
    -- Создаём копию списка функций слушателей перед вызовом, чтобы удаление элементов
    -- внутри колбэков не сбивало итератор pairs в Lua.
    if activeListeners then
        local listenersToCall = {}
        for reqId, listenerFunc in pairs(activeListeners) do
            table.insert(listenersToCall, listenerFunc)
        end
        for i = 1, #listenersToCall do
            listenersToCall[i]()
        end
    end
end

--- Умеет ли нативный слой события хода передачи (began / progress).
--
-- Отвечает по РЕЖИМУ ДОСТАВКИ, а не по платформе. Слои с push-коллбэком
-- (Android/Cronet, Apple/NSURLSession) сообщают о ходе передачи по мере
-- приёма и отправки. Слой с опросом (Windows: cLib.checkRequest) отдаёт
-- только готовый результат — промежуточных значений у него нет вовсе, и
-- честнее сказать об этом вызывающему, чем молчать и не слать событий.
--
-- Вызывающему это нужно, чтобы решить, куда вести запрос с params.progress:
-- туда, где прогресс будет, или на network.request Solar2D.
function M.progress_podderzhivaetsya()
    local cLib = loadNativeLibrary()
    if not cLib then return false end
    -- Push-слои (Android, Apple) шлют события сами — у них нет checkRequest.
    -- Опросный слой Windows событий не шлёт, но с некоторых пор ведёт счётчики
    -- и отдаёт их через checkProgress, а фазы из них делает обёртка. Поэтому
    -- ответ теперь не «есть ли опрос», а «есть ли чем показать ход передачи».
    -- Старые сборки Windows без checkProgress по-прежнему отвечают false.
    return cLib.checkRequest == nil or cLib.checkProgress ~= nil
end

--- Привязка открытых ключей сервера (SPKI pinning). ПО ЖЕЛАНИЮ: без вызова
-- проверка сертификата только системная — ровно как у network.request и как
-- было до появления этой функции.
--
--   local ok, prichina = http3.setPins({
--       hosts   = { "api.example.com" },                 -- поимённо, без поддоменов
--       pins    = { "sha256/<base64>", ... },            -- SHA-256 от SubjectPublicKeyInfo
--       expires = os.time{ year = 2028, month = 1, day = 1 }, -- конец срока набора
--   })
--
-- Для хоста из списка ответ принимается, только если в проверенной системой
-- цепочке (лист, промежуточные, корень) есть ключ из набора; иначе запрос
-- завершается событием isError = true, reason = "PIN_FAILED" — до отправки
-- запроса и БЕЗ повтора через network.request (повтор мимо привязки сделал
-- бы её бессмысленной). Срок нужен, чтобы приложение, которое давно не
-- обновляли, не осталось без связи, когда удостоверяющий центр сменит ключи:
-- после срока — снова только системная проверка. Закрепляйте ключи корней и
-- запасные, а не ключ сервера — он меняется при каждом продлении.
--
-- Звать ДО первого запроса: на Android движок Cronet собирается один раз, и
-- набор, заданный позже, отвергается (false). Пустой hosts — привязка снята
-- (кроме Android после первого запроса).
--
-- Ответ: true — нативный слой принял набор; false и причина — не принял
-- (нативного слоя нет, его сборка без привязки, неверные данные). Без
-- нативного слоя запросы идут через network.request без привязки — так что
-- false стоит хотя бы записать в журнал.
function M.setPins(nabor)
    if type(nabor) ~= "table" or type(nabor.hosts) ~= "table" or type(nabor.pins) ~= "table"
            or type(nabor.expires) ~= "number" then
        return false, "нужна таблица { hosts = {...}, pins = {...}, expires = число }"
    end
    local cLib = loadNativeLibrary()
    if not cLib then
        return false, "нативного слоя нет — запросы идут через network.request без привязки"
    end
    if type(cLib.setPins) ~= "function" then
        return false, "нативный слой этой платформы собран без привязки"
    end
    local ok, prinyat, prichina = pcall(cLib.setPins, nabor.hosts, nabor.pins, nabor.expires)
    if not ok then return false, tostring(prinyat) end
    return prinyat == true, prichina
end

--- Уровень журнала плагина. ПО ЖЕЛАНИЮ: без вызова плагин не пишет ничего.
--
--   local ok, nativnyy = http3.setLogLevel("info")   -- "off" | "info" | "debug"
--
-- Принимается и число 0, 1, 2; nil — "off". Звать можно когда угодно, уровень
-- действует со следующей записи. Строки движка Android, которые пишутся при
-- его сборке (первый запрос), увидит только уровень, заданный ДО первого
-- запроса.
--
-- Ответ: true и признак, что нативный слой уровень принял (false — нативного
-- слоя нет или его сборка старше уровней журнала: тогда пишет только эта
-- обёртка); false и причина — неверный уровень.
function M.setLogLevel(uroven)
    local n
    if uroven == nil then
        n = 0
    elseif type(uroven) == "string" then
        n = UROVNI[uroven:lower()]
    elseif type(uroven) == "number" and IMENA_UROVNEY[uroven] then
        n = uroven
    end
    if not n then
        return false, "уровень журнала — \"off\", \"info\" или \"debug\""
    end
    urovenZhurnala = n
    local cLib = loadNativeLibrary()
    local nativnyy = false
    if cLib and type(cLib.setLogLevel) == "function" then
        local ok, prinyat = pcall(cLib.setLogLevel, n)
        nativnyy = ok and prinyat ~= false
    end
    zhurnal(1, "журнал: " .. IMENA_UROVNEY[n] .. "; нативный слой: "
        .. (not cLib and "нет — запросы идут через network.request"
            or (nativnyy and "пишет" or "собран без уровней журнала")))
    return true, nativnyy
end

--- Скачивание файла: те же аргументы, что у network.download в Solar2D.
-- @param url строка
-- @param method строка ("GET")
-- @param listener функция или таблица со слушателем
-- @param params таблица параметров (headers, timeout, progress...)
-- @param filename имя файла назначения
-- @param baseDirectory каталог Solar2D (по умолчанию DocumentsDirectory)
--
-- ПОЧЕМУ ПОВЕРХ request. Нативные слои отдают тело ответа целиком, одним
-- куском — потоковой записи на диск в них нет. Держать тело в памяти для
-- файлов такого размера (сотни килобайт), безопасно, а код
-- получается один на все платформы. Прогресс при этом НЕ теряется: события
-- began/progress приходят из нативного слоя по мере приёма, и вызывающий
-- получает их как обычно.
function M.download(url, method, listener, params, filename, baseDirectory)
    local p = {}
    for k, v in pairs(params or {}) do p[k] = v end
    local katalog = baseDirectory
    if katalog == nil and system and system.DocumentsDirectory then
        katalog = system.DocumentsDirectory
    end

    local function slushatel_zapisi(event)
        -- Промежуточные события отдаём как есть: файла ещё нет, писать нечего.
        if event and event.phase ~= nil and event.phase ~= "ended" then
            return vyzvat_slushatelya(listener, event)
        end
        if event and not event.isError and type(event.response) == "string"
                and filename and system and system.pathForFile then
            local put = system.pathForFile(filename, katalog)
            local fh = put and io.open(put, "wb")
            if fh then
                fh:write(event.response)
                fh:close()
                event.filename = filename
                event.baseDirectory = katalog
                -- bytesTransferred у завершения ставит нативный слой; если его
                -- нет (откат на network.request), считаем по длине тела.
                if event.bytesTransferred == nil then
                    event.bytesTransferred = #event.response
                end
            else
                event.isError = true
                event.response = "не удалось открыть для записи: " .. tostring(put)
            end
        end
        return vyzvat_slushatelya(listener, event)
    end

    return M.request(url, method or "GET", slushatel_zapisi, p)
end

--- Выгрузка файла: те же аргументы, что у network.upload в Solar2D.
-- Файл читается целиком и уходит телом запроса; bodyType выставляется
-- двоичным, иначе откат на network.request перекодирует байты в UTF-8 и
-- испортит их.
function M.upload(url, method, listener, params, filename, baseDirectory, contentType)
    local p = {}
    for k, v in pairs(params or {}) do p[k] = v end
    local katalog = baseDirectory
    if katalog == nil and system and system.DocumentsDirectory then
        katalog = system.DocumentsDirectory
    end

    local put = (filename and system and system.pathForFile)
        and system.pathForFile(filename, katalog) or nil
    local fh = put and io.open(put, "rb")
    if not fh then
        -- Отвечаем ошибкой ТЕМ ЖЕ способом, что и сеть: вызывающий разбирает
        -- один вид события, а не два.
        local event = { name = "http3", isError = true, phase = "ended",
                        response = "файл не найден: " .. tostring(put),
                        bytesTransferred = 0, bytesEstimated = 0 }
        if timer and timer.performWithDelay then
            timer.performWithDelay(1, function() vyzvat_slushatelya(listener, event) end)
        else
            vyzvat_slushatelya(listener, event)
        end
        return nil
    end
    p.body = fh:read("*a")
    fh:close()
    p.bodyType = "binary"
    if contentType then
        p.headers = p.headers or {}
        p.headers["Content-Type"] = contentType
    end

    return M.request(url, method or "POST", listener, p)
end

return M
