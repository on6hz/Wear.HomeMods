package com.on6hz.crowntilesremap;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed hook for Pixel Watch (Wear OS 6) SystemUI.
 *
 * When on the WatchFace/Tiles home carousel inside SysUiActivity (excluding Quick Settings,
 * Notification Panel, and Tile management overlays), suppresses vertical crown scrolling and
 * remaps rotary crown events to KEYCODE_PAGE_UP / KEYCODE_PAGE_DOWN.
 * On WatchFace, remaps Back / keycode 187 to tile navigation and maps tap / hold
 * on the watch-face background to Notification / Quick Settings panels.
 */
public final class HookEntry implements IXposedHookLoadPackage {
    private static final String TAG = "CrownTilesRemap";
    private static final String SYSUI_PKG = "com.google.android.wearable.sysui";
    private static final String WEAR_SERVICES_PKG = "com.google.wear.services";
    private static final String SYSTEM_POLICY = "com.android.server.policy.PhoneWindowManager";
    private static final String SYSUI_ACTIVITY =
            "com.google.android.wearable.sysui.mainui.activity.SysUiActivity";
    private static final String ALL_APPS_ACTIVITY =
            "com.google.android.clockwork.sysui.experiences.globallauncher.AllAppsLauncherActivity";
    private static final String TILE_STORE_IMPL =
            "com.google.wear.services.tiles.store.TileStoreImpl";
    private static final String TILES_STATE_WRITER =
            "com.google.wear.services.tiles.companion.writer.TilesStateWriter";
    private static final String CONTENT_DESC_LABELS_EVENT =
            "com.google.android.clockwork.sysui.events.ContentDescriptionLabelsEvent";
    private static final int MAX_TILE_COUNT_OVERRIDE = 99;
    private static final int KEYCODE_STEM_PRIMARY = 264;

    // Exact Wear OS FadingWearableRecyclerView (fnl.b) rotary detent threshold:
    // delta * ViewConfiguration.getScaledVerticalScrollFactor() / |MotionRange.getResolution()| > 45.0f, preserving modulo remainder.
    private static final float NATIVE_TICK_DEGREES = 45.0f;
    private static final float FALLBACK_SCROLL_FACTOR = 128.0f;
    private static final float FALLBACK_RESOLUTION_ABS = 0.67f;

    // Hidden framework constant HapticFeedbackConstants.SCROLL_TICK used by Wear OS rotary lists.
    private static final int HAPTIC_SCROLL_TICK = 18;

    private static final long BACK_INVOKED_DEDUP_MS = 350L;
    private static final long AUTO_ROTATION_MARKER_REFRESH_MS = 140L;
    private static final int KEYCODE_TILE_LEFT = 187;
    private static final int KEYCODE_TILE_LEFT_INJECT = KeyEvent.KEYCODE_PAGE_UP;
    private static final int KEYCODE_DRAWER_INJECT = KeyEvent.KEYCODE_F9;
    private static final int KEYCODE_HOME_INJECT = KeyEvent.KEYCODE_F12;
    private static final int KEYCODE_TILE_RIGHT_INJECT = KeyEvent.KEYCODE_F11;
    private static final int KEYCODE_QS_INJECT = KeyEvent.KEYCODE_F10;

    private final IdCache ids = new IdCache();
    private final EmptyNotificationDateHook emptyNotificationDateHook = new EmptyNotificationDateHook();
    private float cachedScrollFactor = -1f;
    private int cachedDeviceId = Integer.MIN_VALUE;
    private float cachedResolutionAbs = FALLBACK_RESOLUTION_ABS;
    private boolean loggedRotaryMetrics = false;
    private float accumulatedDegrees = 0f;
    private boolean loggedHookReady = false;
    private int lastAutoRotationMarker = -1;
    private boolean touchHookInstalled = false;
    private boolean dispatchingTilePageKey = false;
    private boolean pendingSystemBackToSysUi;
    private float watchFaceDownX;
    private float watchFaceDownY;
    private long watchFaceDownAt;
    private boolean watchFaceLongPressHandled;
    private boolean watchFaceTouchTracking;
    private boolean watchFaceTouchPassthrough;
    private volatile List<Rect> watchFaceComplicationRects = Collections.emptyList();
    private Field labelRectField;
    private Field labelTapIntentField;
    private boolean backTileKeyDown;
    private boolean drawerKeyDown;
    private boolean leftTileKeyDown;
    private boolean homePanelKeyDown;
    private boolean qsPanelKeyDown;
    private boolean searchHandledDown = false;
    private boolean backHandledDown = false;
    private long lastBackOpenedMs = 0L;
    private Vibrator cachedVibrator;
    private VibrationEffect cachedTickEffect;
    private VibrationAttributes cachedHardwareFeedbackAttrs;

    private Field modeBusField;
    private Method produceUiModeStateMethod;
    private Field uiModeEnumField;
    private Method getViewRootImplMethod;
    private Method ensureTouchModeMethod;
    private Field trayControllerField;
    private Method openTrayMethod;

    private static final class IdCache {
        boolean resolved = false;
        int root;
        int carousel;
        int watchFaceOverlay;
        int lowerWatchFaceOverlayZone;
        int ongoingActivityIcon;
        int trayContainer;
        int quickActionsTray;
        int managementRoot;
        int wfp2ManagementRoot;
        int managementList;
        int managementAllContent;
        int fullViewOuter;

        void ensureResolved(Resources res) {
            if (resolved) {
                return;
            }
            root = res.getIdentifier("root", "id", SYSUI_PKG);
            carousel = res.getIdentifier("carousel", "id", SYSUI_PKG);
            watchFaceOverlay = res.getIdentifier("watchface_overlay", "id", SYSUI_PKG);
            lowerWatchFaceOverlayZone = res.getIdentifier("lower_watchfaceoverlay_zone", "id", SYSUI_PKG);
            ongoingActivityIcon = res.getIdentifier("ongoing_activity_icon", "id", SYSUI_PKG);
            trayContainer = res.getIdentifier("trayview_container", "id", SYSUI_PKG);
            quickActionsTray = res.getIdentifier("quickactions_tray", "id", SYSUI_PKG);
            managementRoot = res.getIdentifier("managementui_root", "id", SYSUI_PKG);
            wfp2ManagementRoot = res.getIdentifier("wfp2_managementui_root", "id", SYSUI_PKG);
            managementList = res.getIdentifier("managementui_list", "id", SYSUI_PKG);
            managementAllContent = res.getIdentifier("managementui_all_items_content", "id", SYSUI_PKG);
            fullViewOuter = res.getIdentifier("full_view_outer_scroll_view", "id", SYSUI_PKG);
            resolved = true;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (SYSUI_PKG.equals(lpparam.packageName)) {
            hookSysUi(lpparam.classLoader);
        } else if (WEAR_SERVICES_PKG.equals(lpparam.packageName)) {
            hookWearServices(lpparam.classLoader);
        } else if ("android".equals(lpparam.packageName) || "system".equals(lpparam.packageName)
                || "system_server".equals(lpparam.packageName)) {
            hookSystemPolicy(lpparam.classLoader);
        }
    }

