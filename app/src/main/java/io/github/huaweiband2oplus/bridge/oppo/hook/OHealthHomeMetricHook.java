// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedHelpers;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Asks home cards already on screen to read again, and replaces the step number the step card
 * publishes with the band's total.
 *
 * <p>The step card takes its big number from a today-total LiveData that
 * {@code StepCardViewModel$fetchTodayDbStep$1} fills from a table 1002 aggregate read with
 * {@code setReadSportMode(-2)}. That aggregate adds the phone's own pedometer minutes to every
 * device row, so the band's total arrives on screen already summed with the phone's. Rewriting the
 * value on the way into that one LiveData shows the band's number without touching the database,
 * and the other three LiveData fields (goal, chart, calendar detail) keep the host's values.</p>
 */
public final class OHealthHomeMetricHook {
    private static final String HOST = "com.heytap.health";
    private static final String BASE = "com.heytap.health.main.card.common.HealthBaseCard";
    private static final String BASE_6117 = "mz.c";
    private static final String CARD_PREFIX = "com.heytap.health.main.card.";
    /** ViewModel behind the home step card. Current builds name the field {@code todayDbStep}. */
    private static final String STEP_VIEW_MODEL = "com.heytap.health.main.viewmodel.StepCardViewModel";
    private static final String[] STEP_TOTAL_FIELDS = {"todayDbStep", "m"};
    /**
     * The four-ring card that the home screen actually draws. Current builds name the LiveData
     * {@code data}; the bean it carries has the step field used for the big number.
     */
    private static final String RING_VIEW_MODEL = "com.heytap.health.daily.viewmodel.DailyActivityCardViewModel";
    private static final String[] RING_FIELDS = {"data", "j"};
    /** Bean published by that LiveData, and the field inside it that holds the big number. */
    private static final String RING_BEAN = "com.heytap.health.daily.bean.DailyActivityDayBean";
    private static final String RING_STEP_NAME = "currentStep";
    private static volatile Field RING_STEP;
    private static volatile Method RING_STEP_SET;
    private static final WeakHashMap<Object, Boolean> CARDS = new WeakHashMap<>();
    /** Today-total LiveData instances already hooked, keyed by identity so a rebuild rebinds. */
    private static final Set<Object> STEP_TOTALS = Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile boolean renamedBuild;
    private static boolean installed;
    private static Handler main;
    private static boolean reloadPosted;
    private static final XC_MethodHook BIND = new XC_MethodHook() {
        @Override protected void afterHookedMethod(MethodHookParam param) {
            Object card = param.thisObject;
            if (card == null) return;
            try {
                synchronized (OHealthHomeMetricHook.class) {
                    CARDS.put(card, Boolean.TRUE);
                }
            } catch (Throwable failure) {
                HookRuntime.log("OHEALTH_HOME_RELOAD_HOOK_FAIL");
            }
        }
    };

    private OHealthHomeMetricHook() {}

    static boolean shouldInstall(String packageName, String processName) {
        return HOST.equals(packageName) && HOST.equals(processName);
    }

