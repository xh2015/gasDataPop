package com.topsky.gasdatapop.fire;

import java.util.Locale;

/**
 * 一帧火点/烟雾报警信息，字段对应 SDK 的 NET_DVR_FIREDETECTION_ALARM。
 */
public class FirePoint {

    public String deviceIp = "";
    public int port;
    public int channel;
    public int ivmsChannel;
    public int timeIvmsChannel;

    public String alarmTime = "";
    public long receiveTime = System.currentTimeMillis();

    /** 最高温度，单位 ℃，SDK 取值范围 [300, 4000] */
    public int maxTemperature;
    /** 目标距离，单位 m */
    public int targetDistance;

    /** 火点框，归一化坐标（0~1） */
    public float rectX;
    public float rectY;
    public float rectWidth;
    public float rectHeight;
    /** 框内最高温度点，归一化坐标 */
    public float pointX;
    public float pointY;

    /** 报警子类型：0-火点（唯一转发给单片机的类型） */
    public static final int SUB_TYPE_FIRE = 0;

    /** 0-火点 1-烟雾 2-烟火 */
    public int alarmSubType;
    /** 0-任意报警 1-协同报警 2-多系统报警 3-指定火点 4-指定烟雾 */
    public int strategyType;

    public int panPos;
    public int tiltPos;
    public int zoomPos;
    public int picDataLen;

    public String subTypeName() {
        switch (alarmSubType) {
            case 0: return "火点";
            case 1: return "烟雾";
            case 2: return "烟火";
            default: return "未知(" + alarmSubType + ")";
        }
    }

    /** 预留给单片机的纯文本报文，方便后续直接接串口/TCP。 */
    public String toForwardText() {
        return String.format(Locale.US,
                "FIRE|%s|%s:%d|ch=%d|%s|%dC|%dm|rect=%.4f,%.4f,%.4f,%.4f|hot=%.4f,%.4f|ptz=%d,%d,%d",
                alarmTime, deviceIp, port, channel, subTypeName(), maxTemperature, targetDistance,
                rectX, rectY, rectWidth, rectHeight, pointX, pointY, panPos, tiltPos, zoomPos);
    }

    public String toDisplayString() {
        return "【" + subTypeName() + "】" + alarmTime + "\n"
                + "  设备 " + deviceIp + ":" + port + "  通道 " + channel + "\n"
                + "  最高温度 " + maxTemperature + "℃   目标距离 " + targetDistance + "m\n"
                + "  区域框 x=" + String.format(Locale.US, "%.4f", rectX)
                + " y=" + String.format(Locale.US, "%.4f", rectY)
                + " w=" + String.format(Locale.US, "%.4f", rectWidth)
                + " h=" + String.format(Locale.US, "%.4f", rectHeight) + "\n"
                + "  最高温点 x=" + String.format(Locale.US, "%.4f", pointX)
                + " y=" + String.format(Locale.US, "%.4f", pointY)
                + "  抓拍数据 " + picDataLen + " 字节\n"
                + "  预留转发报文：" + toForwardText() + "\n";
    }
}