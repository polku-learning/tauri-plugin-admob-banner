package com.tontoko.admob_banner

import android.app.Activity
import android.content.Context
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
import com.google.android.ump.FormError
import com.google.android.ump.UserMessagingPlatform
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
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
    private val mobileAdsInitializer: (Context) -> Unit,
    private val adViewFactory: (Activity) -> AdView,
    private val backgroundExecutor: ExecutorService? = null,
    private val backgroundRunner: (() -> Unit) -> Unit = { task ->
        backgroundExecutor?.execute(task) ?: task()
    },
) : Plugin(activity) {

    constructor(activity: Activity) : this(
        activity = activity,
        executor = Executors.newSingleThreadExecutor(),
    )

    private constructor(activity: Activity, executor: ExecutorService) : this(
        activity = activity,
        consentInformationProvider = { UserMessagingPlatform.getConsentInformation(it) },
        consentFormLoader = { act, listener ->
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(act, listener)
        },
        privacyOptionsFormShower = { act, listener ->
            UserMessagingPlatform.showPrivacyOptionsForm(act, listener)
        },
        mobileAdsInitializer = { ctx ->
            MobileAds.initialize(ctx) { _ -> }
        },
        adViewFactory = { act -> AdView(act) },
        backgroundExecutor = executor,
        backgroundRunner = { task -> executor.execute(task) },
    )

    private var adView: AdView? = null
    private var consentInformation: ConsentInformation? = null
    private val isMobileAdsInitialized = AtomicBoolean(false)

    internal fun initializeMobileAdsIfConsented(consentInfo: ConsentInformation?) {
        if (consentInfo?.canRequestAds() == true && isMobileAdsInitialized.compareAndSet(false, true)) {
            val appContext = activity.applicationContext ?: activity
            backgroundRunner {
                mobileAdsInitializer(appContext)
            }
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
        val required = isPrivacyOptionsRequired(consentInformation)
        invoke.resolve(JSObject().put("value", required))
    }

    @Command
    fun show_privacy_options(invoke: Invoke) {
        val info = consentInformation
        if (info == null) {
            invoke.resolve()
            return
        }
        privacyOptionsFormShower(activity) { formError ->
            initializeMobileAdsIfConsented(info)
            handlePrivacyOptionsDismissed(
                info = info,
                formError = formError,
                onHideBanner = ::hideBanner,
                onResolve = { invoke.resolve() },
                onReject = { message -> invoke.reject(message) },
            )
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDestroy() {
        super.onDestroy()
        hideBanner()
        backgroundExecutor?.shutdown()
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

        internal fun isPrivacyOptionsRequired(info: ConsentInformation?): Boolean {
            return info?.privacyOptionsRequirementStatus ==
                ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED
        }

        internal fun handlePrivacyOptionsDismissed(
            info: ConsentInformation,
            formError: FormError?,
            onHideBanner: () -> Unit,
            onResolve: () -> Unit,
            onReject: (String) -> Unit,
        ) {
            if (!info.canRequestAds()) {
                onHideBanner()
            }
            if (formError != null) {
                onReject("Privacy options form error (${formError.errorCode}): ${formError.message}")
            } else {
                onResolve()
            }
        }
    }
}
