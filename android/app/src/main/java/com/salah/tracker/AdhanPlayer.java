package com.salah.tracker;

import android.Manifest;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.app.NotificationManager;
import android.app.NotificationChannel;
import android.media.AudioManager;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.os.Build;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PermissionState;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import org.json.JSONArray;
import org.json.JSONObject;

/** Schedules the adhān as exact alarms; each alarm starts AdhanService, which plays the full recording. */
@CapacitorPlugin(name = "AdhanPlayer", permissions = {
    @Permission(alias = "calendar", strings = { Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR })
})
public class AdhanPlayer extends Plugin {
    static AdhanPlayer live;

    @Override
    public void load() { live = this; }

    /** Tells the open app that a notification button ticked a prayer. */
    static void ticked() {
        AdhanPlayer p = live;
        if (p != null) try { p.notifyListeners("ticked", new JSObject()); } catch (Exception ignored) {}
    }

    static final String PREFS = "adhan_player";
    static final int RC_BASE = 50000;

    @PluginMethod
    public void setSchedule(PluginCall call) {
        JSArray items = call.getArray("items", new JSArray());
        try {
            store(getContext(), items.toString());
            schedule(getContext());
            Health.arm(getContext());
            final Context bc = getContext().getApplicationContext();
            new Thread(() -> Backstop.sync(bc)).start();   // the calendar backup reminders follow the new schedule
            JSObject r = new JSObject();
            r.put("exact", canExact(getContext()));
            call.resolve(r);
        } catch (Exception e) {
            call.reject("Couldn't schedule the adhān: " + e.getMessage());
        }
    }

    @PluginMethod
    public void test(PluginCall call) {
        Context c = getContext();
        long at = System.currentTimeMillis() + call.getInt("delay", 5000);
        PendingIntent pi = alarmIntent(c, 999, call.getString("title", "Adhān test"), call.getString("body", "This is how the adhān will sound at prayer time."), "adhan", null, -1);
        setAlarm(c, at, pi);
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        Intent i = new Intent(getContext(), AdhanService.class).setAction(AdhanService.ACTION_STOP);
        try { getContext().startService(i); } catch (Exception ignored) {}
        call.resolve();
    }

