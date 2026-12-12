package com.hajeesam.instaboxdesktop;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Stored InstaBox accounts. Tokens are encrypted with an AES-256-GCM key
 * held in the Android Keystore (the key never leaves the device) and only
 * the ciphertext is kept in SharedPreferences. Removing an account deletes
 * the stored token only — never the machine.
 */
final class Store {
    private static final String PREFS = "accounts";
    private static final String KEY_LIST = "list";
    private static final String KEY_SELECTED = "selected";
    private static final String KEY_ALIAS = "instabox_token_key";

    static final class Account {
        String id;
        String label;
        String email;
        String machineId;
        String machineName;
        String tokenEnc; // base64(iv) + ":" + base64(ciphertext)

        String displayName() {
            if (label != null && !label.isEmpty()) return label;
            if (machineName != null && !machineName.isEmpty()) return machineName;
            return email != null ? email : "Akun";
        }
    }

    private final SharedPreferences prefs;

    Store(Context ctx) {
        prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    List<Account> list() {
        List<Account> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(prefs.getString(KEY_LIST, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Account a = new Account();
                a.id = o.optString("id");
                a.label = o.optString("label");
                a.email = o.optString("email");
                a.machineId = o.optString("machineId");
                a.machineName = o.optString("machineName");
                a.tokenEnc = o.optString("tokenEnc");
                out.add(a);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private void save(List<Account> accounts) {
        JSONArray arr = new JSONArray();
        for (Account a : accounts) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", a.id);
                o.put("label", a.label);
                o.put("email", a.email);
                o.put("machineId", a.machineId);
                o.put("machineName", a.machineName);
                o.put("tokenEnc", a.tokenEnc);
            } catch (Exception ignored) {
            }
            arr.put(o);
        }
        prefs.edit().putString(KEY_LIST, arr.toString()).apply();
    }

    Account add(String label, String email, String machineId, String machineName, String token) throws Exception {
        List<Account> accounts = list();
        Account a = new Account();
        a.id = UUID.randomUUID().toString();
        a.label = label;
        a.email = email;
        a.machineId = machineId;
        a.machineName = machineName;
        a.tokenEnc = encrypt(token);
        accounts.add(a);
        save(accounts);
        setSelected(a.id);
        return a;
    }

    void remove(String id) {
        List<Account> accounts = list();
        accounts.removeIf(a -> a.id.equals(id));
        save(accounts);
        if (id.equals(selectedId())) {
            setSelected(accounts.isEmpty() ? null : accounts.get(0).id);
        }
    }

    void rename(String id, String label) {
        List<Account> accounts = list();
        for (Account a : accounts) {
            if (a.id.equals(id)) a.label = label;
        }
        save(accounts);
    }

    String selectedId() {
        return prefs.getString(KEY_SELECTED, null);
    }

    void setSelected(String id) {
        if (id == null) prefs.edit().remove(KEY_SELECTED).apply();
        else prefs.edit().putString(KEY_SELECTED, id).apply();
    }

    Account selected() {
        List<Account> accounts = list();
        String id = selectedId();
        for (Account a : accounts) {
            if (a.id.equals(id)) return a;
        }
        return accounts.isEmpty() ? null : accounts.get(0);
    }

    String token(Account a) throws Exception {
        return decrypt(a.tokenEnc);
    }

    String maskedToken(Account a) {
        try {
            String t = decrypt(a.tokenEnc);
            return t.length() <= 4 ? "••••" : "••••" + t.substring(t.length() - 4);
        } catch (Exception e) {
            return "••••";
        }
    }

    // ------------------------------------------------------------- crypto -

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build());
            kg.generateKey();
        }
        return (SecretKey) ks.getKey(KEY_ALIAS, null);
    }

    private String encrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
                + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    private String decrypt(String enc) throws Exception {
        String[] parts = enc.split(":", 2);
        byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
        byte[] ct = Base64.decode(parts[1], Base64.NO_WRAP);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
    }
}
