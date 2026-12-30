package com.topsky.gasdatapop.fire;

import android.util.Log;

import com.sun.jna.Memory;
import com.sun.jna.Pointer;
import com.topsky.gasdatapop.fire.jna.FireDetectionAlarm;
import com.topsky.gasdatapop.fire.jna.HCNetSDKByJNA;
import com.topsky.gasdatapop.fire.jna.HCNetSDKJNAInstance;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 按 s.pdf（SDK 手册“火点检测事件”）封装：
 * NET_DVR_Init -> NET_DVR_SetDVRMessageCallBack_V50 -> NET_DVR_Login_V40
 * -> NET_DVR_SetupAlarmChan_V41 -> 回调里解析 COMM_FIREDETECTION_ALARM。
 */
public class FireEyeClient {

    public static final int COMM_FIREDETECTION_ALARM = 0x4991;
    private static final String TAG = "FireEyeClient";

    /** 手册表 3.1 异常消息类型 */
    public static final int EXCEPTION_EXCHANGE = 0x8000;
    public static final int EXCEPTION_ALARM = 0x8002;
    public static final int EXCEPTION_ALARMRECONNECT = 0x8006;
    public static final int ALARM_RECONNECTSUCCESS = 0x8016;
    public static final int RESUME_EXCHANGE = 0x8017;

    public enum ConnectionState {
        DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING
    }

    public interface Listener {
        void onFirePoint(FirePoint point);
        void onOtherAlarm(int command, int length);
        /** SDK 上报的连接状态变化，可能在 SDK 回调线程触发 */
        void onConnectionState(ConnectionState state, String detail);
        /** 需要追加到界面日志的文本，tag 作为前缀，例如 "SDK" */
        default void onLog(String tag, String message) {
        }
    }

    private final HCNetSDKByJNA sdk;
    /** 必须持有强引用，否则 JNA 回调对象可能被 GC 回收 */
    private final HCNetSDKByJNA.FMSGCallBack messageCallback;
    private final HCNetSDKByJNA.FExceptionCallBack exceptionCallback;
    private final Listener listener;

    private FirePointForwarder forwarder = new FirePointForwarder.LogOnlyForwarder();
    private int userId = -1;
    private int alarmHandle = -1;
    private boolean initialized;
    private int alarmCount;
    private volatile ConnectionState state = ConnectionState.DISCONNECTED;
    /** 保存日志目录，供 connect() 里兜底重试 init 时复用，避免日志丢失 */
    private String logDir;
    private String initMessage;

    public FireEyeClient(Listener listener) {
        this.listener = listener;
        this.sdk = HCNetSDKJNAInstance.getInstance();
        this.messageCallback = new HCNetSDKByJNA.FMSGCallBack() {
            @Override
            public void invoke(int lCommand, HCNetSDKByJNA.NET_DVR_ALARMER pAlarmer,
                               Pointer pAlarmInfo, int dwBufLen, Pointer pUser) {
                handleAlarm(lCommand, pAlarmer, pAlarmInfo, dwBufLen);
            }
        };
        this.exceptionCallback = new HCNetSDKByJNA.FExceptionCallBack() {
            @Override
            public void invoke(int dwType, int lUserID, int lHandle, Pointer pUser) {
                handleException(dwType, lUserID, lHandle);
            }
        };
    }

    public void setForwarder(FirePointForwarder forwarder) {
        this.forwarder = forwarder;
    }

    /** 手动触发一条火点信息的转发，用于验证预留通道是否接通。 */
    public boolean forward(FirePoint point) {
        return forwarder != null && forwarder.send(point);
    }

    public boolean isConnected() {
        return state == ConnectionState.CONNECTED;
    }

    public ConnectionState getState() {
        return state;
    }

    public int getAlarmCount() {
        return alarmCount;
    }

    public String init(String logDir) {
        if (initialized) {
            return initMessage != null ? initMessage : "SDK 已初始化";
        }
        initMessage = doInit(logDir);
        return initMessage;
    }

