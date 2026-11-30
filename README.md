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
- **Apps**: an exit per app (default, direct, block or a proxy).
- **Sites**: a domain (with subdomains), an IP address or a subnet goes through its own exit. A site rule wins over
  an app rule.
- **Proxies**: groups, pasted as a list (`http://…`, `socks5://…`, `vless://…`, `login:password@ip:port`,
  `ip:port:login:password`). Tap a proxy to use it right away: for the whole phone or for one app. Search by name,
  address, IP or country when you have hundreds. Check a proxy with a button: exit IP, country and latency
  (one round trip through the proxy).
- **UDP per proxy**: on or off. Some mobile networks block UDP to proxies; with it off, UDP through that proxy is
  blocked and browsers go over TCP at once.
- **Stays on**: the app never turns the VPN off by itself. Changing the mode, proxies or rules switches traffic
  without dropping the VPN. So that Android does not close it either, turn on **Always-on VPN**
  (Settings → Leak protection).
- **VLESS** goes through Xray, which runs only while some rule needs it. Reality and XHTTP links (with the
  `extra` parameter) are pasted as is.
- **Connections**: which app goes where and through what, collected only while the screen is open.
- **Updates**: once a day, when you open the app, it looks for a new release on GitHub (or tap **Check** in
  Settings). It installs only when you tap **Update**; settings and proxies are kept.
- **Quiet**: no other background work; "direct" without site rules bypasses the VPN completely.
- HTTP and SOCKS5 forwarding is done in C (a fork of [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel)),
  so the VPN service stays small: about 24 MB without Xray.

## Install

Android 13 or newer.

1. Download the APK from the [latest release](https://github.com/sapronov-maks/shuntway-android/releases/latest):
   `Shuntway-<version>-arm64-v8a.apk` for phones, `x86_64` for emulators.
2. Open it on the phone and allow installing from that source.
3. On first start allow the VPN connection and notifications.
4. **Proxies** → **Paste**: proxy links, one per line. Then tap a proxy → **Whole phone through it**.

Only one VPN works on Android at a time: while Shuntway is on, another VPN app turns off.
A settings backup file has proxy passwords in plain text, so keep it private.

## Build

JDK 17+, Android SDK with NDK 30. Put Xray for Android into `app/libs/` (see `native/README.md`), then
`gradlew assembleRelease`. Release signing reads `keystore.properties` (not in the repository).

## License

GPL-3.0. hev-socks5-tunnel and its parts keep their own licenses (`native/hev-socks5-tunnel`).
