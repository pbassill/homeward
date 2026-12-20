# Homeward protocol, version 1

This document is the contract between the Android app (`android/`) and the relay (`relay/`).
If code and this document disagree, one of them has a bug. Both sides test against the shared
vectors in `testdata/vectors.json`.

## 1. Goals and trust model

- Phones have no push service, so they hold a long-lived HTTPS stream to a relay the family runs.
- **The relay is not trusted with content.** It sees who sent something, to which group, when, and
  how big it was. It never sees message text, locations, policies, audio or video.
- The relay can drop or delay traffic. It cannot forge, alter or read it.
- **Child phones cannot read each other's data.** Anything a child phone sends is sealed to the
  parents' public key. A lost child phone does not expose past locations or recordings.
- **No message exists that turns on a child's microphone or camera.** Only the child's own SOS does.
  This is a design rule: do not add such a message. A receiver MUST ignore unknown payload types.

## 2. Encoding rules

- Binary values in JSON are base64url **without padding** (`b64u`).
  Each value has exactly one spelling: unused trailing bits are zero, and there are no line breaks.
  Reject anything else. Some decoders accept both silently.
- Times are integer Unix milliseconds, UTC.
- IDs are 16 random bytes as `b64u` (22 characters), matching `^[A-Za-z0-9_-]{22}$`.
- Public keys are the 65-byte uncompressed P-256 point (`0x04 || X || Y`) as `b64u`.
- Signatures are ECDSA P-256 with SHA-256, ASN.1 DER, as `b64u`.
- Text to be signed is UTF-8, fields joined by a single `\n` (0x0A), with no trailing newline.
  No field may contain `\n`; a verifier MUST reject one that does.
- JSON parsers MUST ignore unknown object members.

## 3. Keys

| Key | Held by | Purpose |
| - | - | - |
| Device signing key, P-256 | One phone, non-exportable in Android Keystore | Proves who sent a thing |
| Family key `F`, 32 bytes | All phones | Seals what parents send |
| Parents key pair `P`, P-256 | Public half: all phones. Private half: parent phones only | Seals what children send |

`deviceId` is random. It is bound to a signing key only by the roster.

### 3.1 Sealing with `F` (`key: "F"`)

AES-256-GCM, random 12-byte nonce, 16-byte tag appended to the ciphertext. `epk` is `""`.

### 3.2 Sealing with `P` (`key: "P"`)

1. Generate an ephemeral P-256 key pair. `epk` is its public key.
2. `Z` = ECDH(ephemeral private, parents public), the 32-byte X coordinate.
3. `K` = HKDF-SHA256(ikm = `Z`, salt = raw `epk` bytes || raw parents-public bytes,
   info = `homeward-p-v1`, length = 32).
4. AES-256-GCM as in 3.1 under `K`.

Receivers MUST reject an `epk` that is not a valid point on the curve.

## 4. Envelope

```json
{
  "v": 1,
  "id": "<id>",
  "family": "<id>",
  "from": "<deviceId>",
  "to": "all | parents | children | <deviceId>",
  "retain": "queue | live | latest:<slot>",
  "ts": 1760000000000,
  "key": "F | P",
  "epk": "<b64u or empty>",
  "nonce": "<b64u>",
  "ct": "<b64u>",
  "sig": "<b64u>"
}
```

**Header string** (also the AES-GCM additional data):

```
homeward-env-v1 \n id \n family \n from \n to \n retain \n ts \n key \n epk
```

**Signed string**: `header \n nonce \n b64u(SHA-256(raw ct bytes))`

`slot` matches `^[a-z0-9._-]{1,64}$`. `ct` is at most 64 KiB raw, and at most 4 KiB from a child.

### 4.1 Retention

- `queue`: stored until it expires (default 7 days) and delivered to every recipient.
- `latest:<slot>`: stored, replacing the same sender's previous envelope with the same `to` and slot.
- `live`: delivered only to phones connected now. Never stored.

`latest` envelopes do not expire. When a device leaves the roster, or its key or role changes, the relay
drops every stored envelope it sent, `queue` ones included, because receivers must reject them (section
4.3, check 1). It also drops what is addressed to a device that left. `live` envelopes are not
remembered, so a retry may arrive twice.