    private String doInit(String logDir) {
        try {
            if (!sdk.NET_DVR_Init()) {
                return "SDK 初始化失败，错误码 " + sdk.NET_DVR_GetLastError();
            }
            sdk.NET_DVR_SetConnectTime(2000, 1);
            sdk.NET_DVR_SetReconnect(10000, true);
            if (logDir != null && !logDir.isEmpty()) {
                this.logDir = logDir;
            }
            if (this.logDir != null && !this.logDir.isEmpty()) {
                sdk.NET_DVR_SetLogToFile(3, this.logDir, true);
            }
            if (!sdk.NET_DVR_SetDVRMessageCallBack_V50(0, messageCallback, Pointer.NULL)) {
                int err = sdk.NET_DVR_GetLastError();
                sdk.NET_DVR_Cleanup();
                return "注册报警回调失败，错误码 " + err;
            }
            boolean exceptionRegistered;
            try {
                exceptionRegistered = sdk.NET_DVR_SetExceptionCallBack_V30(
                        0, Pointer.NULL, exceptionCallback, Pointer.NULL);
            } catch (Throwable t) {
                Log.e(TAG, "register exception callback failed", t);
                exceptionRegistered = false;
            }
            initialized = true;
            return exceptionRegistered
                    ? "SDK 初始化成功，报警回调 + 异常回调已注册"
                    : "SDK 初始化成功，报警回调已注册（异常回调注册失败，断线状态不可感知）";
        } catch (Throwable t) {
            Log.e(TAG, "init failed", t);
            return "SDK 初始化异常：" + t;
        }
    }

    /** 登录并开启报警布防（同步调用，请在子线程执行）。 */
    public String connect(String ip, int port, String user, String password) {
        if (userId >= 0 || alarmHandle >= 0) {
            disconnect();
        }
        setState(ConnectionState.CONNECTING, "正在登录 " + ip + ":" + port);
        String initResult = init(null);
        if (!initialized) {
            setState(ConnectionState.DISCONNECTED, "SDK 未初始化");
            return initResult;
        }
        try {
            HCNetSDKByJNA.NET_DVR_USER_LOGIN_INFO login = new HCNetSDKByJNA.NET_DVR_USER_LOGIN_INFO();
            copyAscii(login.sDeviceAddress, ip);
            login.wPort = (short) port;
            copyAscii(login.sUserName, user);
            copyAscii(login.sPassword, password);
            login.bUseAsynLogin = false;
            login.write();

            HCNetSDKByJNA.NET_DVR_DEVICEINFO_V40 deviceInfo = new HCNetSDKByJNA.NET_DVR_DEVICEINFO_V40();
            int uid = sdk.NET_DVR_Login_V40(login.getPointer(), deviceInfo.getPointer());
            if (uid < 0) {
                setState(ConnectionState.DISCONNECTED, "登录失败");
                return "登录失败，错误码 " + sdk.NET_DVR_GetLastError()
                        + "。请确认手机与摄像头同网段、端口可达、账号密码正确。";
            }
            userId = uid;

            // 手册：火点检测不需要额外的布防参数，只设置 dwSize
            HCNetSDKByJNA.NET_DVR_SETUPALARM_PARAM alarmParam = new HCNetSDKByJNA.NET_DVR_SETUPALARM_PARAM();
            alarmParam.dwSize = alarmParam.size();
            int handle = sdk.NET_DVR_SetupAlarmChan_V41(uid, alarmParam.getPointer());
            if (handle < 0) {
                int err = sdk.NET_DVR_GetLastError();
                sdk.NET_DVR_Logout(userId);
                userId = -1;
                setState(ConnectionState.DISCONNECTED, "布防失败");
                return "登录成功，但布防失败，错误码 " + err
                        + "。请确认设备已启用火点检测，联动处理方式选择“上传中心”。";
            }
            alarmHandle = handle;
            setState(ConnectionState.CONNECTED, "已连接 " + ip + ":" + port);
            return "已连接 " + ip + ":" + port + "，布防句柄 " + handle + "，等待火点报警…";
        } catch (Throwable t) {
            Log.e(TAG, "connect failed", t);
            setState(ConnectionState.DISCONNECTED, "连接异常");
            return "连接异常：" + t;
        }
    }

