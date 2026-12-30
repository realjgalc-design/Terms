package com.termux.app.vnc;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.app.sftp.SftpSessions;
import com.termux.app.ssh.SshConnection;
import com.termux.app.ssh.SshConnectionStore;
import com.termux.app.ssh.SshSecretStore;
import com.termux.shared.logger.Logger;

import net.schmizz.sshj.connection.channel.direct.DirectConnection;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Full screen VNC viewer. Opens a saved server ({@link #EXTRA_ID}) or an address
 * ({@link #EXTRA_ADDRESS}, e.g. "192.168.1.20:1"), optionally through a saved SSH connection.
 */
public class VncActivity extends AppCompatActivity {

    private static final String LOG_TAG = "VncActivity";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_ADDRESS = "address";
    public static final String EXTRA_SSH = "ssh";

    private VncView mView;
    private TextView mStatus;
    private VncServer mServer;
    private volatile RfbClient mClient;
    private volatile Closeable mTransport;
    private volatile boolean mFinishing;

    public static Intent intentFor(@NonNull Context context, @NonNull String serverId) {
        return new Intent(context, VncActivity.class).putExtra(EXTRA_ID, serverId);
    }

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (getSupportActionBar() != null) getSupportActionBar().hide();

        mServer = VncServer.get(getIntent().getStringExtra(EXTRA_ID));
        if (mServer == null) {
            String address = getIntent().getStringExtra(EXTRA_ADDRESS);
            if (address == null || address.trim().isEmpty()) {
                finish();
                return;
            }
            mServer = new VncServer();
            mServer.setAddress(address);
            String ssh = getIntent().getStringExtra(EXTRA_SSH);
            if (ssh != null) mServer.sshConnectionId = resolveSshAlias(ssh);
        }
        setTitle(mServer.getDisplayName());
        buildUi();
        startConnect();
    }

    /** --ssh may be given as a connection id or as its ~/.ssh/config alias. */
    @NonNull
    private static String resolveSshAlias(@NonNull String s) {
        for (SshConnection c : SshConnectionStore.load())
            if (c.id.equals(s) || c.getHostAlias().equals(s) || c.getDisplayName().equalsIgnoreCase(s)) return c.id;
        return "";
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        mView = new VncView(this, null);
        column.addView(mView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        addButton(bar, getString(R.string.vnc_key_keyboard), v -> toggleKeyboard());
        Button pan = addButton(bar, getString(R.string.vnc_key_pan), null);
        pan.setOnClickListener(v -> {
            mView.setPanMode(!mView.isPanMode());
            pan.setText(mView.isPanMode() ? R.string.vnc_key_mouse : R.string.vnc_key_pan);
        });
        addButton(bar, "Ctrl", v -> mView.latchCtrl());
        addButton(bar, "Alt", v -> mView.latchAlt());
        addButton(bar, "Esc", v -> mView.tapKey(0xff1b));
        addButton(bar, "Tab", v -> mView.tapKey(0xff09));
        addButton(bar, "↑", v -> mView.tapKey(0xff52));
        addButton(bar, "↓", v -> mView.tapKey(0xff54));
        addButton(bar, "←", v -> mView.tapKey(0xff51));
        addButton(bar, "→", v -> mView.tapKey(0xff53));
        addButton(bar, getString(R.string.vnc_key_paste), v -> pasteClipboard());
        addButton(bar, getString(R.string.vnc_key_disconnect), v -> finish());
        HorizontalScrollView scroller = new HorizontalScrollView(this);
        scroller.addView(bar);
        scroller.setBackgroundColor(0xFF202020);
        column.addView(scroller, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(column);

        mStatus = new TextView(this);
        mStatus.setTextColor(Color.WHITE);
        mStatus.setGravity(Gravity.CENTER);
        mStatus.setPadding(32, 32, 32, 32);
        root.addView(mStatus, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        setContentView(root);
    }

    private Button addButton(LinearLayout bar, String label, @Nullable View.OnClickListener l) {
        Button b = new Button(this, null, android.R.attr.buttonBarButtonStyle);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        if (l != null) b.setOnClickListener(l);
        bar.addView(b);
        return b;
    }

    private void toggleKeyboard() {
        mView.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.toggleSoftInput(InputMethodManager.SHOW_FORCED, 0);
    }

    private void pasteClipboard() {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        RfbClient c = mClient;
        if (cm == null || c == null || !cm.hasPrimaryClip() || cm.getPrimaryClip() == null) return;
        CharSequence text = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
        if (text != null) c.clipboard(text.toString());
    }

    // ---- connection ----

    private void startConnect() {
        String sshId = mServer.sshConnectionId;
        if (!sshId.isEmpty() && SshSecretStore.isSupported() && SshSecretStore.has(this, sshId) && SshSecretStore.isLocked(this, sshId)) {
            SshConnection c = SshConnectionStore.get(sshId);
            SshSecretStore.unlock(this, getString(R.string.ssh_unlock_title, c != null ? c.getDisplayName() : "SSH"),
                new SshSecretStore.UnlockCallback() {
                    @Override public void onUnlocked() { connect(storedPassword(), true); }
                    @Override public void onFailed(@NonNull CharSequence reason) { showError(reason.toString()); }
                });
        } else {
            connect(storedPassword(), false);
        }
    }

    @Nullable
    private String storedPassword() {
        if (!SshSecretStore.isSupported() || !SshSecretStore.has(this, mServer.secretId())) return null;
        try {
            return SshSecretStore.get(this, mServer.secretId());
        } catch (Exception e) {
            return null;
        }
    }

    private void connect(@Nullable String password, boolean allowLocked) {
        mStatus.setVisibility(View.VISIBLE);
        mStatus.setText(getString(R.string.vnc_connecting, mServer.getSummary()));
        new Thread(() -> {
            try {
                RfbClient client = openClient(allowLocked);
                client.handshake(password);
                mClient = client;
                runOnUiThread(() -> {
                    mStatus.setVisibility(View.GONE);
                    mView.setClient(client, mServer.viewOnly);
                    mView.requestFocus();
                });
                client.run(new RfbClient.Listener() {
                    @Override public void onResize(int w, int h) { mView.onFramebufferResize(w, h); }
                    @Override public void onUpdate(int x, int y, int w, int h) { mView.onFramebufferUpdate(x, y, w, h); }
                    @Override public void onClipboard(@NonNull String text) {
                        runOnUiThread(() -> {
                            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("VNC", text));
                        });
                    }
                    @Override public void onBell() {}
                });
                if (!mFinishing) runOnUiThread(() -> showError(getString(R.string.vnc_disconnected)));
            } catch (RfbClient.AuthException e) {
                closeTransport();
                if (!mFinishing) runOnUiThread(() -> askPassword(e.passwordNeeded && password != null ? e.getMessage() : null, allowLocked));
            } catch (Exception e) {
                Logger.logError(LOG_TAG, "VNC connection failed: " + e);
                closeTransport();
                if (!mFinishing) runOnUiThread(() -> showError(String.valueOf(e.getMessage())));
            }
        }, "vnc").start();
    }

    @NonNull
    private RfbClient openClient(boolean allowLocked) throws IOException {
        if (!mServer.sshConnectionId.isEmpty()) {
            DirectConnection tunnel = SftpSessions.openTunnel(this, mServer.sshConnectionId, mServer.host, mServer.port, allowLocked);
            mTransport = tunnel;
            return new RfbClient(tunnel.getInputStream(), tunnel.getOutputStream());
        }
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(mServer.host, mServer.port), 15000);
        socket.setTcpNoDelay(true);
        mTransport = socket;
        return new RfbClient(socket.getInputStream(), socket.getOutputStream());
    }

    private void askPassword(@Nullable String error, boolean allowLocked) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 16, 48, 0);
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(R.string.vnc_password_hint);
        box.addView(input);
        CheckBox remember = new CheckBox(this);
        remember.setText(R.string.vnc_password_remember);
        remember.setVisibility(SshSecretStore.isSupported() ? View.VISIBLE : View.GONE);
        box.addView(remember);
        new AlertDialog.Builder(this)
            .setTitle(mServer.getDisplayName())
            .setMessage(error != null ? error : getString(R.string.vnc_password_prompt))
            .setView(box)
            .setPositiveButton(R.string.vnc_connect, (d, w) -> {
                String pw = input.getText().toString();
                if (remember.isChecked() && SshSecretStore.isSupported() && VncServer.get(mServer.id) != null) {
                    try {
                        SshSecretStore.put(this, mServer.secretId(), pw, false);
                    } catch (Exception e) {
                        Logger.logError(LOG_TAG, "Cannot save VNC password: " + e.getMessage());
                    }
                }
                connect(pw, allowLocked);
            })
            .setNegativeButton(android.R.string.cancel, (d, w) -> finish())
            .setCancelable(false)
            .show();
    }

    private void showError(@NonNull String message) {
        mStatus.setVisibility(View.VISIBLE);
        mStatus.setText(message);
        new AlertDialog.Builder(this)
            .setTitle(mServer.getDisplayName())
            .setMessage(message)
            .setPositiveButton(R.string.vnc_retry, (d, w) -> startConnect())
            .setNegativeButton(R.string.vnc_key_disconnect, (d, w) -> finish())
            .setCancelable(false)
            .show();
    }

    private void closeTransport() {
        RfbClient c = mClient;
        mClient = null;
        if (c != null) c.close();
        Closeable t = mTransport;
        mTransport = null;
        if (t != null) try { t.close(); } catch (IOException ignored) {}
    }

    @Override
    protected void onDestroy() {
        mFinishing = true;
        new Thread(this::closeTransport).start();
        super.onDestroy();
    }
}
