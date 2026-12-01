# Manual verification (on the phone)

These need a real phone. Run them on the Samsung Galaxy after every significant change.

## 0. Install

1. Enable Developer options and USB debugging on the phone and plug it in.
2. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
3. If Android shows "Restricted setting" when you turn on Accessibility, open
   Settings → Apps → SiteBlock → ⋮ → **Allow restricted settings**, then try again.

## 1. Setup

Open SiteBlock → Setup. Every row should reach ✓ (step 8 has no check):
screen lock, Accessibility, VPN permission, Device admin, battery, notifications, Private DNS.
For Samsung, also add SiteBlock to Settings → Battery → Background usage limits → **Never auto sleeping apps**.
Turn on **Always-on VPN** for SiteBlock and leave "Block connections without VPN" **off**.

## 2. Core checks

| # | Do this | Expect |
| --- | --- | --- |
| 2.1 | Add **X** from Common, turn blocking ON | Status says "Blocking is ON" with no warnings |
| 2.2 | Open the X app | Block page: "X (Twitter) is blocked · You tried to open it once today" |
| 2.3 | In Telegram, tap an x.com link | Page fails to load ("site can't be reached") |
| 2.4 | Open x.com and twitter.com in Chrome | Both fail to load |
| 2.5 | Uninstall X, reinstall it from Play, open it | Block page appears on first launch |
| 2.6 | Add an app you don't have by ID (e.g. `com.reddit.frontpage`), install it, open it | Block page |
| 2.7 | Tap "Turn blocking OFF…" | 5:00 countdown; Confirm is disabled |
| 2.8 | Wait 5 min, tap Confirm with PIN | PIN prompt only, no fingerprint option. Correct PIN turns blocking off |
| 2.9 | Start a turn-off, wait past the 2-min window | Pending card disappears; you must start over |
| 2.10 | Start a turn-off, reboot | After reboot: still blocking, nothing pending |
| 2.11 | Remove an item | Same wait → confirm → PIN gate, even while blocking is off |

## 3. Settings guard (blocking ON)

Each should send you to the home screen with a "SiteBlock locks this screen" toast:
- Settings → Apps → SiteBlock (App info: Force stop / Uninstall)
- Long-press SiteBlock's icon → Uninstall
- Settings → Accessibility → Installed apps
- Settings → Security → Device admin apps
- Settings → Connections → More connection settings (shows VPN and Private DNS)

Should NOT bounce: Settings → Apps (the full list), Display, Sound, Wi-Fi.

If a screen that should bounce doesn't, run `adb shell dumpsys window | grep mCurrentFocus` while it's open.
The package shown must be in `GuardRules.guardedPackages` (Samsung uses `com.android.settings` and
`com.samsung.accessibility`). If it's a different package, add it there.

## 4. Web filter pause

| # | Do this | Expect |
| --- | --- | --- |
| 4.1 | Pause web filter → 15 minutes → gate | Sites load; apps stay blocked; the VPN key icon goes away |
| 4.2 | Wait 15 min (or tap Resume now) | Sites blocked again |
| 4.3 | Pause 1 day, then reboot | After reboot the filter is back on (a reboot ends a timed pause) |
| 4.4 | Pause "until I turn it back on", reboot | Still paused after reboot |
| 4.5 | During a pause, open VPN settings | Not bounced (so you can use another VPN) |

## 4b. Whitelist

| # | Do this | Expect |
| --- | --- | --- |
| 4b.1 | Web filter on, WhatsApp whitelisted (default): make a WhatsApp video call | Call connects |
| 4b.2 | Whitelist → Remove WhatsApp | Removed at once, no gate; WhatsApp calls stay on "Connecting" again |
| 4b.3 | Whitelist → pick an app → Whitelist… | Back on Home with a pending card; it needs the full wait + PIN, even with blocking off |
| 4b.4 | Confirm with PIN | App appears on the whitelist; `adb shell dumpsys connectivity` shows its uid outside the VPN's `Uids` ranges |
| 4b.5 | Whitelist Chrome, open a blocked site in Chrome | Site loads (whitelisted apps skip the filter); remove Chrome again |

