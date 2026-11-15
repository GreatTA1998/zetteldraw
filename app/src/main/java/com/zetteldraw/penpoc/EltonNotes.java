package com.zetteldraw.penpoc;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Offline queue for Settings → Message Elton (`POST /sync/device-log`, kind=note). */
public final class EltonNotes {
    private static final String PREFS = "elton_notes";
    private static final String KEY = "pending";

    private EltonNotes() {
    }

    public static boolean enqueue(Context context, String text) {
        String body = text == null ? "" : text.trim();
        if (body.isEmpty()) {
            return false;
        }
        try {
            JSONArray pending = new JSONArray(prefs(context).getString(KEY, "[]"));
            pending.put(body);
            prefs(context).edit().putString(KEY, pending.toString()).apply();
        } catch (JSONException e) {
            LaunchLog.mark("elton note queue failed: " + e.getMessage());
            return false;
        }
        LaunchLog.mark("elton note queued (" + body.length() + " chars)");
        return true;
    }

    public static List<String> pending(Context context) {
        try {
            JSONArray pending = new JSONArray(prefs(context).getString(KEY, "[]"));
            ArrayList<String> out = new ArrayList<>(pending.length());
            for (int i = 0; i < pending.length(); i++) {
                out.add(pending.getString(i));
            }
            return out;
        } catch (JSONException e) {
            LaunchLog.mark("elton note read failed: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    public static void clear(Context context) {
        prefs(context).edit().remove(KEY).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
