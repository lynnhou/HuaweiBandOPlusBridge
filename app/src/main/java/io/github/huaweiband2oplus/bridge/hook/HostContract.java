package io.github.huaweiband2oplus.bridge.hook;

import android.content.Context;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Reflection bridge to OPPO Health's internal data API.
 * Provides access to SportHealthDataAPI, model classes, and insert/read methods.
 *
 * Adapted from Miband-OPlusBridge's HostContract (AGPL-3.0-or-later).
 */
final class HostContract {
    final ClassLoader loader;
    final Context context;

    private Object apiInstance;
    private Method apiGetter;
    private Object companion;
    private Method accountGetter;
    private String publishedAccount;
    private String deviceId;

    private Class<?> readClass, deleteClass, insertClass;
    private Method readMethod, insertMethod, deleteMethod;

    HostContract(ClassLoader loader, Context context) {
        this.loader = loader;
        this.context = context.getApplicationContext();
    }

    Object api() {
        if (apiInstance != null) return apiInstance;
        try {
            Class<?> apiClass = Class.forName("com.heytap.databaseengine.api.SportHealthDataAPI", false, loader);
            apiGetter = apiClass.getMethod("getInstance");
            apiInstance = apiGetter.invoke(null);
            return apiInstance;
        } catch (Exception e) {
            return null;
        }
    }

    String account() {
        if (publishedAccount != null) return publishedAccount;
        try {
            // Try legacy account getter
            Class<?> companionClass = Class.forName("com.heytap.health.SportHealthCompanion", false, loader);
            companion = companionClass.getMethod("getInstance").invoke(null);
            accountGetter = companion.getClass().getMethod("getSsoId");
            String account = (String) accountGetter.invoke(companion);
            if (account != null && !account.isBlank()) {
                publishedAccount = account;
                return account;
            }
        } catch (Exception ignored) {}
        return null;
    }

    void setAccount(String account) {
        this.publishedAccount = account;
    }

    String deviceId() {
        return deviceId;
    }

    void setDeviceId(String id) {
        this.deviceId = id;
    }

    /**
     * Insert rows into a health data table.
     */
    void insertRows(Object api, int table, List<Object> rows) throws Exception {
        Class<?> optionClass = Class.forName("com.heytap.databaseengine.option.DataInsertOption", false, loader);
        Object option = optionClass.getConstructor().newInstance();
        optionClass.getMethod("setDataTable", int.class).invoke(option, table);
        optionClass.getMethod("setData", List.class).invoke(option, rows);
        Class<?> apiClass = Class.forName("com.heytap.databaseengine.api.SportHealthDataAPI", false, loader);
        apiClass.getMethod("insertSportHealthData", optionClass).invoke(api, option);
    }

    /**
     * Read rows from a health data table.
     */
    List<?> readRows(Object api, int table, String account, String device,
                     long start, long end, int mode, boolean ascending) throws Exception {
        Class<?> optionClass = Class.forName("com.heytap.databaseengine.option.DataReadOption", false, loader);
        Object option = optionClass.getConstructor().newInstance();
        optionClass.getMethod("setDataTable", int.class).invoke(option, table);
        optionClass.getMethod("setSsoid", String.class).invoke(option, account);
        optionClass.getMethod("setDeviceUniqueId", String.class).invoke(option, device);
        optionClass.getMethod("setStartTime", long.class).invoke(option, start);
        optionClass.getMethod("setEndTime", long.class).invoke(option, end);
        Class<?> apiClass = Class.forName("com.heytap.databaseengine.api.SportHealthDataAPI", false, loader);
        Object result = apiClass.getMethod("readSportHealthData", optionClass).invoke(api, option);
        if (result instanceof List) return (List<?>) result;
        return List.of();
    }

    List<?> readStepDays(Object api, String account, long start, long end, int mode) throws Exception {
        return readRows(api, 1002, account, deviceId, start, end, mode, false);
    }

    /**
     * Sync data to cloud.
     */
    void syncCloud(Object api, int table) throws Exception {
        Class<?> apiClass = Class.forName("com.heytap.databaseengine.api.SportHealthDataAPI", false, loader);
        apiClass.getMethod("syncCloud", int.class).invoke(api, table);
    }
}
