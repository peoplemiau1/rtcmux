package ru.rtcmux.app.core;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

public final class LogBus {
    public interface Listener {
        void onLogLine(String line);
    }

    private static final int MAX_LINES = 400;
    private static final ArrayDeque<String> BUFFER = new ArrayDeque<>(MAX_LINES);
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final ThreadLocal<SimpleDateFormat> FMT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("HH:mm:ss", Locale.US));

    private LogBus() {}

    public static void info(String msg) {
        emit("INF", msg);
    }

    public static void warn(String msg) {
        emit("WRN", msg);
    }

    public static void err(String msg) {
        emit("ERR", msg);
    }

    private static void emit(String level, String msg) {
        String ts = FMT.get().format(new Date());
        String line = ts + " [" + level + "] " + msg;
        synchronized (BUFFER) {
            if (BUFFER.size() >= MAX_LINES) {
                BUFFER.removeFirst();
            }
            BUFFER.addLast(line);
        }
        for (Listener l : LISTENERS) {
            try {
                l.onLogLine(line);
            } catch (Throwable ignored) {}
        }
    }

    public static List<String> snapshot() {
        synchronized (BUFFER) {
            return new ArrayList<>(BUFFER);
        }
    }

    public static String allText() {
        StringBuilder sb = new StringBuilder();
        synchronized (BUFFER) {
            for (String s : BUFFER) {
                sb.append(s).append('\n');
            }
        }
        return sb.toString();
    }

    public static void clear() {
        synchronized (BUFFER) {
            BUFFER.clear();
        }
    }

    public static void addListener(Listener l) {
        LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }
}
