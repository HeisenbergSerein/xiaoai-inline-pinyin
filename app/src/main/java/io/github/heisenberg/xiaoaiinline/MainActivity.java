package io.github.heisenberg.xiaoaiinline;

import android.app.Activity;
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
}
