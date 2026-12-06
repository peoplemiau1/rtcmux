package ru.rtcmux.app.core;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public final class ShareLink {
    public final String rawLink;
    public final byte[] psk;
    public final List<String> rooms;
    public final String displayName;
    public final String label;

    private ShareLink(String rawLink, byte[] psk, List<String> rooms, String displayName, String label) {
        this.rawLink = rawLink;
        this.psk = psk;
        this.rooms = rooms;
        this.displayName = displayName;
        this.label = label;
    }

    public static ShareLink parse(String raw) {
        if (raw == null) throw new IllegalArgumentException("Empty link");
        String trimmed = raw.trim().replaceAll("\\s+", "");
        URI uri = URI.create(trimmed);
        if (!"rtcmux".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("Expected rtcmux:// link");
        }
        String userInfo = uri.getRawUserInfo();
        if (userInfo == null || userInfo.length() != 64) {
            throw new IllegalArgumentException("PSK must be 64 hex chars");
        }
        byte[] psk = hexToBytes(userInfo);
        String host = uri.getHost();
        if (host != null && !"ktalk".equalsIgnoreCase(host)) {
            throw new IllegalArgumentException("Unsupported carrier: " + host);
        }

        List<String> rooms = new ArrayList<>();
        String displayName = "Guest";
        String rawQuery = uri.getRawQuery();
        if (rawQuery != null) {
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                if (eq <= 0) continue;
                String k = urlDecode(pair.substring(0, eq));
                String v = urlDecode(pair.substring(eq + 1)).trim();
                if ("room".equals(k) && !v.isEmpty()) {
                    rooms.add(v);
                } else if ("name".equals(k) && !v.isEmpty()) {
                    displayName = v;
                }
            }
        }
        if (rooms.isEmpty()) {
            throw new IllegalArgumentException("Link missing ?room= parameter");
        }

        String frag = uri.getRawFragment();
        String label = (frag != null && !frag.isEmpty()) ? urlDecode(frag) : "rtcmux";
        return new ShareLink(trimmed, psk, rooms, displayName, label);
    }

    public String shortSummary() {
        if (rooms.isEmpty()) return "";
        try {
            URI u = URI.create(rooms.get(0));
            String first = u.getHost() + u.getPath();
            if (rooms.size() == 1) return first;
            return first + " (+" + (rooms.size() - 1) + ")";
        } catch (Exception e) {
            return rooms.get(0);
        }
    }

    private static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return s;
        }
    }

    private static byte[] hexToBytes(String hex) {
        int len = hex.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            int hi = Character.digit(hex.charAt(i), 16);
            int lo = Character.digit(hex.charAt(i + 1), 16);
            if (hi < 0 || lo < 0) throw new IllegalArgumentException("Invalid hex in PSK");
            out[i / 2] = (byte) ((hi << 4) | lo);
        }
        return out;
    }
}