## 5. Failure states

| # | Do this | Expect |
| --- | --- | --- |
| 5.1 | Set Private DNS to a provider hostname (blocking off), turn blocking on | Warning: "Private DNS is set to a specific provider…" |
| 5.2 | Turn on another VPN app while the filter runs (blocking off first, then on) | "Web filter stopped" notification; status shows the gap |
| 5.3 | Turn Accessibility off (blocking off) then turn blocking on | Status warns that app blocking is off |

## 5b. nell sync

| # | Do this | Expect |
| --- | --- | --- |
| 5b.1 | nell sync → enter project id, Web API key, device password → Sign in | Status shows "Last synced" |
| 5b.2 | Browse in Chrome for a few minutes; after 15 minutes check the Firebase console | `devices/android/usage/<hour>` holds only `hour`, `apps`, `domains`, `submittedAt` |
| 5b.3 | Have nell block a site and an app | Both appear within 5 minutes; the acks say `applied` |
| 5b.4 | Have nell start a 15-minute focus window with blocking off | The site and app are blocked and the settings guard is on; both end by themselves |
| 5b.5 | During a window, tap "End early…" | Needs the full wait and PIN |
| 5b.6 | During a window, move the phone's clock forward 5 hours, restart the phone, then set the clock back a day | The window stays on through all of it and ends only after its full length (plus the time the phone was off) |
| 5b.6a | Set the phone's clock 5 hours fast, then have nell start a 1-hour window | It's applied and runs the full hour |
| 5b.6b | Have nell start a focus window with blocking off, then tap **Pause web filter…** | The pause goes through the wait and PIN |
| 5b.6c | Have nell block `com.android.settings`, `com.google.android.gms`, `com.android.keychain` or the launcher | Nothing is added; the ack says `ignored` |
| 5b.6d | Have nell block `googleapis.com`, then `google.com` | Nothing is added; both acks say `ignored`; sync keeps working |
| 5b.6e | Block `googleapis.com` by hand with blocking on, then tap Sync now | Sync still works (SiteBlock bypasses its own filter); Chrome can't reach `googleapis.com` |
| 5b.6f | During a window, power off from the power menu, wait 10 minutes, power on | The window resumes where it was at power-off and runs 10 minutes later than planned |
| 5b.6g | Set the phone's clock back a day, browse for a minute, wait for a sync | The heartbeat (`lastSeenAt`) updates and the usage hour appears |
| 5b.6h | Have nell start a window 2 hours ahead; power off the phone right after it arrives and power on at the planned start | Within 5 minutes of the next sync the window is on, and it ends at about nell's end time, never earlier |
| 5b.6i | Turn on airplane mode right after nell sends a focus window (so the ack fails), end it early through the gate, turn airplane mode off, tap Sync now | The window stays ended; its ack then shows `applied` |
| 5b.6j | Have nell block a site, remove it through the gate, then sign in to another Firebase project and back | The site doesn't come back |
| 5b.6k | Remove a site nell blocked through the gate, then delete `sync-state.json` (`adb shell run-as today.siteblock.android rm files/sync-state.json`) and tap Sync now | The site doesn't come back |
| 5b.7 | Delete a command in the Firebase console | Nothing changes on the phone |
| 5b.8 | Sign out | `sync-token.bin` is gone (`adb shell run-as today.siteblock.android ls files`) and `usage.json` holds no hours |
| 5b.9 | Browse while signed out, then sign in and sync | No usage document for the time before the sign-in |

## 6. Speed

Run fast.com with blocking off, then on. Download speed should be the same. Browsing should feel the same.

## Known gap

Safe Mode disables SiteBlock. This is accepted for v1.
