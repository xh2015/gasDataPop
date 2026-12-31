package com.topsky.gasdatapop.ui;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.GestureDetector;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.blankj.utilcode.util.CollectionUtils;
import com.blankj.utilcode.util.LogUtils;
import com.hjq.permissions.XXPermissions;
import com.hjq.permissions.permission.PermissionLists;
import com.hjq.window.EasyWindow;
import com.hjq.window.EasyWindowManager;
import com.hjq.window.OnWindowViewClickListener;
import com.hjq.window.draggable.MovingWindowDraggableRule;
import com.tencent.mmkv.MMKV;
import com.topsky.gasdatapop.R;
import com.topsky.gasdatapop.base.BaseActivity;
import com.topsky.gasdatapop.bean.GasInfo;
import com.topsky.gasdatapop.constant.DefaultConstant;
import com.topsky.gasdatapop.databinding.ActivityMainBinding;
import com.topsky.gasdatapop.fire.FireEyeClient;
import com.topsky.gasdatapop.fire.FirePoint;
import com.topsky.gasdatapop.fire.service.MonitorService;
import com.topsky.gasdatapop.tcp.TcpClient;
import com.topsky.gasdatapop.tcp.TcpListener;
import com.topsky.gasdatapop.utils.HexUtils;
import com.topsky.gasdatapop.utils.ProtocolParser;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends BaseActivity<ActivityMainBinding> implements TcpListener, FireEyeClient.Listener {
    private static final String TAG = "MainActivity";
    private EasyWindow easyWindowGAS;

    @Override
    protected ActivityMainBinding initViewBinding(LayoutInflater inflater) {
        return ActivityMainBinding.inflate(inflater);
    }

    @Override
    protected void init() {
        // 添加标志保持屏幕常亮
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        checkPermission();
        initTcpClient();
        initFireEye();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleBootLaunch();
    }

    private void handleBootLaunch() {
        try {
            Intent intent = getIntent();
            if (intent != null && intent.getBooleanExtra("launched_from_boot", false)) {
                postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        moveTaskToBack(true);
                    }
                }, 500);
                LogUtils.i(TAG, "Launched from boot; moving to background.");
            }
        } catch (Exception e) {
            LogUtils.e(TAG, "handleBootLaunch error: " + e.getMessage(), e);
        }
    }

    private void checkPermission() {
        XXPermissions.with(this)
                .permission(PermissionLists.getSystemAlertWindowPermission())
                .request((grantedList, deniedList) -> {
                    if (CollectionUtils.isNotEmpty(grantedList)) {
                        initPop();
                    } else {
                        Toast.makeText(MainActivity.this, R.string.set_app_float_permission_tip, Toast.LENGTH_LONG).show();
                    }
                });
    }

    private void initPop() {
        // 传入 Activity 对象表示设置成局部的，不需要有悬浮窗权限
        // 传入 Application 对象表示设置成全局的，但需要有悬浮窗权限
        // noinspection unchecked
        easyWindowGAS = EasyWindow.with(this.getApplication())
                .setContentView(R.layout.pop_gas_data)
                .setWindowTag("gas")
                //.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
                // 设置成可拖拽的
                .setWindowDraggableRule(new MovingWindowDraggableRule())
                .setWindowLocationPercent(0.68f, 0.1f)
                .setOnClickListenerByView(R.id.iv_close, (OnWindowViewClickListener<ImageView>) (easyWindow, view) -> {
                    easyWindow.setVisibilityByView(R.id.iv_close, View.GONE);
                    easyWindow.setVisibilityByView(R.id.nested_scroll_view, View.GONE);
                }).setOnClickListenerByView(R.id.tvDeviceTitle, (OnWindowViewClickListener<TextView>) (easyWindow, view) -> {
                    easyWindow.setVisibilityByView(R.id.iv_close, View.VISIBLE);
                    easyWindow.setVisibilityByView(R.id.nested_scroll_view, View.VISIBLE);
                });
        easyWindowGAS.show();
    }

    //region 遥控器通信
    private TcpClient tcpClient;
    private static final String TCP_HOST = "192.168.144.159";
    private static final int TCP_PORT = 8899;
    private boolean isDeviceOnline = false;
    private final ProtocolParser protocolParser = new ProtocolParser(new ProtocolParser.OnFrameParsedListener() {
        @Override
        public void onRealtimeData(int address, List<GasInfo> gasInfoList) {
            updatePopupDeviceInfo(gasInfoList);
        }
    });

    private final byte[] cmdRealtime = ProtocolParser.buildReadRealtimeCmd(DefaultConstant.slaveAddress);
    private final Runnable cmdRunnable = new Runnable() {
        @Override
        public void run() {
            if (tcpClient != null) {
                tcpClient.send(cmdRealtime);
            }
            postDelayed(this, 1000);
        }
    };

    private void initTcpClient() {
        removeCallbacks(cmdRunnable);
        postDelayed(cmdRunnable, 1000);
        tcpClient = new TcpClient(TCP_HOST, TCP_PORT);
        tcpClient.setListener(this);
        tcpClient.connect();
    }

    @Override
    public void onConnected() {
        LogUtils.d(TAG, "onConnectSuccess");
        isDeviceOnline = true;
        changeDeviceStatus(true);
    }

    @Override
    public void onReConnect(String msg) {

    }

    @Override
    public void onDisconnected() {
        LogUtils.d(TAG, "onDisconnect");
        isDeviceOnline = false;
        changeDeviceStatus(false);
        protocolParser.reset();
    }

    @Override
    public void onReceived(byte[] data) {
        LogUtils.d(TAG, "接收到的数据:" + HexUtils.bytesToHex(data));
        if (!isDeviceOnline) {
            isDeviceOnline = true;
            changeDeviceStatus(true);
        }
        protocolParser.feed(data);
    }

    @Override
    public void onError(Exception e) {
        LogUtils.e(TAG, "onConnectFail:" + (e == null ? "" : e.getMessage()));
        isDeviceOnline = false;
        changeDeviceStatus(false);
    }
    //endregion

    //region 更新弹窗数据
    private void updatePopupDeviceInfo(List<GasInfo> gasBeanList) {
        if (gasBeanList == null || gasBeanList.isEmpty()) {
            return;
        }
        StringBuilder deviceInfo = new StringBuilder();
        for (GasInfo gasInfo : gasBeanList) {
            if (gasInfo == null) {
                continue;
            }
            //只需要温度、湿度、CO2、CO、H2S、CH4、CL2、NH3、O2、H2
            if (gasInfo.getType() == 1//甲烷
                    || gasInfo.getType() == 2//氧气
                    || gasInfo.getType() == 3//一氧化碳
                    || gasInfo.getType() == 4//硫化氢
                    || gasInfo.getType() == 5//二氧化碳
                    || gasInfo.getType() == 7//温度
                    || gasInfo.getType() == 8//湿度
                    || gasInfo.getType() == 16//氨气
                    || gasInfo.getType() == 17//氯气
                    || gasInfo.getType() == 28//氢气
                    || gasInfo.getType() == 9//氢气
            ) {
                // 检查是否超过预警值
                boolean isWarn = gasInfo.isWarn();
                // 构建设备信息文本，根据预警状态设置颜色
                String deviceText = "• " + gasInfo.getName() + " " + gasInfo.getDisplayValue() + " " + gasInfo.getUnit();
                if (isWarn) {
                    // 预警数据显示红色
                    deviceInfo.append("<font color='#FF0000'>").append(deviceText).append("</font><br>");
                } else {
                    // 正常数据显示白色
                    deviceInfo.append("<font color='#FFFFFF'>").append(deviceText).append("</font><br>");
                }
            }
        }

        // 使用HTML格式设置文本
        String htmlText = deviceInfo.toString();
        if (easyWindowGAS != null) {
            easyWindowGAS.setTextByTextView(R.id.tvDeviceInfo, android.text.Html.fromHtml(htmlText, android.text.Html.FROM_HTML_MODE_LEGACY));
        }
    }

    private void changeDeviceStatus(boolean online) {
        if (easyWindowGAS != null && easyWindowGAS.isShowing() && !isFinishing() && !isDestroyed()) {
            easyWindowGAS.setTextByTextView(R.id.tvDeviceTitle, getString(online ? R.string.device_online : R.string.device_offline));
        }
    }
    //endregion

    //region生命周期
    @Override
    protected void onDestroy() {
        removeCallbacks(cmdRunnable);
        //断开通讯管道
        if (tcpClient != null) {
            tcpClient.release();
        }
        EasyWindowManager.cancelAllWindow();
        releaseFireEye();
        super.onDestroy();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    //endregion

    //region 海康火眼
    private static final String DEVICE_IP = "192.168.144.64";
    private static final int DEVICE_PORT = 8000;
    private static final String DEVICE_USER = "admin";
    private static final String DEVICE_PASSWORD = "Lt147258369";
    private static final String KEY_BATTERY_PROMPTED = "battery_prompted";

    private MMKV kv;
    private MonitorService service;
    private boolean bound;

    private final SimpleDateFormat timeFormat =
            new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
    private int eventCount;

    private final ServiceConnection serviceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((MonitorService.LocalBinder) binder).getService();
            bound = true;
            service.setUiListener(MainActivity.this);
            // 只同步服务当前状态，不再触发 SDK 初始化
            renderConnectionState(service.getState(), service.getStatusText());
            // 服务已初始化完成但界面当时没绑上时，补一条 SDK 初始化日志（只补一次）
            String initMessage = service.getInitMessage();
            if (!initMessage.isEmpty() && service.markInitLogShown()) {
                appendLog("[SDK] " + initMessage);
            }
            // 补发 UI 未绑定期间（例如后台/锁屏时）产生的日志，如串口打开与转发记录
            for (MonitorService.PendingLog pending : service.drainPendingLogs()) {
                appendLog("[" + pending.tag + "] " + pending.message);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
            renderConnectionState(FireEyeClient.ConnectionState.DISCONNECTED, "监测服务已断开");
        }
    };

    private void initFireEye() {
        kv = MMKV.defaultMMKV();
        requestNotificationPermission();
        requestIgnoreBatteryOptimization();
        startMonitorService();
        setupButtons();

        renderConnectionState(FireEyeClient.ConnectionState.DISCONNECTED, "等待监测服务就绪");
        setStatus("SDK 初始化中…");
        initVideo();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!bound) {
            bindService(new Intent(this, MonitorService.class), serviceConnection,
                    Context.BIND_AUTO_CREATE);
        }
    }

    private void setupButtons() {
        binding.btnConnect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service == null) {
                    Toast.makeText(MainActivity.this, "监测服务正在启动，请稍候",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                binding.btnConnect.setEnabled(false);
                renderConnectionState(FireEyeClient.ConnectionState.CONNECTING,
                        "正在登录 " + DEVICE_IP + ":" + DEVICE_PORT);
                service.connect(DEVICE_IP, DEVICE_PORT, DEVICE_USER, DEVICE_PASSWORD,
                        new MonitorService.ResultCallback() {
                            @Override
                            public void onResult(String result) {
                                setStatus(result);
                                appendLog("[连接] " + result);
                                binding.btnConnect.setEnabled(true);
                            }
                        });
            }
        });

        binding.btnDisconnect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (service == null) {
                    Toast.makeText(MainActivity.this, "监测服务未就绪",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                service.disconnect(new MonitorService.ResultCallback() {
                    @Override
                    public void onResult(String result) {
                        setStatus(result);
                        appendLog("[断开] " + result);
                    }
                });
            }
        });
    }

    private void startMonitorService() {
        Intent intent = new Intent(this, MonitorService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{ Manifest.permission.POST_NOTIFICATIONS }, 1);
        }
    }

    private void requestIgnoreBatteryOptimization() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) {
            return;
        }
        if (kv != null && kv.decodeBool(KEY_BATTERY_PROMPTED, false)) {
            return;
        }
        if (kv != null) {
            kv.encode(KEY_BATTERY_PROMPTED, true);
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void onFirePoint(FirePoint point) {
        eventCount++;
        appendLog("----- 事件 #" + eventCount + " @ "
                + timeFormat.format(new Date()) + " -----\n" + point.toDisplayString());
        setStatus("已收到 " + eventCount + " 条火点/烟雾报警");
    }

    @Override
    public void onOtherAlarm(int command, int length) {
        appendLog("[其他报警] command=0x" + Integer.toHexString(command)
                + " len=" + length + "\n");
    }

    @Override
    public void onConnectionState(FireEyeClient.ConnectionState state, String detail) {
        renderConnectionState(state, detail);
    }

    @Override
    public void onLog(String tag, String message) {
        appendLog("[" + tag + "] " + message);
    }

    private void renderConnectionState(FireEyeClient.ConnectionState state, String detail) {
        int color;
        int background;
        String label;
        switch (state) {
            case CONNECTED:
                label = "● 已连接";
                color = 0xFF1B5E20;
                background = 0xFFC8E6C9;
                break;
            case CONNECTING:
                label = "● 正在连接";
                color = 0xFF8D6E00;
                background = 0xFFFFF9C4;
                break;
            case RECONNECTING:
                label = "● 断连重连中";
                color = 0xFFE65100;
                background = 0xFFFFE0B2;
                break;
            case DISCONNECTED:
            default:
                label = "● 未连接";
                color = 0xFF616161;
                background = 0xFFE0E0E0;
                break;
        }
        binding.tvConnState.setText(label);
        binding.tvConnState.setTextColor(color);
        binding.tvConnState.setBackgroundColor(background);
        if (detail != null && !detail.isEmpty()) {
            setStatus(detail);
        }
    }

    private void setStatus(String text) {
        Log.i(TAG, "状态：" + text);
    }

    private void appendLog(String text) {
        Log.i(TAG, text);
    }

    private void releaseFireEye() {
        if (service != null) {
            service.setUiListener(null);
        }
        if (bound) {
            unbindService(serviceConnection);
            bound = false;
            service = null;
        }
        // 用户主动退出（返回键 / 划掉最近任务）时一并停止监测服务；
        // 系统回收或配置变化不会走到 isFinishing 分支，后台监测不受影响
        if (isFinishing()) {
            stopService(new Intent(this, MonitorService.class));
        }
        binding.fpvWidget.stop();
        binding.fpvWidget1.stop();
    }

    //订阅海康视频流
    private static final int RTSP_PORT = 554;
    private static final String RTSP_CHANNEL = "101";

    private void initVideo() {
        String videoUrl = String.format(Locale.CHINA,
                "rtsp://%s:%s@%s:%d/Streaming/Channels/%s",
                DEVICE_USER, DEVICE_PASSWORD, DEVICE_IP, RTSP_PORT, RTSP_CHANNEL);
        Log.i(TAG, "视频地址：" + videoUrl);
        /*if (BuildConfig.DEBUG) {
            videoUrl = "rtsp://192.168.144.144:8554/front";
        }*/
        binding.fpvWidget.setUrl(videoUrl);
        binding.fpvWidget.setKeepScreenOn(true);
        binding.fpvWidget.start();
        //setupVideoDoubleTapToggle();
        //initVideo1();
    }

    //订阅机器狗自带视频流
    private void initVideo1() {
        String videoUrl = "rtsp://192.168.144.144:8554/back";
        binding.fpvWidget1.setUrl(videoUrl);
        binding.fpvWidget1.setKeepScreenOn(true);
        binding.fpvWidget1.start();
    }

    //视频画面双击放大/还原
    private void setupVideoDoubleTapToggle() {
        bindDoubleTapToggle(binding.fpvWidget, binding.fpvWidget1);
        bindDoubleTapToggle(binding.fpvWidget1, binding.fpvWidget);
    }

    private void bindDoubleTapToggle(final View self, final View other) {
        final GestureDetector detector = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        toggleVideoFullScreen(self, other);
                        return true;
                    }
                });
        self.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                detector.onTouchEvent(event);
                return true;
            }
        });
    }

    private void toggleVideoFullScreen(View self, View other) {
        boolean toFullScreen = other.getVisibility() == View.VISIBLE;
        LinearLayout.LayoutParams selfParams = (LinearLayout.LayoutParams) self.getLayoutParams();
        LinearLayout.LayoutParams otherParams = (LinearLayout.LayoutParams) other.getLayoutParams();
        if (toFullScreen) {
            other.setVisibility(View.GONE);
            otherParams.weight = 0f;
        } else {
            other.setVisibility(View.VISIBLE);
            otherParams.weight = 1f;
        }
        selfParams.weight = 1f;
        self.setLayoutParams(selfParams);
        other.setLayoutParams(otherParams);
    }
    //endregion

    //region 连续两次点击返回键才退出
    private static final long EXIT_INTERVAL_MILLIS = 2000L;
    private long lastBackPressedTime;

    @Override
    public void onBackPressed() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackPressedTime <= EXIT_INTERVAL_MILLIS) {
            super.onBackPressed();
            return;
        }
        lastBackPressedTime = now;
        Toast.makeText(this, "再按一次返回键退出应用", Toast.LENGTH_SHORT).show();
    }
    //endregion
}