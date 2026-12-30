package com.termux.app.ssh;

import android.app.AlertDialog;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Saved SSH connections: tap to connect, long press for SFTP, copying a key, editing and more.
 */
public class SshManagerActivity extends AppCompatActivity {

    private final List<SshConnection> mConnections = new ArrayList<>();
    private ArrayAdapter<SshConnection> mAdapter;
    private ListView mListView;
    private View mEmptyView;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_ssh_manager);
        setTitle(R.string.ssh_title);

        mListView = findViewById(R.id.ssh_connections_list);
        mEmptyView = findViewById(R.id.ssh_connections_empty);

        mAdapter = new ArrayAdapter<SshConnection>(this, android.R.layout.simple_list_item_2, android.R.id.text1, mConnections) {
            @NonNull
            @Override
            public View getView(int position, @Nullable View convertView, @NonNull ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                SshConnection c = getItem(position);
                if (c != null) {
                    ((TextView) v.findViewById(android.R.id.text1)).setText(c.getDisplayName());
                    String summary = c.getSummary() + "   (ssh " + c.getHostAlias() + ")";
                    ((TextView) v.findViewById(android.R.id.text2)).setText(summary);
                }
                return v;
            }
        };
        mListView.setAdapter(mAdapter);
        mListView.setOnItemClickListener((parent, view, position, id) -> open(mConnections.get(position), SshLauncher.MODE_SSH));
        mListView.setOnItemLongClickListener((parent, view, position, id) -> {
            showActions(mConnections.get(position));
            return true;
        });

        findViewById(R.id.ssh_add_button).setOnClickListener(v -> showEditor(null));
        findViewById(R.id.ssh_generate_key_button).setOnClickListener(v -> {
            startActivity(SshLauncher.buildIntent(this, null, SshLauncher.MODE_KEYGEN));
            finish();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        mConnections.clear();
        mConnections.addAll(SshConnectionStore.loadSorted());
        mAdapter.notifyDataSetChanged();
        boolean empty = mConnections.isEmpty();
        mListView.setVisibility(empty ? View.GONE : View.VISIBLE);
        mEmptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
    }

    private void open(@NonNull SshConnection c, @NonNull String mode) {
        startActivity(SshLauncher.buildIntent(this, c.id, mode));
        finish();
    }

    private void showActions(@NonNull SshConnection c) {
        String[] items = {
            getString(R.string.ssh_action_connect),
            getString(R.string.ssh_action_sftp),
            getString(R.string.ssh_action_copy_id),
            getString(R.string.ssh_action_edit),
            getString(R.string.ssh_action_duplicate),
            getString(R.string.ssh_action_pin),
            getString(R.string.ssh_action_delete),
        };
        new AlertDialog.Builder(this)
            .setTitle(c.getDisplayName())
            .setItems(items, (d, which) -> {
                switch (which) {
                    case 0: open(c, SshLauncher.MODE_SSH); break;
                    case 1: open(c, SshLauncher.MODE_SFTP); break;
                    case 2: open(c, SshLauncher.MODE_COPY_ID); break;
                    case 3: showEditor(c); break;
                    case 4: showEditor(c.copy()); break;
                    case 5: SshLauncher.requestPinnedShortcut(this, c); break;
                    case 6: confirmDelete(c); break;
                }
            })
            .show();
    }

    private void confirmDelete(@NonNull SshConnection c) {
        new AlertDialog.Builder(this)
            .setMessage(getString(R.string.ssh_confirm_delete, c.getDisplayName()))
            .setPositiveButton(R.string.ssh_action_delete, (d, w) -> {
                try {
                    SshConnectionStore.delete(c.id);
                } catch (IOException e) {
                    Toast.makeText(this, getString(R.string.ssh_error_save, e.getMessage()), Toast.LENGTH_LONG).show();
                }
                reload();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    /** Add (connection == null) or edit a connection. */
    private void showEditor(@Nullable SshConnection connection) {
        final SshConnection c = connection != null ? connection : new SshConnection();
        final boolean isNew = connection == null || SshConnectionStore.get(c.id) == null;

        View form = LayoutInflater.from(this).inflate(R.layout.dialog_ssh_connection, null);
        EditText name = form.findViewById(R.id.ssh_field_name);
        EditText host = form.findViewById(R.id.ssh_field_host);
        EditText port = form.findViewById(R.id.ssh_field_port);
        EditText user = form.findViewById(R.id.ssh_field_user);
        EditText identity = form.findViewById(R.id.ssh_field_identity);
        EditText jump = form.findViewById(R.id.ssh_field_jump);
        EditText localFwd = form.findViewById(R.id.ssh_field_local_forwards);
        EditText dynFwd = form.findViewById(R.id.ssh_field_dynamic_forwards);
        EditText remoteCmd = form.findViewById(R.id.ssh_field_remote_command);
        EditText extra = form.findViewById(R.id.ssh_field_extra_args);
        CheckBox keepAlive = form.findViewById(R.id.ssh_check_keepalive);
        CheckBox compression = form.findViewById(R.id.ssh_check_compression);
        CheckBox agent = form.findViewById(R.id.ssh_check_agent);
        View advanced = form.findViewById(R.id.ssh_advanced_section);
        form.findViewById(R.id.ssh_advanced_toggle).setOnClickListener(v ->
            advanced.setVisibility(advanced.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));

        name.setText(c.name);
        host.setText(c.host);
        port.setText(String.valueOf(c.port));
        user.setText(c.user);
        identity.setText(c.identityFile);
        jump.setText(c.jumpHost);
        localFwd.setText(c.localForwards);
        dynFwd.setText(c.dynamicForwards);
        remoteCmd.setText(c.remoteCommand);
        extra.setText(c.extraArgs);
        keepAlive.setChecked(c.keepAlive);
        compression.setChecked(c.compression);
        agent.setChecked(c.forwardAgent);
        if (!c.jumpHost.isEmpty() || !c.localForwards.isEmpty() || !c.dynamicForwards.isEmpty()
            || !c.remoteCommand.isEmpty() || !c.extraArgs.isEmpty())
            advanced.setVisibility(View.VISIBLE);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle(isNew ? R.string.ssh_title_add : R.string.ssh_title_edit)
            .setView(form)
            .setPositiveButton(R.string.ssh_action_save, null) // Set below so invalid input keeps the dialog open.
            .setNegativeButton(android.R.string.cancel, null)
            .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            // Accept "user@host:port" typed straight into the host field.
            String h = host.getText().toString().trim();
            String u = user.getText().toString().trim();
            String p = port.getText().toString().trim();
            int at = h.lastIndexOf('@');
            if (at > 0) {
                if (u.isEmpty()) u = h.substring(0, at);
                h = h.substring(at + 1);
            }
            int colon = h.lastIndexOf(':');
            if (colon > 0 && h.indexOf(':') == colon && h.substring(colon + 1).matches("\\d+")) {
                p = h.substring(colon + 1);
                h = h.substring(0, colon);
            }

            int portNumber;
            try {
                portNumber = p.isEmpty() ? 22 : Integer.parseInt(p);
            } catch (NumberFormatException e) {
                portNumber = -1;
            }

            c.name = name.getText().toString().trim();
            c.host = h;
            c.port = portNumber;
            c.user = u;
            c.identityFile = identity.getText().toString().trim();
            c.jumpHost = jump.getText().toString().trim();
            c.localForwards = localFwd.getText().toString().trim();
            c.dynamicForwards = dynFwd.getText().toString().trim();
            c.remoteCommand = remoteCmd.getText().toString().trim();
            c.extraArgs = extra.getText().toString().trim();
            c.keepAlive = keepAlive.isChecked();
            c.compression = compression.isChecked();
            c.forwardAgent = agent.isChecked();

            if (!c.isValid()) {
                if (c.host.isEmpty() || c.host.contains(" ")) host.setError(getString(R.string.ssh_error_host));
                else port.setError(getString(R.string.ssh_error_port));
                return;
            }
            try {
                SshConnectionStore.put(c);
            } catch (IOException e) {
                Toast.makeText(this, getString(R.string.ssh_error_save, e.getMessage()), Toast.LENGTH_LONG).show();
                return;
            }
            dialog.dismiss();
            reload();
        }));
        dialog.show();
    }
}
