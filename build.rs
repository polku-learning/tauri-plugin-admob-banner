const COMMANDS: &[&str] = &[
    "initialize",
    "show_banner",
    "hide_banner",
    "can_request_ads",
    "privacy_options_required",
    "show_privacy_options",
];

fn main() {
    let target_os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();

    // `tauri_plugin::Builder::ios_path` delegates to `swift-rs` (`swift build`) whenever
    // `ios/Package.swift` exists. However, `swift build` on macOS cannot resolve iOS-only
    // `.xcframework` binary targets (`GoogleMobileAds` and `UserMessagingPlatform`), failing
    // with `no such module 'GoogleMobileAds'`. On macOS hosts targeting iOS, we therefore
    // copy `.tauri/tauri-api` and compile `ios/Package.swift` with `xcodebuild`, which
    // natively resolves iOS XCFramework slices.
    #[cfg(target_os = "macos")]
    let use_xcodebuild_for_ios = target_os == "ios" && std::env::var_os("DOCS_RS").is_none();
    #[cfg(not(target_os = "macos"))]
    let use_xcodebuild_for_ios = false;

    let mut builder = tauri_plugin::Builder::new(COMMANDS).android_path("android");
    if !use_xcodebuild_for_ios {
        builder = builder.ios_path("ios");
    }
    builder.build();

    #[cfg(target_os = "macos")]
    if use_xcodebuild_for_ios {
        ios_build::build_ios_swift_package();
    }

    let _ = target_os;
}

#[cfg(target_os = "macos")]
mod ios_build {
    use std::fs;
    use std::path::{Path, PathBuf};
    use std::process::Command;

    const ADMOB_FRAMEWORKS: &[&str] = &[
        "GoogleMobileAds",
        "UserMessagingPlatform",
        "AdSupport",
        "AudioToolbox",
        "AVFoundation",
        "CFNetwork",
        "CoreGraphics",
        "CoreMedia",
        "CoreTelephony",
        "CoreVideo",
        "Foundation",
        "JavaScriptCore",
        "MarketplaceKit",
        "MediaPlayer",
        "MessageUI",
        "MobileCoreServices",
        "Network",
        "QuartzCore",
        "SafariServices",
        "Security",
        "StoreKit",
        "SystemConfiguration",
        "UIKit",
        "WebKit",
    ];

