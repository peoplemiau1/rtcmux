package ru.rtcmux.app.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class TunnelEngine {
    private static final int MAX_STREAM_CHUNK = 1200;
    private static final int MAX_STREAM_INFLIGHT = 96;
    private static final int MIN_GLOBAL_CWND = 24;
    private static final int INIT_GLOBAL_CWND = 64;
    private static final int MAX_GLOBAL_CWND = 140;
    private static final int STREAM_FAIR_BYPASS = 2;
    private static final int STREAM_RWND = 1024 * 1024;
    private static final int SACK_FAST_RETX_THRESHOLD = 4;
    private static final long SACK_FAST_RETX_MIN_AGE_MS = 450L;
    private static final int MAX_RETX_PER_TICK = 16;
    private static final long LANE_STAGGER_JOIN_MS = 450L;
    private static final long OFFLINE_ZOMBIE_PRUNE_MS = 25_000L;
    private static final byte[] EOF_SENTINEL = new byte[0];

    private static final byte FT_LEG_PING = 1;
    private static final byte FT_LEG_PONG = 2;
    private static final byte FT_STREAM_SYN = 10;
    private static final byte FT_STREAM_SYN_ACK = 11;
    private static final byte FT_STREAM_DATA = 12;
    private static final byte FT_STREAM_ACK = 13;
    private static final byte FT_STREAM_FIN = 14;
    private static final byte FT_STREAM_RST = 15;
    private static final byte FT_UDP_DATA = 20;
    private static final byte FT_UDP_CLOSE = 21;

    private final ShareLink link;
    private final Crypto crypto;
    private final boolean allowQuic;
    private final boolean allowIpv6;
    private final List<KtalkLeg> legs = new ArrayList<>();
    private final ConcurrentHashMap<Integer, StreamState> streams = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, UdpRelay> udpRelays = new ConcurrentHashMap<>();
    private final AtomicInteger nextStreamId = new AtomicInteger((new SecureRandom().nextInt() & 0x3FFFFFFE) | 1);
    private final AtomicInteger nextUdpFlowId = new AtomicInteger(1);
    private final AtomicInteger rrCursor = new AtomicInteger(0);
    private final AtomicInteger globalCwnd = new AtomicInteger(INIT_GLOBAL_CWND);
    private final AtomicInteger totalInflight = new AtomicInteger(0);
    private final AtomicLong ackedPkts = new AtomicLong(0);
    private final AtomicBoolean running = new AtomicBoolean(false);

    private final ExecutorService socketPool = new ThreadPoolExecutor(
            4, Integer.MAX_VALUE, 30L, TimeUnit.SECONDS,
            new SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(null, r, "rtcmux-sock", 160 * 1024);
                t.setDaemon(true);
                return t;
            });

    private final ExecutorService rxWriterPool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(null, r, "rtcmux-rx", 160 * 1024);
        t.setDaemon(true);
        return t;
    });

    public final AtomicLong totalTxBytes = new AtomicLong(0);
    public final AtomicLong totalRxBytes = new AtomicLong(0);
    public volatile long startedAtMs = 0L;

    private ServerSocket socksServer;
    private Thread acceptThread;
    private Thread maintThread;
    private int socksPort;

    public TunnelEngine(ShareLink link) {
        this(link, 6, true, true);
    }

    public TunnelEngine(ShareLink link, int laneCount, boolean allowQuic) {
        this(link, laneCount, allowQuic, true);
    }

    public TunnelEngine(ShareLink link, int laneCount, boolean allowQuic, boolean allowIpv6) {
        this.link = link;
        this.crypto = new Crypto(link.psk);
        this.allowQuic = allowQuic;
        this.allowIpv6 = allowIpv6;
        int lanes = Math.max(2, Math.min(8, laneCount));
        KtalkLeg.PacketCallback cb = new KtalkLeg.PacketCallback() {
            @Override
            public void onPacket(int legId, byte[] sealedPacket) {
                onSealedPacket(legId, sealedPacket);
            }
            @Override
            public void onLegUp(int legId) {
                onLegRecovered(legId);
            }
        };
        if (link.rooms.size() == 1) {

            String room = link.rooms.get(0);
            KtalkLeg.RoomPeerFallback roomFb = new KtalkLeg.RoomPeerFallback();
            for (int i = 0; i < lanes; i++) {
                String lname = (i == 0) ? "ktalk-1" : ("ktalk-lane" + (i + 1));
                long phase = (7L + (i * (120L / lanes))) % 120L;
                long delay = i * LANE_STAGGER_JOIN_MS;
                legs.add(new KtalkLeg(i, lname, room, link.displayName, delay, phase, roomFb, cb));
            }
        } else {
            for (int i = 0; i < link.rooms.size(); i++) {
                long phase = (7L + i * 25L) % 120L;
                legs.add(new KtalkLeg(i, "ktalk-" + (i + 1), link.rooms.get(i), link.displayName, i * 350L, phase, new KtalkLeg.RoomPeerFallback(), cb));
            }
        }
    }

    public int start(String bindHost, int port) throws IOException {
        if (!running.compareAndSet(false, true)) return socksPort;
        startedAtMs = System.currentTimeMillis();
        socksServer = new ServerSocket();
        socksServer.setReuseAddress(true);
        socksServer.bind(new InetSocketAddress(bindHost, port), 256);
        socksPort = socksServer.getLocalPort();
        LogBus.info("SOCKS5 listening on " + bindHost + ":" + socksPort);

        for (KtalkLeg leg : legs) {
            leg.start();
        }

        maintThread = new Thread(this::maintenanceLoop, "rtcmux-maint");
        maintThread.setDaemon(true);
        maintThread.start();

        acceptThread = new Thread(this::acceptLoop, "rtcmux-socks5");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return socksPort;
    }

    public void stop() {
        if (!running.compareAndSet(true, false)) return;
        try { if (socksServer != null) socksServer.close(); } catch (IOException ignored) {}
        if (acceptThread != null) acceptThread.interrupt();
        if (maintThread != null) maintThread.interrupt();

        if (!streams.isEmpty() && getUpLegCount() > 0) {
            for (Integer sid : streams.keySet()) {
                byte[] rst = new byte[5];
                rst[0] = FT_STREAM_RST;
                putIntBE(rst, 1, sid);
                sendFrame(rst, true, null, false);
            }
            try { Thread.sleep(45L); } catch (InterruptedException ignored) {}
        }
        for (KtalkLeg leg : legs) leg.stop();
        for (StreamState st : streams.values()) st.forceClose();
        streams.clear();
        totalInflight.set(0);
        for (UdpRelay ur : udpRelays.values()) ur.close();
        udpRelays.clear();
        socketPool.shutdownNow();
        rxWriterPool.shutdownNow();
        LogBus.info("Tunnel stopped");
    }

    public int getUpLegCount() {
        int c = 0;
        for (KtalkLeg l : legs) if (l.isUp()) c++;
        return c;
    }

    public int getTotalLegCount() {
        return legs.size();
    }

    public int getActiveStreams() {
        return streams.size();
    }

    public double getMinRttMs() {
        double best = Double.MAX_VALUE;
        for (KtalkLeg l : legs) {
            if (l.isUp() && l.getRttMs() > 0 && l.getRttMs() < best) best = l.getRttMs();
        }
        return best == Double.MAX_VALUE ? 0.0 : best;
    }

    private double getMaxQueueDelayMs() {
        double maxQ = 0.0;
        for (KtalkLeg l : legs) {
            if (l.isUp()) maxQ = Math.max(maxQ, l.getQueueDelayMs());
        }
        return maxQ;
    }

    private KtalkLeg pickLeg(int affinityKey) {
        return pickLeg(affinityKey, -1);
    }

    private KtalkLeg pickLeg(int affinityKey, int skipLegId) {

        int n = legs.size();
        if (n == 0) return null;
        int home = Math.floorMod(affinityKey, n);
        for (int off = 0; off < n; off++) {
            KtalkLeg l = legs.get((home + off) % n);
            if (l.legId != skipLegId && l.isUp()) return l;
        }
        return null;
    }

    private void sendSynDual(byte[] synFrame, int sid) {
        int key = sid >>> 1;
        KtalkLeg primary = pickLeg(key, -1);
        if (primary == null) return;
        try {
            byte[] shard = wrapUncodedShard(synFrame);
            byte[] sealed = crypto.seal(shard);
            totalTxBytes.addAndGet(sealed.length);
            primary.offerPriority(sealed);
            KtalkLeg backup = pickLeg(key + 1, primary.legId);
            if (backup != null) {
                totalTxBytes.addAndGet(sealed.length);
                backup.offerPriority(sealed);
            }
        } catch (Exception ignored) {}
    }

    private void sendFrame(byte[] muxFrame, boolean priority, KtalkLeg specificLeg, boolean blocking) {
        int key = 0;
        if (muxFrame.length >= 5) {
            byte ft = muxFrame[0];
            if (ft >= FT_STREAM_SYN && ft <= FT_STREAM_RST) {

                key = getIntBE(muxFrame, 1) >>> 1;
            } else if (ft == FT_UDP_DATA || ft == FT_UDP_CLOSE) {
                key = getIntBE(muxFrame, 1);
            }
        }
        KtalkLeg target = specificLeg != null ? specificLeg : pickLeg(key);
        if (target == null) return;
        try {
            byte[] shard = wrapUncodedShard(muxFrame);
            byte[] sealed = crypto.seal(shard);
            totalTxBytes.addAndGet(sealed.length);
            if (priority) {
                target.offerPriority(sealed);
            } else if (blocking) {
                target.sendBulkBlocking(sealed);
            } else {
                target.offerBulk(sealed);
            }
        } catch (Exception ignored) {}
    }

    private void onLegRecovered(int legId) {

        long now = System.currentTimeMillis();
        List<byte[]> toResend = new ArrayList<>();
        outer:
        for (StreamState st : streams.values()) {
            synchronized (st) {
                for (SentPkt sp : st.txUnacked.values()) {
                    if (!sp.sacked && (now - sp.sentAtMs) > 250L) {
                        sp.sentAtMs = now;
                        toResend.add(sp.frame);
                        if (toResend.size() >= MAX_RETX_PER_TICK) break outer;
                    }
                }
            }
        }
        KtalkLeg leg = legs.get(legId);
        for (byte[] f : toResend) {
            sendFrame(f, false, leg, false);
        }
    }

    private void onSealedPacket(int legId, byte[] sealed) {
        totalRxBytes.addAndGet(sealed.length);
        try {
            byte[] plain = crypto.open(sealed);
            byte[] raw = unwrapShard(plain);
            if (raw != null && raw.length > 0) {
                handleFrame(legId, raw);
            }
        } catch (Exception ignored) {}
    }

    private void handleFrame(int legId, byte[] raw) {
        byte ft = raw[0];
        switch (ft) {
            case FT_LEG_PING: {
                if (raw.length < 10) return;
                int remoteLeg = raw[1] & 0xFF;

                if (remoteLeg >= legs.size()) return;
                byte lid = raw[1];
                long ts = getLongBE(raw, 2);
                byte[] pong = new byte[14];
                pong[0] = FT_LEG_PONG;
                pong[1] = lid;
                putLongBE(pong, 2, ts);
                putIntBE(pong, 10, 0);
                sendFrame(pong, true, legs.get(legId), false);
                break;
            }
            case FT_LEG_PONG: {
                if (raw.length < 14) return;
                long tsUs = getLongBE(raw, 2);
                long nowUs = System.currentTimeMillis() * 1000L;
                if (nowUs > tsUs) {
                    double rtt = (nowUs - tsUs) / 1000.0;
                    legs.get(legId).updateRttMs(rtt);
                }
                break;
            }
            case FT_STREAM_SYN_ACK: {
                if (raw.length < 6) return;
                int sid = getIntBE(raw, 1);
                boolean ok = raw[5] != 0;
                StreamState st = streams.get(sid);
                if (st != null) st.synFuture.complete(ok);
                break;
            }
            case FT_STREAM_DATA: {
                if (raw.length < 9) return;
                int sid = getIntBE(raw, 1);
                long seq = getU32BE(raw, 5);
                byte[] payload = Arrays.copyOfRange(raw, 9, raw.length);
                StreamState st = streams.get(sid);
                if (st == null) return;
                boolean sendAckNow = false;
                boolean pushedAny = false;
                byte[] ackFrame = null;
                boolean remove = false;
                synchronized (st) {
                    if (seq == st.nextRxSeq) {
                        st.pushRx(payload);
                        pushedAny = true;
                        st.nextRxSeq = nextSeq(st.nextRxSeq);
                        while (st.rxOoo.containsKey(st.nextRxSeq)) {
                            st.pushRx(st.rxOoo.remove(st.nextRxSeq));
                            st.nextRxSeq = nextSeq(st.nextRxSeq);
                        }
                    } else if (seq > st.nextRxSeq && st.rxOoo.size() < 1024) {
                        st.rxOoo.put(seq, payload);
                    }
                    if (st.rxFinSeq >= 0 && st.nextRxSeq == st.rxFinSeq && !st.eofPushed) {
                        st.nextRxSeq = nextSeq(st.nextRxSeq);
                        st.eofPushed = true;
                        st.pushRx(EOF_SENTINEL);
                        pushedAny = true;
                    }
                    st.rxUnackedCount++;
                    if (st.rxUnackedCount >= 2 || st.eofPushed || !st.rxOoo.isEmpty()) {
                        st.rxUnackedCount = 0;
                        sendAckNow = true;
                        ackFrame = buildAckFrame(sid, st.nextRxSeq, st.buildSackBits());
                    }
                    remove = st.isDone();
                }
                if (pushedAny) scheduleRxDrain(st);
                if (sendAckNow) sendFrame(ackFrame, true, null, false);
                if (remove) streams.remove(sid);
                break;
            }
            case FT_STREAM_FIN: {
                if (raw.length < 9) return;
                int sid = getIntBE(raw, 1);
                long seq = getU32BE(raw, 5);
                StreamState st = streams.get(sid);
                if (st == null) return;
                byte[] ackFrame;
                boolean pushedEof = false;
                boolean remove;
                synchronized (st) {
                    st.rxFinSeq = seq;
                    if (st.nextRxSeq == seq && !st.eofPushed) {
                        st.nextRxSeq = nextSeq(st.nextRxSeq);
                        st.eofPushed = true;
                        st.pushRx(EOF_SENTINEL);
                        pushedEof = true;
                    }
                    st.rxUnackedCount = 0;
                    ackFrame = buildAckFrame(sid, st.nextRxSeq, st.buildSackBits());
                    remove = st.isDone();
                }
                if (pushedEof) scheduleRxDrain(st);
                sendFrame(ackFrame, true, null, false);
                if (remove) streams.remove(sid);
                break;
            }
            case FT_STREAM_ACK: {
                if (raw.length < 21) return;
                int sid = getIntBE(raw, 1);
                long ackSeq = getU32BE(raw, 5);
                long sackBits = getLongBE(raw, 9);
                StreamState st = streams.get(sid);
                if (st == null) return;
                boolean remove;
                List<byte[]> fastRetx = null;
                long now = System.currentTimeMillis();
                synchronized (st) {
                    int acked = 0;
                    Iterator<Long> it = st.txUnacked.keySet().iterator();
                    while (it.hasNext()) {
                        if (it.next() < ackSeq) {
                            it.remove();
                            acked++;
                        } else break;
                    }
                    if (acked > 0) {
                        totalInflight.addAndGet(-acked);
                        ackedPkts.addAndGet(acked);
                    }
                    if (sackBits != 0L) {
                        int sackedCount = 0;
                        long maxSackedSeq = ackSeq;
                        for (int bit = 0; bit < 64; bit++) {
                            if ((sackBits & (1L << bit)) != 0L) {
                                long sseq = ackSeq + 1L + bit;
                                SentPkt sp = st.txUnacked.get(sseq);
                                if (sp != null) sp.sacked = true;
                                sackedCount++;
                                maxSackedSeq = sseq;
                            }
                        }
                        if (sackedCount >= SACK_FAST_RETX_THRESHOLD) {
                            for (Map.Entry<Long, SentPkt> entry : st.txUnacked.entrySet()) {
                                long seq = entry.getKey();
                                if (seq >= maxSackedSeq) break;
                                SentPkt sp = entry.getValue();
                                if (!sp.sacked && (now - sp.sentAtMs) >= SACK_FAST_RETX_MIN_AGE_MS && sp.retries < 6) {
                                    sp.sentAtMs = now;
                                    sp.retries++;
                                    if (fastRetx == null) fastRetx = new ArrayList<>(4);
                                    fastRetx.add(sp.frame);
                                    if (fastRetx.size() >= 4) break;
                                }
                            }
                        }
                    }
                    if (st.txUnacked.size() < MAX_STREAM_INFLIGHT) {
                        st.notifyAll();
                    }
                    remove = st.isDone();
                }
                if (fastRetx != null) {
                    for (byte[] f : fastRetx) sendFrame(f, false, null, false);
                }
                if (remove) streams.remove(sid);
                break;
            }
            case FT_STREAM_RST: {
                if (raw.length < 5) return;
                int sid = getIntBE(raw, 1);
                StreamState st = streams.remove(sid);
                if (st != null) {
                    totalInflight.addAndGet(-st.clearUnackedCount());
                    st.forceClose();
                }
                break;
            }
            case FT_UDP_DATA: {
                if (raw.length < 6) return;
                int fid = getIntBE(raw, 1);
                UdpRelay ur = udpRelays.get(fid);
                if (ur != null) {
                    ur.deliverFromMux(raw, 5);
                }
                break;
            }
            default:
                break;
        }
    }

    private void scheduleRxDrain(StreamState st) {
        if (st.sockOut == null || st.rxFinished.isDone()) return;
        if (!st.writerRunning.compareAndSet(false, true)) return;
        try {
            rxWriterPool.execute(() -> drainRx(st));
        } catch (Throwable t) {
            st.writerRunning.set(false);
            st.rxFinished.complete(null);
        }
    }

    private void drainRx(StreamState st) {
        boolean done = false;
        boolean aborted = false;
        try {
            OutputStream out = st.sockOut;
            if (out == null) {
                st.writerRunning.set(false);
                return;
            }
            while (true) {
                int wroteBytes = 0;
                byte[] chunk;
                while ((chunk = st.rxQueue.poll()) != null) {
                    if (chunk == EOF_SENTINEL) {
                        done = true;
                        break;
                    }
                    out.write(chunk);
                    wroteBytes += chunk.length;
                    if (wroteBytes >= 65536) {
                        out.flush();
                        break;
                    }
                }
                if (wroteBytes > 0 && !done) {
                    out.flush();
                }
                if (done) break;
                if (!st.rxQueue.isEmpty()) {

                    st.writerRunning.set(false);
                    if (!st.rxQueue.isEmpty() && running.get() && !st.closed) {
                        scheduleRxDrain(st);
                    }
                    return;
                }
                st.writerRunning.set(false);
                if (st.rxQueue.isEmpty() || !running.get()) {
                    return;
                }
                if (!st.writerRunning.compareAndSet(false, true)) {
                    return;
                }
            }
        } catch (Exception ignored) {
            aborted = true;
            done = true;
        } finally {
            if (done) {
                st.writerRunning.set(false);
                Socket s = st.sock;
                if (s != null) {
                    try { s.shutdownOutput(); } catch (Exception ignored) {}
                    if (aborted) {
                        try { s.close(); } catch (Exception ignored) {}
                    }
                }
                st.rxFinished.complete(null);
                if (aborted) {
                    StreamState dead = streams.remove(st.streamId);
                    if (dead != null) {
                        totalInflight.addAndGet(-dead.clearUnackedCount());
                        dead.forceClose();
                    }
                    byte[] rst = new byte[5];
                    rst[0] = FT_STREAM_RST;
                    putIntBE(rst, 1, st.streamId);
                    sendFrame(rst, true, null, false);
                }
            }
        }
    }

    private void maintenanceLoop() {
        long lastPingMs = 0L;
        long lastCwndMs = System.currentTimeMillis();
        long lastAckedSnap = 0L;
        double ewmaDeliveryPps = 0.0;
        long lastDecayMs = System.currentTimeMillis();
        long offlineSinceMs = 0L;
        while (running.get()) {
            try {
                Thread.sleep(15L);
            } catch (InterruptedException e) {
                break;
            }
            long now = System.currentTimeMillis();
            int upLegs = getUpLegCount();
            if (upLegs == 0) {
                if (offlineSinceMs == 0L) offlineSinceMs = now;
                if (now - offlineSinceMs >= OFFLINE_ZOMBIE_PRUNE_MS && !streams.isEmpty()) {
                    LogBus.warn("Offline >25s: pruning " + streams.size() + " stale stream(s)");
                    for (StreamState st : streams.values()) {
                        totalInflight.addAndGet(-st.clearUnackedCount());
                        st.forceClose();
                    }
                    streams.clear();
                    offlineSinceMs = now;
                }
            } else {
                offlineSinceMs = 0L;
            }

            if (now - lastPingMs >= 500L) {
                lastPingMs = now;
                long tsUs = now * 1000L;
                for (KtalkLeg leg : legs) {
                    if (leg.isUp()) {
                        byte[] ping = new byte[10];
                        ping[0] = FT_LEG_PING;
                        ping[1] = (byte) leg.legId;
                        putLongBE(ping, 2, tsUs);
                        sendFrame(ping, true, leg, false);
                    }
                }
            }
            if (now - lastDecayMs >= 30_000L) {
                lastDecayMs = now;
                for (KtalkLeg leg : legs) leg.decayBaseRtt();
            }
            if (now - lastCwndMs >= 250L) {
                double elapsedSec = (now - lastCwndMs) / 1000.0;
                lastCwndMs = now;
                long curAcked = ackedPkts.get();
                long delta = Math.max(0L, curAcked - lastAckedSnap);
                lastAckedSnap = curAcked;
                if (delta > 0) {
                    double samplePps = delta / elapsedSec;
                    ewmaDeliveryPps = (ewmaDeliveryPps <= 1.0) ? samplePps : (ewmaDeliveryPps * 0.5 + samplePps * 0.5);
                }
                double qMs = getMaxQueueDelayMs();
                int cur = globalCwnd.get();
                int inflight = Math.max(0, totalInflight.get());
                int next = cur;
                int dynMaxCwnd = Math.min(380, Math.max(MAX_GLOBAL_CWND, 60 + Math.max(1, upLegs) * 40));
                if (qMs > 450.0) {
                    next = Math.max(MIN_GLOBAL_CWND, (cur * 50) / 100);
                } else if (qMs > 180.0) {
                    next = Math.max(MIN_GLOBAL_CWND, (cur * 70) / 100);
                } else if (delta > 0 && qMs < 120.0) {
                    double baseRttSec = Math.max(0.05, (getMinRttMs() > 0 ? getMinRttMs() : 120.0) / 1000.0);
                    int bdp = (int) Math.ceil(ewmaDeliveryPps * baseRttSec * 1.35);
                    int target = Math.max(MIN_GLOBAL_CWND, Math.min(dynMaxCwnd, bdp + 16 * Math.min(4, Math.max(1, upLegs))));
                    next = target > cur ? Math.min(target, cur + 16) : target;
                } else if (inflight == 0) {
                    ewmaDeliveryPps *= 0.5;
                    next = INIT_GLOBAL_CWND;
                }
                if (next != cur) globalCwnd.set(next);
            }

            double rttMs = getMinRttMs();
            long baseRto = rttMs > 0.0
                    ? Math.max(1600L, Math.min(4000L, (long) (rttMs * 6.0)))
                    : 2500L;
            int retxBudget = MAX_RETX_PER_TICK;

            for (Map.Entry<Integer, StreamState> e : streams.entrySet()) {
                int sid = e.getKey();
                StreamState st = e.getValue();
                byte[] dueAck = null;
                List<byte[]> dueRetx = null;
                List<Integer> dueRetxShift = null;
                boolean kill = false;
                synchronized (st) {
                    if (st.rxUnackedCount > 0) {
                        st.rxUnackedCount = 0;
                        dueAck = buildAckFrame(sid, st.nextRxSeq, st.buildSackBits());
                    }
                    if (upLegs > 0 && retxBudget > 0) {
                        for (SentPkt sp : st.txUnacked.values()) {
                            if (retxBudget <= 0) break;
                            long rto = Math.min(8000L, baseRto << Math.min(sp.retries, 2));
                            if (!sp.sacked && (now - sp.sentAtMs) >= rto) {
                                if (sp.retries >= 6) {
                                    kill = true;
                                    break;
                                }
                                sp.sentAtMs = now;
                                sp.retries++;
                                retxBudget--;
                                if (dueRetx == null) {
                                    dueRetx = new ArrayList<>(4);
                                    dueRetxShift = new ArrayList<>(4);
                                }
                                dueRetx.add(sp.frame);
                                dueRetxShift.add(sp.retries);
                            }
                        }
                    }
                }
                if (dueAck != null) sendFrame(dueAck, true, null, false);
                if (kill) {
                    StreamState dead = streams.remove(sid);
                    if (dead != null) {
                        totalInflight.addAndGet(-dead.clearUnackedCount());
                        dead.forceClose();
                    }
                    byte[] rst = new byte[5];
                    rst[0] = FT_STREAM_RST;
                    putIntBE(rst, 1, sid);
                    sendFrame(rst, true, null, false);
                } else if (dueRetx != null) {
                    int baseKey = sid >>> 1;
                    for (int i = 0; i < dueRetx.size(); i++) {

                        KtalkLeg alt = pickLeg(baseKey + dueRetxShift.get(i), -1);
                        sendFrame(dueRetx.get(i), false, alt, false);
                    }
                }
            }
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket sock = socksServer.accept();
                sock.setTcpNoDelay(true);
                try {
                    socketPool.execute(() -> handleSocksClient(sock));
                } catch (Throwable t) {
                    try { sock.close(); } catch (IOException ignored) {}
                    if (running.get()) {
                        LogBus.warn("SOCKS5 dispatch error: " + t.getMessage());
                    }
                }
            } catch (IOException e) {
                if (running.get()) {
                    LogBus.warn("SOCKS5 accept error: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void handleSocksClient(Socket sock) {
        try {
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();
            byte[] greeting = readExact(in, 2);
            if (greeting[0] != 5) return;
            int nMethods = greeting[1] & 0xFF;
            readExact(in, nMethods);
            out.write(new byte[]{5, 0});
            out.flush();

            byte[] req = readExact(in, 4);
            if (req[0] != 5) return;
            int cmd = req[1] & 0xFF;
            int atyp = req[3] & 0xFF;
            byte[] targetEncoded;
            if (atyp == 1) {
                byte[] ip = readExact(in, 4);
                byte[] port = readExact(in, 2);
                targetEncoded = new byte[7];
                targetEncoded[0] = 1;
                System.arraycopy(ip, 0, targetEncoded, 1, 4);
                System.arraycopy(port, 0, targetEncoded, 5, 2);
            } else if (atyp == 3) {
                int len = in.read();
                if (len < 0) return;
                byte[] dom = readExact(in, len);
                byte[] port = readExact(in, 2);
                targetEncoded = new byte[4 + len];
                targetEncoded[0] = 3;
                targetEncoded[1] = (byte) len;
                System.arraycopy(dom, 0, targetEncoded, 2, len);
                System.arraycopy(port, 0, targetEncoded, 2 + len, 2);
            } else if (atyp == 4) {
                byte[] ip = readExact(in, 16);
                byte[] port = readExact(in, 2);
                targetEncoded = new byte[19];
                targetEncoded[0] = 4;
                System.arraycopy(ip, 0, targetEncoded, 1, 16);
                System.arraycopy(port, 0, targetEncoded, 17, 2);
            } else {
                out.write(new byte[]{5, 8, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
                return;
            }

            if (cmd == 1) {
                if ((atyp == 1 && isPrivateLanIpv4(targetEncoded))
                        || (atyp == 4 && (!allowIpv6 || isBlockedIpv6Target(targetEncoded)))) {

                    out.write(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                handleSocksConnect(sock, in, out, targetEncoded);
            } else if (cmd == 3) {
                handleSocksUdpAssociate(sock, in, out);
            } else {
                out.write(new byte[]{5, 7, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private void handleSocksConnect(Socket sock, InputStream in, OutputStream out, byte[] targetEncoded) throws Exception {
        long waitEnd = System.currentTimeMillis() + 4500L;
        while (getUpLegCount() == 0 && running.get() && System.currentTimeMillis() < waitEnd) {
            Thread.sleep(50L);
        }
        if (getUpLegCount() == 0) {
            out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
            out.flush();
            return;
        }
        int sid = nextStreamId.getAndAdd(2);
        StreamState st = new StreamState(sid);
        streams.put(sid, st);

        byte[] syn = new byte[5 + targetEncoded.length];
        syn[0] = FT_STREAM_SYN;
        putIntBE(syn, 1, sid);
        System.arraycopy(targetEncoded, 0, syn, 5, targetEncoded.length);

        sendSynDual(syn, sid);

        boolean ok = false;
        long[] retryWaitsMs = {450L, 800L, 1200L, 1800L, 2500L};
        for (int attempt = 0; attempt < retryWaitsMs.length; attempt++) {
            try {
                ok = st.synFuture.get(retryWaitsMs[attempt], TimeUnit.MILLISECONDS);
                break;
            } catch (java.util.concurrent.TimeoutException te) {
                if (!running.get() || st.closed || attempt + 1 >= retryWaitsMs.length) {
                    streams.remove(sid);
                    out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
                    out.flush();
                    return;
                }
                KtalkLeg alt = pickLeg((sid >>> 1) + attempt + 1, -1);
                sendFrame(syn, true, alt, false);
            } catch (Exception e) {
                streams.remove(sid);
                out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
                out.flush();
                return;
            }
        }
        if (!ok) {
            streams.remove(sid);
            out.write(new byte[]{5, 5, 0, 1, 0, 0, 0, 0, 0, 0});
            out.flush();
            return;
        }

        out.write(new byte[]{5, 0, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();

        st.sock = sock;
        st.sockOut = out;
        if (!st.rxQueue.isEmpty()) {
            scheduleRxDrain(st);
        }

        try {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                int off = 0;
                while (off < n) {
                    if (st.closed) throw new IOException("stream reset");
                    int c = Math.min(MAX_STREAM_CHUNK, n - off);
                    byte[] frame;
                    synchronized (st) {
                        while (((st.txUnacked.size() >= STREAM_FAIR_BYPASS && totalInflight.get() >= globalCwnd.get())
                                || st.txUnacked.size() >= MAX_STREAM_INFLIGHT)
                                && !st.closed && running.get()) {
                            st.wait(10);
                        }
                        if (st.closed || !running.get()) throw new IOException("stream closed");
                        long seq = st.nextTxSeq;
                        st.nextTxSeq = nextSeq(seq);
                        frame = new byte[9 + c];
                        frame[0] = FT_STREAM_DATA;
                        putIntBE(frame, 1, sid);
                        putIntBE(frame, 5, (int) seq);
                        System.arraycopy(buf, off, frame, 9, c);
                        st.txUnacked.put(seq, new SentPkt(frame, System.currentTimeMillis()));
                        totalInflight.incrementAndGet();
                    }
                    sendFrame(frame, false, null, true);
                    off += c;
                }
            }
        } catch (Exception ignored) {
        } finally {
            sendFin(st);
        }

        try {
            st.rxFinished.get(30, TimeUnit.SECONDS);
        } catch (Exception ignored) {}
    }

    private void sendFin(StreamState st) {
        byte[] finFrame = null;
        synchronized (st) {
            if (!st.finSent && !st.closed) {
                st.finSent = true;
                long seq = st.nextTxSeq;
                st.nextTxSeq = nextSeq(seq);
                finFrame = new byte[9];
                finFrame[0] = FT_STREAM_FIN;
                putIntBE(finFrame, 1, st.streamId);
                putIntBE(finFrame, 5, (int) seq);
                st.txUnacked.put(seq, new SentPkt(finFrame, System.currentTimeMillis()));
                totalInflight.incrementAndGet();
            }
        }
        if (finFrame != null) sendFrame(finFrame, true, null, false);
    }

    private void handleSocksUdpAssociate(Socket tcpControl, InputStream in, OutputStream out) throws IOException {
        int flowId = nextUdpFlowId.getAndIncrement();
        InetAddress bindAddr = tcpControl.getLocalAddress();
        DatagramSocket udpSock = new DatagramSocket(new InetSocketAddress(bindAddr, 0));
        int udpPort = udpSock.getLocalPort();

        UdpRelay relay = new UdpRelay(flowId, udpSock);
        udpRelays.put(flowId, relay);

        byte[] ip = bindAddr.getAddress();
        byte[] resp = new byte[4 + ip.length + 2];
        resp[0] = 5;
        resp[1] = 0;
        resp[2] = 0;
        resp[3] = (byte) (ip.length == 4 ? 1 : 4);
        System.arraycopy(ip, 0, resp, 4, ip.length);
        resp[4 + ip.length] = (byte) (udpPort >>> 8);
        resp[5 + ip.length] = (byte) udpPort;
        out.write(resp);
        out.flush();

        socketPool.execute(relay::rxLoop);

        try {
            byte[] tmp = new byte[64];
            while (in.read(tmp) >= 0) {

            }
        } catch (IOException ignored) {
        } finally {
            udpRelays.remove(flowId);
            relay.close();
            byte[] closeFrame = new byte[5];
            closeFrame[0] = FT_UDP_CLOSE;
            putIntBE(closeFrame, 1, flowId);
            sendFrame(closeFrame, true, null, false);
        }
    }

    private final class UdpRelay {
        final int flowId;
        final DatagramSocket sock;
        volatile SocketAddress clientAddr;
        final AtomicBoolean closed = new AtomicBoolean(false);

        UdpRelay(int flowId, DatagramSocket sock) {
            this.flowId = flowId;
            this.sock = sock;
        }

        void rxLoop() {
            byte[] buf = new byte[4096];
            DatagramPacket dp = new DatagramPacket(buf, buf.length);
            while (!closed.get() && running.get()) {
                try {
                    dp.setLength(buf.length);
                    sock.receive(dp);
                    int len = dp.getLength();
                    if (len < 7 || buf[2] != 0) continue;
                    int atyp = buf[3] & 0xFF;
                    int dstPort = -1;
                    if (atyp == 1 && len >= 10) {
                        dstPort = ((buf[8] & 0xFF) << 8) | (buf[9] & 0xFF);
                    } else if (atyp == 4 && len >= 22) {
                        dstPort = ((buf[20] & 0xFF) << 8) | (buf[21] & 0xFF);
                    } else if (atyp == 3 && len >= 7) {
                        int dlen = buf[4] & 0xFF;
                        if (len >= 7 + dlen) {
                            dstPort = ((buf[5 + dlen] & 0xFF) << 8) | (buf[6 + dlen] & 0xFF);
                        }
                    } else {
                        continue;
                    }

                    if (!allowIpv6 && atyp == 4) continue;
                    if (!allowQuic && dstPort == 443) continue;
                    clientAddr = dp.getSocketAddress();
                    int bodyLen = len - 3;
                    byte[] frame = new byte[5 + bodyLen];
                    frame[0] = FT_UDP_DATA;
                    putIntBE(frame, 1, flowId);
                    System.arraycopy(buf, 3, frame, 5, bodyLen);

                    sendFrame(frame, bodyLen <= 280, null, bodyLen > 280);
                } catch (IOException e) {
                    break;
                }
            }
        }

        void deliverFromMux(byte[] frame, int targetOff) {
            SocketAddress dst = clientAddr;
            if (dst == null || closed.get()) return;
            int bodyLen = frame.length - targetOff;
            byte[] out = new byte[3 + bodyLen];
            System.arraycopy(frame, targetOff, out, 3, bodyLen);
            try {
                sock.send(new DatagramPacket(out, out.length, dst));
            } catch (IOException ignored) {}
        }

        void close() {
            closed.set(true);
            sock.close();
        }
    }

    private static final class SentPkt {
        final byte[] frame;
        long sentAtMs;
        int retries;
        boolean sacked;

        SentPkt(byte[] frame, long sentAtMs) {
            this.frame = frame;
            this.sentAtMs = sentAtMs;
        }
    }

    private static final class StreamState {
        final int streamId;
        final CompletableFuture<Boolean> synFuture = new CompletableFuture<>();
        final CompletableFuture<Void> rxFinished = new CompletableFuture<>();
        final ConcurrentLinkedQueue<byte[]> rxQueue = new ConcurrentLinkedQueue<>();
        final AtomicBoolean writerRunning = new AtomicBoolean(false);
        final TreeMap<Long, SentPkt> txUnacked = new TreeMap<>();
        final TreeMap<Long, byte[]> rxOoo = new TreeMap<>();
        volatile Socket sock;
        volatile OutputStream sockOut;
        long nextTxSeq = 1;
        long nextRxSeq = 1;
        long rxFinSeq = -1;
        int rxUnackedCount = 0;
        boolean finSent = false;
        boolean eofPushed = false;
        volatile boolean closed = false;

        StreamState(int streamId) {
            this.streamId = streamId;
        }

        void pushRx(byte[] data) {
            rxQueue.offer(data);
        }

        synchronized int clearUnackedCount() {
            int n = txUnacked.size();
            txUnacked.clear();
            return n;
        }

        long buildSackBits() {
            long bits = 0L;
            for (Long seq : rxOoo.keySet()) {
                long d = seq - nextRxSeq;
                if (d >= 1 && d <= 64) bits |= (1L << (d - 1));
            }
            return bits;
        }

        boolean isDone() {
            return eofPushed && finSent && txUnacked.isEmpty();
        }

        synchronized void forceClose() {
            closed = true;
            synFuture.complete(false);
            if (!eofPushed) {
                eofPushed = true;
                rxQueue.offer(EOF_SENTINEL);
            }
            rxFinished.complete(null);
            Socket s = sock;
            if (s != null) {
                try { s.close(); } catch (Exception ignored) {}
            }
            notifyAll();
        }
    }

    private static boolean isBlockedIpv6Target(byte[] targetEncoded) {
        if (targetEncoded.length < 19 || targetEncoded[0] != 4) return false;
        int port = ((targetEncoded[17] & 0xFF) << 8) | (targetEncoded[18] & 0xFF);

        if (port == 5222) return true;
        int b0 = targetEncoded[1] & 0xFF;
        int b1 = targetEncoded[2] & 0xFF;

        if (b0 == 0xFF || (b0 & 0xFE) == 0xFC || (b0 == 0xFE && (b1 & 0xC0) == 0x80)) return true;
        boolean allZero15 = true;
        for (int i = 1; i <= 15; i++) {
            if (targetEncoded[i] != 0) { allZero15 = false; break; }
        }
        return allZero15 && (targetEncoded[16] == 0 || targetEncoded[16] == 1);
    }

    private static boolean isPrivateLanIpv4(byte[] targetEncoded) {
        if (targetEncoded.length < 5 || targetEncoded[0] != 1) return false;
        int a = targetEncoded[1] & 0xFF;
        int b = targetEncoded[2] & 0xFF;
        return a == 10 || a == 127 || a == 0
                || (a == 192 && b == 168)
                || (a == 172 && b >= 16 && b <= 31)
                || (a == 169 && b == 254)
                || (a == 100 && b >= 64 && b <= 127);
    }

    private static byte[] wrapUncodedShard(byte[] muxFrame) {
        byte[] out = new byte[9 + muxFrame.length];
        out[5] = 1;
        out[7] = (byte) (muxFrame.length >>> 8);
        out[8] = (byte) muxFrame.length;
        System.arraycopy(muxFrame, 0, out, 9, muxFrame.length);
        return out;
    }

    private static byte[] unwrapShard(byte[] raw) {
        if (raw.length < 9) return null;
        int shardIdx = raw[4] & 0xFF;
        int dataN = raw[5] & 0xFF;
        int origLen = ((raw[7] & 0xFF) << 8) | (raw[8] & 0xFF);
        if (shardIdx >= dataN || 9 + origLen > raw.length) return null;
        return Arrays.copyOfRange(raw, 9, 9 + origLen);
    }

    private static byte[] buildAckFrame(int sid, long ackSeq, long sackBits) {
        byte[] f = new byte[21];
        f[0] = FT_STREAM_ACK;
        putIntBE(f, 1, sid);
        putIntBE(f, 5, (int) ackSeq);
        putLongBE(f, 9, sackBits);
        putIntBE(f, 17, STREAM_RWND);
        return f;
    }

    private static long nextSeq(long seq) {
        long n = (seq + 1L) & 0xFFFFFFFFL;
        return n == 0 ? 1L : n;
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException("SOCKS5 EOF");
            off += r;
        }
        return buf;
    }

    private static int getIntBE(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
                | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    private static long getU32BE(byte[] b, int o) {
        return getIntBE(b, o) & 0xFFFFFFFFL;
    }

    private static long getLongBE(byte[] b, int o) {
        return ((getU32BE(b, o) << 32) | getU32BE(b, o + 4));
    }

    private static void putIntBE(byte[] b, int o, int v) {
        b[o] = (byte) (v >>> 24);
        b[o + 1] = (byte) (v >>> 16);
        b[o + 2] = (byte) (v >>> 8);
        b[o + 3] = (byte) v;
    }

    private static void putLongBE(byte[] b, int o, long v) {
        putIntBE(b, o, (int) (v >>> 32));
        putIntBE(b, o + 4, (int) v);
    }
}