    private void hookSystemPolicy(ClassLoader classLoader) {
        try {
            Class<?> policyClass = XposedHelpers.findClass(SYSTEM_POLICY, classLoader);
            XposedBridge.hookAllMethods(policyClass, "interceptKeyBeforeDispatching", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    KeyEvent event = null;
                    Object focusedToken = null;
                    for (Object arg : param.args) {
                        if (arg instanceof KeyEvent) {
                            event = (KeyEvent) arg;
                        } else if (arg != null && !(arg instanceof Number)) {
                            focusedToken = arg;
                        }
                    }
                    if (event == null) {
                        return;
                    }

                    int keyCode = event.getKeyCode();
                    if (keyCode != KeyEvent.KEYCODE_HOME
                            && keyCode != KEYCODE_TILE_LEFT
                            && keyCode != KEYCODE_DRAWER_INJECT
                            && keyCode != KEYCODE_STEM_PRIMARY
                            && keyCode != KeyEvent.KEYCODE_BACK) {
                        return;
                    }

                    String focusedTitle = getFocusedWindowTitle(param.thisObject, focusedToken);
                    if (keyCode == KeyEvent.KEYCODE_BACK && SYSUI_PKG.equals(packageNameFromTitle(focusedTitle))) {
                        pendingSystemBackToSysUi = event.getAction() == KeyEvent.ACTION_DOWN;
                    }
                    Log.i(TAG, "System dispatch key=" + keyCode + " action=" + event.getAction()
                            + " focused=" + focusedTitle);
                    if (focusedTitle == null || !focusedTitle.contains(SYSUI_PKG)) {
                        return;
                    }

                    Log.i(TAG, "System policy passed key=" + keyCode + " focused=" + focusedTitle);
                    // Let SysUiActivity apply the watch-face-only mapping. This bypasses the
                    // system Home/Recents action only while Wear SystemUI owns focus.
                    param.setResult(Long.valueOf(0L));
                }
            });
            XposedBridge.hookAllMethods(policyClass, "interceptKeyBeforeQueueing", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    KeyEvent event = null;
                    for (Object arg : param.args) {
                        if (arg instanceof KeyEvent) {
                            event = (KeyEvent) arg;
                            break;
                        }
                    }
                    if (event == null) {
                        return;
                    }
                    int keyCode = event.getKeyCode();

                    // Edge touches inject a naked page key (PAGE_DOWN / PAGE_UP).
                    // On the home surface (watch face / tile carousel) let it through so
                    // SysUi flips tiles. Off home, convert it into a real Back key.
                    if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN
                            || keyCode == KeyEvent.KEYCODE_PAGE_UP) {
                        boolean onHome = readHomeMarker(param.thisObject);
                        String ft = getCurrentFocusedWindowTitle(param.thisObject);
                        Log.i(TAG, "Injected page key=" + keyCode + " action=" + event.getAction()
                                + " onHome=" + onHome + " focused=" + ft);
                        if (!onHome && event.getAction() == KeyEvent.ACTION_DOWN) {
                            rewriteKeyCode(event, keyCode, KeyEvent.KEYCODE_BACK,
                                    "page key -> Back (off home)");
                        }
                        param.setResult(Integer.valueOf(1));
                        return;
                    }

                    if (keyCode != KeyEvent.KEYCODE_BACK
                            && keyCode != KeyEvent.KEYCODE_HOME
                            && keyCode != KEYCODE_TILE_LEFT
                            && keyCode != KEYCODE_DRAWER_INJECT
                            && keyCode != KEYCODE_STEM_PRIMARY) {
                        return;
                    }

                    String focusedTitle = getCurrentFocusedWindowTitle(param.thisObject);
                    Log.i(TAG, "System queue key=" + keyCode + " action=" + event.getAction()
                            + " focused=" + focusedTitle);
                    if (focusedTitle == null || !focusedTitle.contains(SYSUI_PKG)) {
                        return;
                    }

