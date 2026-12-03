# Shuntway for Android

**English** · [Русский](README.ru.md)

A lightweight Android VPN app: every app on the phone, and every site, gets its own exit. An exit is a proxy
(HTTP, SOCKS5, VLESS) or a direct connection. It is the Android sibling of
[Shuntway for Windows](https://github.com/sapronov-maks/shuntway). No root needed.

The interface is in Russian.

## Features

- **Three modes**, as in the Windows version: **All via VPN** (the whole phone through the exit, no rules),
  **All via VPN except…** (apps and sites from Rules go their own way), **All direct except…** (only apps and sites
  from Rules go through the VPN).
- **Apps**: an exit per app (default, direct, block or a proxy). An app clone (second space, work profile) goes
  the same way as the original.
- **Sites**: a domain (with subdomains), an IP address or a subnet goes through its own exit. A site rule wins over
  an app rule.
- **Exits** (the main screen, like Exits on Windows): the mode and the On button at the top, the proxy list below
  with search and a Responding / Not responding filter; proxies in use come first as "Assigned". Tap a proxy to make
  it the exit. While the VPN is on, a different mode or exit applies only when you tap **Switch**. Latency is one
  round trip through the proxy; the proxies in use are checked when you turn the VPN on or switch, others only by
  button.
- **Subscriptions**, as in the Windows version: a provider link, "Present as" (Happ by default / INCY / Shuntway /
  your own User-Agent) and a device ID (by default derived from the phone ID; enter an ID already in use so as not to
  take another device slot). Each section of the subscription becomes a group; servers from Happ-style JSON are kept
  as whole Xray outbounds. Expiry and traffic are shown. Updated when due (as the provider asks, every 3/6/12/24 h, or
  manually only) — while the VPN is on or when you open the app — and by button; right after an update, the Auto
  exits in use in its sections can be checked (only those, not every server). A group is checked with one temporary
  Xray.
- **Groups collapse** with a tap on the header; big groups start collapsed. **Often used**: the top 3 exits of the
  last 30 days are shown above the list.
- **Auto — the best of a group** (group menu ⋯ → Auto-select; a subscription has "Auto in all sections"). The
  VPN starts at once on the best server by the previous check; a check runs alongside, and Auto moves to the best by
  it. If a server fails 3 times in a row, one control check goes through it: no answer — the next server at once;
  an answer — the sites are to blame, Auto stays, and failures to those sites are ignored for 30 minutes. While
  everything works there are no extra requests and no timers. **Scheduled check** (off by default): while the VPN is
  on and Auto is in use, every 30 min – 4 h, light or full, and can also move to a clearly faster server.
- **Add proxy**: paste links, one or many (`http://…`, `socks5://…`, `vless://…`, `login:password@ip:port`,
  `ip:port:login:password`), or fill in the fields on the **Manually** tab. Groups.
- **Block UDP** for a SOCKS5 or VLESS proxy: for servers without UDP or when the mobile network blocks UDP to the
  proxy. UDP is blocked at once and never goes direct; browsers switch to TCP.
- **Stays on**: the app never turns the VPN off by itself. Changing the mode, proxies or rules switches traffic
  without dropping the VPN. Turn on Android's **Always-on VPN** (Settings → Leak protection shows whether it is
  on and opens the right screen): Android then starts the VPN by itself after a reboot and after an app update.
  The same section has **"Tell me if the VPN turned off by itself"**:
  if Android closes the VPN, a notification comes; tapping it turns the VPN back on.
- **VLESS** goes through Xray, which runs only while some rule needs it. Reality and XHTTP links (with the
  `extra` parameter) are pasted as is.
- **Connections**: which app goes where and through what; collected while the screen is open, or all the time
  while the VPN is on if the connection log is turned on in Settings.
- **Updates**: once a day, when you open the app, it looks for a new release on GitHub (can be turned off;
  **Check** in Settings always works). It installs only when you tap **Update**; settings and proxies are kept.
- **Quick settings tile**: turn the VPN on and off without opening the app (add it with the pencil in the
  quick settings panel).
- **Network change** (Wi-Fi ↔ mobile): open connections are closed at once and apps reconnect; quiet connections
  (push, messengers) are kept for 30 minutes. A slow answer through Xray is awaited for up to a minute.
- **Blocked UDP** (HTTP proxy, Block UDP, Block): the app gets "unreachable" at once, so a browser moves from QUIC to
  TCP without waiting. Site rules apply to UDP (QUIC) too.
- **Notification icon**: off by default (Android shows its VPN key anyway); can be turned on in Settings.
- **Battery saver** (Settings, with confirmation): turns off everything the app does by itself — scheduled
  subscription updates and the check after them, "Check while asleep", the "VPN turned off" notification, the
  connection log and the new-version search; Auto is turned off everywhere, and wherever Auto was selected, its
  current server takes its place. The VPN and rules keep working. Turn battery saver off with its switch and the
  previous settings (including Auto) return; turning any of those settings or Auto back on yourself turns battery
  saver off without restoring the rest.
- **Quiet**: no other background work; "direct" without site rules bypasses the VPN completely.
- HTTP and SOCKS5 forwarding is done in C (a fork of [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)),
  so the VPN service stays small: about 24 MB without Xray.

## Install

Android 13 or newer.

1. Download the APK from the [latest release](https://github.com/sapronov-maks/shuntway-android/releases/latest):
   `Shuntway-<version>-arm64-v8a.apk` for phones, `x86_64` for emulators.
2. Open it on the phone and allow installing from that source.
3. On first start allow the VPN connection and notifications.
4. **Exits** → **Add proxy**: proxy links, one per line. Tap a proxy to make it the exit, then tap **Off** at the
   top to turn the VPN on.

Only one VPN works on Android at a time: while Shuntway is on, another VPN app turns off.
A settings backup file has proxy passwords in plain text, so keep it private.

## Build

JDK 17+, Android SDK with NDK 30. Put Xray for Android into `app/libs/` (see `native/README.md`), then
`gradlew assembleRelease`. Release signing reads `keystore.properties` (not in the repository).

## Support the project

Shuntway is free, with no ads and no telemetry. If you find it useful, you can
[support the project](https://sapronov-maks.github.io/shuntway/support.html).

## License

GPL-3.0. hev-socks5-tunnel and its parts keep their own licenses (`native/hev-socks5-tunnel`).
