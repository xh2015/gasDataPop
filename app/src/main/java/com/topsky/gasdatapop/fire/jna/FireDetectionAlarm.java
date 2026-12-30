package com.topsky.gasdatapop.fire.jna;

import com.sun.jna.Pointer;
import com.sun.jna.Structure;

import java.util.Arrays;
import java.util.List;

/**
 * NET_DVR_FIREDETECTION_ALARM（火点检测报警信息）。
 * SDK 的 HCNetSDK.jar 中没有这个 Java 结构体，按设备网络 SDK 手册的 C 定义用 JNA 补齐。
 * 字段顺序必须与 CHM 手册一致，否则解析出来的温度/坐标会错位。
 */
public class FireDetectionAlarm extends Structure {

    public int dwSize;
    public int dwRelativeTime;
    public int dwAbsTime;
    public HCNetSDKByJNA.NET_VCA_DEV_INFO struDevInfo = new HCNetSDKByJNA.NET_VCA_DEV_INFO();
    public short wPanPos;
    public short wTiltPos;
    public short wZoomPos;
    public byte byPicTransType;
    public byte byRes1;
    public int dwPicDataLen;
    public Pointer pBuffer;
    public HCNetSDKByJNA.NET_VCA_RECT struRect = new HCNetSDKByJNA.NET_VCA_RECT();
    public HCNetSDKByJNA.NET_VCA_POINT struPoint = new HCNetSDKByJNA.NET_VCA_POINT();
    public short wFireMaxTemperature;
    public short wTargetDistance;
    public byte byStrategyType;
    public byte byAlarmSubType;
    public byte byPTZPosExEnable;
    public byte byRes2;
    /** NET_PTZ_INFO：3 个 float + DWORD + 4 字节保留，共 20 字节 */
    public byte[] struPtzPosEx = new byte[20];
    public int dwVisiblePicLen;
    public Pointer pVisiblePicBuf;
    public Pointer pSmokeBuf;
    public short wDevInfoIvmsChannelEx;
    public byte byRes3;
    public byte byFireScanWaitMode;
    public int dwVisibleChannel;
    public byte byTimeDiffFlag;
    public byte cTimeDifferenceH;
    public byte cTimeDifferenceM;
    public byte[] byRes = new byte[49];

    public FireDetectionAlarm() {
        super();
    }

    public FireDetectionAlarm(Pointer p) {
        super(p);
        read();
    }

    @Override
    protected List<String> getFieldOrder() {
        return Arrays.asList(
                "dwSize", "dwRelativeTime", "dwAbsTime", "struDevInfo",
                "wPanPos", "wTiltPos", "wZoomPos", "byPicTransType", "byRes1",
                "dwPicDataLen", "pBuffer", "struRect", "struPoint",
                "wFireMaxTemperature", "wTargetDistance", "byStrategyType",
                "byAlarmSubType", "byPTZPosExEnable", "byRes2", "struPtzPosEx",
                "dwVisiblePicLen", "pVisiblePicBuf", "pSmokeBuf",
                "wDevInfoIvmsChannelEx", "byRes3", "byFireScanWaitMode",
                "dwVisibleChannel", "byTimeDiffFlag", "cTimeDifferenceH",
                "cTimeDifferenceM", "byRes");
    }
}
