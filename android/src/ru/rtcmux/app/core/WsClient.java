package ru.rtcmux.app.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

public final class WsClient {
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36";

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();
    private volatile boolean closed = false;

    private WsClient(Socket socket, InputStream in, OutputStream out) {
        this.socket = socket;
        this.in = in;
        this.out = out;
    }

    public static WsClient connect(String url, String origin, String subprotocol, int timeoutMs) throws IOException {
        URI uri = URI.create(url);
        boolean tls = "wss".equalsIgnoreCase(uri.getScheme());
        String host = uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            path = path + "?" + uri.getRawQuery();
        }
        String hostHeader = (uri.getPort() > 0) ? (host + ":" + port) : host;

        Socket sock;
        if (tls) {
            Socket plain = new Socket();
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            plain.setTcpNoDelay(true);
            plain.setSoTimeout(timeoutMs);
            SSLSocketFactory factory = TlsTrust.socketFactory();
            SSLSocket ssl = (SSLSocket) factory.createSocket(plain, host, port, true);
            SSLParameters params = ssl.getSSLParameters();
            params.setServerNames(java.util.Collections.singletonList(new SNIHostName(host)));
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            ssl.startHandshake();
            sock = ssl;
        } else {
            sock = new Socket();
            sock.connect(new InetSocketAddress(host, port), timeoutMs);
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(timeoutMs);
        }

        try {
            byte[] keyBytes = new byte[16];
            new SecureRandom().nextBytes(keyBytes);
            String key = Base64.getEncoder().encodeToString(keyBytes);

            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHeader).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (subprotocol != null && !subprotocol.isEmpty()) {
                req.append("Sec-WebSocket-Protocol: ").append(subprotocol).append("\r\n");
            }
            req.append("Origin: ").append(origin).append("\r\n");
            req.append("User-Agent: ").append(USER_AGENT).append("\r\n\r\n");

            OutputStream os = sock.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            os.flush();

            BufferedInputStream bis = new BufferedInputStream(sock.getInputStream(), 32768);
            String status = readHttpHeaders(bis);
            if (!status.contains(" 101 ")) {
                throw new IOException("WebSocket upgrade failed: " + status);
            }
            sock.setSoTimeout(0);
            return new WsClient(sock, bis, os);
        } catch (IOException e) {
            try { sock.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private static String readHttpHeaders(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int b = is.read();
            if (b < 0) throw new EOFException("EOF reading WS handshake");
            baos.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = (b == '\r') ? 1 : 0;
            if (baos.size() > 16384) throw new IOException("WS handshake header too large");
        }
        String hdr = baos.toString(StandardCharsets.ISO_8859_1.name());
        int cr = hdr.indexOf('\r');
        return cr > 0 ? hdr.substring(0, cr) : hdr;
    }

    public void setReadTimeout(int ms) throws IOException {
        socket.setSoTimeout(ms);
    }

    public void sendText(String text) throws IOException {
        sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
    }

    public void sendPing() throws IOException {
        sendFrame(0x9, new byte[0]);
    }

    public void sendPong(byte[] data) throws IOException {
        sendFrame(0xA, data);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        if (closed) throw new IOException("WS closed");
        int len = payload.length;
        byte[] mask = new byte[4];
        rng.nextBytes(mask);

        int hdrLen = 2 + (len < 126 ? 0 : (len < 65536 ? 2 : 8)) + 4;
        byte[] frame = new byte[hdrLen + len];
        frame[0] = (byte) (0x80 | opcode);
        int off = 2;
        if (len < 126) {
            frame[1] = (byte) (0x80 | len);
        } else if (len < 65536) {
            frame[1] = (byte) (0x80 | 126);
            frame[2] = (byte) (len >>> 8);
            frame[3] = (byte) len;
            off = 4;
        } else {
            frame[1] = (byte) (0x80 | 127);
            for (int i = 0; i < 8; i++) {
                frame[2 + i] = (byte) (((long) len) >>> (56 - i * 8));
            }
            off = 10;
        }
        System.arraycopy(mask, 0, frame, off, 4);
        off += 4;
        for (int i = 0; i < len; i++) {
            frame[off + i] = (byte) (payload[i] ^ mask[i & 3]);
        }

        synchronized (writeLock) {
            out.write(frame);
            out.flush();
        }
    }

    public String recvText() throws IOException {
        ByteArrayOutputStream assembled = null;
        while (true) {
            int b0 = in.read();
            if (b0 < 0) throw new EOFException("WS EOF");
            int b1 = in.read();
            if (b1 < 0) throw new EOFException("WS EOF");
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                byte[] ext = readExact(2);
                len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
            } else if (len == 127) {
                byte[] ext = readExact(8);
                len = 0;
                for (int i = 0; i < 8; i++) len = (len << 8) | (ext[i] & 0xFF);
            }
            if (len > 4 * 1024 * 1024) throw new IOException("WS frame too large: " + len);
            byte[] maskKey = masked ? readExact(4) : null;
            byte[] data = readExact((int) len);
            if (maskKey != null) {
                for (int i = 0; i < data.length; i++) {
                    data[i] ^= maskKey[i & 3];
                }
            }
            if (op == 0x9) {
                sendPong(data);
                continue;
            }
            if (op == 0xA) {
                continue;
            }
            if (op == 0x8) {
                closed = true;
                throw new EOFException("WS closed by server");
            }
            if (fin && assembled == null) {
                return new String(data, StandardCharsets.UTF_8);
            }
            if (assembled == null) assembled = new ByteArrayOutputStream(data.length * 2);
            assembled.write(data);
            if (fin) {
                return assembled.toString(StandardCharsets.UTF_8.name());
            }
        }
    }

    private byte[] readExact(int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException("WS truncated frame");
            off += r;
        }
        return buf;
    }

    public void close() {
        closed = true;
        try { socket.close(); } catch (IOException ignored) {}
    }
}
