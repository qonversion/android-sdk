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
    private val fallbacksService: QFallbacksService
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
        var retryBaseline: QRemoteConfig? = null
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

    internal class ListRequestData(
        val callback: QonversionRemoteConfigListCallback,
        val contextKeys: List<String>? = null,
        val includeEmptyContextKey: Boolean = false
    )

    lateinit var userStateProvider: UserStateProvider
    // Only the reference crosses threads. Map entries and their callbacks stay on main.
    @Volatile
    private var loadingStates = mutableMapOf<String?, LoadingState>()
    // A read made during an identity transition belongs to the resolved user. It must
    // neither join an old GET nor disappear when onUserUpdate replaces loadingStates.
    private var pendingSingles = mutableMapOf<String?, MutableList<QonversionRemoteConfigCallback>>()
    private val listRequests = mutableListOf<ListRequestData>()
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

    fun handlePendingRequests() = postToMainThread {
        val singles = takePendingSingles()
        singles.forEach { (key, callbacks) -> loadSingleOnMain(key, callbacks) }

        // Snapshot then clear before handling: clearing stops stale requests being
        // re-issued on every launch, and iterating the copy keeps a re-entrant add
        // (when the user is still not stable) from mutating the list mid-iteration.
        val pendingListRequests = listRequests.toList()
        listRequests.clear()
        pendingListRequests.forEach { requestData ->
            requestData.contextKeys?.let {
                loadRemoteConfigList(it, requestData.includeEmptyContextKey, requestData.callback)
            } ?: run {
                loadRemoteConfigList(requestData.callback)
            }
        }
    }

    private fun takePendingSingles(): Map<String?, List<QonversionRemoteConfigCallback>> {
        val pending = pendingSingles
        pendingSingles = mutableMapOf()
        return pending
    }

    fun userChangingRequestFailedWithError(error: QonversionError) = postToMainThread {
        // Only deferred singles were waiting for this transition. Active GETs retain their
        // callbacks and any retry baseline until their own response arrives.
        loadingStates.values.forEach { if (!it.isInProgress) it.retryBaseline = null }
        val pending = takePendingSingles()
        pending.values.forEach { callbacks -> callbacks.forEach { it.onError(error) } }
    }

    // Public cache invalidation seam (DEV-1236 B4): marks every cached config
    // stale so the next load fetches a fresh evaluation. Non-destructive —
    // loading states and pending callbacks survive, and the generation bump
    // stops in-flight loads from re-caching a superseded response.
    fun invalidateRemoteConfigsCache() = invalidateOnAnyThread {}

    fun onUserUpdate() {
        // A main-thread read can run before a posted reset. Publish a new, empty map
        // synchronously, so it cannot join the previous user's in-flight GET.
        loadingStates = mutableMapOf()
        invalidationGeneration.incrementAndGet()
    }

    fun loadRemoteConfig(contextKey: String?, callback: QonversionRemoteConfigCallback?): Unit = postToMainThread {
        loadSingleOnMain(contextKey, listOfNotNull(callback))
    }

    private fun loadSingleOnMain(contextKey: String?, readers: List<QonversionRemoteConfigCallback>) {
        if (!userStateProvider.isUserStable) {
            if (readers.isNotEmpty()) {
                pendingSingles.getOrPut(contextKey) { mutableListOf() }.addAll(readers)
            }
            return
        }

        // Use one map for this admission, including a re-entrant properties flush.
        val states = loadingStates
        val existing = states[contextKey]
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

        val loadingState = existing ?: LoadingState().also { states[contextKey] = it }

        loadingState.callbacks.addAll(readers)
        if (!loadingState.isInProgress) startLoad(contextKey, loadingState)
    }

    private fun startLoad(contextKey: String?, loadingState: LoadingState) {
        loadingState.isInProgress = true
        loadingState.loadedConfig = null
        val generationAtStart = invalidationGeneration.get()

        userPropertiesManager.forceSendProperties(object : QonversionEmptyCallback {
            override fun onComplete() {
                val request = requestSequence.incrementAndGet()
                remoteConfigService.loadRemoteConfig(contextKey, object : QonversionRemoteConfigCallback {
                    override fun onSuccess(remoteConfig: QRemoteConfig) {
                        // A successful (or delivered-as-is) response always
                        // supersedes any baseline stashed by an earlier retry.
                        loadingState.retryBaseline = null
                        val currentGeneration = invalidationGeneration.get()
                        if (currentGeneration == generationAtStart) {
                            loadingState.cache(remoteConfig, generationAtStart, request)
                            loadingState.fireToCallbacks { onSuccess(remoteConfig) }
                            return
                        }

                        // The cache was invalidated while this load was in
                        // flight, so this evaluation is already superseded.
                        // Re-issue the load once per generation so the waiting
                        // callbacks receive a fresh evaluation instead of the
                        // stale one. The state must still be live: a user
                        // switch replaces the map, and an orphaned state must
                        // not fire a request nobody awaits. The waiters are
                        // snapshotted and carried through the retry with the
                        // superseded (but valid) evaluation as a baseline — a
                        // failed retry degrades to the baseline instead of
                        // surfacing an error where the caller previously got
                        // a success. The generation cap is defense-in-depth:
                        // the retry is bounded primarily by the per-key
                        // isInProgress serialisation (one load, hence one
                        // superseded response, per generation).
                        if (loadingStates[contextKey] === loadingState &&
                            loadingState.callbacks.isNotEmpty() &&
                            loadingState.reissuedForGeneration != currentGeneration
                        ) {
                            loadingState.reissuedForGeneration = currentGeneration
                            loadingState.isInProgress = false
                            // The stash makes the never-worse guarantee
                            // uniform: the retry's failure handlers prefer it
                            // over both the error and the bundled fallback,
                            // reaching late joiners queued during the retry.
                            loadingState.retryBaseline = remoteConfig
                            val waiters = loadingState.callbacks.toList()
                            loadingState.callbacks.clear()
                            val baseline = remoteConfig
                            loadRemoteConfig(contextKey, object : QonversionRemoteConfigCallback {
                                override fun onSuccess(remoteConfig: QRemoteConfig) {
                                    waiters.forEach { it.onSuccess(remoteConfig) }
                                }

                                override fun onError(error: QonversionError) {
                                    // Safety net only: with the stash in place
                                    // the retry resolves via onSuccess; this
                                    // branch survives for exotic interleavings.
                                    waiters.forEach { it.onSuccess(baseline) }
                                }
                            })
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

    fun loadRemoteConfigList(
        contextKeys: List<String>,
        includeEmptyContextKey: Boolean,
        callback: QonversionRemoteConfigListCallback
    ) = postToMainThread {
        val allKeys = if (includeEmptyContextKey) contextKeys + EmptyContextKey else contextKeys
        val currentGeneration = invalidationGeneration.get()
        val states = loadingStates
        val cachedConfigs = allKeys.map { key ->
            states[key]?.takeIf { it.generation == currentGeneration }?.loadedConfig
        }
        if (cachedConfigs.all { it != null }) {
            // Same as the single-key cache hit: flush pending properties so a
            // hit does not swallow them. Gated on stability (parity with iOS)
            // so the flush cannot POST mid-identify to a switching uid.
            if (userStateProvider.isUserStable) {
                userPropertiesManager.forceSendProperties()
            }
            callback.onSuccess(QRemoteConfigList(cachedConfigs.filterNotNull()))
            return@postToMainThread
        }

        if (!userStateProvider.isUserStable) {
            listRequests.add(ListRequestData(callback, contextKeys, includeEmptyContextKey))
            return@postToMainThread
        }

        userPropertiesManager.forceSendProperties(object : QonversionEmptyCallback {
            override fun onComplete() {
                remoteConfigService.loadRemoteConfigs(
                    contextKeys,
                    includeEmptyContextKey,
                    getRemoteConfigListCallbackWrapper(contextKeys, includeEmptyContextKey, callback),
                )
            }
        })
    }

    fun loadRemoteConfigList(callback: QonversionRemoteConfigListCallback) = postToMainThread {
        if (!userStateProvider.isUserStable) {
            listRequests.add(ListRequestData(callback))
            return@postToMainThread
        }

        userPropertiesManager.forceSendProperties(object : QonversionEmptyCallback {
            override fun onComplete() {
                remoteConfigService.loadRemoteConfigs(getRemoteConfigListCallbackWrapper(null, true, callback))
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
        contextKeys: List<String>?,
        includeEmptyContextKey: Boolean,
        callback: QonversionRemoteConfigListCallback
    ): QonversionRemoteConfigListCallback {
        // Remembering loading states for the case of user change -
        // if it happens, we won't store remote configs for different user.
        val localLoadingStates = loadingStates
        val request = requestSequence.incrementAndGet()
        val generationAtStart = invalidationGeneration.get()
        return object : QonversionRemoteConfigListCallback {
            override fun onSuccess(remoteConfigList: QRemoteConfigList) {
                if (invalidationGeneration.get() == generationAtStart) {
                    remoteConfigList.remoteConfigs.forEach { remoteConfig ->
                        val contextKey = remoteConfig.source.contextKey
                        val loadingState = localLoadingStates[contextKey] ?: LoadingState()
                        loadingState.cache(remoteConfig, generationAtStart, request)
                        localLoadingStates[contextKey] = loadingState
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
