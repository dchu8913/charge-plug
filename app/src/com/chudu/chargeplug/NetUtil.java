package com.chudu.chargeplug;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

/** Current WiFi SSID/BSSID (needs fine-location permission) and network state. */
final class NetUtil {
    private NetUtil() {}

    private static WifiInfo wifiInfo(Context c) {
        try {
            ConnectivityManager cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network net = cm.getActiveNetwork();
            if (net == null) return null;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null;
            WifiManager wm = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            return wm.getConnectionInfo();
        } catch (Exception e) {
            return null;
        }
    }

    /** Returns SSID without quotes, or null if unknown/not on WiFi/no permission. */
    static String currentSsid(Context c) {
        WifiInfo info = wifiInfo(c);
        if (info == null) return null;
        String ssid = info.getSSID();
        if (ssid == null) return null;
        ssid = ssid.replace("\"", "").trim();
        if (ssid.isEmpty() || "<unknown ssid>".equals(ssid)) return null;
        return ssid;
    }

    /** Returns connected AP BSSID (lowercase MAC), or null. */
    static String currentBssid(Context c) {
        WifiInfo info = wifiInfo(c);
        if (info == null) return null;
        String b = info.getBSSID();
        if (b == null) return null;
        b = b.trim().toLowerCase();
        if (b.isEmpty() || "02:00:00:00:00:00".equals(b)) return null;
        return b;
    }

    static boolean wifiConnected(Context c) {
        return wifiInfo(c) != null;
    }
}