    /** 撤防并注销（同步调用，请在子线程执行）。 */
    public String disconnect() {
        StringBuilder sb = new StringBuilder();
        try {
            if (alarmHandle >= 0) {
                boolean ok = sdk.NET_DVR_CloseAlarmChan_V30(alarmHandle);
                sb.append(ok ? "撤防成功" : "撤防失败(" + sdk.NET_DVR_GetLastError() + ")");
                alarmHandle = -1;
            }
            if (userId >= 0) {
                boolean ok = sdk.NET_DVR_Logout(userId);
                if (sb.length() > 0) {
                    sb.append("；");
                }
                sb.append(ok ? "已注销设备" : "注销失败(" + sdk.NET_DVR_GetLastError() + ")");
                userId = -1;
            }
        } catch (Throwable t) {
            Log.e(TAG, "disconnect failed", t);
            sb.append("断开异常：").append(t);
        }
        setState(ConnectionState.DISCONNECTED, "已断开");
        return sb.length() == 0 ? "当前未连接" : sb.toString();
    }

    /**
     * SDK 异常/重连消息（手册表 3.1）。
     * 注意：该回调运行在 SDK 内部线程，listener 需自行切回主线程。
     */
    private void handleException(int dwType, int lUserID, int lHandle) {
        String hex = "0x" + Integer.toHexString(dwType);
        Log.w(TAG, "异常消息 type=" + hex + " userId=" + lUserID + " handle=" + lHandle);
        if (state == ConnectionState.DISCONNECTED) {
            return;
        }
        switch (dwType) {
            case EXCEPTION_ALARM:
            case EXCEPTION_ALARMRECONNECT:
                setState(ConnectionState.RECONNECTING,
                        "报警通道中断，SDK 每 10 秒自动重连（" + hex + "）");
                break;
            case EXCEPTION_EXCHANGE:
                setState(ConnectionState.RECONNECTING,
                        "登录心跳超时，SDK 正在重连（" + hex + "）");
                break;
            case ALARM_RECONNECTSUCCESS:
            case RESUME_EXCHANGE:
                setState(ConnectionState.CONNECTED, "连接已恢复（" + hex + "）");
                break;
            default:
                notifyState(state, "收到异常消息 " + hex);
                break;
        }
    }

    private void setState(ConnectionState newState, String detail) {
        if (newState != null) {
            state = newState;
        }
        notifyState(state, detail);
    }

    private void notifyState(ConnectionState current, String detail) {
        if (listener != null) {
            listener.onConnectionState(current, detail);
        }
    }

    public void cleanup() {
        disconnect();
        if (initialized) {
            try {
                sdk.NET_DVR_Cleanup();
            } catch (Throwable t) {
                Log.e(TAG, "cleanup failed", t);
            }
            initialized = false;
        }
    }

