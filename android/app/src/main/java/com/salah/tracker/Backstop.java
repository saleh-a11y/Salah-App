package com.salah.tracker;

import android.Manifest;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.TimeZone;

/**
 * Safety nets for phones that close apps when someone clears their recent apps
 * (Honor, Xiaomi / Redmi / POCO, OPPO / realme / OnePlus, vivo…). Samsung doesn't need them.
 *
 * 1. autostart(): opens the phone maker's own "let this app start and run in the background" screen,
 *    so the person only has to flip one switch.
 * 2. A backup "adhān time" reminder in a small calendar on the phone ("Salah Tracker"), two minutes after
 *    each adhān. The phone's own calendar shows it even if this app was closed. When the app's adhān alarm
 *    goes off (so the app is alive), that reminder is deleted first, so nobody gets two.
 */
final class Backstop {
    private Backstop() {}

    static final String PREFS = "backstop";
    private static final String ACC = "Salah Tracker";
    private static final long AFTER = 2 * 60000L;

    /** Each brand's screen for auto-start / background running (tried in order; the first that opens wins). */
    private static final String[][] SCREENS = {
        {"com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
        {"com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"},
        {"com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"},
        {"com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"},
        {"com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"},
        {"com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"},
        {"com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"},
        {"com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"},
        {"com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"},
        {"com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"},
    };

    /** Opens the phone maker's background screen; false if this phone has none we know (then use the app's settings page). */
    static boolean autostart(Context c) {
        for (String[] s : SCREENS) {
            try {
                Intent i = new Intent().setComponent(new ComponentName(s[0], s[1])).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                c.startActivity(i);
                return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    // ---- backup reminders in the phone's calendar ----

    static boolean granted(Context c) {
        return c.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED
            && c.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean on(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("on", false) && granted(c); }

    static void setOn(Context c, boolean on) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("on", on).apply();
        if (!on && granted(c)) clear(c);
    }

    private static Uri asSync(Uri u) {
        return u.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACC)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build();
    }

    private static long calendarId(Context c, boolean create) {
        ContentResolver cr = c.getContentResolver();
        Cursor q = null;
        try {
            q = cr.query(CalendarContract.Calendars.CONTENT_URI, new String[]{CalendarContract.Calendars._ID},
                CalendarContract.Calendars.ACCOUNT_NAME + "=? AND " + CalendarContract.Calendars.ACCOUNT_TYPE + "=?",
                new String[]{ACC, CalendarContract.ACCOUNT_TYPE_LOCAL}, null);
            if (q != null && q.moveToFirst()) return q.getLong(0);
        } catch (Exception ignored) {
        } finally {
            if (q != null) q.close();
        }
        if (!create) return -1;
        ContentValues v = new ContentValues();
        v.put(CalendarContract.Calendars.ACCOUNT_NAME, ACC);
        v.put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL);
        v.put(CalendarContract.Calendars.NAME, "salah_tracker");
        v.put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "Salah Tracker (backup)");
        v.put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF1F7A4C);
        v.put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER);
        v.put(CalendarContract.Calendars.OWNER_ACCOUNT, ACC);
        v.put(CalendarContract.Calendars.VISIBLE, 1);
        v.put(CalendarContract.Calendars.SYNC_EVENTS, 1);
        v.put(CalendarContract.Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().getID());
        try {
            Uri u = cr.insert(asSync(CalendarContract.Calendars.CONTENT_URI), v);
            return u == null ? -1 : Long.parseLong(u.getLastPathSegment());
        } catch (Exception e) {
            return -1;
        }
    }

    /** Rewrites the backup reminders from the adhān schedule the app booked last. */
    static synchronized boolean sync(Context c) {
        if (!on(c)) return false;
        long cal = calendarId(c, true);
        if (cal < 0) return false;
        ContentResolver cr = c.getContentResolver();
        long now = System.currentTimeMillis();
        try {
            cr.delete(asSync(CalendarContract.Events.CONTENT_URI), CalendarContract.Events.CALENDAR_ID + "=?", new String[]{String.valueOf(cal)});
            JSONArray a = new JSONArray(c.getSharedPreferences(AdhanPlayer.PREFS, Context.MODE_PRIVATE).getString("items", "[]"));
            String tz = TimeZone.getDefault().getID();
            for (int k = 0; k < a.length(); k++) {
                JSONObject o = a.getJSONObject(k);
                String kind = o.optString("kind", "");
                if (!kind.equals("adhan") && !kind.equals("live")) continue;
                // a live adhān is booked 2 minutes before the board's time
                long at = o.optLong("at") + (kind.equals("live") ? 2 * 60000L : 0) + AFTER;
                if (at <= now) continue;
                String name = o.optString("title", "Adhān").replaceAll(" adhān.*$", "");
                ContentValues e = new ContentValues();
                e.put(CalendarContract.Events.CALENDAR_ID, cal);
                e.put(CalendarContract.Events.DTSTART, at);
                e.put(CalendarContract.Events.DTEND, at + 5 * 60000L);
                e.put(CalendarContract.Events.TITLE, name + ": adhān time");
                e.put(CalendarContract.Events.DESCRIPTION, "A backup reminder from Salah Tracker. It only shows when the phone closed the app before the adhān.");
                e.put(CalendarContract.Events.EVENT_TIMEZONE, tz);
                e.put(CalendarContract.Events.HAS_ALARM, 1);
                e.put(CalendarContract.Events.AVAILABILITY, CalendarContract.Events.AVAILABILITY_FREE);
                Uri u = cr.insert(asSync(CalendarContract.Events.CONTENT_URI), e);
                if (u == null) continue;
                ContentValues r = new ContentValues();
                r.put(CalendarContract.Reminders.EVENT_ID, Long.parseLong(u.getLastPathSegment()));
                r.put(CalendarContract.Reminders.MINUTES, 0);
                r.put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT);
                cr.insert(CalendarContract.Reminders.CONTENT_URI, r);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** The app's own adhān alarm went off, so the app is alive: the backup reminder for it isn't needed. */
    static void fired(Context c) {
        if (!on(c)) return;
        long cal = calendarId(c, false);
        if (cal < 0) return;
        long now = System.currentTimeMillis();
        try {
            c.getContentResolver().delete(asSync(CalendarContract.Events.CONTENT_URI),
                CalendarContract.Events.CALENDAR_ID + "=? AND " + CalendarContract.Events.DTSTART + ">=? AND " + CalendarContract.Events.DTSTART + "<=?",
                new String[]{String.valueOf(cal), String.valueOf(now - 10 * 60000L), String.valueOf(now + 15 * 60000L)});
        } catch (Exception ignored) {}
    }

    /** Turned off: the backup calendar and its reminders go. */
    private static void clear(Context c) {
        long cal = calendarId(c, false);
        if (cal < 0) return;
        try {
            c.getContentResolver().delete(asSync(CalendarContract.Calendars.CONTENT_URI), CalendarContract.Calendars._ID + "=?", new String[]{String.valueOf(cal)});
        } catch (Exception ignored) {}
    }
}
