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
import android.util.Log;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * HyperWifiSwitch v1.1.0 — 澎湃OS 4 Wi-Fi 顺畅切换增强（libxposed API 101）。
 * 使用 onSystemServerStarting + RemotePreferences + ExceptionMode.PROTECTIVE。
 */
public class WifiSwitchHook extends XposedModule {
    private static final String TAG = "HyperWifiSwitch";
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
    private static final List<XposedInterface.HookHandle> sBootstrapUnhooks = new ArrayList<>();

    private static volatile Object sWifiConnectivityManager = null;
    private static volatile Object sWifiNetworkSelector = null;
    private static volatile Context sContext = null;
    private static volatile PowerManager sPowerManager = null;
    private static volatile AudioManager sAudioManager = null;
    private static volatile Object sTelephonyManager = null;

    private static volatile String sCachedSsid = "";
    private static volatile int sCachedRssi = -127;
    private static volatile int sCachedFreq = 0;
    private static volatile int sCachedNetId = -1;

    private static volatile long sLastSysSettingsCheckMs = 0L;
    private static volatile boolean sCachedWifiAssistant = true;
    private static volatile boolean sCachedP2pConnected = false;
    private static volatile boolean sCachedAirplaneOn = false;
    private static volatile long sLastMobileDataCheckMs = 0L;
    private static volatile boolean sCachedMobileDataEnabled = false;

    private static volatile long sLastSwitchMs = 0L;
    private static volatile long sManualSelectUntilMs = 0L;
    private static volatile String sLastTargetSsid = null;
    private static volatile String sLastFromSsid = null;
    private static final Map<String, Long> sSsidBackoffUntilMs = new ConcurrentHashMap<>();

    private static volatile long sLastForcedScanMs = 0L;
    private static volatile int sScanBackoffStep = 0;
    private static volatile int sLastSeenRssi = -127;

    private static volatile boolean sLastScanHadBetterCandidate = false;
    private static volatile long sLastScanResultMs = 0L;
    private static volatile long sWeakSinceMs = 0L;
    private static volatile int sWeakCellCount = 0;
    private static volatile int sRecoverCellCount = 0;
    private static volatile boolean sForceCellular = false;

    private void logInfo(String msg) {
        log(Log.INFO, TAG, msg);
    }

    private void logDebug(Config cfg, String msg) {
        if (cfg.debugLog) {
            log(Log.INFO, TAG, msg);
        }
    }

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        try {
            Config.attachRemotePrefs(getRemotePreferences(Config.PREF_NAME));
        } catch (Throwable t) {
            log(Log.WARN, TAG, "RemotePreferences unavailable, using defaults", t);
        }
        logInfo("API 101 Loaded v1.1.0 in system_server | framework="
                + getFrameworkName() + " " + getFrameworkVersion());

        ClassLoader cl = param.getClassLoader();
        tryInstallWifiHooks(cl, "direct");
        if (sHooksInstalled.get()) return;

