/*  Copyright (C) 2024 Damien Gaignon, Martin.JM

    This file is part of Gadgetbridge (AGPL-3.0-or-later). Ported to bandcore. */
package io.github.bandbridge.core.proto.packets;

import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.HuaweiTLV;

/** Service 0x0b: the band can ask the phone to ring itself. */
public class FindPhone {
    public static final byte id = 0x0b;

    public static class Response extends HuaweiPacket {
        public static final byte id = 0x01;
        public boolean start = false;

        public Response(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = FindPhone.id;
            this.commandId = id;
            this.isEncrypted = false;
        }

        @Override public void parseTlv() throws ParseException {
            if (tlv != null && tlv.contains(0x01)) start = tlv.getBoolean(0x01, false);
        }
    }

    /** Tell the band we acknowledged / stopped ringing. */
    public static class StopRequest extends HuaweiPacket {
        public static final byte id = 0x02;

        public StopRequest(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = FindPhone.id;
            this.commandId = id;
            this.tlv = new HuaweiTLV().put(0x01, (byte) 2);
            this.isSliced = false;
            this.complete = true;
        }
    }
}
