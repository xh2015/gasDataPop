package com.topsky.gasdatapop.ui;

import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import com.blankj.utilcode.util.CollectionUtils;
import com.blankj.utilcode.util.KeyboardUtils;
import com.blankj.utilcode.util.LogUtils;
import com.blankj.utilcode.util.SPUtils;
import com.github.mikephil.charting.charts.LineChart;
import com.github.mikephil.charting.components.XAxis;
import com.github.mikephil.charting.components.YAxis;
import com.github.mikephil.charting.data.Entry;
import com.github.mikephil.charting.data.LineData;
import com.github.mikephil.charting.data.LineDataSet;
import com.github.mikephil.charting.formatter.ValueFormatter;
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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;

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
        initRiverParams();
        initChart();
        initBackPressed();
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
                // 设置成可拖拽的
                .setWindowDraggableRule(new MovingWindowDraggableRule())
                .setWindowLocationPercent(0.71f, 0.13f)
                .setOnClickListenerByView(R.id.iv_close, (OnWindowViewClickListener<ImageView>) (easyWindow, view) -> {
                    easyWindow.setVisibilityByView(R.id.iv_close, View.GONE);
                    easyWindow.setVisibilityByView(R.id.nested_scroll_view, View.GONE);
                }).setOnClickListenerByView(R.id.tvDeviceTitle, (OnWindowViewClickListener<TextView>) (easyWindow, view) -> {
                    easyWindow.setVisibilityByView(R.id.iv_close, View.VISIBLE);
                    easyWindow.setVisibilityByView(R.id.nested_scroll_view, View.VISIBLE);
                });
        easyWindowGAS.show();
    }

    private void initRiverParams() {
        EditText etRiverWidth = findViewById(R.id.et_river_width);
        EditText etRiverCoefficient = findViewById(R.id.et_river_coefficient);
        if (etRiverWidth == null || etRiverCoefficient == null) {
            return;
        }

        riverWidth = SPUtils.getInstance().getInt(SpConstant.RIVER_WIDTH, 0);
        riverCoefficient = SPUtils.getInstance().getFloat(SpConstant.RIVER_COEFFICIENT, DefaultConstant.defaultRiverCoefficient);

        if (riverWidth > 0) {
            etRiverWidth.setText(String.valueOf(riverWidth));
            etRiverWidth.setSelection(etRiverWidth.getText().length());
        }
        etRiverCoefficient.setText(formatCoefficient(riverCoefficient));
        etRiverCoefficient.setSelection(etRiverCoefficient.getText().length());

        etRiverWidth.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                riverWidth = parseRiverWidth(s == null ? null : s.toString());
                onRiverParamsChanged();
            }
        });

        etRiverCoefficient.addTextChangedListener(new SimpleTextWatcher() {
            @Override
            public void afterTextChanged(Editable s) {
                riverCoefficient = parseRiverCoefficient(s == null ? null : s.toString());
                onRiverParamsChanged();
            }
        });

        View root = findViewById(R.id.main);
        if (root != null) {
            root.setFocusableInTouchMode(true);
        }
        etRiverWidth.setOnEditorActionListener(this::onRiverParamEditorAction);
        etRiverCoefficient.setOnEditorActionListener(this::onRiverParamEditorAction);
    }

    private boolean onRiverParamEditorAction(TextView v, int actionId, KeyEvent event) {
        boolean done = actionId == EditorInfo.IME_ACTION_DONE
                || (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getKeyCode() == KeyEvent.KEYCODE_ENTER);
        if (!done) {
            return false;
        }
        v.clearFocus();
        View root = findViewById(R.id.main);
        if (root != null) {
            root.requestFocus();
        }
        KeyboardUtils.hideSoftInput(this);
        return true;
    }

    private void onRiverParamsChanged() {
        SPUtils.getInstance().put(SpConstant.RIVER_WIDTH, riverWidth);
        SPUtils.getInstance().put(SpConstant.RIVER_COEFFICIENT, riverCoefficient);
        refreshM80Data();
        refreshLL01Data();
        refreshPopupDeviceInfo();
        refreshChartXAxis();
    }

    private int parseRiverWidth(String text) {
        if (TextUtils.isEmpty(text)) {
            return 0;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private float parseRiverCoefficient(String text) {
        if (TextUtils.isEmpty(text)) {
            return DefaultConstant.defaultRiverCoefficient;
        }
        try {
            float value = Float.parseFloat(text.trim());
            if (value <= 0) {
                return DefaultConstant.defaultRiverCoefficient;
            }
            return value;
        } catch (NumberFormatException e) {
            return DefaultConstant.defaultRiverCoefficient;
        }
    }

    private String formatCoefficient(float coefficient) {
        return String.valueOf(coefficient);
    }

    private static class SimpleTextWatcher implements TextWatcher {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {

        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {

        }

        @Override
        public void afterTextChanged(Editable s) {

        }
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
        refreshLL01Data();
        refreshPopupDeviceInfo();
    });

    private final ModbusRtuParser modbusParserLL01 = new ModbusRtuParser((slaveAddress, registers) -> {
        ll01DataList.clear();
        ll01DataList.addAll(buildLL01Data(registers));
        refreshPopupDeviceInfo();
    });

    private final byte[] cmdM80 = ModbusRtuParser.buildReadHoldingCmd(DefaultConstant.slaveAddressDeep, 0x0000, 3);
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
    private static final int DEVICE_HEIGHT_MM = 50;

    private float waterDepth;
    private float waterTemp;
    private float instantSpeed;
    private boolean hasM80Data;
    private boolean hasLL01Data;
    private int riverWidth;
    private float riverCoefficient = DefaultConstant.defaultRiverCoefficient;

    private void refreshM80Data() {
        if (!hasM80Data) {
            return;
        }
        m80DataList.clear();
        m80DataList.addAll(buildM80Data());
    }

    private void refreshLL01Data() {
        if (!hasLL01Data) {
            return;
        }
        ll01DataList.clear();
        ll01DataList.addAll(buildLL01Data());
    }

    private void refreshPopupDeviceInfo() {
        List<DeviceData> combined = new ArrayList<>(m80DataList.size() + ll01DataList.size());
        combined.addAll(m80DataList);
        combined.addAll(ll01DataList);
        updatePopupDeviceInfo(combined);
    }

    private List<DeviceData> buildM80Data(int[] registers) {
        if (registers == null || registers.length < 3) {
            return new ArrayList<>();
        }
        int realMm = registers[0] - DEVICE_HEIGHT_MM;
        if (realMm < 0) {
            realMm = 0;
        }
        waterDepth = realMm / 1000.0f;
        hasM80Data = true;
        appendDepthSample(waterDepth);
        return buildM80Data();
    }

    private List<DeviceData> buildM80Data() {
        List<DeviceData> result = new ArrayList<>();
        result.add(createDeviceData("水深", "m", waterDepth, 3));
        result.add(createDeviceData("截面面积", "m²", calculateSectionArea(), 3));
        return result;
    }

    private float calculateSectionArea() {
        if (riverWidth <= 0 || riverCoefficient <= 0) {
            return 0f;
        }
        return waterDepth * riverWidth * riverCoefficient;
    }

    private List<DeviceData> buildLL01Data(int[] registers) {
        if (registers == null || registers.length < 4) {
            return new ArrayList<>();
        }
        waterTemp = registers[1] / 10.0f;
        instantSpeed = registers[3] / 1000.0f;
        hasLL01Data = true;
        appendSpeedSample(instantSpeed);
        return buildLL01Data();
    }

    private List<DeviceData> buildLL01Data() {
        List<DeviceData> result = new ArrayList<>();
        result.add(createDeviceData("水温", "℃", waterTemp, 1));
        result.add(createDeviceData("流速", "m/s", instantSpeed, 3));
        result.add(createDeviceData("流量", "m³/s", calculateFlow(), 3));
        return result;
    }

    private float calculateFlow() {
        if (riverWidth <= 0 || riverCoefficient <= 0) {
            return -1f;
        }
        return instantSpeed * waterDepth * riverWidth * riverCoefficient;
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

    //region 实时曲线
    private static final int CHART_VISIBLE_COUNT = 120;
    private static final int CHART_X_LABEL_COUNT = 11;
    private static final float CHART_DEFAULT_Y_MAX = 1f;
    private static final int SIMULATE_CYCLE_TICKS = 60;
    private static final float SIMULATE_BANK_DEPTH = 0.15f;
    private static final float SIMULATE_MAX_DEPTH = 1.55f;
    private static final float SIMULATE_MAX_SPEED = 0.78f;
    private static final float SIMULATE_DEPTH_NOISE = 0.012f;

    private LineChart chartDepth;
    private LineChart chartSpeed;
    private TextView tvChartDepthValue;
    private TextView tvChartSpeedValue;
    private TextView tvChartRiverWidth;
    private TextView tvChartTest;
    private final List<Float> depthSamples = new ArrayList<>();
    private final List<Float> speedSamples = new ArrayList<>();
    private final Random simulateRandom = new Random();
    private float depthYMax = CHART_DEFAULT_Y_MAX;
    private float speedYMax = CHART_DEFAULT_Y_MAX;
    private boolean simulating;
    private int simulateTick;

    private final ExecutorService chartSaveExecutor = Executors.newSingleThreadExecutor();

    private void initChart() {
        chartDepth = findViewById(R.id.chart_depth);
        chartSpeed = findViewById(R.id.chart_speed);
        tvChartDepthValue = findViewById(R.id.tv_chart_depth_value);
        tvChartSpeedValue = findViewById(R.id.tv_chart_speed_value);
        tvChartRiverWidth = findViewById(R.id.tv_chart_river_width);
        tvChartTest = findViewById(R.id.tv_chart_test);
        if (chartDepth == null || chartSpeed == null) {
            return;
        }
        setupChart(chartDepth);
        setupChart(chartSpeed);
        View saveView = findViewById(R.id.tv_chart_save);
        if (saveView != null) {
            saveView.setOnClickListener(v -> saveChartScreenshot());
        }
        View clearView = findViewById(R.id.tv_chart_clear);
        if (clearView != null) {
            clearView.setOnClickListener(v -> confirmClearChartData());
        }
        if (tvChartTest != null) {
            tvChartTest.setOnClickListener(v -> toggleSimulation());
        }
        refreshChartXAxis();
        refreshDepthChart();
        refreshSpeedChart();
    }

    private void confirmClearChartData() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.ty_chart_clear_title)
                .setMessage(R.string.ty_chart_clear_message)
                .setPositiveButton(R.string.ty_chart_clear_confirm, (dialog, which) -> clearChartData())
                .setNegativeButton(R.string.ty_chart_clear_cancel, null)
                .show();
    }

    private void clearChartData() {
        depthSamples.clear();
        speedSamples.clear();
        depthYMax = CHART_DEFAULT_Y_MAX;
        speedYMax = CHART_DEFAULT_Y_MAX;
        refreshDepthChart();
        refreshSpeedChart();
    }

    private void toggleSimulation() {
        if (simulating) {
            stopSimulation();
        } else {
            startSimulation();
        }
    }

    private void startSimulation() {
        if (simulating) {
            return;
        }
        simulating = true;
        simulateTick = 0;
        if (tvChartTest != null) {
            tvChartTest.setText(R.string.ty_chart_test_stop);
        }
        removeCallbacks(simulateRunnable);
        postDelayed(simulateRunnable, 100L);
    }

    private void stopSimulation() {
        simulating = false;
        removeCallbacks(simulateRunnable);
        if (tvChartTest != null) {
            tvChartTest.setText(R.string.ty_chart_test_start);
        }
    }

    private final Runnable simulateRunnable = new Runnable() {
        @Override
        public void run() {
            simulateTick++;
            int t = simulateTick;
            waterDepth = simulateCrossSectionDepth(t);
            instantSpeed = simulateCrossSectionSpeed(waterDepth);
            waterTemp = 26.5f + 1.5f * (float) Math.sin(t / 18f);
            hasM80Data = true;
            hasLL01Data = true;
            appendDepthSample(waterDepth);
            appendSpeedSample(instantSpeed);
            refreshM80Data();
            refreshLL01Data();
            refreshPopupDeviceInfo();
            postDelayed(this, 1000);
        }
    };

    private float simulateCrossSectionDepth(int tick) {
        float ratio = simulateCrossSectionRatio(tick);
        float depth = SIMULATE_BANK_DEPTH + (SIMULATE_MAX_DEPTH - SIMULATE_BANK_DEPTH) * ratio;
        depth += (simulateRandom.nextFloat() - 0.5f) * 2f * SIMULATE_DEPTH_NOISE;
        return Math.max(0.02f, depth);
    }

    private float simulateCrossSectionRatio(int tick) {
        float phase = (float) (tick % SIMULATE_CYCLE_TICKS) / SIMULATE_CYCLE_TICKS;
        if (phase < 0.35f) {
            return smoothStep(phase / 0.35f);
        }
        if (phase < 0.60f) {
            return 1f;
        }
        if (phase < 0.92f) {
            return smoothStep(1f - (phase - 0.60f) / 0.32f);
        }
        return 0f;
    }

    private float smoothStep(float x) {
        float v = Math.max(0f, Math.min(1f, x));
        return v * v * (3f - 2f * v);
    }

    private float simulateCrossSectionSpeed(float depth) {
        float ratio = Math.max(0f, Math.min(1f, depth / SIMULATE_MAX_DEPTH));
        float speed = SIMULATE_MAX_SPEED * (float) Math.pow(ratio, 2f / 3f);
        speed += (simulateRandom.nextFloat() - 0.5f) * 0.02f;
        return Math.max(0.01f, speed);
    }

    private void setupChart(LineChart chart) {
        chart.setTouchEnabled(true);
        chart.setDragEnabled(true);
        chart.setScaleEnabled(false);
        chart.setPinchZoom(false);
        chart.setDoubleTapToZoomEnabled(false);
        chart.setDrawGridBackground(false);
        chart.setDrawBorders(false);
        chart.setDrawMarkers(false);
        chart.setHighlightPerDragEnabled(false);
        chart.setHighlightPerTapEnabled(false);
        chart.setAutoScaleMinMaxEnabled(false);
        chart.setNoDataText(getString(R.string.ty_chart_sample_tip));
        chart.setNoDataTextColor(getColor(R.color.chart_hint_text));
        chart.setExtraOffsets(2f, 6f, 8f, 2f);
        chart.setVisibleXRange(CHART_VISIBLE_COUNT, CHART_VISIBLE_COUNT);
        chart.getDescription().setEnabled(false);
        chart.getLegend().setEnabled(false);
        XAxis xAxis = chart.getXAxis();
        xAxis.setPosition(XAxis.XAxisPosition.BOTTOM);
        xAxis.setAxisMinimum(0f);
        xAxis.setAxisMaximum(CHART_VISIBLE_COUNT);
        xAxis.setLabelCount(CHART_X_LABEL_COUNT, true);
        xAxis.setGranularity(1f);
        xAxis.setDrawGridLines(true);
        xAxis.setGridColor(getColor(R.color.chart_grid));
        xAxis.setGridLineWidth(0.8f);
        xAxis.setDrawAxisLine(false);
        xAxis.setTextColor(getColor(R.color.chart_axis_text));
        xAxis.setTextSize(8f);
        xAxis.setValueFormatter(new ChartXAxisFormatter(chart));

        YAxis axisLeft = chart.getAxisLeft();
        axisLeft.setAxisMinimum(0f);
        axisLeft.setAxisMaximum(CHART_DEFAULT_Y_MAX);
        axisLeft.setLabelCount(5, true);
        axisLeft.setDrawGridLines(true);
        axisLeft.setGridColor(getColor(R.color.chart_grid));
        axisLeft.setGridLineWidth(0.8f);
        axisLeft.setDrawZeroLine(true);
        axisLeft.setZeroLineColor(getColor(R.color.chart_zero_line));
        axisLeft.setZeroLineWidth(1.2f);
        axisLeft.setDrawAxisLine(true);
        axisLeft.setAxisLineColor(getColor(R.color.chart_zero_line));
        axisLeft.setAxisLineWidth(1.2f);
        axisLeft.setTextColor(getColor(R.color.chart_axis_text));
        axisLeft.setTextSize(8f);
        axisLeft.setValueFormatter(new ChartAxisFormatter());

        YAxis axisRight = chart.getAxisRight();
        axisRight.setEnabled(false);

        chart.invalidate();
    }

    private void appendDepthSample(float value) {
        if (value > 300 || value < 0) {
            //防止传感器数据异常导致图表异常显示
            if (CollectionUtils.isNotEmpty(depthSamples)) {
                value = depthSamples.get(depthSamples.size() - 1);
            } else {
                value = 0;
            }
        }
        appendChartSample(depthSamples, value);
        depthYMax = resolveYMax(depthYMax, value);
        refreshDepthChart();
    }

    private void appendSpeedSample(float value) {
        if (value > 100 || value < 0) {
            //防止传感器数据异常导致图表异常显示
            if (CollectionUtils.isNotEmpty(speedSamples)) {
                value = speedSamples.get(speedSamples.size() - 1);
            } else {
                value = 0;
            }
        }
        appendChartSample(speedSamples, value);
        speedYMax = resolveYMax(speedYMax, value);
        refreshSpeedChart();
    }

    private void appendChartSample(List<Float> samples, float value) {
        samples.add(value);
    }

    private float resolveYMax(float currentMax, float value) {
        float result = Math.max(currentMax, CHART_DEFAULT_Y_MAX);
        while (value > result) {
            result *= 2f;
        }
        return result;
    }

    private void refreshDepthChart() {
        if (chartDepth == null) {
            return;
        }
        if (tvChartDepthValue != null) {
            tvChartDepthValue.setText(depthSamples.isEmpty()
                    ? getString(R.string.ty_chart_empty_value)
                    : String.format(Locale.US, "%.3f m", depthSamples.get(depthSamples.size() - 1)));
        }
        renderChart(chartDepth, depthSamples, R.color.chart_depth, depthYMax);
    }

    private void refreshSpeedChart() {
        if (chartSpeed == null) {
            return;
        }
        if (tvChartSpeedValue != null) {
            tvChartSpeedValue.setText(speedSamples.isEmpty()
                    ? getString(R.string.ty_chart_empty_value)
                    : String.format(Locale.US, "%.3f m/s", speedSamples.get(speedSamples.size() - 1)));
        }
        renderChart(chartSpeed, speedSamples, R.color.chart_speed, speedYMax);
    }

    private void renderChart(LineChart chart, List<Float> samples, int colorRes, float yMax) {
        if (samples.isEmpty()) {
            XAxis xAxis = chart.getXAxis();
            xAxis.setAxisMinimum(0f);
            xAxis.setAxisMaximum(CHART_VISIBLE_COUNT);
            chart.getAxisLeft().setAxisMaximum(CHART_DEFAULT_Y_MAX);
            chart.fitScreen();
            chart.clear();
            chart.invalidate();
            return;
        }
        boolean hasVisible = chart.getData() != null && chart.getData().getEntryCount() > 0;
        if (hasVisible && isBrowsingHistory(chart)) {
            return;
        }
        float maxX = Math.max(CHART_VISIBLE_COUNT, samples.size() - 1);

        List<Entry> entries = new ArrayList<>(samples.size());
        for (int i = 0; i < samples.size(); i++) {
            entries.add(new Entry(i, samples.get(i)));
        }

        LineDataSet dataSet;
        if (hasVisible && chart.getData().getDataSetCount() > 0) {
            dataSet = (LineDataSet) chart.getData().getDataSetByIndex(0);
            dataSet.setValues(entries);
            chart.getData().notifyDataChanged();
        } else {
            dataSet = new LineDataSet(entries, "");
            chart.setData(new LineData(dataSet));
        }
        dataSet.setMode(LineDataSet.Mode.LINEAR);
        dataSet.setDrawCircles(false);
        dataSet.setDrawValues(false);
        dataSet.setValueTextColor(getColor(colorRes));
        dataSet.setValueTextSize(8f);
        dataSet.setLineWidth(2f);
        dataSet.setColor(getColor(colorRes));
        dataSet.setDrawFilled(false);
        dataSet.setFillColor(getColor(colorRes));
        dataSet.setFillAlpha(60);
        dataSet.setHighLightColor(getColor(colorRes));

        XAxis xAxis = chart.getXAxis();
        xAxis.setAxisMinimum(0f);
        xAxis.setAxisMaximum(maxX);
        xAxis.setLabelCount(CHART_X_LABEL_COUNT, true);
        chart.getAxisLeft().setAxisMaximum(yMax);
        chart.setVisibleXRange(CHART_VISIBLE_COUNT, CHART_VISIBLE_COUNT);
        chart.notifyDataSetChanged();
        if (samples.size() > CHART_VISIBLE_COUNT) {
            chart.moveViewToX(maxX);
        }
        chart.invalidate();
    }

    private boolean isBrowsingHistory(LineChart chart) {
        float lowest = chart.getLowestVisibleX();
        float lastAxisMax = chart.getXAxis().getAxisMaximum();
        return lowest < lastAxisMax - CHART_VISIBLE_COUNT - 0.5f;
    }

    private void refreshChartXAxis() {
        updateChartRiverWidthLabel();
        if (chartDepth != null) {
            chartDepth.invalidate();
        }
        if (chartSpeed != null) {
            chartSpeed.invalidate();
        }
    }

    private void updateChartRiverWidthLabel() {
        if (tvChartRiverWidth == null) {
            return;
        }
        if (riverWidth > 0) {
            tvChartRiverWidth.setText(getString(R.string.ty_chart_river_width, String.valueOf(riverWidth)));
        } else {
            tvChartRiverWidth.setText(R.string.ty_chart_river_width_empty);
        }
    }

    private class ChartXAxisFormatter extends ValueFormatter {
        private final LineChart chart;

        ChartXAxisFormatter(LineChart chart) {
            this.chart = chart;
        }

        @Override
        public String getFormattedValue(float value) {
            float start = chart.getLowestVisibleX();
            float ratio = (value - start) / CHART_VISIBLE_COUNT;
            ratio = Math.max(0f, Math.min(1f, ratio));
            if (riverWidth > 0) {
                return formatAxisLabel(riverWidth * ratio);
            }
            return String.valueOf(Math.round(ratio * CHART_VISIBLE_COUNT));
        }
    }

    private static String formatAxisLabel(float value) {
        if (Math.abs(value - Math.round(value)) < 0.001f) {
            return String.valueOf(Math.round(value));
        }
        String text = String.format(Locale.US, "%.2f", value);
        while (text.endsWith("0")) {
            text = text.substring(0, text.length() - 1);
        }
        if (text.endsWith(".")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    private void saveChartScreenshot() {
        View panel = findViewById(R.id.chart_panel_root);
        if (panel == null || panel.getWidth() <= 0 || panel.getHeight() <= 0) {
            showChartSaveResult(false);
            return;
        }
        final Bitmap bitmap = renderChartPanelBitmap(panel);
        final String fileName = "river_chart_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            chartSaveExecutor.execute(() -> saveBitmapByMediaStore(bitmap, fileName));
        } else {
            requestLegacyStoragePermission(bitmap, fileName);
        }
    }

    private Bitmap renderChartPanelBitmap(View panel) {
        int scale = 2;
        Bitmap bitmap = Bitmap.createBitmap(panel.getWidth() * scale, panel.getHeight() * scale, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale, scale);
        panel.draw(canvas);
        return bitmap;
    }

    private void showChartSaveResult(boolean success) {
        Toast.makeText(this, success ? R.string.ty_chart_saved : R.string.ty_chart_save_failed, Toast.LENGTH_LONG).show();
    }

    private void notifyChartSaveResult(final boolean success) {
        post(() -> {
            if (isFinishing() || isDestroyed()) {
                return;
            }
            showChartSaveResult(success);
        });
    }

    private void saveBitmapByMediaStore(Bitmap bitmap, String fileName) {
        OutputStream outputStream = null;
        boolean success = false;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES);
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) {
                throw new IOException("insert media failed");
            }
            outputStream = getContentResolver().openOutputStream(uri);
            if (outputStream == null) {
                throw new IOException("open media output stream failed");
            }
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream);
            outputStream.flush();
            outputStream.close();
            outputStream = null;
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            success = true;
        } catch (Exception e) {
            LogUtils.e(TAG, "saveBitmapByMediaStore error: " + e.getMessage(), e);
        } finally {
            if (outputStream != null) {
                try {
                    outputStream.close();
                } catch (IOException e) {
                    LogUtils.e(TAG, "close stream error: " + e.getMessage(), e);
                }
            }
            bitmap.recycle();
            notifyChartSaveResult(success);
        }
    }

    private void requestLegacyStoragePermission(Bitmap bitmap, String fileName) {
        XXPermissions.with(this)
                .permission(PermissionLists.getWriteExternalStoragePermission())
                .request((grantedList, deniedList) -> {
                    if (CollectionUtils.isNotEmpty(grantedList)) {
                        chartSaveExecutor.execute(() -> saveBitmapToPictures(bitmap, fileName));
                    } else {
                        bitmap.recycle();
                        showChartSaveResult(false);
                    }
                });
    }

    private void saveBitmapToPictures(Bitmap bitmap, String fileName) {
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES);
        boolean success = false;
        OutputStream outputStream = null;
        try {
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("create pictures dir failed");
            }
            File file = new File(dir, fileName);
            outputStream = new FileOutputStream(file);
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream);
            outputStream.flush();
            outputStream.close();
            outputStream = null;
            MediaScannerConnection.scanFile(this, new String[]{ file.getAbsolutePath() }, new String[]{ "image/png" }, null);
            success = true;
        } catch (Exception e) {
            LogUtils.e(TAG, "saveBitmapToPictures error: " + e.getMessage(), e);
        } finally {
            if (outputStream != null) {
                try {
                    outputStream.close();
                } catch (IOException e) {
                    LogUtils.e(TAG, "close stream error: " + e.getMessage(), e);
                }
            }
            bitmap.recycle();
            notifyChartSaveResult(success);
        }
    }

    private static class ChartAxisFormatter extends ValueFormatter {
        @Override
        public String getFormattedValue(float value) {
            return formatAxisLabel(value);
        }
    }
    //endregion

    //region生命周期
    private static final long BACK_EXIT_INTERVAL_MS = 2000L;
    private long lastBackTime = 0;

    private void initBackPressed() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                long now = System.currentTimeMillis();
                if (now - lastBackTime <= BACK_EXIT_INTERVAL_MS) {
                    EasyWindowManager.cancelAllWindow();
                    finish();
                } else {
                    lastBackTime = now;
                    Toast.makeText(getApplicationContext(),
                            R.string.ty_back_pressed_again, Toast.LENGTH_SHORT).show();
                }
            }
        });
    }

    @Override
    protected void onDestroy() {
        removeCallbacks(cmdM80Runnable);
        removeCallbacks(cmdLL01Runnable);
        removeCallbacks(simulateRunnable);
        chartSaveExecutor.shutdown();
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