import Foundation
import Tauri
import UIKit
import UserMessagingPlatform
import XCTest

@testable import tauri_plugin_admob_banner

private final class FakeConsentInformation: ConsentInformationProviding {
  var canRequestAds: Bool
  var formStatus: FormStatus
  var privacyOptionsRequirementStatus: PrivacyOptionsRequirementStatus
  var lastRequestParameters: RequestParameters?
  var pendingUpdateCompletion: ((Error?) -> Void)?

  init(
    canRequestAds: Bool = false,
    formStatus: FormStatus = .unavailable,
    privacyOptionsRequirementStatus: PrivacyOptionsRequirementStatus = .notRequired
  ) {
    self.canRequestAds = canRequestAds
    self.formStatus = formStatus
    self.privacyOptionsRequirementStatus = privacyOptionsRequirementStatus
  }

  func requestConsentInfoUpdate(
    with parameters: RequestParameters,
    completionHandler: @escaping (Error?) -> Void
  ) {
    lastRequestParameters = parameters
    pendingUpdateCompletion = completionHandler
  }
}

private final class FakeAdBannerView: AdBannerView {
  let view = UIView()
  var adUnitID: String?
  var rootViewController: UIViewController?
  let bannerWidth: CGFloat
  private(set) var loadCount = 0

  init(width: CGFloat) {
    self.bannerWidth = width
  }

  func loadAd() {
    loadCount += 1
  }
}

private final class InvokeRecorder {
  private let callbackId: UInt64 = 100
  private let errorId: UInt64 = 200

  private(set) var didResolve = false
  private(set) var resolvedData: String?
  private(set) var didReject = false
  private(set) var rejectedData: String?

  func create(command: String, argsJson: String = "{}") -> Invoke {
    Invoke(
      command: command,
      callback: callbackId,
      error: errorId,
      sendResponse: { [weak self] id, payload in
        guard let self else { return }
        if id == self.callbackId {
          self.didResolve = true
          self.resolvedData = payload
        } else {
          self.didReject = true
          self.rejectedData = payload
        }
      },
      sendChannelData: { _, _ in },
      data: argsJson
    )
  }

  func resolvedJSON() throws -> [String: Any] {
    let raw = try XCTUnwrap(resolvedData)
    let data = try XCTUnwrap(raw.data(using: .utf8))
    return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
  }

  func rejectedJSON() throws -> [String: Any] {
    let raw = try XCTUnwrap(rejectedData)
    let data = try XCTUnwrap(raw.data(using: .utf8))
    return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
  }
}

final class AdmobBannerPluginTests: XCTestCase {
  private var viewController: UIViewController!
  private var containerView: UIView!
  private var mobileAdsStartCount = 0
  private var createdBanners: [FakeAdBannerView] = []
  private var emittedEvents: [(name: String, height: Double)] = []
  private var pendingConsentFormDismiss: ((Error?) -> Void)?
  private var pendingPrivacyOptionsDismiss: ((Error?) -> Void)?
  private var consentFormPresentCount = 0
  private var privacyOptionsPresentCount = 0

  override func setUp() {
    super.setUp()
    viewController = UIViewController()
    containerView = UIView(frame: CGRect(x: 0, y: 0, width: 390, height: 844))
    mobileAdsStartCount = 0
    createdBanners = []
    emittedEvents = []
    pendingConsentFormDismiss = nil
    pendingPrivacyOptionsDismiss = nil
    consentFormPresentCount = 0
    privacyOptionsPresentCount = 0
  }

