package com.chudu.chargeplug;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        SharedPreferences p = Store.prefs(c);
        boolean armed = p.getBoolean("armed", false);
        long expire = p.getLong("arm_expire_at", 0);
        if (armed && System.currentTimeMillis() > expire) {
            p.edit().putBoolean("armed", false).putBoolean("home_session", false).apply();
            Store.log(c, "开机发现武装会话已过期，已解除武装");
            armed = false;
        }
        // Always restore monitoring so arriving home with a low battery can
        // auto-arm even when no session was active before reboot.
        Store.log(c, armed ? "开机恢复充电监控服务（武装会话未过期）"
                : "开机启动充电监控服务（未武装）");
        try {
            ChargeService.start(c, ChargeService.ACTION_MONITOR);
        } catch (Exception e) {
            Store.log(c, "开机启动服务失败：" + e.getMessage());
        }
    }
}
