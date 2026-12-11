package com.on6hz.crowntilesremap;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.ViewConfiguration;

import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Calendar;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Replaces the empty notification shade state (trophy icon + "You're all caught up")
 * in Wear OS 6 SysUI with today's day-of-month numeral (Material 3 numeralSmall, 30sp)
 * on top and English weekday (original titleLarge, 18sp) below, keeping the native
 * onSurface theme color.
 *
 * Single tap launches Tasks (com.on6hz.tasks); long press (using Android's system
 * ViewConfiguration.getLongPressTimeout() via Compose CombinedClickableElement) launches
 * Google Calendar (com.google.android.calendar). When notifications exist, the empty
 * state composable is absent so neither the text nor gestures are active.
 */
final class EmptyNotificationDateHook {
    private static final String TAG = "CrownTilesRemap";
    private static final String TASKS_PKG = "com.on6hz.tasks";
    private static final String CALENDAR_PKG = "com.google.android.calendar";
    private static final long LAUNCH_DEBOUNCE_MS = 450L;
    private static final int TEXT_DEFAULT_MASK = 0xfdf8;

    private static final String[] ENGLISH_WEEKDAYS = {
            "",
            "Sunday",
            "Monday",
            "Tuesday",
            "Wednesday",
            "Thursday",
            "Friday",
            "Saturday"
    };

    interface AppLaunchCallback {
        void onLaunchingApp(Context context, String label);
    }

    private Handler mainHandler;
    private AppLaunchCallback launchCallback;

    // Reflection handles into Wear OS 6 SysUI Compose classes.
    private Method getColorSchemeMethod;
    private Field onSurfaceColorField;
    private Method getTypographyMethod;
    private Field numeralSmallStyleField;
    private Method textComposableMethod;
    private Method paddingMethod;
    private Object textAlignCenter;
    private Object dayModifier;
    private Object weekdayModifier;

    // Compose SnapshotMutableFloatStateImpl ("bch") used to trigger recomposition when the day changes.
    private Object dateTickState;
    private Method dateTickGetMethod;
    private Method dateTickSetMethod;
    private float dateTickValue = 0f;
    private int lastDayKey = -1;

    // Re-entrancy flags (UI thread only during Compose composition).
    private boolean inEmptyStateCompose = false;
    private boolean replacedTrophyInPass = false;
    private boolean inInjectedTextCall = false;
    private String currentDayText = "";
    private String currentWeekdayText = "";

    private WeakReference<Activity> activityRef = new WeakReference<>(null);
    private Context appContext;
    private boolean receiverRegistered = false;
    private long lastLaunchElapsedMs = 0L;

