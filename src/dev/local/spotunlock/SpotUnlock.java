package dev.local.spotunlock;

import android.app.AndroidAppHelper;
import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.wifi.ScanResult;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Runs inside com.google.android.gms.
 *
 * GMS 26.49.34 gates Locator Tag / Find Hub initial pairing in
 * elrf.f() behind klnm.N() ("enable_fast_pair_spot_integration").
 * On this device the Phenotype flag resolves to false, so the tracker's
 * valid Fast Pair advertisement is classified as DEVICE_NOT_SUPPORTED.
 *
 * Hooking the accessor from process start makes the NearbyDiscovery code
 * take its normal SPOT path. No tracker or Bluetooth data is fabricated.
 */
public final class SpotUnlock implements IXposedHookLoadPackage {
    private static final String TAG = "FineTrackSpotUnlock";
    private static final AtomicBoolean SPOT_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean SETTINGS_GET_SENT = new AtomicBoolean();
    private static final AtomicBoolean SETTINGS_CHANGE_SENT = new AtomicBoolean();
    private static final AtomicBoolean OUTCOME_LOGGED = new AtomicBoolean();
    private static final Set<String> OBSERVED_RESULTS = new HashSet<>();
    private static final Set<String> PROTECTED_FAST_PAIR_COMPONENTS = new HashSet<>(java.util.Arrays.asList(
            "com.google.android.gms.nearby.discovery.fastpair.HalfSheetActivity",
            "com.google.android.gms.nearby.discovery.fastpair.slice.FastPairSliceProvider",
            "com.google.android.gms.nearby.discovery.service.DiscoveryService",
            "com.google.android.gms.nearby.discovery.devices.DevicesListActivity"));
    private static final String PREF_BLOCKED_BSSIDS = "finetrack_spotunlock_blocked_bssids";
    private static final String REDACTED_BSSID = "02:00:00:00:00:00";
    private static final long BSSID_CACHE_TTL_MS = 5000L;
    private static final AtomicBoolean WIFI_FILTER_LOGGED = new AtomicBoolean();
    private static volatile Application settingsApplication;
    private static volatile long bssidCacheAtMs;
    private static volatile String[] cachedBlockedBssids = new String[0];

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"com.google.android.gms".equals(lpparam.packageName)) {
            return;
        }
        final String processName = lpparam.processName;
        final boolean isMainProcess = "com.google.android.gms".equals(processName);
        final boolean isUiProcess = "com.google.android.gms.ui".equals(processName);
        final boolean isPersistentProcess = "com.google.android.gms.persistent".equals(processName);
        if (!isMainProcess && !isUiProcess && !isPersistentProcess) {
            return;
        }
        XposedBridge.log(TAG + ": [" + processName + "] hooks initializing");
        maskChinaFeatureForGms();
        keepFastPairComponentsEnabled();
        // GMS 26.49.34: EnableFindMyDeviceModule__enable_fast_pair_accessories.
        // Without this gate FastPairApiChimeraService never publishes the
        // SpotFastPair binder and GoogleApiManager reports API_UNAVAILABLE.
        hookTrue(lpparam, "kjia", "b", "enable_fast_pair_accessories");
        // GMS 26.49.34: enable_fast_pair_spot_integration (Nearby flags).
        // Evaluated in both com.google.android.gms (DiscoveryService) and
        // com.google.android.gms.ui (HalfSheetActivity / Lekut.C).
        hookTrue(lpparam, "klnm", "N", "enable_fast_pair_spot_integration");
        // Optional Find Hub network gates from the same module family.
        hookTrue(lpparam, "kjia", "d", "enable_self_location_reporting");
        hookTrue(lpparam, "kjhz", "k", "enable_spot_client_actions_handler");
        installSpotApiDiagnostic(lpparam);
        if (isMainProcess || isUiProcess) {
            observeFastPairHandlers(lpparam);
        }
        if (isUiProcess) {
            observeUiState(lpparam);
        }
        if (isMainProcess || isPersistentProcess) {
            installWifiBssidFilter(lpparam);
        }
        if (isMainProcess) {
            observeSpotProvisioning(lpparam);
            observePairingOutcome(lpparam.classLoader);
            installServerSettingsSync(lpparam.classLoader);
        }
    }

    private static void maskChinaFeatureForGms() {
        try {
            final Class<?> pm = XposedHelpers.findClass("android.app.ApplicationPackageManager", null);
            final XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(final MethodHookParam param) {
                    if (!param.hasThrowable() && param.args.length > 0
                            && "cn.google.services".equals(param.args[0])
                            && Boolean.TRUE.equals(param.getResult())) {
                        param.setResult(false);
                    }
                }
            };
            XposedHelpers.findAndHookMethod(pm, "hasSystemFeature", String.class, hook);
            try {
                XposedHelpers.findAndHookMethod(pm, "hasSystemFeature", String.class, int.class, hook);
            } catch (final Throwable ignored) {
            }
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": maskChinaFeature failed: " + t);
        }
    }

    private static void keepFastPairComponentsEnabled() {
        try {
            final Class<?> pm = XposedHelpers.findClass("android.app.ApplicationPackageManager", null);
            XposedHelpers.findAndHookMethod(pm, "setComponentEnabledSetting",
                    ComponentName.class, int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(final MethodHookParam param) {
                            final ComponentName component = (ComponentName) param.args[0];
                            final int state = (Integer) param.args[1];
                            if (component == null
                                    || !"com.google.android.gms".equals(component.getPackageName())
                                    || !PROTECTED_FAST_PAIR_COMPONENTS.contains(component.getClassName())
                                    || state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                                    || state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                                return;
                            }
                            XposedBridge.log(TAG + ": blocked disabling " + component.getClassName());
                            param.setResult(null);
                        }
                    });
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": keepFastPairComponents failed: " + t);
        }
    }

    /**
     * GMS 26.49.34 Find Hub network settings:
     * client cnvp(Context), get c(GetFindMyDeviceSettingsRequest),
     * change b(ChangeFindMyDeviceSettingsRequest), response callback cnvm.c.
     * Read the real account state; if the network is not fully enabled, submit
     * Google's normal "all locations" mode (networkMode=2), as the upstream
     * GmsFastPairDiagnostics module does.
     */
    private static void installServerSettingsSync(final ClassLoader loader) {
        try {
            final Class<?> callback = XposedHelpers.findClass("cnvm", loader);
            XposedBridge.hookAllMethods(callback, "c", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(final MethodHookParam param) {
                    if (param.args == null || param.args.length != 2 || param.args[1] == null) {
                        return;
                    }
                    final Object response = param.args[1];
                    final boolean findMyDevice = booleanField(response, "a");
                    final boolean secondary = booleanField(response, "b");
                    final boolean networkEnabled = booleanField(response, "f");
                    final int networkMode = nestedIntField(response, "c", "a");
                    final boolean ready = findMyDevice && secondary && networkEnabled && networkMode == 2;
                    XposedBridge.log(TAG + ": account Find Hub settings ready=" + ready
                            + " a=" + findMyDevice + " b=" + secondary + " f=" + networkEnabled
                            + " networkMode=" + networkMode + " status=" + param.args[0]);
                    if (!ready) {
                        submitAccountSettings(loader);
                    }
                }
            });
            XposedBridge.log(TAG + ": hooked cnvm.c account settings readback");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": settings callback hook failed: " + t);
        }
        try {
            XposedBridge.hookAllMethods(Instrumentation.class, "callApplicationOnCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(final MethodHookParam param) {
                    if (param.args == null || param.args.length == 0
                            || !(param.args[0] instanceof Application)) {
                        return;
                    }
                    settingsApplication = (Application) param.args[0];
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Thread.sleep(6000L);
                                requestAccountSettings(loader);
                            } catch (final Throwable t) {
                                XposedBridge.log(TAG + ": settings sync thread failed: " + t);
                            }
                        }
                    }, "FindHubSettingsSync").start();
                }
            });
            XposedBridge.log(TAG + ": hooked Instrumentation.callApplicationOnCreate settings sync");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": settings sync startup hook failed: " + t);
        }
    }

    private static void requestAccountSettings(final ClassLoader loader) {
        if (settingsApplication == null || !SETTINGS_GET_SENT.compareAndSet(false, true)) {
            return;
        }
        try {
            final Object client = XposedHelpers.newInstance(XposedHelpers.findClass("cnvp", loader), settingsApplication);
            final Object request = XposedHelpers.newInstance(XposedHelpers.findClass(
                    "com.google.android.gms.findmydevice.spot.GetFindMyDeviceSettingsRequest", loader));
            XposedHelpers.callMethod(client, "c", request);
            XposedBridge.log(TAG + ": requested account Find Hub settings via cnvp.c");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": account settings read failed: " + t);
        }
    }

    private static void submitAccountSettings(final ClassLoader loader) {
        if (settingsApplication == null || !SETTINGS_CHANGE_SENT.compareAndSet(false, true)) {
            return;
        }
        try {
            final Object networkSettings = XposedHelpers.newInstance(XposedHelpers.findClass(
                    "com.google.android.gms.findmydevice.spot.FindMyDeviceNetworkSettings", loader));
            XposedHelpers.setIntField(networkSettings, "a", 2);
            final Object request = XposedHelpers.newInstance(XposedHelpers.findClass(
                    "com.google.android.gms.findmydevice.spot.ChangeFindMyDeviceSettingsRequest", loader));
            XposedHelpers.setObjectField(request, "a", Boolean.TRUE);
            XposedHelpers.setObjectField(request, "b", Boolean.TRUE);
            XposedHelpers.setObjectField(request, "c", networkSettings);
            XposedHelpers.setBooleanField(request, "d", true);
            final Object client = XposedHelpers.newInstance(XposedHelpers.findClass("cnvp", loader), settingsApplication);
            XposedHelpers.callMethod(client, "b", request);
            XposedBridge.log(TAG + ": submitted account Find Hub settings networkMode=2 via cnvp.b");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": account settings change failed: " + t);
        }
    }

    private static boolean booleanField(final Object owner, final String name) {
        try {
            return XposedHelpers.getBooleanField(owner, name);
        } catch (final Throwable ignored) {
            return false;
        }
    }

    private static int nestedIntField(final Object owner, final String name, final String nestedName) {
        try {
            final Object nested = XposedHelpers.getObjectField(owner, name);
            return nested == null ? -1 : XposedHelpers.getIntField(nested, nestedName);
        } catch (final Throwable ignored) {
            return -1;
        }
    }

    private static void hookTrue(final XC_LoadPackage.LoadPackageParam lpparam,
                                 final String className,
                                 final String methodName,
                                 final String flagName) {
        try {
            final Class<?> flags = XposedHelpers.findClass(className, lpparam.classLoader);
            final AtomicBoolean logged = new AtomicBoolean();
            XposedBridge.hookAllMethods(flags, methodName, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(final MethodHookParam param) {
                    if (logged.compareAndSet(false, true)) {
                        XposedBridge.log(TAG + ": [" + lpparam.processName + "] "
                                + flagName + " (" + className + "." + methodName + ") -> true");
                    }
                    return Boolean.TRUE;
                }
            });
            Log.i(TAG, "[" + lpparam.processName + "] hooked " + className + "." + methodName + " (" + flagName + ")");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [" + lpparam.processName + "] failed to hook "
                    + className + "." + methodName + ": " + t);
        }
    }

    private static void installSpotApiDiagnostic(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            final Class<?> spotAvailability = XposedHelpers.findClass("ekdv", lpparam.classLoader);
            XposedBridge.hookAllMethods(spotAvailability, "a", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(final MethodHookParam param) {
                    if (param.getResult() instanceof Boolean && SPOT_LOGGED.compareAndSet(false, true)) {
                        final Object cached = XposedHelpers.getObjectField(param.thisObject, "g");
                        final boolean cachedResult = XposedHelpers.getBooleanField(param.thisObject, "f");
                        XposedBridge.log(TAG + ": [" + lpparam.processName + "] SpotApi available="
                                + param.getResult() + " cached=" + cachedResult + " checkedAt=" + cached);
                    }
                }
            });
            XposedBridge.log(TAG + ": [" + lpparam.processName + "] hooked ekdv.a() diagnostics");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [" + lpparam.processName + "] failed to hook ekdv.a(): " + t);
        }
    }

    private static void observeUiState(final XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            final Class<?> stateModel = XposedHelpers.findClassIfExists("elcs", lpparam.classLoader);
            if (stateModel != null) {
                XposedBridge.hookAllMethods(stateModel, "h", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        if (param.args != null && param.args.length > 0 && param.args[0] != null) {
                            XposedBridge.log(TAG + ": [com.google.android.gms.ui] HalfSheet state=" + param.args[0]);
                        }
                    }
                });
            }
            final Class<?> initiator = XposedHelpers.findClassIfExists("cncf", lpparam.classLoader);
            if (initiator != null) {
                XposedBridge.hookAllMethods(initiator, "h", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        XposedBridge.log(TAG + ": [com.google.android.gms.ui] ProvisionInitiator.h step="
                                + (param.args != null && param.args.length > 0 ? param.args[0] : "?"));
                    }
                });
                XposedBridge.hookAllMethods(initiator, "i", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        XposedBridge.log(TAG + ": [com.google.android.gms.ui] ProvisionInitiator.i step="
                                + (param.args != null && param.args.length > 0 ? param.args[0] : "?"));
                    }
                });
            }
            final Class<?> provOutcome = XposedHelpers.findClassIfExists("cncg", lpparam.classLoader);
            if (provOutcome != null) {
                XposedBridge.hookAllMethods(provOutcome, "c", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(final MethodHookParam param) {
                        XposedBridge.log(TAG + ": [com.google.android.gms.ui] ProvisionOutcome status="
                                + (param.args != null && param.args.length > 0 ? param.args[0] : "?"));
                    }
                });
            }
            XposedBridge.log(TAG + ": [com.google.android.gms.ui] hooked HalfSheet/Provision UI observers");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [com.google.android.gms.ui] UI observers failed: " + t);
        }
    }

    /**
     * Diagnostic only: several NearbyDiscovery handlers accept the obfuscated
     * discovery item "elly" and return a status code. Log each distinct
     * (class, method, result) tuple so the final locator-tag eligibility
     * decision can be identified on GMS 26.49.34.
     */
    private static void observeFastPairHandlers(final XC_LoadPackage.LoadPackageParam lpparam) {
        final String[][] handlers = {
            {"elnq", "c"}, {"elqs", "c"}, {"ekqu", "c"}, {"elrb", "f"},
            {"elrc", "c"}, {"ekrc", "c"}, {"elqv", "f"}, {"elnp", "c"},
            {"elmw", "c"}, {"elmx", "f"}, {"elmy", "c"}, {"elob", "f"},
            {"eloc", "c"}, {"elqm", "f"}, {"elqn", "c"}, {"elqw", "c"},
            {"elrf", "f"}, {"elrg", "c"}, {"elri", "f"}, {"elrj", "c"},
            {"ekbd", "H"}, {"ekbd", "G"}, {"elhw", "a"}, {"elkp", "n"},
            {"elql", "e"}, {"eluw", "d"}, {"eldf", "Q"}, {"emhq", "b"}
        };
        for (final String[] item : handlers) {
            try {
                final Class<?> c = XposedHelpers.findClassIfExists(item[0], lpparam.classLoader);
                if (c == null) {
                    continue;
                }
                XposedBridge.hookAllMethods(c, item[1], new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        if (param.hasThrowable() || param.getResult() == null) {
                            return;
                        }
                        final Object r = param.getResult();
                        if (!(r instanceof Integer) && !(r instanceof Boolean)) {
                            return;
                        }
                        final String id = item[0] + "." + item[1] + "=" + r;
                        synchronized (OBSERVED_RESULTS) {
                            if (OBSERVED_RESULTS.size() > 120 || !OBSERVED_RESULTS.add(id)) {
                                return;
                            }
                        }
                        XposedBridge.log(TAG + ": [" + lpparam.processName + "] handler " + id);
                    }
                });
            } catch (final Throwable ignored) {
                // Diagnostic hooks must never interfere with the main hooks.
            }
        }
    }

    private static void observeSpotProvisioning(final XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader loader = lpparam.classLoader;
        final Class<?> c = XposedHelpers.findClassIfExists("m23.byi", loader);
        if (c == null) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    for (int i = 0; i < 180; i++) {
                        try {
                            Thread.sleep(500L);
                        } catch (final InterruptedException ignored) {
                            return;
                        }
                        final Class<?> found = XposedHelpers.findClassIfExists("m23.byi", loader);
                        if (found != null) {
                            hookSpotProvisioningClass(found);
                            return;
                        }
                    }
                }
            }, "SpotProvisioningObserver").start();
            return;
        }
        hookSpotProvisioningClass(c);
    }

    private static void hookSpotProvisioningClass(final Class<?> c) {
        try {
            XposedBridge.hookAllMethods(c, "call", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(final MethodHookParam param) {
                    final Object r = param.getResult();
                    if (r == null) {
                        return;
                    }
                    String extra = "";
                    if ("m23.dub".equals(r.getClass().getName())) {
                        extra = " b=" + booleanField(r, "b") + " c=" + booleanField(r, "c")
                                + " d=" + booleanField(r, "d") + " e=" + booleanField(r, "e");
                    }
                    final String id = r.getClass().getName() + extra + " " + r;
                    synchronized (OBSERVED_RESULTS) {
                        if (OBSERVED_RESULTS.size() > 120 || !OBSERVED_RESULTS.add("spot:" + id)) {
                            return;
                        }
                    }
                    XposedBridge.log(TAG + ": SpotProvisioning result " + id);
                }
            });
            XposedBridge.log(TAG + ": hooked m23.byi.call provisioning observer");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": m23.byi observer failed: " + t);
        }
    }

    private static void observePairingOutcome(final ClassLoader loader) {
        try {
            final Class<?> c = XposedHelpers.findClass("ekut", loader);
            XposedBridge.hookAllMethods(c, "k", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(final MethodHookParam param) {
                    if (!OUTCOME_LOGGED.compareAndSet(false, true)) {
                        return;
                    }
                    final Object[] a = param.args;
                    final StringBuilder sb = new StringBuilder(TAG + ": pairing outcome args=");
                    if (a != null) {
                        for (final Object v : a) {
                            sb.append(v).append(" | ");
                        }
                    }
                    XposedBridge.log(sb.toString());
                    XposedBridge.log(TAG + ": pairing outcome stack\n"
                            + Log.getStackTraceString(new Throwable()));
                }
            });
            XposedBridge.log(TAG + ": hooked ekut.k pairing outcome observer");
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": pairing outcome observer failed: " + t);
        }
    }

    /**
     * Filters user-configured poisoned Wi-Fi BSSID prefixes out of GMS network
     * location inputs (WifiScanner / WifiManager / WifiInfo) without requiring
     * changes to the router firmware. Rules are stored in Settings.Global key
     * "finetrack_spotunlock_blocked_bssids" (comma/newline separated prefixes).
     */
    private static void installWifiBssidFilter(final XC_LoadPackage.LoadPackageParam lpparam) {
        final ClassLoader loader = lpparam.classLoader;
        final String proc = lpparam.processName;
        int hooked = 0;

        try {
            final Class<?> scanDataClass = XposedHelpers.findClassIfExists(
                    "android.net.wifi.WifiScanner$ScanData", loader);
            if (scanDataClass != null) {
                XposedBridge.hookAllMethods(scanDataClass, "getResults", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        if (param.hasThrowable()) {
                            return;
                        }
                        final Object res = param.getResult();
                        if (!(res instanceof ScanResult[])) {
                            return;
                        }
                        final ScanResult[] filtered = filterScanArray((ScanResult[]) res, proc, "ScanData.getResults");
                        if (filtered != res) {
                            param.setResult(filtered);
                        }
                    }
                });
                hooked++;
            }
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [" + proc + "] ScanData.getResults hook failed: " + t);
        }

        try {
            final Class<?> wifiScannerClass = XposedHelpers.findClassIfExists(
                    "android.net.wifi.WifiScanner", loader);
            if (wifiScannerClass != null) {
                XposedBridge.hookAllMethods(wifiScannerClass, "getSingleScanResults", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        if (param.hasThrowable()) {
                            return;
                        }
                        final Object res = param.getResult();
                        if (!(res instanceof List<?>)) {
                            return;
                        }
                        final List<?> filtered = filterScanList((List<?>) res, proc, "WifiScanner.getSingleScanResults");
                        if (filtered != res) {
                            param.setResult(filtered);
                        }
                    }
                });
                hooked++;
            }
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [" + proc + "] WifiScanner hook failed: " + t);
        }

        try {
            final Class<?> wifiManagerClass = XposedHelpers.findClassIfExists(
                    "android.net.wifi.WifiManager", loader);
            if (wifiManagerClass != null) {
                XposedBridge.hookAllMethods(wifiManagerClass, "getScanResults", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        if (param.hasThrowable()) {
                            return;
                        }
                        final Object res = param.getResult();
                        if (!(res instanceof List<?>)) {
                            return;
                        }
                        final List<?> filtered = filterScanList((List<?>) res, proc, "WifiManager.getScanResults");
                        if (filtered != res) {
                            param.setResult(filtered);
                        }
                    }
                });
                hooked++;
            }
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [" + proc + "] WifiManager.getScanResults hook failed: " + t);
        }

        try {
            final Class<?> wifiInfoClass = XposedHelpers.findClassIfExists(
                    "android.net.wifi.WifiInfo", loader);
            if (wifiInfoClass != null) {
                XposedBridge.hookAllMethods(wifiInfoClass, "getBSSID", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(final MethodHookParam param) {
                        if (param.hasThrowable()) {
                            return;
                        }
                        final Object res = param.getResult();
                        if (!(res instanceof String)) {
                            return;
                        }
                        final String bssid = (String) res;
                        if (isBlockedBssid(bssid, getBlockedBssidRules())) {
                            if (WIFI_FILTER_LOGGED.compareAndSet(false, true)) {
                                XposedBridge.log(TAG + ": [" + proc + "] masked WifiInfo.getBSSID -> " + REDACTED_BSSID);
                            }
                            param.setResult(REDACTED_BSSID);
                        }
                    }
                });
                hooked++;
            }
        } catch (final Throwable t) {
            XposedBridge.log(TAG + ": [" + proc + "] WifiInfo.getBSSID hook failed: " + t);
        }

        XposedBridge.log(TAG + ": [" + proc + "] hooked Wi-Fi NLP BSSID filter targets=" + hooked);
    }

    private static String[] getBlockedBssidRules() {
        final long now = SystemClock.elapsedRealtime();
        if (now - bssidCacheAtMs < BSSID_CACHE_TTL_MS) {
            return cachedBlockedBssids;
        }
        String raw = null;
        try {
            Context ctx = settingsApplication;
            if (ctx == null) {
                ctx = AndroidAppHelper.currentApplication();
            }
            if (ctx != null) {
                raw = Settings.Global.getString(ctx.getContentResolver(), PREF_BLOCKED_BSSIDS);
            }
        } catch (final Throwable ignored) {
            return cachedBlockedBssids;
        }
        final String[] parsed;
        if (raw == null || raw.trim().isEmpty()) {
            parsed = new String[0];
        } else {
            final String[] parts = raw.split("[,;\\s]+");
            final List<String> list = new ArrayList<>(parts.length);
            for (final String p : parts) {
                final String norm = p.trim().toLowerCase(Locale.ROOT);
                if (!norm.isEmpty()) {
                    list.add(norm);
                }
            }
            parsed = list.toArray(new String[0]);
        }
        cachedBlockedBssids = parsed;
        bssidCacheAtMs = now;
        return parsed;
    }

    private static boolean isBlockedBssid(final String bssid, final String[] rules) {
        if (bssid == null || rules.length == 0) {
            return false;
        }
        final String norm = bssid.trim().toLowerCase(Locale.ROOT);
        for (final String rule : rules) {
            if (norm.startsWith(rule)) {
                return true;
            }
        }
        return false;
    }

    private static ScanResult[] filterScanArray(final ScanResult[] input, final String proc, final String source) {
        final String[] rules = getBlockedBssidRules();
        if (rules.length == 0 || input.length == 0) {
            return input;
        }
        List<ScanResult> kept = null;
        for (int i = 0; i < input.length; i++) {
            final ScanResult sr = input[i];
            if (sr != null && isBlockedBssid(sr.BSSID, rules)) {
                if (kept == null) {
                    kept = new ArrayList<>(input.length);
                    for (int j = 0; j < i; j++) {
                        kept.add(input[j]);
                    }
                }
                continue;
            }
            if (kept != null) {
                kept.add(sr);
            }
        }
        if (kept == null) {
            return input;
        }
        if (WIFI_FILTER_LOGGED.compareAndSet(false, true)) {
            XposedBridge.log(TAG + ": [" + proc + "] filtered poisoned Wi-Fi BSSID via " + source
                    + " (" + input.length + " -> " + kept.size() + ")");
        }
        return kept.toArray(new ScanResult[0]);
    }

    private static List<?> filterScanList(final List<?> input, final String proc, final String source) {
        final String[] rules = getBlockedBssidRules();
        if (rules.length == 0 || input.isEmpty()) {
            return input;
        }
        List<Object> kept = null;
        for (int i = 0; i < input.size(); i++) {
            final Object item = input.get(i);
            final String bssid = (item instanceof ScanResult) ? ((ScanResult) item).BSSID : null;
            if (isBlockedBssid(bssid, rules)) {
                if (kept == null) {
                    kept = new ArrayList<>(input.size());
                    for (int j = 0; j < i; j++) {
                        kept.add(input.get(j));
                    }
                }
                continue;
            }
            if (kept != null) {
                kept.add(item);
            }
        }
        if (kept == null) {
            return input;
        }
        if (WIFI_FILTER_LOGGED.compareAndSet(false, true)) {
            XposedBridge.log(TAG + ": [" + proc + "] filtered poisoned Wi-Fi BSSID via " + source
                    + " (" + input.size() + " -> " + kept.size() + ")");
        }
        return kept;
    }
}
