package com.qonversion.android.sdk.internal

import android.app.Application
import android.os.Build
import android.os.Looper
import com.android.billingclient.api.Purchase
import com.qonversion.android.sdk.dto.QRemoteConfig
import com.qonversion.android.sdk.dto.QRemoteConfigList
import com.qonversion.android.sdk.dto.QonversionError
import com.qonversion.android.sdk.dto.QonversionErrorCode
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
        val launchResult = QLaunchResult("uid_initial", Date(), offerings = null)
        every { mockLaunchResultCacheWrapper.sessionLaunchResult } returns launchResult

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
            verify(exactly = 1) { deferred.onSuccess(fresh) }
            confirmVerified(afterLogout)
        } else {
            verify(exactly = 1) { deferred.onError(failure) }
        }
        verify(exactly = 1) { original.onSuccess(old) }
        confirmVerified(identity, original, deferred)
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
            mockRemoteConfigManager.handlePendingRequests()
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
