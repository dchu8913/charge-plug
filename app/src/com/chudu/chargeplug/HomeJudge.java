package com.chudu.chargeplug;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * At-home evidence, strongest first:
 *  1. LAN miIO handshake with the plug succeeds (same home LAN).
 *  2. Connected to the recorded home WiFi (BSSID/SSID match).
 *  3. WiFi scan sees the home router (works with WiFi off when the system
 *     "Wi-Fi scanning" setting is on).
 *  4. Location inside the home radius (~200 m).
 * Away needs strong evidence: fresh location clearly outside the radius,
 * optionally combined with repeated scan misses. Any failure (no permission,
 * location off, scan throttled) degrades to UNKNOWN, never to AWAY, so a
 * phone at home with WiFi off is not wrongly disarmed.
 *
 * fullCheck()/learnHome() block; call them from a background thread.
 */
final class HomeJudge {
    static final class Verdict {
        final HomeLogic.State state;
        final String reason;
        Verdict(HomeLogic.State s, String r) { state = s; reason = r; }
        boolean isHome() { return state == HomeLogic.State.HOME; }
        boolean isAway() { return state == HomeLogic.State.AWAY; }
        @Override public String toString() {
            String s = state == HomeLogic.State.HOME ? "在家"
                    : state == HomeLogic.State.AWAY ? "离家" : "未确认";
            return s + "（" + reason + "）";
        }
    }

    private static final long LOCATION_FRESH_MS = 30L * 60 * 1000;

    private HomeJudge() {}

    static boolean homeSet(Context c) {
        SharedPreferences p = Store.prefs(c);
        return !p.getString("home_bssid", "").isEmpty()
                || !p.getString("home_ssid", "").isEmpty()
                || p.contains("home_lat");
    }

    static String homeSummary(Context c) {
        SharedPreferences p = Store.prefs(c);
        if (!homeSet(c)) return "家里未设定（在家连上家里WiFi后点「设为家里」）";
        String ssid = p.getString("home_ssid", "");
        boolean hasLoc = p.contains("home_lat");
        return "家里WiFi：" + (ssid.isEmpty() ? "未记录" : ssid)
                + (hasLoc ? " · 已记录家里位置" : " · 未记录位置");
    }

    static Verdict lastVerdict(Context c) {
        SharedPreferences p = Store.prefs(c);
        String s = p.getString("home_last_state", "");
        String r = p.getString("home_last_reason", "尚未判断");
        HomeLogic.State st = "HOME".equals(s) ? HomeLogic.State.HOME
                : "AWAY".equals(s) ? HomeLogic.State.AWAY : HomeLogic.State.UNKNOWN;
        return new Verdict(st, r);
    }

    private static Verdict record(Context c, Verdict v) {
        SharedPreferences p = Store.prefs(c);
        SharedPreferences.Editor e = p.edit()
                .putString("home_last_state", v.state.name())
                .putString("home_last_reason", v.reason)
                .putLong("home_last_check_at", System.currentTimeMillis());
        if (v.isHome()) {
            e.putLong("home_seen_at", System.currentTimeMillis())
             .putInt("away_scan_misses", 0);
        }
        e.apply();
        return v;
    }

    /** Cheap synchronous checks only (connected WiFi, last known location). */
    static Verdict quickCheck(Context c) {
        SharedPreferences p = Store.prefs(c);
        String homeSsid = p.getString("home_ssid", "");
        String homeBssid = p.getString("home_bssid", "");
        String ssid = NetUtil.currentSsid(c);
        String bssid = NetUtil.currentBssid(c);
        if (bssid != null && !homeBssid.isEmpty() && bssid.equals(homeBssid)) {
            return record(c, new Verdict(HomeLogic.State.HOME, "已连接家里WiFi"));
        }
        if (ssid != null && !homeSsid.isEmpty() && ssid.equals(homeSsid)) {
            return record(c, new Verdict(HomeLogic.State.HOME, "已连接家里WiFi " + ssid));
        }
        Location loc = lastKnown(c);
        if (loc != null && p.contains("home_lat")) {
            long age = System.currentTimeMillis() - loc.getTime();
            if (age <= LOCATION_FRESH_MS) {
                double dist = distanceToHome(c, loc);
                HomeLogic.State s = HomeLogic.fromDistance(dist, loc.getAccuracy());
                if (s == HomeLogic.State.HOME) {
                    return record(c, new Verdict(s, "定位在家里范围内（约" + Math.round(dist) + "米）"));
                }
                if (s == HomeLogic.State.AWAY) {
                    return record(c, new Verdict(s, "定位距家约" + Math.round(dist) + "米"));
                }
            }
        }
        String why;
        if (!homeSet(c)) why = "家里未设定";
        else if (ssid == null) why = "未连接WiFi或读不到WiFi名称";
        else why = "当前WiFi不是家里WiFi";
        return new Verdict(HomeLogic.State.UNKNOWN, why);
    }

