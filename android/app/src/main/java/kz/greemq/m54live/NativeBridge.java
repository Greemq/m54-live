package kz.greemq.m54live;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Мост между страницей и Android. Страница обращается к нему через native-shim.js, который
 * подменяет WebUSB и таймеры, поэтому index.html работает без изменений.
 *
 * Ответы уходят в страницу вызовом window.__m54r(id, ok, json).
 */
public class NativeBridge {
    private static final String TAG = "M54Native";
    private static final String ACTION_PERMISSION = "kz.greemq.m54live.USB_PERMISSION";
    private static final int FTDI_VID = 0x0403;

    /** Открытое устройство. Блокировки не дают закрыть соединение посреди обмена. */
    private static final class Dev {
        final UsbDevice device;
        UsbDeviceConnection conn;
        final List<UsbInterface> claimed = new ArrayList<>();
        final ReentrantLock inLock = new ReentrantLock();
        final ReentrantLock outLock = new ReentrantLock();
        volatile boolean closed;

        Dev(UsbDevice device) {
            this.device = device;
        }
    }

    private static final class BridgeError extends Exception {
        final String name;

        BridgeError(String name, String message) {
            super(message);
            this.name = name;
        }
    }

    private final MainActivity activity;
    private final WebView web;
    private final UsbManager usb;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService ioIn = Executors.newSingleThreadExecutor();
    private final ExecutorService ioOut = Executors.newSingleThreadExecutor();
    private final ExecutorService misc = Executors.newCachedThreadPool();
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor();
    private final Map<Integer, ScheduledFuture<?>> timerMap = new ConcurrentHashMap<>();
    private final Map<String, Dev> open = new ConcurrentHashMap<>();
    private final Map<String, List<Runnable>> permissionWaiters = new ConcurrentHashMap<>();
    private volatile boolean destroyed;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (ACTION_PERMISSION.equals(action)) {
                // Имя устройства берём из запроса: на части прошивок в ответе его нет.
                String name = d != null ? d.getDeviceName() : null;
                List<Runnable> all = new ArrayList<>();
                if (name != null) {
                    List<Runnable> w = permissionWaiters.remove(name);
                    if (w != null) all.addAll(w);
                } else {
                    for (String k : new ArrayList<>(permissionWaiters.keySet())) {
                        List<Runnable> w = permissionWaiters.remove(k);
                        if (w != null) all.addAll(w);
                    }
                }
                for (Runnable r : all) misc.execute(r);
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                if (d != null) onAttached(d);
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                if (d != null) onDetached(d);
            }
        }
    };

    NativeBridge(MainActivity activity, WebView web) {
        this.activity = activity;
        this.web = web;
        this.usb = (UsbManager) activity.getSystemService(Context.USB_SERVICE);
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PERMISSION);
        f.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        f.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
        else activity.registerReceiver(receiver, f);
    }

    void destroy() {
        destroyed = true;
        try {
            activity.unregisterReceiver(receiver);
        } catch (RuntimeException ignored) {
        }
        for (String id : new ArrayList<>(open.keySet())) closeDevice(id);
        timers.shutdownNow();
        ioIn.shutdownNow();
        ioOut.shutdownNow();
        misc.shutdownNow();
    }

    boolean hasOpenDevice() {
        return !open.isEmpty();
    }

    /** Кабель подключили (в том числе когда Android открыл приложение по этому событию). */
    void onAttached(UsbDevice d) {
        try {
            emit("connect", describe(d));
        } catch (JSONException e) {
            Log.w(TAG, "attach", e);
        }
    }

    private void onDetached(UsbDevice d) {
        String id = d.getDeviceName();
        JSONObject desc = null;
        try {
            desc = describe(d);
        } catch (JSONException ignored) {
        }
        closeDevice(id);
        if (desc != null) emit("disconnect", desc);
    }

    // ===== вызовы из страницы

    @JavascriptInterface
    public void call(final int id, final String method, final String argsJson) {
        ExecutorService ex = "in".equals(method) ? ioIn : "out".equals(method) ? ioOut : misc;
        try {
            ex.execute(() -> {
                try {
                    JSONObject a = argsJson == null || argsJson.isEmpty() ? new JSONObject() : new JSONObject(argsJson);
                    Object r = dispatch(method, a);
                    reply(id, true, r == null ? "null" : r.toString());
                } catch (BridgeError e) {
                    reply(id, false, errorJson(e.name, e.getMessage()));
                } catch (Exception e) {
                    reply(id, false, errorJson("NetworkError", String.valueOf(e.getMessage())));
                }
            });
        } catch (RuntimeException e) {
            reply(id, false, errorJson("InvalidStateError", "приложение закрывается"));
        }
    }

    /** Таймер на стороне Android: браузер замедляет свои таймеры, когда окно не на экране. */
    @JavascriptInterface
    public void timer(final int id, int ms) {
        if (destroyed) return;
        try {
            ScheduledFuture<?> f = timers.schedule(() -> {
                timerMap.remove(id);
                js("window.__m54t&&window.__m54t(" + id + ")");
            }, Math.max(0, ms), TimeUnit.MILLISECONDS);
            timerMap.put(id, f);
        } catch (RuntimeException ignored) {
        }
    }

    @JavascriptInterface
    public void clearTimer(int id) {
        ScheduledFuture<?> f = timerMap.remove(id);
        if (f != null) f.cancel(false);
    }

    @JavascriptInterface
    public void keepScreen(final boolean on) {
        main.post(() -> {
            if (on) activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    @JavascriptInterface
    public void copy(final String text) {
        main.post(() -> {
            ClipboardManager cm = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("M54 Live", text));
        });
    }

    @JavascriptInterface
    public String info() {
        try {
            android.content.pm.PackageInfo pi = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            return new JSONObject()
                    .put("app", true)
                    .put("version", pi.versionName)
                    .put("code", pi.versionCode)
                    .put("sdk", Build.VERSION.SDK_INT)
                    .toString();
        } catch (Exception e) {
            return "{\"app\":true}";
        }
    }

    /** Сохранение файла, который страница отдаёт на скачивание (CSV лога, отчёт). */
    @JavascriptInterface
    public void saveFile(final String name, final String mime, final String base64) {
        misc.execute(() -> {
            String where;
            try {
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                String safe = name == null || name.isEmpty() ? "m54_file" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/M54Live");
                    Uri uri = activity.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (uri == null) throw new java.io.IOException("нет доступа к папке загрузок");
                    try (OutputStream os = activity.getContentResolver().openOutputStream(uri)) {
                        if (os == null) throw new java.io.IOException("не удалось открыть файл");
                        os.write(data);
                    }
                    where = "Загрузки/M54Live/" + safe;
                } else {
                    File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    if (dir == null) dir = activity.getFilesDir();
                    File f = new File(dir, safe);
                    try (FileOutputStream os = new FileOutputStream(f)) {
                        os.write(data);
                    }
                    where = f.getAbsolutePath();
                }
            } catch (Exception e) {
                where = null;
                Log.w(TAG, "saveFile", e);
            }
            final String text = where != null ? "Сохранено: " + where : "Не удалось сохранить файл";
            main.post(() -> Toast.makeText(activity, text, Toast.LENGTH_LONG).show());
        });
    }

    // ===== USB

    private Object dispatch(String method, JSONObject a) throws Exception {
        switch (method) {
            case "list": {
                JSONArray out = new JSONArray();
                for (UsbDevice d : usb.getDeviceList().values()) {
                    if (isHub(d) || !usb.hasPermission(d)) continue;
                    out.put(describe(d));
                }
                return out;
            }
            case "request":
                return describe(requestDevice(a.optJSONArray("filters")));
            case "open":
                openDevice(a.getString("id"));
                return null;
            case "close":
                closeDevice(a.getString("id"));
                return null;
            case "claim": {
                Dev dev = dev(a.getString("id"));
                int n = a.getInt("iface");
                for (int i = 0; i < dev.device.getInterfaceCount(); i++) {
                    UsbInterface it = dev.device.getInterface(i);
                    if (it.getId() != n) continue;
                    if (!dev.conn.claimInterface(it, true)) throw new BridgeError("NetworkError", "интерфейс занят");
                    dev.claimed.add(it);
                    return null;
                }
                throw new BridgeError("NotFoundError", "нет интерфейса " + n);
            }
            case "ctrlOut": {
                Dev dev = dev(a.getString("id"));
                byte[] data = unhex(a.optString("d", ""));
                dev.outLock.lock();
                try {
                    if (dev.closed) throw new BridgeError("NetworkError", "устройство закрыто");
                    int n = dev.conn.controlTransfer(a.getInt("rt"), a.getInt("req"), a.getInt("val"), a.getInt("idx"),
                            data.length == 0 ? null : data, data.length, 1000);
                    if (n < 0) throw new BridgeError("NetworkError", "управляющая передача не прошла");
                    return new JSONObject().put("n", n);
                } finally {
                    dev.outLock.unlock();
                }
            }
            case "ctrlIn": {
                Dev dev = dev(a.getString("id"));
                byte[] buf = new byte[Math.max(0, Math.min(a.getInt("len"), 4096))];
                dev.outLock.lock();
                try {
                    if (dev.closed) throw new BridgeError("NetworkError", "устройство закрыто");
                    int n = dev.conn.controlTransfer(a.getInt("rt"), a.getInt("req"), a.getInt("val"), a.getInt("idx"),
                            buf, buf.length, 1000);
                    if (n < 0) throw new BridgeError("NetworkError", "управляющая передача не прошла");
                    return new JSONObject().put("d", hex(buf, n));
                } finally {
                    dev.outLock.unlock();
                }
            }
            case "in":
                return new JSONObject().put("d", transferIn(dev(a.getString("id")), a.getInt("ep"), a.getInt("len")));
            case "out": {
                Dev dev = dev(a.getString("id"));
                byte[] data = unhex(a.optString("d", ""));
                UsbEndpoint ep = endpoint(dev, a.getInt("ep"), UsbConstants.USB_DIR_OUT);
                dev.outLock.lock();
                try {
                    int off = 0;
                    while (off < data.length) {
                        if (dev.closed) throw new BridgeError("NetworkError", "устройство закрыто");
                        int n = dev.conn.bulkTransfer(ep, data, off, data.length - off, 1000);
                        if (n <= 0) throw new BridgeError("NetworkError", "запись в USB не прошла");
                        off += n;
                    }
                    return new JSONObject().put("n", off);
                } finally {
                    dev.outLock.unlock();
                }
            }
            default:
                throw new BridgeError("NotSupportedError", "неизвестный вызов " + method);
        }
    }

    /**
     * Чтение из USB. WebUSB ждёт данные без ограничения по времени; здесь ждём до 250 мс и возвращаем
     * то, что есть, чтобы страница не зависала на закрытом устройстве. У FTDI пакеты из одних двух
     * байтов статуса приходят каждые пару миллисекунд, их пропускаем, чтобы не гонять мост впустую.
     */
    private String transferIn(Dev dev, int epNum, int len) throws Exception {
        UsbEndpoint ep = endpoint(dev, epNum, UsbConstants.USB_DIR_IN);
        byte[] buf = new byte[Math.max(64, Math.min(len, 16384))];
        boolean ftdi = dev.device.getVendorId() == FTDI_VID;
        long start = SystemClock.elapsedRealtime();
        int last = 0;
        while (true) {
            dev.inLock.lock();
            int n;
            try {
                if (dev.closed) throw new BridgeError("NetworkError", "устройство закрыто");
                n = dev.conn.bulkTransfer(ep, buf, buf.length, 50);
            } finally {
                dev.inLock.unlock();
            }
            if (n > (ftdi ? 2 : 0)) return hex(buf, n);
            if (n > 0) last = n;
            if (SystemClock.elapsedRealtime() - start >= 250) return hex(buf, n > 0 ? n : last);
        }
    }

    private UsbDevice requestDevice(JSONArray filters) throws Exception {
        UsbDevice pick = null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (isHub(d) || !matches(d, filters)) continue;
            if (pick == null || (d.getVendorId() == FTDI_VID && pick.getVendorId() != FTDI_VID)) pick = d;
        }
        if (pick == null) throw new BridgeError("NotFoundError", "кабель не найден");
        if (!usb.hasPermission(pick)) {
            final Object lock = new Object();
            final boolean[] done = {false};
            String name = pick.getDeviceName();
            List<Runnable> list = permissionWaiters.get(name);
            if (list == null) {
                list = new ArrayList<>();
                permissionWaiters.put(name, list);
            }
            list.add(() -> {
                synchronized (lock) {
                    done[0] = true;
                    lock.notifyAll();
                }
            });
            Intent intent = new Intent(ACTION_PERMISSION).setPackage(activity.getPackageName());
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            usb.requestPermission(pick, PendingIntent.getBroadcast(activity, 0, intent, flags));
            synchronized (lock) {
                long end = SystemClock.elapsedRealtime() + 60000;
                while (!done[0]) {
                    long left = end - SystemClock.elapsedRealtime();
                    if (left <= 0) break;
                    lock.wait(left);
                }
            }
            if (!usb.hasPermission(pick)) throw new BridgeError("SecurityError", "доступ к кабелю не разрешён");
        }
        return pick;
    }

    private void openDevice(String id) throws Exception {
        if (open.containsKey(id)) return;
        UsbDevice d = usb.getDeviceList().get(id);
        if (d == null) throw new BridgeError("NotFoundError", "кабель отключён");
        if (!usb.hasPermission(d)) throw new BridgeError("SecurityError", "нет доступа к кабелю");
        UsbDeviceConnection c = usb.openDevice(d);
        if (c == null) throw new BridgeError("NetworkError", "не удалось открыть кабель");
        Dev dev = new Dev(d);
        dev.conn = c;
        open.put(id, dev);
        main.post(() -> KeepAliveService.start(activity));
    }

    private void closeDevice(String id) {
        Dev dev = open.remove(id);
        if (dev == null) return;
        dev.closed = true;
        dev.inLock.lock();
        dev.outLock.lock();
        try {
            for (UsbInterface it : dev.claimed) {
                try {
                    dev.conn.releaseInterface(it);
                } catch (RuntimeException ignored) {
                }
            }
            try {
                dev.conn.close();
            } catch (RuntimeException ignored) {
            }
        } finally {
            dev.outLock.unlock();
            dev.inLock.unlock();
        }
        main.post(activity::onDevicesChanged);
    }

    private Dev dev(String id) throws BridgeError {
        Dev d = open.get(id);
        if (d == null || d.closed) throw new BridgeError("InvalidStateError", "устройство не открыто");
        return d;
    }

    private static UsbEndpoint endpoint(Dev dev, int number, int dir) throws BridgeError {
        List<UsbInterface> where = new ArrayList<>(dev.claimed);
        for (int i = 0; i < dev.device.getInterfaceCount(); i++) where.add(dev.device.getInterface(i));
        for (UsbInterface it : where) {
            for (int e = 0; e < it.getEndpointCount(); e++) {
                UsbEndpoint ep = it.getEndpoint(e);
                if (ep.getEndpointNumber() == number && ep.getDirection() == dir) return ep;
            }
        }
        throw new BridgeError("NotFoundError", "нет конечной точки " + number);
    }

    private static boolean isHub(UsbDevice d) {
        return d.getDeviceClass() == UsbConstants.USB_CLASS_HUB;
    }

    private static boolean matches(UsbDevice d, JSONArray filters) {
        if (filters == null || filters.length() == 0) return true;
        for (int i = 0; i < filters.length(); i++) {
            JSONObject f = filters.optJSONObject(i);
            if (f == null) continue;
            if (f.has("vendorId") && f.optInt("vendorId") != d.getVendorId()) continue;
            if (f.has("productId") && f.optInt("productId") != d.getProductId()) continue;
            return true;
        }
        return false;
    }

    /** Описание устройства в том виде, в каком его отдаёт WebUSB. */
    private JSONObject describe(UsbDevice d) throws JSONException {
        JSONArray ifaces = new JSONArray();
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            if (it.getAlternateSetting() != 0) continue;
            JSONArray eps = new JSONArray();
            for (int e = 0; e < it.getEndpointCount(); e++) {
                UsbEndpoint ep = it.getEndpoint(e);
                String type;
                switch (ep.getType()) {
                    case UsbConstants.USB_ENDPOINT_XFER_BULK:
                        type = "bulk";
                        break;
                    case UsbConstants.USB_ENDPOINT_XFER_INT:
                        type = "interrupt";
                        break;
                    case UsbConstants.USB_ENDPOINT_XFER_ISOC:
                        type = "isochronous";
                        break;
                    default:
                        type = "control";
                }
                eps.put(new JSONObject()
                        .put("endpointNumber", ep.getEndpointNumber())
                        .put("direction", ep.getDirection() == UsbConstants.USB_DIR_IN ? "in" : "out")
                        .put("type", type)
                        .put("packetSize", ep.getMaxPacketSize()));
            }
            ifaces.put(new JSONObject()
                    .put("interfaceNumber", it.getId())
                    .put("interfaceClass", it.getInterfaceClass())
                    .put("endpoints", eps));
        }
        String product = null;
        String maker = null;
        try {
            product = d.getProductName();
            maker = d.getManufacturerName();
        } catch (RuntimeException ignored) {
        }
        return new JSONObject()
                .put("id", d.getDeviceName())
                .put("vendorId", d.getVendorId())
                .put("productId", d.getProductId())
                .put("productName", product == null ? "" : product)
                .put("manufacturerName", maker == null ? "" : maker)
                .put("interfaces", ifaces);
    }

    // ===== доставка в страницу

    private void emit(String type, JSONObject device) {
        js("window.__m54usb&&window.__m54usb(" + JSONObject.quote(type) + "," + device + ")");
    }

    private void reply(int id, boolean ok, String json) {
        js("window.__m54r&&window.__m54r(" + id + "," + ok + "," + JSONObject.quote(json) + ")");
    }

    private void js(final String code) {
        main.post(() -> {
            if (destroyed) return;
            try {
                web.evaluateJavascript(code, null);
            } catch (RuntimeException e) {
                Log.w(TAG, "js", e);
            }
        });
    }

    private static String errorJson(String name, String message) {
        try {
            return new JSONObject().put("name", name).put("message", message).toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String hex(byte[] b, int n) {
        char[] c = new char[Math.max(0, n) * 2];
        for (int i = 0; i < n; i++) {
            c[i * 2] = HEX[(b[i] >> 4) & 15];
            c[i * 2 + 1] = HEX[b[i] & 15];
        }
        return new String(c);
    }

    private static byte[] unhex(String s) {
        int n = s.length() / 2;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return b;
    }
}
