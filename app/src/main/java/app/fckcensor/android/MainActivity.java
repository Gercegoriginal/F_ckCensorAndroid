package app.fckcensor.android;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsetsController;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Главный экран — в стиле программы для ПК: логотип, карточка состояния с кнопкой,
 * цифры, журнал. Порядок работы: собрать файлы ЯМ → пропатчить → (удалить оригинальную ЯМ) →
 * установить пропатченную.
 */
public final class MainActivity extends Activity {
    private static final int PICK = 1;
    private static final ExecutorService bg = Executors.newSingleThreadExecutor();
    private static final Handler ui = new Handler(Looper.getMainLooper());

    /** Готовые к установке файлы — переживают пересоздание окна (поворот, возврат из диалогов) */
    private static List<File> ready;
    private static boolean busy;
    /** Идёт установка (а не патч) — другой текст и кнопка «подтвердить» */
    private static boolean installing;
    /** Попросили удалить оригинальную ЯМ — когда её не станет, ставим пропатченную сами */
    private static boolean awaitingUninstall;
    private static final StringBuilder journal = new StringBuilder();
    private static WeakReference<MainActivity> current = new WeakReference<>(null);

    // цвета — как --bg, --panel, --line, --text, --muted, --faint, --on, --off, --warn, --accent у ПК
    private int bgC, panelC, lineC, textC, mutedC, faintC, onC, offC, warnC, accentC, onAccentC, lightActC;
    private Typeface regular, medium, semibold, bold;

    private View dot;
    private TextView statusTitle, statusSub, action, pickBtn, log, stat1, stat2, stat3;
    private LinearLayout logCard, crashCard;
    private TextView crashTitle, crashSub, crashLog, crashSend;
    private static boolean crashSending;
    private ScrollView logScroll;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        current = new WeakReference<>(this);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        bgC = dark ? 0xFF121212 : 0xFFFFFFFF;
        panelC = dark ? 0xFF1D1D1D : 0xFFF4F4F4;
        lineC = dark ? 0xFF2C2C2C : 0xFFE6E6E6;
        textC = dark ? 0xFFF2F2F2 : 0xFF000000;
        mutedC = dark ? 0xFF9A9A9A : 0xFF6B6B6B;
        faintC = dark ? 0xFF7A7A7A : 0xFF8A8A8A;
        onC = 0xFF1FB05A;
        offC = dark ? 0xFF5A5A5A : 0xFFB5B5B5;
        warnC = 0xFFE0A100;
        accentC = dark ? 0xFFF2F2F2 : 0xFF000000;
        onAccentC = dark ? 0xFF000000 : 0xFFFFFFFF;
        lightActC = dark ? 0xFF2A2A2A : 0xFFE6E6E6;
        regular = getResources().getFont(R.font.plex_mono_regular);
        medium = getResources().getFont(R.font.plex_mono_medium);
        semibold = getResources().getFont(R.font.plex_mono_semibold);
        bold = getResources().getFont(R.font.plex_mono_bold);

