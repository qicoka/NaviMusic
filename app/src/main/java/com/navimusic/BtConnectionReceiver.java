package com.navimusic;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 静态蓝牙监听：进程被系统清理后仍能收到 A2DP/ACL 连接与断开事件。 */
public final class BtConnectionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        boolean connect = false;
        boolean disconnect = false;

        if (BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
            int profile = intent.getIntExtra("android.bluetooth.profile.extra.PROFILE", -1);
            if (profile >= 0 && profile != BluetoothProfile.A2DP) return;
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1);
            if (state == BluetoothAdapter.STATE_CONNECTED) connect = true;
            else if (state == BluetoothAdapter.STATE_DISCONNECTED) disconnect = true;
            else return;
            // 广播不带 profile extra 时以 A2DP 实际连接状态兜底
            if (profile < 0 && connect != isA2dpConnected()) return;
        } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
            connect = isA2dpConnected();
            if (!connect) return;
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
            disconnect = !isA2dpConnected();
            if (!disconnect) return;
        } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (state == BluetoothAdapter.STATE_OFF) disconnect = true;
            else if (state == BluetoothAdapter.STATE_ON) connect = isA2dpConnected();
            else return;
        } else {
            return;
        }

        Intent i = new Intent(c, PlaybackService.class);
        if (connect) {
            Api.log("bt connect event: " + action);
            i.setAction(PlaybackService.ACTION_BT_CONNECTED);
        } else if (disconnect) {
            Api.log("bt disconnect event: " + action);
            i.setAction(PlaybackService.ACTION_BT_DISCONNECTED);
        } else {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) {
            Api.log("bt service start failed: " + e.getMessage());
        }
    }

    private static boolean isA2dpConnected() {
        try {
            BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
            return a != null
                    && a.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED;
        } catch (Exception e) {
            return false;
        }
    }
}