  private func makePlugin(
    consentInfo: FakeConsentInformation,
    heightForWidth: @escaping (CGFloat) -> Double = { _ in 60.0 },
    hasContainer: Bool = true,
    hasViewController: Bool = true
  ) -> AdmobBannerPlugin {
    AdmobBannerPlugin(
      consentInformation: consentInfo,
      consentFormPresenter: { [weak self] _, completion in
        self?.consentFormPresentCount += 1
        self?.pendingConsentFormDismiss = completion
      },
      privacyOptionsPresenter: { [weak self] _, completion in
        self?.privacyOptionsPresentCount += 1
        self?.pendingPrivacyOptionsDismiss = completion
      },
      mobileAdsStarter: { [weak self] in
        self?.mobileAdsStartCount += 1
      },
      bannerFactory: { [weak self] width in
        let banner = FakeAdBannerView(width: width)
        self?.createdBanners.append(banner)
        return (banner, heightForWidth(width))
      },
      presentingViewControllerProvider: { [weak self] in
        hasViewController ? self?.viewController : nil
      },
      containerViewProvider: { [weak self] in
        hasContainer ? self?.containerView : nil
      },
      mainQueueRunner: { block in
        block()
      },
      eventEmitter: { [weak self] name, payload in
        self?.emittedEvents.append((name: name, height: payload.height))
      }
    )
  }

  func testCanRequestAdsFailsClosedBeforeInitialize() throws {
    let plugin = makePlugin(consentInfo: FakeConsentInformation(canRequestAds: true))
    let recorder = InvokeRecorder()

    try plugin.can_request_ads(recorder.create(command: "can_request_ads"))

    XCTAssertTrue(recorder.didResolve)
    XCTAssertFalse(recorder.didReject)
    let json = try recorder.resolvedJSON()
    XCTAssertEqual(json["value"] as? Bool, false)
    XCTAssertEqual(mobileAdsStartCount, 0)
  }

  func testShowBannerRejectsBeforeInitializeWithoutCreatingBannerOrStartingMobileAds() throws {
    let plugin = makePlugin(consentInfo: FakeConsentInformation(canRequestAds: true))
    let recorder = InvokeRecorder()

    try plugin.show_banner(
      recorder.create(command: "show_banner", argsJson: #"{"adUnitId":"ca-app-pub-test/1"}"#)
    )

    XCTAssertFalse(recorder.didResolve)
    XCTAssertTrue(recorder.didReject)
    let json = try recorder.rejectedJSON()
    XCTAssertEqual(json["message"] as? String, "AdMob not initialized; call initialize() first")
    XCTAssertEqual(createdBanners.count, 0)
    XCTAssertEqual(mobileAdsStartCount, 0)
  }

  func testInitializeDoesNotStartMobileAdsBeforeUmpCallbackCompletes() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: consentInfo)
    let recorder = InvokeRecorder()

    try plugin.initialize(recorder.create(command: "initialize"))

