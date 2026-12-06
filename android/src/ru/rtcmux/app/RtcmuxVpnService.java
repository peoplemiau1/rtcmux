package ru.rtcmux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import hev.htproxy.TProxyService;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import ru.rtcmux.app.core.LogBus;
import ru.rtcmux.app.core.ShareLink;
import ru.rtcmux.app.core.TunnelEngine;

public final class RtcmuxVpnService extends VpnService {
    public static final String ACTION_START = "ru.rtcmux.app.START";
    public static final String ACTION_STOP = "ru.rtcmux.app.STOP";
    public static final String EXTRA_LINK = "link";
    public static final String EXTRA_VPN_MODE = "vpn_mode";
    public static final String EXTRA_LANES = "lanes";
    public static final String EXTRA_QUIC = "quic";

    public enum State { OFFLINE, CONNECTING, CONNECTED }

    private static final String CHANNEL_ID = "rtcmux_tunnel";
    private static final int NOTIF_ID = 1001;

    private static volatile RtcmuxVpnService instance;
    private static volatile State currentState = State.OFFLINE;
    private static volatile TunnelEngine activeEngine;
    private static volatile boolean activeVpnMode = true;
    private static volatile String activeLabel = "";

    private final ExecutorService serviceExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "rtcmux-svc");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private final Object lifecycleLock = new Object();

    private ParcelFileDescriptor tunFd;
    private Thread monitorThread;

    public static State getState() {
        return currentState;
    }

    public static TunnelEngine getEngine() {
        return activeEngine;
    }

    public static boolean isRunningVpnMode() {
        return activeVpnMode;
    }

    public static String getActiveLabel() {
        return activeLabel;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        ensureNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            final int gen = sessionGen.incrementAndGet();
            currentState = State.OFFLINE;
            serviceExec.execute(() -> {
                boolean stillCurrent = (sessionGen.get() == gen);
                stopTunnelLocked(stillCurrent);
                if (sessionGen.get() == gen) {
                    stopSelf();
                }
            });
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(intent.getAction())) {
            final int gen = sessionGen.incrementAndGet();
            final String rawLink = intent.getStringExtra(EXTRA_LINK);
            final boolean vpnMode = intent.getBooleanExtra(EXTRA_VPN_MODE, true);
            final int lanes = intent.getIntExtra(EXTRA_LANES, 6);
            final boolean allowQuic = intent.getBooleanExtra(EXTRA_QUIC, false);
            activeVpnMode = vpnMode;
            currentState = State.CONNECTING;

            startForegroundCompat(buildNotification("Connecting..."));
            serviceExec.execute(() -> startTunnelLocked(gen, rawLink, vpnMode, lanes, allowQuic));
            return START_STICKY;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onRevoke() {
        LogBus.warn("VPN permission revoked by system");
        final int gen = sessionGen.incrementAndGet();
        currentState = State.OFFLINE;
        serviceExec.execute(() -> {
            boolean stillCurrent = (sessionGen.get() == gen);
            stopTunnelLocked(stillCurrent);
            if (sessionGen.get() == gen) {
                stopSelf();
            }
        });
    }

    @Override
    public void onDestroy() {
        sessionGen.incrementAndGet();
        currentState = State.OFFLINE;
        try {
            serviceExec.submit(() -> stopTunnelLocked(true)).get(1500, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
            stopTunnelLocked(true);
        }
        serviceExec.shutdownNow();
        instance = null;
        super.onDestroy();
    }

    private void startTunnelLocked(int gen, String rawLink, boolean vpnMode, int lanes, boolean allowQuic) {
        synchronized (lifecycleLock) {
            stopTunnelCore();
            if (sessionGen.get() != gen) {
                stopForegroundCompat();
                return;
            }
            try {
                ShareLink link = ShareLink.parse(rawLink);
                activeVpnMode = vpnMode;
                activeLabel = link.label;
                currentState = State.CONNECTING;

                updateNotification("Connecting - " + link.shortSummary());
                LogBus.info("Starting RTCMUX (" + (vpnMode ? "VPN" : "SOCKS5")
                        + ", " + lanes + " lanes, QUIC=" + (allowQuic ? "ON" : "OFF")
                        + ") -> " + link.shortSummary());

                TunnelEngine engine = new TunnelEngine(link, lanes, allowQuic);

                int socksPort = vpnMode ? 0 : 1080;
                int boundPort = engine.start("127.0.0.1", socksPort);
                activeEngine = engine;

                if (sessionGen.get() != gen) {
                    stopTunnelCore();
                    stopForegroundCompat();
                    return;
                }

                if (vpnMode) {
                    VpnService.Builder builder = new VpnService.Builder()
                            .setBlocking(false)
                            .setSession("RTCMUX")
                            .setMtu(1500)
                            .addAddress("198.18.0.1", 32)
                            .addRoute("0.0.0.0", 0)
                            .addAddress("fc00::1", 128)
                            .addRoute("::", 0)
                            .addDnsServer("1.1.1.1")
                            .addDnsServer("8.8.8.8")
                            .addDnsServer("2606:4700:4700::1111");
                    try {
                        builder.addDisallowedApplication(getPackageName());
                    } catch (Exception e) {
                        LogBus.warn("Could not exclude self from VPN: " + e.getMessage());
                    }
                    tunFd = builder.establish();
                    if (tunFd == null) {
                        throw new IllegalStateException("VpnService.establish() returned null (grant VPN permission)");
                    }
                    File cfgFile = new File(getCacheDir(), "tproxy.yml");
                    String yaml = "misc:\n"
                            + "  task-stack-size: 81920\n"
                            + "  connect-timeout: 10000\n"
                            + "  read-write-timeout: 300000\n"
                            + "tunnel:\n"
                            + "  mtu: 1500\n"
                            + "  ipv4: 198.18.0.1\n"
                            + "  ipv6: 'fc00::1'\n"
                            + "  icmp: 'reply'\n"
                            + "socks5:\n"
                            + "  port: " + boundPort + "\n"
                            + "  address: '127.0.0.1'\n"
                            + "  udp: 'udp'\n";
                    try (FileOutputStream fos = new FileOutputStream(cfgFile)) {
                        fos.write(yaml.getBytes(StandardCharsets.UTF_8));
                    }
                    boolean ok = TProxyService.TProxyStartService(cfgFile.getAbsolutePath(), tunFd.getFd());
                    if (!ok) {
                        throw new IllegalStateException("hev-socks5-tunnel failed to start");
                    }
                    LogBus.info("VPN active (tun2socks -> 127.0.0.1:" + boundPort + ")");
                } else {
                    LogBus.info("SOCKS5 active on 127.0.0.1:" + boundPort);
                }

                if (sessionGen.get() != gen) {
                    stopTunnelCore();
                    stopForegroundCompat();
                    return;
                }

                monitorThread = new Thread(() -> {
                    while (sessionGen.get() == gen && activeEngine == engine && currentState != State.OFFLINE) {
                        try {
                            Thread.sleep(1000L);
                        } catch (InterruptedException e) {
                            break;
                        }
                        if (sessionGen.get() != gen || activeEngine != engine) break;
                        int up = engine.getUpLegCount();
                        State next = up > 0 ? State.CONNECTED : State.CONNECTING;
                        currentState = next;
                        String text = next == State.CONNECTED
                                ? String.format("%dms | DL %s  UL %s",
                                    Math.round(engine.getMinRttMs()),
                                    fmtBytes(engine.totalRxBytes.get()),
                                    fmtBytes(engine.totalTxBytes.get()))
                                : "Connecting...";
                        updateNotification(text);
                    }
                }, "rtcmux-notif");
                monitorThread.setDaemon(true);
                monitorThread.start();
            } catch (Exception e) {
                LogBus.err("Start failed: " + e.getMessage());
                if (sessionGen.get() == gen) {
                    currentState = State.OFFLINE;
                }
                stopTunnelCore();
                if (sessionGen.get() == gen) {
                    stopForegroundCompat();
                    stopSelf();
                }
            }
        }
    }

    private void stopTunnelLocked(boolean removeForeground) {
        synchronized (lifecycleLock) {
            stopTunnelCore();
            if (removeForeground) {
                stopForegroundCompat();
            }
        }
    }

    private void stopTunnelCore() {
        Thread mt = monitorThread;
        monitorThread = null;
        if (mt != null) {
            mt.interrupt();
            try { mt.join(200); } catch (InterruptedException ignored) {}
        }

        TunnelEngine eng = activeEngine;
        activeEngine = null;
        if (eng != null) {
            try { eng.stop(); } catch (Throwable ignored) {}
        }

        try {
            if (TProxyService.TProxyIsRunning()) {
                TProxyService.TProxyStopService();
            }
        } catch (Throwable ignored) {}

        ParcelFileDescriptor fd = tunFd;
        tunFd = null;
        if (fd != null) {
            try { fd.close(); } catch (Exception ignored) {}
        }
    }

    private void stopForegroundCompat() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {}
    }

    private void ensureNotificationChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "RTCMUX Tunnel",
                NotificationManager.IMPORTANCE_LOW
        );
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, RtcmuxVpnService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_rtcmux)
                .setContentTitle("RTCMUX - " + (activeVpnMode ? "VPN" : "SOCKS5"))
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentPi)
                .addAction(new Notification.Action.Builder(null, "OFF", stopPi).build())
                .build();
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(text));
        }
    }

    public static String fmtBytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(java.util.Locale.US, "%.2f MB", b / (1024.0 * 1024.0));
        return String.format(java.util.Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }
}
