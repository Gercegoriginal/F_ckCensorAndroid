package app.fckcensor.module;

import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.View;
import android.widget.TextView;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.WeakHashMap;
import org.json.JSONObject;

/** Display-only markers. Never write status strings to the track, clipboard or media session. */
final class PlayerUi {
    static final int DELETED = 0xfff45b66, RESTORED = 0xffad83ff,
            REPLACED = 0xff4aa8ff, UNCENSORED = 0xff27cf83;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final LruCache<String, Entry> labels = new LruCache<>(6000);
    private static final LruCache<String, Boolean> nativeText = new LruCache<>(6000);
    private static final WeakHashMap<TextView, Slot> slots = new WeakHashMap<>();
    private static volatile Song current;
    private static final WeakHashMap<TextView, Boolean> decorated = new WeakHashMap<>();
    private static boolean rendering;

    private static final class Entry {
        final String key;
        final int color;
        Entry(String k, int c) { key = k; color = c; }
    }

    static synchronized void remember(String value, String key, int color) {
        if (value.isEmpty() || value.length() > 200) return;
        Entry old = labels.get(value);
        if (old != null && !old.key.equals(key)) {
            // Names shared by unrelated records are not a safe UI identifier.
            if (old.color != color) labels.put(value, new Entry("", 0));
            return;
        }
        if (old != null && old.color != 0 && color == 0) return;
        labels.put(value, new Entry(key, color));
    }

    static void rememberTrack(JSONObject data, String id, int color) {
        remember(data.optString("title"), "track/" + id, color);
        JSONObject info = data.optJSONObject("lyricsInfo");
        if (data.has("lyricsAvailable") || info != null) {
            boolean available = data.optBoolean("lyricsAvailable") || (info != null &&
                    (info.optBoolean("hasAvailableTextLyrics") || info.optBoolean("hasAvailableSyncLyrics")));
            if (available || nativeText.get(id) == null) nativeText.put(id, available);
        }
    }

    private static final class Song {
        final String title, artist, id;
        Song(MediaMetadata m) {
            title = clean(m.getString(MediaMetadata.METADATA_KEY_TITLE));
            artist = clean(m.getString(MediaMetadata.METADATA_KEY_ARTIST));
            id = clean(m.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)).split(":", 2)[0];
        }
        boolean same(Song other) {
            return other != null && id.equals(other.id) && title.equals(other.title) && artist.equals(other.artist);
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.replaceFirst(" · (удалён|восстановлен|замена|без цензуры)$", "").trim();
    }

    static void onTrack(MediaMetadata m) {
        Song next = m == null ? null : new Song(m);
        if (next != null && next.same(current)) return;
        current = next;
        main.post(() -> {
            for (TextView view : new ArrayList<>(slots.keySet())) {
                if (view == null) continue;
                Slot slot = slots.get(view);
                if (slot == null) continue;
                if (slot.rendered != null && slot.rendered.contentEquals(view.getText())) {
                    slot.restore(view);
                    render(view, slot.original);
                }
                if (slot.original.contentEquals(view.getText())) bind(view);
            }
        });
    }

    private static final class Dot extends GradientDrawable {
        Dot(int color, int size) {
            setShape(OVAL);
            setColor(color);
            setBounds(0, 0, size, size);
        }
    }

    private static void decorate(TextView view, String text) {
        Entry item = text.length() <= 200 ? labels.get(text) : null;
        if ((item == null || item.color == 0) && decorated.remove(view) == null) return;
        Drawable[] d = view.getCompoundDrawablesRelative();
        if (d[2] != null && !(d[2] instanceof Dot)) return;
        if (item == null || item.color == 0) {
            if (d[2] instanceof Dot) view.setCompoundDrawablesRelative(d[0], d[1], null, d[3]);
            return;
        }
        decorated.put(view, true);
        int size = Math.round(9 * view.getResources().getDisplayMetrics().density);
        view.setCompoundDrawablesRelative(d[0], d[1], new Dot(item.color, size), d[3]);
    }

    static boolean emptyText(String s) {
        switch (s.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "текст песни пока недоступен": case "текст трека пока недоступен":
            case "у этой песни пока нет текста": case "текст песни отсутствует":
            case "текст песни недоступен": case "текст трека недоступен": case "текста пока нет":
            case "у этого трека нет текста": case "текст песни не найден": case "нет текста песни":
            case "текст пока недоступен": case "текст недоступен": case "lyrics unavailable":
            case "no lyrics available": case "lyrics not available": return true;
            default: return false;
        }
    }

