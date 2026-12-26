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
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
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
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
    private static final int REQ_IMPORT_FILE = 44;
    private static final int REQ_SCAN_QR = 45;

    private static final int C_BG = 0xFF000000;
    private static final int C_SURFACE = 0xFF101010;
    private static final int C_TERM = 0xFF050505;
    private static final int C_BORDER = 0xFF1E1E1E;
    private static final int C_BORDER_HI = 0xFF444444;
    private static final int C_HAIRLINE = 0xFF171717;
    private static final int C_WHITE = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFF9E9E9E;
    private static final int C_DIM = 0xFF6B6B6B;

    // Material 3 dark monochrome tonal surfaces
    private static final int C_M3_SHEET = 0xFF121212;
    private static final int C_M3_CARD = 0xFF1B1B1B;
    private static final int C_M3_CARD_HI = 0xFF262626;
    private static final int C_M3_BADGE = 0xFF2A2A2A;
    private static final int C_M3_FIELD = 0xFF131313;
    private static final int C_M3_OUTLINE = 0xFF3A3A3A;
    private static final int C_M3_DIVIDER = 0xFF292929;
    private static final int C_M3_ON_SURFACE = 0xFFF3F3F3;
    private static final int C_M3_RIPPLE = 0x26FFFFFF;
    private static final int C_M3_RIPPLE_DARK = 0x24000000;

    private static final Typeface TF_REGULAR = Typeface.create(Typeface.SANS_SERIF, 400, false);
    private static final Typeface TF_MEDIUM = Typeface.create(Typeface.SANS_SERIF, 500, false);
    private static final Typeface TF_SEMIBOLD = Typeface.create(Typeface.SANS_SERIF, 600, false);
    private static final Typeface TF_BOLD = Typeface.create(Typeface.SANS_SERIF, 700, false);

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
            "Cloudflare", "Google", "AdGuard", "Quad9", "Custom"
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

    private LinearLayout mainRoot;
    private PowerButtonView powerBtn;
    private GearIconView gearBtn;
    private TextView dialCaption;
    private TextView configBadge;
    private LinearLayout btnModeVpn;
    private LineIconView modeVpnIcon;
    private TextView modeVpnText;
    private LinearLayout btnModeSocks;
    private LineIconView modeSocksIcon;
    private TextView modeSocksText;
    private FrameLayout btnLogToggle;
    private LineIconView logToggleIcon;

    private TextView metricDown;
    private TextView metricUp;
    private TextView metricRtt;

    private LinearLayout profileChips;
    private FrameLayout btnQrAction;
    private LinearLayout btnAddServer;
    private LineIconView addServerIcon;
    private TextView addServerText;

    private FrameLayout logsOverlay;
    private View logsBackdrop;
    private LinearLayout logsSheet;
    private TextView logView;
    private ScrollView logScroll;
    private boolean logsVisible = false;
    private boolean logsClosing = false;

    private FrameLayout addOverlay;
    private View addBackdrop;
    private LinearLayout addSheet;
    private TextView addPasteSub;
    private LinearLayout addShareSection;
    private TextView addShareSub;
    private boolean addVisible = false;
    private boolean addClosing = false;

    private FrameLayout qrOverlay;
    private View qrBackdrop;
    private LinearLayout qrSheet;
    private TextView qrTitleText;
    private TextView qrSubText;
    private QrCodeView qrCodeView;
    private ProfileStore.Entry qrEntry;
    private boolean qrVisible = false;
    private boolean qrClosing = false;

    private FrameLayout settingsOverlay;
    private View settingsBackdrop;
    private LinearLayout settingsSheet;
    private boolean settingsVisible = false;
    private boolean settingsClosing = false;
    private boolean settingsDirty = false;
    private boolean showDnsSection = false;
    private boolean showAdvancedSection = false;

    private final LinearLayout[] dnsPresetBtns = new LinearLayout[DNS_KEYS.length];
    private final LineIconView[] dnsPresetChecks = new LineIconView[DNS_KEYS.length];
    private final TextView[] dnsPresetTexts = new TextView[DNS_KEYS.length];
    private TextView dnsSummaryText;
    private LineIconView dnsChevron;
    private LinearLayout dnsExpandBox;
    private LinearLayout customDnsBox;
    private EditText inputDnsV4Primary;
    private EditText inputDnsV4Secondary;
    private EditText inputDnsV6;

    private final TextView[] laneBtns = new TextView[LANE_OPTIONS.length];
    private final View[] laneDividers = new View[LANE_OPTIONS.length - 1];
    private TextView laneValueBadge;
    private final TextView[] mtuBtns = new TextView[MTU_OPTIONS.length];
    private final View[] mtuDividers = new View[MTU_OPTIONS.length - 1];
    private TextView mtuValueText;
    private M3SwitchView switchQuic;
    private M3SwitchView switchIpv6;
    private TextView bypassSummaryText;
    private TextView bypassCountBadge;
    private LinearLayout advRow;
    private TextView advancedTitleText;
    private TextView advancedSummaryText;
    private LineIconView advancedChevron;
    private LinearLayout advancedExpandBox;
    private EditText inputSocksPort;
    private LinearLayout btnResetSettings;
    private LineIconView resetIcon;
    private TextView resetLabel;

    private long prevRx = 0;
    private long prevTx = 0;
    private long prevTickMs = 0;
    private RtcmuxVpnService.State lastUiState = null;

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
        if (qrVisible) {
            closeQrSheet();
            return;
        }
        if (addVisible) {
            closeAddSheet();
            return;
        }
        if (settingsVisible) {
            closeSettings();
            return;
        }
        if (logsVisible) {
            closeLogs();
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

        logsOverlay = buildLogsOverlay();
        logsOverlay.setVisibility(View.GONE);
        frame.addView(logsOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        addOverlay = buildAddOverlay();
        addOverlay.setVisibility(View.GONE);
        frame.addView(addOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        qrOverlay = buildQrOverlay();
        qrOverlay.setVisibility(View.GONE);
        frame.addView(qrOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        settingsOverlay = buildSettingsOverlay();
        settingsOverlay.setVisibility(View.GONE);
        frame.addView(settingsOverlay, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        return frame;
    }

    private View buildMainView() {
        mainRoot = new LinearLayout(this);
        LinearLayout root = mainRoot;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(16), dp(14), dp(16), dp(20));

        // Clean symmetrical top header: wordmark left, two matching 42dp tonal icon buttons right
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setMinimumHeight(dp(44));
        top.setPadding(dp(4), 0, 0, 0);

        TextView brand = new TextView(this);
        brand.setText("RTCMUX");
        brand.setTextColor(C_M3_ON_SURFACE);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
        brand.setTypeface(TF_BOLD);
        brand.setLetterSpacing(0.14f);
        brand.setSingleLine(true);
        top.addView(brand, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnLogToggle = new FrameLayout(this);
        btnLogToggle.setClickable(true);
        btnLogToggle.setFocusable(true);
        btnLogToggle.setContentDescription("Logs");
        btnLogToggle.setBackground(ripplePill(0xFF1D1D1D, 0xFF333333, 1f, 21f, false));
        logToggleIcon = new LineIconView(this, LineIconView.ICON_TERMINAL, C_M3_ON_SURFACE, 2.0f);
        btnLogToggle.addView(logToggleIcon, new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
        btnLogToggle.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (logsVisible) closeLogs(); else openLogs();
        });
        top.addView(btnLogToggle, new LinearLayout.LayoutParams(dp(42), dp(42)));

        gearBtn = new GearIconView(this);
        gearBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            openSettings();
        });
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        gearLp.leftMargin = dp(8);
        top.addView(gearBtn, gearLp);

        root.addView(top, lpMatchWrap(0, 0, 0, dp(14)));

        // Full-width symmetrical M3 mode segmented control (zero top-bar overlap on any screen!)
        LinearLayout modePill = new LinearLayout(this);
        modePill.setOrientation(LinearLayout.HORIZONTAL);
        modePill.setGravity(Gravity.CENTER_VERTICAL);
        modePill.setPadding(dp(4), dp(4), dp(4), dp(4));
        modePill.setBackground(pillBg(C_M3_CARD, 0xFF2E2E2E, 24));

        btnModeVpn = makeModeSegment("VPN", LineIconView.ICON_SHIELD, v -> setMode(true), true);
        btnModeSocks = makeModeSegment("SOCKS", LineIconView.ICON_PROXY, v -> setMode(false), false);
        modePill.addView(btnModeVpn, new LinearLayout.LayoutParams(0, dp(40), 1f));
        modePill.addView(btnModeSocks, new LinearLayout.LayoutParams(0, dp(40), 1f));
        root.addView(modePill, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        // Centered power hero
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);

        powerBtn = new PowerButtonView(this);
        powerBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            onPowerToggle();
        });
        center.addView(powerBtn, new LinearLayout.LayoutParams(dp(212), dp(212)));

        dialCaption = new TextView(this);
        dialCaption.setText("Tap to connect");
        dialCaption.setTextColor(C_DIM);
        dialCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        dialCaption.setTypeface(TF_MEDIUM);
        dialCaption.setFontFeatureSettings("tnum");
        dialCaption.setSingleLine(true);
        dialCaption.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        capLp.topMargin = dp(18);
        center.addView(dialCaption, capLp);

        LinearLayout cfgPill = new LinearLayout(this);
        cfgPill.setOrientation(LinearLayout.HORIZONTAL);
        cfgPill.setGravity(Gravity.CENTER_VERTICAL);
        cfgPill.setMinimumHeight(dp(36));
        cfgPill.setPadding(dp(13), dp(6), dp(10), dp(6));
        cfgPill.setBackground(ripplePill(C_M3_CARD, 0xFF303030, 1f, 18f, false));
        cfgPill.setClickable(true);
        cfgPill.setFocusable(true);
        cfgPill.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            openSettings();
        });

        LineIconView cfgIcon = new LineIconView(this, LineIconView.ICON_TUNE, C_MUTED, 1.9f);
        LinearLayout.LayoutParams cfgIcLp = new LinearLayout.LayoutParams(dp(15), dp(15));
        cfgIcLp.rightMargin = dp(7);
        cfgPill.addView(cfgIcon, cfgIcLp);

        configBadge = new TextView(this);
        configBadge.setTextColor(C_M3_ON_SURFACE);
        configBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        configBadge.setTypeface(TF_MEDIUM);
        configBadge.setFontFeatureSettings("tnum");
        configBadge.setSingleLine(true);
        configBadge.setEllipsize(TextUtils.TruncateAt.END);
        cfgPill.addView(configBadge);

        LineIconView cfgChev = new LineIconView(this, LineIconView.ICON_CHEVRON, C_DIM, 2.0f);
        LinearLayout.LayoutParams cfgChLp = new LinearLayout.LayoutParams(dp(14), dp(14));
        cfgChLp.leftMargin = dp(5);
        cfgPill.addView(cfgChev, cfgChLp);

        LinearLayout.LayoutParams cfgLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cfgLp.topMargin = dp(12);
        center.addView(cfgPill, cfgLp);

        root.addView(center, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Symmetrical M3 tonal metrics card
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(14), dp(8), dp(14));
        bar.setBackground(pillBg(C_M3_CARD, 0xFF2B2B2B, 22));

        metricDown = addMetricCell(bar, "Download", LineIconView.ICON_ARROW_DOWN, "--");
        bar.addView(makeDivider());
        metricUp = addMetricCell(bar, "Upload", LineIconView.ICON_ARROW_UP, "--");
        bar.addView(makeDivider());
        metricRtt = addMetricCell(bar, "Latency", LineIconView.ICON_PULSE, "-- ms");

        root.addView(bar, lpMatchWrap(0, 0, 0, dp(12)));

        // Symmetrical M3 server dock: scrollable chips + QR button + Add pill button
        LinearLayout profDock = new LinearLayout(this);
        profDock.setOrientation(LinearLayout.HORIZONTAL);
        profDock.setGravity(Gravity.CENTER_VERTICAL);
        profDock.setPadding(dp(8), dp(8), dp(8), dp(8));
        profDock.setBackground(pillBg(C_M3_CARD, 0xFF2B2B2B, 26));

        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        profileChips = new LinearLayout(this);
        profileChips.setOrientation(LinearLayout.HORIZONTAL);
        profileChips.setGravity(Gravity.CENTER_VERTICAL);
        chipScroll.addView(profileChips);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        scrollLp.rightMargin = dp(8);
        profDock.addView(chipScroll, scrollLp);

        btnQrAction = new FrameLayout(this);
        btnQrAction.setClickable(true);
        btnQrAction.setFocusable(true);
        btnQrAction.setContentDescription("QR code");
        btnQrAction.setBackground(ripplePill(C_M3_CARD_HI, 0xFF3A3A3A, 1f, 21f, false));
        btnQrAction.addView(new LineIconView(this, LineIconView.ICON_QR, C_M3_ON_SURFACE, 1.9f),
                new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
        btnQrAction.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            ProfileStore.Entry sel = store.getSelected();
            if (sel != null) {
                openQrSheet(sel);
            } else {
                startQrScan();
            }
        });
        profDock.addView(btnQrAction, new LinearLayout.LayoutParams(dp(42), dp(42)));

        btnAddServer = new LinearLayout(this);
        btnAddServer.setOrientation(LinearLayout.HORIZONTAL);
        btnAddServer.setGravity(Gravity.CENTER);
        btnAddServer.setPadding(dp(13), 0, dp(15), 0);
        btnAddServer.setClickable(true);
        btnAddServer.setFocusable(true);
        btnAddServer.setContentDescription("Add server");
        btnAddServer.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            openAddSheet();
        });
        btnAddServer.setOnLongClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            onQuickPasteLink();
            return true;
        });

        addServerIcon = new LineIconView(this, LineIconView.ICON_PLUS, C_M3_ON_SURFACE, 2.2f);
        LinearLayout.LayoutParams addIcLp = new LinearLayout.LayoutParams(dp(17), dp(17));
        addIcLp.rightMargin = dp(6);
        btnAddServer.addView(addServerIcon, addIcLp);

        addServerText = new TextView(this);
        addServerText.setText("Add");
        addServerText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        addServerText.setTypeface(TF_SEMIBOLD);
        addServerText.setSingleLine(true);
        btnAddServer.addView(addServerText);

        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(42));
        addLp.leftMargin = dp(6);
        profDock.addView(btnAddServer, addLp);

        root.addView(profDock, lpMatchWrap(0, 0, 0, 0));

        return root;
    }

    private FrameLayout buildLogsOverlay() {
        FrameLayout root = new FrameLayout(this);
        root.setClickable(true);
        root.setFocusable(true);

        logsBackdrop = new View(this);
        logsBackdrop.setBackgroundColor(0xB8000000);
        logsBackdrop.setOnClickListener(v -> closeLogs());
        root.addView(logsBackdrop, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        logsSheet = new LinearLayout(this);
        logsSheet.setOrientation(LinearLayout.VERTICAL);
        logsSheet.setClickable(true);
        logsSheet.setFocusable(true);
        logsSheet.setPadding(dp(16), 0, dp(16), dp(16));
        logsSheet.setElevation(dp(16));
        logsSheet.setBackground(pillBg(C_M3_SHEET, 0xFF282828, 28));

        LinearLayout dragHeader = new LinearLayout(this);
        dragHeader.setOrientation(LinearLayout.VERTICAL);
        dragHeader.addView(makeSheetGrabber());

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, 0, 0);

        TextView title = new TextView(this);
        title.setText("Logs");
        title.setTextColor(C_M3_ON_SURFACE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        title.setTypeface(TF_SEMIBOLD);
        title.setLetterSpacing(-0.01f);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        header.addView(makeSheetCloseBtn("Close logs", v -> closeLogs()),
                new LinearLayout.LayoutParams(dp(38), dp(38)));
        dragHeader.addView(header, lpMatchWrap(0, 0, 0, dp(12)));
        attachBottomSheetDrag(dragHeader, logsSheet, logsBackdrop, this::closeLogs);
        logsSheet.addView(dragHeader, lpMatchWrap(0, 0, 0, 0));

        LinearLayout actionsRow = new LinearLayout(this);
        actionsRow.setOrientation(LinearLayout.HORIZONTAL);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout btnCopy = makeLogActionBtn("Copy logs", LineIconView.ICON_COPY, v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("rtcmux", LogBus.allText()));
                toast("Copied");
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        copyLp.rightMargin = dp(8);
        actionsRow.addView(btnCopy, copyLp);

        LinearLayout btnClear = makeLogActionBtn("Clear", LineIconView.ICON_TRASH, v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            LogBus.clear();
            logView.setText("");
        });
        actionsRow.addView(btnClear, new LinearLayout.LayoutParams(0, dp(40), 1f));
        logsSheet.addView(actionsRow, lpMatchWrap(0, 0, 0, dp(12)));

        logScroll = new ScrollView(this);
        logScroll.setVerticalScrollBarEnabled(false);
        logScroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        logScroll.setBackground(pillBg(0xFF0C0C0C, 0xFF282828, 18));
        logView = new TextView(this);
        logView.setTextColor(0xFFDCDCDC);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setLineSpacing(dp(2.5f), 1.0f);
        logView.setTextIsSelectable(true);
        logScroll.addView(logView, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        logsSheet.addView(logScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(320)));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheetLp.leftMargin = dp(10);
        sheetLp.rightMargin = dp(10);
        sheetLp.bottomMargin = dp(10);
        sheetLp.topMargin = dp(40);
        root.addView(logsSheet, sheetLp);

        return root;
    }

    private FrameLayout buildAddOverlay() {
        FrameLayout root = new FrameLayout(this);
        root.setClickable(true);
        root.setFocusable(true);

        addBackdrop = new View(this);
        addBackdrop.setBackgroundColor(0xB8000000);
        addBackdrop.setOnClickListener(v -> closeAddSheet());
        root.addView(addBackdrop, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        addSheet = new LinearLayout(this);
        addSheet.setOrientation(LinearLayout.VERTICAL);
        addSheet.setClickable(true);
        addSheet.setFocusable(true);
        addSheet.setPadding(dp(16), 0, dp(16), dp(16));
        addSheet.setElevation(dp(16));
        addSheet.setBackground(pillBg(C_M3_SHEET, 0xFF282828, 28));

        LinearLayout dragHeader = new LinearLayout(this);
        dragHeader.setOrientation(LinearLayout.VERTICAL);
        dragHeader.addView(makeSheetGrabber());

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, 0, 0);

        TextView title = new TextView(this);
        title.setText("Add server");
        title.setTextColor(C_M3_ON_SURFACE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        title.setTypeface(TF_SEMIBOLD);
        title.setLetterSpacing(-0.01f);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        header.addView(makeSheetCloseBtn("Close add menu", v -> closeAddSheet()),
                new LinearLayout.LayoutParams(dp(38), dp(38)));
        dragHeader.addView(header, lpMatchWrap(0, 0, 0, dp(14)));
        attachBottomSheetDrag(dragHeader, addSheet, addBackdrop, this::closeAddSheet);
        addSheet.addView(dragHeader, lpMatchWrap(0, 0, 0, 0));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(pillBg(C_M3_CARD, 0xFF282828, 22));

        LinearLayout pasteRow = makeActionSheetRow(
                LineIconView.ICON_COPY, "Paste link", "Import rtcmux:// from clipboard",
                22f, 22f, 0f, 0f,
                v -> {
                    closeAddSheet();
                    onQuickPasteLink();
                });
        addPasteSub = (TextView) ((LinearLayout) pasteRow.getChildAt(1)).getChildAt(1);
        card.addView(pasteRow);

        card.addView(makeCardDivider(dp(64), dp(14)));

        card.addView(makeActionSheetRow(
                LineIconView.ICON_QR, "Scan QR code", "Opens scanner or camera app",
                0f, 0f, 0f, 0f,
                v -> {
                    closeAddSheet();
                    startQrScan();
                }));

        card.addView(makeCardDivider(dp(64), dp(14)));

        card.addView(makeActionSheetRow(
                LineIconView.ICON_LINK, "Enter link", "Type or paste manually",
                0f, 0f, 0f, 0f,
                v -> {
                    closeAddSheet();
                    showAddLinkDialog();
                }));

        card.addView(makeCardDivider(dp(64), dp(14)));

        card.addView(makeActionSheetRow(
                LineIconView.ICON_FILE, "Import from file", "Load link from .txt or config file",
                0f, 0f, 22f, 22f,
                v -> {
                    closeAddSheet();
                    startFileImport();
                }));

        addSheet.addView(card, lpMatchWrap(0, 0, 0, 0));

        addShareSection = new LinearLayout(this);
        addShareSection.setOrientation(LinearLayout.VERTICAL);
        addShareSection.setBackground(pillBg(C_M3_CARD, 0xFF282828, 22));
        LinearLayout shareRow = makeActionSheetRow(
                LineIconView.ICON_SHARE, "Share current server", "Show QR code or copy link",
                22f, 22f, 22f, 22f,
                v -> {
                    ProfileStore.Entry sel = store.getSelected();
                    closeAddSheet();
                    if (sel != null) {
                        openQrSheet(sel);
                    }
                });
        addShareSub = (TextView) ((LinearLayout) shareRow.getChildAt(1)).getChildAt(1);
        addShareSection.addView(shareRow);
        addSheet.addView(addShareSection, lpMatchWrap(0, dp(10), 0, 0));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheetLp.leftMargin = dp(10);
        sheetLp.rightMargin = dp(10);
        sheetLp.bottomMargin = dp(10);
        sheetLp.topMargin = dp(40);
        root.addView(addSheet, sheetLp);

        return root;
    }

    private FrameLayout buildQrOverlay() {
        FrameLayout root = new FrameLayout(this);
        root.setClickable(true);
        root.setFocusable(true);

        qrBackdrop = new View(this);
        qrBackdrop.setBackgroundColor(0xB8000000);
        qrBackdrop.setOnClickListener(v -> closeQrSheet());
        root.addView(qrBackdrop, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        qrSheet = new LinearLayout(this);
        qrSheet.setOrientation(LinearLayout.VERTICAL);
        qrSheet.setClickable(true);
        qrSheet.setFocusable(true);
        qrSheet.setPadding(dp(16), 0, dp(16), dp(18));
        qrSheet.setElevation(dp(16));
        qrSheet.setBackground(pillBg(C_M3_SHEET, 0xFF282828, 28));

        LinearLayout dragHeader = new LinearLayout(this);
        dragHeader.setOrientation(LinearLayout.VERTICAL);
        dragHeader.addView(makeSheetGrabber());

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, 0, 0);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);

        qrTitleText = new TextView(this);
        qrTitleText.setText("Server QR");
        qrTitleText.setTextColor(C_M3_ON_SURFACE);
        qrTitleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
        qrTitleText.setTypeface(TF_SEMIBOLD);
        qrTitleText.setSingleLine(true);
        qrTitleText.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(qrTitleText);

        qrSubText = new TextView(this);
        qrSubText.setTextColor(C_MUTED);
        qrSubText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        qrSubText.setTypeface(TF_REGULAR);
        qrSubText.setSingleLine(true);
        qrSubText.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(qrSubText, lpMatchWrap(0, dp(2), 0, 0));

        header.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(makeSheetCloseBtn("Close QR", v -> closeQrSheet()),
                new LinearLayout.LayoutParams(dp(38), dp(38)));
        dragHeader.addView(header, lpMatchWrap(0, 0, 0, dp(16)));
        attachBottomSheetDrag(dragHeader, qrSheet, qrBackdrop, this::closeQrSheet);
        qrSheet.addView(dragHeader, lpMatchWrap(0, 0, 0, 0));

        FrameLayout qrFrame = new FrameLayout(this);
        qrFrame.setPadding(dp(16), dp(16), dp(16), dp(16));
        qrFrame.setBackground(pillBg(C_WHITE, C_WHITE, 24));
        qrCodeView = new QrCodeView(this);
        qrFrame.addView(qrCodeView, new FrameLayout.LayoutParams(dp(220), dp(220), Gravity.CENTER));
        LinearLayout.LayoutParams qrCardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        qrCardLp.gravity = Gravity.CENTER_HORIZONTAL;
        qrCardLp.bottomMargin = dp(18);
        qrSheet.addView(qrFrame, qrCardLp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);

        LinearLayout btnCopyLink = makeActionPillBtn("Copy link", LineIconView.ICON_COPY, false, v -> {
            if (qrEntry == null) return;
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("rtcmux", qrEntry.link));
                toast("Link copied");
            }
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        copyLp.rightMargin = dp(8);
        btnRow.addView(btnCopyLink, copyLp);

        LinearLayout btnShareLink = makeActionPillBtn("Share", LineIconView.ICON_SHARE, true, v -> {
            if (qrEntry == null) return;
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_SUBJECT, qrEntry.label);
            send.putExtra(Intent.EXTRA_TEXT, qrEntry.link);
            startActivity(Intent.createChooser(send, "Share server"));
        });
        btnRow.addView(btnShareLink, new LinearLayout.LayoutParams(0, dp(44), 1f));
        qrSheet.addView(btnRow, lpMatchWrap(0, 0, 0, 0));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheetLp.leftMargin = dp(10);
        sheetLp.rightMargin = dp(10);
        sheetLp.bottomMargin = dp(10);
        sheetLp.topMargin = dp(40);
        root.addView(qrSheet, sheetLp);

        return root;
    }

    private View makeSheetGrabber() {
        View grabber = new View(this);
        GradientDrawable grabBg = new GradientDrawable();
        grabBg.setColor(0x4DFFFFFF);
        grabBg.setCornerRadius(dp(2));
        grabber.setBackground(grabBg);
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(dp(36), dp(4));
        grabLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabLp.topMargin = dp(10);
        grabLp.bottomMargin = dp(14);
        grabber.setLayoutParams(grabLp);
        return grabber;
    }

    private FrameLayout makeSheetCloseBtn(String desc, View.OnClickListener click) {
        FrameLayout btn = new FrameLayout(this);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription(desc);
        btn.setBackground(ripplePill(C_M3_CARD_HI, 0xFF343434, 1f, 19f, false));
        btn.addView(new LineIconView(this, LineIconView.ICON_CLOSE, C_M3_ON_SURFACE, 2.0f),
                new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        btn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            click.onClick(v);
        });
        return btn;
    }

    private LinearLayout makeActionSheetRow(
            int iconType, String title, String subtitle,
            float tl, float tr, float br, float bl,
            View.OnClickListener click
    ) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.setPadding(dp(14), dp(11), dp(14), dp(11));
        row.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, tl, tr, br, bl, false));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            click.onClick(v);
        });

        row.addView(makeIconBadge(iconType), makeBadgeLp());

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(C_M3_ON_SURFACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        t.setTypeface(TF_MEDIUM);
        textCol.addView(t);

        TextView sub = new TextView(this);
        sub.setText(subtitle);
        sub.setTextColor(C_MUTED);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        sub.setTypeface(TF_REGULAR);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        textCol.addView(sub, lpMatchWrap(0, dp(2), 0, 0));

        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colLp.rightMargin = dp(8);
        row.addView(textCol, colLp);

        row.addView(new LineIconView(this, LineIconView.ICON_CHEVRON, C_MUTED, 2.0f),
                new LinearLayout.LayoutParams(dp(20), dp(20)));
        return row;
    }

    private LinearLayout makeActionPillBtn(String text, int iconType, boolean primary, View.OnClickListener click) {
        LinearLayout btn = new LinearLayout(this);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(14), 0, dp(16), 0);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setBackground(primary
                ? ripplePill(C_WHITE, C_WHITE, 0f, 22f, true)
                : ripplePill(C_M3_CARD_HI, 0xFF3A3A3A, 1f, 22f, false));
        btn.setOnClickListener(click);

        int fg = primary ? C_BG : C_M3_ON_SURFACE;
        if (iconType != 0) {
            LineIconView ic = new LineIconView(this, iconType, fg, 2.0f);
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(17), dp(17));
            icLp.rightMargin = dp(7);
            btn.addView(ic, icLp);
        }

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTypeface(TF_SEMIBOLD);
        tv.setSingleLine(true);
        btn.addView(tv);
        return btn;
    }

    private FrameLayout buildSettingsOverlay() {
        FrameLayout root = new FrameLayout(this);
        root.setClickable(true);
        root.setFocusable(true);

        settingsBackdrop = new View(this);
        settingsBackdrop.setBackgroundColor(0xB8000000);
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
        settingsSheet.setPadding(dp(16), 0, dp(16), 0);
        settingsSheet.setElevation(dp(16));
        settingsSheet.setBackground(pillBg(C_M3_SHEET, 0xFF282828, 28));

        LinearLayout dragHeader = new LinearLayout(this);
        dragHeader.setOrientation(LinearLayout.VERTICAL);

        View grabber = new View(this);
        GradientDrawable grabBg = new GradientDrawable();
        grabBg.setColor(0x4DFFFFFF);
        grabBg.setCornerRadius(dp(2));
        grabber.setBackground(grabBg);
        LinearLayout.LayoutParams grabLp = new LinearLayout.LayoutParams(dp(36), dp(4));
        grabLp.gravity = Gravity.CENTER_HORIZONTAL;
        grabLp.topMargin = dp(10);
        grabLp.bottomMargin = dp(14);
        dragHeader.addView(grabber, grabLp);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(4), 0, 0, 0);

        TextView title = new TextView(this);
        title.setText("Settings");
        title.setTextColor(C_M3_ON_SURFACE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f);
        title.setTypeface(TF_SEMIBOLD);
        title.setLetterSpacing(-0.01f);
        header.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        FrameLayout btnClose = new FrameLayout(this);
        btnClose.setClickable(true);
        btnClose.setFocusable(true);
        btnClose.setContentDescription("Close settings");
        btnClose.setBackground(ripplePill(C_M3_CARD_HI, 0xFF343434, 1f, 19f, false));
        LineIconView closeIcon = new LineIconView(this, LineIconView.ICON_CLOSE, C_M3_ON_SURFACE, 2.0f);
        FrameLayout.LayoutParams closeIcLp = new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER);
        btnClose.addView(closeIcon, closeIcLp);
        btnClose.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            closeSettings();
        });
        header.addView(btnClose, new LinearLayout.LayoutParams(dp(38), dp(38)));

        dragHeader.addView(header, lpMatchWrap(0, 0, 0, dp(14)));
        attachSheetDragDismiss(dragHeader);
        settingsSheet.addView(dragHeader, lpMatchWrap(0, 0, 0, 0));

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);

        // --- Card 1: Primary controls (DNS / Lanes / Bypass apps) ---
        LinearLayout primaryCard = new LinearLayout(this);
        primaryCard.setOrientation(LinearLayout.VERTICAL);
        primaryCard.setBackground(pillBg(C_M3_CARD, 0xFF282828, 22));

        // DNS collapsible row
        LinearLayout dnsRow = new LinearLayout(this);
        dnsRow.setOrientation(LinearLayout.HORIZONTAL);
        dnsRow.setGravity(Gravity.CENTER_VERTICAL);
        dnsRow.setMinimumHeight(dp(64));
        dnsRow.setPadding(dp(14), dp(11), dp(14), dp(11));
        dnsRow.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, 22f, 22f, 0f, 0f, false));

        dnsRow.addView(makeIconBadge(LineIconView.ICON_GLOBE), makeBadgeLp());

        LinearLayout dnsTextCol = new LinearLayout(this);
        dnsTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView dnsTitle = new TextView(this);
        dnsTitle.setText("DNS");
        dnsTitle.setTextColor(C_M3_ON_SURFACE);
        dnsTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        dnsTitle.setTypeface(TF_MEDIUM);
        dnsTextCol.addView(dnsTitle);

        dnsSummaryText = new TextView(this);
        dnsSummaryText.setTextColor(C_MUTED);
        dnsSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        dnsSummaryText.setTypeface(TF_REGULAR);
        dnsSummaryText.setFontFeatureSettings("tnum");
        dnsSummaryText.setSingleLine(true);
        dnsSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        dnsTextCol.addView(dnsSummaryText, lpMatchWrap(0, dp(2), 0, 0));

        LinearLayout.LayoutParams dnsColLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        dnsColLp.rightMargin = dp(8);
        dnsRow.addView(dnsTextCol, dnsColLp);

        dnsChevron = new LineIconView(this, LineIconView.ICON_CHEVRON, C_MUTED, 2.0f);
        dnsRow.addView(dnsChevron, new LinearLayout.LayoutParams(dp(20), dp(20)));
        dnsRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            animateSettingsLayout();
            showDnsSection = !showDnsSection;
            refreshExpandSections();
        });
        primaryCard.addView(dnsRow, lpMatchWrap(0, 0, 0, 0));

        dnsExpandBox = new LinearLayout(this);
        dnsExpandBox.setOrientation(LinearLayout.VERTICAL);
        dnsExpandBox.setVisibility(View.GONE);
        dnsExpandBox.setPadding(dp(14), dp(2), dp(14), dp(14));

        HorizontalScrollView dnsPresetScroll = new HorizontalScrollView(this);
        dnsPresetScroll.setHorizontalScrollBarEnabled(false);
        dnsPresetScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout dnsPresetRow = new LinearLayout(this);
        dnsPresetRow.setOrientation(LinearLayout.HORIZONTAL);
        dnsPresetRow.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < DNS_KEYS.length; i++) {
            final String key = DNS_KEYS[i];
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(14), 0, dp(14), 0);
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                onSelectDnsPreset(key);
            });

            LineIconView check = new LineIconView(this, LineIconView.ICON_CHECK, C_BG, 2.2f);
            check.setVisibility(View.GONE);
            LinearLayout.LayoutParams chkLp = new LinearLayout.LayoutParams(dp(15), dp(15));
            chkLp.rightMargin = dp(6);
            chip.addView(check, chkLp);

            TextView lbl = new TextView(this);
            lbl.setText(DNS_LABELS[i]);
            lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            lbl.setTypeface(TF_MEDIUM);
            lbl.setSingleLine(true);
            chip.addView(lbl);

            dnsPresetBtns[i] = chip;
            dnsPresetChecks[i] = check;
            dnsPresetTexts[i] = lbl;

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(38));
            if (i > 0) lp.leftMargin = dp(8);
            dnsPresetRow.addView(chip, lp);
        }
        dnsPresetScroll.addView(dnsPresetRow);
        dnsExpandBox.addView(dnsPresetScroll, lpMatchWrap(0, 0, 0, 0));

        customDnsBox = new LinearLayout(this);
        customDnsBox.setOrientation(LinearLayout.VERTICAL);
        customDnsBox.setVisibility(View.GONE);
        customDnsBox.setPadding(0, dp(12), 0, 0);

        inputDnsV4Primary = addM3InputField(customDnsBox, "IPv4 primary", "1.1.1.1",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, false);
        inputDnsV4Secondary = addM3InputField(customDnsBox, "IPv4 secondary", "1.0.0.1",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, true);
        inputDnsV6 = addM3InputField(customDnsBox, "IPv6", "2606:4700:4700::1111",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, true);
        dnsExpandBox.addView(customDnsBox, lpMatchWrap(0, 0, 0, 0));
        primaryCard.addView(dnsExpandBox, lpMatchWrap(0, 0, 0, 0));

        primaryCard.addView(makeCardDivider(dp(64), dp(14)));

        // Lanes section with full-width M3 segmented button
        LinearLayout lanesBlock = new LinearLayout(this);
        lanesBlock.setOrientation(LinearLayout.VERTICAL);
        lanesBlock.setPadding(dp(14), dp(12), dp(14), dp(14));

        LinearLayout lanesHdr = new LinearLayout(this);
        lanesHdr.setOrientation(LinearLayout.HORIZONTAL);
        lanesHdr.setGravity(Gravity.CENTER_VERTICAL);
        lanesHdr.addView(makeIconBadge(LineIconView.ICON_LANES), makeBadgeLp());

        LinearLayout lanesTextCol = new LinearLayout(this);
        lanesTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView lanesTitle = new TextView(this);
        lanesTitle.setText("Lanes");
        lanesTitle.setTextColor(C_M3_ON_SURFACE);
        lanesTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        lanesTitle.setTypeface(TF_MEDIUM);
        lanesTextCol.addView(lanesTitle);

        TextView lanesSub = new TextView(this);
        lanesSub.setText("Parallel tunnel paths");
        lanesSub.setTextColor(C_MUTED);
        lanesSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        lanesSub.setTypeface(TF_REGULAR);
        lanesTextCol.addView(lanesSub, lpMatchWrap(0, dp(2), 0, 0));

        lanesHdr.addView(lanesTextCol, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        laneValueBadge = new TextView(this);
        laneValueBadge.setTextColor(C_M3_ON_SURFACE);
        laneValueBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        laneValueBadge.setTypeface(TF_SEMIBOLD);
        laneValueBadge.setFontFeatureSettings("tnum");
        laneValueBadge.setGravity(Gravity.CENTER);
        laneValueBadge.setPadding(dp(10), dp(4), dp(10), dp(4));
        laneValueBadge.setBackground(pillBg(C_M3_BADGE, 0xFF353535, 12));
        lanesHdr.addView(laneValueBadge);
        lanesBlock.addView(lanesHdr, lpMatchWrap(0, 0, 0, dp(12)));

        LinearLayout laneTrack = new LinearLayout(this);
        laneTrack.setOrientation(LinearLayout.HORIZONTAL);
        laneTrack.setGravity(Gravity.CENTER_VERTICAL);
        laneTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        laneTrack.setBackground(pillBg(0xFF252525, 0xFF343434, 22));
        for (int i = 0; i < LANE_OPTIONS.length; i++) {
            final int val = LANE_OPTIONS[i];
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(0xFF3D3D3D);
                LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(dp(1), dp(16));
                laneDividers[i - 1] = sep;
                laneTrack.addView(sep, sepLp);
            }
            TextView b = new TextView(this);
            b.setText(String.valueOf(val));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            b.setTypeface(TF_SEMIBOLD);
            b.setFontFeatureSettings("tnum");
            b.setGravity(Gravity.CENTER);
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                onSelectLanes(val);
            });
            laneBtns[i] = b;
            laneTrack.addView(b, new LinearLayout.LayoutParams(0, dp(38), 1f));
        }
        lanesBlock.addView(laneTrack, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        primaryCard.addView(lanesBlock, lpMatchWrap(0, 0, 0, 0));

        primaryCard.addView(makeCardDivider(dp(64), dp(14)));

        // Bypass apps row
        LinearLayout bypassRow = new LinearLayout(this);
        bypassRow.setOrientation(LinearLayout.HORIZONTAL);
        bypassRow.setGravity(Gravity.CENTER_VERTICAL);
        bypassRow.setMinimumHeight(dp(64));
        bypassRow.setPadding(dp(14), dp(11), dp(14), dp(11));
        bypassRow.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, 0f, 0f, 22f, 22f, false));

        bypassRow.addView(makeIconBadge(LineIconView.ICON_APPS), makeBadgeLp());

        LinearLayout bypassTextCol = new LinearLayout(this);
        bypassTextCol.setOrientation(LinearLayout.VERTICAL);

        TextView bypassTitle = new TextView(this);
        bypassTitle.setText("Bypass apps");
        bypassTitle.setTextColor(C_M3_ON_SURFACE);
        bypassTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        bypassTitle.setTypeface(TF_MEDIUM);
        bypassTextCol.addView(bypassTitle);

        bypassSummaryText = new TextView(this);
        bypassSummaryText.setTextColor(C_MUTED);
        bypassSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        bypassSummaryText.setTypeface(TF_REGULAR);
        bypassSummaryText.setFontFeatureSettings("tnum");
        bypassSummaryText.setSingleLine(true);
        bypassSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        bypassTextCol.addView(bypassSummaryText, lpMatchWrap(0, dp(2), 0, 0));

        LinearLayout.LayoutParams bpColLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        bpColLp.rightMargin = dp(8);
        bypassRow.addView(bypassTextCol, bpColLp);

        bypassCountBadge = new TextView(this);
        bypassCountBadge.setTextColor(C_BG);
        bypassCountBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        bypassCountBadge.setTypeface(TF_BOLD);
        bypassCountBadge.setFontFeatureSettings("tnum");
        bypassCountBadge.setGravity(Gravity.CENTER);
        bypassCountBadge.setMinWidth(dp(24));
        bypassCountBadge.setPadding(dp(8), dp(2), dp(8), dp(2));
        bypassCountBadge.setBackground(pillBg(C_WHITE, C_WHITE, 12));
        bypassCountBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams bpBadgeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(24));
        bpBadgeLp.rightMargin = dp(8);
        bypassRow.addView(bypassCountBadge, bpBadgeLp);

        bypassRow.addView(new LineIconView(this, LineIconView.ICON_CHEVRON, C_MUTED, 2.0f),
                new LinearLayout.LayoutParams(dp(20), dp(20)));
        bypassRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            showBypassAppsDialog();
        });
        primaryCard.addView(bypassRow, lpMatchWrap(0, 0, 0, 0));

        content.addView(primaryCard, lpMatchWrap(0, 0, 0, dp(10)));

        // --- Card 2: Advanced disclosure ---
        LinearLayout advancedCard = new LinearLayout(this);
        advancedCard.setOrientation(LinearLayout.VERTICAL);
        advancedCard.setBackground(pillBg(C_M3_CARD, 0xFF282828, 22));

        advRow = new LinearLayout(this);
        advRow.setOrientation(LinearLayout.HORIZONTAL);
        advRow.setGravity(Gravity.CENTER_VERTICAL);
        advRow.setMinimumHeight(dp(62));
        advRow.setPadding(dp(14), dp(10), dp(14), dp(10));
        advRow.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, 22f, 22f, 22f, 22f, false));

        advRow.addView(makeIconBadge(LineIconView.ICON_TUNE), makeBadgeLp());

        LinearLayout advTextCol = new LinearLayout(this);
        advTextCol.setOrientation(LinearLayout.VERTICAL);

        advancedTitleText = new TextView(this);
        advancedTitleText.setText("Advanced");
        advancedTitleText.setTextColor(C_M3_ON_SURFACE);
        advancedTitleText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        advancedTitleText.setTypeface(TF_MEDIUM);
        advTextCol.addView(advancedTitleText);

        advancedSummaryText = new TextView(this);
        advancedSummaryText.setTextColor(C_MUTED);
        advancedSummaryText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        advancedSummaryText.setTypeface(TF_REGULAR);
        advancedSummaryText.setFontFeatureSettings("tnum");
        advancedSummaryText.setSingleLine(true);
        advancedSummaryText.setEllipsize(TextUtils.TruncateAt.END);
        advTextCol.addView(advancedSummaryText, lpMatchWrap(0, dp(2), 0, 0));

        LinearLayout.LayoutParams advColLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        advColLp.rightMargin = dp(8);
        advRow.addView(advTextCol, advColLp);

        advancedChevron = new LineIconView(this, LineIconView.ICON_CHEVRON, C_MUTED, 2.0f);
        advRow.addView(advancedChevron, new LinearLayout.LayoutParams(dp(20), dp(20)));
        advRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            animateSettingsLayout();
            showAdvancedSection = !showAdvancedSection;
            refreshExpandSections();
        });
        advancedCard.addView(advRow, lpMatchWrap(0, 0, 0, 0));

        advancedExpandBox = new LinearLayout(this);
        advancedExpandBox.setOrientation(LinearLayout.VERTICAL);
        advancedExpandBox.setVisibility(View.GONE);

        advancedExpandBox.addView(makeCardDivider(dp(14), dp(14)));

        // Port (M3 outlined rounded field)
        inputSocksPort = makeM3PortInput();
        LinearLayout portRow = makeM3ControlRow("SOCKS port", "Local proxy port", inputSocksPort, 60);
        portRow.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, 0f, 0f, 0f, 0f, false));
        portRow.setOnClickListener(v -> {
            inputSocksPort.requestFocus();
            inputSocksPort.setSelection(inputSocksPort.getText().length());
            showKeyboard(inputSocksPort);
        });
        advancedExpandBox.addView(portRow);

        advancedExpandBox.addView(makeCardDivider(dp(14), dp(14)));

        // MTU (full-width M3 segmented button)
        LinearLayout mtuBlock = new LinearLayout(this);
        mtuBlock.setOrientation(LinearLayout.VERTICAL);
        mtuBlock.setPadding(dp(14), dp(11), dp(14), dp(12));

        LinearLayout mtuHdr = new LinearLayout(this);
        mtuHdr.setOrientation(LinearLayout.HORIZONTAL);
        mtuHdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView mtuLabel = new TextView(this);
        mtuLabel.setText("MTU");
        mtuLabel.setTextColor(C_M3_ON_SURFACE);
        mtuLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        mtuLabel.setTypeface(TF_MEDIUM);
        mtuHdr.addView(mtuLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        mtuValueText = new TextView(this);
        mtuValueText.setTextColor(C_MUTED);
        mtuValueText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        mtuValueText.setTypeface(TF_REGULAR);
        mtuValueText.setFontFeatureSettings("tnum");
        mtuHdr.addView(mtuValueText);
        mtuBlock.addView(mtuHdr, lpMatchWrap(0, 0, 0, dp(9)));

        LinearLayout mtuTrack = new LinearLayout(this);
        mtuTrack.setOrientation(LinearLayout.HORIZONTAL);
        mtuTrack.setGravity(Gravity.CENTER_VERTICAL);
        mtuTrack.setPadding(dp(3), dp(3), dp(3), dp(3));
        mtuTrack.setBackground(pillBg(0xFF252525, 0xFF343434, 21));
        for (int i = 0; i < MTU_OPTIONS.length; i++) {
            final int val = MTU_OPTIONS[i];
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(0xFF3D3D3D);
                LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(dp(1), dp(16));
                mtuDividers[i - 1] = sep;
                mtuTrack.addView(sep, sepLp);
            }
            TextView b = new TextView(this);
            b.setText(String.valueOf(val));
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            b.setTypeface(TF_SEMIBOLD);
            b.setFontFeatureSettings("tnum");
            b.setGravity(Gravity.CENTER);
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                onSelectMtu(val);
            });
            mtuBtns[i] = b;
            mtuTrack.addView(b, new LinearLayout.LayoutParams(0, dp(36), 1f));
        }
        mtuBlock.addView(mtuTrack, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(42)));
        advancedExpandBox.addView(mtuBlock, lpMatchWrap(0, 0, 0, 0));

        advancedExpandBox.addView(makeCardDivider(dp(14), dp(14)));

        // IPv6 M3 switch row
        switchIpv6 = new M3SwitchView(this);
        LinearLayout ipv6Row = makeM3ControlRow("IPv6", "Dual-stack routing", switchIpv6, 60);
        ipv6Row.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, 0f, 0f, 0f, 0f, false));
        ipv6Row.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            onToggleIpv6();
        });
        advancedExpandBox.addView(ipv6Row);

        advancedExpandBox.addView(makeCardDivider(dp(14), dp(14)));

        // QUIC M3 switch row
        switchQuic = new M3SwitchView(this);
        LinearLayout quicRow = makeM3ControlRow("QUIC", "Allow UDP transport", switchQuic, 60);
        quicRow.setBackground(rippleCorners(0x00000000, 0x00000000, 0f, 0f, 0f, 22f, 22f, false));
        quicRow.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            hideKeyboard();
            onToggleQuic();
        });
        advancedExpandBox.addView(quicRow);

        advancedCard.addView(advancedExpandBox, lpMatchWrap(0, 0, 0, 0));
        content.addView(advancedCard, lpMatchWrap(0, 0, 0, 0));

        // --- Footer with M3 tonal Reset button ---
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(dp(4), 0, 0, 0);

        TextView ver = new TextView(this);
        ver.setText("Version " + getAppVersionName());
        ver.setTextColor(C_DIM);
        ver.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        ver.setTypeface(TF_MEDIUM);
        ver.setFontFeatureSettings("tnum");
        footer.addView(ver, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        btnResetSettings = new LinearLayout(this);
        btnResetSettings.setOrientation(LinearLayout.HORIZONTAL);
        btnResetSettings.setGravity(Gravity.CENTER_VERTICAL);
        btnResetSettings.setPadding(dp(14), 0, dp(16), 0);
        btnResetSettings.setClickable(true);
        btnResetSettings.setFocusable(true);
        btnResetSettings.setOnClickListener(v -> {
            if (!hasCustomSettings()) return;
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            onResetDefaults();
        });

        resetIcon = new LineIconView(this, LineIconView.ICON_RESET, C_M3_ON_SURFACE, 2.0f);
        LinearLayout.LayoutParams rstIcLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        rstIcLp.rightMargin = dp(7);
        btnResetSettings.addView(resetIcon, rstIcLp);

        resetLabel = new TextView(this);
        resetLabel.setText("Reset");
        resetLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        resetLabel.setTypeface(TF_SEMIBOLD);
        btnResetSettings.addView(resetLabel);

        footer.addView(btnResetSettings, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)));

        content.addView(footer, lpMatchWrap(0, dp(14), 0, dp(16)));

        scroll.addView(content, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        settingsSheet.addView(scroll, lpMatchWrap(0, 0, 0, 0));

        FrameLayout.LayoutParams sheetLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        sheetLp.leftMargin = dp(10);
        sheetLp.rightMargin = dp(10);
        sheetLp.bottomMargin = dp(10);
        sheetLp.topMargin = dp(40);
        root.addView(settingsSheet, sheetLp);

        return root;
    }

    private void attachSheetDragDismiss(View handle) {
        attachBottomSheetDrag(handle, settingsSheet, settingsBackdrop, this::closeSettings);
    }

    private void attachBottomSheetDrag(View handle, View sheet, View backdrop, Runnable onDismiss) {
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
                        sheet.setTranslationY(clamped);
                        float fade = Math.max(0.25f, 1f - clamped / (dp(320) * 1f));
                        backdrop.setAlpha(fade);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (dragging[0]) {
                        float dy = ev.getRawY() - downY[0];
                        if (dy > dp(64)) {
                            onDismiss.run();
                        } else {
                            sheet.animate().translationY(0f).setDuration(200)
                                    .setInterpolator(new DecelerateInterpolator()).start();
                            backdrop.animate().alpha(1f).setDuration(200).start();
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

    private FrameLayout makeIconBadge(int iconType) {
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(pillBg(C_M3_BADGE, 0xFF333333, 12));
        LineIconView icon = new LineIconView(this, iconType, C_M3_ON_SURFACE, 1.9f);
        badge.addView(icon, new FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER));
        return badge;
    }

    private LinearLayout.LayoutParams makeBadgeLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(36), dp(36));
        lp.rightMargin = dp(12);
        return lp;
    }

    private View makeCardDivider(int marginStartPx, int marginEndPx) {
        View v = new View(this);
        v.setBackgroundColor(C_M3_DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMargins(marginStartPx, 0, marginEndPx, 0);
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout makeM3ControlRow(String title, String subtitle, View control, int heightDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(heightDp));
        row.setPadding(dp(14), dp(9), dp(14), dp(9));

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(C_M3_ON_SURFACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        t.setTypeface(TF_MEDIUM);
        textCol.addView(t);

        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = new TextView(this);
            sub.setText(subtitle);
            sub.setTextColor(C_MUTED);
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            sub.setTypeface(TF_REGULAR);
            textCol.addView(sub, lpMatchWrap(0, dp(2), 0, 0));
        }

        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.rightMargin = dp(12);
        row.addView(textCol, labelLp);
        row.addView(control);
        return row;
    }

    private EditText makeM3PortInput() {
        EditText et = new EditText(this);
        et.setHint("1080");
        et.setHintTextColor(C_DIM);
        et.setTextColor(C_M3_ON_SURFACE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        et.setTypeface(TF_SEMIBOLD);
        et.setFontFeatureSettings("tnum");
        et.setGravity(Gravity.CENTER);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_NUMBER);
        et.setPadding(dp(12), dp(6), dp(12), dp(6));
        et.setBackground(fieldBg(false));
        et.setOnFocusChangeListener((v, hasFocus) -> et.setBackground(fieldBg(hasFocus)));
        et.setLayoutParams(new LinearLayout.LayoutParams(dp(96), dp(44)));
        return et;
    }

    private EditText addM3InputField(LinearLayout parent, String label, String hint, int inputType, boolean topGap) {
        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(C_MUTED);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        lbl.setTypeface(TF_MEDIUM);
        parent.addView(lbl, lpMatchWrap(dp(2), topGap ? dp(10) : 0, 0, dp(5)));

        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(C_DIM);
        et.setTextColor(C_M3_ON_SURFACE);
        et.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        et.setTypeface(TF_MEDIUM);
        et.setFontFeatureSettings("tnum");
        et.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        et.setSingleLine(true);
        et.setInputType(inputType);
        et.setPadding(dp(14), dp(10), dp(14), dp(10));
        et.setBackground(fieldBg(false));
        et.setOnFocusChangeListener((v, hasFocus) -> et.setBackground(fieldBg(hasFocus)));
        parent.addView(et, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));
        return et;
    }

    private GradientDrawable fieldBg(boolean focused) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(C_M3_FIELD);
        d.setCornerRadius(dp(14));
        d.setStroke(dp(focused ? 1.8f : 1.1f), focused ? C_WHITE : C_M3_OUTLINE);
        return d;
    }

    private void animateSettingsLayout() {
        AutoTransition tr = new AutoTransition();
        tr.setDuration(200L);
        tr.setInterpolator(new DecelerateInterpolator(1.6f));
        TransitionManager.beginDelayedTransition(settingsSheet, tr);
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
        animateSettingsLayout();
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
        dnsChevron.animate().rotation(showDnsSection ? 90f : 0f).setDuration(200L)
                .setInterpolator(new OvershootInterpolator(1.1f)).start();

        advancedExpandBox.setVisibility(showAdvancedSection ? View.VISIBLE : View.GONE);
        advancedTitleText.setTextColor(C_M3_ON_SURFACE);
        advancedSummaryText.setVisibility(showAdvancedSection ? View.GONE : View.VISIBLE);
        advRow.setBackground(rippleCorners(0x00000000, 0x00000000, 0f,
                22f, 22f, showAdvancedSection ? 0f : 22f, showAdvancedSection ? 0f : 22f, false));
        advancedChevron.animate().rotation(showAdvancedSection ? 90f : 0f).setDuration(200L)
                .setInterpolator(new OvershootInterpolator(1.1f)).start();
    }

    private void refreshSettingsViews() {
        refreshSettingsViews(false);
    }

    private void refreshSettingsViews(boolean animate) {
        String preset = store.getDnsPreset();
        String presetLabel = "Cloudflare";
        for (int i = 0; i < DNS_KEYS.length; i++) {
            boolean active = DNS_KEYS[i].equals(preset);
            if (active) presetLabel = DNS_LABELS[i];
            dnsPresetChecks[i].setVisibility(active ? View.VISIBLE : View.GONE);
            dnsPresetTexts[i].setTextColor(active ? C_BG : C_M3_ON_SURFACE);
            dnsPresetTexts[i].setTypeface(active ? TF_SEMIBOLD : TF_MEDIUM);
            dnsPresetBtns[i].setPadding(dp(active ? 11 : 14), 0, dp(14), 0);
            dnsPresetBtns[i].setBackground(active
                    ? ripplePill(C_WHITE, C_WHITE, 0f, 12f, true)
                    : ripplePill(0xFF232323, C_M3_OUTLINE, 1f, 12f, false));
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
        int activeLaneIdx = -1;
        for (int i = 0; i < LANE_OPTIONS.length; i++) {
            boolean active = (LANE_OPTIONS[i] == curLanes);
            if (active) activeLaneIdx = i;
            laneBtns[i].setTextColor(active ? C_BG : 0xFFCFCFCF);
            laneBtns[i].setTypeface(active ? TF_BOLD : TF_MEDIUM);
            laneBtns[i].setBackground(active
                    ? ripplePill(C_WHITE, C_WHITE, 0f, 19f, true)
                    : ripplePill(0x00000000, 0x00000000, 0f, 19f, false));
        }
        for (int i = 0; i < laneDividers.length; i++) {
            boolean hide = (i == activeLaneIdx || i + 1 == activeLaneIdx);
            laneDividers[i].setVisibility(hide ? View.INVISIBLE : View.VISIBLE);
        }
        laneValueBadge.setText(String.valueOf(curLanes));

        int curMtu = store.getMtu();
        int activeMtuIdx = -1;
        for (int i = 0; i < MTU_OPTIONS.length; i++) {
            boolean active = (MTU_OPTIONS[i] == curMtu);
            if (active) activeMtuIdx = i;
            mtuBtns[i].setTextColor(active ? C_BG : 0xFFCFCFCF);
            mtuBtns[i].setTypeface(active ? TF_BOLD : TF_MEDIUM);
            mtuBtns[i].setBackground(active
                    ? ripplePill(C_WHITE, C_WHITE, 0f, 18f, true)
                    : ripplePill(0x00000000, 0x00000000, 0f, 18f, false));
        }
        for (int i = 0; i < mtuDividers.length; i++) {
            boolean hide = (i == activeMtuIdx || i + 1 == activeMtuIdx);
            mtuDividers[i].setVisibility(hide ? View.INVISIBLE : View.VISIBLE);
        }
        mtuValueText.setText(curMtu + " bytes");

        switchQuic.setChecked(store.isQuicEnabled(), animate);
        switchIpv6.setChecked(store.isIpv6Enabled(), animate);

        int bypassCount = store.getBypassApps().size();
        bypassSummaryText.setText(bypassCount == 0
                ? "No excluded apps"
                : (bypassCount == 1 ? "1 app excluded" : bypassCount + " apps excluded"));
        bypassSummaryText.setTextColor(bypassCount > 0 ? C_M3_ON_SURFACE : C_MUTED);
        if (bypassCount > 0) {
            bypassCountBadge.setText(String.valueOf(bypassCount));
            bypassCountBadge.setVisibility(View.VISIBLE);
        } else {
            bypassCountBadge.setVisibility(View.GONE);
        }

        if (!inputSocksPort.hasFocus()) {
            inputSocksPort.setText(String.valueOf(store.getSocksPort()));
        }

        StringBuilder adv = new StringBuilder();
        adv.append(":").append(store.getSocksPort()).append(" \u00B7 MTU ").append(curMtu);
        if (store.isIpv6Enabled()) adv.append(" \u00B7 IPv6");
        if (store.isQuicEnabled()) adv.append(" \u00B7 QUIC");
        advancedSummaryText.setText(adv.toString());

        boolean custom = hasCustomSettings();
        btnResetSettings.setEnabled(custom);
        btnResetSettings.setBackground(custom
                ? ripplePill(C_M3_CARD_HI, 0xFF383838, 1f, 19f, false)
                : pillBg(0xFF171717, 0xFF242424, 19));
        resetIcon.setColor(custom ? C_M3_ON_SURFACE : C_DIM);
        resetLabel.setTextColor(custom ? C_M3_ON_SURFACE : C_DIM);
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
        box.setPadding(dp(20), dp(20), dp(20), dp(18));
        box.setBackground(pillBg(C_M3_SHEET, 0xFF2E2E2E, 26));

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("Bypass apps");
        title.setTextColor(C_M3_ON_SURFACE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(TF_SEMIBOLD);
        hdr.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView selBadge = new TextView(this);
        selBadge.setTextColor(C_MUTED);
        selBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        selBadge.setTypeface(TF_MEDIUM);
        selBadge.setFontFeatureSettings("tnum");
        selBadge.setText(selected.size() + " selected");
        hdr.addView(selBadge);

        TextView clearBtn = new TextView(this);
        clearBtn.setText("Clear");
        clearBtn.setTextColor(C_M3_ON_SURFACE);
        clearBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        clearBtn.setTypeface(TF_SEMIBOLD);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setPadding(dp(12), 0, dp(12), 0);
        clearBtn.setBackground(ripplePill(C_M3_CARD_HI, 0xFF363636, 1f, 16f, false));
        LinearLayout.LayoutParams clrLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        clrLp.leftMargin = dp(10);
        hdr.addView(clearBtn, clrLp);

        box.addView(hdr, lpMatchWrap(0, 0, 0, dp(12)));

        EditText search = new EditText(this);
        search.setHint("Search apps...");
        search.setHintTextColor(C_DIM);
        search.setTextColor(C_M3_ON_SURFACE);
        search.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        search.setTypeface(TF_REGULAR);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setPadding(dp(14), dp(10), dp(14), dp(10));
        search.setBackground(fieldBg(false));
        search.setOnFocusChangeListener((v, hasFocus) -> search.setBackground(fieldBg(hasFocus)));
        box.addView(search, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

        LinearLayout.LayoutParams searchSpace = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(310));
        searchSpace.topMargin = dp(12);

        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(false);
        LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);

        TextView loading = new TextView(this);
        loading.setText("Loading apps...");
        loading.setTextColor(C_MUTED);
        loading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        loading.setTypeface(TF_MEDIUM);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(0, dp(28), 0, dp(28));
        listContainer.addView(loading, lpMatchWrap(0, 0, 0, 0));

        listScroll.addView(listContainer, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        box.addView(listScroll, searchSpace);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        TextView btnCancel = new TextView(this);
        btnCancel.setText("Cancel");
        btnCancel.setTextColor(C_MUTED);
        btnCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btnCancel.setTypeface(TF_SEMIBOLD);
        btnCancel.setGravity(Gravity.CENTER);
        btnCancel.setPadding(dp(16), 0, dp(16), 0);
        btnCancel.setBackground(ripplePill(0x00000000, 0x00000000, 0f, 20f, false));
        actions.addView(btnCancel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));

        TextView btnSave = new TextView(this);
        btnSave.setText("Save");
        btnSave.setTextColor(C_BG);
        btnSave.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btnSave.setTypeface(TF_SEMIBOLD);
        btnSave.setGravity(Gravity.CENTER);
        btnSave.setPadding(dp(22), 0, dp(22), 0);
        btnSave.setBackground(ripplePill(C_WHITE, C_WHITE, 0f, 20f, true));
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
        saveLp.leftMargin = dp(8);
        actions.addView(btnSave, saveLp);

        box.addView(actions, lpMatchWrap(0, dp(14), 0, 0));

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
                row.setMinimumHeight(dp(56));
                row.setPadding(dp(14), dp(10), dp(12), dp(10));
                row.setBackground(ripplePill(
                        isSel ? 0xFF232323 : C_M3_CARD,
                        isSel ? 0xFF474747 : 0xFF262626,
                        1f, 16f, false));

                LinearLayout info = new LinearLayout(this);
                info.setOrientation(LinearLayout.VERTICAL);

                TextView name = new TextView(this);
                name.setText(item.label);
                name.setTextColor(C_M3_ON_SURFACE);
                name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                name.setTypeface(TF_MEDIUM);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(name);

                TextView pkgTv = new TextView(this);
                pkgTv.setText(item.pkg);
                pkgTv.setTextColor(C_DIM);
                pkgTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                pkgTv.setTypeface(TF_REGULAR);
                pkgTv.setSingleLine(true);
                pkgTv.setEllipsize(TextUtils.TruncateAt.END);
                info.addView(pkgTv, lpMatchWrap(0, dp(2), 0, 0));

                LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                infoLp.rightMargin = dp(10);
                row.addView(info, infoLp);

                TextView statePill = new TextView(this);
                statePill.setText(isSel ? "Bypass" : "VPN");
                statePill.setTextColor(isSel ? C_BG : C_MUTED);
                statePill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
                statePill.setTypeface(TF_SEMIBOLD);
                statePill.setGravity(Gravity.CENTER);
                statePill.setPadding(dp(11), dp(5), dp(11), dp(5));
                statePill.setBackground(pillBg(
                        isSel ? C_WHITE : C_M3_CARD_HI,
                        isSel ? C_WHITE : 0xFF383838,
                        14));
                row.addView(statePill);

                row.setOnClickListener(v -> {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    boolean nowSel;
                    if (selected.contains(item.pkg)) {
                        selected.remove(item.pkg);
                        nowSel = false;
                    } else {
                        selected.add(item.pkg);
                        nowSel = true;
                    }
                    row.setBackground(ripplePill(
                            nowSel ? 0xFF232323 : C_M3_CARD,
                            nowSel ? 0xFF474747 : 0xFF262626,
                            1f, 16f, false));
                    statePill.setText(nowSel ? "Bypass" : "VPN");
                    statePill.setTextColor(nowSel ? C_BG : C_MUTED);
                    statePill.setBackground(pillBg(
                            nowSel ? C_WHITE : C_M3_CARD_HI,
                            nowSel ? C_WHITE : 0xFF383838,
                            14));
                    selBadge.setText(selected.size() + " selected");
                });

                listContainer.addView(row, lpMatchWrap(0, 0, 0, dp(8)));
            }
            if (shown == 0) {
                TextView empty = new TextView(this);
                empty.setText("No apps found");
                empty.setTextColor(C_DIM);
                empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                empty.setTypeface(TF_MEDIUM);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, dp(28), 0, dp(28));
                listContainer.addView(empty, lpMatchWrap(0, 0, 0, 0));
            }
        };

        clearBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            selected.clear();
            selBadge.setText("0 selected");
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

    private TextView addMetricCell(LinearLayout parent, String label, int iconType, String initial) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);

        LinearLayout labelRow = new LinearLayout(this);
        labelRow.setOrientation(LinearLayout.HORIZONTAL);
        labelRow.setGravity(Gravity.CENTER);

        LineIconView icon = new LineIconView(this, iconType, C_MUTED, 1.9f);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(13), dp(13));
        icLp.rightMargin = dp(4);
        labelRow.addView(icon, icLp);

        TextView lbl = new TextView(this);
        lbl.setText(label);
        lbl.setTextColor(C_MUTED);
        lbl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        lbl.setTypeface(TF_MEDIUM);
        lbl.setSingleLine(true);
        labelRow.addView(lbl);
        cell.addView(labelRow);

        TextView val = new TextView(this);
        val.setText(initial);
        val.setTextColor(C_MUTED);
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        val.setTypeface(TF_SEMIBOLD);
        val.setFontFeatureSettings("tnum");
        val.setGravity(Gravity.CENTER);
        val.setSingleLine(true);
        LinearLayout.LayoutParams valLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        valLp.topMargin = dp(4);
        cell.addView(val, valLp);

        parent.addView(cell, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        return val;
    }

    private View makeDivider() {
        View v = new View(this);
        v.setBackgroundColor(0xFF2F2F2F);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(28));
        v.setLayoutParams(lp);
        return v;
    }

    private LinearLayout makeModeSegment(String text, int iconType, View.OnClickListener click, boolean isVpn) {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setGravity(Gravity.CENTER);
        seg.setClickable(true);
        seg.setFocusable(true);

        LineIconView icon = new LineIconView(this, iconType, C_MUTED, 2.0f);
        LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(16), dp(16));
        icLp.rightMargin = dp(7);
        seg.addView(icon, icLp);

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        tv.setTypeface(TF_SEMIBOLD);
        tv.setLetterSpacing(0.03f);
        tv.setSingleLine(true);
        seg.addView(tv);

        if (isVpn) {
            modeVpnIcon = icon;
            modeVpnText = tv;
        } else {
            modeSocksIcon = icon;
            modeSocksText = tv;
        }

        seg.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            click.onClick(v);
        });
        return seg;
    }

    private LinearLayout makeLogActionBtn(String text, int iconType, View.OnClickListener click) {
        LinearLayout btn = new LinearLayout(this);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(iconType != 0 ? 12 : 14), 0, dp(14), 0);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setBackground(ripplePill(C_M3_CARD_HI, 0xFF3A3A3A, 1f, 20f, false));
        btn.setOnClickListener(click);

        if (iconType != 0) {
            LineIconView icon = new LineIconView(this, iconType, C_M3_ON_SURFACE, 1.9f);
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(dp(15), dp(15));
            icLp.rightMargin = dp(6);
            btn.addView(icon, icLp);
        }

        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(C_M3_ON_SURFACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tv.setTypeface(TF_SEMIBOLD);
        tv.setSingleLine(true);
        btn.addView(tv);
        return btn;
    }

    private void animateSheetIn(FrameLayout overlay, View backdrop, View sheet) {
        overlay.setVisibility(View.VISIBLE);
        backdrop.setAlpha(0f);
        sheet.setAlpha(0f);
        sheet.setTranslationY(dp(340));
        backdrop.animate().alpha(1f).setDuration(200).start();
        sheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(250)
                .setInterpolator(new DecelerateInterpolator(2.1f))
                .start();
    }

    private void animateSheetOut(FrameLayout overlay, View backdrop, View sheet, Runnable onDone) {
        backdrop.animate().alpha(0f).setDuration(150).start();
        sheet.animate()
                .translationY(dp(340))
                .alpha(0f)
                .setDuration(165)
                .setInterpolator(new DecelerateInterpolator(1.4f))
                .withEndAction(() -> {
                    overlay.setVisibility(View.GONE);
                    if (onDone != null) onDone.run();
                })
                .start();
    }

    private void openLogs() {
        if (logsVisible) return;
        logsVisible = true;
        logsClosing = false;
        logToggleIcon.setColor(C_BG);
        btnLogToggle.setBackground(ripplePill(C_WHITE, C_WHITE, 0f, 21f, true));
        animateSheetIn(logsOverlay, logsBackdrop, logsSheet);
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void closeLogs() {
        if (!logsVisible || logsClosing) return;
        logsClosing = true;
        logsVisible = false;
        logToggleIcon.setColor(C_M3_ON_SURFACE);
        btnLogToggle.setBackground(ripplePill(0xFF1D1D1D, 0xFF333333, 1f, 21f, false));
        animateSheetOut(logsOverlay, logsBackdrop, logsSheet, () -> logsClosing = false);
    }

    private void openAddSheet() {
        if (addVisible) return;
        addVisible = true;
        addClosing = false;

        String clip = readClipboardText();
        boolean hasLink = clip != null && extractRtcmuxLink(clip) != null;
        addPasteSub.setText(hasLink ? "Clipboard rtcmux:// link ready" : "Import rtcmux:// from clipboard");
        addPasteSub.setTextColor(hasLink ? C_M3_ON_SURFACE : C_MUTED);

        ProfileStore.Entry sel = store.getSelected();
        if (sel != null) {
            addShareSection.setVisibility(View.VISIBLE);
            addShareSub.setText(sel.label + " \u00B7 QR code or link");
        } else {
            addShareSection.setVisibility(View.GONE);
        }

        animateSheetIn(addOverlay, addBackdrop, addSheet);
    }

    private void closeAddSheet() {
        if (!addVisible || addClosing) return;
        addClosing = true;
        addVisible = false;
        animateSheetOut(addOverlay, addBackdrop, addSheet, () -> addClosing = false);
    }

    private void openQrSheet(ProfileStore.Entry entry) {
        if (entry == null || qrVisible) return;
        qrEntry = entry;
        qrTitleText.setText(entry.label);
        qrSubText.setText(entry.summary != null && !entry.summary.isEmpty() ? entry.summary : "Scan to import server");
        try {
            qrCodeView.setQr(QrCode.encode(entry.link));
        } catch (Exception e) {
            toast("Link too long for QR");
            return;
        }
        qrVisible = true;
        qrClosing = false;
        animateSheetIn(qrOverlay, qrBackdrop, qrSheet);
    }

    private void closeQrSheet() {
        if (!qrVisible || qrClosing) return;
        qrClosing = true;
        qrVisible = false;
        animateSheetOut(qrOverlay, qrBackdrop, qrSheet, () -> qrClosing = false);
    }

    private void startQrScan() {
        Intent scan = new Intent("com.google.zxing.client.android.SCAN");
        scan.putExtra("SCAN_MODE", "QR_CODE_MODE");
        if (scan.resolveActivity(getPackageManager()) != null) {
            startActivityForResult(scan, REQ_SCAN_QR);
            return;
        }
        Intent cam = new Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
        if (cam.resolveActivity(getPackageManager()) != null) {
            toast("Point camera at QR — rtcmux:// opens automatically");
            startActivity(cam);
            return;
        }
        toast("No QR scanner installed");
    }

    private void startFileImport() {
        try {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"text/plain", "text/*", "application/octet-stream"});
            startActivityForResult(pick, REQ_IMPORT_FILE);
        } catch (Exception e) {
            toast("Cannot open file picker");
        }
    }

    private void importLinkFromUri(Uri uri) {
        if (uri == null) return;
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) {
                toast("Cannot read file");
                return;
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            int total = 0;
            while ((line = br.readLine()) != null && total < 16384) {
                sb.append(line).append('\n');
                total += line.length();
            }
            String found = extractRtcmuxLink(sb.toString());
            if (found != null) {
                tryImportLink(found);
            } else {
                toast("No rtcmux:// link in file");
            }
        } catch (Exception e) {
            toast("Failed to import file");
        }
    }

    private String readClipboardText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip() != null && cm.getPrimaryClip().getItemCount() > 0) {
            CharSequence cs = cm.getPrimaryClip().getItemAt(0).coerceToText(this);
            if (cs != null) return cs.toString().trim();
        }
        return null;
    }

    private static String extractRtcmuxLink(String text) {
        if (text == null) return null;
        int idx = text.indexOf("rtcmux://");
        if (idx < 0) return null;
        int end = idx;
        while (end < text.length()) {
            char c = text.charAt(end);
            if (c <= ' ' || c == '"' || c == '\'' || c == '<' || c == '>') break;
            end++;
        }
        String candidate = text.substring(idx, end).trim();
        return candidate.length() > "rtcmux://".length() ? candidate : null;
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
            btnModeVpn.setBackground(ripplePill(C_WHITE, C_WHITE, 0f, 20f, true));
            modeVpnIcon.setColor(C_BG);
            modeVpnText.setTextColor(C_BG);
            btnModeSocks.setBackground(ripplePill(0x00000000, 0x00000000, 0f, 20f, false));
            modeSocksIcon.setColor(C_MUTED);
            modeSocksText.setTextColor(C_MUTED);
        } else {
            btnModeSocks.setBackground(ripplePill(C_WHITE, C_WHITE, 0f, 20f, true));
            modeSocksIcon.setColor(C_BG);
            modeSocksText.setTextColor(C_BG);
            btnModeVpn.setBackground(ripplePill(0x00000000, 0x00000000, 0f, 20f, false));
            modeVpnIcon.setColor(C_MUTED);
            modeVpnText.setTextColor(C_MUTED);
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
            openAddSheet();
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
        } else if (requestCode == REQ_IMPORT_FILE) {
            if (resultCode == RESULT_OK && data != null) {
                importLinkFromUri(data.getData());
            }
        } else if (requestCode == REQ_SCAN_QR) {
            if (resultCode == RESULT_OK && data != null) {
                String res = data.getStringExtra("SCAN_RESULT");
                String found = extractRtcmuxLink(res);
                if (found != null) {
                    tryImportLink(found);
                } else {
                    toast("Invalid QR link");
                }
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
            if (lastUiState != st) {
                dialCaption.setTextColor(C_M3_ON_SURFACE);
                dialCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f);
                dialCaption.setTypeface(TF_SEMIBOLD);
            }
        } else if (lastUiState != st) {
            if (st == RtcmuxVpnService.State.CONNECTING) {
                dialCaption.setText("Connecting...");
                dialCaption.setTextColor(C_MUTED);
                dialCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                dialCaption.setTypeface(TF_SEMIBOLD);
            } else {
                dialCaption.setText("Tap to connect");
                dialCaption.setTextColor(C_DIM);
                dialCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
                dialCaption.setTypeface(TF_MEDIUM);
            }
        }
        lastUiState = st;

        if (eng != null && st != RtcmuxVpnService.State.OFFLINE) {
            double rtt = eng.getMinRttMs();
            metricRtt.setText(rtt > 0 ? (Math.round(rtt) + " ms") : "-- ms");
            metricRtt.setTextColor(rtt > 0 ? C_M3_ON_SURFACE : C_MUTED);

            long rx = eng.totalRxBytes.get();
            long tx = eng.totalTxBytes.get();
            long now = System.currentTimeMillis();
            double dt = Math.max(0.1, (now - prevTickMs) / 1000.0);
            long rxRate = prevTickMs > 0 ? Math.max(0, (long) ((rx - prevRx) / dt)) : 0;
            long txRate = prevTickMs > 0 ? Math.max(0, (long) ((tx - prevTx) / dt)) : 0;
            prevRx = rx;
            prevTx = tx;
            prevTickMs = now;

            metricDown.setText(fmtCompactRate(rxRate));
            metricUp.setText(fmtCompactRate(txRate));
            metricDown.setTextColor(C_M3_ON_SURFACE);
            metricUp.setTextColor(C_M3_ON_SURFACE);

            float activity = (float) Math.min(1.0, (rxRate + txRate) / (2.0 * 1024 * 1024));
            powerBtn.setActivityLevel(activity);
        } else {
            metricDown.setText("--");
            metricUp.setText("--");
            metricRtt.setText("-- ms");
            metricDown.setTextColor(C_MUTED);
            metricUp.setTextColor(C_MUTED);
            metricRtt.setTextColor(C_MUTED);
            powerBtn.setActivityLevel(0f);
        }
    }

    private void renderProfiles() {
        profileChips.removeAllViews();
        List<ProfileStore.Entry> items = store.list();
        int selIdx = store.getSelectedIndex();
        boolean empty = items.isEmpty();

        btnAddServer.setBackground(empty
                ? ripplePill(C_WHITE, C_WHITE, 0f, 21f, true)
                : ripplePill(C_M3_CARD_HI, 0xFF3E3E3E, 1f, 21f, false));
        addServerIcon.setColor(empty ? C_BG : C_M3_ON_SURFACE);
        addServerText.setTextColor(empty ? C_BG : C_M3_ON_SURFACE);

        if (empty) {
            TextView hint = new TextView(this);
            hint.setText("No servers yet");
            hint.setTextColor(C_MUTED);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            hint.setTypeface(TF_MEDIUM);
            hint.setPadding(dp(10), 0, dp(8), 0);
            profileChips.addView(hint);
            return;
        }

        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            final ProfileStore.Entry e = items.get(i);
            boolean active = (i == selIdx);

            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(14), 0, dp(8), 0);
            chip.setBackground(active
                    ? ripplePill(C_WHITE, C_WHITE, 0f, 21f, true)
                    : ripplePill(0xFF242424, 0xFF363636, 1f, 21f, false));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                store.setSelectedIndex(idx);
                renderProfiles();
                refreshStatus();
            });
            chip.setOnLongClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                openQrSheet(e);
                return true;
            });

            TextView nameTv = new TextView(this);
            nameTv.setText(e.label);
            nameTv.setTextColor(active ? C_BG : C_M3_ON_SURFACE);
            nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            nameTv.setTypeface(active ? TF_SEMIBOLD : TF_MEDIUM);
            nameTv.setSingleLine(true);
            chip.addView(nameTv);

            FrameLayout delBtn = new FrameLayout(this);
            delBtn.setClickable(true);
            delBtn.setFocusable(true);
            delBtn.setContentDescription("Remove profile");
            delBtn.setBackground(active
                    ? ripplePill(0x18000000, 0, 0f, 12f, true)
                    : ripplePill(0xFF333333, 0, 0f, 12f, false));
            delBtn.addView(new LineIconView(this, LineIconView.ICON_CLOSE,
                    active ? 0xFF222222 : C_MUTED, 2.1f),
                    new FrameLayout.LayoutParams(dp(11), dp(11), Gravity.CENTER));
            delBtn.setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                store.remove(idx);
                renderProfiles();
                refreshStatus();
            });
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(dp(24), dp(24));
            delLp.leftMargin = dp(8);
            chip.addView(delBtn, delLp);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(42));
            if (i + 1 < items.size()) lp.rightMargin = dp(8);
            profileChips.addView(chip, lp);
        }
    }

    private void onQuickPasteLink() {
        String clip = readClipboardText();
        String found = extractRtcmuxLink(clip);
        if (found != null) {
            tryImportLink(found);
            return;
        }
        toast("No rtcmux:// link in clipboard");
        showAddLinkDialog();
    }

    private void showAddLinkDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(18));
        box.setBackground(pillBg(C_M3_SHEET, 0xFF2E2E2E, 26));

        TextView title = new TextView(this);
        title.setText("Enter server link");
        title.setTextColor(C_M3_ON_SURFACE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f);
        title.setTypeface(TF_SEMIBOLD);
        box.addView(title, lpMatchWrap(0, 0, 0, dp(14)));

        EditText input = new EditText(this);
        input.setHint("rtcmux://...");
        input.setHintTextColor(C_DIM);
        input.setTextColor(C_M3_ON_SURFACE);
        input.setTypeface(TF_REGULAR);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinHeight(dp(50));
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(fieldBg(false));
        input.setOnFocusChangeListener((v, hasFocus) -> input.setBackground(fieldBg(hasFocus)));
        box.addView(input, lpMatchWrap(0, 0, 0, dp(16)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout btnPaste = makeLogActionBtn("Paste", LineIconView.ICON_COPY, v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            String clip = readClipboardText();
            if (clip != null && !clip.isEmpty()) {
                input.setText(clip);
                input.setSelection(clip.length());
            } else {
                toast("Clipboard is empty");
            }
        });
        actions.addView(btnPaste, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));

        View spacer = new View(this);
        actions.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView btnCancel = new TextView(this);
        btnCancel.setText("Cancel");
        btnCancel.setTextColor(C_MUTED);
        btnCancel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btnCancel.setTypeface(TF_SEMIBOLD);
        btnCancel.setGravity(Gravity.CENTER);
        btnCancel.setPadding(dp(14), 0, dp(14), 0);
        btnCancel.setBackground(ripplePill(0x00000000, 0x00000000, 0f, 20f, false));
        actions.addView(btnCancel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)));

        TextView btnOk = new TextView(this);
        btnOk.setText("Import");
        btnOk.setTextColor(C_BG);
        btnOk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
        btnOk.setTypeface(TF_SEMIBOLD);
        btnOk.setGravity(Gravity.CENTER);
        btnOk.setPadding(dp(20), 0, dp(20), 0);
        btnOk.setBackground(ripplePill(C_WHITE, C_WHITE, 0f, 20f, true));
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(40));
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

    private static final class M3SwitchView extends View {
        private final Paint trackFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint trackStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF trackRect = new RectF();
        private final Path checkPath = new Path();
        private final ArgbEvaluator argb = new ArgbEvaluator();
        private final float density;
        private boolean checked = false;
        private float progress = 0f;
        private ValueAnimator anim;

        M3SwitchView(Context ctx) {
            super(ctx);
            this.density = ctx.getResources().getDisplayMetrics().density;
            trackStroke.setStyle(Paint.Style.STROKE);
            trackStroke.setStrokeWidth(2.0f * density);
            checkPaint.setStyle(Paint.Style.STROKE);
            checkPaint.setStrokeWidth(2.1f * density);
            checkPaint.setStrokeCap(Paint.Cap.ROUND);
            checkPaint.setStrokeJoin(Paint.Join.ROUND);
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
                anim.setDuration(240L);
                anim.setInterpolator(new OvershootInterpolator(1.1f));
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
        protected void onDetachedFromWindow() {
            if (anim != null) {
                anim.cancel();
                anim = null;
            }
            super.onDetachedFromWindow();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            setMeasuredDimension(Math.round(52f * density), Math.round(32f * density));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float p = Math.max(0f, Math.min(1f, progress));
            float w = getWidth();
            float h = getHeight();
            float r = h * 0.5f;
            float strokeHalf = 1.0f * density;
            trackRect.set(strokeHalf, strokeHalf, w - strokeHalf, h - strokeHalf);

            int fill = (Integer) argb.evaluate(p, 0xFF232323, C_WHITE);
            trackFill.setColor(fill);
            canvas.drawRoundRect(trackRect, r, r, trackFill);

            if (p < 0.99f) {
                int strokeCol = (Integer) argb.evaluate(p, 0xFF828282, C_WHITE);
                int alpha = Math.round(((strokeCol >>> 24) & 0xFF) * (1f - p));
                trackStroke.setColor((alpha << 24) | (strokeCol & 0x00FFFFFF));
                canvas.drawRoundRect(trackRect, r, r, trackStroke);
            }

            float thumbROff = 8.0f * density;
            float thumbROn = 12.0f * density;
            float thumbR = thumbROff + (thumbROn - thumbROff) * p;
            float startX = 16.0f * density;
            float endX = w - 16.0f * density;
            float cx = startX + (endX - startX) * progress;
            float cy = h * 0.5f;

            int thumbCol = (Integer) argb.evaluate(p, 0xFFAEAEAE, C_BG);
            thumbPaint.setColor(thumbCol);
            canvas.drawCircle(cx, cy, thumbR, thumbPaint);

            if (p > 0.35f) {
                float checkAlpha = Math.min(1f, (p - 0.35f) / 0.5f);
                checkPaint.setColor((Math.round(255f * checkAlpha) << 24) | 0x00FFFFFF);
                float s = density * (0.75f + 0.25f * checkAlpha);
                checkPath.reset();
                checkPath.moveTo(cx - 4.4f * s, cy + 0.2f * s);
                checkPath.lineTo(cx - 1.3f * s, cy + 3.4f * s);
                checkPath.lineTo(cx + 4.7f * s, cy - 3.2f * s);
                canvas.drawPath(checkPath, checkPaint);
            }
        }
    }

    private static final class LineIconView extends View {
        static final int ICON_GLOBE = 1;
        static final int ICON_LANES = 2;
        static final int ICON_APPS = 3;
        static final int ICON_TUNE = 4;
        static final int ICON_CLOSE = 5;
        static final int ICON_CHEVRON = 6;
        static final int ICON_RESET = 7;
        static final int ICON_CHECK = 8;
        static final int ICON_PLUS = 9;
        static final int ICON_ARROW_DOWN = 10;
        static final int ICON_ARROW_UP = 11;
        static final int ICON_PULSE = 12;
        static final int ICON_COPY = 13;
        static final int ICON_TERMINAL = 14;
        static final int ICON_SHIELD = 15;
        static final int ICON_PROXY = 16;
        static final int ICON_QR = 17;
        static final int ICON_LINK = 18;
        static final int ICON_FILE = 19;
        static final int ICON_SHARE = 20;
        static final int ICON_TRASH = 21;

        private final int type;
        private final float strokeDp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();

        LineIconView(Context ctx, int type, int color, float strokeDp) {
            super(ctx);
            this.type = type;
            this.strokeDp = strokeDp;
            float d = ctx.getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(strokeDp * d);
            paint.setColor(color);
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(color);
        }

        void setColor(int color) {
            if (paint.getColor() != color) {
                paint.setColor(color);
                fillPaint.setColor(color);
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float s = Math.min(w, h) / 24f;
            float d = getResources().getDisplayMetrics().density;
            paint.setStrokeWidth(Math.max(1.3f * d, strokeDp * d));

            switch (type) {
                case ICON_GLOBE: {
                    float r = 8.4f * s;
                    canvas.drawCircle(cx, cy, r, paint);
                    canvas.drawLine(cx - r, cy, cx + r, cy, paint);
                    rect.set(cx - 4.0f * s, cy - r, cx + 4.0f * s, cy + r);
                    canvas.drawOval(rect, paint);
                    break;
                }
                case ICON_LANES: {
                    canvas.drawLine(cx - 8f * s, cy - 5.8f * s, cx + 8f * s, cy - 5.8f * s, paint);
                    canvas.drawLine(cx - 8f * s, cy, cx + 8f * s, cy, paint);
                    canvas.drawLine(cx - 8f * s, cy + 5.8f * s, cx + 8f * s, cy + 5.8f * s, paint);
                    canvas.drawCircle(cx - 3.0f * s, cy - 5.8f * s, 2.0f * s, fillPaint);
                    canvas.drawCircle(cx + 3.2f * s, cy, 2.0f * s, fillPaint);
                    canvas.drawCircle(cx - 1.2f * s, cy + 5.8f * s, 2.0f * s, fillPaint);
                    break;
                }
                case ICON_APPS: {
                    float box = 6.8f * s;
                    float gap = 1.8f * s;
                    float rad = 2.0f * s;
                    rect.set(cx - gap - box, cy - gap - box, cx - gap, cy - gap);
                    canvas.drawRoundRect(rect, rad, rad, paint);
                    rect.set(cx + gap, cy - gap - box, cx + gap + box, cy - gap);
                    canvas.drawRoundRect(rect, rad, rad, paint);
                    rect.set(cx - gap - box, cy + gap, cx - gap, cy + gap + box);
                    canvas.drawRoundRect(rect, rad, rad, paint);
                    rect.set(cx + gap, cy + gap, cx + gap + box, cy + gap + box);
                    canvas.drawRoundRect(rect, rad, rad, fillPaint);
                    break;
                }
                case ICON_TUNE: {
                    float y1 = cy - 4.4f * s;
                    float y2 = cy + 4.4f * s;
                    canvas.drawLine(cx - 8.2f * s, y1, cx - 2.0f * s, y1, paint);
                    canvas.drawLine(cx + 4.2f * s, y1, cx + 8.2f * s, y1, paint);
                    canvas.drawCircle(cx + 1.1f * s, y1, 2.6f * s, paint);
                    canvas.drawLine(cx - 8.2f * s, y2, cx - 5.2f * s, y2, paint);
                    canvas.drawLine(cx + 1.0f * s, y2, cx + 8.2f * s, y2, paint);
                    canvas.drawCircle(cx - 2.1f * s, y2, 2.6f * s, paint);
                    break;
                }
                case ICON_CLOSE: {
                    float o = 6.2f * s;
                    canvas.drawLine(cx - o, cy - o, cx + o, cy + o, paint);
                    canvas.drawLine(cx + o, cy - o, cx - o, cy + o, paint);
                    break;
                }
                case ICON_CHEVRON: {
                    path.reset();
                    path.moveTo(cx - 2.6f * s, cy - 5.6f * s);
                    path.lineTo(cx + 3.4f * s, cy);
                    path.lineTo(cx - 2.6f * s, cy + 5.6f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_RESET: {
                    float r = 7.2f * s;
                    rect.set(cx - r, cy - r, cx + r, cy + r);
                    canvas.drawArc(rect, -145f, 290f, false, paint);
                    path.reset();
                    path.moveTo(cx - 6.3f * s, cy - 8.5f * s);
                    path.lineTo(cx - 5.9f * s, cy - 4.13f * s);
                    path.lineTo(cx - 1.6f * s, cy - 4.6f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_CHECK: {
                    path.reset();
                    path.moveTo(cx - 6.5f * s, cy + 0.4f * s);
                    path.lineTo(cx - 1.8f * s, cy + 5.2f * s);
                    path.lineTo(cx + 6.8f * s, cy - 4.6f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_PLUS: {
                    float o = 6.8f * s;
                    canvas.drawLine(cx - o, cy, cx + o, cy, paint);
                    canvas.drawLine(cx, cy - o, cx, cy + o, paint);
                    break;
                }
                case ICON_ARROW_DOWN: {
                    canvas.drawLine(cx, cy - 6.8f * s, cx, cy + 6.2f * s, paint);
                    path.reset();
                    path.moveTo(cx - 4.8f * s, cy + 1.8f * s);
                    path.lineTo(cx, cy + 6.4f * s);
                    path.lineTo(cx + 4.8f * s, cy + 1.8f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_ARROW_UP: {
                    canvas.drawLine(cx, cy + 6.8f * s, cx, cy - 6.2f * s, paint);
                    path.reset();
                    path.moveTo(cx - 4.8f * s, cy - 1.8f * s);
                    path.lineTo(cx, cy - 6.4f * s);
                    path.lineTo(cx + 4.8f * s, cy - 1.8f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_PULSE: {
                    path.reset();
                    path.moveTo(cx - 8.4f * s, cy + 0.5f * s);
                    path.lineTo(cx - 4.0f * s, cy + 0.5f * s);
                    path.lineTo(cx - 1.7f * s, cy - 5.6f * s);
                    path.lineTo(cx + 1.7f * s, cy + 5.8f * s);
                    path.lineTo(cx + 4.0f * s, cy + 0.5f * s);
                    path.lineTo(cx + 8.4f * s, cy + 0.5f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_COPY: {
                    rect.set(cx - 2.6f * s, cy - 2.6f * s, cx + 6.8f * s, cy + 7.2f * s);
                    canvas.drawRoundRect(rect, 2.0f * s, 2.0f * s, paint);
                    path.reset();
                    path.moveTo(cx - 6.4f * s, cy + 2.8f * s);
                    path.lineTo(cx - 6.4f * s, cy - 5.0f * s);
                    path.quadTo(cx - 6.4f * s, cy - 6.8f * s, cx - 4.6f * s, cy - 6.8f * s);
                    path.lineTo(cx + 2.8f * s, cy - 6.8f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_TERMINAL: {
                    rect.set(cx - 8.4f * s, cy - 6.8f * s, cx + 8.4f * s, cy + 6.8f * s);
                    canvas.drawRoundRect(rect, 2.6f * s, 2.6f * s, paint);
                    path.reset();
                    path.moveTo(cx - 5.0f * s, cy - 2.8f * s);
                    path.lineTo(cx - 2.0f * s, cy);
                    path.lineTo(cx - 5.0f * s, cy + 2.8f * s);
                    canvas.drawPath(path, paint);
                    canvas.drawLine(cx + 0.8f * s, cy + 2.8f * s, cx + 5.0f * s, cy + 2.8f * s, paint);
                    break;
                }
                case ICON_SHIELD: {
                    path.reset();
                    path.moveTo(cx, cy - 8.6f * s);
                    path.lineTo(cx + 7.4f * s, cy - 5.8f * s);
                    path.lineTo(cx + 7.4f * s, cy - 0.6f * s);
                    path.quadTo(cx + 7.4f * s, cy + 5.8f * s, cx, cy + 8.8f * s);
                    path.quadTo(cx - 7.4f * s, cy + 5.8f * s, cx - 7.4f * s, cy - 0.6f * s);
                    path.lineTo(cx - 7.4f * s, cy - 5.8f * s);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_PROXY: {
                    canvas.drawLine(cx - 7.6f * s, cy - 3.6f * s, cx + 6.8f * s, cy - 3.6f * s, paint);
                    path.reset();
                    path.moveTo(cx + 3.4f * s, cy - 6.8f * s);
                    path.lineTo(cx + 6.8f * s, cy - 3.6f * s);
                    path.lineTo(cx + 3.4f * s, cy - 0.4f * s);
                    canvas.drawPath(path, paint);
                    canvas.drawLine(cx + 7.6f * s, cy + 3.6f * s, cx - 6.8f * s, cy + 3.6f * s, paint);
                    path.reset();
                    path.moveTo(cx - 3.4f * s, cy + 0.4f * s);
                    path.lineTo(cx - 6.8f * s, cy + 3.6f * s);
                    path.lineTo(cx - 3.4f * s, cy + 6.8f * s);
                    canvas.drawPath(path, paint);
                    break;
                }
                case ICON_QR: {
                    float q = 6.2f * s;
                    rect.set(cx - 8.2f * s, cy - 8.2f * s, cx - 8.2f * s + q, cy - 8.2f * s + q);
                    canvas.drawRoundRect(rect, 1.4f * s, 1.4f * s, paint);
                    rect.set(cx + 8.2f * s - q, cy - 8.2f * s, cx + 8.2f * s, cy - 8.2f * s + q);
                    canvas.drawRoundRect(rect, 1.4f * s, 1.4f * s, paint);
                    rect.set(cx - 8.2f * s, cy + 8.2f * s - q, cx - 8.2f * s + q, cy + 8.2f * s);
                    canvas.drawRoundRect(rect, 1.4f * s, 1.4f * s, paint);
                    canvas.drawCircle(cx + 3.2f * s, cy + 3.2f * s, 1.4f * s, fillPaint);
                    canvas.drawCircle(cx + 7.2f * s, cy + 3.2f * s, 1.4f * s, fillPaint);
                    canvas.drawCircle(cx + 3.2f * s, cy + 7.2f * s, 1.4f * s, fillPaint);
                    canvas.drawCircle(cx + 7.2f * s, cy + 7.2f * s, 1.4f * s, fillPaint);
                    break;
                }
                case ICON_LINK: {
                    rect.set(cx - 8.6f * s, cy - 3.8f * s, cx - 1.2f * s, cy + 3.8f * s);
                    canvas.drawRoundRect(rect, 3.8f * s, 3.8f * s, paint);
                    rect.set(cx + 1.2f * s, cy - 3.8f * s, cx + 8.6f * s, cy + 3.8f * s);
                    canvas.drawRoundRect(rect, 3.8f * s, 3.8f * s, paint);
                    canvas.drawLine(cx - 3.8f * s, cy, cx + 3.8f * s, cy, paint);
                    break;
                }
                case ICON_FILE: {
                    path.reset();
                    path.moveTo(cx - 6.0f * s, cy - 8.2f * s);
                    path.lineTo(cx + 2.0f * s, cy - 8.2f * s);
                    path.lineTo(cx + 6.4f * s, cy - 3.8f * s);
                    path.lineTo(cx + 6.4f * s, cy + 8.2f * s);
                    path.lineTo(cx - 6.0f * s, cy + 8.2f * s);
                    path.close();
                    canvas.drawPath(path, paint);
                    path.reset();
                    path.moveTo(cx + 2.0f * s, cy - 8.2f * s);
                    path.lineTo(cx + 2.0f * s, cy - 3.8f * s);
                    path.lineTo(cx + 6.4f * s, cy - 3.8f * s);
                    canvas.drawPath(path, paint);
                    canvas.drawLine(cx - 2.8f * s, cy + 1.2f * s, cx + 3.0f * s, cy + 1.2f * s, paint);
                    canvas.drawLine(cx - 2.8f * s, cy + 4.4f * s, cx + 1.2f * s, cy + 4.4f * s, paint);
                    break;
                }
                case ICON_SHARE: {
                    canvas.drawLine(cx - 3.8f * s, cy - 1.1f * s, cx + 3.8f * s, cy - 4.9f * s, paint);
                    canvas.drawLine(cx - 3.8f * s, cy + 1.1f * s, cx + 3.8f * s, cy + 4.9f * s, paint);
                    canvas.drawCircle(cx - 5.8f * s, cy, 2.3f * s, fillPaint);
                    canvas.drawCircle(cx + 5.8f * s, cy - 5.8f * s, 2.3f * s, fillPaint);
                    canvas.drawCircle(cx + 5.8f * s, cy + 5.8f * s, 2.3f * s, fillPaint);
                    break;
                }
                case ICON_TRASH: {
                    canvas.drawLine(cx - 7.8f * s, cy - 5.2f * s, cx + 7.8f * s, cy - 5.2f * s, paint);
                    canvas.drawLine(cx - 2.8f * s, cy - 8.0f * s, cx + 2.8f * s, cy - 8.0f * s, paint);
                    path.reset();
                    path.moveTo(cx - 5.8f * s, cy - 5.2f * s);
                    path.lineTo(cx - 4.8f * s, cy + 7.2f * s);
                    path.quadTo(cx - 4.6f * s, cy + 8.4f * s, cx - 3.2f * s, cy + 8.4f * s);
                    path.lineTo(cx + 3.2f * s, cy + 8.4f * s);
                    path.quadTo(cx + 4.6f * s, cy + 8.4f * s, cx + 4.8f * s, cy + 7.2f * s);
                    path.lineTo(cx + 5.8f * s, cy - 5.2f * s);
                    canvas.drawPath(path, paint);
                    canvas.drawLine(cx - 1.8f * s, cy - 1.6f * s, cx - 1.5f * s, cy + 4.4f * s, paint);
                    canvas.drawLine(cx + 1.8f * s, cy - 1.6f * s, cx + 1.5f * s, cy + 4.4f * s, paint);
                    break;
                }
                default:
                    break;
            }
        }
    }

    private static final class QrCodeView extends View {
        private QrCode qr;
        private final Paint darkPaint = new Paint();

        QrCodeView(Context ctx) {
            super(ctx);
            darkPaint.setColor(0xFF000000);
            darkPaint.setStyle(Paint.Style.FILL);
            darkPaint.setAntiAlias(false);
        }

        void setQr(QrCode code) {
            this.qr = code;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawColor(0xFFFFFFFF);
            if (qr == null) return;
            int n = qr.size;
            int quiet = 2;
            int total = n + quiet * 2;
            float cell = Math.min(getWidth(), getHeight()) / (float) total;
            float ox = (getWidth() - cell * total) * 0.5f;
            float oy = (getHeight() - cell * total) * 0.5f;
            for (int y = 0; y < n; y++) {
                float top = oy + (y + quiet) * cell;
                float bot = top + cell + 0.35f;
                for (int x = 0; x < n; x++) {
                    if (qr.get(x, y)) {
                        float left = ox + (x + quiet) * cell;
                        canvas.drawRect(left, top, left + cell + 0.35f, bot, darkPaint);
                    }
                }
            }
        }
    }

    private RippleDrawable ripplePill(int fill, int stroke, float strokeDp, float radiusDp, boolean darkRipple) {
        return rippleCorners(fill, stroke, strokeDp, radiusDp, radiusDp, radiusDp, radiusDp, darkRipple);
    }

    private RippleDrawable rippleCorners(
            int fill, int stroke, float strokeDp,
            float tlDp, float trDp, float brDp, float blDp,
            boolean darkRipple
    ) {
        float[] radii = {
                dp(tlDp), dp(tlDp),
                dp(trDp), dp(trDp),
                dp(brDp), dp(brDp),
                dp(blDp), dp(blDp)
        };
        GradientDrawable content = new GradientDrawable();
        content.setColor(fill);
        if (strokeDp > 0f && stroke != 0) {
            content.setStroke(Math.max(1, dp(strokeDp)), stroke);
        }
        content.setCornerRadii(radii);

        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadii(radii);

        int rippleColor = darkRipple ? C_M3_RIPPLE_DARK : C_M3_RIPPLE;
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask);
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
