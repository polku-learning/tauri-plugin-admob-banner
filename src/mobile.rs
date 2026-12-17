use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use tauri::{
    ipc::{Channel, InvokeResponseBody},
    plugin::{PluginApi, PluginHandle},
    AppHandle, Emitter, Runtime,
};

use crate::{sanitize_banner_height, BANNER_HEIGHT_EVENT};

#[cfg(target_os = "android")]
const PLUGIN_IDENTIFIER: &str = "com.tontoko.admob_banner";

const NATIVE_BANNER_HEIGHT_EVENT: &str = "banner_height_changed";

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_admob_banner);

/// Mobile plugin handle — wraps the native `AdmobBannerPlugin`
/// (Kotlin on Android, Swift on iOS).
pub struct AdmobBanner<R: Runtime>(pub PluginHandle<R>);

/// Arguments for the `show_banner` native command.
/// Field names must match the native arg classes (camelCase).
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ShowBannerArgs {
    ad_unit_id: String,
}

#[derive(Serialize)]
struct RegisterListenerArgs {
    event: String,
    handler: Channel,
}

#[derive(Deserialize)]
struct BannerHeightResponse {
    height: f64,
}

/// Initializes the native plugin class (Kotlin on Android, Swift on iOS).
pub fn init<R: Runtime, C: DeserializeOwned>(
    app: &AppHandle<R>,
    api: PluginApi<R, C>,
) -> crate::Result<AdmobBanner<R>> {
    #[cfg(target_os = "android")]
    let handle = api.register_android_plugin(PLUGIN_IDENTIFIER, "AdmobBannerPlugin")?;

    #[cfg(target_os = "ios")]
    let handle = api.register_ios_plugin(init_plugin_admob_banner)?;

    #[cfg(any(target_os = "android", target_os = "ios"))]
    {
        let app_handle = app.clone();
        let channel = Channel::new(move |body| {
            if let InvokeResponseBody::Json(json) = body {
                if let Ok(payload) = serde_json::from_str::<BannerHeightResponse>(&json) {
                    let height = sanitize_banner_height(payload.height);
                    let _ = app_handle.emit(BANNER_HEIGHT_EVENT, height);
                }
            }
            Ok(())
        });

        let _ = handle.run_mobile_plugin::<()>(
            "registerListener",
            RegisterListenerArgs {
                event: NATIVE_BANNER_HEIGHT_EVENT.to_string(),
                handler: channel,
            },
        );

        Ok(AdmobBanner(handle))
    }

    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    {
        let _ = (app, api);
        Err(crate::Error::Unsupported)
    }
}

impl<R: Runtime> AdmobBanner<R> {
    pub fn initialize(&self) -> crate::Result<bool> {
        let v = self
            .0
            .run_mobile_plugin::<serde_json::Value>("initialize", ())?;
        v.get("can_request_ads")
            .and_then(|b| b.as_bool())
            .ok_or_else(|| crate::Error::Admob("missing can_request_ads in response".into()))
    }

    pub fn show_banner(&self, ad_unit_id: String) -> crate::Result<f64> {
        let args = ShowBannerArgs { ad_unit_id };
        let resp = self
            .0
            .run_mobile_plugin::<BannerHeightResponse>("show_banner", args)?;
        Ok(sanitize_banner_height(resp.height))
    }

    pub fn hide_banner(&self) -> crate::Result<()> {
        self.0.run_mobile_plugin::<()>("hide_banner", ())?;
        Ok(())
    }

    pub fn can_request_ads(&self) -> crate::Result<bool> {
        let v = self
            .0
            .run_mobile_plugin::<serde_json::Value>("can_request_ads", ())?;
        v.get("value")
            .and_then(|b| b.as_bool())
            .ok_or_else(|| crate::Error::Admob("missing value in response".into()))
    }

    pub fn privacy_options_required(&self) -> crate::Result<bool> {
        let v = self
            .0
            .run_mobile_plugin::<serde_json::Value>("privacy_options_required", ())?;
        v.get("value")
            .and_then(|b| b.as_bool())
            .ok_or_else(|| crate::Error::Admob("missing value in response".into()))
    }

    pub fn show_privacy_options(&self) -> crate::Result<()> {
        self.0.run_mobile_plugin::<()>("show_privacy_options", ())?;
        Ok(())
    }
}
