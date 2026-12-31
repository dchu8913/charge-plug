package com.chudu.chargeplug;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service implementing scheme B with full at-home rules (v1.1):
 *  - Arm only with at-home evidence (manual start or charging detected).
 *  - Charge to high threshold -> cut power (home sessions only), stay armed.
 *  - Drop to low threshold -> power on again; at home this also auto-arms
 *    when not armed; inside a valid home session with no away evidence the
 *    cloud channel is allowed even if phone WiFi has been off for hours.
 *  - Confirmed away -> disarm, never touch the home plug.
 * Armed session expires after 12 hours. Decisions are logged with reasons.
 */
public class ChargeService extends Service {
    static final String ACTION_START_CHARGE = "com.chudu.chargeplug.START_CHARGE";
    static final String ACTION_STOP = "com.chudu.chargeplug.STOP";
    static final String ACTION_STOP_SERVICE = "com.chudu.chargeplug.STOP_SERVICE";
    static final String ACTION_MONITOR = "com.chudu.chargeplug.MONITOR";
    static final String ACTION_JUDGE_HOME = "com.chudu.chargeplug.JUDGE_HOME";

    private static final String CH_MAIN = "charge_main";
    private static final String CH_ALERT = "charge_alert";
    private static final int NOTIF_ID = 1001;
    private static final long SESSION_MS = 12L * 60 * 60 * 1000;
    private static final long RETRY_COOLDOWN_MS = 10L * 60 * 1000;
    private static final long BLOCK_COOLDOWN_MS = 30L * 60 * 1000;
    private static final long AWAY_CHECK_MS = 15L * 60 * 1000;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean switchBusy = false;
    private boolean judgeBusy = false;
    private long lastAwayCheckAt = 0;
    private int alertSeq = 2000;

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            if (level >= 0 && scale > 0) level = level * 100 / scale;
            boolean charging = plugged != 0
                    && (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
            evaluate(level, charging);
        }
    };

    private final Runnable periodic = new Runnable() {
        @Override public void run() {
            int[] b = readBattery();
            evaluate(b[0], b[1] == 1);
            handler.postDelayed(this, 60_000);
        }
    };

    static void start(Context c, String action) {
        Intent i = new Intent(c, ChargeService.class).setAction(action);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    @Override public void onCreate() {
        super.onCreate();
        createChannels();
        startForegroundCompat(buildNotification("监控中"));
        registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        migrateLegacySession();
        handler.postDelayed(periodic, 60_000);
        int[] b = readBattery();
        evaluate(b[0], b[1] == 1);
    }

    /** v1.0 sessions have no home marker; keep only if provably at home. */
    private void migrateLegacySession() {
        SharedPreferences p = prefs();
        if (p.getBoolean("v11_migrated", false)) return;
        p.edit().putBoolean("v11_migrated", true).apply();
        if (p.getBoolean("armed", false) && !p.getBoolean("home_session", false)) {
            HomeJudge.Verdict v = HomeJudge.quickCheck(this);
            if (v.isHome()) {
                p.edit().putBoolean("home_session", true).apply();
                Store.log(this, "旧版武装会话已确认在家，升级为在家会话");
            } else {
                disarm("旧版武装会话无在家标记，请在家重新点开始充电");
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_MONITOR : intent.getAction();
        if (ACTION_START_CHARGE.equals(action)) {
            manualStart();
        } else if (ACTION_JUDGE_HOME.equals(action)) {
            judgeHomeNow();
        } else if (ACTION_STOP.equals(action)) {
            disarm("用户停止");
            int[] b = readBattery();
            evaluate(b[0], b[1] == 1);
        } else if (ACTION_STOP_SERVICE.equals(action)) {
            disarm("用户停止服务");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // Swiping the task away must not stop monitoring: schedule a restart.
        try {
            Intent i = new Intent(this, ChargeService.class).setAction(ACTION_MONITOR);
            PendingIntent pi = PendingIntent.getForegroundService(this, 7, i,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
            if (am != null) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + 1000, pi);
            }
            Store.log(this, "任务被划掉，服务保持运行并已安排自检重启");
        } catch (Exception ignored) {}
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onDestroy() {
        try { unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
        handler.removeCallbacks(periodic);
        executor.shutdownNow();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private SharedPreferences prefs() { return Store.prefs(this); }

    private int[] readBattery() {
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (i == null) return new int[]{-1, 0};
        int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) level = level * 100 / scale;
        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        boolean charging = plugged != 0
                && (status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL);
        return new int[]{level, charging ? 1 : 0};
    }

    private void arm(String source) {
        long now = System.currentTimeMillis();
        prefs().edit()
                .putBoolean("armed", true)
                .putBoolean("home_session", true)
                .putString("arm_source", source)
                .putLong("arm_expire_at", now + SESSION_MS)
                .putInt("pending_target", -1)
                .putLong("retry_cooldown_until", 0)
                .putLong("block_cooldown_until", 0)
                .apply();
        Store.log(this, "武装在家会话（" + source + "），12小时内有效");
    }

    private void disarm(String reason) {
        prefs().edit()
                .putBoolean("armed", false)
                .putBoolean("home_session", false)
                .putInt("pending_target", -1)
                .apply();
        Store.log(this, "解除武装：" + reason + "（不改变插座当前状态）");
    }

    private boolean armedValid(SharedPreferences p, long now) {
        if (!p.getBoolean("armed", false)) return false;
        if (now > p.getLong("arm_expire_at", 0)) {
            disarm("武装会话12小时过期");
            alert("充电武装已过期", "12小时会话已结束，如需继续请在家重新点开始充电");
            return false;
        }
        return true;
    }

    private synchronized void evaluate(int level, boolean charging) {
        if (level < 0) return;
        SharedPreferences p = prefs();
        long now = System.currentTimeMillis();
        boolean wasCharging = p.getBoolean("charging", false);
        p.edit().putInt("battery_level", level).putBoolean("charging", charging).apply();

        HomeJudge.Verdict quick = HomeJudge.quickCheck(this);
        if (quick.isHome()) {
            p.edit().putLong("block_cooldown_until", 0).apply();
        }

        boolean armed = armedValid(p, now);
        int low = p.getInt("low", 20);
        int high = p.getInt("high", 80);
        int plugState = p.getInt("plug_state", -1);
        int pending = p.getInt("pending_target", -1);
        boolean cooldown = now < p.getLong("retry_cooldown_until", 0);
        boolean blockCooldown = now < p.getLong("block_cooldown_until", 0);

        if (!Store.hasConfig(this)) {
            updateNotification(level, charging);
            return;
        }

        if (level <= low && plugState != 1 && pending != 1 && !cooldown && !blockCooldown) {
            // Low battery is the critical decision (also when not armed:
            // arriving home with a flat battery must start charging).
            decideLow(level, low);
        } else if (armed && level >= high && plugState != 0 && pending != 0
                && !cooldown && !blockCooldown) {
            decideHigh(level, high);
        } else if (!armed && charging && !wasCharging) {
            decideAutoArm(level);
        } else if (armed && now - lastAwayCheckAt >= AWAY_CHECK_MS) {
            lastAwayCheckAt = now;
            decideAwayCheck();
        }
        updateNotification(level, charging);
    }

    // ---------- decision points (judge on executor, then act) ----------
    private synchronized boolean beginJudge() {
        if (judgeBusy || switchBusy) return false;
        judgeBusy = true;
        return true;
    }

    private synchronized void endJudge() { judgeBusy = false; }

    private void manualStart() {
        if (!beginJudge()) {
            Store.log(this, "开始充电：已有判断/开关在进行，忽略重复点击");
            return;
        }
        executor.execute(() -> {
            try {
                HomeJudge.Verdict v = HomeJudge.fullCheck(this);
                Store.log(this, "手动开始充电，在家判断：" + v);
                if (!HomeLogic.canManualArm(v.state)) {
                    String msg = "无法确认在家，未武装：" + v.reason
                            + "。请连上家里WiFi，或先点「设为家里」";
                    Store.log(this, msg);
                    alert("未开始充电", msg);
                    return;
                }
                arm("手动开始充电");
                int[] b = readBattery();
                int high = prefs().getInt("high", 80);
                if (b[0] >= high) {
                    Store.log(this, "开始充电：电量 " + b[0] + "% 已达高阈值 " + high
                            + "%，不开插座，只待机");
                } else {
                    Store.log(this, "开始充电：电量 " + b[0] + "%，尝试打开插座");
                    requestSwitch(true, true, "手动开始充电");
                }
                handler.post(() -> evaluate(b[0], b[1] == 1));
            } finally {
                endJudge();
            }
        });
    }

    private void judgeHomeNow() {
        if (!beginJudge()) return;
        executor.execute(() -> {
            try {
                HomeJudge.Verdict v = HomeJudge.fullCheck(this);
                Store.log(this, "手动重新判断在家：" + v);
                if (v.isAway() && prefs().getBoolean("armed", false)) {
                    disarm("确认离家");
                }
                int[] b = readBattery();
                handler.post(() -> evaluate(b[0], b[1] == 1));
            } finally {
                endJudge();
            }
        });
    }

    private void decideAutoArm(int level) {
        if (!beginJudge()) return;
        executor.execute(() -> {
            try {
                HomeJudge.Verdict v = HomeJudge.fullCheck(this);
                if (HomeLogic.canAutoArm(v.state)) {
                    Store.log(this, "检测到充电且在家（" + v.reason + "），自动武装");
                    arm("自动检测到充电");
                } else {
                    Store.log(this, "检测到充电但未确认在家，不自动武装：" + v
                            + "（在外充电不碰家里插座）");
                }
                int[] b = readBattery();
                handler.post(() -> evaluate(b[0], b[1] == 1));
            } finally {
                endJudge();
            }
        });
    }

    private void decideLow(int level, int low) {
        if (!beginJudge()) return;
        executor.execute(() -> {
            try {
                SharedPreferences p = prefs();
                boolean armed = armedValid(p, System.currentTimeMillis());
                boolean homeSession = armed && p.getBoolean("home_session", false);
                HomeJudge.Verdict v = HomeJudge.fullCheck(this);
                HomeLogic.Action act = HomeLogic.lowBattery(v.state, armed, homeSession);
                Store.log(this, "电量 " + level + "% ≤ 低阈值 " + low + "%，在家判断："
                        + v + "，决定：" + act);
                switch (act) {
                    case ARM_AND_POWER_ON:
                        arm("到家低电量");
                        requestSwitch(true, true, "到家低电量自动开电");
                        break;
                    case POWER_ON:
                        requestSwitch(true, true,
                                v.isHome() ? "电量达低阈值" : "在家会话有效且无离家证据");
                        break;
                    case DISARM_ONLY:
                        disarm("确认离家，低电量不开家里插座");
                        blockCooldown();
                        break;
                    default:
                        Store.log(this, "低电量开电被在家规则拦截：" + v.reason);
                        blockCooldown();
                        break;
                }
            } finally {
                endJudge();
            }
        });
    }

    private void decideHigh(int level, int high) {
        if (!beginJudge()) return;
        executor.execute(() -> {
            try {
                SharedPreferences p = prefs();
                boolean armed = armedValid(p, System.currentTimeMillis());
                boolean homeSession = armed && p.getBoolean("home_session", false);
                HomeJudge.Verdict v = HomeJudge.fullCheck(this);
                HomeLogic.Action act = HomeLogic.highBattery(v.state, armed, homeSession);
                Store.log(this, "电量 " + level + "% ≥ 高阈值 " + high + "%，在家判断："
                        + v + "，决定：" + act);
                switch (act) {
                    case POWER_OFF:
                        requestSwitch(false, true, "电量达高阈值");
                        break;
                    case DISARM_ONLY:
                        disarm("确认离家，不关家里插座");
                        blockCooldown();
                        break;
                    default:
                        Store.log(this, "高电量关电被在家规则拦截：" + v.reason);
                        blockCooldown();
                        break;
                }
            } finally {
                endJudge();
            }
        });
    }

    private void decideAwayCheck() {
        if (!beginJudge()) return;
        executor.execute(() -> {
            try {
                HomeJudge.Verdict v = HomeJudge.fullCheck(this);
                if (v.isAway() && prefs().getBoolean("armed", false)) {
                    Store.log(this, "周期检查确认离家：" + v);
                    disarm("确认离家");
                    alert("已离家", "充电武装已解除，家里插座不会被自动操作");
                }
            } finally {
                endJudge();
            }
        });
    }

    private void blockCooldown() {
        prefs().edit().putLong("block_cooldown_until",
                System.currentTimeMillis() + BLOCK_COOLDOWN_MS).apply();
    }

    private synchronized void requestSwitch(boolean on, boolean allowCloud, String reason) {
        if (switchBusy) {
            prefs().edit().putInt("pending_target", on ? 1 : 0).apply();
            return;
        }
        switchBusy = true;
        prefs().edit().putInt("pending_target", on ? 1 : 0).apply();
        executor.execute(() -> {
            String lastError = "";
            long[] backoff = {0, 5_000, 15_000};
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    if (backoff[attempt] > 0) Thread.sleep(backoff[attempt]);
                    PlugController.Result r = PlugController.setPower(this, on, allowCloud);
                    prefs().edit()
                            .putInt("plug_state", on ? 1 : 0)
                            .putInt("pending_target", -1)
                            .putLong("retry_cooldown_until", 0)
                            .apply();
                    String msg = (on ? "已开插座" : "已关插座") + "（" + r.channel + "，"
                            + reason + "）";
                    Store.log(this, msg);
                    alert(on ? "插座已打开" : "插座已关闭", msg);
                    finishSwitch();
                    return;
                } catch (Exception e) {
                    lastError = e.getMessage() == null ? e.toString() : e.getMessage();
                    Store.log(this, (on ? "开" : "关") + "插座第" + (attempt + 1)
                            + "次失败：" + lastError);
                }
            }
            prefs().edit()
                    .putInt("pending_target", -1)
                    .putLong("retry_cooldown_until",
                            System.currentTimeMillis() + RETRY_COOLDOWN_MS)
                    .apply();
            alert("插座操作失败", (on ? "开" : "关") + "插座失败：" + lastError);
            finishSwitch();
        });
    }

    private synchronized void finishSwitch() {
        switchBusy = false;
        int[] b = readBattery();
        handler.post(() -> evaluate(b[0], b[1] == 1));
    }

    // ---------- notifications ----------
    private void createChannels() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(
                CH_MAIN, "充电监控", NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(
                CH_ALERT, "充电提醒", NotificationManager.IMPORTANCE_DEFAULT));
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_MAIN)
                .setSmallIcon(R.drawable.ic_stat_charge)
                .setContentTitle("手机充电插座")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification(int level, boolean charging) {
        SharedPreferences p = prefs();
        boolean armed = p.getBoolean("armed", false);
        int plug = p.getInt("plug_state", -1);
        HomeJudge.Verdict v = HomeJudge.lastVerdict(this);
        String home = v.isHome() ? "在家" : v.isAway() ? "离家" : "在家未确认";
        String text = "电量 " + level + "%" + (charging ? "（充电中）" : "")
                + " · 插座" + (plug == 1 ? "开" : plug == 0 ? "关" : "未知")
                + " · " + (armed ? "已武装 " + p.getInt("low", 20) + "%开/"
                        + p.getInt("high", 80) + "%关" : "未武装")
                + " · " + home;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotification(text));
    }

    private void alert(String title, String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat_charge)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        nm.notify(alertSeq++, n);
    }
}