The rest of the family may still need what a removed parent had sent. After every roster change that adds
or removes a parent, each parent's phone therefore MUST send again, in its own name and with new envelope ids:

- `policy.copy` for every child whose policy it holds, with the version unchanged;
- `policy` to each child that last reported a lower `policyVersion` than it holds, also unchanged;
- `sos.end` to `parents` for every SOS it knows to have ended in the last 30 days.

All three are harmless when they arrive twice. A new phone can still receive an old `sos.start` before the
`sos.end`. It MUST show an SOS that the relay received before this phone was paired, and say so, but not
sound the siren for it.

### 4.2 Who may send what

Enforced by the relay **and again by each receiver** against its own verified roster.

| Sender | `to` | `key` |
| - | - | - |
| Parent | anything | `F`, or `P` when `to` is `parents` |
| Child | `parents` only | `P` only |

### 4.3 Receiver checks, in order

1. `from` is in the verified roster, and the signature verifies with that device's key.
   `family` is ours, `from` is not this phone, and `to` covers it. If `from` is unknown, bring the roster
   up to date (section 5.1) and check again. If that fails for want of a connection, do not move the cursor.
2. The sender's role permits `to`, `key`, and the decrypted payload type (section 6).
3. `id` has not been processed before. Keep processed ids for at least 30 days.
4. Decrypt and parse. If the key is not available yet, because the phone has not been unlocked since it
   started, save the sealed envelope and finish these checks after the unlock.

A wrong clock MUST NOT cause an SOS to be dropped. Show the relay's receive time beside `ts`
when they differ by more than two minutes.

## 5. Roster

The roster says which phones are in the family and what they are. Names are sealed, because the
relay has no need for them.

```json
{ "body": "<b64u of UTF-8 JSON>", "by": "<deviceId>", "sig": "<b64u>" }
```

`body` decodes to:

```json
{
  "v": 1, "family": "<id>", "version": 3, "ts": 1760000000000,
  "devices": [
    { "id": "<id>", "role": "parent | child", "signPub": "<b64u>",
      "nameNonce": "<b64u>", "nameCt": "<b64u>" }
  ]
}
```

- Signed string: `homeward-roster-v1 \n body` (the `b64u` text exactly as sent).
- `nameCt` is the display name under `F`, additional data `homeward-name-v1 \n family \n id`.
- `version` MUST strictly increase.
- A roster with version N is valid only if `by` is a **parent** in the roster already held, and the
  signature verifies with the key held for that device. Versions may skip. A phone that cannot verify the
  newest roster in one step follows the chain, section 5.1.
- **First roster on a new phone**: valid only if signed by the issuer named in the pairing QR code.
- **First roster on the relay**: `by` must be a parent in that same roster, and the request must
  carry the operator's setup token.
- A roster MUST contain at least one parent, at most 16 devices, and no duplicate ids or keys.
  `body` is at most 32 KiB decoded, and `nameCt` at most 1 KiB.
- A device absent from the new roster is removed: the relay ends its sessions at once.

### 5.1 Bringing the roster up to date

The relay keeps every roster it has accepted, not only the newest. A phone that was off while parent A added
parent B, who then made a change, cannot check the newest roster, but it can check each step on the way.
A phone does this whenever the stream says `roster`:

1. `GET /roster`. If it is byte for byte the one held, stop. If it is valid after the one held, save it and stop.
2. Otherwise read its `version`, which nobody has verified, only to choose between 3 and 4. If it is equal, keep
   the roster held. Two parents can make the same version after a restore, and the next change settles it.
3. **Higher than the one held:** `GET /rosters?after=<version held>`. Check each item in order against the
   one before it, by the rule above. Save the last one that passes, also if a later one fails: it may be the
   removal of the parent who signed that one. If all pass, ask again from the new version until `items` is empty.
   Then set the envelope cursor to 0 and open the stream again. Envelopes that were refused because their
   sender was unknown, an `sos.end` perhaps, now come again, and check 3 of section 4.3 drops the rest.
   If a step fails, or none is left before the newest, the phone keeps what it has and MUST show that its
   list of phones is out of date. Being paired again cures it.