    @PluginMethod
    public void status(PluginCall call) {
        Context c = getContext();
        JSObject r = new JSObject();
        r.put("exact", canExact(c));
        r.put("playing", AdhanService.playing);
        r.put("maker", Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase());
        r.put("brand", Build.BRAND == null ? "" : Build.BRAND.toLowerCase());
        r.put("cal", Backstop.on(c));
        r.put("sdk", Build.VERSION.SDK_INT);
        try {
            SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            JSONArray a = new JSONArray(p.getString("items", "[]"));
            long now = System.currentTimeMillis(), best = Long.MAX_VALUE; JSONObject next = null; int future = 0;
            for (int k = 0; k < a.length(); k++) { JSONObject o = a.getJSONObject(k); long at = o.optLong("at"); if (at > now) { future++; if (at < best) { best = at; next = o; } } }
            r.put("scheduled", future);
            if (next != null) r.put("next", new JSObject(next.toString()));
            r.put("log", new JSArray(p.getString("log", "[]")));
        } catch (Exception ignored) {}
        try {   // is our next adhān booked with Android as an alarm clock?
            AlarmManager alm = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            AlarmManager.AlarmClockInfo ni = alm == null ? null : alm.getNextAlarmClock();
            if (ni != null && ni.getShowIntent() != null && c.getPackageName().equals(ni.getShowIntent().getCreatorPackage())) r.put("clockNext", ni.getTriggerTime());
        } catch (Exception ignored) {}
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            r.put("ringer", am.getRingerMode() == AudioManager.RINGER_MODE_NORMAL ? "sound" : am.getRingerMode() == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "silent");
            r.put("alarmVol", am.getStreamVolume(AudioManager.STREAM_ALARM));
            r.put("alarmMax", am.getStreamMaxVolume(AudioManager.STREAM_ALARM));
            r.put("mediaVol", am.getStreamVolume(AudioManager.STREAM_MUSIC));
            r.put("mediaMax", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            r.put("route", LiveService.route(am));
        }
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            r.put("notifications", nm.areNotificationsEnabled());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = nm.getNotificationChannel(AdhanService.CH_PLAY);
                r.put("channelOff", ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE);
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            r.put("batteryFree", pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName()));
        } else r.put("batteryFree", true);
        call.resolve(r);
    }

    /** Adhān health: every check, plus any adhān that didn't play in the last day. */
    @PluginMethod
    public void health(PluginCall call) {
        call.resolve(Health.collect(getContext()));
    }

    @PluginMethod
    public void ackMissed(PluginCall call) {
        Health.ack(getContext(), call.getArray("keys", new JSArray()));
        call.resolve();
    }

    /** "Turn up": alarm or media volume to about 70%. */
    @PluginMethod
    public void setVolume(PluginCall call) {
        AudioManager am = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        int st = "media".equals(call.getString("stream")) ? AudioManager.STREAM_MUSIC : AudioManager.STREAM_ALARM;
        try {
            int mx = am.getStreamMaxVolume(st);
            am.setStreamVolume(st, Math.max(1, Math.round(mx * 0.7f)), AudioManager.FLAG_SHOW_UI);
            call.resolve();
        } catch (Exception e) {
            call.reject("Couldn't change the volume: " + e.getMessage());
        }
    }

    @PluginMethod
    public void openBattery(PluginCall call) {
        Context c = getContext();
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception e) {
            try { Intent i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); c.startActivity(i); } catch (Exception ignored) {}
        }
        call.resolve();
    }

    /** Ticks made from notification buttons while the app was closed; handed over once. */
    @PluginMethod
    public void takeTicks(PluginCall call) {
        SharedPreferences p = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        JSObject r = new JSObject();
        try { r.put("ticks", new JSArray(p.getString("ticks", "[]"))); } catch (Exception e) { r.put("ticks", new JSArray()); }
        p.edit().remove("ticks").apply();
        call.resolve(r);
    }

    /** The prayers already ticked in the app, so reminders for them are skipped. */
    @PluginMethod
    public void setDone(PluginCall call) {
        JSArray a = call.getArray("done", new JSArray());
        SharedPreferences sp = getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // keep ticks from notification buttons the app hasn't picked up yet
        try {
            org.json.JSONArray t = new org.json.JSONArray(sp.getString("ticks", "[]"));
            for (int k = 0; k < t.length(); k++) { org.json.JSONObject o = t.getJSONObject(k); a.put(o.getString("d") + ":" + o.getInt("p")); }
        } catch (Exception ignored) {}
        sp.edit().putString("done", a.toString()).apply();
        call.resolve();
    }

    /** Times and progress for the home-screen widget. */
    @PluginMethod
    public void widget(PluginCall call) {
        JSObject d = call.getObject("data", new JSObject());
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("widget", d.toString()).apply();
        try { PrayerWidget.refreshAll(getContext()); } catch (Exception ignored) {}
        call.resolve();
    }

    /** The phone maker's "run in the background / auto-launch" screen (Honor, Xiaomi, OPPO, vivo…), else the app's settings page. */
    @PluginMethod
    public void openAutostart(PluginCall call) {
        Context c = getContext();
        boolean brand = Backstop.autostart(c);
        if (!brand) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
            } catch (Exception ignored) {}
        }
        JSObject r = new JSObject();
        r.put("brand", brand);
        call.resolve(r);
    }

    /** Backup "adhān time" reminders in the phone's calendar: {on:true} asks for calendar access once, {on:false} removes them. */
    @PluginMethod
    public void calendar(PluginCall call) {
        boolean on = Boolean.TRUE.equals(call.getBoolean("on", true));
        if (!on) {
            Backstop.setOn(getContext(), false);
            JSObject r = new JSObject();
            r.put("on", false);
            call.resolve(r);
            return;
        }
        if (getPermissionState("calendar") != PermissionState.GRANTED) {
            requestPermissionForAlias("calendar", call, "calendarAllowed");
            return;
        }
        calendarOn(call);
    }

    @PermissionCallback
    private void calendarAllowed(PluginCall call) {
        if (getPermissionState("calendar") == PermissionState.GRANTED) calendarOn(call);
        else {
            JSObject r = new JSObject();
            r.put("on", false);
            r.put("denied", true);
            call.resolve(r);
        }
    }

    private void calendarOn(PluginCall call) {
        final Context c = getContext().getApplicationContext();
        Backstop.setOn(c, true);
        new Thread(() -> {
            JSObject r = new JSObject();
            r.put("on", Backstop.sync(c));
            call.resolve(r);
        }).start();
    }

    @PluginMethod
    public void openAppSettings(PluginCall call) {
        Context c = getContext();
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {}
        call.resolve();
    }

    @PluginMethod
    public void openExact(PluginCall call) {
        Context c = getContext();
        try {
            Intent i = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + c.getPackageName()))
                    : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
        } catch (Exception ignored) {}
        call.resolve();
    }

    @PluginMethod
    public void clearLog(PluginCall call) {
        getContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("log").apply();
        call.resolve();
    }

    static boolean canExact(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    static void store(Context c, String json) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        // cancel everything scheduled before
        try {
            JSONArray old = new JSONArray(p.getString("items", "[]"));
            Health.remember(c, old);            // so a missed adhān can still be noticed after the schedule changes
            AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
            for (int k = 0; k < old.length(); k++) {
                int id = old.getJSONObject(k).optInt("id");
                am.cancel(alarmIntent(c, id, "", "", "", null, -1));
            }
        } catch (Exception ignored) {}
        p.edit().putString("items", json).apply();
    }

    /** (Re)sets an alarm for every future item that was stored. Also used after a reboot. */
    static void schedule(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        try {
            JSONArray a = new JSONArray(p.getString("items", "[]"));
            for (int k = 0; k < a.length(); k++) {
                JSONObject o = a.getJSONObject(k);
                long at = o.optLong("at");
                if (at <= now) continue;
                String kind = o.optString("kind", "adhan"), d = o.optString("d", null);
                int pr = o.optInt("p", -1);
                if (!kind.equals("adhan") && !kind.equals("live") && Ticks.has(c, d, pr)) continue;
                PendingIntent pi = alarmIntent(c, o.optInt("id"), o.optString("title"), o.optString("body"), kind, d, pr, o.optBoolean("loud", false));
                if (kind.equals("adhan") || kind.equals("live")) setClock(c, at, pi);   // the adhān must never be held back
                else setAlarm(c, at, pi);
            }
        } catch (Exception ignored) {}
    }

    static PendingIntent alarmIntent(Context c, int id, String title, String body, String kind, String d, int p) {
        return alarmIntent(c, id, title, body, kind, d, p, false);
    }

    /** loud: play this adhān even when the phone is on silent or vibrate (the person chose it for Fajr or for every adhān). */
    static PendingIntent alarmIntent(Context c, int id, String title, String body, String kind, String d, int p, boolean loud) {
        Intent i = new Intent(c, AdhanReceiver.class).setAction("com.salah.tracker.ADHAN." + id);
        i.putExtra("id", id).putExtra("title", title).putExtra("body", body).putExtra("kind", kind).putExtra("d", d).putExtra("p", p).putExtra("loud", loud);
        return PendingIntent.getBroadcast(c, RC_BASE + id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * The adhān is booked as an "alarm clock": the one kind of alarm Android (and Samsung's deep sleep) never delays
     * or drops, even after the phone has been still for hours, as before Fajr. It shows a small alarm icon with the
     * next adhān time. Falls back to an ordinary exact alarm if the phone doesn't allow it.
     */
    static void setClock(Context c, long at, PendingIntent pi) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        if (canExact(c)) {
            try { am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, AdhanService.openApp(c)), pi); return; } catch (Exception ignored) {}
        }
        setAlarm(c, at, pi);
    }

    static void setAlarm(Context c, long at, PendingIntent pi) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        if (canExact(c)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
            else am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, at, pi);
        }
    }
}
