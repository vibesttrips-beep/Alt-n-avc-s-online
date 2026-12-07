package com.altinavcisi.oyun;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Klasik Bluetooth (RFCOMM) ile telefonlar arası bağlantı. İnternet gerekmez.
 *
 * Bir telefon oda kurar (sunucu), diğerleri (en çok 3) ona bağlanır. Mesajlar satır satır JSON metnidir.
 * Sayfa tarafı window.__bt.on(olay, ...) ile haber alır:
 *   conn(id, ad), msg(id, metin), disc(id), device(adres, ad), scanDone(), state(metin), error(metin)
 * Sunucuda id 1..3 bağlanan telefonlardır; istemcide id 0 oda kuran telefondur.
 */
public class BtBridge {

    static final int REQ_PERMS = 41, REQ_ENABLE = 42, REQ_DISCOVERABLE = 43;
    private static final UUID GAME_UUID = UUID.fromString("5f3b8a2e-6c1d-4f7a-9e21-a1b2c3d4e5f6");
    private static final String SERVICE = "AltinAvcisi";
    private static final int MAX_GUESTS = 3;

    private final Activity act;
    private final WebView web;
    private final BluetoothAdapter adapter;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<Integer, Conn> conns = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);

    private volatile BluetoothServerSocket server;
    private Runnable pendingAfterPerms, pendingAfterEnable;
    private BroadcastReceiver scanReceiver;

    BtBridge(Activity act, WebView web) {
        this.act = act;
        this.web = web;
        BluetoothManager bm = (BluetoothManager) act.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : null;
    }

    // ---------------- Sayfanın çağırdığı yöntemler ----------------

    @JavascriptInterface
    public boolean available() {
        return adapter != null;
    }

    @JavascriptInterface
    public String name() {
        try {
            String n = adapter != null ? adapter.getName() : null;
            return n != null ? n : "";
        } catch (SecurityException e) {
            return "";
        }
    }

    @JavascriptInterface
    public void host() {
        ui.post(() -> withBluetooth(this::doHost));
    }

    @JavascriptInterface
    public void scan() {
        ui.post(() -> withBluetooth(this::doScan));
    }

    @JavascriptInterface
    public void join(String address) {
        ui.post(() -> withBluetooth(() -> doJoin(address)));
    }

    /** id < 0 ise herkese gönderir. */
    @JavascriptInterface
    public void send(int id, String text) {
        byte[] data = (text.replace("\n", " ") + "\n").getBytes(StandardCharsets.UTF_8);
        if (id < 0) {
            for (Conn c : conns.values()) c.queue(data);
        } else {
            Conn c = conns.get(id);
            if (c != null) c.queue(data);
        }
    }

    @JavascriptInterface
    public void stop() {
        closeAll();
    }

    // ---------------- İzinler ve Bluetooth'u açma ----------------

    private void withBluetooth(Runnable action) {
        if (adapter == null) {
            emit("error", "Bu cihazda Bluetooth yok.");
            return;
        }
        List<String> missing = new ArrayList<>();
        String[] needed;
        if (Build.VERSION.SDK_INT >= 31) {
            needed = new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE};
        } else {
            needed = new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        }
        for (String p : needed) {
            if (act.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        if (!missing.isEmpty()) {
            pendingAfterPerms = action;
            act.requestPermissions(missing.toArray(new String[0]), REQ_PERMS);
            return;
        }
        ensureEnabled(action);
    }

    void onPermissionResult(boolean granted) {
        Runnable r = pendingAfterPerms;
        pendingAfterPerms = null;
        if (granted && r != null) ensureEnabled(r);
        else emit("error", "Bluetooth izni verilmedi. Ayarlar > Uygulamalar > Altın Avcısı > İzinler bölümünden açabilirsin.");
    }

    private void ensureEnabled(Runnable action) {
        try {
            if (!adapter.isEnabled()) {
                pendingAfterEnable = action;
                act.startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE);
                return;
            }
        } catch (SecurityException e) {
            emit("error", "Bluetooth izni eksik.");
            return;
        }
        action.run();
    }

    void onActivityResult(int requestCode, int resultCode) {
        if (requestCode == REQ_ENABLE) {
            Runnable r = pendingAfterEnable;
            pendingAfterEnable = null;
            if (resultCode == Activity.RESULT_OK && r != null) r.run();
            else emit("error", "Bluetooth açılmadı.");
        } else if (requestCode == REQ_DISCOVERABLE) {
            if (resultCode == Activity.RESULT_CANCELED) {
                emit("state", "Görünür olma reddedildi. Daha önce eşleşmiş telefonlar yine de katılabilir.");
            } else {
                emit("state", "Oda açık. Diğer telefonlar 5 dakika boyunca bu telefonu bulabilir.");
            }
        }
    }

    // ---------------- Oda kurma (sunucu) ----------------

    private void doHost() {
        closeAll();
        try {
            server = adapter.listenUsingInsecureRfcommWithServiceRecord(SERVICE, GAME_UUID);
        } catch (IOException | SecurityException e) {
            emit("error", "Oda kurulamadı: " + e.getMessage());
            return;
        }
        final BluetoothServerSocket srv = server;
        Thread t = new Thread(() -> {
            while (server == srv) {
                try {
                    BluetoothSocket s = srv.accept();
                    if (conns.size() >= MAX_GUESTS) {
                        try { s.close(); } catch (IOException ignored) { }
                        continue;
                    }
                    startConn(nextId.getAndIncrement(), s);
                } catch (IOException e) {
                    break;
                }
            }
        }, "bt-accept");
        t.start();
        try {
            Intent i = new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE);
            i.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300);
            act.startActivityForResult(i, REQ_DISCOVERABLE);
        } catch (Exception e) {
            emit("state", "Oda açık.");
        }
    }

    // ---------------- Tarama ----------------

    private void doScan() {
        try {
            Set<BluetoothDevice> paired = adapter.getBondedDevices();
            if (paired != null) for (BluetoothDevice d : paired) emitDevice(d);
            if (scanReceiver == null) {
                scanReceiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent intent) {
                        String a = intent.getAction();
                        if (BluetoothDevice.ACTION_FOUND.equals(a)) {
                            @SuppressWarnings("deprecation")
                            BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                            if (d != null) emitDevice(d);
                        } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(a)) {
                            emit("scanDone");
                        }
                    }
                };
                IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
                f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
                if (Build.VERSION.SDK_INT >= 33) act.registerReceiver(scanReceiver, f, Context.RECEIVER_EXPORTED);
                else act.registerReceiver(scanReceiver, f);
            }
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
            if (!adapter.startDiscovery()) {
                emit("error", "Tarama başlatılamadı. Android 11 ve öncesinde Konum'un açık olması gerekir.");
                emit("scanDone");
            }
        } catch (SecurityException e) {
            emit("error", "Bluetooth tarama izni eksik.");
            emit("scanDone");
        }
    }

    private void emitDevice(BluetoothDevice d) {
        String n;
        try { n = d.getName(); } catch (SecurityException e) { n = null; }
        emit("device", d.getAddress(), n != null ? n : d.getAddress());
    }

    // ---------------- Katılma (istemci) ----------------

    private void doJoin(String address) {
        closeAll();
        new Thread(() -> {
            try {
                if (adapter.isDiscovering()) adapter.cancelDiscovery();
                BluetoothDevice d = adapter.getRemoteDevice(address);
                BluetoothSocket s;
                try {
                    s = d.createInsecureRfcommSocketToServiceRecord(GAME_UUID);
                    s.connect();
                } catch (IOException first) {
                    s = d.createRfcommSocketToServiceRecord(GAME_UUID);
                    s.connect();
                }
                startConn(0, s);
            } catch (IOException | SecurityException | IllegalArgumentException e) {
                emit("error", "Bağlanılamadı. Diğer telefonda \"Bluetooth: oda kur\" açık mı?");
            }
        }, "bt-join").start();
    }

    // ---------------- Bağlantılar ----------------

    private void startConn(int id, BluetoothSocket socket) {
        Conn c = new Conn(id, socket);
        conns.put(id, c);
        String n;
        try { n = socket.getRemoteDevice().getName(); } catch (SecurityException e) { n = null; }
        emit("conn", id, n != null ? n : "");
        c.start();
    }

    private void closeAll() {
        BluetoothServerSocket s = server;
        server = null;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
        for (Conn c : conns.values()) c.close(false);
        conns.clear();
        try { if (adapter != null && adapter.isDiscovering()) adapter.cancelDiscovery(); } catch (SecurityException ignored) { }
    }

    private class Conn {
        final int id;
        final BluetoothSocket socket;
        final LinkedBlockingQueue<byte[]> out = new LinkedBlockingQueue<>(400);
        volatile boolean open = true;

        Conn(int id, BluetoothSocket socket) {
            this.id = id;
            this.socket = socket;
        }

        void queue(byte[] b) {
            if (open && !out.offer(b)) { out.poll(); out.offer(b); }
        }

        void start() {
            new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8), 16384)) {
                    String line;
                    while (open && (line = r.readLine()) != null) emit("msg", id, line);
                } catch (IOException ignored) {
                }
                close(true);
            }, "bt-read-" + id).start();
            new Thread(() -> {
                try {
                    OutputStream os = socket.getOutputStream();
                    while (open) {
                        byte[] b = out.take();
                        if (b.length == 0) break;
                        os.write(b);
                        os.flush();
                    }
                } catch (IOException | InterruptedException ignored) {
                }
                close(true);
            }, "bt-write-" + id).start();
        }

        void close(boolean notify) {
            if (!open) return;
            open = false;
            out.clear();
            out.offer(new byte[0]);
            try { socket.close(); } catch (IOException ignored) { }
            if (conns.remove(id) != null && notify) emit("disc", id);
        }
    }

    // ---------------- Sayfaya haber verme ----------------

    private void emit(String event, Object... args) {
        StringBuilder js = new StringBuilder("window.__bt&&window.__bt.on(").append(JSONObject.quote(event));
        for (Object a : args) {
            js.append(',');
            if (a instanceof Number) js.append(a);
            else js.append(JSONObject.quote(String.valueOf(a)));
        }
        js.append(')');
        final String code = js.toString();
        ui.post(() -> web.evaluateJavascript(code, null));
    }
}
