//! # tauri-plugin-admob-banner
//!
//! A minimal Tauri 2 plugin for Android and iOS AdMob banner ads with UMP consent flow.
//!
//! Features:
//! - Banner ads (bottom placement)
//! - UMP (User Messaging Platform) consent flow
//! - Google Mobile Ads SDK 25.4.0 / UMP SDK 4.0.0 (Android), GMA 13.x / UMP 3.x (iOS)
//! - Android / iOS (desktop returns `Unsupported`)
//!
//! ## Usage
//!
//! ```rust,ignore
//! tauri::Builder::default()
//!     .plugin(tauri_plugin_admob_banner::init())
//!     .run(tauri::generate_context!())
//!     .expect("error while running tauri application");
//! ```

mod error;
#[cfg(mobile)]
mod mobile;
mod models;

pub use error::{Error, Result};

#[cfg(mobile)]
use mobile::AdmobBanner;

use tauri::{plugin::TauriPlugin, Runtime};

#[cfg(mobile)]
use tauri::Manager;

/// Initialize the Google Mobile Ads SDK and run the UMP consent flow.
/// Returns `true` if ads can be requested after consent.
#[tauri::command]
async fn initialize<R: Runtime>(
    app: tauri::AppHandle<R>,
    _test_device_ids: Option<Vec<String>>,
) -> std::result::Result<bool, Error> {
    #[cfg(mobile)]
    {
        let admob = app
            .try_state::<AdmobBanner<R>>()
            .ok_or(Error::Unsupported)?;
        admob.initialize()
    }
    #[cfg(not(mobile))]
    {
        let _ = app;
        Err(Error::Unsupported)
    }
}

/// Show a banner ad at the bottom of the screen.
#[tauri::command]
async fn show_banner<R: Runtime>(
    app: tauri::AppHandle<R>,
    ad_unit_id: String,
) -> std::result::Result<(), Error> {
    #[cfg(mobile)]
    {
        let admob = app
            .try_state::<AdmobBanner<R>>()
            .ok_or(Error::Unsupported)?;
        admob.show_banner(ad_unit_id)
    }
    #[cfg(not(mobile))]
    {
        let _ = (app, ad_unit_id);
        Err(Error::Unsupported)
    }
}

/// Hide and destroy the banner ad.
#[tauri::command]
async fn hide_banner<R: Runtime>(
    app: tauri::AppHandle<R>,
) -> std::result::Result<(), Error> {
    #[cfg(mobile)]
    {
        let admob = app
            .try_state::<AdmobBanner<R>>()
            .ok_or(Error::Unsupported)?;
        admob.hide_banner()
    }
    #[cfg(not(mobile))]
    {
        let _ = app;
        Err(Error::Unsupported)
    }
}

/// Check whether consent has been obtained and ads can be requested.
#[tauri::command]
async fn can_request_ads<R: Runtime>(
    app: tauri::AppHandle<R>,
) -> std::result::Result<bool, Error> {
    #[cfg(mobile)]
    {
        let admob = app
            .try_state::<AdmobBanner<R>>()
            .ok_or(Error::Unsupported)?;
        admob.can_request_ads()
    }
    #[cfg(not(mobile))]
    {
        let _ = app;
        Err(Error::Unsupported)
    }
}

/// Check if the privacy options form should be shown.
#[tauri::command]
async fn privacy_options_required<R: Runtime>(
    app: tauri::AppHandle<R>,
) -> std::result::Result<bool, Error> {
    #[cfg(mobile)]
    {
        let admob = app
            .try_state::<AdmobBanner<R>>()
            .ok_or(Error::Unsupported)?;
        admob.privacy_options_required()
    }
    #[cfg(not(mobile))]
    {
        let _ = app;
        Err(Error::Unsupported)
    }
}

/// Show the privacy options form (UMP).
#[tauri::command]
async fn show_privacy_options<R: Runtime>(
    app: tauri::AppHandle<R>,
) -> std::result::Result<(), Error> {
    #[cfg(mobile)]
    {
        let admob = app
            .try_state::<AdmobBanner<R>>()
            .ok_or(Error::Unsupported)?;
        admob.show_privacy_options()
    }
    #[cfg(not(mobile))]
    {
        let _ = app;
        Err(Error::Unsupported)
    }
}

/// Initialize the plugin.
pub fn init<R: Runtime>() -> TauriPlugin<R> {
    tauri::plugin::Builder::new("admob-banner")
        .invoke_handler(tauri::generate_handler![
            initialize,
            show_banner,
            hide_banner,
            can_request_ads,
            privacy_options_required,
            show_privacy_options,
        ])
        .setup(|app, api| {
            #[cfg(mobile)]
            {
                match mobile::init(app, api) {
                    Ok(admob) => {
                        app.manage(admob);
                    }
                    Err(err) => {
                        eprintln!(
                            "tauri-plugin-admob-banner: mobile plugin init failed ({err}); commands will return Error::Unsupported"
                        );
                    }
                }
            }
            #[cfg(not(mobile))]
            {
                let _ = (app, api);
            }
            Ok(())
        })
        .build()
}

#[cfg(all(test, not(mobile)))]
mod tests {
    use super::*;

    #[test]
    fn plugin_initializes_on_desktop() {
        let app = tauri::test::mock_builder()
            .plugin(init())
            .build(tauri::test::mock_context(tauri::test::noop_assets()))
            .expect("plugin should build with mock app");
        let _handle = app.handle();
    }

    #[test]
    fn desktop_commands_return_unsupported() {
        let app = tauri::test::mock_app();
        let handle = app.handle().clone();

        tauri::async_runtime::block_on(async move {
            assert!(matches!(
                initialize(handle.clone(), None).await,
                Err(Error::Unsupported)
            ));
            assert!(matches!(
                show_banner(handle.clone(), "ca-app-pub-test/123".into()).await,
                Err(Error::Unsupported)
            ));
            assert!(matches!(
                hide_banner(handle.clone()).await,
                Err(Error::Unsupported)
            ));
            assert!(matches!(
                can_request_ads(handle.clone()).await,
                Err(Error::Unsupported)
            ));
            assert!(matches!(
                privacy_options_required(handle.clone()).await,
                Err(Error::Unsupported)
            ));
            assert!(matches!(
                show_privacy_options(handle).await,
                Err(Error::Unsupported)
            ));
        });
    }
}
