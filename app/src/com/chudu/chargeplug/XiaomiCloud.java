package com.chudu.chargeplug;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Xiaomi cloud remote control (works over mobile data when phone WiFi is off).
 * Signing/RC4 logic ported from the PC tool's xiaomi_cloud.py _api() method,
 * which was adapted from Piotr Machowski's MIT-licensed
 * Xiaomi-cloud-tokens-extractor. Endpoints: /miotspec/prop/get, /miotspec/prop/set.
 */
final class XiaomiCloud {
    static final class CloudException extends Exception {
        CloudException(String m) { super(m); }
    }

    private final JSONObject cfg;

    XiaomiCloud(JSONObject cfg) { this.cfg = cfg; }

    boolean available() {
        return !cfg.optString("did", "").isEmpty()
                && !cfg.optString("serviceToken", "").isEmpty()
                && !cfg.optString("ssecurity", "").isEmpty()
                && !cfg.optString("userId", "").isEmpty();
    }

    private static String b64(byte[] data) {
        return Base64.encodeToString(data, Base64.NO_WRAP);
    }

    private String signature(String path, String signedNonce, LinkedHashMap<String, String> fields)
            throws Exception {
        StringBuilder sb = new StringBuilder("POST&");
        sb.append(path.startsWith("/app") ? path.substring(4) : path);
        for (Map.Entry<String, String> e : fields.entrySet()) {
            sb.append("&").append(e.getKey()).append("=").append(e.getValue());
        }
        sb.append("&").append(signedNonce);
        return b64(MessageDigest.getInstance("SHA-1")
                .digest(sb.toString().getBytes(StandardCharsets.UTF_8)));
    }

    JSONObject api(String path, JSONObject data) throws Exception {
        String ssecurity = cfg.optString("ssecurity", "");
        String serviceToken = cfg.optString("serviceToken", "");
        String userId = cfg.optString("userId", "");
        String region = cfg.optString("region", "cn");
        if (region.isEmpty()) region = "cn";

        SecureRandom rnd = new SecureRandom();
        byte[] nonceRaw = new byte[12];
        byte[] rand8 = new byte[8];
        rnd.nextBytes(rand8);
        System.arraycopy(rand8, 0, nonceRaw, 0, 8);
        long minutes = System.currentTimeMillis() / 1000 / 60;
        nonceRaw[8] = (byte) (minutes >>> 24);
        nonceRaw[9] = (byte) (minutes >>> 16);
        nonceRaw[10] = (byte) (minutes >>> 8);
        nonceRaw[11] = (byte) minutes;
        String nonce = b64(nonceRaw);

        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(Base64.decode(ssecurity, Base64.DEFAULT));
        sha.update(Base64.decode(nonce, Base64.DEFAULT));
        String signedNonce = b64(sha.digest());
        byte[] rc4Key = Base64.decode(signedNonce, Base64.DEFAULT);

        LinkedHashMap<String, String> fields = new LinkedHashMap<>();
        fields.put("data", data.toString());
        fields.put("rc4_hash__", signature(path, signedNonce, fields));

        LinkedHashMap<String, String> encrypted = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : fields.entrySet()) {
            encrypted.put(e.getKey(), b64(Rc4.crypt(rc4Key, e.getValue().getBytes(StandardCharsets.UTF_8))));
        }
        encrypted.put("signature", signature(path, signedNonce, encrypted));
        encrypted.put("ssecurity", ssecurity);
        encrypted.put("_nonce", nonce);

        String host = "cn".equals(region) ? "api.io.mi.com" : region + ".api.io.mi.com";
        StringBuilder url = new StringBuilder("https://").append(host).append("/app").append(path).append("?");
        boolean first = true;
        for (Map.Entry<String, String> e : encrypted.entrySet()) {
            if (!first) url.append("&");
            first = false;
            url.append(URLEncoder.encode(e.getKey(), "UTF-8"))
               .append("=").append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(url.toString()).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        conn.setRequestProperty("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2");
        conn.setRequestProperty("MIOT-ENCRYPT-ALGORITHM", "ENCRYPT-RC4");
        conn.setRequestProperty("User-Agent", userAgent());
        conn.setRequestProperty("Cookie",
                "userId=" + userId
                + "; yetAnotherServiceToken=" + serviceToken
                + "; serviceToken=" + serviceToken
                + "; locale=zh_CN; timezone=GMT+08:00; is_daylight=0"
                + "; dst_offset=0; channel=MI_APP_STORE");
        int code = conn.getResponseCode();
        StringBuilder body = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 400 ? conn.getErrorStream() : conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) body.append(line);
        } catch (Exception ignored) {
            // handled below via empty body
        }
        if (code != 200 || body.length() == 0) {
            throw new CloudException("小米云请求失败 HTTP " + code + "，云凭据可能已过期，请在配置卡片点「扫码登录」重新登录");
        }
        String text;
        try {
            byte[] raw = Rc4.crypt(rc4Key, Base64.decode(body.toString(), Base64.DEFAULT));
            text = new String(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new CloudException("小米云响应解密失败，云凭据可能已过期，请在配置卡片点「扫码登录」重新登录");
        }
        JSONObject json = new JSONObject(text);
        int rc = json.optInt("code", 0);
        if (rc != 0) {
            throw new CloudException("小米云返回 code=" + rc + "，云凭据可能已过期，请在配置卡片点「扫码登录」重新登录");
        }
        return json;
    }

    private String userAgent() {
        StringBuilder sb = new StringBuilder();
        SecureRandom rnd = new SecureRandom();
        for (int i = 0; i < 18; i++) sb.append((char) ('a' + rnd.nextInt(26)));
        sb.append("-");
        for (int i = 0; i < 13; i++) sb.append((char) ('A' + rnd.nextInt(5)));
        sb.append(" APP/com.xiaomi.mihome APPV/10.5.201");
        return sb.toString();
    }

    private JSONObject propData(Boolean value) throws Exception {
        JSONObject p = new JSONObject();
        p.put("did", cfg.optString("did", ""));
        p.put("siid", 2);
        p.put("piid", 1);
        if (value != null) p.put("value", value);
        JSONArray params = new JSONArray();
        params.put(p);
        JSONObject data = new JSONObject();
        data.put("params", params);
        return data;
    }

    private boolean parseResult(JSONObject json) throws Exception {
        JSONArray result = json.optJSONArray("result");
        if (result == null || result.length() == 0) {
            throw new CloudException("小米云返回缺少结果");
        }
        JSONObject item = result.optJSONObject(0);
        if (item == null) throw new CloudException("小米云返回格式异常");
        int code = item.optInt("code", 0);
        if (code != 0) {
            throw new CloudException("小米云设备操作失败 code=" + code + "（插座可能离线）");
        }
        return item.optBoolean("value", false);
    }

    boolean getPower() throws Exception {
        return parseResult(api("/miotspec/prop/get", propData(null)));
    }

    void setPower(boolean on) throws Exception {
        parseResult(api("/miotspec/prop/set", propData(on)));
        // Read back to confirm, cloud state may lag a little.
        for (int i = 0; i < 3; i++) {
            Thread.sleep(1200);
            if (getPower() == on) return;
        }
        throw new CloudException("小米云已下发但回读状态未确认");
    }
}
