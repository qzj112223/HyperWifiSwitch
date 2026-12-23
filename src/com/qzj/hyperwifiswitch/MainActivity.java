package com.qzj.hyperwifiswitch;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

public class MainActivity extends Activity {
    private SharedPreferences prefs;
    private XposedService xposedService;
    private boolean remoteReady = false;

    private Switch swEnabled;
    private Switch swFollowSystem;
    private Switch swProtectCallP2p;
    private Switch swPrefer5g;
    private Switch swEnable2gFallback;
    private Switch swEnableCellularFallback;
    private Switch swScreenOnOnly;
    private Switch swIgnoreChoice;
    private Switch swDebugLog;

    private SeekBar sbRssi5;
    private SeekBar sbRssi5Fallback2g;
    private SeekBar sbMin5gTarget;
    private SeekBar sbRssi2;
    private SeekBar sbMin2gTarget;
    private SeekBar sbDelta;
    private SeekBar sbCellularRssi;
    private SeekBar sbManualProtect;
    private SeekBar sbCooldown;
    private SeekBar sbScanInterval;
    private EditText etWhitelist;
    private TextView tvStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences(Config.PREF_NAME, Context.MODE_PRIVATE);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#F5F6F8"));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(20), dp(16), dp(28));
        scroll.addView(root);

        // Header
        TextView title = new TextView(this);
        title.setText("HyperWifiSwitch");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(null, Typeface.BOLD);
        title.setTextColor(Color.parseColor("#111827"));
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("澎湃OS 4 Wi-Fi 顺畅切换增强 v1.1.0 · libxposed API 101");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        subtitle.setTextColor(Color.parseColor("#6B7280"));
        subtitle.setPadding(0, dp(2), 0, dp(14));
        root.addView(subtitle);

        // Status Card
        LinearLayout statusCard = makeCard(root);
        tvStatus = new TextView(this);
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvStatus.setTextColor(Color.parseColor("#374151"));
        tvStatus.setLineSpacing(dp(3), 1.0f);
        statusCard.addView(tvStatus);
        updateStatusText();

        // Main Switches Card
        LinearLayout swCard = makeCard(root);
        addSectionTitle(swCard, "基础开关");
        swEnabled = addSwitch(swCard, "启用增强切换", "事件驱动，让系统更积极切向信号更好的网络",
                prefs.getBoolean(Config.KEY_ENABLED, Config.DEF_ENABLED));
        swFollowSystem = addSwitch(swCard, "跟随澎湃OS WLAN助理开关", "系统关闭 WLAN助理 或自动连接时模块自动静默让位",
                prefs.getBoolean(Config.KEY_FOLLOW_SYSTEM_SWITCH, Config.DEF_FOLLOW_SYSTEM_SWITCH));
        swProtectCallP2p = addSwitch(swCard, "通话/投屏/外设防打断保护", "语音通话(非极弱信号)、投屏、局域网外设期间不主动切网",
                prefs.getBoolean(Config.KEY_PROTECT_CALL_P2P, Config.DEF_PROTECT_CALL_P2P));
        swPrefer5g = addSwitch(swCard, "优先 5 GHz 频段", "连 2.4G 时检测到好 5G 自动升回 5GHz",
                prefs.getBoolean(Config.KEY_PREFER_5G, Config.DEF_PREFER_5G));
        swEnable2gFallback = addSwitch(swCard, "5G 信号差时自动切 2.4GHz", "附近无好 5G 且当前 5G 很弱时平滑降级到 2.4G",
                prefs.getBoolean(Config.KEY_ENABLE_2G_FALLBACK, Config.DEF_ENABLE_2G_FALLBACK));
        swEnableCellularFallback = addSwitch(swCard, "所有 Wi-Fi 都差时自动切移动数据", "全部可用 Wi-Fi 弱于阈值时降权切移动，恢复后自动切回",
                prefs.getBoolean(Config.KEY_ENABLE_CELLULAR_FALLBACK, Config.DEF_ENABLE_CELLULAR_FALLBACK));
        swIgnoreChoice = addSwitch(swCard, "忽略历史手动选网粘连", "屏蔽 Android connect choice 导致的死赖旧网络",
                prefs.getBoolean(Config.KEY_IGNORE_CONNECT_CHOICE, Config.DEF_IGNORE_CONNECT_CHOICE));
        swScreenOnOnly = addSwitch(swCard, "仅亮屏时积极扫描", "熄屏不触发额外扫描，最大限度省电",
                prefs.getBoolean(Config.KEY_SCREEN_ON_ONLY, Config.DEF_SCREEN_ON_ONLY));
        swDebugLog = addSwitch(swCard, "记录详细决策日志", "默认关闭省 I/O；排查切换时机时可打开",
                prefs.getBoolean(Config.KEY_DEBUG_LOG, Config.DEF_DEBUG_LOG));

