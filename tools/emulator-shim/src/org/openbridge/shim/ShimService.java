package org.openbridge.shim;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Locale;
import java.util.UUID;

/**
 * The watch's end of the data layer, on an emulator. It listens on the Wear OS data-layer service,
 * and for every socket it opens a TCP connection to the fake watch on the host, which stands behind
 * {@code adb reverse}, and passes the bytes both ways. With an address it also pairs with the phone's
 * emulator, so that OpenBridge lists it.
 */
public class ShimService extends Service {
    static final String DATA_LAYER = "5e8945b0-9525-11e3-a5e2-0800200c9a66";
    static final String ADDRESS = "address";
    static final String PORT = "port";
    static final String NAME = "name";

    /** What the activity shows. */
    static volatile String status = "";

    private static boolean running;
    private static int links;

    /** What the Galaxy Watch6 Classic sends while it has no data layer (id 431E, purpose 3, 2026-11-27). */
    private static final byte[] ADVERT = {1, 0, 2, 0, 1, 3, (byte) 0xff, 0, 0, 0x43, 0x1e, 0, 0x24, 3, 0x19, (byte) 0xc0, 0};

    private BluetoothAdapter adapter;

    private final AdvertiseCallback advertising = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings settings) {
            Log.i("ObShim", "Advertising");
        }

        @Override
        public void onStartFailure(int error) {
            Log.e("ObShim", "Cannot advertise, error " + error);
        }
    };

    /** What the link carries, as the extras of the service's intent. */
    static Bundle settings(Intent link) {
        Uri uri = link.getData();
        Bundle out = new Bundle();
        if (uri != null && "obshim".equals(uri.getScheme())) {
            String address = uri.getQueryParameter(ADDRESS);
            String name = uri.getQueryParameter(NAME);
            String port = uri.getQueryParameter(PORT);
            // Android reads an address only in capital letters.
            if (address != null) out.putString(ADDRESS, address.toUpperCase(Locale.US));
            if (name != null) out.putString(NAME, name);
            if (port != null) out.putInt(PORT, Integer.parseInt(port));
        }
        return out;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationChannel channel = new NotificationChannel("shim", "Shim", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        PendingIntent open = PendingIntent.getActivity(
                this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification note = new Notification.Builder(this, "shim")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("OpenBridge shim")
                .setContentText("Listening on the data layer")
                .setContentIntent(open)
                .build();
        startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);

        adapter = getSystemService(BluetoothManager.class).getAdapter();
        if (adapter == null) {
            status = "No Bluetooth adapter";
            return START_NOT_STICKY;
        }
        if (!adapter.isEnabled()) adapter.enable();
        synchronized (ShimService.class) {
            if (running) return START_NOT_STICKY;
            running = true;
        }
        int port = intent.getIntExtra(PORT, 8701);
        String name = intent.getStringExtra(NAME);
        String address = intent.getStringExtra(ADDRESS);
        if (name != null) adapter.setName(name);
        status = "Waiting for a link. Port " + port + ".";
        Log.i("ObShim", "Listening for the phone on port " + port);
        if (address != null) pair(address);
        listen(port);
        advertise(true);
        return START_NOT_STICKY;
    }

    private void pair(String address) {
        try {
            BluetoothDevice phone = adapter.getRemoteDevice(address);
            Log.i("ObShim", "Pairing with " + address + ", state " + phone.getBondState());
            if (phone.getBondState() != BluetoothDevice.BOND_BONDED) phone.createBond();
        } catch (IllegalArgumentException e) {
            status = address + " is not a Bluetooth address";
            Log.e("ObShim", status);
        }
    }

    /** As the watch: an advert with its name while no phone is linked, and none during a link. */
    private void advertise(boolean on) {
        BluetoothLeAdvertiser advertiser = adapter.getBluetoothLeAdvertiser();
        if (advertiser == null) {
            Log.e("ObShim", "This emulator cannot advertise");
            return;
        }
        advertiser.stopAdvertising(advertising);
        if (!on) {
            Log.i("ObShim", "No more advertising");
            return;
        }
        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED).setConnectable(true).build();
        AdvertiseData data = new AdvertiseData.Builder().addManufacturerData(0x0075, ADVERT).build();
        AdvertiseData response = new AdvertiseData.Builder().setIncludeDeviceName(true).build();
        advertiser.startAdvertising(settings, data, response, advertising);
    }

    private void listen(int port) {
        Thread thread = new Thread(() -> {
            try {
                BluetoothServerSocket server = adapter.listenUsingRfcommWithServiceRecord(
                        "OpenBridge data layer", UUID.fromString(DATA_LAYER));
                while (true) {
                    BluetoothSocket socket = server.accept();
                    new Thread(() -> pipe(socket, port)).start();
                }
            } catch (IOException e) {
                status = "The listener ended: " + e.getMessage();
                Log.e("ObShim", "The listener ended", e);
            }
        }, "shim-listen");
        thread.start();
    }

    private void pipe(BluetoothSocket socket, int port) {
        String phone = socket.getRemoteDevice().getAddress();
        Socket tcp = new Socket();
        boolean linked = false;
        try {
            tcp.connect(new InetSocketAddress("127.0.0.1", port), 10_000);
            linked = true;
            tcp.setTcpNoDelay(true);
            synchronized (ShimService.class) {
                links++;
            }
            status = phone + " is linked. " + links + " link(s).";
            advertise(false);
            Log.i("ObShim", phone + " is linked to the fake watch on port " + port);
            Thread up = copy(phone, "phone to watch", socket.getInputStream(), tcp.getOutputStream(), socket, tcp);
            Thread down = copy(phone, "watch to phone", tcp.getInputStream(), socket.getOutputStream(), socket, tcp);
            join(up);
            join(down);
        } catch (IOException e) {
            Log.i("ObShim", phone + ": " + e.getMessage());
        } finally {
            close(socket);
            close(tcp);
            synchronized (ShimService.class) {
                if (linked) links--;
            }
            if (linked) advertise(true);
            status = phone + " unlinked. " + links + " link(s).";
            Log.i("ObShim", phone + " unlinked");
        }
    }

    /** Copies one way until an error or an end, then closes both sockets, so the other way ends too. */
    private Thread copy(String phone, String way, InputStream in, OutputStream out, Closeable bluetooth, Closeable tcp) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[65536];
            try {
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                    out.flush();
                }
                Log.i("ObShim", phone + ", " + way + ": the stream ended");
            } catch (IOException e) {
                Log.i("ObShim", phone + ", " + way + ": " + e.getMessage());
            }
            close(bluetooth);
            close(tcp);
        }, "shim-" + way.replace(' ', '-'));
        thread.start();
        return thread;
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void close(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }
}
