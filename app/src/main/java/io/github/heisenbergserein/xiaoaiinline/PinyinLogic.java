package io.github.heisenbergserein.xiaoaiinline;

import android.text.InputType;

/**
 * Pure, side-effect-free decision logic. Kept separate from the hooks so
 * it can be unit-tested on a desktop JVM (see PinyinLogicTest).
 *
 * Design rule (user, v7): whatever is typed in a Chinese session goes
 * into the editor at once, first letter included, pinyin/English mixed
 * input included. No trust accumulation, no length caps. The only
 * bottom lines live in isEligibleInputType (password/number fields)
 * and in the module (English subtype, committed hanzi untouched).
 */
final class PinyinLogic {

    private PinyinLogic() {
    }

    /**
     * Only plain text editors may receive composing text. Passwords,
     * TYPE_NULL (terminals etc.) and number/phone/datetime fields are
     * excluded, so pinyin letters can never leak into a password box.
     */
    static boolean isEligibleInputType(int inputType) {
        if (inputType == InputType.TYPE_NULL) {
            return false;
        }
        int cls = inputType & InputType.TYPE_MASK_CLASS;
        if (cls != InputType.TYPE_CLASS_TEXT) {
            return false;
        }
        int variation = inputType & InputType.TYPE_MASK_VARIATION;
        return variation != InputType.TYPE_TEXT_VARIATION_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                && variation != InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
    }

    /**
     * Pinyin-like: lowercase letters with optional syllable separators
     * (apostrophe or single spaces), e.g. "nihao", "ni'hao", "ni hao".
     * Capitalised toolbar English, key labels with symbols/digits and
     * candidate hanzi never match.
     */
    static boolean isPinyinLike(String s) {
        int n = s.length();
        if (n == 0) {
            return false;
        }
        boolean prevSep = true; // first char must be a letter
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') {
                prevSep = false;
            } else if (c == '\'' || c == ' ') {
                if (prevSep) {
                    return false;
                }
                prevSep = true;
            } else {
                return false;
            }
        }
        return true; // trailing separator ("ni'") is fine while typing
    }

    /**
     * Host finish/empty-clear while our letters are in the editor:
     * device log shows this arrives when the pinyin was deleted to
     * empty, not per keystroke. The finish itself must still be
     * swallowed (letting it through would commit the letters as
     * permanent text), but an immediate active clear must follow or
     * the last letters stay behind.
     */
    static boolean shouldScheduleClearOnHostClear(boolean eligible,
            boolean hostComposing, int ourLetters) {
        return eligible && !hostComposing && ourLetters > 0;
    }

    static String stripSeparators(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ' && c != '\'') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Is {@code next} a plausible continuation of typing {@code prev}?
     * Covers appending letters, backspacing, last-syllable correction,
     * and the remaining suffix after a partial candidate commit
     * (nihaoma -&gt; ma). Wholesale replacement (English candidate words
     * changing) is rejected.
     */
    static boolean isContinuation(String prev, String next) {
        if (prev.isEmpty() || next.isEmpty()) {
            return false;
        }
        String p = stripSeparators(prev);
        String q = stripSeparators(next);
        if (p.equals(q)) {
            return true;
        }
        if (q.startsWith(p) && q.length() - p.length() <= 3) {
            return true; // typed more letters
        }
        if (p.startsWith(q)) {
            return true; // backspace
        }
        if (p.endsWith(q) && q.length() < p.length()) {
            return true; // remaining pinyin after partial commit
        }
        // Deliberately no "similar prefix" rule: apple -> apply must not
        // count as typing continuation. If the host auto-corrects the
        // pinyin string wholesale, we simply miss that sync (fail-open).
        return false;
    }

    /**
     * v7: no trust accumulation. Any candidate string with at least
     * one letter syncs immediately, first keystroke included, long
     * mixed-input English words included.
     */
    static boolean shouldPromote(int streak, boolean startedShort, String current) {
        return stripSeparators(current).length() >= 1;
    }

    /**
     * Cheap pre-check for the draw/measure/layout channels, which fire
     * many times per frame: only lowercase letters / space / apostrophe,
     * at least 1 letter, no length cap. A single lowercase letter is
     * the first pinyin keystroke and syncs at once. Uppercase key
     * labels and all hanzi candidates are rejected here.
     */
    static boolean isDrawCandidate(String s) {
        return s != null && isDrawCandidate(s, 0, s.length());
    }

    /** Range version: scans in place, no substring allocation, so the
     *  Paint.measureText hot path can reject hanzi/labels in O(len). */
    static boolean isDrawCandidate(CharSequence s, int start, int end) {
        if (s == null || start < 0 || end > s.length()) {
            return false;
        }
        int n = end - start;
        if (n < 1) {
            return false;
        }
        int letters = 0;
        boolean prevSep = true;
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') {
                letters++;
                prevSep = false;
            } else if (c == ' ' || c == '\'') {
                if (prevSep) {
                    return false;
                }
                prevSep = true;
            } else {
                return false;
            }
        }
        return letters >= 1;
    }

    static boolean isDrawCandidate(char[] s, int start, int count) {
        if (s == null || start < 0 || count < 1
                || start + count > s.length) {
            return false;
        }
        int letters = 0;
        boolean prevSep = true;
        for (int i = start; i < start + count; i++) {
            char c = s[i];
            if (c >= 'a' && c <= 'z') {
                letters++;
                prevSep = false;
            } else if (c == ' ' || c == '\'') {
                if (prevSep) {
                    return false;
                }
                prevSep = true;
            } else {
                return false;
            }
        }
        return letters >= 1;
    }

    /**
     * Diagnostic character categories, never the content itself:
     * e.g. "ni'hao" -> "lower+sep", candidates -> "hanzi".
     */
    static String categorize(String s) {
        boolean lower = false, upper = false, digit = false;
        boolean hanzi = false, sep = false, other = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'a' && c <= 'z') lower = true;
            else if (c >= 'A' && c <= 'Z') upper = true;
            else if (c >= '0' && c <= '9') digit = true;
            else if (c == ' ' || c == '\'') sep = true;
            else if (c >= 0x4E00 && c <= 0x9FFF) hanzi = true;
            else other = true;
        }
        StringBuilder sb = new StringBuilder();
        if (lower) sb.append("lower+");
        if (upper) sb.append("upper+");
        if (digit) sb.append("digit+");
        if (hanzi) sb.append("hanzi+");
        if (sep) sb.append("sep+");
        if (other) sb.append("other+");
        return sb.length() == 0 ? "empty"
                : sb.substring(0, sb.length() - 1);
    }

    /**
     * v7: no streak, no repeat-sighting trust, no started-short rule.
     * Every candidate sighting may sync immediately; the tracker only
     * remembers the last string so identical redraws stay deduplicated
     * upstream (ourComposing equality) and reset() has something to do.
     */
    static final class SequenceTracker {
        private String last = "";

        /** Returns true when {@code text} may be synced as pinyin. */
        boolean feed(String text, long now, long windowMs) {
            return feed(text, now, windowMs, true);
        }

        boolean feed(String text, long now, long windowMs,
                     boolean repeatTrust) {
            last = text;
            return shouldPromote(0, true, text);
        }

        void reset() {
            last = "";
        }
    }

}
