package com.termux.app.ssh;

import androidx.annotation.NonNull;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * A saved SSH connection. Persisted as JSON by {@link SshConnectionStore} and turned into
 * argument lists for {@code ssh}, {@code sftp} and {@code ssh-copy-id}.
 *
 * Passwords are intentionally never stored: use key authentication (the manager can generate a
 * key and copy it to the server).
 */
public class SshConnection {

    public String id = UUID.randomUUID().toString();
    public String name = "";
    public String host = "";
    public int port = 22;
    public String user = "";
    /** Path to a private key, absolute or relative to $HOME (e.g. ".ssh/id_ed25519"). Optional. */
    public String identityFile = "";
    /** Optional ProxyJump, e.g. "user@bastion:22". */
    public String jumpHost = "";
    /** Comma separated local forwards, e.g. "8080:localhost:80, 5901:localhost:5901". */
    public String localForwards = "";
    /** Comma separated dynamic (SOCKS) ports, e.g. "1080". */
    public String dynamicForwards = "";
    /** Command run on the remote after login. Optional. */
    public String remoteCommand = "";
    /** Raw extra arguments for ssh, split on whitespace. Optional. */
    public String extraArgs = "";
    public boolean compression = false;
    public boolean keepAlive = true;
    public boolean forwardAgent = false;
    /** Connect with mosh (survives network changes and sleep) instead of plain ssh. */
    public boolean useMosh = false;
    /**
     * Whether a key passphrase is kept in {@link SshSecretStore}. The secret itself is never in
     * this object or in the JSON file.
     */
    public boolean hasStoredPassphrase = false;
    public long lastUsed = 0;

    @NonNull
    public String getDisplayName() {
        if (!name.trim().isEmpty()) return name.trim();
        return getDestination();
    }

    /** user@host, or host when no user is set. */
    @NonNull
    public String getDestination() {
        String u = user.trim();
        return u.isEmpty() ? host.trim() : u + "@" + host.trim();
    }

    @NonNull
    public String getSummary() {
        String s = getDestination();
        if (port != 22) s += ":" + port;
        if (!jumpHost.trim().isEmpty()) s += "  via " + jumpHost.trim();
        return s;
    }

    /** Alias used for the generated ~/.ssh/config Host entry, so `ssh <alias>` works in the shell. */
    @NonNull
    public String getHostAlias() {
        String base = name.trim().isEmpty() ? host.trim() : name.trim();
        String alias = base.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        return alias.isEmpty() ? "host-" + id.substring(0, 8) : alias;
    }

    public boolean isValid() {
        return !host.trim().isEmpty() && port > 0 && port < 65536 && !host.trim().contains(" ");
    }

    /** The configured private key, else the first default key that exists, else null. */
    @androidx.annotation.Nullable
    public String getIdentityFileOrDefault(@NonNull String homeDir) {
        if (!identityFile.trim().isEmpty()) return resolvePath(identityFile.trim(), homeDir);
        for (String name : new String[]{"id_ed25519", "id_ecdsa", "id_rsa"}) {
            java.io.File f = new java.io.File(homeDir + "/.ssh/" + name);
            if (f.isFile()) return f.getAbsolutePath();
        }
        return null;
    }

    /** Options shared by ssh, sftp and ssh-copy-id, as "-o Key=Value" style arguments. */
    private List<String> commonOptions(@NonNull String homeDir) {
        List<String> args = new ArrayList<>();
        if (!identityFile.trim().isEmpty()) {
            args.add("-i");
            args.add(resolvePath(identityFile.trim(), homeDir));
        }
        if (!jumpHost.trim().isEmpty()) {
            args.add("-J");
            args.add(jumpHost.trim());
        }
        if (keepAlive) {
            args.add("-o");
            args.add("ServerAliveInterval=30");
            args.add("-o");
            args.add("ServerAliveCountMax=4");
        }
        if (compression) args.add("-C");
        return args;
    }

    @NonNull
    public List<String> buildSshArgs(@NonNull String homeDir) {
        List<String> args = commonOptions(homeDir);
        if (port != 22) {
            args.add("-p");
            args.add(String.valueOf(port));
        }
        if (forwardAgent) args.add("-A");
        for (String f : splitList(localForwards)) {
            args.add("-L");
            args.add(f);
        }
        for (String f : splitList(dynamicForwards)) {
            args.add("-D");
            args.add(f);
        }
        for (String a : extraArgs.trim().split("\\s+")) {
            if (!a.isEmpty()) args.add(a);
        }
        boolean hasCommand = !remoteCommand.trim().isEmpty();
        if (hasCommand) args.add("-t"); // Keep a tty for interactive remote commands such as tmux.
        args.add(getDestination());
        if (hasCommand) args.add(remoteCommand.trim());
        return args;
    }

    /**
     * mosh arguments. mosh starts the session over ssh, so the ssh options (port, key, jump host)
     * go into --ssh. Port forwards and agent forwarding are not supported by mosh.
     */
    @NonNull
    public List<String> buildMoshArgs(@NonNull String homeDir) {
        StringBuilder ssh = new StringBuilder("ssh");
        List<String> opts = commonOptions(homeDir);
        if (port != 22) {
            opts.add("-p");
            opts.add(String.valueOf(port));
        }
        for (String o : opts) ssh.append(' ').append(shellQuote(o));
        List<String> args = new ArrayList<>();
        args.add("--ssh=" + ssh);
        args.add(getDestination());
        if (!remoteCommand.trim().isEmpty()) {
            args.add("--");
            args.add("sh");
            args.add("-c");
            args.add(remoteCommand.trim());
        }
        return args;
    }

