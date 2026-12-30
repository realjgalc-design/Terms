package com.termux.app.sftp;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.app.ssh.SshConnection;
import com.termux.app.ssh.SshConnectionStore;
import com.termux.app.ssh.SshSecretStore;
import com.termux.shared.logger.Logger;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.DirectConnection;
import net.schmizz.sshj.sftp.SFTPClient;
import net.schmizz.sshj.transport.verification.OpenSSHKnownHosts;
import net.schmizz.sshj.userauth.keyprovider.KeyProvider;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.io.File;
import java.io.IOException;
import java.security.Security;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Keeps one authenticated SFTP session per saved connection for the documents provider.
 *
 * Security choices:
 * <ul>
 * <li>Host keys are checked against ~/.ssh/known_hosts, the same file the ssh command uses. An
 * unknown or changed host is refused; connecting once from the terminal adds it.</li>
 * <li>Only key authentication. A key passphrase is used only if it is saved without the
 * fingerprint lock, since there is no screen to ask on here.</li>
 * </ul>
 */
public class SftpSessions {

    private static final String LOG_TAG = "SftpSessions";
    private static final int TIMEOUT_MS = 15000;

    private static final Map<String, Session> SESSIONS = new HashMap<>();
    private static boolean sCryptoReady;

    public static class Session {
        final SSHClient client;
        @Nullable final SSHClient jump;
        public final SFTPClient sftp;
        public final String home;

        Session(SSHClient client, @Nullable SSHClient jump, SFTPClient sftp, String home) {
            this.client = client;
            this.jump = jump;
            this.sftp = sftp;
            this.home = home;
        }

        boolean isAlive() {
            return client.isConnected() && client.isAuthenticated();
        }

        void close() {
            try { sftp.close(); } catch (Exception ignored) {}
            try { client.disconnect(); } catch (Exception ignored) {}
            if (jump != null) try { jump.disconnect(); } catch (Exception ignored) {}
        }
    }

    private SftpSessions() {}

    /** Android ships a cut-down "BC" provider; sshj needs the full one for modern key exchange. */
    static synchronized void ensureCrypto() {
        if (sCryptoReady) return;
        Security.removeProvider("BC");
        Security.addProvider(new BouncyCastleProvider());
        sCryptoReady = true;
    }

    /** A live session for this connection, connecting if needed. */
    @NonNull
    public static Session get(@NonNull Context context, @NonNull String connectionId) throws IOException {
        return get(context, connectionId, false);
    }

    /**
     * @param allowLocked also use a fingerprint-locked passphrase. Only valid right after
     *                    SshSecretStore.unlock() succeeded, i.e. from a screen.
     */
    @NonNull
    public static Session get(@NonNull Context context, @NonNull String connectionId, boolean allowLocked) throws IOException {
        synchronized (SESSIONS) {
            Session s = SESSIONS.get(connectionId);
            if (s != null && s.isAlive()) return s;
            if (s != null) s.close();
            SshConnection c = SshConnectionStore.get(connectionId);
            if (c == null) throw new IOException("This saved connection no longer exists");
            s = open(context, c, allowLocked);
            SESSIONS.put(connectionId, s);
            return s;
        }
    }

    /** A TCP stream to host:port opened from the SSH server (like ssh -L), e.g. for VNC. */
    @NonNull
    public static net.schmizz.sshj.connection.channel.direct.DirectConnection openTunnel(
        @NonNull Context context, @NonNull String connectionId, @NonNull String host, int port, boolean allowLocked) throws IOException {
        Session s = get(context, connectionId, allowLocked);
        try {
            return s.client.newDirectConnection(host, port);
        } catch (IOException e) {
            invalidate(connectionId);
            throw e;
        }
    }

    /** Drop a broken session so the next call reconnects. */
    public static void invalidate(@Nullable String connectionId) {
        synchronized (SESSIONS) {
            if (connectionId == null) {
                for (Session s : SESSIONS.values()) s.close();
                SESSIONS.clear();
            } else {
                Session s = SESSIONS.remove(connectionId);
                if (s != null) s.close();
            }
        }
    }

    /** Whether this connection can be opened without asking the user anything. */
    public static boolean isUsableHeadless(@NonNull Context context, @NonNull SshConnection c) {
        if (!c.isValid()) return false;
        if (c.getIdentityFileOrDefault(SshConnectionStore.HOME) == null) return false;
        return !(c.hasStoredPassphrase && SshSecretStore.isSupported() && SshSecretStore.isLocked(context, c.id));
    }

