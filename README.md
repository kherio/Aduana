# Aduana

Root firewall and live connection monitor for Android (KernelSU / Magisk).
Kotlin + Jetpack Compose + Room + [libsu](https://github.com/topjohnwu/libsu).

> Working name. Package: `com.kherio.aduana`.

## What it does

- **Live**: every active outbound TCP/UDP connection, mapped to the app that owns it
  (read from `/proc/net/{tcp,tcp6,udp,udp6}` through a root shell, refreshed every 2 s).
  Can be **grouped by app** (connections, destinations, TCP/UDP counts; tap to expand; block a whole
  app from the header).
- **Domain names**: DNS responses are copied to a second NFLOG group (18) and parsed, so each IP is
  shown with the domain the device asked for, and rules can match a **domain and its subdomains**
  (resolved to IPs when applied and re-applied when a new address for it is seen). Encrypted DNS
  (Private DNS / DoT / DoH) is not visible; turn it off for the names to appear.
- **Temporary blocks**: any block can last 15 min, 1 h, 8 h, 24 h or be permanent. Expiry is enforced
  in the kernel script itself (a guard on each rule plus a small root watcher that re-runs it), so it
  works with the app closed and after a reboot.
- **Traffic**: per-app download/upload, split Wi-Fi / mobile, for today / 7 / 30 days (Android
  NetworkStats; the usage-access permission is granted through root automatically).
- **Apps**: per-app block switches for Wi-Fi and mobile data.
- **Rules**: block/allow by app, IP/CIDR, port or port range, protocol and interface.
  Created manually or straight from a live connection ("Block").
- **Log**: first time each connection was seen.
- **NFLOG capture**: a small native helper (`nflogger`, built in CI with the NDK and shipped as
  `libnflogger.so`) reads netfilter NFLOG over netlink, so even very short-lived connections are
  logged together with their UID. A rule `-m conntrack --ctstate NEW -j NFLOG` is added to the
  chain (also logs attempts that are then blocked).
- **New-app notifications**: optional foreground service; the first time an app connects it posts a
  notification with **Block** / **Allow** buttons. Apps already online when you enable it are
  treated as known.
- Rules are applied with `iptables`/`ip6tables` in a dedicated chain (`ADUANA_OUT`, hooked at the
  top of `OUTPUT`). IPv4 and IPv6 are both handled.
- **Install boot module** writes a tiny module to `/data/adb/modules/aduana` that re-applies the
  rules after every reboot.
- **Disable** (top bar) removes the chain and hook instantly. Saved rules are kept.
- **Self-updater** (Settings tab): checks the latest GitHub Release, downloads the APK and installs it
  silently as root. Android only accepts the update if it is signed with the same key as the
  installed app. Can be set to "notify only". The `INTERNET` permission exists only for this and
  talks only to `api.github.com` / GitHub's release downloads.

## Requirements

- Android 10+ (minSdk 29), rooted.
- Kernel with netfilter `xt_owner` (UID match) and `REJECT`. If rules fail to apply, the error
  is shown in a snackbar.

## Limitations / roadmap

- Domain rules are IP-based under the hood (CDN addresses shared with other sites are blocked too).
- No URL-path filtering (would require TLS interception).
- Notifications are *after the fact* (the first connection is not held back).
- NFLOG helper is arm64 only and needs `CONFIG_NETFILTER_NETLINK_LOG` + `xt_NFLOG` + `xt_conntrack`
  in the kernel; the Rules tab shows the helper state.
- No auto-start of the background service at boot yet (rules themselves are restored at boot).

## Releases

Changing `RELEASE_VERSION` on `main` (or pushing a tag `vX.Y.Z`, or running the workflow by hand)
runs `release.yml`: it builds the NFLOG helper, builds a **signed** release
APK (`versionName` comes from the tag, `versionCode = major*10000 + minor*100 + patch`) and publishes it as a
GitHub Release. Release notes are taken from `.github/release-notes/vX.Y.Z.md` if present.

Required repository secrets (Settings → Secrets and variables → Actions):
`KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD`.
**Keep a backup of the keystore**: if it is lost, installed apps can no longer be updated.

## Build

`build.yml` compiles every push/PR (unsigned release build, no artifact).
Locally: `gradle assembleDebug` (Gradle 8.10+, JDK 17, Android SDK 35), or open it in Android Studio.
