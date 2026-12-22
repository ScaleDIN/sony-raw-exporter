package com.rawexporter;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** The camera OS expects apps to listen for these; there is nothing to do for either. */
public class CameraOsReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {}
}
