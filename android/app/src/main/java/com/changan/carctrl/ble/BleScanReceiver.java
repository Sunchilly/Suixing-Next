package com.changan.carctrl.ble;

import com.changan.carctrl.SxLog;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 遗留广播接收器：仅用于承接旧版本系统级静默扫描的 PendingIntent。
 * 当前版本不做系统托管扫描（回退应用直连模式），收到广播只记一行日志。
 */
public final class BleScanReceiver extends BroadcastReceiver {
    private static final String TAG = "BleScanReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        SxLog.i(TAG, "静默扫描已停用（应用直连模式），忽略广播");
    }
}
