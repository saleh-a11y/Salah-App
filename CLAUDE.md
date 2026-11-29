# Salah Tracker – notes for Claude

## What's new banner (do this for every update people will notice)

After an update, the app shows a **What's new** banner once on the Today page. Its text comes from the
`NEWS` list in `www/index.html` (search for `const NEWS=`).

**Every update gets an entry**: the user expects the banner after each update. Add it at the **top** of `NEWS`
in the same commit as the change:

```js
{n:<previous top n + 1>,d:'<day Mon YYYY>',t:'<short title>',items:[
  '<b>Feature.</b> One or two plain sentences: what it does and where to find it.'
]},
```

- Plain, friendly words for non-technical family members. No code or file names.
- For a behind-the-scenes fix, still add an entry, e.g. `'<b>Fixes.</b> Small fixes to make the app more reliable.'`
- Never edit an entry people may already have seen: give each update its own new `n`.
- New installs start "up to date" and only see entries added after they installed.

## Qur'ān reader

- `www/quran.html` runs inside an iframe of the main app. Native plugins must be reached through
  `parent.Capacitor`, not the iframe's own Capacitor.
- Page n of both PDFs (plain built-in, colour downloaded) = app page n, so the index, slider and bookmarks line up.

## Live from the masjid

- Streams come from LiveMasjid: `https://relay.livemasjid.com:8443/<stream>` (200 = on air, 404 = off air).
- Native side: `LiveService.java` (player, adhān-time waiting, alerts) and `LiveStream.java` (plugin).
- Jumu'ah / other-bayān alerts follow the **main masjid** (`S.boards[0]`). They are NOT a running service: a plain
  exact alarm (id 989, kind `livewatch`, never "allow while idle" so it can't delay the adhān) runs a quick check
  every 2 min in the Jumu'ah window / 10 min for other bayāns (resting 23:30–03:30). The user didn't want a permanent "Listening…" notification.

## Adhān alarms

- Adhān and live-adhān alarms are booked with `AlarmManager.setAlarmClock` (`AdhanPlayer.setClock`). Don't change
  them back to `setExactAndAllowWhileIdle`: on the user's Samsung the Fajr alarm was never delivered after a night's
  deep sleep. Other reminders use ordinary exact alarms.
