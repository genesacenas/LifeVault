package com.bainamigo.lifevault;

import java.io.*;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Password-protected backup file (.lvb) that survives uninstalling the app.
 * The vault's Keystore key is deleted on uninstall, so a backup must use a key
 * derived from a password instead.
 *
 * Layout: "LVB1" | salt(16) | iterations(int) | count(int)   (28-byte header)
 *         then per photo: iv(12) | length(int) | AES-256-GCM ciphertext+tag
 * Every record is authenticated together with the header and its index, so
 * edited, reordered or truncated backups are rejected.
 */
final class BackupCrypto {
    interface Sink { void accept(byte[] photo, int index) throws Exception; }

    private static final byte[] MAGIC = { 'L', 'V', 'B', '1' };
    private static final int SALT_LEN = 16, IV_LEN = 12, TAG_BITS = 128, HEADER_LEN = 28;
    private static final int ITERATIONS = 600000;
    private static final int MAX_RECORD = 128 * 1024 * 1024;

    private static SecretKey derive(char[] password, byte[] salt, int iterations) throws Exception {
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return new SecretKeySpec(f.generateSecret(spec).getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] aad(byte[] header, int index) {
        return ByteBuffer.allocate(header.length + 4).put(header).putInt(index).array();
    }

    /** Decrypts each vault file and writes it into one encrypted backup stream. */
    static void write(OutputStream out, char[] password, List<File> files) throws Exception {
        SecureRandom random = new SecureRandom();
        byte[] salt = new byte[SALT_LEN];
        random.nextBytes(salt);
        byte[] header = ByteBuffer.allocate(HEADER_LEN)
                .put(MAGIC).put(salt).putInt(ITERATIONS).putInt(files.size()).array();
        SecretKey key = derive(password, salt, ITERATIONS);
        DataOutputStream data = new DataOutputStream(new BufferedOutputStream(out));
        data.write(header);
        for (int i = 0; i < files.size(); i++) {
            byte[] plain = VaultCrypto.decrypt(files.get(i));
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(header, i));
            byte[] ct = cipher.doFinal(plain);
            Arrays.fill(plain, (byte) 0);
            data.write(iv);
            data.writeInt(ct.length);
            data.write(ct);
        }
        data.flush();
    }

    /** Reads a backup and hands each decrypted photo to the sink. Returns the photo count. */
    static int read(InputStream in, char[] password, Sink sink) throws Exception {
        DataInputStream data = new DataInputStream(new BufferedInputStream(in));
        byte[] header = new byte[HEADER_LEN];
        try {
            data.readFully(header);
        } catch (EOFException e) {
            throw new IOException("This is not a LifeVault backup.");
        }
        for (int i = 0; i < MAGIC.length; i++)
            if (header[i] != MAGIC[i]) throw new IOException("This is not a LifeVault backup.");
        ByteBuffer bb = ByteBuffer.wrap(header, 4, HEADER_LEN - 4);
        byte[] salt = new byte[SALT_LEN];
        bb.get(salt);
        int iterations = bb.getInt();
        int count = bb.getInt();
        if (iterations < 10000 || iterations > 5000000 || count < 0 || count > 1000000)
            throw new IOException("Damaged backup header.");
        SecretKey key = derive(password, salt, iterations);
        for (int i = 0; i < count; i++) {
            byte[] iv = new byte[IV_LEN];
            data.readFully(iv);
            int length = data.readInt();
            if (length < 16 || length > MAX_RECORD) throw new IOException("Damaged backup.");
            byte[] ct = new byte[length];
            data.readFully(ct);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(aad(header, i));
            sink.accept(cipher.doFinal(ct), i);   // wrong password -> BadPaddingException
        }
        return count;
    }
}
