package com.bainamigo.lifevault;

import android.app.Activity;
import android.app.AlertDialog;
import android.hardware.biometrics.BiometricPrompt;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.biometrics.BiometricManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.DocumentsContract;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.UserNotAuthenticatedException;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.BadPaddingException;

/**
 * LifeVault v2. Unlock uses the system prompt (fingerprint/face where the
 * device supports strong biometrics, or the screen lock). The Keystore key
 * itself needs that recent authentication.
 */
public class MainActivity extends Activity {
    private static final int PICK_PHOTOS = 41;
    private static final int PICK_FOLDER = 42;
    private static final int PICK_BACKUP_SAVE = 43;
    private static final int PICK_RESTORE = 44;
    private char[] pendingBackupPassword;
    private List<File> pendingExport;
    private TextView status;
    private Button importButton, galleryButton, resetButton, backupButton, restoreButton;
    private LinearLayout gallery;
    private boolean unlocked, pickerOpen, galleryOpen, moveOriginals;
    private int gen = 0;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final List<Bitmap> thumbs = new ArrayList<>();
    private AlertDialog viewer;
    private File vaultDir;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        // No screenshots, and no photo preview in the Recents screen.
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE);
        setContentView(R.layout.activity_main);
        vaultDir = new File(getFilesDir(), "private_vault");
        if (!vaultDir.exists()) vaultDir.mkdirs();

        findViewById(R.id.scroll).setOnApplyWindowInsetsListener((v, ins) -> {
            v.setPadding(0, ins.getSystemWindowInsetTop(), 0, ins.getSystemWindowInsetBottom());
            return ins;
        });
        status = findViewById(R.id.txtStatus);
        gallery = findViewById(R.id.gallery);
        importButton = findViewById(R.id.btnImport);
        galleryButton = findViewById(R.id.btnGallery);
        resetButton = findViewById(R.id.btnReset);
        findViewById(R.id.btnUnlock).setOnClickListener(v -> unlockVault());
        importButton.setOnClickListener(v -> { if (unlocked) askImportMode(); });
        galleryButton.setOnClickListener(v -> {
            if (unlocked) { galleryOpen = !galleryOpen; renderGallery(); }
        });
        resetButton.setOnClickListener(v -> { if (unlocked) confirmReset(); });
        backupButton = findViewById(R.id.btnBackup);
        restoreButton = findViewById(R.id.btnRestore);
        backupButton.setOnClickListener(v -> { if (unlocked) startBackup(); });
        restoreButton.setOnClickListener(v -> { if (unlocked) startRestore(); });
        setUnlockedUi(false);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------- unlock / lock ----------

    private void unlockVault() {
        authenticate("Unlock LifeVault", () -> {
            unlocked = true;
            setUnlockedUi(true);
            status.setText("Vault unlocked \u2022 encrypted storage active");
        });
    }

    /** Shows the system biometric / screen-lock prompt and runs onSuccess after it passes. */
    private void authenticate(final String title, final Runnable onSuccess) {
        try {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(this)
                    .setTitle(title)
                    .setSubtitle("Verify your identity");
            if (Build.VERSION.SDK_INT >= 30) {
                // Strong biometric, or the screen lock as a fallback.
                b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG
                        | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            } else {
                b.setNegativeButton("Cancel", getMainExecutor(),
                        (d, w) -> status.setText("Authentication cancelled"));
            }
            b.build().authenticate(new CancellationSignal(), getMainExecutor(),
                    new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(
                        BiometricPrompt.AuthenticationResult result) {
                    onSuccess.run();
                }
                @Override public void onAuthenticationError(int code, CharSequence message) {
                    status.setText("Authentication: " + message);
                }
                @Override public void onAuthenticationFailed() {
                    status.setText("Not recognized. Try again.");
                }
            });
        } catch (Exception e) {
            status.setText("Unlock unavailable: " + e.getMessage());
        }
    }

    private void setUnlockedUi(boolean on) {
        Button[] all = { importButton, galleryButton, resetButton, backupButton, restoreButton };
        for (Button x : all) { x.setEnabled(on); x.setAlpha(on ? 1f : 0.4f); }
        renderGallery();
    }

    private void lock(String message) {
        unlocked = false;
        galleryOpen = false;
        if (pendingBackupPassword != null) {
            Arrays.fill(pendingBackupPassword, '\0');
            pendingBackupPassword = null;
        }
        if (viewer != null) { viewer.dismiss(); viewer = null; }
        setUnlockedUi(false);
        status.setText(message);
    }

    private void handleCryptoError(Exception e) {
        if (e instanceof UserNotAuthenticatedException) {
            lock("Session expired. Unlock again.");
        } else if (e instanceof KeyPermanentlyInvalidatedException) {
            status.setText("The vault key was invalidated. Reset the vault to start over.");
        } else {
            status.setText("Error: " + e.getMessage());
        }
    }

    // ---------- import (move or copy) ----------

    private void askImportMode() {
        new AlertDialog.Builder(this).setTitle("Import photos")
                .setMessage("MOVE deletes each original after it is encrypted and verified."
                        + " COPY leaves the originals where they are.")
                .setPositiveButton("Move", (d, w) -> choosePhotos(true))
                .setNegativeButton("Copy", (d, w) -> choosePhotos(false))
                .setNeutralButton("Cancel", null).show();
    }

    private void choosePhotos(boolean move) {
        moveOriginals = move;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        pickerOpen = true;
        startActivityForResult(intent, PICK_PHOTOS);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK_BACKUP_SAVE) {
            pickerOpen = false;
            final char[] savedPassword = pendingBackupPassword;
            pendingBackupPassword = null;
            if (savedPassword == null) return;
            if (res != RESULT_OK || data == null || data.getData() == null || !unlocked) {
                Arrays.fill(savedPassword, '\0');
                return;
            }
            runBackup(data.getData(), savedPassword);
            return;
        }
        if (req == PICK_RESTORE) {
            pickerOpen = false;
            if (res != RESULT_OK || data == null || data.getData() == null || !unlocked) return;
            final Uri source = data.getData();
            promptPassword("Backup password",
                    "Enter the password you chose when you made this backup.", false,
                    entered -> runRestore(source, entered));
            return;
        }
        if (req == PICK_FOLDER) {
            pickerOpen = false;
            final List<File> list = pendingExport;
            pendingExport = null;
            if (res != RESULT_OK || data == null || data.getData() == null
                    || list == null || !unlocked) return;
            exportTo(data.getData(), list);
            return;
        }
        if (req != PICK_PHOTOS) return;
        pickerOpen = false;
        if (res != RESULT_OK || data == null || !unlocked) return;
        final List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++)
                uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        final boolean move = moveOriginals;
        status.setText("Encrypting " + uris.size() + " photo(s)\u2026");
        executor.execute(() -> {
            int done = 0, deleted = 0;
            Exception error = null;
            for (Uri u : uris) {
                try {
                    File f = encryptUri(u);
                    if (f == null) continue;
                    try { VaultCrypto.verify(f); }
                    catch (Exception ve) { f.delete(); throw ve; }
                    done++;
                    if (move) {
                        try {
                            if (DocumentsContract.deleteDocument(getContentResolver(), u)) deleted++;
                        } catch (Exception ignored) { }
                    }
                } catch (Exception e) { error = e; break; }
            }
            final int fDone = done, fDel = deleted;
            final Exception fErr = error;
            runOnUiThread(() -> {
                if (fErr instanceof UserNotAuthenticatedException) {
                    lock("Session expired after " + fDone + " photo(s). Unlock and import the rest.");
                    return;
                }
                String s = fDone + " photo(s) encrypted";
                if (move) {
                    s += ", " + fDel + " original(s) deleted";
                    if (fDel < fDone) s += " (delete the rest yourself; the source app blocked it)";
                }
                if (fErr != null) s += ". Error: " + fErr.getMessage();
                status.setText(s);
                if (unlocked && galleryOpen) renderGallery();
            });
        });
    }

    private File encryptUri(Uri uri) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            return VaultCrypto.encrypt(in, vaultDir, UUID.randomUUID().toString());
        }
    }

    // ---------- hidden gallery ----------

    private File[] files() {
        File[] f = vaultDir.listFiles((d, n) -> n.endsWith(".lvp"));
        if (f == null) return new File[0];
        Arrays.sort(f, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        return f;
    }

    private static Bitmap decode(byte[] b, int max) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(b, 0, b.length, o);
        int s = 1;
        while (Math.max(o.outWidth, o.outHeight) / s > max * 2) s *= 2;
        o = new BitmapFactory.Options();
        o.inSampleSize = s;
        return BitmapFactory.decodeByteArray(b, 0, b.length, o);
    }

    private void addNote(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFF9DB6D2);
        t.setTextSize(13);
        t.setPadding(0, dp(8), 0, dp(8));
        gallery.addView(t);
    }

    private void renderGallery() {
        final int myGen = ++gen;
        gallery.removeAllViews();
        for (Bitmap b : thumbs) if (b != null) b.recycle();
        thumbs.clear();
        if (!unlocked || !galleryOpen) { gallery.setVisibility(View.GONE); return; }
        gallery.setVisibility(View.VISIBLE);
        final File[] fs = files();
        if (fs.length == 0) { addNote("Your vault is empty. Import photos to get started."); return; }
        addNote("Decrypting\u2026");
        executor.execute(() -> {
            final List<Bitmap> out = new ArrayList<>();
            Exception error = null;
            for (File f : fs) {
                try { out.add(decode(VaultCrypto.decrypt(f), 300)); }
                catch (Exception e) { error = e; break; }
            }
            final Exception fErr = error;
            runOnUiThread(() -> {
                if (myGen != gen || !unlocked || !galleryOpen) {
                    for (Bitmap b : out) if (b != null) b.recycle();
                    return;
                }
                if (fErr != null) { gallery.removeAllViews(); handleCryptoError(fErr); return; }
                buildGrid(fs, out);
            });
        });
    }

    private void buildGrid(File[] fs, List<Bitmap> bmps) {
        gallery.removeAllViews();
        thumbs.addAll(bmps);
        Button exportAll = new Button(this);
        exportAll.setText("\u2B07  EXPORT ALL (" + fs.length + ")");
        exportAll.setTextColor(0xFFEAF2FF);
        exportAll.setBackgroundResource(R.drawable.tile);
        exportAll.setOnClickListener(v -> startExport(Arrays.asList(fs)));
        gallery.addView(exportAll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        addNote("Tap to view \u2022 hold to export or delete");
        int cell = (getResources().getDisplayMetrics().widthPixels - dp(40)) / 3;
        LinearLayout row = null;
        for (int i = 0; i < fs.length; i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                gallery.addView(row);
            }
            final File f = fs[i];
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(0xFF0B1A32);
            if (bmps.get(i) != null) iv.setImageBitmap(bmps.get(i));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(cell - dp(4), cell - dp(4));
            lp.setMargins(dp(2), dp(2), dp(2), dp(2));
            iv.setOnClickListener(v -> showPhoto(f));
            iv.setOnLongClickListener(v -> {
                new AlertDialog.Builder(this)
                        .setItems(new CharSequence[] { "Export", "Delete" }, (d, w) -> {
                            if (w == 0) startExport(Collections.singletonList(f));
                            else confirmDelete(f);
                        }).show();
                return true;
            });
            row.addView(iv, lp);
        }
    }

    private void showPhoto(final File file) {
        if (!unlocked) return;
        executor.execute(() -> {
            try {
                byte[] bytes = VaultCrypto.decrypt(file);
                int px = Math.max(getResources().getDisplayMetrics().widthPixels,
                        getResources().getDisplayMetrics().heightPixels);
                final Bitmap bm = decode(bytes, px);
                runOnUiThread(() -> {
                    if (!unlocked || bm == null) {
                        if (bm != null) bm.recycle();
                        else status.setText("Unsupported or damaged image.");
                        return;
                    }
                    ImageView iv = new ImageView(this);
                    iv.setImageBitmap(bm);
                    iv.setAdjustViewBounds(true);
                    viewer = new AlertDialog.Builder(this).setView(iv)
                            .setPositiveButton("Close", null)
                            .setNeutralButton("Export",
                                    (d, w) -> startExport(Collections.singletonList(file)))
                            .create();
                    viewer.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    viewer.setOnDismissListener(d -> bm.recycle());
                    viewer.show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> handleCryptoError(e));
            }
        });
    }

    private void confirmDelete(final File file) {
        new AlertDialog.Builder(this).setTitle("Delete photo?")
                .setMessage("This encrypted photo will be permanently deleted.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                    renderGallery();
                }).show();
    }

    private void confirmReset() {
        new AlertDialog.Builder(this).setTitle("Reset LifeVault?")
                .setMessage("This permanently deletes every encrypted photo and the vault key."
                        + " You will be asked to verify your identity again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Continue", (d, w) ->
                        authenticate("Confirm vault reset", this::wipeVault))
                .show();
    }

    private void wipeVault() {
        File[] fs = vaultDir.listFiles();
        if (fs != null) for (File f : fs) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        try { VaultCrypto.deleteKey(); } catch (Exception ignored) { }
        lock("Vault reset. All stored photos were deleted.");
    }

    // ---------- encrypted backup / restore ----------

    private interface PasswordHandler { void onPassword(char[] password); }

    private EditText passwordField(String hint) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }

    private static char[] chars(EditText e) {
        char[] c = new char[e.length()];
        e.getText().getChars(0, c.length, c, 0);
        return c;
    }

    private void promptPassword(String title, String message, final boolean confirm,
                                final PasswordHandler handler) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        final EditText first = passwordField("Password");
        box.addView(first);
        final EditText second = confirm ? passwordField("Repeat password") : null;
        if (second != null) box.addView(second);
        final AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title)
                .setMessage(message).setView(box)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("OK", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnShowListener(x -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    char[] a = chars(first);
                    if (confirm && a.length < 8) {
                        first.setError("Use at least 8 characters");
                        return;
                    }
                    if (confirm && !Arrays.equals(a, chars(second))) {
                        second.setError("Passwords do not match");
                        return;
                    }
                    if (a.length == 0) { first.setError("Enter the password"); return; }
                    dialog.dismiss();
                    handler.onPassword(a);
                }));
        dialog.show();
    }

    private void startBackup() {
        if (files().length == 0) { status.setText("Nothing to back up yet."); return; }
        promptPassword("Backup password",
                "This password encrypts the backup file. You need it to restore after"
                        + " reinstalling. If you forget it, the backup cannot be opened.",
                true, chosen -> {
                    pendingBackupPassword = chosen;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/octet-stream");
                    i.putExtra(Intent.EXTRA_TITLE, "LifeVault_Backup_"
                            + new SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(new Date())
                            + ".lvb");
                    pickerOpen = true;
                    startActivityForResult(i, PICK_BACKUP_SAVE);
                });
    }

    private void runBackup(final Uri dest, final char[] password) {
        status.setText("Encrypting backup\u2026 this can take a few seconds");
        final List<File> list = Arrays.asList(files());
        executor.execute(() -> {
            Exception error = null;
            try (OutputStream out = getContentResolver().openOutputStream(dest)) {
                if (out == null) throw new IOException("Could not write the backup file.");
                BackupCrypto.write(out, password, list);
            } catch (Exception e) {
                error = e;
                try { DocumentsContract.deleteDocument(getContentResolver(), dest); }
                catch (Exception ignored) { }
            }
            Arrays.fill(password, '\0');
            final Exception fErr = error;
            runOnUiThread(() -> {
                if (fErr instanceof UserNotAuthenticatedException) {
                    lock("Session expired. Unlock and try the backup again.");
                } else if (fErr != null) {
                    status.setText("Backup failed: " + fErr.getMessage());
                } else {
                    status.setText("Backup saved (" + list.size()
                            + " photo(s)). Keep the file and its password safe.");
                }
            });
        });
    }

    private void startRestore() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        pickerOpen = true;
        startActivityForResult(i, PICK_RESTORE);
    }

    private void runRestore(final Uri source, final char[] password) {
        status.setText("Restoring\u2026 this can take a few seconds");
        executor.execute(() -> {
            final int[] restored = { 0 };
            Exception error = null;
            try (InputStream in = getContentResolver().openInputStream(source)) {
                if (in == null) throw new IOException("Could not open the backup file.");
                BackupCrypto.read(in, password, (photo, index) -> {
                    VaultCrypto.encrypt(new ByteArrayInputStream(photo), vaultDir,
                            UUID.randomUUID().toString());
                    Arrays.fill(photo, (byte) 0);
                    restored[0]++;
                });
            } catch (Exception e) {
                error = e;
            }
            Arrays.fill(password, '\0');
            final Exception fErr = error;
            runOnUiThread(() -> {
                if (fErr instanceof UserNotAuthenticatedException) {
                    lock("Session expired after restoring " + restored[0]
                            + " photo(s). Unlock and restore again (duplicates are possible).");
                    return;
                }
                if (fErr instanceof BadPaddingException) {
                    status.setText("Wrong password, or the backup file is damaged.");
                } else if (fErr != null) {
                    status.setText(restored[0] + " restored. Error: " + fErr.getMessage());
                } else {
                    status.setText(restored[0] + " photo(s) restored into the vault.");
                }
                if (unlocked && galleryOpen) renderGallery();
            });
        });
    }

    // ---------- export ----------

    private void startExport(final List<File> list) {
        if (!unlocked || list.isEmpty()) return;
        new AlertDialog.Builder(this).setTitle("Export " + list.size() + " photo(s)")
                .setMessage("Exported photos are saved decrypted in the folder you choose and"
                        + " are no longer protected by LifeVault. Copies also stay in the vault.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Choose folder", (d, w) -> {
                    pendingExport = new ArrayList<>(list);
                    pickerOpen = true;
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    startActivityForResult(i, PICK_FOLDER);
                }).show();
    }

    private void exportTo(final Uri tree, final List<File> list) {
        status.setText("Exporting " + list.size() + " photo(s)\u2026");
        executor.execute(() -> {
            int done = 0;
            Exception error = null;
            try {
                Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                        tree, DocumentsContract.getTreeDocumentId(tree));
                String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                        .format(new Date());
                for (File f : list) {
                    byte[] bytes = VaultCrypto.decrypt(f);
                    String ext = extFor(bytes);
                    Uri doc = DocumentsContract.createDocument(getContentResolver(), parent,
                            mimeFor(ext), "LifeVault_" + stamp + "_" + (done + 1) + "." + ext);
                    if (doc == null) throw new IOException("Could not create a file in that folder.");
                    try (OutputStream out = getContentResolver().openOutputStream(doc)) {
                        if (out == null) throw new IOException("Could not write to that folder.");
                        out.write(bytes);
                    }
                    done++;
                }
            } catch (Exception e) { error = e; }
            final int fDone = done;
            final Exception fErr = error;
            runOnUiThread(() -> {
                if (fErr instanceof UserNotAuthenticatedException) {
                    lock("Session expired after exporting " + fDone + " photo(s). Unlock and try again.");
                } else if (fErr != null) {
                    status.setText(fDone + " exported. Error: " + fErr.getMessage());
                } else {
                    status.setText(fDone + " photo(s) exported. Copies stay in the vault.");
                }
            });
        });
    }

    private static String extFor(byte[] b) {
        if (b.length > 12) {
            if ((b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8) return "jpg";
            if ((b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
            if (b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return "gif";
            if (b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                    && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return "webp";
            if (b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') return "heic";
        }
        return "jpg";
    }

    private static String mimeFor(String ext) {
        switch (ext) {
            case "png": return "image/png";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "heic": return "image/heic";
            default: return "image/jpeg";
        }
    }

    @Override protected void onStop() {
        super.onStop();
        if (!pickerOpen) lock("Vault locked");
    }
}
