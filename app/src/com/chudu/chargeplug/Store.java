package com.chudu.chargeplug;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Non-secret state, event log, and Keystore-encrypted plug configuration. */
final class Store {
    private static final String PREFS = "chargeplug";
    private static final String KEY_ALIAS = "chargeplug_config_key";

    private Store() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------- event log (never contains credentials) ----------
    static synchronized void log(Context c, String msg) {
        String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(new Date());
        SharedPreferences p = prefs(c);
        String old = p.getString("log", "");
        StringBuilder sb = new StringBuilder();
        sb.append(ts).append("  ").append(msg).append("\n").append(old);
        String[] lines = sb.toString().split("\n");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < Math.min(lines.length, 200); i++) out.append(lines[i]).append("\n");
        p.edit().putString("log", out.toString()).apply();
    }

    static String logText(Context c) {
        String s = prefs(c).getString("log", "");
        return s.isEmpty() ? "（暂无日志）" : s;
    }

    // ---------- encrypted config ----------
    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return (SecretKey) ks.getKey(KEY_ALIAS, null);
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    static void saveConfig(Context c, JSONObject cfg) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] ct = cipher.doFinal(cfg.toString().getBytes(StandardCharsets.UTF_8));
        byte[] blob = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, blob, 0, iv.length);
        System.arraycopy(ct, 0, blob, iv.length, ct.length);
        prefs(c).edit()
                .putString("config_enc", Base64.encodeToString(blob, Base64.NO_WRAP))
                .putInt("config_iv_len", iv.length)
                .putBoolean("model_verified", false)
                .putBoolean("cloud_expired", false)
                .apply();
    }

    static JSONObject loadConfig(Context c) {
        try {
            SharedPreferences p = prefs(c);
            String enc = p.getString("config_enc", null);
            if (enc == null) return null;
            byte[] blob = Base64.decode(enc, Base64.NO_WRAP);
            int ivLen = p.getInt("config_iv_len", 12);
            byte[] iv = new byte[ivLen];
            System.arraycopy(blob, 0, iv, 0, ivLen);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            byte[] pt = cipher.doFinal(blob, ivLen, blob.length - ivLen);
            return new JSONObject(new String(pt, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    static boolean hasConfig(Context c) {
        return prefs(c).contains("config_enc");
    }

    /** Validate config fields; returns error message or null. Mirrors the PC tool rules. */
    static String validateConfig(JSONObject cfg) {
        String model = cfg.optString("model", "cuco.plug.v3");
        if (!model.isEmpty() && !"cuco.plug.v3".equals(model)) {
            return "只适配米家智能插座3（cuco.plug.v3），配置型号为 " + model;
        }
        String ip = cfg.optString("localip", "").trim();
        if (!ip.matches("^(10|172\\.(1[6-9]|2\\d|3[01])|192\\.168)\\.\\d{1,3}\\.\\d{1,3}$")) {
            return "插座 IP 不是有效的局域网 IPv4 地址";
        }
        String[] parts = ip.split("\\.");
        for (String part : parts) {
            int v = Integer.parseInt(part);
            if (v < 0 || v > 255) return "插座 IP 不合法";
        }
        String token = cfg.optString("token", "").trim();
        if (!token.matches("^[0-9a-fA-F]{32}$")) return "Token 必须是 32 位十六进制";
        boolean allSame = true;
        for (int i = 1; i < token.length(); i++) {
            if (Character.toLowerCase(token.charAt(i)) != Character.toLowerCase(token.charAt(0))) allSame = false;
        }
        if (allSame) return "Token 无效，请用插座所属米家账号重新扫码获取";
        return null;
    }
}
