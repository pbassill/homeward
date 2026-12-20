# Homeward for Android

Read [`../docs/PROTOCOL.md`](../docs/PROTOCOL.md) and [`../docs/ARCHITECTURE.md`](../docs/ARCHITECTURE.md)
first. This file is for people working on the code.

## Build

You need JDK 21 and the Android SDK (platform 37.2). Set `ANDROID_HOME`, or put `sdk.dir` in `local.properties`.

    ./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:assembleDebugAndroidTest

- **Debug** builds are `testOnly`, so install them with `adb install -t`. A debug build that is Device Owner can be
  removed with `adb shell dpm remove-active-admin io.github.pbassill.homeward/.guard.AdminReceiver`. A release build
  cannot: use the recovery code. Debug builds also accept `http://localhost` as a relay.
- **Release** builds are shrunk but not obfuscated. They are unsigned unless `android/keystore.properties` exists, with
  `storeFile` (relative to `android/`), `storePassword`, `keyAlias` and `keyPassword`. Git ignores that file and
  keystores. Keep a copy somewhere safe: a phone only accepts updates signed with the same key.

### Dependencies

Gradle checks every library and build tool against `gradle/verification-metadata.xml`, and stops if one is not exactly the
file that we used. Google's own groups come only from Google's repository, and nothing else does. After changing a version,
record the new files, look at what changed, and commit it together with the version. Do it with an **empty**
`GRADLE_USER_HOME`: Gradle does not record some of the files that it already has, and a fresh computer then refuses them.

    export GRADLE_USER_HOME=$(mktemp -d)
    ./gradlew --write-verification-metadata sha256 :core:test :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease :app:lintDebug :app:assembleDebugAndroidTest
    ./gradlew --write-verification-metadata sha256 --init-script gradle/other-computers.init.gradle.kts :app:toolsForOtherComputers

The checksums say that the files have not changed since. They do not say that the files were good. Two things are not
covered: Robolectric fetches its copy of Android by itself, for tests only, and the Android SDK comes from its own installer.

## Modules and packages

`:core` is plain Kotlin: protocol, cryptography, policy clock, DNS, website lists and grid references. Its tests run
every case in `../testdata/vectors.json`, and fail if the file is missing.

| Package in `:app` | What | Who |
| - | - | - |
| `contract` | Interfaces that packages share | foundation |
| `store`, `link`, `pairing`, `ui` | Storage, relay, pairing, navigation and shared components | foundation |
| `guard` | Device Owner, VPN, websites | guard team |
| `sos`, `location`, `child` | SOS, location, the child's screens | child team |
| `parent`, `alert` | The parents' screens, the siren | parent team |

Feature packages use `contract/`, `core` and the shared parts of `ui/`, never each other.

## Plugging a feature in

You should not need to edit a file that belongs to someone else. Each team owns:

| | Guard | Child | Parent |
| - | - | - | - |
| Registration | `guard/GuardFeature.kt` | `child/ChildFeature.kt` | `parent/ParentFeature.kt` |
| Text | `values/strings_guard.xml` | `values/strings_child.xml` | `values/strings_parent.xml` |
| Manifest | the marked `guard` blocks | the marked `sos, location, child` blocks | the marked `parent, alert` blocks |
| Notification ids | `Notices.GUARD` | `Notices.CHILD` | `Notices.PARENT` |
| Store names | `guard-…` | `sos-…`, `location-…`, `child-…` | `parent-…`, `alert-…` |

Registration is an object that implements `Feature`:

```kotlin
object ParentFeature : Feature {
    override val screens = listOf(
        Screen("parent-home", R.string.parent_home, Placement.HOME, setOf(Role.PARENT), R.drawable.ic_home) { HomeScreen(it) },
        Screen("alert-detail", R.string.alert_title, Placement.DETAIL, setOf(Role.PARENT)) { AlertScreen(it.argument, it) },
    )

    override fun handlers(graph: Graph) = mapOf(PayloadType.SOS_START to PayloadHandler { /* sound the siren */ })
}
```

- `GuardFeature.create` returns the real `Guard`, and `ChildFeature.createLocation` the real `LocationControl`. Until then
  both return versions that do nothing and report exactly that.
- `onProcessStart` runs at every process start, perhaps before the first unlock. `onStart` runs after a boot or an
  update, and may start foreground services. After a reboot it runs twice, first with `BOOT_LOCKED` and then with `BOOT`.
  `onUnlocked` runs once.
- `notificationActions` adds buttons, such as the SOS, to the notification that is always showing.
- A screen gets the graph from `LocalGraph.current`; a service or receiver from `context.graph`.
- `MainActivity.intent(context, route, argument)` opens a screen from a notification.
- A component that must work before the first unlock needs `android:directBootAware="true"`.

## What `contract/` gives you

