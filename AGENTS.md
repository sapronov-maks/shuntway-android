# Shuntway for Android: notes for coding agents

The maintainer's own rules (if this checkout has them) are in `docs/AGENTS.md`; read that file first.
@docs/AGENTS.md

- Android app (Kotlin, no AndroidX) in `app/`, package `io.github.sapronov_maks.shuntway`. The VPN service runs in
  its own process `:vpn`; Xray (VLESS etc.) runs inside it only when a rule needs it.
- Packet forwarding is a fork of hev-socks5-tunnel in `native/hev-socks5-tunnel` (C, ndk-build). Our additions
  are `src/sw-*.c` and are marked `shuntway:` in comments; see `native/README.md`.
- Interface strings are in Russian.
- This repository is public: no server addresses, keys or personal paths in code, tests or commit messages.
  Test addresses: `203.0.113.x`, `198.51.100.x`, `example.org`.
