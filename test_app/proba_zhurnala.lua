-- Стенд уровней журнала (http3.setLogLevel).
--
-- Обещание: без вызова setLogLevel плагин не пишет НИЧЕГО — ни нативный слой,
-- ни обёртка; "info" — одна строка итога на запрос (путь, ответ, время,
-- соединение) и ничего из отладочного; "debug" — ход гонки и транспорта;
-- "off" снова глушит всё; неверный уровень отвергается.
--
-- Нативный слой Windows пишет в %TEMP%\plugin_http3.log, обёртка — print.
--
-- Сборка и запуск с Windows (боевая сборка, без ключей журнала):
--   win32\build_stend.bat
--   cd test_app
--   "C:\Program Files (x86)\Corona Labs\Corona\Native\Corona\win\bin\lua.exe" proba_zhurnala.lua
--
-- Обратная проверка: собрать с /DHTTP3_LOG_ENABLED=1 (журнал включён с
-- запуска) — стенд обязан упасть на первом шаге.
io.stdout:setvbuf("no")
package.path = "../lua/?.lua;./?.lua;" .. package.path

local kadry = {}
Runtime = {
    addEventListener = function(_, imya, f) if imya == "enterFrame" then kadry[#kadry+1] = f end end,
    removeEventListener = function(_, _, f)
        for i, g in ipairs(kadry) do if g == f then table.remove(kadry, i) break end end
    end,
}
if not system then
    system = { getTimer = function() return os.clock() * 1000 end,
               pathForFile = function(f) return f end,
               DocumentsDirectory = "docs" }
end
if not network then
    network = { request = function(u, m, l) if l then l({ isError = true, status = -1 }) end return 0 end,
                cancel = function() end }
end

-- Печать обёртки перехватывается: её строки — часть проверки.
local pechat = {}
local nastoyashchiy_print = print
print = function(...)
    local chasti = {}
    for i = 1, select("#", ...) do chasti[#chasti + 1] = tostring((select(i, ...))) end
    local s = table.concat(chasti, " ")
    if s:find("[plugin.http3]", 1, true) then pechat[#pechat + 1] = s end
    nastoyashchiy_print(...)
end

local ZHURNAL = (os.getenv("TEMP") or os.getenv("TMP") or ".") .. "\\plugin_http3.log"
os.remove(ZHURNAL)

local http3 = require("plugin_http3")

local function krutit(sekund, gotov)
    local predel = os.clock() + sekund
    while os.clock() < predel do
        if gotov and gotov() then return end
        http3.pumpEvents(0.01)
        local kopiya = {}
        for i = 1, #kadry do kopiya[i] = kadry[i] end
        for _, f in ipairs(kopiya) do pcall(f, {}) end
    end
end

local function zapros(url)
    local itog
    http3.request(url, "GET", function(e) if e.phase == "ended" or e.phase == nil then itog = e end end,
                  { timeout = 10 })
    krutit(12, function() return itog ~= nil end)
    krutit(1.5) -- проигравший путь гонки дописывает своё
    return itog
end

local function stroki_zhurnala()
    local l = {}
    local f = io.open(ZHURNAL, "r")
    if not f then return l end
    for s in f:lines() do l[#l + 1] = s end
    f:close()
    return l
end

local provalov = 0
local function proverit(imya, uslovie, podrobno)
    nastoyashchiy_print((uslovie and "PASS  " or "FAIL  ") .. imya .. ((not uslovie and podrobno) and (" — " .. podrobno) or ""))
    if not uslovie then provalov = provalov + 1 end
end

local function schitat(stroki, s_kakoy, shablon)
    local n = 0
    for i = s_kakoy, #stroki do
        if stroki[i]:find(shablon) then n = n + 1 end
    end
    return n
end

-- 1. Без вызова setLogLevel — тишина.
local itog = zapros("https://cloudflare-quic.com/")
proverit("запрос без журнала прошёл", itog and not itog.isError, itog and tostring(itog.status))
proverit("без setLogLevel нативный слой не пишет", #stroki_zhurnala() == 0,
    #stroki_zhurnala() .. " строк в " .. ZHURNAL)
proverit("без setLogLevel обёртка не пишет", #pechat == 0, pechat[1])

-- 2. info — одна строка итога на запрос, отладочного нет.
local ok, nativnyy = http3.setLogLevel("info")
proverit("setLogLevel(\"info\") принят, нативный слой пишет", ok == true and nativnyy == true,
    tostring(ok) .. " " .. tostring(nativnyy))
proverit("обёртка сообщила об уровне", #pechat == 1 and pechat[1]:find("журнал: info", 1, true) ~= nil, pechat[1])
itog = zapros("https://www.cloudflare.com/")
local z = stroki_zhurnala()
proverit("info: одна строка итога", schitat(z, 1, " %-> ") == 1, #z .. " строк")
proverit("info: в строке итога путь, ответ, время и соединение",
    z[1] and z[1]:find("GET www.cloudflare.com/", 1, true) and z[1]:find(" за %d+ мс") and z[1]:find("соединение")
    and true or false, z[1])
proverit("info: отладочного нет", schitat(z, 1, "Http3ThreadFunc") == 0 and schitat(z, 1, "ConnectionCallback") == 0)
local bylo = #z

-- 3. debug — ход гонки и транспорта.
http3.setLogLevel("debug")
itog = zapros("https://blog.cloudflare.com/")
z = stroki_zhurnala()
proverit("debug: ход гонки и транспорта", schitat(z, bylo + 1, "Http3ThreadFunc") > 0, (#z - bylo) .. " новых строк")
proverit("debug: строка итога тоже есть", schitat(z, bylo + 1, " %-> ") == 1)
bylo = #z

-- 4. off — снова тишина.
http3.setLogLevel("off")
local pechat_bylo = #pechat
itog = zapros("https://cloudflare-quic.com/")
proverit("off: нативный слой замолчал", #stroki_zhurnala() == bylo, (#stroki_zhurnala() - bylo) .. " новых строк")
proverit("off: обёртка замолчала", #pechat == pechat_bylo, pechat[#pechat])

-- 5. Неверные уровни отвергаются, уровень не меняется.
proverit("неверное имя отвергнуто", http3.setLogLevel("vsyo") == false)
proverit("неверное число отвергнуто", http3.setLogLevel(5) == false)
proverit("nil — то же, что off", http3.setLogLevel(nil) == true)

nastoyashchiy_print("")
nastoyashchiy_print("ПРОВАЛОВ: " .. provalov)
os.exit(provalov == 0 and 0 or 1)
