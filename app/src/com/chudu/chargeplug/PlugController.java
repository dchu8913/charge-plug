package com.chudu.chargeplug;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * Channel selection: try LAN miIO first (short timeout), fall back to Xiaomi
 * cloud. Turning ON via cloud can be disallowed by the caller when the
 * at-home rules do not allow it (prevents switching the home plug on while
 * the user is out and the battery drops to the low threshold).
 * Any LAN success is at-home evidence and refreshes the home router record.
 */
final class PlugController {
    static final class Result {
        final boolean power;
        final String channel; // 局域网 / 小米云
        Result(boolean power, String channel) { this.power = power; this.channel = channel; }
    }

    private PlugController() {}

    private static JSONObject config(Context c) throws Exception {
        JSONObject cfg = Store.loadConfig(c);
        if (cfg == null) throw new Exception("尚未导入插座配置");
        String err = Store.validateConfig(cfg);
        if (err != null) throw new Exception(err);
        return cfg;
    }

    private static MiioLan lan(JSONObject cfg) throws Exception {
        return new MiioLan(cfg.optString("localip", ""), cfg.optString("token", ""));
    }

    private static void ensureModelVerified(Context c, JSONObject cfg) throws Exception {
        SharedPreferences p = Store.prefs(c);
        if (p.getBoolean("model_verified", false)) return;
        lan(cfg).verifyModel();
        p.edit().putBoolean("model_verified", true).apply();
        Store.log(c, "已核对插座型号 cuco.plug.v3");
    }

    /** LAN hello only; true means phone and plug share the home LAN. */
    static boolean lanProbe(Context c) {
        try {
            JSONObject cfg = config(c);
            lan(cfg).handshake();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static Result getPower(Context c) throws Exception {
        JSONObject cfg = config(c);
        Exception lanErr;
        try {
            ensureModelVerified(c, cfg);
            boolean power = lan(cfg).getPower();
            HomeJudge.onLanSuccess(c);
            return new Result(power, "局域网");
        } catch (Exception e) {
            lanErr = e;
            if (isModelMismatch(e)) throw e;
        }
        XiaomiCloud cloud = new XiaomiCloud(cfg);
        if (cloud.available()) {
            try {
                return new Result(cloud.getPower(), "小米云");
            } catch (Exception e) {
                markCloudExpired(c, e);
                throw e;
            }
        }
        throw new Exception("局域网失败（" + lanErr.getMessage() + "），且无云配置可用");
    }

    static Result setPower(Context c, boolean on, boolean allowCloud) throws Exception {
        JSONObject cfg = config(c);
        Exception lanErr;
        try {
            ensureModelVerified(c, cfg);
            lan(cfg).setPower(on);
            HomeJudge.onLanSuccess(c);
            return new Result(on, "局域网");
        } catch (Exception e) {
            lanErr = e;
            if (isModelMismatch(e)) throw e;
        }
        if (!allowCloud) {
            throw new Exception("局域网失败（" + lanErr.getMessage()
                    + "），且在家规则不允许云端操作");
        }
        XiaomiCloud cloud = new XiaomiCloud(cfg);
        if (cloud.available()) {
            try {
                cloud.setPower(on);
            } catch (Exception e) {
                markCloudExpired(c, e);
                throw e;
            }
            return new Result(on, "小米云");
        }
        throw new Exception("局域网失败（" + lanErr.getMessage() + "），且无云配置可用");
    }

    private static void markCloudExpired(Context c, Exception e) {
        if (e.getMessage() != null && e.getMessage().contains("过期")) {
            Store.prefs(c).edit().putBoolean("cloud_expired", true).apply();
        }
    }

    private static boolean isModelMismatch(Exception e) {
        return e.getMessage() != null && e.getMessage().contains("不是米家智能插座3");
    }
}
