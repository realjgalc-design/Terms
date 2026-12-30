package com.termux.app.files;

import android.content.Context;
import android.system.Os;

import androidx.annotation.NonNull;

import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Installs the fork's shell commands (termux-pick, termux-export, x11, vnc) into $PREFIX/bin,
 * and a profile.d snippet, from app/src/main/assets/fork-scripts. Files are only rewritten when
 * their content changed, and a file that a package or the user put there (one without our marker)
 * is never overwritten.
 */
public class ForkHelperScripts {

    private static final String LOG_TAG = "ForkHelperScripts";
    private static final String ASSET_DIR = "fork-scripts";
    private static final String MARKER = "Installed by the Termux app";

    private static final String[] COMMANDS = {"termux-pick", "termux-export", "x11", "vnc"};

    private ForkHelperScripts() {}

    /** Safe to call on every start; does its work on a background thread. */
    public static void installAsync(@NonNull Context context) {
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                install(app);
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "Failed to install helper scripts", e);
            }
        }, LOG_TAG).start();
    }

    private static void install(@NonNull Context context) throws IOException {
        File bin = new File(TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH);
        if (!new File(bin, "sh").exists()) return; // Bootstrap not installed yet.

        for (String name : COMMANDS)
            writeIfChanged(context, name, new File(bin, name), 0700);

        File libexec = new File(TermuxConstants.TERMUX_LIBEXEC_PREFIX_DIR_PATH, "termux-app");
        if (libexec.isDirectory() || libexec.mkdirs())
            writeIfChanged(context, "askpass", new File(libexec, "askpass"), 0700);

        File profileD = new File(TermuxConstants.TERMUX_ETC_PREFIX_DIR_PATH, "profile.d");
        if (profileD.isDirectory() || profileD.mkdirs()) {
            writeIfChanged(context, "profile-x11.sh", new File(profileD, "termux-app-x11.sh"), 0600);
            writeIfChanged(context, "profile-ssh-agent.sh", new File(profileD, "termux-app-ssh-agent.sh"), 0600);
        }
    }

    private static void writeIfChanged(@NonNull Context context, @NonNull String asset, @NonNull File target, int mode) throws IOException {
        byte[] content = readAsset(context, asset);
        if (target.exists()) {
            byte[] existing = readFile(target);
            if (Arrays.equals(existing, content)) return;
            if (!new String(existing, StandardCharsets.UTF_8).contains(MARKER)) {
                Logger.logInfo(LOG_TAG, "Not replacing " + target + ": it was not installed by the app");
                return;
            }
        }
        File tmp = new File(target.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(content);
        }
        try {
            Os.chmod(tmp.getAbsolutePath(), mode);
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "chmod failed: " + e.getMessage());
        }
        if (!tmp.renameTo(target)) throw new IOException("Cannot write " + target);
        Logger.logInfo(LOG_TAG, "Installed " + target);
    }

    @NonNull
    private static byte[] readAsset(@NonNull Context context, @NonNull String name) throws IOException {
        try (InputStream in = context.getAssets().open(ASSET_DIR + "/" + name)) {
            String text = new String(readAll(in), StandardCharsets.UTF_8)
                .replace("@TERMUX_PREFIX@", TermuxConstants.TERMUX_PREFIX_DIR_PATH)
                .replace("@PACKAGE@", TermuxConstants.TERMUX_PACKAGE_NAME)
                .replace("@EMBEDDED_X11@", com.termux.BuildConfig.EMBEDDED_X11 ? "1" : "0")
                .replace("@APK_PATH@", context.getApplicationInfo().sourceDir);
            return text.getBytes(StandardCharsets.UTF_8);
        }
    }

    @NonNull
    private static byte[] readFile(@NonNull File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }

    @NonNull
    private static byte[] readAll(@NonNull InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
