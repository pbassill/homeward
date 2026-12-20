# Homeward relay

A small server that passes sealed messages between your family's phones. GrapheneOS phones have
no push service by default, so each phone keeps a connection open to this relay instead.

It is one Go program with no dependencies outside the standard library. It stores files in one
directory and needs no database. The protocol is in [docs/PROTOCOL.md](../docs/PROTOCOL.md).

> **Status.** The Go code is tested on Windows and compiles for Linux. The container image,
> `compose.yaml` and `Caddyfile` have **not been built or run yet**. Try them before you rely on them.

## What the relay can and cannot see

| It can see | It cannot see |
| - | - |
| Which phone sent something, to whom, when, and how big it was | Message text, locations, rules, sound, pictures, video |
| How many phones there are, and which are parents' | The names on the phones |
| When a phone is connected, and its IP address | The family key or any private key |
| That a child's phone uploaded a recording, so that an SOS happened | What the recording shows |

Whoever runs the relay, or breaks into it, can delay or delete messages. They cannot read, change or
forge them, because every phone checks signatures against its own copy of the family roster.

The relay's log has one line a request: route, status, size, duration and the first six characters of the
device id. It has no tokens, message contents or IP addresses. Errors from the HTTP server itself, such
as a broken connection, can include an IP address.

## Set up

You need a machine with Docker that is reachable from the internet on ports 80 and 443, and a domain
name that points at it.

```sh
cd relay
cp .env.example .env
chmod 600 .env
# Edit .env: set HOMEWARD_DOMAIN, and HOMEWARD_SETUP_TOKEN from: openssl rand -hex 24
docker compose up -d --build
curl https://relay.example.org/healthz      # prints: ok
```

Open the app on the first parent's phone, enter the address and the setup token, then pair the other
phones with the code it shows. Afterwards **clear `HOMEWARD_SETUP_TOKEN` in `.env` and run
`docker compose up -d` again**. Without a token nobody can create families on your relay.

Family phones depend on this machine. If it is down, no alert gets through, so use one that is always
on, and have something outside it check `/healthz`. It answers `503` instead of `ok` when the relay
cannot write to its disk and therefore has to refuse alerts.

### Check IPv6

The relay limits logins by address, so it must see the real one. `compose.yaml` turns IPv6 on for the
network that faces the internet, which needs Docker Engine 27 or newer. On older versions, or if Docker's
`ip6tables` setting is off, every IPv6 caller can appear under one address. This has **not been tried yet**.
Check it before you publish an AAAA record for the relay's name:

1. `docker network inspect homeward_frontend` must show `"EnableIPv6": true`.
2. Add a line `log` to the site block in the `Caddyfile`, and restart Caddy with
   `docker compose restart caddy`.
3. From a computer outside your network, run `curl -6 https://relay.example.org/healthz`. `docker compose logs
   caddy` must show that computer's own address as `remote_ip`, not a private one that starts with `172.` or `fd`.
4. Remove the `log` line again. It records the addresses of your phones.

If the address is wrong, do without the AAAA record. Phones then connect over IPv4, also from mobile networks.

### Without Docker

```sh
go build ./cmd/homeward-relay
HOMEWARD_SETUP_TOKEN=... HOMEWARD_DATA=/var/lib/homeward ./homeward-relay
```

The relay speaks plain HTTP and listens on `127.0.0.1:8787`. Put a TLS proxy in front of it and take
these settings from the `Caddyfile`: no response buffering, request bodies up to 17 MB, and no time limit on
responses, because the event stream stays open for days. Run only one relay on a data directory.

### Settings

| Variable | Flag | Default | Meaning |
| - | - | - | - |
| `HOMEWARD_LISTEN` | `-listen` | `127.0.0.1:8787` | Address to listen on |
| `HOMEWARD_DATA` | `-data` | `data` | Data directory |
| `HOMEWARD_SETUP_TOKEN` | `-setup-token-file` | none | At least 24 characters. Creating families is off without it |
| `HOMEWARD_RETENTION_DAYS` | `-retention-days` | `30` | How long recordings are kept |
| `HOMEWARD_QUEUE_DAYS` | `-queue-days` | `7` | How long messages wait for a phone |
| `HOMEWARD_MAX_BYTES` | `-max-bytes` | 5 GiB | Storage per family, at least 256 MiB |
| `HOMEWARD_TRUST_PROXY` | `-trust-proxy` | `false` | Believe `X-Forwarded-For`. Only when nothing but your proxy can reach the relay |

Behind a proxy, set `HOMEWARD_TRUST_PROXY`. Otherwise all callers share the proxy's address, and one
stranger could use up most of the login rate limit for your phones.

The relay does not delete anything at once when the machine's clock jumps by more than two hours, for
example because it started without a battery for its clock. It waits until the clock has stayed that way for
12 hours. After the machine was off for a while, expired data therefore stays up to 12 hours longer.

## When storage fills up

The cap is split into fixed parts, because the relay cannot tell which messages belong to an SOS:

- **7/8 for recordings.** One phone can use at most half of it, and every child's phone keeps a part that no
  other can use. When a phone's space is full, its new recordings are refused. The relay never deletes a recording
  early, or anyone holding a child's phone could erase the evidence. Delete old ones in the app. It can list
  every recording, also those no alert mentioned, and delete all that came from one phone.
- **1/8 for messages.** Recordings can never use it, so SOS alerts and locations still get through. Each phone
  has its own share. When it runs out, the oldest broadcasts are dropped, and nothing else.

If a child's phone is stolen, remove it from the family. Its waiting messages are dropped at once, but its
recordings stay until a parent deletes them.

The relay also refuses recordings while less disk space is free than messages may need: an eighth of
`HOMEWARD_MAX_BYTES` for each family.

The log warns hourly once a family passes 80%, and once when the disk itself is nearly full. Compacting a
log briefly needs extra space for a second copy of it, so leave some disk space free beyond the cap.

If the log file was damaged, or restored from an older copy than the recordings, the relay finds recordings
again from their files. Files it cannot make sense of are moved to the family's `lost` directory, and the log
says so. They are deleted when their retention ends.

## Back up

The data is of no use without a family phone, but it does show who contacted whom and when. The
relay also keeps the only copy of recordings that no parent has downloaded.

```sh
mkdir -p backup
docker compose stop relay
docker run --rm -v homeward_relay-data:/data:ro -v "$PWD/backup:/backup" alpine \
  tar czf /backup/relay-$(date +%F).tar.gz -C /data .
docker compose start relay
```

Phones reconnect by themselves. Keep the pause short, because no alert gets through during it.

To restore into an empty volume:

```sh
docker compose stop relay
docker run --rm -v homeward_relay-data:/data -v "$PWD/backup:/backup:ro" alpine \
  tar xzf /backup/relay-2026-01-31.tar.gz -C /data
docker compose start relay
```

**After a restore, check the list of phones.** An old backup holds an old roster, so a phone you removed since
then can connect to the relay again until a parent's phone publishes the newer roster.

## Update

Back up first, then:

```sh
git pull
docker compose build --pull
docker compose up -d
```

## Test

```sh
go vet ./...
go test ./...
```

`homeward-sim` plays two parents and two children against a running relay, through the real API. It
creates a family that stays on the relay, so use a test relay and not your own:

```sh
export HOMEWARD_SETUP_TOKEN=$(openssl rand -hex 24)
HOMEWARD_DATA=$(mktemp -d) go run ./cmd/homeward-relay &
go run ./cmd/homeward-sim
```

`go run ./cmd/vectors` rewrites `testdata/vectors.json`, which the Android app tests against too. Its keys are
public and for tests only.
