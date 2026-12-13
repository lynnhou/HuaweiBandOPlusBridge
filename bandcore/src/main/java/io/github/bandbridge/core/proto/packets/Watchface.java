/* Ported from Gadgetbridge Huawei Alarms/Watchface protocol classes (AGPL-3.0-or-later).
   Huawei watch face service 0x27 — ported for bandcore. */
package io.github.bandbridge.core.proto.packets;

import java.util.ArrayList;
import java.util.List;

import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.HuaweiTLV;

/** Huawei watch face service 0x27 (joyofit / GB Watchface.java port). */
public class Watchface {
    public static final byte id = 0x27;

    public static class WatchfaceDeviceParams {
        public String maxVersion = "";
        public int width = 0;
        public int height = 0;
        public byte supportFileType = 1;
        public byte sort = 1;
        public String otherWatchfaceVersions = "";
        public int capabilityWord = 0;   // tag 0x11 bit0=试用 bit3=表盘联合 bit7?=签名校验
        public boolean signatureCheck() { return (capabilityWord & 0x08) != 0; }
    }

    public static class InstalledWatchfaceInfo {
        public String fileName;
        public String version;
        public byte type;
        public byte expandedType = 0;
        public InstalledWatchfaceInfo(HuaweiTLV tlv) throws HuaweiPacket.ParseException {
            this.fileName = tlv.getString(0x03);
            this.version = tlv.getString(0x04);
            this.type = tlv.getByte(0x05);
            if (tlv.contains(0x07)) this.expandedType = tlv.getByte(0x07);
        }
        public boolean isCurrent() { return (type & 1) == 1; }
        public boolean isFactory() { return ((type >> 1) & 1) == 1; }
        public boolean isEditable() { return ((type >> 3) & 1) == 1; }
        public boolean isVideo() { return ((type >> 4) & 1) == 1; }
        public boolean isPhoto() { return ((type >> 5) & 1) == 1; }
        public boolean isTryout() { return ((type >> 6) & 1) == 1; }
    }

    /** 0x27/0x01 — device params: screen size, max face version, capability word. */
    public static class WatchfaceParams {
        public static final byte id = 0x01;

        public static class Request extends HuaweiPacket {
            public Request(ParamsProvider paramsProvider) {
                super(paramsProvider);
                this.serviceId = Watchface.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV().put(0x01).put(0x02).put(0x03).put(0x04).put(0x05).put(0x0e).put(0x0f);
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public WatchfaceDeviceParams params = new WatchfaceDeviceParams();

            public Response(ParamsProvider paramsProvider) { super(paramsProvider); }

            @Override public void parseTlv() throws HuaweiPacket.ParseException {
                params.maxVersion = tlv.getString(0x01);
                params.width = tlv.getAsInteger(0x02);
                params.height = tlv.getAsInteger(0x03);
                params.supportFileType = tlv.getByte(0x04);
                params.sort = tlv.getByte(0x05);
                if (tlv.contains(0x06)) params.otherWatchfaceVersions = tlv.getString(0x06);
                if (tlv.contains(0x11)) params.capabilityWord = tlv.getAsInteger(0x11);
            }
        }
    }

    /** 0x27/0x02 — installed face list. */
    public static class DeviceWatchInfo {
        public static final byte id = 0x02;

        public static class Request extends HuaweiPacket {
            public Request(ParamsProvider paramsProvider) {
                super(paramsProvider);
                this.serviceId = Watchface.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV().put(0x01).put(0x06, (byte) 0x03);
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public List<InstalledWatchfaceInfo> watchfaceInfoList = new ArrayList<>();

            public Response(ParamsProvider paramsProvider) { super(paramsProvider); }

            @Override public void parseTlv() throws HuaweiPacket.ParseException {
                watchfaceInfoList.clear();
                HuaweiTLV box = tlv.getObject(0x81);
                if (box == null) return;
                for (HuaweiTLV item : box.getObjects(0x82)) watchfaceInfoList.add(new InstalledWatchfaceInfo(item));
            }
        }
    }

    /** 0x27/0x03 — install announce / activate / delete. */
    public static class WatchfaceOperation {
        public static final byte id = 0x03;

        public static class Request extends HuaweiPacket {
            public Request(ParamsProvider paramsProvider, int faceId, String version, int operation, String signature) {
                super(paramsProvider);
                this.serviceId = Watchface.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV()
                        .put(0x01, faceId)
                        .put(0x02, version)
                        .put(0x03, operation);
                if (signature != null && !signature.isEmpty()) this.tlv.put(0x08, signature);
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public int needReceive = 0;   // tag 0x04: 1 = band wants the file
            public int status = 0;       // tag 0x7f

            public Response(ParamsProvider paramsProvider) { super(paramsProvider); }

            @Override public void parseTlv() throws HuaweiPacket.ParseException {
                needReceive = tlv.getAsInteger(0x04, 0);
                status = tlv.getAsInteger(0x7f, 0);
            }
        }
    }

    /** 0x27/0x05 — band confirmation (type 2 = transfer success). */
    public static class WatchfaceConfirm {
        public static final byte id = 0x05;

        public static class Response extends HuaweiPacket {
            public int faceId = 0;
            public int version = 0;
            public int reportType = 0;   // 2 = transfer success, 3 = deleted, 6 = trial end

            public Response(ParamsProvider paramsProvider) { super(paramsProvider); }

            @Override public void parseTlv() throws HuaweiPacket.ParseException {
                faceId = tlv.getAsInteger(0x01, 0);
                version = tlv.getAsInteger(0x02, 0);
                reportType = tlv.getAsInteger(0x03, 0);
            }
        }

        public static class Request extends HuaweiPacket {
            public Request(ParamsProvider paramsProvider) {
                super(paramsProvider);
                this.serviceId = Watchface.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV().put(0x7f, 0x000186A0).put(0x01).put(0x02);
                this.complete = true;
            }
        }
    }
}
