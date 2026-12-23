package com.qzj.hyperwifiswitch;

import android.content.ContentResolver;
import android.content.Context;
import android.media.AudioManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.WorkSource;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class WifiSwitchHook implements IXposedHookLoadPackage {
    private static final String TAG = "[HyperWifiSwitch] ";
    private static final long FAILURE_BACKOFF_MS = 120_000L;
    private static final long MAX_WEAK_SCAN_BACKOFF_MS = 60_000L;
    private static final long[] GOOD_2G_SEEK_5G_BACKOFF_MS = {
            10_000L, 20_000L, 40_000L, 120_000L, 300_000L
    };
    private static final long SETTINGS_CACHE_TTL_MS = 15_000L;
    private static final long SCAN_FRESHNESS_MS = 25_000L;
    private static final long WEAK_NO_SCAN_GRACE_MS = 15_000L;
    private static final int CELLULAR_EXIT_SCORE = 40;
    private static final int CELLULAR_RECOVER_SCORE = 60;
    private static final int CELLULAR_RECOVER_HYSTERESIS_DB = 6;
    private static final int SCAN_MOVE_RESET_DB = 4;
    private static final int MANUAL_PROTECT_EMERGENCY_RSSI = -82;
    private static final int CALL_PROTECT_EMERGENCY_RSSI = -78;

    private static final AtomicBoolean sHooksInstalled = new AtomicBoolean(false);
    private static final List<XC_MethodHook.Unhook> sBootstrapUnhooks = new ArrayList<>();

    private static volatile Object sWifiConnectivityManager = null;
    private static volatile Object sWifiNetworkSelector = null;
    private static volatile Context sContext = null;
    private static volatile PowerManager sPowerManager = null;
    private static volatile AudioManager sAudioManager = null;
    private static volatile Object sTelephonyManager = null;

    // Zero-reflection cached current Wi-Fi state (updated on score report / connection change / selectNetwork)
    private static volatile String sCachedSsid = "";
    private static volatile int sCachedRssi = -127;
    private static volatile int sCachedFreq = 0;
    private static volatile int sCachedNetId = -1;

    // Cached system settings (avoid repeated ContentResolver IPCs)
    private static volatile long sLastSysSettingsCheckMs = 0L;
    private static volatile boolean sCachedWifiAssistant = true;
    private static volatile boolean sCachedP2pConnected = false;
    private static volatile boolean sCachedAirplaneOn = false;
    private static volatile long sLastMobileDataCheckMs = 0L;
    private static volatile boolean sCachedMobileDataEnabled = false;

    // Switch, cooldown, manual selection & failure backoff state
    private static volatile long sLastSwitchMs = 0L;
    private static volatile long sManualSelectUntilMs = 0L;
    private static volatile String sLastTargetSsid = null;
    private static volatile String sLastFromSsid = null;
    private static final Map<String, Long> sSsidBackoffUntilMs = new ConcurrentHashMap<>();

    // Adaptive scan backoff state
    private static volatile long sLastForcedScanMs = 0L;
    private static volatile int sScanBackoffStep = 0;
    private static volatile int sLastSeenRssi = -127;

    // Candidate scan feedback & cellular fallback state
    private static volatile boolean sLastScanHadBetterCandidate = false;
    private static volatile long sLastScanResultMs = 0L;
    private static volatile long sWeakSinceMs = 0L;
    private static volatile int sWeakCellCount = 0;
    private static volatile int sRecoverCellCount = 0;
    private static volatile boolean sForceCellular = false;

    private static void log(String msg) {
        XposedBridge.log(TAG + msg);
    }

    private static void logDebug(Config cfg, String msg) {
        if (cfg.debugLog) {
            XposedBridge.log(TAG + msg);
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) {
            return;
        }
        log("Loaded v1.0.0 in system_server (android)");

        tryInstallWifiHooks(lpparam.classLoader, "direct");
        if (sHooksInstalled.get()) {
            return;
        }

        try {
            Class<?> ssmClass = XposedHelpers.findClassIfExists(
                    "com.android.server.SystemServiceManager", lpparam.classLoader);
            if (ssmClass != null) {
                sBootstrapUnhooks.addAll(XposedBridge.hookAllMethods(ssmClass, "startService", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (sHooksInstalled.get()) return;
                        Object service = param.getResult();
                        if (service != null) {
                            String name = service.getClass().getName();
                            if (name.contains("WifiService")) {
                                log("Detected WifiService start: " + name);
                                tryInstallWifiHooks(service.getClass().getClassLoader(), "ssm:" + name);
                            }
                        }
                        if (!sHooksInstalled.get() && param.args != null && param.args.length > 0 && param.args[0] instanceof Class<?>) {
                            Class<?> cls = (Class<?>) param.args[0];
                            if (cls.getName().contains("WifiService")) {
                                tryInstallWifiHooks(cls.getClassLoader(), "ssm-cls:" + cls.getName());
                            }
                        }
                    }
                }));

                sBootstrapUnhooks.addAll(XposedBridge.hookAllMethods(ssmClass, "startBootPhase", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (sHooksInstalled.get()) return;
                        Object servicesObj = XposedHelpers.getObjectField(param.thisObject, "mServices");
                        if (servicesObj instanceof List<?>) {
                            for (Object svc : (List<?>) servicesObj) {
                                if (svc != null && svc.getClass().getName().contains("WifiService")) {
                                    tryInstallWifiHooks(svc.getClass().getClassLoader(), "bootPhase");
                                    break;
                                }
                            }
                        }
                    }
                }));
            }
        } catch (Throwable t) {
            log("Failed to hook SystemServiceManager: " + t);
        }

        try {
            sBootstrapUnhooks.addAll(XposedBridge.hookAllConstructors(
                    XposedHelpers.findClass("dalvik.system.PathClassLoader", lpparam.classLoader),
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (sHooksInstalled.get()) return;
                            if (param.args != null && param.args.length > 0 && param.args[0] instanceof String) {
                                String path = (String) param.args[0];
                                if (path.contains("service-wifi.jar")) {
                                    log("Detected service-wifi.jar PathClassLoader: " + path);
                                    tryInstallWifiHooks((ClassLoader) param.thisObject, "pcl");
                                }
                            }
                        }
                    }));
        } catch (Throwable t) {
            log("PathClassLoader hook skipped: " + t);
        }
    }

    private void unhookBootstrapProbes() {
        for (XC_MethodHook.Unhook u : sBootstrapUnhooks) {
            try {
                if (u != null) u.unhook();
            } catch (Throwable ignored) {}
        }
        sBootstrapUnhooks.clear();
        log("Unhooked bootstrap probes (zero permanent overhead)");
    }

    private void tryInstallWifiHooks(ClassLoader cl, String source) {
        if (cl == null || sHooksInstalled.get()) {
            return;
        }
        Class<?> selectorClass = XposedHelpers.findClassIfExists(
                "com.android.server.wifi.WifiNetworkSelector", cl);
        if (selectorClass == null) {
            return;
        }
        if (!sHooksInstalled.compareAndSet(false, true)) {
            return;
        }
        log("Installing Wi-Fi hooks via " + source);

        hookScoringParams(cl);
        hookWifiNetworkSelector(cl, selectorClass);
        hookWifiConnectivityManager(cl);
        hookWifiScoreReport(cl);
        unhookBootstrapProbes();
    }

    private void captureContextFrom(Object holder, String fieldName) {
        if (sContext != null || holder == null) return;
        try {
            Object ctx = XposedHelpers.getObjectField(holder, fieldName);
            if (ctx instanceof Context) {
                sContext = (Context) ctx;
                sPowerManager = (PowerManager) sContext.getSystemService(Context.POWER_SERVICE);
                sAudioManager = (AudioManager) sContext.getSystemService(Context.AUDIO_SERVICE);
                sTelephonyManager = sContext.getSystemService(Context.TELEPHONY_SERVICE);
                log("Captured Context & system services from " + holder.getClass().getSimpleName());
            }
        } catch (Throwable ignored) {}
    }

    private void captureWcmFrom(Object holder, String fieldName) {
        if (sWifiConnectivityManager != null || holder == null) return;
        try {
            Object wcm = XposedHelpers.getObjectField(holder, fieldName);
            if (wcm != null) {
                sWifiConnectivityManager = wcm;
            }
        } catch (Throwable ignored) {}
    }

    private static void updateCachedWifi(WifiInfo info) {
        if (info == null) return;
        String ssid = Config.stripQuotes(info.getSSID());
        if (!ssid.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(ssid)) {
            sCachedSsid = ssid;
        }
        int rssi = info.getRssi();
        if (rssi > -120 && rssi < -1) {
            sCachedRssi = rssi;
        }
        int freq = info.getFrequency();
        if (freq > 0) {
            sCachedFreq = freq;
        }
        sCachedNetId = info.getNetworkId();
    }

    private void refreshSystemSettingsIfNeeded(long now) {
        if (now - sLastSysSettingsCheckMs < SETTINGS_CACHE_TTL_MS && sLastSysSettingsCheckMs != 0L) {
            return;
        }
        sLastSysSettingsCheckMs = now;
        try {
            if (sContext == null) return;
            ContentResolver cr = sContext.getContentResolver();
            if (cr == null) return;
            sCachedWifiAssistant = Settings.System.getInt(cr, "wifi_assistant", 1) != 0;
            sCachedP2pConnected = Settings.System.getInt(cr, "Wifip2p_connect_state", 0) == 1;
            sCachedAirplaneOn = Settings.Global.getInt(cr, "airplane_mode_on", 0) != 0;
        } catch (Throwable ignored) {}
    }

    private boolean isSystemAutoSwitchAllowed(Config cfg) {
        if (!cfg.followSystemSwitch) return true;
        refreshSystemSettingsIfNeeded(SystemClock.elapsedRealtime());
        if (!sCachedWifiAssistant) {
            return false;
        }
        try {
            if (sWifiConnectivityManager != null) {
                return XposedHelpers.getBooleanField(sWifiConnectivityManager, "mAutoJoinEnabled");
            }
        } catch (Throwable ignored) {}
        return true;
    }

    private boolean isManualProtected(int curRssi, long now) {
        if (sManualSelectUntilMs == 0L || now >= sManualSelectUntilMs) {
            return false;
        }
        return curRssi > MANUAL_PROTECT_EMERGENCY_RSSI;
    }

    private boolean isInVoiceCall() {
        try {
            AudioManager am = sAudioManager;
            if (am == null && sContext != null) {
                am = (AudioManager) sContext.getSystemService(Context.AUDIO_SERVICE);
                sAudioManager = am;
            }
            if (am != null) {
                int mode = am.getMode();
                return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean isLocalOnlyOrRestricted(Object scoreReport) {
        if (scoreReport == null) return false;
        try {
            Object res = XposedHelpers.callMethod(scoreReport, "isLocalOnlyOrRestrictedConnection");
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isProtectedScene(Config cfg, Object scoreReport, int curRssi, long now) {
        if (!cfg.protectCallP2p) return false;
        refreshSystemSettingsIfNeeded(now);
        if (sCachedP2pConnected) {
            return true;
        }
        if (isLocalOnlyOrRestricted(scoreReport)) {
            return true;
        }
        if (isInVoiceCall() && curRssi > CALL_PROTECT_EMERGENCY_RSSI) {
            return true;
        }
        return false;
    }

    private boolean isCachedSsidAllowed(Config cfg) {
        Set<String> wl = cfg.whitelist;
        if (wl.isEmpty()) return true;
        String ssid = sCachedSsid;
        return !ssid.isEmpty() && wl.contains(ssid);
    }

    private boolean isSsidAllowedByWhitelist(Config cfg, String ssid) {
        Set<String> wl = cfg.whitelist;
        if (wl.isEmpty()) return true;
        return !ssid.isEmpty() && wl.contains(ssid);
    }

    private boolean isInfoAllowedByWhitelist(Config cfg, WifiInfo info) {
        Set<String> wl = cfg.whitelist;
        if (wl.isEmpty()) return true;
        if (info == null) return false;
        String ssid = Config.stripQuotes(info.getSSID());
        return !ssid.isEmpty() && wl.contains(ssid);
    }

    private void hookScoringParams(ClassLoader cl) {
        try {
            Class<?> spClass = XposedHelpers.findClassIfExists(
                    "com.android.server.wifi.ScoringParams", cl);
            if (spClass == null) {
                log("ScoringParams not found");
                return;
            }

            // Zero-reflection whitelist check using sCachedSsid
            XposedHelpers.findAndHookMethod(spClass, "getSufficientRssi", int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Config cfg = Config.get();
                    if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return;
                    if (cfg.followSystemSwitch && !sCachedWifiAssistant) return;
                    int freq = (Integer) param.args[0];
                    int orig = (Integer) param.getResult();
                    int target = is5Or6GHz(freq) ? cfg.rssi5Trigger : cfg.rssi2Trigger;
                    if (target > orig) {
                        param.setResult(target);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(spClass, "getGoodRssi", int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Config cfg = Config.get();
                    if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return;
                    if (cfg.followSystemSwitch && !sCachedWifiAssistant) return;
                    int freq = (Integer) param.args[0];
                    int orig = (Integer) param.getResult();
                    int target = (is5Or6GHz(freq) ? cfg.rssi5Trigger : cfg.rssi2Trigger) + 10;
                    if (target > -40) target = -40;
                    if (target > orig) {
                        param.setResult(target);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(spClass, "getCurrentNetworkBonusMin", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Config cfg = Config.get();
                    if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return;
                    if (cfg.followSystemSwitch && !sCachedWifiAssistant) return;
                    int orig = (Integer) param.getResult();
                    if (cfg.bonusMin < orig) {
                        param.setResult(cfg.bonusMin);
                    }
                }
            });

            XposedHelpers.findAndHookMethod(spClass, "getCurrentNetworkBonusPercent", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Config cfg = Config.get();
                    if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return;
                    if (cfg.followSystemSwitch && !sCachedWifiAssistant) return;
                    int orig = (Integer) param.getResult();
                    if (cfg.bonusPct < orig) {
                        param.setResult(cfg.bonusPct);
                    }
                }
            });

            log("Hooked ScoringParams successfully");
        } catch (Throwable t) {
            log("hookScoringParams error: " + t);
        }
    }

    private void hookWifiNetworkSelector(ClassLoader cl, Class<?> selectorClass) {
        try {
            XposedBridge.hookAllConstructors(selectorClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sWifiNetworkSelector = param.thisObject;
                    captureContextFrom(param.thisObject, "mContext");
                }
            });

            try {
                XposedHelpers.findAndHookMethod(
                        selectorClass, "overrideCandidateWithUserConnectChoice",
                        WifiConfiguration.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                Config cfg = Config.get();
                                if (!cfg.enabled || !cfg.ignoreConnectChoice || !isCachedSsidAllowed(cfg)) return;
                                if (!isSystemAutoSwitchAllowed(cfg)) return;
                                if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return;
                                param.setResult(param.args[0]);
                            }
                        });
                log("Hooked overrideCandidateWithUserConnectChoice");
            } catch (Throwable t) {
                log("overrideCandidateWithUserConnectChoice hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        selectorClass, "isNetworkSufficient", WifiInfo.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sWifiNetworkSelector = param.thisObject;
                                captureContextFrom(param.thisObject, "mContext");
                                Config cfg = Config.get();
                                if (!cfg.enabled || !Boolean.TRUE.equals(param.getResult())) return;
                                if (!isSystemAutoSwitchAllowed(cfg)) return;
                                WifiInfo info = (WifiInfo) param.args[0];
                                updateCachedWifi(info);
                                if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return;
                                if (shouldSeekBetter(cfg, info)) {
                                    param.setResult(false);
                                }
                            }
                        });
                log("Hooked isNetworkSufficient");
            } catch (Throwable t) {
                log("isNetworkSufficient hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        selectorClass, "hasSufficientLinkQuality", WifiInfo.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                Config cfg = Config.get();
                                if (!cfg.enabled || !Boolean.TRUE.equals(param.getResult())) return;
                                if (!isSystemAutoSwitchAllowed(cfg)) return;
                                WifiInfo info = (WifiInfo) param.args[0];
                                if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return;
                                if (shouldSeekBetter(cfg, info)) {
                                    param.setResult(false);
                                }
                            }
                        });
                log("Hooked hasSufficientLinkQuality");
            } catch (Throwable t) {
                log("hasSufficientLinkQuality hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        selectorClass, "isNetworkSelectionNeededForCmm",
                        XposedHelpers.findClass("com.android.server.wifi.WifiNetworkSelector$ClientModeManagerState", cl),
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sWifiNetworkSelector = param.thisObject;
                                captureContextFrom(param.thisObject, "mContext");
                                Config cfg = Config.get();
                                if (!cfg.enabled || Boolean.TRUE.equals(param.getResult())) return;
                                if (!isSystemAutoSwitchAllowed(cfg)) return;
                                Object state = param.args[0];
                                if (state == null) return;
                                WifiInfo info = (WifiInfo) XposedHelpers.getObjectField(state, "wifiInfo");
                                updateCachedWifi(info);
                                long now = SystemClock.elapsedRealtime();
                                if (isManualProtected(sCachedRssi, now)) return;
                                if (isProtectedScene(cfg, null, sCachedRssi, now)) return;
                                if (shouldSeekBetter(cfg, info) && !isInCooldown(cfg)) {
                                    if (!cfg.screenOnOnly || isScreenOn()) {
                                        logDebug(cfg, "Forcing selection check: cur=" + formatWifiInfo(info));
                                        param.setResult(true);
                                    }
                                }
                            }
                        });
                log("Hooked isNetworkSelectionNeededForCmm");
            } catch (Throwable t) {
                log("isNetworkSelectionNeededForCmm hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        selectorClass, "selectNetwork",
                        boolean.class, List.class, boolean.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                handleSelectNetwork(param);
                            }
                        });
                log("Hooked selectNetwork(boolean, List<Candidate>, boolean)");
            } catch (Throwable t) {
                log("selectNetwork hook error: " + t);
            }
        } catch (Throwable t) {
            log("hookWifiNetworkSelector error: " + t);
        }
    }

    private void hookWifiConnectivityManager(ClassLoader cl) {
        try {
            Class<?> wcmClass = XposedHelpers.findClassIfExists(
                    "com.android.server.wifi.WifiConnectivityManager", cl);
            if (wcmClass == null) {
                log("WifiConnectivityManager not found");
                return;
            }

            XposedBridge.hookAllConstructors(wcmClass, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sWifiConnectivityManager = param.thisObject;
                    captureContextFrom(param.thisObject, "mContext");
                }
            });

            // Protect manual user selection from being immediately overridden
            try {
                XposedHelpers.findAndHookMethod(
                        wcmClass, "prepareForForcedConnection", int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                Config cfg = Config.get();
                                long now = SystemClock.elapsedRealtime();
                                if (cfg.manualProtectSec > 0) {
                                    sManualSelectUntilMs = now + cfg.manualProtectSec * 1000L;
                                } else {
                                    sManualSelectUntilMs = 0L;
                                }
                                sForceCellular = false;
                                sWeakSinceMs = 0L;
                                sWeakCellCount = 0;
                                sRecoverCellCount = 0;
                                sScanBackoffStep = 0;
                                sLastTargetSsid = null;
                                sLastFromSsid = null;
                                sSsidBackoffUntilMs.clear();
                                log("Manual Wi-Fi selection detected (netId=" + param.args[0]
                                        + "), protecting for " + cfg.manualProtectSec + "s");
                            }
                        });
                log("Hooked prepareForForcedConnection (manual selection protection)");
            } catch (Throwable t) {
                log("prepareForForcedConnection hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        wcmClass, "getScheduledSingleScanIntervalMs", int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                sWifiConnectivityManager = param.thisObject;
                                captureContextFrom(param.thisObject, "mContext");
                                Config cfg = Config.get();
                                if (!cfg.enabled) return;
                                if (!isSystemAutoSwitchAllowed(cfg)) return;
                                if (cfg.screenOnOnly && !isScreenOn()) return;
                                WifiInfo info = getCurrentWifiInfo();
                                updateCachedWifi(info);
                                if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return;
                                if (shouldSeekBetter(cfg, info)) {
                                    long baseMs = Math.max(5000L, cfg.scanIntervalSec * 1000L);
                                    boolean weak = is5Or6GHz(sCachedFreq)
                                            ? (sCachedRssi <= cfg.rssi5Trigger)
                                            : (sCachedRssi <= cfg.rssi2Trigger);
                                    long desiredLong = weak
                                            ? Math.min(MAX_WEAK_SCAN_BACKOFF_MS, baseMs << sScanBackoffStep)
                                            : GOOD_2G_SEEK_5G_BACKOFF_MS[Math.min(
                                                    GOOD_2G_SEEK_5G_BACKOFF_MS.length - 1, sScanBackoffStep)];
                                    int desired = (int) desiredLong;
                                    int orig = (Integer) param.getResult();
                                    if (desired < orig) {
                                        param.setResult(desired);
                                    }
                                }
                            }
                        });
                log("Hooked getScheduledSingleScanIntervalMs");
            } catch (Throwable t) {
                log("getScheduledSingleScanIntervalMs hook skipped: " + t);
            }

            try {
                XposedBridge.hookAllMethods(wcmClass, "handleConnectionStateChanged", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        sWifiConnectivityManager = param.thisObject;
                        captureContextFrom(param.thisObject, "mContext");
                        updateCachedWifi(getCurrentWifiInfo());
                        checkSwitchOutcome();
                    }
                });
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            log("hookWifiConnectivityManager error: " + t);
        }
    }

    private void hookWifiScoreReport(ClassLoader cl) {
        try {
            Class<?> scoreReportClass = XposedHelpers.findClassIfExists(
                    "com.android.server.wifi.WifiScoreReport", cl);
            if (scoreReportClass == null) {
                log("WifiScoreReport not found");
                return;
            }

            XposedBridge.hookAllMethods(scoreReportClass, "calculateAndReportScore", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    handleScoreReportTick(param.thisObject);
                }
            });
            log("Hooked WifiScoreReport.calculateAndReportScore (event-driven engine)");

            // Reset cross-connection state cleanly when primary Wi-Fi disconnects
            try {
                XposedHelpers.findAndHookMethod(scoreReportClass, "reset", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!isScoreReportPrimary(param.thisObject)) return;
                        sForceCellular = false;
                        sWeakSinceMs = 0L;
                        sWeakCellCount = 0;
                        sRecoverCellCount = 0;
                        sScanBackoffStep = 0;
                        sLastSeenRssi = -127;
                        sLastScanResultMs = 0L;
                        sLastScanHadBetterCandidate = false;
                        sCachedSsid = "";
                        sCachedRssi = -127;
                        sCachedFreq = 0;
                        sCachedNetId = -1;
                    }
                });
                log("Hooked WifiScoreReport.reset (disconnect state cleanup)");
            } catch (Throwable t) {
                log("WifiScoreReport.reset hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        scoreReportClass, "sendNetworkScore",
                        int.class, boolean.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (!sForceCellular) return;
                                Config cfg = Config.get();
                                if (!cfg.enabled || !cfg.enableCellularFallback) return;
                                if (!isScoreReportPrimary(param.thisObject)) return;
                                if (!isCachedSsidAllowed(cfg)) return;
                                param.args[0] = CELLULAR_EXIT_SCORE;
                                param.args[1] = true;
                            }
                        });
                log("Hooked WifiScoreReport.sendNetworkScore");
            } catch (Throwable t) {
                log("sendNetworkScore hook skipped: " + t);
            }

            try {
                XposedHelpers.findAndHookMethod(
                        scoreReportClass, "getNetworkScore",
                        int.class, boolean.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (!sForceCellular) return;
                                Config cfg = Config.get();
                                if (!cfg.enabled || !cfg.enableCellularFallback) return;
                                if (!isScoreReportPrimary(param.thisObject)) return;
                                if (!isCachedSsidAllowed(cfg)) return;
                                param.args[0] = CELLULAR_EXIT_SCORE;
                                param.args[1] = true;
                            }
                        });
                log("Hooked WifiScoreReport.getNetworkScore");
            } catch (Throwable t) {
                log("getNetworkScore hook skipped: " + t);
            }
        } catch (Throwable t) {
            log("hookWifiScoreReport error: " + t);
        }
    }

    private void handleScoreReportTick(Object scoreReport) {
        if (!isScoreReportPrimary(scoreReport)) {
            return;
        }
        captureContextFrom(scoreReport, "mContext");
        captureWcmFrom(scoreReport, "mWifiConnectivityManager");

        WifiInfo info = getWifiInfoFromScoreReport(scoreReport);
        if (info == null) {
            info = getCurrentWifiInfo();
        }
        updateCachedWifi(info);

        Config cfg = Config.get();
        checkSwitchOutcome();

        if (!cfg.enabled || !isSystemAutoSwitchAllowed(cfg) || !isInfoAllowedByWhitelist(cfg, info)) {
            resetCellularState(scoreReport, true);
            sScanBackoffStep = 0;
            return;
        }

        if (info == null) return;
        int rssi = info.getRssi();
        int freq = info.getFrequency();
        if (rssi <= -120 || rssi >= -1) return;
        String ssid = Config.stripQuotes(info.getSSID());
        if (ssid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(ssid)) return;

        long now = SystemClock.elapsedRealtime();

        // Scene protection (manual selection, voice call, P2P/cast, local-only peripheral)
        if (isManualProtected(rssi, now)) {
            resetCellularState(scoreReport, true);
            return;
        }
        if (isProtectedScene(cfg, scoreReport, rssi, now)) {
            if (isInVoiceCall() && rssi <= CALL_PROTECT_EMERGENCY_RSSI) {
                // Allow emergency handling below -78 dBm during voice call
            } else {
                resetCellularState(scoreReport, true);
                return;
            }
        }

        // 1) Cellular fallback state machine
        updateCellularFallback(cfg, scoreReport, rssi, freq, ssid, now);

        // 2) Adaptive backoff scan (zero extra scan when 5G is healthy or screen is off)
        if (cfg.screenOnOnly && !isScreenOn()) {
            return;
        }

        boolean is5g = is5Or6GHz(freq);
        boolean isWeak = is5g ? (rssi <= cfg.rssi5Trigger) : (rssi <= cfg.rssi2Trigger);
        boolean isGood2gSeeking5g = (!is5g && !isWeak && cfg.prefer5g);

        if (!isWeak && !isGood2gSeeking5g) {
            sScanBackoffStep = 0;
            sLastSeenRssi = rssi;
            return;
        }

        if (sLastSeenRssi > -120 && Math.abs(rssi - sLastSeenRssi) >= SCAN_MOVE_RESET_DB) {
            sScanBackoffStep = 0;
        }
        sLastSeenRssi = rssi;

        if (isInCooldown(cfg)) {
            return;
        }

        long baseMs = Math.max(5000L, cfg.scanIntervalSec * 1000L);
        long effectiveIntervalMs;
        int maxStep;
        if (isWeak) {
            effectiveIntervalMs = Math.min(MAX_WEAK_SCAN_BACKOFF_MS, baseMs << Math.min(3, sScanBackoffStep));
            maxStep = 3;
        } else {
            int idx = Math.min(GOOD_2G_SEEK_5G_BACKOFF_MS.length - 1, sScanBackoffStep);
            effectiveIntervalMs = Math.max(baseMs, GOOD_2G_SEEK_5G_BACKOFF_MS[idx]);
            maxStep = GOOD_2G_SEEK_5G_BACKOFF_MS.length - 1;
        }

        if (now - sLastForcedScanMs >= effectiveIntervalMs && sWifiConnectivityManager != null) {
            sLastForcedScanMs = now;
            int nextStep = Math.min(maxStep, sScanBackoffStep + 1);
            logDebug(cfg, (isWeak ? "Weak" : "2.4G->5G probe") + " (" + formatWifiInfo(info)
                    + "), interval=" + (effectiveIntervalMs / 1000) + "s, step=" + sScanBackoffStep + "->" + nextStep);
            sScanBackoffStep = nextStep;
            try {
                WorkSource ws;
                try {
                    ws = (WorkSource) XposedHelpers.newInstance(WorkSource.class, Process.SYSTEM_UID);
                } catch (Throwable ignored) {
                    ws = new WorkSource();
                }
                XposedHelpers.callMethod(sWifiConnectivityManager, "forceConnectivityScan", ws);
            } catch (Throwable t) {
                logDebug(cfg, "forceConnectivityScan error: " + t);
            }
        }
    }

    private void updateCellularFallback(Config cfg, Object scoreReport,
                                        int rssi, int freq, String ssid, long now) {
        if (!cfg.enableCellularFallback) {
            resetCellularState(scoreReport, true);
            return;
        }

        refreshSystemSettingsIfNeeded(now);
        if (sCachedAirplaneOn) {
            resetCellularState(scoreReport, true);
            return;
        }

        if (rssi <= cfg.cellularRssiThreshold) {
            if (!isMobileDataAvailableCached(now)) {
                resetCellularState(scoreReport, true);
                return;
            }
            if (sWeakSinceMs == 0L) {
                sWeakSinceMs = now;
            }
            sRecoverCellCount = 0;

            boolean scanFreshNoBetter = (sLastScanResultMs > 0L
                    && (now - sLastScanResultMs) <= SCAN_FRESHNESS_MS
                    && !sLastScanHadBetterCandidate);
            boolean longWeakNoScan = (now - sWeakSinceMs) >= WEAK_NO_SCAN_GRACE_MS;

            if (!sForceCellular && (scanFreshNoBetter || longWeakNoScan)) {
                sWeakCellCount++;
                if (sWeakCellCount >= 2) {
                    sForceCellular = true;
                    sWeakCellCount = 0;
                    log("CELLULAR FALLBACK: all Wi-Fi weak (" + ssid + " " + rssi + "dBm,"
                            + freq + "MHz <= " + cfg.cellularRssiThreshold + "dBm), switching to mobile data");
                    pushNetworkScore(scoreReport, CELLULAR_EXIT_SCORE, true);
                }
            }
        } else {
            sWeakSinceMs = 0L;
            sWeakCellCount = 0;
            if (sForceCellular && rssi >= cfg.cellularRssiThreshold + CELLULAR_RECOVER_HYSTERESIS_DB) {
                sRecoverCellCount++;
                if (sRecoverCellCount >= 2) {
                    log("WIFI RECOVER: " + ssid + " (" + rssi + "dBm >= "
                            + (cfg.cellularRssiThreshold + CELLULAR_RECOVER_HYSTERESIS_DB)
                            + "dBm), restoring Wi-Fi score");
                    resetCellularState(scoreReport, true);
                }
            } else {
                sRecoverCellCount = 0;
            }
        }
    }

    private void resetCellularState(Object scoreReport, boolean notifyScore) {
        boolean wasForced = sForceCellular;
        sForceCellular = false;
        sWeakSinceMs = 0L;
        sWeakCellCount = 0;
        sRecoverCellCount = 0;
        if (wasForced && notifyScore && scoreReport != null) {
            pushNetworkScore(scoreReport, CELLULAR_RECOVER_SCORE, false);
        }
    }

    private void pushNetworkScore(Object scoreReport, int score, boolean exiting) {
        try {
            XposedHelpers.callMethod(scoreReport, "sendNetworkScore", score, exiting);
        } catch (Throwable t) {
            log("sendNetworkScore call failed: " + t);
        }
    }

    private boolean isMobileDataAvailableCached(long now) {
        if (now - sLastMobileDataCheckMs < SETTINGS_CACHE_TTL_MS && sLastMobileDataCheckMs != 0L) {
            return sCachedMobileDataEnabled;
        }
        sLastMobileDataCheckMs = now;
        boolean enabled = false;
        try {
            if (sContext != null) {
                Object tm = sTelephonyManager;
                if (tm == null) {
                    tm = sContext.getSystemService(Context.TELEPHONY_SERVICE);
                    sTelephonyManager = tm;
                }
                if (tm != null) {
                    try {
                        Object res = XposedHelpers.callMethod(tm, "isDataEnabled");
                        if (res instanceof Boolean) {
                            enabled = (Boolean) res;
                            sCachedMobileDataEnabled = enabled;
                            return enabled;
                        }
                    } catch (Throwable ignored) {}
                }
                ContentResolver cr = sContext.getContentResolver();
                if (cr != null) {
                    int md = Settings.Global.getInt(cr, "mobile_data", 0);
                    int md0 = Settings.Global.getInt(cr, "mobile_data0", 0);
                    int md1 = Settings.Global.getInt(cr, "mobile_data1", 0);
                    enabled = (md == 1 || md0 == 1 || md1 == 1);
                }
            }
        } catch (Throwable ignored) {}
        sCachedMobileDataEnabled = enabled;
        return enabled;
    }

    private boolean isScoreReportPrimary(Object scoreReport) {
        if (scoreReport == null) return false;
        try {
            Object res = XposedHelpers.callMethod(scoreReport, "isPrimary");
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private WifiInfo getWifiInfoFromScoreReport(Object scoreReport) {
        if (scoreReport == null) return null;
        try {
            Object info = XposedHelpers.getObjectField(scoreReport, "mWifiInfo");
            if (info instanceof WifiInfo) {
                return (WifiInfo) info;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void checkSwitchOutcome() {
        String target = sLastTargetSsid;
        if (target == null || sLastSwitchMs == 0L) return;
        String curSsid = sCachedSsid;
        if (curSsid.isEmpty()) return;

        long elapsed = SystemClock.elapsedRealtime() - sLastSwitchMs;
        if (curSsid.equals(target)) {
            sSsidBackoffUntilMs.remove(target);
            sLastTargetSsid = null;
            sLastFromSsid = null;
        } else if (elapsed > 8000L && elapsed < 30000L && curSsid.equals(sLastFromSsid)) {
            sSsidBackoffUntilMs.put(target, SystemClock.elapsedRealtime() + FAILURE_BACKOFF_MS);
            log("Switch to " + target + " did not stick; backing off for " + (FAILURE_BACKOFF_MS / 1000) + "s");
            sLastTargetSsid = null;
            sLastFromSsid = null;
        }
    }

    private void handleSelectNetwork(XC_MethodHook.MethodHookParam param) {
        Config cfg = Config.get();
        if (!cfg.enabled || !isSystemAutoSwitchAllowed(cfg)) return;

        Object selector = param.thisObject;
        sWifiNetworkSelector = selector;
        captureContextFrom(selector, "mContext");

        WifiInfo curInfo = getCurrentWifiInfo();
        if (curInfo == null) return;
        updateCachedWifi(curInfo);
        int curRssi = curInfo.getRssi();
        int curFreq = curInfo.getFrequency();
        int curNetId = curInfo.getNetworkId();
        if (curRssi <= -120 || curRssi >= -1) return;
        String curSsid = Config.stripQuotes(curInfo.getSSID());
        if (curSsid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(curSsid)) return;

        Set<String> wl = cfg.whitelist;
        if (!wl.isEmpty() && !wl.contains(curSsid)) {
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (isManualProtected(curRssi, now)) return;
        if (isProtectedScene(cfg, null, curRssi, now)) return;
        if (!shouldSeekBetter(cfg, curInfo)) return;
        if (isInCooldown(cfg)) return;

        Object candidatesObj = param.args[1];
        if (!(candidatesObj instanceof List<?>)) {
            return;
        }
        List<?> candidates = (List<?>) candidatesObj;

        Object configMgr;
        try {
            configMgr = XposedHelpers.getObjectField(selector, "mWifiConfigManager");
        } catch (Throwable t) {
            return;
        }
        if (configMgr == null) {
            return;
        }

        WifiConfiguration best5gConfig = null;
        String best5gSsid = null;
        int best5gRssi = Integer.MIN_VALUE;
        int best5gFreq = 0;

        WifiConfiguration best2gConfig = null;
        String best2gSsid = null;
        int best2gRssi = Integer.MIN_VALUE;
        int best2gFreq = 0;

        for (Object cand : candidates) {
            if (cand == null) continue;
            int candRssi;
            int candFreq;
            int candNetId;
            boolean isCurrent;
            try {
                isCurrent = (Boolean) XposedHelpers.callMethod(cand, "isCurrentNetwork");
                if (isCurrent) continue;
                candRssi = (Integer) XposedHelpers.callMethod(cand, "getScanRssi");
                candFreq = (Integer) XposedHelpers.callMethod(cand, "getFrequency");
                candNetId = (Integer) XposedHelpers.callMethod(cand, "getNetworkConfigId");
            } catch (Throwable t) {
                continue;
            }

            if (candNetId == curNetId || candNetId < 0) continue;

            boolean candIs5g = is5Or6GHz(candFreq);
            if (candIs5g && candRssi < cfg.min5gTargetRssi) continue;
            if (!candIs5g && candRssi < cfg.min2gTargetRssi) continue;

            WifiConfiguration wc;
            try {
                wc = (WifiConfiguration) XposedHelpers.callMethod(
                        configMgr, "getConfiguredNetwork", candNetId);
            } catch (Throwable t) {
                continue;
            }
            if (wc == null) continue;

            String candSsid = Config.stripQuotes(wc.SSID);
            if (candSsid.isEmpty() || candSsid.equals(curSsid)) continue;
            if (!wl.isEmpty() && !wl.contains(candSsid)) continue;

            Long backoffUntil = sSsidBackoffUntilMs.get(candSsid);
            if (backoffUntil != null && now < backoffUntil) continue;

            if (!isConfigUsable(wc)) continue;

            if (candIs5g) {
                if (candRssi > best5gRssi) {
                    best5gRssi = candRssi;
                    best5gFreq = candFreq;
                    best5gSsid = candSsid;
                    best5gConfig = wc;
                }
            } else {
                if (candRssi > best2gRssi) {
                    best2gRssi = candRssi;
                    best2gFreq = candFreq;
                    best2gSsid = candSsid;
                    best2gConfig = wc;
                }
            }
        }

        boolean curIs5g = is5Or6GHz(curFreq);
        WifiConfiguration chosenConfig = null;
        String chosenSsid = null;
        int chosenRssi = -127;
        int chosenFreq = 0;
        String reason = null;

        if (!curIs5g) {
            if (cfg.prefer5g && best5gConfig != null) {
                chosenConfig = best5gConfig;
                chosenSsid = best5gSsid;
                chosenRssi = best5gRssi;
                chosenFreq = best5gFreq;
                reason = "2.4G->5G";
            } else if (curRssi <= cfg.rssi2Trigger && best2gConfig != null
                    && (best2gRssi - curRssi) >= cfg.minDeltaDb) {
                chosenConfig = best2gConfig;
                chosenSsid = best2gSsid;
                chosenRssi = best2gRssi;
                chosenFreq = best2gFreq;
                reason = "2.4G->2.4G";
            }
        } else {
            if (curRssi <= cfg.rssi5Trigger && best5gConfig != null
                    && (best5gRssi - curRssi) >= cfg.minDeltaDb) {
                chosenConfig = best5gConfig;
                chosenSsid = best5gSsid;
                chosenRssi = best5gRssi;
                chosenFreq = best5gFreq;
                reason = "5G->5G";
            } else if (cfg.enable2gFallback && curRssi <= cfg.rssi5Fallback2g
                    && best2gConfig != null && (best2gRssi - curRssi) >= cfg.minDeltaDb) {
                chosenConfig = best2gConfig;
                chosenSsid = best2gSsid;
                chosenRssi = best2gRssi;
                chosenFreq = best2gFreq;
                reason = "5G->2.4G";
            }
        }

        sLastScanResultMs = now;
        sLastScanHadBetterCandidate = (chosenConfig != null);

        if (chosenConfig == null) {
            logDebug(cfg, "HOLD: cur=" + curSsid + "(" + curRssi + "dBm," + curFreq + "MHz)"
                    + " best5g=" + (best5gSsid == null ? "none" : best5gSsid + "(" + best5gRssi + ")")
                    + " best2g=" + (best2gSsid == null ? "none" : best2gSsid + "(" + best2gRssi + ")"));
            return;
        }

        sLastSwitchMs = now;
        sLastFromSsid = curSsid;
        sLastTargetSsid = chosenSsid;
        sScanBackoffStep = 0;
        sForceCellular = false;
        sWeakSinceMs = 0L;
        sWeakCellCount = 0;
        sRecoverCellCount = 0;

        Object origResult = param.getResult();
        String origSsid = origResult instanceof WifiConfiguration
                ? Config.stripQuotes(((WifiConfiguration) origResult).SSID) : "null";

        if (origResult instanceof WifiConfiguration
                && ((WifiConfiguration) origResult).networkId == chosenConfig.networkId) {
            log("Native picked [" + reason + "] " + curSsid + "(" + curRssi + "dBm) -> "
                    + chosenSsid + "(" + chosenRssi + "dBm," + chosenFreq + "MHz)");
            return;
        }

        param.setResult(chosenConfig);
        log("SWITCH [" + reason + "]: " + curSsid + "(" + curRssi + "dBm," + curFreq + "MHz)"
                + " -> " + chosenSsid + "(" + chosenRssi + "dBm," + chosenFreq + "MHz)"
                + " [delta=" + (chosenRssi - curRssi) + "dB, orig=" + origSsid + "]");
    }

    private boolean isConfigUsable(WifiConfiguration wc) {
        try {
            Object status = XposedHelpers.callMethod(wc, "getNetworkSelectionStatus");
            if (status == null) return false;
            boolean enabled = (Boolean) XposedHelpers.callMethod(status, "isNetworkEnabled");
            if (!enabled) return false;
            Object hasEver = XposedHelpers.callMethod(status, "hasEverConnected");
            if (hasEver instanceof Boolean && !((Boolean) hasEver)) {
                return false;
            }
        } catch (Throwable ignored) {}
        try {
            if (!XposedHelpers.getBooleanField(wc, "allowAutojoin")) return false;
        } catch (Throwable ignored) {}
        return true;
    }

    private boolean shouldSeekBetter(Config cfg, WifiInfo info) {
        if (info == null) return false;
        int rssi = info.getRssi();
        if (rssi <= -120 || rssi >= -1) return false;
        String ssid = Config.stripQuotes(info.getSSID());
        if (ssid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(ssid)) return false;
        if (!isSsidAllowedByWhitelist(cfg, ssid)) return false;
        if (is5Or6GHz(info.getFrequency())) {
            return rssi <= cfg.rssi5Trigger;
        } else {
            return cfg.prefer5g || rssi <= cfg.rssi2Trigger;
        }
    }

    private boolean isInCooldown(Config cfg) {
        if (sLastSwitchMs == 0L) return false;
        return (SystemClock.elapsedRealtime() - sLastSwitchMs) < cfg.cooldownSec * 1000L;
    }

    private WifiInfo getCurrentWifiInfo() {
        try {
            if (sWifiConnectivityManager != null) {
                Object info = XposedHelpers.callMethod(sWifiConnectivityManager, "getPrimaryWifiInfo");
                if (info instanceof WifiInfo) {
                    return (WifiInfo) info;
                }
            }
        } catch (Throwable ignored) {}
        try {
            if (sContext != null) {
                WifiManager wm = (WifiManager) sContext.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    return wm.getConnectionInfo();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private boolean isScreenOn() {
        try {
            PowerManager pm = sPowerManager;
            if (pm == null && sContext != null) {
                pm = (PowerManager) sContext.getSystemService(Context.POWER_SERVICE);
                sPowerManager = pm;
            }
            if (pm != null) {
                return pm.isInteractive();
            }
        } catch (Throwable ignored) {}
        try {
            if (sWifiNetworkSelector != null) {
                return XposedHelpers.getBooleanField(sWifiNetworkSelector, "mScreenOn");
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean is5Or6GHz(int freq) {
        return freq >= 4900;
    }

    private static String formatWifiInfo(WifiInfo info) {
        if (info == null) return "null";
        return Config.stripQuotes(info.getSSID()) + "(" + info.getRssi() + "dBm," + info.getFrequency() + "MHz)";
    }
}
