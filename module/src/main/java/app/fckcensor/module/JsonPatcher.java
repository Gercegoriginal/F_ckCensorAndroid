package app.fckcensor.module;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Iterator;

/**
 * Подмена метаданных в ответах API Яндекс Музыки — перенос walk/applyTrack/applyAlbum/applyArtist
 * из assets/inject.js программы для ПК. Ответ — JSON до того, как его разберёт ЯМ.
 *
 * Трек, альбом и исполнитель узнаются по полям (isTrackDto/isAlbumDto/isArtistDto), а не по адресу
 * запроса: так подмена работает в любом ответе — альбоме, плейлисте, поиске, очереди, «Моей волне».
 *
 * Этап 1: трек с заменой из базы становится доступным (звук подставит перехват get-file-info);
 * названия, обложки и исполнители из базы; удалённый альбом из базы — вместо заглушки not-found;
 * сингл берёт название и обложку своего трека; дисклеймер РКН у таких треков убирается.
 */
final class JsonPatcher {
    static final String RKN_DISCLAIMER = "65256e7f0ec8594f3459e3fa";

    private JsonPatcher() {}

    /** Быстрая проверка по тексту: есть ли в ответе что-то, похожее на треки или альбомы */
    static boolean interesting(String body) {
        return body.length() > 2 && (body.contains("\"durationMs\"") || body.contains("\"albums\"")
                || body.contains("\"trackCount\"") || body.contains("\"volumes\"") || body.contains("not-found"));
    }

    /** Подменённый JSON или null, если менять нечего. url — адрес запроса (может быть null). */
    static String patch(String body, String url) throws Exception {
        Meta m = Meta.get();
        Object root = new JSONTokener(body).nextValue();
        if (!(root instanceof JSONObject) && !(root instanceof JSONArray)) return null;
        int[] changed = {0};
        // вставки в профиль исполнителя — по адресу; потом общий обход, он подменит и вставленное
        if (ArtistPatcher.route(url, root, m)) changed[0]++;
        String path = ArtistPatcher.pathOf(url);
        if (path != null && path.equals("collection/sync") && root instanceof JSONObject) {
            JSONObject r = ((JSONObject) root).optJSONObject("result");
            if (Likes.mergeSync(r != null ? r : (JSONObject) root)) changed[0]++;
        }
        if (path != null && path.startsWith("search") && Search.merge(url, root, m)) changed[0]++;
        walk(root, 0, m, changed);
        return changed[0] > 0 ? root.toString() : null;
    }

    private static void walk(Object v, int depth, Meta m, int[] changed) {
        if (depth > 14) return;
        if (v instanceof JSONArray) {
            JSONArray a = (JSONArray) v;
            for (int i = 0; i < a.length(); i++) walk(a.opt(i), depth + 1, m, changed);
            return;
        }
        if (!(v instanceof JSONObject)) return;
        JSONObject o = (JSONObject) v;
        if (o.has("id") && !o.isNull("id")) {
            try {
                if (isTrackDto(o)) changed[0] += applyTrack(o, m) ? 1 : 0;
                else if (isAlbumDto(o) || isGoneAlbum(o, m)) changed[0] += applyAlbum(o, m) ? 1 : 0;
                else if (isArtistDto(o)) changed[0] += applyArtist(o, m) ? 1 : 0;
            } catch (Exception e) {
                Log.e("подмена метаданных", e);
            }
        }
        for (Iterator<String> it = o.keys(); it.hasNext(); ) {
            Object x = o.opt(it.next());
            if (x instanceof JSONObject || x instanceof JSONArray) walk(x, depth + 1, m, changed);
        }
    }

    // ---- распознавание (как в inject.js) ----

    static boolean isTrackDto(JSONObject o) {
        return o.has("title") && (o.optJSONArray("albums") != null || o.has("durationMs") || o.has("trackSource") || o.has("storageDir"));
    }

    static boolean isAlbumDto(JSONObject o) {
        return o.has("title") && (o.has("trackCount") || o.has("volumes") || o.has("albumType") || o.has("metaType"));
    }

    static boolean isArtistDto(JSONObject o) {
        return o.has("name") && !o.has("title") && (o.has("various") || o.has("composer") || o.has("cover") || o.has("genres") || o.has("counts"));
    }

    /** Заглушка удалённого альбома { id, error: "not-found" } — если альбом есть в базе */
    private static boolean isGoneAlbum(JSONObject o, Meta m) {
        return o.has("error") && !o.has("title") && m.albums.containsKey(idOf(o));
    }