    private static final class Slot {
        final String original;
        String rendered;
        Slot(String s) { original = s; }
        private int lines, height, gravity;
        private boolean vertical, clickable, longClickable, focusable, touchFocus;
        private android.text.TextUtils.TruncateAt ellipsis;
        private android.text.method.MovementMethod movement;

        void show(TextView view, String lyrics) {
            lines = view.getMaxLines();
            height = view.getMaxHeight();
            gravity = view.getGravity();
            vertical = view.isVerticalScrollBarEnabled();
            ellipsis = view.getEllipsize();
            movement = view.getMovementMethod();
            clickable = view.isClickable();
            longClickable = view.isLongClickable();
            focusable = view.isFocusable();
            touchFocus = view.isFocusableInTouchMode();
            rendered = lyrics + "\n\nGenius";
            view.setEllipsize(null);
            view.setMaxLines(16);
            view.setGravity(android.view.Gravity.TOP | android.view.Gravity.START);
            view.setMovementMethod(android.text.method.ScrollingMovementMethod.getInstance());
            view.setVerticalScrollBarEnabled(true);
            render(view, rendered);
            view.scrollTo(0, 0);
        }

        void restore(TextView view) {
            if (rendered == null) return;
            rendered = null;
            boolean wasRendering = rendering;
            rendering = true;
            try { view.setMovementMethod(movement); } finally { rendering = wasRendering; }
            view.setClickable(clickable);
            view.setLongClickable(longClickable);
            view.setFocusableInTouchMode(touchFocus);
            view.setFocusable(focusable);
            view.setEllipsize(ellipsis);
            if (lines >= 0) view.setMaxLines(lines);
            else if (height >= 0) view.setMaxHeight(height);
            view.setGravity(gravity);
            view.setVerticalScrollBarEnabled(vertical);
            view.scrollTo(0, 0);
        }
    }

    private static void render(TextView v, String value) {
        boolean wasRendering = rendering;
        rendering = true;
        try { v.setText(value); } finally { rendering = wasRendering; }
    }

    private static boolean visible(TextView v) {
        return v != null && v.isAttachedToWindow() && v.isShown() && v.hasWindowFocus()
                && v.getGlobalVisibleRect(new Rect());
    }

    private static void bind(TextView v) {
        CharSequence raw = v.getText();
        String text = raw == null || raw.length() > 200 ? "" : raw.toString();
        Slot old = slots.remove(v);
        if (old != null) old.restore(v);
        decorate(v, text);
        if (text.length() > 100 || !emptyText(text)) return;
        Slot slot = new Slot(text);
        slots.put(v, slot);
        WeakReference<TextView> ref = new WeakReference<>(v);
        main.postDelayed(() -> {
            TextView target = ref.get();
            Song song = current;
            if (!visible(target) || slots.get(target) != slot || song == null || song.title.isEmpty()
                    || song.artist.isEmpty() || Boolean.TRUE.equals(nativeText.get(song.id))
                    || !slot.original.contentEquals(target.getText())) return;
            Genius.load(song.artist, song.title, lyrics -> main.post(() -> {
                TextView view = ref.get();
                if (lyrics == null || !visible(view) || slots.get(view) != slot || !song.same(current)
                        || Boolean.TRUE.equals(nativeText.get(song.id)) || !slot.original.contentEquals(view.getText())) return;
                // Changing TextView movement methods may itself call setText.
                rendering = true;
                try { slot.show(view, lyrics); }
                catch (RuntimeException e) {
                    slot.restore(view);
                    render(view, slot.original);
                } finally { rendering = false; }
            }));
        }, 500);
    }

    static void install() {
        XposedHelpers.findAndHookMethod(TextView.class, "setText", CharSequence.class, TextView.BufferType.class,
            new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (rendering || Looper.myLooper() != Looper.getMainLooper() || p.hasThrowable()) return;
                    TextView v = (TextView) p.thisObject;
                    if (v instanceof android.widget.EditText || v instanceof android.widget.Button) return;
                    bind(v);
                }
            });
    }
}
