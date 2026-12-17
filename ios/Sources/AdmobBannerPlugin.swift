import Foundation
import GoogleMobileAds
import Tauri
import UIKit
import UserMessagingPlatform
import WebKit

/// `show_banner` arguments (contract: `{ adUnitId }`; the Rust side
/// serializes the field camelCase to match the native arg classes).
struct ShowBannerArgs: Decodable {
  let adUnitId: String
}

/// iOS implementation of the AdMob banner plugin. Mirrors the Android
/// (Kotlin) `AdmobBannerPlugin` command for command:
///
/// - `initialize` runs the UMP consent flow
///   (`requestConsentInfoUpdate` + `ConsentForm.loadAndPresentIfRequired`) and
///   starts the Google Mobile Ads SDK in parallel, resolving
///   `{ can_request_ads: Bool }` once the consent step settles. Like the
///   Kotlin side, consent errors do not reject — the invoke resolves with
///   whatever `canRequestAds` reports at that point.
/// - `show_banner` replaces any existing banner with an anchored adaptive
///   banner pinned to the bottom of the root view, above the safe area.
/// - `hide_banner` removes and releases the banner.
/// - `can_request_ads` / `privacy_options_required` resolve `{ value: Bool }`.
/// - `show_privacy_options` presents the UMP privacy options form.
///
/// The Tauri plugin manager dispatches commands on a background queue, so
/// every command hops to the main queue before touching UIKit, the Google
/// Mobile Ads SDK or plugin state; all stored properties are therefore
/// main-queue-confined.
class AdmobBannerPlugin: Plugin {
  /// The live banner view, if any. A new `show_banner` replaces it.
  private var bannerView: BannerView?
  /// Ad unit of the current banner, kept so an orientation change can
  /// rebuild the banner (the adaptive size depends on the width).
  private var currentAdUnitId: String?

  /// Weak on purpose: the WebView is owned by the Tauri runtime.
  private weak var webView: WKWebView?

  deinit {
    NotificationCenter.default.removeObserver(self)
  }

  /// Called by the Tauri plugin manager when the WebView is created;
  /// captures the WebView as a fallback anchor for the banner container.
  @objc public override func load(webview: WKWebView) {
    self.webView = webview
    NotificationCenter.default.removeObserver(
      self,
      name: UIDevice.orientationDidChangeNotification,
      object: nil
    )
    NotificationCenter.default.addObserver(
      self,
      selector: #selector(orientationDidChange),
      name: UIDevice.orientationDidChangeNotification,
      object: nil
    )
  }

  // MARK: - Commands