    static String idOf(Object x) {
        Object id = x instanceof JSONObject ? ((JSONObject) x).opt("id") : x;
        String s = String.valueOf(id);
        int c = s.indexOf(':');
        return c >= 0 ? s.substring(0, c) : s;
    }

    // ---- трек ----

    private static boolean mark(JSONObject o, String field, String label) throws Exception {
        String value = o.optString(field, "");
        if (value.isEmpty() || value.endsWith(" · удалён") || value.endsWith(" · замена")
                || value.endsWith(" · без цензуры") || value.endsWith(" · восстановлен")) return false;
        o.put(field, value + " · " + label);
        return true;
    }

    private static boolean applyTrack(JSONObject t, Meta m) throws Exception {
        String id = idOf(t);
        JSONObject s = withoutMeta(m.tracks.get(id));
        boolean unblock = ReplacementList.urlFor(id) != null;
        boolean gone = "not-found".equals(t.optString("error")) || t.optBoolean("deleted");
        boolean unavailable = !t.optBoolean("available", true) || t.has("error");
        if (s.optLong("durationMs") <= 0) s.remove("durationMs");
        boolean changed = false;
        if (s.length() > 0 || unblock) {
            if (s.has("coverUri") && !s.has("ogImage")) s.put("ogImage", s.get("coverUri"));
            changed |= assign(t, s);
        }
        if (unblock && (t.optBoolean("available", true) == false || t.has("error"))) {
            // недоступный трек с заменой — делаем доступным, звук подставит перехват get-file-info
            t.put("available", true);
            t.remove("error");
            changed = true;
            Log.i("трек " + id + " удалён в ЯМ — делаю доступным");
        }
        JSONArray artists = t.optJSONArray("artists");
        for (int i = 0; artists != null && i < artists.length(); i++) {
            JSONObject a = artists.optJSONObject(i);
            if (a != null) changed |= applyArtist(a, m);
        }

        JSONArray albums = t.optJSONArray("albums");
        String movedTo = m.trackAlbums.get(id);
        JSONArray sAlbums = s.optJSONArray("albums");
        if (albums != null && albums.length() > 0) {
            // трек вставлен базой в трек-лист другого альбома — ссылка «альбом трека» ведёт туда
            if (movedTo != null && (sAlbums == null || sAlbums.length() == 0) && !containsId(albums, movedTo)) {
                JSONObject as = albumSpoof(movedTo, m);
                JSONObject a = new JSONObject().put("title", "").put("available", true);
                if (as != null) assign(a, as);
                a.put("id", Long.parseLong(movedTo));
                int[] pos = trackPositionIn(movedTo, id, m);
                if (pos != null) a.put("trackPosition", new JSONObject().put("volume", pos[0]).put("index", pos[1]));
                albums = new JSONArray().put(a);
                t.put("albums", albums);
                changed = true;
            }
            boolean spoofedAlbum = sAlbums != null && sAlbums.length() > 0;
            for (int i = 0; i < albums.length(); i++) {
                JSONObject a = albums.optJSONObject(i);
                if (a != null && applyAlbum(a, m)) {
                    spoofedAlbum = true;
                    changed = true;
                }
            }
            if (spoofedAlbum) {
                for (int i = 0; i < albums.length(); i++) {
                    JSONObject a = albums.optJSONObject(i);
                    if (a == null) continue;
                    String uri = a.optJSONObject("cover") != null ? a.optJSONObject("cover").optString("uri", "") : "";
                    if (uri.isEmpty()) uri = a.optString("coverUri", a.optString("ogImage", ""));
                    if (!s.has("coverUri") && !s.has("ogImage") && !uri.isEmpty()) {
                        t.put("coverUri", uri);
                        t.put("ogImage", uri);
                    }
                    JSONObject fc = fcOf(m.albums.get(idOf(a)));
                    if (!s.has("artists") && a.has("artists") && fc.optBoolean("replaceArtistsInAlbumVolumes")) {
                        t.put("artists", a.get("artists"));
                    }
                }
            }
        } else if (movedTo != null) {
            // у удалённых треков альбомов нет — подставляем альбом из базы, если трек в нём есть
            JSONObject as = albumSpoof(movedTo, m);
            JSONObject a = new JSONObject().put("id", Long.parseLong(movedTo)).put("title", "").put("available", true);
            if (as != null) assign(a, as);
            a.put("id", Long.parseLong(movedTo));
            t.put("albums", new JSONArray().put(a));
            if (t.optString("coverUri", "").isEmpty() && as != null && as.has("coverUri")) {
                t.put("coverUri", as.get("coverUri"));
                t.put("ogImage", as.get("coverUri"));
            }
            changed = true;
        }

        if ((s.length() > 0 || unblock) && t.optBoolean("available", false)) {
            JSONArray d = t.optJSONArray("disclaimers");
            if (d != null) {
                JSONArray keep = new JSONArray();
                for (int i = 0; i < d.length(); i++) if (!String.valueOf(d.opt(i)).contains(RKN_DISCLAIMER)) keep.put(d.opt(i));
                if (keep.length() != d.length()) {
                    t.put("disclaimers", keep);
                    changed = true;
                }
            }
        }
        if (unblock || gone) {
            String label = gone ? "удалён" : unavailable ? "восстановлен" :
                    fcOf(m.tracks.get(id)).optBoolean("uncensored") ? "без цензуры" : "замена";
            changed |= mark(t, "title", label);
        }
        return changed;
    }

