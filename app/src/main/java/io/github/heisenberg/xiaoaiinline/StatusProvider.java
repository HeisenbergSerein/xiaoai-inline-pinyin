package io.github.heisenberg.xiaoaiinline;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * Receives diagnostic counters from the IME process (where the module
 * hooks run) so the settings page can show where things stop.
 *
 * Exported because the sender is another app's process; the payload is
 * only sanitised counters/flags (never pinyin content), unknown keys
 * are dropped and numbers are clamped, so a stray caller can at worst
 * scribble on the diagnostic display.
 */
public final class StatusProvider extends ContentProvider {

    static final String PREFS = "diag";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (!"status".equals(method) || extras == null || getContext() == null) {
            return null;
        }
        SharedPreferences.Editor e =
                getContext().getSharedPreferences(PREFS, 0).edit();
        e.putBoolean("injected", extras.getBoolean("injected"));
        e.putBoolean("eligible", extras.getBoolean("eligible"));
        e.putBoolean("hostComposing", extras.getBoolean("hostComposing"));
        String subtype = extras.getString("subtype", "?");
        e.putString("subtype",
                subtype.length() > 32 ? subtype.substring(0, 32) : subtype);
        e.putInt("inputType", extras.getInt("inputType"));
        e.putInt("textSeen", clamp(extras.getInt("textSeen")));
        e.putInt("drawSeen", clamp(extras.getInt("drawSeen")));
        e.putInt("pinyinLike", clamp(extras.getInt("pinyinLike")));
        e.putInt("syncs", clamp(extras.getInt("syncs")));
        e.putLong("at", extras.getLong("at"));
        e.apply();
        return null;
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