    XCTAssertEqual(mobileAdsStartCount, 0)
    XCTAssertFalse(recorder.didResolve)
    XCTAssertNotNil(consentInfo.pendingUpdateCompletion)
    XCTAssertEqual(consentInfo.lastRequestParameters?.isTaggedForUnderAgeOfConsent, false)
  }

  func testInitializeDoesNotStartMobileAdsWhenConsentDeniedWithForm() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: false, formStatus: .available)
    let plugin = makePlugin(consentInfo: consentInfo)
    let recorder = InvokeRecorder()

    try plugin.initialize(recorder.create(command: "initialize"))
    consentInfo.pendingUpdateCompletion?(nil)
    XCTAssertEqual(consentFormPresentCount, 1)
    XCTAssertEqual(mobileAdsStartCount, 0)

    pendingConsentFormDismiss?(nil)

    XCTAssertEqual(mobileAdsStartCount, 0)
    XCTAssertTrue(recorder.didResolve)
    let initJson = try recorder.resolvedJSON()
    XCTAssertEqual(initJson["can_request_ads"] as? Bool, false)

    let canAdsRecorder = InvokeRecorder()
    try plugin.can_request_ads(canAdsRecorder.create(command: "can_request_ads"))
    let canAdsJson = try canAdsRecorder.resolvedJSON()
    XCTAssertEqual(canAdsJson["value"] as? Bool, false)
  }

  func testInitializeStartsMobileAdsOnceWhenConsentGrantedWithForm() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: false, formStatus: .available)
    let plugin = makePlugin(consentInfo: consentInfo)
    let recorder = InvokeRecorder()

    try plugin.initialize(recorder.create(command: "initialize"))
    consentInfo.pendingUpdateCompletion?(nil)
    XCTAssertEqual(mobileAdsStartCount, 0)

    consentInfo.canRequestAds = true
    pendingConsentFormDismiss?(nil)

    XCTAssertEqual(mobileAdsStartCount, 1)
    let initJson = try recorder.resolvedJSON()
    XCTAssertEqual(initJson["can_request_ads"] as? Bool, true)

    let secondRecorder = InvokeRecorder()
    try plugin.initialize(secondRecorder.create(command: "initialize"))
    consentInfo.pendingUpdateCompletion?(nil)
    pendingConsentFormDismiss?(nil)
    XCTAssertEqual(mobileAdsStartCount, 1)
  }

  func testInitializeStartsMobileAdsWhenConsentGrantedWithoutForm() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: consentInfo)
    let recorder = InvokeRecorder()

    try plugin.initialize(recorder.create(command: "initialize"))
    XCTAssertEqual(mobileAdsStartCount, 0)

    consentInfo.pendingUpdateCompletion?(nil)

    XCTAssertEqual(consentFormPresentCount, 0)
    XCTAssertEqual(mobileAdsStartCount, 1)
    let json = try recorder.resolvedJSON()
    XCTAssertEqual(json["can_request_ads"] as? Bool, true)
  }

  func testInitializeUpdateFailureRespectsCachedConsentState() throws {
    let offlineError = NSError(
      domain: "UMP",
      code: 1,
      userInfo: [NSLocalizedDescriptionKey: "offline"]
    )

    let deniedInfo = FakeConsentInformation(canRequestAds: false, formStatus: .available)
    let deniedPlugin = makePlugin(consentInfo: deniedInfo)
    let deniedRecorder = InvokeRecorder()

    try deniedPlugin.initialize(deniedRecorder.create(command: "initialize"))
    deniedInfo.pendingUpdateCompletion?(offlineError)
    XCTAssertEqual(consentFormPresentCount, 0)
    XCTAssertEqual(mobileAdsStartCount, 0)
    let deniedJson = try deniedRecorder.resolvedJSON()
    XCTAssertEqual(deniedJson["can_request_ads"] as? Bool, false)

    let cachedInfo = FakeConsentInformation(canRequestAds: true, formStatus: .available)
    let cachedPlugin = makePlugin(consentInfo: cachedInfo)
    let cachedRecorder = InvokeRecorder()

    try cachedPlugin.initialize(cachedRecorder.create(command: "initialize"))
    cachedInfo.pendingUpdateCompletion?(offlineError)
    XCTAssertEqual(consentFormPresentCount, 0)
    XCTAssertEqual(mobileAdsStartCount, 1)
    let cachedJson = try cachedRecorder.resolvedJSON()
    XCTAssertEqual(cachedJson["can_request_ads"] as? Bool, true)
  }

  private func assertRefreshedConsentReleasesBanner(form: Bool = false, updateError: Error? = nil) throws {
    let info = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: info)
    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)
    try plugin.show_banner(
      InvokeRecorder().create(command: "show_banner", argsJson: #"{"adUnitId":"synthetic-first"}"#)
    )
    let banner = try XCTUnwrap(createdBanners.first)
    XCTAssertEqual(emittedEvents.map(\.height), [60.0])

    let refreshed = InvokeRecorder()
    info.formStatus = form ? .available : .unavailable
    try plugin.initialize(refreshed.create(command: "initialize"))
    info.canRequestAds = false
    info.pendingUpdateCompletion?(updateError)
    if form {
      XCTAssertFalse(refreshed.didResolve)
      pendingConsentFormDismiss?(nil)
    }
    XCTAssertEqual(try refreshed.resolvedJSON()["can_request_ads"] as? Bool, false)
    XCTAssertNil(banner.view.superview)
    XCTAssertEqual(emittedEvents.map(\.height), [60.0, 0.0])
    XCTAssertEqual(createdBanners.count, 1)
    XCTAssertEqual(mobileAdsStartCount, 1)

    info.formStatus = .unavailable
    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)
    XCTAssertEqual(emittedEvents.map(\.height), [60.0, 0.0])
  }

  func testInitializeRefreshDeniedWithoutFormReleasesExistingBanner() throws {
    try assertRefreshedConsentReleasesBanner()
  }

  func testInitializeRefreshDeniedAfterFormReleasesExistingBanner() throws {
    try assertRefreshedConsentReleasesBanner(form: true)
  }

  func testInitializeRefreshDeniedOnUpdateFailureReleasesExistingBanner() throws {
    try assertRefreshedConsentReleasesBanner(updateError: NSError(domain: "UMP", code: 1, userInfo: nil))
  }

  func testInitializeRefreshStillConsentedKeepsExistingBanner() throws {
    let info = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: info)
    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)
    try plugin.show_banner(
      InvokeRecorder().create(command: "show_banner", argsJson: #"{"adUnitId":"synthetic-first"}"#)
    )
    let banner = try XCTUnwrap(createdBanners.first)
    let refreshed = InvokeRecorder()
    try plugin.initialize(refreshed.create(command: "initialize"))
    info.pendingUpdateCompletion?(NSError(domain: "UMP", code: 1, userInfo: nil))
    XCTAssertEqual(try refreshed.resolvedJSON()["can_request_ads"] as? Bool, true)
    XCTAssertNotNil(banner.view.superview)
    XCTAssertEqual(emittedEvents.map(\.height), [60.0])
    XCTAssertEqual(mobileAdsStartCount, 1)
  }

  func testShowPrivacyOptionsStartsMobileAdsOnlyWhenConsentGranted() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: false, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: consentInfo)

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    consentInfo.pendingUpdateCompletion?(nil)
    XCTAssertEqual(mobileAdsStartCount, 0)

    let firstRecorder = InvokeRecorder()
    try plugin.show_privacy_options(firstRecorder.create(command: "show_privacy_options"))
    pendingPrivacyOptionsDismiss?(nil)
    XCTAssertEqual(mobileAdsStartCount, 0)
    XCTAssertTrue(firstRecorder.didResolve)

    let secondRecorder = InvokeRecorder()
    try plugin.show_privacy_options(secondRecorder.create(command: "show_privacy_options"))
    consentInfo.canRequestAds = true
    pendingPrivacyOptionsDismiss?(nil)
    XCTAssertEqual(mobileAdsStartCount, 1)
    XCTAssertTrue(secondRecorder.didResolve)

    let thirdRecorder = InvokeRecorder()
    try plugin.show_privacy_options(thirdRecorder.create(command: "show_privacy_options"))
    pendingPrivacyOptionsDismiss?(nil)
    XCTAssertEqual(mobileAdsStartCount, 1)
    XCTAssertTrue(thirdRecorder.didResolve)
  }

  func testShowBannerRejectsWhenConsentDeniedAfterInitialize() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: false, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: consentInfo)

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    consentInfo.pendingUpdateCompletion?(nil)

    let recorder = InvokeRecorder()
    try plugin.show_banner(
      recorder.create(command: "show_banner", argsJson: #"{"adUnitId":"ca-app-pub-test/2"}"#)
    )

    XCTAssertFalse(recorder.didResolve)
    XCTAssertTrue(recorder.didReject)
    let json = try recorder.rejectedJSON()
    XCTAssertEqual(json["message"] as? String, AdmobBannerPlugin.consentRequiredError)
    XCTAssertEqual(createdBanners.count, 0)
    XCTAssertEqual(mobileAdsStartCount, 0)
  }

  func testShowBannerReturnsHeightEmitsEventAndHideBannerRemovesView() throws {
    let consentInfo = FakeConsentInformation(canRequestAds: false, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: consentInfo, heightForWidth: { _ in 64.0 })

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    consentInfo.pendingUpdateCompletion?(nil)
    XCTAssertEqual(mobileAdsStartCount, 0)

    consentInfo.canRequestAds = true

    let showRecorder = InvokeRecorder()
    try plugin.show_banner(
      showRecorder.create(command: "show_banner", argsJson: #"{"adUnitId":"ca-app-pub-test/3"}"#)
    )

    XCTAssertTrue(showRecorder.didResolve)
    XCTAssertFalse(showRecorder.didReject)
    let showJson = try showRecorder.resolvedJSON()
    XCTAssertEqual(try XCTUnwrap(showJson["height"] as? Double), 64.0, accuracy: 1e-6)
    XCTAssertEqual(mobileAdsStartCount, 1)
    XCTAssertEqual(createdBanners.count, 1)

    let banner = try XCTUnwrap(createdBanners.first)
    XCTAssertEqual(banner.adUnitID, "ca-app-pub-test/3")
    XCTAssertTrue(banner.rootViewController === viewController)
    XCTAssertEqual(banner.loadCount, 1)
    XCTAssertTrue(banner.view.superview?.superview === containerView)
    XCTAssertEqual(emittedEvents.count, 1)
    XCTAssertEqual(emittedEvents[0].name, "banner_height_changed")
    XCTAssertEqual(emittedEvents[0].height, 64.0, accuracy: 1e-6)

    let hideRecorder = InvokeRecorder()
    try plugin.hide_banner(hideRecorder.create(command: "hide_banner"))
    XCTAssertTrue(hideRecorder.didResolve)
    XCTAssertNil(banner.view.superview)
    XCTAssertEqual(emittedEvents.count, 2)
    XCTAssertEqual(emittedEvents[1].name, "banner_height_changed")
    XCTAssertEqual(emittedEvents[1].height, 0.0, accuracy: 1e-6)
  }

  func testPrivacyOptionsRequiredReflectsUmpRequirementStates() throws {
    let info = FakeConsentInformation(privacyOptionsRequirementStatus: .required)
    let plugin = makePlugin(consentInfo: info)

    let beforeInit = InvokeRecorder()
    try plugin.privacy_options_required(beforeInit.create(command: "privacy_options_required"))
    XCTAssertEqual(try beforeInit.resolvedJSON()["value"] as? Bool, false)

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)

    let reqRecorder = InvokeRecorder()
    try plugin.privacy_options_required(reqRecorder.create(command: "privacy_options_required"))
    XCTAssertEqual(try reqRecorder.resolvedJSON()["value"] as? Bool, true)

    info.privacyOptionsRequirementStatus = .notRequired
    let notReqRecorder = InvokeRecorder()
    try plugin.privacy_options_required(notReqRecorder.create(command: "privacy_options_required"))
    XCTAssertEqual(try notReqRecorder.resolvedJSON()["value"] as? Bool, false)

    info.privacyOptionsRequirementStatus = .unknown
    let unknownRecorder = InvokeRecorder()
    try plugin.privacy_options_required(unknownRecorder.create(command: "privacy_options_required"))
    XCTAssertEqual(try unknownRecorder.resolvedJSON()["value"] as? Bool, false)
  }

  func testShowPrivacyOptionsHidesBannerOnConsentRevocationAndRejectsOnFormError() throws {
    let info = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: info)

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)
    try plugin.show_banner(
      InvokeRecorder().create(command: "show_banner", argsJson: #"{"adUnitId":"ca-app-pub-test/4"}"#)
    )
    XCTAssertEqual(createdBanners.count, 1)
    let banner = try XCTUnwrap(createdBanners.first)
    XCTAssertTrue(banner.view.superview?.superview === containerView)

    info.canRequestAds = false
    let revokeRecorder = InvokeRecorder()
    try plugin.show_privacy_options(revokeRecorder.create(command: "show_privacy_options"))
    pendingPrivacyOptionsDismiss?(nil)
    XCTAssertTrue(revokeRecorder.didResolve)
    XCTAssertFalse(revokeRecorder.didReject)
    XCTAssertNil(banner.view.superview)
    XCTAssertEqual(emittedEvents.last?.name, "banner_height_changed")
    XCTAssertEqual(try XCTUnwrap(emittedEvents.last?.height), 0.0, accuracy: 1e-6)

    let formError = NSError(
      domain: "UMP",
      code: 3,
      userInfo: [NSLocalizedDescriptionKey: "Form unavailable"]
    )
    let errRecorder = InvokeRecorder()
    try plugin.show_privacy_options(errRecorder.create(command: "show_privacy_options"))
    pendingPrivacyOptionsDismiss?(formError)
    XCTAssertFalse(errRecorder.didResolve)
    XCTAssertTrue(errRecorder.didReject)
    let errJson = try errRecorder.rejectedJSON()
    XCTAssertEqual(
      errJson["message"] as? String,
      "Privacy options form error (3): Form unavailable"
    )
  }

  private func layoutBannerContainer() {
    containerView.setNeedsLayout()
    containerView.layoutIfNeeded()
    // Exercise the actual generated container's UIKit layout callback rather than
    // invoking the implementation's resize decision directly.
    for child in containerView.subviews {
      child.setNeedsLayout()
      child.layoutIfNeeded()
    }
  }

  private func drainMainQueue() {
    let drained = expectation(description: "settled banner layout")
    DispatchQueue.main.async {
      drained.fulfill()
    }
    wait(for: [drained], timeout: 2)
  }

  func testLayoutWidthRebuildsBannerOnlyWhenChangedAndRespectsRevokedConsent() throws {
    let info = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(
      consentInfo: info,
      heightForWidth: { width in width > 500 ? 50.0 : 60.0 }
    )

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)
    try plugin.show_banner(
      InvokeRecorder().create(command: "show_banner", argsJson: #"{"adUnitId":"ca-app-pub-test/5"}"#)
    )

    XCTAssertEqual(createdBanners.count, 1)
    let portraitBanner = try XCTUnwrap(createdBanners.first)
    XCTAssertEqual(portraitBanner.bannerWidth, 390, accuracy: 0.5)
    XCTAssertEqual(emittedEvents.last?.height ?? -1, 60.0, accuracy: 1e-6)
    let portraitContainer = try XCTUnwrap(portraitBanner.view.superview)

    // Same actual layout width must not create another banner.
    layoutBannerContainer()
    XCTAssertEqual(portraitContainer.bounds.width, 390, accuracy: 0.5)
    drainMainQueue()
    XCTAssertEqual(createdBanners.count, 1)
    XCTAssertTrue(portraitContainer.superview === containerView)

    // Resizing without an orientation notification must rebuild the banner.
    containerView.frame = CGRect(x: 0, y: 0, width: 844, height: 390)
    layoutBannerContainer()
    XCTAssertEqual(portraitContainer.bounds.width, 844, accuracy: 0.5)
    drainMainQueue()

    XCTAssertEqual(createdBanners.count, 2)
    XCTAssertNil(portraitBanner.view.superview)
    XCTAssertNil(portraitContainer.superview)
    let landscapeBanner = try XCTUnwrap(createdBanners.last)
    XCTAssertEqual(landscapeBanner.adUnitID, "ca-app-pub-test/5")
    XCTAssertEqual(landscapeBanner.bannerWidth, 844, accuracy: 0.5)
    XCTAssertEqual(landscapeBanner.loadCount, 1)
    XCTAssertTrue(landscapeBanner.view.superview?.superview === containerView)
    XCTAssertEqual(emittedEvents.last?.name, "banner_height_changed")
    XCTAssertEqual(try XCTUnwrap(emittedEvents.last?.height), 50.0, accuracy: 1e-6)

    // A resize queued while consent is valid must not create an ad if
    // consent is revoked before the deferred rebuild.
    containerView.frame = CGRect(x: 0, y: 0, width: 390, height: 844)
    layoutBannerContainer()
    let landscapeContainer = try XCTUnwrap(landscapeBanner.view.superview)
    XCTAssertEqual(landscapeContainer.bounds.width, 390, accuracy: 0.5)
    info.canRequestAds = false
    drainMainQueue()
    XCTAssertEqual(createdBanners.count, 2)
    XCTAssertNil(landscapeBanner.view.superview)
    XCTAssertNil(landscapeContainer.superview)
    XCTAssertEqual(try XCTUnwrap(emittedEvents.last?.height), 0.0, accuracy: 1e-6)
  }

  func testHideCancelsLayoutRebuildAndRemovesContainer() throws {
    let info = FakeConsentInformation(canRequestAds: true)
    let plugin = makePlugin(consentInfo: info)
    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)
    try plugin.show_banner(
      InvokeRecorder().create(command: "show_banner", argsJson: #"{"adUnitId":"ca-app-pub-test/7"}"#)
    )
    layoutBannerContainer()
    drainMainQueue()
    let banner = try XCTUnwrap(createdBanners.first)
    let layoutContainer = try XCTUnwrap(banner.view.superview)
    containerView.frame = CGRect(x: 0, y: 0, width: 844, height: 390)
    layoutBannerContainer()
    XCTAssertEqual(layoutContainer.bounds.width, 844, accuracy: 0.5)
    try plugin.hide_banner(InvokeRecorder().create(command: "hide_banner"))
    drainMainQueue()
    XCTAssertEqual(createdBanners.count, 1)
    XCTAssertNil(banner.view.superview)
    XCTAssertNil(layoutContainer.superview)
    XCTAssertEqual(try XCTUnwrap(emittedEvents.last?.height), 0.0, accuracy: 1e-6)
  }

  func testShowBannerRejectsOnInvalidArgsOrMissingContainerView() throws {
    let info = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: info, hasContainer: false)

    try plugin.initialize(InvokeRecorder().create(command: "initialize"))
    info.pendingUpdateCompletion?(nil)

    let badArgsRecorder = InvokeRecorder()
    try plugin.show_banner(badArgsRecorder.create(command: "show_banner", argsJson: "{}"))
    XCTAssertFalse(badArgsRecorder.didResolve)
    XCTAssertTrue(badArgsRecorder.didReject)
    XCTAssertEqual(createdBanners.count, 0)

    let noContainerRecorder = InvokeRecorder()
    try plugin.show_banner(
      noContainerRecorder.create(
        command: "show_banner",
        argsJson: #"{"adUnitId":"ca-app-pub-test/6"}"#
      )
    )
    XCTAssertFalse(noContainerRecorder.didResolve)
    XCTAssertTrue(noContainerRecorder.didReject)
    XCTAssertEqual(
      try noContainerRecorder.rejectedJSON()["message"] as? String,
      "Failed to show banner: no view available to attach the banner"
    )
    XCTAssertEqual(createdBanners.count, 0)
  }

  func testShowPrivacyOptionsResolvesWithoutPresentingBeforeInitialize() throws {
    let info = FakeConsentInformation(canRequestAds: true, formStatus: .unavailable)
    let plugin = makePlugin(consentInfo: info)

    let recorder = InvokeRecorder()
    try plugin.show_privacy_options(recorder.create(command: "show_privacy_options"))

    XCTAssertTrue(recorder.didResolve)
    XCTAssertFalse(recorder.didReject)
    XCTAssertEqual(privacyOptionsPresentCount, 0)
    XCTAssertEqual(mobileAdsStartCount, 0)
  }
}
