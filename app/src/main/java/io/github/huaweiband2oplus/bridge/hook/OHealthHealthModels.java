package io.github.huaweiband2oplus.bridge.hook;

import io.github.huaweiband2oplus.bridge.data.HealthRecord;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * OPPO Health model classes for heart rate, SpO2, and stress data.
 * Uses reflection to create model instances and write to tables 1008, 1014, 1017.
 *
 * Adapted from Miband-OPlusBridge's OHealthHealthModels (AGPL-3.0-or-later).
 */
final class OHealthHealthModels {
    enum Kind {
        HEART("heart_rate", 1008, "com.heytap.databaseengine.model.HeartRate", "HeartRate"),
        OXYGEN("spo2", 1014,
                "com.heytap.databaseengine.model.bloodoxygensaturation.BloodOxygenSaturation",
                "BloodOxygenSaturation"),
        STRESS("stress", 1017, "com.heytap.databaseengine.model.stress.Stress", "Stress");

        final String kind;
        final int table;
        final String modelName;
        final String accessor;

        Kind(String kind, int table, String modelName, String accessor) {
            this.kind = kind;
            this.table = table;
            this.modelName = modelName;
            this.accessor = accessor;
        }

        static Kind of(HealthRecord record) {
            return switch (record.kind) {
                case "heart_rate" -> HEART;
                case "spo2" -> OXYGEN;
                case "stress" -> STRESS;
                default -> throw new IllegalArgumentException("UNSUPPORTED_IMPORT_KIND");
            };
        }

        int type(HealthRecord record) {
            if (!kind.equals(record.kind)) throw new IllegalArgumentException("IMPORT_KIND_MISMATCH");
            switch (record.measurementMode) {
                case "continuous":
                    return this == OXYGEN ? 10 : 0;
                case "manual":
                    return this == STRESS ? 1 : 3;
                case "sleep":
                    if (this == STRESS) throw new IllegalArgumentException("UNSUPPORTED");
                    return this == HEART ? 5 : 1;
                case "resting":
                    if (this != HEART) throw new IllegalArgumentException("UNSUPPORTED");
                    return 1;
                case "walking":
                    if (this != HEART) throw new IllegalArgumentException("UNSUPPORTED");
                    return 4;
                default:
                    throw new IllegalArgumentException("UNSUPPORTED_IMPORT_MODE");
            }
        }
    }

    final Kind kind;
    private final Class<?> modelClass;
    private final Constructor<?> constructor;
    private final Method setAccount, setDevice, setTime, setDisplay, setSync, setType, setValue;
    private Method setReliability = null;

    OHealthHealthModels(Kind kind, ClassLoader loader) throws ReflectiveOperationException {
        this.kind = kind;
        modelClass = Class.forName(kind.modelName, false, loader);
        constructor = modelClass.getConstructor();
        setAccount = modelClass.getMethod("setSsoid", String.class);
        setDevice = modelClass.getMethod("setDeviceUniqueId", String.class);
        setTime = modelClass.getMethod("setDataCreatedTimestamp", long.class);
        setDisplay = modelClass.getMethod("setDisplay", int.class);
        setSync = modelClass.getMethod("setSyncStatus", int.class);
        setType = modelClass.getMethod("set" + kind.accessor + "Type", int.class);
        setValue = modelClass.getMethod("set" + kind.accessor + "Value", int.class);
        try {
            setReliability = modelClass.getMethod("setReliability", Integer.class);
        } catch (NoSuchMethodException e) {
            setReliability = null;
        }
    }

    Object create(String account, HealthRecord record) throws ReflectiveOperationException {
        int type = kind.type(record);
        Object model = constructor.newInstance();
        setAccount.invoke(model, account);
        setDevice.invoke(model, record.deviceId);
        setTime.invoke(model, record.startMs);
        setDisplay.invoke(model, 1);
        setSync.invoke(model, 0);
        setType.invoke(model, type);
        setValue.invoke(model, record.value.intValue());
        if (setReliability != null && kind == Kind.HEART) {
            setReliability.invoke(model, Integer.valueOf(1));
        }
        return model;
    }
}
