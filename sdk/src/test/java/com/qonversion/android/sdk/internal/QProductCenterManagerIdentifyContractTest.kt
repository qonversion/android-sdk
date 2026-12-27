package com.qonversion.android.sdk.internal

import android.app.Application
import android.os.Build
import android.os.Looper
import com.android.billingclient.api.Purchase
import com.qonversion.android.sdk.dto.QRemoteConfig
import com.qonversion.android.sdk.dto.QRemoteConfigList
import com.qonversion.android.sdk.dto.QonversionError
import com.qonversion.android.sdk.dto.QonversionErrorCode
import com.qonversion.android.sdk.dto.entitlements.QEntitlement
import com.qonversion.android.sdk.internal.api.Api
import com.qonversion.android.sdk.internal.api.RateLimiter
import com.qonversion.android.sdk.internal.api.RequestTrigger
import com.qonversion.android.sdk.internal.billing.QonversionBillingService
import com.qonversion.android.sdk.internal.dto.QLaunchResult
import com.qonversion.android.sdk.internal.dto.request.data.InitRequestData
import com.qonversion.android.sdk.internal.logger.Logger
import com.qonversion.android.sdk.internal.provider.AppStateProvider
import com.qonversion.android.sdk.internal.repository.DefaultRepository
import com.qonversion.android.sdk.internal.repository.QRepository
import com.qonversion.android.sdk.internal.repository.RepositoryWithRateLimits
import com.qonversion.android.sdk.internal.services.QRemoteConfigService
import com.qonversion.android.sdk.internal.services.QUserInfoService
import com.qonversion.android.sdk.internal.storage.LaunchResultCacheWrapper
import com.qonversion.android.sdk.internal.storage.PurchasesCache
import com.qonversion.android.sdk.listeners.QonversionEmptyCallback
import com.qonversion.android.sdk.listeners.QonversionEntitlementsCallback
import com.qonversion.android.sdk.listeners.QonversionRemoteConfigCallback
import com.qonversion.android.sdk.listeners.QonversionRemoteConfigListCallback
import com.qonversion.android.sdk.listeners.QonversionUserCallback
import io.mockk.*
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

