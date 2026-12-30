package com.termux.app.ssh;

import android.system.Os;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Loads and saves saved SSH connections.
 *
 * Connections live in {@code ~/.termux/ssh_connections.json}, inside the Termux home, so they are
 * covered by the user's own backups (e.g. {@code termux-backup}) and can be edited by hand.
 * Every save also rewrites a managed block in {@code ~/.ssh/config}, so each saved connection can
 * be used from the shell as {@code ssh <alias>}, {@code sftp <alias>}, {@code scp file <alias>:} or
 * by rsync/git. Anything outside the managed block is left untouched.
 */
public class SshConnectionStore {

    private static final String LOG_TAG = "SshConnectionStore";

    public static final String HOME = TermuxConstants.TERMUX_HOME_DIR_PATH;
    public static final File STORE_FILE = new File(TermuxConstants.TERMUX_DATA_HOME_DIR_PATH, "ssh_connections.json");
    public static final File SSH_DIR = new File(HOME, ".ssh");
    public static final File SSH_CONFIG_FILE = new File(SSH_DIR, "config");

    static final String BLOCK_BEGIN = "# >>> termux-ssh-manager (generated, edits inside this block are overwritten) >>>";
    static final String BLOCK_END = "# <<< termux-ssh-manager <<<";

    private SshConnectionStore() {}

    @NonNull
    public static synchronized List<SshConnection> load() {
        List<SshConnection> list = new ArrayList<>();
        if (!STORE_FILE.isFile()) return list;
        try {
            JSONObject root = new JSONObject(readFile(STORE_FILE));
            JSONArray arr = root.optJSONArray("connections");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) list.add(SshConnection.fromJson(o));
                }
            }
        } catch (IOException | JSONException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read " + STORE_FILE, e);
        }
        return list;
    }

    /** Connections sorted most recently used first, then by name. */
    @NonNull
    public static List<SshConnection> loadSorted() {
        List<SshConnection> list = load();
        Collections.sort(list, (a, b) -> {
            if (a.lastUsed != b.lastUsed) return Long.compare(b.lastUsed, a.lastUsed);
            return a.getDisplayName().compareToIgnoreCase(b.getDisplayName());
        });
        return list;
    }

    @Nullable
    public static SshConnection get(@Nullable String id) {
        if (id == null) return null;
        for (SshConnection c : load()) if (id.equals(c.id)) return c;
        return null;
    }

    /** Insert or replace by id. */
    public static synchronized void put(@NonNull SshConnection connection) throws IOException {
        List<SshConnection> list = load();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(connection.id)) {
                list.set(i, connection);
                replaced = true;
                break;
            }
        }
        if (!replaced) list.add(connection);
        save(list);
    }

    public static synchronized void delete(@NonNull String id) throws IOException {
        List<SshConnection> list = load();
        List<SshConnection> kept = new ArrayList<>();
        for (SshConnection c : list) if (!c.id.equals(id)) kept.add(c);
        save(kept);
    }

    public static synchronized void markUsed(@NonNull String id) {
        List<SshConnection> list = load();
        for (SshConnection c : list) if (c.id.equals(id)) c.lastUsed = System.currentTimeMillis();
        try {
            save(list, false);
        } catch (IOException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to update last used", e);
        }
    }

    public static synchronized void save(@NonNull List<SshConnection> list) throws IOException {
        save(list, true);
    }

    private static void save(@NonNull List<SshConnection> list, boolean syncConfig) throws IOException {
        JSONArray arr = new JSONArray();
        try {
            for (SshConnection c : list) arr.put(c.toJson());
            JSONObject root = new JSONObject();
            root.put("version", 1);
            root.put("connections", arr);
            writeFileAtomic(STORE_FILE, root.toString(2), 0600);
        } catch (JSONException e) {
            throw new IOException(e);
        }
        if (syncConfig) syncSshConfig(list);
    }

    /** Rewrite only the managed block of ~/.ssh/config. */
    static void syncSshConfig(@NonNull List<SshConnection> list) throws IOException {
        String existing = SSH_CONFIG_FILE.isFile() ? readFile(SSH_CONFIG_FILE) : "";
        String outside = removeManagedBlock(existing);

        StringBuilder block = new StringBuilder();
        Set<String> aliases = new HashSet<>();
        for (SshConnection c : list) {
            if (!c.isValid()) continue;
            String alias = c.getHostAlias();
            if (!aliases.add(alias)) continue; // First one wins on duplicate aliases.
            block.append(c.toSshConfigBlock(HOME)).append('\n');
        }

        StringBuilder out = new StringBuilder();
        // Host blocks must come before any user "Host *" defaults, so put ours first.
        // "Match all" ends our last Host section, so global options the user wrote below still apply to every host.
        if (block.length() > 0)
            out.append(BLOCK_BEGIN).append("\n\n").append(block).append("Match all\n").append(BLOCK_END).append("\n\n");
        out.append(outside.replaceAll("^\\n+", ""));

        if (!SSH_DIR.isDirectory() && !SSH_DIR.mkdirs()) throw new IOException("Cannot create " + SSH_DIR);
        chmod(SSH_DIR, 0700);
        writeFileAtomic(SSH_CONFIG_FILE, out.toString(), 0600);
    }

    @NonNull
    static String removeManagedBlock(@NonNull String text) {
        int start = text.indexOf(BLOCK_BEGIN);
        if (start < 0) return text;
        int end = text.indexOf(BLOCK_END, start);
        if (end < 0) return text.substring(0, start);
        end += BLOCK_END.length();
        while (end < text.length() && text.charAt(end) == '\n') end++;
        return text.substring(0, start) + text.substring(end);
    }

    @NonNull
    static String readFile(@NonNull File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static void writeFileAtomic(@NonNull File f, @NonNull String content, int mode) throws IOException {
        File dir = f.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
        File tmp = new File(dir, "." + f.getName() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        chmod(tmp, mode);
        if (!tmp.renameTo(f)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Cannot write " + f);
        }
    }

    static void chmod(@NonNull File f, int mode) {
        try {
            Os.chmod(f.getAbsolutePath(), mode);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "chmod failed for " + f + ": " + e.getMessage());
        }
    }
}