    /** Quote for a POSIX shell, as mosh passes --ssh through one. */
    @NonNull
    static String shellQuote(@NonNull String s) {
        if (s.matches("[A-Za-z0-9_./=:@%+-]+")) return s;
        return "'" + s.replace("'", "'\\''") + "'";
    }

    @NonNull
    public List<String> buildSftpArgs(@NonNull String homeDir) {
        List<String> args = commonOptions(homeDir);
        if (port != 22) {
            args.add("-P"); // sftp uses capital P for port.
            args.add(String.valueOf(port));
        }
        args.add(getDestination());
        return args;
    }

    @NonNull
    public List<String> buildCopyIdArgs(@NonNull String homeDir) {
        List<String> args = new ArrayList<>();
        String key = identityFile.trim().isEmpty() ? "" : resolvePath(identityFile.trim(), homeDir);
        if (!key.isEmpty()) {
            args.add("-i");
            args.add(key.endsWith(".pub") ? key : key + ".pub");
        }
        if (port != 22) {
            args.add("-p");
            args.add(String.valueOf(port));
        }
        if (!jumpHost.trim().isEmpty()) {
            args.add("-o");
            args.add("ProxyJump=" + jumpHost.trim());
        }
        args.add(getDestination());
        return args;
    }

    /** A Host block for ~/.ssh/config. */
    @NonNull
    public String toSshConfigBlock(@NonNull String homeDir) {
        StringBuilder sb = new StringBuilder();
        sb.append("Host ").append(getHostAlias()).append('\n');
        sb.append("    HostName ").append(host.trim()).append('\n');
        if (!user.trim().isEmpty()) sb.append("    User ").append(user.trim()).append('\n');
        if (port != 22) sb.append("    Port ").append(port).append('\n');
        if (!identityFile.trim().isEmpty())
            sb.append("    IdentityFile ").append(resolvePath(identityFile.trim(), homeDir)).append('\n');
        if (!jumpHost.trim().isEmpty()) sb.append("    ProxyJump ").append(jumpHost.trim()).append('\n');
        for (String f : splitList(localForwards)) {
            // ssh_config wants "LocalForward port host:hostport" rather than "port:host:hostport".
            int i = f.indexOf(':');
            if (i > 0) sb.append("    LocalForward ").append(f, 0, i).append(' ').append(f.substring(i + 1)).append('\n');
        }
        for (String f : splitList(dynamicForwards)) sb.append("    DynamicForward ").append(f).append('\n');
        if (keepAlive) sb.append("    ServerAliveInterval 30\n    ServerAliveCountMax 4\n");
        if (compression) sb.append("    Compression yes\n");
        if (forwardAgent) sb.append("    ForwardAgent yes\n");
        return sb.toString();
    }

    @NonNull
    static List<String> splitList(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        for (String p : s.split("[,\\s]+")) if (!p.trim().isEmpty()) out.add(p.trim());
        return out;
    }

    @NonNull
    static String resolvePath(@NonNull String path, @NonNull String homeDir) {
        if (path.startsWith("/")) return path;
        if (path.equals("~")) return homeDir;
        if (path.startsWith("~/")) return homeDir + path.substring(1);
        return homeDir + "/" + path;
    }

    @NonNull
    public SshConnection copy() {
        try {
            SshConnection c = fromJson(toJson());
            c.id = UUID.randomUUID().toString();
            c.lastUsed = 0;
            c.hasStoredPassphrase = false; // Secrets are per connection id and are not copied.
            return c;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @NonNull
    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("id", id);
        o.put("name", name);
        o.put("host", host);
        o.put("port", port);
        o.put("user", user);
        o.put("identityFile", identityFile);
        o.put("jumpHost", jumpHost);
        o.put("localForwards", localForwards);
        o.put("dynamicForwards", dynamicForwards);
        o.put("remoteCommand", remoteCommand);
        o.put("extraArgs", extraArgs);
        o.put("compression", compression);
        o.put("keepAlive", keepAlive);
        o.put("forwardAgent", forwardAgent);
        o.put("useMosh", useMosh);
        o.put("hasStoredPassphrase", hasStoredPassphrase);
        o.put("lastUsed", lastUsed);
        return o;
    }

    @NonNull
    public static SshConnection fromJson(@NonNull JSONObject o) {
        SshConnection c = new SshConnection();
        c.id = o.optString("id", c.id);
        c.name = o.optString("name", "");
        c.host = o.optString("host", "");
        c.port = o.optInt("port", 22);
        c.user = o.optString("user", "");
        c.identityFile = o.optString("identityFile", "");
        c.jumpHost = o.optString("jumpHost", "");
        c.localForwards = o.optString("localForwards", "");
        c.dynamicForwards = o.optString("dynamicForwards", "");
        c.remoteCommand = o.optString("remoteCommand", "");
        c.extraArgs = o.optString("extraArgs", "");
        c.compression = o.optBoolean("compression", false);
        c.keepAlive = o.optBoolean("keepAlive", true);
        c.forwardAgent = o.optBoolean("forwardAgent", false);
        c.useMosh = o.optBoolean("useMosh", false);
        c.hasStoredPassphrase = o.optBoolean("hasStoredPassphrase", false);
        c.lastUsed = o.optLong("lastUsed", 0);
        return c;
    }
}
