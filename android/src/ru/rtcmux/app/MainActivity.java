package ru.rtcmux.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.Locale;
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
    private static final int C_WHITE = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFF888888;
    private static final int C_DIM = 0xFF4A4A4A;

    private ProfileStore store;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private PowerButtonView powerBtn;
    private TextView dialCaption;
    private TextView btnModeVpn;
    private TextView btnModeSocks;
    private TextView btnLogToggle;
    private final TextView[] laneBtns = new TextView[4];
    private static final int[] LANE_OPTIONS = {2, 4, 6, 8};
    private TextView btnQuicToggle;

    private TextView metricDown;
    private TextView metricUp;
    private TextView metricRtt;

    private LinearLayout profileChips;
    private LinearLayout logDrawer;
    private TextView logView;
    private ScrollView logScroll;
    private boolean logsVisible = false;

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
        refreshControlKnobs();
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
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(18), dp(16), dp(18), dp(24));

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

        root.addView(top, lpMatchWrap(0, 0, 0, dp(8)));

        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.VERTICAL);
        center.setGravity(Gravity.CENTER);

        powerBtn = new PowerButtonView(this);
        powerBtn.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            onPowerToggle();
        });
        center.addView(powerBtn, new LinearLayout.LayoutParams(dp(206), dp(206)));

        dialCaption = new TextView(this);
        dialCaption.setText("");
        dialCaption.setTextColor(C_MUTED);
        dialCaption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        dialCaption.setTypeface(Typeface.MONOSPACE);
        dialCaption.setLetterSpacing(0.10f);
        dialCaption.setSingleLine(true);
        dialCaption.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams capLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        capLp.topMargin = dp(18);
        center.addView(dialCaption, capLp);

        root.addView(center, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout knobs = new LinearLayout(this);
        knobs.setOrientation(LinearLayout.HORIZONTAL);
        knobs.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout lanePill = new LinearLayout(this);
        lanePill.setOrientation(LinearLayout.HORIZONTAL);
        lanePill.setPadding(dp(3), dp(3), dp(3), dp(3));
        lanePill.setBackground(pillBg(C_SURFACE, C_BORDER, 22));
        for (int i = 0; i < LANE_OPTIONS.length; i++) {
            final int val = LANE_OPTIONS[i];
            TextView b = makeSegmentBtn(String.valueOf(val), v -> onSelectLanes(val));
            b.setPadding(dp(14), dp(7), dp(14), dp(7));
            laneBtns[i] = b;
            lanePill.addView(b);
        }
        knobs.addView(lanePill);

        View spacer = new View(this);
        knobs.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        btnQuicToggle = makeSegmentBtn("QUIC", v -> onToggleQuic());
        btnQuicToggle.setPadding(dp(16), dp(10), dp(16), dp(10));
        knobs.addView(btnQuicToggle);

        root.addView(knobs, lpMatchWrap(0, 0, 0, dp(10)));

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

    private void onSelectLanes(int lanes) {
        if (store.getLaneCount() == lanes) return;
        store.setLaneCount(lanes);
        refreshControlKnobs();
        restartIfActive();
    }

    private void onToggleQuic() {
        store.setQuicEnabled(!store.isQuicEnabled());
        refreshControlKnobs();
        restartIfActive();
    }

    private void restartIfActive() {
        if (RtcmuxVpnService.getState() != RtcmuxVpnService.State.OFFLINE) {
            ProfileStore.Entry entry = store.getSelected();
            if (entry != null) {
                launchTunnelService(entry.link, store.isVpnMode());
            }
        }
    }

    private void refreshControlKnobs() {
        int curLanes = store.getLaneCount();
        for (int i = 0; i < LANE_OPTIONS.length; i++) {
            boolean active = (LANE_OPTIONS[i] == curLanes);
            laneBtns[i].setTextColor(active ? C_BG : C_MUTED);
            laneBtns[i].setBackground(active ? pillBg(C_WHITE, C_WHITE, 18) : null);
        }
        boolean quic = store.isQuicEnabled();
        btnQuicToggle.setTextColor(quic ? C_BG : C_MUTED);
        btnQuicToggle.setBackground(pillBg(quic ? C_WHITE : C_SURFACE, quic ? C_WHITE : C_BORDER, 20));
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
        EditText input = new EditText(this);
        input.setHint("rtcmux://...");
        input.setHintTextColor(C_DIM);
        input.setTextColor(C_WHITE);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(pillBg(C_SURFACE, C_BORDER_HI, 10));

        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(18), dp(12), dp(18), dp(4));
        wrap.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("rtcmux://")
                .setView(wrap)
                .setPositiveButton("OK", (d, which) -> tryImportLink(input.getText().toString()))
                .setNegativeButton("CANCEL", null)
                .show();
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
