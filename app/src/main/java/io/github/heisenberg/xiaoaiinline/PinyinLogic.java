package io.github.heisenberg.xiaoaiinline;

import android.text.InputType;

/**
 * Pure, side-effect-free decision logic. Kept separate from the hooks so
 * it can be unit-tested on a desktop JVM (see PinyinLogicTest).
 *
 * Design rule: prefer missing a sync over misjudging. Anything that is
 * not clearly a pinyin typing sequence is rejected.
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
        if (n == 0 || n > 72) {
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
     * Should a newly seen sequence on one view be trusted as the pinyin
     * composing strip? Require: at least two continuous updates, the
     * sequence started short (1-2 letters, as real typing does), and the
     * current string has at least 2 letters. A view that first appears
     * with a full English word is never promoted.
     */
    static boolean shouldPromote(int streak, boolean startedShort, String current) {
        // Layout/measure sampling may miss the first keystrokes, so a
        // sequence first seen long can still earn trust: a syllable
        // separator (ni'hao) is a strong pinyin signal English rarely
        // produces, and two continuations prove typing either way.
        boolean hasSep = current.indexOf('\'') >= 0
                || current.indexOf(' ') >= 0;
        return stripSeparators(current).length() >= 2
                && ((streak >= 1 && (startedShort || hasSep))
                    || streak >= 2);
    }

    /**
     * Cheap pre-check for the Canvas.drawText channel, which fires many
     * times per frame: 2-40 chars, only lowercase letters / space /
     * apostrophe, at least 2 letters. Single-letter key labels and all
     * hanzi candidates are rejected here before any further work.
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
        if (n < 2 || n > 40) {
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
        return letters >= 2;
    }

    static boolean isDrawCandidate(char[] s, int start, int count) {
        if (s == null || start < 0 || count < 2 || count > 40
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
        return letters >= 2;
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
     * Tracks one typing sequence across updates, regardless of which
     * view/canvas produced them (the host may recreate the candidate
     * TextView on every keystroke, so per-view tracking never promotes).
     * Repeated identical updates (redraws) do not inflate the streak.
     */
    static final class SequenceTracker {
        private String last = "";
        private int streak;
        private boolean startedShort;
        private boolean trusted;
        private long lastAt;

        /** Returns true when {@code text} may be synced as pinyin. */
        boolean feed(String text, long now, long windowMs) {
            if (text.equals(last)) {
                lastAt = now;
                return trusted;
            }
            boolean cont = isContinuation(last, text)
                    && now - lastAt <= windowMs;
            if (cont) {
                streak++;
            } else {
                streak = 0;
                startedShort = stripSeparators(text).length() <= 2;
                trusted = false;
            }
            last = text;
            lastAt = now;
            if (shouldPromote(streak, startedShort, text)) {
                trusted = true;
            }
            return trusted;
        }

        void reset() {
            last = "";
            streak = 0;
            startedShort = false;
            trusted = false;
            lastAt = 0;
        }
    }
}
