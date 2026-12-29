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
  var bannerWidth: CGFloat { get }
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

  var bannerWidth: CGFloat {
    bannerView.adSize.size.width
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
  private let eventEmitter: ((String, JSObject) -> Void)?
  private let notificationCenter: NotificationCenter

  /// The live banner view, if any. A new `show_banner` replaces it.
  private var bannerView: AdBannerView?
  /// Ad unit of the current banner, kept so an orientation change can
  /// rebuild the banner (the adaptive size depends on the safe-area width).
  private var currentAdUnitId: String?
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
      eventEmitter: nil,
      notificationCenter: .default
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
    eventEmitter: ((String, JSObject) -> Void)? = nil,
    notificationCenter: NotificationCenter = .default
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
    self.notificationCenter = notificationCenter
    super.init()
  }

  deinit {
    notificationCenter.removeObserver(self)
  }

  /// Called by the Tauri plugin manager when the WebView is created;
  /// captures the WebView as a fallback anchor for the banner container.
  @objc public override func load(webview: WKWebView) {
    self.webView = webview
    notificationCenter.removeObserver(
      self,
      name: UIDevice.orientationDidChangeNotification,
      object: nil
    )
    notificationCenter.addObserver(
      self,
      selector: #selector(orientationDidChange),
      name: UIDevice.orientationDidChangeNotification,
      object: nil
    )
  }

  private func startMobileAdsIfConsented() {
    if consentInformation.canRequestAds && !isMobileAdsStarted {
      isMobileAdsStarted = true
      mobileAdsStarter()
    }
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
      consentInformation.requestConsentInfoUpdate(with: parameters) { [weak self] _ in
        mainQueueRunner {
          guard let self else {
            invoke.resolve(["can_request_ads": false])
            return
          }
          if consentInformation.formStatus == .available,
            let viewController = self.presentingViewController()
          {
            self.consentFormPresenter(viewController) { [weak self] _ in
              mainQueueRunner {
                self?.startMobileAdsIfConsented()
                invoke.resolve(["can_request_ads": consentInformation.canRequestAds])
              }
            }
          } else {
            self.startMobileAdsIfConsented()
            invoke.resolve(["can_request_ads": consentInformation.canRequestAds])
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
      guard self.hasInitialized && self.consentInformation.canRequestAds else {
        invoke.reject(Self.consentRequiredError)
        return
      }
      guard let container = self.containerView() else {
        invoke.reject("Failed to show banner: no view available to attach the banner")
        return
      }
      self.startMobileAdsIfConsented()
      let height = self.showBanner(adUnitId: args.adUnitId, in: container)
      invoke.resolve(["height": height])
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
      invoke.resolve(["value": canRequest])
    }
  }

  @objc public func privacy_options_required(_ invoke: Invoke) throws {
    mainQueueRunner { [weak self] in
      let required =
        (self?.hasInitialized == true)
        && self?.consentInformation.privacyOptionsRequirementStatus == .required
      invoke.resolve(["value": required])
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
  private func showBanner(adUnitId: String, in container: UIView) -> Double {
    hideBanner(emitEvent: false)
    currentAdUnitId = adUnitId

    let width = safeAreaWidth(in: container)
    let (banner, height) = bannerFactory(width)

    banner.adUnitID = adUnitId
    banner.rootViewController = presentingViewController()
    let bannerView = banner.view
    bannerView.translatesAutoresizingMaskIntoConstraints = false
    container.addSubview(bannerView)

    NSLayoutConstraint.activate([
      bannerView.leadingAnchor.constraint(equalTo: container.safeAreaLayoutGuide.leadingAnchor),
      bannerView.trailingAnchor.constraint(equalTo: container.safeAreaLayoutGuide.trailingAnchor),
      bannerView.bottomAnchor.constraint(equalTo: container.safeAreaLayoutGuide.bottomAnchor),
      bannerView.heightAnchor.constraint(equalToConstant: CGFloat(height)),
    ])
    self.bannerView = banner

    banner.loadAd()
    emitBannerHeight(height)
    return height
  }

  private func hideBanner(emitEvent: Bool = true) {
    bannerView?.view.removeFromSuperview()
    bannerView = nil
    currentAdUnitId = nil
    if emitEvent {
      emitBannerHeight(0.0)
    }
  }

  private func emitBannerHeight(_ height: Double) {
    let payload: JSObject = ["height": height]
    if let eventEmitter {
      eventEmitter("banner_height_changed", payload)
    } else {
      trigger("banner_height_changed", data: payload)
    }
  }

  @objc private func orientationDidChange() {
    mainQueueRunner { [weak self] in
      guard let self,
        let banner = self.bannerView,
        let adUnitId = self.currentAdUnitId,
        let container = banner.view.superview
      else {
        return
      }
      let width = self.safeAreaWidth(in: container)
      if abs(banner.bannerWidth - width) > 1 {
        self.showBanner(adUnitId: adUnitId, in: container)
      }
    }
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
