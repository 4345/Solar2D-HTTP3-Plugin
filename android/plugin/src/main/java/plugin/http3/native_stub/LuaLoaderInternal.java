package plugin.http3.native_stub;

import android.content.Context;
import android.util.Log;
import com.naef.jnlua.LuaState;
import com.naef.jnlua.LuaType;
import com.naef.jnlua.JavaFunction;
import com.naef.jnlua.NamedJavaFunction;
import com.ansca.corona.CoronaEnvironment;
import com.ansca.corona.CoronaLua;
import com.ansca.corona.CoronaRuntime;
import com.ansca.corona.CoronaRuntimeTask;
import com.ansca.corona.CoronaRuntimeTaskDispatcher;
import com.google.android.gms.net.CronetProviderInstaller;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import org.chromium.net.CronetEngine;
import org.chromium.net.CronetProvider;
import org.chromium.net.UrlRequest;
import org.chromium.net.UrlResponseInfo;
import org.chromium.net.CronetException;
import org.chromium.net.ExperimentalUrlRequest;
import org.chromium.net.NetworkException;
import org.chromium.net.RequestFinishedInfo;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

// ===========================================================================
// Унифицированная реализация плагина plugin.http3.ntv для Android.
// (Класс лежит в пакете native_stub, а загрузчик, который ищет Solar2D, —
//  в plugin.http3.ntv: сегмент native ключевое слово Java, см. LuaLoader.java.)
//
// АРХИТЕКТУРА И ВОЗМОЖНОСТИ:
//   - Использует движок Chromium Cronet через Google Play Services.
//   - Возвращает уникальный числовой requestId для каждого запроса.
//   - Поддерживает динамический таймаут (по умолчанию 3.0 секунды).
//   - Формирует полный набор полей ответа (isError, error, status, response,
//     bytesTotal, headers, protocol, transport, isNative, requestId).
//   - Экспортирует функции cancel(requestId), getMemoryStats(), collectGarbage().
// ===========================================================================
public class LuaLoaderInternal implements JavaFunction {

    private static final String TAG = "HTTP3_Cronet";

    // УРОВЕНЬ ЖУРНАЛА задаёт приложение — http3.setLogLevel (SetLogLevelWrapper):
    //   0 — молчит (по умолчанию: без вызова в logcat нет ни строки плагина);
    //   1 — info: сборка движка, отказы, и строка итога на каждый запрос с
    //       замерами Cronet (DNS, соединение, TLS, повторное ли соединение, до
    //       первого байта) — zhurnalItoga;
    //   2 — debug: ещё начало запроса, перенаправления, ответ, причины отмены.
    // Прежде строки писались всегда, а замеров запроса не было вовсе.
    private static volatile int sUroven = 0;

    private static void zhI(String s) { if (sUroven >= 1) Log.i(TAG, s); }
    private static void zhW(String s) { if (sUroven >= 1) Log.w(TAG, s); }
    private static void zhE(String s) { if (sUroven >= 1) Log.e(TAG, s); }
    private static void zhD(String s) { if (sUroven >= 2) Log.i(TAG, s); }

