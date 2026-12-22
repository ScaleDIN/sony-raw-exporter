package com.rawexporter;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;

import com.sony.wifi.direct.DirectConfiguration;
import com.sony.wifi.direct.DirectManager;

import java.util.List;

/** Hotspot for Android 2.3 cameras, using Sony's "wifi-direct" service. */
class LegacyHotspot extends Hotspot {
    private static final String STATE_CHANGED = "com.sony.wifi.direct.DIRECT_STATE_CHANGED_ACTION";
    private static final String GROUP_CREATED = "com.sony.wifi.direct.GROUP_CREATE_SUCCESS_ACTION";
    private static final String GROUP_FAILED = "com.sony.wifi.direct.GROUP_CREATE_FAILURE_ACTION";
    private static final String PHONE_JOINED = "com.sony.wifi.direct.STA_CONNECTED_ACTION";
    private static final String PHONE_LEFT = "com.sony.wifi.direct.STA_DISCONNECTED_ACTION";
    private static final int STATE_ENABLED = 4;
    private static final int NEW_PERSISTENT_GROUP = -2;

    private final DirectManager direct;

    LegacyHotspot(Context context, Listener listener) {
        super(context, listener);
        direct = (DirectManager) context.getSystemService("wifi-direct");
    }

    @Override
    protected void addActions(IntentFilter filter) {
        filter.addAction(STATE_CHANGED);
        filter.addAction(GROUP_CREATED);
        filter.addAction(GROUP_FAILED);
        filter.addAction(PHONE_JOINED);
        filter.addAction(PHONE_LEFT);
    }

    @Override
    protected void onDirectEvent(Intent intent) {
        String action = intent.getAction();
        if (STATE_CHANGED.equals(action)) {
            if (intent.getIntExtra("direct_state", -1) == STATE_ENABLED) {
                List<DirectConfiguration> saved = direct.getConfigurations();
                direct.startGo(saved == null || saved.isEmpty()
                    ? NEW_PERSISTENT_GROUP : saved.get(saved.size() - 1).getNetworkId());
            }
        } else if (GROUP_CREATED.equals(action)) {
            DirectConfiguration config = (DirectConfiguration) intent.getParcelableExtra("direct_config");
            listener.onReady(config.getSsid(), config.getPreSharedKey(), DEFAULT_IP);
        } else if (GROUP_FAILED.equals(action)) {
            listener.onError("The hotspot could not be started.");
        } else if (PHONE_JOINED.equals(action)) {
            listener.onPhone(true);
        } else if (PHONE_LEFT.equals(action)) {
            listener.onPhone(false);
        }
    }

    @Override
    protected void enableDirect() {
        direct.setDirectEnabled(true);
    }

    @Override
    protected void disableDirect() {
        direct.setDirectEnabled(false);
    }
}