/**
 * Contract tests for [QProductCenterManager.identify].
 *
 * NOTE — these are NOT Web2App redemption tests. Web2App redemption is
 * grant-first: the entitlement is granted server-side to `app_uid` and the SDK
 * only refreshes entitlements (`launch(ActualizePermissions)`); it does NOT
 * call `identify`/merge. That path is covered by `RedemptionManagerTest`
 * (`RT5-N2 contract — success path triggers entitlements refresh ... and never
 * identifies`). These tests instead pin the behaviour of the general public
 * `identify(userID:)` API, which is unrelated to redemption.
 *
 * The contract: when the new identity differs from the current user id,
 * [QProductCenterManager.processIdentity] calls
 * `launchResultCache.clearPermissionsCache()` followed by
 * `launch(RequestTrigger.Identify)`. If a future SDK change defers or skips the
 * launch step (e.g. lazy-fetch on next checkEntitlements call), a user who
 * identifies signs in but the server-side entitlement never reaches the host
 * app. These tests pin the contract so any regression fails CI.
 *
 * Source of truth — Android: QProductCenterManager.kt:221-257.
 * Symmetric iOS contract test lives in:
 *   qonversion-ios-sdk/Tests/.../QNProductCenterManagerIdentifyContractTests.swift
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.O_MR1])
internal class QProductCenterManagerIdentifyContractTest {

    private val mockLogger: Logger = mockk(relaxed = true)
    private val mockDeviceStorage = mockk<PurchasesCache>(relaxed = true)
    private val mockHandledPurchasesCache = mockk<QHandledPurchasesCache>(relaxed = true)
    private val mockLaunchResultCacheWrapper = mockk<LaunchResultCacheWrapper>(relaxed = true)
    private val mockContext = mockk<Application>(relaxed = true)
    private val mockRepository = mockk<QRepository>(relaxed = true)
    private val mockUserInfoService = mockk<QUserInfoService>(relaxed = true)
    private val mockIdentityManager = mockk<QIdentityManager>(relaxed = true)
    private val mockBillingService = mockk<QonversionBillingService>(relaxed = true)
    private val mockConfig = mockk<InternalConfig>(relaxed = true)
    private val mockAppStateProvider = mockk<AppStateProvider>(relaxed = true)
    private val mockRemoteConfigManager = mockk<QRemoteConfigManager>(relaxed = true)

    private lateinit var pcm: QProductCenterManager

    @Before
    fun setUp() {
        clearAllMocks()

        // isLaunchingFinished := sessionLaunchResult != null. Set it so
        // identify() takes the synchronous fast path (no init → identify).
        var launchResult: QLaunchResult? = QLaunchResult("uid_initial", Date(), offerings = null)
        every { mockLaunchResultCacheWrapper.sessionLaunchResult } answers { launchResult }
        every { mockLaunchResultCacheWrapper.resetSessionCache() } answers { launchResult = null }
        every { mockLaunchResultCacheWrapper.save(any()) } answers { launchResult = firstArg() }

        // Force kids-mode so launch() skips AdvertisingProvider, which
        // would otherwise spin up a background Thread and break the
        // synchronous verifyOrder window.
        every { mockConfig.primaryConfig.isKidsMode } returns true

        // billingService.queryPurchases is the synchronous entry point
        // into continueLaunchWithPurchasesInfo → processInit →
        // repository.init. With the relaxed mock it's a no-op and
        // repository.init never runs. Invoke the success lambda with an
        // empty list so processInitDefault() fires on the same thread.
        every {
            mockBillingService.queryPurchases(any(), captureLambda())
        } answers {
            lambda<(List<Purchase>) -> Unit>().captured.invoke(emptyList())
        }

        pcm = productCenter(mockRemoteConfigManager)
    }

    private fun productCenter(manager: QRemoteConfigManager) =
        QProductCenterManager(
            mockContext,
            mockRepository,
            mockLogger,
            mockDeviceStorage,
            mockHandledPurchasesCache,
            mockLaunchResultCacheWrapper,
            mockUserInfoService,
            mockIdentityManager,
            mockConfig,
            mockAppStateProvider,
            manager
        ).also { it.billingService = mockBillingService }

    @Test
    fun `two reads queued during identify survive a uid change and share one GET`() =
        checkSwitch(Reply.NO_LOAD)

    @Test
    fun `the old evaluation arriving during identify goes only to the initial caller`() =
        checkSwitch(Reply.DURING)

    @Test
    fun `the old evaluation arriving first after a uid change cannot drain the new GET`() =
        checkSwitch(Reply.OLD_FIRST)

    @Test
    fun `a late error for the old user cannot fail reads for the new user`() =
        checkSwitch(Reply.OLD_ERROR)

    @Test
    fun `a late success after the new reply still completes the original caller once`() =
        checkSwitch(Reply.NEW_FIRST)

    @Test
    fun `a failed identify ends only the deferred read while the default GET completes normally`() {
        val get = slot<QonversionRemoteConfigCallback>()
        val link = slot<IdentityManagerCallback>()
        every { mockUserInfoService.obtainUserId() } returns "uid_initial"
        every { mockIdentityManager.identify("new", capture(link)) } just runs
        every { mockRepository.remoteConfig(any(), null, capture(get)) } just runs
        val properties = mockk<QUserPropertiesManager>()
        every { properties.forceSendProperties(any()) } answers {
            firstArg<QonversionEmptyCallback?>()?.onComplete()
        }
        val manager = QRemoteConfigManager(QRemoteConfigService(mockRepository), mockk(relaxed = true), mockConfig)
        manager.userPropertiesManager = properties
        pcm = productCenter(manager)
        manager.userStateProvider = pcm

        val original = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val deferred = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        manager.loadRemoteConfig(null, original)
        pcm.identify("new")
        manager.loadRemoteConfig(null, deferred)
        val error = QonversionError(QonversionErrorCode.BackendError)
        link.captured.onError(error)
        verify { original wasNot Called }
        verify(exactly = 1) { deferred.onError(error) }

        val config = mockk<QRemoteConfig>()
        get.captured.onSuccess(config)
        verify(exactly = 1) { mockRepository.remoteConfig(any(), null, any()) }
        verify(exactly = 1) { original.onSuccess(config) }
        confirmVerified(original, deferred)
    }

    @Test
    fun `a read before main drains a background user switch cannot receive the old result`() =
        checkSwitch(Reply.BACKGROUND)

    @Test
    fun `a read before main drains a background user switch cannot receive the old error`() =
        checkSwitch(Reply.BACKGROUND_ERROR)

    @Test
    fun `a single read at logout publication cannot seed the next cache with the old uid`() =
        checkLogoutPublication(list = false)

    @Test
    fun `a list read at logout publication cannot seed the next cache with the old uid`() =
        checkLogoutPublication(list = true)

    private fun checkLogoutPublication(list: Boolean) {
        val updated = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val manager = spyk(QRemoteConfigManager(QRemoteConfigService(mockRepository), mockk(relaxed = true), mockConfig))
        val properties = mockk<QUserPropertiesManager>()
        every { properties.forceSendProperties(any()) } answers { firstArg<QonversionEmptyCallback?>()?.onComplete() }
        manager.userPropertiesManager = properties
        pcm = productCenter(manager)
        manager.userStateProvider = pcm
        val launch = slot<InitRequestData>()
        val uid = slot<String>()
        every { mockConfig.uid = capture(uid) } just runs
        every { mockConfig.uid } answers { if (uid.isCaptured) uid.captured else "signed-in" }
        every { mockIdentityManager.logoutIfNeeded() } returns true
        every { mockUserInfoService.obtainUserId() } returns "anonymous"
        every { mockRepository.init(capture(launch)) } just runs
        every { manager.onUserUpdate() } answers {
            callOriginal()
            updated.countDown()
            check(resume.await(10, TimeUnit.SECONDS))
        }

        val loads = mutableListOf<String>()
        val old = mockk<QRemoteConfig>(relaxed = true)
        val fresh = mockk<QRemoteConfig>(relaxed = true)
        every { old.source.contextKey } returns "offer"
        every { fresh.source.contextKey } returns "offer"
        fun evaluation(user: String): QRemoteConfig {
            loads.add(user)
            return if (loads.last() == "anonymous") fresh else old
        }
        every { mockRepository.remoteConfig(any(), "offer", any()) } answers {
            lastArg<QonversionRemoteConfigCallback>().onSuccess(evaluation(firstArg()))
        }
        every { mockRepository.remoteConfigList(any(), listOf("offer"), false, any()) } answers {
            lastArg<QonversionRemoteConfigListCallback>().onSuccess(QRemoteConfigList(listOf(evaluation(firstArg()))))
        }

        val single = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val selection = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        val task = FutureTask<Unit> { pcm.logout() }
        Thread(task).start()
        val atPublication: Pair<String, Boolean>
        try {
            check(updated.await(10, TimeUnit.SECONDS))
            atPublication = mockConfig.uid to pcm.isUserStable
            if (list) manager.loadRemoteConfigList(listOf("offer"), false, selection)
            else manager.loadRemoteConfig("offer", single)
        } finally {
            resume.countDown()
            task.get(10, TimeUnit.SECONDS)
        }
        val earlyLoads = loads.toList()
        pcm.checkEntitlements(mockk(relaxed = true))
        assertEquals(RequestTrigger.Logout, launch.captured.requestTrigger)
        launch.captured.callback!!.onSuccess(QLaunchResult("anonymous", Date(), offerings = null))
        shadowOf(Looper.getMainLooper()).idle()
        val cached = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        manager.loadRemoteConfig("offer", cached)
        assertEquals(listOf("anonymous"), loads)
        assertEquals("anonymous" to false, atPublication)
        assertTrue(earlyLoads.isEmpty())
        verify(exactly = 1) { cached.onSuccess(fresh) }
        if (list) verify(exactly = 1) { selection.onSuccess(match { it.remoteConfigs.single() === fresh }) }
        else verify(exactly = 1) { single.onSuccess(fresh) }
        confirmVerified(cached, single, selection)
    }

    @Test
    fun `an invalidated GET completing during identify never retries for the next uid`() =
        checkSwitch(Reply.INVALIDATED)

    @Test
    fun `a failed identify relaunch fails deferred singles and leaves an active GET alone`() =
        checkRelaunchFailure(background = false)

    @Test
    fun `a failed identify relaunch on a worker fails only its deferred singles`() =
        checkRelaunchFailure(background = true)

    @Test
    fun `a posted identify relaunch failure cannot take reads waiting for logout`() =
        checkRelaunchFailure(background = true, logout = true)

    private fun checkRelaunchFailure(background: Boolean, logout: Boolean = false) {
        val link = slot<IdentityManagerCallback>()
        val launch = slot<InitRequestData>()
        val gets = mutableListOf<QonversionRemoteConfigCallback>()
        every { mockUserInfoService.obtainUserId() } returns "uid_initial"
        every { mockIdentityManager.identify("new", capture(link)) } just runs
        every { mockRepository.init(capture(launch)) } just runs
        every { mockRepository.remoteConfig(any(), "offer", capture(gets)) } just runs
        val properties = mockk<QUserPropertiesManager>()
        every { properties.forceSendProperties(any()) } answers { firstArg<QonversionEmptyCallback?>()?.onComplete() }
        val manager = QRemoteConfigManager(QRemoteConfigService(mockRepository), mockk(relaxed = true), mockConfig)
        manager.userPropertiesManager = properties
        pcm = productCenter(manager)
        manager.userStateProvider = pcm
        val original = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val deferred = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val identity = mockk<QonversionUserCallback>(relaxed = true)
        val failure = QonversionError(QonversionErrorCode.BackendError)
        val old = mockk<QRemoteConfig>()

        manager.loadRemoteConfig("offer", original)
        pcm.identify("new", identity)
        manager.loadRemoteConfig("offer", deferred)
        link.captured.onSuccess("uid_changed")
        assertEquals(RequestTrigger.Identify, launch.captured.requestTrigger)
        val relaunch = launch.captured.callback!!
        if (background) {
            val task = FutureTask<Unit> { relaunch.onError(failure) }
            Thread(task).start()
            task.get(10, TimeUnit.SECONDS)
        } else {
            relaunch.onError(failure)
        }
        val afterLogout = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        if (logout) {
            every { mockIdentityManager.logoutIfNeeded() } returns true
            every { mockUserInfoService.obtainUserId() } returns "anonymous"
            pcm.logout()
            manager.loadRemoteConfig("offer", afterLogout)
        }
        shadowOf(Looper.getMainLooper()).idle()
        gets.first().onSuccess(old)
        assertEquals(1, gets.size)
        verify(exactly = 1) { identity.onError(failure) }
        if (logout) {
            pcm.checkEntitlements(mockk(relaxed = true))
            assertEquals(RequestTrigger.Logout, launch.captured.requestTrigger)
            launch.captured.callback!!.onSuccess(QLaunchResult("anonymous", Date(), offerings = null))
            assertEquals(2, gets.size)
            val fresh = mockk<QRemoteConfig>()
            gets.last().onSuccess(fresh)
            verify(exactly = 1) { afterLogout.onSuccess(fresh) }
            verify(exactly = 1) { deferred.onError(failure) }
            confirmVerified(afterLogout)
        } else {
            verify(exactly = 1) { deferred.onError(failure) }
        }
        verify(exactly = 1) { original.onSuccess(old) }
        confirmVerified(identity, original, deferred)
    }

    /** A real PCM + RC manager, with only synthetic IO and a faithful session cache. */
    private inner class IdentityFixture {
        var uid = "uid_initial"
        var session: QLaunchResult? = QLaunchResult(uid, Date(), offerings = null)
        val links = mutableMapOf<String, IdentityManagerCallback>()
        val launches = mutableListOf<InitRequestData>()
        val gets = mutableListOf<Pair<String, QonversionRemoteConfigCallback>>()
        val manager: QRemoteConfigManager

        init {
            every { mockConfig.uid } answers { uid }
            every { mockConfig.uid = any() } answers { uid = firstArg() }
            every { mockUserInfoService.obtainUserId() } answers { uid }
            every { mockLaunchResultCacheWrapper.sessionLaunchResult } answers { session }
            every { mockLaunchResultCacheWrapper.resetSessionCache() } answers { session = null }
            every { mockLaunchResultCacheWrapper.save(any()) } answers { session = firstArg() }
            every { mockIdentityManager.identify(any(), any()) } answers { links[firstArg()] = secondArg() }
            every { mockRepository.init(capture(launches)) } just runs
            every { mockRepository.remoteConfig(any(), "offer", any()) } answers {
                gets.add(firstArg<String>() to lastArg())
                Unit
            }
            val properties = mockk<QUserPropertiesManager>()
            every { properties.forceSendProperties(any()) } answers { firstArg<QonversionEmptyCallback?>()?.onComplete() }
            manager = spyk(QRemoteConfigManager(QRemoteConfigService(mockRepository), mockk(relaxed = true), mockConfig))
            manager.userPropertiesManager = properties
            pcm = productCenter(manager)
            manager.userStateProvider = pcm
        }

        fun launchSuccess() = launches.last().callback!!.onSuccess(QLaunchResult(uid, Date(), offerings = null))
        fun read(callback: QonversionRemoteConfigCallback) = manager.loadRemoteConfig("offer", callback)
    }

    @Test
    fun `inline identify relaunch rejection preserves the error for queued entitlements and reads`() {
        val fixture = IdentityFixture()
        val error = QonversionError(QonversionErrorCode.ApiRateLimitExceeded)
        val identity = mockk<QonversionUserCallback>(relaxed = true)
        val entitlements = mockk<QonversionEntitlementsCallback>(relaxed = true)
        val reader = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        // The repository rate limiter can reject init before launch returns.
        every { mockRepository.init(any()) } answers {
            firstArg<InitRequestData>().callback!!.onError(error)
        }
        pcm.identify("first", identity)
        pcm.checkEntitlements(entitlements)
        fixture.read(reader)
        fixture.links.getValue("first").onSuccess("uid_first")
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { reader.onError(refEq(error)) }
        verify(exactly = 1) { identity.onError(refEq(error)) }
        verify(exactly = 1) { entitlements.onError(refEq(error)) }
        confirmVerified(reader, identity, entitlements)
        assertTrue(fixture.gets.isEmpty())
    }

    @Test
    fun `an initial launch reader survives the first deferred identify`() {
        val fixture = IdentityFixture()
        val reader = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        fixture.session = null
        fixture.read(reader)
        pcm.identify("first")
        pcm.launch(RequestTrigger.Init)
        fixture.launchSuccess()
        fixture.links.getValue("first").onSuccess(fixture.uid)
        shadowOf(Looper.getMainLooper()).idle()
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { reader.onSuccess(fresh) }
        confirmVerified(reader)
    }

    @Test
    fun `single reads inside identify UID and map publication wait for the new launch`() =
        checkIdentifyPublication(ReadKind.SINGLE)

    @Test
    fun `selected cached lists inside identify UID and map publication wait for the new launch`() =
        checkIdentifyPublication(ReadKind.SELECTED)

    @Test
    fun `full lists inside identify UID and map publication wait for the new launch`() =
        checkIdentifyPublication(ReadKind.ALL)

    private fun checkIdentifyPublication(kind: ReadKind) {
        val fixture = IdentityFixture()
        val manager = fixture.manager
        val old = mockk<QRemoteConfig>(relaxed = true)
        every { old.source.contextKey } returns "offer"
        fixture.read(mockk(relaxed = true))
        fixture.gets.single().second.onSuccess(old)
        val replies = mutableListOf<QRemoteConfig>()
        var publications = 0
        val listGets = mutableListOf<Pair<String, QonversionRemoteConfigListCallback>>()
        every { mockRepository.remoteConfigList(any(), listOf("offer"), false, any()) } answers {
            listGets.add(firstArg<String>() to lastArg())
            Unit
        }
        every { mockRepository.remoteConfigList(any(), any<QonversionRemoteConfigListCallback>()) } answers {
            listGets.add(firstArg<String>() to lastArg())
            Unit
        }
        fun readDuringPublication() {
            publications++
            assertTrue("The UID/map is still being published", !pcm.isUserStable)
            val callback = object : QonversionRemoteConfigCallback {
                override fun onSuccess(remoteConfig: QRemoteConfig) { replies.add(remoteConfig) }
                override fun onError(error: QonversionError) { throw AssertionError(error) }
            }
            val listCallback = object : QonversionRemoteConfigListCallback {
                override fun onSuccess(remoteConfigList: QRemoteConfigList) { replies.addAll(remoteConfigList.remoteConfigs) }
                override fun onError(error: QonversionError) { throw AssertionError(error) }
            }
            when (kind) {
                ReadKind.SINGLE -> manager.loadRemoteConfig("offer", callback)
                ReadKind.SELECTED -> manager.loadRemoteConfigList(listOf("offer"), false, listCallback)
                ReadKind.ALL -> manager.loadRemoteConfigList(listCallback)
            }
            assertTrue(replies.isEmpty())
            assertEquals(1, fixture.gets.size)
            assertTrue(listGets.isEmpty())
        }
        every { mockConfig.uid = any() } answers {
            readDuringPublication() // The previous map is warm and the old UID is still installed.
            fixture.uid = firstArg()
        }
        every { manager.onUserUpdate() } answers {
            callOriginal()
            readDuringPublication() // The new map is visible, but launch has not reset the session yet.
        }
        pcm.identify("next")
        fixture.links.getValue("next").onSuccess("uid_next")
        assertEquals(2, publications)
        assertTrue(replies.isEmpty())
        assertTrue(!pcm.isUserStable)
        fixture.launchSuccess()
        val fresh = mockk<QRemoteConfig>(relaxed = true)
        every { fresh.source.contextKey } returns "offer"
        if (kind == ReadKind.SINGLE) {
            assertEquals(listOf("uid_initial", "uid_next"), fixture.gets.map { it.first })
            fixture.gets.last().second.onSuccess(fresh)
        } else {
            assertEquals(listOf("uid_next", "uid_next"), listGets.map { it.first })
            listGets.forEach { it.second.onSuccess(QRemoteConfigList(listOf(fresh))) }
        }
        assertEquals(listOf(fresh, fresh), replies)
    }

    @Test
    fun `a same ID retry before the posted failure owns its new reads`() = checkSameIdRetry(worker = true)

    @Test
    fun `a same ID retry from an entitlement callback owns its new reads`() = checkSameIdRetry(worker = false)

    private fun checkSameIdRetry(worker: Boolean) {
        val fixture = IdentityFixture()
        val previous = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val entitlements = mockk<QonversionEntitlementsCallback>(relaxed = true)
        val error = QonversionError(QonversionErrorCode.BackendError)
        val firstIdentity = mockk<QonversionUserCallback>(relaxed = true)
        val secondIdentity = mockk<QonversionUserCallback>(relaxed = true)
        fun retry() {
            pcm.identify("same", secondIdentity)
            fixture.read(next)
        }
        pcm.identify("same", firstIdentity)
        fixture.read(previous)
        val first = fixture.links.getValue("same")
        if (worker) {
            val task = FutureTask<Unit> { first.onError(error) }
            Thread(task).start()
            task.get(10, TimeUnit.SECONDS)
            retry()
        } else {
            every { entitlements.onError(refEq(error)) } answers { retry() }
            pcm.checkEntitlements(entitlements)
            first.onError(error)
        }
        assertTrue(fixture.links.getValue("same") !== first)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { previous.onError(refEq(error)) }
        verify(exactly = 0) { next.onError(any()) }
        fixture.links.getValue("same").onSuccess(fixture.uid)
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { next.onSuccess(fresh) }
        verify(exactly = 1) { firstIdentity.onError(refEq(error)) }
        verify(exactly = 1) { secondIdentity.onSuccess(any()) }
        confirmVerified(previous, next, firstIdentity, secondIdentity)
    }

    @Test
    fun `a failed preliminary init completes its identify callback and queued reads once`() {
        val fixture = IdentityFixture()
        pcm.identify("first")
        fixture.links.getValue("first").onSuccess("uid_first")
        fixture.launches.single().callback!!.onError(QonversionError(QonversionErrorCode.BackendError))
        val retry = mockk<QonversionUserCallback>(relaxed = true)
        val reader = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val list = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        val error = QonversionError(QonversionErrorCode.NetworkConnectionFailed)
        pcm.identify("second", retry)
        fixture.read(reader)
        fixture.manager.loadRemoteConfigList(list)
        assertEquals(2, fixture.launches.size)
        fixture.launches.last().callback!!.onError(error)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { reader.onError(refEq(error)) }
        verify(exactly = 1) { list.onError(refEq(error)) }
        verify(exactly = 1) { retry.onError(refEq(error)) }
        confirmVerified(reader, list, retry)
        assertTrue(fixture.gets.isEmpty())
        assertTrue("second" !in fixture.links)
    }

    @Test
    fun `a new identify preserves the posted original launch failure and owns reentrant readers`() {
        val fixture = IdentityFixture()
        val firstResults = mutableListOf<Any>()
        val reentrant = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        pcm.identify("first")
        fixture.read(object : QonversionRemoteConfigCallback {
            override fun onSuccess(remoteConfig: QRemoteConfig) { firstResults.add(remoteConfig) }
            override fun onError(error: QonversionError) {
                firstResults.add(error)
                fixture.read(reentrant)
            }
        })
        fixture.links.getValue("first").onSuccess("uid_first")
        val error = QonversionError(QonversionErrorCode.BackendError, "original launch")
        val failedLaunch = fixture.launches.single().callback!!
        val task = FutureTask<Unit> { failedLaunch.onError(error) }
        Thread(task).start()
        task.get(10, TimeUnit.SECONDS)
        pcm.identify("second")
        fixture.read(next)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(error), firstResults)
        assertTrue(fixture.gets.isEmpty())
        fixture.launchSuccess() // The preliminary init required after a launch error.
        fixture.links.getValue("second").onSuccess("uid_second")
        fixture.launchSuccess()
        assertEquals(listOf("uid_second"), fixture.gets.map { it.first })
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { next.onSuccess(fresh) }
        verify(exactly = 1) { reentrant.onSuccess(fresh) }
        confirmVerified(next, reentrant)
        assertEquals(listOf(error), firstResults)
    }

    @Test
    fun `a new identify terminates superseded deferred readers when no result is known`() {
        val fixture = IdentityFixture()
        val previous = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        pcm.identify("first")
        fixture.read(previous)
        pcm.identify("second")
        fixture.read(next)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { previous.onError(match { it.code == QonversionErrorCode.LaunchError }) }
        fixture.links.getValue("second").onSuccess("uid_second")
        fixture.launchSuccess()
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { next.onSuccess(fresh) }
        confirmVerified(previous, next)
    }

    @Test
    fun `real logout terminates superseded deferred readers without a known failure`() {
        val fixture = IdentityFixture()
        val previous = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        pcm.identify("first")
        fixture.read(previous)
        fixture.links.getValue("first").onSuccess("uid_first")
        every { mockIdentityManager.logoutIfNeeded() } answers {
            fixture.uid = "anonymous"
            true
        }
        pcm.logout()
        fixture.read(next)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { previous.onError(match { it.code == QonversionErrorCode.LaunchError }) }
        fixture.launchSuccess() // The previous launch advances the already queued logout.
        assertEquals(RequestTrigger.Logout, fixture.launches.last().requestTrigger)
        fixture.launchSuccess()
        assertEquals(listOf("anonymous"), fixture.gets.map { it.first })
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { next.onSuccess(fresh) }
        confirmVerified(previous, next)
    }

    @Test
    fun `superseded selected and full lists cannot follow a logout to the anonymous user`() =
        checkSupersededLists(postedFailure = false)

    @Test
    fun `posted relaunch failure belongs only to its own selected and full lists`() =
        checkSupersededLists(postedFailure = true)

    private fun checkSupersededLists(postedFailure: Boolean) {
        val fixture = IdentityFixture()
        val selected = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        val all = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        val replies = mutableListOf<QonversionRemoteConfigListCallback>()
        every { mockRepository.remoteConfigList("anonymous", capture(replies)) } just runs
        pcm.identify("first")
        fixture.manager.loadRemoteConfigList(listOf("offer"), false, selected)
        fixture.links.getValue("first").onSuccess("uid_first")
        fixture.manager.loadRemoteConfigList(all)
        val error = QonversionError(QonversionErrorCode.NetworkConnectionFailed)
        if (postedFailure) {
            val task = FutureTask<Unit> { fixture.launches.single().callback!!.onError(error) }
            Thread(task).start()
            task.get(10, TimeUnit.SECONDS)
        }
        every { mockIdentityManager.logoutIfNeeded() } answers {
            fixture.uid = "anonymous"
            true
        }
        pcm.logout()
        fixture.manager.loadRemoteConfigList(next)
        shadowOf(Looper.getMainLooper()).idle()
        for (reader in listOf(selected, all)) {
            verify(exactly = 1) {
                reader.onError(match { if (postedFailure) it === error else it.code == QonversionErrorCode.LaunchError })
            }
        }
        if (postedFailure) pcm.checkEntitlements(mockk(relaxed = true)) else fixture.launchSuccess()
        assertEquals(RequestTrigger.Logout, fixture.launches.last().requestTrigger)
        fixture.launchSuccess()
        val result = QRemoteConfigList(emptyList())
        replies.single().onSuccess(result)
        verify(exactly = 1) { next.onSuccess(result) }
        confirmVerified(selected, all, next)
    }

    @Test
    fun `a reentrant identify from the first replay callback cannot transfer a resolved list`() {
        val fixture = IdentityFixture()
        val list = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        val replies = mutableListOf<QonversionRemoteConfigListCallback>()
        every { mockRepository.remoteConfigList("uid_initial", capture(replies)) } just runs
        every { mockRepository.remoteConfig(any(), "offer", any()) } answers {
            lastArg<QonversionRemoteConfigCallback>().onSuccess(mockk(relaxed = true))
        }
        pcm.identify("first")
        fixture.read(object : QonversionRemoteConfigCallback {
            override fun onSuccess(remoteConfig: QRemoteConfig) = pcm.identify("second")
            override fun onError(error: QonversionError) { throw AssertionError(error) }
        })
        fixture.manager.loadRemoteConfigList(list)
        fixture.links.getValue("first").onSuccess(fixture.uid)
        assertTrue(fixture.links.containsKey("second"))
        val result = QRemoteConfigList(emptyList())
        replies.single().onSuccess(result)
        verify(exactly = 1) { list.onSuccess(result) }
        confirmVerified(list)
    }

    @Test
    fun `entitlement reentry cannot supersede resolved singles on main`() =
        checkEntitlementReentry(ReadKind.SINGLE, worker = false)

    @Test
    fun `entitlement reentry cannot supersede resolved selected lists on main`() =
        checkEntitlementReentry(ReadKind.SELECTED, worker = false)

    @Test
    fun `entitlement reentry cannot supersede resolved full lists on main`() =
        checkEntitlementReentry(ReadKind.ALL, worker = false)

    @Test
    fun `entitlement reentry cannot supersede resolved singles on a worker`() =
        checkEntitlementReentry(ReadKind.SINGLE, worker = true)

    @Test
    fun `entitlement reentry cannot supersede resolved selected lists on a worker`() =
        checkEntitlementReentry(ReadKind.SELECTED, worker = true)

    @Test
    fun `entitlement reentry cannot supersede resolved full lists on a worker`() =
        checkEntitlementReentry(ReadKind.ALL, worker = true)

    @Test
    fun `a nested entitlement check cannot release an outer batch before its listener returns`() {
        val fixture = IdentityFixture()
        val waiting = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val outer = mockk<QonversionEntitlementsCallback>()
        val inner = mockk<QonversionEntitlementsCallback>(relaxed = true)
        var early = -1
        every { outer.onSuccess(any()) } answers {
            pcm.checkEntitlements(inner)
            early = fixture.gets.size
        }
        pcm.identify("first")
        fixture.read(waiting)
        pcm.checkEntitlements(outer)
        fixture.links.getValue("first").onSuccess(fixture.uid)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { inner.onSuccess(any()) }
        assertEquals("The outer listener has not returned yet", 0, early)
        val fresh = mockk<QRemoteConfig>(relaxed = true)
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { waiting.onSuccess(fresh) }
        confirmVerified(waiting)
    }

    private fun checkEntitlementReentry(kind: ReadKind, worker: Boolean) {
        for (changedUid in listOf(false, true)) {
            for (nextFails in listOf(false, true)) {
                setUp()
                val fixture = IdentityFixture()
                val expectedUid = if (changedUid) "uid_first" else fixture.uid
                val events = mutableListOf<String>()
                val results = mutableListOf<Any>()
                val listGets = mutableListOf<Pair<String, QonversionRemoteConfigListCallback>>()
                every { mockRepository.remoteConfigList(any(), listOf("offer"), false, any()) } answers {
                    listGets.add(firstArg<String>() to lastArg())
                    Unit
                }
                every { mockRepository.remoteConfigList(any(), any<QonversionRemoteConfigListCallback>()) } answers {
                    listGets.add(firstArg<String>() to lastArg())
                    Unit
                }
                val single = object : QonversionRemoteConfigCallback {
                    override fun onSuccess(remoteConfig: QRemoteConfig) {
                        events.add("remote config")
                        results.add(remoteConfig)
                    }
                    override fun onError(error: QonversionError) { results.add(error) }
                }
                val list = object : QonversionRemoteConfigListCallback {
                    override fun onSuccess(remoteConfigList: QRemoteConfigList) {
                        single.onSuccess(remoteConfigList.remoteConfigs.single())
                    }
                    override fun onError(error: QonversionError) { single.onError(error) }
                }
                pcm.identify("first")
                pcm.checkEntitlements(object : QonversionEntitlementsCallback {
                    override fun onSuccess(entitlements: Map<String, QEntitlement>) {
                        events.add("entitlements")
                        pcm.identify("second")
                    }
                    override fun onError(error: QonversionError) { throw AssertionError(error) }
                })
                when (kind) {
                    ReadKind.SINGLE -> fixture.read(single)
                    ReadKind.SELECTED -> fixture.manager.loadRemoteConfigList(listOf("offer"), false, list)
                    ReadKind.ALL -> fixture.manager.loadRemoteConfigList(list)
                }
                val resolve = {
                    fixture.links.getValue("first").onSuccess(expectedUid)
                    if (changedUid) fixture.launchSuccess()
                }
                if (worker) {
                    val task = FutureTask<Unit> { resolve() }
                    Thread(task).start()
                    task.get(10, TimeUnit.SECONDS)
                } else resolve()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("The entitlement callback must re-enter Identify", fixture.links.containsKey("second"))
                assertTrue("The first queue must not be superseded", results.isEmpty())
                val requests = if (kind == ReadKind.SINGLE) fixture.gets.map { it.first } else listGets.map { it.first }
                assertEquals(listOf(expectedUid), requests)
                val fresh = mockk<QRemoteConfig>(relaxed = true)
                every { fresh.source.contextKey } returns "offer"
                if (kind == ReadKind.SINGLE) fixture.gets.single().second.onSuccess(fresh)
                else listGets.single().second.onSuccess(QRemoteConfigList(listOf(fresh)))
                assertEquals(listOf(fresh), results)
                assertEquals(listOf("entitlements", "remote config"), events)

                // The second operation retains its own queue and terminal decision.
                val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
                fixture.read(next)
                val error = QonversionError(QonversionErrorCode.BackendError)
                if (nextFails) {
                    fixture.links.getValue("second").onError(error)
                    shadowOf(Looper.getMainLooper()).idle()
                    verify(exactly = 1) { next.onError(error) }
                } else {
                    fixture.links.getValue("second").onSuccess("uid_second")
                    fixture.launchSuccess()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertEquals("uid_second", fixture.gets.last().first)
                    val nextConfig = mockk<QRemoteConfig>()
                    fixture.gets.last().second.onSuccess(nextConfig)
                    verify(exactly = 1) { next.onSuccess(nextConfig) }
                }
                confirmVerified(next)
                assertEquals(listOf(fresh), results)
            }
        }
    }

    @Test
    fun `an older identify resolving late binds its relaunch failure to its own deferred readers`() {
        val fixture = IdentityFixture()
        val previous = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        pcm.identify("first")
        fixture.read(previous)
        pcm.identify("second")
        fixture.read(next)
        fixture.links.getValue("first").onSuccess("uid_first")
        fixture.launches.last().callback!!.onError(QonversionError(QonversionErrorCode.BackendError))
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { previous.onError(match { it.code == QonversionErrorCode.LaunchError }) }
        verify(exactly = 0) { next.onError(any()) }
        fixture.links.getValue("second").onSuccess("uid_second")
        fixture.launchSuccess()
        assertEquals(listOf("uid_second"), fixture.gets.map { it.first })
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { next.onSuccess(fresh) }
        confirmVerified(previous, next)
    }

    @Test
    fun `logout without a UID change does not supersede Identify readers`() {
        val fixture = IdentityFixture()
        val reader = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        pcm.identify("first")
        fixture.read(reader)
        fixture.links.getValue("first").onSuccess("uid_first")
        every { mockIdentityManager.logoutIfNeeded() } returns false
        pcm.logout()
        shadowOf(Looper.getMainLooper()).idle()
        fixture.launchSuccess()
        val fresh = mockk<QRemoteConfig>()
        fixture.gets.single().second.onSuccess(fresh)
        verify(exactly = 1) { reader.onSuccess(fresh) }
        confirmVerified(reader)
    }

    @Test
    fun `same UID identify retries an explicitly invalidated GET after identity resolves`() =
        checkInvalidationResolution(changedUid = false, responseFirst = true)

    @Test
    fun `same UID identify retries an explicitly invalidated GET arriving after resolution`() =
        checkInvalidationResolution(changedUid = false, responseFirst = false)

    @Test
    fun `changed UID returns the original invalidated evaluation only to its own readers`() =
        checkInvalidationResolution(changedUid = true, responseFirst = true)

    @Test
    fun `changed UID does not retry the late invalidated evaluation for the new user`() =
        checkInvalidationResolution(changedUid = true, responseFirst = false)

    private fun checkInvalidationResolution(changedUid: Boolean, responseFirst: Boolean) {
        val fixture = IdentityFixture()
        val original = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val deferred = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val baseline = mockk<QRemoteConfig>()
        val fresh = mockk<QRemoteConfig>()
        fixture.read(original)
        fixture.manager.invalidateRemoteConfigsCache()
        pcm.identify("next")
        fixture.read(deferred)
        if (responseFirst) {
            fixture.gets.first().second.onSuccess(baseline)
            verify(exactly = 0) { original.onSuccess(any()) }
        }
        fixture.links.getValue("next").onSuccess(if (changedUid) "uid_next" else fixture.uid)
        if (changedUid) fixture.launchSuccess()
        if (!responseFirst) fixture.gets.first().second.onSuccess(baseline)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("uid_initial", if (changedUid) "uid_next" else "uid_initial"), fixture.gets.map { it.first })
        fixture.gets.last().second.onSuccess(fresh)
        verify(exactly = 1) { original.onSuccess(if (changedUid) baseline else fresh) }
        verify(exactly = 1) { deferred.onSuccess(fresh) }
        confirmVerified(original, deferred)
    }

    @Test
    fun `failure of a superseding identify also settles an earlier suspended GET`() {
        val fixture = IdentityFixture()
        val original = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val baseline = mockk<QRemoteConfig>()
        val error = QonversionError(QonversionErrorCode.BackendError)
        fixture.read(original)
        fixture.manager.invalidateRemoteConfigsCache()
        pcm.identify("first")
        fixture.gets.single().second.onSuccess(baseline)
        pcm.identify("second")
        fixture.read(next)
        fixture.links.getValue("second").onError(error)
        shadowOf(Looper.getMainLooper()).idle()
        verify(exactly = 1) { original.onSuccess(baseline) }
        verify(exactly = 1) { next.onError(error) }
        confirmVerified(original, next)
    }

    @Test
    fun `an Identify failure remains terminal for its original GET after the same UID recovers`() {
        val fixture = IdentityFixture()
        val original = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val later = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val baseline = mockk<QRemoteConfig>()
        val error = QonversionError(QonversionErrorCode.BackendError)
        fixture.read(original)
        fixture.manager.invalidateRemoteConfigsCache()
        pcm.identify("next")
        fixture.links.getValue("next").onError(error)
        pcm.identify("next")
        fixture.links.getValue("next").onSuccess(fixture.uid)
        fixture.gets.single().second.onSuccess(baseline)
        verify(exactly = 1) { original.onSuccess(baseline) }
        fixture.read(later)
        assertEquals(2, fixture.gets.size)
        fixture.gets.last().second.onError(error)
        verify(exactly = 1) { later.onError(error) }
        confirmVerified(original, later)
    }

    @Test
    fun `failed identify settles the invalidated baseline that arrived before the failure`() =
        checkInvalidationFailure(responseFirst = true)

    @Test
    fun `failed identify settles the invalidated baseline that arrives after the failure`() =
        checkInvalidationFailure(responseFirst = false)

    private fun checkInvalidationFailure(responseFirst: Boolean) {
        val fixture = IdentityFixture()
        val results = mutableListOf<Any>()
        val subsequent = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val deferred = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val baseline = mockk<QRemoteConfig>()
        val error = QonversionError(QonversionErrorCode.BackendError)
        fixture.read(object : QonversionRemoteConfigCallback {
            override fun onSuccess(remoteConfig: QRemoteConfig) {
                results.add(remoteConfig)
                fixture.read(subsequent) // Must not inherit the consumed baseline.
            }
            override fun onError(error: QonversionError) { results.add(error) }
        })
        fixture.manager.invalidateRemoteConfigsCache()
        pcm.identify("next")
        fixture.read(deferred)
        if (responseFirst) fixture.gets.first().second.onSuccess(baseline)
        fixture.links.getValue("next").onError(error)
        if (!responseFirst) fixture.gets.first().second.onSuccess(baseline)
        assertEquals(listOf(baseline), results)
        verify(exactly = 1) { deferred.onError(error) }
        // Retry the same identity; the subsequent read belongs to that attempt.
        pcm.identify("next")
        fixture.links.getValue("next").onSuccess(fixture.uid)
        assertEquals(2, fixture.gets.size)
        fixture.gets.last().second.onError(error)
        verify(exactly = 1) { subsequent.onError(error) }
        confirmVerified(deferred, subsequent)
    }

    @Test
    fun `delayed properties do not change the uid of an admitted single GET`() = checkDelayedProperties(ReadKind.SINGLE)

    @Test
    fun `delayed properties do not change the uid of an admitted selected list`() = checkDelayedProperties(ReadKind.SELECTED)

    @Test
    fun `delayed properties do not change the uid of an admitted full list`() = checkDelayedProperties(ReadKind.ALL)

    private enum class ReadKind { SINGLE, SELECTED, ALL }

    private fun checkDelayedProperties(kind: ReadKind) {
        val uid = slot<String>()
        every { mockConfig.uid = capture(uid) } just runs
        every { mockConfig.uid } answers { if (uid.isCaptured) uid.captured else "signed" }
        every { mockIdentityManager.logoutIfNeeded() } returns true
        every { mockUserInfoService.obtainUserId() } returns "anonymous"
        val launch = slot<InitRequestData>()
        every { mockRepository.init(capture(launch)) } just runs
        val api = mockk<Api>()
        val repository = DefaultRepository(
            api, mockk(relaxed = true), mockConfig, mockLogger, mockk(relaxed = true), mockk(relaxed = true)
        )
        val service = QRemoteConfigService(RepositoryWithRateLimits(repository, RateLimiter(10)))
        val manager = QRemoteConfigManager(service, mockk(relaxed = true), mockConfig)
        pcm = productCenter(manager)
        manager.userStateProvider = pcm
        val flushes = mutableListOf<QonversionEmptyCallback>()
        val properties = mockk<QUserPropertiesManager>()
        every { properties.forceSendProperties(any()) } answers {
            firstArg<QonversionEmptyCallback?>()?.let { flushes.add(it) }
            Unit
        }
        manager.userPropertiesManager = properties
        val requests = mutableListOf<String>()
        val old = mockk<QRemoteConfig>(relaxed = true)
        val fresh = mockk<QRemoteConfig>(relaxed = true)
        listOf(old, fresh).forEach {
            every { it.isCorrect } returns true
            every { it.source.contextKey } returns "offer"
        }
        fun evaluation(user: String): QRemoteConfig {
            requests.add(user)
            return if (user == "signed") old else fresh
        }
        every { api.remoteConfig(any(), "offer") } answers { successCall(evaluation(firstArg())) }
        every { api.remoteConfigList(any(), listOf("offer"), false) } answers { successCall(listOf(evaluation(firstArg()))) }
        every { api.remoteConfigList(any(), true) } answers { successCall(listOf(evaluation(firstArg()))) }

        val single = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        val list = mockk<QonversionRemoteConfigListCallback>(relaxed = true)
        when (kind) {
            ReadKind.SINGLE -> manager.loadRemoteConfig("offer", single)
            ReadKind.SELECTED -> manager.loadRemoteConfigList(listOf("offer"), false, list)
            ReadKind.ALL -> manager.loadRemoteConfigList(list)
        }
        val delayed = flushes.single()
        pcm.logout()
        pcm.checkEntitlements(mockk(relaxed = true))
        launch.captured.callback!!.onSuccess(QLaunchResult("anonymous", Date(), offerings = null))
        assertTrue(requests.isEmpty())
        delayed.onComplete()
        val next = mockk<QonversionRemoteConfigCallback>(relaxed = true)
        manager.loadRemoteConfig("offer", next)
        flushes.getOrNull(1)?.onComplete()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(listOf("signed", "anonymous"), requests)
        if (kind == ReadKind.SINGLE) verify(exactly = 1) { single.onSuccess(old) }
        else verify(exactly = 1) { list.onSuccess(match { it.remoteConfigs.single() === old }) }
        verify(exactly = 1) { next.onSuccess(fresh) }
        confirmVerified(single, list, next)
    }

    private fun <T> successCall(value: T): Call<T> {
        val call = mockk<Call<T>>()
        every { call.enqueue(any()) } answers {
            firstArg<Callback<T>>().onResponse(call, Response.success(value))
        }
        return call
    }

    private enum class Reply { NO_LOAD, DURING, INVALIDATED, OLD_FIRST, OLD_ERROR, NEW_FIRST, BACKGROUND, BACKGROUND_ERROR }

    private fun checkSwitch(order: Reply) {
        val gets = mutableListOf<QonversionRemoteConfigCallback>()
        val link = slot<IdentityManagerCallback>()
        val launch = slot<InitRequestData>()
        every { mockUserInfoService.obtainUserId() } returns "uid_initial"
        every { mockIdentityManager.identify("new", capture(link)) } just runs
        every { mockRepository.init(capture(launch)) } just runs
        every { mockRepository.remoteConfig(any(), "offer", capture(gets)) } just runs
        val properties = mockk<QUserPropertiesManager>()
        every { properties.forceSendProperties(any()) } answers {
            firstArg<QonversionEmptyCallback?>()?.onComplete()
        }
        val manager = QRemoteConfigManager(QRemoteConfigService(mockRepository), mockk(relaxed = true), mockConfig)
        manager.userPropertiesManager = properties
        pcm = productCenter(manager)
        manager.userStateProvider = pcm

        val old = mockk<QRemoteConfig>()
        val fresh = mockk<QRemoteConfig>()
        val error = QonversionError(QonversionErrorCode.BackendError)
        val results = mutableMapOf<String, MutableList<Any>>()
        fun read(name: String) {
            val replies = mutableListOf<Any>()
            results[name] = replies
            manager.loadRemoteConfig("offer", object : QonversionRemoteConfigCallback {
                override fun onSuccess(remoteConfig: QRemoteConfig) { replies.add(remoteConfig) }
                override fun onError(error: QonversionError) { replies.add(error) }
            })
        }

        val initial = if (order == Reply.NO_LOAD) 0 else 1
        if (initial == 1) read("first")
        if (order == Reply.INVALIDATED) manager.invalidateRemoteConfigsCache()
        pcm.identify("new")
        val background = order == Reply.BACKGROUND || order == Reply.BACKGROUND_ERROR
        val oldFails = order == Reply.OLD_ERROR || order == Reply.BACKGROUND_ERROR
        val deferred = order == Reply.NO_LOAD || order == Reply.DURING || order == Reply.INVALIDATED || background
        if (deferred) {
            read("one")
            read("two")
        }
        assertEquals(initial, gets.size)
        if (order == Reply.DURING || order == Reply.INVALIDATED) gets.first().onSuccess(old)
        if (deferred) assertTrue(results.getValue("one").isEmpty() && results.getValue("two").isEmpty())

        fun resolve() {
            link.captured.onSuccess("uid_changed")
            launch.captured.callback!!.onSuccess(QLaunchResult("uid_changed", Date(), offerings = null))
        }
        if (background) {
            val task = FutureTask<Unit> { resolve() }
            Thread(task).start()
            task.get(10, TimeUnit.SECONDS)
            assertTrue(pcm.isUserStable)
            read("beforeDrain")
            shadowOf(Looper.getMainLooper()).idle()
        } else {
            resolve()
            shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(initial + (if (deferred) 1 else 0), gets.size)
        read("joined")
        assertEquals(initial + 1, gets.size)
        if (order == Reply.OLD_FIRST || order == Reply.BACKGROUND) gets.first().onSuccess(old)
        if (oldFails) gets.first().onError(error)
        if (background) assertTrue(results.getValue("beforeDrain").isEmpty())
        assertTrue(results.getValue("joined").isEmpty())
        gets.last().onSuccess(fresh)
        if (order == Reply.NEW_FIRST) gets.first().onSuccess(old)
        read("cached")

        assertEquals(initial + 1, gets.size)
        if (initial == 1) {
            val first = results.getValue("first").single()
            assertSame(if (oldFails) error else old, first)
        }
        for (name in results.keys - "first") {
            assertSame(fresh, results.getValue(name).single())
        }
    }

    /**
     * Happy path — different identity successfully linked: the SDK MUST clear
     * the cached permissions AND issue a fresh launch with
     * `RequestTrigger.Identify`, so the newly identified user's entitlements are
     * fetched rather than served stale from the previous user's cache.
     *
     * If this test starts failing because someone moved the clear+launch to a
     * lazy code path, host apps that rely on `identify()` refreshing
     * entitlements would need to add an explicit `Qonversion.checkEntitlements()`
     * after `identify()` returns success.
     */
    @Test
    fun `identify with different uid clears cache and re-launches with Identify trigger`() {
        val newIdentity = "user@example.com"
        val mergedUid = "uid_merged_999"

        every { mockUserInfoService.obtainUserId() } returns "uid_initial"
        // Identity manager succeeds with a DIFFERENT qonversion uid (the
        // cross-user-success branch in processIdentity).
        every {
            mockIdentityManager.identify(eq(newIdentity), any())
        } answers {
            val cb = secondArg<IdentityManagerCallback>()
            cb.onSuccess(mergedUid)
        }

        pcm.identify(newIdentity)

        // Order matters — clear THEN re-launch. If launch reads the
        // cache and finds stale permissions before clear, the UX is
        // broken.
        verifyOrder {
            mockConfig.uid = mergedUid
            mockRemoteConfigManager.onUserUpdate()
            mockLaunchResultCacheWrapper.clearPermissionsCache()
            mockRepository.init(match { it.requestTrigger == RequestTrigger.Identify })
        }
    }

    /**
     * Same-uid case is the "user re-identifies themselves" branch.
     * The contract here is the OPPOSITE: the SDK MUST NOT clear cache
     * or re-launch (would waste a request and could flash UI). Test
     * pins the negative branch so a future patch can't accidentally
     * always-launch.
     */
    @Test
    fun `identify with same uid does NOT clear cache or re-launch, but invalidates remote configs cache`() {
        val newIdentity = "user@example.com"
        val sameUid = "uid_initial"

        every { mockUserInfoService.obtainUserId() } returns sameUid
        every {
            mockIdentityManager.identify(eq(newIdentity), any())
        } answers {
            secondArg<IdentityManagerCallback>().onSuccess(sameUid)
        }

        val deliverReads = mockk<Runnable>(relaxed = true)
        every { mockRemoteConfigManager.preparePendingRequests() } returns deliverReads
        pcm.identify(newIdentity)

        verify(exactly = 0) { mockLaunchResultCacheWrapper.clearPermissionsCache() }
        verify(exactly = 0) {
            mockRepository.init(match { it.requestTrigger == RequestTrigger.Identify })
        }
        // DEV-1236 B4: the identity attached without a uid change — cached
        // configs may no longer reflect server-side targeting, so they are
        // dropped (non-destructively) for a refetch on the next call. The
        // ORDER is load-bearing: the pending-request replay must run after
        // the invalidation, or queued RC completions would be served the
        // pre-identify evaluation straight from the cache.
        verifyOrder {
            mockRemoteConfigManager.invalidateRemoteConfigsCache()
            mockRemoteConfigManager.preparePendingRequests()
            deliverReads.run()
        }
        verify(exactly = 1) { mockRemoteConfigManager.invalidateRemoteConfigsCache() }
        // ...and the destructive user-switch path must NOT fire on same-uid
        verify(exactly = 0) { mockRemoteConfigManager.onUserUpdate() }
    }

    /**
     * Repeat identify with an identity that is ALREADY current returns early:
     * nothing changed server-side, so no cache invalidation and no identity
     * request. Pins the early-return so re-identifying in a hot loop stays
     * free; the explicit escape hatch for "same identity, changed targeting"
     * is the public invalidateRemoteConfigsCache().
     */
    @Test
    fun `repeat identify with the current identity returns early without touching remote configs`() {
        val identity = "user@example.com"

        every { mockIdentityManager.currentPartnersIdentityId } returns identity

        pcm.identify(identity)

        verify(exactly = 0) { mockIdentityManager.identify(any(), any()) }
        verify(exactly = 0) { mockRemoteConfigManager.invalidateRemoteConfigsCache() }
        verify(exactly = 0) { mockRemoteConfigManager.onUserUpdate() }
    }

    /**
     * Identity error must NOT clear cache or re-launch — silently
     * keeping prior entitlements is the correct fallback. Pins the
     * error branch so future error handlers can't accidentally taint
     * the cache.
     */
    @Test
    fun `identify with identityManager error does NOT touch cache`() {
        val newIdentity = "user@example.com"

        every { mockUserInfoService.obtainUserId() } returns "uid_initial"
        every {
            mockIdentityManager.identify(eq(newIdentity), any())
        } answers {
            secondArg<IdentityManagerCallback>().onError(
                QonversionError(QonversionErrorCode.BackendError)
            )
        }

        pcm.identify(newIdentity)

        verify(exactly = 0) { mockLaunchResultCacheWrapper.clearPermissionsCache() }
        verify(exactly = 0) {
            mockRepository.init(match { it.requestTrigger == RequestTrigger.Identify })
        }
    }
}
