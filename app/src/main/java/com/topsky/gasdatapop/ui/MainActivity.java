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
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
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
import com.github.mikephil.charting.listener.ChartTouchListener;
import com.github.mikephil.charting.listener.OnChartGestureListener;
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
        initChart();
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
                .setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN)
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
        initRiverParams();
    }

    private void initRiverParams() {
        EditText etRiverWidth = (EditText) easyWindowGAS.findViewById(R.id.et_river_width);
        EditText etRiverCoefficient = (EditText) easyWindowGAS.findViewById(R.id.et_river_coefficient);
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
    private static final int CHART_HISTORY_COUNT = 60;
    private static final int CHART_VISIBLE_COUNT = 20;
    private static final float CHART_DEFAULT_Y_MAX = 1f;
    private static final String CHART_PICTURE_DIR = "GasDataPop";

    private LineChart chartDepth;
    private LineChart chartSpeed;
    private TextView tvChartDepthValue;
    private TextView tvChartSpeedValue;
    private TextView tvChartRiverWidth;
    private TextView tvChartTest;
    private final List<Float> depthSamples = new ArrayList<>();
    private final List<Float> speedSamples = new ArrayList<>();
    private float depthYMax = CHART_DEFAULT_Y_MAX;
    private float speedYMax = CHART_DEFAULT_Y_MAX;
    private final ChartViewport depthViewport = new ChartViewport();
    private final ChartViewport speedViewport = new ChartViewport();
    private boolean simulating;
    private int simulateTick;

    private static class ChartViewport {
        float startX = 0f;
        boolean followEnd = true;
    }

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
        setupChart(chartDepth, depthViewport);
        setupChart(chartSpeed, speedViewport);
        View saveView = findViewById(R.id.tv_chart_save);
        if (saveView != null) {
            saveView.setOnClickListener(v -> saveChartScreenshot());
        }
        if (tvChartTest != null) {
            tvChartTest.setOnClickListener(v -> toggleSimulation());
        }
        refreshChartXAxis();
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
            float t = simulateTick;
            waterDepth = Math.max(0.02f, 0.85f + 0.55f * (float) Math.sin(t / 4.5f));
            instantSpeed = Math.max(0.01f, 0.45f + 0.42f * (float) Math.sin(t / 6.5f + 1.2f));
            waterTemp = 26.5f + 1.5f * (float) Math.sin(t / 9f);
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

    private void setupChart(LineChart chart, final ChartViewport viewport) {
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
        chart.setVisibleXRangeMaximum(CHART_VISIBLE_COUNT);
        chart.getDescription().setEnabled(false);
        chart.getLegend().setEnabled(false);
        chart.setOnChartGestureListener(new OnChartGestureListener() {
            @Override
            public void onChartGestureStart(MotionEvent me, ChartTouchListener.ChartGesture lastPerformedGesture) {

            }

            @Override
            public void onChartGestureEnd(MotionEvent me, ChartTouchListener.ChartGesture lastPerformedGesture) {
                syncChartViewport(chart, viewport);
            }

            @Override
            public void onChartLongPressed(MotionEvent me) {

            }

            @Override
            public void onChartDoubleTapped(MotionEvent me) {

            }

            @Override
            public void onChartSingleTapped(MotionEvent me) {

            }

            @Override
            public void onChartFling(MotionEvent me1, MotionEvent me2, float velocityX, float velocityY) {
                syncChartViewport(chart, viewport);
            }

            @Override
            public void onChartScale(MotionEvent me, float scaleX, float scaleY) {

            }

            @Override
            public void onChartTranslate(MotionEvent me, float dX, float dY) {
                syncChartViewport(chart, viewport);
            }
        });
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        chart.setOnTouchListener(new View.OnTouchListener() {
            private float downX;
            private float downY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getX();
                        downY = event.getY();
                        if (v.getParent() != null) {
                            v.getParent().requestDisallowInterceptTouchEvent(true);
                        }
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getX() - downX;
                        float dy = event.getY() - downY;
                        if (v.getParent() != null && Math.abs(dy) > Math.abs(dx) && Math.abs(dy) > touchSlop) {
                            v.getParent().requestDisallowInterceptTouchEvent(false);
                        }
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (v.getParent() != null) {
                            v.getParent().requestDisallowInterceptTouchEvent(false);
                        }
                        break;
                    default:
                        break;
                }
                return false;
            }
        });

        XAxis xAxis = chart.getXAxis();
        xAxis.setPosition(XAxis.XAxisPosition.BOTTOM);
        xAxis.setAxisMinimum(0f);
        xAxis.setAxisMaximum(CHART_VISIBLE_COUNT);
        xAxis.setLabelCount(6, true);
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
        axisLeft.setLabelCount(6, true);
        axisLeft.setDrawGridLines(true);
        axisLeft.setGridColor(getColor(R.color.chart_grid));
        axisLeft.setGridLineWidth(0.8f);
        axisLeft.setDrawAxisLine(false);
        axisLeft.setTextColor(getColor(R.color.chart_axis_text));
        axisLeft.setTextSize(8f);
        axisLeft.setValueFormatter(new ChartAxisFormatter());

        YAxis axisRight = chart.getAxisRight();
        axisRight.setEnabled(false);

        chart.invalidate();
    }

    private void appendDepthSample(float value) {
        appendChartSample(depthSamples, value);
        depthYMax = resolveYMax(depthYMax, value);
        refreshDepthChart();
    }

    private void appendSpeedSample(float value) {
        appendChartSample(speedSamples, value);
        speedYMax = resolveYMax(speedYMax, value);
        refreshSpeedChart();
    }

    private void appendChartSample(List<Float> samples, float value) {
        samples.add(value);
        while (samples.size() > CHART_HISTORY_COUNT) {
            samples.remove(0);
        }
    }

    private float resolveYMax(float currentMax, float value) {
        float result = Math.max(currentMax, CHART_DEFAULT_Y_MAX);
        while (value > result) {
            result *= 4f;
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
        renderChart(chartDepth, depthSamples, R.color.chart_depth, depthYMax, depthViewport);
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
        renderChart(chartSpeed, speedSamples, R.color.chart_speed, speedYMax, speedViewport);
    }

    private void syncChartViewport(LineChart chart, ChartViewport viewport) {
        if (chart.getData() == null || chart.getData().getEntryCount() == 0) {
            viewport.startX = 0f;
            viewport.followEnd = true;
            return;
        }
        float lowest = chart.getLowestVisibleX();
        if (lowest < 0f) {
            lowest = 0f;
        }
        viewport.startX = lowest;
        viewport.followEnd = lowest + CHART_VISIBLE_COUNT >= chart.getXAxis().getAxisMaximum() - 0.5f;
    }

    private void renderChart(LineChart chart, List<Float> samples, int colorRes, float yMax, ChartViewport viewport) {
        if (samples.isEmpty()) {
            viewport.startX = 0f;
            viewport.followEnd = true;
            chart.clear();
            chart.invalidate();
            return;
        }
        boolean hasVisible = chart.getData() != null && chart.getData().getEntryCount() > 0;
        if (hasVisible && !viewport.followEnd) {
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
        dataSet.setLineWidth(2f);
        dataSet.setColor(getColor(colorRes));
        dataSet.setDrawFilled(true);
        dataSet.setFillColor(getColor(colorRes));
        dataSet.setFillAlpha(60);
        dataSet.setHighLightColor(getColor(colorRes));

        XAxis xAxis = chart.getXAxis();
        xAxis.setAxisMinimum(0f);
        xAxis.setAxisMaximum(maxX);
        xAxis.setLabelCount(resolveXLabelCount(maxX), true);
        chart.getAxisLeft().setAxisMaximum(yMax);
        chart.setVisibleXRangeMaximum(CHART_VISIBLE_COUNT);
        chart.notifyDataSetChanged();
        if (samples.size() > CHART_VISIBLE_COUNT) {
            chart.moveViewToX(maxX);
            viewport.startX = maxX - CHART_VISIBLE_COUNT;
        } else {
            viewport.startX = 0f;
        }
        viewport.followEnd = true;
        chart.invalidate();
    }

    private int resolveXLabelCount(float maxX) {
        return Math.max(6, (int) Math.ceil(maxX / 4f) + 1);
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
            return Math.round(ratio * CHART_VISIBLE_COUNT - CHART_VISIBLE_COUNT) + "s";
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
        int scale = 2;
        Bitmap bitmap = Bitmap.createBitmap(panel.getWidth() * scale, panel.getHeight() * scale, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale, scale);
        panel.draw(canvas);
        String fileName = "river_chart_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveBitmapByMediaStore(bitmap, fileName);
        } else {
            requestLegacyStoragePermission(bitmap, fileName);
        }
    }

    private void showChartSaveResult(boolean success) {
        Toast.makeText(this, success ? R.string.ty_chart_saved : R.string.ty_chart_save_failed, Toast.LENGTH_LONG).show();
    }

    private void saveBitmapByMediaStore(Bitmap bitmap, String fileName) {
        OutputStream outputStream = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + CHART_PICTURE_DIR);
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
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            getContentResolver().update(uri, values, null, null);
            showChartSaveResult(true);
        } catch (Exception e) {
            LogUtils.e(TAG, "saveBitmapByMediaStore error: " + e.getMessage(), e);
            showChartSaveResult(false);
        } finally {
            if (outputStream != null) {
                try {
                    outputStream.close();
                } catch (IOException e) {
                    LogUtils.e(TAG, "close stream error: " + e.getMessage(), e);
                }
            }
        }
    }

    private void requestLegacyStoragePermission(Bitmap bitmap, String fileName) {
        XXPermissions.with(this)
                .permission(PermissionLists.getWriteExternalStoragePermission())
                .request((grantedList, deniedList) -> {
                    if (CollectionUtils.isNotEmpty(grantedList)) {
                        saveBitmapToPictures(bitmap, fileName);
                    } else {
                        showChartSaveResult(false);
                    }
                });
    }

    private void saveBitmapToPictures(Bitmap bitmap, String fileName) {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), CHART_PICTURE_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            showChartSaveResult(false);
            return;
        }
        File file = new File(dir, fileName);
        OutputStream outputStream = null;
        try {
            outputStream = new FileOutputStream(file);
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, outputStream);
            outputStream.flush();
            outputStream.close();
            outputStream = null;
            MediaScannerConnection.scanFile(this, new String[]{ file.getAbsolutePath() }, new String[]{ "image/png" }, null);
            showChartSaveResult(true);
        } catch (Exception e) {
            LogUtils.e(TAG, "saveBitmapToPictures error: " + e.getMessage(), e);
            showChartSaveResult(false);
        } finally {
            if (outputStream != null) {
                try {
                    outputStream.close();
                } catch (IOException e) {
                    LogUtils.e(TAG, "close stream error: " + e.getMessage(), e);
                }
            }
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
    @Override
    protected void onDestroy() {
        removeCallbacks(cmdM80Runnable);
        removeCallbacks(cmdLL01Runnable);
        removeCallbacks(simulateRunnable);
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