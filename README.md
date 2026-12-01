# SiteBlock for Android

A private, single-user Android app that blocks distracting apps and websites with one rule:
**easy to add blocks, slow to remove them.**

- **Strengthen instantly:** turning blocking on, adding an app or site, and resuming are one tap.
- **Weaken slowly:** turning blocking off, removing an item, or pausing the web filter needs a
  **5-minute wait → a 2-minute confirm window → your phone PIN** (no fingerprint). Miss the window
  and you start over. A reboot cancels a pending unlock. Blocking stays on.
- **Apps are blocked by ID,** so an app you block stays blocked if you uninstall and reinstall it,
  and you can block apps you don't have installed yet.
- **Websites are blocked in every app,** including links opened from Telegram, Chrome Custom
  Tabs and in-app browsers, by an on-phone DNS filter.

## How it works

| Piece | What it does |
| --- | --- |
| `:core` | Pure Kotlin, fully unit-tested: friction gate, block list, enforcement policy, settings-guard rules, DNS packet parsing and filtering. |
| Web filter (`FilterVpnService`) | A local VPN that only carries DNS lookups. Blocked names get "not found". Other traffic never enters it, so there's no speed cost. Also blocks known encrypted-DNS services so browsers can't skip it. |
| App blocker (`BlockerAccessibilityService`) | Sees which app comes to the front. If its ID is blocked, shows a full-screen block page with today's attempt count. While blocking is on, it also bounces you out of the settings screens that could switch SiteBlock off. |
| Device admin | Stops SiteBlock from being uninstalled while it's active. |
| Whitelist | Apps the web filter leaves alone, for apps the VPN breaks (WhatsApp calls stay stuck on "Connecting" inside it). WhatsApp and WhatsApp Business are on it by default. Adding an app goes through the gate; removing one is instant. App blocking still applies to whitelisted apps. |
| nell sync (`SyncRunner`) | Optional. Signs in to nell's Firebase with the phone's own login, uploads hourly usage totals and a heartbeat, and applies strengthen-only commands (see below). Nothing is counted, sent or applied until you sign in; signing out stops it and deletes usage not yet sent. |

## Build and install

Requires Android Studio (or JDK 17+ and the Android SDK) and a phone on Android 11+.

```sh
export ANDROID_HOME="$HOME/Library/Android/sdk"
./gradlew :core:test          # unit tests
./gradlew :app:assembleDebug  # builds app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then open SiteBlock and work through **Setup**. See [`docs/MANUAL_VERIFICATION.md`](docs/MANUAL_VERIFICATION.md).

## nell sync (optional)

Open **nell sync** on the home screen and sign in with the Firebase project id, the Web API key and the device password. Sign out there at any time.

- **What is sent:** package names and website hosts with seconds per UTC hour, and a heartbeat with the app version. Nothing else.
- **When usage is counted:** only while signed in. Signing in starts from zero (nothing from before the sign-in is ever sent). Signing out stops counting and deletes the hours not yet sent. Switching to another Firebase project starts the sync state afresh.
- **What nell can do:** add an app or site, turn blocking on, and run a focus window you approved once. A focus window adds to the block and ends by itself.
- **What nell can't do:** remove anything, pause anything, turn blocking off, or end a focus window early. Those keep the wait, the confirm window and the PIN. Ending a focus window early (**End early…**) goes through the same gate. Pausing the web filter during a window also goes through the gate.
- **Apps nell can't block:** system apps, home screen apps, SiteBlock itself, Settings, system UI and keyguard, `android`, and Google Play services. nell's command is acknowledged as `ignored` (inside a focus window, just that target is dropped). On many phones Chrome and YouTube come preinstalled as system apps, so block those by hand. Blocks you add yourself keep the normal rules.
- **How focus windows keep time:** the schedule comes from the server's clock (the query's read time, or the reply's `Date` header), never the phone's. Once listed, a window counts its own running time with the phone's elapsed-time clock (deep sleep included) and saves it every tick. It is over only when it has run its full length (12 hours at most) or you end it through the gate. Changing the phone's clock can't start it late, end it, pause it or shorten it. A restart pauses the count while the phone is off, so the window runs that much later; it never runs shorter.
- **Where things are stored (app storage):** `sync-config.json`, `sync-state.json`, `usage.json`; focus windows inside `blocklist.json`; the refresh token, encrypted with an Android Keystore key, in `sync-token.bin`. The password is never stored.
- **Cadence:** commands every 5 minutes; heartbeat and usage every 15 minutes.

## Known limits

- **Safe Mode** turns off all third-party apps, SiteBlock included. A future "Device Owner" mode would close this.
- Telegram **link previews** (text shown inside the chat) come from Telegram's servers, so the
  filter can't stop them. Blocking `twimg.com` stops X images and video in them.
- The settings lock reads on-screen text in English. With the phone set to another language it
  may not recognise SiteBlock's App info page.
- The web filter covers DNS lookups that use the phone's normal DNS (every app that doesn't
  hard-code its own DNS server). An app that sends DNS straight to a fixed server it chose itself
  can skip it.
- A whitelisted app's own DNS lookups aren't filtered, so blocked sites can load inside it
  (for example, link previews in WhatsApp). Links it opens in your browser are still filtered.
- Only one VPN can run at a time. Pause the web filter (behind the gate) to use another VPN.
- nell sync site totals come from the address bar of the listed browsers only (Chrome, Chrome Beta, Brave, Edge, Vivaldi, Samsung Internet, Firefox, Opera). In-app browsers count as app time.
