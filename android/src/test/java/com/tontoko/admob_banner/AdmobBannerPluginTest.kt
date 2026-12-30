package com.tontoko.admob_banner

import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import app.tauri.plugin.Invoke
import com.fasterxml.jackson.databind.ObjectMapper
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.ump.ConsentForm
import com.google.android.ump.ConsentInformation
import com.google.android.ump.ConsentInformation.PrivacyOptionsRequirementStatus
import com.google.android.ump.ConsentRequestParameters
import com.google.android.ump.FormError
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.ArgumentCaptor
import org.mockito.Mockito.any
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AdmobBannerPluginTest {

    private lateinit var activity: Activity
    private lateinit var rootView: FrameLayout
    private lateinit var bannerHost: FrameLayout
    private lateinit var adView: AdView
    private lateinit var mobileAdsInitCount: AtomicInteger
    private lateinit var adViewCreateCount: AtomicInteger
    private val resolvedWidths = mutableListOf<Int>()
    private val emittedHeights = mutableListOf<Double>()

    private var pendingConsentFormDismiss: ConsentForm.OnConsentFormDismissedListener? = null
    private var pendingPrivacyOptionsDismiss: ConsentForm.OnConsentFormDismissedListener? = null

    private class FakeConsentInformation(
        var canRequest: Boolean = false,
        var formAvailable: Boolean = false,
        var privacyStatus: PrivacyOptionsRequirementStatus = PrivacyOptionsRequirementStatus.NOT_REQUIRED,
    ) : ConsentInformation {
        var onSuccess: ConsentInformation.OnConsentInfoUpdateSuccessListener? = null
        var onFailure: ConsentInformation.OnConsentInfoUpdateFailureListener? = null

        override fun getConsentStatus(): Int =
            if (canRequest) ConsentInformation.ConsentStatus.OBTAINED
            else ConsentInformation.ConsentStatus.REQUIRED

        override fun getPrivacyOptionsRequirementStatus(): PrivacyOptionsRequirementStatus =
            privacyStatus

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
            privacyStatus = PrivacyOptionsRequirementStatus.UNKNOWN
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
        bannerHost = mock(FrameLayout::class.java)
        adView = mock(AdView::class.java)
        `when`(activity.findViewById<FrameLayout>(android.R.id.content)).thenReturn(rootView)
        val resources = mock(Resources::class.java)
        val metrics = DisplayMetrics().apply {
            density = 1.0f
            widthPixels = 360
        }
        `when`(activity.resources).thenReturn(resources)
        `when`(resources.displayMetrics).thenReturn(metrics)
        `when`(rootView.width).thenReturn(360)
        resolvedWidths.clear()
        emittedHeights.clear()

        mobileAdsInitCount = AtomicInteger(0)
        adViewCreateCount = AtomicInteger(0)
        pendingConsentFormDismiss = null
        pendingPrivacyOptionsDismiss = null
    }

    private fun createPlugin(
        consentInfo: ConsentInformation,
        heightDp: Double = 60.0,
        additionalAdView: AdView? = null,
        heightForWidth: (Int) -> Double = { heightDp },
        consentSource: () -> ConsentInformation = { consentInfo },
    ): AdmobBannerPlugin {
        return AdmobBannerPlugin(
            activity = activity,
            consentInformationProvider = { consentSource() },
            consentFormLoader = { _, listener -> pendingConsentFormDismiss = listener },
            privacyOptionsFormShower = { _, listener -> pendingPrivacyOptionsDismiss = listener },
            mobileAdsInitializer = { mobileAdsInitCount.incrementAndGet() },
            adViewFactory = {
                if (adViewCreateCount.incrementAndGet() > 1 && additionalAdView != null) {
                    additionalAdView
                } else {
                    adView
                }
            },
            bannerContainerFactory = { bannerHost },
            bannerDimensionsResolver = { _, widthDp ->
                resolvedWidths.add(widthDp)
                BannerDimensions(adSize = AdSize.BANNER, heightDp = heightForWidth(widthDp))
            },
            bannerHeightSink = { emittedHeights.add(it) },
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
            "AdMob not initialized; call initialize() first",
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

    private fun assertRefreshedConsentReleasesBanner(form: Boolean = false, failUpdate: Boolean = false) {
        val info = FakeConsentInformation(canRequest = true)
        val plugin = createPlugin(info)
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"synthetic-first"}"""))
        assertEquals(listOf(60.0), emittedHeights)

        val refreshed = InvokeRecorder()
        info.formAvailable = form
        plugin.initialize(refreshed.create("initialize"))
        info.canRequest = false
        if (failUpdate) {
            info.onFailure!!.onConsentInfoUpdateFailure(FormError(1, "offline"))
        } else {
            info.onSuccess!!.onConsentInfoUpdateSuccess()
            if (form) {
                assertNull(refreshed.resolvedData)
                pendingConsentFormDismiss!!.onConsentFormDismissed(null)
            }
        }
        assertFalse(JSONObject(refreshed.resolvedData!!).getBoolean("can_request_ads"))
        val value = InvokeRecorder()
        plugin.can_request_ads(value.create("can_request_ads"))
        assertFalse(JSONObject(value.resolvedData!!).getBoolean("value"))
        assertEquals(listOf(60.0, 0.0), emittedHeights)
        verify(adView).destroy()
        verify(rootView).removeView(bannerHost)
        plugin.onPause()
        verify(adView, never()).pause()
        assertEquals(1, adViewCreateCount.get())
        assertEquals(1, mobileAdsInitCount.get())

        info.formAvailable = false
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(listOf(60.0, 0.0), emittedHeights)
    }

    @Test
    fun initialize_refreshDeniedWithoutFormReleasesExistingBanner() {
        assertRefreshedConsentReleasesBanner()
    }

    @Test
    fun initialize_refreshDeniedAfterFormReleasesExistingBanner() {
        assertRefreshedConsentReleasesBanner(form = true)
    }

    @Test
    fun initialize_refreshDeniedOnUpdateFailureReleasesExistingBanner() {
        assertRefreshedConsentReleasesBanner(failUpdate = true)
    }

    @Test
    fun initialize_refreshStillConsentedKeepsExistingBanner() {
        val info = FakeConsentInformation(canRequest = true)
        val plugin = createPlugin(info)
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"synthetic-first"}"""))
        val refreshed = InvokeRecorder()
        plugin.initialize(refreshed.create("initialize"))
        info.onFailure!!.onConsentInfoUpdateFailure(FormError(1, "offline"))
        assertTrue(JSONObject(refreshed.resolvedData!!).getBoolean("can_request_ads"))
        assertEquals(listOf(60.0), emittedHeights)
        verify(adView, never()).destroy()
        assertEquals(1, adViewCreateCount.get())
        assertEquals(1, mobileAdsInitCount.get())
    }

    @Test
    fun initialize_staleDeniedCallbackCannotRemoveNewerConsentedBanner() {
        val initial = FakeConsentInformation(canRequest = true)
        var current = initial
        val plugin = createPlugin(initial, consentSource = { current })
        plugin.initialize(InvokeRecorder().create("initialize"))
        initial.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"synthetic-first"}"""))
        val older = FakeConsentInformation(canRequest = false)
        current = older
        val stale = InvokeRecorder()
        plugin.initialize(stale.create("initialize"))
        val newer = FakeConsentInformation(canRequest = true)
        current = newer
        plugin.initialize(InvokeRecorder().create("initialize"))
        newer.onSuccess!!.onConsentInfoUpdateSuccess()
        older.onSuccess!!.onConsentInfoUpdateSuccess()
        assertFalse(JSONObject(stale.resolvedData!!).getBoolean("can_request_ads"))
        verify(adView, never()).destroy()
        assertEquals(listOf(60.0), emittedHeights)
    }

    @Test
    fun initialize_staleGrantedCallbackCannotStartAdsAgainstNewerDenial() {
        val older = FakeConsentInformation(canRequest = true)
        var current = older
        val plugin = createPlugin(older, consentSource = { current })
        plugin.initialize(InvokeRecorder().create("initialize"))
        val newer = FakeConsentInformation(canRequest = false)
        current = newer
        plugin.initialize(InvokeRecorder().create("initialize"))
        newer.onSuccess!!.onConsentInfoUpdateSuccess()
        older.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())
        assertEquals(0, adViewCreateCount.get())
    }

    @Test
    fun showPrivacyOptions_initializesMobileAdsOnlyWhenConsentGranted() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = false)
        val plugin = createPlugin(consentInfo)

        plugin.initialize(InvokeRecorder().create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())

        val firstPrivacyRecorder = InvokeRecorder()
        plugin.show_privacy_options(firstPrivacyRecorder.create("show_privacy_options"))
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(null)
        assertEquals(0, mobileAdsInitCount.get())
        assertNotNull(firstPrivacyRecorder.resolvedData)

        val secondPrivacyRecorder = InvokeRecorder()
        plugin.show_privacy_options(secondPrivacyRecorder.create("show_privacy_options"))
        consentInfo.canRequest = true
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(null)
        assertEquals(1, mobileAdsInitCount.get())
        assertNotNull(secondPrivacyRecorder.resolvedData)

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
    fun showBanner_returnsHeightAndForwardsLifecycleHooksWhenConsented() {
        val consentInfo = FakeConsentInformation(canRequest = false, formAvailable = false)
        val plugin = createPlugin(consentInfo, heightDp = 64.0)

        plugin.initialize(InvokeRecorder().create("initialize"))
        consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
        assertEquals(0, mobileAdsInitCount.get())

        consentInfo.canRequest = true

        val recorder = InvokeRecorder()
        plugin.show_banner(recorder.create("show_banner", """{"adUnitId":"ca-app-pub-test/3"}"""))

        assertNotNull(recorder.resolvedData)
        assertNull(recorder.rejectedData)
        assertEquals(64.0, JSONObject(recorder.resolvedData!!).getDouble("height"), 1e-6)
        assertEquals(1, mobileAdsInitCount.get())
        assertEquals(1, adViewCreateCount.get())
        verify(adView).adUnitId = "ca-app-pub-test/3"
        verify(adView).loadAd(any(AdRequest::class.java))

        plugin.onPause()
        verify(adView).pause()

        plugin.onResume()
        verify(adView).resume()

        plugin.onDestroy()
        verify(adView).destroy()
    }

    @Test
    fun showBanner_failedReplacementReleasesHeightAndAllowsRetry() {
        val info = FakeConsentInformation(canRequest = true)
        val replacement = mock(AdView::class.java)
        val plugin = createPlugin(info, additionalAdView = replacement)
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        val first = InvokeRecorder()
        plugin.show_banner(first.create("show_banner", """{"adUnitId":"synthetic-first"}"""))
        assertEquals(60.0, JSONObject(first.resolvedData!!).getDouble("height"), 0.0)
        assertEquals(listOf(60.0), emittedHeights)

        `when`(activity.findViewById<FrameLayout>(android.R.id.content)).thenReturn(null)
        val rejected = InvokeRecorder()
        plugin.show_banner(rejected.create("show_banner", """{"adUnitId":"synthetic-replace"}"""))
        assertNull(rejected.resolvedData)
        assertEquals("Failed to show banner: Root content view not available", JSONObject(rejected.rejectedData!!).getString("message"))
        verify(rootView).removeView(bannerHost)
        verify(adView).destroy()
        assertEquals(1, adViewCreateCount.get())
        assertEquals(listOf(60.0, 0.0), emittedHeights)

        `when`(activity.findViewById<FrameLayout>(android.R.id.content)).thenReturn(rootView)
        val retry = InvokeRecorder()
        plugin.show_banner(retry.create("show_banner", """{"adUnitId":"synthetic-retry"}"""))
        assertEquals(60.0, JSONObject(retry.resolvedData!!).getDouble("height"), 0.0)
        verify(replacement).loadAd(any(AdRequest::class.java))
        assertEquals(2, adViewCreateCount.get())
        assertEquals(listOf(60.0, 0.0, 60.0), emittedHeights)
    }

    @Test
    fun showBanner_failedReplacementLoadCleansNewlyOwnedViewAndHeight() {
        val info = FakeConsentInformation(canRequest = true)
        val replacement = mock(AdView::class.java)
        doThrow(IllegalStateException("synthetic load failure")).`when`(replacement).loadAd(any(AdRequest::class.java))
        val plugin = createPlugin(info, additionalAdView = replacement)
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"synthetic-first"}"""))
        val rejected = InvokeRecorder()
        plugin.show_banner(rejected.create("show_banner", """{"adUnitId":"synthetic-replace"}"""))
        assertNull(rejected.resolvedData)
        assertEquals("Failed to show banner: synthetic load failure", JSONObject(rejected.rejectedData!!).getString("message"))
        verify(adView).destroy()
        verify(replacement).destroy()
        verify(rootView, times(2)).removeView(bannerHost)
        assertEquals(listOf(60.0, 0.0), emittedHeights)
        plugin.onPause()
        verify(replacement, never()).pause()
    }

    @Test
    fun showBanner_normalReplacementAndPreflightRejectionKeepOrdinaryHeight() {
        val info = FakeConsentInformation(canRequest = true)
        val replacement = mock(AdView::class.java)
        val plugin = createPlugin(info, additionalAdView = replacement)
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"synthetic-first"}"""))
        val second = InvokeRecorder()
        plugin.show_banner(second.create("show_banner", """{"adUnitId":"synthetic-replace"}"""))
        assertEquals(60.0, JSONObject(second.resolvedData!!).getDouble("height"), 0.0)
        verify(adView).destroy()
        verify(replacement).loadAd(any(AdRequest::class.java))
        assertEquals(listOf(60.0, 60.0), emittedHeights)

        `when`(activity.isFinishing).thenReturn(true)
        val rejected = InvokeRecorder()
        plugin.show_banner(rejected.create("show_banner", """{"adUnitId":"synthetic-rejected"}"""))
        assertNotNull(rejected.rejectedData)
        verify(replacement, never()).destroy()
        assertEquals(2, adViewCreateCount.get())
        assertEquals(listOf(60.0, 60.0), emittedHeights)
    }

    @Test
    fun showBanner_centersWithinSafeAreaContainerRatherThanContentRoot() {
        val info = FakeConsentInformation(canRequest = true)
        val plugin = createPlugin(info)
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        val recorder = InvokeRecorder()
        plugin.show_banner(recorder.create("show_banner", """{"adUnitId":"ca-app-pub-test/8"}"""))

        assertNotNull(recorder.resolvedData)
        val child = ArgumentCaptor.forClass(View::class.java)
        val layout = ArgumentCaptor.forClass(ViewGroup.LayoutParams::class.java)
        verify(rootView).addView(child.capture(), layout.capture())
        // A full available-width frame with the safe margins owns centering.
        // Centering the ad itself in the full root with asymmetric margins
        // moves the fixed-width ad outside the available safe rectangle.
        assertTrue(child.value is FrameLayout)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, layout.value.width)
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, layout.value.height)
        assertEquals(Gravity.BOTTOM, (layout.value as FrameLayout.LayoutParams).gravity)
        val adLayout = ArgumentCaptor.forClass(ViewGroup.LayoutParams::class.java)
        verify(bannerHost).addView(eq(adView), adLayout.capture())
        val childParams = adLayout.value as FrameLayout.LayoutParams
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, childParams.width)
        assertEquals(Gravity.CENTER_HORIZONTAL, childParams.gravity)
        assertEquals(0, childParams.leftMargin)
        assertEquals(0, childParams.rightMargin)
    }

    @Test
    fun layoutWidthChangesRebuildBannerWithoutConfigurationEvent() {
        val info = FakeConsentInformation(canRequest = true)
        val secondAd = mock(AdView::class.java)
        val plugin = createPlugin(info, additionalAdView = secondAd, heightForWidth = { width ->
            if (width > 400) 50.0 else 60.0
        })
        val queued = mutableListOf<Runnable>()
        `when`(bannerHost.post(any(Runnable::class.java))).thenAnswer { invocation ->
            queued.add(invocation.getArgument(0))
            true
        }

        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"ca-app-pub-test/9"}"""))
        val listener = ArgumentCaptor.forClass(View.OnLayoutChangeListener::class.java)
        verify(bannerHost).addOnLayoutChangeListener(listener.capture())

        // Same safe width must not reload an ad, even during a layout pass.
        `when`(bannerHost.width).thenReturn(360)
        listener.value.onLayoutChange(bannerHost, 0, 0, 360, 60, 0, 0, 360, 40)
        assertEquals(0, queued.size)
        assertEquals(1, adViewCreateCount.get())

        // A side-inset or multi-window layout width change may occur without
        // any orientation/configuration event. Exercise the actual coalesced listener.
        `when`(bannerHost.width).thenReturn(520)
        listener.value.onLayoutChange(bannerHost, 0, 0, 520, 60, 0, 0, 360, 60)
        assertEquals(1, queued.size)
        `when`(bannerHost.width).thenReturn(530)
        listener.value.onLayoutChange(bannerHost, 0, 0, 530, 60, 0, 0, 520, 60)
        assertEquals(2, queued.size)
        queued.removeAt(0).run() // Simulate a stale callback that was already dequeued.
        assertEquals(1, adViewCreateCount.get())
        queued.removeAt(0).run()

        assertEquals(2, adViewCreateCount.get())
        assertEquals(listOf(360, 530), resolvedWidths)
        assertEquals(listOf(60.0, 50.0), emittedHeights)
        verify(adView).destroy()
        verify(secondAd).loadAd(any(AdRequest::class.java))
        verify(secondAd).adUnitId = "ca-app-pub-test/9"
        verify(rootView, times(1)).addView(eq(bannerHost), any(ViewGroup.LayoutParams::class.java))
    }

    private fun queueOrdinaryResize(info: FakeConsentInformation, plugin: AdmobBannerPlugin): Runnable {
        val queued = mutableListOf<Runnable>()
        `when`(bannerHost.post(any(Runnable::class.java))).thenAnswer { invocation ->
            queued.add(invocation.getArgument(0))
            true
        }
        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"ca-app-pub-test/10"}"""))
        val listener = ArgumentCaptor.forClass(View.OnLayoutChangeListener::class.java)
        verify(bannerHost).addOnLayoutChangeListener(listener.capture())
        `when`(bannerHost.width).thenReturn(520)
        listener.value.onLayoutChange(bannerHost, 0, 0, 520, 60, 0, 0, 360, 60)
        return queued.single()
    }

    @Test
    fun hideCancelsQueuedLayoutResizeAndRemovesSafeAreaFrame() {
        val info = FakeConsentInformation(canRequest = true)
        val plugin = createPlugin(info)
        val resize = queueOrdinaryResize(info, plugin)
        plugin.hide_banner(InvokeRecorder().create("hide_banner"))
        resize.run()

        assertEquals(1, adViewCreateCount.get())
        assertEquals(listOf(60.0, 0.0), emittedHeights)
        verify(rootView).removeView(bannerHost)
        verify(bannerHost).removeCallbacks(resize)
        verify(adView).destroy()
    }

    @Test
    fun queuedLayoutResizeObservesRevokedConsentBeforeRebuilding() {
        val info = FakeConsentInformation(canRequest = true)
        val plugin = createPlugin(info)
        val resize = queueOrdinaryResize(info, plugin)
        info.canRequest = false
        resize.run()

        assertEquals(1, adViewCreateCount.get())
        assertEquals(listOf(60.0, 0.0), emittedHeights)
        verify(rootView).removeView(bannerHost)
        verify(adView).destroy()
    }

    @Test
    fun privacyOptionsRequired_reflectsUmpRequirementStates() {
        val info = FakeConsentInformation(privacyStatus = PrivacyOptionsRequirementStatus.REQUIRED)
        val plugin = createPlugin(info)

        val beforeInit = InvokeRecorder()
        plugin.privacy_options_required(beforeInit.create("privacy_options_required"))
        assertFalse(JSONObject(beforeInit.resolvedData!!).getBoolean("value"))

        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()

        val reqRecorder = InvokeRecorder()
        plugin.privacy_options_required(reqRecorder.create("privacy_options_required"))
        assertTrue(JSONObject(reqRecorder.resolvedData!!).getBoolean("value"))

        info.privacyStatus = PrivacyOptionsRequirementStatus.NOT_REQUIRED
        val notReqRecorder = InvokeRecorder()
        plugin.privacy_options_required(notReqRecorder.create("privacy_options_required"))
        assertFalse(JSONObject(notReqRecorder.resolvedData!!).getBoolean("value"))

        info.privacyStatus = PrivacyOptionsRequirementStatus.UNKNOWN
        val unknownRecorder = InvokeRecorder()
        plugin.privacy_options_required(unknownRecorder.create("privacy_options_required"))
        assertFalse(JSONObject(unknownRecorder.resolvedData!!).getBoolean("value"))
    }

    @Test
    fun showPrivacyOptions_hidesBannerOnConsentRevocationAndRejectsOnFormError() {
        val info = FakeConsentInformation(canRequest = true, formAvailable = false)
        val plugin = createPlugin(info)

        plugin.initialize(InvokeRecorder().create("initialize"))
        info.onSuccess!!.onConsentInfoUpdateSuccess()
        plugin.show_banner(InvokeRecorder().create("show_banner", """{"adUnitId":"ca-app-pub-test/4"}"""))
        assertEquals(1, adViewCreateCount.get())

        info.canRequest = false
        val revokeRecorder = InvokeRecorder()
        plugin.show_privacy_options(revokeRecorder.create("show_privacy_options"))
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(null)
        assertNotNull(revokeRecorder.resolvedData)
        assertNull(revokeRecorder.rejectedData)
        verify(adView).destroy()

        val errRecorder = InvokeRecorder()
        plugin.show_privacy_options(errRecorder.create("show_privacy_options"))
        pendingPrivacyOptionsDismiss!!.onConsentFormDismissed(FormError(3, "Form unavailable"))
        assertNull(errRecorder.resolvedData)
        assertNotNull(errRecorder.rejectedData)
        assertEquals(
            "Privacy options form error (3): Form unavailable",
            JSONObject(errRecorder.rejectedData!!).getString("message"),
        )
    }

    @Test
    fun initializeMobileAds_runsOnceOnBackgroundExecutorWithApplicationContextAfterConsent() {
        val appContext = mock(Context::class.java)
        `when`(activity.applicationContext).thenReturn(appContext)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val callerThreadId = Thread.currentThread().id
            val initThreadId = AtomicReference<Long?>(null)
            val receivedContext = AtomicReference<Context?>(null)
            val count = AtomicInteger(0)
            val latch = CountDownLatch(1)

            val consentInfo = FakeConsentInformation(canRequest = true, formAvailable = false)
            val plugin = AdmobBannerPlugin(
                activity = activity,
                consentInformationProvider = { consentInfo },
                consentFormLoader = { _, _ -> },
                privacyOptionsFormShower = { _, _ -> },
                mobileAdsInitializer = { ctx ->
                    initThreadId.set(Thread.currentThread().id)
                    receivedContext.set(ctx)
                    count.incrementAndGet()
                    latch.countDown()
                },
                adViewFactory = { adView },
                backgroundExecutor = executor,
                backgroundRunner = { task -> executor.execute(task) },
            )

            plugin.initialize(InvokeRecorder().create("initialize"))
            consentInfo.onSuccess!!.onConsentInfoUpdateSuccess()
            plugin.initializeMobileAdsIfConsented(consentInfo)

            assertTrue(latch.await(5, TimeUnit.SECONDS))
            Thread.sleep(50)
            assertNotNull(initThreadId.get())
            assertTrue(initThreadId.get() != callerThreadId)
            assertTrue(receivedContext.get() === appContext)
            assertEquals(1, count.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun safeWidthUsesActualPositiveDisplayDensityAndSharedHeightConversion() {
        val resources = mock(Resources::class.java)
        val metrics = DisplayMetrics()
        `when`(activity.resources).thenReturn(resources)
        `when`(resources.displayMetrics).thenReturn(metrics)
        `when`(rootView.width).thenReturn(270)

        metrics.density = 0.75f
        assertEquals(360, AdmobBannerPlugin.computeSafeAdWidthDp(activity, rootView))
        assertEquals(60.0, AdmobBannerPlugin.logicalPixels(45, metrics.density), 1e-6)

        `when`(rootView.width).thenReturn(280)
        metrics.density = 0.875f
        assertEquals(320, AdmobBannerPlugin.computeSafeAdWidthDp(activity, rootView))
        `when`(rootView.width).thenReturn(270)
        metrics.density = 1.0f
        assertEquals(270, AdmobBannerPlugin.computeSafeAdWidthDp(activity, rootView))
        metrics.density = 2.0f
        assertEquals(135, AdmobBannerPlugin.computeSafeAdWidthDp(activity, rootView))
        assertEquals(60.0, AdmobBannerPlugin.logicalPixels(120, metrics.density), 1e-6)

        // Zero is not a usable platform density, unlike a real ldpi density.
        metrics.density = 0.0f
        assertEquals(270, AdmobBannerPlugin.computeSafeAdWidthDp(activity, rootView))
    }

    private fun mockWindowInsets(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
    ): WindowInsetsCompat {
        val insets = mock(WindowInsetsCompat::class.java)
        val mask = WindowInsetsCompat.Type.navigationBars() or
            WindowInsetsCompat.Type.displayCutout()
        `when`(insets.getInsets(mask)).thenReturn(Insets.of(left, top, right, bottom))
        return insets
    }

    @Test
    fun applyBannerWindowInsets_skipsLayoutParamsReassignmentWhenMarginsUnchanged() {
        val view = mock(View::class.java)
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        `when`(view.layoutParams).thenReturn(params)

        // Initial zero insets match default zero margins -> no layoutParams reassignment.
        val zeroInsets = mockWindowInsets(left = 0, top = 0, right = 0, bottom = 0)
        assertSame(zeroInsets, AdmobBannerPlugin.applyBannerWindowInsets(view, zeroInsets))
        verify(view, never()).setLayoutParams(any())

        // First non-zero inset dispatch applies margins and calls setLayoutParams once.
        val firstInsets = mockWindowInsets(left = 12, top = 48, right = 16, bottom = 32)
        assertSame(firstInsets, AdmobBannerPlugin.applyBannerWindowInsets(view, firstInsets))
        assertEquals(12, params.leftMargin)
        assertEquals(16, params.rightMargin)
        assertEquals(32, params.bottomMargin)
        verify(view, times(1)).setLayoutParams(params)

        // Repeated identical inset dispatches do not trigger additional setLayoutParams calls.
        val repeatedInsets = mockWindowInsets(left = 12, top = 48, right = 16, bottom = 32)
        assertSame(repeatedInsets, AdmobBannerPlugin.applyBannerWindowInsets(view, repeatedInsets))
        // Status-bar / top-only inset changes also do not affect bottom banner margins.
        val topOnlyChangedInsets = mockWindowInsets(left = 12, top = 80, right = 16, bottom = 32)
        assertSame(
            topOnlyChangedInsets,
            AdmobBannerPlugin.applyBannerWindowInsets(view, topOnlyChangedInsets),
        )
        verify(view, times(1)).setLayoutParams(params)
    }

    @Test
    fun applyBannerWindowInsets_updatesLayoutParamsWhenAnyRelevantMarginChanges() {
        val view = mock(View::class.java)
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            leftMargin = 10
            rightMargin = 20
            bottomMargin = 30
        }
        `when`(view.layoutParams).thenReturn(params)

        val leftChanged = mockWindowInsets(left = 14, top = 0, right = 20, bottom = 30)
        assertSame(leftChanged, AdmobBannerPlugin.applyBannerWindowInsets(view, leftChanged))
        assertEquals(14, params.leftMargin)
        assertEquals(20, params.rightMargin)
        assertEquals(30, params.bottomMargin)
        verify(view, times(1)).setLayoutParams(params)

        val rightChanged = mockWindowInsets(left = 14, top = 0, right = 24, bottom = 30)
        assertSame(rightChanged, AdmobBannerPlugin.applyBannerWindowInsets(view, rightChanged))
        assertEquals(14, params.leftMargin)
        assertEquals(24, params.rightMargin)
        assertEquals(30, params.bottomMargin)
        verify(view, times(2)).setLayoutParams(params)

        val bottomChanged = mockWindowInsets(left = 14, top = 0, right = 24, bottom = 48)
        assertSame(bottomChanged, AdmobBannerPlugin.applyBannerWindowInsets(view, bottomChanged))
        assertEquals(14, params.leftMargin)
        assertEquals(24, params.rightMargin)
        assertEquals(48, params.bottomMargin)
        verify(view, times(3)).setLayoutParams(params)
    }

    @Test
    fun applyBannerWindowInsets_ignoresNullOrNonFrameLayoutParams() {
        val insets = mockWindowInsets(left = 8, top = 24, right = 8, bottom = 36)

        val viewWithNullParams = mock(View::class.java)
        `when`(viewWithNullParams.layoutParams).thenReturn(null)
        assertSame(insets, AdmobBannerPlugin.applyBannerWindowInsets(viewWithNullParams, insets))
        verify(viewWithNullParams, never()).setLayoutParams(any())

        val viewWithGenericParams = mock(View::class.java)
        `when`(viewWithGenericParams.layoutParams).thenReturn(
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        )
        assertSame(insets, AdmobBannerPlugin.applyBannerWindowInsets(viewWithGenericParams, insets))
        verify(viewWithGenericParams, never()).setLayoutParams(any())
    }
}
