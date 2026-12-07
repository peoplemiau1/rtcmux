package ru.rtcmux.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import ru.rtcmux.app.core.ShareLink;

public final class ProfileStore {
    private static final String PREFS = "rtcmux_prefs";
    private static final String KEY_PROFILES = "profiles_json";
    private static final String KEY_SELECTED = "selected_idx";
    private static final String KEY_MODE_VPN = "mode_vpn";
    private static final String KEY_LANES = "lane_count";
    private static final String KEY_QUIC = "allow_quic_v2";
    private static final String KEY_IPV6 = "allow_ipv6";
    private static final String KEY_MTU = "vpn_mtu";
    private static final String KEY_SOCKS_PORT = "socks_port";
    private static final String KEY_DNS_PRESET = "dns_preset";
    private static final String KEY_DNS_V4_1 = "dns_v4_1";
    private static final String KEY_DNS_V4_2 = "dns_v4_2";
    private static final String KEY_DNS_V6 = "dns_v6";
    private static final String KEY_BYPASS_APPS = "bypass_apps";

    public static final String DNS_CF = "cf";
    public static final String DNS_GOOGLE = "google";
    public static final String DNS_ADGUARD = "adguard";
    public static final String DNS_QUAD9 = "quad9";
    public static final String DNS_CUSTOM = "custom";

    public static final class Entry {
        public final String link;
        public final String label;
        public final String summary;

        public Entry(String link, String label, String summary) {
            this.link = link;
            this.label = label;
            this.summary = summary;
        }
    }

    private final SharedPreferences prefs;

    public ProfileStore(Context ctx) {
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public List<Entry> list() {
        List<Entry> out = new ArrayList<>();
        String raw = prefs.getString(KEY_PROFILES, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String link = o.getString("link");
                String label = o.optString("label", "rtcmux");
                String summary = o.optString("summary", "");
                out.add(new Entry(link, label, summary));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public int addOrSelect(String rawLink) {
        ShareLink parsed = ShareLink.parse(rawLink);
        List<Entry> items = list();
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).link.equals(parsed.rawLink)) {
                setSelectedIndex(i);
                return i;
            }
        }
        items.add(new Entry(parsed.rawLink, parsed.label, parsed.shortSummary()));
        saveList(items);
        int idx = items.size() - 1;
        setSelectedIndex(idx);
        return idx;
    }

    public void remove(int idx) {
        List<Entry> items = list();
        if (idx < 0 || idx >= items.size()) return;
        items.remove(idx);
        saveList(items);
        int sel = getSelectedIndex();
        if (sel >= items.size()) {
            setSelectedIndex(Math.max(0, items.size() - 1));
        }
    }

    public int getSelectedIndex() {
        return prefs.getInt(KEY_SELECTED, 0);
    }

    public void setSelectedIndex(int idx) {
        prefs.edit().putInt(KEY_SELECTED, idx).apply();
    }

    public Entry getSelected() {
        List<Entry> items = list();
        if (items.isEmpty()) return null;
        int idx = getSelectedIndex();
        if (idx < 0 || idx >= items.size()) idx = 0;
        return items.get(idx);
    }

    public boolean isVpnMode() {
        return prefs.getBoolean(KEY_MODE_VPN, true);
    }

    public void setVpnMode(boolean vpn) {
        prefs.edit().putBoolean(KEY_MODE_VPN, vpn).apply();
    }

    public int getLaneCount() {
        int v = prefs.getInt(KEY_LANES, 6);
        return (v == 2 || v == 4 || v == 6 || v == 8) ? v : 6;
    }

    public void setLaneCount(int lanes) {
        prefs.edit().putInt(KEY_LANES, lanes).apply();
    }

    public boolean isQuicEnabled() {
        return prefs.getBoolean(KEY_QUIC, false);
    }

