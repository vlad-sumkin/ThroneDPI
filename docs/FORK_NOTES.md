# ThroneDPI — Fork Notes & Architecture

## Goal
Fork of `throneproj/ThroneForAndroid` (`vlad-sumkin/ThroneDPI`, package `com.nb4a.throne.dpi`) with built-in non-root **Igareck Anti-DPI** (`nfqws2` + Lua 5.4 + lwIP + TAP via Wireless Debugging / USB ADB, UID 2000), automatic selection of the best **Golden** strategy (`T1`–`T45`), full subscription/outbound routing through Anti-DPI, automatic daily upstream sync, and self-updating from `vlad-sumkin/ThroneDPI`.

## Architecture
- **`:antidpi` Gradle library module** (`antidpi/`): isolates Igareck's headless engine (`nfqws2`, `lua`, `lwip`, `spake2`, `libadb-android`, `ProxyService`, `AdbActivationService`, `PacketBridge`, `EmbeddedAdb`, `TapSession`, `Catalogue`, `PacketCommand`, `AntiDpiEngine` facade) away from upstream Throne code.
- **Minimal upstream touchpoints**:
  - `nb4a.properties` — `PACKAGE_NAME=com.nb4a.throne.dpi`
  - `settings.gradle.kts` / `app/build.gradle.kts` — include & depend on `:antidpi`
  - `SagerNet.kt` — `AntiDpiEngine.init(this)`
  - `DataStore.kt` — 5 `antiDpi*` settings (`anti_dpi_enabled`, `anti_dpi_auto_select`, `anti_dpi_strategy`, `anti_dpi_port`, `anti_dpi_udp`)
  - `CoreConfigs.kt` — post-process generated `sing-box` / `xray` JSON via `AntiDpiConfigPatcher` when Anti-DPI is active
  - `Nets.kt` — route `httpGet()` subscription fetches through `127.0.0.1:<antiDpiPort>` SOCKS5 when Anti-DPI is active
  - `VpnService.kt` — exclude `com.android.shell` (UID 2000) when Anti-DPI is active so TAP traffic never loops
  - `global_preferences.xml` — add **ANTI-DPI** settings entry (`AntiDpiSettingsFragment`)
  - `UpdateChecker.kt` / `AboutFragment.kt` — point to `vlad-sumkin/ThroneDPI`
- **ThroneDPI-owned package**: `app/src/main/java/io/nekohasekai/sagernet/antidpi/` (`AntiDpiManager.kt`, `AntiDpiConfigPatcher.kt`, `AntiDpiSettingsFragment.kt`).

## Release Signing Secrets (GitHub Actions)
Configured in `vlad-sumkin/ThroneDPI` repository secrets using the reusable `Lycurgus Mods` RSA 2048-bit certificate (valid `2023-12-31` → `2048-12-24`, SHA-256 `53:59:42:96:24:0D:17:C5:76:00:54:B9:73:90:C5:DA:6E:2D:B4:A1:08:D4:58:5B:EC:2A:D3:8A:AE:7E:53:A0`), converted locally to PKCS12 (`lycurgus.p12`, alias `lycurgus`, stored outside git in `~/.config/android-signing/lycurgus/` with `chmod 600`; reusable helper `~/.config/android-signing/upload-github-secrets.py`):
- `SIGNING_KEYSTORE_B64`
- `SIGNING_STORE_PASSWORD`
- `SIGNING_KEY_ALIAS`
- `SIGNING_KEY_PASSWORD`

## Verified Status
- Latest signed release: https://github.com/vlad-sumkin/ThroneDPI/releases/tag/v2.2.2-dpi.24 (CI run https://github.com/vlad-sumkin/ThroneDPI/actions/runs/53176368128, `versionCode=122024`, `coreRef=6e8d1ad539ff29fdcc7d12f610aa85592ac34b83`)
  - Merged upstream `throneproj/ThroneForAndroid` `v2.2.2` (desktop Throne theme redesign, Bar style, copy/paste routing rules, DNS editor, Clash Naive import, single XHTTP Extra JSON, Root IPv6 hotspot fix, updater button fix).
  - Disabled upstream-only `FEED` (`https://throneproj.github.io/updates-android.json`) in `UpdateChecker.kt` so updates continue to come exclusively from `vlad-sumkin/ThroneDPI`.
  - Enabled automatic resolution of trivial `nb4a.properties` (keeping `PACKAGE_NAME=com.nb4a.throne.dpi`) and `README.md` (keeping `--ours`) merge conflicts in `.github/workflows/upstream-sync.yml`.
  - Previous merge `v2.2.0`: resolved 5 conflicts (`README.md`, `nb4a.properties`, `VpnService.kt`, `CoreConfigs.kt`, `Nets.kt`), adapted `AntiDpiProbe.kt` (`groupDao.allGroups().flatMap { proxyDao.getByGroup(it.id) }`), and stopped Anti-DPI inside `BaseService.pauseOn()`.
  - Includes: 2-stage TLS SNI tournament + Top-5 picker, Wi-Fi/Mobile strategy memory, subscription failover, quick check, QUIC `Q1`–`Q5`, battery optimization row (AntiDPI v2.2), post-reboot Wi-Fi recovery, and auto start/stop on connect & subscriptions.
  - Upstream sync (`upstream-sync.yml`): daily `schedule` tracks **only** new stable release tags (`releases/latest`) from `throneproj/ThroneForAndroid`.
  - Repo description & Russian `README.md` published on GitHub.
