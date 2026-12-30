package com.tontoko.admob_banner

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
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

internal data class BannerDimensions(
    val widthDp: Int,
    val adSize: AdSize,
    val heightDp: Double,
)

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
    private val uiThreadRunner: (() -> Unit) -> Unit = { block -> block() },
    private val bannerDimensionsResolver: (Activity, ViewGroup) -> BannerDimensions = { act, root ->
        resolveAnchoredAdaptiveBannerDimensions(act, root)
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
        backgroundRunner = { task ->
            try {
                executor.execute(task)
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // Plugin/activity was destroyed while a late consent callback was in flight.
            }
        },
        uiThreadRunner = { block -> activity.runOnUiThread(block) },
        bannerDimensionsResolver = { act, root -> resolveAnchoredAdaptiveBannerDimensions(act, root) },
    )

    // All mutable UI/banner state is confined to uiThreadRunner (Activity UI thread in production).
    private var adView: AdView? = null
    private var currentAdUnitId: String? = null
    private var currentBannerWidthDp: Int = 0
    private var consentInformation: ConsentInformation? = null
    private val isMobileAdsInitialized = AtomicBoolean(false)

    internal fun initializeMobileAdsIfConsented(consentInfo: ConsentInformation?) {
        if (activity.isFinishing || activity.isDestroyed) {
            return
        }
        if (consentInfo?.canRequestAds() == true && isMobileAdsInitialized.compareAndSet(false, true)) {
            val appContext = activity.applicationContext ?: activity
            backgroundRunner {
                mobileAdsInitializer(appContext)
            }
        }
    }

    @Command
    fun initialize(invoke: Invoke) {
        uiThreadRunner {
            if (activity.isFinishing || activity.isDestroyed) {
                invoke.resolve(JSObject().put("can_request_ads", false))
                return@uiThreadRunner
            }

            val params = ConsentRequestParameters.Builder()
                .setTagForUnderAgeOfConsent(false)
                .build()

            val consentInfo = consentInformationProvider(activity)
            consentInformation = consentInfo

            consentInfo.requestConsentInfoUpdate(
                activity,
                params,
                {
                    uiThreadRunner {
                        if (consentInfo.isConsentFormAvailable && !activity.isFinishing && !activity.isDestroyed) {
                            consentFormLoader(activity) { _ ->
                                uiThreadRunner {
                                    initializeMobileAdsIfConsented(consentInfo)
                                    invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                                }
                            }
                        } else {
                            initializeMobileAdsIfConsented(consentInfo)
                            invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                        }
                    }
                },
                { _ ->
                    uiThreadRunner {
                        initializeMobileAdsIfConsented(consentInfo)
                        invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                    }
                }
            )
        }
    }

    @Command
    fun show_banner(invoke: Invoke) {
        uiThreadRunner {
            val consentInfo = consentInformation
            if (consentInfo == null) {
                invoke.reject("AdMob not initialized; call initialize() first")
                return@uiThreadRunner
            }
            if (!consentInfo.canRequestAds()) {
                invoke.reject(CONSENT_REQUIRED_ERROR)
                return@uiThreadRunner
            }
            if (activity.isFinishing || activity.isDestroyed) {
                invoke.reject("Failed to show banner: activity is finishing or destroyed")
                return@uiThreadRunner
            }
            val args = try {
                invoke.parseArgs(ShowBannerArgs::class.java)
            } catch (e: Exception) {
                invoke.reject("Failed to show banner: ${e.message}")
                return@uiThreadRunner
            }
            try {
                val heightDp = showBanner(args.adUnitId)
                invoke.resolve(JSObject().put("height", heightDp))
            } catch (e: Exception) {
                invoke.reject("Failed to show banner: ${e.message}")
            }
        }
    }

    @Command
    fun hide_banner(invoke: Invoke) {
        uiThreadRunner {
            hideBanner(emitEvent = true)
            invoke.resolve()
        }
    }

    @Command
    fun can_request_ads(invoke: Invoke) {
        uiThreadRunner {
            val can = consentInformation?.canRequestAds() ?: false
            invoke.resolve(JSObject().put("value", can))
        }
    }

    @Command
    fun privacy_options_required(invoke: Invoke) {
        uiThreadRunner {
            val required = isPrivacyOptionsRequired(consentInformation)
            invoke.resolve(JSObject().put("value", required))
        }
    }

    @Command
    fun show_privacy_options(invoke: Invoke) {
        uiThreadRunner {
            val info = consentInformation
            if (info == null || activity.isFinishing || activity.isDestroyed) {
                invoke.resolve()
                return@uiThreadRunner
            }
            privacyOptionsFormShower(activity) { formError ->
                uiThreadRunner {
                    initializeMobileAdsIfConsented(info)
                    handlePrivacyOptionsDismissed(
                        info = info,
                        formError = formError,
                        onHideBanner = { hideBanner(emitEvent = true) },
                        onResolve = { invoke.resolve() },
                        onReject = { message -> invoke.reject(message) },
                    )
                }
            }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPause() {
        super.onPause()
        uiThreadRunner {
            adView?.pause()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onResume() {
        super.onResume()
        uiThreadRunner {
            adView?.resume()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDestroy() {
        super.onDestroy()
        uiThreadRunner {
            hideBanner(emitEvent = false)
        }
        backgroundExecutor?.shutdown()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        uiThreadRunner {
            val adUnitId = currentAdUnitId ?: return@uiThreadRunner
            if (adView == null || activity.isFinishing || activity.isDestroyed) {
                return@uiThreadRunner
            }
            val rootView = activity.findViewById<FrameLayout>(android.R.id.content) ?: return@uiThreadRunner
            rootView.post {
                if (adView == null || currentAdUnitId != adUnitId || activity.isFinishing || activity.isDestroyed) {
                    return@post
                }
                val next = bannerDimensionsResolver(activity, rootView)
                if (next.widthDp != currentBannerWidthDp) {
                    showBanner(adUnitId)
                }
            }
        }
    }

    private fun showBanner(adUnitId: String): Double {
        val consentInfo = consentInformation
            ?: throw IllegalStateException("AdMob not initialized; call initialize() first")
        if (!consentInfo.canRequestAds()) {
            throw IllegalStateException(CONSENT_REQUIRED_ERROR)
        }
        initializeMobileAdsIfConsented(consentInfo)

        hideBanner(emitEvent = false)

        val rootView = activity.findViewById<FrameLayout>(android.R.id.content)
            ?: throw IllegalStateException("Root content view not available")

        val dimensions = bannerDimensionsResolver(activity, rootView)
        val view = adViewFactory(activity)
        view.setAdSize(dimensions.adSize)
        view.adUnitId = adUnitId

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL

        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            applyBannerWindowInsets(v, insets)
        }

        rootView.addView(view, params)
        adView = view
        currentAdUnitId = adUnitId
        currentBannerWidthDp = dimensions.widthDp

        ViewCompat.requestApplyInsets(view)

        view.loadAd(AdRequest.Builder().build())
        emitBannerHeight(dimensions.heightDp)
        return dimensions.heightDp
    }

    private fun hideBanner(emitEvent: Boolean = true) {
        adView?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            view.destroy()
            adView = null
        }
        currentAdUnitId = null
        currentBannerWidthDp = 0
        if (emitEvent) {
            emitBannerHeight(0.0)
        }
    }

    private fun emitBannerHeight(heightDp: Double) {
        trigger("banner_height_changed", JSObject().put("height", heightDp))
    }

    companion object {
        internal const val CONSENT_REQUIRED_ERROR =
            "UMP consent not yet obtained; call show_privacy_options first"

        internal fun applyBannerWindowInsets(
            view: View,
            insets: WindowInsetsCompat,
        ): WindowInsetsCompat {
            val currentParams = view.layoutParams as? FrameLayout.LayoutParams ?: return insets
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            if (
                currentParams.leftMargin != bars.left ||
                currentParams.rightMargin != bars.right ||
                currentParams.bottomMargin != bars.bottom
            ) {
                view.updateLayoutParams<FrameLayout.LayoutParams> {
                    leftMargin = bars.left
                    rightMargin = bars.right
                    bottomMargin = bars.bottom
                }
            }
            return insets
        }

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

        internal fun logicalPixels(physicalPixels: Int, density: Float): Double =
            physicalPixels.toDouble() / (density.takeIf { it > 0f } ?: 1f)

        internal fun computeSafeAdWidthDp(activity: Activity, rootView: ViewGroup): Int {
            val density = activity.resources.displayMetrics.density
            val totalWidthPx = if (rootView.width > 0) {
                rootView.width
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.windowManager.currentWindowMetrics.bounds.width()
            } else {
                activity.resources.displayMetrics.widthPixels
            }

            val horizontalInsetPx = ViewCompat.getRootWindowInsets(rootView)?.let { insets ->
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.navigationBars() or
                        WindowInsetsCompat.Type.displayCutout()
                )
                bars.left + bars.right
            } ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets = activity.windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(
                        WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()
                    )
                insets.left + insets.right
            } else {
                0
            }

            val safeWidthPx = (totalWidthPx - horizontalInsetPx).coerceAtLeast(1)
            return logicalPixels(safeWidthPx, density).toInt().coerceAtLeast(1)
        }

        internal fun resolveAnchoredAdaptiveBannerDimensions(
            activity: Activity,
            rootView: ViewGroup,
        ): BannerDimensions {
            val adWidthDp = computeSafeAdWidthDp(activity, rootView)
            val adSize = AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, adWidthDp)
            val density = activity.resources.displayMetrics.density
            val heightDp = if (adSize.height > 0) {
                adSize.height.toDouble()
            } else {
                logicalPixels(adSize.getHeightInPixels(activity), density)
            }
            return BannerDimensions(widthDp = adWidthDp, adSize = adSize, heightDp = heightDp)
        }
    }
}
