package com.salah.tracker;

import android.app.ActivityManager;
import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.usage.UsageStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.os.Build;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import com.getcapacitor.JSObject;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Adhān health: everything the adhān needs, checked in one place.
 *  - collect(): each check with ok / problem, plain words and the fix (the app's health card shows these).
 *  - A nightly check at 21:00 notifies if tonight's Fajr (or any adhān in the next day) is at risk.
 *  - Missed adhāns: every adhān that was booked is remembered; if its alarm never reached the app, it is
 *    reported once, with the most likely reason.
 */
final class Health {
    static final int ID = 987;                 // the nightly check's alarm
    static final String CH = "adhan_health";
    static final int NOTE = 7950;
    private static final long DAY = 24 * 3600 * 1000L;

    private static SharedPreferences p(Context c) { return c.getSharedPreferences(AdhanPlayer.PREFS, Context.MODE_PRIVATE); }

    /** The nightly check, every day at 21:00. */
    static void arm(Context c) {
        Calendar k = Calendar.getInstance();
        k.set(Calendar.HOUR_OF_DAY, 21); k.set(Calendar.MINUTE, 0); k.set(Calendar.SECOND, 0); k.set(Calendar.MILLISECOND, 0);
        if (k.getTimeInMillis() <= System.currentTimeMillis() + 60000) k.add(Calendar.DAY_OF_YEAR, 1);
        AdhanPlayer.setAlarm(c, k.getTimeInMillis(), AdhanPlayer.alarmIntent(c, ID, "", "", "health", null, -1));
    }

    /** An adhān alarm reached the app (called by AdhanReceiver). */
    static synchronized void fired(Context c, int id) {
        try {
            JSONArray a = new JSONArray(p(c).getString("fired", "[]")), b = new JSONArray();
            b.put(new JSONArray().put(id).put(System.currentTimeMillis()));
            for (int i = 0; i < a.length() && b.length() < 60; i++) b.put(a.get(i));
            p(c).edit().putString("fired", b.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Before the schedule is replaced, keep the adhāns that were due in the last day and a half. */
    static synchronized void remember(Context c, JSONArray old) {
        long now = System.currentTimeMillis();
        try {
            JSONArray r = new JSONArray(p(c).getString("recent", "[]")), out = new JSONArray();
            for (int i = 0; i < r.length(); i++) { JSONObject o = r.getJSONObject(i); if (o.optLong("at") > now - 36 * 3600000L) out.put(o); }
            for (int i = 0; old != null && i < old.length(); i++) {
                JSONObject o = old.getJSONObject(i);
                String kind = o.optString("kind", "adhan");
                long at = o.optLong("at");
                int id = o.optInt("id");
                if (!(kind.equals("adhan") || kind.equals("live")) || id == 999 || id == 988) continue;
                if (at > now || at < now - 36 * 3600000L) continue;
                boolean dup = false;
                for (int j = 0; j < out.length(); j++) { JSONObject x = out.getJSONObject(j); if (x.optInt("id") == id && x.optLong("at") == at) { dup = true; break; } }
                if (!dup) out.put(new JSONObject().put("id", id).put("at", at).put("title", o.optString("title")).put("kind", kind));
            }
            p(c).edit().putString("recent", out.toString()).apply();
        } catch (Exception ignored) {}
    }

    /** Adhāns that were due in the last 24 hours but never reached the app, not yet acknowledged. */
    static JSONArray missed(Context c) {
        JSONArray res = new JSONArray();
        SharedPreferences sp = p(c);
        long now = System.currentTimeMillis();
        long since = sp.getLong("hsince", 0);
        if (since == 0) { sp.edit().putLong("hsince", now).apply(); return res; }   // start counting from today
        try {
            JSONArray cand = new JSONArray();
            JSONArray r = new JSONArray(sp.getString("recent", "[]"));
            for (int i = 0; i < r.length(); i++) cand.put(r.getJSONObject(i));
            JSONArray items = new JSONArray(sp.getString("items", "[]"));
            for (int i = 0; i < items.length(); i++) {
                JSONObject o = items.getJSONObject(i);
                String kind = o.optString("kind", "adhan");
                if (kind.equals("adhan") || kind.equals("live")) cand.put(new JSONObject().put("id", o.optInt("id")).put("at", o.optLong("at")).put("title", o.optString("title")).put("kind", kind));
            }
            JSONArray fired = new JSONArray(sp.getString("fired", "[]"));
            String ack = sp.getString("ack", "");
            String reason = likelyReason(c);
            for (int i = 0; i < cand.length(); i++) {
                JSONObject o = cand.getJSONObject(i);
                long at = o.optLong("at");
                int id = o.optInt("id");
                if (id == 999 || id == 988 || at > now - 3 * 60000L || at < now - DAY || at < since) continue;
                String key = id + "@" + at;
                if (ack.contains("|" + key + "|")) continue;
                boolean got = false;
                for (int j = 0; j < fired.length(); j++) {
                    JSONArray f = fired.getJSONArray(j);
                    if (f.getInt(0) == id && Math.abs(f.getLong(1) - at) < 20 * 60000L) { got = true; break; }
                }
                boolean dup = false;
                for (int j = 0; j < res.length(); j++) if (res.getJSONObject(j).optString("key").equals(key)) dup = true;
                if (!got && !dup) res.put(new JSONObject().put("key", key).put("at", at).put("title", o.optString("title")).put("reason", reason));
            }
        } catch (Exception ignored) {}
        return res;
    }

    static void ack(Context c, JSONArray keys) {
        StringBuilder s = new StringBuilder(p(c).getString("ack", "|"));
        try { for (int i = 0; i < keys.length(); i++) s.append(keys.getString(i)).append("|"); } catch (Exception ignored) {}
        String v = s.toString();
        if (v.length() > 4000) v = "|" + v.substring(v.length() - 3000);
        p(c).edit().putString("ack", v).apply();
    }

    private static String likelyReason(Context c) {
        if (!AdhanPlayer.canExact(c)) return "“Alarms & reminders” is switched off for the app.";
        if (!batteryFree(c)) return "Battery saving is on for the app, so the phone held the alarm back.";
        if (bgRestricted(c)) return "Background use is restricted for the app.";
        if (bucket(c) >= 45) return "Android put the app to sleep because it wasn't opened for a while.";
        return "Your phone held the alarm back (deep sleep or the phone maker's battery saving).";
    }

    private static boolean batteryFree(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
    }

    private static boolean bgRestricted(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false;
        ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
        return am != null && am.isBackgroundRestricted();
    }

    /** App standby bucket: 45 = restricted, 50 = never (Android 9+); 0 when unknown. */
    private static int bucket(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return 0;
        try { UsageStatsManager u = (UsageStatsManager) c.getSystemService(Context.USAGE_STATS_SERVICE); return u == null ? 0 : u.getAppStandbyBucket(); }
        catch (Exception e) { return 0; }
    }

    private static String hm(long t) { return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(t); }

    private static JSONObject row(String k, boolean ok, String sev, String text, String fix) throws Exception {
        return new JSONObject().put("k", k).put("ok", ok).put("sev", ok ? "ok" : sev).put("text", text).put("fix", fix == null ? "" : fix);
    }

    /** Every check, in the order the app shows them. */
    static JSObject collect(Context c) {
        JSObject r = new JSObject();
        JSONArray rows = new JSONArray();
        long now = System.currentTimeMillis();
        try {
            // what's coming up in the next 24 hours
            JSONArray items = new JSONArray(p(c).getString("items", "[]"));
            long nextAt = Long.MAX_VALUE; String nextTitle = ""; boolean anyAdhan = false, anyLive = false;
            for (int i = 0; i < items.length(); i++) {
                JSONObject o = items.getJSONObject(i);
                String kind = o.optString("kind", "adhan");
                long at = o.optLong("at");
                if (!(kind.equals("adhan") || kind.equals("live")) || at <= now) continue;
                if (at < now + DAY) { if (kind.equals("adhan")) anyAdhan = true; else anyLive = true; }
                if (at < nextAt) { nextAt = at; nextTitle = o.optString("title").replaceAll("\\s*·.*$", ""); }
            }
            boolean any = nextAt != Long.MAX_VALUE;
            r.put("expected", anyAdhan || anyLive);

            // 1. booked with Android
            if (!any) rows.put(row("booked", true, "warn", "No adhān is set (adhān at prayer time is off).", null));
            else {
                AlarmManager alm = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
                AlarmManager.AlarmClockInfo ni = alm == null ? null : alm.getNextAlarmClock();
                boolean ours = ni != null && ni.getShowIntent() != null && c.getPackageName().equals(ni.getShowIntent().getCreatorPackage());
                boolean booked = (ours && Math.abs(ni.getTriggerTime() - nextAt) < 90000) || (ni != null && !ours && ni.getTriggerTime() <= nextAt);
                String when = (nextAt - now < DAY && Calendar.getInstance().get(Calendar.DAY_OF_YEAR) != dayOf(nextAt) ? "tomorrow " : "") + hm(nextAt);
                rows.put(row("booked", booked, "bad", booked ? "Next adhān booked with your phone: " + nextTitle + " at " + when + "."
                        : "The next adhān (" + nextTitle + " at " + when + ") isn't booked with your phone. Open the app once to book it again.", booked ? null : "rebook"));
            }
            // 2. alarms & reminders
            boolean exact = AdhanPlayer.canExact(c);
            rows.put(row("exact", exact, "bad", exact ? "“Alarms & reminders” is allowed." : "“Alarms & reminders” is off, so the adhān can't ring on time.", "exact"));
            // 3. battery
            boolean bf = batteryFree(c);
            rows.put(row("battery", bf, "bad", bf ? "Battery is set to Unrestricted." : "Battery saving can stop the adhān. Set the app's battery to Unrestricted.", "battery"));
            // 4. background / sleeping
            boolean bg = bgRestricted(c);
            int b = bucket(c);
            boolean asleep = b >= 45;
            rows.put(row("sleep", !bg && !asleep, "bad", !bg && !asleep ? "The app is allowed to run in the background."
                    : bg ? "Background use is restricted for the app." : "Android has put the app to sleep.", "app"));
            // 5. notifications
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            boolean notif = nm == null || nm.areNotificationsEnabled();
            if (notif && nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = nm.getNotificationChannel(AdhanService.CH_PLAY);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE) notif = false;
            }
            rows.put(row("notif", notif, "bad", notif ? "Notifications are on." : "Notifications are off for the app or the adhān.", "app"));
            // 6. volumes and sound mode
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int av = am.getStreamVolume(AudioManager.STREAM_ALARM), ax = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
                int mv = am.getStreamVolume(AudioManager.STREAM_MUSIC), mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                if (anyAdhan || !anyLive) rows.put(row("alarmvol", av > 0, "bad", av > 0 ? "Alarm volume (recorded adhān): " + av + " of " + ax + "." : "Alarm volume is 0, so the recorded adhān will be silent.", av > 0 ? null : "alarmvol"));
                if (anyLive) rows.put(row("mediavol", mv > 0, "bad", mv > 0 ? "Media volume (live adhān): " + mv + " of " + mx + "." : "Media volume is 0, so the live adhān will be silent.", mv > 0 ? null : "mediavol"));
                int rm = am.getRingerMode();
                boolean sound = rm == AudioManager.RINGER_MODE_NORMAL;
                rows.put(row("ringer", sound, "warn", sound ? "Phone sound is on." : "Your phone is on " + (rm == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "silent") + ", so the adhān won't sound (by design).", null));
            }
            r.put("rows", rows);
            r.put("missed", missed(c));
        } catch (Exception e) {
            r.put("rows", rows);
        }
        return r;
    }

    private static int dayOf(long t) { Calendar k = Calendar.getInstance(); k.setTimeInMillis(t); return k.get(Calendar.DAY_OF_YEAR); }

    /** 21:00: if anything would stop the coming adhāns, say so now, while there's time to fix it. */
    static void nightly(Context c) {
        try {
            JSObject h = collect(c);
            if (!h.optBoolean("expected", false)) return;
            JSONArray rows = h.getJSONArray("rows");
            StringBuilder s = new StringBuilder();
            int n = 0;
            for (int i = 0; i < rows.length(); i++) {
                JSONObject o = rows.getJSONObject(i);
                if (!o.optBoolean("ok") && "bad".equals(o.optString("sev"))) { n++; s.append("• ").append(o.optString("text")).append("\n"); }
            }
            JSONArray m = h.has("missed") ? h.getJSONArray("missed") : new JSONArray();
            for (int i = 0; i < m.length(); i++) { n++; s.append("• ").append(m.getJSONObject(i).optString("title").replaceAll("\\s*·.*$", "")).append(" didn't play earlier.\n"); }
            if (n == 0) return;
            channel(c);
            NotificationCompat.Builder nb = new NotificationCompat.Builder(c, CH)
                    .setSmallIcon(R.drawable.ic_stat_salah).setColor(AdhanService.COLOR)
                    .setContentTitle("⚠ Fajr adhān may not play")
                    .setContentText(n == 1 ? "1 thing to fix. Tap to fix it." : n + " things to fix. Tap to fix them.")
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(s.toString().trim() + "\n\nTap to open the adhān health check."))
                    .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
                    .setContentIntent(AdhanService.openApp(c));
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTE, nb.build());
            AdhanService.log(c, ID, "Health", "nightly check: " + n + " problem" + (n == 1 ? "" : "s"));
        } catch (Exception ignored) {
        } finally {
            arm(c);
        }
    }

    private static void channel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CH, "Adhān health", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("A warning at 21:00 if something would stop the adhān");
        nm.createNotificationChannel(ch);
    }
}
