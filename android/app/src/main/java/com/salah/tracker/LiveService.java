package com.salah.tracker;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import androidx.annotation.OptIn;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.DefaultHttpDataSource;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import org.json.JSONArray;
import java.util.Calendar;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * The masjid's live audio from LiveMasjid (https://relay.livemasjid.com:8443/<stream>).
 *  - PLAY: listen now (tapped in the app).
 *  - WAIT: at adhān time for a salāh set to "Live": listen for the masjid for a few minutes;
 *          if it doesn't come on air, play the recorded adhān instead.
 *  - Other broadcasts (Jumu'ah bayān and khutbah, other bayāns): no service and no notification
 *          while waiting; an alarm runs a quick check (every 2 minutes in the Jumu'ah window, every
 *          5 minutes for other bayāns) and, as chosen, notifies or plays. Broadcasts during an
 *          adhān/salāh window are left to the adhān setting. (Other bayāns: every 10 min, resting 23:30–03:30.)
 * At adhān time the live stream stops by itself when the adhān is over: whichever comes first of
 * the masjid switching off its broadcast, 15 seconds of quiet after the adhān, or 5 minutes.
 * Only one sound at a time: the live stream waits while the recorded adhān plays, and the
 * recorded adhān is skipped while the masjid is playing live (see AdhanReceiver).
 */
@OptIn(markerClass = UnstableApi.class)
public class LiveService extends Service {
    static final String A_PLAY = "com.salah.tracker.LIVE_PLAY", A_STOP = "com.salah.tracker.LIVE_STOP",
            A_WAIT = "com.salah.tracker.LIVE_WAIT", A_WATCH = "com.salah.tracker.LIVE_WATCH", A_UNWATCH = "com.salah.tracker.LIVE_UNWATCH",
            A_SLEEP = "com.salah.tracker.LIVE_SLEEP";
    static final String PREFS = "live_stream", CH_LIVE = "live_play", CH_WATCH = "live_watch", CH_ALERT = "live_alert";
    static final String RELAY = "https://relay.livemasjid.com:8443/", RELAY_HTTP = "http://relay.livemasjid.com:8000/";
    static final int NOTE = 7900;
    static final long WAIT_MS = 6 * 60 * 1000L;            // listen from 2 min before the adhān to 4 min after
    static final long ADHAN_MAX = 5 * 60 * 1000L, QUIET_MS = 15000L, HEARD_MS = 20000L;
    static volatile boolean playing = false, liveNow = false, watching = false, waiting = false;
    static volatile String nowSlug = "";   // the stream that's playing (the app shows it when another masjid is picked)

    private HandlerThread ht;
    private Handler h;
    private ExoPlayer xp;
    private final LevelMeter meter = new LevelMeter();
    private boolean adhanOnly = false;
    private long playStart = 0;
    private AudioManager am;
    private PowerManager.WakeLock wl;
    private String slug = "", name = "Your masjid";
    private boolean manual = false, fg = false;
    private String cur = "", curName = "", shown = "";
    private int resumes = 0;             // times the adhān carried on after another app / Bluetooth took the sound
    private String playNote = "";         // volume / Bluetooth at adhān time, added to the "live: playing" log line
    private int restoreVol = -1, raisedTo = -1;   // media volume to put back after the adhān (when the app turned it up)
    static final int LOW_PCT = 30, UP_PCT = 60;    // media volume below 30% counts as too low; turned up to 60%
    private long waitUntil = 0;
    private int checks = 0;
    private Intent waitInfo;
    private final Runnable tick = this::tick, guard = this::guard;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        ht = new HandlerThread("live");
        ht.start();
        h = new Handler(ht.getLooper());
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
    }

    /** How the current broadcast was handled (kept in prefs, shared by the player and the background check):
     *  null = not yet, s = salāh time, j = Jumu'ah, o = other, m = playing on request, x = stopped by the person. */
    static String hk(Context c) { return prefs(c).getString("hk", null); }
    static void hk(Context c, String v) { if (v == null) prefs(c).edit().remove("hk").apply(); else prefs(c).edit().putString("hk", v).apply(); }

    /** After a reboot or app update: start the background checks again. */
    static void resume(Context c) {
        if (!watchOn(c) || prefs(c).getString("slug", "").isEmpty()) return;
        setWatchAlarm(c, System.currentTimeMillis() + 30000);
    }

    /** Settings changed (or the app opened): check soon, then keep checking on alarms. */
    static void arm(Context c) {
        if (!watchOn(c) || prefs(c).getString("slug", "").isEmpty()) { disarm(c); return; }
        long now = System.currentTimeMillis(), nx = prefs(c).getLong("nextCheck", 0);
        if (nx > now && nx < now + 6 * 60000L) return;          // already on its way
        setWatchAlarm(c, now + 3000);
    }

    static void disarm(Context c) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am != null) try { am.cancel(AdhanPlayer.alarmIntent(c, 989, "", "", "livewatch", null, -1)); } catch (Exception ignored) {}
        prefs(c).edit().remove("nextCheck").apply();
        cancelAlert(c);
    }

    /** A plain exact alarm, not "allow while idle": these checks must never use up the adhān's wake-ups in deep sleep. */
    static void setWatchAlarm(Context c, long at) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = AdhanPlayer.alarmIntent(c, 989, "", "", "livewatch", null, -1);
        try {
            if (AdhanPlayer.canExact(c)) am.setExact(AlarmManager.RTC_WAKEUP, at, pi);
            else am.set(AlarmManager.RTC_WAKEUP, at, pi);
            prefs(c).edit().putLong("nextCheck", at).apply();
        } catch (Exception ignored) {}
    }

    /** The current or next Jumu'ah window from the times the app sent, or next Friday 11:30–14:30 if it hasn't sent any. */
    static long[] nextJ(Context c, long now) {
        long[] best = null;
        try {
            JSONArray a = new JSONArray(prefs(c).getString("win", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONArray w = a.getJSONArray(i);
                if (!"j".equals(w.getString(2))) continue;
                long s = w.getLong(0), e = w.getLong(1);
                if (e > now && (best == null || s < best[0])) best = new long[]{s, e};
            }
        } catch (Exception ignored) {}
        if (best != null) return best;
        for (int i = 0; i < 8; i++) {
            Calendar d = Calendar.getInstance();
            d.setTimeInMillis(now);
            d.add(Calendar.DAY_OF_YEAR, i);
            if (d.get(Calendar.DAY_OF_WEEK) != Calendar.FRIDAY) continue;
            d.set(Calendar.HOUR_OF_DAY, 11); d.set(Calendar.MINUTE, 30); d.set(Calendar.SECOND, 0); d.set(Calendar.MILLISECOND, 0);
            long s = d.getTimeInMillis(), e = s + 3 * 3600000L;
            if (e > now) return new long[]{s, e};
        }
        return null;
    }

    /** Is "now" inside the Jumu'ah window (from a minute before)? */
    static boolean inJ(Context c, long now) {
        long[] w = nextJ(c, now);
        return w != null && now >= w[0] - 60000 && now < w[1];
    }

    /** When to check next: every 2 min in the Jumu'ah window, every 5 min with other bayāns on, else at the next Jumu'ah. */
    static void scheduleNext(Context c, long now) {
        SharedPreferences p = prefs(c);
        if (p.getString("slug", "").isEmpty() || !watchOn(c)) return;
        long next;
        if (p.getInt("jm", 0) > 0 && inJ(c, now)) next = now + 2 * 60000L;
        else if (p.getInt("ot", 0) > 0) {
            next = now + 10 * 60000L;                    // other bayāns: every 10 minutes, and rest 23:30–03:30
            Calendar q = Calendar.getInstance();
            q.setTimeInMillis(next);
            int hm = q.get(Calendar.HOUR_OF_DAY) * 60 + q.get(Calendar.MINUTE);
            if (hm >= 23 * 60 + 30 || hm < 3 * 60 + 30) {
                if (hm >= 23 * 60 + 30) q.add(Calendar.DAY_OF_YEAR, 1);
                q.set(Calendar.HOUR_OF_DAY, 3); q.set(Calendar.MINUTE, 30); q.set(Calendar.SECOND, 0);
                next = q.getTimeInMillis();
            }
        }
        else {
            long[] w = nextJ(c, now + 60000);
            if (w == null) return;
            next = Math.max(now + 5000, w[0] - 60000);
        }
        setWatchAlarm(c, next);
    }

    /** One background check (runs on a worker thread from the alarm): is the main masjid live outside the adhān? */
    static void check(Context c) {
        long now = System.currentTimeMillis();
        try {
            SharedPreferences p = prefs(c);
            String slug = p.getString("slug", "");
            if (slug.isEmpty() || !watchOn(c) || playing || waiting) return;
            if (p.getInt("ot", 0) == 0 && !(p.getInt("jm", 0) > 0 && inJ(c, now))) return;   // nothing to listen for now
            boolean live = probe(slug) != null;
            liveNow = live;
            String h = hk(c);
            if (!live) {
                if (h != null) { hk(c, null); cancelAlert(c); }     // that broadcast is over
                return;
            }
            String k = kindAt(c, now);
            // a new broadcast, or one that carried on past salāh time into a bayān
            if (h == null || (h.equals("s") && !k.equals("s"))) handle(c, k);
        } catch (Exception ignored) {
        } finally {
            scheduleNext(c, now);
        }
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    /** Listening in the background is only needed if Jumu'ah or other broadcasts should notify or play. */
    static boolean watchOn(Context c) { SharedPreferences p = prefs(c); return p.getInt("jm", 0) > 0 || p.getInt("ot", 0) > 0; }

    static boolean start(Context c, String action, Intent extras) {
        Intent s = new Intent(c, LiveService.class).setAction(action);
        if (extras != null && extras.getExtras() != null) s.putExtras(extras.getExtras());
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(s);
            else c.startService(s);
            return true;
        } catch (Exception e) {
            AdhanService.log(c, 0, "Live", "phone refused to start the live player: " + e.getClass().getSimpleName());
            // couldn't wait for the live adhān: play the recorded one so the salāh isn't missed
            if (A_WAIT.equals(action) && extras != null) recorded(c, extras);
            return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        SharedPreferences p = prefs(this);
        slug = p.getString("slug", "");
        name = p.getString("name", "Your masjid");
        String a = intent == null || intent.getAction() == null ? "" : intent.getAction();
        if (!foreground()) return START_NOT_STICKY;
        h.post(() -> {
            switch (a) {
                case A_STOP:
                    if (playing) hk(this, "x");             // don't start again until this broadcast ends
                    stopPlayer();
                    waitUntil = 0; waiting = false; manual = false;
                    break;
                case A_UNWATCH:
                    prefs(this).edit().putInt("jm", 0).putInt("ot", 0).apply();
                    disarm(this);
                    break;
                case A_PLAY:
                    String auto = intent == null ? null : intent.getStringExtra("auto");   // started by the background check
                    manual = auto == null;
                    cancelAlert(this);
                    String os = intent == null ? null : intent.getStringExtra("slug");
                    if (playing && os != null && !os.equals(cur)) stopPlayer();   // a different masjid was asked for
                    cur = os != null && !os.isEmpty() ? os : slug;
                    curName = intent != null && intent.getStringExtra("name") != null ? intent.getStringExtra("name") : name;
                    if (manual && cur.equals(slug)) hk(this, "m");
                    if (!playing && !cur.isEmpty()) startPlay(false);
                    break;
                case A_WAIT:
                    waitUntil = System.currentTimeMillis() + WAIT_MS; waiting = true; checks = 0;
                    waitInfo = intent == null ? null : new Intent(intent);
                    break;
                default:
                    break;
            }
            if (!playing && !waiting && !manual) { end(); return; }
            update();
            h.removeCallbacks(tick);
            h.post(tick);
        });
        return START_NOT_STICKY;
    }

    /** startForeground right away (Android requires it within seconds of starting). */
    private boolean foreground() {
        channels(this);
        try {
            Notification n = note();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForeground(NOTE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            else startForeground(NOTE, n);
            fg = true;
            return true;
        } catch (Exception e) {
            AdhanService.log(this, 0, "Live", "live player blocked: " + e.getClass().getSimpleName());
            stopSelf();
            return false;
        }
    }

    /** One check of the masjid's stream; runs on the background thread. */
    private void tick() {
        long now = System.currentTimeMillis();
        if (!playing && !waiting && !manual) { end(); return; }
        if (!playing && !slug.isEmpty()) {
            boolean live = isLive(slug);
            liveNow = live;
            if (waiting) checks++;
            if (!live) {
                if (hk(this) != null) { cancelAlert(this); hk(this, null); }   // that broadcast is over
                if (waiting && now > waitUntil) {
                    AdhanService.log(this, waitInfo == null ? 0 : waitInfo.getIntExtra("id", 0), name, "not live at adhān time (" + checks + " checks, LiveMasjid: " + lastCheck + "): recorded adhān instead");
                    waiting = false; waitUntil = 0;
                    if (waitInfo != null) recorded(this, waitInfo);
                }
            } else if (waiting) {
                if (AdhanService.playing) { h.postDelayed(tick, 5000); return; } // let the recorded adhān finish first
                if (silent() && !(waitInfo != null && waitInfo.getBooleanExtra("loud", false))) {
                    AdhanService.log(this, 0, name, "live adhān: phone on silent, not played");
                    waiting = false; waitUntil = 0; hk(this, "s");
                } else if (!loudEnough()) {
                    // media volume too low and the person chose not to let the app turn it up: recorded adhān (alarm volume)
                    AdhanService.log(this, 0, name, "live adhān: media volume too low (" + playNote + "): recorded adhān instead");
                    waiting = false; waitUntil = 0; hk(this, "s");
                    if (waitInfo != null) recorded(this, waitInfo);
                } else {
                    cur = slug; curName = name;
                    startPlay(true);                    // the adhān at prayer time stops when it's over
                }
            }
        }
        if (!playing && !waiting && !manual) { end(); return; }
        update();
        h.postDelayed(tick, playing ? 30000 : waiting ? 5000 : 45000);
    }

    private boolean silent() { return am != null && am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL; }

    /** Where media sound goes right now: "Bluetooth", "headphones" or "" (the phone's speaker). */
    static String route(AudioManager am) {
        try {
            for (android.media.AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                int t = d.getType();
                if (t == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || (Build.VERSION.SDK_INT >= 31 && t == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET)) return "Bluetooth";
                if (t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET || t == android.media.AudioDeviceInfo.TYPE_USB_HEADSET) return "headphones";
            }
        } catch (Exception ignored) {}
        return "";
    }

    /** Before the live adhān: is media volume high enough to hear it? Turns it up when the person allowed that
     *  (setting "up", on by default). Fills playNote for the log either way. */
    private boolean loudEnough() {
        restoreVol = -1; raisedTo = -1; playNote = "";
        if (am == null) return true;
        try {
            int mx = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), v = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            String out = route(am);
            playNote = "media " + v + "/" + mx + (out.isEmpty() ? "" : ", " + out);
            if (mx <= 0 || v * 100 >= mx * LOW_PCT) return true;
            if (!prefs(this).getBoolean("up", true)) return false;
            int to = Math.max(1, Math.round(mx * UP_PCT / 100f));
            am.setStreamVolume(AudioManager.STREAM_MUSIC, to, 0);
            restoreVol = v; raisedTo = to;
            playNote += ", turned up to " + to + "/" + mx;
        } catch (Exception e) { playNote += ", couldn't turn up"; }
        return true;
    }

    /** Salāh time (s), Jumu'ah bayān and khutbah (j) or any other time (o), from the windows the app sends. */
    static String kindAt(Context c, long now) {
        String r = "o";
        try {
            JSONArray a = new JSONArray(prefs(c).getString("win", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONArray w = a.getJSONArray(i);
                if (now >= w.getLong(0) && now <= w.getLong(1)) { if ("j".equals(w.getString(2))) return "j"; r = "s"; }
            }
        } catch (Exception ignored) {}
        return r;
    }

    /** The masjid went live outside the adhān: notify, play or ignore, as chosen. */
    static void handle(Context c, String k) {
        if (k.equals("s")) { hk(c, "s"); return; }
        SharedPreferences p = prefs(c);
        String name = p.getString("name", "Your masjid");
        int mode = p.getInt(k.equals("j") ? "jm" : "ot", 0);
        if (mode == 0) { hk(c, k); return; }
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        boolean silent = am != null && am.getRingerMode() != AudioManager.RINGER_MODE_NORMAL;
        if (mode == 2 && !silent) {
            if (AdhanService.playing) return;            // try again at the next check
            hk(c, k);
            AdhanService.log(c, 0, name, k.equals("j") ? "live: Jumu'ah broadcast, playing" : "live: broadcast, playing");
            if (start(c, A_PLAY, new Intent().putExtra("auto", k))) return;
        }
        hk(c, k);
        alert(c, k);
    }

    static void alert(Context c, String k) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        channels(c);
        String name = prefs(c).getString("name", "Your masjid");
        Intent li = new Intent(c, LiveService.class).setAction(A_PLAY);
        PendingIntent listen = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? PendingIntent.getForegroundService(c, 3, li, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.getService(c, 3, li, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String body = k.equals("j") ? "The Jumu'ah bayān or khutbah is on. Tap Listen to hear it." : "A bayān or talk is on. Tap Listen to hear it.";
        NotificationCompat.Builder b = new NotificationCompat.Builder(c, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat_salah).setColor(AdhanService.COLOR)
                .setContentTitle("● " + name + " is live").setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_EVENT)
                .setContentIntent(AdhanService.openApp(c)).setAutoCancel(true)
                .addAction(0, "Listen", listen);
        try { nm.notify(NOTE + 1, b.build()); AdhanService.log(c, 0, name, "live: notified"); } catch (Exception ignored) {}
    }

    static void cancelAlert(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) try { nm.cancel(NOTE + 1); } catch (Exception ignored) {}
    }

    static void recorded(Context c, Intent info) {
        Intent s = new Intent(c, AdhanService.class)
                .putExtra("id", info.getIntExtra("id", 0)).putExtra("title", info.getStringExtra("title"))
                .putExtra("body", info.getStringExtra("body")).putExtra("d", info.getStringExtra("d")).putExtra("p", info.getIntExtra("p", -1))
                .putExtra("loud", info.getBooleanExtra("loud", false));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(s);
            else c.startService(s);
        } catch (Exception e) {
            AdhanService.plainNotice(c, info.getIntExtra("id", 0), info.getStringExtra("title"), info.getStringExtra("body"), true);
        }
    }

    /** What LiveMasjid answered last time, for the adhān log and the app ("HTTP 404 · off air", "couldn't connect: …"). */
    static volatile String lastCheck = "";
    /** Where the stream actually plays from (after any redirect), when it's on air. */
    static volatile String liveUrl = "";

    static boolean isLive(String slug) { return probe(slug) != null; }

    /** Icecast answers 200 with audio while the masjid is on air, 404 when it isn't. Only the headers are read.
     *  Tries the secure relay first, then the plain one if the secure one can't be reached; follows redirects. */
    static String probe(String slug) {
        String err = null;
        for (String base : new String[]{RELAY, RELAY_HTTP}) {
            String url = base + slug;
            try {
                for (int hop = 0; hop < 4; hop++) {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    try {
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(7000);
                        c.setReadTimeout(7000);
                        c.setRequestProperty("Icy-MetaData", "0");
                        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) SalahTracker");
                        int code = c.getResponseCode();
                        String ct = c.getContentType();
                        if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                            url = new URL(new URL(url), c.getHeaderField("Location")).toString();
                            continue;
                        }
                        if (code == 200 && (ct == null || ct.startsWith("audio") || ct.contains("ogg") || ct.contains("mpeg") || ct.contains("octet") || ct.contains("aac"))) {
                            lastCheck = "on air";
                            liveUrl = url;
                            return url;
                        }
                        lastCheck = "HTTP " + code + (code == 404 ? " · off air" : "") + (ct != null ? " · " + ct : "");
                        return null;                    // the server answered: it's simply not on air
                    } finally {
                        try { c.disconnect(); } catch (Exception ignored) {}
                    }
                }
                lastCheck = "too many redirects";
                return null;
            } catch (Exception e) {
                err = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
            }
        }
        lastCheck = "couldn't connect · " + (err == null ? "" : err.length() > 90 ? err.substring(0, 90) : err);
        return null;
    }

    private void startPlay(boolean adhan) {
        int rv = restoreVol, rt = raisedTo;
        restoreVol = -1; raisedTo = -1;      // stopPlayer() below must not put the volume back before the adhān has played
        stopPlayer();
        if (adhan) { restoreVol = rv; raisedTo = rt; } else { playNote = ""; if (rv >= 0 && am != null) { try { if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == rt) am.setStreamVolume(AudioManager.STREAM_MUSIC, rv, 0); } catch (Exception ignored) {} } }
        try {
            meter.clear();
            resumes = 0;
            adhanOnly = adhan;
            playStart = System.currentTimeMillis();
            Context ctx = getApplicationContext();
            AudioProcessor[] chain = new AudioProcessor[]{meter};
            RenderersFactory rf = (handler, video, audio, text, meta) -> new Renderer[]{
                    new MediaCodecAudioRenderer(ctx, MediaCodecSelector.DEFAULT, handler, audio,
                            new DefaultAudioSink.Builder(ctx).setAudioProcessors(chain).build())};
            xp = new ExoPlayer.Builder(ctx, rf)
                    .setMediaSourceFactory(new DefaultMediaSourceFactory(new DefaultDataSource.Factory(ctx,
                            new DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setUserAgent("Mozilla/5.0 (Linux; Android) SalahTracker"))))
                    .setLooper(ht.getLooper())
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
                    .setHandleAudioBecomingNoisy(true)
                    .setWakeMode(C.WAKE_MODE_NETWORK)
                    .build();
            xp.addListener(new Player.Listener() {
                @Override public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_READY && playing) { AdhanService.log(LiveService.this, 0, name, "live: playing" + (playNote.isEmpty() ? "" : " (" + playNote + ")")); playNote = ""; update(); }
                    if (state == Player.STATE_ENDED) h.post(() -> done("live: broadcast ended", null));
                }
                @Override public void onPlayerError(PlaybackException e) { h.post(() -> done("live: stream ended (" + e.getErrorCodeName() + ")", null)); }
                @Override public void onPlayWhenReadyChanged(boolean go, int reason) {
                    // another app took the sound, or headphones / Bluetooth were unplugged: stop for this broadcast.
                    // The adhān itself carries on instead (a car's Bluetooth connecting or leaving must not cut it).
                    if (go || reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) return;
                    boolean route = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS || reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY;
                    if (adhanOnly && route && resumes < 6) {
                        resumes++;
                        AdhanService.log(LiveService.this, 0, name, "live: sound moved (Bluetooth or another app), carrying on");
                        h.postDelayed(() -> { if (xp != null && playing && adhanOnly) { try { xp.play(); } catch (Exception ignored) {} } }, 800);
                        return;
                    }
                    h.post(() -> done("live: stopped (sound taken or headphones out)", "x"));
                }
            });
            String s0 = cur.isEmpty() ? slug : cur, src = probe(s0);
            nowSlug = s0;
            xp.setMediaItem(MediaItem.fromUri(src != null ? src : RELAY + s0));
            playing = true; waiting = false; waitUntil = 0;       // the masjid's adhān is on: no recorded fallback
            xp.prepare();
            xp.setPlayWhenReady(true);
            h.removeCallbacks(guard);
            if (adhan) h.postDelayed(guard, 2000);
            update();
        } catch (Exception e) {
            AdhanService.log(this, 0, name, "live: couldn't play " + e.getClass().getSimpleName());
            stopPlayer();
            manual = false;
        }
    }

    /** At adhān time: stop once the adhān is over (15 s of quiet after it), or after 5 minutes at most. */
    private void guard() {
        if (!playing || !adhanOnly) return;
        long now = System.currentTimeMillis();
        if (now - playStart > ADHAN_MAX) { done("live: adhān time over (5 min)", "s"); return; }
        if (meter.loudMs >= HEARD_MS && now - meter.lastLoud > QUIET_MS) { done("live: masjid went quiet after the adhān", "s"); return; }
        h.postDelayed(guard, 2000);
    }

    /** The broadcast ended or was stopped. "mark": how this broadcast counts from now on (s = salāh time is over
     *  but a bayān after it may still notify; x = stopped, nothing more until the masjid's next broadcast). */
    private void done(String why, String mark) {
        if (!playing) return;
        AdhanService.log(this, 0, name, why);
        if (mark != null) hk(this, mark);
        stopPlayer();
        afterPlay();
    }

    /** The broadcast stopped or the person stopped it: go back to watching, or close. */
    private void afterPlay() {
        manual = false;
        end();
    }

    private void stopPlayer() {
        if (restoreVol >= 0 && am != null) {   // put the media volume back, unless the person changed it meanwhile
            try { if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == raisedTo) am.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0); } catch (Exception ignored) {}
        }
        restoreVol = -1; raisedTo = -1;
        playing = false;
        adhanOnly = false;
        h.removeCallbacks(guard);
        if (xp != null) {
            try { xp.stop(); } catch (Exception ignored) {}
            try { xp.release(); } catch (Exception ignored) {}
            xp = null;
        }
    }

    /** Keeps the phone awake enough to check while waiting or watching (released when idle). */
    private void wake(boolean on) {
        try {
            if (on) {
                if (wl == null) { PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE); wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "salah:live"); wl.setReferenceCounted(false); }
                if (!wl.isHeld()) wl.acquire(12 * 60 * 60 * 1000L);
            } else if (wl != null && wl.isHeld()) wl.release();
        } catch (Exception ignored) {}
    }

    private void update() {
        wake(waiting);
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        String k = playing + "|" + waiting + "|" + watching + "|" + adhanOnly + "|" + curName + "|" + name;
        if (k.equals(shown)) return;              // unchanged: leave it alone (if it was swiped away, it stays away)
        shown = k;
        if (nm != null && fg) try { nm.notify(NOTE, note()); } catch (Exception ignored) {}
    }

    private void end() {
        stopPlayer();
        waiting = false; watching = false; waitUntil = 0; manual = false;
        wake(false);
        h.removeCallbacks(tick);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        fg = false;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        playing = false; waiting = false; watching = false;
        wake(false);
        if (h != null) { h.removeCallbacksAndMessages(null); h.post(this::stopPlayer); } // the player lives on the "live" thread
        if (ht != null) ht.quitSafely();
        super.onDestroy();
    }

    private PendingIntent act(String action, int rc) {
        return PendingIntent.getService(this, rc, new Intent(this, LiveService.class).setAction(action), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification note() {
        boolean play = playing;
        NotificationCompat.Builder b = new NotificationCompat.Builder(this, play || waiting ? CH_LIVE : CH_WATCH)
                .setSmallIcon(R.drawable.ic_stat_salah).setColor(AdhanService.COLOR)
                .setContentIntent(AdhanService.openApp(this)).setOngoing(true).setSilent(true).setOnlyAlertOnce(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        if (play) {
            b.setContentTitle("● Live · " + (curName.isEmpty() ? name : curName)).setContentText(adhanOnly ? "The masjid's adhān · stops when it's over" : "Playing the masjid's live broadcast")
                    .setCategory(NotificationCompat.CATEGORY_TRANSPORT).setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .addAction(0, "Stop", act(A_STOP, 1));
        } else if (waiting) {
            b.setContentTitle("Waiting for " + name + "'s adhān")
                    .setContentText("Plays live when the masjid comes on air, or the recorded adhān if it doesn't")
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT).addAction(0, "Cancel", act(A_STOP, 1));
        } else {
            boolean jOnly = prefs(this).getInt("ot", 0) == 0;
            b.setContentTitle("Listening for " + name + " to go live")
                    .setContentText(jOnly ? "During Jumu'ah time only" : "For Jumu'ah and bayāns, as set in the app")
                    .setPriority(NotificationCompat.PRIORITY_MIN).addAction(0, "Turn off", act(A_UNWATCH, 2));
        }
        return b.build();
    }

    static void channels(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel live = new NotificationChannel(CH_LIVE, "Live from the masjid", NotificationManager.IMPORTANCE_DEFAULT);
        live.setDescription("Shows while the masjid's live broadcast plays, with a Stop button");
        live.setSound(null, null);
        live.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(live);
        NotificationChannel watch = new NotificationChannel(CH_WATCH, "Listening for the masjid", NotificationManager.IMPORTANCE_MIN);
        watch.setDescription("A quiet notification while the app waits for the masjid to go live");
        watch.setSound(null, null);
        nm.createNotificationChannel(watch);
        NotificationChannel alert = new NotificationChannel(CH_ALERT, "Masjid is live", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("When your masjid goes live for Jumu'ah or a bayān");
        nm.createNotificationChannel(alert);
    }
}
