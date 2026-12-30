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

struct BannerHeightPayload: Encodable {
  let height: Double
}

/// Internal seam over `UserMessagingPlatform.ConsentInformation` for isolated unit testing.
protocol ConsentInformationProviding: AnyObject {
  var canRequestAds: Bool { get }
  var formStatus: FormStatus { get }
  var privacyOptionsRequirementStatus: PrivacyOptionsRequirementStatus { get }
  func requestConsentInfoUpdate(
    with parameters: RequestParameters,
    completionHandler: @escaping (Error?) -> Void
  )
}

private final class LiveConsentInformation: ConsentInformationProviding {
  private let base: ConsentInformation

  init(_ base: ConsentInformation = .shared) {
    self.base = base
  }

  var canRequestAds: Bool { base.canRequestAds }
  var formStatus: FormStatus { base.formStatus }
  var privacyOptionsRequirementStatus: PrivacyOptionsRequirementStatus {
    base.privacyOptionsRequirementStatus
  }

  func requestConsentInfoUpdate(
    with parameters: RequestParameters,
    completionHandler: @escaping (Error?) -> Void
  ) {
    base.requestConsentInfoUpdate(with: parameters, completionHandler: completionHandler)
  }
}

/// Internal seam over `GoogleMobileAds.BannerView` for isolated unit testing.
protocol AdBannerView: AnyObject {
  var view: UIView { get }
  var adUnitID: String? { get set }
  var rootViewController: UIViewController? { get set }
  func loadAd()
}

private final class LiveAdBannerView: AdBannerView {
  private let bannerView: BannerView

  init(adSize: AdSize) {
    self.bannerView = BannerView(adSize: adSize)
  }

  var view: UIView { bannerView }

  var adUnitID: String? {
    get { bannerView.adUnitID }
    set { bannerView.adUnitID = newValue }
  }

  var rootViewController: UIViewController? {
    get { bannerView.rootViewController }
    set { bannerView.rootViewController = newValue }
  }

  func loadAd() {
    bannerView.load(Request())
  }
}

/// iOS implementation of the AdMob banner plugin. Mirrors the Android
/// (Kotlin) `AdmobBannerPlugin` command for command with UMP consent gating,
/// anchored adaptive safe-area sizing, and logical banner height reporting.
class AdmobBannerPlugin: Plugin {
  static let consentRequiredError =
    "UMP consent not yet obtained; call show_privacy_options first"

  private let consentInformation: ConsentInformationProviding
  private let consentFormPresenter: (UIViewController, @escaping (Error?) -> Void) -> Void
  private let privacyOptionsPresenter: (UIViewController, @escaping (Error?) -> Void) -> Void
  private let mobileAdsStarter: () -> Void
  private let bannerFactory: (CGFloat) -> (banner: AdBannerView, height: Double)
  private let presentingViewControllerProvider: (() -> UIViewController?)?
  private let containerViewProvider: (() -> UIView?)?
  private let mainQueueRunner: (@escaping () -> Void) -> Void
  private let eventEmitter: ((String, BannerHeightPayload) -> Void)?

  /// Layout-aware container pinned to the host view's safe area.
  private var bannerContainer: BannerContainerView?
  /// The live banner view, if any. A new `show_banner` replaces it.
  private var bannerView: AdBannerView?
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

  override convenience init() {
    self.init(
      consentInformation: LiveConsentInformation(),
      consentFormPresenter: { viewController, completion in
        ConsentForm.loadAndPresentIfRequired(from: viewController, completionHandler: completion)
      },
      privacyOptionsPresenter: { viewController, completion in
        ConsentForm.presentPrivacyOptionsForm(from: viewController, completionHandler: completion)
      },
      mobileAdsStarter: {
        MobileAds.shared.start { _ in }
      },
      bannerFactory: { width in
        let adSize = largeAnchoredAdaptiveBanner(width: width)
        return (LiveAdBannerView(adSize: adSize), Double(adSize.size.height))
      },
      presentingViewControllerProvider: nil,
      containerViewProvider: nil,
      mainQueueRunner: { block in
        DispatchQueue.main.async(execute: block)
      },
      eventEmitter: nil
    )
  }

  init(
    consentInformation: ConsentInformationProviding,
    consentFormPresenter: @escaping (UIViewController, @escaping (Error?) -> Void) -> Void,
    privacyOptionsPresenter: @escaping (UIViewController, @escaping (Error?) -> Void) -> Void,
    mobileAdsStarter: @escaping () -> Void,
    bannerFactory: @escaping (CGFloat) -> (banner: AdBannerView, height: Double),
    presentingViewControllerProvider: (() -> UIViewController?)? = nil,
    containerViewProvider: (() -> UIView?)? = nil,
    mainQueueRunner: @escaping (@escaping () -> Void) -> Void = { $0() },
    eventEmitter: ((String, BannerHeightPayload) -> Void)? = nil
  ) {
    self.consentInformation = consentInformation
    self.consentFormPresenter = consentFormPresenter
    self.privacyOptionsPresenter = privacyOptionsPresenter
    self.mobileAdsStarter = mobileAdsStarter
    self.bannerFactory = bannerFactory
    self.presentingViewControllerProvider = presentingViewControllerProvider
    self.containerViewProvider = containerViewProvider
    self.mainQueueRunner = mainQueueRunner
    self.eventEmitter = eventEmitter
    super.init()
  }

  /// Called by the Tauri plugin manager when the WebView is created;
  /// captures the WebView as a fallback anchor for the banner container.
  @objc public override func load(webview: WKWebView) {
    self.webView = webview
  }

  private func startMobileAdsIfConsented() {
    if consentInformation.canRequestAds && !isMobileAdsStarted {
      isMobileAdsStarted = true
      mobileAdsStarter()
    }
  }

