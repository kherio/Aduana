# Aduana

Root firewall and live connection monitor for Android (KernelSU / Magisk).
Kotlin + Jetpack Compose + Room + [libsu](https://github.com/topjohnwu/libsu).

> Working name. Package: `com.kherio.aduana`.

## What it does (v0.1 MVP)

- **Live**: every active outbound TCP/UDP connection, mapped to the app that owns it
  (read from `/proc/net/{tcp,tcp6,udp,udp6}` through a root shell, refreshed every 2 s).
- **Apps**: per-app block switches for Wi-Fi and mobile data.
- **Rules**: block/allow by app, IP/CIDR, port or port range, protocol and interface.
  Created manually or straight from a live connection ("Block").
- **Log**: first time each connection was seen.
- Rules are applied with `iptables`/`ip6tables` in a dedicated chain (`ADUANA_OUT`, hooked at the
  top of `OUTPUT`). IPv4 and IPv6 are both handled.
- **Install boot module** writes a tiny module to `/data/adb/modules/aduana` that re-applies the
  rules after every reboot.
- **Disable** (top bar) removes the chain and hook instantly. Saved rules are kept.
- The app has no `INTERNET` permission on purpose.

## Requirements

- Android 10+ (minSdk 29), rooted.
- Kernel with netfilter `xt_owner` (UID match) and `REJECT`. If rules fail to apply, the error
  is shown in a snackbar.

## Limitations / roadmap

- Polling can miss very short-lived connections → planned: `NFLOG`-based logging.
- No domain names yet (IP only) → planned: local VPN mode for DNS/SNI-based rules.
- No URL-path filtering (would require TLS interception).
- No "ask on first connection" prompt yet → planned: notification with Block / Allow actions.

## Build

GitHub Actions builds a debug APK on every push (artifact `aduana-debug`).
Locally: `gradle assembleDebug` (Gradle 8.10+, JDK 17, Android SDK 35), or open it in Android Studio.
