package com.chudu.chargeplug;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * In-app Xiaomi QR login, ported from pc-tool/xiaomi_cloud.py (itself adapted
 * from Piotr Machowski's MIT-licensed Xiaomi-cloud-tokens-extractor; see
 * THIRD_PARTY_NOTICES). The QR image is issued by Xiaomi's account service
 * and shown for the Mi Home app to scan; no password is ever entered here.
 * Credentials stay in memory until the caller saves the chosen device config
 * through Store (Keystore-encrypted). Nothing here logs secrets.
 *
 * Use from a background thread, sequentially: begin() -> poll loop ->
 * devices() -> configFor(device) -> close().
 */
final class QrLogin {
    static final class LoginException extends Exception {
        LoginException(String m) { super(m); }
    }

    static final class Device {
        String did = "", name = "", model = "", localip = "", token = "";
        boolean supported() { return LoginLogic.isSupportedPlug(model); }
    }

    private static final String ACCOUNT = "https://account.xiaomi.com";
    private final Map<String, String> cookies = new LinkedHashMap<>();
    private final String userAgent;
    private volatile boolean cancelled;
    private String pollUrl;
    private long deadlineMs;
    private String userId, ssecurity, serviceToken;

    QrLogin() {
        SecureRandom rnd = new SecureRandom();
        StringBuilder ua = new StringBuilder();
        for (int i = 0; i < 18; i++) ua.append((char) ('a' + rnd.nextInt(26)));
        ua.append("-");
        for (int i = 0; i < 13; i++) ua.append((char) ('A' + rnd.nextInt(5)));
        ua.append(" APP/com.xiaomi.mihome APPV/10.5.201");
        userAgent = ua.toString();
        StringBuilder dev = new StringBuilder();
        for (int i = 0; i < 6; i++) dev.append((char) ('a' + rnd.nextInt(26)));
        cookies.put("deviceId", dev.toString());
        cookies.put("sdkVersion", "accountsdk-18.8.15");
    }

    void cancel() { cancelled = true; }
    boolean isCancelled() { return cancelled; }
    long deadlineMs() { return deadlineMs; }

    void close() {
        cancelled = true;
        pollUrl = null;
        userId = ssecurity = serviceToken = null;
        cookies.clear();
    }

    // ---------- HTTP with manual cookies + trusted-host redirects ----------
    private static boolean trusted(String url) {
        try {
            URL u = new URL(url);
            String host = u.getHost().toLowerCase();
            return "https".equals(u.getProtocol())
                    && (u.getPort() == -1 || u.getPort() == 443)
                    && u.getUserInfo() == null
                    && (host.equals("xiaomi.com") || host.endsWith(".xiaomi.com")
                        || host.equals("mi.com") || host.endsWith(".mi.com")
                        || host.equals("mi-img.com") || host.endsWith(".mi-img.com"));
        } catch (Exception e) {
            return false;
        }
    }

    private static final class Response {
        int code; byte[] body;
    }

