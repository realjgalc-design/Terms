package com.termux.app.ssh;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.TermuxActivity;
import com.termux.shared.termux.TermuxConstants;

import java.util.ArrayList;
import java.util.List;

/**
 * Opens saved connections in new terminal sessions.
 *
 * Everything goes through an intent to {@link TermuxActivity} (action {@link #ACTION_SSH}), so the
 * same path serves the connection manager, pinned home screen shortcuts and `am start` from scripts:
 * <pre>
 * am start -n com.termux/.app.TermuxActivity -a com.termux.app.action.SSH --es id &lt;id&gt; --es mode sftp
 * </pre>
 */
public class SshLauncher {

    public static final String ACTION_SSH = TermuxConstants.TERMUX_PACKAGE_NAME + ".app.action.SSH";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_MODE = "mode";

    public static final String MODE_SSH = "ssh";
    public static final String MODE_SFTP = "sftp";
    public static final String MODE_COPY_ID = "copy-id";
    public static final String MODE_KEYGEN = "keygen";

    /**
     * Runs the tool through sh so a missing openssh package gives a prompt to install it instead
     * of a session that dies instantly. $0 is the tool name, the rest are its arguments.
     */
    private static final String RUNNER_SCRIPT =
        "tool=\"$0\"\n" +
        "if ! command -v \"$tool\" >/dev/null 2>&1; then\n" +
        "  echo \"'$tool' is not installed. It comes with the openssh package.\"\n" +
        "  printf 'Install openssh now? [Y/n] '\n" +
        "  read -r answer\n" +
        "  case \"$answer\" in n*|N*) exit 1;; esac\n" +
        "  pkg install -y openssh || exit 1\n" +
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
        "  [ $status -eq 0 ] && { echo; echo 'Public key (add it to a server with \"Copy key to server\"):'; cat ~/.ssh/id_ed25519.pub; }\n" +
        "  exit $status\n" +
        "fi\n" +
        "exec \"$tool\" \"$@\"\n";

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
        if (mode == null) mode = MODE_SSH;

        if (MODE_KEYGEN.equals(mode)) {
            run(activity, "ssh-keygen", new ArrayList<>(), activity.getString(R.string.ssh_session_name_keygen));
            return true;
        }

        SshConnection c = SshConnectionStore.get(intent.getStringExtra(EXTRA_ID));
        if (c == null) {
            Toast.makeText(activity, R.string.ssh_error_connection_not_found, Toast.LENGTH_LONG).show();
            return true;
        }
        if (!c.isValid()) {
            Toast.makeText(activity, R.string.ssh_error_invalid_connection, Toast.LENGTH_LONG).show();
            return true;
        }

        String home = SshConnectionStore.HOME;
        switch (mode) {
            case MODE_SFTP:
                run(activity, "sftp", c.buildSftpArgs(home), "sftp: " + c.getDisplayName());
                break;
            case MODE_COPY_ID:
                run(activity, "ssh-copy-id", c.buildCopyIdArgs(home), "copy key: " + c.getDisplayName());
                break;
            default:
                run(activity, "ssh", c.buildSshArgs(home), c.getDisplayName());
                break;
        }
        SshConnectionStore.markUsed(c.id);
        return true;
    }

    private static void run(@NonNull TermuxActivity activity, @NonNull String tool, @NonNull List<String> toolArgs,
                            @NonNull String sessionName) {
        List<String> args = new ArrayList<>();
        args.add("-c");
        args.add(RUNNER_SCRIPT);
        args.add(tool);
        args.addAll(toolArgs);
        activity.getTermuxTerminalSessionClient().addNewSessionWithCommand(
            TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/sh", args.toArray(new String[0]), sessionName);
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
