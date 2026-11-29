# Aduana

Root firewall and live connection monitor for Android (KernelSU / Magisk).
Kotlin + Jetpack Compose + Room + [libsu](https://github.com/topjohnwu/libsu).

> Working name. Package: `com.kherio.aduana`.

## What it does

- **Live**: every active outbound TCP/UDP connection, mapped to the app that owns it
  (read from `/proc/net/{tcp,tcp6,udp,udp6}` through a root shell, refreshed every 2 s).
- **Apps**: per-app block switches for Wi-Fi and mobile data.
- **Rules**: block/allow by app, IP/CIDR, port or port range, protocol and interface.
  Created manually or straight from a live connection ("Block").
- **Log**: persistent history (Room, 30 days) of the first time each connection was seen, with
  search by app / domain / IP, day filters (today, yesterday, 7/30 days, all) and **CSV export**
  to the Downloads folder.
- **Per-rule counters**: the Rules tab shows how many packets each rule has blocked/allowed
  (iptables counters, accumulated across re-applies, resettable).
- **Domain names without a VPN**: NFLOG also captures the TLS SNI of outbound HTTPS connections and
  incoming DNS answers (UDP/53), so connections show their host name. **Domain rules** block a
  domain (and its sub-domains) by resolving it and by every IP learned for it; the firewall is
  re-applied automatically when a new IP shows up. Limits: encrypted DNS (DoH/DoT) is not seen
  (SNI still is), QUIC/HTTP3 has no SNI capture, and a shared CDN IP blocks every site behind it.
- **Temporary blocks**: any block (from Live or a new rule) can last 15 min, 1 h, 8 h, 24 h or be
  permanent. Expiry is enforced by the stored script itself (a time guard on each rule plus a small
  root watcher that re-runs it), so it works with the app closed and after a reboot.
- **Traffic tab**: per-app download / upload, split Wi-Fi / mobile, for today / 7 / 30 days
  (Android NetworkStats; the usage-access permission is granted automatically through root).
- **Strict (whitelist) mode**: Apps tab / Settings switch / Quick Settings tile. Only apps marked
  *Allow* (plus Aduana itself and system UIDs < 10000) can reach the network.
- **Screen-off rules**: any rule can be limited to the time the screen is off (the app keeps a
  foreground service while such rules exist).
- **Ports tab**: sockets each app has open (TCP LISTEN / unconnected UDP), flagging the ones
  reachable from the network vs. loopback-only.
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

- Domain rules are IP-based under the hood (see limits above); there is no DNS sinkhole.
- No URL-path filtering (would require TLS interception).
- Notifications are *after the fact* (the first connection is not held back).
- NFLOG helper is arm64 only and needs `CONFIG_NETFILTER_NETLINK_LOG` + `xt_NFLOG` + `xt_conntrack`
  in the kernel; the Rules tab shows the helper state.
- Counters only work when every iptables command applied cleanly (otherwise line numbers could
  shift, so they are hidden).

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
