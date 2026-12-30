package com.termux.app.vnc;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * A small VNC (RFB 3.3/3.7/3.8) client: None and VNC password authentication; Raw, CopyRect and
 * ZRLE encodings; server-side resize. Pixels are kept as ARGB ints in {@link #pixels}.
 *
 * Use: construct with the connection's streams, call {@link #handshake}, then {@link #run} on a
 * background thread. Input methods may be called from any thread.
 */
public class RfbClient {

    public interface Listener {
        /** The framebuffer was (re)allocated; read {@link #width}, {@link #height}, {@link #pixels}. */
        void onResize(int width, int height);
        /** A region of {@link #pixels} changed. */
        void onUpdate(int x, int y, int w, int h);
        void onClipboard(@NonNull String text);
        void onBell();
    }

    public static class AuthException extends IOException {
        public final boolean passwordNeeded;
        AuthException(String m, boolean passwordNeeded) {
            super(m);
            this.passwordNeeded = passwordNeeded;
        }
    }

    private static final int ENC_RAW = 0, ENC_COPYRECT = 1, ENC_ZRLE = 16, ENC_DESKTOP_SIZE = -223;

    private final DataInputStream mIn;
    private final DataOutputStream mOut;
    private final Inflater mInflater = new Inflater();
    private volatile boolean mClosed;

    public volatile int width, height;
    /** ARGB framebuffer, width * height. Replaced on resize. */
    public volatile int[] pixels = new int[0];
    public String desktopName = "";

    private int mButtons;

    public RfbClient(@NonNull InputStream in, @NonNull OutputStream out) {
        mIn = new DataInputStream(new BufferedInputStream(in, 64 * 1024));
        mOut = new DataOutputStream(new BufferedOutputStream(out, 8 * 1024));
    }

    /** Version, security and init exchange. Throws {@link AuthException} if a password is needed or wrong. */
    public void handshake(@Nullable String password) throws IOException {
        byte[] v = new byte[12];
        mIn.readFully(v);
        String version = new String(v, StandardCharsets.US_ASCII);
        if (!version.startsWith("RFB ")) throw new IOException("Not a VNC server");
        int minor = Integer.parseInt(version.substring(8, 11));
        if (minor >= 8) minor = 8; else if (minor >= 7) minor = 7; else minor = 3;
        mOut.write(String.format("RFB 003.%03d\n", minor).getBytes(StandardCharsets.US_ASCII));
        mOut.flush();

        int type;
        if (minor == 3) {
            type = mIn.readInt();
            if (type == 0) throw new IOException(readString());
        } else {
            int n = mIn.readUnsignedByte();
            if (n == 0) throw new IOException(readString());
            boolean none = false, vnc = false;
            for (int i = 0; i < n; i++) {
                int t = mIn.readUnsignedByte();
                if (t == 1) none = true;
                if (t == 2) vnc = true;
            }
            if (none && (password == null || !vnc)) type = 1;
            else if (vnc) type = 2;
            else throw new IOException("The server needs an authentication type this viewer does not support (try a server with VNC password auth, or tunnel over SSH)");
            mOut.writeByte(type);
            mOut.flush();
        }

        if (type == 2) {
            if (password == null) throw new AuthException("Password required", true);
            byte[] challenge = new byte[16];
            mIn.readFully(challenge);
            mOut.write(vncAuthResponse(password, challenge));
            mOut.flush();
        } else if (type != 1) {
            throw new IOException("Unsupported security type " + type);
        }

        if (type == 2 || minor == 8) {
            int result = mIn.readInt();
            if (result != 0) {
                String reason = minor == 8 ? readString() : "Authentication failed";
                throw new AuthException(reason, type == 2);
            }
        }

        mOut.writeByte(1); // ClientInit: shared session, don't kick other viewers.
        mOut.flush();

        int w = mIn.readUnsignedShort();
        int h = mIn.readUnsignedShort();
        mIn.skipBytes(16); // Server pixel format: we set our own below.
        desktopName = readString();
        allocate(w, h);

        // SetPixelFormat: 32 bpp, depth 24, little endian, true colour, 0x00RRGGBB.
        synchronized (mOut) {
            mOut.writeByte(0);
            mOut.write(new byte[3]);
            mOut.write(new byte[]{32, 24, 0, 1, 0, (byte) 255, 0, (byte) 255, 0, (byte) 255, 16, 8, 0, 0, 0, 0});
            int[] encodings = {ENC_ZRLE, ENC_COPYRECT, ENC_RAW, ENC_DESKTOP_SIZE};
            mOut.writeByte(2);
            mOut.writeByte(0);
            mOut.writeShort(encodings.length);
            for (int e : encodings) mOut.writeInt(e);
            mOut.flush();
        }
    }

    /** Message loop. Returns when the connection closes; throws on protocol or network errors. */
    public void run(@NonNull Listener listener) throws IOException {
        listener.onResize(width, height);
        requestUpdate(false);
        while (!mClosed) {
            int type = mIn.readUnsignedByte();
            switch (type) {
                case 0: readFramebufferUpdate(listener); requestUpdate(true); break;
                case 1: { // SetColourMapEntries: unused with true colour.
                    mIn.skipBytes(3);
                    int n = mIn.readUnsignedShort();
                    mIn.skipBytes(n * 6);
                    break;
                }
                case 2: listener.onBell(); break;
                case 3: {
                    mIn.skipBytes(3);
                    int len = mIn.readInt();
                    byte[] text = new byte[len];
                    mIn.readFully(text);
                    listener.onClipboard(new String(text, StandardCharsets.ISO_8859_1));
                    break;
                }
                default: throw new IOException("Unknown server message " + type);
            }
        }
    }

    public void close() {
        mClosed = true;
        try { mIn.close(); } catch (IOException ignored) {}
        try { mOut.close(); } catch (IOException ignored) {}
    }

    // ---- input ----

    public void pointer(int x, int y, int buttons) {
        mButtons = buttons;
        sendPointer(x, y, buttons);
    }

    /** Wheel: button 4 is up, 5 is down. */
    public void scroll(int x, int y, boolean up) {
        int b = up ? 8 : 16;
        sendPointer(x, y, mButtons | b);
        sendPointer(x, y, mButtons);
    }

    public void key(int keysym, boolean down) {
        synchronized (mOut) {
            try {
                mOut.writeByte(4);
                mOut.writeByte(down ? 1 : 0);
                mOut.writeShort(0);
                mOut.writeInt(keysym);
                mOut.flush();
            } catch (IOException ignored) {}
        }
    }

    public void clipboard(@NonNull String text) {
        byte[] b = text.getBytes(StandardCharsets.ISO_8859_1);
        synchronized (mOut) {
            try {
                mOut.writeByte(6);
                mOut.write(new byte[3]);
                mOut.writeInt(b.length);
                mOut.write(b);
                mOut.flush();
            } catch (IOException ignored) {}
        }
    }

    private void sendPointer(int x, int y, int buttons) {
        x = Math.max(0, Math.min(width - 1, x));
        y = Math.max(0, Math.min(height - 1, y));
        synchronized (mOut) {
            try {
                mOut.writeByte(5);
                mOut.writeByte(buttons);
                mOut.writeShort(x);
                mOut.writeShort(y);
                mOut.flush();
            } catch (IOException ignored) {}
        }
    }

    private void requestUpdate(boolean incremental) throws IOException {
        synchronized (mOut) {
            mOut.writeByte(3);
            mOut.writeByte(incremental ? 1 : 0);
            mOut.writeShort(0);
            mOut.writeShort(0);
            mOut.writeShort(width);
            mOut.writeShort(height);
            mOut.flush();
        }
    }

    // ---- decoding ----

    private void readFramebufferUpdate(Listener listener) throws IOException {
        mIn.skipBytes(1);
        int n = mIn.readUnsignedShort();
        for (int i = 0; i < n; i++) {
            int x = mIn.readUnsignedShort(), y = mIn.readUnsignedShort();
            int w = mIn.readUnsignedShort(), h = mIn.readUnsignedShort();
            int enc = mIn.readInt();
            switch (enc) {
                case ENC_RAW: readRaw(x, y, w, h); break;
                case ENC_COPYRECT: readCopyRect(x, y, w, h); break;
                case ENC_ZRLE: readZrle(x, y, w, h); break;
                case ENC_DESKTOP_SIZE:
                    allocate(w, h);
                    listener.onResize(w, h);
                    continue;
                default: throw new IOException("Server sent unsupported encoding " + enc);
            }
            listener.onUpdate(x, y, w, h);
        }
    }

    private void readRaw(int x, int y, int w, int h) throws IOException {
        byte[] row = new byte[w * 4];
        int[] fb = pixels;
        for (int j = 0; j < h; j++) {
            mIn.readFully(row);
            int off = (y + j) * width + x;
            for (int i = 0, p = 0; i < w; i++, p += 4)
                fb[off + i] = 0xFF000000 | (row[p + 2] & 0xFF) << 16 | (row[p + 1] & 0xFF) << 8 | (row[p] & 0xFF);
        }
    }

    private void readCopyRect(int x, int y, int w, int h) throws IOException {
        int sx = mIn.readUnsignedShort(), sy = mIn.readUnsignedShort();
        int[] fb = pixels;
        if (sy < y) {
            for (int j = h - 1; j >= 0; j--) System.arraycopy(fb, (sy + j) * width + sx, fb, (y + j) * width + x, w);
        } else {
            for (int j = 0; j < h; j++) System.arraycopy(fb, (sy + j) * width + sx, fb, (y + j) * width + x, w);
        }
    }

    private void readZrle(int x, int y, int w, int h) throws IOException {
        int len = mIn.readInt();
        byte[] compressed = new byte[len];
        mIn.readFully(compressed);
        mInflater.setInput(compressed);
        DataInputStream z = new DataInputStream(new InflaterStream(mInflater));
        int[] fb = pixels;
        int[] palette = new int[128];
        for (int ty = y; ty < y + h; ty += 64) {
            int th = Math.min(64, y + h - ty);
            for (int tx = x; tx < x + w; tx += 64) {
                int tw = Math.min(64, x + w - tx);
                int sub = z.readUnsignedByte();
                if (sub == 0) {
                    for (int j = 0; j < th; j++)
                        for (int i = 0; i < tw; i++) fb[(ty + j) * width + tx + i] = cpixel(z);
                } else if (sub == 1) {
                    int c = cpixel(z);
                    for (int j = 0; j < th; j++) {
                        int off = (ty + j) * width + tx;
                        for (int i = 0; i < tw; i++) fb[off + i] = c;
                    }
                } else if (sub <= 16) {
                    for (int p = 0; p < sub; p++) palette[p] = cpixel(z);
                    int bits = sub == 2 ? 1 : sub <= 4 ? 2 : 4;
                    int mask = (1 << bits) - 1;
                    for (int j = 0; j < th; j++) {
                        int b = 0, nb = 0;
                        int off = (ty + j) * width + tx;
                        for (int i = 0; i < tw; i++) {
                            if (nb == 0) { b = z.readUnsignedByte(); nb = 8; }
                            nb -= bits;
                            fb[off + i] = palette[(b >> nb) & mask];
                        }
                    }
                } else if (sub == 128 || sub >= 130) {
                    boolean usePalette = sub >= 130;
                    if (usePalette) for (int p = 0; p < sub - 128; p++) palette[p] = cpixel(z);
                    int total = tw * th, done = 0;
                    while (done < total) {
                        int c, run = 1;
                        if (usePalette) {
                            int idx = z.readUnsignedByte();
                            c = palette[idx & 127];
                            if ((idx & 128) != 0) run = runLength(z);
                        } else {
                            c = cpixel(z);
                            run = runLength(z);
                        }
                        for (int k = 0; k < run && done < total; k++, done++)
                            fb[(ty + done / tw) * width + tx + done % tw] = c;
                    }
                } else {
                    throw new IOException("Bad ZRLE subencoding " + sub);
                }
            }
        }
    }

    private static int runLength(DataInputStream z) throws IOException {
        int run = 1, b;
        do {
            b = z.readUnsignedByte();
            run += b;
        } while (b == 255);
        return run;
    }

    /** ZRLE compressed pixel: 3 bytes, little endian B G R. */
    private static int cpixel(DataInputStream z) throws IOException {
        int b = z.readUnsignedByte(), g = z.readUnsignedByte(), r = z.readUnsignedByte();
        return 0xFF000000 | r << 16 | g << 8 | b;
    }

    private void allocate(int w, int h) {
        width = w;
        height = h;
        pixels = new int[w * h];
    }

    private String readString() throws IOException {
        int len = mIn.readInt();
        if (len < 0 || len > 1 << 20) throw new IOException("Bad string length");
        byte[] b = new byte[len];
        mIn.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    /** VNC auth: DES-encrypt the challenge with the password, each key byte bit-reversed. */
    static byte[] vncAuthResponse(@NonNull String password, @NonNull byte[] challenge) throws IOException {
        byte[] key = new byte[8];
        byte[] pw = password.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < 8 && i < pw.length; i++) key[i] = (byte) (Integer.reverse(pw[i] & 0xFF) >>> 24);
        try {
            Cipher des = Cipher.getInstance("DES/ECB/NoPadding");
            des.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "DES"));
            return des.doFinal(challenge);
        } catch (Exception e) {
            throw new IOException("DES unavailable: " + e.getMessage());
        }
    }

    /** Reads inflated bytes from the connection-wide ZRLE inflater. */
    private static class InflaterStream extends InputStream {
        private final Inflater mInf;
        private final byte[] mOne = new byte[1];

        InflaterStream(Inflater inf) { mInf = inf; }

        @Override
        public int read() throws IOException {
            return read(mOne, 0, 1) < 0 ? -1 : mOne[0] & 0xFF;
        }

        @Override
        public int read(@NonNull byte[] b, int off, int len) throws IOException {
            try {
                int n;
                while ((n = mInf.inflate(b, off, len)) == 0) {
                    if (mInf.needsInput() || mInf.needsDictionary()) throw new EOFException("ZRLE data ended early");
                }
                return n;
            } catch (DataFormatException e) {
                throw new IOException(e);
            }
        }
    }

    /** Test hook: decode a ZRLE rectangle from raw bytes. */
    static RfbClient forTest(int w, int h, byte[] serverBytes) {
        RfbClient c = new RfbClient(new ByteArrayInputStream(serverBytes), new java.io.ByteArrayOutputStream());
        c.allocate(w, h);
        return c;
    }

    void testReadUpdate(Listener l) throws IOException {
        readFramebufferUpdate(l);
    }
}