  private func resolvedCanRequestAds() -> Bool {
    let canRequestAds = consentInformation.canRequestAds
    if canRequestAds {
      startMobileAdsIfConsented()
    } else if bannerView != nil {
      hideBanner(emitEvent: true)
    }
    return canRequestAds
  }

  // MARK: - Commands

  @objc public func initialize(_ invoke: Invoke) throws {
    let mainQueueRunner = self.mainQueueRunner
    mainQueueRunner { [weak self] in
      guard let self else {
        invoke.reject("plugin deallocated")
        return
      }
      self.hasInitialized = true

      let parameters = RequestParameters()
      parameters.isTaggedForUnderAgeOfConsent = false

      let consentInformation = self.consentInformation
      consentInformation.requestConsentInfoUpdate(with: parameters) { [weak self] updateError in
        mainQueueRunner {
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
            invoke.resolve(CanRequestAdsInitResponse(can_request_ads: self.resolvedCanRequestAds()))
            return
          }
          if consentInformation.formStatus == .available,
            let viewController = self.presentingViewController()
          {
            self.consentFormPresenter(viewController) { [weak self] _ in
              mainQueueRunner {
                let canRequestAds = self?.resolvedCanRequestAds() ?? consentInformation.canRequestAds
                invoke.resolve(CanRequestAdsInitResponse(can_request_ads: canRequestAds))
              }
            }
          } else {
            invoke.resolve(CanRequestAdsInitResponse(can_request_ads: self.resolvedCanRequestAds()))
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

    mainQueueRunner { [weak self] in
      guard let self else {
        invoke.reject("plugin deallocated")
        return
      }
      guard self.hasInitialized else {
        invoke.reject("AdMob not initialized; call initialize() first")
        return
      }
      guard self.consentInformation.canRequestAds else {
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
    mainQueueRunner { [weak self] in
      self?.hideBanner(emitEvent: true)
      invoke.resolve()
    }
  }

  @objc public func can_request_ads(_ invoke: Invoke) throws {
    mainQueueRunner { [weak self] in
      let canRequest =
        (self?.hasInitialized == true) && (self?.consentInformation.canRequestAds == true)
      invoke.resolve(BoolValueResponse(value: canRequest))
    }
  }

  @objc public func privacy_options_required(_ invoke: Invoke) throws {
    mainQueueRunner { [weak self] in
      let required =
        (self?.hasInitialized == true)
        && self?.consentInformation.privacyOptionsRequirementStatus == .required
      invoke.resolve(BoolValueResponse(value: required))
    }
  }

  @objc public func show_privacy_options(_ invoke: Invoke) throws {
    let mainQueueRunner = self.mainQueueRunner
    mainQueueRunner { [weak self] in
      guard let self, self.hasInitialized, let viewController = self.presentingViewController()
      else {
        invoke.resolve()
        return
      }
      let consentInformation = self.consentInformation
      self.privacyOptionsPresenter(viewController) { [weak self] formError in
        mainQueueRunner {
          if !consentInformation.canRequestAds {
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
    guard hasInitialized && consentInformation.canRequestAds else {
      hideBanner(emitEvent: true)
      return 0.0
    }
    startMobileAdsIfConsented()
    hideBanner(emitEvent: false)
    currentAdUnitId = adUnitId

    let width = widthOverride.flatMap { $0 > 0 ? $0 : nil } ?? safeAreaWidth(in: hostView)
    currentBannerWidth = width
    let (banner, height) = bannerFactory(width)

    let container = BannerContainerView()
    container.translatesAutoresizingMaskIntoConstraints = false
    container.backgroundColor = .clear
    container.onLayoutWidthChange = { [weak self, weak container] layoutWidth in
      guard let self, let container else { return }
      self.handleBannerContainerWidthChange(layoutWidth, for: container)
    }
    hostView.addSubview(container)

    banner.adUnitID = adUnitId
    banner.rootViewController = presentingViewController()
    let bannerView = banner.view
    bannerView.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(bannerView)

    NSLayoutConstraint.activate([
      container.leadingAnchor.constraint(equalTo: hostView.safeAreaLayoutGuide.leadingAnchor),
      container.trailingAnchor.constraint(equalTo: hostView.safeAreaLayoutGuide.trailingAnchor),
      container.bottomAnchor.constraint(equalTo: hostView.safeAreaLayoutGuide.bottomAnchor),
      bannerView.leadingAnchor.constraint(equalTo: container.leadingAnchor),
      bannerView.trailingAnchor.constraint(equalTo: container.trailingAnchor),
      bannerView.topAnchor.constraint(equalTo: container.topAnchor),
      bannerView.bottomAnchor.constraint(equalTo: container.bottomAnchor),
      bannerView.heightAnchor.constraint(equalToConstant: CGFloat(height)),
    ])
    bannerContainer = container
    self.bannerView = banner

    banner.loadAd()
    emitBannerHeight(height)
    return height
  }

  private func hideBanner(emitEvent: Bool = true) {
    pendingResizeWorkItem?.cancel()
    pendingResizeWorkItem = nil
    bannerContainer?.onLayoutWidthChange = nil
    bannerView?.view.removeFromSuperview()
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
    let payload = BannerHeightPayload(height: height)
    if let eventEmitter {
      eventEmitter("banner_height_changed", payload)
    } else {
      try? trigger("banner_height_changed", data: payload)
    }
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
    if let presentingViewControllerProvider {
      return presentingViewControllerProvider()
    }
    if let viewController = manager.viewController {
      return viewController
    }
    return webView?.window?.rootViewController
  }

  private func containerView() -> UIView? {
    if let containerViewProvider {
      return containerViewProvider()
    }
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