4. **Lower, and this is a parent's phone:** the relay was restored from a backup. `PUT /roster` with the signed
   roster held. If the answer is `403` `roster_issuer`, the relay does not know the parent who signed it. Then
   sign the same `devices` with this phone's own key, as the version held plus one, and `PUT` that. The relay
   accepts it, because it would not have let in a parent it does not know. A child's phone does nothing.

Following the chain gives the relay no new power. Each step passes the same rule as before, a parent cannot
sign anything valid after the step that removed it, and withholding steps is no worse than withholding traffic.

Removing a phone does not rotate `F`. The app MUST tell the parent to re-pair everyone if a phone
was lost while unlocked. Key rotation is future work.

## 6. Payloads

The plaintext is `{"t": "<type>", ...}`.

| `t` | From | `to`, `retain` | Fields |
| - | - | - | - |
| `broadcast` | parent | `all`/`children`/device, `queue` | `text` (1-500 chars), `urgent` (bool) |
| `broadcast.ack` | any | `parents`, `queue` | `ref` (envelope id), optional `seen` (bool; missing means true). `false`: the phone has saved the message. `true`: somebody has opened it |
| `policy` | parent | child device, `latest:policy` | `policy` (section 7) |
| `policy.copy` | parent | `parents`, `latest:policy.<h>` | `child` (device id), `policy`. Sent with every `policy` so the other parent sees it. `<h>` is the first 16 hex digits of SHA-256(child id text) |
| `checkin` | child | `parents`, `queue` | `at`. The child pressed "I'm OK" with no SOS active |
| `watch` | parent | child device, `live` | `until` (at most 10 minutes ahead). See below |
| `location` | child | `parents`, `latest:location` | `loc` |
| `location.track` | child | `parents`, `live` | `loc` |
| `status` | child | `parents`, `latest:status` | `status` |
| `sos.start` | child | `parents`, `queue` | `sosId`, `startedAt`, `loc` or null, `drill` (bool). `loc` is the last known place, so it is from before the SOS if `loc.at` is earlier than `startedAt`. Say so |
| `sos.location` | child | `parents`, `queue` | `sosId`, `loc` |
| `sos.safe` | child | `parents`, `queue` | `sosId`. The child says they are OK. **Does not end the SOS** |
| `sos.seen` | parent | `parents`, `queue` | `sosId`. So the other parent knows someone is on it |
| `sos.end` | parent | that child device **and** `parents`, `queue` | `sosId`, `endedAt` |

`loc`: `{"lat", "lon", "acc" (metres), "alt"?, "speed"?, "bearing"?, "at", "src", "battery" (0-100)}`

`status`: `{"at", "policyVersion", "filter": "on|off|blocked", "problems": ["<code>"], "battery", "appVersion",
"sos": {"sosId", "drill"} or null}`. `sos` is the SOS the phone is recording now; null or missing means none.
Problem codes are listed in `core` (`StatusProblem`), and receivers show unknown codes as written.

**Only a parent can end a real SOS.** Someone holding the child's phone must not be able to call it off.
A **drill** is different: the child's phone ends it by itself after at most 5 minutes, without needing the
relay, and does not resume it after a restart. Parents see that in `status`.

A child MUST keep retrying `sos.start` until the relay accepts it, reusing the same envelope `id`.

**Every press counts.** A child who holds the SOS button again while an SOS is active starts a new one, with a
new `sosId`, unless the last press was less than 30 seconds ago. The phone then records only for the new one,
and an `sos.end` for an older `sosId` changes nothing. A drill never replaces a real SOS. On a parent's phone
the new `sos.start` is a new alert, whatever became of the earlier one. When a parent ends it, the phone also
sends `sos.end` for every earlier SOS from that child that has not ended.

