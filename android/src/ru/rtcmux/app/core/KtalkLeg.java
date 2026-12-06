package ru.rtcmux.app.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class KtalkLeg {
    public interface PacketCallback {
        void onPacket(int legId, byte[] sealedPacket);
        default void onLegUp(int legId) {}
    }

    public static final class RoomPeerFallback {
        private volatile String ep = "";
        private volatile long seenMs = 0L;

        void update(String peer) {
            ep = peer;
            seenMs = System.currentTimeMillis();
        }

        void clearIf(String peer) {
            if (peer.equals(ep)) {
                ep = "";
                seenMs = 0L;
            }
        }

        String getFresh() {
            String cur = ep;
            if (!cur.isEmpty() && (System.currentTimeMillis() - seenMs) <= PEER_LATCH_TTL_MS) {
                return cur;
            }
            return "";
        }
    }

    private static final int MAX_BATCH_RAW = 9_000;
    private static final int LO_QUEUE_CAP = 64;
    private static final long PEER_LATCH_TTL_MS = 4_000L;
    private static final long PEER_FALLBACK_TTL_MS = 6_000L;
    private static final long ROTATE_PERIOD_SEC = 120L;
    private static final long MIN_SESSION_BEFORE_ROTATE_SEC = 15L;
    private static final Pattern JID_PAT = Pattern.compile("<jid>([^<]+)</jid>");
    private static final Pattern COLIBRI_WS_PAT = Pattern.compile("<web-socket[^>]*\\burl=['\"](wss?://[^'\"]+)['\"]");

    public final int legId;
    public final String name;
    public final String host;
    public final String slug;
    public final String origin;
    public final String referer;
    public final String displayName;
    private final long initialDelayMs;
    private final long rotatePhaseSec;
    private final RoomPeerFallback roomFallback;

    private final PacketCallback callback;
    private final Object txLock = new Object();
    private final ArrayDeque<byte[]> hiQueue = new ArrayDeque<>(256);
    private final ArrayDeque<byte[]> loQueue = new ArrayDeque<>(LO_QUEUE_CAP);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean plannedRotate = new AtomicBoolean(false);
    private volatile boolean up = false;
    private volatile double rttMs = 0.0;
    private volatile double lastRttMs = 0.0;
    private volatile double baseRttMs = 0.0;
    private volatile WsClient activeXmpp;
    private volatile WsClient activeColibri;
    private Thread supervisorThread;

    public KtalkLeg(int legId, String name, String roomUrl, String displayName,
                    long initialDelayMs, long rotatePhaseSec, RoomPeerFallback roomFallback, PacketCallback callback) {
        URI u = URI.create(roomUrl.trim());
        this.legId = legId;
        this.name = name;
        this.initialDelayMs = initialDelayMs;
        this.rotatePhaseSec = rotatePhaseSec;
        this.roomFallback = roomFallback;
        this.host = u.getHost();
        String path = u.getPath() == null ? "" : u.getPath();
        String[] parts = path.split("/");
        String foundSlug = "";
        for (String p : parts) {
            if (!p.isEmpty()) {
                foundSlug = p;
                break;
            }
        }
        if (host == null || foundSlug.isEmpty()) {
            throw new IllegalArgumentException("Invalid Kontur.Talk room URL: " + roomUrl);
        }
        this.slug = foundSlug;
        String scheme = u.getScheme() == null ? "https" : u.getScheme();
        this.origin = scheme + "://" + host + (u.getPort() > 0 ? (":" + u.getPort()) : "");
        this.referer = this.origin + "/" + this.slug;
        this.displayName = displayName;
        this.callback = callback;
    }

    public boolean isUp() {
        return up;
    }

    public double getRttMs() {
        return rttMs;
    }

    public double getQueueDelayMs() {
        if (baseRttMs <= 0.0 || lastRttMs <= baseRttMs) return 0.0;
        return lastRttMs - baseRttMs;
    }

    public void updateRttMs(double sampleMs) {
        if (sampleMs <= 0 || sampleMs > 10_000) return;
        lastRttMs = sampleMs;
        double cur = this.rttMs;
        this.rttMs = (cur <= 0.0) ? sampleMs : (cur * 0.75 + sampleMs * 0.25);
        if (baseRttMs <= 0.0 || sampleMs < baseRttMs) {
            baseRttMs = sampleMs;
        }
    }

    public void decayBaseRtt() {
        if (baseRttMs > 0.0 && lastRttMs > baseRttMs && lastRttMs < baseRttMs * 2.0) {
            baseRttMs = Math.min(lastRttMs, baseRttMs * 1.02);
        }
    }

    public boolean offerPriority(byte[] pkt) {
        if (!up || stopped.get()) return false;
        synchronized (txLock) {
            if (hiQueue.size() >= 256) return false;
            hiQueue.addLast(pkt);
            txLock.notify();
            return true;
        }
    }

    public boolean offerBulk(byte[] pkt) {
        if (!up || stopped.get()) return false;
        synchronized (txLock) {
            if (loQueue.size() >= LO_QUEUE_CAP) return false;
            loQueue.addLast(pkt);
            txLock.notify();
            return true;
        }
    }

    public void sendBulkBlocking(byte[] pkt) {
        if (!up || stopped.get()) return;
        long deadline = System.currentTimeMillis() + 250L;
        synchronized (txLock) {
            while (loQueue.size() >= LO_QUEUE_CAP && up && !stopped.get()) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) return;
                try {
                    txLock.wait(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (!up || stopped.get()) return;
            loQueue.addLast(pkt);
            txLock.notify();
        }
    }

    public void start() {
        supervisorThread = new Thread(this::supervisorLoop, "ktalk-sup-" + name);
        supervisorThread.setDaemon(true);
        supervisorThread.start();
    }

    public void stop() {
        stopped.set(true);
        up = false;
        WsClient c = activeColibri;
        if (c != null) c.close();
        WsClient x = activeXmpp;
        if (x != null) x.close();
        synchronized (txLock) {
            hiQueue.clear();
            loQueue.clear();
            txLock.notifyAll();
        }
        if (supervisorThread != null) supervisorThread.interrupt();
    }

    private void supervisorLoop() {
        if (initialDelayMs > 0 && !stopped.get()) {
            try {
                Thread.sleep(initialDelayMs);
            } catch (InterruptedException e) {
                return;
            }
        }
        long backoffMs = 1000L;
        while (!stopped.get()) {
            long started = System.currentTimeMillis();
            plannedRotate.set(false);
            try {
                runSessionOnce();
            } catch (Exception e) {
                if (!stopped.get() && !plannedRotate.get()) {
                    LogBus.warn("[" + name + "] disconnected: " + e.getMessage());
                }
            } finally {
                up = false;
                WsClient c = activeColibri;
                if (c != null) { c.close(); activeColibri = null; }
                WsClient x = activeXmpp;
                if (x != null) { x.close(); activeXmpp = null; }
            }
            if (stopped.get()) break;
            if (plannedRotate.getAndSet(false)) {
                backoffMs = 1000L;
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException e) {
                    break;
                }
                continue;
            }
            if (System.currentTimeMillis() - started > 30_000L) {
                backoffMs = 1000L;
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException e) {
                break;
            }
            backoffMs = Math.min(backoffMs * 2L, 10_000L);
        }
    }

    private void runSessionOnce() throws Exception {

        String roomJson = httpJson(origin + "/api/rooms/" + slug, null);
        String confId = jsonString(roomJson, "conferenceId");
        boolean allowAnon = jsonBool(roomJson, "allowAnonymous");
        if (confId == null || confId.isEmpty()) {
            throw new IOException("Missing conferenceId in /api/rooms response");
        }
        if (!allowAnon) {
            throw new IOException("Room '" + slug + "' does not allow anonymous guests");
        }

        String secret = UUID.randomUUID().toString().replace("-", "");
        String authBody = "{\"name\":\"" + jsonEscape(displayName) + "\",\"anonymousSecret\":\""
                + secret + "\",\"consentOnCreate\":false,\"isGuest\":false}";
        String authJson = httpJson(origin + "/api/authorize/session", authBody);
        String token = jsonString(authJson, "token");
        if (token == null || token.isEmpty()) {
            throw new IOException("Missing token in /api/authorize/session response");
        }

        String wsScheme = origin.startsWith("http://") ? "ws" : "wss";
        String xmppUrl = wsScheme + "://" + host + "/jitsi/xmpp-websocket?room=" + confId + "&sessionToken=" + token;
        WsClient xws = WsClient.connect(xmppUrl, origin, "xmpp", 12_000);
        activeXmpp = xws;
        xws.setReadTimeout(12_000);

        xws.sendText("<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>");
        xws.recvText();
        xws.recvText();

        xws.sendText("<auth xmlns='urn:ietf:params:xml:ns:xmpp-sasl' mechanism='ANONYMOUS'/>");
        String sasl = xws.recvText();
        if (!sasl.contains("<success")) {
            throw new IOException("XMPP SASL failed: " + sasl);
        }

        xws.sendText("<open xmlns='urn:ietf:params:xml:ns:xmpp-framing' to='meet.jitsi' version='1.0'/>");
        xws.recvText();
        xws.recvText();

        xws.sendText("<iq id='bind1' type='set' xmlns='jabber:client'><bind xmlns='urn:ietf:params:xml:ns:xmpp-bind'/></iq>");
        String bindResp = xws.recvText();
        Matcher jm = JID_PAT.matcher(bindResp);
        if (!jm.find()) {
            throw new IOException("Missing <jid> in bind response");
        }
        String jid = jm.group(1);
        int slash = jid.lastIndexOf('/');
        String nick = slash >= 0 ? jid.substring(slash + 1) : jid;

        xws.sendText("<iq id='conf1' to='focus.meet.jitsi' type='set' xmlns='jabber:client'>"
                + "<conference xmlns='http://jitsi.org/protocol/focus' room='" + confId + "@muc.meet.jitsi'/></iq>");
        xws.sendText("<presence to='" + confId + "@muc.meet.jitsi/" + nick + "' xmlns='jabber:client'>"
                + "<x xmlns='http://jabber.org/protocol/muc'/>"
                + "<c xmlns='http://jabber.org/protocol/caps' hash='sha-1' node='https://jitsi.org/jitsi-meet' ver='rtcmux-and-" + nick + "'/>"
                + "</presence>");
        xws.setReadTimeout(0);

        LogBus.info("[" + name + "] joined MUC (" + host + "/" + slug + ", nick=" + nick + ")");

        AtomicBoolean sessionClosed = new AtomicBoolean(false);
        Thread xmppPingThread = new Thread(() -> {
            long seq = 0;
            while (!stopped.get() && !sessionClosed.get()) {
                try {
                    Thread.sleep(15_000L);
                    if (stopped.get() || sessionClosed.get()) break;
                    seq++;
                    xws.sendText("<iq id='xp" + seq + "' to='meet.jitsi' type='get' xmlns='jabber:client'>"
                            + "<ping xmlns='urn:xmpp:ping'/></iq>");
                } catch (Exception e) {
                    xws.close();
                    break;
                }
            }
        }, "xmpp-ping-" + name);
        xmppPingThread.setDaemon(true);
        xmppPingThread.start();

        final PeerLatch latch = new PeerLatch();
        Thread colibriThread = null;

        try {
            while (!stopped.get() && !sessionClosed.get()) {
                String stanza = xws.recvText();
                if (stanza.contains("disco#info") && "get".equals(xmlAttr(stanza, "type"))) {
                    String id = xmlAttr(stanza, "id");
                    String from = xmlAttr(stanza, "from");
                    String node = xmlAttr(stanza, "node");
                    String nodeAttr = (node != null && !node.isEmpty()) ? (" node='" + node + "'") : "";
                    if (id != null && from != null) {
                        xws.sendText("<iq id='" + id + "' to='" + from + "' type='result' xmlns='jabber:client'>"
                                + "<query xmlns='http://jabber.org/protocol/disco#info'" + nodeAttr + ">"
                                + "<feature var='urn:xmpp:jingle:1'/><feature var='urn:xmpp:jingle:apps:rtp:1'/>"
                                + "<feature var='urn:xmpp:jingle:apps:rtp:audio'/><feature var='urn:xmpp:jingle:apps:rtp:video'/>"
                                + "<feature var='urn:xmpp:jingle:apps:dtls:0'/><feature var='urn:xmpp:jingle:transports:ice-udp:1'/>"
                                + "<feature var='urn:ietf:rfc:5761'/><feature var='urn:ietf:rfc:5888'/>"
                                + "<feature var='http://jitsi.org/tcc'/><feature var='https://jitsi.org/meet/jitsi-meet-source-name'/>"
                                + "<feature var='http://jitsi.org/protocol/colibri'/>"
                                + "</query></iq>");
                    }
                } else if (stanza.contains("urn:xmpp:ping") && "get".equals(xmlAttr(stanza, "type"))) {
                    String id = xmlAttr(stanza, "id");
                    String from = xmlAttr(stanza, "from");
                    if (id != null && from != null) {
                        xws.sendText("<iq id='" + id + "' to='" + from + "' type='result' xmlns='jabber:client'/>");
                    }
                } else if (stanza.contains("session-initiate")) {
                    String id = xmlAttr(stanza, "id");
                    String from = xmlAttr(stanza, "from");
                    if (id != null && from != null) {
                        xws.sendText("<iq id='" + id + "' to='" + from + "' type='result' xmlns='jabber:client'/>");
                    }
                    Matcher wm = COLIBRI_WS_PAT.matcher(stanza);
                    if (wm.find()) {
                        String colibriUrl = wm.group(1).replace("&amp;", "&");
                        if (activeColibri != null) activeColibri.close();
                        if (colibriThread != null) colibriThread.interrupt();
                        latch.clear();
                        colibriThread = new Thread(() -> runColibri(colibriUrl, nick, latch, xws, sessionClosed),
                                "colibri-" + name);
                        colibriThread.setDaemon(true);
                        colibriThread.start();
                    }
                } else if (stanza.contains("session-terminate")) {
                    String id = xmlAttr(stanza, "id");
                    String from = xmlAttr(stanza, "from");
                    if (id != null && from != null) {
                        xws.sendText("<iq id='" + id + "' to='" + from + "' type='result' xmlns='jabber:client'/>");
                    }
                    up = false;
                    latch.clear();
                    if (activeColibri != null) { activeColibri.close(); activeColibri = null; }
                    LogBus.info("[" + name + "] session-terminate, waiting for peer");
                } else if (stanza.contains("<presence") && stanza.contains("unavailable")) {
                    String from = xmlAttr(stanza, "from");
                    if (from != null) {
                        int sl = from.lastIndexOf('/');
                        if (sl >= 0 && sl + 1 < from.length()) {
                            String goneNick = from.substring(sl + 1);
                            latch.clearIf(goneNick);
                            if (roomFallback != null) roomFallback.clearIf(goneNick);
                        }
                    }
                }
            }
        } finally {
            sessionClosed.set(true);
            xmppPingThread.interrupt();
            if (colibriThread != null) colibriThread.interrupt();
        }
    }

    private void runColibri(String colibriUrl, String selfNick, PeerLatch latch, WsClient parentXmpp, AtomicBoolean sessionClosed) {
        WsClient cws = null;
        Thread txThread = null;
        Thread pingThread = null;
        try {
            cws = WsClient.connect(colibriUrl, origin, null, 12_000);
            activeColibri = cws;
            up = true;
            LogBus.info("[" + name + "] colibri-ws UP");
            callback.onLegUp(legId);

            final WsClient wsRef = cws;
            AtomicBoolean colClosed = new AtomicBoolean(false);

            txThread = new Thread(() -> {
                ByteArrayOutputStream batch = new ByteArrayOutputStream(MAX_BATCH_RAW + 64);
                while (!stopped.get() && !colClosed.get() && !sessionClosed.get()) {
                    try {
                        batch.reset();
                        boolean fromHi = false;
                        byte[] toSend = null;
                        synchronized (txLock) {
                            while (hiQueue.isEmpty() && loQueue.isEmpty()
                                    && !stopped.get() && !colClosed.get() && !sessionClosed.get()) {
                                txLock.wait(1000L);
                            }
                            if (stopped.get() || colClosed.get() || sessionClosed.get()) break;

                            while (!hiQueue.isEmpty()) {
                                byte[] next = hiQueue.peekFirst();
                                if (batch.size() > 0 && batch.size() + 2 + next.length > MAX_BATCH_RAW) break;
                                appendPkt(batch, hiQueue.pollFirst());
                                fromHi = true;
                            }

                            if (batch.size() == 0) {
                                while (!loQueue.isEmpty()) {
                                    byte[] next = loQueue.peekFirst();
                                    if (batch.size() > 0 && batch.size() + 2 + next.length > MAX_BATCH_RAW) break;
                                    appendPkt(batch, loQueue.pollFirst());
                                }
                                txLock.notifyAll();
                            }
                            if (batch.size() > 0) {
                                toSend = batch.toByteArray();
                            }
                        }
                        if (toSend != null) {
                            sendColibriBatch(wsRef, toSend, latch, roomFallback, legId, fromHi);
                        }
                    } catch (InterruptedException e) {
                        break;
                    } catch (Exception e) {
                        wsRef.close();
                        break;
                    }
                }
            }, "colibri-tx-" + name);
            txThread.setDaemon(true);
            txThread.start();

            final long rotateDelaySec = computeRotationDelaySec(rotatePhaseSec);
            final long rotateAtMs = System.currentTimeMillis() + rotateDelaySec * 1000L;
            pingThread = new Thread(() -> {
                int ticks = 0;
                while (!stopped.get() && !colClosed.get() && !sessionClosed.get()) {
                    try {
                        Thread.sleep(1_000L);
                        if (stopped.get() || colClosed.get() || sessionClosed.get()) break;
                        if (System.currentTimeMillis() >= rotateAtMs) {

                            up = false;
                            plannedRotate.set(true);
                            LogBus.info("[" + name + "] rotating cleanly");
                            Thread.sleep(250L);
                            wsRef.close();
                            parentXmpp.close();
                            break;
                        }
                        if (++ticks >= 15) {
                            ticks = 0;
                            wsRef.sendPing();
                        }
                    } catch (Exception e) {
                        wsRef.close();
                        break;
                    }
                }
            }, "colibri-ping-" + name);
            pingThread.setDaemon(true);
            pingThread.start();

            while (!stopped.get() && !sessionClosed.get()) {
                String txt = cws.recvText();
                if (!txt.contains("EndpointMessage")) {
                    if (txt.contains("EndpointExpired")) {
                        String ep = jsonString(txt, "endpoint");
                        if (ep != null) {
                            latch.clearIf(ep);
                            if (roomFallback != null) roomFallback.clearIf(ep);
                        }
                    }
                    continue;
                }
                String from = fastJsonString(txt, "from");
                if (selfNick.equals(from)) continue;
                String role = fastJsonString(txt, "role");
                if ("c".equals(role)) continue;
                int msgLane = fastJsonInt(txt, "lane");
                String rB64 = fastJsonString(txt, "r");
                if (rB64 == null || rB64.isEmpty()) continue;
                byte[] raw;
                try {
                    raw = Base64.getDecoder().decode(rB64);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (from != null && !from.isEmpty()) {
                    latch.update(from, msgLane, legId);
                    if (roomFallback != null) roomFallback.update(from);
                }
                int off = 0;
                while (off + 2 <= raw.length) {
                    int plen = ((raw[off] & 0xFF) << 8) | (raw[off + 1] & 0xFF);
                    off += 2;
                    if (plen == 0 || off + plen > raw.length) break;
                    byte[] pkt = new byte[plen];
                    System.arraycopy(raw, off, pkt, 0, plen);
                    off += plen;
                    callback.onPacket(legId, pkt);
                }
            }
            colClosed.set(true);
        } catch (Exception e) {
            if (!stopped.get() && !sessionClosed.get() && !plannedRotate.get()) {
                LogBus.warn("[" + name + "] colibri-ws closed: " + e.getMessage());

                parentXmpp.close();
            }
        } finally {
            up = false;
            if (txThread != null) txThread.interrupt();
            if (pingThread != null) pingThread.interrupt();
            if (cws != null) cws.close();
        }
    }

    private static void appendPkt(ByteArrayOutputStream out, byte[] pkt) {
        out.write((pkt.length >>> 8) & 0xFF);
        out.write(pkt.length & 0xFF);
        out.write(pkt, 0, pkt.length);
    }

    private static long computeRotationDelaySec(long phaseSec) {
        long nowSec = System.currentTimeMillis() / 1000L;
        long rem = (ROTATE_PERIOD_SEC + (phaseSec % ROTATE_PERIOD_SEC) - (nowSec % ROTATE_PERIOD_SEC))
                % ROTATE_PERIOD_SEC;
        long wait = (rem < MIN_SESSION_BEFORE_ROTATE_SEC) ? 115L : rem;
        return Math.min(wait, 118L);
    }

    private static void sendColibriBatch(WsClient cws, byte[] rawBatch, PeerLatch latch,
                                         RoomPeerFallback roomFallback, int laneId, boolean allowBroadcast) throws IOException {
        String to = latch.getTarget(roomFallback, allowBroadcast);
        if (to == null) return;
        String b64 = Base64.getEncoder().encodeToString(rawBatch);
        String msg = "{\"colibriClass\":\"EndpointMessage\",\"to\":\"" + to
                + "\",\"msgPayload\":{\"r\":\"" + b64 + "\",\"role\":\"c\",\"lane\":" + laneId + "}}";
        cws.sendText(msg);
    }

    private String httpJson(String urlStr, String postBody) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        if (conn instanceof HttpsURLConnection) {
            ((HttpsURLConnection) conn).setSSLSocketFactory(TlsTrust.socketFactory());
        }
        conn.setConnectTimeout(12_000);
        conn.setReadTimeout(12_000);
        conn.setRequestMethod(postBody != null ? "POST" : "GET");
        conn.setRequestProperty("User-Agent", WsClient.USER_AGENT);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("Origin", origin);
        conn.setRequestProperty("Referer", referer);
        if (postBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = postBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        String body = readAllUtf8(is);
        conn.disconnect();
        if (code < 200 || code >= 300) {
            throw new IOException("HTTP " + code + " from " + urlStr + ": " + body);
        }
        return body;
    }

    private static String readAllUtf8(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) >= 0) baos.write(buf, 0, n);
        return baos.toString(StandardCharsets.UTF_8.name());
    }

    private static String xmlAttr(String xml, String attr) {
        Pattern p = Pattern.compile("(?:^|\\s)" + Pattern.quote(attr) + "=['\"]([^'\"]*)['\"]");
        Matcher m = p.matcher(xml);
        return m.find() ? m.group(1) : null;
    }

    private static int fastJsonInt(String json, String key) {
        String needle = "\"" + key + "\":";
        int idx = json.indexOf(needle);
        if (idx < 0) return -1;
        int i = idx + needle.length();
        while (i < json.length() && json.charAt(i) == ' ') i++;
        int start = i;
        while (i < json.length() && json.charAt(i) >= '0' && json.charAt(i) <= '9') i++;
        if (i == start) return -1;
        try {
            return Integer.parseInt(json.substring(start, i));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String fastJsonString(String json, String key) {
        String needle = "\"" + key + "\":\"";
        int idx = json.indexOf(needle);
        if (idx < 0) return jsonString(json, key);
        int start = idx + needle.length();
        int end = json.indexOf('"', start);
        if (end < 0) return null;
        return json.substring(start, end);
    }

    private static String jsonString(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*\"([^\"]*)\"");
        Matcher m = p.matcher(json);
        return m.find() ? m.group(1) : null;
    }

    private static boolean jsonBool(String json, String key) {
        Pattern p = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(true|false)");
        Matcher m = p.matcher(json);
        return m.find() && "true".equals(m.group(1));
    }

    private static String jsonEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static final class PeerLatch {
        private volatile String exactEp = "";
        private volatile long exactMs = 0L;
        private volatile String fallbackEp = "";
        private volatile long fallbackMs = 0L;

        void update(String peer, int msgLane, int myLane) {
            long now = System.currentTimeMillis();
            fallbackEp = peer;
            fallbackMs = now;
            if (msgLane < 0 || msgLane == myLane) {
                exactEp = peer;
                exactMs = now;
            }
        }

        String getTarget(RoomPeerFallback roomFallback, boolean allowBroadcast) {
            long now = System.currentTimeMillis();
            String ex = exactEp;
            if (!ex.isEmpty() && (now - exactMs) <= PEER_LATCH_TTL_MS) {
                return ex;
            }

            if (allowBroadcast) {
                return "";
            }
            String fb = fallbackEp;
            if (!fb.isEmpty() && (now - fallbackMs) <= PEER_FALLBACK_TTL_MS) {
                return fb;
            }
            if (roomFallback != null) {
                String rfb = roomFallback.getFresh();
                if (!rfb.isEmpty()) return rfb;
            }
            return null;
        }

        void clear() {
            exactEp = "";
            exactMs = 0L;
            fallbackEp = "";
            fallbackMs = 0L;
        }

        void clearIf(String peer) {
            if (peer.equals(exactEp)) {
                exactEp = "";
                exactMs = 0L;
            }
            if (peer.equals(fallbackEp)) {
                fallbackEp = "";
                fallbackMs = 0L;
            }
        }
    }
}
