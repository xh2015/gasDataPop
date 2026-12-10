package com.topsky.gasdatapop.utils;

import com.blankj.utilcode.util.LogUtils;

import java.io.ByteArrayOutputStream;

public class ModbusRtuParser {
    private static final String TAG = "ModbusRtuParser";
    private static final int FUNCTION_READ_HOLDING = 0x03;
    private static final int FUNCTION_READ_INPUT = 0x04;
    private static final int EXCEPTION_FLAG = 0x80;
    private static final int MAX_BYTE_COUNT = 250;

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final OnRegistersListener listener;

    public interface OnRegistersListener {
        void onRegisters(int slaveAddress, int[] registers);
    }

    public ModbusRtuParser(OnRegistersListener listener) {
        this.listener = listener;
    }

    public void feed(byte[] data) {
        buffer.write(data, 0, data.length);
        tryParse();
    }

    public void reset() {
        buffer.reset();
    }

    private void tryParse() {
        byte[] bytes = buffer.toByteArray();
        int pos = 0;

        while (pos < bytes.length) {
            if (bytes.length - pos < 4) {
                break;
            }

            int slave = bytes[pos] & 0xFF;
            int function = bytes[pos + 1] & 0xFF;

            boolean validSlave = slave >= 1 && slave <= 247;
            boolean validFunction = function == FUNCTION_READ_HOLDING
                    || function == FUNCTION_READ_INPUT
                    || (function & EXCEPTION_FLAG) != 0;

            if (!validSlave || !validFunction) {
                pos++;
                continue;
            }

            if ((function & EXCEPTION_FLAG) != 0) {
                if (bytes.length - pos < 5) {
                    break;
                }
                if (!checkCrc(bytes, pos, 3)) {
                    pos++;
                    continue;
                }
                LogUtils.w(TAG, "Modbus异常响应 slave=" + slave + " code=" + (bytes[pos + 2] & 0xFF));
                pos += 5;
                continue;
            }

            int byteCount = bytes[pos + 2] & 0xFF;
            if (byteCount <= 0 || byteCount > MAX_BYTE_COUNT || (byteCount & 0x01) != 0) {
                pos++;
                continue;
            }

            int frameLen = 3 + byteCount + 2;
            if (bytes.length - pos < frameLen) {
                break;
            }

            if (!checkCrc(bytes, pos, frameLen - 2)) {
                LogUtils.w(TAG, "Modbus CRC校验失败,跳过 pos=" + pos);
                pos++;
                continue;
            }

            int registerCount = byteCount / 2;
            int[] registers = new int[registerCount];
            for (int i = 0; i < registerCount; i++) {
                int high = bytes[pos + 3 + i * 2] & 0xFF;
                int low = bytes[pos + 4 + i * 2] & 0xFF;
                registers[i] = (high << 8) | low;
            }

            if (listener != null) {
                listener.onRegisters(slave, registers);
            }

            pos += frameLen;
        }

        if (pos > 0) {
            byte[] remaining = new byte[bytes.length - pos];
            System.arraycopy(bytes, pos, remaining, 0, remaining.length);
            buffer.reset();
            buffer.write(remaining, 0, remaining.length);
        }
    }

    private boolean checkCrc(byte[] bytes, int pos, int len) {
        int crc = crc16(bytes, pos, len);
        int expected = ((bytes[pos + len + 1] & 0xFF) << 8) | (bytes[pos + len] & 0xFF);
        return crc == expected;
    }

    private static int crc16(byte[] data, int offset, int len) {
        int crc = 0xFFFF;
        for (int i = 0; i < len; i++) {
            crc ^= data[offset + i] & 0xFF;
            for (int j = 0; j < 8; j++) {
                if ((crc & 0x0001) != 0) {
                    crc = (crc >> 1) ^ 0xA001;
                } else {
                    crc >>= 1;
                }
            }
        }
        return crc & 0xFFFF;
    }

    public static byte[] buildReadHoldingCmd(int slaveAddress, int startAddress, int registerCount) {
        byte[] cmd = new byte[8];
        cmd[0] = (byte) slaveAddress;
        cmd[1] = (byte) FUNCTION_READ_HOLDING;
        cmd[2] = (byte) (startAddress >> 8);
        cmd[3] = (byte) startAddress;
        cmd[4] = (byte) (registerCount >> 8);
        cmd[5] = (byte) registerCount;
        int crc = crc16(cmd, 0, 6);
        cmd[6] = (byte) (crc & 0xFF);
        cmd[7] = (byte) (crc >> 8);
        return cmd;
    }
}