package com.qr1b.btctrader;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Keeps the Polymarket US API key on this phone only, encrypted with a key held in the
 * Android Keystore (it can't be read out of the phone, and app backups are turned off).
 */
final class Keys {
    private static final String ALIAS = "btctrader_api_key";
    private static final String PREFS = "keys";
    private static volatile Creds cache;

    static final class Creds {
        final String id;
        final byte[] seed;
        Creds(String id, byte[] seed) { this.id = id; this.seed = seed; }
    }

    private Keys() { }

    private static SharedPreferences p(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    private static SecretKey master() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return g.generateKey();
    }

    /** Check and save. Throws with a readable message if the secret isn't a valid key. */
    static synchronized void save(Context c, String id, String secret) throws Exception {
        id = id == null ? "" : id.trim();
        if (id.isEmpty()) throw new IllegalArgumentException("Enter the Key ID.");
        byte[] seed;
        try { seed = Api.seed(secret == null ? "" : secret); }
        catch (Exception e) { throw new IllegalArgumentException("That secret key doesn't look right (it should be the base64 Secret Key from polymarket.us/developer)."); }
        Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
        ci.init(Cipher.ENCRYPT_MODE, master());
        byte[] enc = ci.doFinal(seed);
        p(c).edit()
            .putString("id", id)
            .putString("iv", Base64.getEncoder().encodeToString(ci.getIV()))
            .putString("sk", Base64.getEncoder().encodeToString(enc))
            .apply();
        cache = new Creds(id, seed);
    }

    static synchronized Creds load(Context c) {
        if (cache != null) return cache;
        SharedPreferences s = p(c);
        String id = s.getString("id", null), iv = s.getString("iv", null), sk = s.getString("sk", null);
        if (id == null || iv == null || sk == null) return null;
        try {
            Cipher ci = Cipher.getInstance("AES/GCM/NoPadding");
            ci.init(Cipher.DECRYPT_MODE, master(), new GCMParameterSpec(128, Base64.getDecoder().decode(iv)));
            cache = new Creds(id, ci.doFinal(Base64.getDecoder().decode(sk)));
            return cache;
        } catch (Exception e) {
            return null;
        }
    }

    static boolean has(Context c) { return p(c).contains("sk"); }

    static String maskedId(Context c) {
        String id = p(c).getString("id", "");
        return id.length() <= 8 ? id : id.substring(0, 4) + "…" + id.substring(id.length() - 4);
    }

    static synchronized void clear(Context c) {
        cache = null;
        p(c).edit().clear().apply();
        try { KeyStore ks = KeyStore.getInstance("AndroidKeyStore"); ks.load(null); ks.deleteEntry(ALIAS); } catch (Exception ignored) { }
    }

    static String utf8(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
}
