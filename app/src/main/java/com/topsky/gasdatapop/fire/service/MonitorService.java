package com.topsky.gasdatapop.fire.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;

import com.tencent.mmkv.MMKV;
import com.topsky.gasdatapop.R;
import com.topsky.gasdatapop.fire.FireEyeClient;
import com.topsky.gasdatapop.fire.FirePoint;
import com.topsky.gasdatapop.fire.FirePointForwarder;
import com.topsky.gasdatapop.ui.MainActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 前台服务：持有 FireEyeClient 与 SDK 调用线程，配合 PARTIAL_WAKE_LOCK
 * 保证锁屏后报警回调仍能及时送达；Activity 通过 Binder 与其交互。
 */
public class MonitorService extends Service implements FireEyeClient.Listener {

    private static final String TAG = "MonitorService";
    private static final String CHANNEL_ID = "fire_eye_monitor";
    private static final int NOTIFICATION_ID = 1001;

    private static final String KEY_IP = "ip";
    private static final String KEY_PORT = "port";
    private static final String KEY_USER = "user";
    private static final String KEY_PASSWORD = "password";
    private static final String KEY_AUTO_CONNECT = "auto_connect";

    /**
     * 转发串口与波特率
     */
    private static final String SERIAL_DEVICE = "/dev/ttyHS1";
    private static final String SERIAL_BAUD = "921600";
    /**
     * UI 未绑定期间最多缓存的日志条数
     */
    private static final int MAX_PENDING_LOGS = 50;

    public interface ResultCallback {
        void onResult(String result);
    }

    public class LocalBinder extends Binder {
        public MonitorService getService() {
            return MonitorService.this;
        }
    }

    private final LocalBinder binder = new LocalBinder();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private FireEyeClient client;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private MMKV kv;
    private FirePointForwarder serialForwarder;
    private volatile FireEyeClient.Listener uiListener;
    private volatile FireEyeClient.ConnectionState state = FireEyeClient.ConnectionState.DISCONNECTED;
    private volatile String statusText = "正在初始化 SDK";
    private volatile String initMessage = "";
    private boolean initLogShown;
    /**
     * 服务已销毁：销毁后禁止再贴通知，否则会残留一条无法取消的常驻通知
     */
    private volatile boolean destroyed;
    /**
     * UI 尚未绑定期间产生的日志，等 Activity 绑定时一次性补发
     */
    private final List<PendingLog> pendingLogs = Collections.synchronizedList(new ArrayList<PendingLog>());

