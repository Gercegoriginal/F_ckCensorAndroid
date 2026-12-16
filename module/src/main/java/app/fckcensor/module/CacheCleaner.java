package app.fckcensor.module;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Кэш звука ЯМ: таблица tracks_cache в userDb_<uid> хранит ответ get-file-info каждого трека —
 * адрес, ключ, срок годности. Пока запись жива, ЯМ сервер не спрашивает и играет из кэша.
 * Для треков из списка замен убираем записи с версией Яндекса (или с нашим устаревшим адресом):
 * ЯМ спросит заново, и ответ подменим. Список-зеркало tracks_cache_mirror (ymusic.sqlite_<uid>)
 * чистим по тем же трекам.
 *
 * Не трогаем офлайн-записи и неизвестные типы кэша.
 */
final class CacheCleaner {
    private CacheCleaner() {}

    static synchronized void clean(Context ctx) {
        File dir = ctx.getDatabasePath("x").getParentFile();
        String[] names = dir == null ? null : dir.list();
        if (names == null || ReplacementList.size() == 0) return;
        for (String n : names) {
            if (!n.startsWith("userDb_") || !n.substring(7).matches("[0-9]+")) continue;
            List<String> removed = cleanCache(new File(dir, n));
            if (removed.isEmpty()) continue;
            Log.i("кэш: убрал " + removed.size() + " треков с версией без замены: " + removed);
            File mirror = new File(dir, "ymusic.sqlite_" + n.substring(7));
            if (mirror.isFile()) cleanMirror(mirror, removed);
        }
    }

    private static List<String> cleanCache(File file) {
        List<String> stale = new ArrayList<>();
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READWRITE);
            if (!hasTable(db, "tracks_cache")) return stale;
            boolean hasType = hasColumn(db, "tracks_cache", "cache_type");
            if (!hasType) return stale;
            try (Cursor c = db.rawQuery("SELECT track_id, uri" + (hasType ? ", cache_type" : "") + " FROM tracks_cache", null)) {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    String want = ReplacementList.urlFor(id);
                    if (want == null) continue;
                    String uri = c.getString(1);
                    String type = hasType ? c.getString(2) : null;
                    // запись наша и адрес актуальный — оставляем
                    if (uri != null && uri.contains(Hook.MAGIC_KEY) && uri.contains("\"" + want + "\"")) continue;
                    if ("Temp".equals(type) || "Auto".equals(type)) stale.add(id);
                }
            }
            final SQLiteDatabase cache = db;
            stale.removeIf(id -> cache.delete("tracks_cache",
                    "track_id = ? AND cache_type IN ('Temp','Auto') AND NOT EXISTS "
                    + "(SELECT 1 FROM tracks_cache WHERE track_id = ? AND (cache_type IS NULL OR cache_type NOT IN ('Temp','Auto')))",
                    new String[]{id, id}) == 0);
        } catch (Throwable t) {
            Log.e("кэш: не получилось почистить " + file.getName(), t);
        } finally {
            if (db != null) db.close();
        }
        return stale;
    }

    private static void cleanMirror(File file, List<String> ids) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(file.getPath(), null, SQLiteDatabase.OPEN_READWRITE);
            if (!hasTable(db, "tracks_cache_mirror")) return;
            for (String id : ids) db.delete("tracks_cache_mirror", "track_id = ?", new String[]{id});
        } catch (Throwable t) {
            Log.e("кэш: не получилось почистить " + file.getName(), t);
        } finally {
            if (db != null) db.close();
        }
    }

    private static boolean hasTable(SQLiteDatabase db, String table) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", new String[]{table})) {
            return c.moveToFirst();
        }
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String col) {
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) if (col.equals(c.getString(1))) return true;
        }
        return false;
    }
}
