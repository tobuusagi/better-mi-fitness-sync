# <img src="branding/app-icon.svg" alt="" width="40" height="40" align="absmiddle" /> Better Mi Fitness Sync

Sync your **Mi Fitness** data to **Health Connect** (Android) or **Apple Health** (iOS): steps, heart rate, sleep, workouts, and more.

## Download

[![Download Android APK](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=Download%20APK&logo=android&color=3DDC84)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.apk)
[![Download iOS IPA](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=Download%20IPA&logo=apple&color=000000)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.ipa)
[![All releases](https://img.shields.io/github/v/release/ilyasaftr/better-mi-fitness-sync?label=All%20releases&logo=github)](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest)

| | Latest build |
|--|--|
| **Android** | [BetterMiFitnessSync.apk](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.apk) |
| **iOS** | [BetterMiFitnessSync.ipa](https://github.com/ilyasaftr/better-mi-fitness-sync/releases/latest/download/BetterMiFitnessSync.ipa) |

## Install on Android

1. Download the APK above.
2. Install it (allow **Install unknown apps** if asked).
3. Open the app, grant **Health Connect** access, sign in with your Mi account, then sync.

Needs [Health Connect](https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata) (or the built-in version on newer phones).

## Install on iOS

1. Download the IPA above.
2. Re-sign and install on your iPhone (e.g. [Sideloadly](https://sideloadly.io/) or Xcode).
3. Allow **Health** access, sign in with your Mi account, then sync.

**Note:** The IPA is unsigned. You need a **paid Apple Developer** account with **HealthKit** enabled. A free Apple ID is not enough.

## What it does

- Signs in to your Mi Fitness account
- Syncs steps, heart rate, sleep, SpO₂, weight, workouts (including GPS routes when available), and other metrics
- Writes data to Health Connect or Apple Health
- Optional auto-sync on a schedule
- Keeps login and health data on your device only

## Privacy

- Your Mi login stays on the phone.
- Health data goes from Mi Fitness → your phone’s health app.
- Everything stays on your phone.

### Android: Pixel Watch sleep archive

In **Sleep sync** on the Android home screen, or in the preview on the login screen, tap **Read and
save history**. Grant sleep and, where supported, history access. Without the
history grant, Health Connect supplies only its normal accessible window.
Fitbit / Google Health must already write its sleep records to Health Connect.

The Android app pages through all accessible Fitbit / Google Health sleep
sessions and merges them into an encrypted on-device archive. It preserves
timestamps, offsets and stages, and neither replaces earlier entries when the
access window shrinks nor adds duplicate intervals. The existing no-backup
policy applies. Clearing the app's data removes the archive.

On the Android home screen, open **Sleep sync** (separate from general sync). Sign in to
the Xiaomi China-region account, then use **Choose date** and **Upload one sleep day**.
The calendar only enables dates that have records in the local archive. The app checks for existing raw sleep sessions and a
daily report before sending either one. It skips a day with other Xiaomi sleep
records. If a request has an uncertain result, later attempts only check that
day again rather than re-upload it. Watch the status and confirm the matching
day and stages in Mi Fitness, then use **I can see it in Mi Fitness** to unlock
**Backfill sleep history**. Backfill is explicit and runs in the foreground,
oldest eligible day first. Ineligible days remain in the encrypted archive.

If Xiaomi already has a report for that day, **Try adding one sleep session
day** is a separate, experimental action. It writes only raw sessions with the
bridge's own source label, then checks the added sessions against the original
raw sessions and daily report. It does not send a daily-report update, impersonate
a Xiaomi wearable, or run as part of historical backfill. Xiaomi may reject or
hide an unregistered source. Keep backfill disabled for overlapping dates
until visibility and preservation of the phone's data are confirmed.

**Preview report merge (read only)** reads the existing day report and cloud
sessions, then compares both with the local Pixel sessions. It shows which
windows match, overlap, or could be appended without overlapping. If more
than one report exists, or the original windows cannot all be read, no
merged coverage is estimated. The preview only adds disjoint time windows
to its local projection; it never writes to Xiaomi or reads audio. Coverage
is the union of recorded time windows, not estimated time asleep.

This uses an unofficial China-region cloud protocol, based on
[HuaMi Health Bridge](https://github.com/Mori-17/huami-health-bridge). Xiaomi can
change the endpoint. The sleep path is separate from existing weight sync.
A standalone APK can use a separate app ID (-PsleepBridgeSideBySide=true) to
keep the original app and its data installed; login and Health Connect grants
are then independent.

The one-night daily-report replacement experiment remains disabled in the
shared app; its transport and safety checks use synthetic fixtures in host
tests. A daily report changing in the cloud is not proof that Mi Fitness will
change the original sleep source it prefers on the home screen.
