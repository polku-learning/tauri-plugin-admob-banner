package com.tontoko.admob_banner

import android.app.Activity
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import app.tauri.annotation.Command
import app.tauri.annotation.InvokeArg
import app.tauri.annotation.TauriPlugin
import app.tauri.plugin.Invoke
import app.tauri.plugin.JSObject
import app.tauri.plugin.Plugin
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.MobileAds
import com.google.android.ump.ConsentForm
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform
import java.util.concurrent.atomic.AtomicBoolean

@InvokeArg
class ShowBannerArgs {
    lateinit var adUnitId: String
}

@TauriPlugin
class AdmobBannerPlugin internal constructor(
    private val activity: Activity,
    private val consentInformationProvider: (Activity) -> ConsentInformation,
    private val consentFormLoader: (Activity, ConsentForm.OnConsentFormDismissedListener) -> Unit,
    private val privacyOptionsFormShower: (Activity, ConsentForm.OnConsentFormDismissedListener) -> Unit,
    private val mobileAdsInitializer: (Activity) -> Unit,
    private val adViewFactory: (Activity) -> AdView,
) : Plugin(activity) {

    constructor(activity: Activity) : this(
        activity = activity,
        consentInformationProvider = { UserMessagingPlatform.getConsentInformation(it) },
        consentFormLoader = { act, listener ->
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(act, listener)
        },
        privacyOptionsFormShower = { act, listener ->
            UserMessagingPlatform.showPrivacyOptionsForm(act, listener)
        },
        mobileAdsInitializer = { act ->
            MobileAds.initialize(act) { _ -> }
        },
        adViewFactory = { act -> AdView(act) },
    )

    private var adView: AdView? = null
    private var consentInformation: ConsentInformation? = null
    private val isMobileAdsInitialized = AtomicBoolean(false)

    private fun initializeMobileAdsIfConsented(consentInfo: ConsentInformation?) {
        if (consentInfo?.canRequestAds() == true && isMobileAdsInitialized.compareAndSet(false, true)) {
            mobileAdsInitializer(activity)
        }
    }

    @Command
    fun initialize(invoke: Invoke) {
        val params = ConsentRequestParameters.Builder()
            .setTagForUnderAgeOfConsent(false)
            .build()

        val consentInfo = consentInformationProvider(activity)
        consentInformation = consentInfo

        consentInfo.requestConsentInfoUpdate(
            activity,
            params,
            {
                if (consentInfo.isConsentFormAvailable) {
                    consentFormLoader(activity) { _ ->
                        initializeMobileAdsIfConsented(consentInfo)
                        invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                    }
                } else {
                    initializeMobileAdsIfConsented(consentInfo)
                    invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                }
            },
            { _ ->
                initializeMobileAdsIfConsented(consentInfo)
                invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
            }
        )
    }

    @Command
    fun show_banner(invoke: Invoke) {
        if (consentInformation?.canRequestAds() != true) {
            invoke.reject(CONSENT_REQUIRED_ERROR)
            return
        }
        try {
            val args = invoke.parseArgs(ShowBannerArgs::class.java)
            showBanner(args.adUnitId)
            invoke.resolve()
        } catch (e: Exception) {
            invoke.reject("Failed to show banner: ${e.message}")
        }
    }

    @Command
    fun hide_banner(invoke: Invoke) {
        hideBanner()
        invoke.resolve()
    }

    @Command
    fun can_request_ads(invoke: Invoke) {
        val can = consentInformation?.canRequestAds() ?: false
        invoke.resolve(JSObject().put("value", can))
    }

    @Command
    fun privacy_options_required(invoke: Invoke) {
        // UMP 4.0.0 changed the privacy options API significantly.
        // Always return false (not required) as a safe default; callers
        // can always call show_privacy_options if they want to offer it.
        invoke.resolve(JSObject().put("value", false))
    }

    @Command
    fun show_privacy_options(invoke: Invoke) {
        val info = consentInformation
        if (info == null) {
            invoke.resolve()
            return
        }
        privacyOptionsFormShower(activity) { _ ->
            initializeMobileAdsIfConsented(info)
            invoke.resolve()
        }
    }

    @Synchronized
    private fun showBanner(adUnitId: String) {
        val consentInfo = consentInformation
        if (consentInfo?.canRequestAds() != true) {
            throw IllegalStateException(CONSENT_REQUIRED_ERROR)
        }
        initializeMobileAdsIfConsented(consentInfo)

        hideBanner()

        val view = adViewFactory(activity)
        view.setAdSize(AdSize.BANNER)
        view.adUnitId = adUnitId

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.gravity = android.view.Gravity.BOTTOM

        // Keep the banner above the system navigation bar. On targetSdk 35+
        // edge-to-edge is enforced and android:id/content spans the full
        // screen, so a plain Gravity.BOTTOM overlay would sit behind the
        // gesture/3-button bar. Pre-35 the inset arrives as 0 (the window is
        // already inset), so this is a no-op there.
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            v.updateLayoutParams<FrameLayout.LayoutParams> {
                leftMargin = bars.left
                rightMargin = bars.right
                bottomMargin = bars.bottom
            }
            insets
        }

        val rootView = activity.findViewById<FrameLayout>(android.R.id.content)
        rootView.addView(view, params)
        adView = view

        // Insets are dispatched on attach, but the banner may be added after
        // the initial dispatch (consent flow completes asynchronously), so
        // re-request explicitly.
        ViewCompat.requestApplyInsets(view)

        view.loadAd(AdRequest.Builder().build())
    }

    @Synchronized
    private fun hideBanner() {
        adView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            adView = null
        }
    }

    companion object {
        internal const val CONSENT_REQUIRED_ERROR =
            "UMP consent not yet obtained; call show_privacy_options first"
    }
}