  @objc public func initialize(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      guard let self else {
        invoke.reject("plugin deallocated")
        return
      }

      let parameters = RequestParameters()
      parameters.isTaggedForUnderAgeOfConsent = false

      let consentInformation = ConsentInformation.shared
      consentInformation.requestConsentInfoUpdate(with: parameters) { _ in
        // UMP delivers its callbacks on the main queue; hop anyway so all
        // state access stays main-queue-confined. Both the success and the
        // error path resolve with the current `canRequestAds`, exactly
        // like the Kotlin implementation.
        DispatchQueue.main.async {
          if consentInformation.formStatus == .available,
            let viewController = self.presentingViewController()
          {
            ConsentForm.loadAndPresentIfRequired(from: viewController) { _ in
              invoke.resolve(["can_request_ads": consentInformation.canRequestAds])
            }
          } else {
            invoke.resolve(["can_request_ads": consentInformation.canRequestAds])
          }
        }
      }

      // Mirrors the Kotlin side: the GMA SDK start is kicked off
      // immediately, in parallel with the consent flow, and its
      // completion is not awaited before resolving.
      MobileAds.shared.start { _ in }
    }
  }

  @objc public func show_banner(_ invoke: Invoke) throws {
    let args: ShowBannerArgs
    do {
      args = try invoke.parseArgs(ShowBannerArgs.self)
    } catch {
      invoke.reject("Failed to show banner: \(error.localizedDescription)")
      return
    }

    DispatchQueue.main.async { [weak self] in
      guard let self else {
        invoke.reject("plugin deallocated")
        return
      }
      guard let container = self.containerView() else {
        invoke.reject("Failed to show banner: no view available to attach the banner")
        return
      }
      let height = self.showBanner(adUnitId: args.adUnitId, in: container)
      invoke.resolve(["height": height])
    }
  }

  @objc public func hide_banner(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      self?.hideBanner(emitEvent: true)
      invoke.resolve()
    }
  }

  @objc public func can_request_ads(_ invoke: Invoke) throws {
    DispatchQueue.main.async {
      invoke.resolve(["value": ConsentInformation.shared.canRequestAds])
    }
  }

  @objc public func privacy_options_required(_ invoke: Invoke) throws {
    DispatchQueue.main.async {
      invoke.resolve([
        "value": ConsentInformation.shared.privacyOptionsRequirementStatus
          == .required
      ])
    }
  }

  @objc public func show_privacy_options(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      // Mirrors the Kotlin side: with no view controller to present from
      // there is nothing to show, and the invoke simply resolves.
      guard let self, let viewController = self.presentingViewController() else {
        invoke.resolve()
        return
      }
      ConsentForm.presentPrivacyOptionsForm(from: viewController) { _ in
        invoke.resolve()
      }
    }
  }

  // MARK: - Banner lifecycle (main queue only)

  private func safeAreaWidth(in container: UIView) -> CGFloat {
    let layoutWidth = container.safeAreaLayoutGuide.layoutFrame.width
    if layoutWidth > 0 {
      return layoutWidth
    }
    let insetWidth =
      container.bounds.width - container.safeAreaInsets.left - container.safeAreaInsets.right
    if insetWidth > 0 {
      return insetWidth
    }
    return UIScreen.main.bounds.width
  }

  @discardableResult
  private func showBanner(adUnitId: String, in container: UIView) -> Double {
    hideBanner(emitEvent: false)
    currentAdUnitId = adUnitId

    // Anchored adaptive size for the current orientation, sized from the
    // horizontal safe area width so landscape cutouts/notches are respected.
    let width = safeAreaWidth(in: container)
    let adSize = largeAnchoredAdaptiveBanner(width: width)
    let height = Double(adSize.size.height)

    let banner = BannerView(adSize: adSize)
    banner.adUnitID = adUnitId
    banner.rootViewController = presentingViewController()
    banner.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(banner)

    // Keep the banner within horizontal and bottom safe areas (clear of
    // notches, Dynamic Island, and the home indicator).
    NSLayoutConstraint.activate([
      banner.leadingAnchor.constraint(equalTo: container.safeAreaLayoutGuide.leadingAnchor),
      banner.trailingAnchor.constraint(equalTo: container.safeAreaLayoutGuide.trailingAnchor),
      banner.bottomAnchor.constraint(equalTo: container.safeAreaLayoutGuide.bottomAnchor),
      banner.heightAnchor.constraint(equalToConstant: adSize.size.height),
    ])
    bannerView = banner

    banner.load(Request())
    emitBannerHeight(height)
    return height
  }

  private func hideBanner(emitEvent: Bool = true) {
    bannerView?.removeFromSuperview()
    bannerView = nil
    currentAdUnitId = nil
    if emitEvent {
      emitBannerHeight(0.0)
    }
  }

  private func emitBannerHeight(_ height: Double) {
    let payload: JSObject = ["height": height]
    trigger("banner_height_changed", data: payload)
  }

  /// The anchored adaptive size depends on the current safe area width, so
  /// a rotation rebuilds the banner with the same ad unit once the new
  /// layout has settled.
  @objc private func orientationDidChange() {
    DispatchQueue.main.async { [weak self] in
      guard let self,
        let banner = self.bannerView,
        let adUnitId = self.currentAdUnitId,
        let container = banner.superview
      else {
        return
      }
      let width = self.safeAreaWidth(in: container)
      if abs(banner.adSize.size.width - width) > 1 {
        self.showBanner(adUnitId: adUnitId, in: container)
      }
    }
  }

  // MARK: - View lookup

  /// View controller used to present UMP forms: the Tauri plugin
  /// manager's view controller, falling back to the root of the window
  /// hosting the WebView.
  private func presentingViewController() -> UIViewController? {
    if let viewController = manager.viewController {
      return viewController
    }
    return webView?.window?.rootViewController
  }

  /// View the banner is attached to: the Tauri root view, falling back
  /// to the WebView's superview (captured in `load(webview:)`).
  private func containerView() -> UIView? {
    if let view = manager.viewController?.view {
      return view
    }
    return webView?.superview
  }
}

/// Exported C symbol registered by the Rust core through
/// `register_ios_plugin(init_plugin_admob_banner)`
/// (`tauri::ios_plugin_binding!`).
@_cdecl("init_plugin_admob_banner")
func initPlugin() -> Plugin {
  return AdmobBannerPlugin()
}