    public void setQuicEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_QUIC, enabled).apply();
    }

    public boolean isIpv6Enabled() {
        return prefs.getBoolean(KEY_IPV6, true);
    }

    public void setIpv6Enabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_IPV6, enabled).apply();
    }

    public int getMtu() {
        int v = prefs.getInt(KEY_MTU, 1500);
        return (v == 1280 || v == 1400 || v == 1500) ? v : 1500;
    }

    public void setMtu(int mtu) {
        prefs.edit().putInt(KEY_MTU, mtu).apply();
    }

    public int getSocksPort() {
        int p = prefs.getInt(KEY_SOCKS_PORT, 1080);
        return (p >= 1024 && p <= 65535) ? p : 1080;
    }

    public void setSocksPort(int port) {
        if (port >= 1024 && port <= 65535) {
            prefs.edit().putInt(KEY_SOCKS_PORT, port).apply();
        }
    }

    public String getDnsPreset() {
        String p = prefs.getString(KEY_DNS_PRESET, DNS_CF);
        if (DNS_GOOGLE.equals(p) || DNS_ADGUARD.equals(p) || DNS_QUAD9.equals(p) || DNS_CUSTOM.equals(p)) {
            return p;
        }
        return DNS_CF;
    }

    public void setDnsPreset(String preset) {
        prefs.edit().putString(KEY_DNS_PRESET, preset).apply();
    }

    public String getCustomDnsV4Primary() {
        return prefs.getString(KEY_DNS_V4_1, "1.1.1.1");
    }

    public String getCustomDnsV4Secondary() {
        return prefs.getString(KEY_DNS_V4_2, "1.0.0.1");
    }

    public String getCustomDnsV6() {
        return prefs.getString(KEY_DNS_V6, "2606:4700:4700::1111");
    }

    public void setCustomDns(String v4Primary, String v4Secondary, String v6) {
        prefs.edit()
                .putString(KEY_DNS_V4_1, v4Primary == null ? "" : v4Primary.trim())
                .putString(KEY_DNS_V4_2, v4Secondary == null ? "" : v4Secondary.trim())
                .putString(KEY_DNS_V6, v6 == null ? "" : v6.trim())
                .apply();
    }

    public String getEffectiveDnsV4Primary() {
        switch (getDnsPreset()) {
            case DNS_GOOGLE: return "8.8.8.8";
            case DNS_ADGUARD: return "94.140.14.14";
            case DNS_QUAD9: return "9.9.9.9";
            case DNS_CUSTOM: {
                String v = getCustomDnsV4Primary().trim();
                return v.isEmpty() ? "1.1.1.1" : v;
            }
            default: return "1.1.1.1";
        }
    }

    public String getEffectiveDnsV4Secondary() {
        switch (getDnsPreset()) {
            case DNS_GOOGLE: return "8.8.4.4";
            case DNS_ADGUARD: return "94.140.15.15";
            case DNS_QUAD9: return "149.112.112.112";
            case DNS_CUSTOM: return getCustomDnsV4Secondary().trim();
            default: return "1.0.0.1";
        }
    }

    public String getEffectiveDnsV6() {
        switch (getDnsPreset()) {
            case DNS_GOOGLE: return "2001:4860:4860::8888";
            case DNS_ADGUARD: return "2a10:50c0::ad1:ff";
            case DNS_QUAD9: return "2620:fe::fe";
            case DNS_CUSTOM: return getCustomDnsV6().trim();
            default: return "2606:4700:4700::1111";
        }
    }

    public Set<String> getBypassApps() {
        Set<String> s = prefs.getStringSet(KEY_BYPASS_APPS, null);
        return s == null ? new HashSet<>() : new HashSet<>(s);
    }

    public void setBypassApps(Set<String> pkgs) {
        prefs.edit().putStringSet(KEY_BYPASS_APPS, new HashSet<>(pkgs)).apply();
    }

    public void resetSettings() {
        prefs.edit()
                .putInt(KEY_LANES, 6)
                .putBoolean(KEY_QUIC, false)
                .putBoolean(KEY_IPV6, true)
                .putInt(KEY_MTU, 1500)
                .putInt(KEY_SOCKS_PORT, 1080)
                .putString(KEY_DNS_PRESET, DNS_CF)
                .putString(KEY_DNS_V4_1, "1.1.1.1")
                .putString(KEY_DNS_V4_2, "1.0.0.1")
                .putString(KEY_DNS_V6, "2606:4700:4700::1111")
                .putStringSet(KEY_BYPASS_APPS, new HashSet<>())
                .apply();
    }

    private void saveList(List<Entry> items) {
        JSONArray arr = new JSONArray();
        try {
            for (Entry e : items) {
                JSONObject o = new JSONObject();
                o.put("link", e.link);
                o.put("label", e.label);
                o.put("summary", e.summary);
                arr.put(o);
            }
        } catch (Exception ignored) {}
        prefs.edit().putString(KEY_PROFILES, arr.toString()).apply();
    }
}
