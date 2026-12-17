package com.tontoko.admob_banner

import android.app.Activity
import android.widget.FrameLayout
import app.tauri.plugin.Invoke
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdView
import com.google.android.ump.ConsentForm
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.FormError
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.atomic.AtomicInteger

class AdmobBannerPluginTest {

    private lateinit var activity: Activity
    private lateinit var rootView: FrameLayout
    private lateinit var adView: AdView
    private lateinit var mobileAdsInitCount: AtomicInteger
    private lateinit var adViewCreateCount: AtomicInteger

    private var pendingConsentFormDismiss: ConsentForm.OnConsentFormDismissedListener? = null
    private var pendingPrivacyOptionsDismiss: ConsentForm.OnConsentFormDismissedListener? = null

    private class FakeConsentInformation(
        var canRequest: Boolean = false,
        var formAvailable: Boolean = false,
    ) : ConsentInformation {
        var onSuccess: ConsentInformation.OnConsentInfoUpdateSuccessListener? = null
        var onFailure: ConsentInformation.OnConsentInfoUpdateFailureListener? = null

        override fun getConsentStatus(): Int =
            if (canRequest) ConsentInformation.ConsentStatus.OBTAINED
            else ConsentInformation.ConsentStatus.REQUIRED

        override fun getPrivacyOptionsRequirementStatus(): ConsentInformation.PrivacyOptionsRequirementStatus =
            ConsentInformation.PrivacyOptionsRequirementStatus.NOT_REQUIRED

        override fun isConsentFormAvailable(): Boolean = formAvailable

        override fun canRequestAds(): Boolean = canRequest

        override fun requestConsentInfoUpdate(
            activity: Activity,
            params: ConsentRequestParameters,
            successListener: ConsentInformation.OnConsentInfoUpdateSuccessListener,
            failureListener: ConsentInformation.OnConsentInfoUpdateFailureListener,
        ) {
            onSuccess = successListener
            onFailure = failureListener
        }

        override fun reset() {
            canRequest = false
            formAvailable = false
        }
    }

    private class InvokeRecorder {
        var resolvedCallback: Long? = null
        var resolvedData: String? = null
        var rejectedCallback: Long? = null
        var rejectedData: String? = null

        fun create(command: String, argsJson: String = "{}"): Invoke {
            return Invoke(
                id = 1L,
                command = command,
                callback = 100L,
                error = 200L,
                sendResponse = { cb, data ->
                    if (cb == 100L) {
                        resolvedCallback = cb
                        resolvedData = data
                    } else {
                        rejectedCallback = cb
                        rejectedData = data
                    }
                },
                argsJson = argsJson,
                jsonMapper = ObjectMapper(),
            )
        }
    }

    @Before
    fun setUp() {
        activity = mock(Activity::class.java)
        rootView = mock(FrameLayout::class.java)
        adView = mock(AdView::class.java)
        `when`(activity.findViewById<FrameLayout>(android.R.id.content)).thenReturn(rootView)

        mobileAdsInitCount = AtomicInteger(0)
        adViewCreateCount = AtomicInteger(0)
        pendingConsentFormDismiss = null
        pendingPrivacyOptionsDismiss = null
    }

    private fun createPlugin(consentInfo: ConsentInformation): AdmobBannerPlugin {
        return AdmobBannerPlugin(
            activity = activity,
            consentInformationProvider = { consentInfo },
            consentFormLoader = { _, listener -> pendingConsentFormDismiss = listener },
            privacyOptionsFormShower = { _, listener -> pendingPrivacyOptionsDismiss = listener },
            mobileAdsInitializer = { mobileAdsInitCount.incrementAndGet() },
            adViewFactory = {
                adViewCreateCount.incrementAndGet()
                adView
            },
        )
    }

    @Test
    fun canRequestAds_failsClosedBeforeInitialize() {
        val plugin = createPlugin(FakeConsentInformation(canRequest = true))
        val recorder = InvokeRecorder()

        plugin.can_request_ads(recorder.create("can_request_ads"))

        assertNotNull(recorder.resolvedData)
        assertNull(recorder.rejectedData)
        assertFalse(JSONObject(recorder.resolvedData!!).getBoolean("value"))
        assertEquals(0, mobileAdsInitCount.get())
    }

    @Test
    fun showBanner_rejectsBeforeInitializeWithoutCreatingAdViewOrInitializingMobileAds() {
        val plugin = createPlugin(FakeConsentInformation(canRequest = true))
        val recorder = InvokeRecorder()

        plugin.show_banner(recorder.create("show_banner", """{"adUnitId":"ca-app-pub-test/1"}"""))

        assertNull(recorder.resolvedData)
        assertNotNull(recorder.rejectedData)
        assertEquals(
            AdmobBannerPlugin.CONSENT_REQUIRED_ERROR,
            JSONObject(recorder.rejectedData!!).getString("message"),
        )
        assertEquals(0, adViewCreateCount.get())
        assertEquals(0, mobileAdsInitCount.get())
        verify(adView, never()).loadAd(any(AdRequest::class.java))
    }

    @Test
    fun initialize_doesNotInitializeMobileAdsBeforeUmpCallbackCompletes() {
        val consentInfo = FakeConsentInformation(canRequest = true, formAvailable = false)
        val plugin = createPlugin(consentInfo)
        val recorder = InvokeRecorder()

        plugin.initialize(recorder.create("initialize"))

        assertEquals(0, mobileAdsInitCount.get())
        assertNull(recorder.resolvedData)
    }

