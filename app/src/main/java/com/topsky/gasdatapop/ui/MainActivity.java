package com.topsky.gasdatapop.ui;

import android.content.Intent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.blankj.utilcode.util.CollectionUtils;
import com.blankj.utilcode.util.KeyboardUtils;
import com.blankj.utilcode.util.LogUtils;
import com.blankj.utilcode.util.SPUtils;
import com.hjq.permissions.XXPermissions;
import com.hjq.permissions.permission.PermissionLists;
import com.hjq.window.EasyWindow;
import com.hjq.window.EasyWindowManager;
import com.hjq.window.OnWindowViewClickListener;
import com.hjq.window.draggable.MovingWindowDraggableRule;
import com.topsky.gasdatapop.R;
import com.topsky.gasdatapop.base.BaseActivity;
import com.topsky.gasdatapop.bean.DeviceData;
import com.topsky.gasdatapop.constant.DefaultConstant;
import com.topsky.gasdatapop.constant.SpConstant;
import com.topsky.gasdatapop.databinding.ActivityMainBinding;
import com.topsky.gasdatapop.mqtt.MQTTManager;
import com.topsky.gasdatapop.service.tcp.TcpClient;
import com.topsky.gasdatapop.service.tcp.TcpListener;
import com.topsky.gasdatapop.utils.ModbusRtuParser;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BaseActivity<ActivityMainBinding> implements View.OnClickListener {
    private static final String TAG = "MainActivity";
    private static final int CLICK_THRESHOLD = 6;
    private static final long CLICK_INTERVAL_MS = 2000L;
    private EasyWindow easyWindowGAS;
    private int clickCount = 0;
    private long lastClickTime = 0;

    @Override
    protected ActivityMainBinding initViewBinding(LayoutInflater inflater) {
        return ActivityMainBinding.inflate(inflater);
    }

    @Override
    protected void init() {
        // 添加标志保持屏幕常亮
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        checkPermission();
        //initView();
        //initMqtt();
        initTcpClient();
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

    private void initView() {
        String deviceCode = SPUtils.getInstance().getString(SpConstant.DEVICE_CODE, DefaultConstant.deviceCode);
        binding.etDeviceCode.setText(deviceCode);
        binding.tvGas.setOnClickListener(v -> handleGasTextClick());
        binding.btnSaveDeviceCode.setOnClickListener(this);
    }

    private void handleGasTextClick() {
        long now = System.currentTimeMillis();
        if (now - lastClickTime > CLICK_INTERVAL_MS) {
            clickCount = 0;
        }
        clickCount++;
        lastClickTime = now;
        if (clickCount >= CLICK_THRESHOLD) {
            clickCount = 0;
            int visibility = binding.cardDeviceCode.getVisibility();
            binding.cardDeviceCode.setVisibility(visibility == View.VISIBLE ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    public void onClick(View v) {
        if (v.getId() == R.id.btn_save_device_code) {
            String code = binding.etDeviceCode.getText().toString().trim();
            if (code.isEmpty()) {
                Toast.makeText(this, R.string.ty_device_code, Toast.LENGTH_SHORT).show();
                return;
            }
            SPUtils.getInstance().put(SpConstant.DEVICE_CODE, code);
            MQTTManager.getInstance().updateDeviceCode(code);
            Toast.makeText(this, R.string.ty_save_success, Toast.LENGTH_SHORT).show();
            binding.cardDeviceCode.setVisibility(View.GONE);
            KeyboardUtils.hideSoftInput(binding.etDeviceCode);
        }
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
    private TcpClient tcpClientLL01;
    private TcpClient tcpClientM80;
    private static final String TCP_HOST_LL01 = "192.168.144.200";
    private static final String TCP_HOST_M80 = "192.168.144.150";
    private static final int TCP_PORT = 8080;

    private boolean isDeviceOnlineLL01Online = false;
    private boolean isDeviceOnlineM80Online = false;

    private final List<DeviceData> m80DataList = new ArrayList<>();
    private final List<DeviceData> ll01DataList = new ArrayList<>();

    private final ModbusRtuParser modbusParserM80 = new ModbusRtuParser((slaveAddress, registers) -> {
        m80DataList.clear();
        m80DataList.addAll(buildM80Data(registers));
        refreshPopupDeviceInfo();
    });

    private final ModbusRtuParser modbusParserLL01 = new ModbusRtuParser((slaveAddress, registers) -> {
        ll01DataList.clear();
        ll01DataList.addAll(buildLL01Data(registers));
        refreshPopupDeviceInfo();
    });

    private final byte[] cmdM80 = ModbusRtuParser.buildReadHoldingCmd(DefaultConstant.slaveAddress, 0x0000, 3);
    private final byte[] cmdLL01 = ModbusRtuParser.buildReadHoldingCmd(DefaultConstant.slaveAddress, 0x07D0, 4);

    private final Runnable cmdM80Runnable = new Runnable() {
        @Override
        public void run() {
            if (tcpClientM80 != null) {
                tcpClientM80.send(cmdM80);
            }
            postDelayed(this, 1000);
        }
    };

    private final Runnable cmdLL01Runnable = new Runnable() {
        @Override
        public void run() {
            if (tcpClientLL01 != null) {
                tcpClientLL01.send(cmdLL01);
            }
            postDelayed(this, 1000);
        }
    };

    private void initTcpClient() {
        removeCallbacks(cmdM80Runnable);
        removeCallbacks(cmdLL01Runnable);
        postDelayed(cmdM80Runnable, 1000);
        postDelayed(cmdLL01Runnable, 1000);

        tcpClientM80 = new TcpClient(TCP_HOST_M80, TCP_PORT);
        tcpClientM80.setListener(new TcpListener() {
            @Override
            public void onConnected() {
                isDeviceOnlineM80Online = true;
                changeDeviceStatus(isDeviceOnlineLL01Online);
            }

            @Override
            public void onDisconnected() {
                isDeviceOnlineM80Online = false;
                changeDeviceStatus(false);
                modbusParserM80.reset();
            }

            @Override
            public void onReceived(byte[] data) {
                if (!isDeviceOnlineM80Online) {
                    isDeviceOnlineM80Online = true;
                    changeDeviceStatus(isDeviceOnlineLL01Online);
                }
                modbusParserM80.feed(data);
            }

            @Override
            public void onError(Exception e) {

            }
        });
        tcpClientM80.connect();

        tcpClientLL01 = new TcpClient(TCP_HOST_LL01, TCP_PORT);
        tcpClientLL01.setListener(new TcpListener() {
            @Override
            public void onConnected() {
                isDeviceOnlineLL01Online = true;
                changeDeviceStatus(isDeviceOnlineM80Online);
            }

            @Override
            public void onDisconnected() {
                isDeviceOnlineLL01Online = false;
                changeDeviceStatus(false);
                modbusParserLL01.reset();
            }

            @Override
            public void onReceived(byte[] data) {
                if (!isDeviceOnlineLL01Online) {
                    isDeviceOnlineLL01Online = true;
                    changeDeviceStatus(isDeviceOnlineM80Online);
                }
                modbusParserLL01.feed(data);
            }

            @Override
            public void onError(Exception e) {
            }
        });
        tcpClientLL01.connect();
    }
    //endregion

    //region 更新弹窗数据
    private void refreshPopupDeviceInfo() {
        List<DeviceData> combined = new ArrayList<>(m80DataList.size() + ll01DataList.size());
        combined.addAll(m80DataList);
        combined.addAll(ll01DataList);
        updatePopupDeviceInfo(combined);
    }

    private List<DeviceData> buildM80Data(int[] registers) {
        List<DeviceData> result = new ArrayList<>();
        if (registers == null || registers.length < 3) {
            return result;
        }
        result.add(createDeviceData("距离", "mm", registers[0], 0));
        //result.add(createDeviceData("物位", "mm", registers[1], 0));
        //result.add(createDeviceData("温度", "℃", registers[2] / 100.0f, 2));
        return result;
    }

    private List<DeviceData> buildLL01Data(int[] registers) {
        List<DeviceData> result = new ArrayList<>();
        if (registers == null || registers.length < 4) {
            return result;
        }
        //result.add(createDeviceData("水深", "m", registers[0] / 1000.0f, 3));
        result.add(createDeviceData("水温", "℃", registers[1] / 10.0f, 1));
        //result.add(createDeviceData("供电电压", "V", registers[2] / 1000.0f, 3));
        result.add(createDeviceData("瞬时流速", "m/s", registers[3] / 1000.0f, 3));
        return result;
    }

    private DeviceData createDeviceData(String name, String unit, float value, int decimalPlaces) {
        DeviceData data = new DeviceData();
        data.setName(name);
        data.setUnit(unit);
        data.setValue(value);
        data.setDecimalPlaces(decimalPlaces);
        return data;
    }

    private void updatePopupDeviceInfo(List<DeviceData> deviceDataList) {
        if (deviceDataList == null || deviceDataList.isEmpty()) {
            return;
        }
        StringBuilder deviceInfo = new StringBuilder();
        for (DeviceData data : deviceDataList) {
            if (data == null) {
                continue;
            }
            deviceInfo.append(data.getName())
                    .append(" ")
                    .append(data.getDisplayValue())
                    .append(" ")
                    .append(data.getUnit())
                    .append("\n");
        }
        if (easyWindowGAS != null) {
            easyWindowGAS.setTextByTextView(R.id.tvDeviceInfo, deviceInfo.toString());
        }
    }

    private void changeDeviceStatus(boolean online) {
        if (easyWindowGAS != null && easyWindowGAS.isShowing() && !isFinishing() && !isDestroyed()) {
            easyWindowGAS.setTextByTextView(R.id.tvDeviceTitle, getString(online ? R.string.device_online : R.string.device_offline));
        }
    }
    //endregion

    /*//region MQTT 云平台
    private void initMqtt() {
        MQTTManager.getInstance().init(this);
        Random random = new Random();
        Runnable test = new Runnable() {
            @Override
            public void run() {
                List<DeviceData> deviceDataList = new ArrayList<>();
                DeviceData data = new DeviceData();
                data.setName("CO");
                data.setUnit("ppm");
                data.setValue(random.nextInt(100));
                deviceDataList.add(data);

                data = new DeviceData();
                data.setName("O2");
                data.setUnit("%");
                data.setValue(random.nextInt(30));
                deviceDataList.add(data);

                data = new DeviceData();
                data.setName("CH4");
                data.setUnit("ppm");
                data.setValue(random.nextInt(100) / 10.0f);
                deviceDataList.add(data);

                push2Cloud(deviceDataList);
                updatePopupDeviceInfo(deviceDataList);
                postDelayed(this, 2000);
            }
        };
        post(test);
    }

    private void push2Cloud(List<DeviceData> deviceDataList) {
        MQTTManager.getInstance().push2Cloud(deviceDataList);
    }
    //endregion*/

    //region生命周期
    @Override
    protected void onDestroy() {
        removeCallbacks(cmdM80Runnable);
        removeCallbacks(cmdLL01Runnable);
        //断开通讯管道
        if (tcpClientLL01 != null) {
            tcpClientLL01.release();
        }
        if (tcpClientM80 != null) {
            tcpClientM80.release();
        }
        EasyWindowManager.cancelAllWindow();
        //MQTTManager.getInstance().release();
        super.onDestroy();
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    //endregion
}