    private static boolean containsId(JSONArray list, String id) {
        for (int i = 0; i < list.length(); i++) if (id.equals(idOf(list.opt(i)))) return true;
        return false;
    }

    private static int[] trackPositionIn(String albumId, String trackId, Meta m) {
        JSONObject album = m.albums.get(albumId);
        JSONArray vols = album == null ? null : album.optJSONArray("volumes");
        for (int v = 0; vols != null && v < vols.length(); v++) {
            JSONArray vol = vols.optJSONArray(v);
            for (int i = 0; vol != null && i < vol.length(); i++) {
                if (trackId.equals(idOf(vol.opt(i)))) return new int[]{v + 1, i + 1};
            }
        }
        return null;
    }

    // ---- альбом ----

    /** Запись альбома из базы, готовая к наложению (albumSpoof в inject.js): без трек-листа, со счётчиками */
    static JSONObject albumSpoof(String id, Meta m) throws Exception {
        JSONObject a = withoutMeta(m.albums.get(id));
        if (a.length() == 0) return null;
        JSONArray vols = a.optJSONArray("volumes");
        if (vols != null) {
            int n = 0;
            for (int v = 0; v < vols.length(); v++) {
                JSONArray vol = vols.optJSONArray(v);
                n += vol == null ? 0 : vol.length();
            }
            a.put("trackCount", n);
            a.put("type", n > 1 ? "album" : "single");
        }
        a.remove("volumes");
        // год из даты выхода и наоборот — клиент показывает год
        String rd = a.optString("releaseDate", "");
        if (!a.has("year") && rd.length() >= 4 && rd.substring(0, 4).matches("[0-9]{4}")) a.put("year", Integer.parseInt(rd.substring(0, 4)));
        else if (rd.isEmpty() && a.has("year")) a.put("releaseDate", a.optInt("year") + "-01-01T12:00:00.000Z");
        if (a.has("coverUri")) {
            if (!a.has("ogImage")) a.put("ogImage", a.get("coverUri"));
            if (!a.has("cover")) a.put("cover", new JSONObject().put("uri", a.get("coverUri")));
        }
        return a.length() == 0 ? null : a;
    }

    /** Трек, полученный из API: подмена из базы (доступность, название, обложка) */
    static void applyTrackObject(JSONObject t, Meta m) throws Exception {
        applyTrack(t, m);
    }

    /** Альбом, полученный для вставки: подмена из базы (и оживление удалённого) */
    static void applyAlbumObject(JSONObject a, Meta m) throws Exception {
        applyAlbum(a, m);
    }

    private static boolean applyAlbum(JSONObject a, Meta m) throws Exception {
        String id = idOf(a);
        JSONObject s = albumSpoof(id, m);
        boolean changed = false;
        boolean revived = s != null && a.has("error");
        if (revived) {
            reviveAlbum(a, id, m);
            changed = true;
        }
        if (s != null) changed |= assign(a, s);
        // трек-лист из базы — в ответе альбома (with-tracks: в нём volumes или pager)
        if ((a.has("volumes") || (revived && a.has("pager"))) && applyAlbumVolumes(a, id, m, revived)) changed = true;
        // сингл: название, обложка и исполнители — из подмены его единственного трека
        JSONArray vols = a.optJSONArray("volumes");
        if (vols != null && vols.length() == 1 && vols.optJSONArray(0) != null && vols.optJSONArray(0).length() == 1) {
            JSONObject ts = m.tracks.get(idOf(vols.optJSONArray(0).opt(0)));
            if (ts != null) {
                for (String k : new String[]{"coverUri", "title", "artists"}) {
                    if (ts.has(k)) {
                        a.put(k, copy(ts.get(k)));
                        changed = true;
                    }
                }
            }
        }
        JSONArray artists = a.optJSONArray("artists");
        for (int i = 0; artists != null && i < artists.length(); i++) {
            JSONObject x = artists.optJSONObject(i);
            if (x != null) changed |= applyArtist(x, m);
        }
        if (revived || s != null && s.has("title")) {
            changed |= mark(a, "title", revived ? "восстановлен" : "замена");
        }
        return changed;
    }

