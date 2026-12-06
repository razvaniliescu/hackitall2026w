package com.razvan.humankey;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;

/**
 * Keeps the watch on Wi-Fi while the app is open.
 *
 * Wear OS normally sends app traffic through the paired phone over Bluetooth, and that path usually
 * can't reach a laptop on the local network. Requesting a Wi-Fi network makes the watch switch its
 * Wi-Fi on, and binding the process to it sends all of the app's HTTP calls over Wi-Fi.
 * The watch must already know the Wi-Fi network (e.g. the phone's hotspot), the same one the laptop is on.
 */
final class WifiLink {

    private final ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network wifi;

    WifiLink(Context c) {
        cm = (ConnectivityManager) c.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    void start() {
        if (cm == null || callback != null || Build.VERSION.SDK_INT < 23) return;
        callback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network n) {
                wifi = n;
                cm.bindProcessToNetwork(n);
            }

            @Override
            public void onLost(Network n) {
                if (n.equals(wifi)) {
                    wifi = null;
                    cm.bindProcessToNetwork(null);
                }
            }
        };
        NetworkRequest r = new NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build();
        try {
            cm.requestNetwork(r, callback);
        } catch (RuntimeException e) {
            callback = null;
        }
    }

    void stop() {
        if (cm == null) return;
        if (callback != null) {
            try {
                cm.unregisterNetworkCallback(callback);
            } catch (RuntimeException ignored) {
            }
            callback = null;
        }
        if (Build.VERSION.SDK_INT >= 23) cm.bindProcessToNetwork(null);
        wifi = null;
    }

    boolean onWifi() {
        return wifi != null;
    }
}
