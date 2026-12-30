package com.termux.app.vnc;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.ssh.SshConnectionStore;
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
import java.util.List;
import java.util.UUID;

/** A saved VNC server, stored in ~/.termux/vnc_servers.json. Passwords go to SshSecretStore. */
public class VncServer {

    static final File STORE_FILE = new File(TermuxConstants.TERMUX_DATA_HOME_DIR_PATH, "vnc_servers.json");

    public String id = UUID.randomUUID().toString();
    public String name = "";
    /** Host as seen from this phone, or from the SSH server when {@link #sshConnectionId} is set. */
    public String host = "";
    public int port = 5900;
    /** Optional saved SSH connection to tunnel through. */
    public String sshConnectionId = "";
    public boolean viewOnly = false;

    /** Secret store key for the VNC password. */
    @NonNull
    public String secretId() {
        return "vnc-" + id;
    }

    @NonNull
    public String getDisplayName() {
        return name.trim().isEmpty() ? host + ":" + port : name.trim();
    }

    @NonNull
    public String getSummary() {
        String s = host + ":" + port;
        if (!sshConnectionId.isEmpty()) {
            com.termux.app.ssh.SshConnection c = SshConnectionStore.get(sshConnectionId);
            s += "  via SSH " + (c != null ? c.getDisplayName() : "(missing)");
        }
        return s;
    }

    /** Parse "host", "host:display" (5900 + display, display &lt; 100) or "host::port". */
    public void setAddress(@NonNull String address) {
        String a = address.trim();
        int dbl = a.indexOf("::");
        if (dbl > 0) {
            host = a.substring(0, dbl);
            port = parseInt(a.substring(dbl + 2), 5900);
            return;
        }
        int colon = a.lastIndexOf(':');
        if (colon > 0 && a.indexOf(':') == colon) {
            host = a.substring(0, colon);
            int n = parseInt(a.substring(colon + 1), 0);
            port = n < 100 ? 5900 + n : n;
        } else {
            host = a;
            port = 5900;
        }
    }

    @NonNull
    public String getAddress() {
        return port >= 5900 && port < 6000 ? host + ":" + (port - 5900) : host + "::" + port;
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    JSONObject toJson() throws JSONException {
        return new JSONObject().put("id", id).put("name", name).put("host", host).put("port", port)
            .put("sshConnectionId", sshConnectionId).put("viewOnly", viewOnly);
    }

    static VncServer fromJson(JSONObject o) {
        VncServer s = new VncServer();
        s.id = o.optString("id", s.id);
        s.name = o.optString("name", "");
        s.host = o.optString("host", "");
        s.port = o.optInt("port", 5900);
        s.sshConnectionId = o.optString("sshConnectionId", "");
        s.viewOnly = o.optBoolean("viewOnly", false);
        return s;
    }

    // ---- store ----

    @NonNull
    public static synchronized List<VncServer> loadAll() {
        List<VncServer> list = new ArrayList<>();
        if (!STORE_FILE.isFile()) return list;
        try (InputStream in = new FileInputStream(STORE_FILE)) {
            byte[] b = new byte[(int) STORE_FILE.length()];
            int off = 0, n;
            while (off < b.length && (n = in.read(b, off, b.length - off)) > 0) off += n;
            JSONArray arr = new JSONObject(new String(b, 0, off, StandardCharsets.UTF_8)).optJSONArray("servers");
            if (arr != null) for (int i = 0; i < arr.length(); i++) list.add(fromJson(arr.getJSONObject(i)));
        } catch (IOException | JSONException e) {
            Logger.logError("VncServer", "Cannot read " + STORE_FILE + ": " + e.getMessage());
        }
        return list;
    }

    @Nullable
    public static VncServer get(@Nullable String id) {
        if (id == null) return null;
        for (VncServer s : loadAll()) if (s.id.equals(id)) return s;
        return null;
    }

    public static synchronized void put(@NonNull VncServer server) throws IOException {
        List<VncServer> list = loadAll();
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) if (list.get(i).id.equals(server.id)) { list.set(i, server); replaced = true; }
        if (!replaced) list.add(server);
        save(list);
    }

    public static synchronized void delete(@NonNull String id) throws IOException {
        List<VncServer> kept = new ArrayList<>();
        for (VncServer s : loadAll()) if (!s.id.equals(id)) kept.add(s);
        save(kept);
    }

    private static void save(@NonNull List<VncServer> list) throws IOException {
        try {
            JSONArray arr = new JSONArray();
            for (VncServer s : list) arr.put(s.toJson());
            String text = new JSONObject().put("version", 1).put("servers", arr).toString(2);
            File dir = STORE_FILE.getParentFile();
            if (dir != null && !dir.isDirectory() && !dir.mkdirs()) throw new IOException("Cannot create " + dir);
            File tmp = new File(dir, ".vnc_servers.json.tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(STORE_FILE)) throw new IOException("Cannot write " + STORE_FILE);
        } catch (JSONException e) {
            throw new IOException(e);
        }
    }
}
