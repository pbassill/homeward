# Homeward architecture

Read `PROTOCOL.md` first. This file records what the app does on the phone, why, and which package
owns what. "Unproven" marks behaviour concluded from source code and not yet seen on a real phone;
`DEVICE-TESTS.md` lists how to prove each one.

## 1. Shape

- One Android app, `io.github.pbassill.homeward`. Its role, parent or child, is fixed at pairing.
- `android/core`: plain Kotlin, no Android imports. Protocol, crypto, policy clock, DNS, grid
  references, web lists. Tested on the JVM against `testdata/vectors.json`.
- `android/app`: the Android parts. Jetpack Compose UI. Manual dependency wiring (`AppGraph`).
- `relay/`: the Go relay, standard library only.
- No Google Play services, analytics, ads or crash reporting.

Build: JDK 21 toolchain with JVM target 17, AGP 9.4.1, Gradle 9.8.1, Kotlin 2.5.0, compileSdk 37.2,
targetSdk 36, minSdk 36. targetSdk 36 is deliberate for v1: 37 adds local-network and background-audio
rules that need their own testing.

## 2. Safety rules (do not break these)

1. Only the child's own action starts the microphone or camera. No message, parent screen or intent
   from another app can. `SosService` is not exported and is reached only from `SosActivity`, or
   to resume an SOS that was already active when the process died.
2. An SOS must get out even when something else fails. Location, audio, video and alerting are
   independent: any one may fail without stopping the others. The alert goes first, without waiting
   for a location fix, camera or microphone.
3. Homeward's own traffic is never blocked by its own internet rules.
4. We do not hide or fight Android's privacy indicators. The README states when they show.
5. The child phone always shows that Homeward is managing it. This is not a covert tracker.
6. Calls and SMS are never restricted.
7. Never place a test call to 999, in code, tests or instructions.
8. Parents must be able to remove everything, offline, with a recovery code.
9. The UI says what is true: "not confirmed" is shown when a protection could not be checked.
10. Never log message text, coordinates, keys, tokens or phone numbers.

## 3. Child phone: control (`guard/`)

The app is **Device Owner**, set once over USB after a factory reset:
`adb shell dpm set-device-owner io.github.pbassill.homeward/.guard.AdminReceiver`.
A child role cannot be completed without it.

**On set-up, and re-checked at every boot, app update and policy change**

1. Require `isDeviceOwnerApp` and `canAdminGrantSensorsPermissions`.
2. Grant itself fine, coarse and background location, camera, microphone, notifications, `SEND_SMS`.
   Check each result.
3. `setLocationEnabled(true)`, `setUninstallBlocked`, `setUserControlDisabledPackages`.
4. Restrictions: `DISALLOW_CAMERA_TOGGLE`, `MICROPHONE_TOGGLE`, `CONFIG_LOCATION`, `CONFIG_VPN`,
   `CONFIG_PRIVATE_DNS`, `CONFIG_TETHERING`, `AIRPLANE_MODE`, `SAFE_BOOT`, `FACTORY_RESET`,
   `ADD_USER`, `USER_SWITCH`, `CONFIG_DATE_TIME`, `INSTALL_UNKNOWN_SOURCES` (and `_GLOBALLY`),
   `AMBIENT_DISPLAY`. `INSTALL_APPS` is on except during a parent-opened install window.
   **Never** `SHARE_LOCATION`, `OUTGOING_CALLS`, `SMS`, or `setCameraDisabled`.
5. `DISALLOW_DEBUGGING_FEATURES` is a separate, final "Lock down" step, because it turns USB
   debugging off. Offer it only once the recovery code is saved. The code undoes it, and then also allows
   installs for a fixed 30 minutes, so that a computer can update the app.
6. `setDeviceOwnerLockScreenInfo` says on the lock screen that the phone is managed. A notification channel
   that somebody has switched off is reported as `MANAGED_NOTICE_HIDDEN`.

