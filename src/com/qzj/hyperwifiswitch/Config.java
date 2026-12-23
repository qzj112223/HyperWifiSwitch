package com.qzj.hyperwifiswitch;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XSharedPreferences;

public final class Config {
    public static final String PKG_NAME = "com.qzj.hyperwifiswitch";
    public static final String PREF_NAME = "config";

    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_FOLLOW_SYSTEM_SWITCH = "follow_system_switch";
    public static final String KEY_PROTECT_CALL_P2P = "protect_call_p2p";
    public static final String KEY_MANUAL_PROTECT_SEC = "manual_protect_sec";
    public static final String KEY_RSSI5_TRIGGER = "rssi5_trigger";
    public static final String KEY_RSSI2_TRIGGER = "rssi2_trigger";
    public static final String KEY_MIN_TARGET_RSSI = "min_target_rssi";
    public static final String KEY_MIN_DELTA_DB = "min_delta_db";
    public static final String KEY_PREFER_5G = "prefer_5g";
    public static final String KEY_PREFER_5G_BONUS = "prefer_5g_bonus";
    public static final String KEY_ENABLE_2G_FALLBACK = "enable_2g_fallback";
    public static final String KEY_RSSI5_FALLBACK_2G = "rssi5_fallback_2g";
    public static final String KEY_MIN_5G_TARGET_RSSI = "min_5g_target_rssi";
    public static final String KEY_MIN_2G_TARGET_RSSI = "min_2g_target_rssi";
    public static final String KEY_ENABLE_CELLULAR_FALLBACK = "enable_cellular_fallback";
    public static final String KEY_CELLULAR_RSSI_THRESHOLD = "cellular_rssi_threshold";
    public static final String KEY_COOLDOWN_SEC = "cooldown_sec";
    public static final String KEY_SCAN_INTERVAL_SEC = "scan_interval_sec";
    public static final String KEY_SCREEN_ON_ONLY = "screen_on_only";
    public static final String KEY_IGNORE_CONNECT_CHOICE = "ignore_connect_choice";
    public static final String KEY_WHITELIST = "whitelist";
    public static final String KEY_BONUS_MIN = "bonus_min";
    public static final String KEY_BONUS_PCT = "bonus_pct";
    public static final String KEY_DEBUG_LOG = "debug_log";

    public static final boolean DEF_ENABLED = true;
    public static final boolean DEF_FOLLOW_SYSTEM_SWITCH = true;
    public static final boolean DEF_PROTECT_CALL_P2P = true;
    public static final int DEF_MANUAL_PROTECT_SEC = 180;
    public static final int DEF_RSSI5_TRIGGER = -62;
    public static final int DEF_RSSI2_TRIGGER = -65;
    public static final int DEF_MIN_TARGET_RSSI = -65;
    public static final int DEF_MIN_DELTA_DB = 10;
    public static final boolean DEF_PREFER_5G = true;
    public static final int DEF_PREFER_5G_BONUS = 6;
    public static final boolean DEF_ENABLE_2G_FALLBACK = true;
    public static final int DEF_RSSI5_FALLBACK_2G = -72;
    public static final int DEF_MIN_5G_TARGET_RSSI = -64;
    public static final int DEF_MIN_2G_TARGET_RSSI = -65;
    public static final boolean DEF_ENABLE_CELLULAR_FALLBACK = true;
    public static final int DEF_CELLULAR_RSSI_THRESHOLD = -74;
    public static final int DEF_COOLDOWN_SEC = 25;
    public static final int DEF_SCAN_INTERVAL_SEC = 10;
    public static final boolean DEF_SCREEN_ON_ONLY = true;
    public static final boolean DEF_IGNORE_CONNECT_CHOICE = true;
    public static final String DEF_WHITELIST = "";
    public static final int DEF_BONUS_MIN = 8;
    public static final int DEF_BONUS_PCT = 8;
    public static final boolean DEF_DEBUG_LOG = false;

    private static final long RELOAD_THROTTLE_MS = 5000L;

