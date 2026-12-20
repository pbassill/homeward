# Permissions

Every permission in Homeward's merged manifest, and why it is there. `ManifestTest` fails if this list and the
manifest differ. One app serves both roles, so each phone declares them all, but uses only those for its role.

"Granted by" says how the app gets it: **install** means Android gives it without asking, **Device Owner** means
Homeward gives it to itself on a child's phone, and **parent** means that somebody is asked.

| Permission | Used on | Granted by | Why |
| - | - | - | - |
| `android.permission.INTERNET` | both | install | To reach the family's relay. On a parent's phone also the map tiles, and what3words if it is set up. On a child's phone also the family DNS resolver |
| `android.permission.ACCESS_NETWORK_STATE` | both | install | To reconnect as soon as a network appears, and to tell a broken resolver from a phone with no signal |
| `android.permission.FOREGROUND_SERVICE` | both | install | Every service below needs it |
| `android.permission.FOREGROUND_SERVICE_SPECIAL_USE` | both | install | `LinkService` holds the connection to the relay. GrapheneOS phones have no push service to do it for us |
| `android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED` | child | install | `HomewardVpnService` enforces the internet times. Android allows this type to a VPN |
| `android.permission.FOREGROUND_SERVICE_CAMERA` | child | install | `SosService` records video with the display off, only during an SOS |
| `android.permission.FOREGROUND_SERVICE_MICROPHONE` | child | install | `SosService` records sound with the display off, only during an SOS |
| `android.permission.FOREGROUND_SERVICE_LOCATION` | child | install | `SosService` follows the child with the display off, only during an SOS |
| `android.permission.POST_NOTIFICATIONS` | both | Device Owner, parent | Alerts, messages, and the notice that Homeward is running |
| `android.permission.RECEIVE_BOOT_COMPLETED` | both | install | To reconnect, put the rules back and go on with an SOS after a restart |
| `android.permission.USE_EXACT_ALARM` | both | install | To notice a dead connection while the phone sleeps, and to switch the internet at the right minute |
| `android.permission.WAKE_LOCK` | both | install | To finish handling a message, a change of rules, a siren or an SOS before the phone sleeps again |
| `android.permission.CAMERA` | both | Device Owner, parent | To scan the pairing code, and to record video during an SOS |
| `android.permission.USE_BIOMETRIC` | parent | install | Android's question for the phone's PIN, before a phone is added or removed, belongs to this permission. Homeward asks for the PIN only, never for a fingerprint |
| `android.permission.RECORD_AUDIO` | child | Device Owner | To record sound during an SOS. Nothing else uses it, and no message can start it |
| `android.permission.ACCESS_FINE_LOCATION` | child | Device Owner | To show parents where the child is |
| `android.permission.ACCESS_COARSE_LOCATION` | child | Device Owner | Android demands it beside the precise one |
| `android.permission.ACCESS_BACKGROUND_LOCATION` | child | Device Owner | The app is seldom open on a child's phone when a parent looks at the map |
| `android.permission.SEND_SMS` | child | Device Owner | To text the parents' numbers when an SOS cannot reach the relay |
| `android.permission.USE_FULL_SCREEN_INTENT` | parent | install, parent | To show an SOS over the lock screen. Android may ask a parent to allow it in the settings |
| `android.permission.ACCESS_NOTIFICATION_POLICY` | parent | install, parent | To ask for leave to sound an SOS through Do Not Disturb. The parent gives that leave in the settings |
| `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` | parent | install | To open the question that keeps Android from putting the link to sleep |
| `android.permission.VIBRATE` | parent | install | The siren vibrates too |
| `io.github.pbassill.homeward.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | both | install | Made and held by this app alone. An AndroidX library uses it to keep other apps out |

## Left out on purpose

- **`CALL_PHONE`.** A parent's phone opens the dialler at 999, and the parent presses call.
- **`READ_SMS`, `RECEIVE_SMS`, contacts, call log.** Homeward never reads a child's texts or calls.
- **`SYSTEM_ALERT_WINDOW`, accessibility services, usage access.** Homeward does not watch other apps.
- **`QUERY_ALL_PACKAGES`.** The manifest names only the browser and apps with a launcher icon, which need the
  website list.
- **`ACCESS_WIFI_STATE`.** The map library asks for it and does not use it, so the manifest takes it out.

## Held through Android roles, not through permissions

- **Device Owner** (child) gives the locks and the always-on VPN described in `ARCHITECTURE.md`, section 3.
- `BIND_DEVICE_ADMIN`, `BIND_VPN_SERVICE` and `BIND_QUICK_SETTINGS_TILE` protect three parts of the app that
  Android itself must be able to start. Only Android holds them.
