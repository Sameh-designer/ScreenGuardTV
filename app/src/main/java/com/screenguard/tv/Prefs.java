package com.screenguard.tv;

import android.content.Context;
import android.content.SharedPreferences;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Settings shared by the UI and the guard service (same process, so reads are instant). */
final class Prefs {
    private Prefs() {}

    static final int[] HOLD_CHOICES = {2, 4, 8};

    static SharedPreferences sp(Context c) {
        return c.getSharedPreferences("guard", Context.MODE_PRIVATE);
    }

    static boolean nudity(Context c)   { return sp(c).getBoolean("nudity", true); }
    static boolean violence(Context c) { return sp(c).getBoolean("violence", true); }
    static boolean mute(Context c)     { return sp(c).getBoolean("mute", true); }
    static boolean debug(Context c)    { return sp(c).getBoolean("debug", false); }
    /** 0 = low, 1 = medium, 2 = high. */
    static int sensitivity(Context c)  { return sp(c).getInt("sens", 1); }
    static int holdSeconds(Context c)  { return sp(c).getInt("hold", 4); }

    static void putBool(Context c, String k, boolean v) { sp(c).edit().putBoolean(k, v).apply(); }
    static void putInt(Context c, String k, int v)      { sp(c).edit().putInt(k, v).apply(); }

    /** Why protection last stopped unexpectedly (shown on the main screen). */
    static String lastError(Context c) { return sp(c).getString("err", ""); }
    static void setError(Context c, String e) { sp(c).edit().putString("err", e == null ? "" : e).commit(); }

    /** True while the guard service is supposed to be running (survives a crash). */
    static boolean active(Context c) { return sp(c).getBoolean("active", false); }
    static void setActive(Context c, boolean v) { sp(c).edit().putBoolean("active", v).commit(); }

    /** Last start-up step reached by the service, to locate a crash. */
    static String stage(Context c) { return sp(c).getString("stage", ""); }
    static void setStage(Context c, String v) { sp(c).edit().putString("stage", v).commit(); }

    static boolean hasPin(Context c) { return sp(c).contains("pin"); }

    static void setPin(Context c, String pin) {
        if (pin == null || pin.isEmpty()) sp(c).edit().remove("pin").apply();
        else sp(c).edit().putString("pin", hash(pin)).apply();
    }

    static boolean checkPin(Context c, String pin) {
        return hash(pin).equals(sp(c).getString("pin", ""));
    }

    private static String hash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(("sg-tv:" + s).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return s;
        }
    }
}