    private static volatile XSharedPreferences sPrefs;
    private static volatile long sLastReloadMs = 0L;
    private static volatile Config sCurrent = new Config();

    public final boolean enabled;
    public final boolean followSystemSwitch;
    public final boolean protectCallP2p;
    public final int manualProtectSec;
    public final int rssi5Trigger;
    public final int rssi2Trigger;
    public final int minTargetRssi;
    public final int minDeltaDb;
    public final boolean prefer5g;
    public final int prefer5gBonus;
    public final boolean enable2gFallback;
    public final int rssi5Fallback2g;
    public final int min5gTargetRssi;
    public final int min2gTargetRssi;
    public final boolean enableCellularFallback;
    public final int cellularRssiThreshold;
    public final int cooldownSec;
    public final int scanIntervalSec;
    public final boolean screenOnOnly;
    public final boolean ignoreConnectChoice;
    public final Set<String> whitelist;
    public final int bonusMin;
    public final int bonusPct;
    public final boolean debugLog;

    private Config() {
        this.enabled = DEF_ENABLED;
        this.followSystemSwitch = DEF_FOLLOW_SYSTEM_SWITCH;
        this.protectCallP2p = DEF_PROTECT_CALL_P2P;
        this.manualProtectSec = DEF_MANUAL_PROTECT_SEC;
        this.rssi5Trigger = DEF_RSSI5_TRIGGER;
        this.rssi2Trigger = DEF_RSSI2_TRIGGER;
        this.minTargetRssi = DEF_MIN_TARGET_RSSI;
        this.minDeltaDb = DEF_MIN_DELTA_DB;
        this.prefer5g = DEF_PREFER_5G;
        this.prefer5gBonus = DEF_PREFER_5G_BONUS;
        this.enable2gFallback = DEF_ENABLE_2G_FALLBACK;
        this.rssi5Fallback2g = DEF_RSSI5_FALLBACK_2G;
        this.min5gTargetRssi = DEF_MIN_5G_TARGET_RSSI;
        this.min2gTargetRssi = DEF_MIN_2G_TARGET_RSSI;
        this.enableCellularFallback = DEF_ENABLE_CELLULAR_FALLBACK;
        this.cellularRssiThreshold = DEF_CELLULAR_RSSI_THRESHOLD;
        this.cooldownSec = DEF_COOLDOWN_SEC;
        this.scanIntervalSec = DEF_SCAN_INTERVAL_SEC;
        this.screenOnOnly = DEF_SCREEN_ON_ONLY;
        this.ignoreConnectChoice = DEF_IGNORE_CONNECT_CHOICE;
        this.whitelist = Collections.emptySet();
        this.bonusMin = DEF_BONUS_MIN;
        this.bonusPct = DEF_BONUS_PCT;
        this.debugLog = DEF_DEBUG_LOG;
    }

