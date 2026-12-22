package com.rawexporter;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.os.Build;

/** Turns the camera into a Wi-Fi access point. All callbacks arrive on the main thread. */
abstract class Hotspot {
    interface Listener {
        void onStatus(String message);
        void onReady(String ssid, String password, String ip);
        /** A phone joined, or the last one left. */
        void onPhone(boolean connected);
        void onError(String message);
    }

    static final String DEFAULT_IP = "192.168.122.1";

    protected final Context context;
    protected final Listener listener;
    private final WifiManager wifi;
    private boolean radioStarted;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(intent.getAction())) {
                int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
                if (state == WifiManager.WIFI_STATE_ENABLED && !radioStarted) {
                    radioStarted = true;
                    listener.onStatus("Starting hotspot...");
                    enableDirect();
                }
            } else {
                onDirectEvent(intent);
            }
        }
    };

    /** Android 4.1 cameras replaced Sony's own Wi-Fi Direct service with an extended standard one. */
    static Hotspot create(Context context, Listener listener) {
        return Build.VERSION.SDK_INT >= 16
            ? new P2pHotspot(context, listener)
            : new LegacyHotspot(context, listener);
    }

    protected Hotspot(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
    }

    void start() {
        IntentFilter filter = new IntentFilter(WifiManager.WIFI_STATE_CHANGED_ACTION);
        addActions(filter);
        context.registerReceiver(receiver, filter);
        listener.onStatus("Turning on Wi-Fi...");
        if (!wifi.setWifiEnabled(true))
            listener.onError("Wi-Fi could not be turned on.\nIs Airplane Mode on?");
    }

    void stop() {
        context.unregisterReceiver(receiver);
        if (radioStarted) disableDirect();
        wifi.setWifiEnabled(false);
    }

    protected abstract void addActions(IntentFilter filter);
    protected abstract void onDirectEvent(Intent intent);
    protected abstract void enableDirect();
    protected abstract void disableDirect();
}
