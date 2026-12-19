package io.github.heisenbergserein.xiaoaiinline;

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
        check("long mixed word ok", PinyinLogic.isPinyinLike("a".repeat(200)), true);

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

        // shouldPromote v7: no restrictions, first sighting syncs
        check("promote first n", PinyinLogic.shouldPromote(0, true, "n"), true);
        check("promote first ni", PinyinLogic.shouldPromote(0, true, "ni"), true);
        check("promote mixed long english",
                PinyinLogic.shouldPromote(0, false, "hello"), true);
        check("promote very long",
                PinyinLogic.shouldPromote(0, false, "a".repeat(200)), true);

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

        // isDrawCandidate: key labels and hanzi rejected in pre-check
        check("draw nihao", PinyinLogic.isDrawCandidate("nihao"), true);
        check("draw ni hao", PinyinLogic.isDrawCandidate("ni hao"), true);
        check("draw single seed", PinyinLogic.isDrawCandidate("n"), true);
        check("draw reject hanzi", PinyinLogic.isDrawCandidate("你好"), false);
        check("draw reject capital", PinyinLogic.isDrawCandidate("Hello"), false);
        check("draw long mixed ok",
                PinyinLogic.isDrawCandidate("a".repeat(200)), true);
        check("draw reject leading sep", PinyinLogic.isDrawCandidate(" ni"), false);

        // SequenceTracker v7: every sighting syncs immediately
        PinyinLogic.SequenceTracker t = new PinyinLogic.SequenceTracker();
        check("tracker n first letter", t.feed("n", 0, 4000), true);
        check("tracker ni", t.feed("ni", 100, 4000), true);
        check("tracker nih", t.feed("nih", 200, 4000), true);
        check("tracker niha", t.feed("niha", 300, 4000), true);
        check("tracker nihao", t.feed("nihao", 400, 4000), true);
        // Backspace: every step updates at once, down to one letter
        check("tracker backspace niha", t.feed("niha", 500, 4000), true);
        check("tracker backspace nih", t.feed("nih", 600, 4000), true);
        check("tracker backspace ni", t.feed("ni", 700, 4000), true);
        check("tracker backspace n", t.feed("n", 800, 4000), true);
        // Mixed input: long English word syncs too
        PinyinLogic.SequenceTracker e = new PinyinLogic.SequenceTracker();
        check("tracker hello first", e.feed("hello", 0, 4000), true);
        check("tracker helloworld", e.feed("helloworld", 100, 4000), true);
        // Draw channel also immediate in v7
        PinyinLogic.SequenceTracker dr = new PinyinLogic.SequenceTracker();
        check("draw n immediate", dr.feed("n", 0, 4000, false), true);
        // Delete-to-empty: host clear with our letters present must
        // swallow + actively clear; no letters / host composing: no.
        check("clear on delete empty",
                PinyinLogic.shouldScheduleClearOnHostClear(true, false, 2), true);
        check("clear single letter left",
                PinyinLogic.shouldScheduleClearOnHostClear(true, false, 1), true);
        check("no clear nothing ours",
                PinyinLogic.shouldScheduleClearOnHostClear(true, false, 0), false);
        check("no clear host composing",
                PinyinLogic.shouldScheduleClearOnHostClear(true, true, 2), false);
        check("no clear ineligible",
                PinyinLogic.shouldScheduleClearOnHostClear(false, false, 2), false);

        // categorize: diagnostics only, never content
        check("cat pinyin", PinyinLogic.categorize("ni'hao")
                .equals("lower+sep"), true);
        check("cat hanzi", PinyinLogic.categorize("你好")
                .equals("hanzi"), true);
        check("cat mixed", PinyinLogic.categorize("Ni好1")
                .equals("lower+upper+digit+hanzi"), true);
        check("cat empty", PinyinLogic.categorize("").equals("empty"), true);
        check("draw apostrophe", PinyinLogic.isDrawCandidate("ni'hao"), true);
        check("draw trailing sep ok",
                PinyinLogic.isDrawCandidate("n'"), true);
        // Range pre-checks used by Paint measure hooks (no substring)
        check("range ni'hao", PinyinLogic.isDrawCandidate("xni'haoy", 1, 7), true);
        check("range hanzi", PinyinLogic.isDrawCandidate("你好世界", 0, 4), false);
        check("range oob", PinyinLogic.isDrawCandidate("nihao", 0, 99), false);
        check("range null", PinyinLogic.isDrawCandidate((CharSequence) null, 0, 2), false);
        check("chars nihao", PinyinLogic.isDrawCandidate("nihao".toCharArray(), 0, 5), true);
        check("chars slice", PinyinLogic.isDrawCandidate("xnihaoy".toCharArray(), 1, 5), true);
        check("chars oob", PinyinLogic.isDrawCandidate("nihao".toCharArray(), 3, 5), false);
        check("chars hanzi", PinyinLogic.isDrawCandidate("你好".toCharArray(), 0, 2), false);

        if (failures > 0) {
            System.out.println(failures + " test(s) FAILED");
            System.exit(1);
        }
        System.out.println("All PinyinLogic tests passed");
    }
}
