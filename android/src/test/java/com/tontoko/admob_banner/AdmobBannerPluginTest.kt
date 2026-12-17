package com.tontoko.admob_banner

import android.app.Activity
import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/**
 * Dependency-free regression checks for [AdmobBannerPlugin.initializeMobileAdsAsync].
 *
 * Kept free of third-party test framework imports so `android/build.gradle.kts`
 * requires zero additional dependencies.
 */
object AdmobBannerPluginTest {

    fun verifyMobileAdsInitRunsOnceOnBackgroundThread(activity: Activity, expectedAppContext: Context) {
        val plugin = AdmobBannerPlugin(activity)
        val callerThreadId = Thread.currentThread().id
        val initThreadId = AtomicReference<Long?>(null)
        val receivedContext = AtomicReference<Context?>(null)
        val initCount = AtomicInteger(0)
        val latch = CountDownLatch(1)

        val fakeInit: (Context) -> Unit = { context ->
            initThreadId.set(Thread.currentThread().id)
            receivedContext.set(context)
            initCount.incrementAndGet()
            latch.countDown()
        }

        // First call should schedule MobileAds initialization on the background executor.
        plugin.initializeMobileAdsAsync(fakeInit)
        // Repeated calls should be ignored by the AtomicBoolean guard.
        plugin.initializeMobileAdsAsync(fakeInit)
        plugin.initializeMobileAdsAsync(fakeInit)

        check(latch.await(5, TimeUnit.SECONDS)) {
            "Timed out waiting for MobileAds initialization on background executor"
        }

        // Give the single-thread executor a moment to process any duplicate tasks if the guard failed.
        Thread.sleep(100)

        val actualInitThreadId = initThreadId.get()
        check(actualInitThreadId != null && actualInitThreadId != callerThreadId) {
            "Expected MobileAds.initialize to run off the caller/main thread (caller=$callerThreadId, actual=$actualInitThreadId)"
        }
        check(receivedContext.get() === expectedAppContext) {
            "Expected MobileAds.initialize to receive activity.applicationContext"
        }
        check(initCount.get() == 1) {
            "Expected MobileAds.initialize to run at most once per plugin instance, ran ${initCount.get()} times"
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val fakeAppContext = object : Activity() {}
        val fakeActivity = object : Activity() {
            override fun getApplicationContext(): Context = fakeAppContext
        }
        verifyMobileAdsInitRunsOnceOnBackgroundThread(fakeActivity, fakeAppContext)
        println("PASS: AdmobBannerPlugin.initializeMobileAdsAsync ran once on a background thread with applicationContext")
        exitProcess(0)
    }
}
