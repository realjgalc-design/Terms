package com.termux.app.vnc;

import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.termux.R;
import com.termux.app.ssh.SshConnection;
import com.termux.app.ssh.SshConnectionStore;
import com.termux.app.ssh.SshSecretStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Saved VNC servers: tap to open in the built-in viewer, long press to edit or delete. */
public class VncServersActivity extends AppCompatActivity {

    private final List<VncServer> mServers = new ArrayList<>();
    private ArrayAdapter<VncServer> mAdapter;
    private TextView mEmpty;
    private ListView mList;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.vnc_title);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        mList = new ListView(this);
        mEmpty = new TextView(this);
        mEmpty.setText(R.string.vnc_empty);
        mEmpty.setPadding(48, 48, 48, 48);
        root.addView(mList, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(mEmpty, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        android.widget.Button add = new android.widget.Button(this, null, android.R.attr.buttonBarButtonStyle);
        add.setText(R.string.ssh_action_add);
        add.setOnClickListener(v -> showEditor(null));
        root.addView(add);
        setContentView(root);

        mAdapter = new ArrayAdapter<VncServer>(this, android.R.layout.simple_list_item_2, android.R.id.text1, mServers) {
            @NonNull
            @Override
            public View getView(int position, @Nullable View convertView, @NonNull ViewGroup parent) {
                View v = super.getView(position, convertView, parent);
                VncServer s = getItem(position);
                if (s != null) {
                    ((TextView) v.findViewById(android.R.id.text1)).setText(s.getDisplayName());
                    ((TextView) v.findViewById(android.R.id.text2)).setText(s.getSummary());
                }
                return v;
            }
        };
        mList.setAdapter(mAdapter);
        mList.setOnItemClickListener((p, v, pos, id) -> startActivity(VncActivity.intentFor(this, mServers.get(pos).id)));
        mList.setOnItemLongClickListener((p, v, pos, id) -> {
            VncServer s = mServers.get(pos);
            new AlertDialog.Builder(this)
                .setTitle(s.getDisplayName())
                .setItems(new String[]{getString(R.string.ssh_action_edit), getString(R.string.ssh_action_delete)}, (d, which) -> {
                    if (which == 0) showEditor(s);
                    else {
                        try {
                            VncServer.delete(s.id);
                            if (SshSecretStore.isSupported()) SshSecretStore.delete(this, s.secretId());
                        } catch (IOException e) {
                            Toast.makeText(this, getString(R.string.ssh_error_save, e.getMessage()), Toast.LENGTH_LONG).show();
                        }
                        reload();
                    }
                })
                .show();
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        mServers.clear();
        mServers.addAll(VncServer.loadAll());
        mAdapter.notifyDataSetChanged();
        mList.setVisibility(mServers.isEmpty() ? View.GONE : View.VISIBLE);
        mEmpty.setVisibility(mServers.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showEditor(@Nullable VncServer existing) {
        final VncServer s = existing != null ? existing : new VncServer();
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(48, 16, 48, 0);
        EditText name = field(form, R.string.vnc_hint_name, InputType.TYPE_CLASS_TEXT);
        EditText address = field(form, R.string.vnc_hint_address, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        TextView viaLabel = new TextView(this);
        viaLabel.setText(R.string.vnc_label_via);
        form.addView(viaLabel);
        Spinner via = new Spinner(this);
        final List<SshConnection> sshList = SshConnectionStore.loadSorted();
        List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.vnc_via_direct));
        int selected = 0;
        for (int i = 0; i < sshList.size(); i++) {
            labels.add(sshList.get(i).getDisplayName());
            if (sshList.get(i).id.equals(s.sshConnectionId)) selected = i + 1;
        }
        via.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, labels));
        via.setSelection(selected);
        form.addView(via);
        EditText password = field(form, R.string.vnc_hint_password, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (!SshSecretStore.isSupported()) password.setVisibility(View.GONE);
        CheckBox viewOnly = new CheckBox(this);
        viewOnly.setText(R.string.vnc_label_view_only);
        form.addView(viewOnly);

        name.setText(s.name);
        if (!s.host.isEmpty()) address.setText(s.getAddress());
        viewOnly.setChecked(s.viewOnly);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle(existing == null ? R.string.vnc_title_add : R.string.vnc_title_edit)
            .setView(form)
            .setPositiveButton(R.string.ssh_action_save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String a = address.getText().toString().trim();
            if (a.isEmpty() || a.contains(" ")) {
                address.setError(getString(R.string.ssh_error_host));
                return;
            }
            s.name = name.getText().toString().trim();
            s.setAddress(a);
            int pos = via.getSelectedItemPosition();
            s.sshConnectionId = pos > 0 ? sshList.get(pos - 1).id : "";
            s.viewOnly = viewOnly.isChecked();
            try {
                VncServer.put(s);
                String pw = password.getText().toString();
                if (!pw.isEmpty() && SshSecretStore.isSupported()) SshSecretStore.put(this, s.secretId(), pw, false);
            } catch (Exception e) {
                Toast.makeText(this, getString(R.string.ssh_error_save, e.getMessage()), Toast.LENGTH_LONG).show();
                return;
            }
            dialog.dismiss();
            reload();
        }));
        dialog.show();
    }

    private EditText field(LinearLayout form, int hint, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        form.addView(e);
        return e;
    }
}
