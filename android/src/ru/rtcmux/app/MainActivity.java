package ru.rtcmux.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import ru.rtcmux.app.core.LogBus;
import ru.rtcmux.app.core.TunnelEngine;

public final class MainActivity extends Activity implements LogBus.Listener {
    private static final int REQ_VPN = 42;
    private static final int REQ_NOTIF = 43;

    private static final int C_BG = 0xFF000000;
    private static final int C_SURFACE = 0xFF0A0A0A;
    private static final int C_TERM = 0xFF050505;
    private static final int C_BORDER = 0xFF1E1E1E;
    private static final int C_BORDER_HI = 0xFF444444;
    private static final int C_HAIRLINE = 0xFF171717;
    private static final int C_WHITE = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFF888888;
    private static final int C_DIM = 0xFF4A4A4A;

    private static final int[] LANE_OPTIONS = {2, 4, 6, 8};
    private static final int[] MTU_OPTIONS = {1280, 1400, 1500};
    private static final String[] DNS_KEYS = {
            ProfileStore.DNS_CF,
            ProfileStore.DNS_GOOGLE,
            ProfileStore.DNS_ADGUARD,
            ProfileStore.DNS_QUAD9,
            ProfileStore.DNS_CUSTOM
    };
    private static final String[] DNS_LABELS = {
            "CF", "Google", "AdGuard", "Quad9", "Custom"
    };

    private static final class AppItem {
        final String pkg;
        final String label;

        AppItem(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }
    }

    private ProfileStore store;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private PowerButtonView powerBtn;
    private GearIconView gearBtn;
    private TextView dialCaption;
    private TextView configBadge;
    private TextView btnModeVpn;
    private TextView btnModeSocks;
    private TextView btnLogToggle;

    private TextView metricDown;
    private TextView metricUp;
    private TextView metricRtt;

    private LinearLayout profileChips;
    private LinearLayout logDrawer;
    private TextView logView;
    private ScrollView logScroll;
    private boolean logsVisible = false;

    private FrameLayout settingsOverlay;
    private View settingsBackdrop;
    private LinearLayout settingsSheet;
    private boolean settingsVisible = false;
    private boolean settingsClosing = false;
    private boolean settingsDirty = false;
    private boolean showDnsSection = false;
    private boolean showAdvancedSection = false;

    private final TextView[] dnsPresetBtns = new TextView[DNS_KEYS.length];
    private TextView dnsSummaryText;
    private TextView dnsChevron;
    private LinearLayout dnsExpandBox;
    private LinearLayout customDnsBox;
    private EditText inputDnsV4Primary;
    private EditText inputDnsV4Secondary;
    private EditText inputDnsV6;

    private final TextView[] laneBtns = new TextView[LANE_OPTIONS.length];
    private final TextView[] mtuBtns = new TextView[MTU_OPTIONS.length];
    private MinimalSwitchView switchQuic;
    private MinimalSwitchView switchIpv6;
    private TextView bypassSummaryText;
    private TextView advancedTitleText;
    private TextView advancedSummaryText;
    private TextView advancedChevron;
    private LinearLayout advancedExpandBox;
    private EditText inputSocksPort;
    private TextView btnResetSettings;

    private long prevRx = 0;
    private long prevTx = 0;
    private long prevTickMs = 0;

    private final Runnable uiTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            ui.postDelayed(this, 450L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        store = new ProfileStore(this);

        Window w = getWindow();
        w.setStatusBarColor(C_BG);
        w.setNavigationBarColor(C_BG);

        setContentView(buildUi());
        handleIncomingIntent(getIntent());
        renderProfiles();
        reloadLogs();
        refreshModeButtons();
        refreshSettingsViews();
        refreshConfigBadge();
        refreshStatus();

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        LogBus.addListener(this);
        reloadLogs();
        ui.post(uiTicker);
    }

    @Override
    protected void onPause() {
        LogBus.removeListener(this);
        ui.removeCallbacks(uiTicker);
        super.onPause();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (settingsVisible) {
            closeSettings();
            return;
        }
        if (logsVisible) {
            toggleLogs();
            return;
        }
        super.onBackPressed();
    }