**An SOS is over when the child's phone says so.** The child sends `status` at once whenever `sos` changes, and
after every `sos.end` from a parent, even one that changes nothing. A parent who ends an SOS sends `sos.end` to
`parents` first and then to the child, so that the answer reaches the relay after both. A
parent's phone calls an ended SOS confirmed when the relay has received a `status` after the `sos.end` that does not
name its `sosId`. Until then it says that the phone has not confirmed. If the relay received a `status` that names the
`sosId`, or an `sos.location` for it, after the `sos.end`, then the phone is still recording. Every parent's phone
then says so and sends `sos.end` to the child again, with a new envelope `id`, at most once a minute. The
first one may have expired, or gone with the phone of the parent who sent it. If there is no such sign and no
confirmation 20 seconds after the end, a parent's phone also asks again, at most once a minute, until half an
hour after the end: an answer can be lost, or come too early to count. `status` alone never ends a real SOS.

**`watch` must be fresh**, because a relay could replay old ones to drain a child's battery. The child ignores a
`watch` whose `ts` is more than 10 minutes from its own clock, or not higher than the last one it accepted
from that parent. It keeps that `ts` on disk.

## 7. Policy

```json
{
  "version": 12, "updatedAt": 1760000000000, "tz": "Europe/London",
  "schedules": [
    { "id": "<id>", "label": "Bedtime", "days": [1,2,3,4,7], "start": "20:00", "end": "07:00", "enabled": true }
  ],
  "blockUntil": null,
  "allowUntil": null,
  "categories": ["education", "reference"],
  "allowDomains": ["example.org"],
  "blockDomains": [],
  "strictDns": false,
  "installsUntil": null,
  "sosSms": []
}
```

- `strictDns`: apply the web allow-list to every app's DNS, not only the browser.
- `installsUntil`: apps can be installed until this time; `null` or past means they cannot.
- `sosSms`: up to 4 phone numbers in international format (`+` and digits) that the child phone texts
  its location to when the relay cannot be reached during an SOS. The text message is not encrypted.
- Missing members take the values shown here.

- A schedule lists when the internet is **off**. `days` are ISO weekdays (1 = Monday) on which the
  period **starts**. If `end` <= `start`, the period runs into the next day. Equal times mean 24 hours.
- Times are wall-clock in `tz`. A start or end that falls in a daylight-saving gap moves forward to
  the first valid instant; in an overlap the earlier offset is used.
- Precedence, highest first: `blockUntil` in the future → **off**; `allowUntil` in the future → **on**;
  inside an enabled schedule → **off**; otherwise **on**.
- A phone applies a policy only if `version` is greater than the one it has.
- A parent's phone MUST NOT change the policy of a child that has reported a higher `policyVersion` than this
  phone holds. The real rules have not arrived yet, and it would replace them with old or blank ones. It says so and
  waits for a `policy.copy`, unless the parent expressly chooses to start again from blank rules.
- **Homeward's own traffic is never blocked.** Messages, location and SOS work while the internet is off.
- `categories` names entries in the app's category list. The web allow-list is the union of those
  categories and `allowDomains`, minus `blockDomains`. A domain entry covers its subdomains.

## 8. Relay HTTP API

All paths are under `/v1`. Bodies are JSON unless stated. Errors are `{"error": "<code>"}`.
TLS is required in front of the relay; the app refuses plain `http` except to loopback in debug builds.

### 8.1 Sessions

- `POST /auth/challenge` `{"family","device"}` → `{"challenge": "<b64u 32 bytes>", "expiresAt"}`.
  Valid for 60 seconds, single use. The response does not say whether the device exists.
- `POST /auth/session` `{"family","device","challenge","sig"}` → `{"token","expiresAt"}`.
  Signed string: `homeward-auth-v1 \n family \n device \n challenge`. Tokens last one hour.

Everything below needs `Authorization: Bearer <token>` unless marked.

### 8.2 Families, rosters, joining

- `POST /families` *(setup token as the bearer)* body: signed roster → `201`. `409` if it exists.
- `GET /roster` → signed roster. `PUT /roster` *(parent)* → `204`; `409` if the version is stale.
  Sending the current roster again, byte for byte, is `204`, so a parent whose connection broke sends the
  same bytes again. If that gets `409`, the first try may have worked and the other parent has changed the
  roster since: it worked if `GET /rosters` lists those bytes. `403` `roster_issuer` if the relay's current
  roster does not have `by` as a parent. After a restore from a backup, see section 5.1.
