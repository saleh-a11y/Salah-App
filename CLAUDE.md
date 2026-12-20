# Salah Tracker – notes for Claude

## What's new banner (do this for every update people will notice)

After an update, the app shows a **What's new** banner once on the Today page. Its text comes from the
`NEWS` list in `www/index.html` (search for `const NEWS=`).

**Every update gets an entry**: the user expects the banner after each update. Add it at the **top** of `NEWS`
in the same commit as the change:

```js
{n:<previous top n + 1>,d:'<day Mon YYYY>',t:'<short title>',new:[
  '<b>Feature:</b> one short line, what it does and where to find it.'],fix:[
  'One short line per bug fix.']},
```

- `new` = features and changes people will notice, described in one short sentence each.
- `fix` = bug fixes and technical / code changes. **The app never shows these lines**: people only see one line,
  "Plus some technical fixes." (or "Technical fixes to keep the app running smoothly." when there is nothing new).
  The user doesn't want family told what the technical changes are. Still write one short line per fix in `fix`
  as our own record (it's how to answer "what changed?").
- An update with only fixes gets the title `'Technical fixes'`. Titles of other updates name the feature, never a fix.
- Plain, friendly words for non-technical family members. No code or file names.
- **Before every push, show the user the What's new text exactly as people will see it** (title + each line, plus the
  technical-fixes line if any) and wait for their OK. Don't push a release whose What's new they haven't seen.
- Never reuse an `n` people may already have seen: give each update its own new `n`.
- New installs start "up to date" and only see entries added after they installed.
- Settings › What's new opens every entry in its own panel (`#wnov`), not on Today.

## Two editions

- Two editions: public (`latest`) and master (owner only). Hidden features check `MASTER`. Share message always links the public app.
- They are released separately: pushing `main` releases ONLY the master; pushing the `family` branch releases ONLY the public app.
- **"Send it" = push to `main` (master only). Never push `family` unless the user clearly says to push to the family**, and show the
  What's new text family will see first. To release to family: fast-forward `family` to `main`, then push it.
- The build stamps `const EDITION` and checks it inside the finished APK before publishing; an unstamped file counts as public. Same app id and signing key.
- A master-only feature gets a fix-only What's new entry, so family never see it.

## Report a problem

- More › Report a problem (`#rpov`) posts the person's words plus app details as an issue in the **private**
  repository `saleh-a11y/salah-reports` (the app's own repo is public, so reports must not go there).
- The key is the Actions secret `REPORT_TOKEN` (fine-grained, Issues read/write on salah-reports only), put into
  `const RPT` by the build. Without it, or if GitHub refuses it, the app falls back to the phone's share menu and
  the adhān check shows "the reports key needs renewing".
- The card is shown even without the key (Send then opens the share menu). (The first build with the key, n:17, has been published.)
- To read reports: `gh api repos/saleh-a11y/salah-reports/issues` (the repo may need adding to the session first).

## Weekly check-in (user count)

- Silent, by the user's choice: no switch and no mention in the app or in What's new. `checkIn()` runs 4 s after
  start and when the app comes back to the front, at most once a day (again when the version or setup state changes), and only if the build has the reports key.
  It also counts people who haven't finished setup (body line "Setup: done / not finished").
- Each install keeps one **closed** issue in `salah-reports` titled `User XXXX-XXXX` (random code) with label `users`;
  the body is just version, phone brand, Android version, setup state, first seen and last seen. Closed so open issues stay real problems.
- How many users: `gh api "repos/saleh-a11y/salah-reports/issues?labels=users&state=all&per_page=100" -q length`;
  active = "Last seen" within the past 2 weeks.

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