Everything that fails becomes a `StatusProblem` the parents see. Nothing fails silently. Two warnings go away
when somebody on the phone says so: no recovery code, and an unchecked browser. A child could do that, so the
parents' phones show a notification when it happens.

The rules stay in force if the phone loses its family, and the first screen then offers the release. Once released,
the phone sends its place only during an SOS.

**Internet schedule and DNS filter** (`HomewardVpnService`, type `systemExempted`)

- Always-on VPN in our own app. In both modes two apps are left out with `addDisallowedApplication`: our own, and
  `app.grapheneos.networklocation`, which finds the phone by the Wi-Fi around it. Without the second an SOS
  indoors would have no place while the internet is off. It asks one server and shows no pages. If it is not
  installed under that name, it is left out of the list, and only GPS is left (**unproven**).
  Satellite prediction data is fetched by the system itself, which is **not** let round the block: it is good for
  days, and is fetched whenever the internet is on.
- **FILTER** (internet on): route only the virtual DNS address, and both address families allowed.
  `lockdown = false`. Other traffic falls through to the normal network. DNS goes to a family
  resolver over HTTPS from our own UID.
- **BLOCK** (internet off): routes `0.0.0.0/0` and `::/0`, drop everything, refuse DNS at once, then
  `setAlwaysOnVpnPackage(admin, own, lockdown = true, ...)`, naming only network location as an exception.
  Lockdown is kept by the system, so the block **survives a crash or reboot of our app**.
- Order: entering BLOCK, establish the tunnel and then lock down. Leaving, lift lockdown and then
  establish FILTER. Never `allowBypass()`.
- **Do not combine a DNS-only tunnel with `lockdown = true`.** It cuts off every app.
- In FILTER mode a crash means DNS is unfiltered until the system restarts us. The website allow-list
  below does not depend on the VPN.
- Policy time is evaluated by `core` (`PolicyClock`), which also returns the next change. Re-evaluate on
  an exact alarm for it, on boot, time or zone change, policy arrival, and VPN start.

**Websites**

- The child's browser is Vanadium, the GrapheneOS browser, under managed policy through
  `setApplicationRestrictions("app.vanadium.browser", ...)`: `URLBlocklist = ["*"]`, `URLAllowlist` =
  the allowed hosts, incognito off, SafeSearch and YouTube strict, DNS-over-HTTPS off.
  `URLBlocklist` and `URLAllowlist` refresh live; incognito needs a browser restart.
- The allow-list is capped at 1,000 entries. `core` refuses more and reports it.
- **Unproven**: GrapheneOS does not document that Vanadium honours these policies. Set-up therefore
  makes a parent open `chrome://policy` and a blocked site, and confirm. Until then, and again after every
  update of Vanadium, the status is `WEB_FILTER_UNCONFIRMED` on both parent phones.
- Any other installed app that opens every website is a browser nobody has checked. It is given the same
  lists, suspended with `setPackagesSuspended`, and reported as `OTHER_BROWSER_INSTALLED`.
- `strictDns`, off by default, applies the allow-list to DNS for the whole phone. It is the fallback if
  Vanadium ever stops honouring the policy. It also breaks pages that load content from other hosts. The hosts
  that GrapheneOS uses for location, satellite data and time are always looked up while the internet is on.
- Apps that embed web pages get the same two lists under the `com.android.browser:` prefix.
- **Never build a browser into this app.** Our own UID is exempt from the VPN, so it would bypass both
  the schedule and the filter.
- Categories are a reviewed JSON file in `core`, with the reviewer, date and reason per entry.
  "Reviewed" must be true: entries nobody has opened are marked `"reviewed": false` and the app says so.

**Release**: with the recovery code, offline, undo everything in reverse order, then
`clearDeviceOwnerApp`. The code is made on the child phone, shown once for a parent to write down, and
stored only as a slow salted hash. Wrong guesses are delayed, and the delay survives a reboot.

## 4. Child phone: SOS (`sos/`)

