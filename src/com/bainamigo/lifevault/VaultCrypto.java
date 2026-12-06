package com.bainamigo.lifevault;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.*;
import java.security.*;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AES-256-GCM file encryption with a non-exportable Android Keystore key.
 * The key itself requires a recent user authentication (biometric or screen
 * lock), so code in this process cannot use it without the user unlocking.
 */
final class VaultCrypto {
    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "LifeVaultPhotoKeyV2";
    private static final int AUTH_SECONDS = 120;
    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;

    @SuppressWarnings("deprecation")
    private static SecretKey getKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(STORE);
        ks.load(null);
        java.security.Key existing = ks.getKey(ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;

        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, STORE);
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationValidityDurationSeconds(AUTH_SECONDS)
                // false: adding a fingerprint later does not destroy the vault.
                .setInvalidatedByBiometricEnrollment(false)
                .build());
        return generator.generateKey();
    }

    static File encrypt(InputStream input, File directory, String name) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getKey());
        byte[] iv = cipher.getIV();
        File out = new File(directory, name + ".lvp");
        try (FileOutputStream fileOut = new FileOutputStream(out)) {
            fileOut.write(iv);
            try (CipherOutputStream enc = new CipherOutputStream(fileOut, cipher)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) enc.write(buffer, 0, count);
            }
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            out.delete();
            throw e;
        }
        return out;
    }

    /** Decrypts and authenticates a whole file (throws if tampered with). */
    static byte[] decrypt(File file) throws Exception {
        byte[] all = new byte[(int) file.length()];
        try (DataInputStream in = new DataInputStream(new FileInputStream(file))) {
            in.readFully(all);
        }
        if (all.length <= IV_LENGTH + 16) throw new IOException("Invalid vault file.");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, getKey(),
                new GCMParameterSpec(TAG_BITS, all, 0, IV_LENGTH));
        return cipher.doFinal(all, IV_LENGTH, all.length - IV_LENGTH);
    }

    /** Proves a file decrypts correctly before an original is deleted. */
    static void verify(File file) throws Exception {
        decrypt(file);
    }

    static void deleteKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(STORE);
        ks.load(null);
        if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
    }
}
