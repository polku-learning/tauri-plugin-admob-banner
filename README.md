# tauri-plugin-admob-banner

A minimal **Tauri 2** plugin for **Android and iOS AdMob banner ads** with **UMP consent flow**.

## Features

- 🏷️ Banner ads (bottom placement, large anchored adaptive sizing on Android & iOS, logical height events)
- 🔒 UMP (User Messaging Platform) GDPR consent flow with native consent gating
- 📦 Google Mobile Ads SDK 25.4.0 / UMP SDK 4.0.0 (Android), GMA 13.x / UMP 3.x (iOS)
- 🤖🍎 Android & iOS (desktop returns `Unsupported`)

## Why?

Existing Tauri AdMob plugins either:
- Ship outdated GMA/UMP SDK versions
- Include unnecessary ad formats (interstitial, rewarded) when you only need banners
- Lack proper UMP consent flow for Google Play compliance

This plugin is banner-only, always uses the latest GMA/UMP SDK, and has the UMP consent flow built in.

## Installation

### Rust

```toml
# Cargo.toml
[dependencies]
tauri-plugin-admob-banner = "0.1"
```

### Tauri Builder

```rust
tauri::Builder::default()
    .plugin(tauri_plugin_admob_banner::init())
    .run(tauri::generate_context!())
    .expect("error while running tauri application");
```

### Tauri 2 Capability / Permissions

Tauri 2 requires the app to explicitly grant plugin permissions for the window
that calls the plugin. Add the default permission set to the capability file
for the window that uses the banner (for example,
`src-tauri/capabilities/default.json`):

```json
{
  "permissions": [
    "admob-banner:default"
  ]
}
```

`admob-banner:default` enables the six plugin commands used by this README
(`initialize`, `show_banner`, `hide_banner`, `can_request_ads`,
`privacy_options_required`, `show_privacy_options`). If you prefer least
privilege, grant only the specific `admob-banner:allow-*` permissions your app
needs.

### Android Manifest

Add your AdMob App ID to `AndroidManifest.xml`:

```xml
<meta-data
    android:name="com.google.android.gms.ads.APPLICATION_ID"
    android:value="ca-app-pub-XXXXXXXXXXXXXXXX~XXXXXXXXXX"/>
```

### iOS Info.plist

Add your AdMob App ID to the app's `Info.plist` (the Google Mobile Ads SDK
refuses to start without it):

```xml
<key>GADApplicationIdentifier</key>
<string>ca-app-pub-XXXXXXXXXXXXXXXX~XXXXXXXXXX</string>
<key>GADDelayAppMeasurementInit</key>
<true/>
```

This plugin never requests App Tracking Transparency authorization, so
`NSUserTrackingUsageDescription` is not required by the plugin itself.

## Usage

### Initialize (with UMP consent)

Call once at startup. This runs the UMP consent flow and initializes the GMA SDK once consent allows requesting ads.

```javascript
import { invoke } from '@tauri-apps/api/core';

const canRequestAds = await invoke('plugin:admob-banner|initialize');
// canRequestAds: boolean — whether consent was obtained
```

### Show Banner

```javascript
import { listen } from '@tauri-apps/api/event';

// Listen for banner height updates on rotation or hide (0 when hidden)
await listen('admob-banner-height', (event) => {
  const height = event.payload; // logical height in dp/pt (CSS pixels)
});

// Use Google's platform-appropriate test ad unit ID during development
const height = await invoke('plugin:admob-banner|show_banner', {
  adUnitId: 'ca-app-pub-3940256099942544/9214589741' // Android test ID
});
// height: number — logical banner height in dp/pt (CSS pixels)
```

### Hide Banner

```javascript
await invoke('plugin:admob-banner|hide_banner');
```

### Check Consent Status

```javascript
const canRequest = await invoke('plugin:admob-banner|can_request_ads');
const privacyRequired = await invoke('plugin:admob-banner|privacy_options_required');

if (privacyRequired) {
  await invoke('plugin:admob-banner|show_privacy_options');
}
```

## Permissions

| Permission | Required | Purpose |
|---|---|---|
| `INTERNET` | Yes | Ad loading |
| `ACCESS_NETWORK_STATE` | Yes | Ad loading |
| `AD_ID` | Auto-merged by GMA SDK | Advertising ID for ad personalization |

## License

MIT