Ways in: the large button in the app, a home-screen widget, a Quick Settings tile and the action on the
ongoing notification. All open `SosActivity`, which shows over the lock screen. **Press and hold for
1.5 seconds** starts it. Because the activity is visible, Android allows the camera and microphone.

Order in `SosService` (types `camera|microphone|location`):

1. `startForeground` at once, silent, neutral text ("Homeward is running"). If refused, retry with
   microphone and location, then location only.
2. Save "SOS active" to device-protected storage. Take a partial wake lock.
3. Queue `sos.start` with the last known location, or none.
4. `lockNow()` turns the display off. Do not wait for the camera. No sound, vibration or toast.
5. Location from fused and GPS every 1-2 seconds; send at most one every 3 seconds.
6. Audio: `AudioRecord` to AAC in 10-second files, continuous and independent of video.
7. Video: CameraX `VideoCapture` only, no preview, HD falling back to SD, back camera, 10-second
   segments. Never `android.hardware.Camera` or `VideoSource.CAMERA`: they play a recording sound.
8. Encrypt each segment to the parents before it is kept, upload it, delete it once accepted. Plain
   media is never left on disk after a segment closes. If storage runs low, the oldest video goes first. Old
   sound goes only for newer sound, never for video, and nothing is deleted unless that makes enough room. The
   alert and the location are never dropped. If the relay has no room for video, sound goes on alone and
   video is tried again every five minutes.

If the relay has not accepted `sos.start` within 20 seconds and parents have set numbers, send a text
message with the location to each. Say in the parent UI that a text is not encrypted.

Camera lost: retry with back-off while audio continues. Heat or low battery: drop video, then audio.
Process killed: `START_STICKY` and the saved state resume it. Recording then waits up to five seconds for the
foreground service to get its types, because Android refuses the camera and the microphone before that.

The child's screen looks normal during an SOS. It always has an "I'm OK" check-in button; during an SOS
this sends `sos.safe`. Only a parent ends a real SOS. **Holding the button again** more than 30 seconds after the
last time starts a new SOS in place of the old one, so that parents who have answered are called again (PROTOCOL 6).

A **drill** uses the same parts, marked as a drill on the parents' phones, so the family can practise. It differs in
three ways: the child's phone shows that practice is running and can stop it, it ends by itself after five minutes, and
it does not go on after a restart. A real SOS always replaces it.

`lockNow()` plays the screen locking sound if that is on. An app cannot switch it off without changing the
ringer volume, which might stay changed after a crash and hide a parent's call. So it is a setting to make by hand.

## 5. Location (`location/`, child)

`LocationManager` only. Idle: balanced accuracy, every 10-15 minutes or 100 m. While a parent is
watching: high accuracy every 5-10 seconds, on a lease of 2 minutes that the parent's open map renews.
Every fix carries accuracy, age and battery. Requests to watch that are old, or no newer than the last from that
parent, are ignored, so a saved copy of one cannot make a phone show where it is.

## 6. Link (`link/`, both)

- `LinkService`, type `specialUse`, holds the relay stream. Started at boot and after an update.
- Watchdog: an exact alarm a minute after the next ping is due. Nothing heard means reconnect. Reconnect
  at once when a network appears; otherwise back off from 5 seconds to 2 minutes with jitter. During an
  SOS, never wait more than 5 seconds.
- **Outbox**: outgoing envelopes are sealed, signed and saved before the first attempt, and retried until
  accepted. SOS goes ahead of everything else.
- Incoming: check as in PROTOCOL 4.3, save, then advance the cursor.
- Doze exemption on all phones, through `adb shell dumpsys deviceidle whitelist +<package>` or the prompt.
- Certificate validation is the platform's. `http` is refused outside debug builds.

**Rules the relay relies on** (PROTOCOL 8.3-8.6; each prevents a lost SOS)

- A child's envelope ciphertext is at most 4 KiB.
- Save the next media `seq` **before** sealing the segment, and carry on from it after a restart. Never reuse
  one. The relay answers `409 segment_conflict` to a different recording under a used number.
