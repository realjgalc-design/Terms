package com.termux.app.files;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The "Files" menu of the drawer and the terminal long-press menu. */
public class FilesMenu {

    private FilesMenu() {}

    /** @param cwd the current session's working directory, used as the import target and browse start. */
    public static void show(@NonNull Activity activity, @Nullable String cwd) {
        final String dir = cwd != null && new File(cwd).isDirectory() ? cwd : TermuxConstants.TERMUX_HOME_DIR_PATH;
        String[] items = {
            activity.getString(R.string.files_action_import_files, shortPath(dir)),
            activity.getString(R.string.files_action_import_folder, shortPath(dir)),
            activity.getString(R.string.files_action_export),
            activity.getString(R.string.files_action_browse_home),
        };
        new AlertDialog.Builder(activity)
            .setTitle(R.string.files_title)
            .setItems(items, (d, which) -> {
                switch (which) {
                    case 0: activity.startActivity(FileTransferActivity.importIntent(activity, dir, false)); break;
                    case 1: activity.startActivity(FileTransferActivity.importIntent(activity, dir, true)); break;
                    case 2: browseForExport(activity, new File(dir)); break;
                    case 3: openHomeInFilesApp(activity); break;
                }
            })
            .show();
    }

    /** A small browser of the Termux file system: tap a file to export it, or export the folder shown. */
    static void browseForExport(@NonNull Activity activity, @NonNull File dir) {
        File[] listed = dir.listFiles();
        final List<File> entries = new ArrayList<>();
        if (listed != null) {
            Arrays.sort(listed, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            });
            entries.addAll(Arrays.asList(listed));
        }
        final File parent = dir.getParentFile();
        final boolean hasParent = parent != null && parent.canRead();

        List<String> labels = new ArrayList<>();
        if (hasParent) labels.add("../");
        for (File f : entries) labels.add(f.getName() + (f.isDirectory() ? "/" : ""));

        new AlertDialog.Builder(activity)
            .setTitle(shortPath(dir.getPath()))
            .setItems(labels.toArray(new String[0]), (d, which) -> {
                if (hasParent && which == 0) {
                    browseForExport(activity, parent);
                    return;
                }
                File f = entries.get(hasParent ? which - 1 : which);
                if (f.isDirectory()) browseForExport(activity, f);
                else activity.startActivity(FileTransferActivity.exportIntent(activity, f.getPath()));
            })
            .setPositiveButton(R.string.files_action_export_this_folder,
                (d, w) -> activity.startActivity(FileTransferActivity.exportIntent(activity, dir.getPath())))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    /** Opens the Termux home in the system Files app, through the app's own documents provider. */
    static void openHomeInFilesApp(@NonNull Activity activity) {
        String authority = TermuxConstants.TERMUX_PACKAGE_NAME + ".documents";
        Uri root = DocumentsContract.buildRootUri(authority, new File(TermuxConstants.TERMUX_HOME_DIR_PATH).getAbsolutePath());
        Intent intent = new Intent(Intent.ACTION_VIEW)
            .setDataAndType(root, DocumentsContract.Root.MIME_TYPE_ITEM)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(activity, R.string.files_error_no_files_app, Toast.LENGTH_LONG).show();
        }
    }

    @NonNull
    static String shortPath(@NonNull String path) {
        String home = TermuxConstants.TERMUX_HOME_DIR_PATH;
        if (path.equals(home)) return "~";
        if (path.startsWith(home + "/")) return "~" + path.substring(home.length());
        return path;
    }
}
