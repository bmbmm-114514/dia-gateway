package com.dia.gateway;

/** 日志 + 最近若干行留在内存里，界面能看。 */
public final class Lg {

    private static final String TAG = "DiaGW";
    private static final int MAX = 300;
    private static final java.util.ArrayDeque<String> LINES = new java.util.ArrayDeque<>();

    public static void i(String s) {
        android.util.Log.i(TAG, s);
        add("  " + s);
    }

    public static void w(String s) {
        android.util.Log.w(TAG, s);
        add("! " + s);
    }

    private static void add(String s) {
        synchronized (LINES) {
            LINES.addLast(now() + " " + s);
            while (LINES.size() > MAX) LINES.removeFirst();
        }
    }

    private static String now() {
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date());
    }

    public static String tail() {
        StringBuilder sb = new StringBuilder();
        synchronized (LINES) {
            for (String s : LINES) sb.append(s).append('\n');
        }
        return sb.toString();
    }

    /** 只取警告/错误行（Lg.w 写入的，行内时间戳后紧跟 "! "）。 */
    public static String errors() {
        StringBuilder sb = new StringBuilder();
        synchronized (LINES) {
            for (String s : LINES) {
                int i = s.indexOf(' ');
                if (i >= 0 && i + 1 < s.length() && s.charAt(i + 1) == '!') sb.append(s).append('\n');
            }
        }
        return sb.toString();
    }

    public static void clearErrors() {
        synchronized (LINES) {
            java.util.Iterator<String> it = LINES.iterator();
            while (it.hasNext()) {
                String s = it.next();
                int i = s.indexOf(' ');
                if (i >= 0 && i + 1 < s.length() && s.charAt(i + 1) == '!') it.remove();
            }
        }
    }

    public static void clear() {
        synchronized (LINES) { LINES.clear(); }
    }
}
