package app.fckcensor.module;

import org.json.JSONArray;
import org.json.JSONObject;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** On-demand plain text only. Never opens a browser, runs page scripts or loads page resources. */
final class Genius {
    private static final ThreadPoolExecutor worker = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2), r -> new Thread(r, "fkc-lyrics"), new ThreadPoolExecutor.DiscardOldestPolicy());
    private static String lastKey, lastText;
    private static long retryAt;

    static void load(String artist, String title, Consumer<String> callback) {
        if (artist.length() > 200 || title.length() > 200) return;
        worker.execute(() -> {
            String key = artist + "\n" + title;
            if (!key.equals(lastKey) || (lastText == null && System.nanoTime() >= retryAt)) {
                lastKey = key;
                lastText = null;
                try {
                    String q = URLEncoder.encode(artist + " " + title, "UTF-8");
                    String url = match(get("https://genius.com/api/search/multi?q=" + q, 512000), artist, title);
                    if (url != null) lastText = parse(get(url, 3000000));
                } catch (Exception | LinkageError ignored) {
                    // No match, offline or provider unavailable: retain the native empty state.
                }
                retryAt = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);
            }
            callback.accept(lastText);
        });
    }

    private static String get(String address, int limit) throws IOException {
        URL url = new URL(address);
        if (!"https".equals(url.getProtocol()) || !"genius.com".equals(url.getHost())
                || url.getUserInfo() != null || url.getPort() != -1) throw new IOException();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", "FckCensorAndroid/0.2 (lyrics)");
            if (conn.getResponseCode() != 200) throw new IOException();
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                for (int n; (n = in.read(buf)) != -1;) {
                    if (out.size() + n > limit || System.nanoTime() > until) throw new IOException();
                    out.write(buf, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally { conn.disconnect(); }
    }

    static String normalize(String s) {
        return s.toLowerCase(Locale.ROOT).replace('ё','е').replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    static String match(String json, String artist, String title) throws Exception {
        String a = normalize(artist), t = normalize(title), found = null;
        if (a.isEmpty() || t.isEmpty()) return null;
        JSONArray sections = new JSONObject(json).getJSONObject("response").getJSONArray("sections");
        for (int i = 0; i < sections.length(); i++) {
            JSONArray hits = sections.getJSONObject(i).optJSONArray("hits");
            for (int j = 0; hits != null && j < hits.length(); j++) {
                JSONObject hit = hits.getJSONObject(j);
                if (!"song".equals(hit.optString("type"))) continue;
                JSONObject song = hit.getJSONObject("result");
                JSONObject primary = song.optJSONObject("primary_artist");
                if (!t.equals(normalize(song.optString("title"))) || primary == null
                        || !a.equals(normalize(primary.optString("name")))) continue;
                String url = song.optString("url");
                if (!url.matches("https://genius[.]com/[^/?#]+-lyrics")) continue;
                if (found != null && !found.equals(url)) return null;
                found = url;
            }
        }
        return found;
    }

    static String parse(String html) {
        StringBuilder text = new StringBuilder();
        for (Element block : Jsoup.parse(html).select("div[data-lyrics-container=true]")) {
            block.select("script,style,button,svg,noscript,[hidden],[aria-hidden=true]").remove();
            String part = block.wholeText().trim();
            if (part.isEmpty()) continue;
            if (text.length() != 0) text.append('\n');
            text.append(part);
            if (text.length() > 32000) return null;
        }
        return text.length() == 0 ? null : text.toString();
    }
}
