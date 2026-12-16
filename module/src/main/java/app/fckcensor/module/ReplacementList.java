package app.fckcensor.module;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Список замен list_v2.json — тот же, что у F_ckCensor для ПК. Разбор повторяет parseListV2
 * из assets/inject.js: хранилища более поздних источников проверяются первыми, внутри
 * хранилища явная запись в tracks важнее trackIds.
 */
final class ReplacementList {
    static final String LIST_URL = "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json";
    /** Версия формата, которую понимаем: источники помечены supportedVersions относительно неё */
    static final String COMPAT_VERSION = "2.0.0";
    static final long SYNC_MS = 10 * 60 * 1000;

    private static volatile Map<String, String> urls = Collections.emptyMap();
    private static volatile long loadedAt = 0;

    private ReplacementList() {}

    /** Адрес замены для трека или null. */
    static String urlFor(String trackId) {
        return trackId == null || Hook.originalOnly() ? null : urls.get(trackId);
    }

    static int size() {
        return urls.size();
    }

    /** Сначала — сохранённая копия (сеть может быть недоступна), потом — свежая из сети. */
    static void start(File cacheDir, Runnable onNetworkUpdate) {
        File cache = new File(cacheDir, "fkc_list_v2.json");
        try {
            if (cache.isFile()) {
                apply(new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8), "кэш");
            }
        } catch (Throwable t) {
            Log.e("кэш списка не прочитан", t);
        }
        Thread th = new Thread(() -> {
            while (true) {
                try {
                    String body = download(LIST_URL);
                    apply(body, "сеть");
                    if (onNetworkUpdate != null) onNetworkUpdate.run();
                    try (FileOutputStream out = new FileOutputStream(cache)) {
                        out.write(body.getBytes(StandardCharsets.UTF_8));
                    }
                } catch (Throwable t) {
                    Log.e("список замен не загрузился", t);
                }
                try {
                    Thread.sleep(SYNC_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "fkc-list");
        th.setDaemon(true);
        th.start();
    }

    private static String download(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", "F_ckCensor-Android");
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) buf.write(b, 0, n);
            return buf.toString("UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static void apply(String body, String from) throws Exception {
        JSONObject json = new JSONObject(body);
        Map<String, String> next = parse(json);
        Meta meta = Meta.parse(json);
        urls = Collections.unmodifiableMap(next);
        Meta.set(meta);
        Search.rebuild(); // индекс поиска по базе — в фоне
        loadedAt = System.currentTimeMillis();
        Log.i("список замен (" + from + "): " + next.size() + " треков, подмен названий и обложек: "
                + meta.tracks.size() + " треков, " + meta.albums.size() + " альбомов");
    }

    static Map<String, String> parse(JSONObject json) {
        List<JSONObject> storages = new ArrayList<>();
        JSONArray sources = json.optJSONArray("sources");
        for (int i = 0; sources != null && i < sources.length(); i++) {
            JSONObject src = sources.optJSONObject(i);
            if (src == null || !supported(src.opt("supportedVersions"))) continue;
            JSONArray st = src.optJSONArray("tracksStorages");
            if (st == null) continue;
            // хранилища более позднего источника — в начало
            List<JSONObject> mine = new ArrayList<>();
            for (int k = 0; k < st.length(); k++) {
                JSONObject o = st.optJSONObject(k);
                if (o != null) mine.add(o);
            }
            storages.addAll(0, mine);
        }
        Map<String, String> result = new HashMap<>();
        for (JSONObject storage : storages) {
            String template = storage.optString("urlTemplate", "");
            JSONObject tracks = storage.optJSONObject("tracks");
            if (tracks != null) {
                for (java.util.Iterator<String> it = tracks.keys(); it.hasNext(); ) {
                    String id = it.next();
                    if (result.containsKey(id)) continue;
                    Object v = tracks.opt(id);
                    String url;
                    if (v instanceof JSONObject) {
                        JSONObject o = (JSONObject) v;
                        url = fromTemplate(template, o.opt("url"));
                        if (url != null) url = withV(url, o.opt("v"));
                    } else {
                        url = fromTemplate(template, v);
                    }
                    if (url != null && !url.isEmpty()) result.put(id, httpsify(url));
                }
            }
            if (template.isEmpty()) continue;
            JSONArray ids = storage.optJSONArray("trackIds");
            for (int k = 0; ids != null && k < ids.length(); k++) {
                Object item = ids.opt(k);
                String id;
                Object ver = null;
                if (item instanceof JSONObject) {
                    id = String.valueOf(((JSONObject) item).opt("id"));
                    ver = ((JSONObject) item).opt("v");
                } else {
                    id = String.valueOf(item);
                }
                if (result.containsKey(id)) continue;
                result.put(id, httpsify(withV(template.replace("%%", id), ver)));
            }
        }
        return result;
    }

    private static String fromTemplate(String template, Object raw) {
        if (raw instanceof Number || (raw instanceof String && !((String) raw).contains("://"))) {
            if (template.isEmpty()) return null;
            String s = raw instanceof Number ? String.valueOf(((Number) raw).longValue()) : (String) raw;
            return template.replace("%%", s);
        }
        return raw instanceof String ? (String) raw : null;
    }

    private static String withV(String url, Object v) {
        if (v == null || v == JSONObject.NULL || String.valueOf(v).isEmpty()) return url;
        return url + (url.contains("?") ? "&" : "?") + "v=" + java.net.URLEncoder.encode(String.valueOf(v));
    }

    private static String httpsify(String url) {
        return url.contains("://") ? url : "https://" + url;
    }

    // ---- supportedVersions: те же правила, что в inject.js ----
    static boolean supported(Object sv) {
        if (sv == null || sv == JSONObject.NULL) return true;
        List<String> cs = new ArrayList<>();
        if (sv instanceof JSONArray) {
            for (int i = 0; i < ((JSONArray) sv).length(); i++) cs.add(((JSONArray) sv).optString(i));
        } else {
            Collections.addAll(cs, String.valueOf(sv).split("&"));
        }
        for (String c : cs) if (!satisfies(COMPAT_VERSION, c.trim())) return false;
        return true;
    }

    private static final java.util.regex.Pattern CONSTRAINT =
            java.util.regex.Pattern.compile("^(>=|<=|!=|[><=^~])?\\s*(\\d+(?:\\.\\d+)*)$");

    /** Та же семантика, что у versionSatisfies в inject.js. */
    static boolean satisfies(String actual, String constraint) {
        java.util.regex.Matcher m = CONSTRAINT.matcher(constraint.trim());
        boolean ok = m.matches();
        String op = ok && m.group(1) != null ? m.group(1) : ">=";
        String version = ok ? m.group(2) : "0.0.0";
        int cmp = compare(actual, version);
        switch (op) {
            case ">": return cmp > 0;
            case ">=": return cmp >= 0;
            case "<": return cmp < 0;
            case "<=": return cmp <= 0;
            case "=": return cmp == 0;
            case "!=": return cmp != 0;
            case "^":
            case "~": {
                if (cmp < 0) return false;
                String[] parts = version.split("\\.");
                int major = toInt(parts[0]), minor = parts.length > 1 ? toInt(parts[1]) : 0, patch = parts.length > 2 ? toInt(parts[2]) : 0;
                String upper;
                if (op.equals("^")) {
                    if (major > 0 || parts.length == 1) upper = (major + 1) + ".0.0";
                    else if (minor > 0 || parts.length == 2) upper = "0." + (minor + 1) + ".0";
                    else upper = "0.0." + (patch + 1);
                } else {
                    upper = parts.length == 1 ? (major + 1) + ".0.0" : major + "." + (minor + 1) + ".0";
                }
                return compare(actual, upper) < 0;
            }
            default: return false;
        }
    }

    static int compare(String a, String b) {
        String[] pa = a.split("\\."), pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int na = i < pa.length ? toInt(pa[i]) : 0, nb = i < pb.length ? toInt(pb[i]) : 0;
            if (na != nb) return na < nb ? -1 : 1;
        }
        return 0;
    }

    private static int toInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
