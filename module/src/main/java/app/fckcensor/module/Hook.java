package app.fckcensor.module;

import android.app.Application;
import android.content.Context;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Cipher;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Подмена звука в Яндекс Музыке для Android.
 *
 * Плеер получает источник звука запросом get-file-info (тот же, что у клиента для ПК).
 * Перехватываем создание retrofit2.Response (имя класса Retrofit сохраняет): если запрос шёл
 * на file-info трека из списка замен, переписываем в разобранном ответе адрес, кодек и ключ
 * (FileInfoPatcher — классы ответа обфусцированы и в каждой версии ЯМ называются по-своему).
 *
 * Клиент принимает только зашифрованный звук (ключ из 32 символов обязателен), а наши файлы —
 * обычный mp3. Поэтому отдаём особый ключ, и шифр с этим ключом делаем прозрачным:
 * «расшифровка» возвращает данные как есть.
 */
public final class Hook implements IXposedHookLoadPackage {
    static final String YM = "ru.yandex.music";
    /** Подробный лог для разбора: что приходит от сервера и откуда */
    static final boolean DEBUG = false;
    /** Ключ подмены: 32 hex-символа. По нему узнаём шифр, который должен пропускать данные как есть */
    static final String MAGIC_KEY = "f0cc0f0cc0f0cc0f0cc0f0cc0f0cc0f0";
    private static final byte[] MAGIC_HEX = hex(MAGIC_KEY);
    private static final byte[] MAGIC_RAW = MAGIC_KEY.getBytes();

    private static final Pattern TRACK_ID = Pattern.compile("[?&]trackId=(\\d+)");

    /** Шифры с ключом подмены. Слабые ссылки: ЯМ создаёт шифр на каждый поток звука */
    private static final Map<Cipher, Boolean> passthrough = Collections.synchronizedMap(new WeakHashMap<>());

    private static volatile android.media.MediaMetadata currentSong;
    private static final java.util.ArrayDeque<String> events = new java.util.ArrayDeque<>();
    private static volatile android.content.SharedPreferences prefs;
    static boolean originalOnly() {
        return prefs != null && prefs.getBoolean("original", false);
    }

    private static final java.util.LinkedHashMap<String,Integer> trackNumbers = new java.util.LinkedHashMap<>();
    private static int nextNumber;
    private static synchronized int numberFor(String id) {
        Integer n = trackNumbers.get(id);
        if (n != null) return n;
        if (trackNumbers.size() >= 32) trackNumbers.remove(trackNumbers.keySet().iterator().next());
        trackNumbers.put(id, ++nextNumber);
        return nextNumber;
    }
    private static volatile String previous = "";
    private static volatile android.os.Handler writer;
    private static final java.util.concurrent.atomic.AtomicBoolean queued = new java.util.concurrent.atomic.AtomicBoolean();
    private static void scheduleTrace() {
        android.os.Handler h = writer;
        if (h == null || !queued.compareAndSet(false, true)) return;
        h.postDelayed(() -> {
            queued.set(false);
            prefs.edit().putString("trace", report()).apply();
        }, 400);
    }

    private static synchronized void event(String message) {
        if (events.size() == 24) events.removeFirst();
        events.addLast(android.os.SystemClock.elapsedRealtime() / 1000 + "s  " + message);
        scheduleTrace();
    }

    private static synchronized String report() {
        return android.text.TextUtils.join("\n", events);
    }

