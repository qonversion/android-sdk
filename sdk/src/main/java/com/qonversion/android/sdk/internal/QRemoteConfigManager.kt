package com.qonversion.android.sdk.internal

import android.os.Handler
import android.os.Looper
import com.qonversion.android.sdk.dto.QFallbackObject
import com.qonversion.android.sdk.dto.QRemoteConfig
import com.qonversion.android.sdk.dto.QRemoteConfigList
import com.qonversion.android.sdk.dto.QonversionError
import com.qonversion.android.sdk.dto.QonversionErrorCode
import com.qonversion.android.sdk.internal.provider.UserStateProvider
import com.qonversion.android.sdk.internal.services.QFallbacksService
import com.qonversion.android.sdk.internal.services.QRemoteConfigService
import com.qonversion.android.sdk.listeners.QonversionEmptyCallback
import com.qonversion.android.sdk.listeners.QonversionExperimentAttachCallback
import com.qonversion.android.sdk.listeners.QonversionRemoteConfigCallback
import com.qonversion.android.sdk.listeners.QonversionRemoteConfigListCallback
import com.qonversion.android.sdk.listeners.QonversionRemoteConfigurationAttachCallback
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

private val EmptyContextKey: String? = null

// Rate-limit tolerance is scoped to remote configs deliberately: the other
// shouldFireFallback consumer (the entitlements path) keeps surfacing
// ApiRateLimitExceeded unchanged. A locally short-circuited RC request is
// exactly the case the bundled payload exists for — and since fallbacks are
// no longer cached, offline repeat calls hit the limiter instead of the old
// cached-fallback fast path.
private val QonversionError.shouldFireRemoteConfigFallback
    get(): Boolean = shouldFireFallback || code == QonversionErrorCode.ApiRateLimitExceeded

