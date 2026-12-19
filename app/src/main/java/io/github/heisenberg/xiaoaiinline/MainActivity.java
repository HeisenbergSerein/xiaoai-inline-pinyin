package io.github.heisenberg.xiaoaiinline;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Simple instructions + a test field. All real work happens in the IME process. */
public final class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        int pad = (int) (20 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("超级小爱拼音内联");
        title.setTextSize(22);
        root.addView(title);

        TextView body = new TextView(this);
        body.setTextSize(15);
        body.setPadding(0, pad / 2, 0, pad / 2);
        body.setText(
                "效果：拼音打字时，字母以组词（下划线）形式显示在输入框里，"
                        + "像 iPhone 自带输入法那样；选词后字母被汉字替换，"
                        + "没选完的剩余拼音继续显示。\n\n"
                        + "启用步骤：\n"
                        + "1. 在 LSPosed 里启用本模块，作用域只勾「超级小爱输入法」(com.xiaomi.type)。\n"
                        + "2. 强行停止超级小爱输入法（设置 → 应用 → 超级小爱输入法 → 强行停止），"
                        + "或重启手机，让模块注入新进程。\n"
                        + "3. 切到超级小爱输入法，在下面输入框打 nihao 测试。\n\n"
                        + "注意：这是启发式实现，未经真机验证。若打字异常，"
                        + "在 LSPosed 里停用本模块并强停输入法即可完全恢复。\n"
                        + "诊断日志 tag 为 XiaoAiInline，只记事件与长度，"
                        + "不记拼音内容。");
        root.addView(body);

        TextView status = new TextView(this);
        status.setTextSize(15);
        status.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(status);

        Button refresh = new Button(this);
        refresh.setText("刷新诊断状态");
        refresh.setOnClickListener(v -> status.setText(readStatus()));
        root.addView(refresh);
        status.setText(readStatus());

        EditText test = new EditText(this);
        test.setHint("在这里打 nihao，看输入框里有没有字母");
        test.setMinLines(3);
        test.setGravity(Gravity.TOP);
        root.addView(test);

        Button clear = new Button(this);
        clear.setText("清空测试框");
        clear.setOnClickListener(v -> test.setText(""));
        root.addView(clear);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    /**
     * Diagnostic snapshot written by the IME process via StatusProvider.
     * Reading it tells apart: never injected / session not eligible /
     * pinyin never seen / seen but never synced.
     */
    private String readStatus() {
        SharedPreferences p = getSharedPreferences(StatusProvider.PREFS, 0);
        if (!p.getBoolean("injected", false)) {
            return "诊断：从未收到宿主报告。模块可能没注入超级小爱进程"
                    + "（检查 LSPosed 是否启用、作用域是否勾选、"
                    + "强停输入法后再打开任意输入框，然后回来刷新）。";
        }
        long at = p.getLong("at", 0);
        String when = at == 0 ? "?"
                : new java.text.SimpleDateFormat("HH:mm:ss",
                        java.util.Locale.CHINA).format(new java.util.Date(at));
        return "诊断（宿主报告于 " + when + "）：\n"
                + "已注入宿主：是\n"
                + "会话 eligible：" + p.getBoolean("eligible", false)
                + "（子类型 " + p.getString("subtype", "?")
                + "，inputType=0x"
                + Integer.toHexString(p.getInt("inputType", 0)) + "）\n"
                + "宿主自组词：" + p.getBoolean("hostComposing", false) + "\n"
                + "TextView 文本次数：" + p.getInt("textSeen", 0) + "\n"
                + "Canvas 拼音候选次数：" + p.getInt("drawSeen", 0) + "\n"
                + "pinyin-like 次数：" + p.getInt("pinyinLike", 0) + "\n"
                + "同步进输入框次数：" + p.getInt("syncs", 0);
    }
}