- `GET /rosters?after=<version>` → `{"items":[<signed roster>, ...], "next"}`. Every roster the relay has
  accepted with a version above `after`, oldest first, up to the newest. Pass `next` as the following `after`. Only
  an empty `items` means there is nothing more. The relay may drop the oldest ones, after thousands of changes, but
  never leaves a gap. A relay that was restored, or updated from a version without this call, may have one.
- `POST /joins` *(parent)* `{"joinId"}` → `201`. Expires in 10 minutes.
- `POST /joins/{joinId}/request` *(no session)* `{"device","signPub","mac"}` → `202`. Accepted once.
  The same request repeated word for word is `202` again; any other is `409`.
- `GET /joins/{joinId}` *(parent who created it)* → `{"state":"waiting"}` or
  `{"state":"requested","device","signPub","mac"}`.
- `GET /joins/{joinId}/roster` *(no session)* → `{"state":"waiting"}`, or a signed roster once the
  requested device is in the family with the requested `signPub`. It is the newest one that lists the device
  **and was signed by the parent who created the join**, because the new phone can check no other. The family may
  have moved on since: the `roster` line that starts the first stream brings the phone up to date.

**Pairing QR code**: `homeward:` followed by `b64u` of UTF-8 JSON:

```json
{ "v":1, "relay":"https://...", "family":"<id>", "joinId":"<id>", "joinSecret":"<b64u 32>",
  "issuer":"<deviceId>", "issuerPub":"<b64u>", "role":"parent | child",
  "familyKey":"<b64u 32>", "parentsPub":"<b64u>", "parentsPriv":"<b64u 32, parent role only>",
  "expiresAt": 1760000000000 }
```

`mac` = HMAC-SHA256(`joinSecret`, `homeward-join-v1 \n family \n joinId \n device \n signPub`).
The issuing parent MUST verify `mac` before adding the phone. The role comes from the issuer's own
record of the join, never from the joining phone. The code carries secrets: show it only on screen,
in person, with screenshots disabled.

**Only the join expires.** `familyKey` and `parentsPriv` in the code never do. Whoever has a picture of it, used or
not, and gets at the relay's data can read the family's messages, and with a parent's code its locations and
recordings too, past and future. The app MUST say so where it shows the code. The cure is to start a new family.
`expiresAt` is by the parent's clock. A joining phone must not refuse a code by its own clock alone: it tries, and
the relay answers `404` if the join is over.

### 8.3 Envelopes

- `POST /envelopes` body: envelope → `202 {"cursor": 42, "receivedAt"}`.
  Posting an `id` already stored returns the original result, so retries are safe.
  This also holds after the envelope was replaced or has expired, for 30 days. An `id` used by another
  device is `409`.
- `GET /envelopes?after=<cursor>&limit=<1-200>` → `{"items":[{"cursor","receivedAt","envelope"}], "next"}`
  Pass `next` as the following `after`. Only an empty `items` means there is nothing more.
- `GET /stream?after=<cursor>` → `application/x-ndjson`, held open. One JSON object per line:
  `{"type":"envelope","cursor","receivedAt","envelope"}`, `{"type":"roster"}` (fetch the roster again),
  `{"type":"join","joinId"}`, `{"type":"ping"}` whenever the phone has been sent nothing else for 45 seconds.
  So a phone that hears nothing for 50 seconds, and some time for a slow network, has lost its connection.
  Stored items after `cursor` come in order, then new ones. `live` envelopes have `cursor` 0 and may arrive
  between stored ones.
  A newer stream from the same device closes the older one.
  Every stream starts with `{"type":"roster"}`, because the roster may have changed while the phone was
  offline. `join` events the parent may have missed are repeated then. A stream may outlive its token.

