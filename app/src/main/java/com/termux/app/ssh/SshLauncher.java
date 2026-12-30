package com.termux.app.ssh;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.system.Os;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;
import com.termux.terminal.TerminalSession;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Opens saved connections in new terminal sessions.
 *
 * Everything goes through an intent to {@link TermuxActivity} (action {@link #ACTION_SSH}), so the
 * same path serves the connection manager, pinned home screen shortcuts, session restore and
 * `am start` from scripts:
 * <pre>
 * am start -n com.termux/.app.TermuxActivity -a com.termux.app.action.SSH --es id &lt;id&gt; --es mode sftp
 * </pre>
 */
public class SshLauncher {

    private static final String LOG_TAG = "SshLauncher";

    public static final String ACTION_SSH = TermuxConstants.TERMUX_PACKAGE_NAME + ".app.action.SSH";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_MODE = "mode";

    /** ssh, or mosh if the connection has mosh turned on. */
    public static final String MODE_SSH = "ssh";
    /** Always plain ssh, even when the connection uses mosh. */
    public static final String MODE_SSH_PLAIN = "ssh-plain";
    public static final String MODE_SFTP = "sftp";
    public static final String MODE_COPY_ID = "copy-id";
    public static final String MODE_KEYGEN = "keygen";

    /** One ssh-agent shared by every session the app opens, and by shells (see profile-ssh-agent.sh). */
    public static final String AGENT_SOCKET = TermuxConstants.TERMUX_PREFIX_DIR_PATH + "/var/run/termux-app-ssh-agent.sock";
    static final String ASKPASS = TermuxConstants.TERMUX_LIBEXEC_PREFIX_DIR_PATH + "/termux-app/askpass";

    /**
     * Runs the tool through sh. Arguments: $0 tool, $1 package that provides it, $2 private key to
     * load into the agent (or empty), $3 file holding that key's passphrase (or empty), then the
     * tool's own arguments.
     */
    private static final String RUNNER_SCRIPT =
        "tool=\"$0\"; pkg=\"$1\"; key=\"$2\"; secret=\"$3\"; shift 3\n" +
        "cleanup() { [ -n \"$secret\" ] && rm -f \"$secret\"; }\n" +
        "trap cleanup EXIT\n" +
        "if ! command -v \"$tool\" >/dev/null 2>&1; then\n" +
        "  echo \"'$tool' is not installed. It comes with the $pkg package.\"\n" +
        "  printf 'Install %s now? [Y/n] ' \"$pkg\"\n" +
        "  read -r answer\n" +
        "  case \"$answer\" in n*|N*) exit 1;; esac\n" +
        "  pkg install -y \"$pkg\" || exit 1\n" +
        "fi\n" +
        "if [ \"$tool\" = ssh-keygen ] && [ $# -eq 0 ]; then\n" +
        "  mkdir -p ~/.ssh && chmod 700 ~/.ssh\n" +
        "  if [ -e ~/.ssh/id_ed25519 ]; then\n" +
        "    echo 'A key already exists at ~/.ssh/id_ed25519. Its public half:'\n" +
        "    cat ~/.ssh/id_ed25519.pub\n" +
        "    exit 0\n" +
        "  fi\n" +
        "  ssh-keygen -t ed25519 -f ~/.ssh/id_ed25519 -C \"termux@$(getprop ro.product.model 2>/dev/null | tr ' ' '-')\"\n" +
        "  status=$?\n" +
        "  [ $status -eq 0 ] && { echo; echo 'Public key (add it to a server with \"Copy my key to this server\"):'; cat ~/.ssh/id_ed25519.pub; }\n" +
        "  exit $status\n" +
        "fi\n" +
        "if [ -n \"$key\" ] && command -v ssh-agent >/dev/null 2>&1; then\n" +
        "  export SSH_AUTH_SOCK='" + AGENT_SOCKET + "'\n" +
        "  ssh-add -l >/dev/null 2>&1\n" +
        "  if [ $? -eq 2 ]; then\n" +
        "    rm -f \"$SSH_AUTH_SOCK\"; mkdir -p \"$(dirname \"$SSH_AUTH_SOCK\")\"\n" +
        "    ssh-agent -a \"$SSH_AUTH_SOCK\" >/dev/null\n" +
        "  fi\n" +
        "  fp=\"$(ssh-keygen -lf \"$key.pub\" 2>/dev/null | cut -d' ' -f2)\"\n" +
        "  if [ -z \"$fp\" ] || ! ssh-add -l 2>/dev/null | grep -qF \"$fp\"; then\n" +
        "    if [ -n \"$secret\" ]; then\n" +
        "      TERMUX_APP_SECRET_FILE=\"$secret\" SSH_ASKPASS='" + ASKPASS + "' SSH_ASKPASS_REQUIRE=force DISPLAY=\"${DISPLAY:-:0}\" \\\n" +
        "        ssh-add \"$key\" </dev/null >/dev/null 2>&1 || echo \"The saved passphrase did not unlock $key.\"\n" +
        "    fi\n" +
        "  fi\n" +
        "  cleanup\n" +
        "fi\n" +
        "\"$tool\" \"$@\"\n";

    private SshLauncher() {}

    @NonNull
    public static Intent buildIntent(@NonNull Context context, @Nullable String connectionId, @NonNull String mode) {
        Intent intent = new Intent(context, TermuxActivity.class);
        intent.setAction(ACTION_SSH);
        if (connectionId != null) intent.putExtra(EXTRA_ID, connectionId);
        intent.putExtra(EXTRA_MODE, mode);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return intent;
    }

    public static boolean isSshIntent(@Nullable Intent intent) {
        return intent != null && ACTION_SSH.equals(intent.getAction());
    }

    /**
     * Handle an {@link #ACTION_SSH} intent by opening a new session. Must be called once the
     * activity is bound to TermuxService.
     */
    public static boolean handleIntent(@NonNull TermuxActivity activity, @Nullable Intent intent) {
        if (!isSshIntent(intent)) return false;
        String mode = intent.getStringExtra(EXTRA_MODE);
        open(activity, intent.getStringExtra(EXTRA_ID), mode == null ? MODE_SSH : mode);
        return true;
    }

    /** Open a connection in a new tab, asking for fingerprint first if its passphrase is locked. */
    public static void open(@NonNull TermuxActivity activity, @Nullable String connectionId, @NonNull String mode) {
        if (MODE_KEYGEN.equals(mode)) {
            run(activity, null, mode, "ssh-keygen", "openssh", null, null, new ArrayList<>(),
                activity.getString(R.string.ssh_session_name_keygen));
            return;
        }

        SshConnection c = SshConnectionStore.get(connectionId);
        if (c == null) {
            Toast.makeText(activity, R.string.ssh_error_connection_not_found, Toast.LENGTH_LONG).show();
            return;
        }
        if (!c.isValid()) {
            Toast.makeText(activity, R.string.ssh_error_invalid_connection, Toast.LENGTH_LONG).show();
            return;
        }

        if (c.hasStoredPassphrase && SshSecretStore.isSupported() && SshSecretStore.has(activity, c.id)
            && SshSecretStore.isLocked(activity, c.id)) {
            SshSecretStore.unlock(activity, activity.getString(R.string.ssh_unlock_title, c.getDisplayName()),
                new SshSecretStore.UnlockCallback() {
                    @Override
                    public void onUnlocked() {
                        openUnlocked(activity, c, mode);
                    }

                    @Override
                    public void onFailed(@NonNull CharSequence reason) {
                        // Still connect: ssh will ask for the passphrase in the terminal.
                        Toast.makeText(activity, reason, Toast.LENGTH_SHORT).show();
                        openUnlocked(activity, c, mode);
                    }
                });
        } else {
            openUnlocked(activity, c, mode);
        }
    }

    private static void openUnlocked(@NonNull TermuxActivity activity, @NonNull SshConnection c, @NonNull String mode) {
        String home = SshConnectionStore.HOME;
        String key = c.getIdentityFileOrDefault(home);
        String secretFile = c.hasStoredPassphrase ? writeSecretFile(activity, c.id) : null;

        switch (mode) {
            case MODE_SFTP:
                run(activity, c, mode, "sftp", "openssh", key, secretFile, c.buildSftpArgs(home), "sftp: " + c.getDisplayName());
                break;
            case MODE_COPY_ID:
                run(activity, c, mode, "ssh-copy-id", "openssh", key, secretFile, c.buildCopyIdArgs(home), "copy key: " + c.getDisplayName());
                break;
            case MODE_SSH_PLAIN:
                run(activity, c, mode, "ssh", "openssh", key, secretFile, c.buildSshArgs(home), c.getDisplayName());
                break;
            default:
                if (c.useMosh)
                    run(activity, c, MODE_SSH, "mosh", "mosh", key, secretFile, c.buildMoshArgs(home), c.getDisplayName() + " (mosh)");
                else
                    run(activity, c, MODE_SSH, "ssh", "openssh", key, secretFile, c.buildSshArgs(home), c.getDisplayName());
                break;
        }
        SshConnectionStore.markUsed(c.id);
    }

    /** Decrypt the stored passphrase into a private one-shot file for the askpass helper, or null. */
    @Nullable
    private static String writeSecretFile(@NonNull Context context, @NonNull String id) {
        if (!SshSecretStore.isSupported()) return null;
        String secret;
        try {
            secret = SshSecretStore.get(context, id);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Cannot decrypt passphrase: " + e.getMessage());
            return null;
        }
        if (secret == null) return null;
        File f = new File(TermuxConstants.TERMUX_TMP_PREFIX_DIR_PATH, ".termux-app-secret-" + UUID.randomUUID());
        try (OutputStream out = new FileOutputStream(f)) {
            Os.chmod(f.getAbsolutePath(), 0600);
            out.write(secret.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Cannot write passphrase file: " + e.getMessage());
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
        return f.getAbsolutePath();
    }

    private static void run(@NonNull TermuxActivity activity, @Nullable SshConnection c, @NonNull String mode,
                            @NonNull String tool, @NonNull String pkg, @Nullable String key, @Nullable String secretFile,
                            @NonNull List<String> toolArgs, @NonNull String sessionName) {
        List<String> args = new ArrayList<>();
        args.add("-c");
        args.add(RUNNER_SCRIPT);
        args.add(tool);
        args.add(pkg);
        args.add(key == null ? "" : key);
        args.add(secretFile == null ? "" : secretFile);
        args.addAll(toolArgs);
        TerminalSession session = activity.getTermuxTerminalSessionClient().addNewSessionWithCommand(
            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh", args.toArray(new String[0]), sessionName);
        if (session == null) {
            if (secretFile != null) //noinspection ResultOfMethodCallIgnored
                new File(secretFile).delete();
            return;
        }
        if (c != null && !MODE_COPY_ID.equals(mode))
            SshSessionTracker.add(activity, session.mHandle, c.id, mode);
    }

    /** Ask the launcher to pin a home screen shortcut that opens this connection directly. */
    public static void requestPinnedShortcut(@NonNull Context context, @NonNull SshConnection c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(context, R.string.ssh_error_shortcuts_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        ShortcutManager sm = context.getSystemService(ShortcutManager.class);
        if (sm == null || !sm.isRequestPinShortcutSupported()) {
            Toast.makeText(context, R.string.ssh_error_shortcuts_unsupported, Toast.LENGTH_LONG).show();
            return;
        }
        ShortcutInfo info = new ShortcutInfo.Builder(context, "ssh-" + c.id)
            .setShortLabel(c.getDisplayName())
            .setLongLabel("SSH " + c.getSummary())
            .setIcon(Icon.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(buildIntent(context, c.id, MODE_SSH))
            .build();
        sm.requestPinShortcut(info, null);
    }
}
