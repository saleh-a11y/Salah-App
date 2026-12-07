package com.salah.tracker;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.SystemClock;
import android.util.SizeF;
import android.widget.RemoteViews;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Home-screen widget: a premium smoked-glass clock (5 x 2) with the date and weekday, a countdown to the next prayer's
 *  start and, when there is room, today's five START times. The moment a prayer starts, the highlight moves on to the
 *  following one (after Isha: tomorrow's Fajr). Android 12+ picks the compact or full layout to fit the size it is given. */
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Map<SizeF, RemoteViews> m = new LinkedHashMap<>();
            m.put(new SizeF(250f, 90f), fill(c, R.layout.widget_glass_compact, false));
            m.put(new SizeF(250f, 138f), fill(c, R.layout.widget_glass, true));
            return new RemoteViews(m);
        }
        return fill(c, R.layout.widget_glass, true);
    }

    /** The Islamic date as the app worked it out (Jamiatul Ulama SA's months). The Islamic day begins at Maghrib, so from
     *  today's Maghrib start the widget shows tomorrow's date. Null when the app hasn't sent a date for today. */
    static JSONObject hijri(JSONObject d, long now) {
        JSONArray days = d.optJSONArray("days");
        if (days == null) return null;
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(now));
        for (int k = 0; k < days.length(); k++) {
            JSONObject day = days.optJSONObject(k);
            if (day == null || !today.equals(day.optString("d"))) continue;
            JSONArray ps = day.optJSONArray("p");
            JSONObject mg = ps == null ? null : ps.optJSONObject(3);
            boolean after = mg != null && start(mg) > 0 && now >= start(mg);
            JSONObject use = after ? days.optJSONObject(k + 1) : day;
            return use == null ? null : use.optJSONObject("h");
        }
        return null;
    }

    private static RemoteViews fill(Context c, int layout, boolean strip) {
        RemoteViews v = new RemoteViews(c.getPackageName(), layout);
        Intent open = new Intent(c, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        v.setOnClickPendingIntent(R.id.g_root, PendingIntent.getActivity(c, 5, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        int[] tn = {R.id.g_n0, R.id.g_n1, R.id.g_n2, R.id.g_n3, R.id.g_n4}, tt = {R.id.g_t0, R.id.g_t1, R.id.g_t2, R.id.g_t3, R.id.g_t4};
        JSONObject d = PrayerWidget.data(c);
        long now = System.currentTimeMillis();
        JSONObject h = hijri(d, now);
        v.setTextViewText(R.id.g_hd, h == null ? "" : String.valueOf(h.optInt("d")));
        v.setTextViewText(R.id.g_hm, h == null ? "" : h.optString("mn"));
        v.setTextColor(R.id.g_hd, h != null && !"j".equals(h.optString("s")) ? 0xB3F1D792 : 0xFFF1D792); // dimmer while the date is only expected
        JSONObject[] nx = nextStart(d, now);
        if (nx == null) {
            v.setTextViewText(R.id.g_next, "Open Salah Tracker to load prayer times");
            v.setChronometer(R.id.g_cd, SystemClock.elapsedRealtime(), "", false);
            v.setViewVisibility(R.id.g_cd, android.view.View.GONE);
            if (strip) for (int i = 0; i < 5; i++) { v.setTextViewText(tn[i], ""); v.setTextViewText(tt[i], ""); }
            return v;
        }
        JSONObject p = nx[0];
        long at = start(p);
        if (strip) {
            JSONArray row = nx[1].optJSONArray("p");
            for (int i = 0; i < 5; i++) {
                JSONObject q = row == null ? null : row.optJSONObject(i);
                boolean isNext = q != null && q.optString("n").equals(p.optString("n")) && start(q) == at;
                boolean passed = q != null && start(q) <= now;
                int nameCol = isNext ? 0xFFF1D792 : passed ? 0x4DFFFFFF : 0xB3FFFFFF, timeCol = isNext ? 0xFFF1D792 : passed ? 0x59FFFFFF : 0xE6FFFFFF;
                v.setTextViewText(tn[i], q == null ? "" : q.optString("n").toUpperCase());
                v.setTextViewText(tt[i], q == null ? "" : PrayerWidget.hm(start(q)));
                v.setTextColor(tn[i], nameCol);
                v.setTextColor(tt[i], timeCol);
            }
        }
        v.setViewVisibility(R.id.g_cd, android.view.View.VISIBLE);
        v.setTextViewText(R.id.g_next, p.optString("n") + " starts in");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) v.setChronometerCountDown(R.id.g_cd, true);
        v.setChronometer(R.id.g_cd, SystemClock.elapsedRealtime() + (at - now), null, true);
        return v;
    }
}