                    if (keyCode == KeyEvent.KEYCODE_BACK) {
                        // Back is no longer injected by the edge touches (they use page keys),
                        // so leave real Back navigation untouched.
                        param.setResult(Integer.valueOf(1));
                    } else {
                        Log.i(TAG, "System policy passed Home/Tile/Drawer key to SysUI focused=" + focusedTitle);
                        param.setResult(Integer.valueOf(1));
                    }
                }
            });
            XposedBridge.hookAllMethods(policyClass, "backKeyPress", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Log.i(TAG, "backKeyPress called armed=" + pendingSystemBackToSysUi);
                    if (pendingSystemBackToSysUi) {
                        pendingSystemBackToSysUi = false;
                        Log.i(TAG, "Suppressed PhoneWindowManager backKeyPress for remapped SysUI Back");
                        param.setResult(Boolean.FALSE);
                    }
                }
            });
            Log.i(TAG, "Hooking system key dispatch on " + policyClass.getName());
            XposedBridge.log(TAG + ": Hooking system key dispatch on " + policyClass.getName());
        } catch (Throwable t) {
            Log.e(TAG, "Failed to hook system key dispatch", t);
            XposedBridge.log(t);
        }
    }

    private static boolean sHomeMarkerCache;
    private static long sHomeMarkerCacheAt;

    /** Read the home-surface marker written by the SysUi process. Cached briefly to
     * avoid a Settings Binder call on every injected key. */
    private static boolean readHomeMarker(Object policy) {
        long now = SystemClock.elapsedRealtime();
        if (now - sHomeMarkerCacheAt < 150L) return sHomeMarkerCache;
        try {
            Context ctx = null;
            for (Field f : policy.getClass().getDeclaredFields()) {
                if (Context.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    Object v = f.get(policy);
                    if (v instanceof Context) { ctx = (Context) v; break; }
                }
            }
            if (ctx == null) return sHomeMarkerCache;
            int v = Settings.System.getInt(ctx.getContentResolver(),
                    Settings.System.ACCELEROMETER_ROTATION, 0);
            sHomeMarkerCache = (v == 1);
            sHomeMarkerCacheAt = now;
            return sHomeMarkerCache;
        } catch (Throwable t) {
            Log.w(TAG, "readHomeMarker failed", t);
            return sHomeMarkerCache;
        }
    }

    /** Inject a synthesized key into the global input stream from system_server. */
    private static void injectKeyEvent(int keyCode, int action) {
        try {
            Class<?> imClass = Class.forName("android.hardware.input.InputManager");
            Method getInstance = imClass.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            Object im = getInstance.invoke(null);
            Method inject = null;
            for (Method m : imClass.getDeclaredMethods()) {
                if ("injectInputEvent".equals(m.getName())
                        && m.getParameterTypes().length == 2
                        && android.view.InputEvent.class.isAssignableFrom(m.getParameterTypes()[0])) {
                    inject = m;
                    break;
                }
            }
            if (inject == null) throw new NoSuchMethodException("injectInputEvent");
            inject.setAccessible(true);
            long now = SystemClock.uptimeMillis();
            KeyEvent ev = new KeyEvent(now, now, action, keyCode, 0);
            ev.setSource(InputDevice.SOURCE_KEYBOARD);
            inject.invoke(im, ev, Integer.valueOf(0));
            Log.i(TAG, "Injected key=" + keyCode + " action=" + action);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to inject key=" + keyCode, t);
        }
    }

    private static void rewriteKeyCode(KeyEvent event, int from, int to, String label) {
        try {
            Field codeField = findField(KeyEvent.class, "mKeyCode");
            if (codeField == null) {
                Log.w(TAG, "KeyEvent.mKeyCode not found; cannot rewrite " + label);
                return;
            }
            int current = ((Integer) codeField.get(event)).intValue();
            if (current != from) {
                return;
            }
            codeField.setInt(event, to);
            Log.i(TAG, "Rewrote keyCode " + from + " -> " + to + " (" + label + ")");
        } catch (Throwable t) {
            Log.w(TAG, "Failed to rewrite " + label, t);
        }
    }

    private static String getFocusedWindowTitle(Object policy, Object focusedToken) {
        if (policy == null || focusedToken == null) {
            return null;
        }
        try {
            Field managerField = findField(policy.getClass(), "mWindowManagerInternal");
            if (managerField != null) {
                Object windowManagerInternal = managerField.get(policy);
                if (windowManagerInternal != null) {
                    Method infoMethod = findSingleArgumentMethod(
                            windowManagerInternal.getClass(),
                            "getKeyInterceptionInfoFromToken",
                            focusedToken.getClass());
                    if (infoMethod != null) {
                        Object info = infoMethod.invoke(windowManagerInternal, focusedToken);
                        if (info != null) {
                            Field titleField = findField(info.getClass(), "windowTitle");
                            if (titleField != null) {
                                Object title = titleField.get(info);
                                if (title != null) {
                                    return title.toString();
                                }
                            }
                        }
                    }
                }
            }

            // Older Wear OS builds pass WindowState directly instead of a focused token.
            for (Class<?> c = focusedToken.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Method method = c.getDeclaredMethod("getOwningPackage");
                    method.setAccessible(true);
                    Object value = method.invoke(focusedToken);
                    if (value != null) {
                        return value.toString();
                    }
                } catch (NoSuchMethodException ignored) {
                    // Keep walking the class hierarchy.
                }
            }

            Field attrsField = findField(focusedToken.getClass(), "mAttrs");
            Object attrs = attrsField == null ? null : attrsField.get(focusedToken);
            Field packageField = attrs == null ? null : findField(attrs.getClass(), "packageName");
            Object packageName = packageField == null ? null : packageField.get(attrs);
            if (packageName != null) {
                return packageName.toString();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to identify focused key window", t);
        }
        return null;
    }

    private static String getCurrentFocusedWindowTitle(Object policy) {
        try {
            Field managerField = findField(policy.getClass(), "mWindowManagerInternal");
            Object windowManagerInternal = managerField == null ? null : managerField.get(policy);
            if (windowManagerInternal == null) {
                return null;
            }
            String[] tokenMethods = { "getFocusedWindowToken", "getFocusedWindowTokenFromWindowStates" };
            for (String name : tokenMethods) {
                Method method = findNoArgumentMethod(windowManagerInternal.getClass(), name);
                if (method == null) {
                    continue;
                }
                Object token = method.invoke(windowManagerInternal);
                String title = token == null ? null : getFocusedWindowTitle(policy, token);
                if (title != null) {
                    return title;
                }
            }
            String title = findFocusedWindowTitleInService(policy, windowManagerInternal);
            if (title != null) {
                return title;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Unable to read the currently focused key window", t);
        }
        return null;
    }

    private static String findFocusedWindowTitleInService(Object policy, Object windowManagerInternal) {
        Object current = windowManagerInternal;
        String[] focusFields = { "mCurrentFocus", "mFocusedWindow", "mFocusWindow" };
        String[] serviceFields = { "this$0", "mService", "mWindowManagerService", "mWindowManager" };
        String[] focusMethods = { "getCurrentFocus", "getFocusedWindow", "getCurrentFocusedWindow" };

        for (int depth = 0; current != null && depth < 4; depth++) {
            for (String name : focusFields) {
                try {
                    Field field = findField(current.getClass(), name);
                    Object window = field == null ? null : field.get(current);
                    String title = window == null ? null : getFocusedWindowTitle(policy, window);
                    if (title != null) {
                        return title;
                    }
                } catch (Throwable ignored) {
                    // Try the other known focus holders and enclosing service fields.
                }
            }

            for (String name : focusMethods) {
                try {
                    Method method = findNoArgumentMethod(current.getClass(), name);
                    Object window = method == null ? null : method.invoke(current);
                    String title = window == null ? null : getFocusedWindowTitle(policy, window);
                    if (title != null) {
                        return title;
                    }
                } catch (Throwable ignored) {
                    // Try the other known focus accessors.
                }
            }

            Object enclosingService = null;
            for (String name : serviceFields) {
                try {
                    Field field = findField(current.getClass(), name);
                    Object value = field == null ? null : field.get(current);
                    if (value != null && value != current) {
                        enclosingService = value;
                        break;
                    }
                } catch (Throwable ignored) {
                    // Try the next enclosing service field.
                }
            }
            current = enclosingService;
        }
        return null;
    }

    private static String packageNameFromTitle(String title) {
        if (title == null) {
            return null;
        }
        int slash = title.indexOf('/');
        return slash > 0 ? title.substring(0, slash) : title;
    }

    private static Field findField(Class<?> start, String name) {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field field = c.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // Keep walking the class hierarchy.
            }
        }
        return null;
    }

    private static Method findSingleArgumentMethod(Class<?> start, String name, Class<?> argType) {
        if (argType == null) {
            return null;
        }
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method method : c.getDeclaredMethods()) {
                if (name.equals(method.getName())
                        && method.getParameterTypes().length == 1
                        && method.getParameterTypes()[0].isAssignableFrom(argType)) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    private static Method findNoArgumentMethod(Class<?> start, String name) {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method method = c.getDeclaredMethod(name);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException ignored) {
                // Keep walking the class hierarchy.
            }
        }
        return null;
    }

    private void hookWearServices(ClassLoader classLoader) {
        Log.i(TAG, "Loaded in " + WEAR_SERVICES_PKG);
        XposedBridge.log(TAG + ": Loaded in " + WEAR_SERVICES_PKG);
        overrideMaxTileCount(classLoader, TILE_STORE_IMPL);
        overrideMaxTileCount(classLoader, TILES_STATE_WRITER);
    }

    private void overrideMaxTileCount(ClassLoader classLoader, String className) {
        Class<?> cls = XposedHelpers.findClass(className, classLoader);
        XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                XposedHelpers.setIntField(param.thisObject, "mMaxTileCount", MAX_TILE_COUNT_OVERRIDE);
                Log.i(TAG, "Set mMaxTileCount=" + MAX_TILE_COUNT_OVERRIDE + " on " + className);
                XposedBridge.log(TAG + ": Set mMaxTileCount=" + MAX_TILE_COUNT_OVERRIDE + " on " + className);
            }
        });
    }

    private void hookSysUi(ClassLoader classLoader) {
        Log.i(TAG, "Loaded in " + SYSUI_PKG);
        XposedBridge.log(TAG + ": Loaded in " + SYSUI_PKG);

        Class<?> sysUiCls = XposedHelpers.findClass(SYSUI_ACTIVITY, classLoader);
        hookSysUiLifecycle(sysUiCls);
        Class<?> motionTargetCls = findDeclaringClass(sysUiCls, "onGenericMotionEvent", MotionEvent.class);
        if (motionTargetCls == null) {
            motionTargetCls = Activity.class;
        }
        Log.i(TAG, "Hooking onGenericMotionEvent on " + motionTargetCls.getName());
        XposedBridge.log(TAG + ": Hooking onGenericMotionEvent on " + motionTargetCls.getName());

        XposedHelpers.findAndHookMethod(
                motionTargetCls,
                "onGenericMotionEvent",
                MotionEvent.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        if (activity == null) {
                            return;
                        }
                        if (!loggedHookReady) {
                            loggedHookReady = true;
                            Log.i(TAG, "Hook active on SysUiActivity");
                        }
                        MotionEvent ev = (MotionEvent) param.args[0];
                        if (handleSysUiMotion(activity, ev)) {
                            param.setResult(Boolean.TRUE);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        MotionEvent ev = activity == null ? null : (MotionEvent) param.args[0];
                        if (ev != null && ev.getActionMasked() == MotionEvent.ACTION_SCROLL) {
                            scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
                        }
                    }
                }
        );

        hookSysUiKeys(sysUiCls);
        hookSysUiHomeIntent(sysUiCls);
        hookWatchFaceComplicationLabels(classLoader);
        hookWatchFaceTouch(sysUiCls);
        emptyNotificationDateHook.install(classLoader, new EmptyNotificationDateHook.AppLaunchCallback() {
            @Override
            public void onLaunchingApp(Context context, String label) {
                setAutoRotationMarker(context, false, "opening " + label);
            }
        });
    }

    private void hookSysUiLifecycle(Class<?> sysUiCls) {
        Class<?> resumeCls = findDeclaringClass(sysUiCls, "onResume");
        if (resumeCls == null) resumeCls = Activity.class;
        XposedHelpers.findAndHookMethod(resumeCls, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity activity = asSysUiActivity(param.thisObject);
                if (activity != null) {
                    emptyNotificationDateHook.onActivityActive(activity);
                    scheduleAutoRotationMarkerRefresh(activity, 0L);
                    scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
                }
            }
        });

        Class<?> pauseCls = findDeclaringClass(sysUiCls, "onPause");
        if (pauseCls == null) pauseCls = Activity.class;
        XposedHelpers.findAndHookMethod(pauseCls, "onPause", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Activity activity = asSysUiActivity(param.thisObject);
                if (activity != null) {
                    setAutoRotationMarker(activity, false, "SysUiActivity paused");
                }
            }
        });

        Class<?> focusCls = findDeclaringClass(sysUiCls, "onWindowFocusChanged", boolean.class);
        if (focusCls == null) focusCls = Activity.class;
        XposedHelpers.findAndHookMethod(focusCls, "onWindowFocusChanged", boolean.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        if (activity == null) return;
                        boolean hasFocus = (Boolean) param.args[0];
                        if (hasFocus) {
                            emptyNotificationDateHook.onActivityActive(activity);
                            scheduleAutoRotationMarkerRefresh(activity, 0L);
                        } else {
                            setAutoRotationMarker(activity, false, "SysUiActivity lost focus");
                        }
                    }
                });
    }

    private void hookSysUiHomeIntent(Class<?> sysUiCls) {
        Class<?> homeIntentCls = findDeclaringClass(sysUiCls, "onNewIntent", Intent.class);
        if (homeIntentCls == null) {
            homeIntentCls = Activity.class;
        }
        Log.i(TAG, "Hooking CATEGORY_HOME intents on " + homeIntentCls.getName());
        XposedBridge.log(TAG + ": Hooking CATEGORY_HOME intents on " + homeIntentCls.getName());
        XposedHelpers.findAndHookMethod(homeIntentCls, "onNewIntent", Intent.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Activity activity = asSysUiActivity(param.thisObject);
                Intent intent = (Intent) param.args[0];
                if (activity == null || intent == null
                        || !Intent.ACTION_MAIN.equals(intent.getAction())
                        || !intent.hasCategory(Intent.CATEGORY_HOME)) {
                    return;
                }

                String uiMode = getCurrentUiModeName(activity);
                Log.i(TAG, "Received CATEGORY_HOME intent uiMode=" + uiMode
                        + " hasFocus=" + activity.hasWindowFocus());
                View root = getWatchFaceRootIfIdle(activity);
                if (root != null && openTray(root, ids.trayContainer, "notification panel")) {
                    Log.i(TAG, "CATEGORY_HOME@home -> opened notification panel");
                    param.setResult(null);
                    return;
                }

                if (activity.hasWindowFocus()
                        && !intent.getBooleanExtra("android.intent.extra.FROM_HOME_KEY", false)) {
                    Intent normalized = new Intent(intent);
                    normalized.putExtra("android.intent.extra.FROM_HOME_KEY", true);
                    param.args[0] = normalized;
                    Log.i(TAG, "Marked non-watch-face CATEGORY_HOME intent as from-home-key");
                }
            }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            Activity activity = asSysUiActivity(param.thisObject);
            if (activity != null) {
                scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
            }
        }
        });
    }

    private void hookSysUiKeys(Class<?> sysUiCls) {
        Class<?> keyCls = findDeclaringClass(sysUiCls, "dispatchKeyEvent", KeyEvent.class);
        if (keyCls == null) {
            keyCls = Activity.class;
        }
        Log.i(TAG, "Hooking dispatchKeyEvent on " + keyCls.getName());
        XposedBridge.log(TAG + ": Hooking dispatchKeyEvent on " + keyCls.getName());

        XposedHelpers.findAndHookMethod(
                keyCls,
                "dispatchKeyEvent",
                KeyEvent.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        if (activity == null) {
                            return;
                        }
                        if (handleSysUiKeyEvent(activity, (KeyEvent) param.args[0])) {
                            param.setResult(Boolean.TRUE);
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        KeyEvent event = activity == null ? null : (KeyEvent) param.args[0];
                        if (event != null && event.getAction() == KeyEvent.ACTION_UP) {
                            scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
                        }
                    }
                }
        );
    }

    private static Activity asSysUiActivity(Object target) {
        if (!(target instanceof Activity)) {
            return null;
        }
        Activity activity = (Activity) target;
        return SYSUI_ACTIVITY.equals(activity.getClass().getName()) ? activity : null;
    }

    private static Class<?> findDeclaringClass(Class<?> start, String methodName, Class<?>... paramTypes) {
        for (Class<?> c = start; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(methodName, paramTypes);
                if (m != null) {
                    return c;
                }
            } catch (NoSuchMethodException ignored) {
                // Keep walking up the class hierarchy.
            }
        }
        return null;
    }

    private boolean handleSysUiMotion(Activity activity, MotionEvent ev) {
        if (ev == null || ev.getActionMasked() != MotionEvent.ACTION_SCROLL) {
            return false;
        }
        if ((ev.getSource() & InputDevice.SOURCE_ROTARY_ENCODER) != InputDevice.SOURCE_ROTARY_ENCODER) {
            return false;
        }
        if (!activity.hasWindowFocus()) {
            return false;
        }

        ids.ensureResolved(activity.getResources());
        View root = findById(activity, ids.root);
        View carousel = findById(activity, ids.carousel);
        if (root == null || carousel == null || !carousel.isShown()) {
            return false;
        }
        String uiMode = getCurrentUiModeName(activity);
        if (uiMode != null
                && !"MODE_WATCH_FACE".equals(uiMode)
                && !"MODE_CAROUSEL".equals(uiMode)) {
            accumulatedDegrees = 0f;
            return false;
        }
        if (isOverlayActive(root)) {
            accumulatedDegrees = 0f;
            return false;
        }

        float delta = ev.getAxisValue(MotionEvent.AXIS_SCROLL);
        if (delta == 0f) {
            return true;
        }

        float stepDegrees = toRotaryDegrees(activity, ev, delta);
        if (accumulatedDegrees != 0f && Math.signum(stepDegrees) != Math.signum(accumulatedDegrees)) {
            accumulatedDegrees = 0f;
        }
        accumulatedDegrees += stepDegrees;

        if (Math.abs(accumulatedDegrees) > NATIVE_TICK_DEGREES) {
            int keyCode = accumulatedDegrees < 0f
                    ? KeyEvent.KEYCODE_PAGE_DOWN
                    : KeyEvent.KEYCODE_PAGE_UP;
            accumulatedDegrees %= NATIVE_TICK_DEGREES;
            dispatchTilePageKey(activity, root, carousel, keyCode);
            scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
            performCrownTickHaptic(activity, carousel);
        }
        return true;
    }

    private float toRotaryDegrees(Activity activity, MotionEvent ev, float delta) {
        if (cachedScrollFactor <= 0f) {
            float factor = ViewConfiguration.get(activity).getScaledVerticalScrollFactor();
            cachedScrollFactor = factor > 0f ? factor : FALLBACK_SCROLL_FACTOR;
        }
        int devId = ev.getDeviceId();
        if (devId != cachedDeviceId) {
            cachedDeviceId = devId;
            float resAbs = FALLBACK_RESOLUTION_ABS;
            InputDevice device = ev.getDevice();
            if (device != null) {
                InputDevice.MotionRange range = device.getMotionRange(MotionEvent.AXIS_SCROLL);
                if (range != null && range.getResolution() != 0f) {
                    resAbs = Math.abs(range.getResolution());
                }
            }
            cachedResolutionAbs = resAbs;
            if (!loggedRotaryMetrics) {
                loggedRotaryMetrics = true;
                Log.i(TAG, "Rotary metrics: scrollFactor=" + cachedScrollFactor
                        + " resolutionAbs=" + cachedResolutionAbs
                        + " eqAxisThreshold=" + (NATIVE_TICK_DEGREES * cachedResolutionAbs / cachedScrollFactor));
            }
        }
        return (delta * cachedScrollFactor) / cachedResolutionAbs;
    }

    private void performCrownTickHaptic(Activity activity, View carousel) {
        if (carousel.performHapticFeedback(
                HAPTIC_SCROLL_TICK, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)) {
            return;
        }
        try {
            if (cachedVibrator == null) {
                cachedVibrator = activity.getSystemService(Vibrator.class);
            }
            if (cachedVibrator == null) {
                carousel.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                return;
            }
            if (cachedTickEffect == null) {
                cachedTickEffect = VibrationEffect.startComposition()
                        .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, 1.0f)
                        .compose();
            }
            if (cachedHardwareFeedbackAttrs == null) {
                cachedHardwareFeedbackAttrs = new VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
                        .build();
            }
            cachedVibrator.vibrate(cachedTickEffect, cachedHardwareFeedbackAttrs);
        } catch (Throwable t) {
            carousel.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private boolean isOverlayActive(View root) {
        View qsTray = findChildById(root, ids.quickActionsTray);
        if (qsTray != null && qsTray.getBottom() + qsTray.getTranslationY() > 4f) {
            Log.d(TAG, "Overlay active: qsTray bottom=" + (qsTray.getBottom() + qsTray.getTranslationY()));
            return true;
        }

        View notifTray = findChildById(root, ids.trayContainer);
        if (notifTray != null && notifTray.getTop() + notifTray.getTranslationY() < root.getHeight() - 4f) {
            Log.d(TAG, "Overlay active: notifTray top=" + (notifTray.getTop() + notifTray.getTranslationY()));
            return true;
        }

        if (isVisibleAndSized(findChildById(root, ids.managementRoot))
                || isVisibleAndSized(findChildById(root, ids.wfp2ManagementRoot))
                || isVisibleAndSized(findChildById(root, ids.managementList))
                || isVisibleAndSized(findChildById(root, ids.managementAllContent))
                || isVisibleAndSized(findChildById(root, ids.fullViewOuter))) {
            Log.d(TAG, "Overlay active: management/fullView");
            return true;
        }
        return false;
    }

    private void dispatchTilePageKey(Activity activity, View root, View carousel, int keyCode) {
        View target = (carousel instanceof ViewGroup && ((ViewGroup) carousel).getChildCount() > 0)
                ? ((ViewGroup) carousel).getChildAt(0)
                : carousel;

        if (root.isInTouchMode()) {
            tryExitTouchMode(root);
        }
        if (!target.hasFocus()) {
            boolean req = target.requestFocus();
            if (!req && !target.hasFocus()) {
                target.setFocusableInTouchMode(true);
                target.requestFocusFromTouch();
            }
        }
        Log.d(TAG, "Dispatching key=" + keyCode
                + " inTouchMode=" + root.isInTouchMode()
                + " targetFocused=" + target.isFocused()
                + " hasFocus=" + target.hasFocus());
        dispatchingTilePageKey = true;
        try {
            sendKeyDownUp(activity, keyCode);
        } finally {
            dispatchingTilePageKey = false;
        }
        scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
    }

    private void tryExitTouchMode(View root) {
        try {
            if (getViewRootImplMethod == null) {
                getViewRootImplMethod = View.class.getMethod("getViewRootImpl");
            }
            Object vri = getViewRootImplMethod.invoke(root);
            if (vri != null) {
                if (ensureTouchModeMethod == null) {
                    Method m = vri.getClass().getDeclaredMethod("ensureTouchMode", boolean.class);
                    m.setAccessible(true);
                    ensureTouchModeMethod = m;
                }
                ensureTouchModeMethod.invoke(vri, false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "ensureTouchMode(false) failed: " + t);
        }
    }

    private static void sendKeyDownUp(Activity activity, int keyCode) {
        long now = SystemClock.uptimeMillis();
        activity.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        activity.dispatchKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    private static View findById(Activity activity, int id) {
        return id != 0 ? activity.findViewById(id) : null;
    }

    private static View findChildById(View root, int id) {
        return id != 0 ? root.findViewById(id) : null;
    }

    private static boolean isVisibleAndSized(View view) {
        return view != null && view.isShown() && view.getWidth() > 0 && view.getHeight() > 0;
    }

    private String getCurrentUiModeName(Activity activity) {
        try {
            if (modeBusField == null || produceUiModeStateMethod == null) {
                for (Class<?> c = activity.getClass();
                        c != null && c != Activity.class && c != Object.class;
                        c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (f.getType().isPrimitive()) {
                            continue;
                        }
                        f.setAccessible(true);
                        Object val = f.get(activity);
                        if (val == null) {
                            continue;
                        }
                        try {
                            Method m = val.getClass().getMethod("produceUiModeState");
                            m.setAccessible(true);
                            modeBusField = f;
                            produceUiModeStateMethod = m;
                            break;
                        } catch (NoSuchMethodException ignored) {
                            // Keep scanning fields for the UI mode bus.
                        }
                    }
                    if (modeBusField != null) {
                        break;
                    }
                }
            }
            if (modeBusField == null || produceUiModeStateMethod == null) {
                return null;
            }
            Object bus = modeBusField.get(activity);
            if (bus == null) {
                return null;
            }
            Object event = produceUiModeStateMethod.invoke(bus);
            if (event == null) {
                return null;
            }
            if (uiModeEnumField == null) {
                for (Field f : event.getClass().getDeclaredFields()) {
                    if (f.getType().isEnum()) {
                        f.setAccessible(true);
                        uiModeEnumField = f;
                        break;
                    }
                }
            }
            if (uiModeEnumField == null) {
                return null;
            }
            Object mode = uiModeEnumField.get(event);
            String modeName = mode instanceof Enum<?> ? ((Enum<?>) mode).name() : null;
            updateAutoRotationMarker(activity, modeName);
            return modeName;
        } catch (Throwable t) {
            Log.w(TAG, "Failed to read UI mode", t);
            return null;
        }
    }

    private void updateAutoRotationMarker(Activity activity, String uiMode) {
        if (activity == null || uiMode == null) return;
        // Watch face AND the tile carousel both count as "home surface". Keeping the
        // marker high across tile switches is essential: system_server reads this
        // marker to decide whether an injected PAGE_DOWN should flip tiles (home) or
        // be converted into a real Back key (elsewhere).
        boolean onHome = "MODE_WATCH_FACE".equals(uiMode) || "MODE_CAROUSEL".equals(uiMode);
        boolean enabled = onHome && activity.hasWindowFocus();
        setAutoRotationMarker(activity, enabled, uiMode);
    }

    private void setAutoRotationMarker(Context context, boolean enabled, String reason) {
        if (context == null) return;
        int value = enabled ? 1 : 0;
        if (lastAutoRotationMarker == value) return;
        try {
            int current = Settings.System.getInt(
                    context.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0);
            if (current != value && !Settings.System.putInt(
                    context.getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, value)) {
                Log.w(TAG, "Auto-rotation marker write rejected; wanted=" + value + " reason=" + reason);
                return;
            }
            lastAutoRotationMarker = value;
            Log.i(TAG, "Auto-rotation marker enabled=" + enabled + " reason=" + reason);
        } catch (Throwable t) {
            Log.w(TAG, "Failed to update Auto-rotation marker reason=" + reason, t);
        }
    }

    private void scheduleAutoRotationMarkerRefresh(Activity activity, long delayMs) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
        if (decor == null) return;
        Runnable refresh = new Runnable() {
            @Override
            public void run() {
                if (!activity.isFinishing() && !activity.isDestroyed()) {
                    getCurrentUiModeName(activity);
                }
            }
        };
        if (delayMs <= 0L) {
            decor.post(refresh);
        } else {
            decor.postDelayed(refresh, delayMs);
        }
    }

    private View getWatchFaceRootIfIdle(Activity activity) {
        if (!activity.hasWindowFocus()) {
            return null;
        }
        ids.ensureResolved(activity.getResources());
        View root = findById(activity, ids.root);
        if (root == null) {
            return null;
        }
        String uiMode = getCurrentUiModeName(activity);
        if (!"MODE_WATCH_FACE".equals(uiMode) || isOverlayActive(root)) {
            Log.d(TAG, "SysUi not idle WatchFace: uiMode=" + uiMode);
            return null;
        }
        return root;
    }

    private View getTileNavigationRootIfIdle(Activity activity) {
        if (!activity.hasWindowFocus()) {
            return null;
        }
        ids.ensureResolved(activity.getResources());
        View root = findById(activity, ids.root);
        if (root == null) {
            return null;
        }
        String uiMode = getCurrentUiModeName(activity);
        if ((!"MODE_WATCH_FACE".equals(uiMode) && !"MODE_CAROUSEL".equals(uiMode))
                || isOverlayActive(root)) {
            Log.d(TAG, "SysUi not on watch face/tile carousel: uiMode=" + uiMode);
            return null;
        }
        return root;
    }

    private boolean handleSysUiKeyEvent(Activity activity, KeyEvent event) {
        if (event == null) {
            return false;
        }
        int keyCode = event.getKeyCode();
        if (dispatchingTilePageKey
                && (keyCode == KeyEvent.KEYCODE_PAGE_UP || keyCode == KeyEvent.KEYCODE_PAGE_DOWN)) {
            return false;
        }
        if (keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KEYCODE_TILE_LEFT
                || keyCode == KEYCODE_DRAWER_INJECT
                || keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KEYCODE_STEM_PRIMARY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            Log.i(TAG, "Key received code=" + keyCode + " action=" + event.getAction()
                    + " repeat=" + event.getRepeatCount() + " uiMode=" + getCurrentUiModeName(activity));
        }
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return handleWatchFaceBackTileKey(activity, event);
        }
        if (keyCode == KeyEvent.KEYCODE_HOME || keyCode == KEYCODE_STEM_PRIMARY
                || keyCode == KEYCODE_HOME_INJECT) {
            return handleWatchFacePanelKey(activity, event, false);
        }
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KEYCODE_QS_INJECT) {
            return handleWatchFacePanelKey(activity, event, true);
        }
        if (keyCode == KEYCODE_TILE_LEFT || keyCode == KEYCODE_DRAWER_INJECT) {
            return handleAppDrawerKey(activity, event);
        }
        if (keyCode == KEYCODE_TILE_LEFT_INJECT) {
            return handleWatchFaceTileKey(activity, event, keyCode);
        }
        if (keyCode == KEYCODE_TILE_RIGHT_INJECT) {
            return handleWatchFaceTileDirectionKey(activity, event, false);
        }
        // Edge touches inject naked page keys. dispatchTilePageKey's own PAGE_UP/DOWN
        // is filtered out above by the dispatchingTilePageKey guard.
        if (keyCode == KeyEvent.KEYCODE_PAGE_DOWN) {
            return handleWatchFaceTileDirectionKey(activity, event, false);
        }
        if (keyCode == KeyEvent.KEYCODE_PAGE_UP) {
            return handleWatchFaceTileDirectionKey(activity, event, true);
        }
        return false;
    }

    private boolean handleWatchFacePanelKey(Activity activity, KeyEvent event, boolean quickSettings) {
        boolean handledDown = quickSettings ? qsPanelKeyDown : homePanelKeyDown;
        if (event.getAction() == KeyEvent.ACTION_UP) {
            if (quickSettings) qsPanelKeyDown = false; else homePanelKeyDown = false;
            return handledDown;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return handledDown;
        if (event.getRepeatCount() > 0) return handledDown;
        View root = getWatchFaceRootIfIdle(activity);
        if (root == null) return false;
        int trayId = quickSettings ? ids.quickActionsTray : ids.trayContainer;
        boolean opened = openTray(root, trayId, quickSettings ? "QS panel" : "notification panel");
        if (opened) {
            if (quickSettings) qsPanelKeyDown = true; else homePanelKeyDown = true;
            Log.i(TAG, "WatchFace key=" + event.getKeyCode() + " -> opened "
                    + (quickSettings ? "QS" : "notifications"));
        }
        return opened;
    }

    private boolean handleWatchFaceBackTileKey(Activity activity, KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP) {
            boolean handled = backTileKeyDown;
            backTileKeyDown = false;
            return handled;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return backTileKeyDown;
        if (event.getRepeatCount() > 0) return backTileKeyDown;
        View root = getTileNavigationRootIfIdle(activity);
        if (root == null) return false;
        View carousel = findById(activity, ids.carousel);
        if (carousel == null || !carousel.isShown()) return false;
        backTileKeyDown = true;
        dispatchTilePageKey(activity, root, carousel, KeyEvent.KEYCODE_PAGE_DOWN);
        Log.i(TAG, "Back@home -> dispatched right tile navigation (watch face/carousel)");
        return true;
    }

    private boolean handleAppDrawerKey(Activity activity, KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_UP) {
            boolean handled = drawerKeyDown;
            drawerKeyDown = false;
            return handled;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return drawerKeyDown;
        if (event.getRepeatCount() > 0) return drawerKeyDown;
        if (getTileNavigationRootIfIdle(activity) == null) return false;
        if (openAppDrawer(activity)) {
            drawerKeyDown = true;
            setAutoRotationMarker(activity, false, "opening app drawer");
            Log.i(TAG, "App Switch/F9 -> opened app drawer");
            return true;
        }
        return false;
    }

    private boolean handleWatchFaceTileKey(Activity activity, KeyEvent event, int keyCode) {
        if (event.getAction() == KeyEvent.ACTION_UP) {
            boolean handled = leftTileKeyDown;
            leftTileKeyDown = false;
            return handled;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return leftTileKeyDown;
        if (event.getRepeatCount() > 0) return leftTileKeyDown;
        View root = getWatchFaceRootIfIdle(activity);
        if (root == null) return false;
        View carousel = findById(activity, ids.carousel);
        if (carousel == null || !carousel.isShown()) return false;
        leftTileKeyDown = true;
        dispatchTilePageKey(activity, root, carousel, KeyEvent.KEYCODE_PAGE_UP);
        Log.i(TAG, "WatchFace key=" + keyCode + " -> dispatched left tile navigation");
        return true;
    }

    private boolean handleWatchFaceTileDirectionKey(Activity activity, KeyEvent event, boolean left) {
        if (event.getAction() == KeyEvent.ACTION_UP) return true;
        if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0) return true;
        View root = getWatchFaceRootIfIdle(activity);
        if (root == null) return false;
        View carousel = findById(activity, ids.carousel);
        if (carousel == null || !carousel.isShown()) return false;
        dispatchTilePageKey(activity, root, carousel,
                left ? KeyEvent.KEYCODE_PAGE_UP : KeyEvent.KEYCODE_PAGE_DOWN);
        Log.i(TAG, "Injected key=" + event.getKeyCode() + " -> tile " + (left ? "left" : "right"));
        return true;
    }

    private void hookWatchFaceComplicationLabels(ClassLoader classLoader) {
        try {
            Class<?> eventCls = XposedHelpers.findClass(CONTENT_DESC_LABELS_EVENT, classLoader);
            XposedBridge.hookAllConstructors(eventCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    updateWatchFaceComplicationRects(param.args);
                }
            });
            Log.i(TAG, "Hooking watch-face complication labels on " + eventCls.getName());
        } catch (Throwable t) {
            Log.w(TAG, "Watch-face complication label hook unavailable: " + t);
        }
    }

    private void updateWatchFaceComplicationRects(Object[] ctorArgs) {
        if (ctorArgs == null) return;
        Object[] labels = null;
        for (Object arg : ctorArgs) {
            if (arg instanceof Object[]) {
                labels = (Object[]) arg;
                break;
            }
        }
        if (labels == null || labels.length == 0) {
            watchFaceComplicationRects = Collections.emptyList();
            return;
        }
        List<Rect> rects = new ArrayList<>();
        for (Object label : labels) {
            if (label == null) continue;
            try {
                if (labelRectField == null || labelTapIntentField == null) {
                    for (Field f : label.getClass().getDeclaredFields()) {
                        if (Rect.class.equals(f.getType())) {
                            f.setAccessible(true);
                            labelRectField = f;
                        } else if (PendingIntent.class.equals(f.getType())) {
                            f.setAccessible(true);
                            labelTapIntentField = f;
                        }
                    }
                }
                if (labelRectField == null || labelTapIntentField == null) continue;
                Object tapIntent = labelTapIntentField.get(label);
                Object rectObj = labelRectField.get(label);
                if (tapIntent != null && rectObj instanceof Rect) {
                    Rect r = (Rect) rectObj;
                    if (!r.isEmpty()) {
                        rects.add(new Rect(r));
                    }
                }
            } catch (Throwable ignored) {
                // Skip malformed label entries.
            }
        }
        watchFaceComplicationRects = rects.isEmpty() ? Collections.emptyList() : rects;
        if (!rects.isEmpty()) {
            Log.i(TAG, "Updated tappable watch-face complications count=" + rects.size());
        }
    }

    private void hookWatchFaceTouch(Class<?> sysUiCls) {
        if (touchHookInstalled) return;
        Class<?> touchCls = findDeclaringClass(sysUiCls, "dispatchTouchEvent", MotionEvent.class);
        if (touchCls == null) touchCls = Activity.class;
        XposedHelpers.findAndHookMethod(touchCls, "dispatchTouchEvent", MotionEvent.class,
                new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        if (activity == null) return;
                        MotionEvent ev = (MotionEvent) param.args[0];
                        if (handleWatchFaceTouchBefore(activity, ev)) param.setResult(Boolean.TRUE);
                    }

                    @Override protected void afterHookedMethod(MethodHookParam param) {
                        Activity activity = asSysUiActivity(param.thisObject);
                        MotionEvent ev = activity == null ? null : (MotionEvent) param.args[0];
                        if (activity != null && ev != null) {
                            handleWatchFaceTouchAfter(activity, ev);
                        }
                        if (ev != null && (ev.getActionMasked() == MotionEvent.ACTION_UP
                                || ev.getActionMasked() == MotionEvent.ACTION_CANCEL)) {
                            scheduleAutoRotationMarkerRefresh(activity, AUTO_ROTATION_MARKER_REFRESH_MS);
                        }
                    }
                });
        touchHookInstalled = true;
        Log.i(TAG, "Hooking watch-face background tap/hold");
    }

    private boolean handleWatchFaceTouchBefore(Activity activity, MotionEvent ev) {
        if (ev == null) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
            Log.i(TAG, "Touch event action=" + action + " xy=" + ev.getX() + "," + ev.getY());
        }
        if (action == MotionEvent.ACTION_DOWN) {
            View root = getWatchFaceRootIfIdle(activity);
            if (root == null) {
                Log.i(TAG, "Touch ignored: not idle watch face");
                watchFaceTouchTracking = false;
                watchFaceTouchPassthrough = false;
                return false;
            }
            if (isWatchFaceInteractiveTarget(root, ev.getX(), ev.getY())) {
                watchFaceTouchPassthrough = true;
                watchFaceTouchTracking = false;
                return false;
            }
            watchFaceTouchPassthrough = false;
            watchFaceTouchTracking = true;
            watchFaceDownX = ev.getX(); watchFaceDownY = ev.getY();
            watchFaceDownAt = ev.getEventTime(); watchFaceLongPressHandled = false;
            return false;
        }
        if (watchFaceTouchPassthrough) {
            return false;
        }
        if (!watchFaceTouchTracking) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            float slop = Math.max(18f, ViewConfiguration.get(activity).getScaledTouchSlop());
            float dx = ev.getX() - watchFaceDownX, dy = ev.getY() - watchFaceDownY;
            if (dx * dx + dy * dy > slop * slop) { watchFaceTouchTracking = false; return false; }
            if (!watchFaceLongPressHandled && ev.getEventTime() - watchFaceDownAt >= getLongPressTimeoutMs(activity)) {
                View root = getWatchFaceRootIfIdle(activity);
                if (root != null) {
                    watchFaceLongPressHandled = openTray(root, ids.quickActionsTray, "QS panel");
                    if (watchFaceLongPressHandled) return false;
                }
            }
            return false;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            watchFaceTouchTracking = false;
            watchFaceTouchPassthrough = false;
            return false;
        }
        return false;
    }

    private void handleWatchFaceTouchAfter(Activity activity, MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!watchFaceTouchTracking) return;
            View root = findById(activity, ids.root);
            View overlay = root == null ? null : findChildById(root, ids.watchFaceOverlay);
            if (overlay != null && hasPressedClickableView(overlay, overlay)) {
                Log.i(TAG, "Touch passthrough: watchface overlay view became pressed on DOWN");
                watchFaceTouchPassthrough = true;
                watchFaceTouchTracking = false;
            }
            return;
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            watchFaceTouchTracking = false;
            watchFaceTouchPassthrough = false;
            return;
        }
        if (action != MotionEvent.ACTION_UP) return;

        if (watchFaceTouchPassthrough) {
            watchFaceTouchPassthrough = false;
            watchFaceTouchTracking = false;
            return;
        }
        if (!watchFaceTouchTracking) return;
        watchFaceTouchTracking = false;

        boolean held = watchFaceLongPressHandled
                || ev.getEventTime() - watchFaceDownAt >= getLongPressTimeoutMs(activity);
        if (held) {
            if (!watchFaceLongPressHandled) {
                View root = getWatchFaceRootIfIdle(activity);
                if (root != null) {
                    boolean opened = openTray(root, ids.quickActionsTray, "QS panel");
                    Log.i(TAG, "Long press -> QS opened=" + opened);
                }
            }
            return;
        }

        View root = getWatchFaceRootIfIdle(activity);
        if (root == null) {
            Log.i(TAG, "Tap ignored after dispatch: SysUi left idle watch face");
            return;
        }
        boolean opened = openTray(root, ids.trayContainer, "notification panel");
        Log.i(TAG, "Tap -> notifications opened=" + opened);
    }

    private boolean isWatchFaceInteractiveTarget(View root, float x, float y) {
        int[] rootLoc = new int[2];
        root.getLocationOnScreen(rootLoc);
        float sx = x + rootLoc[0];
        float sy = y + rootLoc[1];

        List<Rect> complications = watchFaceComplicationRects;
        int ix = Math.round(sx);
        int iy = Math.round(sy);
        for (int i = 0; i < complications.size(); i++) {
            Rect r = complications.get(i);
            if (r.contains(ix, iy)) {
                Log.i(TAG, "Touch passthrough: complication rect=" + r);
                return true;
            }
        }

        View overlay = findChildById(root, ids.watchFaceOverlay);
        if (overlay != null && hitsOverlayInteractiveOrDelegate(overlay, overlay, sx, sy)) {
            return true;
        }

        // Fallback if watchface_overlay ID is absent on another Wear OS build.
        View ongoing = findChildById(root, ids.ongoingActivityIcon);
        if (ongoing != null && ongoing.isShown() && ongoing.isEnabled()) {
            if (isPointInsideScreen(ongoing, sx, sy)) {
                Log.i(TAG, "Touch passthrough: ongoing_activity_icon direct hit");
                return true;
            }
            if (ongoing.getParent() instanceof View
                    && hitsTouchDelegate((View) ongoing.getParent(), sx, sy)) {
                Log.i(TAG, "Touch passthrough: ongoing_activity_icon parent TouchDelegate");
                return true;
            }
        }
        return false;
    }

    private boolean hitsOverlayInteractiveOrDelegate(View view, View overlayRoot, float sx, float sy) {
        if (view == null || !view.isShown() || view.getAlpha() <= 0.05f) {
            return false;
        }
        if (view != overlayRoot && view.isEnabled()
                && (view.isClickable() || view.isLongClickable())
                && isPointInsideScreen(view, sx, sy)) {
            Log.i(TAG, "Touch passthrough: clickable view=" + view.getClass().getSimpleName()
                    + " id=0x" + Integer.toHexString(view.getId()));
            return true;
        }
        if (view.getTouchDelegate() != null && hasShownClickableDescendant(view, view)
                && hitsTouchDelegate(view, sx, sy)) {
            Log.i(TAG, "Touch passthrough: TouchDelegate on " + view.getClass().getSimpleName()
                    + " id=0x" + Integer.toHexString(view.getId()));
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hitsOverlayInteractiveOrDelegate(group.getChildAt(i), overlayRoot, sx, sy)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hitsTouchDelegate(View host, float sx, float sy) {
        TouchDelegate td = host.getTouchDelegate();
        if (td == null) return false;
        try {
            AccessibilityNodeInfo.TouchDelegateInfo info = td.getTouchDelegateInfo();
            if (info == null) return false;
            int[] hostLoc = new int[2];
            host.getLocationOnScreen(hostLoc);
            int lx = Math.round(sx - hostLoc[0]);
            int ly = Math.round(sy - hostLoc[1]);
            int count = info.getRegionCount();
            for (int i = 0; i < count; i++) {
                Region region = info.getRegionAt(i);
                if (region != null) {
                    Rect bounds = region.getBounds();
                    if (bounds.contains(lx, ly)) {
                        Log.i(TAG, "TouchDelegate hit bounds=" + bounds + " local=" + lx + "," + ly);
                        return true;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "TouchDelegate hit check failed", t);
        }
        return false;
    }

    private boolean hasShownClickableDescendant(View view, View skipSelf) {
        if (view == null || !view.isShown() || view.getAlpha() <= 0.05f) return false;
        if (view != skipSelf && view.isEnabled()
                && (view.isClickable() || view.isLongClickable())
                && view.getWidth() > 0 && view.getHeight() > 0) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasShownClickableDescendant(group.getChildAt(i), skipSelf)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean hasPressedClickableView(View view, View overlayRoot) {
        if (view == null || !view.isShown()) return false;
        if (view != overlayRoot && view.isPressed() && view.isEnabled()
                && (view.isClickable() || view.isLongClickable())) {
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (hasPressedClickableView(group.getChildAt(i), overlayRoot)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isPointInsideScreen(View target, float sx, float sy) {
        if (target == null || !target.isShown() || target.getWidth() <= 0 || target.getHeight() <= 0) {
            return false;
        }
        int[] targetLoc = new int[2];
        target.getLocationOnScreen(targetLoc);
        return sx >= targetLoc[0] && sx < targetLoc[0] + target.getWidth()
                && sy >= targetLoc[1] && sy < targetLoc[1] + target.getHeight();
    }

    private static long getLongPressTimeoutMs(Activity activity) {
        try {
            return Math.max(1L, android.view.ViewConfiguration.getLongPressTimeout());
        } catch (Throwable t) {
            Log.w(TAG, "Unable to read system long-press timeout; using 500ms", t);
            return 500L;
        }
    }

    private static boolean openAppDrawer(Activity activity) {
        try {
            Intent intent = new Intent()
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("scrollToTop", true)
                    .setClassName(SYSUI_PKG, ALL_APPS_ACTIVITY);
            Bundle opts = new Bundle();
            opts.putBoolean("android.activity.disableStarting", true);
            activity.startActivity(intent, opts);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to open app drawer", t);
            return false;
        }
    }

    private boolean openTray(View root, int trayViewId, String label) {
        View trayView = findChildById(root, trayViewId);
        if (trayView == null) {
            return false;
        }
        try {
            if (trayControllerField == null) {
                for (Field f : trayView.getClass().getDeclaredFields()) {
                    if (!f.getType().isPrimitive()) {
                        f.setAccessible(true);
                        trayControllerField = f;
                        break;
                    }
                }
            }
            if (trayControllerField == null) {
                return false;
            }
            Object controller = trayControllerField.get(trayView);
            if (controller == null) {
                return false;
            }
            if (openTrayMethod == null) {
                Method m = controller.getClass().getMethod("r");
                m.setAccessible(true);
                openTrayMethod = m;
            }
            Object res = openTrayMethod.invoke(controller);
            boolean opened = Boolean.TRUE.equals(res);
            if (opened) {
                if (trayViewId == ids.trayContainer) {
                    emptyNotificationDateHook.refreshDateIfChanged();
                }
                setAutoRotationMarker(root.getContext(), false, "opened " + label);
            }
            return opened;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to open " + label, t);
            return false;
        }
    }
}