        // Thresholds Card
        LinearLayout thrCard = makeCard(root);
        addSectionTitle(thrCard, "切换阈值（修改后约 5 秒内热生效）");

        sbRssi5 = addSlider(thrCard, "5GHz 找更好 5G 触发阈值", -85, -45,
                prefs.getInt(Config.KEY_RSSI5_TRIGGER, Config.DEF_RSSI5_TRIGGER), " dBm",
                "当前 5G 低于此值时开始积极寻找更强的 5GHz");
        sbRssi5Fallback2g = addSlider(thrCard, "5GHz 降级切 2.4G 阈值", -85, -55,
                prefs.getInt(Config.KEY_RSSI5_FALLBACK_2G, Config.DEF_RSSI5_FALLBACK_2G), " dBm",
                "无好 5G 可切且当前 5G 低于此值时才降级到 2.4G");
        sbMin5gTarget = addSlider(thrCard, "5GHz 目标最低信号（含 2.4G 升回门槛）", -80, -40,
                prefs.getInt(Config.KEY_MIN_5G_TARGET_RSSI, Config.DEF_MIN_5G_TARGET_RSSI), " dBm",
                "建议高于降级阈值 6~8 dB，防止 5G 与 2.4G 来回跳");
        sbRssi2 = addSlider(thrCard, "2.4GHz 触发切换阈值", -88, -45,
                prefs.getInt(Config.KEY_RSSI2_TRIGGER, Config.DEF_RSSI2_TRIGGER), " dBm",
                "当前 2.4G 低于此值时寻找更强的 2.4GHz");
        sbMin2gTarget = addSlider(thrCard, "2.4GHz 目标最低信号", -85, -40,
                prefs.getInt(Config.KEY_MIN_2G_TARGET_RSSI, Config.DEF_MIN_2G_TARGET_RSSI), " dBm",
                "候选 2.4G 至少达到该强度才会切过去");
        sbDelta = addSlider(thrCard, "切换信号差值门槛", 3, 30,
                prefs.getInt(Config.KEY_MIN_DELTA_DB, Config.DEF_MIN_DELTA_DB), " dB",
                "目标需比当前强多少 dB（防边走边来回跳）");
        sbCellularRssi = addSlider(thrCard, "全网差切移动数据阈值", -85, -60,
                prefs.getInt(Config.KEY_CELLULAR_RSSI_THRESHOLD, Config.DEF_CELLULAR_RSSI_THRESHOLD), " dBm",
                "约 2~3 格信号，高于 +6 dB 后自动切回 Wi-Fi");
        sbManualProtect = addSlider(thrCard, "手动选网保护时长", 0, 600,
                prefs.getInt(Config.KEY_MANUAL_PROTECT_SEC, Config.DEF_MANUAL_PROTECT_SEC), " 秒",
                "手动点选 Wi-Fi 后此时间内不自动切走（极弱 <= -82 dBm 除外）");
        sbCooldown = addSlider(thrCard, "切换冷却时间（防乒乓）", 5, 120,
                prefs.getInt(Config.KEY_COOLDOWN_SEC, Config.DEF_COOLDOWN_SEC), " 秒",
                "每次自动切换后，冷却期内不再触发切换");
        sbScanInterval = addSlider(thrCard, "弱信号初始扫描间隔", 5, 60,
                prefs.getInt(Config.KEY_SCAN_INTERVAL_SEC, Config.DEF_SCAN_INTERVAL_SEC), " 秒",
                "无更好网络时自动阶梯退避至 60 秒，熄屏零扫描");

