package io.github.huaweiband2oplus.bridge.protocol;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Huawei BLE packet framing: [0x5A] [2-byte length] [fragment flag] [serviceID] [commandID] [TLV payload] [CRC16]
 * Based on Gadgetbridge's HuaweiPacket.java (AGPL-3.0-or-later).
 */
public final class HuaweiPacket {
    private HuaweiPacket() {}

    public int serviceId;
    public int commandId;
    public byte[] payload;
    public int fragmentFlag;

    /**
     * Parse a raw BLE notification/indication payload into a HuaweiPacket.
     * Returns null if the packet is invalid.
     */
    public static HuaweiPacket parse(byte[] data) {
        if (data == null || data.length < 7) return null;
        if ((data[0] & 0xFF) != HuaweiConstants.MAGIC) return null;

        int length = ((data[1] & 0xFF) << 8) | (data[2] & 0xFF);
        if (length != data.length - 2) return null; // length excludes CRC16

        HuaweiPacket pkt = new HuaweiPacket();
        pkt.fragmentFlag = data[3] & 0xFF;
        pkt.serviceId = data[4] & 0xFF;
        pkt.commandId = data[5] & 0xFF;

        // Payload is between header (6 bytes) and CRC16 (2 bytes)
        int payloadLen = data.length - 8;
        if (payloadLen > 0) {
            pkt.payload = new byte[payloadLen];
            System.arraycopy(data, 6, pkt.payload, 0, payloadLen);
        } else {
            pkt.payload = new byte[0];
        }
        return pkt;
    }

    /**
     * Build a complete Huawei packet from service ID, command ID, and TLV payload.
     */
    public static byte[] build(int serviceId, int commandId, byte[] tlvPayload) {
        return build(serviceId, commandId, tlvPayload, HuaweiConstants.FRAGMENT_SINGLE);
    }

    public static byte[] build(int serviceId, int commandId, byte[] tlvPayload, int fragmentFlag) {
        int payloadLen = tlvPayload != null ? tlvPayload.length : 0;
        int totalLen = 6 + payloadLen + 2; // header + payload + CRC16
        ByteBuffer buf = ByteBuffer.allocate(totalLen).order(ByteOrder.LITTLE_ENDIAN);
        buf.put((byte) HuaweiConstants.MAGIC);
        buf.putShort((short) (totalLen - 2)); // length field excludes CRC
        buf.put((byte) fragmentFlag);
        buf.put((byte) serviceId);
        buf.put((byte) commandId);
        if (tlvPayload != null) buf.put(tlvPayload);
        // CRC16 over everything except the CRC itself
        byte[] array = buf.array();
        short crc = crc16(array, 0, totalLen - 2);
        buf.putShort(crc);
        return array;
    }

    /**
     * Build a TLV-encoded payload from tag-value pairs.
     */
    public static byte[] buildTLV(int[][] tagValues) {
        ByteBuffer buf = ByteBuffer.allocate(256);
        for (int[] tv : tagValues) {
            int tag = tv[0];
            byte[] value = new byte[tv.length - 1];
            for (int i = 1; i < tv.length; i++) value[i - 1] = (byte) tv[i];
            buf.put((byte) tag);
            buf.put(value);
        }
        buf.flip();
        byte[] result = new byte[buf.remaining()];
        buf.get(result);
        return result;
    }

    /**
     * Parse TLV payload into a list of (tag, value) pairs.
     */
    public static List<int[]> parseTLV(byte[] payload) {
        List<int[]> result = new ArrayList<>();
        if (payload == null || payload.length == 0) return result;
        int pos = 0;
        while (pos < payload.length) {
            int tag = payload[pos] & 0xFF;
            pos++;
            if (pos >= payload.length) break;
            // Value length is implicit: read until next tag or end
            // For Huawei protocol, TLV values are typically 1-4 bytes
            // We collect the remaining bytes as the value
            int valueLen = 1; // default
            if (tag == HuaweiConstants.TLV_AUTH_INFO || tag == HuaweiConstants.TLV_STEP_START_TIME) {
                valueLen = 4;
            } else if (tag == HuaweiConstants.TLV_IV) {
                valueLen = 16;
            } else if (tag == HuaweiConstants.TLV_CIPHERTEXT) {
                valueLen = payload.length - pos; // rest of payload
            }
            if (pos + valueLen > payload.length) valueLen = payload.length - pos;
            int[] tv = new int[1 + valueLen];
            tv[0] = tag;
            for (int i = 0; i < valueLen; i++) {
                tv[i + 1] = payload[pos + i] & 0xFF;
            }
            result.add(tv);
            pos += valueLen;
        }
        return result;
    }

    /**
     * CRC16 calculation (CCITT-FALSE variant used by Huawei).
     */
    private static short crc16(byte[] data, int offset, int length) {
        int crc = 0xFFFF;
        for (int i = offset; i < offset + length; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int j = 0; j < 8; j++) {
                if ((crc & 0x8000) != 0) {
                    crc = (crc << 1) ^ 0x1021;
                } else {
                    crc <<= 1;
                }
            }
        }
        return (short) (crc & 0xFFFF);
    }
}
