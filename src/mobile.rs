use serde::de::DeserializeOwned;
use serde::Serialize;
use tauri::{
    plugin::{PluginApi, PluginHandle},
    AppHandle, Runtime,
};

#[cfg(target_os = "android")]
const PLUGIN_IDENTIFIER: &str = "com.tontoko.admob_banner";

#[cfg(target_os = "ios")]
tauri::ios_plugin_binding!(init_plugin_admob_banner);

/// Mobile plugin handle — wraps the native `AdmobBannerPlugin`
/// (Kotlin on Android, Swift on iOS), or `None` on unsupported mobile targets.
pub struct AdmobBanner<R: Runtime>(pub Option<PluginHandle<R>>);

/// Arguments for the `show_banner` native command.
/// Field names must match the native arg classes (camelCase).
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ShowBannerArgs {
    ad_unit_id: String,
}

/// Initializes the native plugin class (Kotlin on Android, Swift on iOS).
/// Unsupported mobile targets return an empty handle so plugin setup remains
/// non-fatal and commands return `Error::Unsupported` when invoked.
pub fn init<R: Runtime, C: DeserializeOwned>(
    _app: &AppHandle<R>,
    api: PluginApi<R, C>,
) -> crate::Result<AdmobBanner<R>> {
    #[cfg(target_os = "android")]
    {
        let handle = api.register_android_plugin(PLUGIN_IDENTIFIER, "AdmobBannerPlugin")?;
        Ok(AdmobBanner(Some(handle)))
    }
    #[cfg(target_os = "ios")]
    {
        let handle = api.register_ios_plugin(init_plugin_admob_banner)?;
        Ok(AdmobBanner(Some(handle)))
    }
    #[cfg(not(any(target_os = "android", target_os = "ios")))]
    {
        let _ = api;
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

    pub fn show_banner(&self, ad_unit_id: String) -> crate::Result<()> {
        let args = ShowBannerArgs { ad_unit_id };
        self.handle()?.run_mobile_plugin::<()>("show_banner", args)?;
        Ok(())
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