    @Test
    fun initialize_doesNotInitializeMobileAdsWhenConsentDeniedWithForm() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = true)
        val plugin = createPlugin(consentInfo)
        val recorder = InvokeRecorder()

        plugin.initialize(recorder.create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())

        pendingConsentFormDismiss!!.onConsentFormDismissed(null)

        assertEquals(0, mobileAdsInitCount.get())
        assertFalse(JSONObject(recorder.resolvedData!!).getBoolean("can_request_ads"))

        val canAdsRecorder = InvokeRecorder()
        plugin.can_request_ads(canAdsRecorder.create("can_request_ads"))
        assertFalse(JSONObject(canAdsRecorder.resolvedData!!).getBoolean("value"))
    }

    @Test
    fun initialize_initializesMobileAdsOnceWhenConsentGrantedWithForm() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = true)
        val plugin = createPlugin(consentInfo)
        val recorder = InvokeRecorder()

        plugin.initialize(recorder.create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())

        consentInfo.canRequest = true
        pendingConsentFormDismiss!!.onConsentFormDismissed(null)

        assertEquals(1, mobileAdsInitCount.get())
        assertTrue(JSONObject(recorder.resolvedData!!).getBoolean("can_request_ads"))

        // Subsequent initialize does not re-initialize MobileAds
        val secondRecorder = InvokeRecorder()
        plugin.initialize(secondRecorder.create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        pendingConsentFormDismiss!!.onConsentFormDismissed(null)
        assertEquals(1, mobileAdsInitCount.get())
    }

    @Test
    fun initialize_initializesMobileAdsWhenConsentGrantedWithoutForm() {
        val consentInfo = FakeConsentInformation(canRequest = true, formAvailable = false)
        val plugin = createPlugin(consentInfo)
        val recorder = InvokeRecorder()

        plugin.initialize(recorder.create("initialize"))
        assertEquals(0, mobileAdsInitCount.get())

        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()

        assertEquals(1, mobileAdsInitCount.get())
        assertTrue(JSONObject(recorder.resolvedData!!).getBoolean("can_request_ads"))
    }

    @Test
    fun initialize_updateFailureRespectsCachedConsentState() {
        val deniedInfo = FakeConsentInformation(canRequest = false, formAvailable = false)
        val deniedPlugin = createPlugin(deniedInfo)
        val deniedRecorder = InvokeRecorder()

        deniedPlugin.initialize(deniedRecorder.create("initialize"))
        deniedInfo.onFailure!!.onConsentInfoUpdateFailure(FormError(1, "offline"))
        assertEquals(0, mobileAdsInitCount.get())
        assertFalse(JSONObject(deniedRecorder.resolvedData!!).getBoolean("can_request_ads"))

        val cachedInfo = FakeConsentInformation(canRequest = true, formAvailable = false)
        val cachedPlugin = createPlugin(cachedInfo)
        val cachedRecorder = InvokeRecorder()

        cachedPlugin.initialize(cachedRecorder.create("initialize"))
        cachedInfo.onFailure!!.onConsentInfoUpdateFailure(FormError(1, "offline"))
        assertEquals(1, mobileAdsInitCount.get())
        assertTrue(JSONObject(cachedRecorder.resolvedData!!).getBoolean("can_request_ads"))
    }

    @Test
    fun showPrivacyOptions_initializesMobileAdsOnlyWhenConsentGranted() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = false)
        val plugin = createPlugin(consentInfo)

        plugin.initialize(InvokeRecorder().create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())

        // User dismisses privacy options while still denying consent
        val firstPrivacyRecorder = InvokeRecorder()
        plugin.show_privacy_options(firstPrivacyRecorder.create("show_privacy_options"))
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(null)
        assertEquals(0, mobileAdsInitCount.get())
        assertNotNull(firstPrivacyRecorder.resolvedData)

        // User later grants consent via privacy options
        val secondPrivacyRecorder = InvokeRecorder()
        plugin.show_privacy_options(secondPrivacyRecorder.create("show_privacy_options"))
        consentInfo.canRequest = true
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(null)
        assertEquals(1, mobileAdsInitCount.get())
        assertNotNull(secondPrivacyRecorder.resolvedData)

        // Repeated privacy options does not re-initialize MobileAds
        plugin.show_privacy_options(InvokeRecorder().create("show_privacy_options"))
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(null)
        assertEquals(1, mobileAdsInitCount.get())
    }

    @Test
    fun showBanner_rejectsWhenConsentDeniedAfterInitialize() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = false)
        val plugin = createPlugin(consentInfo)

        plugin.initialize(InvokeRecorder().create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()

        val recorder = InvokeRecorder()
        plugin.show_banner(recorder.create("show_banner", """{"adUnitId":"ca-app-pub-test/2"}"""))

        assertNull(recorder.resolvedData)
        assertNotNull(recorder.rejectedData)
        assertEquals(
            AdmobBannerPlugin.CONSENT_REQUIRED_ERROR,
            JSONObject(recorder.rejectedData!!).getString("message"),
        )
        assertEquals(0, adViewCreateCount.get())
        assertEquals(0, mobileAdsInitCount.get())
        verify(adView, never()).loadAd(any(AdRequest::class.java))
    }

    @Test
    fun showBanner_initializesMobileAdsAndLoadsBannerWhenConsented() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = false)
        val plugin = createPlugin(consentInfo)

        plugin.initialize(InvokeRecorder().create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())

        // Consent transitions to true before show_banner is invoked
        consentInfo.canRequest = true

        val recorder = InvokeRecorder()
        plugin.show_banner(recorder.create("show_banner", """{"adUnitId":"ca-app-pub-test/3"}"""))

        assertNotNull(recorder.resolvedData)
        assertNull(recorder.rejectedData)
        assertEquals(1, mobileAdsInitCount.get())
        assertEquals(1, adViewCreateCount.get())
        verify(adView).adUnitId = "ca-app-pub-test/3"
        verify(adView).loadAd(any(AdRequest::class.java))
    }
}