        // Whitelist Card
        LinearLayout wlCard = makeCard(root);
        addSectionTitle(wlCard, "Wi-Fi 白名单（可选）");
        TextView wlHint = new TextView(this);
        wlHint.setText("留空表示对所有已保存且启用的 Wi-Fi 生效；填入后仅在这些网络之间联动切换，用英文逗号分隔。");
        wlHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        wlHint.setTextColor(Color.parseColor("#6B7280"));
        wlHint.setPadding(0, 0, 0, dp(8));
        wlCard.addView(wlHint);

        etWhitelist = new EditText(this);
        etWhitelist.setSingleLine(true);
        etWhitelist.setInputType(InputType.TYPE_CLASS_TEXT);
        etWhitelist.setHint("例如：Home_5G,LivingRoom_5G,Home_2.4G");
        etWhitelist.setText(prefs.getString(Config.KEY_WHITELIST, Config.DEF_WHITELIST));
        etWhitelist.setTextColor(Color.parseColor("#111827"));
        etWhitelist.setHintTextColor(Color.parseColor("#9CA3AF"));
        etWhitelist.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        etWhitelist.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable etBg = new GradientDrawable();
        etBg.setColor(Color.parseColor("#F3F4F6"));
        etBg.setCornerRadius(dp(8));
        etWhitelist.setBackground(etBg);
        wlCard.addView(etWhitelist);

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setPadding(0, dp(8), 0, 0);
        wlCard.addView(quickRow);

        Button btnAddCurrent = makeSmallButton("添加当前 Wi-Fi");
        btnAddCurrent.setOnClickListener(v -> addCurrentWifiToWhitelist());
        quickRow.addView(btnAddCurrent, new LinearLayout.LayoutParams(0, dp(38), 1.3f));

        View spacer1 = new View(this);
        quickRow.addView(spacer1, new LinearLayout.LayoutParams(dp(8), 1));

        Button btnAll = makeSmallButton("清空(全部)");
        btnAll.setOnClickListener(v -> etWhitelist.setText(""));
        quickRow.addView(btnAll, new LinearLayout.LayoutParams(0, dp(38), 1f));

        // Save button
        Button btnSave = new Button(this);
        btnSave.setText("保存设置");
        btnSave.setTextColor(Color.WHITE);
        btnSave.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        btnSave.setTypeface(null, Typeface.BOLD);
        GradientDrawable saveBg = new GradientDrawable();
        saveBg.setColor(Color.parseColor("#2563EB"));
        saveBg.setCornerRadius(dp(12));
        btnSave.setBackground(saveBg);
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        saveLp.setMargins(0, dp(10), 0, dp(8));
        root.addView(btnSave, saveLp);

        btnSave.setOnClickListener(v -> saveConfig());

        Button btnReset = makeSmallButton("恢复默认推荐值");
        btnReset.setOnClickListener(v -> resetDefaults());
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        resetLp.setMargins(0, 0, 0, dp(10));
        root.addView(btnReset, resetLp);