    private Response request(String url, int readTimeoutMs) throws Exception {
        String current = url;
        for (int hop = 0; hop < 6; hop++) {
            if (cancelled) throw new LoginException("已取消米家登录");
            if (!trusted(current)) {
                throw new LoginException("小米登录返回了无法识别的服务地址，请更新应用后重试");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", userAgent);
            StringBuilder ck = new StringBuilder();
            for (Map.Entry<String, String> e : cookies.entrySet()) {
                if (ck.length() > 0) ck.append("; ");
                ck.append(e.getKey()).append("=").append(e.getValue());
            }
            conn.setRequestProperty("Cookie", ck.toString());
            int code = conn.getResponseCode();
            Map<String, List<String>> headers = conn.getHeaderFields();
            for (Map.Entry<String, List<String>> h : headers.entrySet()) {
                if (h.getKey() != null && h.getKey().equalsIgnoreCase("Set-Cookie")) {
                    for (String v : h.getValue()) {
                        String pair = v.split(";", 2)[0];
                        int eq = pair.indexOf('=');
                        if (eq > 0) {
                            cookies.put(pair.substring(0, eq).trim(),
                                    pair.substring(eq + 1).trim());
                        }
                    }
                }
            }
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null) throw new LoginException("小米登录跳转失败，请重新扫码");
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            Response r = new Response();
            r.code = code;
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 2 * 1024 * 1024) break;
                }
                in.close();
            }
            conn.disconnect();
            r.body = out.toByteArray();
            return r;
        }
        throw new LoginException("小米登录跳转次数过多，请重新扫码");
    }

    private JSONObject json(Response r) throws Exception {
        if (r.code != 200) {
            throw new LoginException("小米服务暂时不可用，请稍后重新扫码");
        }
        String text = new String(r.body, StandardCharsets.UTF_8);
        if (text.startsWith("&&&START&&&")) text = text.substring(11);
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new LoginException("小米服务返回了无法识别的数据，请重新扫码");
        }
    }

    private static String query(Map<String, String> params) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (sb.length() > 0) sb.append("&");
            sb.append(URLEncoder.encode(e.getKey(), "UTF-8")).append("=")
              .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        return sb.toString();
    }

    /** Create a pending login; returns QR image bytes (PNG/JPEG from Xiaomi). */
    byte[] begin() throws Exception {
        pollUrl = null;
        userId = ssecurity = serviceToken = null;
        Map<String, String> params = new LinkedHashMap<>();
        params.put("_qrsize", "480");
        params.put("qs", "%3Fsid%3Dxiaomiio%26_json%3Dtrue");
        params.put("callback", "https://sts.api.io.mi.com/sts");
        params.put("_hasLogo", "false");
        params.put("sid", "xiaomiio");
        params.put("serviceParam", "");
        params.put("_locale", "zh_CN");
        params.put("_dc", String.valueOf(System.currentTimeMillis()));
        try {
            Map<String, String> seedParams = new LinkedHashMap<>();
            seedParams.put("sid", "xiaomiio");
            seedParams.put("_json", "true");
            seedParams.put("_locale", "zh_CN");
            JSONObject seed = json(request(
                    ACCOUNT + "/pass/serviceLogin?" + query(seedParams), 10000));
            for (String k : new String[]{"callback", "qs", "serviceParam"}) {
                String v = seed.optString(k, "");
                if (!v.isEmpty()) params.put(k, v);
            }
        } catch (LoginException e) {
            if (cancelled) throw e;
            // Known QR defaults remain usable without seed fields.
        }
        JSONObject payload = json(request(
                ACCOUNT + "/longPolling/loginUrl?" + query(params), 10000));
        String qrUrl = payload.optString("qr", "");
        String lp = payload.optString("lp", "");
        if (qrUrl.isEmpty() || lp.isEmpty() || !trusted(lp)) {
            throw new LoginException("无法生成小米登录二维码，请稍后重试");
        }
        Response img = request(qrUrl, 10000);
        byte[] image = img.body;
        boolean png = image.length > 4 && (image[0] & 0xFF) == 0x89 && image[1] == 'P';
        boolean jpg = image.length > 3 && (image[0] & 0xFF) == 0xFF
                && (image[1] & 0xFF) == 0xD8;
        if (img.code != 200 || image.length > 2 * 1024 * 1024 || (!png && !jpg)) {
            throw new LoginException("小米登录二维码图片无效，请重新生成");
        }
        double lifetime = payload.optDouble("timeout", 120);
        if (lifetime < 1 || lifetime > 120) lifetime = 120;
        pollUrl = lp;
        deadlineMs = System.currentTimeMillis() + (long) (lifetime * 1000);
        return image;
    }

    /**
     * One long-poll round. On CONFIRMED the session credentials are captured.
     * Network timeouts are reported as PENDING so the caller keeps polling
     * until the deadline.
     */
    LoginLogic.PollOutcome pollOnce() throws Exception {
        if (pollUrl == null) throw new LoginException("请先生成米家登录二维码");
        if (cancelled) throw new LoginException("已取消米家登录");
        JSONObject candidate;
        try {
            candidate = json(request(pollUrl, 6000));
        } catch (java.net.SocketTimeoutException e) {
            return LoginLogic.pollOutcome(false, 0, false,
                    System.currentTimeMillis(), deadlineMs);
        }
        boolean hasAuth = !candidate.optString("userId", "").isEmpty()
                && !candidate.optString("ssecurity", "").isEmpty()
                && !candidate.optString("location", "").isEmpty();
        boolean hasCode = candidate.has("code") && !candidate.isNull("code");
        int code = candidate.optInt("code", 0);
        LoginLogic.PollOutcome outcome = LoginLogic.pollOutcome(
                hasAuth, code, hasCode, System.currentTimeMillis(), deadlineMs);
        if (outcome == LoginLogic.PollOutcome.FAILED) {
            throw new LoginException("小米登录未完成，请重新扫码并在米家 App 里确认");
        }
        if (outcome != LoginLogic.PollOutcome.CONFIRMED) return outcome;
        String location = candidate.optString("location", "");
        String security = candidate.optString("ssecurity", "");
        try {
            if (Base64.decode(security, Base64.DEFAULT).length < 8) {
                throw new IllegalArgumentException();
            }
        } catch (Exception e) {
            throw new LoginException("小米登录验证失败，请重新扫码");
        }
        request(location, 10000); // redirect chain sets serviceToken cookie
        String token = cookies.get("serviceToken");
        if (token == null || token.isEmpty()) {
            throw new LoginException("未能取得米家登录凭据，请重新扫码");
        }
        if (cancelled) throw new LoginException("已取消米家登录");
        ssecurity = security;
        serviceToken = token;
        userId = candidate.optString("userId", "");
        pollUrl = null;
        return LoginLogic.PollOutcome.CONFIRMED;
    }

    private JSONObject api(String region, String path, JSONObject data) throws Exception {
        JSONObject cfg = new JSONObject();
        cfg.put("userId", userId);
        cfg.put("ssecurity", ssecurity);
        cfg.put("serviceToken", serviceToken);
        cfg.put("region", region);
        JSONObject json = new XiaomiCloud(cfg).api(path, data);
        int rc = json.optInt("code", 0);
        if (rc != 0) {
            throw new LoginException("米家设备列表读取失败，请确认米家地区后重新扫码");
        }
        JSONObject result = json.optJSONObject("result");
        if (result == null) throw new LoginException("米家设备列表格式已变化，请更新应用");
        return result;
    }

    /** All devices in owned/shared homes (supported plugs sorted first). */
    List<Device> devices(String region) throws Exception {
        if (userId == null) throw new LoginException("请先扫码登录米家");
        Map<String, long[]> homes = new LinkedHashMap<>(); // key homeId:owner
        Object cursor = null;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int page = 0; page < 100; page++) {
            JSONObject q = new JSONObject();
            q.put("fg", true);
            q.put("fetch_share", true);
            q.put("fetch_share_dev", true);
            q.put("limit", 300);
            q.put("app_ver", 7);
            if (cursor != null) q.put("max_id", cursor);
            JSONObject result = api(region, "/v2/homeroom/gethome", q);
            JSONArray list = result.optJSONArray("homelist");
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject home = list.optJSONObject(i);
                    if (home == null) continue;
                    long homeId = home.optLong("id", home.optLong("home_id", -1));
                    long owner = home.optLong("uid",
                            home.optLong("home_owner", parseLong(userId)));
                    if (homeId >= 0 && owner >= 0) {
                        homes.put(homeId + ":" + owner, new long[]{homeId, owner});
                    }
                }
            }
            if (!result.optBoolean("has_more", false)) break;
            cursor = result.opt("max_id");
            if (cursor == null || !seen.add(String.valueOf(cursor))) {
                throw new LoginException("米家家庭列表分页失败，请稍后重试");
            }
        }
        JSONObject shared = api(region, "/v2/user/get_device_cnt",
                new JSONObject().put("fetch_own", true).put("fetch_share", true));
        JSONObject share = shared.optJSONObject("share");
        JSONArray families = share == null ? null : share.optJSONArray("share_family");
        if (families != null) {
            for (int i = 0; i < families.length(); i++) {
                JSONObject f = families.optJSONObject(i);
                if (f == null) continue;
                long homeId = f.optLong("home_id", -1);
                long owner = f.optLong("home_owner", -1);
                if (homeId >= 0 && owner >= 0) {
                    homes.put(homeId + ":" + owner, new long[]{homeId, owner});
                }
            }
        }
        Map<String, Device> found = new LinkedHashMap<>();
        for (long[] home : homes.values()) {
            Object startDid = null;
            seen.clear();
            for (int page = 0; page < 100; page++) {
                JSONObject q = new JSONObject();
                q.put("home_owner", home[1]);
                q.put("home_id", home[0]);
                q.put("limit", 200);
                q.put("get_split_device", true);
                q.put("support_smart_home", true);
                if (startDid != null) q.put("start_did", startDid);
                JSONObject result = api(region, "/v2/home/home_device_list", q);
                JSONArray list = result.optJSONArray("device_info");
                if (list != null) {
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject d = list.optJSONObject(i);
                        if (d == null || d.optString("did", "").isEmpty()) continue;
                        Device dev = new Device();
                        dev.did = d.optString("did", "");
                        dev.name = d.optString("name", "");
                        dev.model = d.optString("model", "");
                        dev.localip = d.optString("localip", "");
                        dev.token = d.optString("token", "");
                        Device old = found.get(dev.did);
                        if (old == null || !dev.token.isEmpty()) found.put(dev.did, dev);
                    }
                }
                if (!result.optBoolean("has_more", false)) break;
                startDid = result.opt("max_did");
                if (startDid == null) startDid = result.opt("next_start_did");
                if (startDid == null && list != null && list.length() > 0) {
                    JSONObject last = list.optJSONObject(list.length() - 1);
                    if (last != null) startDid = last.optString("did", null);
                }
                if (startDid == null || !seen.add(String.valueOf(startDid))) {
                    throw new LoginException("米家设备列表分页失败，请稍后重试");
                }
            }
        }
        List<Device> out = new ArrayList<>(found.values());
        out.sort((a, b) -> Boolean.compare(b.supported(), a.supported()));
        return out;
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Exception e) { return -1; }
    }

    /** Config JSON in the exact format Store/PlugController already use. */
    JSONObject configFor(Device d, String region) throws Exception {
        JSONObject cfg = new JSONObject();
        cfg.put("name", d.name.isEmpty() ? "米家智能插座3" : d.name);
        cfg.put("model", d.model);
        cfg.put("did", d.did);
        cfg.put("localip", d.localip);
        cfg.put("token", d.token);
        cfg.put("userId", userId);
        cfg.put("ssecurity", ssecurity);
        cfg.put("serviceToken", serviceToken);
        cfg.put("region", region);
        return cfg;
    }
}