        try {
            Class<?> ssmClass = XposedReflect.findClassIfExists(
                    "com.android.server.SystemServiceManager", cl);
            if (ssmClass != null) {
                sBootstrapUnhooks.addAll(XposedReflect.hookAllMethods(this, ssmClass, "startService", chain -> {
                    Object res = chain.proceed();
                    if (!sHooksInstalled.get()) {
                        if (res != null) {
                            String name = res.getClass().getName();
                            if (name.contains("WifiService")) {
                                logInfo("Detected WifiService start: " + name);
                                tryInstallWifiHooks(res.getClass().getClassLoader(), "ssm:" + name);
                            }
                        }
                        if (!sHooksInstalled.get() && !chain.getArgs().isEmpty() && chain.getArg(0) instanceof Class<?>) {
                            Class<?> cls = (Class<?>) chain.getArg(0);
                            if (cls.getName().contains("WifiService")) {
                                tryInstallWifiHooks(cls.getClassLoader(), "ssm-cls:" + cls.getName());
                            }
                        }
                    }
                    return res;
                }));

                sBootstrapUnhooks.addAll(XposedReflect.hookAllMethods(this, ssmClass, "startBootPhase", chain -> {
                    if (!sHooksInstalled.get()) {
                        try {
                            Object servicesObj = XposedReflect.getObjectField(chain.getThisObject(), "mServices");
                            if (servicesObj instanceof List<?>) {
                                for (Object svc : (List<?>) servicesObj) {
                                    if (svc != null && svc.getClass().getName().contains("WifiService")) {
                                        tryInstallWifiHooks(svc.getClass().getClassLoader(), "bootPhase");
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    return chain.proceed();
                }));
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "Failed to hook SystemServiceManager", t);
        }

        try {
            Class<?> pclClass = XposedReflect.findClassIfExists("dalvik.system.PathClassLoader", cl);
            if (pclClass != null) {
                sBootstrapUnhooks.addAll(XposedReflect.hookAllConstructors(this, pclClass, chain -> {
                    Object res = chain.proceed();
                    if (!sHooksInstalled.get() && !chain.getArgs().isEmpty() && chain.getArg(0) instanceof String) {
                        String path = (String) chain.getArg(0);
                        if (path.contains("service-wifi.jar")) {
                            logInfo("Detected service-wifi.jar PathClassLoader: " + path);
                            tryInstallWifiHooks((ClassLoader) chain.getThisObject(), "pcl");
                        }
                    }
                    return res;
                }));
            }
        } catch (Throwable t) {
            logInfo("PathClassLoader hook skipped: " + t.getMessage());
        }
    }

    private void unhookBootstrapProbes() {
        for (XposedInterface.HookHandle h : sBootstrapUnhooks) {
            try { if (h != null) h.unhook(); } catch (Throwable ignored) {}
        }
        sBootstrapUnhooks.clear();
        logInfo("Unhooked bootstrap probes (zero permanent overhead)");
    }

    private void tryInstallWifiHooks(ClassLoader cl, String source) {
        if (cl == null || sHooksInstalled.get()) return;
        Class<?> selectorClass = XposedReflect.findClassIfExists("com.android.server.wifi.WifiNetworkSelector", cl);
        if (selectorClass == null) return;
        if (!sHooksInstalled.compareAndSet(false, true)) return;
        logInfo("Installing Wi-Fi hooks via " + source);

        hookScoringParams(cl);
        hookWifiNetworkSelector(cl, selectorClass);
        hookWifiConnectivityManager(cl);
        hookWifiScoreReport(cl);
        unhookBootstrapProbes();
    }

    private void captureContextFrom(Object holder, String fieldName) {
        if (sContext != null || holder == null) return;
        try {
            Object ctx = XposedReflect.getObjectField(holder, fieldName);
            if (ctx instanceof Context) {
                sContext = (Context) ctx;
                sPowerManager = (PowerManager) sContext.getSystemService(Context.POWER_SERVICE);
                sAudioManager = (AudioManager) sContext.getSystemService(Context.AUDIO_SERVICE);
                sTelephonyManager = sContext.getSystemService(Context.TELEPHONY_SERVICE);
                logInfo("Captured Context & system services from " + holder.getClass().getSimpleName());
            }
        } catch (Throwable ignored) {}
    }

    private void captureWcmFrom(Object holder, String fieldName) {
        if (sWifiConnectivityManager != null || holder == null) return;
        try {
            Object wcm = XposedReflect.getObjectField(holder, fieldName);
            if (wcm != null) sWifiConnectivityManager = wcm;
        } catch (Throwable ignored) {}
    }

    private static void updateCachedWifi(WifiInfo info) {
        if (info == null) return;
        String ssid = Config.stripQuotes(info.getSSID());
        if (!ssid.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(ssid)) sCachedSsid = ssid;
        int rssi = info.getRssi();
        if (rssi > -120 && rssi < -1) sCachedRssi = rssi;
        int freq = info.getFrequency();
        if (freq > 0) sCachedFreq = freq;
        sCachedNetId = info.getNetworkId();
    }

    private void refreshSystemSettingsIfNeeded(long now) {
        if (now - sLastSysSettingsCheckMs < SETTINGS_CACHE_TTL_MS && sLastSysSettingsCheckMs != 0L) return;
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
        if (!sCachedWifiAssistant) return false;
        try {
            if (sWifiConnectivityManager != null) {
                return XposedReflect.getBooleanField(sWifiConnectivityManager, "mAutoJoinEnabled");
            }
        } catch (Throwable ignored) {}
        return true;
    }

    private boolean isManualProtected(int curRssi, long now) {
        if (sManualSelectUntilMs == 0L || now >= sManualSelectUntilMs) return false;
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
            Object res = XposedReflect.callMethod(scoreReport, "isLocalOnlyOrRestrictedConnection");
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) { return false; }
    }

    private boolean isProtectedScene(Config cfg, Object scoreReport, int curRssi, long now) {
        if (!cfg.protectCallP2p) return false;
        refreshSystemSettingsIfNeeded(now);
        if (sCachedP2pConnected) return true;
        if (isLocalOnlyOrRestricted(scoreReport)) return true;
        if (isInVoiceCall() && curRssi > CALL_PROTECT_EMERGENCY_RSSI) return true;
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
            Class<?> spClass = XposedReflect.findClassIfExists("com.android.server.wifi.ScoringParams", cl);
            if (spClass == null) { logInfo("ScoringParams not found"); return; }

            XposedReflect.hookMethod(this, spClass, "getSufficientRssi", chain -> {
                Object res = chain.proceed();
                Config cfg = Config.get();
                if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return res;
                if (cfg.followSystemSwitch && !sCachedWifiAssistant) return res;
                int freq = (Integer) chain.getArg(0);
                int orig = (Integer) res;
                int target = is5Or6GHz(freq) ? cfg.rssi5Trigger : cfg.rssi2Trigger;
                return Math.max(orig, target);
            }, int.class);

            XposedReflect.hookMethod(this, spClass, "getGoodRssi", chain -> {
                Object res = chain.proceed();
                Config cfg = Config.get();
                if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return res;
                if (cfg.followSystemSwitch && !sCachedWifiAssistant) return res;
                int freq = (Integer) chain.getArg(0);
                int orig = (Integer) res;
                int target = Math.min(-40, (is5Or6GHz(freq) ? cfg.rssi5Trigger : cfg.rssi2Trigger) + 10);
                return Math.max(orig, target);
            }, int.class);

            XposedReflect.hookMethod(this, spClass, "getCurrentNetworkBonusMin", chain -> {
                Object res = chain.proceed();
                Config cfg = Config.get();
                if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return res;
                if (cfg.followSystemSwitch && !sCachedWifiAssistant) return res;
                int orig = (Integer) res;
                return Math.min(orig, cfg.bonusMin);
            });

            XposedReflect.hookMethod(this, spClass, "getCurrentNetworkBonusPercent", chain -> {
                Object res = chain.proceed();
                Config cfg = Config.get();
                if (!cfg.enabled || !isCachedSsidAllowed(cfg)) return res;
                if (cfg.followSystemSwitch && !sCachedWifiAssistant) return res;
                int orig = (Integer) res;
                return Math.min(orig, cfg.bonusPct);
            });

            logInfo("Hooked ScoringParams successfully");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hookScoringParams error", t);
        }
    }

    private void hookWifiNetworkSelector(ClassLoader cl, Class<?> selectorClass) {
        try {
            XposedReflect.hookAllConstructors(this, selectorClass, chain -> {
                Object res = chain.proceed();
                sWifiNetworkSelector = chain.getThisObject();
                captureContextFrom(chain.getThisObject(), "mContext");
                return res;
            });

            try {
                XposedReflect.hookMethod(this, selectorClass, "overrideCandidateWithUserConnectChoice", chain -> {
                    Config cfg = Config.get();
                    if (!cfg.enabled || !cfg.ignoreConnectChoice || !isCachedSsidAllowed(cfg)) return chain.proceed();
                    if (!isSystemAutoSwitchAllowed(cfg)) return chain.proceed();
                    if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return chain.proceed();
                    return chain.getArg(0);
                }, WifiConfiguration.class);
                logInfo("Hooked overrideCandidateWithUserConnectChoice");
            } catch (Throwable t) { logInfo("overrideCandidateWithUserConnectChoice skipped: " + t.getMessage()); }

            try {
                XposedReflect.hookMethod(this, selectorClass, "isNetworkSufficient", chain -> {
                    Object res = chain.proceed();
                    sWifiNetworkSelector = chain.getThisObject();
                    captureContextFrom(chain.getThisObject(), "mContext");
                    Config cfg = Config.get();
                    if (!cfg.enabled || !Boolean.TRUE.equals(res)) return res;
                    if (!isSystemAutoSwitchAllowed(cfg)) return res;
                    WifiInfo info = (WifiInfo) chain.getArg(0);
                    updateCachedWifi(info);
                    if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return res;
                    if (shouldSeekBetter(cfg, info)) return false;
                    return res;
                }, WifiInfo.class);
                logInfo("Hooked isNetworkSufficient");
            } catch (Throwable t) { logInfo("isNetworkSufficient skipped: " + t.getMessage()); }

            try {
                XposedReflect.hookMethod(this, selectorClass, "hasSufficientLinkQuality", chain -> {
                    Object res = chain.proceed();
                    Config cfg = Config.get();
                    if (!cfg.enabled || !Boolean.TRUE.equals(res)) return res;
                    if (!isSystemAutoSwitchAllowed(cfg)) return res;
                    WifiInfo info = (WifiInfo) chain.getArg(0);
                    if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return res;
                    if (shouldSeekBetter(cfg, info)) return false;
                    return res;
                }, WifiInfo.class);
                logInfo("Hooked hasSufficientLinkQuality");
            } catch (Throwable t) { logInfo("hasSufficientLinkQuality skipped: " + t.getMessage()); }

            try {
                Class<?> cmmState = XposedReflect.findClassIfExists(
                        "com.android.server.wifi.WifiNetworkSelector$ClientModeManagerState", cl);
                if (cmmState != null) {
                    XposedReflect.hookMethod(this, selectorClass, "isNetworkSelectionNeededForCmm", chain -> {
                        Object res = chain.proceed();
                        sWifiNetworkSelector = chain.getThisObject();
                        captureContextFrom(chain.getThisObject(), "mContext");
                        Config cfg = Config.get();
                        if (!cfg.enabled || Boolean.TRUE.equals(res)) return res;
                        if (!isSystemAutoSwitchAllowed(cfg)) return res;
                        Object state = chain.getArg(0);
                        if (state == null) return res;
                        WifiInfo info = (WifiInfo) XposedReflect.getObjectField(state, "wifiInfo");
                        updateCachedWifi(info);
                        long now = SystemClock.elapsedRealtime();
                        if (isManualProtected(sCachedRssi, now)) return res;
                        if (isProtectedScene(cfg, null, sCachedRssi, now)) return res;
                        if (shouldSeekBetter(cfg, info) && !isInCooldown(cfg)) {
                            if (!cfg.screenOnOnly || isScreenOn()) {
                                logDebug(cfg, "Forcing selection check: cur=" + formatWifiInfo(info));
                                return true;
                            }
                        }
                        return res;
                    }, cmmState);
                    logInfo("Hooked isNetworkSelectionNeededForCmm");
                }
            } catch (Throwable t) { logInfo("isNetworkSelectionNeededForCmm skipped: " + t.getMessage()); }

            try {
                XposedReflect.hookMethod(this, selectorClass, "selectNetwork", chain -> {
                    Object origResult = chain.proceed();
                    return handleSelectNetwork(chain.getThisObject(), chain.getArg(1), origResult);
                }, boolean.class, List.class, boolean.class);
                logInfo("Hooked selectNetwork(boolean, List<Candidate>, boolean)");
            } catch (Throwable t) { log(Log.ERROR, TAG, "selectNetwork hook error", t); }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hookWifiNetworkSelector error", t);
        }
    }

    private void hookWifiConnectivityManager(ClassLoader cl) {
        try {
            Class<?> wcmClass = XposedReflect.findClassIfExists("com.android.server.wifi.WifiConnectivityManager", cl);
            if (wcmClass == null) { logInfo("WifiConnectivityManager not found"); return; }

            XposedReflect.hookAllConstructors(this, wcmClass, chain -> {
                Object res = chain.proceed();
                sWifiConnectivityManager = chain.getThisObject();
                captureContextFrom(chain.getThisObject(), "mContext");
                return res;
            });

            try {
                XposedReflect.hookMethod(this, wcmClass, "prepareForForcedConnection", chain -> {
                    Config cfg = Config.get();
                    long now = SystemClock.elapsedRealtime();
                    sManualSelectUntilMs = cfg.manualProtectSec > 0 ? now + cfg.manualProtectSec * 1000L : 0L;
                    sForceCellular = false;
                    sWeakSinceMs = 0L;
                    sWeakCellCount = 0;
                    sRecoverCellCount = 0;
                    sScanBackoffStep = 0;
                    sLastTargetSsid = null;
                    sLastFromSsid = null;
                    sSsidBackoffUntilMs.clear();
                    logInfo("Manual Wi-Fi selection detected (netId=" + chain.getArg(0)
                            + "), protecting for " + cfg.manualProtectSec + "s");
                    return chain.proceed();
                }, int.class);
                logInfo("Hooked prepareForForcedConnection");
            } catch (Throwable t) { logInfo("prepareForForcedConnection skipped: " + t.getMessage()); }

            try {
                XposedReflect.hookMethod(this, wcmClass, "getScheduledSingleScanIntervalMs", chain -> {
                    Object res = chain.proceed();
                    sWifiConnectivityManager = chain.getThisObject();
                    captureContextFrom(chain.getThisObject(), "mContext");
                    Config cfg = Config.get();
                    if (!cfg.enabled || !isSystemAutoSwitchAllowed(cfg)) return res;
                    if (cfg.screenOnOnly && !isScreenOn()) return res;
                    WifiInfo info = getCurrentWifiInfo();
                    updateCachedWifi(info);
                    if (isManualProtected(sCachedRssi, SystemClock.elapsedRealtime())) return res;
                    if (shouldSeekBetter(cfg, info)) {
                        long baseMs = Math.max(5000L, cfg.scanIntervalSec * 1000L);
                        boolean weak = is5Or6GHz(sCachedFreq) ? (sCachedRssi <= cfg.rssi5Trigger) : (sCachedRssi <= cfg.rssi2Trigger);
                        long desiredLong = weak
                                ? Math.min(MAX_WEAK_SCAN_BACKOFF_MS, baseMs << sScanBackoffStep)
                                : GOOD_2G_SEEK_5G_BACKOFF_MS[Math.min(GOOD_2G_SEEK_5G_BACKOFF_MS.length - 1, sScanBackoffStep)];
                        int desired = (int) desiredLong;
                        int orig = (Integer) res;
                        if (desired < orig) return desired;
                    }
                    return res;
                }, int.class);
                logInfo("Hooked getScheduledSingleScanIntervalMs");
            } catch (Throwable t) { logInfo("getScheduledSingleScanIntervalMs skipped: " + t.getMessage()); }

            try {
                XposedReflect.hookAllMethods(this, wcmClass, "handleConnectionStateChanged", chain -> {
                    Object res = chain.proceed();
                    sWifiConnectivityManager = chain.getThisObject();
                    captureContextFrom(chain.getThisObject(), "mContext");
                    updateCachedWifi(getCurrentWifiInfo());
                    checkSwitchOutcome();
                    return res;
                });
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hookWifiConnectivityManager error", t);
        }
    }

    private void hookWifiScoreReport(ClassLoader cl) {
        try {
            Class<?> srClass = XposedReflect.findClassIfExists("com.android.server.wifi.WifiScoreReport", cl);
            if (srClass == null) { logInfo("WifiScoreReport not found"); return; }

            XposedReflect.hookAllMethods(this, srClass, "calculateAndReportScore", chain -> {
                Object res = chain.proceed();
                handleScoreReportTick(chain.getThisObject());
                return res;
            });
            logInfo("Hooked WifiScoreReport.calculateAndReportScore");

            try {
                XposedReflect.hookMethod(this, srClass, "reset", chain -> {
                    Object res = chain.proceed();
                    if (isScoreReportPrimary(chain.getThisObject())) {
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
                    return res;
                });
                logInfo("Hooked WifiScoreReport.reset");
            } catch (Throwable t) { logInfo("WifiScoreReport.reset skipped: " + t.getMessage()); }

            for (String mName : new String[]{"sendNetworkScore", "getNetworkScore"}) {
                try {
                    XposedReflect.hookMethod(this, srClass, mName, chain -> {
                        if (sForceCellular) {
                            Config cfg = Config.get();
                            if (cfg.enabled && cfg.enableCellularFallback
                                    && isScoreReportPrimary(chain.getThisObject())
                                    && isCachedSsidAllowed(cfg)) {
                                return chain.proceed(new Object[]{CELLULAR_EXIT_SCORE, true});
                            }
                        }
                        return chain.proceed();
                    }, int.class, boolean.class);
                    logInfo("Hooked WifiScoreReport." + mName);
                } catch (Throwable t) { logInfo(mName + " skipped: " + t.getMessage()); }
            }
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "hookWifiScoreReport error", t);
        }
    }

    private void handleScoreReportTick(Object scoreReport) {
        if (!isScoreReportPrimary(scoreReport)) return;
        captureContextFrom(scoreReport, "mContext");
        captureWcmFrom(scoreReport, "mWifiConnectivityManager");

        WifiInfo info = getWifiInfoFromScoreReport(scoreReport);
        if (info == null) info = getCurrentWifiInfo();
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
        if (isManualProtected(rssi, now)) { resetCellularState(scoreReport, true); return; }
        if (isProtectedScene(cfg, scoreReport, rssi, now)) {
            if (!(isInVoiceCall() && rssi <= CALL_PROTECT_EMERGENCY_RSSI)) {
                resetCellularState(scoreReport, true);
                return;
            }
        }

        updateCellularFallback(cfg, scoreReport, rssi, freq, ssid, now);

        if (cfg.screenOnOnly && !isScreenOn()) return;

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

        if (isInCooldown(cfg)) return;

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
                    Constructor<WorkSource> ctor = WorkSource.class.getDeclaredConstructor(int.class);
                    ctor.setAccessible(true);
                    ws = ctor.newInstance(Process.SYSTEM_UID);
                } catch (Throwable ignored) {
                    ws = new WorkSource();
                }
                XposedReflect.callMethod(sWifiConnectivityManager, "forceConnectivityScan", ws);
            } catch (Throwable t) {
                logDebug(cfg, "forceConnectivityScan error: " + t);
            }
        }
    }

