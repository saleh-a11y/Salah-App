package com.salah.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Fires at adhān time (starts the player) and after a reboot or app update (puts the alarms back). */
public class AdhanReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent intent) {
        String a = intent.getAction() == null ? "" : intent.getAction();
        if (a.equals(Intent.ACTION_BOOT_COMPLETED) || a.equals(Intent.ACTION_LOCKED_BOOT_COMPLETED) || a.equals(Intent.ACTION_MY_PACKAGE_REPLACED)
                || a.equals("android.intent.action.QUICKBOOT_POWERON") || a.equals(Intent.ACTION_TIME_CHANGED) || a.equals(Intent.ACTION_TIMEZONE_CHANGED)) {
            AdhanPlayer.schedule(c);
            LiveService.resume(c);
            Health.arm(c);
            return;
        }
        String kind = intent.getStringExtra("kind"), d = intent.getStringExtra("d");
        int p = intent.getIntExtra("p", -1);
        if ("health".equals(kind)) {
            // 21:00 check: warn now if anything would stop the coming adhāns
            final PendingResult pr = goAsync();
            new Thread(() -> { try { Health.nightly(c); } finally { pr.finish(); } }).start();
            return;
        }
        if ("livewatch".equals(kind)) {
            // quick background check of the masjid's stream (no service, no notification unless it's live)
            final PendingResult pr = goAsync();
            new Thread(() -> { try { LiveService.check(c); } finally { pr.finish(); } }).start();
            return;
        }
        if ("live".equals(kind) || "adhan".equals(kind)) Backstop.fired(c);   // the app is alive: no backup calendar reminder needed
        if ("live".equals(kind)) {
            // this salāh is set to "Live": listen for the masjid's own adhān (recorded adhān if it doesn't come on air)
            Health.fired(c, intent.getIntExtra("id", 0));
            AdhanService.log(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), "waiting for the live adhān");
            Intent w = new Intent().putExtra("id", intent.getIntExtra("id", 0)).putExtra("title", intent.getStringExtra("title"))
                    .putExtra("body", intent.getStringExtra("body")).putExtra("d", d).putExtra("p", p).putExtra("loud", intent.getBooleanExtra("loud", false));
            if (LiveService.playing) { AdhanService.log(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), "masjid already live"); return; }
            LiveService.start(c, LiveService.A_WAIT, w);
            return;
        }
        if (kind != null && !kind.equals("adhan")) {
            // a reminder: skipped if the prayer was ticked in the meantime
            if (!Ticks.has(c, d, p)) Ticks.remind(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), intent.getStringExtra("body"), d, p);
            return;
        }
        Health.fired(c, intent.getIntExtra("id", 0));
        AdhanService.log(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), "alarm went off");
        if (LiveService.playing) {
            // the masjid is already playing live: don't play the recording over it
            AdhanService.log(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), "masjid playing live: recorded adhān skipped");
            AdhanService.plainNotice(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), intent.getStringExtra("body"), false);
            return;
        }
        Intent s = new Intent(c, AdhanService.class)
                .putExtra("id", intent.getIntExtra("id", 0))
                .putExtra("title", intent.getStringExtra("title"))
                .putExtra("body", intent.getStringExtra("body"))
                .putExtra("d", d).putExtra("p", p).putExtra("loud", intent.getBooleanExtra("loud", false));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(s);
            else c.startService(s);
        } catch (Exception e) {
            AdhanService.log(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), "phone refused to start the player: " + e.getClass().getSimpleName());
            // the phone refused to start the player: still show the adhān notification with the phone's own sound
            AdhanService.plainNotice(c, intent.getIntExtra("id", 0), intent.getStringExtra("title"), intent.getStringExtra("body"), true);
        }
    }
}