    /**
     * Трек-лист альбома из базы (applyAlbumVolumes в inject.js). В ответе with-tracks треки — целые
     * объекты: недостающие настоящие берём из API, свои треки базы собираем сами (customTrackDto).
     * В «бедном» ответе — только { id }.
     */
    private static boolean applyAlbumVolumes(JSONObject data, String albumId, Meta m, boolean forceRich) throws Exception {
        JSONObject raw = m.albums.get(albumId);
        JSONArray vols = raw == null ? null : raw.optJSONArray("volumes");
        if (vols == null) return false;
        java.util.List<java.util.List<String>> ids = new java.util.ArrayList<>();
        java.util.List<String> all = new java.util.ArrayList<>();
        for (int v = 0; v < vols.length(); v++) {
            java.util.List<String> vol = new java.util.ArrayList<>();
            JSONArray src = vols.optJSONArray(v);
            for (int i = 0; src != null && i < src.length(); i++) vol.add(idOf(src.opt(i)));
            ids.add(vol);
            all.addAll(vol);
        }
        JSONArray have = data.optJSONArray("volumes");
        boolean rich = forceRich;
        java.util.Map<String, JSONObject> byId = new java.util.HashMap<>();
        for (int v = 0; have != null && v < have.length(); v++) {
            JSONArray vol = have.optJSONArray(v);
            for (int i = 0; vol != null && i < vol.length(); i++) {
                JSONObject t = vol.optJSONObject(i);
                if (t == null) continue;
                if (t.has("title")) rich = true;
                byId.put(idOf(t), t);
            }
        }
        JSONArray out = new JSONArray();
        if (rich) {
            java.util.List<String> missing = new java.util.ArrayList<>();
            for (String id : all) {
                if (byId.containsKey(id)) continue;
                JSONObject custom = customTrackDto(id, m);
                if (custom != null) byId.put(id, custom);
                else missing.add(id);
            }
            if (!missing.isEmpty()) byId.putAll(TrackApi.fetch(missing));
            for (String id : all) if (!byId.containsKey(id)) {
                Log.i("альбом " + albumId + ": нет данных трека " + id + " — трек-лист оставляю как был");
                return false;
            }
            for (java.util.List<String> vol : ids) {
                JSONArray o = new JSONArray();
                for (String id : vol) o.put(byId.get(id));
                out.put(o);
            }
        } else {
            for (java.util.List<String> vol : ids) {
                JSONArray o = new JSONArray();
                for (String id : vol) o.put(new JSONObject().put("id", id.matches("[0-9]+") ? (Object) Long.parseLong(id) : id));
                out.put(o);
            }
        }
        data.put("volumes", out);
        data.put("trackCount", all.size());
        JSONObject pager = data.optJSONObject("pager");
        if (pager != null) {
            pager.put("page", 0);
            pager.put("perPage", Math.max(pager.optInt("perPage", 0), all.size()));
            pager.put("total", all.size());
        }
        return true;
    }

    // ---- свои треки базы (созданы в админке, в Яндекс Музыке их нет) ----
    // id 600000001000000…600000001999999 — как BASE_CUSTOM_BASE в inject.js
    static final long CUSTOM_BASE = 600000000000000L, CUSTOM_LIMIT = 1000000L;