        getWindow().setStatusBarColor(bgC);
        getWindow().setNavigationBarColor(bgC);
        getWindow().getDecorView().setBackgroundColor(bgC);
        if (!dark) lightSystemBars();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(20), dp(56), dp(20), dp(24));

        // логотип и подзаголовок
        root.addView(new LogoView(this, bold, textC), wrap());
        TextView sub = text("возвращает оригинальные версии треков в яндекс музыке", 13, regular, mutedC);
        sub.setGravity(Gravity.CENTER);
        root.addView(sub, margins(match(), 8, 28));

        // карточка состояния: точка, заголовок, строка под ним, кнопка справа
        LinearLayout status = new LinearLayout(this);
        status.setGravity(Gravity.CENTER_VERTICAL);
        status.setPadding(dp(16), dp(8), dp(8), dp(8));
        status.setBackground(rounded(panelC, 12, lineC));
        status.setMinimumHeight(dp(60));
        dot = new View(this);
        LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(dp(10), dp(10));
        dl.rightMargin = dp(10);
        status.addView(dot, dl);
        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        statusTitle = text("", 14, semibold, textC);
        statusSub = text("", 11, regular, mutedC);
        txt.addView(statusTitle);
        txt.addView(statusSub, margins(wrap(), 2, 0));
        status.addView(txt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        action = button("", true);
        LinearLayout.LayoutParams al = wrap();
        al.leftMargin = dp(8);
        status.addView(action, al);
        root.addView(status, match());

        // выбрать файл — для новой версии ЯМ или если её нет
        pickBtn = button("выбрать файл яндекс музыки (.apk, .apks)", false);
        pickBtn.setBackground(button(panelC));
        pickBtn.setTextColor(textC);
        pickBtn.setOnClickListener(v -> pick());
        root.addView(pickBtn, margins(match(), 8, 0));

        // отчёт о падении ЯМ: что сломалось — скопировать и прислать
        crashCard = new LinearLayout(this);
        crashCard.setOrientation(LinearLayout.VERTICAL);
        crashCard.setBackground(rounded(panelC, 12, warnC));
        crashCard.setPadding(dp(16), dp(12), dp(16), dp(12));
        crashTitle = text("", 14, semibold, textC);
        crashSub = text("отчёт ниже — отправьте его разработчикам, это поможет починить", 11, regular, mutedC);
        crashCard.addView(crashTitle);
        crashCard.addView(crashSub, margins(match(), 2, 10));
        // сам отчёт — целиком, с прокруткой: человек видит, что отправляет
        crashLog = text("", 10, regular, mutedC);
        crashLog.setLineSpacing(0, 1.2f);
        crashLog.setTextIsSelectable(true);
        ScrollView crashScroll = new ScrollView(this);
        crashScroll.setBackground(rounded(bgC, 8, lineC));
        crashScroll.setPadding(dp(10), dp(8), dp(10), dp(8));
        crashScroll.addView(crashLog);
        crashScroll.setNestedScrollingEnabled(true);
        crashCard.addView(crashScroll, margins(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(200)), 0, 10));
        LinearLayout crashBtns = new LinearLayout(this);
        crashSend = button("отправить", true);
        crashSend.setOnClickListener(v -> sendCrash());
        crashBtns.addView(crashSend, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TextView copy = button("скопировать", false);
        copy.setBackground(button(lightActC));
        copy.setTextColor(textC);
        copy.setOnClickListener(v -> copyCrash());
        LinearLayout.LayoutParams cl = wrap();
        cl.leftMargin = dp(8);
        crashBtns.addView(copy, cl);
        TextView hide = button("скрыть", false);
        hide.setBackground(button(lightActC));
        hide.setTextColor(textC);
        hide.setOnClickListener(v -> {
            CrashReceiver.clear(this);
            refresh();
        });
        LinearLayout.LayoutParams hl = wrap();
        hl.leftMargin = dp(8);
        crashBtns.addView(hide, hl);
        crashCard.addView(crashBtns);
        root.addView(crashCard, margins(match(), 8, 0));

        // цифры
        LinearLayout stats = new LinearLayout(this);
        stat1 = stat(stats, "треков в базе");
        stat2 = stat(stats, "яндекс музыка");
        stat3 = stat(stats, "подмена");
        root.addView(stats, margins(match(), 16, 0));

        // журнал
        logCard = new LinearLayout(this);
        logCard.setOrientation(LinearLayout.VERTICAL);
        logCard.setBackground(rounded(0, 12, lineC));
        logCard.setPadding(dp(14), dp(12), dp(14), dp(12));
        log = text("", 11, regular, mutedC);
        log.setLineSpacing(0, 1.25f);
        logScroll = new ScrollView(this);
        logScroll.addView(log);
        logCard.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(180)));
        root.addView(logCard, margins(match(), 16, 0));

        TextView hint = text("подмена работает внутри яндекс музыки — это приложение можно закрыть", 11, regular, faintC);
        hint.setGravity(Gravity.CENTER);
        root.addView(hint, margins(match(), 20, 0));
        android.content.SharedPreferences settings = getSharedPreferences("fork", MODE_PRIVATE);
        android.widget.Switch auto = new android.widget.Switch(this);
        auto.setText("Проверять обновления при запуске");
        auto.setTextColor(textC);
        auto.setChecked(settings.getBoolean("updates", false));
        root.addView(auto, margins(match(), 20, 0));
        TextView updates = button("Проверить обновления", false);
        root.addView(updates, margins(match(), 8, 0));
        updates.setOnClickListener(v -> checkVersion(updates));
        auto.setOnCheckedChangeListener((v, value) -> {
            settings.edit().putBoolean("updates", value).apply();
            if (value) checkVersion(updates);
        });
        if (auto.isChecked()) checkVersion(updates);

        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackgroundColor(bgC);
        page.addView(root);
        setContentView(page);
    }

    private void checkVersion(TextView view) {
        if (!view.isEnabled()) return;
        view.setEnabled(false);
        view.setText("Проверяю GitHub…");
        new Thread(() -> {
            java.net.HttpURLConnection c = null;
            String result;
            String release = null;
            try {
                String repo = "Gercegoriginal/F_ckCensorAndroid";
                c = (java.net.HttpURLConnection) new java.net.URL("https://api.github.com/repos/" + repo + "/releases/latest").openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(6000);
                if (c.getResponseCode() == 404) result = "Опубликованных релизов пока нет";
                else try (java.io.InputStream in = c.getInputStream(); java.util.Scanner sc = new java.util.Scanner(in, "UTF-8")) {
                    String tag = new org.json.JSONObject(sc.useDelimiter("\\A").next()).getString("tag_name");
                    result = "Релиз " + tag + " · установлено " + BuildConfig.VERSION_NAME;
                    release = "https://github.com/" + repo + "/releases/latest";
                }
            } catch (Exception e) { result = "Нет ответа · повторить"; }
            finally { if (c != null) c.disconnect(); }
            String label = result, link = release;
            runOnUiThread(() -> {
                if (isDestroyed() || isFinishing()) return;
                view.setEnabled(true);
                view.setText(label);
                if (link != null) view.setOnClickListener(v -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link))); }
                    catch (android.content.ActivityNotFoundException e) { view.setText("Нет браузера"); }
                });
            });
        }, "fork-update").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        current = new WeakReference<>(this);
        refresh();
        ListInfo.load(this, () -> ui.post(() -> {
            MainActivity a = current.get();
            if (a != null) a.refresh();
        }));
    }

    // ---- состояние ----

    private void setStatus(int dotColor, String title, String sub) {
        dot.setBackground(circle(dotColor));
        statusTitle.setText(title);
        statusSub.setText(sub);
        statusSub.setVisibility(TextUtils.isEmpty(sub) ? View.GONE : View.VISIBLE);
    }

    private void setAction(String label, boolean dark, View.OnClickListener l) {
        action.setVisibility(label == null ? View.GONE : View.VISIBLE);
        if (label == null) return;
        action.setText(label);
        action.setBackground(button(dark ? accentC : lightActC));
        action.setTextColor(dark ? onAccentC : textC);
        action.setOnClickListener(l);
    }

    private void refresh() {
        YandexMusic ym = YandexMusic.detect(this);
        String crash = CrashReceiver.report(this);
        crashCard.setVisibility(crash == null ? View.GONE : View.VISIBLE);
        if (crash != null) {
            crashTitle.setText("яндекс музыка упала · " + android.text.format.DateFormat.format("dd.MM HH:mm", CrashReceiver.at(this)));
            if (!crash.equals(crashLog.getText().toString())) crashLog.setText(crash);
            boolean sent = CrashReceiver.sent(this);
            crashSend.setText(crashSending ? "отправляю…" : sent ? "отправлено" : "отправить");
            crashSend.setEnabled(!crashSending && !sent);
            crashSend.setAlpha(crashSending || sent ? 0.5f : 1f);
        }
        log.setText(journal);
        logCard.setVisibility(journal.length() == 0 ? View.GONE : View.VISIBLE);
        pickBtn.setEnabled(!busy);
        pickBtn.setAlpha(busy ? 0.5f : 1f);

        stat1.setText(ListInfo.count > 0 ? String.valueOf(ListInfo.count) : "—");
        stat2.setText(ym.version != null ? shortVersion(ym.version) : "—");
        stat3.setText("v" + BuildConfig.VERSION_NAME);

        String ver = ym.version != null ? "яндекс музыка " + shortVersion(ym.version) : "";
        if (busy && installing) {
            Intent confirm = InstallReceiver.pendingConfirm;
            setStatus(warnC, "устанавливаю…", confirm != null ? "подтвердите установку в системном окне" : "");
            setAction(confirm != null ? "подтвердить" : null, true, v -> {
                Intent c = InstallReceiver.pendingConfirm;
                if (c != null) startActivity(c);
            });
            return;
        }
        if (busy) {
            setStatus(warnC, "работаю…", "пропатчиваю яндекс музыку");
            setAction(null, false, null);
            return;
        }
        // файлы уже пропатчены — осталось поставить
        if (ready != null) {
            if (ym.kind == YandexMusic.Kind.ORIGINAL || ym.kind == YandexMusic.Kind.PATCHED_OTHER) {
                setStatus(warnC, "осталось удалить установленную", "Подписи отличаются. Удаление сотрёт скачанные треки. Чтобы сохранить их, отмените установку.");
                setAction("варианты установки", false, v -> new android.app.AlertDialog.Builder(this)
                        .setTitle("Сохранить загрузки?")
                        .setMessage("Для обновления без потери данных нужен патчер с прежним ключом. Удаление Музыки сотрёт её данные и офлайн-треки.")
                        .setNegativeButton("Оставить как есть", null)
                        .setPositiveButton("Перейти к удалению", (dialog, which) -> {
                            awaitingUninstall = true;
                            Installer.uninstallOriginal(this);
                        }).show());
            } else if (awaitingUninstall && ym.kind == YandexMusic.Kind.NONE) {
                awaitingUninstall = false;
                install();
            } else {
                setStatus(warnC, "готово к установке", "пропатченная яндекс музыка");
                setAction("установить", true, v -> install());
            }
            return;
        }
        switch (ym.kind) {
            case NONE:
                setStatus(offC, "яндекс музыка не установлена", "выберите её файл ниже — f_ckcensor вшьёт подмену и установит");
                setAction(null, false, null);
                break;
            case ORIGINAL:
                setStatus(offC, "цензура включена", ver + " без f_ckcensor");
                setAction("пропатчить", true, v -> patchInstalled(ym));
                break;
            case PATCHED_BY_US:
                if (ym.moduleCurrent) {
                    setStatus(onC, "цензура отключена", ver);
                    setAction("заново", false, v -> patchInstalled(ym));
                } else {
                    setStatus(warnC, "вышла новая версия подмены", ver);
                    setAction("обновить", true, v -> patchInstalled(ym));
                }
                break;
            case PATCHED_OTHER:
                setStatus(warnC, "пропатчена другим приложением", ver + " — понадобится удалить её и войти заново");
                setAction("пропатчить", true, v -> patchInstalled(ym));
                break;
        }
    }

    private static String shortVersion(String v) {
        int sp = v.indexOf(' ');
        return sp > 0 ? v.substring(0, sp) : v;
    }

    // ---- действия ----

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK && res == RESULT_OK && data != null && data.getData() != null) patchPicked(data.getData());
    }

    private void patchInstalled(YandexMusic ym) {
        run(p -> p.patch(p.collectInstalled(ym)));
    }

    private void patchPicked(Uri uri) {
        run(p -> p.patch(p.collectPicked(uri)));
    }

    private interface Job {
        List<File> go(Patcher p) throws Exception;
    }

    private void run(Job job) {
        busy = true;
        ready = null;
        journal.setLength(0);
        refresh();
        bg.execute(() -> {
            Patcher p = new Patcher(getApplicationContext(), MainActivity::append);
            try {
                List<File> out = job.go(p);
                append("готово");
                ui.post(() -> {
                    busy = false;
                    ready = out;
                    MainActivity a = current.get();
                    if (a != null) {
                        a.refresh();
                        // если ставить можно сразу — сразу и ставим
                        YandexMusic ym = YandexMusic.detect(a);
                        if (ym.kind == YandexMusic.Kind.NONE || ym.kind == YandexMusic.Kind.PATCHED_BY_US) a.install();
                    }
                });
            } catch (Throwable t) {
                append("не получилось: " + t);
                android.util.Log.e("FkCensor", "патч не удался", t);
                p.cleanup();
                ui.post(() -> {
                    busy = false;
                    MainActivity a = current.get();
                    if (a != null) a.refresh();
                });
            }
        });
    }

    private void install() {
        if (!getPackageManager().canRequestPackageInstalls()) {
            append("разрешите f_ckcensor устанавливать приложения и вернитесь назад");
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        List<File> files = ready;
        if (files == null) return;
        busy = true;
        installing = true;
        refresh();
        append("устанавливаю…");
        bg.execute(() -> {
            try {
                Installer.install(getApplicationContext(), files);
            } catch (Throwable t) {
                onInstallResult(false, -1, t.toString());
            }
        });
    }

    static void onConfirmPending() {
        ui.post(() -> {
            MainActivity a = current.get();
            if (a != null) a.refresh();
        });
    }

    static void onInstallResult(boolean ok, int status, String msg) {
        ui.post(() -> {
            busy = false;
            installing = false;
            if (ok) {
                append("установлено — откройте яндекс музыку");
                ready = null;
                MainActivity a = current.get();
                if (a != null) new Patcher(a.getApplicationContext(), x -> {}).cleanup();
            } else {
                append("установка не удалась (" + status + "): " + msg);
            }
            MainActivity a = current.get();
            if (a != null) a.refresh();
        });
    }

    static void onCrashReport() {
        ui.post(() -> {
            MainActivity a = current.get();
            if (a != null) a.refresh();
        });
    }

    /** Первая строка исключения и первое место в стеке — коротко для карточки */
    private static String crashSummary(String report) {
        String[] lines = report.split("\n");
        StringBuilder sb = new StringBuilder();
        boolean stack = false;
        for (String l : lines) {
            String t = l.trim();
            if (!stack && (t.contains("Exception") || t.contains("Error"))) {
                sb.append(t);
                stack = true;
            } else if (stack && t.startsWith("at ")) {
                sb.append('\n').append(t);
                break;
            }
        }
        return sb.length() > 0 ? sb.toString() : "подробности — в отчёте";
    }

    private void sendCrash() {
        String r = CrashReceiver.report(this);
        if (r == null || crashSending) return;
        crashSending = true;
        refresh();
        android.content.Context app = getApplicationContext();
        bg.execute(() -> {
            String err = null;
            try {
                CrashSender.send(r, crashSummary(r).split("\n")[0]);
                CrashReceiver.markSent(app);
            } catch (Exception e) {
                android.util.Log.e("FkCensor", "отчёт не отправился", e);
                err = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            String fail = err;
            ui.post(() -> {
                crashSending = false;
                if (fail != null) {
                    android.widget.Toast.makeText(app, "не отправилось: " + fail + " — попробуйте ещё раз или скопируйте", android.widget.Toast.LENGTH_LONG).show();
                } else {
                    android.widget.Toast.makeText(app, "отчёт отправлен, спасибо", android.widget.Toast.LENGTH_SHORT).show();
                }
                MainActivity a = current.get();
                if (a != null) a.refresh();
            });
        });
    }

    private void copyCrash() {
        String r = CrashReceiver.report(this);
        if (r == null) return;
        android.content.ClipboardManager cm = getSystemService(android.content.ClipboardManager.class);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("f_ckcensor: отчёт о падении", r));
        android.widget.Toast.makeText(this, "отчёт скопирован — пришлите его разработчику", android.widget.Toast.LENGTH_SHORT).show();
    }

    static void append(String line) {
        ui.post(() -> {
            journal.append(line).append('\n');
            MainActivity a = current.get();
            if (a != null) {
                a.log.setText(journal);
                a.logCard.setVisibility(View.VISIBLE);
                a.logScroll.post(() -> a.logScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    // ---- вид ----

    private TextView stat(LinearLayout row, String label) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(12));
        box.setBackground(rounded(panelC, 12, 0));
        TextView value = text("—", 22, bold, textC);
        value.setMaxLines(1);
        // длинное значение (версия яндекс музыки) — мельче, а не с многоточием
        value.setAutoSizeTextTypeUniformWithConfiguration(11, 22, 1, TypedValue.COMPLEX_UNIT_SP);
        box.addView(value, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));
        box.addView(margins(text(label, 11, regular, mutedC), wrap(), 4, 0));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (row.getChildCount() > 0) lp.leftMargin = dp(8);
        row.addView(box, lp);
        return value;
    }

    private TextView text(String s, int sp, Typeface tf, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTypeface(tf);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        return t;
    }

    private TextView button(String label, boolean dark) {
        TextView b = text(label, 13, semibold, dark ? onAccentC : textC);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(18), dp(12), dp(18), dp(12));
        b.setBackground(button(dark ? accentC : panelC));
        b.setClickable(true);
        return b;
    }

    private android.graphics.drawable.Drawable button(int color) {
        return new RippleDrawable(ColorStateList.valueOf(0x33808080), rounded(color, 9, 0), null);
    }

    private GradientDrawable rounded(int fill, int radiusDp, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill == 0 ? Color.TRANSPARENT : fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, dp(1) / 2 + 1), stroke);
        return d;
    }

    private GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private LinearLayout.LayoutParams match() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams margins(LinearLayout.LayoutParams lp, int top, int bottom) {
        lp.topMargin = dp(top);
        lp.bottomMargin = dp(bottom);
        return lp;
    }

    private <V extends View> V margins(V v, LinearLayout.LayoutParams lp, int top, int bottom) {
        v.setLayoutParams(margins(lp, top, bottom));
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Тёмные значки в строке состояния и навигации — для светлой темы. getInsetsController есть только с Android 11 */
    @SuppressWarnings("deprecation")
    private void lightSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController wic = getWindow().getInsetsController();
            if (wic == null) return;
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            wic.setSystemBarsAppearance(light, light);
        } else {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }
}
