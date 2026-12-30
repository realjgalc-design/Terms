package com.termux.app.ssh;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Remembers which terminal tabs are saved SSH/SFTP connections, so they can be reopened after
 * Android kills the app.
 *
 * A tab is added when the connection manager opens it and removed when the tab ends normally
 * (see TermuxService.onTermuxSessionExited). If the process is killed, nothing removes them, so
 * on the next cold start {@link #takePending} returns exactly the tabs that were lost.
 */
public class SshSessionTracker {

    private static final String PREFS = "ssh_open_sessions";
    private static final String KEY = "sessions";

    public static class Entry {
        public final String handle;
        public final String connectionId;
        public final String mode;

        Entry(String handle, String connectionId, String mode) {
            this.handle = handle;
            this.connectionId = connectionId;
            this.mode = mode;
        }
    }

    private SshSessionTracker() {}

    public static synchronized void add(@NonNull Context context, @NonNull String handle, @NonNull String connectionId, @NonNull String mode) {
        List<Entry> list = load(context);
        list.add(new Entry(handle, connectionId, mode));
        save(context, list);
    }

    public static synchronized void remove(@NonNull Context context, @Nullable String handle) {
        if (handle == null) return;
        List<Entry> list = load(context);
        List<Entry> kept = new ArrayList<>();
        for (Entry e : list) if (!handle.equals(e.handle)) kept.add(e);
        if (kept.size() != list.size()) save(context, kept);
    }

    /** Entries left over from a killed process, oldest first. Clears them. */
    @NonNull
    public static synchronized List<Entry> takePending(@NonNull Context context) {
        List<Entry> list = load(context);
        save(context, new ArrayList<>());
        // Drop connections deleted since, and duplicates.
        List<Entry> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Entry e : list) {
            if (SshConnectionStore.get(e.connectionId) == null) continue;
            if (seen.add(e.connectionId + "/" + e.mode)) out.add(e);
        }
        return out;
    }

    @NonNull
    private static List<Entry> load(@NonNull Context context) {
        List<Entry> list = new ArrayList<>();
        String json = prefs(context).getString(KEY, "[]");
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                list.add(new Entry(o.getString("handle"), o.getString("id"), o.optString("mode", SshLauncher.MODE_SSH)));
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    private static void save(@NonNull Context context, @NonNull List<Entry> list) {
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : list) arr.put(new JSONObject().put("handle", e.handle).put("id", e.connectionId).put("mode", e.mode));
        } catch (JSONException ignored) {
        }
        prefs(context).edit().putString(KEY, arr.toString()).commit();
    }

    @NonNull
    private static SharedPreferences prefs(@NonNull Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
