package io.github.heisenberg.xiaoaiinline;

import android.text.InputType;

/**
 * Plain-main unit tests for PinyinLogic (no JUnit dependency, runs on a
 * desktop JVM). Exit code 0 = all pass. Run via tools/run-tests.sh.
 */
public final class PinyinLogicTest {

    private static int failures;

    private static void check(String name, boolean actual, boolean expected) {
        if (actual != expected) {
            failures++;
            System.out.println("FAIL " + name + " expected=" + expected);
        }
    }

    public static void main(String[] args) {
        // isPinyinLike
        check("pinyin nihao", PinyinLogic.isPinyinLike("nihao"), true);
        check("pinyin apostrophe", PinyinLogic.isPinyinLike("ni'hao"), true);
        check("pinyin spaces", PinyinLogic.isPinyinLike("ni hao"), true);
        check("pinyin single", PinyinLogic.isPinyinLike("n"), true);
        check("pinyin trailing sep", PinyinLogic.isPinyinLike("ni'"), true);
        check("reject empty", PinyinLogic.isPinyinLike(""), false);
        check("reject capital", PinyinLogic.isPinyinLike("Hello"), false);
        check("reject AI label", PinyinLogic.isPinyinLike("AI"), false);
        check("reject digits", PinyinLogic.isPinyinLike("123"), false);
        check("reject hanzi", PinyinLogic.isPinyinLike("你好"), false);
        check("reject mixed", PinyinLogic.isPinyinLike("ni好"), false);
        check("reject leading sep", PinyinLogic.isPinyinLike("'ni"), false);
        check("reject double sep", PinyinLogic.isPinyinLike("ni  hao"), false);
        check("reject symbol", PinyinLogic.isPinyinLike("ni-hao"), false);
        check("reject too long", PinyinLogic.isPinyinLike("a".repeat(73)), false);

        // isContinuation
        check("append", PinyinLogic.isContinuation("ni", "nih"), true);
        check("append from single", PinyinLogic.isContinuation("n", "ni"), true);
        check("backspace", PinyinLogic.isContinuation("nihao", "niha"), true);
        check("same", PinyinLogic.isContinuation("nihao", "nihao"), true);
        check("partial commit suffix",
                PinyinLogic.isContinuation("nihaoma", "ma"), true);
        check("partial commit suffix2",
                PinyinLogic.isContinuation("nihao", "hao"), true);
        check("append correction", PinyinLogic.isContinuation("nihao", "nihaoo"), true);
        check("reject similar english",
                PinyinLogic.isContinuation("apple", "apply"), false);
        check("reject wholesale english",
                PinyinLogic.isContinuation("hello", "world"), false);
        check("reject unrelated", PinyinLogic.isContinuation("nihao", "xiexie"), false);
        check("reject empty prev", PinyinLogic.isContinuation("", "ni"), false);
        check("reject jump", PinyinLogic.isContinuation("n", "nihaoma"), false);

        // shouldPromote: sequence must start short and continue
        check("promote n->ni", PinyinLogic.shouldPromote(1, true, "ni"), true);
        check("no promote first sight",
                PinyinLogic.shouldPromote(0, true, "ni"), false);
        check("no promote full english word",
                PinyinLogic.shouldPromote(3, false, "hello"), false);
        check("no promote single letter",
                PinyinLogic.shouldPromote(1, true, "n"), false);

        // isEligibleInputType: passwords and non-text never compose
        check("text eligible",
                PinyinLogic.isEligibleInputType(InputType.TYPE_CLASS_TEXT), true);
        check("text multiline eligible", PinyinLogic.isEligibleInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE), true);
        check("password rejected", PinyinLogic.isEligibleInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_PASSWORD), false);
        check("web password rejected", PinyinLogic.isEligibleInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD), false);
        check("visible password rejected", PinyinLogic.isEligibleInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD), false);
        check("TYPE_NULL rejected",
                PinyinLogic.isEligibleInputType(InputType.TYPE_NULL), false);
        check("number rejected",
                PinyinLogic.isEligibleInputType(InputType.TYPE_CLASS_NUMBER), false);
        check("phone rejected",
                PinyinLogic.isEligibleInputType(InputType.TYPE_CLASS_PHONE), false);
        check("email eligible", PinyinLogic.isEligibleInputType(
                InputType.TYPE_CLASS_TEXT
                        | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS), true);

        if (failures > 0) {
            System.out.println(failures + " test(s) FAILED");
            System.exit(1);
        }
        System.out.println("All PinyinLogic tests passed");
    }
}
