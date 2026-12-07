package com.streambdixplus.launcher;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The live-terminal log. Static so Settings can export what the main screen collected. */
final class LogStore {

    private static final int MAX_LINES = 300;

    // every line seen so far with the time the launcher first saw it: {time, text}
    private static final List<String[]> entries = new ArrayList<>();
    private static List<String> lastWindow = new ArrayList<>();
    private static int clearedUpTo;

    private LogStore() {}

    static synchronized int size() {
        return entries.size();
    }

    static synchronized int clearedUpTo() {
        return clearedUpTo;
    }

    static synchronized String[] entry(int i) {
        return entries.get(i);
    }

    static synchronized boolean hasVisible() {
        return clearedUpTo < entries.size();
    }

    static synchronized void resetWindow() {
        lastWindow = new ArrayList<>();
    }

    /** Adds only the lines that are new since the last look (the tmux window scrolls). */
    static synchronized void addWindow(List<String> window) {
        int overlap = 0;
        for (int k = Math.min(lastWindow.size(), window.size()); k > 0; k--) {
            if (lastWindow.subList(lastWindow.size() - k, lastWindow.size()).equals(window.subList(0, k))) {
                overlap = k;
                break;
            }
        }
        String now = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        for (int i = overlap; i < window.size(); i++) {
            entries.add(new String[]{now, window.get(i)});
        }
        lastWindow = window;
        while (entries.size() > MAX_LINES) {
            entries.remove(0);
            if (clearedUpTo > 0) clearedUpTo--;
        }
    }

    static synchronized void clear() {
        clearedUpTo = entries.size();
    }

    static synchronized String visibleText() {
        StringBuilder sb = new StringBuilder();
        for (int i = clearedUpTo; i < entries.size(); i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append('[').append(entries.get(i)[0]).append("] ").append(entries.get(i)[1]);
        }
        return sb.toString();
    }
}
