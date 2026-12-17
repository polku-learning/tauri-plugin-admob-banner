package com.tontoko.admob_banner

import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentInformation.PrivacyOptionsRequirementStatus
import com.google.android.ump.FormError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class AdmobBannerPluginTest {

    private fun fakeConsentInformation(
        privacyStatus: PrivacyOptionsRequirementStatus = PrivacyOptionsRequirementStatus.UNKNOWN,
        canRequestAds: Boolean = false
    ): ConsentInformation {
        return Proxy.newProxyInstance(
            ConsentInformation::class.java.classLoader,
            arrayOf(ConsentInformation::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPrivacyOptionsRequirementStatus" -> privacyStatus
                "canRequestAds" -> canRequestAds
                "isConsentFormAvailable" -> false
                "getConsentStatus" -> ConsentInformation.ConsentStatus.UNKNOWN
                else -> null
            }
        } as ConsentInformation
    }

    @Test
    fun privacyOptionsRequired_returnsTrueWhenStatusIsRequired() {
        val info = fakeConsentInformation(
            privacyStatus = PrivacyOptionsRequirementStatus.REQUIRED
        )
        assertTrue(AdmobBannerPlugin.isPrivacyOptionsRequired(info))
    }

    @Test
    fun privacyOptionsRequired_returnsFalseWhenStatusIsNotRequired() {
        val info = fakeConsentInformation(
            privacyStatus = PrivacyOptionsRequirementStatus.NOT_REQUIRED
        )
        assertFalse(AdmobBannerPlugin.isPrivacyOptionsRequired(info))
    }

    @Test
    fun privacyOptionsRequired_returnsFalseWhenStatusIsUnknown() {
        val info = fakeConsentInformation(
            privacyStatus = PrivacyOptionsRequirementStatus.UNKNOWN
        )
        assertFalse(AdmobBannerPlugin.isPrivacyOptionsRequired(info))
    }

    @Test
    fun privacyOptionsRequired_returnsFalseWhenUninitialized() {
        assertFalse(AdmobBannerPlugin.isPrivacyOptionsRequired(null))
    }

    @Test
    fun showPrivacyOptions_hidesBannerWhenConsentRevoked() {
        val info = fakeConsentInformation(canRequestAds = false)
        var bannerHidden = false
        var resolved = false
        var rejectedMessage: String? = null

        AdmobBannerPlugin.handlePrivacyOptionsDismissed(
            info = info,
            formError = null,
            onHideBanner = { bannerHidden = true },
            onResolve = { resolved = true },
            onReject = { rejectedMessage = it }
        )

        assertTrue(bannerHidden)
        assertTrue(resolved)
        assertNull(rejectedMessage)
    }

    @Test
    fun showPrivacyOptions_keepsBannerWhenConsentRetained() {
        val info = fakeConsentInformation(canRequestAds = true)
        var bannerHidden = false
        var resolved = false
        var rejectedMessage: String? = null

        AdmobBannerPlugin.handlePrivacyOptionsDismissed(
            info = info,
            formError = null,
            onHideBanner = { bannerHidden = true },
            onResolve = { resolved = true },
            onReject = { rejectedMessage = it }
        )

        assertFalse(bannerHidden)
        assertTrue(resolved)
        assertNull(rejectedMessage)
    }

    @Test
    fun showPrivacyOptions_rejectsWhenFormErrorReported() {
        val info = fakeConsentInformation(canRequestAds = true)
        val formError = FormError(3, "Form unavailable")
        var bannerHidden = false
        var resolved = false
        var rejectedMessage: String? = null

        AdmobBannerPlugin.handlePrivacyOptionsDismissed(
            info = info,
            formError = formError,
            onHideBanner = { bannerHidden = true },
            onResolve = { resolved = true },
            onReject = { rejectedMessage = it }
        )

        assertFalse(bannerHidden)
        assertFalse(resolved)
        assertEquals("Privacy options form error (3): Form unavailable", rejectedMessage)
    }

    @Test
    fun showPrivacyOptions_hidesBannerAndRejectsWhenFormErrorAndCannotRequestAds() {
        val info = fakeConsentInformation(canRequestAds = false)
        val formError = FormError(4, "Internal error")
        var bannerHidden = false
        var resolved = false
        var rejectedMessage: String? = null

        AdmobBannerPlugin.handlePrivacyOptionsDismissed(
            info = info,
            formError = formError,
            onHideBanner = { bannerHidden = true },
            onResolve = { resolved = true },
            onReject = { rejectedMessage = it }
        )

        assertTrue(bannerHidden)
        assertFalse(resolved)
        assertEquals("Privacy options form error (4): Internal error", rejectedMessage)
    }
}
