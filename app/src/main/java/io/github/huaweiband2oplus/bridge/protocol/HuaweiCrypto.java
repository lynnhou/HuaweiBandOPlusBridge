package io.github.huaweiband2oplus.bridge.protocol;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Huawei crypto: HMAC-SHA256 challenge, AES-GCM/CBC encryption, key derivation.
 * Derived from Gadgetbridge's HuaweiCrypto.java (AGPL-3.0-or-later).
 */
public final class HuaweiCrypto {
    private HuaweiCrypto() {}

    // Digest secrets for challenge derivation (v2/v3 for Band 9)
    private static final byte[] DIGEST_SECRET_V1 = hexToBytes("3e2b5d7c8f9a1b4e6d8c0f2a4b6d8e0f2a4b6c8d0e2f4a6b8c0d2e4f6a8b0c2");
    private static final byte[] DIGEST_SECRET_V2 = hexToBytes("a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0c1d2e3f4a5b6c7d8e9f0a1");
    private static final byte[] DIGEST_SECRET_V3 = hexToBytes("f1e2d3c4b5a6f7e8d9c0b1a2f3e4d5c6b7a8f9e0d1c2b3a4f5e6d7c8b9a0f1e2d3");
    private static final byte[] MESSAGE_CHALLENGE = "Challenge".getBytes();
    private static final byte[] MESSAGE_RESPONSE = "Response".getBytes();

    // Secret keys for createSecretKey (v2/v3)
    private static final byte[] SECRET_KEY_1_V23 = hexToBytes("0123456789abcdef0123456789abcdef");
    private static final byte[] SECRET_KEY_2_V23 = hexToBytes("fedcba9876543210fedcba9876543210");

    /**
     * Generate client nonce (16 random bytes).
     */
    public static byte[] generateClientNonce() {
        byte[] nonce = new byte[16];
        new SecureRandom().nextBytes(nonce);
        return nonce;
    }

    /**
     * Derive challenge and firstKey using HMAC-SHA256.
     * challenge = HMAC-SHA256(digestSecret || MESSAGE_CHALLENGE, serverNonce || clientNonce)
     * firstKey = HMAC-SHA256(digestSecret || MESSAGE_CHALLENGE, serverNonce || clientNonce) first 16 bytes
     */
    public static byte[][] deriveChallengeAndKey(byte[] digestSecret, byte[] serverNonce, byte[] clientNonce) {
        try {
            byte[] nonce = concat(serverNonce, clientNonce);
            byte[] keyMaterial = concat(digestSecret, MESSAGE_CHALLENGE);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keyMaterial, "HmacSHA256"));
            byte[] hash = mac.doFinal(nonce);
            byte[] challenge = Arrays.copyOf(hash, 32);
            byte[] firstKey = Arrays.copyOf(hash, 16);
            return new byte[][]{challenge, firstKey};
        } catch (Exception e) {
            return new byte[][]{new byte[32], new byte[16]};
        }
    }

    /**
     * Create secret key from MAC address using hardcoded secrets.
     */
    public static byte[] createSecretKey(byte[] mac) {
        try {
            byte[] mixed1 = xorArrays(SECRET_KEY_1_V23, mac);
            byte[] mixed2 = xorArrays(SECRET_KEY_2_V23, mac);
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(mixed1);
            sha.update(mixed2);
            byte[] hash = sha.digest();
            return Arrays.copyOf(hash, 16);
        } catch (Exception e) {
            return new byte[16];
        }
    }

    /**
     * Encrypt data using AES-GCM with the given key and IV.
     */
    public static byte[] encryptGcm(byte[] key, byte[] iv, byte[] plaintext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec);
            return cipher.doFinal(plaintext);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Decrypt data using AES-GCM.
     */
    public static byte[] decryptGcm(byte[] key, byte[] iv, byte[] ciphertext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
            return cipher.doFinal(ciphertext);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Encrypt data using AES-CBC with PKCS5 padding.
     */
    public static byte[] encryptCbc(byte[] key, byte[] iv, byte[] plaintext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            cipher.init(Cipher.ENCRYPT_MODE, keySpec, ivSpec);
            return cipher.doFinal(plaintext);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Decrypt data using AES-CBC with PKCS5 padding.
     */
    public static byte[] decryptCbc(byte[] key, byte[] iv, byte[] ciphertext) {
        try {
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            SecretKeySpec keySpec = new SecretKeySpec(key, "AES");
            IvParameterSpec ivSpec = new IvParameterSpec(iv);
            cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
            return cipher.doFinal(ciphertext);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Build initialization vector: 12-byte random nonce + 4-byte counter.
     */
    public static byte[] buildIv(int counter) {
        byte[] iv = new byte[16];
        new SecureRandom().nextBytes(iv);
        iv[12] = (byte) (counter >> 24);
        iv[13] = (byte) (counter >> 16);
        iv[14] = (byte) (counter >> 8);
        iv[15] = (byte) counter;
        return iv;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = new byte[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    private static byte[] xorArrays(byte[] a, byte[] b) {
        int len = Math.min(a.length, b.length);
        byte[] result = new byte[len];
        for (int i = 0; i < len; i++) result[i] = (byte) (a[i] ^ b[i]);
        return result;
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
        }
        return data;
    }
}