        setContentView(scroll);
        bindXposedService();
    }

    private void bindXposedService() {
        try {
            XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
                @Override
                public void onServiceBind(XposedService service) {
                    xposedService = service;
                    try {
                        SharedPreferences remote = service.getRemotePreferences(Config.PREF_NAME);
                        runOnUiThread(() -> {
                            prefs = remote;
                            remoteReady = true;
                            applyPrefsToUi();
                            updateStatusText();
                        });
                    } catch (Throwable t) {
                        runOnUiThread(() -> {
                            remoteReady = false;
                            updateStatusText();
                        });
                    }
                }

                @Override
                public void onServiceDied(XposedService service) {
                    xposedService = null;
                    runOnUiThread(() -> {
                        remoteReady = false;
                        prefs = getSharedPreferences(Config.PREF_NAME, Context.MODE_PRIVATE);
                        updateStatusText();
                    });
                }
            });
        } catch (Throwable ignored) {}
    }

    private void applyPrefsToUi() {
        swEnabled.setChecked(prefs.getBoolean(Config.KEY_ENABLED, Config.DEF_ENABLED));
        swFollowSystem.setChecked(prefs.getBoolean(Config.KEY_FOLLOW_SYSTEM_SWITCH, Config.DEF_FOLLOW_SYSTEM_SWITCH));
        swProtectCallP2p.setChecked(prefs.getBoolean(Config.KEY_PROTECT_CALL_P2P, Config.DEF_PROTECT_CALL_P2P));
        swPrefer5g.setChecked(prefs.getBoolean(Config.KEY_PREFER_5G, Config.DEF_PREFER_5G));
        swEnable2gFallback.setChecked(prefs.getBoolean(Config.KEY_ENABLE_2G_FALLBACK, Config.DEF_ENABLE_2G_FALLBACK));
        swEnableCellularFallback.setChecked(prefs.getBoolean(Config.KEY_ENABLE_CELLULAR_FALLBACK, Config.DEF_ENABLE_CELLULAR_FALLBACK));
        swIgnoreChoice.setChecked(prefs.getBoolean(Config.KEY_IGNORE_CONNECT_CHOICE, Config.DEF_IGNORE_CONNECT_CHOICE));
        swScreenOnOnly.setChecked(prefs.getBoolean(Config.KEY_SCREEN_ON_ONLY, Config.DEF_SCREEN_ON_ONLY));
        swDebugLog.setChecked(prefs.getBoolean(Config.KEY_DEBUG_LOG, Config.DEF_DEBUG_LOG));
        sbRssi5.setProgress(Math.max(0, prefs.getInt(Config.KEY_RSSI5_TRIGGER, Config.DEF_RSSI5_TRIGGER) - (-85)));
        sbRssi5Fallback2g.setProgress(Math.max(0, prefs.getInt(Config.KEY_RSSI5_FALLBACK_2G, Config.DEF_RSSI5_FALLBACK_2G) - (-85)));
        sbMin5gTarget.setProgress(Math.max(0, prefs.getInt(Config.KEY_MIN_5G_TARGET_RSSI, Config.DEF_MIN_5G_TARGET_RSSI) - (-80)));
        sbRssi2.setProgress(Math.max(0, prefs.getInt(Config.KEY_RSSI2_TRIGGER, Config.DEF_RSSI2_TRIGGER) - (-88)));
        sbMin2gTarget.setProgress(Math.max(0, prefs.getInt(Config.KEY_MIN_2G_TARGET_RSSI, Config.DEF_MIN_2G_TARGET_RSSI) - (-85)));
        sbDelta.setProgress(Math.max(0, prefs.getInt(Config.KEY_MIN_DELTA_DB, Config.DEF_MIN_DELTA_DB) - 3));
        sbCellularRssi.setProgress(Math.max(0, prefs.getInt(Config.KEY_CELLULAR_RSSI_THRESHOLD, Config.DEF_CELLULAR_RSSI_THRESHOLD) - (-85)));
        sbManualProtect.setProgress(Math.max(0, prefs.getInt(Config.KEY_MANUAL_PROTECT_SEC, Config.DEF_MANUAL_PROTECT_SEC)));
        sbCooldown.setProgress(Math.max(0, prefs.getInt(Config.KEY_COOLDOWN_SEC, Config.DEF_COOLDOWN_SEC) - 5));
        sbScanInterval.setProgress(Math.max(0, prefs.getInt(Config.KEY_SCAN_INTERVAL_SEC, Config.DEF_SCAN_INTERVAL_SEC) - 5));
        etWhitelist.setText(prefs.getString(Config.KEY_WHITELIST, Config.DEF_WHITELIST));
    }

    private void addCurrentWifiToWhitelist() {
        String ssid = "";
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    ssid = Config.stripQuotes(info.getSSID());
                }
            }
        } catch (Throwable ignored) {}

        if (ssid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(ssid)) {
            Toast.makeText(this, "无法读取当前 Wi-Fi 名称，请确认已连接 Wi-Fi 或手动输入（Android 10+ 可能需要定位权限）", Toast.LENGTH_LONG).show();
            return;
        }

        String cur = etWhitelist.getText().toString().trim();
        java.util.Set<String> existing = Config.parseWhitelist(cur);
        if (existing.contains(ssid)) {
            Toast.makeText(this, "白名单已包含：" + ssid, Toast.LENGTH_SHORT).show();
            return;
        }
        if (cur.isEmpty()) {
            etWhitelist.setText(ssid);
        } else {
            etWhitelist.setText(cur + (cur.endsWith(",") ? "" : ",") + ssid);
        }
        Toast.makeText(this, "已添加：" + ssid + "（记得点击保存设置）", Toast.LENGTH_SHORT).show();
    }

    private void updateStatusText() {
        StringBuilder sb = new StringBuilder();
        if (remoteReady && xposedService != null) {
            sb.append("libxposed API ").append(xposedService.getApiVersion())
              .append("（").append(xposedService.getFrameworkName())
              .append(" ").append(xposedService.getFrameworkVersion())
              .append("）：已连接（修改即时热生效）");
        } else {
            sb.append("提示：请先在 LSPosed 管理器中启用本模块（作用域：系统框架），重启后即可连接 API 101 远程配置。");
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null && info.getNetworkId() != -1) {
                    sb.append("\n当前连接：").append(Config.stripQuotes(info.getSSID()))
                      .append("  ").append(info.getRssi()).append(" dBm  ")
                      .append(info.getFrequency()).append(" MHz  ")
                      .append(info.getLinkSpeed()).append(" Mbps");
                }
            }
        } catch (Throwable ignored) {}
        tvStatus.setText(sb.toString());
    }

    private void saveConfig() {
        SharedPreferences.Editor ed = prefs.edit();
        ed.putBoolean(Config.KEY_ENABLED, swEnabled.isChecked());
        ed.putBoolean(Config.KEY_FOLLOW_SYSTEM_SWITCH, swFollowSystem.isChecked());
        ed.putBoolean(Config.KEY_PROTECT_CALL_P2P, swProtectCallP2p.isChecked());
        ed.putBoolean(Config.KEY_PREFER_5G, swPrefer5g.isChecked());
        ed.putBoolean(Config.KEY_ENABLE_2G_FALLBACK, swEnable2gFallback.isChecked());
        ed.putBoolean(Config.KEY_ENABLE_CELLULAR_FALLBACK, swEnableCellularFallback.isChecked());
        ed.putBoolean(Config.KEY_IGNORE_CONNECT_CHOICE, swIgnoreChoice.isChecked());
        ed.putBoolean(Config.KEY_SCREEN_ON_ONLY, swScreenOnOnly.isChecked());
        ed.putBoolean(Config.KEY_DEBUG_LOG, swDebugLog.isChecked());
        ed.putInt(Config.KEY_RSSI5_TRIGGER, sbRssi5.getProgress() + (-85));
        ed.putInt(Config.KEY_RSSI5_FALLBACK_2G, sbRssi5Fallback2g.getProgress() + (-85));
        ed.putInt(Config.KEY_MIN_5G_TARGET_RSSI, sbMin5gTarget.getProgress() + (-80));
        ed.putInt(Config.KEY_RSSI2_TRIGGER, sbRssi2.getProgress() + (-88));
        ed.putInt(Config.KEY_MIN_2G_TARGET_RSSI, sbMin2gTarget.getProgress() + (-85));
        ed.putInt(Config.KEY_MIN_DELTA_DB, sbDelta.getProgress() + 3);
        ed.putInt(Config.KEY_CELLULAR_RSSI_THRESHOLD, sbCellularRssi.getProgress() + (-85));
        ed.putInt(Config.KEY_MANUAL_PROTECT_SEC, sbManualProtect.getProgress());
        ed.putInt(Config.KEY_COOLDOWN_SEC, sbCooldown.getProgress() + 5);
        ed.putInt(Config.KEY_SCAN_INTERVAL_SEC, sbScanInterval.getProgress() + 5);
        ed.putString(Config.KEY_WHITELIST, etWhitelist.getText().toString().trim());
        ed.apply();

        updateStatusText();
        Toast.makeText(this, remoteReady ? "已保存并即时同步至 system_server" : "已保存到本地（请先在 LSPosed 启用本模块并重启）", Toast.LENGTH_SHORT).show();
    }

    private void resetDefaults() {
        swEnabled.setChecked(Config.DEF_ENABLED);
        swFollowSystem.setChecked(Config.DEF_FOLLOW_SYSTEM_SWITCH);
        swProtectCallP2p.setChecked(Config.DEF_PROTECT_CALL_P2P);
        swPrefer5g.setChecked(Config.DEF_PREFER_5G);
        swEnable2gFallback.setChecked(Config.DEF_ENABLE_2G_FALLBACK);
        swEnableCellularFallback.setChecked(Config.DEF_ENABLE_CELLULAR_FALLBACK);
        swIgnoreChoice.setChecked(Config.DEF_IGNORE_CONNECT_CHOICE);
        swScreenOnOnly.setChecked(Config.DEF_SCREEN_ON_ONLY);
        swDebugLog.setChecked(Config.DEF_DEBUG_LOG);
        sbRssi5.setProgress(Config.DEF_RSSI5_TRIGGER - (-85));
        sbRssi5Fallback2g.setProgress(Config.DEF_RSSI5_FALLBACK_2G - (-85));
        sbMin5gTarget.setProgress(Config.DEF_MIN_5G_TARGET_RSSI - (-80));
        sbRssi2.setProgress(Config.DEF_RSSI2_TRIGGER - (-88));
        sbMin2gTarget.setProgress(Config.DEF_MIN_2G_TARGET_RSSI - (-85));
        sbDelta.setProgress(Config.DEF_MIN_DELTA_DB - 3);
        sbCellularRssi.setProgress(Config.DEF_CELLULAR_RSSI_THRESHOLD - (-85));
        sbManualProtect.setProgress(Config.DEF_MANUAL_PROTECT_SEC);
        sbCooldown.setProgress(Config.DEF_COOLDOWN_SEC - 5);
        sbScanInterval.setProgress(Config.DEF_SCAN_INTERVAL_SEC - 5);
        etWhitelist.setText(Config.DEF_WHITELIST);
        saveConfig();
    }

    private LinearLayout makeCard(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(12));
        parent.addView(card, lp);
        return card;
    }

    private void addSectionTitle(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setTextColor(Color.parseColor("#111827"));
        tv.setPadding(0, 0, 0, dp(8));
        parent.addView(tv);
    }

    private Switch addSwitch(LinearLayout parent, String title, String desc, boolean checked) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, dp(6));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTextColor(Color.parseColor("#111827"));
        texts.addView(t);

        TextView d = new TextView(this);
        d.setText(desc);
        d.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        d.setTextColor(Color.parseColor("#6B7280"));
        texts.addView(d);

        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(this);
        sw.setChecked(checked);
        row.addView(sw);

        parent.addView(row);
        return sw;
    }

    private SeekBar addSlider(LinearLayout parent, String label, int min, int max, int val, String unit, String desc) {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setPadding(0, dp(8), 0, 0);

        TextView tvLabel = new TextView(this);
        tvLabel.setText(label);
        tvLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvLabel.setTextColor(Color.parseColor("#111827"));
        top.addView(tvLabel, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvVal = new TextView(this);
        tvVal.setText(val + unit);
        tvVal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvVal.setTypeface(null, Typeface.BOLD);
        tvVal.setTextColor(Color.parseColor("#2563EB"));
        top.addView(tvVal);
        parent.addView(top);

        TextView tvDesc = new TextView(this);
        tvDesc.setText(desc);
        tvDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvDesc.setTextColor(Color.parseColor("#6B7280"));
        parent.addView(tvDesc);

        SeekBar sb = new SeekBar(this);
        sb.setMax(max - min);
        sb.setProgress(Math.max(0, Math.min(max - min, val - min)));
        sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                tvVal.setText((progress + min) + unit);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        parent.addView(sb);
        return sb;
    }

    private Button makeSmallButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTextColor(Color.parseColor("#374151"));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#E5E7EB"));
        bg.setCornerRadius(dp(8));
        b.setBackground(bg);
        return b;
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }
}
