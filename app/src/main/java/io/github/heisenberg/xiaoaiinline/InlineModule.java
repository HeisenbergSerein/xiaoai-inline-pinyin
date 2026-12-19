package io.github.heisenberg.xiaoaiinline;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.inputmethodservice.InputMethodService;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.view.inputmethod.InputMethodSubtype;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.XposedModule;

/**
 * iPhone-style inline pinyin composing for the Super XiaoAi IME
 * (com.xiaomi.type, targeted at host version 0.2.1788.e355a8f2).
 *
 * Safety first, fail-open everywhere:
 *  - Scope is only the IME process; no root commands, no system files,
 *    no network, no permissions, no data collection.
 *  - Every hook is installed and executed inside try-catch with
 *    protective exception mode: any failure disables this feature and
 *    typing continues exactly as before. Worst case is the IME process
 *    misbehaving, recoverable by disabling the module in LSPosed and
 *    force-stopping the IME; it cannot brick the phone.
 *  - Two observation channels: TextView.setText, and Canvas.drawText
 *    (in case the candidate strip is custom-drawn) behind strict
 *    throttling: ineligible sessions return immediately, a charset /
 *    length pre-check rejects key labels and hanzi in O(1), identical
 *    redraws are deduplicated, no stack traces, no big allocations.
 *  - Logs contain event names and lengths only, never pinyin content.
 *  - Prefer missing a sync over misjudging: English words and key
 *    labels must never be written into the editor, and committed hanzi
 *    must never be deleted. When in doubt, do nothing.
 *
 * Mechanism: the candidate strip shows the raw pinyin, either in a
 * TextView or drawn on a Canvas. When a continuous typing sequence is
 * recognised there, it is mirrored
 * into the target editor via InputConnection.setComposingText(), so it
 * shows underlined in the input box and is replaced by the committed
 * hanzi. If the host ever composes by itself, we stand down for the
 * session instead of fighting it.
 */
public final class InlineModule extends XposedModule {

    private static final String TAG = "XiaoAiInline";
    private static volatile InlineModule self;
    private static final String TARGET_PACKAGE = "com.xiaomi.type";

    /** After a commit, an empty pinyin update means "candidate consumed",
     *  not "user cancelled", for this long. */
    private static final long COMMIT_GRACE_MS = 900;
    /** Delay before removing letters on cancel, so a commit or a
     *  remaining-pinyin update arriving right after can win. */
    private static final long CLEAR_DELAY_MS = 260;
    /** A typing sequence must continue within this window. */
    private static final long SEQUENCE_WINDOW_MS = 4000;

    // ---- session state, guarded by LOCK; IPC never happens under it ----
    private static final Object LOCK = new Object();
    private static WeakReference<InputMethodService> serviceRef;
    private static volatile boolean sessionEligible;
    private static String lastEditorPkg;
    private static int lastInputType;
    private static volatile boolean hostComposing; // host composes by itself
    private static String ourComposing = ""; // letters we put in the editor
    private static String lastPinyin = "";
    private static long lastPinyinAt;
    private static long lastCommitAt;
    private static long commitSeq;           // increments per commit
    private static int clearToken;           // invalidates pending clears
    private static WeakReference<View> composingViewRef;

    /** One sequence tracker shared by both channels; the host may
     *  recreate candidate views per keystroke, so per-view tracking
     *  would never accumulate enough streak to trust a sequence. */
    private static final PinyinLogic.SequenceTracker TRACKER =
            new PinyinLogic.SequenceTracker();

    // ---- diagnostics (counters only, never pinyin content) ----
    private static volatile int diagTextSeen;
    private static volatile int diagDrawSeen;
    private static volatile int diagPinyinLike;
    private static volatile int diagSyncs;
    private static volatile String diagSubtype = "?";
    private static volatile long lastStatusAt;
    private static final Uri STATUS_URI = Uri.parse(
            "content://io.github.heisenberg.xiaoaiinline.status");

    private static final ThreadLocal<Boolean> IN_OUR_CALL =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    // Stale sync requests are dropped by sequence number. No lock is
    // held across the IPC, so there is no lock-ordering to deadlock.
    private static final AtomicLong SYNC_SEQ = new AtomicLong();

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** Concrete InputConnection classes already hooked (see below). */
    private static final Set<Class<?>> HOOKED_IC_CLASSES = new HashSet<>();

