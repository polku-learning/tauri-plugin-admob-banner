package com.tontoko.admob_banner

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import androidx.core.graphics.Insets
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
    private val bannerContainerFactory: (Activity) -> FrameLayout = { FrameLayout(it) },
    private val backgroundExecutor: ExecutorService? = null,
    private val backgroundRunner: (() -> Unit) -> Unit = { task ->
        backgroundExecutor?.execute(task) ?: task()
    },
    private val uiThreadRunner: (() -> Unit) -> Unit = { block -> block() },
    private val bannerDimensionsResolver: (Activity, Int) -> BannerDimensions = { act, widthDp ->
        resolveAnchoredAdaptiveBannerDimensions(act, widthDp)
    },
    private val bannerHeightSink: ((Double) -> Unit)? = null,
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
        bannerDimensionsResolver = { act, widthDp -> resolveAnchoredAdaptiveBannerDimensions(act, widthDp) },
    )

    // All mutable UI/banner state is confined to uiThreadRunner (Activity UI thread in production).
    private class ActiveBanner(
        val root: FrameLayout,
        val container: FrameLayout,
        var view: AdView,
        val adUnitId: String,
        var widthDp: Int,
    ) {
        var layoutListener: View.OnLayoutChangeListener? = null
        var pendingResize: Runnable? = null
    }

    private var activeBanner: ActiveBanner? = null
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

    private fun completeInitialize(invoke: Invoke, consentInfo: ConsentInformation) {
        val canRequestAds = consentInfo.canRequestAds()
        if (consentInformation === consentInfo) {
            if (canRequestAds) {
                initializeMobileAdsIfConsented(consentInfo)
            } else if (activeBanner != null) {
                hideBanner(emitEvent = true)
            }
        }
        invoke.resolve(JSObject().put("can_request_ads", canRequestAds))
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
                                    completeInitialize(invoke, consentInfo)
                                }
                            }
                        } else {
                            completeInitialize(invoke, consentInfo)
                        }
                    }
                },
                { _ ->
                    uiThreadRunner {
                        completeInitialize(invoke, consentInfo)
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
            val previousBanner = activeBanner
            try {
                val heightDp = showBanner(args.adUnitId)
                invoke.resolve(JSObject().put("height", heightDp))
            } catch (e: Exception) {
                // Replacement may already have removed the published banner or attached a partial one.
                // Only reconcile when ownership changed; a preflight failure keeps the current banner.
                if (activeBanner !== previousBanner) {
                    hideBanner(emitEvent = true)
                }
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
            activeBanner?.view?.pause()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onResume() {
        super.onResume()
        uiThreadRunner {
            activeBanner?.view?.resume()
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

        val bars = currentSafeInsets(activity, rootView)
        val widthDp = computeSafeAdWidthDp(activity, rootView, bars)
        val dimensions = bannerDimensionsResolver(activity, widthDp)
        val container = bannerContainerFactory(activity)
        val view = attachAdView(container, adUnitId, dimensions)

        // The frame spans the safe rectangle; center the ad only inside it.
        // Applying asymmetric margins to a centered AdView in the entire root
        // shifts the ad by the wrong distance.
        val params = FrameLayout.LayoutParams(0, 0).apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            gravity = Gravity.BOTTOM
            leftMargin = bars.left
            rightMargin = bars.right
            bottomMargin = bars.bottom
        }

        val banner = ActiveBanner(rootView, container, view, adUnitId, widthDp)
        activeBanner = banner
        ViewCompat.setOnApplyWindowInsetsListener(container) { v, insets ->
            applyBannerWindowInsets(v, insets)
        }
        // The container's laid-out width already excludes its safe margins.
        // This is the single resize entry for rotations, insets, and window resizes.
        val listener = View.OnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            scheduleResize(banner, right - left)
        }
        banner.layoutListener = listener
        container.addOnLayoutChangeListener(listener)

        rootView.addView(container, params)
        ViewCompat.requestApplyInsets(container)

        view.loadAd(AdRequest.Builder().build())
        emitBannerHeight(dimensions.heightDp)
        return dimensions.heightDp
    }

    private fun attachAdView(container: FrameLayout, adUnitId: String, dimensions: BannerDimensions): AdView {
        val view = adViewFactory(activity)
        view.setAdSize(dimensions.adSize)
        view.adUnitId = adUnitId
        val params = FrameLayout.LayoutParams(0, 0).apply {
            width = ViewGroup.LayoutParams.WRAP_CONTENT
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            gravity = Gravity.CENTER_HORIZONTAL
        }
        container.addView(view, params)
        return view
    }

    private fun cancelResize(banner: ActiveBanner) {
        banner.pendingResize?.let { banner.container.removeCallbacks(it) }
        banner.pendingResize = null
    }

    private fun scheduleResize(banner: ActiveBanner, widthPx: Int) {
        if (activeBanner !== banner || widthPx <= 0) return
        val density = activity.resources.displayMetrics.density
        cancelResize(banner)
        if (safeWidthDp(widthPx, density) == banner.widthDp) return

        // Coalesce intermediate layout passes. The runnable identity also
        // prevents superseded work from reloading an ad after hide/replacement.
        val resize = object : Runnable {
            override fun run() {
                if (activeBanner !== banner || banner.pendingResize !== this) return
                banner.pendingResize = null
                val settledWidth = banner.container.width
                if (settledWidth <= 0) return
                val nextWidthDp = safeWidthDp(settledWidth, activity.resources.displayMetrics.density)
                if (nextWidthDp == banner.widthDp) return
                if (activity.isFinishing || activity.isDestroyed || consentInformation?.canRequestAds() != true) {
                    hideBanner(emitEvent = true)
                    return
                }
                val dimensions = bannerDimensionsResolver(activity, nextWidthDp)
                val previous = banner.view
                banner.container.removeView(previous)
                previous.destroy()
                val next = attachAdView(banner.container, banner.adUnitId, dimensions)
                banner.view = next
                banner.widthDp = nextWidthDp
                next.loadAd(AdRequest.Builder().build())
                emitBannerHeight(dimensions.heightDp)
            }
        }
        banner.pendingResize = resize
        banner.container.post(resize)
    }

    private fun hideBanner(emitEvent: Boolean = true) {
        val banner = activeBanner
        activeBanner = null
        if (banner != null) {
            cancelResize(banner)
            banner.layoutListener?.let { banner.container.removeOnLayoutChangeListener(it) }
            ViewCompat.setOnApplyWindowInsetsListener(banner.container, null)
            banner.container.removeView(banner.view)
            banner.root.removeView(banner.container)
            banner.view.destroy()
        }
        if (emitEvent) {
            emitBannerHeight(0.0)
        }
    }

    private fun emitBannerHeight(heightDp: Double) {
        val sink = bannerHeightSink
        if (sink != null) {
            sink(heightDp)
        } else {
            trigger("banner_height_changed", JSObject().put("height", heightDp))
        }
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

        private fun safeWidthDp(widthPx: Int, density: Float): Int =
            logicalPixels(widthPx.coerceAtLeast(1), density).toInt().coerceAtLeast(1)

        internal fun computeSafeAdWidthDp(
            activity: Activity,
            rootView: ViewGroup,
            bars: Insets = currentSafeInsets(activity, rootView),
        ): Int {
            val density = activity.resources.displayMetrics.density
            val totalWidthPx = if (rootView.width > 0) {
                rootView.width
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.windowManager.currentWindowMetrics.bounds.width()
            } else {
                activity.resources.displayMetrics.widthPixels
            }

            return safeWidthDp(totalWidthPx - bars.left - bars.right, density)
        }

        private fun currentSafeInsets(activity: Activity, rootView: ViewGroup): Insets =
            ViewCompat.getRootWindowInsets(rootView)?.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
            ) ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val insets = activity.windowManager.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(
                        WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()
                    )
                Insets.of(insets.left, insets.top, insets.right, insets.bottom)
            } else {
                Insets.NONE
            }

        internal fun resolveAnchoredAdaptiveBannerDimensions(
            activity: Activity,
            widthDp: Int,
        ): BannerDimensions {
            val adSize = AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, widthDp)
            val density = activity.resources.displayMetrics.density
            val heightDp = if (adSize.height > 0) {
                adSize.height.toDouble()
            } else {
                logicalPixels(adSize.getHeightInPixels(activity), density)
            }
            return BannerDimensions(adSize = adSize, heightDp = heightDp)
        }
    }
}
