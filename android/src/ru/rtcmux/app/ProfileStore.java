package ru.rtcmux.app;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.List;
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