    /**
     * Full decision-point check: quick checks, LAN plug probe, WiFi scan,
     * fresh location. Blocking; background thread only.
     */
    static Verdict fullCheck(Context c) {
        Verdict q = quickCheck(c);
        if (q.state != HomeLogic.State.UNKNOWN) return q;

        // LAN probe: reaching the plug proves same home LAN, and auto-learns
        // the home router from the current connection.
        if (Store.hasConfig(c) && PlugController.lanProbe(c)) {
            onLanSuccess(c);
            return record(c, new Verdict(HomeLogic.State.HOME, "局域网能连通插座"));
        }

        ScanOutcome scan = scanForHome(c);
        if (scan.found) {
            return record(c, new Verdict(HomeLogic.State.HOME, "WiFi扫描到家里路由器"));
        }

        Location loc = freshLocation(c, 10_000);
        SharedPreferences p = Store.prefs(c);
        if (loc != null && p.contains("home_lat")) {
            double dist = distanceToHome(c, loc);
            HomeLogic.State s = HomeLogic.fromScanAndDistance(
                    false, p.getInt("away_scan_misses", 0), dist, loc.getAccuracy());
            if (s == HomeLogic.State.HOME) {
                return record(c, new Verdict(s, "定位在家里范围内（约" + Math.round(dist) + "米）"));
            }
            if (s == HomeLogic.State.AWAY) {
                return record(c, new Verdict(s, "定位距家约" + Math.round(dist) + "米"
                        + (scan.completed ? "，且扫描不到家里路由器" : "")));
            }
            return record(c, new Verdict(HomeLogic.State.UNKNOWN,
                    "定位距家约" + Math.round(dist) + "米，证据不足"));
        }
        String why = !homeSet(c) ? "家里未设定"
                : scan.completed ? "扫描不到家里路由器且定位不可用"
                : "WiFi扫描失败/被限流且定位不可用";
        return record(c, new Verdict(HomeLogic.State.UNKNOWN, why));
    }

    // ---------- learning home ----------
    /** Record current WiFi + location as home. Blocking; background thread. */
    static String learnHome(Context c) {
        String ssid = NetUtil.currentSsid(c);
        String bssid = NetUtil.currentBssid(c);
        Location loc = freshLocation(c, 8_000);
        if (loc == null) loc = lastKnown(c);
        if (ssid == null && bssid == null && loc == null) {
            return "学不到家里信息：请先连上家里WiFi并开启定位，再点「设为家里」";
        }
        SharedPreferences.Editor e = Store.prefs(c).edit();
        if (ssid != null) e.putString("home_ssid", ssid);
        if (bssid != null) e.putString("home_bssid", bssid);
        if (loc != null) {
            e.putFloat("home_lat", (float) loc.getLatitude())
             .putFloat("home_lon", (float) loc.getLongitude());
        }
        e.putLong("home_set_at", System.currentTimeMillis())
         .putLong("home_seen_at", System.currentTimeMillis())
         .putInt("away_scan_misses", 0)
         .apply();
        String msg = "已设定家里：" + (ssid == null ? "WiFi名称未知" : ssid)
                + (loc != null ? "，已记录位置" : "，未记录位置（定位不可用）");
        Store.log(c, msg);
        record(c, new Verdict(HomeLogic.State.HOME, "刚设定家里"));
        return msg;
    }

    /** LAN plug reachable => at home; learn/update router identity. */
    static void onLanSuccess(Context c) {
        String ssid = NetUtil.currentSsid(c);
        String bssid = NetUtil.currentBssid(c);
        SharedPreferences p = Store.prefs(c);
        SharedPreferences.Editor e = p.edit()
                .putLong("home_seen_at", System.currentTimeMillis())
                .putInt("away_scan_misses", 0);
        boolean learned = false;
        if (ssid != null && !ssid.equals(p.getString("home_ssid", ""))) {
            e.putString("home_ssid", ssid);
            learned = true;
        }
        if (bssid != null && !bssid.equals(p.getString("home_bssid", ""))) {
            e.putString("home_bssid", bssid);
            learned = true;
        }
        e.apply();
        if (learned) {
            Store.log(c, "局域网连通插座，自动记录家里WiFi：" + (ssid == null ? bssid : ssid));
        }
        // Opportunistically store home coordinates once.
        if (!p.contains("home_lat")) {
            Location loc = lastKnown(c);
            if (loc != null) {
                p.edit().putFloat("home_lat", (float) loc.getLatitude())
                        .putFloat("home_lon", (float) loc.getLongitude()).apply();
                Store.log(c, "已自动记录家里位置");
            }
        }
    }

