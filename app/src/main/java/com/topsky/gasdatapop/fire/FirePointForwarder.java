package com.topsky.gasdatapop.fire;

import android.content.Context;
import android.util.Log;

import com.yujing.yserialport.YSerialPort;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 火点信息转发到单片机的预留接口。
 * 后续接串口/USB 转串口/蓝牙/TCP 时，实现这个接口并在 MainActivity 里 setForwarder() 即可，
 * 报警解析与 UI 展示逻辑不需要改动。
 */
public interface FirePointForwarder {

    /** 返回 true 表示已成功发出（或已按当前策略处理） */
    boolean send(FirePoint point);

    /** 释放串口等硬件资源，服务销毁时调用 */
    default void close() {
    }

    /** 转发过程中的状态文案，供界面日志显示 */
    interface LogSink {
        void log(String tag, String message);
    }

    /** 当前实现：只打印日志，不动硬件。 */
    class LogOnlyForwarder implements FirePointForwarder {
        private static final String TAG = "FireEyeForwarder";

        @Override
        public boolean send(FirePoint point) {
            Log.i(TAG, "预留转发（未实际发送）: " + point.toForwardText());
            return true;
        }
    }

    /**
     * 串口转发：把火点报警的最高温点与矩形按协议写入串口。
     * 协议：AA | X | Y | rectX | rectY | rectWidth | rectHeight | SUM | BB，
     * 数据项为归一化坐标放大 1000 倍后的 2 字节无符号大端整数，SUM 为前面所有字节和的低 8 位。
     */
    class SerialPortForwarder implements FirePointForwarder {
        private static final String TAG = "SerialForwarder";

        /** 数值放大倍数：单片机侧除以该值即可还原归一化小数 */
        private static final int SCALE = 1000;
        private static final byte HEAD = (byte) 0xAA;
        private static final byte TAIL = (byte) 0xBB;
        /** 1 头帧 + 6 个数据项 × 2 字节 + 1 校验和 + 1 尾帧 */
        private static final int FRAME_LENGTH = 15;

        private final Context context;
        private final String device;
        private final String baudRate;
        private final LogSink logSink;
        private final ExecutorService writer = Executors.newSingleThreadExecutor();

        private YSerialPort serialPort;
        private volatile boolean opened;
        private volatile boolean closed;

        public SerialPortForwarder(Context context, String device, String baudRate, LogSink logSink) {
            this.context = context.getApplicationContext();
            this.device = device;
            this.baudRate = baudRate;
            this.logSink = logSink;
        }

        /** 打开串口，失败原因会通过 LogSink 回传 */
        public void open() {
            if (opened || closed) {
                return;
            }
            serialPort = new YSerialPort(context, device, baudRate);
            serialPort.setErrorListener(new YSerialPort.ErrorListener() {
                @Override
                public void error(String error) {
                    report("打开 " + device + " 失败：" + error);
                }
            });
            serialPort.start();
            if (serialPort.getSerialPort() == null) {
                // start() 内部吞掉了异常，这里只能靠是否拿到 SerialPort 判断
                report("串口 " + device + " 打开失败，请检查设备节点与权限");
                return;
            }
            opened = true;
            report("串口 " + device + " 已打开，波特率 " + baudRate);
        }

        @Override
        public boolean send(final FirePoint point) {
            if (closed || !opened) {
                byte[] payload = buildPayload(point);
                Log.i(TAG, "串口未打开，本次转发被丢弃，报文：" + toHex(payload));
                report("串口未打开，本次转发被丢弃");
                return false;
            }
            writer.execute(new Runnable() {
                @Override
                public void run() {
                    byte[] payload = buildPayload(point);
                    boolean ok = serialPort.sendSynchronization(payload);
                    Log.i(TAG, (ok ? "已发送 " : "发送失败 ") + toHex(payload));
                    report((ok ? "串口已发送 " : "串口发送失败 ") + toHex(payload));
                }
            });
            return true;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            writer.shutdown();
            try {
                writer.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (serialPort != null) {
                serialPort.onDestroy();
                serialPort = null;
            }
            opened = false;
            Log.i(TAG, "串口已关闭");
        }

        /**
         * 报文格式（共 15 字节）：
         * <pre>
         * AA | X | Y | rectX | rectY | rectWidth | rectHeight | SUM | BB
         * </pre>
         * 六个数据项均为 2 字节无符号整数（0~65535，大端），值是归一化坐标放大 1000 倍，
         * 单片机侧除以 1000 即可还原成小数；SUM 为前面所有字节（含头帧、不含校验和与尾帧）
         * 相加后的低 8 位；尾帧固定 BB。
         * <p>
         * 例：x=0.4630 → 463 → 0x01CF → 字节 01 CF。
         */
        private static byte[] buildPayload(FirePoint point) {
            byte[] frame = new byte[FRAME_LENGTH];
            frame[0] = HEAD;
            putScaled(frame, 1, point.pointX);
            putScaled(frame, 3, point.pointY);
            putScaled(frame, 5, point.rectX);
            putScaled(frame, 7, point.rectY);
            putScaled(frame, 9, point.rectWidth);
            putScaled(frame, 11, point.rectHeight);
            frame[13] = (byte) (checksum(frame, 0, 13) & 0xFF);
            frame[14] = TAIL;
            return frame;
        }

        /** 放大 1000 倍后按 2 字节无符号大端写入（高字节在前） */
        private static void putScaled(byte[] frame, int offset, float normalized) {
            int value = scaleToUInt16(normalized);
            frame[offset] = (byte) ((value >> 8) & 0xFF);
            frame[offset + 1] = (byte) (value & 0xFF);
        }

        private static int scaleToUInt16(float normalized) {
            float scaled = normalized * SCALE;
            if (scaled <= 0f) {
                return 0;
            }
            if (scaled >= 65535f) {
                return 65535;
            }
            return Math.round(scaled);
        }

        /** 累加 [from, to) 区间内的字节，返回低 8 位 */
        private static int checksum(byte[] frame, int from, int to) {
            int sum = 0;
            for (int i = from; i < to; i++) {
                sum += frame[i] & 0xFF;
            }
            return sum & 0xFF;
        }

        private static String toHex(byte[] data) {
            StringBuilder sb = new StringBuilder(data.length * 3);
            for (int i = 0; i < data.length; i++) {
                if (i > 0) {
                    sb.append(' ');
                }
                sb.append(String.format(Locale.US, "%02X", data[i] & 0xFF));
            }
            return sb.toString();
        }

        private void report(String message) {
            Log.i(TAG, message);
            if (logSink != null) {
                logSink.log("串口", message);
            }
        }
    }
}