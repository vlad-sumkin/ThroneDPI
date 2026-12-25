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
- First **signed** GitHub Release: https://github.com/vlad-sumkin/ThroneDPI/releases/tag/v2.1.2-dpi.8 (CI run https://github.com/vlad-sumkin/ThroneDPI/actions/runs/51317197478)
  - Assets: `Throne-2.1.2-arm64-v8a.apk`, `Throne-2.1.2-armeabi-v7a.apk`, `Throne-2.1.2-x86_64.apk`, `SHA256SUMS`, `throne-update.json`
  - Built & signed cleanly with `Lycurgus Mods` (`lycurgus.p12`, alias `lycurgus`); includes `profiles.json`, `VpnService` `usedAllowList` fix, auto start/stop on connect & subscriptions, and clean UI without "Golden".
