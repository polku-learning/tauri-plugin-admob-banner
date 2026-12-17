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
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.FormError
import com.google.android.ump.UserMessagingPlatform

@InvokeArg
class ShowBannerArgs {
    lateinit var adUnitId: String
}

@TauriPlugin
class AdmobBannerPlugin(private val activity: Activity): Plugin(activity) {

    private var adView: AdView? = null
    private var consentInformation: ConsentInformation? = null

    @Command
    fun initialize(invoke: Invoke) {
        val params = ConsentRequestParameters.Builder()
            .setTagForUnderAgeOfConsent(false)
            .build()

        val consentInfo = UserMessagingPlatform.getConsentInformation(activity)
        consentInformation = consentInfo

        consentInfo.requestConsentInfoUpdate(
            activity,
            params,
            {
                if (consentInfo.isConsentFormAvailable) {
                    UserMessagingPlatform.loadAndShowConsentFormIfRequired(activity) { _ ->
                        invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                    }
                } else {
                    invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
                }
            },
            { _ ->
                invoke.resolve(JSObject().put("can_request_ads", consentInfo.canRequestAds()))
            }
        )

        MobileAds.initialize(activity) { _ -> }
    }

    @Command
    fun show_banner(invoke: Invoke) {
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
        val can = consentInformation?.canRequestAds() ?: true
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
        UserMessagingPlatform.showPrivacyOptionsForm(activity) { formError ->
            handlePrivacyOptionsDismissed(
                info = info,
                formError = formError,
                onHideBanner = ::hideBanner,
                onResolve = { invoke.resolve() },
                onReject = { message -> invoke.reject(message) }
            )
        }
    }

    companion object {
        internal fun isPrivacyOptionsRequired(info: ConsentInformation?): Boolean {
            return info?.privacyOptionsRequirementStatus ==
                ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED
        }

        internal fun handlePrivacyOptionsDismissed(
            info: ConsentInformation,
            formError: FormError?,
            onHideBanner: () -> Unit,
            onResolve: () -> Unit,
            onReject: (String) -> Unit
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

    @Synchronized
    private fun showBanner(adUnitId: String) {
        hideBanner()

        val view = AdView(activity)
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
}
