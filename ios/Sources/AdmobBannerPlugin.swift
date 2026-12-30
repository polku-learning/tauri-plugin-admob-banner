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

/// Layout-aware container that hosts the AdMob `BannerView` and notifies the
/// plugin whenever UIKit updates its laid-out width (e.g., device rotation,
/// iPad Split View, Slide Over, or Stage Manager resizes).
private final class BannerContainerView: UIView {
  var onLayoutWidthChange: ((CGFloat) -> Void)?

  override func layoutSubviews() {
    super.layoutSubviews()
    notifyLayoutWidth()
  }

  override func safeAreaInsetsDidChange() {
    super.safeAreaInsetsDidChange()
    notifyLayoutWidth()
  }

  private func notifyLayoutWidth() {
    let width = bounds.width
    guard width > 0 else { return }
    onLayoutWidthChange?(width)
  }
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

  /// Layout-aware container pinned to the host view's safe area.
  private var bannerContainer: BannerContainerView?
  /// The live banner view, if any. A new `show_banner` replaces it.
  private var bannerView: BannerView?
  /// Ad unit of the current banner, kept so a layout width change can
  /// rebuild the banner (the adaptive size depends on the safe-area width).
  private var currentAdUnitId: String?
  /// The safe-area width (in points) used to size the active banner.
  private var currentBannerWidth: CGFloat = 0
  /// Coalesced main-queue work item for handling container width changes.
  private var pendingResizeWorkItem: DispatchWorkItem?
  /// Tracks whether `initialize` has been called on this plugin instance.
  private var hasInitialized = false
  /// Ensures `MobileAds.shared.start` is invoked at most once and only after consent.
  private var isMobileAdsStarted = false

  /// Weak on purpose: the WebView is owned by the Tauri runtime.
  private weak var webView: WKWebView?

  /// Called by the Tauri plugin manager when the WebView is created;
  /// captures the WebView as a fallback anchor for the banner container.
  @objc public override func load(webview: WKWebView) {
    self.webView = webview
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
      consentInformation.requestConsentInfoUpdate(with: parameters) { [weak self] updateError in
        DispatchQueue.main.async {
          guard let self else {
            invoke.resolve(CanRequestAdsInitResponse(can_request_ads: false))
            return
          }
          if let updateError {
            let nsError = updateError as NSError
            NSLog(
              "%@",
              "[AdmobBannerPlugin] Consent info update failed (\(nsError.code)): \(updateError.localizedDescription)"
            )
            self.startMobileAdsIfConsented()
            invoke.resolve(CanRequestAdsInitResponse(can_request_ads: consentInformation.canRequestAds))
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
      guard self.hasInitialized else {
        invoke.reject("AdMob not initialized; call initialize() first")
        return
      }
      guard ConsentInformation.shared.canRequestAds else {
        invoke.reject(Self.consentRequiredError)
        return
      }
      guard let hostView = self.containerView() else {
        invoke.reject("Failed to show banner: no view available to attach the banner")
        return
      }
      let height = self.showBanner(adUnitId: args.adUnitId, in: hostView)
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
  private func showBanner(
    adUnitId: String,
    in hostView: UIView,
    widthOverride: CGFloat? = nil
  ) -> Double {
    guard hasInitialized && ConsentInformation.shared.canRequestAds else {
      hideBanner(emitEvent: true)
      return 0.0
    }
    startMobileAdsIfConsented()
    hideBanner(emitEvent: false)
    currentAdUnitId = adUnitId

    let width = widthOverride.flatMap { $0 > 0 ? $0 : nil } ?? safeAreaWidth(in: hostView)
    currentBannerWidth = width
    let adSize = largeAnchoredAdaptiveBanner(width: width)
    let height = Double(adSize.size.height)

    let container = BannerContainerView()
    container.translatesAutoresizingMaskIntoConstraints = false
    container.backgroundColor = .clear
    container.onLayoutWidthChange = { [weak self, weak container] layoutWidth in
      guard let self, let container else { return }
      self.handleBannerContainerWidthChange(layoutWidth, for: container)
    }
    hostView.addSubview(container)

    let banner = BannerView(adSize: adSize)
    banner.adUnitID = adUnitId
    banner.rootViewController = presentingViewController()
    banner.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(banner)

    NSLayoutConstraint.activate([
      container.leadingAnchor.constraint(equalTo: hostView.safeAreaLayoutGuide.leadingAnchor),
      container.trailingAnchor.constraint(equalTo: hostView.safeAreaLayoutGuide.trailingAnchor),
      container.bottomAnchor.constraint(equalTo: hostView.safeAreaLayoutGuide.bottomAnchor),
      banner.leadingAnchor.constraint(equalTo: container.leadingAnchor),
      banner.trailingAnchor.constraint(equalTo: container.trailingAnchor),
      banner.topAnchor.constraint(equalTo: container.topAnchor),
      banner.bottomAnchor.constraint(equalTo: container.bottomAnchor),
      banner.heightAnchor.constraint(equalToConstant: adSize.size.height),
    ])
    bannerContainer = container
    bannerView = banner

    banner.load(Request())
    emitBannerHeight(height)
    return height
  }

  private func hideBanner(emitEvent: Bool = true) {
    pendingResizeWorkItem?.cancel()
    pendingResizeWorkItem = nil
    bannerContainer?.onLayoutWidthChange = nil
    bannerView?.removeFromSuperview()
    bannerView = nil
    bannerContainer?.removeFromSuperview()
    bannerContainer = nil
    currentAdUnitId = nil
    currentBannerWidth = 0
    if emitEvent {
      emitBannerHeight(0.0)
    }
  }

  private func emitBannerHeight(_ height: Double) {
    try? trigger("banner_height_changed", data: BannerHeightPayload(height: height))
  }

  private func handleBannerContainerWidthChange(
    _ width: CGFloat,
    for container: BannerContainerView
  ) {
    guard width > 0, bannerContainer === container else { return }
    if abs(currentBannerWidth - width) <= 1 {
      pendingResizeWorkItem?.cancel()
      pendingResizeWorkItem = nil
      return
    }

    pendingResizeWorkItem?.cancel()
    let workItem = DispatchWorkItem { [weak self, weak container] in
      guard let self else { return }
      self.pendingResizeWorkItem = nil
      guard let container,
        self.bannerContainer === container,
        self.bannerView != nil,
        let adUnitId = self.currentAdUnitId,
        let hostView = container.superview
      else {
        return
      }
      let settledWidth = container.bounds.width
      guard settledWidth > 0, abs(self.currentBannerWidth - settledWidth) > 1 else {
        return
      }
      self.showBanner(adUnitId: adUnitId, in: hostView, widthOverride: settledWidth)
    }
    pendingResizeWorkItem = workItem
    DispatchQueue.main.async(execute: workItem)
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
