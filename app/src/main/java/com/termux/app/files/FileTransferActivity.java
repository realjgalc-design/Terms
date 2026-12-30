package com.termux.app.files;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Invisible activity that opens the Android system file picker (Storage Access Framework) and
 * copies files between it and the Termux file system. It reaches Google Drive, SD cards, USB
 * drives and any other installed documents provider, without the storage permission.
 *
 * <ul>
 * <li>{@link #ACTION_IMPORT}: pick one or more files and copy them into {@link #EXTRA_DIR}.</li>
 * <li>{@link #ACTION_IMPORT_TREE}: pick a folder and copy it, recursively, into {@link #EXTRA_DIR}.</li>
 * <li>{@link #ACTION_EXPORT}: copy {@link #EXTRA_PATH} (a file or a folder) to a place the user picks.</li>
 * </ul>
 *
 * If {@link #EXTRA_RESULT_FILE} is given, a result is written there once done, so that the
 * {@code termux-pick} and {@code termux-export} commands can wait for it. Its first line is
 * {@code OK}, {@code CANCELLED} or {@code ERROR <message>}; for imports, the next lines are the
 * paths written.
 */
public class FileTransferActivity extends Activity {

    private static final String LOG_TAG = "FileTransferActivity";

    public static final String ACTION_IMPORT = TermuxConstants.TERMUX_PACKAGE_NAME + ".app.action.IMPORT_FILES";
    public static final String ACTION_IMPORT_TREE = TermuxConstants.TERMUX_PACKAGE_NAME + ".app.action.IMPORT_FOLDER";
    public static final String ACTION_EXPORT = TermuxConstants.TERMUX_PACKAGE_NAME + ".app.action.EXPORT";

    public static final String EXTRA_DIR = "dir";
    public static final String EXTRA_PATH = "path";
    public static final String EXTRA_MIME = "mime";
    public static final String EXTRA_RESULT_FILE = "result_file";

    private static final int REQUEST_PICK = 1;
    private static final String STATE_STARTED = "started";

    /** One worker, so transfers keep running after this activity finishes. */
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();

    private String mAction;
    private File mDir;
    private File mPath;
    private String mResultFile;

    public static Intent importIntent(@NonNull Context context, @NonNull String dir, boolean folder) {
        return new Intent(context, FileTransferActivity.class)
            .setAction(folder ? ACTION_IMPORT_TREE : ACTION_IMPORT).putExtra(EXTRA_DIR, dir);
    }

    public static Intent exportIntent(@NonNull Context context, @NonNull String path) {
        return new Intent(context, FileTransferActivity.class).setAction(ACTION_EXPORT).putExtra(EXTRA_PATH, path);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        mAction = intent.getAction();
        String dir = intent.getStringExtra(EXTRA_DIR);
        mDir = new File(dir == null || dir.isEmpty() ? TermuxConstants.TERMUX_HOME_DIR_PATH : dir);
        String path = intent.getStringExtra(EXTRA_PATH);
        mPath = path == null || path.isEmpty() ? null : new File(path);
        mResultFile = intent.getStringExtra(EXTRA_RESULT_FILE);

        if (savedInstanceState != null && savedInstanceState.getBoolean(STATE_STARTED)) return; // Picker already open.

        Intent picker;
        if (ACTION_IMPORT.equals(mAction)) {
            if (!mDir.isDirectory()) { fail(getString(R.string.files_error_not_dir, mDir.getPath())); return; }
            picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(orDefault(intent.getStringExtra(EXTRA_MIME), "*/*"))
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        } else if (ACTION_IMPORT_TREE.equals(mAction)) {
            if (!mDir.isDirectory()) { fail(getString(R.string.files_error_not_dir, mDir.getPath())); return; }
            picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        } else if (ACTION_EXPORT.equals(mAction)) {
            if (mPath == null || !mPath.exists()) {
                fail(getString(R.string.files_error_not_found, path));
                return;
            }
            if (mPath.isDirectory()) {
                picker = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            } else {
                picker = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(orDefault(intent.getStringExtra(EXTRA_MIME), guessMime(mPath.getName())))
                    .putExtra(Intent.EXTRA_TITLE, mPath.getName());
            }
        } else {
            fail("Unknown action " + mAction);
            return;
        }

        try {
            startActivityForResult(picker, REQUEST_PICK);
        } catch (ActivityNotFoundException e) {
            fail(getString(R.string.files_error_no_picker));
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_STARTED, true);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK) return;
        if (resultCode != RESULT_OK || data == null) {
            writeResult("CANCELLED", null);
            finish();
            return;
        }

        final Context app = getApplicationContext();
        final String action = mAction;
        final File dir = mDir;
        final File path = mPath;
        final String resultFile = mResultFile;
        final List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        finish();

        toast(app, app.getString(R.string.files_msg_copying));
        EXECUTOR.execute(() -> {
            List<String> written = new ArrayList<>();
            try {
                ContentResolver cr = app.getContentResolver();
                if (ACTION_IMPORT.equals(action)) {
                    for (Uri uri : uris) written.add(importDocument(cr, uri, dir).getPath());
                } else if (ACTION_IMPORT_TREE.equals(action)) {
                    Uri tree = uris.get(0);
                    Uri root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                    String name = orDefault(queryName(cr, root), "folder");
                    File target = uniqueFile(dir, name);
                    importTree(cr, tree, DocumentsContract.getTreeDocumentId(tree), target);
                    written.add(target.getPath());
                } else if (ACTION_EXPORT.equals(action)) {
                    if (path.isDirectory()) {
                        Uri tree = uris.get(0);
                        Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
                        exportTree(cr, path, parent);
                    } else {
                        try (InputStream in = new FileInputStream(path); OutputStream out = cr.openOutputStream(uris.get(0), "w")) {
                            if (out == null) throw new IOException("Cannot open destination");
                            copy(in, out);
                        }
                    }
                    written.add(path.getPath());
                }
                writeResult(resultFile, "OK", written);
                String msg = ACTION_EXPORT.equals(action)
                    ? app.getString(R.string.files_msg_exported, path.getName())
                    : app.getResources().getQuantityString(R.plurals.files_msg_imported, written.size(), written.size(), dir.getPath());
                toast(app, msg);
            } catch (Exception e) {
                Logger.logStackTraceWithMessage(LOG_TAG, "File transfer failed", e);
                writeResult(resultFile, "ERROR " + e.getMessage(), written);
                toast(app, app.getString(R.string.files_error_transfer, e.getMessage()));
            }
        });
    }

    private void fail(@NonNull String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        writeResult("ERROR " + message, null);
        finish();
    }

    private void writeResult(@NonNull String status, @Nullable List<String> lines) {
        writeResult(mResultFile, status, lines);
    }

    private static void writeResult(@Nullable String resultFile, @NonNull String status, @Nullable List<String> lines) {
        if (resultFile == null || resultFile.isEmpty()) return;
        StringBuilder sb = new StringBuilder(status.replace('\n', ' ')).append('\n');
        if (lines != null) for (String l : lines) sb.append(l).append('\n');
        // Write then rename, so a waiting script never reads a half-written file.
        File f = new File(resultFile);
        File tmp = new File(f.getPath() + ".part");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "Cannot write result file: " + e.getMessage());
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(f);
    }

    @NonNull
    private static File importDocument(@NonNull ContentResolver cr, @NonNull Uri uri, @NonNull File dir) throws IOException {
        String name = orDefault(queryName(cr, uri), "imported-file");
        File target = uniqueFile(dir, name);
        try (InputStream in = cr.openInputStream(uri); OutputStream out = new FileOutputStream(target)) {
            if (in == null) throw new IOException("Cannot open " + name);
            copy(in, out);
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            target.delete();
            throw e;
        }
        return target;
    }

    private static void importTree(@NonNull ContentResolver cr, @NonNull Uri tree, @NonNull String docId, @NonNull File target) throws IOException {
        if (!target.isDirectory() && !target.mkdirs()) throw new IOException("Cannot create " + target);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] projection = {DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = cr.query(children, projection, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String childId = c.getString(0);
                String name = safeName(c.getString(1));
                String mime = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    importTree(cr, tree, childId, new File(target, name));
                } else {
                    Uri childUri = DocumentsContract.buildDocumentUriUsingTree(tree, childId);
                    File out = new File(target, name);
                    try (InputStream in = cr.openInputStream(childUri); OutputStream os = new FileOutputStream(out)) {
                        if (in == null) throw new IOException("Cannot open " + name);
                        copy(in, os);
                    }
                }
            }
        }
    }

    private static void exportTree(@NonNull ContentResolver cr, @NonNull File dir, @NonNull Uri parentDoc) throws IOException {
        Uri created = DocumentsContract.createDocument(cr, parentDoc, DocumentsContract.Document.MIME_TYPE_DIR, dir.getName());
        if (created == null) throw new IOException("Cannot create folder " + dir.getName());
        File[] entries = dir.listFiles();
        if (entries == null) return;
        for (File f : entries) {
            if (isSymlink(f) && f.isDirectory()) continue; // Avoid loops such as ~/storage links.
            if (f.isDirectory()) {
                exportTree(cr, f, created);
            } else if (f.isFile()) {
                Uri doc = DocumentsContract.createDocument(cr, created, guessMime(f.getName()), f.getName());
                if (doc == null) throw new IOException("Cannot create " + f.getName());
                try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(doc, "w")) {
                    if (out == null) throw new IOException("Cannot write " + f.getName());
                    copy(in, out);
                }
            }
        }
    }

    @Nullable
    private static String queryName(@NonNull ContentResolver cr, @NonNull Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return safeName(c.getString(0));
        } catch (Exception e) {
            Logger.logError(LOG_TAG, "Cannot query name of " + uri + ": " + e.getMessage());
        }
        String last = uri.getLastPathSegment();
        return last == null ? null : safeName(last.substring(last.lastIndexOf('/') + 1));
    }

    /** Strip path separators so a provider cannot make us write outside the target folder. */
    @NonNull
    static String safeName(@Nullable String name) {
        if (name == null) return "unnamed";
        String n = name.replace('/', '_').replace('\0', '_').trim();
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return "unnamed";
        return n;
    }

    /** dir/name, or dir/name (1).ext etc. if that already exists. */
    @NonNull
    static File uniqueFile(@NonNull File dir, @NonNull String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; ; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
    }

    @NonNull
    static String guessMime(@NonNull String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (mime != null) return mime;
        }
        return "application/octet-stream";
    }

    private static boolean isSymlink(@NonNull File f) {
        try {
            return android.system.OsConstants.S_ISLNK(android.system.Os.lstat(f.getAbsolutePath()).st_mode);
        } catch (Exception e) {
            return true;
        }
    }

    private static void copy(@NonNull InputStream in, @NonNull OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    @NonNull
    private static String orDefault(@Nullable String s, @NonNull String def) {
        return s == null || s.isEmpty() ? def : s;
    }

    private static void toast(@NonNull Context context, @NonNull String text) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(context, text, Toast.LENGTH_LONG).show());
    }
}