    public static synchronized void install(Context supplied, ClassLoader loader) {
        if (installed || supplied == null
                || !shouldInstall(supplied.getPackageName(), android.app.Application.getProcessName())) return;
        // Independent of the card-refresh hooks below: the step total must be replaced even when the
        // card base class moved and its refresh name cannot be resolved.
        installStepTotal(loader);
        Class<?> base;
        boolean renamed = false;
        try {
            base = Class.forName(BASE, false, loader);
        } catch (Throwable missing) {
            try {
                base = Class.forName(BASE_6117, false, loader);
                renamed = true;
            } catch (Throwable failure) {
                HookRuntime.log("OHEALTH_HOME_RELOAD_HOOK_FAIL");
                return;
            }
        }
        renamedBuild = renamed;
        hookBind(base, renamed);
        ApplicationInfo info = supplied.getApplicationInfo();
        List<String> apks = new ArrayList<>();
        if (info.sourceDir != null) apks.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            for (String split : info.splitSourceDirs) apks.add(split);
        }
        Set<String> seen = new HashSet<>();
        for (String apk : apks) {
            try {
                for (String name : DexAnchors.classNames(apk)) {
                    if (!name.startsWith(CARD_PREFIX) || name.indexOf('$') >= 0 || !seen.add(name)) continue;
                    Class<?> type;
                    try {
                        type = Class.forName(name, false, loader);
                    } catch (ClassNotFoundException | NoClassDefFoundError ignored) {
                        continue;
                    }
                    if (type != base && base.isAssignableFrom(type)
                            && !Modifier.isAbstract(type.getModifiers())) {
                        hookBind(type, renamed);
                    }
                }
            } catch (Throwable failure) {
                HookRuntime.log("OHEALTH_HOME_RELOAD_HOOK_FAIL");
            }
        }
        installed = true;
    }

    /**
     * Watches the step card's today-total LiveData. The ViewModel constructor is hooked so the field
     * is captured before anything publishes into it; the LiveData's own publish methods replace a
     * host total with the band's.
     */
    private static void installStepTotal(ClassLoader loader) {
        installLiveTotal(loader, STEP_VIEW_MODEL, STEP_TOTAL_FIELDS, false);
        installLiveTotal(loader, RING_VIEW_MODEL, RING_FIELDS, true);
    }

    /**
     * Hooks one ViewModel's constructor so its published-value LiveData is captured, then rewrites
     * every value that goes through it. The plain step card publishes a {@code Long}; the ring card
     * publishes a bean, which carries the same number as a field.
     */
    private static void installLiveTotal(ClassLoader loader, String viewModelName, String[] fields,
            boolean beanCarrier) {
        Class<?> viewModel;
        Field total;
        try {
            viewModel = Class.forName(viewModelName, false, loader);
            total = findField(viewModel, fields);
        } catch (Throwable unavailable) {
            HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_SKIP " + viewModelName + " "
                    + unavailable.getClass().getSimpleName());
            return;
        }
        if (total == null) {
            HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_SKIP " + viewModelName + " "
                    + String.join("/", fields));
            return;
        }
        if (beanCarrier && !resolveRingStep(loader)) return;
        try {
            XposedBridge.hookMethod(viewModel.getDeclaredConstructor(), new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Object created = param.getResult();
                    if (created == null) created = param.thisObject;
                    if (created == null) return;
                    try {
                        bindStepTotal(total.get(created), beanCarrier);
                    } catch (Throwable failure) {
                        HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_FAIL " + failure.getClass().getSimpleName());
                    }
                }
            });
            HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_CTOR_HOOKED " + viewModel.getName()
                    + "#" + total.getName() + "/" + beanCarrier);
        } catch (Throwable unavailable) {
            HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_SKIP " + viewModelName + " "
                    + unavailable.getClass().getSimpleName());
        }
    }

    /** Resolve the first field name that exists, so a host rename keeps the older builds working. */
    static Field findField(Class<?> type, String... names) {
        for (String name : names) {
            try {
                return XposedHelpers.findField(type, name);
            } catch (Throwable missing) {
                // Try the next shape.
            }
        }
        return null;
    }

    /** The step field and its setter on the ring card's bean. Absent means the bean shape moved. */
    private static boolean resolveRingStep(ClassLoader loader) {
        if (RING_STEP != null && RING_STEP_SET != null) return true;
        try {
            Class<?> bean = Class.forName(RING_BEAN, false, loader);
            Field step = bean.getDeclaredField(RING_STEP_NAME);
            step.setAccessible(true);
            Method setter = bean.getMethod("setCurrentStep", int.class);
            RING_STEP = step;
            RING_STEP_SET = setter;
            return true;
        } catch (Throwable unavailable) {
            HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_SKIP " + RING_BEAN + " "
                    + unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * A copy of the ring card's day bean carrying the band's step total, or null to keep the bean
     * the host built. The copy keeps every other field, including the calorie, active-minute and
     * goal values the same read produced, so only the step number changes.
     */
    private static Object ringBean(Object published) {
        if (published == null || !RING_BEAN.equals(published.getClass().getName())) return null;
        long shown;
        try {
            shown = ((Number) RING_STEP.get(published)).longValue();
        } catch (Throwable unreadable) {
            return null;
        }
        long next = stepTotal(shown);
        if (next < 0) return null;
        Object copy = copyBean(published);
        if (copy == null) return null;
        try {
            RING_STEP_SET.invoke(copy, (int) next);
            HookRuntime.log("OHEALTH_HOME_STEP_RING shown=" + shown + " band=" + next);
            return copy;
        } catch (Throwable unreadable) {
            HookRuntime.log("OHEALTH_HOME_STEP_RING_FAIL " + unreadable.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * A field-for-field copy of a host bean. Every instance field is copied as is, so the caller can
     * change one value without the bean the host still holds changing under it.
     */
    static Object copyBean(Object source) {
        if (source == null) return null;
        try {
            Object copy = source.getClass().getDeclaredConstructor().newInstance();
            for (Field field : source.getClass().getDeclaredFields()) {
                if (java.lang.reflect.Modifier.isStatic(field.getModifiers())
                        || java.lang.reflect.Modifier.isFinal(field.getModifiers())) continue;
                field.setAccessible(true);
                field.set(copy, field.get(source));
            }
            return copy;
        } catch (Throwable unreadable) {
            HookRuntime.log("OHEALTH_HOME_STEP_RING_FAIL " + unreadable.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Hooks one LiveData instance. The publish methods are declared on its class, so the hook sees
     * every caller; only this instance is recorded, so no other card's number is touched.
     *
     * <p>The step card publishes a bare {@code Long}, which is replaced in place. The ring card
     * publishes a bean whose step field must be rewritten on a copy, so the host's own instance and
     * the minute totals it also carries stay as the host built them.</p>
     */
    private static void bindStepTotal(Object live, boolean beanCarrier) {
        if (live == null) return;
        synchronized (STEP_TOTALS) {
            if (!STEP_TOTALS.add(live)) return;
        }
        XC_MethodHook replace = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                // The publish methods live on the shared LiveData class, so this callback runs for
                // every instance. Only the step card's today total is this one.
                if (param.thisObject != live) return;
                if (param.args.length != 1) return;
                if (beanCarrier) {
                    Object rewritten = ringBean(param.args[0]);
                    if (rewritten != null) param.args[0] = rewritten;
                    return;
                }
                long next = stepTotal(param.args[0]);
                if (next < 0) return;
                param.args[0] = next;
            }
        };
        int hooked = 0;
        for (String name : new String[] {"postValue", "setValue"}) {
            for (Method method : live.getClass().getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != 1) continue;
                try {
                    XposedBridge.hookMethod(method, replace);
                    hooked++;
                } catch (Throwable failure) {
                    HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_FAIL " + name);
                }
                break;
            }
        }
        if (hooked > 0) {
            HookRuntime.log("OHEALTH_HOME_STEP_TOTAL_HOOKED " + live.getClass().getName() + "/" + hooked);
        }
    }

    /**
     * The step total to publish, or {@code -1} to keep the host's. The band owns the count, so a
     * positive same-day reading replaces the host aggregate rather than being compared with it.
     */
    static long stepTotal(Object published) {
        Bundle band = OHealthDeviceHook.registeredSnapshot();
        if (band == null) return -1;
        return stepTotal(published, band.getLong("stepsToday", -1), band.getLong("stepsAtMs", 0),
                System.currentTimeMillis(), java.time.ZoneId.systemDefault());
    }

    /** The same decision with the snapshot passed in, so the rule itself is testable off-device. */
    static long stepTotal(Object published, long band, long bandAtMs, long nowMs, java.time.ZoneId zone) {
        if (!(published instanceof Number number)) return -1;
        return OHealthLockCardHook.sportStep(number.longValue(), band, bandAtMs, nowMs, zone);
    }

    /** One main-thread pass. A second call while that pass is queued waits for the same pass. */
    public static void requestReload() {
        synchronized (OHealthHomeMetricHook.class) {
            if (reloadPosted) return;
            if (main == null) main = HookRuntime.main();
            reloadPosted = true;
            main.post(OHealthHomeMetricHook::reload);
        }
    }

    private static void reload() {
        List<Object> cards;
        synchronized (OHealthHomeMetricHook.class) {
            reloadPosted = false;
            cards = new ArrayList<>(CARDS.keySet());
        }
        String primary = renamedBuild ? "o" : "refresh";
        String secondary = renamedBuild ? "r" : "refreshViewIfNeed";
        for (Object card : cards) {
            if (card == null) continue;
            Class<?> type = card.getClass();
            try {
                Method refresh = declaredVoid(type, primary);
                if (refresh == null) refresh = declaredVoid(type, secondary);
                if (refresh == null) {
                    if (declares(type, primary) || declares(type, secondary)) {
                        HookRuntime.log("OHEALTH_HOME_RELOAD_SKIP " + type.getName());
                    }
                    continue;
                }
                refresh.invoke(card);
            } catch (Throwable failure) {
                HookRuntime.log("OHEALTH_HOME_RELOAD_FAIL " + type.getName());
            }
        }
    }

    private static void hookBind(Class<?> type, boolean renamed) {
        String bindName = renamed ? "k" : "onCommonBindViewHolder";
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(bindName)) continue;
            if (renamed) {
                Class<?>[] params = method.getParameterTypes();
                if (params.length != 3 || params[1] != int.class
                        || !Context.class.isAssignableFrom(params[2])) continue;
            }
            try {
                XposedBridge.hookMethod(method, BIND);
            } catch (Throwable failure) {
                HookRuntime.log("OHEALTH_HOME_RELOAD_HOOK_FAIL");
            }
            return;
        }
    }

    /** No-arg void declared on this class, not an inherited or abstract method. */
    private static Method declaredVoid(Class<?> type, String name) {
        Method synthetic = null;
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != 0
                    || method.getReturnType() != void.class
                    || Modifier.isAbstract(method.getModifiers())) continue;
            if (method.isSynthetic()) {
                synthetic = method;
                continue;
            }
            method.setAccessible(true);
            return method;
        }
        if (synthetic == null) return null;
        synthetic.setAccessible(true);
        return synthetic;
    }

    private static boolean declares(Class<?> type, String name) {
        for (Method method : type.getDeclaredMethods()) {
            if (method.getName().equals(name)) return true;
        }
        return false;
    }
}
