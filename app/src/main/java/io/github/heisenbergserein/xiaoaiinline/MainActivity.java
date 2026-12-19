package io.github.heisenbergserein.xiaoaiinline;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Instructions + diagnostics + a test field. All real work happens in
 * the IME process; this page is only UI.
 *
 * Look: Miuix-style grouped rounded cards and big title, MD3 spacing
 * and type scale, Monet dynamic color from the system palette
 * (Android 12+ android.R.color.system_accent1_* / system_neutral*,
 * fixed fallback below that). Dark mode follows the system.
 * Native views only, zero dependencies, so the APK stays tiny;
 * this is a style match, not the Miuix Compose library itself.
 */
public final class MainActivity extends Activity {

    /** Resolved colors for the current light/dark + Monet palette. */
    private static final class Palette {
        int background, card, text, secondary, accent, onAccent, tonal, divider;
    }

    private Palette palette;
    private float density;
    private LinearLayout statusRows;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        density = getResources().getDisplayMetrics().density;
        palette = resolvePalette();
        applySystemBars();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(28), dp(20), dp(28));
        root.setBackgroundColor(palette.background);

        root.addView(title("超级小爱拼音内联"));
        root.addView(subtitle("拼音字母像 iPhone 自带输入法那样，"
                + "以组词（下划线）形式显示在输入框里，选词后换成汉字。"));

        root.addView(sectionLabel("启用步骤"));
        LinearLayout steps = card();
        steps.addView(body("1. 在 LSPosed 里启用本模块，作用域只勾"
                + "「超级小爱输入法」(com.xiaomi.type)。\n"
                + "2. 强行停止超级小爱输入法（设置 → 应用 → "
                + "超级小爱输入法 → 强行停止），或重启手机。\n"
                + "3. 切到超级小爱输入法，在下方输入框打 nihao 测试。"));
        root.addView(steps);

        root.addView(sectionLabel("诊断状态"));
        LinearLayout diag = card();
        statusRows = new LinearLayout(this);
        statusRows.setOrientation(LinearLayout.VERTICAL);
        diag.addView(statusRows);
        root.addView(diag);
        Button refresh = primaryButton("刷新诊断状态");
        refresh.setOnClickListener(v -> renderStatus());
        root.addView(refresh);
        Button copyLog = tonalButton("复制日志");
        copyLog.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                    "xiaoai-inline-log", buildLogText()));
            android.widget.Toast.makeText(this, "日志已复制",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        root.addView(copyLog);
        Button shareLog = tonalButton("分享日志");
        shareLog.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(
                    android.content.Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(android.content.Intent.EXTRA_TEXT, buildLogText());
            startActivity(android.content.Intent.createChooser(i, "分享日志"));
        });
        root.addView(shareLog);
        renderStatus();

        root.addView(sectionLabel("测试输入框"));
        LinearLayout testCard = card();
        EditText test = new EditText(this);
        test.setHint("在这里打 nihao，看输入框里有没有字母");
        test.setHintTextColor(palette.secondary);
        test.setTextColor(palette.text);
        test.setTextSize(16);
        test.setMinLines(3);
        test.setGravity(Gravity.TOP);
        test.setBackground(null);
        test.setPadding(0, 0, 0, 0);
        test.setHighlightColor(palette.tonal);
        testCard.addView(test);
        root.addView(testCard);
        Button clear = tonalButton("清空测试框");
        clear.setOnClickListener(v -> test.setText(""));
        root.addView(clear);

        root.addView(footnote("启发式实现，未经真机验证。打字异常时在 "
                + "LSPosed 停用本模块并强停输入法即可完全恢复。"
                + "诊断日志 tag 为 XiaoAiInline，只记事件与长度，"
                + "不记拼音内容。"));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(palette.background);
        scroll.addView(root);
        setContentView(scroll);
    }

    // ---- Monet palette -------------------------------------------------

    private Palette resolvePalette() {
        boolean dark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        Palette p = new Palette();
        if (Build.VERSION.SDK_INT >= 31) {
            // Monet: system palette derived from the user's wallpaper.
            p.accent = sysColor(dark
                    ? android.R.color.system_accent1_200
                    : android.R.color.system_accent1_600);
            p.onAccent = sysColor(dark
                    ? android.R.color.system_accent1_800
                    : android.R.color.system_accent1_0);
            p.tonal = sysColor(dark
                    ? android.R.color.system_accent1_800
                    : android.R.color.system_accent1_100);
            p.background = sysColor(dark
                    ? android.R.color.system_neutral1_900
                    : android.R.color.system_neutral1_50);
            p.card = sysColor(dark
                    ? android.R.color.system_neutral1_800
                    : android.R.color.system_neutral1_0);
            p.text = sysColor(dark
                    ? android.R.color.system_neutral1_50
                    : android.R.color.system_neutral1_900);
            p.secondary = sysColor(dark
                    ? android.R.color.system_neutral2_200
                    : android.R.color.system_neutral2_600);
            p.divider = sysColor(dark
                    ? android.R.color.system_neutral1_700
                    : android.R.color.system_neutral1_100);
        } else {
            // Pre-Monet fallback: fixed MD3-ish blue-grey.
            p.accent = Color.rgb(0x39, 0x5F, 0xA8);
            p.onAccent = Color.WHITE;
            p.tonal = Color.rgb(0xD8, 0xE2, 0xFF);
            p.background = dark ? Color.rgb(0x11, 0x13, 0x18)
                    : Color.rgb(0xF4, 0xF5, 0xF7);
            p.card = dark ? Color.rgb(0x1E, 0x21, 0x28) : Color.WHITE;
            p.text = dark ? Color.rgb(0xE6, 0xE8, 0xEC)
                    : Color.rgb(0x1A, 0x1C, 0x1E);
            p.secondary = dark ? Color.rgb(0xA8, 0xAE, 0xB8)
                    : Color.rgb(0x5C, 0x63, 0x6E);
            p.divider = dark ? Color.rgb(0x33, 0x37, 0x40)
                    : Color.rgb(0xE3, 0xE6, 0xEA);
        }
        return p;
    }

    private int sysColor(int resId) {
        return getResources().getColor(resId, getTheme());
    }

    private void applySystemBars() {
        Window w = getWindow();
        w.setStatusBarColor(palette.background);
        w.setNavigationBarColor(palette.background);
        boolean dark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int flags = w.getDecorView().getSystemUiVisibility();
        if (!dark) {
            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        }
        w.getDecorView().setSystemUiVisibility(flags);
    }

    // ---- Small view builders (Miuix cards, MD3 type) -------------------

    private int dp(int v) {
        return Math.round(v * density);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(palette.card, 20));
        c.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        return c;
    }

    private TextView title(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(28);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(palette.text);
        return t;
    }

    private TextView subtitle(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(14);
        t.setTextColor(palette.secondary);
        t.setLineSpacing(0, 1.35f);
        t.setPadding(0, dp(8), 0, dp(4));
        return t;
    }

    private TextView sectionLabel(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(13);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(palette.accent);
        t.setPadding(dp(4), dp(16), 0, dp(8));
        return t;
    }

    private TextView body(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(15);
        t.setTextColor(palette.text);
        t.setLineSpacing(0, 1.45f);
        return t;
    }

    private TextView footnote(String s) {
        TextView t = subtitle(s);
        t.setPadding(dp(4), dp(18), dp(4), 0);
        return t;
    }

    private Button primaryButton(String s) {
        Button b = baseButton(s);
        b.setBackground(rounded(palette.accent, 16));
        b.setTextColor(palette.onAccent);
        return b;
    }

    private Button tonalButton(String s) {
        Button b = baseButton(s);
        b.setBackground(rounded(palette.tonal, 16));
        b.setTextColor(palette.accent);
        return b;
    }

    private Button baseButton(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        lp.bottomMargin = dp(4);
        b.setLayoutParams(lp);
        return b;
    }

    /** One diagnostic row: label left, value right, hairline below. */
    private void addRow(String label, String value, boolean last) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(9), 0, dp(9));

        TextView l = new TextView(this);
        l.setText(label);
        l.setTextSize(15);
        l.setTextColor(palette.text);
        l.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(l);

        TextView v = new TextView(this);
        v.setText(value);
        v.setTextSize(15);
        v.setTextColor(palette.secondary);
        v.setGravity(Gravity.END);
        row.addView(v);
        statusRows.addView(row);

        if (!last) {
            View line = new View(this);
            line.setBackgroundColor(palette.divider);
            line.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
            statusRows.addView(line);
        }
    }

    // ---- Diagnostics ----------------------------------------------------

    /**
     * Diagnostic snapshot written by the IME process via StatusProvider.
     * Reading it tells apart: never injected / session not eligible /
     * pinyin never seen / seen but never synced.
     */
    /** Diagnostics + recent events, lengths/categories only. */
    private String buildLogText() {
        SharedPreferences p = getSharedPreferences(StatusProvider.PREFS, 0);
        StringBuilder sb = new StringBuilder();
        sb.append("xiaoai-inline v0.6.0 diag\n");
        sb.append("injected=").append(p.getBoolean("injected", false))
          .append(" eligible=").append(p.getBoolean("eligible", false))
          .append(" subtype=").append(p.getString("subtype", "?"))
          .append(" inputType=0x")
          .append(Integer.toHexString(p.getInt("inputType", 0)))
          .append(" hostComposing=").append(p.getBoolean("hostComposing", false))
          .append(" process=").append(p.getString("process", "?")).append("\n");
        String[] counters = {"sessions", "textRaw", "textSeen", "drawRaw",
                "drawSeen", "layoutSeen", "layoutCand", "measureRaw",
                "measureSeen", "pinyinLike", "syncs"};
        for (String k : counters) {
            sb.append(k).append("=").append(p.getInt(k, 0)).append(" ");
        }
        sb.append("\nlast=len=").append(p.getInt("lastLen", -1)).append(" ")
          .append(p.getString("lastCat", "-")).append("\n");
        sb.append("hooks=").append(p.getString("hooks", "?")).append("\n");
        sb.append("--- events ---\n").append(p.getString("log", "(none)"));
        return sb.toString();
    }

    private void renderStatus() {
        statusRows.removeAllViews();
        SharedPreferences p = getSharedPreferences(StatusProvider.PREFS, 0);
        if (!p.getBoolean("injected", false)) {
            TextView t = body("从未收到宿主报告。模块可能没注入超级小爱进程"
                    + "（检查 LSPosed 是否启用、作用域是否勾选、"
                    + "强停输入法后再打开任意输入框，然后回来刷新）。");
            statusRows.addView(t);
            return;
        }
        long at = p.getLong("at", 0);
        String when = at == 0 ? "?"
                : new SimpleDateFormat("HH:mm:ss", Locale.CHINA)
                        .format(new Date(at));
        String[][] rows = {
                {"宿主报告时间", when},
                {"已注入宿主", "是"},
                {"宿主进程", p.getString("process", "?")},
                {"会话 eligible", String.valueOf(p.getBoolean("eligible", false))},
                {"会话次数", String.valueOf(p.getInt("sessions", 0))},
                {"键盘子类型", p.getString("subtype", "?")},
                {"inputType", "0x" + Integer.toHexString(p.getInt("inputType", 0))},
                {"宿主自组词", String.valueOf(p.getBoolean("hostComposing", false))},
                {"TextView 回调次数", String.valueOf(p.getInt("textRaw", 0))},
                {"TextView 文本次数", String.valueOf(p.getInt("textSeen", 0))},
                {"Canvas 回调次数", String.valueOf(p.getInt("drawRaw", 0))},
                {"Canvas 拼音候选次数", String.valueOf(p.getInt("drawSeen", 0))},
                {"Layout 构造次数", String.valueOf(p.getInt("layoutSeen", 0))},
                {"Layout 拼音候选次数", String.valueOf(p.getInt("layoutCand", 0))},
                {"Paint 测量回调次数", String.valueOf(p.getInt("measureRaw", 0))},
                {"Paint 测量拼音候选次数", String.valueOf(p.getInt("measureSeen", 0))},
                {"pinyin-like 次数", String.valueOf(p.getInt("pinyinLike", 0))},
                {"同步进输入框次数", String.valueOf(p.getInt("syncs", 0))},
                {"最近文本", "len=" + p.getInt("lastLen", -1)
                        + " " + p.getString("lastCat", "-")},
                {"Hook 状态", p.getString("hooks", "?")},
        };
        for (int i = 0; i < rows.length; i++) {
            addRow(rows[i][0], rows[i][1], i == rows.length - 1);
        }
    }
}