Cursors and media indexes are 64-bit integers. They rise but are not consecutive: the relay derives
them from its clock, so that they keep rising when it is restored from a backup. If `after` is above
every cursor the relay has used, it starts again from the beginning. A phone MUST therefore adopt
the cursor of each stored envelope even if it is lower (never the 0 of a live one), and rely on check 3
of section 4.3 against repeats.

A sender does not receive its own envelopes.

### 8.4 SOS media

Short segments, each playable by itself, sealed with `P` like an envelope, in this binary format:

```
"HWM1" | epk (65) | nonce (12) | sigLen (uint16 BE) | sig (DER) | ciphertext
```

Additional data: `homeward-media-v1 \n family \n device \n sosId \n track \n seq \n startedAt \n epk(b64u)`.
Signed string: that, then `\n nonce(b64u) \n b64u(SHA-256(ciphertext))`.
`track` is `av` (MP4, H.264 + AAC), `audio` (AAC in MP4) or `photo` (JPEG). `seq` counts from 0 per track.

- `PUT /media/{sosId}/{track}/{seq}` *(child)*, header `X-Homeward-Started-At`,
  `application/octet-stream`, at most 16 MiB → `201`; `200` if this very segment (same started-at and
  ciphertext) is already stored; `409` `segment_conflict` if a different one is stored under that number.
  `seq` is bound into the seal, and a child's phone cannot open what it has sealed, so a sealed segment
  cannot be renumbered. The phone therefore MUST save the next `seq` before it seals a segment, and go on
  from there when the app is restarted. A `409` means it did not. It MUST NOT treat that segment as
  stored, MUST seal later ones under a higher `seq`, and seals this one again if it still has the recording.
  A newer upload of the same segment ends an older one still in progress.
  There is no limit on how long an upload takes while data keeps arriving, and the phone must not set one
  either: an upload that is cut off starts again from its first byte.
- `GET /media?after=<index>` *(parent)* →
  `{"items":[{"index","sosId","device","segments","bytes","receivedAt"}], "next"}`
  Everything stored, one item per SOS and phone, paged like envelopes. `index` and `receivedAt` are those of
  its first segment. Parents need it to find recordings that no alert mentioned.
- `DELETE /media?device=<deviceId>` *(parent)* → `204`. Deletes every recording from that phone, which may
  have left the roster.
- `GET /media/{sosId}?after=<index>` *(parent)* →
  `{"items":[{"index","device","track","seq","startedAt","size"}], "next"}`
  Paged like envelopes.
- `GET /media/{sosId}/{device}/{track}/{seq}` *(parent)* → the bytes.
- `DELETE /media/{sosId}` *(parent)* → `204`.

Default retention is 30 days.

### 8.5 Health

- `GET /healthz` *(no session, not under `/v1`)* → `200 ok`, or `503` while the relay cannot write to disk.

### 8.6 Limits

The relay MUST rate-limit unauthenticated endpoints per address, cap stored bytes per family, and
never reject `sos.*` traffic on a per-device rate limit that ordinary traffic has used up. Because it
cannot read payload types, it reserves separate headroom for `retain: "queue"` envelopes and media.

It also limits the bytes of `queue` envelopes from each child over time, at a level that `sos.*` traffic does
not reach, and lets a device that is in a roster log in when others at its address have used up the limit.

A request over a rate limit gets `429` with `Retry-After`. One that does not fit the storage cap or the disk
gets `507` `storage_full`. One that did not arrive whole gets `408`. A phone keeps an SOS envelope or media
segment until the relay has accepted it, and tries again after a network failure, `401` (log in first),
`408`, `429` and every `5xx`.

No phone can use more than half of the space for media, and each child in the roster keeps a part that no
other phone can use. The recordings of a removed phone still count until a parent deletes them.
`av` segments are refused earlier than `audio` and `photo`, so that sound goes on when video has used up its
room. A `507` for one track therefore says nothing about the others. After one for `av`, the phone goes on with
sound, tries video again only every few minutes, and reports a problem in `status`, so that the parents know why
the video stopped and can delete old recordings.
To make room for queue envelopes, the relay may drop old envelopes that can only be broadcasts (from a
parent, `queue`, to `all` or `children`). It never drops media before its retention ends.