    private Config(XSharedPreferences p) {
        this.enabled = p.getBoolean(KEY_ENABLED, DEF_ENABLED);
        this.followSystemSwitch = p.getBoolean(KEY_FOLLOW_SYSTEM_SWITCH, DEF_FOLLOW_SYSTEM_SWITCH);
        this.protectCallP2p = p.getBoolean(KEY_PROTECT_CALL_P2P, DEF_PROTECT_CALL_P2P);
        this.manualProtectSec = clamp(p.getInt(KEY_MANUAL_PROTECT_SEC, DEF_MANUAL_PROTECT_SEC), 0, 600);
        this.rssi5Trigger = clamp(p.getInt(KEY_RSSI5_TRIGGER, DEF_RSSI5_TRIGGER), -85, -45);
        this.rssi2Trigger = clamp(p.getInt(KEY_RSSI2_TRIGGER, DEF_RSSI2_TRIGGER), -88, -45);
        this.minTargetRssi = clamp(p.getInt(KEY_MIN_TARGET_RSSI, DEF_MIN_TARGET_RSSI), -85, -35);
        this.minDeltaDb = clamp(p.getInt(KEY_MIN_DELTA_DB, DEF_MIN_DELTA_DB), 3, 30);
        this.prefer5g = p.getBoolean(KEY_PREFER_5G, DEF_PREFER_5G);
        this.prefer5gBonus = clamp(p.getInt(KEY_PREFER_5G_BONUS, DEF_PREFER_5G_BONUS), 0, 20);
        this.enable2gFallback = p.getBoolean(KEY_ENABLE_2G_FALLBACK, DEF_ENABLE_2G_FALLBACK);
        int fb2g = clamp(p.getInt(KEY_RSSI5_FALLBACK_2G, DEF_RSSI5_FALLBACK_2G), -85, -55);
        int target5g = clamp(p.getInt(KEY_MIN_5G_TARGET_RSSI, DEF_MIN_5G_TARGET_RSSI), -80, -40);
        // Hysteresis guardrail: ensure 5G recovery threshold is at least 6 dB stronger than 2.4G fallback threshold
        if (target5g < fb2g + 6) {
            target5g = Math.min(-40, fb2g + 6);
        }
        this.rssi5Fallback2g = fb2g;
        this.min5gTargetRssi = target5g;
        this.min2gTargetRssi = clamp(p.getInt(KEY_MIN_2G_TARGET_RSSI, DEF_MIN_2G_TARGET_RSSI), -85, -40);
        this.enableCellularFallback = p.getBoolean(KEY_ENABLE_CELLULAR_FALLBACK, DEF_ENABLE_CELLULAR_FALLBACK);
        this.cellularRssiThreshold = clamp(p.getInt(KEY_CELLULAR_RSSI_THRESHOLD, DEF_CELLULAR_RSSI_THRESHOLD), -85, -60);
        this.cooldownSec = clamp(p.getInt(KEY_COOLDOWN_SEC, DEF_COOLDOWN_SEC), 5, 300);
        this.scanIntervalSec = clamp(p.getInt(KEY_SCAN_INTERVAL_SEC, DEF_SCAN_INTERVAL_SEC), 5, 120);
        this.screenOnOnly = p.getBoolean(KEY_SCREEN_ON_ONLY, DEF_SCREEN_ON_ONLY);
        this.ignoreConnectChoice = p.getBoolean(KEY_IGNORE_CONNECT_CHOICE, DEF_IGNORE_CONNECT_CHOICE);
        this.whitelist = Collections.unmodifiableSet(parseWhitelist(p.getString(KEY_WHITELIST, DEF_WHITELIST)));
        this.bonusMin = clamp(p.getInt(KEY_BONUS_MIN, DEF_BONUS_MIN), 0, 60);
        this.bonusPct = clamp(p.getInt(KEY_BONUS_PCT, DEF_BONUS_PCT), 0, 60);
        this.debugLog = p.getBoolean(KEY_DEBUG_LOG, DEF_DEBUG_LOG);
    }

    public static Config get() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - sLastReloadMs > RELOAD_THROTTLE_MS || sPrefs == null) {
            synchronized (Config.class) {
                if (now - sLastReloadMs > RELOAD_THROTTLE_MS || sPrefs == null) {
                    sLastReloadMs = now;
                    reloadLocked();
                }
            }
        }
        return sCurrent;
    }

    private static void reloadLocked() {
        try {
            if (sPrefs == null) {
                XSharedPreferences p = new XSharedPreferences(PKG_NAME, PREF_NAME);
                p.makeWorldReadable();
                sPrefs = p;
            } else {
                sPrefs.reload();
            }
            if (!sPrefs.getFile().canRead()) {
                return;
            }
            sCurrent = new Config(sPrefs);
        } catch (Throwable ignored) {
            // Keep previous snapshot on read error.
        }
    }

    public static Set<String> parseWhitelist(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> set = new HashSet<>();
        String[] parts = raw.split("[,，;；\\n]+");
        for (String p : parts) {
            String s = stripQuotes(p.trim());
            if (!s.isEmpty()) {
                set.add(s);
            }
        }
        return set;
    }

    public static String stripQuotes(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && t.startsWith("\"") && t.endsWith("\"")) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
