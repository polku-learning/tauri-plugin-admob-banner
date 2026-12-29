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

/// JSONEncoder payloads avoid Tauri's JSObject `jsonRepresentation` path,
/// which SIGSEGVs on this iOS Release Channel IPC.
private struct CanRequestAdsInitResponse: Encodable {
  let can_request_ads: Bool
}

private struct BoolValueResponse: Encodable {
  let value: Bool
}

private struct BannerHeightPayload: Encodable {
  let height: Double
}

/// iOS implementation of the AdMob banner plugin. Mirrors the Android
/// (Kotlin) `AdmobBannerPlugin` command for command with UMP consent gating,
/// anchored adaptive safe-area sizing, and logical banner height reporting.
class AdmobBannerPlugin: Plugin {
  private static let consentRequiredError =
    "UMP consent not yet obtained; call show_privacy_options first"

  /// The live banner view, if any. A new `show_banner` replaces it.
  private var bannerView: BannerView?
  /// Ad unit of the current banner, kept so an orientation change can
  /// rebuild the banner (the adaptive size depends on the safe-area width).
  private var currentAdUnitId: String?
  /// Tracks whether `initialize` has been called on this plugin instance.
  private var hasInitialized = false
  /// Ensures `MobileAds.shared.start` is invoked at most once and only after consent.
  private var isMobileAdsStarted = false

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

  private func startMobileAdsIfConsented() {
    if ConsentInformation.shared.canRequestAds && !isMobileAdsStarted {
      isMobileAdsStarted = true
      MobileAds.shared.start { _ in }
    }
  }

  // MARK: - Commands

  @objc public func initialize(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      guard let self else {
        invoke.reject("plugin deallocated")
        return
      }
      self.hasInitialized = true

      let parameters = RequestParameters()
      parameters.isTaggedForUnderAgeOfConsent = false

      let consentInformation = ConsentInformation.shared
      consentInformation.requestConsentInfoUpdate(with: parameters) { [weak self] _ in
        DispatchQueue.main.async {
          guard let self else {
            invoke.resolve(CanRequestAdsInitResponse(can_request_ads: false))
            return
          }
          if consentInformation.formStatus == .available,
            let viewController = self.presentingViewController()
          {
            ConsentForm.loadAndPresentIfRequired(from: viewController) { [weak self] _ in
              DispatchQueue.main.async {
                self?.startMobileAdsIfConsented()
                invoke.resolve(
                  CanRequestAdsInitResponse(can_request_ads: consentInformation.canRequestAds)
                )
              }
            }
          } else {
            self.startMobileAdsIfConsented()
            invoke.resolve(
              CanRequestAdsInitResponse(can_request_ads: consentInformation.canRequestAds)
            )
          }
        }
      }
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
      guard self.hasInitialized && ConsentInformation.shared.canRequestAds else {
        invoke.reject(Self.consentRequiredError)
        return
      }
      guard let container = self.containerView() else {
        invoke.reject("Failed to show banner: no view available to attach the banner")
        return
      }
      self.startMobileAdsIfConsented()
      let height = self.showBanner(adUnitId: args.adUnitId, in: container)
      invoke.resolve(BannerHeightPayload(height: height))
    }
  }

  @objc public func hide_banner(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      self?.hideBanner(emitEvent: true)
      invoke.resolve()
    }
  }

  @objc public func can_request_ads(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      let canRequest = (self?.hasInitialized == true) && ConsentInformation.shared.canRequestAds
      invoke.resolve(BoolValueResponse(value: canRequest))
    }
  }

  @objc public func privacy_options_required(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      let required =
        (self?.hasInitialized == true)
        && ConsentInformation.shared.privacyOptionsRequirementStatus == .required
      invoke.resolve(BoolValueResponse(value: required))
    }
  }

  @objc public func show_privacy_options(_ invoke: Invoke) throws {
    DispatchQueue.main.async { [weak self] in
      guard let self, self.hasInitialized, let viewController = self.presentingViewController()
      else {
        invoke.resolve()
        return
      }
      ConsentForm.presentPrivacyOptionsForm(from: viewController) { [weak self] formError in
        DispatchQueue.main.async {
          if !ConsentInformation.shared.canRequestAds {
            self?.hideBanner(emitEvent: true)
          } else {
            self?.startMobileAdsIfConsented()
          }
          if let formError {
            let nsError = formError as NSError
            invoke.reject("Privacy options form error (\(nsError.code)): \(formError.localizedDescription)")
          } else {
            invoke.resolve()
          }
        }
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

    let width = safeAreaWidth(in: container)
    let adSize = largeAnchoredAdaptiveBanner(width: width)
    let height = Double(adSize.size.height)

    let banner = BannerView(adSize: adSize)
    banner.adUnitID = adUnitId
    banner.rootViewController = presentingViewController()
    banner.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(banner)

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
    try? trigger("banner_height_changed", data: BannerHeightPayload(height: height))
  }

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

  private func presentingViewController() -> UIViewController? {
    if let viewController = manager.viewController {
      return viewController
    }
    return webView?.window?.rootViewController
  }

  private func containerView() -> UIView? {
    if let view = manager.viewController?.view {
      return view
    }
    return webView?.superview
  }
}

@_cdecl("init_plugin_admob_banner")
func initPlugin() -> Plugin {
  return AdmobBannerPlugin()
}