    void install(ClassLoader classLoader, AppLaunchCallback callback) {
        this.launchCallback = callback;
        try {
            Class<?> emptyItemCls = XposedHelpers.findClass("imv", classLoader);
            Class<?> imageCls = XposedHelpers.findClass("yh", classLoader);
            Class<?> textCls = XposedHelpers.findClass("ein", classLoader);
            Class<?> sharedLibCls = XposedHelpers.findClass(
                    "androidx.wear.ambient.SharedLibraryVersion", classLoader);
            Class<?> composerCls = XposedHelpers.findClass("azl", classLoader);
            Class<?> colorSchemeCls = XposedHelpers.findClass("ecg", classLoader);
            Class<?> typographyCls = XposedHelpers.findClass("eiy", classLoader);
            Class<?> modifierCls = XposedHelpers.findClass("bjv", classLoader);
            Class<?> paddingCls = XposedHelpers.findClass("cca", classLoader);
            Class<?> textAlignCls = XposedHelpers.findClass("cmt", classLoader);
            Class<?> combinedClickableCls = XposedHelpers.findClass(
                    "androidx.compose.foundation.CombinedClickableElement", classLoader);
            Class<?> function0Cls = XposedHelpers.findClass("mlk", classLoader);
            Class<?> unitCls = XposedHelpers.findClass("mip", classLoader);
            Class<?> mutableFloatStateCls = XposedHelpers.findClass("bch", classLoader);

            getColorSchemeMethod = sharedLibCls.getDeclaredMethod("j", composerCls);
            getColorSchemeMethod.setAccessible(true);
            onSurfaceColorField = colorSchemeCls.getDeclaredField("s");
            onSurfaceColorField.setAccessible(true);

            getTypographyMethod = sharedLibCls.getDeclaredMethod("m", composerCls);
            getTypographyMethod.setAccessible(true);
            // Wear Material 3 Typography.numeralSmall (30sp, lineHeight 30sp, weight 550)
            // paired with native titleLarge (18sp) on the weekday line.
            numeralSmallStyleField = typographyCls.getDeclaredField("t");
            numeralSmallStyleField.setAccessible(true);

            for (Method m : textCls.getDeclaredMethods()) {
                if ("b".equals(m.getName()) && m.getParameterTypes().length == 17
                        && m.getParameterTypes()[0] == String.class) {
                    m.setAccessible(true);
                    textComposableMethod = m;
                    break;
                }
            }
            if (textComposableMethod == null) {
                throw new NoSuchMethodException("ein.b(String, ...) not found");
            }

            paddingMethod = paddingCls.getDeclaredMethod(
                    "bc", modifierCls, float.class, float.class, float.class, float.class);
            paddingMethod.setAccessible(true);

            Constructor<?> textAlignCtor = textAlignCls.getDeclaredConstructor(int.class);
            textAlignCtor.setAccessible(true);
            textAlignCenter = textAlignCtor.newInstance(Integer.valueOf(3));

            Object unitInstance = unitCls.getDeclaredField("a").get(null);
            Object onClickFn0 = createFunction0Proxy(
                    classLoader, function0Cls, unitInstance, "EmptyNotifDateOnClick",
                    new Runnable() {
                        @Override
                        public void run() {
                            openTasks();
                        }
                    });
            Object onLongClickFn0 = createFunction0Proxy(
                    classLoader, function0Cls, unitInstance, "EmptyNotifDateOnLongClick",
                    new Runnable() {
                        @Override
                        public void run() {
                            openCalendar();
                        }
                    });

            Constructor<?> combinedCtor = null;
            for (Constructor<?> c : combinedClickableCls.getDeclaredConstructors()) {
                if (c.getParameterTypes().length == 7) {
                    c.setAccessible(true);
                    combinedCtor = c;
                    break;
                }
            }
            if (combinedCtor == null) {
                throw new NoSuchMethodException("CombinedClickableElement 7-arg ctor not found");
            }
            // (interactionSource=null, indicationNodeFactory=null, useLocalIndication=false,
            //  enabled=true, role=null, onClick=tasks, onLongClick=calendar)
            // Compose's AndroidViewConfiguration (ccq.g) reads ViewConfiguration.getLongPressTimeout()
            // live on every long-press gesture, so it follows the system long_press_timeout setting.
            Object combinedClickableElement = combinedCtor.newInstance(
                    null, null, Boolean.FALSE, Boolean.TRUE, null, onClickFn0, onLongClickFn0);

            Object modifierCompanion = modifierCls.getDeclaredField("e").get(null);
            Method modifierThen = modifierCls.getDeclaredMethod("a", modifierCls);
            modifierThen.setAccessible(true);
            Object interactiveModifier = modifierThen.invoke(modifierCompanion, combinedClickableElement);

            // Put combinedClickable BEFORE padding so the padded area is part of the touch target
            // with zero dead gap between the two lines (2dp + 2dp = 4dp Material 3 spacing).
            dayModifier = paddingMethod.invoke(null, interactiveModifier, 28f, 12f, 28f, 2f);
            weekdayModifier = paddingMethod.invoke(null, interactiveModifier, 24f, 2f, 24f, 12f);

            Constructor<?> stateCtor = mutableFloatStateCls.getDeclaredConstructor(float.class);
            stateCtor.setAccessible(true);
            dateTickState = stateCtor.newInstance(Float.valueOf(0f));
            dateTickGetMethod = mutableFloatStateCls.getDeclaredMethod("e");
            dateTickGetMethod.setAccessible(true);
            dateTickSetMethod = mutableFloatStateCls.getDeclaredMethod("h", float.class);
            dateTickSetMethod.setAccessible(true);

            updateDateStringsLocked(false);

            XposedBridge.hookAllMethods(emptyItemCls, "a", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    inEmptyStateCompose = true;
                    replacedTrophyInPass = false;
                    updateDateStringsLocked(false);
                    readDateTickForCompose();
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    inEmptyStateCompose = false;
                    replacedTrophyInPass = false;
                }
            });

