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
To publish signed APKs with `throne-update.json` for in-app auto-updates, configure these repository secrets in `vlad-sumkin/ThroneDPI`:
- `SIGNING_KEYSTORE_B64` (base64-encoded release `.jks`/`.keystore`)
- `SIGNING_STORE_PASSWORD`
- `SIGNING_KEY_ALIAS`
- `SIGNING_KEY_PASSWORD`

Until those secrets are set, `upstream-sync.yml` uploads unsigned APKs as workflow artifacts only.
