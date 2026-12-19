package io.github.heisenberg.xiaoaiinline;

import android.app.Application;
import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.inputmethodservice.InputMethodService;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.BoringLayout;
import android.text.Layout;
import android.text.TextDirectionHeuristic;
import android.text.StaticLayout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.style.UnderlineSpan;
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
 *  - Observation channels: TextView.setText, Canvas.drawText, and
 *    (the host keyboard is Jetpack Compose, whose text is drawn by
 *    native Skia and never reaches Java Canvas) Paint text measuring
 *    plus StaticLayout/Layout construction, all behind strict
 *    throttling: ineligible sessions return immediately, a charset /
 *    length pre-check rejects key labels and hanzi in O(1), identical
 *    redraws are deduplicated, no stack traces, no big allocations.
 *  - Logs contain event names and lengths only, never pinyin content.
 *  - Prefer missing a sync over misjudging: English words and key
 *    labels must never be written into the editor, and committed hanzi
 *    must never be deleted. When in doubt, do nothing.
 *
 * Mechanism: the candidate strip shows the raw pinyin; Compose still
 * measures and lays it out through Paint/Layout before drawing. When
 * a continuous typing sequence is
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
    private static volatile long sessionGen;  // bumps per session/reset
    private static WeakReference<View> composingViewRef;

    /** One sequence tracker shared by both channels; the host may
     *  recreate candidate views per keystroke, so per-view tracking
     *  would never accumulate enough streak to trust a sequence. */
    private static final PinyinLogic.SequenceTracker TRACKER =
            new PinyinLogic.SequenceTracker();

    // ---- diagnostics: cumulative counters, never reset by a session,
    // never pinyin content (length + character category only) ----
    private static volatile int diagTextRaw;
    private static volatile int diagTextSeen;
    private static volatile int diagDrawRaw;
    private static volatile int diagDrawSeen;
    private static volatile int diagLayoutSeen;
    private static volatile int diagLayoutCand;
    private static volatile int diagMeasureRaw;
    private static volatile int diagMeasureSeen;
    // Observation channels for onDrawText.
    private static final int CH_DRAW = 0;
    private static final int CH_MEASURE = 1;
    private static final int CH_LAYOUT = 2;
    private static volatile int diagPinyinLike;
    private static volatile int diagSyncs;
    private static volatile int diagSessions;
    private static volatile int diagLastLen = -1;
    private static volatile String diagLastCat = "-";
    private static volatile String diagSubtype = "?";
    private static volatile String diagProcess = "?";
    private static final StringBuilder HOOK_STATUS = new StringBuilder();
    private static volatile long lastStatusAt;
    // Recent-event ring buffer for the copy-log button. Event type,
    // channel, length and character category only; never content.
    private static final java.util.ArrayDeque<String> EVENT_LOG =
            new java.util.ArrayDeque<>();
    private static String lastEventKey = "";

    private static void event(String msg) {
        synchronized (EVENT_LOG) {
            if (msg.equals(lastEventKey)) {
                return; // dedupe identical repeats (redraws/measures)
            }
            lastEventKey = msg;
            EVENT_LOG.addLast(new java.text.SimpleDateFormat("HH:mm:ss",
                    java.util.Locale.US).format(new java.util.Date())
                    + " " + msg);
            while (EVENT_LOG.size() > 200) {
                EVENT_LOG.pollFirst();
            }
        }
    }
    private static volatile boolean observerRegistered;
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
        diagProcess = param.getProcessName();
        log("loaded process=" + diagProcess);
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName())) {
            return;
        }
        self = this;
        hookByName(Application.class, "onCreate", chain -> {
            Object r = chain.proceed();
            try {
                appContext = (Application) chain.getThisObject();
                reportStatus(appContext, true);
            } catch (Throwable ignored) {
            }
            return r;
        });
        hookLifecycle();
        hookTextView();
        hookDrawText();
        hookLayoutAndMeasure();
        hookInputConnection();
        log("hooks installed");
    }

    private void hook(Method method, Hooker hooker, String name) {
        try {
            hook(method)
                    .setPriority(PRIORITY_DEFAULT)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(hooker);
            recordHook(name, "ok");
        } catch (Throwable t) {
            recordHook(name, "FAIL:" + t.getClass().getSimpleName());
            log("hook skipped " + name + ": " + t.getClass().getSimpleName());
        }
    }

    /** Reflective lookup + hook, recording success/failure per hook so
     *  a silently missing hook is visible on the diagnostics page. */
    private void hookByName(Class<?> cls, String name, Hooker hooker,
                            Class<?>... params) {
        try {
            hook(cls.getDeclaredMethod(name, params), hooker,
                    cls.getSimpleName() + "." + name + "/" + params.length);
        } catch (Throwable t) {
            recordHook(cls.getSimpleName() + "." + name + "/" + params.length,
                    "FAIL:" + t.getClass().getSimpleName());
            log("hook lookup skipped " + cls.getSimpleName() + "." + name
                    + ": " + t.getClass().getSimpleName());
        }
    }

    private static void recordHook(String name, String result) {
        synchronized (HOOK_STATUS) {
            HOOK_STATUS.append(name).append('=').append(result).append(' ');
        }
    }

    private void hookLifecycle() {
            hookByName(InputMethodService.class, "onStartInput",
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            onSessionStart((InputMethodService) chain.getThisObject(),
                                    (EditorInfo) chain.getArgs().get(0), true);
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, EditorInfo.class, boolean.class);
            hookByName(InputMethodService.class, "onStartInputView",
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            onSessionStart((InputMethodService) chain.getThisObject(),
                                    (EditorInfo) chain.getArgs().get(0), false);
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, EditorInfo.class, boolean.class);
            hookByName(InputMethodService.class, "onFinishInputView",
                    chain -> {
                        try {
                            onSessionEnd();
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }, boolean.class);
            hookByName(InputMethodService.class, "onFinishInput",
                    chain -> {
                        try {
                            onSessionEnd();
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    });
            hookByName(InputMethodService.class,
                    "onCurrentInputMethodSubtypeChanged",
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            onSubtypeChanged(
                                    (InputMethodService) chain.getThisObject());
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, InputMethodSubtype.class);
    }

    private void hookTextView() {
            hookByName(TextView.class, "setText",
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            Object view = chain.getThisObject();
                            CharSequence text =
                                    (CharSequence) chain.getArgs().get(0);
                            // Length pre-check before toString().
                            if (view instanceof TextView
                                    && (text == null || text.length() <= 80)) {
                                onTextViewText((TextView) view,
                                        text == null ? "" : text.toString());
                            } else {
                                diagTextRaw++;
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, CharSequence.class, TextView.BufferType.class);
        hookByName(TextView.class, "append", chain -> {
            Object r = chain.proceed();
            try {
                Object view = chain.getThisObject();
                Object text = chain.getArgs().get(0);
                if (view instanceof TextView && text != null) {
                    onTextViewText((TextView) view, text.toString());
                }
            } catch (Throwable ignored) {
                safeReset();
            }
            return r;
        }, CharSequence.class);
    }

    private void hookDrawText() {
            hookByName(Canvas.class, "drawText",
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            diagDrawRaw++;
                            Object text = chain.getArgs().get(0);
                            if (text != null) {
                                onDrawText((String) text, CH_DRAW);
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, String.class, float.class, float.class, Paint.class);
            hookByName(Canvas.class, "drawText",
                    chain -> {
                        Object r = chain.proceed();
                        try {
                            diagDrawRaw++;
                            CharSequence cs = (CharSequence) chain.getArgs().get(0);
                            int start = (Integer) chain.getArgs().get(1);
                            int end = (Integer) chain.getArgs().get(2);
                            if (cs != null && end - start >= 2 && end - start <= 40
                                    && start >= 0 && end <= cs.length()) {
                                onDrawText(cs.subSequence(start, end).toString(), CH_DRAW);
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    }, CharSequence.class, int.class, int.class,
                            float.class, float.class, Paint.class);
        // Remaining drawText overloads. Same O(1) pre-check in onDrawText;
        // raw counter increments before filtering so diagnostics can tell
        // "hook never fired" from "fired but nothing pinyin-like".
        hookByName(Canvas.class, "drawText", chain -> {
            Object r = chain.proceed();
            try {
                char[] text = (char[]) chain.getArgs().get(0);
                int index = (Integer) chain.getArgs().get(1);
                int count = (Integer) chain.getArgs().get(2);
                diagDrawRaw++;
                if (text != null && count >= 2 && count <= 40
                        && index >= 0 && index + count <= text.length) {
                    onDrawText(new String(text, index, count), CH_DRAW);
                }
            } catch (Throwable ignored) {
                safeReset();
            }
            return r;
        }, char[].class, int.class, int.class,
                float.class, float.class, Paint.class);
        hookByName(Canvas.class, "drawText", chain -> {
            Object r = chain.proceed();
            try {
                String text = (String) chain.getArgs().get(0);
                int start = (Integer) chain.getArgs().get(1);
                int end = (Integer) chain.getArgs().get(2);
                diagDrawRaw++;
                if (text != null && end - start >= 2 && end - start <= 40
                        && start >= 0 && end <= text.length()) {
                    onDrawText(text.substring(start, end), CH_DRAW);
                }
            } catch (Throwable ignored) {
                safeReset();
            }
            return r;
        }, String.class, int.class, int.class,
                float.class, float.class, Paint.class);
        // Layout.draw() (TextView and Compose text) reaches the canvas
        // through the hidden drawTextRun, not the public drawText
        // overloads; hook it reflectively, failure is recorded.
        hookByName(Canvas.class, "drawTextRun", chain -> {
            Object r = chain.proceed();
            try {
                diagDrawRaw++;
                Object text = chain.getArgs().get(0);
                int index = (Integer) chain.getArgs().get(1);
                int count = (Integer) chain.getArgs().get(2);
                if (text instanceof char[]) {
                    char[] chars = (char[]) text;
                    if (count >= 2 && count <= 40 && index >= 0
                            && index + count <= chars.length) {
                        onDrawText(new String(chars, index, count), CH_DRAW);
                    }
                } else if (text instanceof CharSequence) {
                    CharSequence cs = (CharSequence) text;
                    if (count >= 2 && count <= 40 && index >= 0
                            && index + count <= cs.length()) {
                        onDrawText(cs.subSequence(index, index + count)
                                .toString(), CH_DRAW);
                    }
                }
            } catch (Throwable ignored) {
                safeReset();
            }
            return r;
        }, char[].class, int.class, int.class, int.class, int.class,
                float.class, float.class, boolean.class, Paint.class);
        hookByName(Canvas.class, "drawTextRun", chain -> {
            Object r = chain.proceed();
            try {
                diagDrawRaw++;
                CharSequence cs = (CharSequence) chain.getArgs().get(0);
                int start = (Integer) chain.getArgs().get(1);
                int end = (Integer) chain.getArgs().get(2);
                if (cs != null && end - start >= 2 && end - start <= 40
                        && start >= 0 && end <= cs.length()) {
                    onDrawText(cs.subSequence(start, end).toString(), CH_DRAW);
                }
            } catch (Throwable ignored) {
                safeReset();
            }
            return r;
        }, CharSequence.class, int.class, int.class, int.class, int.class,
                float.class, float.class, boolean.class, Paint.class);
        // StaticLayout construction carries the full text once per
        // candidate update (Compose and custom candidate views).
        hookByName(StaticLayout.Builder.class, "obtain", chain -> {
            Object r = chain.proceed();
            try {
                diagLayoutSeen++;
                CharSequence cs = (CharSequence) chain.getArgs().get(0);
                int start = (Integer) chain.getArgs().get(1);
                int end = (Integer) chain.getArgs().get(2);
                if (PinyinLogic.isDrawCandidate(cs, start, end)) {
                    onDrawText(cs.subSequence(start, end).toString(), CH_LAYOUT);
                }
            } catch (Throwable ignored) {
                safeReset();
            }
            return r;
        }, CharSequence.class, int.class, int.class,
                TextPaint.class, int.class);
    }

    /**
     * Every Layout (Static/Dynamic/Boring, hence TextView and Compose
     * text) carries its full text through this constructor, and any
     * custom-drawn strip measures its pinyin with Paint before drawing.
     * Both are cheap observation points: length + charset pre-check
     * rejects hanzi candidates and key labels before any real work.
     */
    private void hookLayoutAndMeasure() {
        try {
            hook(Layout.class.getDeclaredConstructor(CharSequence.class,
                            TextPaint.class, int.class, Layout.Alignment.class,
                            float.class, float.class))
                    .setPriority(PRIORITY_DEFAULT)
                    .setExceptionMode(ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object r = chain.proceed();
                        try {
                            diagLayoutSeen++;
                            CharSequence cs =
                                    (CharSequence) chain.getArgs().get(0);
                            if (cs != null && PinyinLogic.isDrawCandidate(
                                    cs, 0, cs.length())) {
                                onDrawText(cs.toString(), CH_LAYOUT);
                            }
                        } catch (Throwable ignored) {
                            safeReset();
                        }
                        return r;
                    });
            recordHook("Layout.<init>", "ok");
        } catch (Throwable t) {
            recordHook("Layout.<init>",
                    "FAIL:" + t.getClass().getSimpleName());
        }
        hookPaintMeasure();
        hookBoringLayout();
    }

    /** Compose simple-text path may go through BoringLayout.isBoring
     *  (host dex shows direct calls); same pre-check as measure. */
    private void hookBoringLayout() {
        hookByName(BoringLayout.class, "isBoring", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0), -1, -1);
            return r;
        }, CharSequence.class, TextPaint.class,
                BoringLayout.Metrics.class);
        hookByName(BoringLayout.class, "isBoring", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0), -1, -1);
            return r;
        }, CharSequence.class, TextPaint.class,
                TextDirectionHeuristic.class, boolean.class,
                BoringLayout.Metrics.class);
    }

    /**
     * Compose text layout measures every run before native Skia draws
     * it, so Paint's text-measure surface sees the composing pinyin
     * even though Canvas.drawText never fires. All overloads share one
     * extractor: closed channel returns at once, the range pre-check
     * scans in place (no substring for hanzi/labels), and only a
     * pinyin-shaped string reaches the sequence tracker.
     */
    private void hookPaintMeasure() {
        // measureText: (String) (String,int,int) (CharSequence,int,int)
        //              (char[],int,int)
        hookByName(Paint.class, "measureText", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0), -1, -1);
            return r;
        }, String.class);
        hookByName(Paint.class, "measureText", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, String.class, int.class, int.class);
        hookByName(Paint.class, "measureText", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, CharSequence.class, int.class, int.class);
        hookByName(Paint.class, "measureText", chain -> {
            Object r = chain.proceed();
            onMeasureChars(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, char[].class, int.class, int.class);
        // breakText: (String,boolean,float,float[])
        //            (CharSequence,int,int,boolean,float,float[])
        //            (char[],int,int,float,float[])
        hookByName(Paint.class, "breakText", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0), -1, -1);
            return r;
        }, String.class, boolean.class, float.class, float[].class);
        hookByName(Paint.class, "breakText", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, CharSequence.class, int.class, int.class,
                boolean.class, float.class, float[].class);
        hookByName(Paint.class, "breakText", chain -> {
            Object r = chain.proceed();
            onMeasureChars(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, char[].class, int.class, int.class, float.class, float[].class);
        // getTextWidths: (String,float[]) (String,int,int,float[])
        //                (CharSequence,int,int,float[])
        //                (char[],int,int,float[])
        hookByName(Paint.class, "getTextWidths", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0), -1, -1);
            return r;
        }, String.class, float[].class);
        hookByName(Paint.class, "getTextWidths", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, String.class, int.class, int.class, float[].class);
        hookByName(Paint.class, "getTextWidths", chain -> {
            Object r = chain.proceed();
            onMeasureArg(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, CharSequence.class, int.class, int.class, float[].class);
        hookByName(Paint.class, "getTextWidths", chain -> {
            Object r = chain.proceed();
            onMeasureChars(chain.getArgs().get(0),
                    (Integer) chain.getArgs().get(1),
                    (Integer) chain.getArgs().get(2));
            return r;
        }, char[].class, int.class, int.class, float[].class);
    }

    /** True when observation must not run at all (host composes, our
     *  own call, or a known-ineligible session). A UI-only process has
     *  no service yet; it forwards and the IME process re-checks. */
    private static boolean channelClosed() {
        return hostComposing || IN_OUR_CALL.get()
                || (!sessionEligible && serviceRef != null);
    }

    /** start/end of -1 means the whole string. */
    private static void onMeasureArg(Object text, int start, int end) {
        try {
            if (channelClosed() || !(text instanceof CharSequence)) {
                return;
            }
            diagMeasureRaw++;
            CharSequence cs = (CharSequence) text;
            int a = start < 0 ? 0 : start;
            int b = end < 0 ? cs.length() : end;
            if (PinyinLogic.isDrawCandidate(cs, a, b)) {
                onDrawText(cs.subSequence(a, b).toString(), CH_MEASURE);
            }
        } catch (Throwable ignored) {
            safeReset();
        }
    }

    private static void onMeasureChars(Object text, int index, int count) {
        try {
            if (channelClosed() || !(text instanceof char[])) {
                return;
            }
            diagMeasureRaw++;
            char[] chars = (char[]) text;
            if (PinyinLogic.isDrawCandidate(chars, index, count)) {
                onDrawText(new String(chars, index, count), CH_MEASURE);
            }
        } catch (Throwable ignored) {
            safeReset();
        }
    }

    private void hookInputConnection() {
        hookIcClass(InputConnectionWrapper.class, "wrapperIC");
    }

    /**
     * Host InputConnection events. Critical v5 finding: syncs happened
     * but letters never showed. The host (which does not compose
     * pinyin itself) plausibly calls finishComposingText() or
     * setComposingText("") as per-key cleanup; either wipes the
     * composing region we just wrote, and v5 neither logged nor
     * blocked it (finish even triggered our own clear first). When
     * the letters in the editor are ours and the host is not
     * composing, swallow those clears: for the host they are no-ops
     * ("no composing region"), for us they are the whole feature.
     * A non-empty host commit still proceeds and replaces our letters
     * with hanzi, exactly as intended.
     */
    private void hookIcClass(Class<?> cls, String tag) {
        try {
            hook(cls.getMethod("setComposingText", CharSequence.class, int.class),
                    chain -> {
                        Object text = chain.getArgs().get(0);
                        String t = text == null ? "" : text.toString();
                        if (!IN_OUR_CALL.get()) {
                            event("hostSetComposing len=" + t.length());
                            if (t.isEmpty() && swallowHostClear()) {
                                event("hostSetComposingEmpty swallowed");
                                return Boolean.TRUE;
                            }
                            onHostComposing(t);
                        }
                        return chain.proceed();
                    }, tag + ".setComposingText");
            hook(cls.getMethod("commitText", CharSequence.class, int.class),
                    chain -> {
                        Object text = chain.getArgs().get(0);
                        int len = text == null ? 0 : text.toString().length();
                        if (!IN_OUR_CALL.get() && len == 0 && swallowHostClear()) {
                            event("hostCommitEmpty swallowed");
                            return Boolean.TRUE;
                        }
                        Object r = chain.proceed();
                        try {
                            if (!IN_OUR_CALL.get()) {
                                onHostCommit(len);
                            }
                        } catch (Throwable ignored) {
                        }
                        return r;
                    }, tag + ".commitText");
            hook(cls.getMethod("finishComposingText"),
                    chain -> {
                        if (!IN_OUR_CALL.get()) {
                            event("hostFinishComposing");
                            if (swallowHostClear()) {
                                event("hostFinish swallowed");
                                return Boolean.TRUE;
                            }
                        }
                        return chain.proceed();
                    }, tag + ".finishComposingText");
            hook(cls.getMethod("deleteSurroundingText", int.class, int.class),
                    chain -> {
                        if (!IN_OUR_CALL.get()) {
                            event("hostDeleteSurrounding before="
                                    + chain.getArgs().get(0) + " after="
                                    + chain.getArgs().get(1));
                        }
                        return chain.proceed();
                    }, tag + ".deleteSurroundingText");
        } catch (Throwable t) {
            log("IC hook skipped " + tag + ": " + t.getClass().getSimpleName());
            recordHook(tag, "FAIL:" + t.getClass().getSimpleName());
        }
    }

    /** True when the composing region holds our letters and the host
     *  is not composing itself, so a host clear must not reach it. */
    private static boolean swallowHostClear() {
        synchronized (LOCK) {
            return sessionEligible && !hostComposing && !ourComposing.isEmpty();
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
            // Restart/focus transients sometimes arrive with null or
            // TYPE_NULL info (or the IME's own internal view) while
            // the real editor is unchanged; that flipped eligible
            // false and reset state mid-typing. Keep the session only
            // when it still looks like the same editor; a genuine
            // switch to another app's TYPE_NULL field stays ineligible.
            if (!eligible && sessionEligible
                    && (info == null || info.inputType == 0)
                    && (info == null || info.packageName == null
                        || info.packageName.equals(lastEditorPkg)
                        || TARGET_PACKAGE.equals(info.packageName))) {
                eligible = true;
            }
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
            if (isStartInput) {
                diagSessions++;
            }
            event("session " + (isStartInput ? "startInput" : "startInputView")
                    + " eligible=" + eligible + " subtype=" + diagSubtype
                    + " inputType=0x" + Integer.toHexString(type));
            log("session eligible=" + eligible
                    + " inputType=0x" + Integer.toHexString(type));
        }
        if (clearLetters) {
            requestSync("");
        }
        hookConcreteInputConnection(service);
        registerCandidateObserver(service);
        reportStatus(service, true);
    }

    /**
     * If the keyboard UI lives in another process of com.xiaomi.type,
     * that process sees the pinyin but has no InputConnection. It
     * forwards trusted candidates through StatusProvider; this process
     * (the one with the IME service) observes and syncs them. In the
     * common single-process case this never fires.
     */
    private static void registerCandidateObserver(InputMethodService service) {
        if (observerRegistered) {
            return;
        }
        observerRegistered = true;
        try {
            service.getContentResolver().registerContentObserver(
                    STATUS_URI, false, new ContentObserver(MAIN) {
                        @Override
                        public void onChange(boolean selfChange) {
                            onRemoteCandidate(service);
                        }
                    });
        } catch (Throwable ignored) {
            observerRegistered = false;
        }
    }

    private static void onRemoteCandidate(InputMethodService service) {
        try {
            Bundle b = service.getContentResolver()
                    .call(STATUS_URI, "getCandidate", null, null);
            if (b == null) {
                return;
            }
            String text = b.getString("text", "");
            long at = b.getLong("at", 0);
            if (text.isEmpty()
                    || System.currentTimeMillis() - at > 3000
                    || !PinyinLogic.isPinyinLike(text)) {
                return;
            }
            synchronized (LOCK) {
                if (!sessionEligible || hostComposing
                        || text.equals(ourComposing)) {
                    return;
                }
                ourComposing = text;
                lastPinyin = text;
                lastPinyinAt = System.currentTimeMillis();
            }
            diagSyncs++;
            log("remote sync len=" + text.length());
            requestSync(text);
            reportStatus(service, false);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Send diagnostic counters to the module app's StatusProvider so the
     * settings page can show where things stop. Throttled to 1/second
     * unless forced; counters only, never pinyin content. The provider
     * is the simplest cross-process channel that needs no extra
     * dependency (remote preferences would need the libxposed service
     * library in the app process).
     */
    private static volatile boolean reportScheduled;

    private static void reportStatus(Context ctx, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - lastStatusAt < 1000) {
            // Trailing report so the last counters are never lost
            // inside the throttle window.
            if (!reportScheduled) {
                reportScheduled = true;
                MAIN.postDelayed(() -> {
                    reportScheduled = false;
                    reportStatusThrottledForce();
                }, 1100);
            }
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
            b.putInt("textRaw", diagTextRaw);
            b.putInt("textSeen", diagTextSeen);
            b.putInt("drawRaw", diagDrawRaw);
            b.putInt("drawSeen", diagDrawSeen);
            b.putInt("layoutSeen", diagLayoutSeen);
            b.putInt("layoutCand", diagLayoutCand);
            b.putInt("measureRaw", diagMeasureRaw);
            b.putInt("measureSeen", diagMeasureSeen);
            b.putInt("pinyinLike", diagPinyinLike);
            b.putInt("syncs", diagSyncs);
            b.putInt("sessions", diagSessions);
            b.putInt("lastLen", diagLastLen);
            b.putString("lastCat", diagLastCat);
            b.putString("process", diagProcess);
            synchronized (HOOK_STATUS) {
                b.putString("hooks", HOOK_STATUS.toString());
            }
            synchronized (EVENT_LOG) {
                b.putString("log", String.join("\n", EVENT_LOG));
            }
            b.putLong("at", now);
            ctx.getContentResolver().call(STATUS_URI, "status", null, b);
        } catch (Throwable ignored) {
        }
    }

    private static void reportStatusThrottled() {
        InputMethodService service =
                serviceRef == null ? null : serviceRef.get();
        Context ctx = service != null ? service : appContext;
        if (ctx != null) {
            reportStatus(ctx, false);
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
                        || HOOKED_IC_CLASSES.contains(cls)) {
                    return;
                }
            }
            log("hooking concrete InputConnection " + cls.getSimpleName());
            if (self == null) return;
            synchronized (HOOKED_IC_CLASSES) {
                HOOKED_IC_CLASSES.add(cls);
            }
            self.hookIcClass(cls, "concreteIC");
        } catch (Throwable t) {
            log("concrete IC hook skipped: " + t.getClass().getSimpleName());
        }
    }

    /** Fail-open: any unexpected error resets to a clean, inert state. */
    private static void safeReset() {
        String from = "?";
        try {
            StackTraceElement[] st = new Throwable().getStackTrace();
            if (st.length > 1) {
                from = st[1].getMethodName();
            }
        } catch (Throwable ignored) {
        }
        event("safeReset from=" + from);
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
        reportStatusThrottledForce();
    }

    private static void reportStatusThrottledForce() {
        InputMethodService service =
                serviceRef == null ? null : serviceRef.get();
        if (service != null) {
            reportStatus(service, true);
        }
    }

    private static void resetLocked() {
        sessionGen++;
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
        // Raw counter first: diagnostics must distinguish "hook never
        // fired" from "fired but filtered". Counting is O(1); the
        // expensive checks below still gate on eligibility.
        diagTextRaw++;
        if (hostComposing || IN_OUR_CALL.get()) {
            return;
        }
        if (raw.length() > 80) {
            return;
        }
        if (!sessionEligible && serviceRef != null) {
            return; // known ineligible session (password/English)
        }
        diagTextSeen++;
        diagLastLen = raw.trim().length();
        diagLastCat = PinyinLogic.categorize(raw.trim());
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
    private static void onDrawText(String raw, int channel) {
        if (channelClosed()) {
            return;
        }
        if (!PinyinLogic.isDrawCandidate(raw)) {
            return;
        }
        if (channel == CH_MEASURE) {
            diagMeasureSeen++;
        } else if (channel == CH_LAYOUT) {
            diagLayoutCand++;
        } else {
            diagDrawSeen++;
        }
        diagLastLen = raw.length();
        diagLastCat = PinyinLogic.categorize(raw);
        onCandidate(raw, null);
    }

    private static void onCandidate(String text, View view) {
        diagPinyinLike++;
        event("candidate len=" + text.length() + " cat="
                + PinyinLogic.categorize(text));
        String toSync = null;
        boolean forward = false;
        synchronized (LOCK) {
            if (hostComposing) {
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
                reportStatusThrottled();
                return;
            }
            if (view != null) {
                composingViewRef = new WeakReference<>(view);
            }
            clearToken++; // cancel any pending clear
            lastPinyin = text;
            lastPinyinAt = now;
            if (!sessionEligible) {
                // UI-only process: no InputConnection here. Forward to
                // the IME process via StatusProvider (it re-checks
                // eligibility before syncing, so English/password
                // sessions still never receive letters).
                forward = serviceRef == null;
            } else if (!text.equals(ourComposing)) {
                ourComposing = text;
                toSync = text;
            }
        }
        if (forward) {
            forwardCandidate(text);
        }
        if (toSync != null) {
            diagSyncs++;
            event("sync len=" + toSync.length());
            log("sync len=" + toSync.length());
            requestSync(toSync);
        }
        reportStatusThrottled();
    }

    /** Send a trusted candidate to the IME process. Needs a Context;
     *  in a UI-only process we may not have the service, so use the
     *  application context captured at package-ready time if present. */
    private static volatile Context appContext;

    private static void forwardCandidate(String text) {
        Context ctx = appContext;
        if (ctx == null) {
            InputMethodService service =
                    serviceRef == null ? null : serviceRef.get();
            ctx = service;
        }
        if (ctx == null) {
            return;
        }
        try {
            Bundle b = new Bundle();
            b.putString("text", text);
            b.putLong("at", System.currentTimeMillis());
            ctx.getContentResolver().call(STATUS_URI, "candidate", null, b);
        } catch (Throwable ignored) {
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
                event("hostComposing len=" + text.length());
                log("host composes itself len=" + text.length()
                        + ", standing down this session");
            }
            hostComposing = true;
            ourComposing = "";
            lastPinyin = "";
        }
    }

    private static void onHostCommit(int commitLen) {
        event("hostCommit len=" + commitLen);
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

    // ------------------------------------------------------------------
    // Sync into editor (IPC, never under LOCK, stale requests dropped)
    // ------------------------------------------------------------------

    private static void requestSync(String pinyin) {
        final long seq = SYNC_SEQ.incrementAndGet();
        final long gen = sessionGen;
        // Measure hooks may fire off the IME main thread; always write
        // on the main thread and re-fetch the current connection there,
        // so we never write to a stale editor or race a session switch.
        Runnable task = () -> {
            if (seq != SYNC_SEQ.get()) {
                return; // superseded
            }
            if (!pinyin.isEmpty() && gen != sessionGen) {
                event("sync dropped genChanged len=" + pinyin.length());
                return;
            }
            try {
                InputMethodService service =
                        serviceRef == null ? null : serviceRef.get();
                if (service == null) {
                    event("syncFail service=null len=" + pinyin.length());
                    onSyncFailed(pinyin);
                    return;
                }
                InputConnection ic = service.getCurrentInputConnection();
                if (ic == null) {
                    event("syncFail ic=null len=" + pinyin.length());
                    onSyncFailed(pinyin);
                    return;
                }
                boolean ok;
                IN_OUR_CALL.set(Boolean.TRUE);
                try {
                    CharSequence text = pinyin;
                    if (!pinyin.isEmpty()) {
                        SpannableString ss = new SpannableString(pinyin);
                        ss.setSpan(new UnderlineSpan(), 0, pinyin.length(),
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        text = ss;
                    }
                    ok = ic.setComposingText(text, 1);
                } finally {
                    IN_OUR_CALL.set(Boolean.FALSE);
                }
                event("syncResult ok=" + ok + " len=" + pinyin.length()
                        + " ic=" + ic.getClass().getSimpleName());
                if (!ok) {
                    onSyncFailed(pinyin);
                }
            } catch (Throwable t) {
                event("syncFail exc=" + t.getClass().getSimpleName()
                        + " len=" + pinyin.length());
                log("sync failed: " + t.getClass().getSimpleName());
                onSyncFailed(pinyin);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN.post(task);
        }
    }

    /** A failed sync must not leave ourComposing claiming letters are
     *  in the editor, or the same candidate would never retry. */
    private static void onSyncFailed(String pinyin) {
        if (pinyin.isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            if (pinyin.equals(ourComposing)) {
                ourComposing = "";
            }
        }
    }
}