    @Override
    public void onLogLine(String line) {
        ui.post(() -> {
            appendStyledLog(line);
            if (logsVisible) {
                logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data != null && "rtcmux".equalsIgnoreCase(data.getScheme())) {
            tryImportLink(data.toString());
        }
    }

    private View buildUi() {
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(C_BG);

        frame.addView(buildMainView(), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        settingsOverlay = buildSettingsOverlay();
        settingsOverlay.setVisibility(View.GONE);
        frame.addView(settingsOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        return frame;
    }

    private View buildMainView() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(18), dp(16), dp(18), dp(22));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView brand = new TextView(this);
        brand.setText("RTCMUX");
        brand.setTextColor(C_WHITE);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        brand.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        brand.setLetterSpacing(0.24f);
        top.addView(brand, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout modePill = new LinearLayout(this);
        modePill.setOrientation(LinearLayout.HORIZONTAL);
        modePill.setPadding(dp(3), dp(3), dp(3), dp(3));
        modePill.setBackground(pillBg(C_SURFACE, C_BORDER, 22));

        btnModeVpn = makeSegmentBtn("VPN", v -> setMode(true));
        btnModeSocks = makeSegmentBtn("SOCKS", v -> setMode(false));
        modePill.addView(btnModeVpn);
        modePill.addView(btnModeSocks);
        top.addView(modePill);

        btnLogToggle = makeIconBtn("LOG", v -> toggleLogs());
        btnLogToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        LinearLayout.LayoutParams logBtnLp = new LinearLayout.LayoutParams(dp(44), dp(34));
        logBtnLp.leftMargin = dp(8);
        top.addView(btnLogToggle, logBtnLp);

        gearBtn = new GearIconView(this);
        gearBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            openSettings();
        });
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(dp(34), dp(34));
        gearLp.leftMargin = dp(8);
        top.addView(gearBtn, gearLp);

        root.addView(top, lpMatchWrap(0, 0, 0, dp(8)));

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);

        powerBtn = new PowerButtonView(this);
        powerBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            onPowerToggle();
        });
        center.addView(powerBtn, new LinearLayout.LayoutParams(dp(214), dp(214)));

        dialCaption = new TextView(this);
        dialCaption.setText("");
        dialCaption.setTextColor(C_MUTED);
        dialCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        dialCaption.setTypeface(Typeface.MONOSPACE);
        dialCaption.setLetterSpacing(0.12f);
        dialCaption.setSingleLine(true);
        dialCaption.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        capLp.topMargin = dp(18);
        center.addView(dialCaption, capLp);

        configBadge = new TextView(this);
        configBadge.setTextColor(C_MUTED);
        configBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        configBadge.setTypeface(Typeface.MONOSPACE);
        configBadge.setLetterSpacing(0.06f);
        configBadge.setSingleLine(true);
        configBadge.setEllipsize(TextUtils.TruncateAt.END);
        configBadge.setPadding(dp(12), dp(5), dp(12), dp(5));
        configBadge.setBackground(pillBg(C_TERM, C_HAIRLINE, 14));
        configBadge.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            openSettings();
        });
        LinearLayout.LayoutParams cfgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cfgLp.topMargin = dp(10);
        center.addView(configBadge, cfgLp);

        root.addView(center, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(6), dp(12), dp(6), dp(12));
        bar.setBackground(pillBg(C_SURFACE, C_BORDER, 16));

        metricDown = addMetricCell(bar, "DL --");
        bar.addView(makeDivider());
        metricUp = addMetricCell(bar, "UL --");
        bar.addView(makeDivider());
        metricRtt = addMetricCell(bar, "-- ms");

        root.addView(bar, lpMatchWrap(0, 0, 0, dp(12)));

        LinearLayout profRow = new LinearLayout(this);
        profRow.setOrientation(LinearLayout.HORIZONTAL);
        profRow.setGravity(Gravity.CENTER_VERTICAL);

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        profileChips = new LinearLayout(this);
        profileChips.setOrientation(LinearLayout.HORIZONTAL);
        profileChips.setGravity(Gravity.CENTER_VERTICAL);
        chipScroll.addView(profileChips);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        profRow.addView(chipScroll, scrollLp);

        TextView btnQuickAdd = makeIconBtn("+", v -> onQuickAdd());
        btnQuickAdd.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        btnQuickAdd.setOnLongClickListener(v -> {
            showAddLinkDialog();
            return true;
        });
        LinearLayout.LayoutParams plusLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        plusLp.leftMargin = dp(8);
        profRow.addView(btnQuickAdd, plusLp);

        root.addView(profRow, lpMatchWrap(0, 0, 0, 0));

        logDrawer = new LinearLayout(this);
        logDrawer.setOrientation(LinearLayout.VERTICAL);
        logDrawer.setVisibility(View.GONE);
        logDrawer.setPadding(dp(12), dp(10), dp(12), dp(10));
        logDrawer.setBackground(pillBg(C_TERM, C_BORDER, 14));

        LinearLayout logBar = new LinearLayout(this);
        logBar.setOrientation(LinearLayout.HORIZONTAL);
        logBar.setGravity(Gravity.CENTER_VERTICAL);

        TextView logBadge = new TextView(this);
        logBadge.setText("LOGS");
        logBadge.setTextColor(C_MUTED);
        logBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        logBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        logBar.addView(logBadge, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnCopy = makeMiniBtn("COPY", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("rtcmux", LogBus.allText()));
                toast("Copied");
            }
        });
        logBar.addView(btnCopy);

        TextView btnClear = makeMiniBtn("CLEAR", v -> {
            LogBus.clear();
            logView.setText("");
        });
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clrLp.leftMargin = dp(6);
        logBar.addView(btnClear, clrLp);

        logDrawer.addView(logBar, lpMatchWrap(0, 0, 0, dp(6)));

        logScroll = new ScrollView(this);
        logScroll.setBackgroundColor(C_TERM);
        logView = new TextView(this);
        logView.setTextColor(0xFFD0D0D0);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(dp(2), 1.0f);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        logDrawer.addView(logScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(165)));

        root.addView(logDrawer, lpMatchWrap(0, dp(12), 0, 0));

        return root;
    }

    private FrameLayout buildSettingsOverlay() {
        FrameLayout root = new FrameLayout(this);
        root.setClickable(true);
        root.setFocusable(true);

        settingsBackdrop = new View(this);
        settingsBackdrop.setBackgroundColor(0xAD000000);
        settingsBackdrop.setOnClickListener(v -> {
            View focus = getCurrentFocus();
            if (focus instanceof EditText) {
                hideKeyboard();
            } else {
                closeSettings();
            }
        });
        root.addView(settingsBackdrop, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        settingsSheet = new LinearLayout(this);
        settingsSheet.setOrientation(LinearLayout.VERTICAL);
        settingsSheet.setClickable(true);
        settingsSheet.setFocusable(true);
        settingsSheet.setPadding(dp(20), 0, dp(20), 0);
        settingsSheet.setBackground(pillBg(0xFF0C0C0C, 0x17FFFFFF, 26));

        LinearLayout dragHeader = new LinearLayout(this);
        dragHeader.setOrientation(LinearLayout.VERTICAL);

        View grabber = new View(this);
        GradientDrawable grabBg = new GradientDrawable();
        grabBg.setColor(0x2EFFFFFF);
        grabBg.setCornerRadius(dp(2));
        grabber.setBackground(grabBg);
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(dp(34), dp(3.5f));
        grabLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabLp.topMargin = dp(10);
        grabLp.bottomMargin = dp(12);
        dragHeader.addView(grabber, grabLp);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("SETTINGS");
        title.setTextColor(C_MUTED);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.22f);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView btnClose = new TextView(this);
        btnClose.setText("\u00D7");
        btnClose.setTextColor(C_MUTED);
        btnClose.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        btnClose.setGravity(Gravity.CENTER);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setShape(GradientDrawable.OVAL);
        closeBg.setColor(0x10FFFFFF);
        btnClose.setBackground(closeBg);
        btnClose.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            closeSettings();
        });
        header.addView(btnClose, new LinearLayout.LayoutParams(dp(28), dp(28)));

        dragHeader.addView(header, lpMatchWrap(0, 0, 0, dp(10)));
        attachSheetDragDismiss(dragHeader);
        settingsSheet.addView(dragHeader, lpMatchWrap(0, 0, 0, 0));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        // --- DNS collapsible row ---
        LinearLayout dnsRow = new LinearLayout(this);
        dnsRow.setOrientation(LinearLayout.HORIZONTAL);
        dnsRow.setGravity(Gravity.CENTER_VERTICAL);
        dnsRow.setMinimumHeight(dp(48));

        TextView dnsTitle = new TextView(this);
        dnsTitle.setText("DNS");
        dnsTitle.setTextColor(C_WHITE);
        dnsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        dnsTitle.setTypeface(Typeface.SANS_SERIF);
        dnsRow.addView(dnsTitle, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        dnsSummaryText = new TextView(this);
        dnsSummaryText.setTextColor(C_MUTED);
        dnsSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        dnsSummaryText.setTypeface(Typeface.MONOSPACE);
        dnsSummaryText.setSingleLine(true);
        dnsSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams dnsSumLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dnsSumLp.rightMargin = dp(8);
        dnsRow.addView(dnsSummaryText, dnsSumLp);

        dnsChevron = makeChevron();
        dnsRow.addView(dnsChevron);
        dnsRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            showDnsSection = !showDnsSection;
            refreshExpandSections();
        });
        content.addView(dnsRow, lpMatchWrap(0, 0, 0, 0));

        dnsExpandBox = new LinearLayout(this);
        dnsExpandBox.setOrientation(LinearLayout.VERTICAL);
        dnsExpandBox.setVisibility(View.GONE);
        dnsExpandBox.setPadding(0, dp(2), 0, dp(10));

        HorizontalScrollView dnsPresetScroll = new HorizontalScrollView(this);
        dnsPresetScroll.setHorizontalScrollBarEnabled(false);
        dnsPresetScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout dnsPresetRow = new LinearLayout(this);
        dnsPresetRow.setOrientation(LinearLayout.HORIZONTAL);
        dnsPresetRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < DNS_KEYS.length; i++) {
            final String key = DNS_KEYS[i];
            TextView b = makeMinimalChipBtn(DNS_LABELS[i], v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                onSelectDnsPreset(key);
            });
            dnsPresetBtns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(28));
            if (i > 0) lp.leftMargin = dp(6);
            dnsPresetRow.addView(b, lp);
        }
        dnsPresetScroll.addView(dnsPresetRow);
        dnsExpandBox.addView(dnsPresetScroll, lpMatchWrap(0, 0, 0, 0));

        customDnsBox = new LinearLayout(this);
        customDnsBox.setOrientation(LinearLayout.VERTICAL);
        customDnsBox.setVisibility(View.GONE);
        customDnsBox.setPadding(0, dp(8), 0, 0);

        inputDnsV4Primary = addMinimalInlineInput(customDnsBox, "IPv4 primary", "1.1.1.1",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        inputDnsV4Secondary = addMinimalInlineInput(customDnsBox, "IPv4 secondary", "1.0.0.1",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        inputDnsV6 = addMinimalInlineInput(customDnsBox, "IPv6", "2606:4700:4700::1111",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        dnsExpandBox.addView(customDnsBox, lpMatchWrap(0, 0, 0, 0));
        content.addView(dnsExpandBox, lpMatchWrap(0, 0, 0, 0));

        content.addView(makeSheetDivider());

        // --- Lanes row ---
        LinearLayout laneRow = new LinearLayout(this);
        laneRow.setOrientation(LinearLayout.HORIZONTAL);
        laneRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < LANE_OPTIONS.length; i++) {
            final int val = LANE_OPTIONS[i];
            TextView b = new TextView(this);
            b.setText(String.valueOf(val));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            b.setTypeface(Typeface.MONOSPACE);
            b.setGravity(Gravity.CENTER);
            b.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                onSelectLanes(val);
            });
            laneBtns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(30), dp(26));
            if (i > 0) lp.leftMargin = dp(4);
            laneRow.addView(b, lp);
        }
        content.addView(makeMinimalRow("Lanes", laneRow, 48, true));

        content.addView(makeSheetDivider());

        // --- Bypass apps row ---
        LinearLayout bypassCtrl = new LinearLayout(this);
        bypassCtrl.setOrientation(LinearLayout.HORIZONTAL);
        bypassCtrl.setGravity(Gravity.CENTER_VERTICAL);

        bypassSummaryText = new TextView(this);
        bypassSummaryText.setTextColor(C_MUTED);
        bypassSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        bypassSummaryText.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams bpSumLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bpSumLp.rightMargin = dp(8);
        bypassCtrl.addView(bypassSummaryText, bpSumLp);
        bypassCtrl.addView(makeChevron());

        LinearLayout bypassRow = makeMinimalRow("Bypass apps", bypassCtrl, 48, true);
        bypassRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            showBypassAppsDialog();
        });
        content.addView(bypassRow);

        content.addView(makeSheetDivider());

        // --- Advanced disclosure row ---
        LinearLayout advRow = new LinearLayout(this);
        advRow.setOrientation(LinearLayout.HORIZONTAL);
        advRow.setGravity(Gravity.CENTER_VERTICAL);
        advRow.setMinimumHeight(dp(44));

        advancedTitleText = new TextView(this);
        advancedTitleText.setText("Advanced");
        advancedTitleText.setTextColor(C_MUTED);
        advancedTitleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        advancedTitleText.setTypeface(Typeface.SANS_SERIF);
        advRow.addView(advancedTitleText, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        advancedSummaryText = new TextView(this);
        advancedSummaryText.setTextColor(C_DIM);
        advancedSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        advancedSummaryText.setTypeface(Typeface.MONOSPACE);
        advancedSummaryText.setSingleLine(true);
        advancedSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams advSumLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        advSumLp.rightMargin = dp(8);
        advRow.addView(advancedSummaryText, advSumLp);

        advancedChevron = makeChevron();
        advRow.addView(advancedChevron);
        advRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            showAdvancedSection = !showAdvancedSection;
            refreshExpandSections();
        });
        content.addView(advRow, lpMatchWrap(0, 0, 0, 0));

        advancedExpandBox = new LinearLayout(this);
        advancedExpandBox.setOrientation(LinearLayout.VERTICAL);
        advancedExpandBox.setVisibility(View.GONE);
        advancedExpandBox.setPadding(0, 0, 0, dp(4));

        // Port (inline underlined)
        inputSocksPort = makeMinimalPortInput();
        LinearLayout portRow = makeMinimalRow("Port", inputSocksPort, 42, false);
        portRow.setOnClickListener(v -> {
            inputSocksPort.requestFocus();
            inputSocksPort.setSelection(inputSocksPort.getText().length());
            showKeyboard(inputSocksPort);
        });
        advancedExpandBox.addView(portRow);

        // MTU (inline selector)
        LinearLayout mtuRow = new LinearLayout(this);
        mtuRow.setOrientation(LinearLayout.HORIZONTAL);
        mtuRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < MTU_OPTIONS.length; i++) {
            final int val = MTU_OPTIONS[i];
            TextView b = new TextView(this);
            b.setText(String.valueOf(val));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            b.setTypeface(Typeface.MONOSPACE);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(8), 0, dp(8), 0);
            b.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                onSelectMtu(val);
            });
            mtuBtns[i] = b;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(25));
            if (i > 0) lp.leftMargin = dp(4);
            mtuRow.addView(b, lp);
        }
        advancedExpandBox.addView(makeMinimalRow("MTU", mtuRow, 42, false));

        // IPv6 switch
        switchIpv6 = new MinimalSwitchView(this);
        LinearLayout ipv6Row = makeMinimalRow("IPv6", switchIpv6, 40, false);
        ipv6Row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            onToggleIpv6();
        });
        advancedExpandBox.addView(ipv6Row);

        // QUIC switch
        switchQuic = new MinimalSwitchView(this);
        LinearLayout quicRow = makeMinimalRow("QUIC", switchQuic, 40, false);
        quicRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            onToggleQuic();
        });
        advancedExpandBox.addView(quicRow);

        content.addView(advancedExpandBox, lpMatchWrap(0, 0, 0, 0));

        // --- Quiet footer ---
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);

        TextView ver = new TextView(this);
        ver.setText("v" + getAppVersionName());
        ver.setTextColor(C_DIM);
        ver.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        ver.setTypeface(Typeface.MONOSPACE);
        footer.addView(ver, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnResetSettings = new TextView(this);
        btnResetSettings.setText("Reset");
        btnResetSettings.setTextColor(C_DIM);
        btnResetSettings.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        btnResetSettings.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        btnResetSettings.setPadding(dp(12), dp(6), 0, dp(6));
        btnResetSettings.setOnClickListener(v -> {
            if (!hasCustomSettings()) return;
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            onResetDefaults();
        });
        footer.addView(btnResetSettings);

        content.addView(footer, lpMatchWrap(0, dp(10), 0, dp(12)));

        scroll.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        settingsSheet.addView(scroll, lpMatchWrap(0, 0, 0, 0));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheetLp.leftMargin = dp(12);
        sheetLp.rightMargin = dp(12);
        sheetLp.bottomMargin = dp(10);
        sheetLp.topMargin = dp(48);
        root.addView(settingsSheet, sheetLp);

        return root;
    }

    private void attachSheetDragDismiss(View handle) {
        final float[] downY = new float[1];
        final boolean[] dragging = new boolean[1];
        handle.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downY[0] = ev.getRawY();
                    dragging[0] = false;
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dy = ev.getRawY() - downY[0];
                    if (dy > dp(8)) {
                        dragging[0] = true;
                    }
                    if (dragging[0]) {
                        float clamped = Math.max(0f, dy);
                        settingsSheet.setTranslationY(clamped);
                        float fade = Math.max(0.25f, 1f - clamped / (dp(320) * 1f));
                        settingsBackdrop.setAlpha(fade);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (dragging[0]) {
                        float dy = ev.getRawY() - downY[0];
                        if (dy > dp(64)) {
                            closeSettings();
                        } else {
                            settingsSheet.animate().translationY(0f).setDuration(200)
                                    .setInterpolator(new DecelerateInterpolator()).start();
                            settingsBackdrop.animate().alpha(1f).setDuration(200).start();
                        }
                        dragging[0] = false;
                        return true;
                    }
                    return false;
                }
                default:
                    return false;
            }
        });
    }

    private LinearLayout makeMinimalRow(String title, View control, int heightDp, boolean primary) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(heightDp));

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(primary ? C_WHITE : C_MUTED);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, primary ? 14f : 13f);
        t.setTypeface(Typeface.SANS_SERIF);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.rightMargin = dp(8);
        row.addView(t, labelLp);
        row.addView(control);
        return row;
    }

    private EditText makeMinimalPortInput() {
        EditText et = new EditText(this);
        et.setHint("1080");
        et.setHintTextColor(C_DIM);
        et.setTextColor(C_WHITE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        et.setTypeface(Typeface.MONOSPACE);
        et.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setPadding(dp(4), dp(4), dp(2), dp(5));
        et.setBackground(underlineBg(0x24FFFFFF, 0.7f));
        et.setOnFocusChangeListener((v, hasFocus) ->
                et.setBackground(underlineBg(hasFocus ? C_WHITE : 0x24FFFFFF, hasFocus ? 1.0f : 0.7f)));
        et.setLayoutParams(new LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT));
        return et;
    }

    private EditText addMinimalInlineInput(LinearLayout parent, String label, String hint, int inputType) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(38));

        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(C_DIM);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        lbl.setTypeface(Typeface.SANS_SERIF);
        row.addView(lbl, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(C_DIM);
        et.setTextColor(C_WHITE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        et.setTypeface(Typeface.MONOSPACE);
        et.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setPadding(dp(4), dp(4), dp(2), dp(5));
        et.setBackground(underlineBg(0x24FFFFFF, 0.7f));
        et.setOnFocusChangeListener((v, hasFocus) ->
                et.setBackground(underlineBg(hasFocus ? C_WHITE : 0x24FFFFFF, hasFocus ? 1.0f : 0.7f)));
        row.addView(et, new LinearLayout.LayoutParams(dp(168), LinearLayout.LayoutParams.WRAP_CONTENT));

        parent.addView(row, lpMatchWrap(0, 0, 0, 0));
        return et;
    }

    private TextView makeMinimalChipBtn(String text, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setPadding(dp(11), 0, dp(11), 0);
        tv.setOnClickListener(click);
        return tv;
    }

    private TextView makeChevron() {
        TextView tv = new TextView(this);
        tv.setText("\u203A");
        tv.setTextColor(C_DIM);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f);
        tv.setGravity(Gravity.CENTER);
        tv.setLayoutParams(new LinearLayout.LayoutParams(dp(16), dp(20)));
        return tv;
    }

    private View makeSheetDivider() {
        View v = new View(this);
        v.setBackgroundColor(0x12FFFFFF);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.6f))));
        return v;
    }

    private android.graphics.drawable.Drawable underlineBg(final int color, final float heightDp) {
        final Paint p = new Paint();
        p.setColor(color);
        final float h = dp(heightDp);
        return new android.graphics.drawable.Drawable() {
            @Override
            public void draw(Canvas canvas) {
                android.graphics.Rect b = getBounds();
                canvas.drawRect(b.left, b.bottom - h, b.right, b.bottom, p);
            }

            @Override
            public void setAlpha(int alpha) {
                p.setAlpha(alpha);
            }

            @Override
            public void setColorFilter(android.graphics.ColorFilter colorFilter) {
                p.setColorFilter(colorFilter);
            }

            @Override
            @SuppressWarnings("deprecation")
            public int getOpacity() {
                return android.graphics.PixelFormat.TRANSLUCENT;
            }
        };
    }

    private void openSettings() {
        if (settingsVisible) return;
        settingsVisible = true;
        settingsClosing = false;
        settingsDirty = false;
        showDnsSection = false;
        showAdvancedSection = false;
        refreshSettingsViews(false);
        refreshExpandSections();
        gearBtn.setActive(true);

        settingsOverlay.setVisibility(View.VISIBLE);
        settingsBackdrop.setAlpha(0f);
        settingsSheet.setAlpha(0f);
        settingsSheet.setTranslationY(dp(360));
        settingsBackdrop.animate().alpha(1f).setDuration(200).start();
        settingsSheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(260)
                .setInterpolator(new DecelerateInterpolator(2.2f))
                .start();
    }

    private void closeSettings() {
        if (!settingsVisible || settingsClosing) return;

        if (!commitTextSettings()) {
            settingsSheet.animate().translationY(0f).setDuration(180)
                    .setInterpolator(new DecelerateInterpolator()).start();
            settingsBackdrop.animate().alpha(1f).setDuration(180).start();
            return;
        }

        settingsClosing = true;
        hideKeyboard();
        settingsVisible = false;
        gearBtn.setActive(false);
        refreshConfigBadge();

        final boolean apply = settingsDirty;
        settingsDirty = false;

        settingsBackdrop.animate().alpha(0f).setDuration(160).start();
        settingsSheet.animate()
                .translationY(dp(360))
                .alpha(0f)
                .setDuration(170)
                .setInterpolator(new DecelerateInterpolator(1.4f))
                .withEndAction(() -> {
                    settingsClosing = false;
                    if (!settingsVisible) {
                        settingsOverlay.setVisibility(View.GONE);
                    }
                    if (apply && RtcmuxVpnService.getState() != RtcmuxVpnService.State.OFFLINE) {
                        restartIfActive();
                        toast("Applied");
                    }
                })
                .start();
    }

    private boolean commitTextSettings() {
        if (ProfileStore.DNS_CUSTOM.equals(store.getDnsPreset())) {
            String d1 = inputDnsV4Primary.getText().toString().trim();
            String d2 = inputDnsV4Secondary.getText().toString().trim();
            String d6 = inputDnsV6.getText().toString().trim();
            if (!isValidIpv4(d1)) {
                toast("Invalid IPv4 primary DNS");
                return false;
            }
            if (!d2.isEmpty() && !isValidIpv4(d2)) {
                toast("Invalid IPv4 secondary DNS");
                return false;
            }
            if (!d6.isEmpty() && !isValidIpv6(d6)) {
                toast("Invalid IPv6 DNS");
                return false;
            }
            if (!d1.equals(store.getCustomDnsV4Primary())
                    || !d2.equals(store.getCustomDnsV4Secondary())
                    || !d6.equals(store.getCustomDnsV6())) {
                store.setCustomDns(d1, d2, d6);
                settingsDirty = true;
            }
        }

        String portStr = inputSocksPort.getText().toString().trim();
        if (portStr.isEmpty()) {
            inputSocksPort.setText(String.valueOf(store.getSocksPort()));
            return true;
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            toast("Port 1024-65535");
            return false;
        }
        if (port < 1024 || port > 65535) {
            toast("Port 1024-65535");
            return false;
        }
        if (port != store.getSocksPort()) {
            store.setSocksPort(port);
            settingsDirty = true;
        }
        return true;
    }

    private void onSelectDnsPreset(String preset) {
        if (preset.equals(store.getDnsPreset())) return;
        store.setDnsPreset(preset);
        settingsDirty = true;
        refreshSettingsViews(true);
    }

    private void onSelectLanes(int lanes) {
        if (store.getLaneCount() == lanes) return;
        store.setLaneCount(lanes);
        settingsDirty = true;
        refreshSettingsViews(true);
    }

    private void onSelectMtu(int mtu) {
        if (store.getMtu() == mtu) return;
        store.setMtu(mtu);
        settingsDirty = true;
        refreshSettingsViews(true);
    }

    private void onToggleQuic() {
        store.setQuicEnabled(!store.isQuicEnabled());
        settingsDirty = true;
        refreshSettingsViews(true);
    }

    private void onToggleIpv6() {
        store.setIpv6Enabled(!store.isIpv6Enabled());
        settingsDirty = true;
        refreshSettingsViews(true);
    }

    private void onResetDefaults() {
        hideKeyboard();
        store.resetSettings();
        settingsDirty = true;
        refreshSettingsViews(true);
        toast("Defaults restored");
    }

    private boolean hasCustomSettings() {
        return store.getLaneCount() != 6
                || store.isQuicEnabled()
                || !store.isIpv6Enabled()
                || store.getMtu() != 1500
                || store.getSocksPort() != 1080
                || !ProfileStore.DNS_CF.equals(store.getDnsPreset())
                || !store.getBypassApps().isEmpty();
    }

    private void refreshExpandSections() {
        dnsExpandBox.setVisibility(showDnsSection ? View.VISIBLE : View.GONE);
        dnsChevron.animate().rotation(showDnsSection ? 90f : 0f).setDuration(160).start();

        advancedExpandBox.setVisibility(showAdvancedSection ? View.VISIBLE : View.GONE);
        advancedTitleText.setTextColor(showAdvancedSection ? C_WHITE : C_MUTED);
        advancedSummaryText.setVisibility(showAdvancedSection ? View.GONE : View.VISIBLE);
        advancedChevron.animate().rotation(showAdvancedSection ? 90f : 0f).setDuration(160).start();
    }

    private void refreshSettingsViews() {
        refreshSettingsViews(false);
    }

    private void refreshSettingsViews(boolean animate) {
        String preset = store.getDnsPreset();
        String presetLabel = "CF";
        for (int i = 0; i < DNS_KEYS.length; i++) {
            boolean active = DNS_KEYS[i].equals(preset);
            if (active) presetLabel = DNS_LABELS[i];
            dnsPresetBtns[i].setTextColor(active ? C_BG : C_MUTED);
            dnsPresetBtns[i].setTypeface(Typeface.MONOSPACE, active ? Typeface.BOLD : Typeface.NORMAL);
            dnsPresetBtns[i].setBackground(active
                    ? pillBg(C_WHITE, C_WHITE, 14)
                    : pillBg(0x0DFFFFFF, 0x17FFFFFF, 14));
        }

        boolean isCustom = ProfileStore.DNS_CUSTOM.equals(preset);
        customDnsBox.setVisibility(isCustom ? View.VISIBLE : View.GONE);
        if (isCustom) {
            if (!inputDnsV4Primary.hasFocus()) {
                inputDnsV4Primary.setText(store.getCustomDnsV4Primary());
            }
            if (!inputDnsV4Secondary.hasFocus()) {
                inputDnsV4Secondary.setText(store.getCustomDnsV4Secondary());
            }
            if (!inputDnsV6.hasFocus()) {
                inputDnsV6.setText(store.getCustomDnsV6());
            }
        }
        dnsSummaryText.setText(presetLabel + " \u00B7 " + store.getEffectiveDnsV4Primary());

        int curLanes = store.getLaneCount();
        for (int i = 0; i < LANE_OPTIONS.length; i++) {
            boolean active = (LANE_OPTIONS[i] == curLanes);
            laneBtns[i].setTextColor(active ? C_BG : C_MUTED);
            laneBtns[i].setTypeface(Typeface.MONOSPACE, active ? Typeface.BOLD : Typeface.NORMAL);
            laneBtns[i].setBackground(active ? pillBg(C_WHITE, C_WHITE, 13) : null);
        }

        int curMtu = store.getMtu();
        for (int i = 0; i < MTU_OPTIONS.length; i++) {
            boolean active = (MTU_OPTIONS[i] == curMtu);
            mtuBtns[i].setTextColor(active ? C_BG : C_MUTED);
            mtuBtns[i].setTypeface(Typeface.MONOSPACE, active ? Typeface.BOLD : Typeface.NORMAL);
            mtuBtns[i].setBackground(active ? pillBg(C_WHITE, C_WHITE, 12) : null);
        }

        switchQuic.setChecked(store.isQuicEnabled(), animate);
        switchIpv6.setChecked(store.isIpv6Enabled(), animate);

        int bypassCount = store.getBypassApps().size();
        bypassSummaryText.setText(bypassCount == 0 ? "None" : String.valueOf(bypassCount));
        bypassSummaryText.setTextColor(bypassCount > 0 ? C_WHITE : C_MUTED);

        if (!inputSocksPort.hasFocus()) {
            inputSocksPort.setText(String.valueOf(store.getSocksPort()));
        }

        StringBuilder adv = new StringBuilder();
        adv.append(":").append(store.getSocksPort()).append(" \u00B7 ").append(curMtu);
        if (store.isIpv6Enabled()) adv.append(" \u00B7 IPv6");
        if (store.isQuicEnabled()) adv.append(" \u00B7 QUIC");
        advancedSummaryText.setText(adv.toString());

        boolean custom = hasCustomSettings();
        btnResetSettings.setTextColor(custom ? C_MUTED : C_DIM);
        btnResetSettings.setEnabled(custom);
    }

    private void refreshConfigBadge() {
        StringBuilder sb = new StringBuilder();
        sb.append(store.getLaneCount()).append("L");
        if (store.isVpnMode()) {
            sb.append(" \u00B7 ").append(store.getEffectiveDnsV4Primary());
            if (store.isIpv6Enabled()) {
                sb.append(" \u00B7 V6");
            }
            int exc = store.getBypassApps().size();
            if (exc > 0) {
                sb.append(" \u00B7 ").append(exc).append(" EXC");
            }
        } else {
            sb.append(" \u00B7 127.0.0.1:").append(store.getSocksPort());
        }
        if (store.isQuicEnabled()) {
            sb.append(" \u00B7 QUIC");
        }
        configBadge.setText(sb.toString());
    }

    private void showBypassAppsDialog() {
        final Set<String> selected = new HashSet<>(store.getBypassApps());
        final List<AppItem> allApps = new ArrayList<>();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(16), dp(16), dp(14));
        box.setBackground(pillBg(C_TERM, C_BORDER_HI, 18));

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("BYPASS APPS");
        title.setTextColor(C_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.16f);
        hdr.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView selBadge = new TextView(this);
        selBadge.setTextColor(C_MUTED);
        selBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        selBadge.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        selBadge.setText(selected.size() + " SEL");
        hdr.addView(selBadge);

        TextView clearBtn = makeMiniBtn("CLEAR", null);
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clrLp.leftMargin = dp(8);
        hdr.addView(clearBtn, clrLp);

        box.addView(hdr, lpMatchWrap(0, 0, 0, dp(10)));

        EditText search = new EditText(this);
        search.setHint("SEARCH");
        search.setHintTextColor(C_DIM);
        search.setTextColor(C_WHITE);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        search.setTypeface(Typeface.MONOSPACE);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setPadding(dp(12), dp(9), dp(12), dp(9));
        search.setBackground(pillBg(C_BG, C_BORDER, 10));
        box.addView(search, lpMatchWrap(0, 0, 0, dp(10)));

        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(false);
        LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        TextView loading = new TextView(this);
        loading.setText("LOADING...");
        loading.setTextColor(C_MUTED);
        loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        loading.setTypeface(Typeface.MONOSPACE);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(0, dp(24), 0, dp(24));
        listContainer.addView(loading, lpMatchWrap(0, 0, 0, 0));

        listScroll.addView(listContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        box.addView(listScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(310)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        TextView btnCancel = new TextView(this);
        btnCancel.setText("CANCEL");
        btnCancel.setTextColor(C_MUTED);
        btnCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnCancel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btnCancel.setPadding(dp(14), dp(9), dp(14), dp(9));
        actions.addView(btnCancel);

        TextView btnSave = new TextView(this);
        btnSave.setText("SAVE");
        btnSave.setTextColor(C_BG);
        btnSave.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnSave.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btnSave.setPadding(dp(18), dp(9), dp(18), dp(9));
        btnSave.setBackground(pillBg(C_WHITE, C_WHITE, 16));
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        saveLp.leftMargin = dp(8);
        actions.addView(btnSave, saveLp);

        box.addView(actions, lpMatchWrap(0, dp(12), 0, 0));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(box)
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }

        Runnable renderList = () -> {
            listContainer.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase(Locale.US);
            int shown = 0;
            for (AppItem item : allApps) {
                if (!q.isEmpty()
                        && !item.label.toLowerCase(Locale.US).contains(q)
                        && !item.pkg.toLowerCase(Locale.US).contains(q)) {
                    continue;
                }
                shown++;
                boolean isSel = selected.contains(item.pkg);

                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(10), dp(9), dp(10), dp(9));
                row.setBackground(pillBg(isSel ? 0xFF121212 : C_BG, isSel ? C_BORDER_HI : C_HAIRLINE, 12));

                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);

                TextView name = new TextView(this);
                name.setText(item.label);
                name.setTextColor(C_WHITE);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(name);

                TextView pkgTv = new TextView(this);
                pkgTv.setText(item.pkg);
                pkgTv.setTextColor(C_DIM);
                pkgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                pkgTv.setTypeface(Typeface.MONOSPACE);
                pkgTv.setSingleLine(true);
                pkgTv.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(pkgTv);

                LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                infoLp.rightMargin = dp(8);
                row.addView(info, infoLp);

                TextView statePill = new TextView(this);
                statePill.setText(isSel ? "BYPASS" : "VPN");
                statePill.setTextColor(isSel ? C_BG : C_DIM);
                statePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
                statePill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
                statePill.setPadding(dp(9), dp(4), dp(9), dp(4));
                statePill.setBackground(pillBg(
                        isSel ? C_WHITE : C_SURFACE,
                        isSel ? C_WHITE : C_BORDER,
                        10));
                row.addView(statePill);

                row.setOnClickListener(v -> {
                    boolean nowSel;
                    if (selected.contains(item.pkg)) {
                        selected.remove(item.pkg);
                        nowSel = false;
                    } else {
                        selected.add(item.pkg);
                        nowSel = true;
                    }
                    row.setBackground(pillBg(nowSel ? 0xFF121212 : C_BG, nowSel ? C_BORDER_HI : C_HAIRLINE, 12));
                    statePill.setText(nowSel ? "BYPASS" : "VPN");
                    statePill.setTextColor(nowSel ? C_BG : C_DIM);
                    statePill.setBackground(pillBg(
                            nowSel ? C_WHITE : C_SURFACE,
                            nowSel ? C_WHITE : C_BORDER,
                            10));
                    selBadge.setText(selected.size() + " SEL");
                });

                listContainer.addView(row, lpMatchWrap(0, 0, 0, dp(6)));
            }
            if (shown == 0) {
                TextView empty = new TextView(this);
                empty.setText("NO APPS");
                empty.setTextColor(C_DIM);
                empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                empty.setTypeface(Typeface.MONOSPACE);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, dp(24), 0, dp(24));
                listContainer.addView(empty, lpMatchWrap(0, 0, 0, 0));
            }
        };

        clearBtn.setOnClickListener(v -> {
            selected.clear();
            selBadge.setText("0 SEL");
            renderList.run();
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                renderList.run();
            }
        });

        btnCancel.setOnClickListener(v -> dialog.dismiss());
        btnSave.setOnClickListener(v -> {
            if (!selected.equals(store.getBypassApps())) {
                store.setBypassApps(selected);
                settingsDirty = true;
                refreshSettingsViews();
            }
            dialog.dismiss();
        });

        dialog.show();

        Thread loader = new Thread(() -> {
            List<AppItem> loaded = queryLaunchableApps(selected);
            ui.post(() -> {
                if (!dialog.isShowing()) return;
                allApps.clear();
                allApps.addAll(loaded);
                renderList.run();
            });
        }, "rtcmux-apps");
        loader.setDaemon(true);
        loader.start();
    }

    private List<AppItem> queryLaunchableApps(Set<String> selected) {
        PackageManager pm = getPackageManager();
        String selfPkg = getPackageName();
        Intent query = new Intent(Intent.ACTION_MAIN);
        query.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(query, 0);

        Map<String, String> unique = new HashMap<>();
        for (ResolveInfo ri : resolved) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || pkg.equals(selfPkg) || unique.containsKey(pkg)) continue;
            CharSequence cs = ri.loadLabel(pm);
            String label = (cs != null && cs.length() > 0) ? cs.toString().trim() : pkg;
            unique.put(pkg, label);
        }

        List<AppItem> items = new ArrayList<>(unique.size());
        for (Map.Entry<String, String> e : unique.entrySet()) {
            items.add(new AppItem(e.getKey(), e.getValue()));
        }
        Collections.sort(items, (a, b) -> {
            boolean sa = selected.contains(a.pkg);
            boolean sb = selected.contains(b.pkg);
            if (sa != sb) return sa ? -1 : 1;
            return a.label.compareToIgnoreCase(b.label);
        });
        return items;
    }

    private TextView addMetricCell(LinearLayout parent, String initial) {
        TextView tv = new TextView(this);
        tv.setText(initial);
        tv.setTextColor(C_WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        parent.addView(tv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return tv;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(C_BORDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(14));
        v.setLayoutParams(lp);
        return v;
    }

    private TextView makeSegmentBtn(String text, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        tv.setOnClickListener(click);
        return tv;
    }

    private TextView makeIconBtn(String glyph, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextColor(C_WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(pillBg(C_SURFACE, C_BORDER_HI, 20));
        tv.setOnClickListener(click);
        return tv;
    }

    private TextView makeMiniBtn(String text, View.OnClickListener click) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(C_WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        tv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tv.setPadding(dp(9), dp(4), dp(9), dp(4));
        tv.setBackground(pillBg(C_BG, C_BORDER_HI, 10));
        tv.setOnClickListener(click);
        return tv;
    }

    private void toggleLogs() {
        logsVisible = !logsVisible;
        logDrawer.setVisibility(logsVisible ? View.VISIBLE : View.GONE);
        btnLogToggle.setTextColor(logsVisible ? C_BG : C_WHITE);
        btnLogToggle.setBackground(pillBg(logsVisible ? C_WHITE : C_SURFACE, logsVisible ? C_WHITE : C_BORDER_HI, 20));
        if (logsVisible) {
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void setMode(boolean vpn) {
        if (RtcmuxVpnService.getState() != RtcmuxVpnService.State.OFFLINE) {
            return;
        }
        store.setVpnMode(vpn);
        refreshModeButtons();
        refreshConfigBadge();
        refreshStatus();
    }

    private void refreshModeButtons() {
        boolean vpn = store.isVpnMode();
        if (vpn) {
            btnModeVpn.setTextColor(C_BG);
            btnModeVpn.setBackground(pillBg(C_WHITE, C_WHITE, 18));
            btnModeSocks.setTextColor(C_MUTED);
            btnModeSocks.setBackground(null);
        } else {
            btnModeSocks.setTextColor(C_BG);
            btnModeSocks.setBackground(pillBg(C_WHITE, C_WHITE, 18));
            btnModeVpn.setTextColor(C_MUTED);
            btnModeVpn.setBackground(null);
        }
    }

    private void onPowerToggle() {
        if (RtcmuxVpnService.getState() != RtcmuxVpnService.State.OFFLINE) {
            powerBtn.setState(RtcmuxVpnService.State.OFFLINE);
            Intent stop = new Intent(this, RtcmuxVpnService.class);
            stop.setAction(RtcmuxVpnService.ACTION_STOP);
            startService(stop);
            ui.postDelayed(this::refreshStatus, 60L);
            return;
        }
        ProfileStore.Entry entry = store.getSelected();
        if (entry == null) {
            onQuickAdd();
            return;
        }
        if (store.isVpnMode()) {
            Intent prep = VpnService.prepare(this);
            if (prep != null) {
                startActivityForResult(prep, REQ_VPN);
                return;
            }
        }
        launchTunnelService(entry.link, store.isVpnMode());
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) {
                ProfileStore.Entry entry = store.getSelected();
                if (entry != null) {
                    launchTunnelService(entry.link, true);
                }
            } else {
                LogBus.warn("VPN permission denied");
                toast("VPN denied");
            }
        }
    }

    private void restartIfActive() {
        if (RtcmuxVpnService.getState() != RtcmuxVpnService.State.OFFLINE) {
            ProfileStore.Entry entry = store.getSelected();
            if (entry != null) {
                launchTunnelService(entry.link, store.isVpnMode());
            }
        }
    }

    private void launchTunnelService(String link, boolean vpnMode) {
        prevRx = 0;
        prevTx = 0;
        prevTickMs = System.currentTimeMillis();
        powerBtn.setState(RtcmuxVpnService.State.CONNECTING);
        Intent i = new Intent(this, RtcmuxVpnService.class);
        i.setAction(RtcmuxVpnService.ACTION_START);
        i.putExtra(RtcmuxVpnService.EXTRA_LINK, link);
        i.putExtra(RtcmuxVpnService.EXTRA_VPN_MODE, vpnMode);
        i.putExtra(RtcmuxVpnService.EXTRA_LANES, store.getLaneCount());
        i.putExtra(RtcmuxVpnService.EXTRA_QUIC, store.isQuicEnabled());
        i.putExtra(RtcmuxVpnService.EXTRA_IPV6, store.isIpv6Enabled());
        i.putExtra(RtcmuxVpnService.EXTRA_MTU, store.getMtu());
        i.putExtra(RtcmuxVpnService.EXTRA_SOCKS_PORT, store.getSocksPort());
        i.putExtra(RtcmuxVpnService.EXTRA_DNS_V4_1, store.getEffectiveDnsV4Primary());
        i.putExtra(RtcmuxVpnService.EXTRA_DNS_V4_2, store.getEffectiveDnsV4Secondary());
        i.putExtra(RtcmuxVpnService.EXTRA_DNS_V6, store.getEffectiveDnsV6());
        i.putStringArrayListExtra(RtcmuxVpnService.EXTRA_BYPASS_APPS, new ArrayList<>(store.getBypassApps()));
        startForegroundService(i);
        ui.postDelayed(this::refreshStatus, 60L);
    }

    private void refreshStatus() {
        RtcmuxVpnService.State st = RtcmuxVpnService.getState();
        TunnelEngine eng = RtcmuxVpnService.getEngine();
        powerBtn.setState(st);

        if (st == RtcmuxVpnService.State.CONNECTED && eng != null) {
            dialCaption.setText(fmtDuration(System.currentTimeMillis() - eng.startedAtMs));
            dialCaption.setTextColor(C_WHITE);
        } else if (st == RtcmuxVpnService.State.CONNECTING) {
            dialCaption.setText("CONNECTING");
            dialCaption.setTextColor(C_MUTED);
        } else {
            dialCaption.setText("");
        }

        if (eng != null && st != RtcmuxVpnService.State.OFFLINE) {
            double rtt = eng.getMinRttMs();
            metricRtt.setText(rtt > 0 ? (Math.round(rtt) + " ms") : "-- ms");

            long rx = eng.totalRxBytes.get();
            long tx = eng.totalTxBytes.get();
            long now = System.currentTimeMillis();
            double dt = Math.max(0.1, (now - prevTickMs) / 1000.0);
            long rxRate = prevTickMs > 0 ? Math.max(0, (long) ((rx - prevRx) / dt)) : 0;
            long txRate = prevTickMs > 0 ? Math.max(0, (long) ((tx - prevTx) / dt)) : 0;
            prevRx = rx;
            prevTx = tx;
            prevTickMs = now;

            metricDown.setText("DL " + fmtCompactRate(rxRate));
            metricUp.setText("UL " + fmtCompactRate(txRate));

            float activity = (float) Math.min(1.0, (rxRate + txRate) / (2.0 * 1024 * 1024));
            powerBtn.setActivityLevel(activity);
        } else {
            metricDown.setText("DL --");
            metricUp.setText("UL --");
            metricRtt.setText("-- ms");
            powerBtn.setActivityLevel(0f);
        }
    }

    private void renderProfiles() {
        profileChips.removeAllViews();
        List<ProfileStore.Entry> items = store.list();
        int selIdx = store.getSelectedIndex();
        if (items.isEmpty()) {
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            ProfileStore.Entry e = items.get(i);
            boolean active = (i == selIdx);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(14), dp(9), dp(10), dp(9));
            chip.setBackground(pillBg(active ? C_WHITE : C_SURFACE, active ? C_WHITE : C_BORDER, 20));
            chip.setOnClickListener(v -> {
                store.setSelectedIndex(idx);
                renderProfiles();
                refreshStatus();
            });

            TextView nameTv = new TextView(this);
            nameTv.setText(e.label);
            nameTv.setTextColor(active ? C_BG : C_WHITE);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            nameTv.setTypeface(Typeface.MONOSPACE, active ? Typeface.BOLD : Typeface.NORMAL);
            nameTv.setSingleLine(true);
            chip.addView(nameTv);

            TextView del = new TextView(this);
            del.setText(" x");
            del.setTextColor(active ? 0xFF555555 : C_DIM);
            del.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            del.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            del.setPadding(dp(6), 0, dp(2), 0);
            del.setOnClickListener(v -> {
                store.remove(idx);
                renderProfiles();
                refreshStatus();
            });
            chip.addView(del);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i + 1 < items.size()) lp.rightMargin = dp(8);
            profileChips.addView(chip, lp);
        }
    }

    private void onQuickAdd() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (cs != null && cs.toString().trim().startsWith("rtcmux://")) {
                tryImportLink(cs.toString());
                return;
            }
        }
        showAddLinkDialog();
    }

    private void showAddLinkDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(14));
        box.setBackground(pillBg(C_TERM, C_BORDER_HI, 18));

        TextView title = new TextView(this);
        title.setText("IMPORT PROFILE");
        title.setTextColor(C_WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        title.setLetterSpacing(0.16f);
        box.addView(title, lpMatchWrap(0, 0, 0, dp(12)));

        EditText input = new EditText(this);
        input.setHint("rtcmux://...");
        input.setHintTextColor(C_DIM);
        input.setTextColor(C_WHITE);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setPadding(dp(12), dp(11), dp(12), dp(11));
        input.setBackground(pillBg(C_BG, C_BORDER, 10));
        box.addView(input, lpMatchWrap(0, 0, 0, dp(14)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        TextView btnCancel = new TextView(this);
        btnCancel.setText("CANCEL");
        btnCancel.setTextColor(C_MUTED);
        btnCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnCancel.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btnCancel.setPadding(dp(14), dp(9), dp(14), dp(9));
        actions.addView(btnCancel);

        TextView btnOk = new TextView(this);
        btnOk.setText("IMPORT");
        btnOk.setTextColor(C_BG);
        btnOk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        btnOk.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        btnOk.setPadding(dp(16), dp(9), dp(16), dp(9));
        btnOk.setBackground(pillBg(C_WHITE, C_WHITE, 16));
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        okLp.leftMargin = dp(8);
        actions.addView(btnOk, okLp);

        box.addView(actions, lpMatchWrap(0, 0, 0, 0));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setView(box)
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }

        btnCancel.setOnClickListener(v -> dialog.dismiss());
        btnOk.setOnClickListener(v -> {
            tryImportLink(input.getText().toString());
            dialog.dismiss();
        });
        dialog.show();
    }

    private void tryImportLink(String raw) {
        try {
            store.addOrSelect(raw);
            renderProfiles();
            refreshStatus();
            LogBus.info("Imported: " + store.getSelected().label);
            toast("+ " + store.getSelected().label);
        } catch (Exception e) {
            toast("Invalid link");
        }
    }

    private void reloadLogs() {
        logView.setText("");
        for (String line : LogBus.snapshot()) {
            appendStyledLog(line);
        }
        if (logsVisible) {
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void appendStyledLog(String line) {
        SpannableStringBuilder sb = new SpannableStringBuilder(line + "\n");
        if (line.length() >= 8) {
            sb.setSpan(new ForegroundColorSpan(C_DIM), 0, 8, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (line.contains("[ERR]")) {
            sb.setSpan(new ForegroundColorSpan(C_WHITE), 9, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new StyleSpan(Typeface.BOLD), 9, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else if (line.contains("[WRN]")) {
            sb.setSpan(new ForegroundColorSpan(0xFFAAAAAA), 9, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            sb.setSpan(new ForegroundColorSpan(0xFFE0E0E0), 9, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        logView.append(sb);
    }

    private void showKeyboard(View target) {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
        }
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            focus.clearFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            }
        }
    }

    private String getAppVersionName() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (pi != null && pi.versionName != null) return pi.versionName;
        } catch (Exception ignored) {}
        return "1.0.18";
    }

    private static boolean isValidIpv4(String s) {
        if (s == null || s.isEmpty()) return false;
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String p : parts) {
            if (p.isEmpty() || p.length() > 3) return false;
            int val = 0;
            for (int i = 0; i < p.length(); i++) {
                char c = p.charAt(i);
                if (c < '0' || c > '9') return false;
                val = val * 10 + (c - '0');
            }
            if (val > 255) return false;
        }
        return true;
    }

    private static boolean isValidIpv6(String s) {
        if (s == null || s.isEmpty() || !s.contains(":")) return false;
        if (s.contains(":::")) return false;
        int dcolon = s.indexOf("::");
        if (dcolon >= 0 && s.indexOf("::", dcolon + 2) >= 0) return false;
        String[] halves = dcolon >= 0 ? s.split("::", -1) : new String[]{s};
        int groups = 0;
        for (String h : halves) {
            if (h.isEmpty()) continue;
            String[] segs = h.split(":", -1);
            for (String seg : segs) {
                if (seg.isEmpty() || seg.length() > 4) return false;
                for (int i = 0; i < seg.length(); i++) {
                    char c = seg.charAt(i);
                    boolean hex = (c >= '0' && c <= '9')
                            || (c >= 'a' && c <= 'f')
                            || (c >= 'A' && c <= 'F');
                    if (!hex) return false;
                }
                groups++;
            }
        }
        return dcolon >= 0 ? (groups >= 1 && groups <= 7) : (groups == 8);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private static String fmtCompactRate(long bps) {
        if (bps < 1024) return bps + "B";
        if (bps < 1024 * 1024) return String.format(Locale.US, "%.0fK", bps / 1024.0);
        return String.format(Locale.US, "%.1fM", bps / (1024.0 * 1024.0));
    }

    private static String fmtDuration(long ms) {
        if (ms < 0) ms = 0;
        long sec = ms / 1000L;
        long m = sec / 60L;
        long s = sec % 60L;
        if (m >= 60) {
            return String.format(Locale.US, "%02d:%02d:%02d", m / 60L, m % 60L, s);
        }
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static final class MinimalSwitchView extends View {
        private final Paint trackFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final ArgbEvaluator argb = new ArgbEvaluator();
        private final float density;
        private boolean checked = false;
        private float progress = 0f;
        private ValueAnimator anim;

        MinimalSwitchView(Context ctx) {
            super(ctx);
            this.density = ctx.getResources().getDisplayMetrics().density;
            trackStroke.setStyle(Paint.Style.STROKE);
            trackStroke.setStrokeWidth(0.8f * density);
        }

        void setChecked(boolean on, boolean animate) {
            if (this.checked == on && anim == null) {
                float target = on ? 1f : 0f;
                if (Math.abs(progress - target) < 0.001f) return;
            }
            this.checked = on;
            float target = on ? 1f : 0f;
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            if (animate) {
                anim = ValueAnimator.ofFloat(progress, target);
                anim.setDuration(180L);
                anim.setInterpolator(new DecelerateInterpolator(1.8f));
                anim.addUpdateListener(a -> {
                    progress = (Float) a.getAnimatedValue();
                    invalidate();
                });
                anim.start();
            } else {
                progress = target;
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(Math.round(40f * density), Math.round(22f * density));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;
            float halfStroke = 0.4f * density;
            trackRect.set(halfStroke, halfStroke, w - halfStroke, h - halfStroke);

            int fill = (Integer) argb.evaluate(progress, 0x1AFFFFFF, C_WHITE);
            trackFill.setColor(fill);
            canvas.drawRoundRect(trackRect, r, r, trackFill);

            if (progress < 0.98f) {
                int strokeAlpha = Math.round(0x24 * (1f - progress));
                trackStroke.setColor((strokeAlpha << 24) | 0x00FFFFFF);
                canvas.drawRoundRect(trackRect, r, r, trackStroke);
            }

            float thumbR = 8f * density;
            float pad = 3f * density + thumbR;
            float cx = pad + (w - 2f * pad) * progress;
            int thumbCol = (Integer) argb.evaluate(progress, C_MUTED, C_BG);
            thumbPaint.setColor(thumbCol);
            canvas.drawCircle(cx, h * 0.5f, thumbR, thumbPaint);
        }
    }

    private GradientDrawable pillBg(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setStroke(dp(1), stroke);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private static LinearLayout.LayoutParams lpMatchWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }
}
