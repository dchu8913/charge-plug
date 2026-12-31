package com.chudu.chargeplug;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Local miIO protocol client for cuco.plug.v3 (UDP 54321).
 * Switch property: siid=2, piid=1. Ported from the PC tool's plug.py behaviour:
 * short timeouts, verify model via miIO.info, read back state after switching.
 */
final class MiioLan {
    static final class PlugException extends Exception {
        PlugException(String m) { super(m); }
    }

    private final String ip;
    private final byte[] token;
    private final byte[] key;
    private final byte[] iv;
    private final AtomicInteger idSeq = new AtomicInteger(1);
    private int deviceId;
    private long deviceTs;
    private long helloAtMs;

    MiioLan(String ip, String tokenHex) throws Exception {
        this.ip = ip;
        this.token = hexToBytes(tokenHex);
        this.key = md5(token);
        byte[] keyToken = new byte[key.length + token.length];
        System.arraycopy(key, 0, keyToken, 0, key.length);
        System.arraycopy(token, 0, keyToken, key.length, token.length);
        this.iv = md5(keyToken);
    }

    private static byte[] hexToBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static byte[] md5(byte[] data) throws Exception {
        return MessageDigest.getInstance("MD5").digest(data);
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24); b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8); b[off + 3] = (byte) v;
    }

    private static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private byte[] exchange(byte[] packet, int timeoutMs) throws Exception {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            InetAddress addr = InetAddress.getByName(ip);
            socket.send(new DatagramPacket(packet, packet.length, addr, 54321));
            byte[] buf = new byte[4096];
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            socket.receive(resp);
            return Arrays.copyOf(resp.getData(), resp.getLength());
        }
    }

    /** Hello handshake; success itself is evidence the phone is on the home LAN. */
    void handshake() throws Exception {
        byte[] hello = new byte[32];
        hello[0] = 0x21; hello[1] = 0x31;
        hello[2] = 0x00; hello[3] = 0x20;
        for (int i = 4; i < 32; i++) hello[i] = (byte) 0xff;
        byte[] resp;
        try {
            resp = exchange(hello, 1500);
        } catch (Exception e) {
            throw new PlugException("局域网握手超时（手机未连家里WiFi或插座IP不对）");
        }
        if (resp.length < 32 || resp[0] != 0x21 || resp[1] != 0x31) {
            throw new PlugException("局域网握手响应异常");
        }
        deviceId = getInt(resp, 8);
        deviceTs = getInt(resp, 12) & 0xffffffffL;
        helloAtMs = System.currentTimeMillis();
    }

    private JSONObject send(String method, JSONArray params) throws Exception {
        JSONObject req = new JSONObject();
        req.put("id", idSeq.getAndIncrement());
        req.put("method", method);
        req.put("params", params);
        byte[] plain = req.toString().getBytes(StandardCharsets.UTF_8);

        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] ct = cipher.doFinal(plain);

        byte[] packet = new byte[32 + ct.length];
        packet[0] = 0x21; packet[1] = 0x31;
        packet[2] = (byte) ((packet.length >>> 8) & 0xff);
        packet[3] = (byte) (packet.length & 0xff);
        putInt(packet, 4, 0);
        putInt(packet, 8, deviceId);
        long ts = deviceTs + (System.currentTimeMillis() - helloAtMs) / 1000;
        putInt(packet, 12, (int) ts);
        MessageDigest md = MessageDigest.getInstance("MD5");
        md.update(packet, 0, 16);
        md.update(token);
        md.update(ct);
        System.arraycopy(md.digest(), 0, packet, 16, 16);
        System.arraycopy(ct, 0, packet, 32, ct.length);

        byte[] resp;
        try {
            resp = exchange(packet, 2500);
        } catch (Exception e) {
            throw new PlugException("插座局域网无响应（检查WiFi、IP和Token）");
        }
        if (resp.length <= 32) throw new PlugException("插座响应为空");
        byte[] respCt = Arrays.copyOfRange(resp, 32, resp.length);
        Cipher dec = Cipher.getInstance("AES/CBC/PKCS5Padding");
        dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        String text;
        try {
            text = new String(dec.doFinal(respCt), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new PlugException("插座响应解密失败（Token可能不对）");
        }
        JSONObject json = new JSONObject(text);
        if (json.has("error")) {
            throw new PlugException("插座返回错误：" + json.optJSONObject("error"));
        }
        return json;
    }

    void verifyModel() throws Exception {
        handshake();
        JSONObject resp = send("miIO.info", new JSONArray());
        JSONObject result = resp.optJSONObject("result");
        String model = result == null ? "" : result.optString("model", "");
        if (!"cuco.plug.v3".equals(model)) {
            throw new PlugException("该IP设备型号为 " + (model.isEmpty() ? "未知" : model)
                    + "，不是米家智能插座3，已拒绝操作");
        }
    }

    boolean getPower() throws Exception {
        handshake();
        JSONArray params = new JSONArray();
        JSONObject p = new JSONObject();
        p.put("did", "power"); p.put("siid", 2); p.put("piid", 1);
        params.put(p);
        JSONObject resp = send("get_properties", params);
        return parsePower(resp);
    }

    void setPower(boolean on) throws Exception {
        handshake();
        JSONArray params = new JSONArray();
        JSONObject p = new JSONObject();
        p.put("did", "power"); p.put("siid", 2); p.put("piid", 1); p.put("value", on);
        params.put(p);
        JSONObject resp = send("set_properties", params);
        parsePower(resp); // validates code==0
        boolean now = getPower();
        if (now != on) throw new PlugException("插座未切换到目标状态");
    }

    private boolean parsePower(JSONObject resp) throws Exception {
        JSONArray result = resp.optJSONArray("result");
        if (result == null) throw new PlugException("插座返回格式异常");
        for (int i = 0; i < result.length(); i++) {
            JSONObject item = result.optJSONObject(i);
            if (item != null && item.optInt("siid") == 2 && item.optInt("piid") == 1) {
                if (item.optInt("code", -1) != 0) {
                    throw new PlugException("插座拒绝开关属性请求，code=" + item.optInt("code"));
                }
                if (item.has("value")) return item.optBoolean("value");
                return false; // set_properties ack without value
            }
        }
        throw new PlugException("插座返回缺少开关属性");
    }
}
