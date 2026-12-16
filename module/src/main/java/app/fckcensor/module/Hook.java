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
                ReplacementList.start(ctx.getCacheDir(), () -> CacheCleaner.clean(ctx));
                CacheCleaner.clean(ctx);
                Metrics.start(ctx);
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
                        String url = ReplacementList.urlFor(trackId);
                        if (url == null) return;
                        int n = FileInfoPatcher.patch(body, url);
                        if (n > 0) {
                            Log.i("заменяю трек " + trackId + " -> " + url);
                            Metrics.countPlay(trackId);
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
