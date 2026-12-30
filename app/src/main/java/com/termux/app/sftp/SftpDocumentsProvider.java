package com.termux.app.sftp;

import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Point;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.termux.R;
import com.termux.app.ssh.SshConnection;
import com.termux.app.ssh.SshConnectionStore;
import com.termux.shared.logger.Logger;
import com.termux.shared.termux.TermuxConstants;

import net.schmizz.sshj.sftp.FileAttributes;
import net.schmizz.sshj.sftp.FileMode;
import net.schmizz.sshj.sftp.OpenMode;
import net.schmizz.sshj.sftp.RemoteFile;
import net.schmizz.sshj.sftp.RemoteResourceInfo;
import net.schmizz.sshj.sftp.SFTPClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shows every saved SSH connection as a location in the Android file picker and Files app, browsed
 * over SFTP. Any app that can open or save a file can then use files on your servers directly.
 *
 * Document ids are "&lt;connection id&gt;|&lt;absolute remote path&gt;"; the root document is
 * "&lt;connection id&gt;|~", the remote home folder.
 */
public class SftpDocumentsProvider extends DocumentsProvider {

    private static final String LOG_TAG = "SftpDocumentsProvider";
    public static final String AUTHORITY = TermuxConstants.TERMUX_PACKAGE_NAME + ".sftp";
    private static final String HOME = "~";

