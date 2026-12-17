package com.tontoko.admob_banner

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.view.Gravity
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
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.UserMessagingPlatform

@InvokeArg
class ShowBannerArgs {
    lateinit var adUnitId: String
}

@TauriPlugin
class AdmobBannerPlugin(private val activity: Activity) : Plugin(activity) {

    // All mutable plugin state is confined to the Activity UI thread.
    private var adView: AdView? = null
    private var currentAdUnitId: String? = null
    private var currentBannerWidthDp: Int = 0
    private var consentInformation: ConsentInformation? = null

    @Command
    fun initialize(invoke: Invoke) {
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) {
                invoke.resolve(JSObject().put("can_request_ads", false))
                return@runOnUiThread
            }

            val params = ConsentRequestParameters.Builder()
                .setTagForUnderAgeOfConsent(false)
                .build()

            val consentInfo = UserMessagingPlatform.getConsentInformation(activity)
            consentInformation = consentInfo

            consentInfo.requestConsentInfoUpdate(
                activity,
                params,
                {
                    activity.runOnUiThread {
                        if (consentInfo.isConsentFormAvailable && !activity.isFinishing && !activity.isDestroyed) {
                            UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) { _ ->
                                invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                            }
                        } else {
                            invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                        }
                    }
                },
                { _ ->
                    activity.runOnUiThread {
                        invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                    }
                }
            )

            MobileAds.initialize(activity) { _ -> }
        }
    }

    @Command
    fun show_banner(invoke: Invoke) {
        val args = try {
            invoke.parseArgs(ShowBannerArgs::class.java)
        } catch (e: Exception) {
            invoke.reject("Failed to show banner: ${e.message}")
            return
        }

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) {
                invoke.reject("Failed to show banner: activity is finishing or destroyed")
                return@runOnUiThread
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
        activity.runOnUiThread {
            hideBanner(emitEvent = true)
            invoke.resolve()
        }
    }

    @Command
    fun can_request_ads(invoke: Invoke) {
        activity.runOnUiThread {
            val can = consentInformation?.canRequestAds() ?: false
            invoke.resolve(JSObject().put("value", can))
        }
    }

    @Command
    fun privacy_options_required(invoke: Invoke) {
        activity.runOnUiThread {
            val info = consentInformation ?: UserMessagingPlatform.getConsentInformation(activity)
            val required = info.privacyOptionsRequirementStatus ==
                ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED
            invoke.resolve(JSObject().put("value", required))
        }
    }

    @Command
    fun show_privacy_options(invoke: Invoke) {
        activity.runOnUiThread {
            val info = consentInformation
            if (info == null || activity.isFinishing || activity.isDestroyed) {
                invoke.resolve()
                return@runOnUiThread
            }
            UserMessagingPlatform.showPrivacyOptionsForm(activity) { _ ->
                invoke.resolve()
            }
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onPause() {
        super.onPause()
        activity.runOnUiThread {
            adView?.pause()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onResume() {
        super.onResume()
        activity.runOnUiThread {
            adView?.resume()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onDestroy() {
        super.onDestroy()
        activity.runOnUiThread {
            hideBanner(emitEvent = false)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        activity.runOnUiThread {
            val adUnitId = currentAdUnitId ?: return@runOnUiThread
            if (adView == null || activity.isFinishing || activity.isDestroyed) {
                return@runOnUiThread
            }
            val rootView = activity.findViewById<FrameLayout>(android.R.id.content) ?: return@runOnUiThread
            // Wait for the window layout and insets to settle after rotation before recomputing width.
            rootView.post {
                if (adView == null || currentAdUnitId != adUnitId || activity.isFinishing || activity.isDestroyed) {
                    return@post
                }
                val newWidthDp = computeSafeAdWidthDp(rootView)
                if (newWidthDp != currentBannerWidthDp) {
                    showBanner(adUnitId)
                }
            }
        }
    }

    private fun computeSafeAdWidthDp(rootView: ViewGroup): Int {
        val density = activity.resources.displayMetrics.density.coerceAtLeast(1f)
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
        return (safeWidthPx / density).toInt().coerceAtLeast(1)
    }

    private fun showBanner(adUnitId: String): Double {
        hideBanner(emitEvent = false)

        val rootView = activity.findViewById<FrameLayout>(android.R.id.content)
            ?: throw IllegalStateException("Root content view not available")

        val adWidthDp = computeSafeAdWidthDp(rootView)
        val adSize = AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, adWidthDp)
        val density = activity.resources.displayMetrics.density.coerceAtLeast(1f)
        val heightDp = if (adSize.height > 0) {
            adSize.height.toDouble()
        } else {
            adSize.getHeightInPixels(activity).toDouble() / density
        }

        val view = AdView(activity)
        view.setAdSize(adSize)
        view.adUnitId = adUnitId

        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL

        // Keep the banner above the system navigation bar and clear of display cutouts.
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

        rootView.addView(view, params)
        adView = view
        currentAdUnitId = adUnitId
        currentBannerWidthDp = adWidthDp

        // Insets are dispatched on attach, but the banner may be added after
        // the initial dispatch (consent flow completes asynchronously), so
        // re-request explicitly.
        ViewCompat.requestApplyInsets(view)

        view.loadAd(AdRequest.Builder().build())
        emitBannerHeight(heightDp)
        return heightDp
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
}