internal class QRemoteConfigManager @Inject constructor(
    private val remoteConfigService: QRemoteConfigService,
    private val fallbacksService: QFallbacksService,
    private val config: InternalConfig
) {
    private val fallbackData: QFallbackObject? by lazy {
        fallbacksService.obtainFallbackData()
    }

    internal class LoadingState(
        var loadedConfig: QRemoteConfig? = null,
        val callbacks: MutableList<QonversionRemoteConfigCallback> = mutableListOf(),
        var isInProgress: Boolean = false,
        // Generation the loadedConfig was cached at — the cached fast paths
        // serve it only while it matches the current invalidation generation,
        // so an invalidation makes the cache stale before the posted
        // main-thread cleanup has run.
        var generation: Int = 0,
        // Last generation a superseded in-flight load was re-issued for —
        // defense-in-depth against a concurrent re-entry; the retry count is
        // bounded structurally by the per-key isInProgress serialisation.
        var reissuedForGeneration: Int? = null,
        // The superseded (but valid) evaluation held while its re-issued
        // retry is in flight. A failed retry degrades to it — for everyone,
        // including callers who join during the retry window — and it
        // outranks the static bundled fallback: a real user-specific
        // evaluation seconds old beats shipped-in-binary defaults.
        var retryBaseline: QRemoteConfig? = null,
        // A superseded response waits here for identity resolution, with its own readers.
        var awaitingIdentity: PendingReads? = null,
        // Readers may share a GET only within the same Identify failure epoch.
        val identityFailureGeneration: Long = 0
    ) {
        private var lastCachedRequest = 0L

        // Only a successful response containing this key supersedes a previous
        // load. The caller of each load still receives its own evaluation.
        fun cache(config: QRemoteConfig, generation: Int, request: Long) {
            if (request < lastCachedRequest) return
            loadedConfig = config
            this.generation = generation
            lastCachedRequest = request
        }
    }

    internal data class ListRequestData(
        val callback: QonversionRemoteConfigListCallback,
        val contextKeys: List<String>? = null,
        val includeEmptyContextKey: Boolean = false
    )

    lateinit var userStateProvider: UserStateProvider
    // Publish the UID and its map together. A properties upload can delay a GET until
    // after the next user is installed. Both the GET and its callbacks keep this owner.
    private class UserLoads(val uid: String) : LinkedHashMap<String?, LoadingState>() {
        // A GET that spans a failed Identify keeps that terminal decision even
        // if another same-UID identity succeeds before its response arrives.
        val identityFailureGeneration = AtomicLong()
        // Suspended old evaluations retain their readers when a new epoch replaces
        // their key. The failure completion drains them independently on main.
        val retiredStates = mutableListOf<LoadingState>()
    }

    // Only the reference crosses threads. Map entries and their callbacks stay on main.
    @Volatile
    private var loadingStates = UserLoads(config.uid)
    // Only the transition reference and its decision cross threads. Both kinds
    // of readers move together on main, before any app callback can re-enter.
    internal class ReadBatch {
        val singles = mutableMapOf<String?, MutableList<QonversionRemoteConfigCallback>>()
        val lists = mutableListOf<ListRequestData>()
    }

    internal class PendingReads(val sequence: Long, @Volatile var identityChange: Boolean = false) {
        var batch = ReadBatch()
        val error = AtomicReference<QonversionError?>()
    }

    private val identitySequence = AtomicLong()
    @Volatile
    private var pendingReads = PendingReads(identitySequence.incrementAndGet())
    lateinit var userPropertiesManager: QUserPropertiesManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Bumped on every cache invalidation (attach/detach, user change, explicit
    // invalidateRemoteConfigsCache). Loads capture it when they start and skip
    // the cache write if it moved — an in-flight response evaluated before the
    // invalidating event must not be re-cached as fresh. Atomic rather than
    // main-confined: the explicit invalidation bumps it synchronously on the
    // caller thread, so the cached fast paths reject stale values immediately
    // instead of waiting for the posted main-thread hop to drain.
    private val invalidationGeneration = AtomicInteger(0)
    private val requestSequence = AtomicLong()

    // Reserve on the publishing thread. Only this caller may deliver its batch,
    // after its entitlement callbacks return, even if they re-enter the SDK.
    fun preparePendingRequests(): Runnable? {
        val owner = pendingReads
        val states = loadingStates
        if (!userStateProvider.isUserStable) return null
        return synchronized(this) {
            if (owner !== pendingReads || states !== loadingStates) {
                null
            } else {
                pendingReads = PendingReads(
                    identitySequence.incrementAndGet(), owner.error.get() != null && owner.identityChange
                )
                Runnable { postToMainThread { deliverPendingReads(owner, states) } }
            }
        }
    }

    fun handlePendingRequests() = postToMainThread { preparePendingRequests()?.run() }

    private fun deliverPendingReads(owner: PendingReads, states: UserLoads) {
        val error = owner.error.get()
        val batch = takePendingReads(owner)
        if (error != null) {
            val completions = takeWaitingEvaluations(states, owner)
            batch.fail(error)
            completions.forEach { it() }
        } else {
            // Every member was admitted before host callbacks could begin another
            // identity. Replay with that UID even if the current user is unstable.
            batch.singles.forEach { (key, callbacks) -> loadForUser(states, key, callbacks) }
            batch.lists.forEach { loadListOnMain(it, states) }
        }
        states.entries.toList().forEach { (key, state) ->
            if (state.awaitingIdentity != null) resumeInvalidatedLoad(states, key, state)
        }
    }

    @Synchronized
    private fun takePendingReads(owner: PendingReads, keepIdentityChange: Boolean = false): ReadBatch {
        if (pendingReads === owner) {
            pendingReads = PendingReads(identitySequence.incrementAndGet(), keepIdentityChange && owner.identityChange)
        }
        val batch = owner.batch
        owner.batch = ReadBatch()
        return batch
    }

    // Only a real new identity/logout supersedes deferred readers. Already admitted
    // GETs belong to UserLoads and are deliberately unaffected by this operation.
    @Synchronized
    fun beginIdentityChange(continuing: Boolean = false): IdentityTransition {
        val previous = pendingReads
        // A deferred Identify keeps its readers when dispatched. After a
        // failure even the same ID starts a fresh attempt, including while
        // the original failure is still in the main thread's message queue.
        if (previous.error.get() != null || (previous.identityChange && !continuing)) {
            pendingReads = PendingReads(identitySequence.incrementAndGet(), identityChange = true)
            previous.error.compareAndSet(null, QonversionError(
                QonversionErrorCode.LaunchError, "The identity change was superseded by another user operation"
            ))
            mainHandler.post { takePendingReads(previous).fail(previous.error.get()!!) }
        } else {
            // Initial-launch readers have no earlier Identify owner to supersede.
            previous.identityChange = true
        }
        return IdentityTransition(pendingReads)
    }

    private fun ReadBatch.fail(error: QonversionError) {
        singles.values.forEach { callbacks -> callbacks.forEach { it.onError(error) } }
        lists.forEach { it.callback.onError(error) }
    }

    // Carry the owner through preliminary init, the link and its required
    // relaunch. Only the relaunch runs against the newly published UID.
    internal inner class IdentityTransition(private val owner: PendingReads) {
        private val initial = loadingStates

        fun prepareFailure(error: QonversionError): () -> Unit =
            prepareFailedReads(owner, initial, error)

        fun relaunchFailureHandler(): (QonversionError) -> Unit {
            val states = loadingStates
            return { error -> prepareFailedReads(owner, states, error).invoke() }
        }
    }

    fun identityRelaunchFailureHandler(): (QonversionError) -> Unit =
        IdentityTransition(pendingReads).relaunchFailureHandler()

    fun userChangingRequestFailedWithError(error: QonversionError) =
        identityRelaunchFailureHandler().invoke(error)

    private fun prepareFailedReads(owner: PendingReads, states: UserLoads, error: QonversionError): () -> Unit {
        synchronized(this) {
            val firstFailure = owner.error.compareAndSet(null, error)
            if (firstFailure && pendingReads === owner) states.identityFailureGeneration.incrementAndGet()
        }
        // Record the decision before host callbacks can retry, while preserving
        // the order of entitlement, Remote Config and Identify notifications.
        return {
            postToMainThread {
                val completions = takeWaitingEvaluations(states, owner)
                takePendingReads(owner, keepIdentityChange = true).fail(owner.error.get()!!)
                completions.forEach { it() }
            }
        }
    }

    private fun takeWaitingEvaluations(states: UserLoads, owner: PendingReads? = null): List<() -> Unit> =
        (states.values + states.retiredStates).filter {
            val waitingOwner = it.awaitingIdentity
            // A failed newer transition also resolves earlier suspended evaluations,
            // but an old posted failure cannot consume waits created after it.
            waitingOwner != null && (owner == null || waitingOwner.sequence <= owner.sequence)
        }.map { takeWaitingEvaluation(it) }.also {
            states.retiredStates.removeAll { it.awaitingIdentity == null }
        }

    private fun takeWaitingEvaluation(state: LoadingState): () -> Unit {
        val baseline = checkNotNull(state.retryBaseline)
        state.awaitingIdentity = null
        state.retryBaseline = null
        state.isInProgress = false
        val readers = state.callbacks.toList()
        state.callbacks.clear()
        return { readers.forEach { it.onSuccess(baseline) } }
    }

    private fun loadingStateForUser(states: UserLoads, key: String?): LoadingState {
        val epoch = states.identityFailureGeneration.get()
        val existing = states[key]
        if (existing != null && existing.identityFailureGeneration == epoch) return existing
        if (existing?.awaitingIdentity != null) states.retiredStates.add(existing)
        return LoadingState(identityFailureGeneration = epoch).also { states[key] = it }
    }

    // Public cache invalidation seam (DEV-1236 B4): marks every cached config
    // stale so the next load fetches a fresh evaluation. Non-destructive —
    // loading states and pending callbacks survive, and the generation bump
    // stops in-flight loads from re-caching a superseded response.
    fun invalidateRemoteConfigsCache() = invalidateOnAnyThread {}

    // Serialize the UID snapshot and publication across competing updates.
    @Synchronized
    fun onUserUpdate() {
        // A main-thread read can run before a posted reset. Publish a new, empty map
        // synchronously, so it cannot join the previous user's in-flight GET.
        val previous = loadingStates
        loadingStates = UserLoads(config.uid)
        invalidationGeneration.incrementAndGet()
        mainHandler.post { takeWaitingEvaluations(previous).forEach { it() } }
    }

    fun loadRemoteConfig(contextKey: String?, callback: QonversionRemoteConfigCallback?): Unit = postToMainThread {
        loadSingleOnMain(contextKey, listOfNotNull(callback))
    }

    private fun loadSingleOnMain(contextKey: String?, readers: List<QonversionRemoteConfigCallback>) {
        // A worker may reserve the current batch during the stability check.
        val owner = pendingReads
        if (!userStateProvider.isUserStable) {
            if (readers.isNotEmpty()) {
                owner.batch.singles.getOrPut(contextKey) { mutableListOf() }.addAll(readers)
            }
            return
        }

        // Stability may have changed while inspecting the provider. Snapshot the
        // published UID/map only afterwards, never an old map from before the gate.
        loadForUser(loadingStates, contextKey, readers)
    }

    private fun loadForUser(states: UserLoads, contextKey: String?, readers: List<QonversionRemoteConfigCallback>) {
        val existing = states[contextKey]?.takeIf {
            it.identityFailureGeneration == states.identityFailureGeneration.get()
        }
        existing
            ?.takeIf { it.generation == invalidationGeneration.get() }
            ?.loadedConfig
            ?.let { cached ->
                // The cached config is served as is, but properties set right
                // before this call must still reach the server (parity with
                // iOS) - a cache hit must not swallow the flush.
                userPropertiesManager.forceSendProperties()
                // A retry resolved by a warm cache consumes its stashed
                // baseline - a leftover stash must not resurface on a later,
                // unrelated failure.
                existing.retryBaseline = null
                if (existing.awaitingIdentity != null) {
                    existing.awaitingIdentity = null
                    existing.isInProgress = false
                }
                // Queued waiters can be stranded on a warm state: a list load
                // may cache into a state whose own load never fires them (it
                // completed elsewhere or was superseded). Serving only the
                // direct callback would leave them queued forever. Drained
                // inline, NOT via fireToCallbacks: resolving waiters must not
                // mark a still-outstanding load as finished (isInProgress
                // belongs to that load). Dedup: a listener instance queued
                // earlier and passed again as the direct callback must
                // receive exactly one onSuccess per delivery.
                val queued = existing.callbacks.let { callbacks ->
                    val snapshot = callbacks.toList()
                    callbacks.clear()
                    snapshot
                }
                queued.forEach { it.onSuccess(cached) }
                // Identity, not equals: a host listener with value semantics
                // (data class) must not suppress a distinct caller.
                readers.forEach { reader ->
                    if (queued.none { it === reader }) reader.onSuccess(cached)
                }
                return
            }

        val loadingState = existing ?: loadingStateForUser(states, contextKey)

        loadingState.callbacks.addAll(readers)
        if (!loadingState.isInProgress) startLoad(states, contextKey, loadingState)
    }

    private fun startLoad(states: UserLoads, contextKey: String?, loadingState: LoadingState) {
        loadingState.isInProgress = true
        loadingState.loadedConfig = null
        val generationAtStart = invalidationGeneration.get()
        val identityFailureAtStart = loadingState.identityFailureGeneration

        userPropertiesManager.forceSendProperties(object : QonversionEmptyCallback {
            override fun onComplete() {
                val request = requestSequence.incrementAndGet()
                remoteConfigService.loadRemoteConfig(states.uid, contextKey, object : QonversionRemoteConfigCallback {
                    override fun onSuccess(remoteConfig: QRemoteConfig) {
                        // A successful (or delivered-as-is) response always
                        // supersedes any baseline stashed by an earlier retry.
                        loadingState.retryBaseline = null
                        val currentGeneration = invalidationGeneration.get()
                        if (currentGeneration == generationAtStart &&
                            states.identityFailureGeneration.get() == identityFailureAtStart
                        ) {
                            loadingState.cache(remoteConfig, generationAtStart, request)
                            loadingState.fireToCallbacks { onSuccess(remoteConfig) }
                            return
                        }

                        // A worker can publish failure and start a retry while we
                        // inspect the callbacks. Never park on that newer queue.
                        val owner = pendingReads
                        val stable = userStateProvider.isUserStable
                        if (loadingStates === states &&
                            states.identityFailureGeneration.get() == identityFailureAtStart &&
                            loadingState.callbacks.isNotEmpty()
                        ) {
                            loadingState.retryBaseline = remoteConfig
                            loadingState.awaitingIdentity = owner
                            if (stable) resumeInvalidatedLoad(states, contextKey, loadingState)
                            return
                        }
                        loadingState.fireToCallbacks { onSuccess(remoteConfig) }
                    }

                    override fun onError(error: QonversionError) {
                        val baseline = loadingState.retryBaseline
                        loadingState.retryBaseline = null
                        // The fallback is a bundled last-resort payload, not a
                        // fresh targeting evaluation — deliver it without
                        // caching so the next call retries the network instead
                        // of pinning the fallback until the next invalidation.
                        val bundledConfig = if (error.shouldFireRemoteConfigFallback) {
                            fallbackData?.remoteConfigList?.let { list ->
                                if (contextKey == null) {
                                    list.remoteConfigForEmptyContextKey
                                } else {
                                    list.remoteConfigForContextKey(contextKey)
                                }
                            }
                        } else {
                            null
                        }

                        // A failed retry of a superseded load degrades to the
                        // baseline — a real user-specific evaluation seconds
                        // old — for everyone, including callers who joined
                        // during the retry window. It outranks both the error
                        // and the static bundled payload.
                        val result = baseline ?: bundledConfig
                        result?.let { config ->
                            loadingState.fireToCallbacks { onSuccess(config) }
                        } ?: loadingState.fireToCallbacks { onError(error) }
                    }
                })
            }
        })
    }

    private fun resumeInvalidatedLoad(states: UserLoads, key: String?, state: LoadingState) {
        val stable = userStateProvider.isUserStable
        when {
            loadingStates !== states -> takeWaitingEvaluations(states).forEach { it() }
            state.identityFailureGeneration != states.identityFailureGeneration.get() ->
                takeWaitingEvaluation(state).invoke()
            stable -> resumeCurrentLoad(states, key, state)
        }
    }

    private fun resumeCurrentLoad(states: UserLoads, key: String?, state: LoadingState) {
        val generation = invalidationGeneration.get()
        state.awaitingIdentity = null
        if (state.callbacks.isNotEmpty() && state.reissuedForGeneration != generation) {
            state.reissuedForGeneration = generation
            state.isInProgress = false
            loadForUser(states, key, emptyList())
        } else {
            val baseline = checkNotNull(state.retryBaseline)
            state.retryBaseline = null
            state.fireToCallbacks { onSuccess(baseline) }
        }
    }

    fun loadRemoteConfigList(
        contextKeys: List<String>,
        includeEmptyContextKey: Boolean,
        callback: QonversionRemoteConfigListCallback
    ) = postToMainThread {
        loadListOnMain(ListRequestData(callback, contextKeys, includeEmptyContextKey))
    }

    fun loadRemoteConfigList(callback: QonversionRemoteConfigListCallback) = postToMainThread {
        loadListOnMain(ListRequestData(callback))
    }

    private fun cachedSelection(
        states: UserLoads,
        request: ListRequestData,
        allowCache: Boolean
    ): QRemoteConfigList? {
        val selected = request.contextKeys?.takeIf {
            allowCache || (it.isEmpty() && !request.includeEmptyContextKey)
        } ?: return null
        val keys = if (request.includeEmptyContextKey) selected + EmptyContextKey else selected
        val generation = invalidationGeneration.get()
        val cached = keys.mapNotNull { key ->
            states[key]?.takeIf {
                it.generation == generation && it.identityFailureGeneration == states.identityFailureGeneration.get()
            }?.loadedConfig
        }
        return if (cached.size == keys.size) QRemoteConfigList(cached) else null
    }

    private fun loadListOnMain(request: ListRequestData, resolved: UserLoads? = null) {
        val owner = pendingReads
        val stable = resolved != null || userStateProvider.isUserStable
        val states = resolved ?: loadingStates
        val (callback, contextKeys, includeDefault) = request
        // Preserve the warm-list fast path during ordinary launches, but never
        // read the previous user's cache while Identify or Logout is pending.
        val cached = cachedSelection(states, request, allowCache = stable || !owner.identityChange)
        if (cached != null) {
            if (stable) userPropertiesManager.forceSendProperties()
            callback.onSuccess(cached)
            return
        }
        if (!stable) {
            owner.batch.lists.add(request)
            return
        }
        userPropertiesManager.forceSendProperties(object : QonversionEmptyCallback {
            override fun onComplete() {
                val wrapper = getRemoteConfigListCallbackWrapper(states, contextKeys, includeDefault, callback)
                if (contextKeys == null) {
                    remoteConfigService.loadRemoteConfigs(states.uid, wrapper)
                } else {
                    remoteConfigService.loadRemoteConfigs(states.uid, contextKeys, includeDefault, wrapper)
                }
            }
        })
    }

    // An attach/detach is addressed by experiment/configuration id, and the SDK does not
    // know which context key that entity serves — drop every cached config, not just the
    // empty-key one, or configs under named context keys stay stale until process restart.
    // The generation bump also stops in-flight loads from re-caching a pre-attach response.
    fun attachUserToExperiment(experimentId: String, groupId: String, callback: QonversionExperimentAttachCallback) =
        invalidateOnAnyThread {
            remoteConfigService.attachUserToExperiment(experimentId, groupId, callback)
        }

    fun detachUserFromExperiment(experimentId: String, callback: QonversionExperimentAttachCallback) =
        invalidateOnAnyThread {
            remoteConfigService.detachUserFromExperiment(experimentId, callback)
        }

    fun attachUserToRemoteConfiguration(
        remoteConfigurationId: String,
        callback: QonversionRemoteConfigurationAttachCallback
    ) = invalidateOnAnyThread {
        remoteConfigService.attachUserToRemoteConfiguration(remoteConfigurationId, callback)
    }

    fun detachUserFromRemoteConfiguration(
        remoteConfigurationId: String,
        callback: QonversionRemoteConfigurationAttachCallback
    ) = invalidateOnAnyThread {
        remoteConfigService.detachUserFromRemoteConfiguration(remoteConfigurationId, callback)
    }

    // Shared invalidation shape for every seam: the generation is bumped
    // SYNCHRONOUSLY on the caller thread — a load issued right after any
    // invalidation, from any thread, must already see the cache as stale
    // (the atomic gives the happens-before the main-thread hop cannot) —
    // then the cached values are cleared and the action runs on main.
    private fun invalidateOnAnyThread(action: () -> Unit) {
        invalidationGeneration.incrementAndGet()
        postToMainThread {
            loadingStates.values.forEach { it.loadedConfig = null }
            action()
        }
    }

    private fun getRemoteConfigListCallbackWrapper(
        localLoadingStates: UserLoads,
        contextKeys: List<String>?,
        includeEmptyContextKey: Boolean,
        callback: QonversionRemoteConfigListCallback
    ): QonversionRemoteConfigListCallback {
        val request = requestSequence.incrementAndGet()
        val generationAtStart = invalidationGeneration.get()
        val identityFailureAtStart = localLoadingStates.identityFailureGeneration.get()
        return object : QonversionRemoteConfigListCallback {
            override fun onSuccess(remoteConfigList: QRemoteConfigList) {
                if (invalidationGeneration.get() == generationAtStart &&
                    localLoadingStates.identityFailureGeneration.get() == identityFailureAtStart
                ) {
                    remoteConfigList.remoteConfigs.forEach { remoteConfig ->
                        val contextKey = remoteConfig.source.contextKey
                        val loadingState = loadingStateForUser(localLoadingStates, contextKey)
                        loadingState.cache(remoteConfig, generationAtStart, request)
                    }
                }

                callback.onSuccess(remoteConfigList)
            }

            override fun onError(error: QonversionError) {
                if (!error.shouldFireRemoteConfigFallback) {
                    callback.onError(error)
                    return
                }

                val baseRemoteConfigList = fallbackData?.remoteConfigList ?: run {
                    callback.onError(error)
                    return@onError
                }

                val remoteConfigList = if (contextKeys == null) {
                    baseRemoteConfigList.copy()
                } else {
                    val remoteConfigs = baseRemoteConfigList.remoteConfigs.filter { contextKeys.contains(it.source.contextKey) }.toMutableList()
                    if (includeEmptyContextKey) {
                        baseRemoteConfigList.remoteConfigForEmptyContextKey?.let {
                            remoteConfigs.add(it)
                        }
                    }
                    QRemoteConfigList(remoteConfigs.toList())
                }

                // Bundled fallback, not a fresh targeting evaluation — deliver
                // without caching (see the single-key path), so the next call
                // retries the network.
                callback.onSuccess(remoteConfigList)
            }
        }
    }

    // The current map may already contain a different user's GET for this key.
    private fun LoadingState.fireToCallbacks(action: QonversionRemoteConfigCallback.() -> Unit) {
        isInProgress = false
        val snapshot = callbacks.toList()
        callbacks.clear()
        snapshot.forEach { it.action() }
    }

    // Confines every access to the mutable loading/list state to the main thread, which
    // removes the ConcurrentModificationException at its source without locks. Runs the
    // action inline when already on the main thread, preserving the synchronous
    // cached-config fast paths in loadRemoteConfig/loadRemoteConfigList.
    private fun postToMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }
}
