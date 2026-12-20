# Homeward

A family safety app for phones running [GrapheneOS](https://grapheneos.org). It needs no Google services
and no company's cloud: your family's phones talk through a small server that you run, which cannot
read what they send.

> **Status: new, and not yet proven on real phones.** The automated tests run on computers and on an emulator with plain Android.
> Do the tests in [docs/DEVICE-TESTS.md](docs/DEVICE-TESTS.md) on your own phones before anyone relies on
> Homeward. It is an addition to teaching a child to call 999, not a replacement for it.

## What it does

**On parents' phones**

- Send a message to everyone ("Dinner's ready") or only to the children ("Time to come in"), and see who has read it.
- Turn the children's internet off on a weekly schedule, or until a time you choose.
- See where the children's phones are on a live map.
- Choose which kinds of website the children's browser may open.
- Get a loud SOS alert with a live map, an OS grid reference, a what3words address, recordings as they
  arrive, and a button that opens the dialler at 999.

**On children's phones**

- An SOS button: hold it for a second and a half. The screen turns off, the parents' phones sound an alarm and follow
  the phone's location, and the microphone and camera record silently for the parents.
- Messages from parents, and an "I'm OK" button.

## What to know first

- **Only the child can start the microphone and camera, with the SOS button.** There is no way for a parent, the server
  or another app to do it. Please do not send changes that add one.
- **Only a parent can end an SOS**, so nobody holding the child's phone can call it off.
- **This is not a hidden tracker.** The child's phone always shows that it is managed. Tell your children what
  it does, and practise an SOS together with a drill.
- **If somebody wakes the screen during an SOS, Android shows a green dot** to say the camera or microphone is in use.
  Android requires this, and Homeward does not try to hide it.
- **The 999 button opens the dialler; you press call.** Android does not let ordinary apps place emergency calls.
  Tell the operator at once that the child is not with you, and where the child is.
- **Live what3words addresses need your own paid what3words key.** Without one, a button opens the place on their
  website. The grid reference is free and always shown.
- **The website list relies on GrapheneOS's browser obeying managed settings**, which GrapheneOS does not document. Set-up makes you
  check it, and parents' phones show "not confirmed" until you have.
- **It cannot stop** somebody switching the phone off, removing the SIM, or erasing it.
- The starter list of websites has **not been reviewed** by a person. Look through it before you use it.

## Set it up

You need a small server with a public name, a computer with a USB cable, and the phones. Each child's
phone must be **erased** first.

1. [Run the relay](relay/README.md)
2. [Set up the phones](docs/SETUP.md)
3. [Test it](docs/DEVICE-TESTS.md)

## How it is built

| Folder | What |
| - | - |
| [android/](android/README.md) | The app, in Kotlin |
| [relay/](relay/README.md) | The server, in Go with no third-party code |
| [testdata/](testdata) | Shared test cases, so both sides agree on the encryption |
| [docs/](docs) | [Architecture](docs/ARCHITECTURE.md), [protocol](docs/PROTOCOL.md), [permissions](docs/PERMISSIONS.md) |

## Reporting a problem

For a security problem, see [SECURITY.md](SECURITY.md). Never put names, places, phone numbers, relay addresses or
recordings in a public issue.
