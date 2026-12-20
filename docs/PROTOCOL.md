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

`slot` matches `^[a-z0-9._-]{1,64}$`. `ct` is at most 64 KiB raw.

### 4.1 Retention

- `queue`: stored until it expires (default 7 days) and delivered to every recipient.
- `latest:<slot>`: stored, replacing the same sender's previous envelope with the same `to` and slot.
- `live`: delivered only to phones connected now. Never stored.

### 4.2 Who may send what

Enforced by the relay **and again by each receiver** against its own verified roster.

| Sender | `to` | `key` |
| - | - | - |
| Parent | anything | `F`, or `P` when `to` is `parents` |
| Child | `parents` only | `P` only |

### 4.3 Receiver checks, in order

1. `from` is in the verified roster, and the signature verifies with that device's key.
2. The sender's role permits `to`, `key`, and the decrypted payload type (section 6).
3. `id` has not been processed before. Keep processed ids for at least 30 days.
4. Decrypt and parse.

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
  signature verifies with the key held for that device.
- **First roster on a new phone**: valid only if signed by the issuer named in the pairing QR code.
- **First roster on the relay**: `by` must be a parent in that same roster, and the request must
  carry the operator's setup token.
- A roster MUST contain at least one parent, at most 16 devices, and no duplicate ids or keys.
- A device absent from the new roster is removed: the relay ends its sessions at once.

Removing a phone does not rotate `F`. The app MUST tell the parent to re-pair everyone if a phone
was lost while unlocked. Key rotation is future work.

## 6. Payloads

The plaintext is `{"t": "<type>", ...}`.

| `t` | From | `to`, `retain` | Fields |
| - | - | - | - |
| `broadcast` | parent | `all`/`children`/device, `queue` | `text` (1-500 chars), `urgent` (bool) |
| `broadcast.ack` | any | `parents`, `queue` | `ref` (envelope id) |
| `policy` | parent | child device, `latest:policy` | `policy` (section 7) |
| `policy.copy` | parent | `parents`, `latest:policy.<h>` | `child` (device id), `policy`. Sent with every `policy` so the other parent sees it. `<h>` is the first 16 hex digits of SHA-256(child id text) |
| `checkin` | child | `parents`, `queue` | `at`. The child pressed "I'm OK" with no SOS active |
| `watch` | parent | child device, `live` | `until` (at most 10 minutes ahead) |
| `location` | child | `parents`, `latest:location` | `loc` |
| `location.track` | child | `parents`, `live` | `loc` |
| `status` | child | `parents`, `latest:status` | `status` |
| `sos.start` | child | `parents`, `queue` | `sosId`, `startedAt`, `loc` or null, `drill` (bool) |
| `sos.location` | child | `parents`, `queue` | `sosId`, `loc` |
| `sos.safe` | child | `parents`, `queue` | `sosId`. The child says they are OK. **Does not end the SOS** |
| `sos.seen` | parent | `parents`, `queue` | `sosId`. So the other parent knows someone is on it |
| `sos.end` | parent | that child device **and** `parents`, `queue` | `sosId`, `endedAt` |

`loc`: `{"lat", "lon", "acc" (metres), "alt"?, "speed"?, "bearing"?, "at", "src", "battery" (0-100)}`

`status`: `{"at", "policyVersion", "filter": "on|off|blocked", "problems": ["<code>"], "battery", "appVersion"}`.
Problem codes are listed in `core` (`StatusProblem`), and receivers show unknown codes as written.

**Only a parent can end an SOS.** Someone holding the child's phone must not be able to call it off.

A child MUST keep retrying `sos.start` until the relay accepts it, reusing the same envelope `id`.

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
- **Homeward's own traffic is never blocked.** Messages, location and SOS work while the internet is off.
- `categories` names entries in the app's category list. The web allow-list is the union of those
  categories and `allowDomains`, minus `blockDomains`. A domain entry covers its subdomains.

## 8. Relay HTTP API

All paths are under `/v1`. Bodies are JSON unless stated. Errors are `{"error": "<code>"}`.
TLS is required in front of the relay; the app refuses plain `http` except to loopback in debug builds.

### 8.1 Sessions

- `POST /auth/challenge` `{"family","device"}` → `{"challenge": "<b64u 32 bytes>", "expiresAt"}`.
  Valid for 60 seconds, single use. The response is the same whether or not the device exists.
- `POST /auth/session` `{"family","device","challenge","sig"}` → `{"token","expiresAt"}`.
  Signed string: `homeward-auth-v1 \n family \n device \n challenge`. Tokens last one hour.

Everything below needs `Authorization: Bearer <token>` unless marked.

### 8.2 Families, rosters, joining

- `POST /families` *(setup token as the bearer)* body: signed roster → `201`. `409` if it exists.
- `GET /roster` → signed roster. `PUT /roster` *(parent)* → `204`; `409` if the version is stale.
- `POST /joins` *(parent)* `{"joinId"}` → `201`. Expires in 10 minutes.
- `POST /joins/{joinId}/request` *(no session)* `{"device","signPub","mac"}` → `202`. Accepted once.
- `GET /joins/{joinId}` *(parent who created it)* → `{"state":"waiting"}` or
  `{"state":"requested","device","signPub","mac"}`.
- `GET /joins/{joinId}/roster` *(no session)* → `{"state":"waiting"}`, or the signed roster once the
  requested device is in it.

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

### 8.3 Envelopes

- `POST /envelopes` body: envelope → `202 {"cursor": 42, "receivedAt"}`.
  Posting an `id` already stored returns the original result, so retries are safe.
- `GET /envelopes?after=<cursor>&limit=<1-200>` → `{"items":[{"cursor","receivedAt","envelope"}], "next"}`
- `GET /stream?after=<cursor>` → `application/x-ndjson`, held open. One JSON object per line:
  `{"type":"envelope","cursor","receivedAt","envelope"}`, `{"type":"roster"}` (fetch the roster again),
  `{"type":"join","joinId"}`, `{"type":"ping"}` at least every 50 seconds.
  Stored items after `cursor` come first, then new ones. `live` envelopes have `cursor` 0.
  A newer stream from the same device closes the older one.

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
  `application/octet-stream`, at most 16 MiB → `201`; `200` if that segment is already stored.
- `GET /media/{sosId}?after=<index>` *(parent)* →
  `{"items":[{"index","device","track","seq","startedAt","size"}], "next"}`
- `GET /media/{sosId}/{device}/{track}/{seq}` *(parent)* → the bytes.
- `DELETE /media/{sosId}` *(parent)* → `204`.

Default retention is 30 days.

### 8.5 Health

- `GET /healthz` *(no session, not under `/v1`)* → `200 ok`.

### 8.6 Limits

The relay MUST rate-limit unauthenticated endpoints per address, cap stored bytes per family, and
never reject `sos.*` traffic on a per-device rate limit that ordinary traffic has used up. Because it
cannot read payload types, it reserves separate headroom for `retain: "queue"` envelopes and media.