    // Адрес для журнала — без схемы и строки запроса: в ней бывают ключи.
    private static String dlyaZhurnala(String url) {
        if (url == null) return "";
        int n = url.indexOf("://");
        String s = n >= 0 ? url.substring(n + 3) : url;
        int k = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '?' || c == '#') { k = i; break; }
        }
        s = s.substring(0, k);
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    private static String interval(Date a, Date b) {
        return (a == null || b == null) ? "-" : (b.getTime() - a.getTime()) + " мс";
    }

    // Строка итога запроса (уровень info). По ней видно, где ушло время: новое
    // соединение или повторное (socketReused), DNS, соединение и TLS, ожидание
    // первого байта. Именно так отличается «сервер долго отвечал» от «запрос
    // ушёл в соединение, которое уже умерло».
    private static void zhurnalItoga(int requestId, String method, String url, RequestFinishedInfo info) {
        if (sUroven < 1 || info == null) return;
        RequestFinishedInfo.Metrics m = info.getMetrics();
        UrlResponseInfo otvet = info.getResponseInfo();
        StringBuilder s = new StringBuilder();
        s.append('#').append(requestId).append(' ').append(method).append(' ').append(dlyaZhurnala(url)).append(" -> ");
        if (info.getFinishedReason() == RequestFinishedInfo.SUCCEEDED && otvet != null) {
            s.append(otvet.getHttpStatusCode());
        } else if (info.getFinishedReason() == RequestFinishedInfo.CANCELED) {
            s.append("отменён");
        } else {
            CronetException e = info.getException();
            s.append("ошибка «").append(e != null ? e.getMessage() : "без причины").append('»');
        }
        Long vsego = m != null ? m.getTotalTimeMs() : null;
        s.append(" за ").append(vsego != null ? vsego + " мс" : "-");
        String protokol = otvet != null ? otvet.getNegotiatedProtocol() : null;
        s.append("; ").append(protokol != null && !protokol.isEmpty() ? protokol : "протокол не сообщён");
        if (m != null) {
            s.append("; соединение ").append(m.getSocketReused() ? "повторное" : "новое");
            if (!m.getSocketReused()) {
                s.append(", DNS ").append(interval(m.getDnsStart(), m.getDnsEnd()))
                 .append(", соединение ").append(interval(m.getConnectStart(), m.getConnectEnd()))
                 .append(" (TLS ").append(interval(m.getSslStart(), m.getSslEnd())).append(')');
            }
            Long ttfb = m.getTtfbMs();
            s.append(", до первого байта ").append(ttfb != null ? ttfb + " мс" : "-");
        }
        Log.i(TAG, s.toString());
    }

    // Не чаще этого шлём события хода передачи. Порции приходят по 32 КБ, и на
    // быстрой сети их десятки в секунду; каждое событие — задача в очередь
    // Lua-потока, а перерисовывать индикатор чаще двух раз в секунду глазу
    // всё равно нечего. Последнее значение доезжает с фазой "ended", так что
    // на точности итога порог не сказывается.
    private static final long PROGRESS_PAUZA_MS = 500;

    // Чьим резолвером разрешать имена.
    //
    // false - системный резолвер Android. ТАК И НАДО, см. ниже.
    // true  - встроенный резолвер Chromium (экспериментальная опция AsyncDNS).
    //
    // ОПЫТ ПРОВЕДЁН И ОТМЕНЁН. Включали AsyncDNS ради единообразия и в надежде
    // на защищённый DNS. Вышло хуже по обоим счетам, и вот почему:
    //
    //   1. Шифрование пропало ПОЛНОСТЬЮ. Шифровал его не Cronet, а системный
    //      резолвер Android (настройка «Приватный DNS»). Встроенный резолвер
    //      Chromium идёт мимо системного - а значит, мимо и этой настройки.
    //   2. Запросов стало вдвое больше: встроенный резолвер шлёт A и AAAA
    //      двумя отдельными запросами. Системный делает то же самое, но при
    //      включённом приватном DNS обе пары уходят внутри одного
    //      зашифрованного канала и в перехвате как дубли не видны.
    //
    // Рычага для явного DoH в Cronet НЕТ - проверено по самому API: ни
    // CronetEngine.Builder, ни ExperimentalCronetEngine.Builder не имеют ни
    // одного метода про DNS, а setExperimentalOptions ключа для DoH не знает
    // (в Chromium защищённый DNS настраивается слоем браузера, которого в
    // Cronet просто нет).
    //
    // Вывод: шифрование DNS - НЕ наша ручка, а настройка устройства. Работает
    // она только пока имена разрешает системный резолвер, то есть пока здесь
    // false. Переключатель оставлен на случай новых опытов.
    private static final boolean VSTROENNYY_DNS = false;

    // Хосты, которым при создании движка выдаётся подсказка про HTTP/3.
    //
    // ЗАЧЕМ. Про поддержку h3 Cronet узнаёт из заголовка Alt-Svc, то есть УЖЕ
    // получив ответ — а первый ответ приходит по TCP. Дальше знание живёт в
    // дисковом кэше, и следующие запросы идут по QUIC: ровно это и выглядит
    // как «первый раз TCP, второй раз UDP». addQuicHint снимает первый заход:
    // движок пробует QUIC сразу, не дожидаясь Alt-Svc.
    //
    // Список НЕ зашит: плагин общий, чужих адресов он знать не должен. Хосты
    // копятся сами — каждый, к которому обращались, запоминается до следующего
    // запуска. Хост первого запроса попадает в подсказки сразу, ещё до сборки
    // движка, поэтому на свежей установке по QUIC идёт уже он.
    private static final String NASTROYKI_PODSKAZOK = "http3_podskazki";
    private static final String KLYUCH_HOSTY = "hosty";
    private static final Set<String> sHostyPodskazki =
            Collections.synchronizedSet(new HashSet<String>());

    // --- Состояние CronetEngine (инициализируется лениво, один раз на процесс) ---
    private static boolean sCronetInitialized = false;
    private static CronetEngine sCronetEngine = null;

    // До какого момента не пытаться поднимать Cronet снова. Провал раньше не
    // запоминался вовсе: поле sCronetInitializationFailed было объявлено, но
    // ему никогда не присваивали и его нигде не читали, поэтому после неудачи
    // КАЖДЫЙ следующий запрос заново шёл в установку провайдера и ждал её до
    // пяти секунд. Поле убрано, вместо флага - момент, до которого не пробуем:
    // он и запоминает провал, и сам снимает запрет.
    private static volatile long sCronetSboyDo = 0;
    private static final long CRONET_PAUZA_POSLE_SBOYA_MS = 60000;

    // Пул потоков для выполнения запросов Cronet
    private static final Executor sExecutor = Executors.newCachedThreadPool();

    // Планировщик таймаутов (Watchdog)
    private static final ScheduledExecutorService sWatchdog = Executors.newSingleThreadScheduledExecutor();

    // Счетчик и реестр активных запросов по уникальному ID
    private static final AtomicInteger sRequestIdCounter = new AtomicInteger(1);
    // Состояние одного запроса. Раньше в реестре лежал только UrlRequest, и по
    // событию onCanceled было не различить, кто отмену вызвал: сторож по
    // таймауту, вызывающий из Lua или сбой сети. Все три случая шли одной
    // дорогой в triggerFallback, а по нему Lua-обёртка ОТПРАВЛЯЛА ЗАПРОС
    // ЗАНОВО через network.request. То есть отмена приводила к новому запросу,
    // а таймаут - ко второму ожиданию той же длины.
    private static final class Zapros {
        final UrlRequest request;
        final AtomicBoolean poTaymautu;
        final AtomicBoolean otmenenVyzyvayushchim;
        Zapros(UrlRequest request, AtomicBoolean poTaymautu, AtomicBoolean otmenenVyzyvayushchim) {
            this.request = request;
            this.poTaymautu = poTaymautu;
            this.otmenenVyzyvayushchim = otmenenVyzyvayushchim;
        }
    }

    // --- Привязка ключей (http3.setPins) — ТОЛЬКО по вызову приложения ---
    //
    // Пока приложение не задало набор, ни одна строка ниже движок не меняет:
    // проверка сертификата — системная, как была. С набором Cronet получает
    // addPublicKeyPins на каждый хост (поимённо, без поддоменов, со сроком
    // набора) и enablePublicKeyPinningBypassForLocalTrustAnchors(false): по
    // умолчанию Cronet пропускает привязку для корней, установленных
    // пользователем, — то есть ровно для прокси-перехватчиков.
    //
    // Отказ привязки (net::ERR_SSL_PINNED_KEY_NOT_IN_CERT_CHAIN) — НЕ сбой
    // транспорта: в Lua уходит reason = "PIN_FAILED", и обёртка не повторяет
    // запрос через network.request — повтор мимо привязки её бы обошёл.
    //
    // Набор задаётся до сборки движка (первого запроса): движок собирается
    // один раз на процесс.
    private static volatile String[] sPinHosty = null;     // null — привязки нет
    private static volatile Set<byte[]> sPinKlyuchi = null;
    private static volatile long sPinDoMs = 0;
    private static final int OSHIBKA_PRIVYAZKI = -150;    // net::ERR_SSL_PINNED_KEY_NOT_IN_CERT_CHAIN

    // Хост адреса — под привязкой: набор задан, срок не вышел, хост в списке.
    private static boolean hostPodPrivyazkoy(String url) {
        String[] hosty = sPinHosty;
        if (hosty == null || System.currentTimeMillis() >= sPinDoMs) return false;
        String host = hostIzUrl(url);
        if (host == null) return false;
        for (String h : hosty) {
            if (h.equalsIgnoreCase(host)) return true;
        }
        return false;
    }

    // Отпечаток "sha256/<base64>" или "<base64>" — 32 байта; иначе null.
    private static byte[] otpechatok(String s) {
        if (s == null) return null;
        if (s.startsWith("sha256/")) s = s.substring(7);
        try {
            byte[] b = android.util.Base64.decode(s, android.util.Base64.NO_WRAP);
            return (b != null && b.length == 32) ? b : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static final Map<Integer, Zapros> sActiveRequestsMap = new ConcurrentHashMap<>();
    private static final AtomicLong sTotalCompleted = new AtomicLong(0);
    private static final AtomicLong sTotalFailed = new AtomicLong(0);

    /**
     * Точка входа в плагин при require "plugin.http3.ntv".
     */
    @Override
    public int invoke(LuaState L) {
        NamedJavaFunction[] luaFunctions = new NamedJavaFunction[] {
            new InitiateRequestWrapper(),
            new InitiateRequestWrapper("request"),
            new CancelWrapper(),
            new GetMemoryStatsWrapper(),
            new CollectGarbageWrapper(),
            new SetPinsWrapper(),
            new SetLogLevelWrapper()
        };
        // Имя модуля должно совпадать с тем, по которому его требуют:
        // require("plugin.http3.ntv") -> класс plugin.http3.ntv.LuaLoader -> сюда.
        L.register("plugin.http3.ntv", luaFunctions);
        return 1;
    }

    // ===========================================================================
    // Инициализация Cronet
    // ===========================================================================

    /**
     * Достаёт имя хоста из URL. Своим разбором, а не java.net.URI: тот бросает
     * исключение на пробелах и прочих вольностях, которые сеть переживает.
     */
    private static String hostIzUrl(String url) {
        if (url == null) return null;
        int nachalo = url.indexOf("://");
        nachalo = (nachalo < 0) ? 0 : nachalo + 3;
        int konec = url.length();
        for (int i = nachalo; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#' || c == ':') { konec = i; break; }
        }
        // Логин и пароль в URL (user@host) отбрасываем.
        String host = url.substring(nachalo, konec);
        int sobaka = host.indexOf('@');
        if (sobaka >= 0) host = host.substring(sobaka + 1);
        return host.isEmpty() ? null : host;
    }

    /**
     * Запоминает хост для подсказки. Возвращает true, если он новый.
     *
     * Пишем на диск ТОЛЬКО когда список изменился: обращение идёт на каждый
     * запрос, а SharedPreferences — это файл.
     */
    private static boolean zapomnitHost(Context context, String url) {
        String host = hostIzUrl(url);
        if (host == null || !sHostyPodskazki.add(host)) {
            return false;
        }
        if (context == null) return true;
        try {
            Set<String> kopiya;
            synchronized (sHostyPodskazki) {
                kopiya = new HashSet<String>(sHostyPodskazki);
            }
            context.getSharedPreferences(NASTROYKI_PODSKAZOK, Context.MODE_PRIVATE)
                   .edit().putStringSet(KLYUCH_HOSTY, kopiya).apply();
        } catch (Throwable t) {
            // Не смогли сохранить — подсказка просто не переживёт перезапуск.
            zhW("Не удалось сохранить список хостов: " + t.getMessage());
        }
        return true;
    }

    /**
     * Попытка инициализировать CronetEngine (синхронно, на вызывающем потоке).
     * url — адрес запроса, который эту инициализацию и вызвал: его хост обязан
     * попасть в подсказки ДО сборки движка, иначе первый же запрос уйдёт по TCP.
     */
    private static synchronized boolean initializeCronet(Context context, String url) {
        if (sCronetInitialized) {
            return true;
        }
        if (System.currentTimeMillis() < sCronetSboyDo) {
            // Недавняя попытка провалилась. Повторять её сразу бессмысленно и
            // дорого: внутри ожидание установки провайдера до пяти секунд.
            return false;
        }

        try {
            zhI("Инициализация Cronet через Google Play Services...");

            CronetEngine.Builder builder = null;

            // 1. Проверяем наличие уже доступных и включенных провайдеров Cronet на устройстве
            try {
                List<CronetProvider> providers = CronetProvider.getAllProviders(context);
                for (CronetProvider provider : providers) {
                    if (provider.isEnabled()) {
                        builder = provider.createBuilder();
                        zhI("Успешно найден доступный CronetProvider: " + provider.getName() + " (v" + provider.getVersion() + ")");
                        break;
                    }
                }
            } catch (Throwable t) {
                zhW("Не удалось опросить список CronetProvider: " + t.getMessage());
            }

            // 2. Если готовый провайдер еще не был инициализирован, запрашиваем установку Cronet через Google Play Services
            if (builder == null) {
                try {
                    Task<Void> installTask = CronetProviderInstaller.installProvider(context);
                    Tasks.await(installTask, 5, TimeUnit.SECONDS);
                    builder = new CronetEngine.Builder(context);
                } catch (Throwable t) {
                    zhW("Установка CronetProvider через Google Play Services завершилась с ошибкой: " + t.getMessage());
                    return zapomnitSboy();
                }
            }

            // Включаем поддержку протоколов QUIC (HTTP/3), HTTP/2 и сжатия Brotli
            builder.enableQuic(true);
            builder.enableHttp2(true);
            builder.enableBrotli(true);

            // Привязка ключей — только если приложение задало набор (setPins).
            String[] pinHosty = sPinHosty;
            if (pinHosty != null && System.currentTimeMillis() < sPinDoMs) {
                try {
                    Date srok = new Date(sPinDoMs);
                    for (String h : pinHosty) {
                        builder.addPublicKeyPins(h, sPinKlyuchi, false, srok);
                    }
                    builder.enablePublicKeyPinningBypassForLocalTrustAnchors(false);
                    zhI("Привязка ключей: хостов " + pinHosty.length + ", ключей " + sPinKlyuchi.size());
                } catch (Throwable t) {
                    zhE("Привязка ключей НЕ применена: " + t.getMessage());
                }
            }

            // Подсказки про HTTP/3 — см. коммент у sHostyPodskazki. Читаем
            // список прошлого запуска и добавляем хост текущего запроса.
            try {
                Set<String> sohranyonnye = context
                        .getSharedPreferences(NASTROYKI_PODSKAZOK, Context.MODE_PRIVATE)
                        .getStringSet(KLYUCH_HOSTY, null);
                if (sohranyonnye != null) sHostyPodskazki.addAll(sohranyonnye);
            } catch (Throwable t) {
                zhW("Не удалось прочитать список хостов: " + t.getMessage());
            }
            zapomnitHost(context, url);
            synchronized (sHostyPodskazki) {
                for (String h : sHostyPodskazki) {
                    // 443 и там, и там: порт h3 у наших серверов тот же, что у
                    // TLS. Иное объявил бы Alt-Svc, и Cronet возьмёт его сам.
                    builder.addQuicHint(h, 443, 443);
                }
                zhI("Подсказки HTTP/3 выданы хостам: " + sHostyPodskazki.size());
            }

            // Настраиваем дисковый кэш исключительно для сохранения Alt-Svc, сертификатов и сессионных токенов QUIC.
            // Использование HTTP_CACHE_DISK_NO_HTTP гарантирует, что сам HTTP-контент ответов НЕ кэшируется на диске,
            // и каждый сетевой запрос из приложения отправляется в реальную сеть.
            try {
                java.io.File cacheDir = new java.io.File(context.getCacheDir(), "cronet_cache");
                if (!cacheDir.exists()) {
                    cacheDir.mkdirs();
                }
                builder.setStoragePath(cacheDir.getAbsolutePath());
                builder.enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK_NO_HTTP, 10 * 1024 * 1024); // Дисковый кэш QUIC-метаданных 10 МБ
            } catch (Exception e) {
                zhW("Не удалось настроить дисковый кэш Cronet: " + e.getMessage());
            }

            // Экспериментальные JSON-опции Cronet:
            // 1. race_cert_verification: параллельная проверка сертификатов для ускорения рукопожатия.
            // 2. delay_tcp_race: старт QUIC на 250 мс раньше TCP в соответствии с Happy Eyeballs v3.
            // 3. initial_delay_for_broken_alternative_service_seconds: 10 секунд задержки перед повторной попыткой использовать H3/QUIC после сбоя.
            //    При блокировке UDP Cronet временно отключает HTTP/3 на 10 секунд, а после восстановления пропуска UDP
            //    по истечении 10 секунд новые сессии автоматически возвращаются на транспорт HTTP/3.
            // 4. connection_id_length: длина идентификатора соединения QUIC (Connection ID) 4 байта.
            // 5. AsyncDNS: встроенный резолвер Chromium вместо системного —
            //    см. VSTROENNYY_DNS. Блок собирается отдельно, чтобы его можно
            //    было убрать одним переключателем, не трогая настройки QUIC.
            String quicOptions = "\"QUIC\":{\"race_cert_verification\":true,\"delay_tcp_race\":true,\"initial_delay_for_broken_alternative_service_seconds\":10,\"connection_id_length\":4}";
            String dnsOptions = VSTROENNYY_DNS ? ",\"AsyncDNS\":{\"enable\":true}" : "";
            String experimentalOptions = "{" + quicOptions + dnsOptions + "}";
            zhI("Резолвер: " + (VSTROENNYY_DNS ? "встроенный (AsyncDNS)" : "системный"));
            try {
                if (builder instanceof org.chromium.net.ExperimentalCronetEngine.Builder) {
                    ((org.chromium.net.ExperimentalCronetEngine.Builder) builder).setExperimentalOptions(experimentalOptions);
                } else {
                    java.lang.reflect.Method setExpMethod = builder.getClass().getMethod("setExperimentalOptions", String.class);
                    setExpMethod.invoke(builder, experimentalOptions);
                }
            } catch (Exception e) {
                zhW("Не удалось применить экспериментальные опции Cronet: " + e.getMessage());
            }

            sCronetEngine = builder.build();
            sCronetInitialized = true;
            zhI("Cronet успешно инициализирован через Google Play Services.");
            return true;
        } catch (Throwable t) {
            zhW("Не удалось инициализировать Cronet: " + t.getMessage());
            return zapomnitSboy();
        }
    }

    // Запоминает провал и назначает паузу до следующей попытки.
    private static boolean zapomnitSboy() {
        sCronetSboyDo = System.currentTimeMillis() + CRONET_PAUZA_POSLE_SBOYA_MS;
        return false;
    }

    // ===========================================================================
    // Lua-мост: initiateRequest(url, params) -> requestId (int)
    // ===========================================================================
    private static class InitiateRequestWrapper implements NamedJavaFunction {
        private final String mName;

        public InitiateRequestWrapper() {
            this.mName = "initiateRequest";
        }

        public InitiateRequestWrapper(String name) {
            this.mName = name;
        }

        @Override
        public String getName() {
            return mName;
        }

        @Override
        public int invoke(LuaState L) {
            String url = L.checkString(1);

            String method = "GET";
            double timeoutSec = 3.0;   // как в plugin_http3.lua и в версиях для Windows и iOS
            // Тело — БАЙТЫ, а не String. Строка Java хранит символы, и любой
            // перевод байт<->String идёт через кодировку: двоичные данные
            // (MessagePack, Protobuf, сырые файлы) валидным UTF-8 не являются,
            // невалидные последовательности заменяются на U+FFFD, и тело
            // портится молча.
            // JNLua в Corona даёт байтовые методы (toByteArray/pushString(byte[])),
            // они и работают по длине, а не до первого нулевого байта.
            byte[] body = null;
            // Направления считаем порознь: Solar2D различает "upload" и
            // "download", и слать оба, когда просили одно, значит путать
            // вызывающего чужими байтами.
            boolean progressOtpravki = false;
            boolean progressPriyoma = false;
            Map<String, String> headers = new HashMap<>();
            int listenerIdx = 0;
            int tableIdx = 0;

            // Гибкое определение сигнатуры вызова (cLib.request или cLib.initiateRequest)
            if (L.type(2) == LuaType.STRING) {
                // Сигнатура cLib.request(url, method, listener [, params])
                method = L.toString(2);
                listenerIdx = 3;
                if (L.type(4) == LuaType.TABLE) {
                    tableIdx = 4;
                }
            } else if (L.type(2) == LuaType.TABLE) {
                // Сигнатура cLib.initiateRequest(url, params)
                tableIdx = 2;
                if (CoronaLua.isListener(L, 3, "http3")) {
                    listenerIdx = 3;
                }
            } else if (CoronaLua.isListener(L, 2, "http3")) {
                // Сигнатура cLib.request(url, listener [, params])
                listenerIdx = 2;
                if (L.type(3) == LuaType.TABLE) {
                    tableIdx = 3;
                }
            }

            // Извлечение параметров из таблицы, если она была передана
            if (tableIdx > 0) {
                L.getField(tableIdx, "method");
                if (L.type(-1) == LuaType.STRING) {
                    method = L.toString(-1);
                }
                L.pop(1);

                L.getField(tableIdx, "timeout");
                if (L.type(-1) == LuaType.NUMBER) {
                    timeoutSec = L.toNumber(-1);
                }
                L.pop(1);

                // Просят ли события хода передачи. Отдельный флаг, а не всегда:
                // события идут в очередь Lua-потока, и сыпать ими на каждый
                // запрос игры незачем — их ждёт только выгрузка и скачивание
                // файлов.
                //
                // ЗНАЧЕНИЕ БЫВАЕТ И СТРОКОЙ. В Solar2D params.progress
                // принимает "upload" либо "download" — именно так его задаёт
                // выгрузка файла (params.progress = "upload").
                // Пока тут стояла проверка только на BOOLEAN, строка молча
                // отбрасывалась и выгрузка не получала ни одного события.
                // true оставляем как «оба направления»: так его понимает
                // скачивание файла (params.progress = true).
                L.getField(tableIdx, "progress");
                if (L.type(-1) == LuaType.BOOLEAN) {
                    progressOtpravki = L.toBoolean(-1);
                    progressPriyoma = progressOtpravki;
                } else if (L.type(-1) == LuaType.STRING) {
                    String napravlenie = L.toString(-1);
                    progressOtpravki = "upload".equalsIgnoreCase(napravlenie);
                    progressPriyoma = "download".equalsIgnoreCase(napravlenie);
                }
                L.pop(1);

                L.getField(tableIdx, "body");
                if (L.type(-1) == LuaType.STRING) {
                    // toByteArray, а не toString: строка Lua — это байты с
                    // длиной, и переводить их в java.lang.String нельзя (см.
                    // коммент у объявления body выше).
                    body = L.toByteArray(-1);
                }
                L.pop(1);

                L.getField(tableIdx, "headers");
                if (L.type(-1) == LuaType.TABLE) {
                    L.pushNil();
                    while (L.next(-2)) {
                        String key = L.toString(-2);
                        String val = L.toString(-1);
                        if (key != null && val != null) {
                            headers.put(key, val);
                        }
                        L.pop(1);
                    }
                }
                L.pop(1);

                if (listenerIdx == 0) {
                    L.getField(tableIdx, "listener");
                    if (CoronaLua.isListener(L, -1, "http3")) {
                        listenerIdx = L.getTop();
                    } else {
                        L.pop(1);
                    }
                }
            }

            if (timeoutSec <= 0) {
                timeoutSec = 3.0;
            }

            // Валидация слушателя событий Lua
            if (listenerIdx == 0 || !CoronaLua.isListener(L, listenerIdx, "http3")) {
                throw new IllegalArgumentException("HTTP3 Error: listener должен быть функцией или объектом слушателя");
            }
            final int listenerRef = CoronaLua.newRef(L, listenerIdx);
            if (listenerIdx == L.getTop() && tableIdx > 0) {
                L.pop(1);
            }

            final Context context = CoronaEnvironment.getApplicationContext();
            if (context == null) {
                CoronaLua.deleteRef(L, listenerRef);
                L.pushNil();
                return 1;
            }

            // Инициализацию Cronet здесь НЕ делаем. Этот метод выполняется на
            // потоке Lua, а внутри инициализации ожидание установки провайдера
            // до пяти секунд - игра вставала бы на всё это время, и на каждом
            // запросе заново, пока провайдер недоступен. Поэтому инициализация
            // уходит в фоновый поток вместе с самим запросом (см. ниже), а
            // здесь остаётся только дешёвая проверка: если попытка провалилась
            // только что, сразу отдаём nil, и Lua-обёртка берёт network.request.
            if (System.currentTimeMillis() < sCronetSboyDo) {
                CoronaLua.deleteRef(L, listenerRef);
                L.pushNil();
                return 1;
            }

            final CoronaRuntimeTaskDispatcher dispatcher = new CoronaRuntimeTaskDispatcher(L);
            final int requestId = sRequestIdCounter.getAndIncrement();

            final String finalMethod = method;
            final byte[] finalBody = body;
            final Map<String, String> finalHeaders = headers;
            final double finalTimeout = timeoutSec;
            final boolean finalProgressOtpravki = progressOtpravki;
            final boolean finalProgressPriyoma = progressPriyoma;

            sExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!initializeCronet(context, url)) {
                            sTotalFailed.incrementAndGet();
                            triggerFallback(dispatcher, listenerRef);
                            return;
                        }
                        // Хост уже работающего движка подсказкой не снабдить —
                        // движок собран. Но запомнить его надо: подсказка
                        // достанется следующему запуску.
                        zapomnitHost(context, url);
                        startCronetRequest(requestId, url, finalMethod, finalHeaders, finalBody, finalTimeout, dispatcher, listenerRef, finalProgressOtpravki, finalProgressPriyoma);
                    } catch (Exception e) {
                        zhE("Ошибка при запуске запроса Cronet: " + e.getMessage());
                        sActiveRequestsMap.remove(requestId);
                        sTotalFailed.incrementAndGet();
                        triggerFallback(dispatcher, listenerRef);
                    }
                }
            });

            L.pushInteger(requestId);
            return 1;
        }
    }

    // ===========================================================================
    // Отмена запроса по ID
    // ===========================================================================
    // ===========================================================================
    // Lua-мост: setPins(hosts, pins, expires) -> true | false, причина
    // Набор привязки ключей (см. sPinHosty). Пустые hosts — привязки нет.
    // ===========================================================================
    // Lua-мост: setLogLevel(уровень) -> true | false. 0 молчит, 1 info,
    // 2 debug (см. sUroven). Обёртка переводит имена уровней в числа.
    private static class SetLogLevelWrapper implements NamedJavaFunction {
        @Override
        public String getName() {
            return "setLogLevel";
        }

        @Override
        public int invoke(LuaState L) {
            double n = L.checkNumber(1);
            if (n < 0 || n > 2 || n != Math.floor(n)) {
                L.pushBoolean(false);
                return 1;
            }
            sUroven = (int) n;
            L.pushBoolean(true);
            return 1;
        }
    }

    private static class SetPinsWrapper implements NamedJavaFunction {
        @Override
        public String getName() {
            return "setPins";
        }

        private static int otkaz(LuaState L, String prichina) {
            L.pushBoolean(false);
            L.pushString(prichina);
            return 2;
        }

        @Override
        public int invoke(LuaState L) {
            L.checkType(1, LuaType.TABLE);
            L.checkType(2, LuaType.TABLE);
            double srok = L.checkNumber(3);
            List<String> hosty = new ArrayList<String>();
            int n = L.length(1);
            for (int i = 1; i <= n; i++) {
                L.rawGet(1, i);
                String h = L.toString(-1);
                L.pop(1);
                if (h == null || h.isEmpty()) return otkaz(L, "неверный хост");
                hosty.add(h);
            }
            Set<byte[]> klyuchi = new HashSet<byte[]>();
            int m = L.length(2);
            for (int i = 1; i <= m; i++) {
                L.rawGet(2, i);
                byte[] k = otpechatok(L.toString(-1));
                L.pop(1);
                if (k == null) return otkaz(L, "неверный отпечаток (нужен sha256/<base64> 32 байт)");
                klyuchi.add(k);
            }
            if (!hosty.isEmpty() && klyuchi.isEmpty()) return otkaz(L, "нет отпечатков");
            // Тот же монитор, что у initializeCronet: набор не меняется посреди
            // сборки движка.
            synchronized (LuaLoaderInternal.class) {
                if (sCronetInitialized) {
                    return otkaz(L, "движок Cronet уже собран — setPins нужно звать до первого запроса");
                }
                sPinKlyuchi = klyuchi;
                sPinDoMs = (long) (srok * 1000.0);
                sPinHosty = hosty.isEmpty() ? null : hosty.toArray(new String[0]);
            }
            L.pushBoolean(true);
            return 1;
        }
    }

    private static class CancelWrapper implements NamedJavaFunction {
        @Override
        public String getName() {
            return "cancel";
        }

        @Override
        public int invoke(LuaState L) {
            if (L.type(1) == LuaType.NUMBER) {
                int reqId = L.toInteger(1);
                Zapros z = sActiveRequestsMap.remove(reqId);
                if (z != null) {
                    // Пометка ДО cancel(): по ней onCanceled поймёт, что отмену
                    // заказал вызывающий, и не станет выдавать это за сбой
                    // транспорта, по которому запрос отправился бы заново.
                    z.otmenenVyzyvayushchim.set(true);
                    z.request.cancel();
                    sTotalFailed.incrementAndGet();
                    L.pushBoolean(true);
                    return 1;
                }
            }
            L.pushBoolean(false);
            return 1;
        }
    }

    // ===========================================================================
    // Метрики использования памяти (Java Heap + Native Heap)
    // ===========================================================================
    private static class GetMemoryStatsWrapper implements NamedJavaFunction {
        @Override
        public String getName() {
            return "getMemoryStats";
        }

        @Override
        public int invoke(LuaState L) {
            Runtime runtime = Runtime.getRuntime();
            long javaHeapBytes = runtime.totalMemory() - runtime.freeMemory();
            long nativeHeapBytes = android.os.Debug.getNativeHeapAllocatedSize();
            long totalAllocatedBytes = javaHeapBytes + nativeHeapBytes;
            double totalAllocatedMB = (double) totalAllocatedBytes / (1024.0 * 1024.0);

            L.newTable();

            L.pushNumber(totalAllocatedBytes);
            L.setField(-2, "nativeRSSBytes");

            L.pushNumber(totalAllocatedMB);
            L.setField(-2, "nativeRSSMB");

            L.pushInteger(sActiveRequestsMap.size());
            L.setField(-2, "activeTasks");

            L.pushNumber(sTotalCompleted.get());
            L.setField(-2, "totalCompleted");

            L.pushNumber(sTotalFailed.get());
            L.setField(-2, "totalFailed");

            L.pushBoolean(sCronetInitialized);
            L.setField(-2, "isHTTP3Configured");

            L.pushString("Chromium Cronet (Java & Native Heap)");
            L.setField(-2, "stackName");

            return 1;
        }
    }

    // ===========================================================================
    // Сборка мусора
    // ===========================================================================
    private static class CollectGarbageWrapper implements NamedJavaFunction {
        @Override
        public String getName() {
            return "collectGarbage";
        }

        @Override
        public int invoke(LuaState L) {
            System.gc();
            System.gc();
            L.pushBoolean(true);
            return 1;
        }
    }

    // ===========================================================================
    // Собственно запрос через Cronet
    // ===========================================================================
    private static void startCronetRequest(final int requestId,
                                           final String url,
                                           final String method,
                                           final Map<String, String> headers,
                                           final byte[] body,
                                           final double timeoutSec,
                                           final CoronaRuntimeTaskDispatcher dispatcher,
                                           final int listenerRef,
                                           final boolean progressOtpravki,
                                           final boolean progressPriyoma) {

        final ByteArrayOutputStream responseStream = new ByteArrayOutputStream();
        final WritableByteChannel responseChannel = Channels.newChannel(responseStream);
        final ScheduledFuture<?>[] watchdogHolder = new ScheduledFuture<?>[1];
        // Причина завершения. Cronet на все три случая - таймаут, отмена
        // вызывающим и обрыв - зовёт один и тот же onCanceled, различить их
        // можно только своей пометкой.
        final AtomicBoolean poTaymautu = new AtomicBoolean(false);
        final AtomicBoolean otmenenVyzyvayushchim = new AtomicBoolean(false);
        // Счётчики прогресса. Массивы, а не поля: их меняют коллбэки Cronet,
        // объявленные тут же анонимным классом, а тот видит только final.
        // Гонки нет — Cronet зовёт коллбэки одного запроса последовательно, на
        // своём исполнителе.
        final long[] prinyatoVsego = { 0 };
        final long[] ozhidaetsyaVsego = { -1 };
        final long[] posledneeSobytie = { 0 };

        UrlRequest.Callback callback = new UrlRequest.Callback() {
            @Override
            public void onRedirectReceived(UrlRequest request, UrlResponseInfo info, String newLocation) {
                zhD("#" + requestId + " перенаправление -> " + dlyaZhurnala(newLocation));
                request.followRedirect();
            }

            @Override
            public void onResponseStarted(UrlRequest request, UrlResponseInfo info) {
                zhD("#" + requestId + " ответ начат: " + info.getHttpStatusCode() + ", " + info.getNegotiatedProtocol());
                if (progressPriyoma) {
                    ozhidaetsyaVsego[0] = ozhidaemayaDlina(info);
                    otpravitProgress(dispatcher, listenerRef, requestId, "began",
                                     0, ozhidaetsyaVsego[0]);
                }
                request.read(ByteBuffer.allocateDirect(32768));
            }

            @Override
            public void onReadCompleted(UrlRequest request, UrlResponseInfo info, ByteBuffer byteBuffer) {
                byteBuffer.flip();
                final int skolko = byteBuffer.remaining();
                try {
                    responseChannel.write(byteBuffer);
                } catch (Exception e) {
                    zhE("Ошибка записи тела ответа: " + e.getMessage());
                }
                if (progressPriyoma) {
                    prinyatoVsego[0] += skolko;
                    // Порог общий с отправкой — см. PROGRESS_PAUZA_MS.
                    long teper = android.os.SystemClock.uptimeMillis();
                    if (teper - posledneeSobytie[0] >= PROGRESS_PAUZA_MS) {
                        posledneeSobytie[0] = teper;
                        otpravitProgress(dispatcher, listenerRef, requestId, "progress",
                                         prinyatoVsego[0], ozhidaetsyaVsego[0]);
                    }
                }
                byteBuffer.clear();
                request.read(byteBuffer);
            }

            @Override
            public void onSucceeded(UrlRequest request, UrlResponseInfo info) {
                if (watchdogHolder[0] != null) watchdogHolder[0].cancel(false);
                sActiveRequestsMap.remove(requestId);

                final int statusCode = info.getHttpStatusCode();
                // toByteArray, а не toString(): ответ сервера тоже может быть
                // двоичным, и toString() без кодировки разобрал бы его как
                // UTF-8, заменив невалидные байты на U+FFFD.
                final byte[] responseBytes = responseStream.toByteArray();
                final int bytesTotal = responseStream.size();
                // Что сервер обещал в Content-Length. Если не обещал — -1, и
                // вызывающий это отличит (см. otpravitProgress).
                final long ozhidaetsyaItog = ozhidaetsyaVsego[0] >= 0
                        ? ozhidaetsyaVsego[0] : bytesTotal;
                // isError - ТОЛЬКО про сбой транспорта, как у network.request в
                // Solar2D и как в версии для Windows. Код 4xx/5xx это нормально
                // доставленный ответ: он приезжает в status, а разбирает его
                // вызывающий. Раньше здесь стояло statusCode >= 400, и любой
                // ответ 401 выглядел для вызывающего обрывом сети - в частности,
                // обновление истёкшего токена по коду 401 не срабатывало вовсе.
                final boolean isError = false;
                final String reason = null;
                final Map<String, List<String>> responseHeaders = info.getAllHeaders();
                sTotalCompleted.incrementAndGet();

                final String rawProtocol = info != null ? info.getNegotiatedProtocol() : "";
                final String protocolString;
                if (rawProtocol != null && (rawProtocol.startsWith("h3") || rawProtocol.startsWith("quic") || rawProtocol.contains("h3"))) {
                    protocolString = "HTTP/3 (QUIC / " + rawProtocol + ")";
                } else if (rawProtocol != null && rawProtocol.startsWith("h2")) {
                    protocolString = "HTTP/2.0 (" + rawProtocol + ")";
                } else if (rawProtocol != null && !rawProtocol.isEmpty()) {
                    protocolString = "HTTP (" + rawProtocol + ")";
                } else {
                    protocolString = "HTTP/3 (QUIC / Cronet)";
                }

                dispatcher.send(new CoronaRuntimeTask() {
                    @Override
                    public void executeUsing(CoronaRuntime runtime) {
                        LuaState L = runtime.getLuaState();
                        CoronaLua.newEvent(L, "http3");

                        L.pushInteger(requestId);
                        L.setField(-2, "requestId");

                        L.pushBoolean(isError);
                        L.setField(-2, "isError");

                        // pushString(byte[]) кладёт строку Lua ПО ДЛИНЕ — байты
                        // доходят до Lua ровно такими, какими пришли от сервера.
                        L.pushString(responseBytes);
                        L.setField(-2, "response");

                        L.pushInteger(bytesTotal);
                        L.setField(-2, "bytesTotal");

                        // Те же поля, что у network.request: по ним вызывающий
                        // отличает завершение от промежуточных событий и
                        // рисует последний кадр индикатора.
                        L.pushString("ended");
                        L.setField(-2, "phase");

                        L.pushNumber(bytesTotal);
                        L.setField(-2, "bytesTransferred");

                        L.pushNumber(ozhidaetsyaItog);
                        L.setField(-2, "bytesEstimated");

                        L.pushString("Cronet");
                        L.setField(-2, "transport");

                        L.pushString(protocolString);
                        L.setField(-2, "protocol");

                        L.pushBoolean(true);
                        L.setField(-2, "isNative");

                        if (reason != null) {
                            L.pushString(reason);
                            L.setField(-2, "reason");
                            L.pushString(reason);
                            L.setField(-2, "error");
                        } else {
                            L.pushNil();
                            L.setField(-2, "error");
                        }

                        L.pushInteger(statusCode);
                        L.setField(-2, "status");

                        // Формирование таблицы HTTP-заголовков ответа
                        L.newTable();
                        if (responseHeaders != null) {
                            for (Map.Entry<String, List<String>> entry : responseHeaders.entrySet()) {
                                if (entry.getKey() != null && !entry.getValue().isEmpty()) {
                                    L.pushString(entry.getValue().get(0));
                                    L.setField(-2, entry.getKey());
                                }
                            }
                        }
                        L.setField(-2, "headers");

                        try {
                            CoronaLua.dispatchEvent(L, listenerRef, 0);
                        } catch (Exception e) {
                            zhE("Ошибка диспетчеризации Lua события: " + e.getMessage());
                        } finally {
                            CoronaLua.deleteRef(L, listenerRef);
                        }
                    }
                });
            }

            @Override
            public void onFailed(UrlRequest request, UrlResponseInfo info, CronetException error) {
                if (watchdogHolder[0] != null) watchdogHolder[0].cancel(false);
                sActiveRequestsMap.remove(requestId);
                sTotalFailed.incrementAndGet();
                zhW("Cronet request failed: " + error.getMessage());
                if (error instanceof NetworkException
                        && ((NetworkException) error).getCronetInternalErrorCode() == OSHIBKA_PRIVYAZKI
                        && hostPodPrivyazkoy(url)) {
                    // Отказ привязки ключей — без повтора мимо неё (см. sPinHosty).
                    soobshchitOshibku(dispatcher, listenerRef, "PIN_FAILED",
                                      "Ключ сервера не из набора привязки");
                } else {
                    triggerFallback(dispatcher, listenerRef);
                }
            }

            @Override
            public void onCanceled(UrlRequest request, UrlResponseInfo info) {
                if (watchdogHolder[0] != null) watchdogHolder[0].cancel(false);
                sActiveRequestsMap.remove(requestId);
                sTotalFailed.incrementAndGet();

                zhD("#" + requestId + " отменён: " + (otmenenVyzyvayushchim.get() ? "вызывающим"
                        : (poTaymautu.get() ? "по таймауту" : "сбой транспорта")));
                if (otmenenVyzyvayushchim.get()) {
                    // Отмену заказал вызывающий. network.request в Solar2D в этом
                    // случае слушателя не зовёт вовсе - он и так знает, что
                    // отменил. Но ссылку на слушателя отпустить обязаны, иначе
                    // она останется в реестре Lua навсегда.
                    osvobodit(dispatcher, listenerRef);
                } else if (poTaymautu.get()) {
                    // Вышел таймаут, заказанный вызывающим. Выдавать это за сбой
                    // транспорта нельзя: по такому сообщению Lua-обёртка шлёт
                    // запрос заново, и ожидание удваивается - заказали 5 секунд,
                    // получили десять.
                    soobshchitOshibku(dispatcher, listenerRef, "TIMEOUT",
                                      "Превышен таймаут запроса");
                } else {
                    triggerFallback(dispatcher, listenerRef);
                }
            }
        };

        UrlRequest.Builder requestBuilder = sCronetEngine.newUrlRequestBuilder(url, callback, sExecutor);
        requestBuilder.setHttpMethod(method);
        zhD("#" + requestId + " " + method + " " + dlyaZhurnala(url) + ", таймаут " + timeoutSec + " с, тело "
                + (body != null ? body.length : 0) + " Б");
        // Замеры Cronet собирает, только если его попросить, — и только при
        // включённом журнале: иначе это работа впустую на каждом запросе.
        if (sUroven >= 1 && requestBuilder instanceof ExperimentalUrlRequest.Builder) {
            ((ExperimentalUrlRequest.Builder) requestBuilder).setRequestFinishedListener(
                new RequestFinishedInfo.Listener(sExecutor) {
                    @Override
                    public void onRequestFinished(RequestFinishedInfo info) {
                        zhurnalItoga(requestId, method, url, info);
                    }
                });
        }

        for (Map.Entry<String, String> entry : headers.entrySet()) {
            requestBuilder.addHeader(entry.getKey(), entry.getValue());
        }

        if (body != null && body.length > 0) {
            // Байты уходят как есть, без getBytes(): перекодировка в UTF-8
            // испортила бы двоичное тело.
            //
            // Когда просят прогресс — своё тело со счётом отданного:
            // UploadDataProviders.create(byte[]) отдаёт всё одним куском и о
            // ходе передачи сообщить не может.
            requestBuilder.setUploadDataProvider(
                progressOtpravki
                    ? new TeloSoSchyotom(body, dispatcher, listenerRef, requestId)
                    : org.chromium.net.UploadDataProviders.create(body),
                sExecutor
            );
        }

        final UrlRequest request = requestBuilder.build();
        sActiveRequestsMap.put(requestId, new Zapros(request, poTaymautu, otmenenVyzyvayushchim));

        long timeoutMillis = (long)(timeoutSec * 1000.0);
        watchdogHolder[0] = sWatchdog.schedule(new Runnable() {
            @Override
            public void run() {
                poTaymautu.set(true);
                request.cancel();
            }
        }, timeoutMillis, TimeUnit.MILLISECONDS);

        request.start();
    }

    /**
     * Одно событие прогресса в Lua. Поля те же, что у network.request Solar2D:
     * phase ("began" / "progress"), bytesTransferred, bytesEstimated. Ссылку на
     * слушателя НЕ отпускаем — запрос ещё идёт, событий будет много, и
     * освободит её завершение (onSucceeded / onFailed / onCanceled).
     *
     * bytesEstimated = -1 означает «сервер не сказал, сколько всего» — ровно
     * так же ведёт себя Solar2D, когда в ответе нет Content-Length. Полосу в
     * этом случае рисовать не по чему, и вызывающий должен показывать
     * неопределённое ожидание, а не ноль процентов.
     */
    private static void otpravitProgress(final CoronaRuntimeTaskDispatcher dispatcher,
                                         final int listenerRef,
                                         final int requestId,
                                         final String faza,
                                         final long peredano,
                                         final long ozhidaetsya) {
        if (dispatcher == null || listenerRef == CoronaLua.REFNIL) return;
        dispatcher.send(new CoronaRuntimeTask() {
            @Override
            public void executeUsing(CoronaRuntime runtime) {
                LuaState L = runtime.getLuaState();
                CoronaLua.newEvent(L, "http3");

                L.pushInteger(requestId);
                L.setField(-2, "requestId");

                L.pushString(faza);
                L.setField(-2, "phase");

                L.pushBoolean(false);
                L.setField(-2, "isError");

                L.pushNumber(peredano);
                L.setField(-2, "bytesTransferred");

                L.pushNumber(ozhidaetsya);
                L.setField(-2, "bytesEstimated");

                L.pushBoolean(true);
                L.setField(-2, "isNative");

                try {
                    CoronaLua.dispatchEvent(L, listenerRef, 0);
                } catch (Exception e) {
                    zhE("Ошибка события прогресса: " + e.getMessage());
                }
            }
        });
    }

    /**
     * Ожидаемая длина тела из заголовков ответа, или -1.
     */
    private static long ozhidaemayaDlina(UrlResponseInfo info) {
        if (info == null) return -1;
        Map<String, List<String>> zag = info.getAllHeaders();
        if (zag == null) return -1;
        for (Map.Entry<String, List<String>> e : zag.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Content-Length")
                    && e.getValue() != null && !e.getValue().isEmpty()) {
                try {
                    return Long.parseLong(e.getValue().get(0).trim());
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /**
     * Тело запроса порциями, со счётом отданного. Нужен ради прогресса
     * ОТПРАВКИ: UploadDataProviders.create(byte[]) отдаёт всё одним куском и
     * сообщить о ходе передачи не может.
     *
     * Размер порции — тот же, что у приёма (32 КБ): меньше даёт лишние
     * пробуждения исполнителя, больше — слишком редкие события на мелких
     * телах, а голосовое сообщение это как раз 8-20 КБ.
     */
    private static final class TeloSoSchyotom extends org.chromium.net.UploadDataProvider {
        private final byte[] telo;
        private int otdano;
        private final CoronaRuntimeTaskDispatcher dispatcher;
        private final int listenerRef;
        private final int requestId;
        private boolean nachaloOtpravleno;
        private long posledneeSobytie;

        TeloSoSchyotom(byte[] telo, CoronaRuntimeTaskDispatcher dispatcher,
                       int listenerRef, int requestId) {
            this.telo = telo;
            this.dispatcher = dispatcher;
            this.listenerRef = listenerRef;
            this.requestId = requestId;
        }

        @Override
        public long getLength() { return telo.length; }

        @Override
        public void read(org.chromium.net.UploadDataSink sink, java.nio.ByteBuffer buffer) {
            // "began" перед первой порцией: у network.request Solar2D передача
            // начинается именно этой фазой, и вызывающий по ней ставит
            // индикатор в ноль, а не додумывает начало по первому "progress".
            if (!nachaloOtpravleno) {
                nachaloOtpravleno = true;
                otpravitProgress(dispatcher, listenerRef, requestId, "began",
                                 0, telo.length);
            }
            int skolko = Math.min(buffer.remaining(), telo.length - otdano);
            buffer.put(telo, otdano, skolko);
            otdano += skolko;
            // Порог тот же, что у приёма: без него событие уходило на КАЖДУЮ
            // порцию — на быстрой сети это десятки в секунду, и индикатор
            // дёргался чаще, чем глазу нужно. Итог доезжает с фазой "ended".
            long teper = android.os.SystemClock.uptimeMillis();
            if (teper - posledneeSobytie >= PROGRESS_PAUZA_MS) {
                posledneeSobytie = teper;
                otpravitProgress(dispatcher, listenerRef, requestId, "progress",
                                 otdano, telo.length);
            }
            sink.onReadSucceeded(false);
        }

        @Override
        public void rewind(org.chromium.net.UploadDataSink sink) {
            // Перенаправление или повтор: счёт начинаем заново, иначе прогресс
            // «поедет» за пределы длины тела. Начало объявляем повторно — для
            // вызывающего это новая передача того же тела.
            otdano = 0;
            nachaloOtpravleno = false;
            posledneeSobytie = 0;
            sink.onRewindSucceeded();
        }
    }

    /**
     * Отпускает ссылку на слушателя, не вызывая его. Нужно при отмене по
     * заказу вызывающего: событие ему не положено, а ссылку освободить надо.
     */
    private static void osvobodit(final CoronaRuntimeTaskDispatcher dispatcher, final int listenerRef) {
        dispatcher.send(new CoronaRuntimeTask() {
            @Override
            public void executeUsing(CoronaRuntime runtime) {
                CoronaLua.deleteRef(runtime.getLuaState(), listenerRef);
            }
        });
    }

    /**
     * Сообщает об ошибке запроса, НЕ выдавая её за недоступность транспорта:
     * причина отлична от NATIVE_TRANSPORT_FAILED, и Lua-обёртка не станет
     * отправлять запрос заново.
     */
    private static void soobshchitOshibku(final CoronaRuntimeTaskDispatcher dispatcher,
                                          final int listenerRef,
                                          final String prichina,
                                          final String opisanie) {
        dispatcher.send(new CoronaRuntimeTask() {
            @Override
            public void executeUsing(CoronaRuntime runtime) {
                LuaState L = runtime.getLuaState();
                CoronaLua.newEvent(L, "http3");

                L.pushBoolean(true);
                L.setField(-2, "isError");

                L.pushString(prichina);
                L.setField(-2, "reason");

                L.pushString(opisanie);
                L.setField(-2, "error");

                L.pushInteger(0);
                L.setField(-2, "status");

                L.pushString("Cronet");
                L.setField(-2, "transport");

                try {
                    CoronaLua.dispatchEvent(L, listenerRef, 0);
                } catch (Exception e) {
                    zhE("Ошибка отправки события в Lua: " + e.getMessage());
                } finally {
                    CoronaLua.deleteRef(L, listenerRef);
                }
            }
        });
    }

    /**
     * Сообщает Lua-обёртке, что нативный транспорт недоступен/дал сбой.
     */
    private static void triggerFallback(final CoronaRuntimeTaskDispatcher dispatcher, final int listenerRef) {
        dispatcher.send(new CoronaRuntimeTask() {
            @Override
            public void executeUsing(CoronaRuntime runtime) {
                LuaState L = runtime.getLuaState();
                CoronaLua.newEvent(L, "http3");

                L.pushBoolean(true);
                L.setField(-2, "isError");

                L.pushString("NATIVE_TRANSPORT_FAILED");
                L.setField(-2, "reason");

                L.pushString("Cronet");
                L.setField(-2, "transport");

                try {
                    CoronaLua.dispatchEvent(L, listenerRef, 0);
                } catch (Exception e) {
                    zhE("Ошибка отправки события фоллбэка в Lua: " + e.getMessage());
                } finally {
                    CoronaLua.deleteRef(L, listenerRef);
                }
            }
        });
    }
}