            XposedBridge.hookAllMethods(imageCls, "p", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!inEmptyStateCompose || replacedTrophyInPass) {
                        return;
                    }
                    if (param.args == null || param.args.length < 8 || param.args[7] == null) {
                        return;
                    }
                    replacedTrophyInPass = true;
                    Object composer = param.args[7];
                    try {
                        emitDayNumberText(composer);
                        param.setResult(null);
                    } catch (Throwable t) {
                        Log.e(TAG, "Failed to replace empty-state trophy with day number", t);
                    }
                }
            });

            XposedBridge.hookAllMethods(textCls, "b", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!inEmptyStateCompose || inInjectedTextCall) {
                        return;
                    }
                    if (param.args == null || param.args.length < 17) {
                        return;
                    }
                    param.args[0] = currentWeekdayText;
                    param.args[1] = weekdayModifier;
                }
            });

            Log.i(TAG, "Installed empty notification date hook (numeralSmall + tap=Tasks, longPress=Calendar, sysLongPressMs="
                    + ViewConfiguration.getLongPressTimeout() + ")");
            XposedBridge.log(TAG + ": Installed empty notification date hook (sysLongPressMs="
                    + ViewConfiguration.getLongPressTimeout() + ")");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to install empty notification date hook", t);
            XposedBridge.log(t);
        }
    }

    private static Object createFunction0Proxy(
            ClassLoader classLoader,
            Class<?> function0Cls,
            final Object unitInstance,
            final String label,
            final Runnable action) {
        return Proxy.newProxyInstance(
                classLoader,
                new Class<?>[]{function0Cls},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("equals".equals(name)) {
                            return Boolean.valueOf(args != null && args.length == 1 && proxy == args[0]);
                        }
                        if ("hashCode".equals(name)) {
                            return Integer.valueOf(System.identityHashCode(proxy));
                        }
                        if ("toString".equals(name)) {
                            return label;
                        }
                        if ("a".equals(name)) {
                            action.run();
                            return unitInstance;
                        }
                        return unitInstance;
                    }
                });
    }

    void onActivityActive(Activity activity) {
        if (activity == null) {
            return;
        }
        activityRef = new WeakReference<>(activity);
        if (appContext == null) {
            appContext = activity.getApplicationContext();
        }
        ensureDateReceiverRegistered();
        refreshDateIfChanged();
    }

    void refreshDateIfChanged() {
        updateDateStringsLocked(true);
    }

    private void ensureDateReceiverRegistered() {
        if (receiverRegistered || appContext == null) {
            return;
        }
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_DATE_CHANGED);
            filter.addAction(Intent.ACTION_TIME_CHANGED);
            filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            appContext.registerReceiver(
                    new BroadcastReceiver() {
                        @Override
                        public void onReceive(Context context, Intent intent) {
                            refreshDateIfChanged();
                        }
                    },
                    filter,
                    Context.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
            Log.i(TAG, "Registered date change receiver for empty notification state");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to register date change receiver", t);
        }
    }

    private void readDateTickForCompose() {
        if (dateTickState == null || dateTickGetMethod == null) {
            return;
        }
        try {
            dateTickGetMethod.invoke(dateTickState);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to read dateTickState during composition", t);
        }
    }

    private synchronized void updateDateStringsLocked(boolean notifyCompose) {
        Calendar cal = Calendar.getInstance();
        int dayKey = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR);
        int dayOfMonth = cal.get(Calendar.DAY_OF_MONTH);
        int dayOfWeek = cal.get(Calendar.DAY_OF_WEEK);
        String dayStr = Integer.toString(dayOfMonth);
        String weekdayStr = (dayOfWeek >= 1 && dayOfWeek < ENGLISH_WEEKDAYS.length)
                ? ENGLISH_WEEKDAYS[dayOfWeek]
                : "";

        boolean changed = (dayKey != lastDayKey)
                || !dayStr.equals(currentDayText)
                || !weekdayStr.equals(currentWeekdayText);
        if (!changed) {
            return;
        }
        lastDayKey = dayKey;
        currentDayText = dayStr;
        currentWeekdayText = weekdayStr;
        Log.i(TAG, "Updated empty notification date: " + currentDayText + " / " + currentWeekdayText);

        if (notifyCompose && dateTickState != null && dateTickSetMethod != null) {
            final float nextTick = ++dateTickValue;
            Runnable apply = new Runnable() {
                @Override
                public void run() {
                    try {
                        dateTickSetMethod.invoke(dateTickState, Float.valueOf(nextTick));
                    } catch (Throwable t) {
                        Log.w(TAG, "Failed to bump dateTickState", t);
                    }
                }
            };
            if (Looper.myLooper() == Looper.getMainLooper()) {
                apply.run();
            } else {
                if (mainHandler == null) {
                    Looper mainLooper = Looper.getMainLooper();
                    if (mainLooper != null) {
                        mainHandler = new Handler(mainLooper);
                    }
                }
                if (mainHandler != null) {
                    mainHandler.post(apply);
                }
            }
        }
    }

    private void emitDayNumberText(Object composer) throws Throwable {
        Object colorScheme = getColorSchemeMethod.invoke(null, composer);
        long onSurfaceColor = onSurfaceColorField.getLong(colorScheme);
        Object typography = getTypographyMethod.invoke(null, composer);
        Object numeralSmallStyle = numeralSmallStyleField.get(typography);

        inInjectedTextCall = true;
        try {
            textComposableMethod.invoke(
                    null,
                    currentDayText,
                    dayModifier,
                    Long.valueOf(onSurfaceColor),
                    Long.valueOf(0L),
                    Long.valueOf(0L),
                    textAlignCenter,
                    Long.valueOf(0L),
                    Integer.valueOf(0),
                    Boolean.FALSE,
                    Integer.valueOf(0),
                    Integer.valueOf(0),
                    null,
                    numeralSmallStyle,
                    composer,
                    Integer.valueOf(0),
                    Integer.valueOf(0),
                    Integer.valueOf(TEXT_DEFAULT_MASK));
        } finally {
            inInjectedTextCall = false;
        }
    }

    private void openTasks() {
        launchPackage(TASKS_PKG, null, "tasks", "tap");
    }

    private void openCalendar() {
        launchPackage(CALENDAR_PKG, Intent.CATEGORY_APP_CALENDAR, "calendar", "long-press");
    }

    private void launchPackage(String packageName, String fallbackCategory, String label, String gesture) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastLaunchElapsedMs < LAUNCH_DEBOUNCE_MS) {
            return;
        }
        lastLaunchElapsedMs = now;

        Activity activity = activityRef.get();
        Context ctx = (activity != null && !activity.isFinishing() && !activity.isDestroyed())
                ? activity
                : appContext;
        if (ctx == null) {
            Log.w(TAG, "Cannot launch " + label + ": no SysUI context");
            return;
        }
        try {
            Intent intent = ctx.getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null && fallbackCategory != null) {
                intent = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, fallbackCategory);
            }
            if (intent == null) {
                Log.w(TAG, "No launch intent found for " + packageName);
                return;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            if (launchCallback != null) {
                launchCallback.onLaunchingApp(ctx, label);
            }
            ctx.startActivity(intent);
            Log.i(TAG, "Empty notification date " + gesture + " -> launched " + label
                    + " (sysLongPressMs=" + ViewConfiguration.getLongPressTimeout() + ")");
        } catch (Throwable t) {
            Log.e(TAG, "Failed to launch " + label + " from empty notification date", t);
        }
    }
}