    @NonNull
    private static Session open(@NonNull Context context, @NonNull SshConnection c, boolean allowLocked) throws IOException {
        ensureCrypto();
        String home = SshConnectionStore.HOME;
        String keyPath = c.getIdentityFileOrDefault(home);
        if (keyPath == null) throw new IOException("No SSH key. Generate one in the SSH screen and copy it to the server.");

        char[] passphrase = null;
        if (c.hasStoredPassphrase && SshSecretStore.isSupported()) {
            if (!allowLocked && SshSecretStore.isLocked(context, c.id))
                throw new IOException("The key passphrase is locked with your fingerprint, so it can't be used here.");
            try {
                String p = SshSecretStore.get(context, c.id);
                if (p != null) passphrase = p.toCharArray();
            } catch (Exception e) {
                throw new IOException("Cannot read the saved passphrase: " + e.getMessage());
            }
        }

        File knownHosts = new File(home, ".ssh/known_hosts");
        SSHClient jump = null;
        SSHClient client = newClient(knownHosts);
        try {
            if (!c.jumpHost.trim().isEmpty()) {
                Target t = Target.parse(c.jumpHost.trim(), defaultUser(c));
                jump = newClient(knownHosts);
                jump.connect(t.host, t.port);
                jump.authPublickey(t.user, loadKey(jump, keyPath, passphrase));
                DirectConnection tunnel = jump.newDirectConnection(c.host.trim(), c.port);
                client.connectVia(tunnel);
            } else {
                client.connect(c.host.trim(), c.port);
            }
            client.authPublickey(defaultUser(c), loadKey(client, keyPath, passphrase));
            SFTPClient sftp = client.newSFTPClient();
            String remoteHome = sftp.canonicalize(".");
            return new Session(client, jump, sftp, remoteHome);
        } catch (IOException e) {
            try { client.disconnect(); } catch (Exception ignored) {}
            if (jump != null) try { jump.disconnect(); } catch (Exception ignored) {}
            Logger.logError(LOG_TAG, "SFTP connect to " + c.getSummary() + " failed: " + e);
            throw friendly(e);
        }
    }

    @NonNull
    private static SSHClient newClient(@NonNull File knownHosts) throws IOException {
        SSHClient client = new SSHClient(new DefaultConfig());
        client.setConnectTimeout(TIMEOUT_MS);
        client.setTimeout(TIMEOUT_MS);
        if (!knownHosts.isFile())
            throw new IOException("~/.ssh/known_hosts is missing. Connect once from the terminal to trust this server.");
        client.addHostKeyVerifier(new OpenSSHKnownHosts(knownHosts));
        return client;
    }

    @NonNull
    private static KeyProvider loadKey(@NonNull SSHClient client, @NonNull String path, @Nullable char[] passphrase) throws IOException {
        return passphrase == null ? client.loadKeys(path) : client.loadKeys(path, passphrase);
    }

    @NonNull
    private static String defaultUser(@NonNull SshConnection c) {
        if (!c.user.trim().isEmpty()) return c.user.trim();
        // Same name `whoami` prints in Termux: u<user>_a<app number>, e.g. u0_a123.
        int uid = android.os.Process.myUid();
        return "u" + (uid / 100000) + "_a" + (uid % 100000 - 10000);
    }

    @NonNull
    private static IOException friendly(@NonNull IOException e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("HostKeyVerifier") || m.contains("host key"))
            return new IOException("Unknown or changed host key. Connect once from the terminal to check and trust it.", e);
        if (m.contains("Exhausted available authentication methods") || m.contains("auth"))
            return new IOException("The server refused the key. Use \"Copy my key to this server\" first.", e);
        return e;
    }

    /** user@host:port as used for jump hosts. */
    static class Target {
        String user;
        String host;
        int port = 22;

        static Target parse(@NonNull String s, @NonNull String defaultUser) {
            Target t = new Target();
            int at = s.lastIndexOf('@');
            t.user = at > 0 ? s.substring(0, at) : defaultUser;
            String hp = at > 0 ? s.substring(at + 1) : s;
            int colon = hp.lastIndexOf(':');
            if (colon > 0 && hp.indexOf(':') == colon) {
                try {
                    t.port = Integer.parseInt(hp.substring(colon + 1));
                    hp = hp.substring(0, colon);
                } catch (NumberFormatException ignored) {}
            }
            t.host = hp;
            return t;
        }
    }

    /** Connections that can appear as roots in the system file picker. */
    @NonNull
    public static List<SshConnection> headlessConnections(@NonNull Context context) {
        List<SshConnection> out = new ArrayList<>();
        for (SshConnection c : SshConnectionStore.loadSorted()) if (isUsableHeadless(context, c)) out.add(c);
        return out;
    }
}
