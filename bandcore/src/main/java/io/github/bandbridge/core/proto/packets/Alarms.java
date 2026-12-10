/*  Copyright (C) 2024 Damien Gaignon, Martin.JM

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.

    Ported to the self-contained bandcore protocol layer (AGPL-3.0-or-later). */
package io.github.bandbridge.core.proto.packets;

import java.util.ArrayList;
import java.util.List;

import io.github.bandbridge.core.proto.HuaweiPacket;
import io.github.bandbridge.core.proto.HuaweiTLV;

/** Huawei alarm service 0x08: five event alarms plus one smart (wake-up) alarm. */
public class Alarms {
    public static final byte id = 0x08;

    /** Repeat bitmask: Mon=1, Tue=2, ... Sun=64. */
    public static final int REPEAT_MAX = 127;
    public static final int EVENT_SLOTS = 5;

    public static class EventAlarm {
        public byte index;
        public boolean status;
        public byte startHour = -1;
        public byte startMinute = -1;
        public byte repeat;
        public String name = "Alarm";

        public EventAlarm(HuaweiTLV tlv) throws HuaweiPacket.ParseException {
            this.index = tlv.getByte(0x03);
            if (tlv.contains(0x04)) this.status = tlv.getBoolean(0x04);
            if (this.status || tlv.contains(0x05)) {
                short t = tlv.getShort(0x05, (short) 0);
                this.startHour = (byte) ((t >> 8) & 0xFF);
                this.startMinute = (byte) (t & 0xFF);
            }
            if (tlv.contains(0x06)) this.repeat = tlv.getByte(0x06);
            if (tlv.contains(0x07)) this.name = tlv.getString(0x07);
        }

        public EventAlarm(byte index, boolean status, byte hour, byte minute, byte repeat, String name) {
            this.index = index;
            this.status = status;
            this.startHour = hour;
            this.startMinute = minute;
            this.repeat = repeat;
            this.name = name == null || name.isEmpty() ? "Alarm" : name;
        }

        public HuaweiTLV asTlv() {
            return new HuaweiTLV()
                    .put(0x03, index)
                    .put(0x04, status)
                    .put(0x05, (short) (((startHour & 0xFF) << 8) | (startMinute & 0xFF)))
                    .put(0x06, repeat)
                    .put(0x07, name);
        }
    }

    public static class SmartAlarm {
        public byte index = 1;
        public boolean status;
        public byte startHour;
        public byte startMinute;
        public byte repeat;
        public byte aheadTime;

        public SmartAlarm(HuaweiTLV tlv) throws HuaweiPacket.ParseException {
            this.index = tlv.getByte(0x03, (byte) 1);
            this.status = tlv.getBoolean(0x04, false);
            short t = tlv.getShort(0x05, (short) 0);
            this.startHour = (byte) ((t >> 8) & 0xFF);
            this.startMinute = (byte) (t & 0xFF);
            this.repeat = tlv.getByte(0x06, (byte) 0);
            this.aheadTime = tlv.getByte(0x07, (byte) 0);
        }

        public SmartAlarm(boolean status, byte hour, byte minute, byte repeat, byte aheadTime) {
            this.status = status;
            this.startHour = hour;
            this.startMinute = minute;
            this.repeat = repeat;
            this.aheadTime = aheadTime;
        }

        public HuaweiTLV asTlv() {
            return new HuaweiTLV()
                    .put(0x03, index)
                    .put(0x04, status)
                    .put(0x05, (short) (((startHour & 0xFF) << 8) | (startMinute & 0xFF)))
                    .put(0x06, repeat)
                    .put(0x07, aheadTime);
        }
    }

    /** 0x08/0x01 — write all event alarms; an empty list clears every slot. */
    public static class EventAlarmsRequest extends HuaweiPacket {
        public static final byte id = 0x01;
        private final HuaweiTLV alarms = new HuaweiTLV();

        public EventAlarmsRequest(ParamsProvider paramsProvider) {
            super(paramsProvider);
            this.serviceId = Alarms.id;
            this.commandId = id;
            this.isSliced = false;
        }

        public void addEventAlarm(EventAlarm alarm) {
            alarms.put(0x82, alarm.asTlv());
        }

        @Override
        public List<byte[]> serialize() throws CryptoException {
            if (alarms.get().isEmpty()) {
                // Gadgetbridge: the band clears all slots when only a bare index-1 entry is sent.
                alarms.put(0x82, new HuaweiTLV().put(0x03, (byte) 0x01));
            }
            this.tlv = new HuaweiTLV().put(0x81, alarms);
            this.complete = true;
            return super.serialize();
        }
    }

    /** 0x08/0x02 — write the single smart alarm. */
    public static class SmartAlarmRequest extends HuaweiPacket {
        public static final byte id = 0x02;

        public SmartAlarmRequest(ParamsProvider paramsProvider, SmartAlarm smart) {
            super(paramsProvider);
            this.serviceId = Alarms.id;
            this.commandId = id;
            this.tlv = new HuaweiTLV().put(0x81, new HuaweiTLV().put(0x82, smart.asTlv()));
            this.isSliced = false;
            this.complete = true;
        }
    }

    public static class EventAlarmsList {
        public static final byte id = 0x03;

        public static class Request extends HuaweiPacket {
            public Request(ParamsProvider paramsProvider) {
                super(paramsProvider);
                this.serviceId = Alarms.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV().put(0x01);
                this.isSliced = false;
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public final List<EventAlarm> eventAlarms = new ArrayList<>();

            public Response(ParamsProvider paramsProvider) { super(paramsProvider); }

            @Override public void parseTlv() throws ParseException {
                eventAlarms.clear();
                HuaweiTLV box = tlv.getObject(0x81);
                if (box == null) return;
                for (HuaweiTLV item : box.getObjects(0x82)) eventAlarms.add(new EventAlarm(item));
            }
        }
    }

    public static class SmartAlarmList {
        public static final byte id = 0x04;

        public static class Request extends HuaweiPacket {
            public Request(ParamsProvider paramsProvider) {
                super(paramsProvider);
                this.serviceId = Alarms.id;
                this.commandId = id;
                this.tlv = new HuaweiTLV().put(0x01);
                this.isSliced = false;
                this.complete = true;
            }
        }

        public static class Response extends HuaweiPacket {
            public SmartAlarm smartAlarm;

            public Response(ParamsProvider paramsProvider) { super(paramsProvider); }

            @Override public void parseTlv() throws ParseException {
                HuaweiTLV box = tlv.getObject(0x81);
                smartAlarm = box != null && box.contains(0x82)
                        ? new SmartAlarm(box.getObject(0x82)) : null;
            }
        }
    }
}