    @Override
    public void onCreate() {
        super.onCreate();
        MMKV.initialize(this);
        kv = MMKV.defaultMMKV();
        createChannel();
        startForeground(NOTIFICATION_ID, buildNotification());
        acquireWakeLock();
        acquireWifiLock();
        client = new FireEyeClient(this);
        setupSerialForwarder();
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final String result = client.init(logDir());
                statusText = result;
                initMessage = result;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        onConnectionState(FireEyeClient.ConnectionState.DISCONNECTED, result);
                        // SDK 初始化文案进日志：UI 已绑定则直接推送，
                        // 未绑定则由 Activity 绑定时主动拉取（markInitLogShown 保证只写一次）
                        FireEyeClient.Listener listener = uiListener;
                        if (listener != null && markInitLogShown()) {
                            listener.onLog("SDK", initMessage);
                        }
                    }
                });
                autoReconnectIfNeeded();
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 被系统回收后按原参数自动恢复，保证锁屏/后台期间报警接收不中断
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 从最近任务划掉视为用户主动退出应用，此时才停止监测
        Log.i(TAG, "task removed, stop monitoring");
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        // 先彻底关掉通知，再做任何可能触发回调的清理：
        // cleanup() 会走到 disconnect() → onConnectionState()，若顺序反过来，
        // 排队的 updateNotification 会在 stopForeground 之后重新贴出一条残留通知
        destroyed = true;
        mainHandler.removeCallbacksAndMessages(null);
        removeNotification();

        // 只有用户主动退出（返回键 / 划掉最近任务）才会走到这里，
        // 此时清掉自动重连标记，避免下次启动在用户不知情的情况下自动连设备
        if (kv != null) {
            kv.encode(KEY_AUTO_CONNECT, false);
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                if (client != null) {
                    client.cleanup();
                }
            }
        });
        executor.shutdown();
        try {
            executor.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 串口放在最后关闭：保证已排队的火点数据先写完再释放硬件
        if (serialForwarder != null) {
            serialForwarder.close();
        }
        releaseWakeLock();
        releaseWifiLock();
        super.onDestroy();
    }

    private void removeNotification() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(NOTIFICATION_ID);
        }
    }

    public void setUiListener(FireEyeClient.Listener listener) {
        this.uiListener = listener;
    }

    public FireEyeClient.ConnectionState getState() {
        return state;
    }

    public String getStatusText() {
        return statusText;
    }

    public String getInitMessage() {
        return initMessage;
    }

    /**
     * SDK 初始化文案只往日志里写一次：Activity 重建后重新绑定时返回 false，避免重复刷屏
     */
    public synchronized boolean markInitLogShown() {
        if (initLogShown) {
            return false;
        }
        initLogShown = true;
        return true;
    }

    public boolean isConnected() {
        return state == FireEyeClient.ConnectionState.CONNECTED;
    }

    public void connect(final String ip, final int port, final String user,
                        final String password, final ResultCallback callback) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final String result = client.connect(ip, port, user, password);
                boolean ok = result.startsWith("已连接");
                if (kv != null) {
                    kv.encode(KEY_AUTO_CONNECT, ok);
                }
                deliver(result, callback);
            }
        });
    }

    public void disconnect(final ResultCallback callback) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final String result = client.disconnect();
                if (kv != null) {
                    kv.encode(KEY_AUTO_CONNECT, false);
                }
                deliver(result, callback);
            }
        });
    }

    public void queryConfig(final int channel, final ResultCallback callback) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                final String result = client.queryFireDetectionConfig(channel);
                deliver(result, callback);
            }
        });
    }

    public boolean forward(FirePoint point) {
        return client != null && client.forward(point);
    }

    private void deliver(final String result, final ResultCallback callback) {
        if (callback == null) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                callback.onResult(result);
            }
        });
    }

    @Override
    public void onFirePoint(final FirePoint point) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                FireEyeClient.Listener listener = uiListener;
                if (listener != null) {
                    listener.onFirePoint(point);
                }
            }
        });
    }

    @Override
    public void onOtherAlarm(final int command, final int length) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                FireEyeClient.Listener listener = uiListener;
                if (listener != null) {
                    listener.onOtherAlarm(command, length);
                }
            }
        });
    }

    @Override
    public void onConnectionState(final FireEyeClient.ConnectionState newState, final String detail) {
        if (destroyed) {
            return;
        }
        state = newState;
        statusText = detail;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                updateNotification();
                FireEyeClient.Listener listener = uiListener;
                if (listener != null) {
                    listener.onConnectionState(newState, detail);
                }
            }
        });
    }

    private String logDir() {
        return getExternalFilesDir(null) + "/sdklog";
    }

    /**
     * 建立串口转发通道：串口是独立于相机的硬件链路，服务一启动就打开，
     * 保证后台/锁屏期间火点数据照常往单片机发。
     */
    private void setupSerialForwarder() {
        FirePointForwarder.SerialPortForwarder forwarder =
                new FirePointForwarder.SerialPortForwarder(this, SERIAL_DEVICE, SERIAL_BAUD,
                        new FirePointForwarder.LogSink() {
                            @Override
                            public void log(String tag, String message) {
                                pushLog(tag, message);
                            }
                        });
        forwarder.open();
        serialForwarder = forwarder;
        client.setForwarder(forwarder);
    }

    /**
     * 日志先进主线程队列；UI 未绑定时缓存，绑定时由 Activity 拉取补发
     */
    private void pushLog(final String tag, final String message) {
        if (destroyed) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                FireEyeClient.Listener listener = uiListener;
                if (listener != null) {
                    listener.onLog(tag, message);
                    return;
                }
                synchronized (pendingLogs) {
                    if (pendingLogs.size() >= MAX_PENDING_LOGS) {
                        pendingLogs.remove(0);
                    }
                    pendingLogs.add(new PendingLog(tag, message));
                }
            }
        });
    }

    /**
     * Activity 绑定后取走缓存的日志
     */
    public List<PendingLog> drainPendingLogs() {
        synchronized (pendingLogs) {
            List<PendingLog> copy = new ArrayList<>(pendingLogs);
            pendingLogs.clear();
            return copy;
        }
    }

    public static class PendingLog {
        public final String tag;
        public final String message;

        PendingLog(String tag, String message) {
            this.tag = tag;
            this.message = message;
        }
    }

    private void autoReconnectIfNeeded() {
        if (kv == null || !kv.decodeBool(KEY_AUTO_CONNECT, false)) {
            return;
        }
        String ip = kv.decodeString(KEY_IP, "");
        int port = kv.decodeInt(KEY_PORT, 8000);
        String user = kv.decodeString(KEY_USER, "");
        String password = kv.decodeString(KEY_PASSWORD, "");
        if (ip.isEmpty()) {
            kv.encode(KEY_AUTO_CONNECT, false);
            return;
        }
        Log.i(TAG, "auto reconnect to " + ip + ":" + port);
        final String result = client.connect(ip, port, user, password);
        if (!result.startsWith("已连接")) {
            kv.encode(KEY_AUTO_CONNECT, false);
        }
        statusText = result;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                onConnectionState(client.getState(), result);
            }
        });
    }

    private void acquireWakeLock() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) {
            return;
        }
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FireEyeMonitor:monitor");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
    }

    private void acquireWifiLock() {
        WifiManager wm = (WifiManager) getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            return;
        }
        try {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "FireEyeMonitor:wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        } catch (Throwable t) {
            Log.e(TAG, "acquire wifi lock failed", t);
            wifiLock = null;
        }
    }

    private void releaseWifiLock() {
        if (wifiLock != null && wifiLock.isHeld()) {
            try {
                wifiLock.release();
            } catch (Throwable t) {
                Log.e(TAG, "release wifi lock failed", t);
            }
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Throwable t) {
                Log.e(TAG, "release wake lock failed", t);
            }
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "火点监测", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("保持火点报警接收在后台运行");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return builder
                .setSmallIcon(R.mipmap.ic_logo)
                .setContentTitle("火点监测")
                .setContentText(statusText)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent)
                .build();
    }

    private void updateNotification() {
        if (destroyed) {
            return;
        }
        NotificationManager manager =
                (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification());
        }
    }
}