    private static final String[] ROOT_PROJECTION = {Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_ICON,
        Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_DOCUMENT_ID};
    private static final String[] DOC_PROJECTION = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS};

    private final ExecutorService mTransfers = Executors.newCachedThreadPool();
    private Handler mCloseHandler;

    /** Call after saved connections change, so the file picker's list of servers refreshes. */
    public static void notifyRootsChanged(@NonNull Context context) {
        SftpSessions.invalidate(null);
        context.getContentResolver().notifyChange(DocumentsContract.buildRootsUri(AUTHORITY), null);
    }

    @Override
    public boolean onCreate() {
        HandlerThread t = new HandlerThread("sftp-close");
        t.start();
        mCloseHandler = new Handler(t.getLooper());
        return true;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : ROOT_PROJECTION);
        for (SshConnection c : SftpSessions.headlessConnections(getContext())) {
            MatrixCursor.RowBuilder row = result.newRow();
            row.add(Root.COLUMN_ROOT_ID, c.id);
            row.add(Root.COLUMN_DOCUMENT_ID, c.id + "|" + HOME);
            row.add(Root.COLUMN_TITLE, c.getDisplayName());
            row.add(Root.COLUMN_SUMMARY, "SFTP " + c.getSummary());
            row.add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD);
            row.add(Root.COLUMN_ICON, R.mipmap.ic_launcher);
        }
        result.setNotificationUri(getContext().getContentResolver(), DocumentsContract.buildRootsUri(AUTHORITY));
        return result;
    }

    @Override
    public Cursor queryDocument(String documentId, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DOC_PROJECTION);
        Id id = Id.parse(documentId);
        if (HOME.equals(id.path)) {
            // Answer the root without a network round trip, so the picker opens instantly.
            SshConnection c = SshConnectionStore.get(id.connection);
            addRow(result, documentId, c != null ? c.getDisplayName() : "SFTP", true, 0, 0);
            return result;
        }
        try {
            FileAttributes a = sftp(id).stat(resolve(id));
            addRow(result, documentId, basename(id.path), a.getType() == FileMode.Type.DIRECTORY, a.getSize(), a.getMtime() * 1000L);
        } catch (IOException e) {
            throw notFound(id, e);
        }
        return result;
    }

    @Override
    public Cursor queryChildDocuments(String parentDocumentId, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection != null ? projection : DOC_PROJECTION);
        Id id = Id.parse(parentDocumentId);
        try {
            String dir = resolve(id);
            List<RemoteResourceInfo> entries = sftp(id).ls(dir);
            for (RemoteResourceInfo e : entries) {
                String name = e.getName();
                if (".".equals(name) || "..".equals(name)) continue;
                FileAttributes a = e.getAttributes();
                boolean isDir = a.getType() == FileMode.Type.DIRECTORY;
                if (a.getType() == FileMode.Type.SYMLINK) {
                    try {
                        isDir = sftp(id).stat(e.getPath()).getType() == FileMode.Type.DIRECTORY;
                    } catch (IOException ignored) {
                        // Broken link: show it as a file.
                    }
                }
                addRow(result, id.connection + "|" + e.getPath(), name, isDir, a.getSize(), a.getMtime() * 1000L);
            }
        } catch (IOException e) {
            Logger.logError(LOG_TAG, "ls failed: " + e.getMessage());
            SftpSessions.invalidate(id.connection);
            Bundle extras = new Bundle();
            extras.putString(DocumentsContract.EXTRA_ERROR, e.getMessage());
            result.setExtras(extras);
        }
        return result;
    }

    @Override
    public boolean isChildDocument(String parentDocumentId, String documentId) {
        Id parent = Id.parse(parentDocumentId);
        Id child = Id.parse(documentId);
        if (!parent.connection.equals(child.connection)) return false;
        if (HOME.equals(parent.path)) return true; // Everything reachable from the root counts.
        return child.path.startsWith(parent.path.endsWith("/") ? parent.path : parent.path + "/");
    }

    @Override
    public ParcelFileDescriptor openDocument(String documentId, String mode, @Nullable CancellationSignal signal) throws FileNotFoundException {
        final Id id = Id.parse(documentId);
        try {
            final SFTPClient sftp = sftp(id);
            final String path = resolve(id);
            if ("r".equals(mode)) return streamDownload(sftp, path);
            if ("w".equals(mode) || "wt".equals(mode)) return streamUpload(sftp, path);
            return editInPlace(sftp, path, mode);
        } catch (IOException e) {
            throw notFound(id, e);
        }
    }

    @Override
    public AssetFileDescriptor openDocumentThumbnail(String documentId, Point sizeHint, CancellationSignal signal) throws FileNotFoundException {
        throw new FileNotFoundException("No thumbnails over SFTP");
    }

    @Override
    public String createDocument(String parentDocumentId, String mimeType, String displayName) throws FileNotFoundException {
        Id parent = Id.parse(parentDocumentId);
        try {
            SFTPClient sftp = sftp(parent);
            String dir = resolve(parent);
            String name = uniqueName(sftp, dir, safeName(displayName));
            String path = join(dir, name);
            if (Document.MIME_TYPE_DIR.equals(mimeType)) {
                sftp.mkdir(path);
            } else {
                sftp.open(path, EnumSet.of(OpenMode.CREAT, OpenMode.WRITE, OpenMode.TRUNC)).close();
            }
            notifyChildrenChanged(parentDocumentId);
            return parent.connection + "|" + path;
        } catch (IOException e) {
            throw notFound(parent, e);
        }
    }

    @Override
    public void deleteDocument(String documentId) throws FileNotFoundException {
        Id id = Id.parse(documentId);
        try {
            SFTPClient sftp = sftp(id);
            deleteRecursive(sftp, resolve(id));
        } catch (IOException e) {
            throw notFound(id, e);
        }
    }

    @Override
    public String renameDocument(String documentId, String displayName) throws FileNotFoundException {
        Id id = Id.parse(documentId);
        try {
            String path = resolve(id);
            String target = join(parentOf(path), safeName(displayName));
            sftp(id).rename(path, target);
            return id.connection + "|" + target;
        } catch (IOException e) {
            throw notFound(id, e);
        }
    }

    // ---- transfers ----

    private ParcelFileDescriptor streamDownload(SFTPClient sftp, String path) throws IOException {
        final RemoteFile file = sftp.open(path, EnumSet.of(OpenMode.READ));
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
        final ParcelFileDescriptor writeEnd = pipe[1];
        mTransfers.execute(() -> {
            try (InputStream in = file.new RemoteFileInputStream(0);
                 OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                copy(in, out);
            } catch (IOException e) {
                Logger.logError(LOG_TAG, "Download of " + path + " failed: " + e.getMessage());
                try { writeEnd.closeWithError(e.getMessage()); } catch (IOException ignored) {}
            } finally {
                try { file.close(); } catch (IOException ignored) {}
            }
        });
        return pipe[0];
    }

    private ParcelFileDescriptor streamUpload(SFTPClient sftp, String path) throws IOException {
        final RemoteFile file = sftp.open(path, EnumSet.of(OpenMode.CREAT, OpenMode.WRITE, OpenMode.TRUNC));
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
        final ParcelFileDescriptor readEnd = pipe[0];
        mTransfers.execute(() -> {
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(readEnd);
                 OutputStream out = file.new RemoteFileOutputStream(0, 16)) {
                copy(in, out);
            } catch (IOException e) {
                Logger.logError(LOG_TAG, "Upload of " + path + " failed: " + e.getMessage());
            } finally {
                try { file.close(); } catch (IOException ignored) {}
            }
        });
        return pipe[1];
    }

    /** Random access ("rw"): work on a local copy and upload it when the app closes the file. */
    private ParcelFileDescriptor editInPlace(SFTPClient sftp, String path, String mode) throws IOException {
        File cacheDir = new File(getContext().getCacheDir(), "sftp");
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) throw new IOException("No cache folder");
        final File local = File.createTempFile("edit", ".tmp", cacheDir);
        if (!mode.contains("t")) {
            try (RemoteFile rf = sftp.open(path, EnumSet.of(OpenMode.READ, OpenMode.CREAT));
                 InputStream in = rf.new RemoteFileInputStream(0);
                 OutputStream out = new FileOutputStream(local)) {
                copy(in, out);
            }
        }
        final long before = local.lastModified() ^ local.length();
        return ParcelFileDescriptor.open(local, ParcelFileDescriptor.parseMode(mode), mCloseHandler, e -> {
            mTransfers.execute(() -> {
                try {
                    if (e == null && ((local.lastModified() ^ local.length()) != before || mode.contains("t"))) {
                        try (RemoteFile rf = sftp.open(path, EnumSet.of(OpenMode.CREAT, OpenMode.WRITE, OpenMode.TRUNC));
                             OutputStream out = rf.new RemoteFileOutputStream(0, 16);
                             InputStream in = new FileInputStream(local)) {
                            copy(in, out);
                        }
                    }
                } catch (IOException ex) {
                    Logger.logError(LOG_TAG, "Upload of " + path + " failed: " + ex.getMessage());
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    local.delete();
                }
            });
        });
    }

    // ---- helpers ----

    private SFTPClient sftp(Id id) throws IOException {
        return SftpSessions.get(getContext(), id.connection).sftp;
    }

    private String resolve(Id id) throws IOException {
        if (HOME.equals(id.path)) return SftpSessions.get(getContext(), id.connection).home;
        return id.path;
    }

    private void deleteRecursive(SFTPClient sftp, String path) throws IOException {
        FileAttributes a = sftp.lstat(path);
        if (a.getType() == FileMode.Type.DIRECTORY) {
            for (RemoteResourceInfo e : sftp.ls(path)) {
                if (".".equals(e.getName()) || "..".equals(e.getName())) continue;
                deleteRecursive(sftp, e.getPath());
            }
            sftp.rmdir(path);
        } else {
            sftp.rm(path);
        }
    }

    private static String uniqueName(SFTPClient sftp, String dir, String name) throws IOException {
        if (sftp.statExistence(join(dir, name)) == null) return name;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            String candidate = base + " (" + i + ")" + ext;
            if (sftp.statExistence(join(dir, candidate)) == null) return candidate;
        }
        throw new IOException("Too many files named " + name);
    }

    private void addRow(MatrixCursor result, String docId, String name, boolean isDir, long size, long mtime) {
        MatrixCursor.RowBuilder row = result.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, docId);
        row.add(Document.COLUMN_DISPLAY_NAME, name);
        row.add(Document.COLUMN_MIME_TYPE, isDir ? Document.MIME_TYPE_DIR : mimeFor(name));
        row.add(Document.COLUMN_SIZE, isDir ? null : size);
        row.add(Document.COLUMN_LAST_MODIFIED, mtime > 0 ? mtime : null);
        int flags = Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        flags |= isDir ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        row.add(Document.COLUMN_FLAGS, flags);
    }

    private void notifyChildrenChanged(String parentDocumentId) {
        getContext().getContentResolver().notifyChange(
            DocumentsContract.buildChildDocumentsUri(AUTHORITY, parentDocumentId), null);
    }

    private static FileNotFoundException notFound(Id id, IOException e) {
        SftpSessions.invalidate(id.connection);
        FileNotFoundException f = new FileNotFoundException(e.getMessage());
        f.initCause(e);
        return f;
    }

    private static String mimeFor(String name) {
        int dot = name.lastIndexOf('.');
        if (dot >= 0) {
            String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
            if (m != null) return m;
        }
        return "application/octet-stream";
    }

    static String safeName(String name) {
        String n = name == null ? "" : name.replace('/', '_').replace('\0', '_').trim();
        return n.isEmpty() || ".".equals(n) || "..".equals(n) ? "unnamed" : n;
    }

    static String join(String dir, String name) {
        return dir.endsWith("/") ? dir + name : dir + "/" + name;
    }

    static String parentOf(String path) {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }

    static String basename(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? path : path.substring(i + 1);
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        out.flush();
    }

    static class Id {
        final String connection;
        final String path;

        Id(String connection, String path) {
            this.connection = connection;
            this.path = path;
        }

        static Id parse(String documentId) {
            int bar = documentId.indexOf('|');
            if (bar < 0) return new Id(documentId, HOME);
            return new Id(documentId.substring(0, bar), documentId.substring(bar + 1));
        }
    }
}
