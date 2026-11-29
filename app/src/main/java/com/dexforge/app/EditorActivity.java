package com.dexforge.app;

import android.os.Bundle;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;

import java.io.File;
import java.io.IOException;

/** Editor teks sederhana untuk berkas .smali / .xml / teks lain. */
public class EditorActivity extends AppCompatActivity {
    public static final String EXTRA_PATH = "path";

    private File file;
    private EditText editor;
    private boolean dirty;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_editor);
        file = new File(getIntent().getStringExtra(EXTRA_PATH));
        editor = findViewById(R.id.editor);

        MaterialToolbar tb = findViewById(R.id.editorToolbar);
        tb.setTitle(file.getName());
        tb.setNavigationIcon(R.drawable.ic_back);
        tb.setNavigationOnClickListener(v -> onBackPressed());
        tb.getMenu().add(0, 1, 0, "Simpan").setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        tb.getMenu().add(0, 2, 1, "Cari/Ganti").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
        tb.setOnMenuItemClickListener(it -> {
            if (it.getItemId() == 1) save();
            else if (it.getItemId() == 2) findReplace();
            return true;
        });

        try {
            editor.setText(Workspace.readText(file));
        } catch (IOException e) {
            Toast.makeText(this, "Gagal membuka: " + e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        dirty = false;
        editor.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int c, int d) {
            }

            public void onTextChanged(CharSequence s, int a, int c, int d) {
                dirty = true;
            }

            public void afterTextChanged(android.text.Editable e) {
            }
        });
    }

    private boolean save() {
        try {
            Workspace.writeText(file, editor.getText().toString());
            dirty = false;
            Toast.makeText(this, "Tersimpan", Toast.LENGTH_SHORT).show();
            return true;
        } catch (IOException e) {
            Toast.makeText(this, "Gagal menyimpan: " + e.getMessage(), Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void findReplace() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(p, p / 2, p, 0);
        EditText find = new EditText(this);
        find.setHint("Cari…");
        find.setSingleLine();
        EditText rep = new EditText(this);
        rep.setHint("Ganti dengan…");
        rep.setSingleLine();
        box.addView(find);
        box.addView(rep);
        new AlertDialog.Builder(this).setTitle("Cari/Ganti")
                .setView(box)
                .setPositiveButton("Ganti semua", (d, w) -> {
                    String f = find.getText().toString();
                    if (f.isEmpty()) return;
                    String t = editor.getText().toString();
                    int n = 0, i = 0;
                    while ((i = t.indexOf(f, i)) >= 0) {
                        n++;
                        i += f.length();
                    }
                    editor.setText(t.replace(f, rep.getText().toString()));
                    Toast.makeText(this, n + " diganti", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("Cari berikutnya", (d, w) -> {
                    String f = find.getText().toString();
                    int from = editor.getSelectionEnd();
                    int idx = editor.getText().toString().indexOf(f, Math.max(0, from));
                    if (idx < 0) idx = editor.getText().toString().indexOf(f);
                    if (idx >= 0) {
                        editor.requestFocus();
                        editor.setSelection(idx, idx + f.length());
                    } else {
                        Toast.makeText(this, "Tidak ditemukan", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Tutup", null).show();
    }

    @Override
    public void onBackPressed() {
        if (dirty) {
            new AlertDialog.Builder(this).setTitle("Simpan perubahan?")
                    .setPositiveButton("Simpan", (d, w) -> {
                        if (save()) finish();
                    })
                    .setNegativeButton("Buang", (d, w) -> finish())
                    .setNeutralButton("Batal", null).show();
        } else {
            super.onBackPressed();
        }
    }
}