    private void updateCellularFallback(Config cfg, Object scoreReport,
                                        int rssi, int freq, String ssid, long now) {
        if (!cfg.enableCellularFallback) { resetCellularState(scoreReport, true); return; }
        refreshSystemSettingsIfNeeded(now);
        if (sCachedAirplaneOn) { resetCellularState(scoreReport, true); return; }

        if (rssi <= cfg.cellularRssiThreshold) {
            if (!isMobileDataAvailableCached(now)) { resetCellularState(scoreReport, true); return; }
            if (sWeakSinceMs == 0L) sWeakSinceMs = now;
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
                    logInfo("CELLULAR FALLBACK: " + ssid + " " + rssi + "dBm (" + freq
                            + "MHz <= " + cfg.cellularRssiThreshold + "dBm), switching to mobile data");
                    pushNetworkScore(scoreReport, CELLULAR_EXIT_SCORE, true);
                }
            }
        } else {
            sWeakSinceMs = 0L;
            sWeakCellCount = 0;
            if (sForceCellular && rssi >= cfg.cellularRssiThreshold + CELLULAR_RECOVER_HYSTERESIS_DB) {
                sRecoverCellCount++;
                if (sRecoverCellCount >= 2) {
                    logInfo("WIFI RECOVER: " + ssid + " (" + rssi + "dBm), restoring Wi-Fi score");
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
            XposedReflect.callMethod(scoreReport, "sendNetworkScore", score, exiting);
        } catch (Throwable t) {
            logInfo("sendNetworkScore call failed: " + t.getMessage());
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
                        Object res = XposedReflect.callMethod(tm, "isDataEnabled");
                        if (res instanceof Boolean) {
                            sCachedMobileDataEnabled = (Boolean) res;
                            return sCachedMobileDataEnabled;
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
            return Boolean.TRUE.equals(XposedReflect.callMethod(scoreReport, "isPrimary"));
        } catch (Throwable ignored) { return false; }
    }

    private WifiInfo getWifiInfoFromScoreReport(Object scoreReport) {
        if (scoreReport == null) return null;
        try {
            Object info = XposedReflect.getObjectField(scoreReport, "mWifiInfo");
            return info instanceof WifiInfo ? (WifiInfo) info : null;
        } catch (Throwable ignored) { return null; }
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
            logInfo("Switch to " + target + " did not stick; backing off for " + (FAILURE_BACKOFF_MS / 1000) + "s");
            sLastTargetSsid = null;
            sLastFromSsid = null;
        }
    }

    private Object handleSelectNetwork(Object selector, Object candidatesObj, Object origResult) {
        Config cfg = Config.get();
        if (!cfg.enabled || !isSystemAutoSwitchAllowed(cfg)) return origResult;

        sWifiNetworkSelector = selector;
        captureContextFrom(selector, "mContext");

        WifiInfo curInfo = getCurrentWifiInfo();
        if (curInfo == null) return origResult;
        updateCachedWifi(curInfo);
        int curRssi = curInfo.getRssi();
        int curFreq = curInfo.getFrequency();
        int curNetId = curInfo.getNetworkId();
        if (curRssi <= -120 || curRssi >= -1) return origResult;
        String curSsid = Config.stripQuotes(curInfo.getSSID());
        if (curSsid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(curSsid)) return origResult;

        Set<String> wl = cfg.whitelist;
        if (!wl.isEmpty() && !wl.contains(curSsid)) return origResult;

        long now = SystemClock.elapsedRealtime();
        if (isManualProtected(curRssi, now)) return origResult;
        if (isProtectedScene(cfg, null, curRssi, now)) return origResult;
        if (!shouldSeekBetter(cfg, curInfo)) return origResult;
        if (isInCooldown(cfg)) return origResult;
        if (!(candidatesObj instanceof List<?>)) return origResult;

        Object configMgr;
        try { configMgr = XposedReflect.getObjectField(selector, "mWifiConfigManager"); }
        catch (Throwable t) { return origResult; }
        if (configMgr == null) return origResult;

        WifiConfiguration best5gConfig = null, best2gConfig = null;
        String best5gSsid = null, best2gSsid = null;
        int best5gRssi = Integer.MIN_VALUE, best2gRssi = Integer.MIN_VALUE;
        int best5gFreq = 0, best2gFreq = 0;

        for (Object cand : (List<?>) candidatesObj) {
            if (cand == null) continue;
            int candRssi, candFreq, candNetId;
            try {
                if (Boolean.TRUE.equals(XposedReflect.callMethod(cand, "isCurrentNetwork"))) continue;
                candRssi = (Integer) XposedReflect.callMethod(cand, "getScanRssi");
                candFreq = (Integer) XposedReflect.callMethod(cand, "getFrequency");
                candNetId = (Integer) XposedReflect.callMethod(cand, "getNetworkConfigId");
            } catch (Throwable t) { continue; }

            if (candNetId == curNetId || candNetId < 0) continue;
            boolean candIs5g = is5Or6GHz(candFreq);
            if (candIs5g && candRssi < cfg.min5gTargetRssi) continue;
            if (!candIs5g && candRssi < cfg.min2gTargetRssi) continue;

            WifiConfiguration wc;
            try { wc = (WifiConfiguration) XposedReflect.callMethod(configMgr, "getConfiguredNetwork", candNetId); }
            catch (Throwable t) { continue; }
            if (wc == null) continue;

            String candSsid = Config.stripQuotes(wc.SSID);
            if (candSsid.isEmpty() || candSsid.equals(curSsid)) continue;
            if (!wl.isEmpty() && !wl.contains(candSsid)) continue;

            Long backoffUntil = sSsidBackoffUntilMs.get(candSsid);
            if (backoffUntil != null && now < backoffUntil) continue;
            if (!isConfigUsable(wc)) continue;

            if (candIs5g) {
                if (candRssi > best5gRssi) { best5gRssi = candRssi; best5gFreq = candFreq; best5gSsid = candSsid; best5gConfig = wc; }
            } else {
                if (candRssi > best2gRssi) { best2gRssi = candRssi; best2gFreq = candFreq; best2gSsid = candSsid; best2gConfig = wc; }
            }
        }

        boolean curIs5g = is5Or6GHz(curFreq);
        WifiConfiguration chosenConfig = null;
        String chosenSsid = null, reason = null;
        int chosenRssi = -127, chosenFreq = 0;

        if (!curIs5g) {
            if (cfg.prefer5g && best5gConfig != null) {
                chosenConfig = best5gConfig; chosenSsid = best5gSsid; chosenRssi = best5gRssi; chosenFreq = best5gFreq; reason = "2.4G->5G";
            } else if (curRssi <= cfg.rssi2Trigger && best2gConfig != null && (best2gRssi - curRssi) >= cfg.minDeltaDb) {
                chosenConfig = best2gConfig; chosenSsid = best2gSsid; chosenRssi = best2gRssi; chosenFreq = best2gFreq; reason = "2.4G->2.4G";
            }
        } else {
            if (curRssi <= cfg.rssi5Trigger && best5gConfig != null && (best5gRssi - curRssi) >= cfg.minDeltaDb) {
                chosenConfig = best5gConfig; chosenSsid = best5gSsid; chosenRssi = best5gRssi; chosenFreq = best5gFreq; reason = "5G->5G";
            } else if (cfg.enable2gFallback && curRssi <= cfg.rssi5Fallback2g && best2gConfig != null && (best2gRssi - curRssi) >= cfg.minDeltaDb) {
                chosenConfig = best2gConfig; chosenSsid = best2gSsid; chosenRssi = best2gRssi; chosenFreq = best2gFreq; reason = "5G->2.4G";
            }
        }

        sLastScanResultMs = now;
        sLastScanHadBetterCandidate = (chosenConfig != null);

        if (chosenConfig == null) {
            logDebug(cfg, "HOLD: cur=" + curSsid + "(" + curRssi + "dBm," + curFreq + "MHz)");
            return origResult;
        }

        sLastSwitchMs = now;
        sLastFromSsid = curSsid;
        sLastTargetSsid = chosenSsid;
        sScanBackoffStep = 0;
        sForceCellular = false;
        sWeakSinceMs = 0L;
        sWeakCellCount = 0;
        sRecoverCellCount = 0;

        String origSsid = origResult instanceof WifiConfiguration
                ? Config.stripQuotes(((WifiConfiguration) origResult).SSID) : "null";

        if (origResult instanceof WifiConfiguration
                && ((WifiConfiguration) origResult).networkId == chosenConfig.networkId) {
            logInfo("Native picked [" + reason + "] " + curSsid + "(" + curRssi + "dBm) -> "
                    + chosenSsid + "(" + chosenRssi + "dBm," + chosenFreq + "MHz)");
            return origResult;
        }

        logInfo("SWITCH [" + reason + "]: " + curSsid + "(" + curRssi + "dBm," + curFreq + "MHz)"
                + " -> " + chosenSsid + "(" + chosenRssi + "dBm," + chosenFreq + "MHz)"
                + " [delta=" + (chosenRssi - curRssi) + "dB, orig=" + origSsid + "]");
        return chosenConfig;
    }

    private boolean isConfigUsable(WifiConfiguration wc) {
        try {
            Object status = XposedReflect.callMethod(wc, "getNetworkSelectionStatus");
            if (status == null) return false;
            if (!Boolean.TRUE.equals(XposedReflect.callMethod(status, "isNetworkEnabled"))) return false;
            Object hasEver = XposedReflect.callMethod(status, "hasEverConnected");
            if (hasEver instanceof Boolean && !((Boolean) hasEver)) return false;
        } catch (Throwable ignored) {}
        try {
            if (!XposedReflect.getBooleanField(wc, "allowAutojoin")) return false;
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
        return is5Or6GHz(info.getFrequency()) ? (rssi <= cfg.rssi5Trigger) : (cfg.prefer5g || rssi <= cfg.rssi2Trigger);
    }

    private boolean isInCooldown(Config cfg) {
        return sLastSwitchMs != 0L && (SystemClock.elapsedRealtime() - sLastSwitchMs) < cfg.cooldownSec * 1000L;
    }

    private WifiInfo getCurrentWifiInfo() {
        try {
            if (sWifiConnectivityManager != null) {
                Object info = XposedReflect.callMethod(sWifiConnectivityManager, "getPrimaryWifiInfo");
                if (info instanceof WifiInfo) return (WifiInfo) info;
            }
        } catch (Throwable ignored) {}
        try {
            if (sContext != null) {
                WifiManager wm = (WifiManager) sContext.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) return wm.getConnectionInfo();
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
            if (pm != null) return pm.isInteractive();
        } catch (Throwable ignored) {}
        try {
            if (sWifiNetworkSelector != null) return XposedReflect.getBooleanField(sWifiNetworkSelector, "mScreenOn");
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean is5Or6GHz(int freq) { return freq >= 4900; }

    private static String formatWifiInfo(WifiInfo info) {
        if (info == null) return "null";
        return Config.stripQuotes(info.getSSID()) + "(" + info.getRssi() + "dBm," + info.getFrequency() + "MHz)";
    }
}
