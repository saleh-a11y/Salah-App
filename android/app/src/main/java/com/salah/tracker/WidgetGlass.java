package com.salah.tracker;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.widget.RemoteViews;
import org.json.JSONArray;
import org.json.JSONObject;

/** Home-screen widget: a thin glass clock and date, today's five prayer START times, and a countdown to the next start.
 *  The moment a prayer starts, the highlight moves on to the following one (after Isha: tomorrow's Fajr). */
public class WidgetGlass extends AppWidgetProvider {
    @Override
    public void onUpdate(Context c, AppWidgetManager m, int[] ids) {
        for (int id : ids) m.updateAppWidget(id, build(c));
        PrayerWidget.scheduleNext(c);
    }

    @Override
    public void onReceive(Context c, Intent i) {
        super.onReceive(c, i);
        if (PrayerWidget.ACTION_REFRESH.equals(i.getAction())) PrayerWidget.refreshAll(c);
    }

    /** When a prayer starts (its own start time, falling back to the adhān, then the jamā'ah). */
    static long start(JSONObject p) { long s = p.optLong("s"), a = p.optLong("a"), j = p.optLong("j"); return s > 0 ? s : a > 0 ? a : j; }

    /** The first prayer whose start is still ahead, and the day it belongs to. */
    static JSONObject[] nextStart(JSONObject d, long now) {
        JSONArray days = d.optJSONArray("days");
        if (days == null) return null;
        for (int k = 0; k < days.length(); k++) {
            JSONObject day = days.optJSONObject(k); if (day == null) continue;
            JSONArray ps = day.optJSONArray("p"); if (ps == null) continue;
            for (int i = 0; i < ps.length(); i++) { JSONObject p = ps.optJSONObject(i); if (p != null && start(p) > now) return new JSONObject[]{p, day}; }
        }
        return null;
    }

    static RemoteViews build(Context c) {
        RemoteViews v = new RemoteViews(c.getPackageName(), R.layout.widget_glass);
        Intent open = new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        v.setOnClickPendingIntent(R.id.g_root, PendingIntent.getActivity(c, 5, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        int[] tn = {R.id.g_n0, R.id.g_n1, R.id.g_n2, R.id.g_n3, R.id.g_n4}, tt = {R.id.g_t0, R.id.g_t1, R.id.g_t2, R.id.g_t3, R.id.g_t4};
        JSONObject d = PrayerWidget.data(c);
        long now = System.currentTimeMillis();
        JSONObject[] nx = nextStart(d, now);
        if (nx == null) {
            v.setTextViewText(R.id.g_next, "Open Salah Tracker to load prayer times");
            v.setChronometer(R.id.g_cd, SystemClock.elapsedRealtime(), "", false);
            for (int i = 0; i < 5; i++) { v.setTextViewText(tn[i], ""); v.setTextViewText(tt[i], ""); }
            return v;
        }
        JSONObject p = nx[0];
        long at = start(p);
        JSONArray row = nx[1].optJSONArray("p");
        for (int i = 0; i < 5; i++) {
            JSONObject q = row == null ? null : row.optJSONObject(i);
            boolean isNext = q != null && q.optString("n").equals(p.optString("n")) && start(q) == at;
            boolean passed = q != null && start(q) <= now;
            int col = isNext ? 0xFFF1D792 : passed ? 0x66FFFFFF : 0xE6FFFFFF;
            v.setTextViewText(tn[i], q == null ? "" : q.optString("n"));
            v.setTextViewText(tt[i], q == null ? "" : PrayerWidget.hm(start(q)));
            v.setTextColor(tn[i], col);
            v.setTextColor(tt[i], col);
        }
        v.setTextViewText(R.id.g_next, p.optString("n") + " starts in");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) v.setChronometerCountDown(R.id.g_cd, true);
        v.setChronometer(R.id.g_cd, SystemClock.elapsedRealtime() + (at - now), null, true);
        return v;
    }
}