    pub fn build_ios_swift_package() {
        let manifest_dir = PathBuf::from(
            std::env::var("CARGO_MANIFEST_DIR").expect("missing CARGO_MANIFEST_DIR"),
        );
        let ios_dir = manifest_dir.join("ios");
        let tauri_library_path = PathBuf::from(
            std::env::var("DEP_TAURI_IOS_LIBRARY_PATH").expect(
                "missing `DEP_TAURI_IOS_LIBRARY_PATH` environment variable. Make sure `tauri` is a dependency of the plugin.",
            ),
        );

        let tauri_api_dest = manifest_dir.join(".tauri").join("tauri-api");
        let _ = fs::remove_dir_all(&tauri_api_dest);
        copy_dir(&tauri_library_path, &tauri_api_dest, &[".build", "Package.resolved", "Tests"])
            .expect("failed to copy tauri-api to .tauri/tauri-api");

        println!("cargo:rerun-if-changed={}", ios_dir.join("Package.swift").display());
        println!("cargo:rerun-if-changed={}", ios_dir.join("Sources").display());

        let target = std::env::var("TARGET").expect("missing TARGET");
        let (sdk, arch, destination) = match target.as_str() {
            "aarch64-apple-ios" => ("iphoneos", "arm64", "generic/platform=iOS"),
            "aarch64-apple-ios-sim" => {
                ("iphonesimulator", "arm64", "generic/platform=iOS Simulator")
            }
            "x86_64-apple-ios" => {
                ("iphonesimulator", "x86_64", "generic/platform=iOS Simulator")
            }
            _ => return,
        };

        let configuration = if std::env::var("DEBUG").as_deref() == Ok("true") {
            "Debug"
        } else {
            "Release"
        };

        let pkg_name = std::env::var("CARGO_PKG_NAME").expect("missing CARGO_PKG_NAME");
        let out_dir = PathBuf::from(std::env::var("OUT_DIR").expect("missing OUT_DIR"));
        let derived_data_path = out_dir.join(format!("derivedData-{pkg_name}"));

        let status = Command::new("xcodebuild")
            .args([
                "build",
                "-scheme",
                &pkg_name,
                "-destination",
                destination,
                "-configuration",
                configuration,
                "-sdk",
                sdk,
                "-derivedDataPath",
            ])
            .arg(&derived_data_path)
            .arg(format!("ARCHS={arch}"))
            .arg("ONLY_ACTIVE_ARCH=NO")
            .current_dir(&ios_dir)
            .env_remove("SDKROOT")
            .status()
            .expect("failed to execute xcodebuild");

        assert!(
            status.success(),
            "xcodebuild failed to compile iOS Swift package `{pkg_name}`"
        );

        let products_name = format!("{configuration}-{sdk}");
        let products_dir = derived_data_path
            .join("Build")
            .join("Products")
            .join(&products_name);

        // Release xcodebuild merges the plugin into a relocatable `.o` and localizes
        // `@_cdecl("init_plugin_admob_banner")`. Archive the unmerged `AdmobBannerPlugin.o`
        // and dependency objects instead so `_init_plugin_admob_banner` stays exported as
        // a global symbol in `lib<pkg_name>.a`.
        let plugin_obj = derived_data_path
            .join("Build")
            .join("Intermediates.noindex")
            .join(format!("{pkg_name}.build"))
            .join(&products_name)
            .join(format!("{pkg_name}.build"))
            .join("Objects-normal")
            .join(arch)
            .join("AdmobBannerPlugin.o");
        assert!(
            plugin_obj.is_file(),
            "AdMob plugin object file was not found at {}",
            plugin_obj.display()
        );

        let mut objects = vec![plugin_obj];
        for name in [
            "Tauri.o",
            "SwiftRs.o",
            "GoogleMobileAdsTarget.o",
            "UserMessagingPlatformTarget.o",
        ] {
            let path = products_dir.join(name);
            if path.is_file() {
                objects.push(path);
            }
        }

        let static_lib = products_dir.join(format!("lib{pkg_name}.a"));
        let tmp_lib = products_dir.join(format!("lib{pkg_name}.a.tmp"));
        let _ = fs::remove_file(&tmp_lib);

        let mut ar_cmd = Command::new("ar");
        ar_cmd.arg("rcs").arg(&tmp_lib);
        for object in &objects {
            ar_cmd.arg(object);
        }
        let ar_status = ar_cmd.status().expect("failed to run ar");
        assert!(
            ar_status.success(),
            "ar failed to archive {}",
            static_lib.display()
        );
        fs::rename(&tmp_lib, &static_lib).unwrap_or_else(|err| {
            panic!(
                "failed to replace {} with rebuilt archive: {err}",
                static_lib.display()
            );
        });

        println!("cargo:rustc-link-search=native={}", products_dir.display());
        println!("cargo:rustc-link-search=framework={}", products_dir.display());
        let pkg_frameworks = products_dir.join("PackageFrameworks");
        if pkg_frameworks.exists() {
            println!("cargo:rustc-link-search=framework={}", pkg_frameworks.display());
        }
        println!("cargo:rustc-link-lib=static={pkg_name}");
        for framework in ADMOB_FRAMEWORKS {
            println!("cargo:rustc-link-lib=framework={framework}");
        }
        for lib in ["sqlite3", "z", "c++"] {
            println!("cargo:rustc-link-lib={lib}");
        }
        println!("cargo:ios_products_dir={}", products_dir.display());
    }

    fn copy_dir(src: &Path, dst: &Path, ignore: &[&str]) -> std::io::Result<()> {
        fs::create_dir_all(dst)?;
        for entry in fs::read_dir(src)? {
            let entry = entry?;
            let name = entry.file_name();
            if ignore.iter().any(|ignored| name == *ignored) {
                continue;
            }
            let src_path = entry.path();
            let dst_path = dst.join(&name);
            if entry.file_type()?.is_dir() {
                copy_dir(&src_path, &dst_path, ignore)?;
            } else {
                fs::copy(&src_path, &dst_path)?;
                println!("cargo:rerun-if-changed={}", src_path.display());
            }
        }
        Ok(())
    }
}
