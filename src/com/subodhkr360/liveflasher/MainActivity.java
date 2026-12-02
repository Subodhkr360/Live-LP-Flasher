package com.subodhkr360.liveflasher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQ_PICK_IMG = 1001;

    private TextView tvSuperStats;
    private TextView badgeSlot;
    private TextView tabFlash;
    private TextView tabBackup;
    private LinearLayout cardFlash;
    private LinearLayout cardBackup;

    private Button btnRefresh;
    private Button btnPickFile;
    private TextView tvSelectedFile;
    private Spinner spinnerFlashPart;
    private Button btnFlash;
    private Button btnReboot;

    private TextView tvBackupDir;
    private Spinner spinnerBackupPart;
    private Button btnBackupPart;
    private Button btnBackupSuper;

    private TextView tvProgressLabel;
    private ProgressBar progressBar;
    private ScrollView scrollLog;
    private TextView tvLog;

    private final List<String> partNames = new ArrayList<>();
    private final List<String> partLabels = new ArrayList<>();
    private final List<Long> partSizes = new ArrayList<>();
    private ArrayAdapter<String> spinnerAdapter;

    private String selectedImgPath = null;
    private boolean isStagedCopy = false;
    private boolean busy = false;
    private long superSizeBytes = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        loadSuperInfo();
    }

    private void bindViews() {
        tvSuperStats = findViewById(R.id.tv_super_stats);
        badgeSlot = findViewById(R.id.badge_slot);
        tabFlash = findViewById(R.id.tab_flash);
        tabBackup = findViewById(R.id.tab_backup);
        cardFlash = findViewById(R.id.card_flash);
        cardBackup = findViewById(R.id.card_backup);

        btnRefresh = findViewById(R.id.btn_refresh);
        btnPickFile = findViewById(R.id.btn_pick_file);
        tvSelectedFile = findViewById(R.id.tv_selected_file);
        spinnerFlashPart = findViewById(R.id.spinner_flash_part);
        btnFlash = findViewById(R.id.btn_flash);
        btnReboot = findViewById(R.id.btn_reboot);

        tvBackupDir = findViewById(R.id.tv_backup_dir);
        spinnerBackupPart = findViewById(R.id.spinner_backup_part);
        btnBackupPart = findViewById(R.id.btn_backup_part);
        btnBackupSuper = findViewById(R.id.btn_backup_super);

        tvProgressLabel = findViewById(R.id.tv_progress_label);
        progressBar = findViewById(R.id.progress_bar);
        scrollLog = findViewById(R.id.scroll_log);
        tvLog = findViewById(R.id.tv_log);

        spinnerAdapter = new ArrayAdapter<>(this, R.layout.item_coloros_spinner_selected, partLabels);
        spinnerAdapter.setDropDownViewResource(R.layout.item_coloros_dropdown);
        spinnerFlashPart.setAdapter(spinnerAdapter);
        spinnerBackupPart.setAdapter(spinnerAdapter);

        btnFlash.setEnabled(false);
        btnFlash.setAlpha(0.5f);
        btnReboot.setEnabled(false);
        btnReboot.setAlpha(0.5f);

        tabFlash.setOnClickListener(v -> switchTab(true));
        tabBackup.setOnClickListener(v -> switchTab(false));

        btnRefresh.setOnClickListener(v -> loadSuperInfo());
        btnPickFile.setOnClickListener(v -> openFilePicker());
        btnFlash.setOnClickListener(v -> confirmAndFlash());
        btnReboot.setOnClickListener(v -> confirmReboot());

        btnBackupPart.setOnClickListener(v -> confirmBackupPart());
        btnBackupSuper.setOnClickListener(v -> confirmBackupSuper());

        updateBackupDirText();
    }

    private void switchTab(boolean flashTab) {
        if (busy) return;
        cardFlash.setVisibility(flashTab ? View.VISIBLE : View.GONE);
        cardBackup.setVisibility(flashTab ? View.GONE : View.VISIBLE);

        tabFlash.setBackgroundResource(flashTab ? R.drawable.tab_pill_active : R.drawable.tab_pill_inactive);
        tabFlash.setTextColor(flashTab ? Color.WHITE : getColor(R.color.text_secondary));

        tabBackup.setBackgroundResource(flashTab ? R.drawable.tab_pill_inactive : R.drawable.tab_pill_active);
        tabBackup.setTextColor(flashTab ? getColor(R.color.text_secondary) : Color.WHITE);
    }

    private File getBackupDir() {
        return new File(Environment.getExternalStorageDirectory(), "LiveFlasher_Backups");
    }

    private void updateBackupDirText() {
        File dir = getBackupDir();
        long usable = Environment.getExternalStorageDirectory().getUsableSpace();
        tvBackupDir.setText(String.format(Locale.US, "%s\nStorage free: %.2f GB",
                dir.getAbsolutePath(), usable / (1024.0 * 1024.0 * 1024.0)));
    }

    private void appendLog(String msg) {
        runOnUiThread(() -> {
            tvLog.append(msg + "\n");
            scrollLog.post(() -> scrollLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void setBusy(boolean b) {
        busy = b;
        runOnUiThread(() -> {
            btnPickFile.setEnabled(!b);
            btnRefresh.setEnabled(!b);
            spinnerFlashPart.setEnabled(!b);
            spinnerBackupPart.setEnabled(!b);
            btnBackupPart.setEnabled(!b && !partNames.isEmpty());
            btnBackupSuper.setEnabled(!b && superSizeBytes > 0);
            boolean canFlash = !b && selectedImgPath != null && !partNames.isEmpty();
            btnFlash.setEnabled(canFlash);
            btnFlash.setAlpha(canFlash ? 1.0f : 0.5f);
        });
    }

    private Process runRootHelper(String... args) throws Exception {
        String apkPath = getApplicationInfo().sourceDir;
        StringBuilder cmd = new StringBuilder();
        cmd.append("CLASSPATH='").append(apkPath.replace("'", "'\\''"))
           .append("' /system/bin/app_process /system/bin com.subodhkr360.liveflasher.RootFlasher");
        for (String a : args) {
            cmd.append(" '").append(a.replace("'", "'\\''")).append("'");
        }
        return new ProcessBuilder("su", "-c", cmd.toString()).redirectErrorStream(true).start();
    }

    private void loadSuperInfo() {
        if (busy) return;
        setBusy(true);
        runOnUiThread(() -> tvProgressLabel.setText("Scanning..."));
        new Thread(() -> {
            try {
                Process p = runRootHelper("info");
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                String slotMode = "A/B";
                String activeSlot = "";
                long totalFree = 0;
                long superSize = 0;
                List<String> newNames = new ArrayList<>();
                List<String> newLabels = new ArrayList<>();
                List<Long> newSizes = new ArrayList<>();

                while ((line = br.readLine()) != null) {
                    if (line.startsWith("SLOT_MODE=")) {
                        slotMode = line.substring(10);
                    } else if (line.startsWith("ACTIVE_SLOT=")) {
                        activeSlot = line.substring(12);
                    } else if (line.startsWith("SUPER_SIZE=")) {
                        superSize = Long.parseLong(line.substring(11));
                    } else if (line.startsWith("TOTAL_FREE_BYTES=")) {
                        totalFree = Long.parseLong(line.substring(17));
                    } else if (line.startsWith("PART|")) {
                        String[] cols = line.split("\\|");
                        if (cols.length >= 6) {
                            String name = cols[1];
                            long bytes = Long.parseLong(cols[5]);
                            double mb = bytes / (1024.0 * 1024.0);
                            newNames.add(name);
                            newSizes.add(bytes);
                            newLabels.add(String.format(Locale.US, "%s  (%.1f MB)", name, mb));
                        }
                    } else if (line.startsWith("ERROR|")) {
                        appendLog("[ERR] " + line.substring(6));
                    }
                }
                int rc = p.waitFor();
                superSizeBytes = superSize;
                final String badgeText = "A-Only".equals(slotMode)
                        ? "A-Only"
                        : ("A/B (" + activeSlot + ")");
                final String statsText = String.format(Locale.US,
                        "Super: %.2f GB  •  Free: %.2f GB  •  %d partitions",
                        superSize / (1024.0 * 1024.0 * 1024.0),
                        totalFree / (1024.0 * 1024.0 * 1024.0),
                        newNames.size());

                runOnUiThread(() -> {
                    if (rc == 0 && !newNames.isEmpty()) {
                        partNames.clear();
                        partLabels.clear();
                        partSizes.clear();
                        partNames.addAll(newNames);
                        partLabels.addAll(newLabels);
                        partSizes.addAll(newSizes);
                        spinnerAdapter.notifyDataSetChanged();
                        badgeSlot.setText(badgeText);
                        tvSuperStats.setText(statsText);
                        tvProgressLabel.setText("Ready");
                        autoMatchPartition();
                    } else {
                        badgeSlot.setText("No Root");
                        tvSuperStats.setText("Failed to read super (grant KernelSU/root)");
                        tvProgressLabel.setText("Error");
                    }
                    updateBackupDirText();
                });
            } catch (Exception e) {
                appendLog("[ERR] " + e.getMessage());
            } finally {
                setBusy(false);
            }
        }).start();
    }

    private void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_PICK_IMG);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_IMG && resultCode == RESULT_OK && data != null && data.getData() != null) {
            resolveSelectedUri(data.getData());
        }
    }

    private String getDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        return last != null ? last : "image.img";
    }

    private String tryResolveDirectPath(Uri uri) {
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            return uri.getPath();
        }
        if ("com.android.externalstorage.documents".equals(uri.getAuthority())) {
            String docId = DocumentsContract.getDocumentId(uri);
            String[] split = docId.split(":");
            if (split.length >= 2 && "primary".equalsIgnoreCase(split[0])) {
                File f = new File(Environment.getExternalStorageDirectory(), split[1]);
                if (f.exists() && f.canRead()) return f.getAbsolutePath();
            }
        }
        return null;
    }

    private void resolveSelectedUri(Uri uri) {
        String name = getDisplayName(uri);
        String direct = tryResolveDirectPath(uri);
        if (direct != null) {
            selectedImgPath = direct;
            isStagedCopy = false;
            File f = new File(direct);
            tvSelectedFile.setText(String.format(Locale.US, "%s  (%.1f MB)\n%s",
                    name, f.length() / (1024.0 * 1024.0), direct));
            autoMatchPartition();
            setBusy(false);
            return;
        }

        setBusy(true);
        tvSelectedFile.setText("Staging " + name + "...");
        tvProgressLabel.setText("Staging...");
        new Thread(() -> {
            try {
                File staged = new File(getFilesDir(), "staged_flash.img");
                try (InputStream in = getContentResolver().openInputStream(uri);
                     FileOutputStream out = new FileOutputStream(staged)) {
                    if (in == null) throw new RuntimeException("Cannot open URI stream");
                    byte[] buf = new byte[4 * 1024 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                    }
                    out.getFD().sync();
                }
                selectedImgPath = staged.getAbsolutePath();
                isStagedCopy = true;
                runOnUiThread(() -> {
                    tvSelectedFile.setText(String.format(Locale.US, "%s  (%.1f MB) [staged]",
                            name, staged.length() / (1024.0 * 1024.0)));
                    tvProgressLabel.setText("Ready");
                    autoMatchPartition();
                });
            } catch (Exception e) {
                appendLog("[ERR] Staging failed: " + e.getMessage());
            } finally {
                setBusy(false);
            }
        }).start();
    }

    private void autoMatchPartition() {
        if (selectedImgPath == null || partNames.isEmpty()) return;
        String base = new File(selectedImgPath).getName().toLowerCase();
        if (base.endsWith(".img")) base = base.substring(0, base.length() - 4);
        for (int i = 0; i < partNames.size(); i++) {
            String p = partNames.get(i).toLowerCase();
            if (p.equals(base) || p.equals(base + "_a") || p.equals(base + "_b")) {
                spinnerFlashPart.setSelection(i);
                return;
            }
        }
    }

    private void confirmAndFlash() {
        int idx = spinnerFlashPart.getSelectedItemPosition();
        if (idx < 0 || idx >= partNames.size() || selectedImgPath == null) return;
        String targetPart = partNames.get(idx);
        File img = new File(selectedImgPath);

        new AlertDialog.Builder(this)
                .setTitle("Confirm Live Flash")
                .setMessage(String.format(Locale.US,
                        "Target: %s\nImage: %s (%.1f MB)\n\n"
                        + "Writes only to unallocated/unmounted sectors, verifies SHA-256 readback, then updates super metadata for next reboot.",
                        targetPart, img.getName(), img.length() / (1024.0 * 1024.0)))
                .setPositiveButton("Flash", (d, w) -> runRootTask("flash", targetPart, selectedImgPath, getBackupDir().getAbsolutePath()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmBackupPart() {
        int idx = spinnerBackupPart.getSelectedItemPosition();
        if (idx < 0 || idx >= partNames.size()) return;
        String targetPart = partNames.get(idx);
        long sz = partSizes.get(idx);
        if (sz <= 0) {
            appendLog("[ERR] " + targetPart + " is 0 bytes (empty slot).");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Backup Logical Partition")
                .setMessage(String.format(Locale.US,
                        "Backup %s (%.1f MB) to:\n%s",
                        targetPart, sz / (1024.0 * 1024.0), getBackupDir().getAbsolutePath()))
                .setPositiveButton("Backup", (d, w) -> runRootTask("backup-part", targetPart, getBackupDir().getAbsolutePath()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmBackupSuper() {
        new AlertDialog.Builder(this)
                .setTitle("Backup Full super.img")
                .setMessage(String.format(Locale.US,
                        "Dump full super.img (%.2f GB) to:\n%s\n\nThis may take 30-90 seconds.",
                        superSizeBytes / (1024.0 * 1024.0 * 1024.0), getBackupDir().getAbsolutePath()))
                .setPositiveButton("Backup", (d, w) -> runRootTask("backup-super", getBackupDir().getAbsolutePath()))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void runRootTask(String... args) {
        setBusy(true);
        boolean isFlash = "flash".equals(args[0]);
        if (isFlash) {
            runOnUiThread(() -> {
                btnReboot.setEnabled(false);
                btnReboot.setAlpha(0.5f);
            });
        }
        runOnUiThread(() -> {
            tvLog.setText("");
            progressBar.setProgress(0);
            tvProgressLabel.setText("Starting...");
        });

        new Thread(() -> {
            boolean success = false;
            try {
                Process p = runRootHelper(args);
                BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("PROGRESS|")) {
                        String[] cols = line.split("\\|");
                        if (cols.length >= 3) {
                            final String phase = cols[1];
                            final int pct = Integer.parseInt(cols[2]);
                            runOnUiThread(() -> {
                                progressBar.setProgress(pct);
                                tvProgressLabel.setText(phase + " " + pct + "%");
                            });
                        }
                    } else if (line.startsWith("LOG|")) {
                        appendLog(line.substring(4));
                    } else if (line.startsWith("DONE|")) {
                        appendLog("[OK] " + line.substring(5));
                        success = true;
                    } else if (line.startsWith("ERROR|")) {
                        appendLog("[ERROR] " + line.substring(6));
                    } else {
                        appendLog(line);
                    }
                }
                int rc = p.waitFor();
                if (rc != 0) success = false;
            } catch (Exception e) {
                appendLog("[EXCEPTION] " + e.getMessage());
            } finally {
                if (isFlash && isStagedCopy && selectedImgPath != null) {
                    new File(selectedImgPath).delete();
                    isStagedCopy = false;
                }
                final boolean ok = success;
                runOnUiThread(() -> {
                    if (isFlash && ok) {
                        btnReboot.setEnabled(true);
                        btnReboot.setAlpha(1.0f);
                    }
                    progressBar.setProgress(ok ? 100 : 0);
                    tvProgressLabel.setText(ok ? "Completed" : "Failed");
                });
                setBusy(false);
                loadSuperInfo();
            }
        }).start();
    }

    private void confirmReboot() {
        new AlertDialog.Builder(this)
                .setTitle("Reboot Device")
                .setMessage("Reboot now to mount the newly flashed partition?")
                .setPositiveButton("Reboot", (d, w) -> {
                    try {
                        new ProcessBuilder("su", "-c", "svc power reboot").start();
                    } catch (Exception e) {
                        appendLog("[ERR] Reboot failed: " + e.getMessage());
                    }
                })
                .setNegativeButton("Later", null)
                .show();
    }
}
