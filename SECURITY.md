# Security

OpenGarden links your devices directly and encrypts everything between them, so a weakness in it
can expose clipboards, files, messages, screens and cameras. Reports are very welcome.

## Reporting a vulnerability

**Please report it privately, not in a public issue.**

Use GitHub's private reporting: on the repository's **Security** tab, choose
**Report a vulnerability**
([direct link](https://github.com/jeff4444/OpenGarden/security/advisories/new)). Only the
maintainer sees it.

Helpful to include:
- what an attacker can do, and what they need first (on the same Wi-Fi, in the garden, holding a
  device, nearby over Bluetooth);
- the versions and devices you tried it on;
- the steps, or a proof of concept.

You'll get a reply within a week. Once it's fixed, the release notes credit you unless you'd
rather not be named.

## What is in scope

- Joining a garden, the garden key and how devices prove who they are
  ([docs/PROTOCOL.md](docs/PROTOCOL.md), "Keys", "Joining" and "The encrypted link").
- Anything that lets a device outside the garden, or one that was removed from it, read or change
  what the garden's devices say to each other.
- The phone's helper and how the phone app starts it.
- Device pages, live sessions (screens, sound, cameras) and the share menus: anything that lets
  one device reach more of another than the person allowed.
- Pairing codes and the information beacons broadcast.

## Supported versions

OpenGarden is in beta. Fixes go into the next release; please update every device to the
[latest release](https://github.com/jeff4444/OpenGarden/releases) before reporting.
