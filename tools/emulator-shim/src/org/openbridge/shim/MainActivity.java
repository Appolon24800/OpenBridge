package org.openbridge.shim;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Starts the shim with what the link says: {@code obshim://watch?address=<phone>&port=<port>&name=<name>}.
 * {@code address} pairs this emulator with the one that has OpenBridge, before the shim listens.
 * {@code port} is the port of the fake watch behind {@code adb reverse} (8701 by default). {@code name}
 * is the Bluetooth name this emulator takes.
 */
public class MainActivity extends Activity {
    private static final String[] PERMISSIONS = {
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.POST_NOTIFICATIONS,
    };

    private TextView text;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        text = new TextView(this);
        text.setTextSize(16f);
        text.setPadding(48, 96, 48, 48);
        setContentView(text);
        text.post(new Runnable() {
            @Override
            public void run() {
                text.setText(ShimService.status);
                text.postDelayed(this, 500);
            }
        });
        start(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        start(intent);
    }

    private void start(Intent link) {
        List<String> missing = new ArrayList<>();
        for (String permission : PERMISSIONS) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), 1);
            return;
        }
        startForegroundService(new Intent(this, ShimService.class)
                .putExtras(ShimService.settings(link)));
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] asked, int[] results) {
        start(getIntent());
    }
}
