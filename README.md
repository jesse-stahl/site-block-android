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
- **When usage is counted:** only while signed in. Signing in starts from zero (nothing from before the sign-in is ever sent). Use is filed under the hour the phone's clock shows, so a clock set back still counts. Signing out stops counting and deletes the hours not yet sent. Switching to another Firebase project starts that project's sync state once the first sign-in to it succeeds, and that sign-in starts a fresh usage ledger: hours not yet sent are deleted, not sent to the new project. Each project keeps its own handled commands, so switching back replays nothing.
- **What nell can do:** add an app or site, turn blocking on, and run a focus window you approved once. A focus window adds to the block and ends by itself.
- **What nell can't do:** remove anything, pause anything, turn blocking off, or end a focus window early. Those keep the wait, the confirm window and the PIN. Ending a focus window early (**End early…**) goes through the same gate. Pausing the web filter during a window also goes through the gate.
- **A command applies once:** a command is marked handled, and saved, as soon as it is applied, before its ack goes out. An ack that fails is queued and retried on every pass (a `403` or `409` means it is already there). Before applying anything the phone reads its own acks (`devices/android/acks/{id}`; the rules let it) and skips the ones it already acked, so even a lost or unreadable `sync-state.json` replays nothing. With no sync history at all (first sync, or the state was lost), a block or "blocking on" older than 7 days is acked `ignored`. A focus window you ended early through the gate is remembered (the last 200, in `blocklist.json`) and never added again. So nothing you removed, turned off or ended through the gate comes back from an old command.
- **Apps nell can't block:** system apps, home screen apps, keyboards (every enabled one and the default), the default SMS and phone apps, apps that aren't installed, SiteBlock itself, Settings, system UI and keyguard, the credential and biometric prompts (`com.android.keychain`, `com.android.credentialmanager`, Samsung's biometric prompt and other OEM face-unlock apps), `android`, and Google Play services. SiteBlock holds `QUERY_ALL_PACKAGES` (it's a private, sideloaded app), so it sees every package when it checks for a system app; a package it still can't find is refused. nell's command is acknowledged as `ignored` (inside a focus window, just that target is dropped). On many phones Chrome and YouTube come preinstalled as system apps, so block those by hand. Blocks you add yourself keep the normal rules.
- **Sites nell can't block:** the ones the sync, Google Play services and Android's connectivity check need: `googleapis.com`, `google.com`, `gstatic.com`, `googleusercontent.com`, `firebaseio.com`, `firebaseapp.com`, the Firebase Auth and Firestore hosts, `connectivitycheck.gstatic.com`, `connectivitycheck.android.com`, `clients1.google.com`, `clients3.google.com`, `android.googleapis.com`, `play.googleapis.com`, `mtalk.google.com`, `android.clients.google.com` and `play.google.com`, and any parent of them (`android.com`, say). nell's block is acknowledged as `ignored`; other subdomains (`news.google.com`) are fine. Blocks you add yourself keep the normal rules. SiteBlock's own traffic also bypasses the web filter (the VPN leaves the app out), so even a site you block by hand can't cut off the sync: SiteBlock shows no web pages, so this opens no way round the filter.
- **How focus windows keep time:** the schedule comes from the server's clock (the query's read time, or the reply's `Date` header), never the phone's. A window may start at most 7 days ahead; nell's command for one farther out is `ignored`. Once listed, a window counts its own running time with the phone's elapsed-time clock (deep sleep included). It saves that time at most once a minute, on every change, and when Android announces a shutdown or reboot. It is over only when it has run its full length (12 hours at most) or you end it through the gate. Changing the phone's clock can't start it late, end it, pause it or shorten it. Each sync re-anchors listed windows against the server's clock: a window that hasn't started yet starts no later than nell's start (time the phone was off before it would otherwise push it later), a window never gets shorter, and it never ends before nell's end.
- **What a restart or power loss costs:** the count pauses while the phone is off, so a running window runs that much later. Before a window starts, the next sync pulls its start back to nell's start time. A clean shutdown or reboot loses nothing else. A hard power loss (battery dead or pulled, a crash reboot) also loses the time since the last save: up to a minute while the phone was awake, or the whole time it was asleep, since nothing saves while it sleeps. That time isn't counted either, so the window runs later by it. It never runs shorter.
- **Where things are stored (app storage):** `sync-config.json`, `sync-state.json`, `usage.json`; focus windows inside `blocklist.json`; the refresh token, encrypted with an Android Keystore key, in `sync-token.bin`. The password is never stored.
- **Cadence:** commands and the heartbeat every 5 minutes; usage every 15 minutes (at once if the phone's clock now reads before the last upload). A failed usage upload shows as the sync error but never stops commands, and it is retried on the next pass.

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
