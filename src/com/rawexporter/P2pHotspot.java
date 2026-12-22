package com.rawexporter;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.util.Log;

/** Hotspot for Android 4.1 cameras, using the standard Wi-Fi Direct API plus Sony's on/off switch. */
@TargetApi(16)
class P2pHotspot extends Hotspot {
    private static final int MAX_ATTEMPTS = 5;

    private final WifiP2pManager p2p;
    private final WifiP2pManager.Channel channel;
    private final Handler handler = new Handler();
    private boolean creating;
    private boolean stopped;
    private int attempts;
    private boolean ready;
    private boolean phone;

    P2pHotspot(Context context, Listener listener) {
        super(context, listener);
        p2p = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        channel = p2p.initialize(context, context.getMainLooper(), null);
    }

    @Override
    protected void addActions(IntentFilter filter) {
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
    }

    @Override
    protected void onDirectEvent(Intent intent) {
        if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(intent.getAction())) {
            int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, WifiP2pManager.WIFI_P2P_STATE_DISABLED);
            if (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED && !creating) {
                creating = true;
                createGroup();
            }
        } else {
            WifiP2pInfo info = (WifiP2pInfo) intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO);
            if (info != null && info.groupFormed && info.isGroupOwner)
                reportGroup(info.groupOwnerAddress == null ? DEFAULT_IP : info.groupOwnerAddress.getHostAddress());
        }
    }

    private void createGroup() {
        if (stopped) return;
        attempts++;
        p2p.createGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                // The connection broadcast follows once the group is up.
            }

            @Override
            public void onFailure(int reason) {
                Log.w("RawExporter", "createGroup failed: " + reason);
                if (stopped) return;
                if (attempts >= MAX_ATTEMPTS) {
                    listener.onError("The hotspot could not be started (code " + reason + ").");
                    return;
                }
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        createGroup();
                    }
                }, 1500);
            }
        });
    }

    private void reportGroup(final String ip) {
        p2p.requestGroupInfo(channel, new WifiP2pManager.GroupInfoListener() {
            @Override
            public void onGroupInfoAvailable(WifiP2pGroup group) {
                if (stopped || group == null) return;
                listener.onReady(group.getNetworkName(), group.getPassphrase(), ip);
                if (!ready) {
                    ready = true;
                    watchForPhone();
                }
            }
        });
    }

    /** Checks regularly, since not every join or leave is announced. */
    private void watchForPhone() {
        p2p.requestGroupInfo(channel, new WifiP2pManager.GroupInfoListener() {
            @Override
            public void onGroupInfoAvailable(WifiP2pGroup group) {
                if (stopped) return;
                boolean connected = group != null && !group.getClientList().isEmpty();
                if (connected != phone) {
                    phone = connected;
                    listener.onPhone(connected);
                }
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!stopped) watchForPhone();
                    }
                }, 1500);
            }
        });
    }

    @Override
    protected void enableDirect() {
        setDirectEnabled(true);
    }

    @Override
    protected void disableDirect() {
        stopped = true;
        handler.removeCallbacksAndMessages(null);
        setDirectEnabled(false);
    }

    /** Sony's WifiP2pExtManager.setDirectEnabled; absent on ordinary Android, where it isn't needed. */
    private void setDirectEnabled(boolean enabled) {
        try {
            p2p.getClass()
                .getMethod("setDirectEnabled", WifiP2pManager.Channel.class, boolean.class, WifiP2pManager.ActionListener.class)
                .invoke(p2p, channel, enabled, new WifiP2pManager.ActionListener() {
                    @Override
                    public void onSuccess() {}

                    @Override
                    public void onFailure(int reason) {
                        Log.w("RawExporter", "setDirectEnabled failed: " + reason);
                        if (!stopped) listener.onError("Wi-Fi Direct could not be turned on (code " + reason + ").");
                    }
                });
        } catch (Exception e) {
            Log.w("RawExporter", "setDirectEnabled unavailable", e);
        }
    }
}
