use crate::models::{BannerHeightResponse, ShowBannerArgs};
use crate::sanitize_banner_height;
use serde::de::DeserializeOwned;
#[cfg(any(target_os = "android", target_os = "ios"))]
use serde::Serialize;
#[cfg(any(target_os = "android", target_os = "ios"))]
use tauri::{
    ipc::{Channel, InvokeResponseBody},
    Emitter,
};
use tauri::{
    plugin::{PluginApi, PluginHandle},
    AppHandle, Runtime,
};

#[cfg(any(target_os = "android", target_os = "ios"))]
use crate::BANNER_HEIGHT_EVENT;

#[cfg(target_os = "android")]
const PLUGIN_IDENTIFIER: &str = "com.tontoko.admob_banner";

#[cfg(any(target_os = "android", target_os = "ios"))]
const NATIVE_BANNER_HEIGHT_EVENT: &str = "banner_height_changed";

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_admob_banner);

/// Mobile plugin handle — wraps the native `AdmobBannerPlugin`
/// (Kotlin on Android, Swift on iOS), or `None` on unsupported mobile targets.
pub struct AdmobBanner<R: Runtime>(pub Option<PluginHandle<R>>);

#[cfg(any(target_os = "android", target_os = "ios"))]
#[derive(Serialize)]
struct RegisterListenerArgs {
    event: String,
    handler: Channel,
}

/// Initializes the native plugin class (Kotlin on Android, Swift on iOS).
/// Unsupported mobile targets return an empty handle so plugin setup remains
/// non-fatal and commands return `Error::Unsupported` when invoked.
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

        Ok(AdmobBanner(Some(handle)))
    }

    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    {
        let _ = (app, api);
        Ok(AdmobBanner(None))
    }
}

impl<R: Runtime> AdmobBanner<R> {
    fn handle(&self) -> crate::Result<&PluginHandle<R>> {
        self.0.as_ref().ok_or(crate::Error::Unsupported)
    }

    pub fn initialize(&self) -> crate::Result<bool> {
        let v = self
            .handle()?
            .run_mobile_plugin::<serde_json::Value>("initialize", ())?;
        v.get("can_request_ads")
            .and_then(|b| b.as_bool())
            .ok_or_else(|| crate::Error::Admob("missing can_request_ads in response".into()))
    }

    pub fn show_banner(&self, ad_unit_id: String) -> crate::Result<f64> {
        let args = ShowBannerArgs { ad_unit_id };
        let resp = self
            .handle()?
            .run_mobile_plugin::<BannerHeightResponse>("show_banner", args)?;
        Ok(sanitize_banner_height(resp.height))
    }

    pub fn hide_banner(&self) -> crate::Result<()> {
        self.handle()?.run_mobile_plugin::<()>("hide_banner", ())?;
        Ok(())
    }

    pub fn can_request_ads(&self) -> crate::Result<bool> {
        let v = self
            .handle()?
            .run_mobile_plugin::<serde_json::Value>("can_request_ads", ())?;
        v.get("value")
            .and_then(|b| b.as_bool())
            .ok_or_else(|| crate::Error::Admob("missing value in response".into()))
    }

    pub fn privacy_options_required(&self) -> crate::Result<bool> {
        let v = self
            .handle()?
            .run_mobile_plugin::<serde_json::Value>("privacy_options_required", ())?;
        v.get("value")
            .and_then(|b| b.as_bool())
            .ok_or_else(|| crate::Error::Admob("missing value in response".into()))
    }

    pub fn show_privacy_options(&self) -> crate::Result<()> {
        self.handle()?
            .run_mobile_plugin::<()>("show_privacy_options", ())?;
        Ok(())
    }
}