    /** GET /ISAPI/Thermal/channels/&lt;channel&gt;/fireDetection，返回设备原始 XML。 */
    public String queryFireDetectionConfig(int channel) {
        if (userId < 0) {
            return "请先连接设备";
        }
        try {
            String url = "GET /ISAPI/Thermal/channels/" + channel + "/fireDetection\r\n";
            Memory urlMem = new Memory(url.length() + 1);
            urlMem.setString(0, url);

            Memory outMem = new Memory(128 * 1024);
            outMem.clear();
            Memory statusMem = new Memory(4096);
            statusMem.clear();

            HCNetSDKByJNA.NET_DVR_XML_CONFIG_INPUT input = new HCNetSDKByJNA.NET_DVR_XML_CONFIG_INPUT();
            input.dwSize = input.size();
            input.lpRequestUrl = urlMem;
            input.dwRequestUrlLen = url.length();
            input.lpInBuffer = null;
            input.dwInBufferSize = 0;
            input.dwRecvTimeOut = 5000;
            input.write();

            HCNetSDKByJNA.NET_DVR_XML_CONFIG_OUTPUT output = new HCNetSDKByJNA.NET_DVR_XML_CONFIG_OUTPUT();
            output.dwSize = output.size();
            output.lpOutBuffer = outMem;
            output.dwOutBufferSize = (int) outMem.size();
            output.lpStatusBuffer = statusMem;
            output.dwStatusSize = (int) statusMem.size();
            output.write();

            boolean ok = sdk.NET_DVR_STDXMLConfig(userId, input, output);
            if (!ok) {
                return "配置查询失败，错误码 " + sdk.NET_DVR_GetLastError();
            }
            output.read();
            int len = Math.min(output.dwReturnedXMLSize, (int) outMem.size());
            if (len <= 0) {
                return "配置查询成功，但设备未返回内容";
            }
            return new String(outMem.getByteArray(0, len), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            Log.e(TAG, "query config failed", t);
            return "配置查询异常：" + t;
        }
    }

    private void handleAlarm(int command, HCNetSDKByJNA.NET_DVR_ALARMER alarmer,
                             Pointer data, int length) {
        alarmCount++;
        if (command != COMM_FIREDETECTION_ALARM) {
            if (listener != null) {
                listener.onOtherAlarm(command, length);
            }
            return;
        }
        try {
            FireDetectionAlarm alarm = new FireDetectionAlarm(data);
            FirePoint point = new FirePoint();
            point.deviceIp = ascii(alarm.struDevInfo.struDevIP.sIpV4);
            if (point.deviceIp.isEmpty() && alarmer != null) {
                point.deviceIp = ascii(alarmer.sDeviceIP);
            }
            point.port = alarm.struDevInfo.wPort & 0xFFFF;
            point.channel = alarm.struDevInfo.byChannel & 0xFF;
            point.ivmsChannel = alarm.struDevInfo.byIvmsChannel & 0xFF;
            point.timeIvmsChannel = alarm.wDevInfoIvmsChannelEx & 0xFFFF;
            point.alarmTime = decodeAbsTime(alarm.dwAbsTime & 0xFFFFFFFFL);
            point.maxTemperature = alarm.wFireMaxTemperature & 0xFFFF;
            point.targetDistance = alarm.wTargetDistance & 0xFFFF;
            point.rectX = alarm.struRect.fX;
            point.rectY = alarm.struRect.fY;
            point.rectWidth = alarm.struRect.fWidth;
            point.rectHeight = alarm.struRect.fHeight;
            point.pointX = alarm.struPoint.fX;
            point.pointY = alarm.struPoint.fY;
            point.alarmSubType = alarm.byAlarmSubType & 0xFF;
            point.strategyType = alarm.byStrategyType & 0xFF;
            point.panPos = alarm.wPanPos & 0xFFFF;
            point.tiltPos = alarm.wTiltPos & 0xFFFF;
            point.zoomPos = alarm.wZoomPos & 0xFFFF;
            point.picDataLen = alarm.dwPicDataLen;

            Log.i(TAG, "收到火点报警: " + point.toForwardText());
            if (listener != null) {
                listener.onFirePoint(point);
            }
            // 只把火点报警转发给单片机；烟雾、烟火等其它子类型暂不转发
            if (forwarder != null) {
                if (point.alarmSubType == FirePoint.SUB_TYPE_FIRE) {
                    forwarder.send(point);
                } else {
                    Log.i(TAG, "子类型为 " + point.subTypeName() + "，不转发到单片机");
                }
            }
        } catch (Throwable t) {
            Log.e(TAG, "解析火点报警失败", t);
        }
    }

    private static String decodeAbsTime(long t) {
        int year = (int) ((t >> 26) & 0x3F) + 2000;
        int month = (int) ((t >> 22) & 0x0F);
        int day = (int) ((t >> 17) & 0x1F);
        int hour = (int) ((t >> 12) & 0x1F);
        int minute = (int) ((t >> 6) & 0x3F);
        int second = (int) (t & 0x3F);
        return String.format(Locale.CHINA, "%04d-%02d-%02d %02d:%02d:%02d",
                year, month, day, hour, minute, second);
    }

    private static void copyAscii(byte[] dest, String value) {
        java.util.Arrays.fill(dest, (byte) 0);
        if (value == null) {
            return;
        }
        byte[] src = value.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(src, 0, dest, 0, Math.min(src.length, dest.length - 1));
    }

    private static String ascii(byte[] value) {
        if (value == null) {
            return "";
        }
        return new String(value, StandardCharsets.ISO_8859_1).trim();
    }
}