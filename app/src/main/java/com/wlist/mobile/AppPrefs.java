package com.wlist.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Small preference store. The WList session cookie is encrypted with an Android Keystore key. */
public final class AppPrefs {
    private static final String PREFS = "wlist_mobile";
    private static final String KEY_ALIAS = "wlist_mobile_session_v1";
    private final SharedPreferences prefs;

    public AppPrefs(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public String getServer() { return prefs.getString("server", ""); }
    public void setServer(String value) { prefs.edit().putString("server", value).apply(); }
    public String getUsername() { return prefs.getString("username", ""); }
    public void setUsername(String value) { prefs.edit().putString("username", value).apply(); }
    public int getFolderId() { return prefs.getInt("folder_id", -1); }
    public void setFolderId(int value) { prefs.edit().putInt("folder_id", value).apply(); }
    public int getUploadFolderId() { return prefs.getInt("upload_folder_id", getFolderId()); }
    public void setUploadFolderId(int value) { prefs.edit().putInt("upload_folder_id", value).apply(); }

    public synchronized void saveSessionCookie(String cookie) throws Exception {
        saveEncrypted("session_cookie_enc", cookie);
    }

    public synchronized void saveEncrypted(String name, String value) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
        String stored = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
                Base64.encodeToString(encrypted, Base64.NO_WRAP);
        if (!prefs.edit().putString(name, stored).commit()) {
            throw new java.io.IOException("加密配置未能保存，请检查设备存储空间。");
        }
    }

    public synchronized String getSessionCookie() {
        try { return readEncrypted("session_cookie_enc"); }
        catch (Exception error) {
            prefs.edit().remove("session_cookie_enc").apply();
            return "";
        }
    }

    public synchronized String readEncrypted(String name) throws Exception {
        String stored = prefs.getString(name, null);
        if (stored == null) return "";
            int split = stored.indexOf(':');
            if (split <= 0) throw new java.io.IOException("加密配置格式损坏。");
            byte[] iv = Base64.decode(stored.substring(0, split), Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(stored.substring(split + 1), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    }

    public synchronized void clearSession() {
        prefs.edit().remove("session_cookie_enc").remove("username").apply();
    }

    private static synchronized SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        java.security.Key existing = keyStore.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }
}
