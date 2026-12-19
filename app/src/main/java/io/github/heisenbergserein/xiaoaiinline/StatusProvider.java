package io.github.heisenbergserein.xiaoaiinline;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Receives diagnostic counters from the IME process (where the module
 * hooks run) so the settings page can show where things stop, and
 * relays trusted pinyin candidates from a UI-only process to the IME
 * process when the keyboard UI lives apart from the service.
 *
 * Exported because the sender is another app's process; diagnostic
 * payloads are sanitised counters/flags only (never pinyin content),
 * unknown keys are dropped and numbers clamped, so a stray caller can
 * at worst scribble on the diagnostic display. The candidate relay
 * stores one transient pinyin string (letters/apostrophe only,
 * validated again by the receiver) and clears it on read.
 */
public final class StatusProvider extends ContentProvider {

    static final String PREFS = "diag";

    private static final String[] COUNTERS = {
            "textRaw", "textSeen", "drawRaw", "drawSeen", "layoutSeen",
            "layoutCand", "measureRaw", "measureSeen",
            "pinyinLike", "syncs", "sessions"};

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (getContext() == null) {
            return null;
        }
        SharedPreferences prefs =
                getContext().getSharedPreferences(PREFS, 0);
        if ("candidate".equals(method) && extras != null) {
            String text = extras.getString("text", "");
            // Only pinyin-shaped strings may be relayed.
            if (text.length() >= 2 && text.length() <= 40
                    && PinyinLogic.isPinyinLike(text)) {
                prefs.edit()
                        .putString("candidate", text)
                        .putLong("candidateAt", extras.getLong("at"))
                        .apply();
                getContext().getContentResolver().notifyChange(
                        Uri.parse("content://io.github.heisenbergserein"
                                + ".xiaoaiinline.status"), null);
            }
            return null;
        }
        if ("getCandidate".equals(method)) {
            Bundle out = new Bundle();
            out.putString("text", prefs.getString("candidate", ""));
            out.putLong("at", prefs.getLong("candidateAt", 0));
            prefs.edit().remove("candidate").remove("candidateAt").apply();
            return out;
        }
        if (!"status".equals(method) || extras == null) {
            return null;
        }
        SharedPreferences.Editor e = prefs.edit();
        e.putBoolean("injected", extras.getBoolean("injected"));
        e.putBoolean("eligible", extras.getBoolean("eligible"));
        e.putBoolean("hostComposing", extras.getBoolean("hostComposing"));
        e.putString("subtype", trunc(extras.getString("subtype", "?")));
        e.putInt("inputType", extras.getInt("inputType"));
        // Counters merge by max: several host processes may report,
        // and a fresh process must not wipe another's cumulative counts.
        for (String key : COUNTERS) {
            e.putInt(key, Math.max(prefs.getInt(key, 0),
                    clamp(extras.getInt(key))));
        }
        e.putInt("lastLen", extras.getInt("lastLen", -1));
        e.putString("lastCat", trunc(extras.getString("lastCat", "-")));
        e.putString("process", trunc(extras.getString("process", "?")));
        String hooks = extras.getString("hooks", "");
        if (!hooks.isEmpty()) {
            e.putString("hooks",
                    hooks.length() > 600 ? hooks.substring(0, 600) : hooks);
        }
        String log = extras.getString("log", "");
        if (!log.isEmpty()) {
            e.putString("log",
                    log.length() > 12000 ? log.substring(log.length() - 12000) : log);
        }
        e.putLong("at", extras.getLong("at"));
        e.apply();
        return null;
    }

    private static String trunc(String s) {
        return s == null ? "?" : s.length() > 32 ? s.substring(0, 32) : s;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(v, 1_000_000));
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