| Interface | Use it for | Worth knowing |
| - | - | - |
| `Link` | `send(payload, to)`, `awaitAccepted`, `checkRoundTrip`, state | Returns once saved, not once sent. `Queued.saved == false` means it is being sent but would not survive a restart |
| `PayloadHandler`, `Incoming` | Receiving | Already verified, permitted and decrypted. Return only when it is dealt with. If you throw, it comes again, so the same `id` can arrive twice |
| `MessageHistory` | Broadcasts and receipts | Saving and "delivered" receipts are automatic. Call `markSeen` when a message has been on screen |
| `AlertHistory` | SOS alerts on a parent phone | Already up to date when your handler runs. `startedAt == null` means the start has not arrived yet: treat it as real |
| `PeerStates` | Last status, place and check-in of each phone | The child team sends `status`; nothing sends it yet |
| `MediaUpload` | Recorded segments on a child phone | Delete the plain file once `submit` returns true. Save the next number with `SosState.update` **before** you record under it |
| `MediaDownload` | Recordings on a parent phone | `open` checks the child's signature. `recordings()` also lists those that no alert mentioned |
| `SosState` | Whether an SOS is active | Survives crashes, a full disk and damaged files. Check `active` in `onStart` and `onProcessStart`, and resume |
| `Guard`, `LocationControl` | Asking another team's package to act | |
| `Family`, `Pairing` | Who is in the family; joining and leaving | Names are null before the first unlock |
| `Stores` | Your own saved state | `DEVICE` is readable before the first unlock and is not encrypted by us: no messages or places there. `PRIVATE` is not `ready` until unlocked |
| `Problems` | What is wrong on this phone | Set it when something fails, clear it when it works again |
| `Clock` | Time | `elapsed()` for durations, `now()` for times of day |
| `DeviceOwnership` | Whether this phone is Device Owner | |

Things that are easy to get wrong:

- **Retries need no help.** During an active SOS the link never waits more than five seconds, on either role.
- **A new phone receives broadcasts up to 7 days old.** Show them, but compare `Incoming.receivedAt` with the time before
  you make a sound.
- **`Pairing.leave` does not release a child phone.** Call `Guard.release` first. Only offer it behind the recovery code.
- **Log only through `Logs`**, which takes fixed text. Never put a message, place, key, token or number in it.

## Tests

`contract/fakes` in the test sources has a fake of every interface, and `FakeGraph` puts them together:

```kotlin
val graph = FakeGraph(backgroundScope, Role.CHILD)
graph.link.accepting = false
```

`TestFamily` makes four paired phones with real keys, and `FakeRelay` is a small relay on a real socket. Robolectric runs
with `@Config(sdk = [36])`. It has no Android Keystore, so use `SoftwareVault`.

`FamilyTest` runs whole phones, each with the real app, and lets them talk. `RealRelayTest` does all of that again, and more,
against the relay itself. It starts and stops the program by itself, and is skipped unless it knows where to find it:

    (cd ../relay && go build -o /tmp/homeward-relay ./cmd/homeward-relay)
    HOMEWARD_RELAY_BIN=/tmp/homeward-relay ./gradlew :app:testDebugUnitTest --tests '*RealRelayTest'

None of these touches a phone. What only a phone can show is marked "unproven" in the architecture document.

### On an emulator

`app/src/androidTest` and `emulator/run.py` run the real app on plain Android: Keystore, Device Owner, VPN, camera,
microphone, full-screen alert. `../docs/DEVICE-TESTS.md` lists what that covers and what it cannot. **They have been
compiled, and never run**: the job `android-emulator` in `../.github/workflows/ci.yml` will be the first to run them.

Android lets an app under test do things from the background that it refuses otherwise. A test inside the app therefore
cannot show that an SOS records with the display off. So `run.py` starts the app as a person would, taps and holds the
button, kills the app, restarts the emulator, and watches from outside. It calls the tests marked `@OrderedStep` in
between, to pair, and to read as a parent what arrived. They make no sense alone, and an ordinary test run leaves them out.

`run.py` needs `adb`, the relay, and an emulator with a plain AOSP image (`system-images;android-36;default;x86_64`). The
commands are in the workflow. **Never use it on a phone**: it refuses anything that is not an emulator, because it deletes
Homeward's data, makes it Device Owner and changes the PIN.

`Outsider` is another app, as far as Android can tell. It is in Java because the build leaves out of the test app every
library that Homeward has, Kotlin's included. If you change a text on a button that `run.py` presses, change it there too.

## How the link works

1. `AppGraph` starts `LinkEngine` with the process, so an SOS goes out even if Android refuses the foreground service.
2. `LinkService` keeps the process alive and shows the notification. `Watchdog` is an alarm that every line from the
   relay puts off. If it goes off, it starts the service again and reconnects.
3. `Outbox` has two lanes with a connection each. The SOS lane sends the alert first, then the newest place.
4. `Dispatcher` applies PROTOCOL 4.3. Anything that cannot be read before the first unlock is saved sealed. If it came
   from a child it might be an SOS, so a parent's phone sounds the siren and asks to be unlocked.
5. `MediaUploader` keeps segments sealed on disk until the relay confirms them. If the relay already holds another
   recording under a number, the segment is sealed again under that number plus 1,000,000.

## Known limits

- `PublicSuffixes` is a short hand-made list, not the full Public Suffix List.
- Nobody has reviewed the website categories yet: every entry says `"reviewed": false`, and the app must say so.
- A phone follows the chain of rosters that the relay keeps. If the relay has lost part of it, as after a restore from an
  old backup, a phone that was off the whole time may have to be paired again. It then says so.
- Removing a phone does not change the family key, and a pairing code holds it. If a phone is lost while unlocked, or a
  code may have been photographed, start a new family and pair every phone again.
- A parent's phone that has restarted and is still locked cannot tell an SOS from an "I'm OK" or from a receipt for a
  message. It sounds the siren for all of them.
- What other browsers do with the website list is unknown, so they are suspended. An app that is not a browser but can
  show web pages is not.