    static boolean isCustomId(String id) {
        try {
            long n = Long.parseLong(id);
            return n >= CUSTOM_BASE && n < CUSTOM_BASE + 2 * CUSTOM_LIMIT;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Объект своего трека в том виде, в каком его отдаёт API (customTrackDto в inject.js) */
    static JSONObject customTrackDto(String id, Meta m) throws Exception {
        if (!isCustomId(id) || ReplacementList.urlFor(id) == null) return null;
        JSONObject t = m.tracks.get(id);
        if (t == null) t = new JSONObject();
        String albumId = m.trackAlbums.get(id);
        JSONObject al = albumId == null ? null : m.albums.get(albumId);
        if (al == null) al = new JSONObject();
        JSONArray ta = albumId == null ? null : m.trackArtistsOf.get(albumId);
        String cover = al.optString("coverUri", "");
        JSONArray albumArtists = al.optJSONArray("artists") != null ? al.optJSONArray("artists") : ta != null ? ta : new JSONArray();
        JSONArray artists = t.optJSONArray("artists") != null ? t.optJSONArray("artists") : albumArtists;
        int[] pos = albumId == null ? null : trackPositionIn(albumId, id, m);
        JSONObject album = new JSONObject()
                .put("id", albumId == null ? 0 : Long.parseLong(albumId))
                .put("title", al.optString("title", ""))
                .put("type", "album").put("metaType", "music")
                .put("coverUri", cover).put("ogImage", cover)
                .put("artists", copy(albumArtists)).put("labels", new JSONArray())
                .put("available", true).put("availableForPremiumUsers", true)
                .put("trackPosition", new JSONObject().put("volume", pos == null ? 1 : pos[0]).put("index", pos == null ? 1 : pos[1]));
        return new JSONObject()
                .put("id", id).put("realId", id)
                .put("title", t.optString("title", "Без названия"))
                .put("available", true).put("availableForPremiumUsers", true)
                .put("availableFullWithoutPermission", true).put("availableForOptions", new JSONArray())
                .put("disclaimers", new JSONArray()).put("storageDir", "")
                .put("durationMs", t.optLong("durationMs", 0)).put("fileSize", 0)
                .put("artists", copy(artists)).put("albums", new JSONArray().put(album))
                .put("coverUri", cover).put("ogImage", cover)
                .put("lyricsAvailable", false)
                .put("type", "music").put("rememberPosition", false)
                .put("trackSharingFlag", "COVER_ONLY").put("trackSource", "OWN");
    }

    /** Удалённый альбом из базы: из заглушки { id, error } — обычный альбом (reviveAlbum в inject.js) */
    private static void reviveAlbum(JSONObject a, String id, Meta m) throws Exception {
        a.remove("error");
        JSONObject wave = a.optJSONObject("customWave");
        if (!a.has("title") && wave != null && wave.has("title")) a.put("title", wave.get("title"));
        JSONArray ta = m.trackArtistsOf.get(id);
        JSONArray own = a.optJSONArray("artists");
        if ((own == null || own.length() == 0) && ta != null) a.put("artists", copy(ta));
        putIfAbsent(a, "title", "Без названия");
        putIfAbsent(a, "type", "album");
        putIfAbsent(a, "metaType", "music");
        putIfAbsent(a, "availableForPremiumUsers", true);
        putIfAbsent(a, "availableForMobile", true);
        putIfAbsent(a, "availablePartially", false);
        putIfAbsent(a, "labels", new JSONArray());
        putIfAbsent(a, "genre", "");
        putIfAbsent(a, "artists", new JSONArray());
        putIfAbsent(a, "trackCount", 0);
        putIfAbsent(a, "likesCount", 0);
        putIfAbsent(a, "recent", false);
        putIfAbsent(a, "veryImportant", false);
        putIfAbsent(a, "bests", new JSONArray());
        putIfAbsent(a, "disclaimers", new JSONArray());
        putIfAbsent(a, "sortOrder", "asc");
        a.put("available", true);
    }

    // ---- исполнитель ----

    private static boolean applyArtist(JSONObject a, Meta m) throws Exception {
        JSONObject s = withoutMeta(m.artists.get(idOf(a)));
        boolean gone = a.optBoolean("deleted") || "not-found".equals(a.optString("error"));
        boolean changed = s.length() > 0 && assign(a, s);
        if (gone || s.has("name")) changed |= mark(a, "name", gone ? "удалён" : "замена");
        return changed;
    }

    // ---- JSON ----

    private static JSONObject fcOf(JSONObject raw) {
        JSONObject fc = raw == null ? null : raw.optJSONObject("__fckCensor");
        return fc == null ? new JSONObject() : fc;
    }

    /** Копия записи без служебного __fckCensor */
    private static JSONObject withoutMeta(JSONObject o) {
        if (o == null) return new JSONObject();
        try {
            JSONObject r = (JSONObject) copy(o);
            r.remove("__fckCensor");
            return r;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Object.assign(target, src) с копиями значений; true — что-то поменялось */
    private static boolean assign(JSONObject target, JSONObject src) throws Exception {
        boolean changed = false;
        for (Iterator<String> it = src.keys(); it.hasNext(); ) {
            String k = it.next();
            Object v = src.get(k);
            Object old = target.opt(k);
            if (old != null && String.valueOf(old).equals(String.valueOf(v))) continue;
            target.put(k, copy(v));
            changed = true;
        }
        return changed;
    }

    private static void putIfAbsent(JSONObject o, String k, Object v) throws Exception {
        if (!o.has(k)) o.put(k, v);
    }

    static Object copy(Object v) throws Exception {
        if (v instanceof JSONObject) return new JSONObject(v.toString());
        if (v instanceof JSONArray) return new JSONArray(v.toString());
        return v;
    }
}