    // ---------- WiFi scan ----------
    private static final class ScanOutcome {
        boolean found;
        boolean completed;
    }

    private static ScanOutcome scanForHome(Context c) {
        ScanOutcome out = new ScanOutcome();
        SharedPreferences p = Store.prefs(c);
        String homeSsid = p.getString("home_ssid", "");
        String homeBssid = p.getString("home_bssid", "");
        if (homeSsid.isEmpty() && homeBssid.isEmpty()) return out;
        if (c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) return out;
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return out;
            CountDownLatch latch = new CountDownLatch(1);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context ctx, Intent intent) {
                    latch.countDown();
                }
            };
            c.registerReceiver(receiver,
                    new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
            boolean started;
            try {
                started = wm.startScan();
                if (started) latch.await(12, TimeUnit.SECONDS);
            } finally {
                try { c.unregisterReceiver(receiver); } catch (Exception ignored) {}
            }
            List<ScanResult> results = wm.getScanResults();
            if (results == null || results.isEmpty()) return out;
            // Reject stale cached results when the scan did not run.
            long nowUs = SystemClock.elapsedRealtime() * 1000;
            boolean anyFresh = false;
            for (ScanResult r : results) {
                if (nowUs - r.timestamp < 120_000_000L) { anyFresh = true; break; }
            }
            if (!started && !anyFresh) return out;
            out.completed = true;
            for (ScanResult r : results) {
                String b = r.BSSID == null ? "" : r.BSSID.toLowerCase();
                String s = r.SSID == null ? "" : r.SSID;
                if ((!homeBssid.isEmpty() && homeBssid.equals(b))
                        || (!homeSsid.isEmpty() && homeSsid.equals(s))) {
                    out.found = true;
                    return out;
                }
            }
            int misses = p.getInt("away_scan_misses", 0) + 1;
            p.edit().putInt("away_scan_misses", misses).apply();
            return out;
        } catch (Exception e) {
            return out;
        }
    }

    // ---------- location ----------
    private static boolean hasLocationPermission(Context c) {
        return c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private static Location lastKnown(Context c) {
        if (!hasLocationPermission(c)) return null;
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            Location best = null;
            for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(provider);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (Exception ignored) {}
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    /** One fresh fix with timeout. Blocking; background thread only. */
    private static Location freshLocation(Context c, long timeoutMs) {
        if (!hasLocationPermission(c)) return null;
        LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;
        AtomicReference<Location> ref = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        HandlerThread thread = new HandlerThread("home-location");
        thread.start();
        LocationListener listener = new LocationListener() {
            @Override public void onLocationChanged(Location l) {
                ref.set(l);
                latch.countDown();
            }
            @Override public void onStatusChanged(String p, int s, Bundle b) {}
            @Override public void onProviderEnabled(String p) {}
            @Override public void onProviderDisabled(String p) {}
        };
        boolean anyProvider = false;
        try {
            for (String provider : new String[]{LocationManager.NETWORK_PROVIDER,
                    LocationManager.GPS_PROVIDER}) {
                try {
                    if (lm.isProviderEnabled(provider)) {
                        lm.requestLocationUpdates(provider, 0, 0, listener, thread.getLooper());
                        anyProvider = true;
                    }
                } catch (Exception ignored) {}
            }
            if (anyProvider) latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        } finally {
            try { lm.removeUpdates(listener); } catch (Exception ignored) {}
            thread.quitSafely();
        }
        Location loc = ref.get();
        if (loc != null) return loc;
        Location last = lastKnown(c);
        if (last != null && System.currentTimeMillis() - last.getTime() <= LOCATION_FRESH_MS) {
            return last;
        }
        return null;
    }

    private static double distanceToHome(Context c, Location loc) {
        SharedPreferences p = Store.prefs(c);
        float[] out = new float[1];
        Location.distanceBetween(loc.getLatitude(), loc.getLongitude(),
                p.getFloat("home_lat", 0), p.getFloat("home_lon", 0), out);
        return out[0];
    }
}