- Retry SOS envelopes and media after a network failure, 401 (log in again), 408, 429 and every 5xx,
  including 507. Delete the phone's copy only on 200 or 201 for media, or 202 for envelopes. Never treat
  an unexpected status as "done".
- Adopt the cursor of each stored envelope even if it is lower than the last; never the 0 of a `live` one.
- A phone follows the chain of signed rosters (`GET /v1/rosters`), and checks each against the one before. A parent
  whose roster is newer than the relay's, or whose last change got no answer, sends it again.
- When a parent joins or leaves, each parent's phone sends the rules, and the ends of the last 30 days' SOSes, again in
  its own name (PROTOCOL 4.1).
- Parents need a "Stored recordings" screen (`GET /media`, `DELETE /media/{sosId}`, `DELETE /media?device=`). Show
  the list before deleting by phone: it also removes that phone's genuine recordings.
- A newly paired phone receives broadcasts up to 7 days old: show them, but do not sound an alert.

## 7. Storage and reboot

| Where | What |
| - | - |
| Android Keystore | Device signing key, storage-wrapping key. Not exportable, usable before first unlock |
| Device-protected | Relay URL, ids, parents' public key, roster, policy, outbox, SOS state |
| Credential-protected, wrapped | Family key, parents' private key (parent phones), message and alert history |

So a child phone can raise an SOS after a reboot before anyone enters the PIN (**unproven**). It cannot
read broadcasts until the first unlock. Backups are disabled.

A parent's phone cannot read an SOS before its first unlock either. It knows who sent each sealed envelope, so for
anything that a child's phone puts in the queue it sounds the siren and asks, over the lock screen, to be unlocked.
That may be an "I'm OK" or a receipt: a false alarm is the better mistake. A child's phone shows only a quiet notice,
and none during an SOS.

## 8. Parent phone (`parent/`, `alert/`)

- **Home**: each child's state, last heard from, battery, internet on or off and until when, problems.
- **Messages**: to everyone or just the children, quick phrases, and delivered / seen per phone.
- **Internet**: weekly schedules; "Off until..."; "On until..."; per child or both; website categories,
  extra sites, install window. Edits by two parents: the higher version wins and the loser is told, on the home
  screen and by a notification. Rules that a child's phone has and this phone has not seen cannot be edited, unless
  the parent chooses to go on without them.
- **Family**: showing a pairing code, removing a phone and leaving ask for the phone's PIN. Every phone that joins or
  leaves is shown on each parent's phone until somebody has seen it. A child's phone says so when a parent is added.
- **Map**: MapLibre with OpenFreeMap tiles. Accuracy circle and age of fix always shown. If tiles fail, the
  text location still shows. The tile server learns roughly which area is viewed; the README says so.
- **SOS alert**: alarm-stream siren, full-screen over the lock screen, through Do Not Disturb when
  permitted, until acknowledged. Shows the live map, location, recordings as they arrive, and whether the other
  parent has seen it. Android silences the recording during a phone call, so then the picture goes on by itself.
- **999**: `ACTION_DIAL tel:999`. Android does not let an ordinary app place an emergency call, so the parent
  presses call once more. The button says "Open dialler: 999". Beside it, a short script, because the
  operator will otherwise assume the caller's own location: the child is **not with the caller**, and where the child is.
- **Location text** in two tabs, because the what3words licence forbids showing its words alongside
  coordinates: (a) OS grid reference, latitude/longitude, accuracy, age; (b) what3words.
- **what3words**: live words need a parent's own paid API key, entered in settings, stored wrapped. Only a
  parent phone calls it. Without a key, a button opens what3words' site at the location. The app says that
  this shares the location with what3words.
- **Health check**: permissions, Doze exemption, Do Not Disturb access, full-screen alerts, relay round trip.

## 9. Package ownership

`core/**` and `app/{contract,store,link,pairing,ui}` foundation · `app/guard` control · `app/{sos,location,child}`
child · `app/{parent,alert}` parent. Packages meet only through interfaces in `contract/`.
