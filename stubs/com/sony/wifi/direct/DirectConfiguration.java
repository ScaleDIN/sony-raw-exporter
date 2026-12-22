package com.sony.wifi.direct;

import android.os.Parcel;
import android.os.Parcelable;

/** Compile-time stub. The real class lives in the camera's firmware; never packaged in the APK. */
public class DirectConfiguration implements Parcelable {
    DirectConfiguration() {}
    public int getNetworkId() { throw new RuntimeException("stub"); }
    public String getSsid() { throw new RuntimeException("stub"); }
    public String getPreSharedKey() { throw new RuntimeException("stub"); }
    @Override public int describeContents() { throw new RuntimeException("stub"); }
    @Override public void writeToParcel(Parcel dest, int flags) { throw new RuntimeException("stub"); }
}