    private static void watchSession() {
        XposedHelpers.findAndHookMethod(android.media.session.MediaSession.class, "setMetadata",
                android.media.MediaMetadata.class, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                android.media.MediaMetadata m = (android.media.MediaMetadata) p.args[0];
                if (m == null || originalOnly()) return;
                String id = m.getString(android.media.MediaMetadata.METADATA_KEY_MEDIA_ID);
                if (id == null || !id.matches("[0-9]+(:[0-9]+)?")) return;
                int sep = id.indexOf(':');
                if (sep > 0) id = id.substring(0, sep);
                if (ReplacementList.urlFor(id) == null) return;
                org.json.JSONObject data = Meta.get().tracks.get(id);
                long duration = data == null ? 0 : data.optLong("durationMs");
                if (duration > m.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION) && duration < 86400000L) {
                    p.args[0] = new android.media.MediaMetadata.Builder(m)
                            .putLong(android.media.MediaMetadata.METADATA_KEY_DURATION, duration).build();
                }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                currentSong = (android.media.MediaMetadata) p.args[0];
                android.media.MediaMetadata m = currentSong;
                if (m != null) event("metadata ms=" + m.getLong(android.media.MediaMetadata.METADATA_KEY_DURATION));
            }
        });
        XposedHelpers.findAndHookMethod(android.media.session.MediaSession.class, "setPlaybackState",
                android.media.session.PlaybackState.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                android.media.session.PlaybackState s = (android.media.session.PlaybackState) p.args[0];
                if (s != null) event("state=" + s.getState() + " pos=" + s.getPosition() + " buffered=" + s.getBufferedPosition());
            }
        });
    }

    private static String cleanLabel(String s) {
        return s == null ? "" : s.replaceFirst(" · (удалён|восстановлен|замена|без цензуры)$", "");
    }

    private static void menu(android.app.Activity a) {
        android.media.MediaMetadata m = currentSong;
        String title = m == null ? "" : cleanLabel(m.getString(android.media.MediaMetadata.METADATA_KEY_TITLE));
        String artist = m == null ? "" : cleanLabel(m.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST));
        android.widget.EditText query = new android.widget.EditText(a);
        query.setHint("Исполнитель и название");
        query.setSingleLine(true);
        query.setText((artist + " " + title).trim());
        new android.app.AlertDialog.Builder(a).setTitle("F_ckCensor · текст песни").setView(query)
                .setPositiveButton("Искать на Genius", (d, w) -> {
                    String q = query.getText().toString().trim();
                    if (q.isEmpty()) return;
                    try {
                        a.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://genius.com/search?q=" + android.net.Uri.encode(q))));
                    } catch (android.content.ActivityNotFoundException e) {
                        android.widget.Toast.makeText(a, "Нет браузера", android.widget.Toast.LENGTH_SHORT).show();
                    }
                }).setNeutralButton("Настройки", (d, w) -> options(a)).setNegativeButton("Закрыть", null).show();
    }

    private static void options(android.app.Activity a) {
        String trace = (previous.isEmpty() ? "" : "Предыдущий запуск\n" + previous + "\nТекущий запуск\n") + report();
        new android.app.AlertDialog.Builder(a).setTitle("Диагностика воспроизведения")
                .setMessage(trace.isEmpty() ? "Нет событий" : trace)
                .setPositiveButton("Копировать", (d, w) -> a.getSystemService(android.content.ClipboardManager.class)
                        .setPrimaryClip(android.content.ClipData.newPlainText("Playback", trace)))
                .setNeutralButton(prefs.getBoolean("original", false) ? "Включить замены" : "Оригинал для проверки", (d,w) -> {
                    boolean original = !prefs.getBoolean("original", false);
                    prefs.edit().putBoolean("original", original).apply();
                    android.widget.Toast.makeText(a, original ? "Без замен для новых запросов. Кэш сохранён" : "Замены включены", android.widget.Toast.LENGTH_LONG).show();
                }).setNegativeButton("Закрыть", null).show();
    }

    private static void installMenu(Application app) {
        prefs = app.getSharedPreferences("fkc_playback", Context.MODE_PRIVATE);
        previous = prefs.getString("trace", "");
        android.os.HandlerThread thread = new android.os.HandlerThread("fkc-trace");
        thread.start();
        writer = new android.os.Handler(thread.getLooper());
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            public void onActivityCreated(android.app.Activity a, android.os.Bundle state) {}
            public void onActivityStarted(android.app.Activity a) {}
            public void onActivityPaused(android.app.Activity a) {}
            public void onActivityStopped(android.app.Activity a) {}
            public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle state) {}
            public void onActivityDestroyed(android.app.Activity a) {}
            public void onActivityResumed(android.app.Activity a) {
                if (!a.getPackageName().equals(YM) || a.isFinishing() || !a.isTaskRoot()) return;
                android.view.View root = a.getWindow().getDecorView();
                if (root.findViewWithTag("fkc-menu") != null) return;
                android.widget.TextView button = new android.widget.TextView(a);
                button.setTag("fkc-menu");
                button.setText("♫");
                button.setTextSize(20);
                button.setTextColor(0xffffdc40);
                button.setGravity(android.view.Gravity.CENTER);
                button.setContentDescription("Genius и диагностика");
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                bg.setColor(0xbc151515);
                button.setBackground(bg);
                int size = Math.round(40 * a.getResources().getDisplayMetrics().density);
                android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(size, size,
                        android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
                button.setOnClickListener(v -> menu(a));
                button.setOnLongClickListener(v -> { v.setTranslationY(v.getTranslationY() == 0 ? -3 * size : 0); return true; });
                a.addContentView(button, lp);
            }
        });
    }

    private static boolean started;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lp) {
        if (!YM.equals(lp.packageName)) return;
        Log.i("загружен в " + lp.processName);
        try {
            Crash.install(lp.appInfo.dataDir, lp.processName);
        } catch (Throwable t) {
            Log.e("отчёт о падении не встал", t);
        }
        // вход в аккаунт — во всех процессах: логинится :passport, читает главный
        try {
            Accounts.install(lp.appInfo.dataDir);
        } catch (Throwable t) {
            Log.e("перехват аккаунтов не встал", t);
        }
        // звук и сеть плеера — в главном процессе; в служебных (AppMetrica, passport) делать нечего
        if (!YM.equals(lp.processName)) return;
        ClassLoader cl = lp.classLoader;

        // список замен — когда у приложения появится контекст (папка для кэша)
        XposedHelpers.findAndHookMethod(Application.class, "onCreate", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                synchronized (Hook.class) {
                    if (started) return;
                    started = true;
                }
                // до onCreate ЯМ: сохранённый список читается сразу, и кэш звука чистится раньше,
                // чем ЯМ откроет свои базы. Свежий список из сети — потом, и после него ещё раз
                Context ctx = (Context) p.thisObject;
                try { installMenu((Application) ctx); watchSession(); }
                catch (Throwable t) { Log.e("диагностика недоступна", t); }
                ReplacementList.start(ctx.getCacheDir(), () -> CacheCleaner.clean(ctx));
                new Thread(() -> CacheCleaner.clean(ctx), "fkc-clean").start();
                Likes.start(ctx);
            }
        });

        try {
            hookFileInfo(cl);
        } catch (Throwable t) {
            Log.e("перехват get-file-info не встал", t);
        }
        try {
            ErrorRescue.install(cl);
        } catch (Throwable t) {
            Log.e("перехват ошибок get-file-info не встал", t);
        }
        try {
            JsonHook.install(cl);
        } catch (Throwable t) {
            Log.e("перехват ответов API не встал", t);
        }
        try {
            CacheInsertFix.install(cl);
        } catch (Throwable t) {
            Log.e("перехват вставки в кэш звука не встал", t);
        }
        try {
            hookCipher();
        } catch (Throwable t) {
            Log.e("перехват шифра не встал", t);
        }
    }

    // ---- ответ get-file-info ----

    private void hookFileInfo(ClassLoader cl) {
        // retrofit2.Response(rawResponse, body, errorBody) — имя класса Retrofit сохраняет
        Class<?> resp = XposedHelpers.findClass("retrofit2.Response", cl);
        int hooked = 0;
        for (Constructor<?> c : resp.getDeclaredConstructors()) {
            if (c.getParameterTypes().length != 3) continue;
            XposedBridge.hookMethod(c, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    Object body = p.args[1];
                    if (body == null) return;
                    String raw = String.valueOf(p.args[0]);
                    if (!raw.contains("file-info")) return;
                    if (DEBUG) Log.i("[debug] ответ " + raw + " → " + body.getClass().getName());
                    try {
                        String trackId = trackIdOf(raw);
                        if (trackId == null) return;
                        event("file-info #" + numberFor(trackId));
                        String url = ReplacementList.urlFor(trackId);
                        if (url == null) return;
                        int n = FileInfoPatcher.patch(body, url);
                        event("patched #" + numberFor(trackId) + " count=" + n);
                        if (n > 0) {
                            Log.i("заменяю трек " + trackId);
                        }
                        else if (DEBUG) Log.i("трек " + trackId + " в списке, но в ответе не нашлась информация о файле: " + body.getClass().getName());
                    } catch (Throwable t) {
                        Log.e("не получилось подменить ответ", t);
                    }
                }
            });
            hooked++;
        }
        Log.i("get-file-info: перехват стоит (" + hooked + ")");
    }

    /** trackId из адреса запроса. Ответ OkHttp печатает свой адрес в toString(): Response{…, url=…} */
    static String trackIdOf(String rawResponse) {
        if (rawResponse == null) return null;
        Matcher m = TRACK_ID.matcher(rawResponse);
        if (!m.find()) return null;
        String id = m.group(1);
        // Не присваиваем один источник нескольким трекам пакетного запроса.
        while (m.find()) if (!id.equals(m.group(1))) return null;
        return id;
    }

    // ---- прозрачная «расшифровка» для ключа подмены ----

    private void hookCipher() {
        // init(mode, key, ...) — все варианты: запоминаем шифр, если ключ наш
        XC_MethodHook onInit = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam p) {
                Object key = p.args.length > 1 ? p.args[1] : null;
                Cipher c = (Cipher) p.thisObject;
                passthrough.remove(c);
                if (p.hasThrowable() || !(key instanceof java.security.Key)) return;
                byte[] enc = ((java.security.Key) key).getEncoded();
                if (enc != null && (Arrays.equals(enc, MAGIC_HEX) || Arrays.equals(enc, MAGIC_RAW))) {
                    passthrough.put(c, Boolean.TRUE);
                }
            }
        };
        for (java.lang.reflect.Method m : Cipher.class.getDeclaredMethods()) {
            if (m.getName().equals("init") && m.getParameterTypes().length >= 2) XposedBridge.hookMethod(m, onInit);
        }

        XC_MethodHook onUpdate = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam p) {
                if (passthrough.isEmpty() || !passthrough.containsKey(p.thisObject)) return;
                p.setResult(copy(p.args));
            }
        };
        for (java.lang.reflect.Method m : Cipher.class.getDeclaredMethods()) {
            String n = m.getName();
            if (n.equals("update") || n.equals("doFinal")) {
                XposedBridge.hookMethod(m, onUpdate);
            }
        }
        Log.i("шифр: перехват стоит");
    }

    /**
     * Результат update/doFinal без шифрования. Варианты:
     * (byte[]) → byte[]; (byte[], off, len) → byte[]; (byte[], off, len, out) → int;
     * (byte[], off, len, out, outOff) → int; (ByteBuffer in, ByteBuffer out) → int.
     */
    static Object copy(Object[] a) {
        // doFinal() и doFinal(out, offset) завершают поток без входных данных.
        // В режиме подмены нет отложенных байтов.
        if (a.length == 0) return new byte[0];
        if (a.length == 2 && a[0] instanceof byte[]) return 0;
        if (a[0] instanceof java.nio.ByteBuffer) {
            java.nio.ByteBuffer in = (java.nio.ByteBuffer) a[0], out = (java.nio.ByteBuffer) a[1];
            int n = in.remaining();
            out.put(in);
            return n;
        }
        byte[] in = (byte[]) a[0];
        int off = a.length > 1 ? (Integer) a[1] : 0;
        int len = a.length > 2 ? (Integer) a[2] : in.length;
        if (a.length <= 3) return Arrays.copyOfRange(in, off, off + len);
        byte[] out = (byte[]) a[3];
        int outOff = a.length > 4 ? (Integer) a[4] : 0;
        System.arraycopy(in, off, out, outOff, len);
        return len;
    }

    private static byte[] hex(String s) {
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }
}