    private static void log(String msg) {
        try {
            Log.i(TAG, msg);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // Entry / hook installation (each hook independent, fail-open)
    // ------------------------------------------------------------------

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        log("loaded process=" + param.getProcessName());
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        self = this;
        hookLifecycle();
        hookTextView();
        hookDrawText();
        hookInputConnection();
        log("hooks installed");
    }

    private void hook(Method method, Hooker hooker, String name) {
        try {
            hook(method)
                    .setPriority(PRIORITY_DEFAULT)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(hooker);
        } catch (Throwable t) {
            log("hook skipped " + name + ": " + t.getClass().getSimpleName());
        }
    }

    private void hookLifecycle() {
        try {
            hook(InputMethodService.class.getMethod(
                            "onStartInput", EditorInfo.class, boolean.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            onSessionStart((InputMethodService) chain.getThisObject(),
                                    (EditorInfo) chain.getArgs().get(0), true);
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "onStartInput");
            hook(InputMethodService.class.getMethod(
                            "onStartInputView", EditorInfo.class, boolean.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            onSessionStart((InputMethodService) chain.getThisObject(),
                                    (EditorInfo) chain.getArgs().get(0), false);
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "onStartInputView");
            hook(InputMethodService.class.getMethod("onFinishInputView", boolean.class),
                    chain -> {
                        try {
                            onSessionEnd();
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }, "onFinishInputView");
            hook(InputMethodService.class.getMethod("onFinishInput"),
                    chain -> {
                        try {
                            onSessionEnd();
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }, "onFinishInput");
            hook(InputMethodService.class.getDeclaredMethod(
                            "onCurrentInputMethodSubtypeChanged",
                            InputMethodSubtype.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            onSubtypeChanged(
                                    (InputMethodService) chain.getThisObject());
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "onCurrentInputMethodSubtypeChanged");
        } catch (Throwable t) {
            log("lifecycle hooks skipped: " + t.getClass().getSimpleName());
        }
    }

    private void hookTextView() {
        try {
            hook(TextView.class.getMethod(
                            "setText", CharSequence.class, TextView.BufferType.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            Object view = chain.getThisObject();
                            Object text = chain.getArgs().get(0);
                            if (view instanceof TextView) {
                                onTextViewText((TextView) view,
                                        text == null ? "" : text.toString());
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "TextView.setText");
        } catch (Throwable t) {
            log("textview hook skipped: " + t.getClass().getSimpleName());
        }
    }

    private void hookDrawText() {
        try {
            hook(Canvas.class.getMethod("drawText",
                            String.class, float.class, float.class, Paint.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            Object text = chain.getArgs().get(0);
                            if (text != null) {
                                onDrawText((String) text);
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "Canvas.drawText(String)");
            hook(Canvas.class.getMethod("drawText",
                            CharSequence.class, int.class, int.class,
                            float.class, float.class, Paint.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            CharSequence cs = (CharSequence) chain.getArgs().get(0);
                            int start = (Integer) chain.getArgs().get(1);
                            int end = (Integer) chain.getArgs().get(2);
                            if (cs != null && end - start >= 2 && end - start <= 40
                                    && start >= 0 && end <= cs.length()) {
                                onDrawText(cs.subSequence(start, end).toString());
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "Canvas.drawText(CharSequence)");
        } catch (Throwable t) {
            log("drawtext hooks skipped: " + t.getClass().getSimpleName());
        }
    }

    private void hookInputConnection() {
        try {
            hook(InputConnectionWrapper.class.getMethod(
                            "setComposingText", CharSequence.class, int.class),
                    chain -> {
                        try {
                            if (!IN_OUR_CALL.get()) {
                                Object text = chain.getArgs().get(0);
                                onHostComposing(text == null ? "" : text.toString());
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }, "IC.setComposingText");
            hook(InputConnectionWrapper.class.getMethod(
                            "commitText", CharSequence.class, int.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            if (!IN_OUR_CALL.get()) {
                                Object text = chain.getArgs().get(0);
                                onHostCommit(text == null ? 0 : text.toString().length());
                            }
                        } catch (Throwable ignored) {
                        }
                        return r;
                    }, "IC.commitText");
            hook(InputConnectionWrapper.class.getMethod("finishComposingText"),
                    chain -> {
                        try {
                            if (!IN_OUR_CALL.get()) {
                                onHostFinishComposing(
                                        (InputConnectionWrapper) chain.getThisObject());
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }, "IC.finishComposingText");
        } catch (Throwable t) {
            log("inputconnection hooks skipped: " + t.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------
    // Session
    // ------------------------------------------------------------------

    private static void onSessionStart(InputMethodService service,
                                       EditorInfo info, boolean isStartInput) {
        boolean clearLetters = false;
        synchronized (LOCK) {
            serviceRef = new WeakReference<>(service);
            boolean eligible = info != null
                    && PinyinLogic.isEligibleInputType(info.inputType)
                    && !isEnglishSubtype(service);
            String pkg = info == null ? null : info.packageName;
            int type = info == null ? 0 : info.inputType;
            // onStartInput fires on every focus change (even to another
            // field in the same app with the same inputType), so always
            // reset there. onStartInputView usually follows it for the
            // same editor, so only reset there if the editor changed.
            if (isStartInput || !eligible || !sessionEligible
                    || type != lastInputType
                    || (pkg == null ? lastEditorPkg != null
                                     : !pkg.equals(lastEditorPkg))) {
                clearLetters = !ourComposing.isEmpty();
                resetLocked();
            }
            sessionEligible = eligible;
            lastEditorPkg = pkg;
            lastInputType = type;
            log("session eligible=" + eligible
                    + " inputType=0x" + Integer.toHexString(type));
        }
        if (clearLetters) {
            requestSync("");
        }
        hookConcreteInputConnection(service);
        reportStatus(service, true);
    }

    /**
     * Send diagnostic counters to the module app's StatusProvider so the
     * settings page can show where things stop. Throttled to 1/second
     * unless forced; counters only, never pinyin content. The provider
     * is the simplest cross-process channel that needs no extra
     * dependency (remote preferences would need the libxposed service
     * library in the app process).
     */
    private static void reportStatus(Context ctx, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastStatusAt < 1000) {
            return;
        }
        lastStatusAt = now;
        try {
            Bundle b = new Bundle();
            b.putBoolean("injected", true);
            b.putBoolean("eligible", sessionEligible);
            b.putBoolean("hostComposing", hostComposing);
            b.putString("subtype", diagSubtype);
            b.putInt("inputType", lastInputType);
            b.putInt("textSeen", diagTextSeen);
            b.putInt("drawSeen", diagDrawSeen);
            b.putInt("pinyinLike", diagPinyinLike);
            b.putInt("syncs", diagSyncs);
            b.putLong("at", now);
            ctx.getContentResolver().call(STATUS_URI, "status", null, b);
        } catch (Throwable ignored) {
        }
    }

    private static void reportStatusThrottled() {
        InputMethodService service =
                serviceRef == null ? null : serviceRef.get();
        if (service != null) {
            reportStatus(service, false);
        }
    }

    /** English keyboard subtype: never mirror English typing. */
    private static boolean isEnglishSubtype(InputMethodService service) {
        try {
            InputMethodManager imm = (InputMethodManager) service
                    .getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
            InputMethodSubtype subtype =
                    imm == null ? null : imm.getCurrentInputMethodSubtype();
            if (subtype == null) {
                return false;
            }
            String tag = subtype.getLanguageTag();
            if (tag == null || tag.isEmpty()) {
                tag = subtype.getLocale();
            }
            diagSubtype = tag == null ? "?" : tag;
            return tag != null && (tag.startsWith("en_") || tag.startsWith("en-")
                    || tag.equals("en"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void onSubtypeChanged(InputMethodService service) {
        boolean clearLetters = false;
        synchronized (LOCK) {
            clearLetters = !ourComposing.isEmpty();
            resetLocked();
            sessionEligible = sessionEligible && !isEnglishSubtype(service);
            log("subtype changed eligible=" + sessionEligible);
        }
        if (clearLetters) {
            requestSync("");
        }
    }

    /**
     * The framework normally hands the IME an InputConnectionWrapper,
     * which we already hook. If a host ever uses a concrete subclass or
     * a direct InputConnection implementation, hook that class too so
     * commit detection cannot be missed (missing a commit is the one
     * path that could delete committed hanzi).
     */
    private static void hookConcreteInputConnection(InputMethodService service) {
        try {
            InputConnection ic = service.getCurrentInputConnection();
            if (ic == null) {
                return;
            }
            Class<?> cls = ic.getClass();
            synchronized (HOOKED_IC_CLASSES) {
                if (cls == InputConnectionWrapper.class
                        || !HOOKED_IC_CLASSES.add(cls)) {
                    return;
                }
            }
            log("hooking concrete InputConnection " + cls.getSimpleName());
            if (self == null) return;
            self.hook(cls.getMethod("setComposingText", CharSequence.class, int.class),
                    chain -> {
                        try {
                            if (!IN_OUR_CALL.get()) {
                                Object text = chain.getArgs().get(0);
                                onHostComposing(text == null ? "" : text.toString());
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return chain.proceed();
                    }, "concreteIC.setComposingText");
            self.hook(cls.getMethod("commitText", CharSequence.class, int.class),
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            if (!IN_OUR_CALL.get()) {
                                Object text = chain.getArgs().get(0);
                                onHostCommit(text == null ? 0
                                        : text.toString().length());
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, "concreteIC.commitText");
        } catch (Throwable t) {
            log("concrete IC hook skipped: " + t.getClass().getSimpleName());
        }
    }

    /** Fail-open: any unexpected error resets to a clean, inert state. */
    private static void safeReset() {
        synchronized (LOCK) {
            resetLocked();
        }
    }

    private static void onSessionEnd() {
        boolean hadLetters;
        synchronized (LOCK) {
            hadLetters = !ourComposing.isEmpty();
            resetLocked();
            sessionEligible = false;
        }
        if (hadLetters) {
            requestSync(""); // never leave raw pinyin behind
        }
    }

    private static void resetLocked() {
        hostComposing = false;
        ourComposing = "";
        lastPinyin = "";
        lastPinyinAt = 0;
        lastCommitAt = 0;
        clearToken++;
        composingViewRef = null;
        TRACKER.reset();
    }

    // ------------------------------------------------------------------
    // Pinyin detection (TextView + Canvas channels)
    // ------------------------------------------------------------------

    private static void onTextViewText(TextView view, String raw) {
        // Fast reject before any allocation/locking: this callback fires
        // for every TextView in the IME, not just the candidate strip.
        if (!sessionEligible || hostComposing || IN_OUR_CALL.get()) {
            return;
        }
        if (raw.length() > 80) {
            return;
        }
        diagTextSeen++;
        String text = raw.trim();
        if (text.isEmpty() || !PinyinLogic.isPinyinLike(text)) {
            synchronized (LOCK) {
                View composingView =
                        composingViewRef == null ? null : composingViewRef.get();
                if (view == composingView) {
                    scheduleClearLocked();
                }
            }
            return;
        }
        if (!view.isShown()) {
            return;
        }
        onCandidate(text, view);
    }

    /**
     * Canvas channel for a custom-drawn candidate strip. drawText fires
     * many times per frame, so: ineligible session returns at once, the
     * charset/length pre-check rejects key labels and hanzi, identical
     * redraws are deduplicated inside the tracker, and a sync IPC only
     * happens when the trusted pinyin actually changes. Segmented or
     * per-syllable drawing simply never forms a trusted sequence
     * (miss, never misjudge). This channel has no "pinyin vanished"
     * signal, so cancelling relies on host commit/finish/session-end.
     */
    private static void onDrawText(String raw) {
        if (!sessionEligible || hostComposing || IN_OUR_CALL.get()) {
            return;
        }
        if (!PinyinLogic.isDrawCandidate(raw)) {
            return;
        }
        diagDrawSeen++;
        onCandidate(raw, null);
    }

    private static void onCandidate(String text, View view) {
        diagPinyinLike++;
        String toSync = null;
        synchronized (LOCK) {
            if (!sessionEligible || hostComposing) {
                return;
            }
            long now = System.currentTimeMillis();
            boolean trusted = TRACKER.feed(text, now, SEQUENCE_WINDOW_MS);
            if (!trusted) {
                // Same sequence continuing after a partial commit may
                // restart the tracker; trust it if it continues what
                // we last synced within a short window.
                trusted = !lastPinyin.isEmpty()
                        && now - lastPinyinAt <= 700
                        && PinyinLogic.isContinuation(lastPinyin, text)
                        && PinyinLogic.stripSeparators(text).length() >= 2;
            }
            if (!trusted) {
                return;
            }
            if (view != null) {
                composingViewRef = new WeakReference<>(view);
            }
            clearToken++; // cancel any pending clear
            lastPinyin = text;
            lastPinyinAt = now;
            if (!text.equals(ourComposing)) {
                ourComposing = text;
                toSync = text;
            }
        }
        if (toSync != null) {
            diagSyncs++;
            log("sync len=" + toSync.length());
            requestSync(toSync);
            reportStatusThrottled();
        }
    }

    /**
     * Caller holds LOCK. Pinyin vanished from the strip: either the user
     * cancelled (remove our letters) or a candidate was just committed
     * (Android already replaced the composing region; deleting anything
     * would eat hanzi). Wait briefly and let a commit win.
     */
    private static void scheduleClearLocked() {
        lastPinyin = "";
        composingViewRef = null;
        if (ourComposing.isEmpty()) {
            return;
        }
        final int token = ++clearToken;
        final long clearedAt = System.currentTimeMillis();
        final long seqAtClear = commitSeq;
        MAIN.postDelayed(() -> {
            boolean clear = false;
            synchronized (LOCK) {
                if (token != clearToken || !lastPinyin.isEmpty()) {
                    return; // superseded, or new pinyin already synced
                }
                if (commitSeq != seqAtClear
                        || clearedAt - lastCommitAt <= COMMIT_GRACE_MS) {
                    ourComposing = ""; // commit consumed the composing region
                    log("clear skipped: recent commit");
                    return;
                }
                if (!ourComposing.isEmpty()) {
                    ourComposing = "";
                    clear = true;
                }
            }
            if (clear) {
                log("cancel: removing letters");
                requestSync("");
            }
        }, CLEAR_DELAY_MS);
    }

    // ------------------------------------------------------------------
    // Host InputConnection events
    // ------------------------------------------------------------------

    private static void onHostComposing(String text) {
        synchronized (LOCK) {
            if (!sessionEligible || text.isEmpty()) {
                return;
            }
            if (!hostComposing) {
                log("host composes itself len=" + text.length()
                        + ", standing down this session");
            }
            hostComposing = true;
            ourComposing = "";
            lastPinyin = "";
        }
    }

    private static void onHostCommit(int commitLen) {
        synchronized (LOCK) {
            lastCommitAt = System.currentTimeMillis();
            commitSeq++;
            clearToken++; // pending cancel-clear must not delete hanzi
            if (!ourComposing.isEmpty()) {
                log("commit len=" + commitLen
                        + " replaced composing len=" + ourComposing.length());
                ourComposing = "";
            }
            // Keep lastPinyin: a following shorter/suffix update is the
            // remaining pinyin after a partial commit and must re-sync.
        }
    }

    private static void onHostFinishComposing(InputConnectionWrapper ic) {
        boolean clear;
        synchronized (LOCK) {
            clear = !ourComposing.isEmpty() && !hostComposing;
            if (clear) {
                ourComposing = "";
                lastPinyin = "";
            }
        }
        if (!clear) {
            return;
        }
        // finishComposingText() would commit our pinyin letters as text.
        // The host never created a composing region, so it means "none";
        // remove the letters first, then let its call proceed as a no-op.
        log("host finishComposing: clearing our letters first");
        IN_OUR_CALL.set(Boolean.TRUE);
        try {
            ic.setComposingText("", 1);
        } catch (Throwable ignored) {
        } finally {
            IN_OUR_CALL.set(Boolean.FALSE);
        }
    }

    // ------------------------------------------------------------------
    // Sync into editor (IPC, never under LOCK, stale requests dropped)
    // ------------------------------------------------------------------

    private static void requestSync(String pinyin) {
        long seq = SYNC_SEQ.incrementAndGet();
        if (seq != SYNC_SEQ.get()) {
            return; // superseded before we even started
        }
        try {
            InputMethodService service =
                    serviceRef == null ? null : serviceRef.get();
            if (service == null) {
                return;
            }
            InputConnection ic = service.getCurrentInputConnection();
            if (ic == null) {
                return;
            }
            IN_OUR_CALL.set(Boolean.TRUE);
            try {
                ic.setComposingText(pinyin, 1);
            } finally {
                IN_OUR_CALL.set(Boolean.FALSE);
            }
        } catch (Throwable t) {
            log("sync failed: " + t.getClass().getSimpleName());
        }
    }
}
