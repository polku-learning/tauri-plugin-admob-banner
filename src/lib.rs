//! # tauri-plugin-admob-banner
//!
//! A minimal Tauri 2 plugin for Android and iOS AdMob banner ads with UMP consent flow.
//!
//! Features:
//! - Banner ads (bottom placement, large anchored adaptive sizing on Android & iOS)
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

/// Event emitted to the frontend whenever the banner height changes (show, rotation, hide).
/// Payload is the logical height in dp/pt (`f64`), or `0.0` when hidden.
pub const BANNER_HEIGHT_EVENT: &str = "admob-banner-height";

/// Sanitize a reported banner height so non-finite or negative values collapse to `0.0`.
#[cfg_attr(not(any(mobile, test)), allow(dead_code))]
pub(crate) fn sanitize_banner_height(height: f64) -> f64 {
    if height.is_finite() && height > 0.0 {
        height
    } else {
        0.0
    }
}

#[cfg(any(mobile, test))]
async fn run_blocking<T, F>(f: F) -> Result<T>
where
    T: Send + 'static,
    F: FnOnce() -> Result<T> + Send + 'static,
{
    tauri::async_runtime::spawn_blocking(f).await?
}

/// Initialize the Google Mobile Ads SDK and run the UMP consent flow.
/// Returns `true` if ads can be requested after consent.
#[tauri::command]
async fn initialize<R: Runtime>(
    app: tauri::AppHandle<R>,
    _test_device_ids: Option<Vec<String>>,
) -> std::result::Result<bool, Error> {
    #[cfg(mobile)]
    {
        run_blocking(move || {
            let admob = app
                .try_state::<AdmobBanner<R>>()
                .ok_or(Error::Unsupported)?;
            admob.initialize()
        })
        .await
    }
    #[cfg(not(mobile))]
    {
        let _ = app;
        Err(Error::Unsupported)
    }
}

/// Show a banner ad at the bottom of the screen.
/// Returns the logical banner height in dp/pt (CSS pixels).
#[tauri::command]
async fn show_banner<R: Runtime>(
    app: tauri::AppHandle<R>,
    ad_unit_id: String,
) -> std::result::Result<f64, Error> {
    #[cfg(mobile)]
    {
        run_blocking(move || {
            let admob = app
                .try_state::<AdmobBanner<R>>()
                .ok_or(Error::Unsupported)?;
            admob.show_banner(ad_unit_id)
        })
        .await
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
        run_blocking(move || {
            let admob = app
                .try_state::<AdmobBanner<R>>()
                .ok_or(Error::Unsupported)?;
            admob.hide_banner()
        })
        .await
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
        run_blocking(move || {
            let admob = app
                .try_state::<AdmobBanner<R>>()
                .ok_or(Error::Unsupported)?;
            admob.can_request_ads()
        })
        .await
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
        run_blocking(move || {
            let admob = app
                .try_state::<AdmobBanner<R>>()
                .ok_or(Error::Unsupported)?;
            admob.privacy_options_required()
        })
        .await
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
        run_blocking(move || {
            let admob = app
                .try_state::<AdmobBanner<R>>()
                .ok_or(Error::Unsupported)?;
            admob.show_privacy_options()
        })
        .await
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::{Arc, Condvar, Mutex};
    use std::time::Duration;

    #[test]
    fn sanitize_banner_height_accepts_positive_finite_values() {
        assert_eq!(sanitize_banner_height(50.0), 50.0);
        assert_eq!(sanitize_banner_height(64.5), 64.5);
    }

    #[test]
    fn sanitize_banner_height_clamps_non_positive_and_non_finite_to_zero() {
        assert_eq!(sanitize_banner_height(0.0), 0.0);
        assert_eq!(sanitize_banner_height(-10.0), 0.0);
        assert_eq!(sanitize_banner_height(f64::NAN), 0.0);
        assert_eq!(sanitize_banner_height(f64::INFINITY), 0.0);
        assert_eq!(sanitize_banner_height(f64::NEG_INFINITY), 0.0);
    }

    #[cfg(not(mobile))]
    #[test]
    fn plugin_initializes_on_desktop() {
        let app = tauri::test::mock_builder()
            .plugin(init())
            .build(tauri::test::mock_context(tauri::test::noop_assets()))
            .expect("plugin should build with mock app");
        let _handle = app.handle();
    }

    #[cfg(not(mobile))]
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

    #[test]
    fn blocking_bridge_calls_do_not_starve_concurrent_async_tasks() {
        tauri::async_runtime::block_on(async {
            let worker_count = std::thread::available_parallelism()
                .map(|n| n.get())
                .unwrap_or(4);
            let blocking_calls = worker_count + 2;

            let started = Arc::new((Mutex::new(0usize), Condvar::new()));
            let release = Arc::new((Mutex::new(false), Condvar::new()));

            let mut handles = Vec::with_capacity(blocking_calls);
            for _ in 0..blocking_calls {
                let started = Arc::clone(&started);
                let release = Arc::clone(&release);
                handles.push(tauri::async_runtime::spawn(async move {
                    run_blocking(move || {
                        {
                            let (lock, cvar) = &*started;
                            let mut count = lock.lock().unwrap();
                            *count += 1;
                            cvar.notify_all();
                        }

                        let (lock, cvar) = &*release;
                        let guard = lock.lock().unwrap();
                        let (guard, _) = cvar
                            .wait_timeout_while(guard, Duration::from_secs(3), |released| {
                                !*released
                            })
                            .unwrap();
                        Ok(*guard)
                    })
                    .await
                }));
            }

            {
                let (lock, cvar) = &*started;
                let guard = lock.lock().unwrap();
                let (guard, _) = cvar
                    .wait_timeout_while(guard, Duration::from_secs(3), |count| {
                        *count < blocking_calls
                    })
                    .unwrap();
                assert_eq!(
                    *guard, blocking_calls,
                    "all blocking bridge calls should start concurrently on the blocking pool"
                );
            }

            let release_clone = Arc::clone(&release);
            let concurrent_task = tauri::async_runtime::spawn(async move {
                let (lock, cvar) = &*release_clone;
                let mut released = lock.lock().unwrap();
                *released = true;
                cvar.notify_all();
                true
            });

            assert!(
                concurrent_task.await.expect("concurrent async task should not panic"),
                "concurrent async task should complete while blocking bridge calls are waiting"
            );

            for handle in handles {
                let signaled = handle
                    .await
                    .expect("outer task should join")
                    .expect("blocking bridge call should succeed");
                assert!(
                    signaled,
                    "blocking bridge call timed out instead of being released by concurrent async task"
                );
            }
        });
    }

    #[test]
    fn blocking_bridge_panic_propagates_as_tauri_error() {
        tauri::async_runtime::block_on(async {
            let result = run_blocking(|| -> Result<()> {
                panic!("simulated mobile bridge panic");
            })
            .await;

            assert!(
                matches!(result, Err(Error::Tauri(_))),
                "expected Error::Tauri on join failure, got: {result:?}"
            );
        });
    }

    #[test]
    fn blocking_bridge_propagates_ok_and_plugin_errors() {
        tauri::async_runtime::block_on(async {
            let ok_result = run_blocking(|| Ok(true)).await;
            assert!(matches!(ok_result, Ok(true)));

            let err_result = run_blocking(|| Err::<bool, _>(Error::Admob("test failure".into()))).await;
            assert!(matches!(err_result, Err(Error::Admob(msg)) if msg == "test failure"));
        });
    }
}
