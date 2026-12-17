package com.interstellar.proxy.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.interstellar.proxy.constant.Action
import com.interstellar.proxy.constant.Alert
import com.interstellar.proxy.constant.Status
import com.interstellar.proxy.data.ActiveConfigApply
import com.interstellar.proxy.data.ActiveConfigRecovery
import com.interstellar.proxy.data.ConfigStore
import com.interstellar.proxy.data.CoreRuntime
import com.interstellar.proxy.data.ProviderRefresh
import com.interstellar.proxy.data.ProviderRefreshSummary
import com.interstellar.proxy.data.ReloadRequest
import com.interstellar.proxy.data.SelectOutboundReadBack
import com.interstellar.proxy.data.Settings
import com.interstellar.proxy.data.StartupRecovery
import com.interstellar.proxy.data.SubscriptionRepository
import com.interstellar.proxy.data.SubscriptionUpdateCoordinator
import com.interstellar.proxy.data.SubscriptionUpdateCoordinator.ActiveConfigAction
import com.interstellar.proxy.data.SubscriptionUpdateCoordinator.UpdateReport
import com.interstellar.proxy.data.config.MinimalConfigBuilder
import com.interstellar.proxy.data.config.ProbeLane
import com.interstellar.proxy.data.config.parseStaticGroups
import com.interstellar.proxy.data.model.RoutingMode
import com.interstellar.proxy.data.net.SubscriptionFetcher
import com.interstellar.proxy.data.subscription.SubscriptionParser
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.formatBytes
import com.interstellar.proxy.core.CoreGroup
import com.interstellar.proxy.core.CoreGroupItem
import com.interstellar.proxy.core.UnifiedDelay
import com.interstellar.proxy.core.UrlTestResult
import com.interstellar.proxy.core.urlTestResultsUpdate
import com.interstellar.proxy.utils.CommandClient
import com.interstellar.proxy.utils.CommandTarget
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

data class SpeedState(
    val uplinkPerSecond: Long = 0,
    val downlinkPerSecond: Long = 0,
    val uplinkTotal: Long = 0,
    val downlinkTotal: Long = 0,
    /**
     * Whether the kernel actually has a traffic manager for the running config.
     *
     * For a libbox client this is true in practice: the manager is created when
     * `needClashAPI || needAPIService || options.PlatformLogWriter != nil`, and
     * libbox always satisfies the last branch (daemon/instance.go sets
     * `PlatformLogWriter: s` in StartedService.newInstance, config-independently).
     *
     * The flag is still carried and honoured rather than assumed, because the core
     * is the authority: if it ever reports that it has no statistics, rendering
     * `0 kB/s` would claim a measurement that never happened. "Not measured" and
     * "measured zero" are different statements.
     */
    val trafficAvailable: Boolean = false,
)

/**
 * How byte counters should present themselves.
 *
 * Pure so all three states can be unit-tested without a kernel. [Unavailable] is
 * kept distinct from a zero reading on purpose: rendering `0 kB/s` for a config
 * that has no traffic manager at all would claim a measurement that never
 * happened.
 */
enum class TrafficDisplay { Idle, Unavailable, Live }

/** [running] is the core status; [trafficAvailable] is StatusMessage.trafficAvailable. */
fun trafficDisplay(running: Boolean, trafficAvailable: Boolean): TrafficDisplay = when {
    !running -> TrafficDisplay.Idle
    trafficAvailable -> TrafficDisplay.Live
    else -> TrafficDisplay.Unavailable
}

/**
 * Byte counter for the UI: never disguises "no statistics" as a measured zero.
 *
 * [format] is injectable so this policy is unit-testable without libbox (the real
 * formatter is a native call).
 */
fun bytesOrUnknown(
    value: Long,
    trafficAvailable: Boolean,
    format: (Long) -> String = { formatBytes(it) },
): String = if (trafficAvailable) format(value) else "—"

/**
 * Kernel runtime footprint, taken verbatim from the existing Status stream.
 *
 * Definitions, verified against the pinned core rather than assumed
 * (`daemon/started_service.go` `readStatus`):
 *
 *  - `memory` = `memory.Total()`. On Android that is `common/memory`'s
 *    `totalNative()`, which reads **`/proc/self/statm`** and returns the resident
 *    field × page size. It is therefore the **resident set size of this whole
 *    process** — libbox is linked in-process, so that includes the Kotlin/Java heap
 *    and every native allocation, not just Go's. It is **RSS, not PSS**: shared
 *    pages count in full, so it does not sum across processes and is not
 *    comparable to `dumpsys meminfo`'s TOTAL PSS.
 *  - `goroutines` = `runtime.NumGoroutine()` inside sing-box — Go goroutines, NOT a
 *    Kotlin coroutine count.
 *
 * Both arrive on the StatusMessage we already subscribe to, so the home page needs
 * no extra command client, no polling and no /proc reading of its own.
 *
 * One sample is a snapshot, not a trend: it must not be quoted as evidence of a
 * leak, of a fix, or as a memory budget.
 */
data class RuntimeState(
    val memoryBytes: Long = 0,
    val goroutines: Int = 0,
)

/**
 * Resolve which group a manual url-test should target.
 *
 * urltest groups (auto) are testable directly, so the requested tag
 * is honoured. The main entry is a *selector* whose members mix group and node
 * tags; the kernel's per-item pass skips those ("大量未测"), so a selector (or an
 * unknown/blank tag) falls back to [MinimalConfigBuilder.AUTO_TAG], whose members are
 * every node. Pure so the mapping is unit-testable without a ViewModel.
 *
 * `auto` is a name the APP's own generated config gives its urltest group. A user-supplied
 * raw config has no such outbound, and falling back to it unconditionally sent
 * `URLTest("auto")` at a config that does not define it:
 *
 *     Test failed: url test: rpc error: code = NotFound desc = outbound not found: auto
 *
 * which is why the latency test could never run on a raw config - the group the user was
 * looking at was fully populated, and every run tested nothing at all. So `auto` is used
 * only when the running config actually has it; otherwise the group the user asked for is
 * tested directly.
 */
internal fun resolveUrlTestTarget(groupTag: String, groups: List<CoreGroup>): String {
    val auto = groups.find { it.tag == MinimalConfigBuilder.AUTO_TAG }
    val live = groups.find { it.tag == groupTag && groupTag.isNotBlank() }

    // Unknown or blank: the config's own `auto` when it exists, else whatever group this
    // config does offer, rather than a name nothing defines.
    if (live == null) {
        return auto?.tag ?: groups.firstOrNull()?.tag ?: MinimalConfigBuilder.AUTO_TAG
    }
    // A urltest group is testable under its own tag.
    if (live.type.equals("urltest", ignoreCase = true)) return live.tag
    // A selector: `auto` (every node) is the better target when this config has one,
    // because the kernel skips members that are themselves groups...
    if (auto != null) return auto.tag
    // ...and when it does not, the selector itself is what the user is looking at.
    return live.tag
}

/**
 * The node tags a batch url-test submits, from the members of the group it targets.
 *
 * This is the single `eligibleNodes` source: the progress denominator, the completion condition
 * and the result summary all resolve from it, so they cannot disagree. Two independent
 * derivations are what let a run report "0 nodes · 0 ok · 0 failed" beside five real latencies
 * while also never reaching completion.
 *
 * A member that is itself a group (`selector` / `urltest`) is not an endpoint, and the kernel's
 * per-item pass skips it - so counting it would put a node in the denominator that can never
 * report. `direct` and `block` are deliberately NOT excluded: they are endpoints the kernel does
 * measure, and dropping them here would make N disagree with what was actually submitted, which
 * is the one thing this number must not do.
 *
 * Pure, so the counting rules are unit-testable without a core or a device.
 */
internal fun eligibleUrlTestTags(items: List<CoreGroupItem>): List<String> =
    items
        .filterNot { it.type.equals("selector", ignoreCase = true) }
        .filterNot { it.type.equals("urltest", ignoreCase = true) }
        .map { it.tag }
        .filter { it.isNotBlank() }
        .distinct()

/**
 * Transient feedback pill (subscription updates etc.).
 *
 * [secondary] carries the second half of a two-result operation (the config result and the
 * provider result of one update) so the two arrive in ONE pill. Two `showToast` calls in a row
 * used to race: the second replaced the first before it could be read, which is how a refused
 * config body disappeared behind the provider summary.
 */
data class UiToast(val text: String, val kind: Kind, val secondary: String? = null) {
    enum class Kind { Success, Error }
}

/**
 * Decide whether the node the user last picked still has to be pushed to a running core.
 *
 * A pick made while the VPN is **stopped** is only honoured immediately for a *generated*
 * config: `SubscriptionRepository` bakes it into the selector's `default` when it rewrites
 * the JSON. A **raw** config is passed through untouched (that is the documented contract
 * for a user-supplied sing-box config), so nothing carries the pick into the core. The
 * nodes page meanwhile shows `Settings.selectedOutboundTag` as the selection - so the UI
 * claimed a choice the core had never been told about, and after a restart the core ran
 * the config's own `default` while the page pointed at a different node.
 *
 * The restore is deliberately conservative; every one of these returns null, which leaves
 * the config's `default` in force rather than guessing:
 *
 *  - no group is known for the stored tag (an older value, or a pick from another config);
 *  - the group is gone from the live config;
 *  - the group is a `urltest` - those choose their own member, a manual pick is meaningless;
 *  - the item is not a member of that group any more (a stale tag must never be pushed);
 *  - the group is already on that item, so there is nothing to restore.
 *
 * Pure, so the decision is unit-testable without a device or a core.
 *
 * @return the `group to item` to select, or null when nothing is owed.
 */
internal fun pendingSelectionRestore(
    storedGroup: String,
    storedItem: String,
    groups: List<CoreGroup>,
): Pair<String, String>? {
    if (storedGroup.isBlank() || storedItem.isBlank()) return null
    val group = groups.find { it.tag == storedGroup } ?: return null
    if (!group.type.equals("selector", ignoreCase = true)) return null
    if (group.items.none { it.tag == storedItem }) return null
    if (group.selected == storedItem) return null
    return group.tag to storedItem
}

/**
 * Whether a refreshed static structure invalidates the live group snapshot.
 *
 * The node page merges provider-published members from the live snapshot into the file's
 * structure. A snapshot belongs to the config the core was serving when it was produced, so it
 * may only feed the structure of the same revision:
 *
 *  - an unchanged revision (a refresh of another subscription, or a byte-identical write) leaves
 *    the snapshot valid;
 *  - a core already serving the new revision means the snapshot may be the new instance's (a
 *    refresh can run after the reload it belongs to), so it is kept;
 *  - a core still serving the old revision - or no core at all - means the snapshot describes the
 *    PREVIOUS profile. Keeping it would append that profile's provider nodes to a same-tagged
 *    group of the new one, so it must be dropped and repopulated by the reload's own push.
 */
internal fun dropLiveGroupsOnRefresh(
    previousRevision: Long,
    newRevision: Long,
    appliedRevision: Long,
): Boolean = newRevision != previousRevision && appliedRevision != newRevision

/**
 * App-wide state holder: box status via the local command socket,
 * subscriptions, and start/stop orchestration.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    /** Localized string following the CURRENT language (live, no restart needed). */
    private fun str(@androidx.annotation.StringRes id: Int): String =
        com.interstellar.proxy.ktx.AppLanguage.getString(getApplication(), id)

    private fun str(@androidx.annotation.StringRes id: Int, vararg formatArgs: Any): String =
        com.interstellar.proxy.ktx.AppLanguage.getString(getApplication(), id, *formatArgs)

    private val _status = MutableStateFlow(Status.Stopped)
    val status: StateFlow<Status> = _status

    private val _connectedAt = MutableStateFlow(0L)
    val connectedAt: StateFlow<Long> = _connectedAt

    private val _speed = MutableStateFlow(SpeedState())
    val speed: StateFlow<SpeedState> = _speed

    private val _runtime = MutableStateFlow(RuntimeState())
    val runtime: StateFlow<RuntimeState> = _runtime

    /** Per-second (down, up) samples for the live chart, newest last. */
    private val _history = MutableStateFlow<List<Pair<Long, Long>>>(emptyList())
    val history: StateFlow<List<Pair<Long, Long>>> = _history

    private val _groups = MutableStateFlow<List<CoreGroup>>(emptyList())
    val groups: StateFlow<List<CoreGroup>> = _groups

    /**
     * Groups parsed from the on-disk active config — what the page shows while
     * the core is stopped (live groups only exist once it runs).
     */
    private val _staticGroups = MutableStateFlow<List<CoreGroup>>(emptyList())
    val staticGroups: StateFlow<List<CoreGroup>> = _staticGroups

    /*
     * Refresh bookkeeping for [_staticGroups].
     *
     * These MUST stay ABOVE the `init` block below: Kotlin initializes properties and init blocks
     * in source order, and that init block calls [refreshStaticGroups] synchronously. A field
     * declared after it is still null when the call runs, so reading it throws
     * NullPointerException during ViewModel construction - the app closes on launch. This is
     * exactly what shipped in 0.1.50; [AppViewModelInitOrderTest] pins the order.
     */
    /** The active-config revision [_staticGroups] was built from; -1 before the first read. */
    @Volatile
    private var staticGroupsRevision = -1L

    /** Serialises overlapping refreshes: an older read must not overwrite a newer one. */
    private val staticGroupsRefresh = AtomicLong(0)

    /** App-proxy scope as the UI sees it (drives the dashboard status row). */
    data class ProxyScope(val whitelist: Boolean, val count: Int) {
        /** Per-app routing armed at all (label text is decided by the caller's locale). */
        val on: Boolean
            get() = com.interstellar.proxy.data.Settings.perAppProxyEnabled
    }

    private val _proxyScope = MutableStateFlow(readProxyScope())
    val proxyScope: StateFlow<ProxyScope> = _proxyScope

    private fun readProxyScope() = ProxyScope(
        whitelist = Settings.perAppProxyMode == Settings.PER_APP_PROXY_INCLUDE,
        count = Settings.perAppProxyList.size,
    )

    /**
     * tag -> the complete latest url-test result pushed by the outbounds stream.
     *
     * The pair is the unit: [UrlTestResult] is built from one snapshot entry, so a delay can
     * never be read beside another result's completion time. A member with no result is absent
     * (never zero), which is what keeps "never tested" distinct from "tested, failed".
     *
     * Bounded by construction: every kernel push carries the whole outbound list, and
     * [updateOutbounds] REPLACES this map with that snapshot instead of merging into it. A tag
     * that left the snapshot (removed node, shorter config) therefore leaves the map in the same
     * frame it leaves the kernel, and a new core instance starts from the results THAT instance
     * publishes (a fresh instance has none, so the map is empty until it measures again). Config
     * switches and subscription removals, which do not necessarily produce an outbounds push,
     * clear it explicitly.
     */
    private val _urlTestResults = MutableStateFlow<Map<String, UrlTestResult>>(emptyMap())
    val urlTestResults: StateFlow<Map<String, UrlTestResult>> = _urlTestResults

    /**
     * True while a manual url-test RPC is in flight - nothing more.
     *
     * Mirrors the official client, whose `GroupsViewModel.urlTestGroup` adds the tag to
     * `testingGroups`, awaits the CommandClient call, and removes it in `finally`. No polling, no
     * timestamp gate, no settle wait: the call IS the lifecycle.
     *
     * In the pinned core `StartedService.URLTest` schedules its round with `go ...` and returns
     * immediately, so this window is short by design. The results keep arriving afterwards on the
     * outbounds stream, and those are what the user actually reads off the page.
     */
    private val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing

    /**
     * Batch progress (done, total) - DISPLAY ONLY.
     *
     * It must not decide whether a run is over: not `_testing`, not the mutex, not the epoch.
     * Its lifetime is a display concern (it ends once the run's results have all arrived, or when
     * the user dismisses the banner). That is the "downgrade done >= total from a lifecycle
     * condition to pure UI information" this refactor exists for.
     *
     * Null means "show no numbers": when the target's size cannot be established the page says
     * 测速中… rather than inventing a denominator, because a wrong 47/52 is worse than no count.
     */
    private val _testProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val testProgress: StateFlow<Pair<Int, Int>?> = _testProgress

    /**
     * Nodes of the batch run currently in flight, or of the run that just finished.
     *
     * Published so the result summary counts over the very set the run submitted instead of
     * deriving its own. Two independent derivations are how the summary came to report
     * "0 nodes · 0 ok · 0 failed" beside five real latencies.
     */
    private val _testTags = MutableStateFlow<List<String>>(emptyList())
    val testTags: StateFlow<List<String>> = _testTags

    /**
     * This run's outcomes: tag -> COMPLETE result, for the nodes that actually reported during
     * it.
     *
     * Deliberately NOT the global `urlTestResults` map. That map accumulates across runs, so
     * after a run where every node timed out it still holds the previous run's successes - and
     * the summary then reported "5 nodes · 5 ok · 0 failed" for a run in which nothing succeeded.
     * A node missing from here has not returned a terminal state in THIS run; the summary counts
     * it as pending, never as failed, and a reported failure is a real terminal outcome with its
     * own time.
     */
    private val _testResult = MutableStateFlow<Map<String, UrlTestResult>>(emptyMap())
    val testResult: StateFlow<Map<String, UrlTestResult>> = _testResult

    /**
     * Epoch seconds when the current run started (0 = no run to attribute results to).
     *
     * A DISPLAY / ATTRIBUTION FILTER only: it decides which streamed results belong to this run,
     * so the progress numbers and the summary describe this run rather than a previous one. The
     * kernel's completion time is stored in epoch seconds too, so a result completed in the same
     * second as the request is accepted rather than dropped.
     *
     * It deliberately gates nothing by itself. It used to be polled by a settle loop
     * ("while testStartEpoch > 0") to decide the client was finished, which is the client-side
     * lifecycle this refactor removes - the online core had long since returned.
     */
    @Volatile private var testStartEpoch = 0L

    /**
     * The ONE source of truth for a batch run: the node tags actually submitted to it.
     *
     * Both the progress denominator and the completion condition read this set, so they cannot
     * disagree. It previously did not exist and each side guessed separately - the denominator
     * from the `proxy` group (absent in a raw config), else the size of the delays map, else the
     * subscription pool; the numerator from stamps across the WHOLE outbounds snapshot, `direct`,
     * `block`, selectors and hidden nodes included. A numerator and a denominator drawn from
     * different sets can never meet, so a run sat at "测速中" until its 25 s cap every time and
     * the bar never reached N/N.
     */
    @Volatile private var testRunTags: Set<String> = emptySet()

    /** Wall clock at run start, for the per-node and total durations in the log. */
    @Volatile private var testRunStartedAtMs = 0L

    /** Nodes whose end time has already been logged, so each is reported exactly once. */
    private val testRunReported = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Serializes kernel url-test requests, and does nothing else.
     *
     * Its only job is to stop a manual test and a smart-mode test from overlapping. It must not
     * carry a completion judgement, a progress judgement, a timestamp lifetime or a timeout
     * lifetime - a lock that also encodes "the test is over" is how one run's stream could settle
     * another run's wait.
     */
    private val kernelUrlTestMutex = kotlinx.coroutines.sync.Mutex()

    /** Serialises the compound read-modify-write of the result map by app-side lane probes. */
    private val unifiedResultLock = Mutex()

    private val _subscriptions =
        MutableStateFlow(SubscriptionRepository.subscriptions.toList())
    val subscriptions: StateFlow<List<SubscriptionRepository.Subscription>> = _subscriptions

    private val _activeSubscriptionId =
        MutableStateFlow(SubscriptionRepository.activeSubscriptionId)
    val activeSubscriptionId: StateFlow<String> = _activeSubscriptionId

    /** Mix: node pool = union of the checked subscriptions. */
    private val _mixEnabled = MutableStateFlow(Settings.mixEnabled)
    val mixEnabled: StateFlow<Boolean> = _mixEnabled

    private val _mixSubscriptionIds = MutableStateFlow(Settings.mixSubscriptionIds)
    val mixSubscriptionIds: StateFlow<Set<String>> = _mixSubscriptionIds

    private val _selectedOutboundTag = MutableStateFlow(Settings.selectedOutboundTag)
    val selectedOutboundTag: StateFlow<String> = _selectedOutboundTag

    /**
     * Routing mode (Rule / Global / Direct) as the *user's intent*.
     *
     * A separate axis from [selectedOutboundTag]: that one picks *which* outbound the selector
     * points at, this one decides whether the route rules run at all.
     *
     * This is a PRESET, not the running state. When the core is up the authoritative mode comes
     * from the kernel ([kernelRoutingMode]); Settings only has to answer "what should be
     * selected while there is no core to ask?", and it is written on every user change so that
     * answer survives a restart. Nothing else derives a routing decision from it.
     */
    private val _presetRoutingMode =
        MutableStateFlow(RoutingMode.fromWire(Settings.routingMode) ?: RoutingMode.DEFAULT)

    /**
     * The routing mode the kernel is actually on, or null while it has not said.
     *
     * Null is a real state, not "Rule": it means no core is attached or none has reported yet.
     * Collapsing it to Rule is what would make the dashboard claim a mode nobody confirmed.
     */
    private val _kernelRoutingMode = MutableStateFlow<RoutingMode?>(null)

    /**
     * Modes the control may offer. Until the kernel reports, every mode stays selectable: the
     * preset has to be choosable with the VPN off, and an unreported list is not evidence that
     * a mode is unsupported.
     */
    private val _availableRoutingModes = MutableStateFlow(RoutingMode.entries.toList())
    val availableRoutingModes: StateFlow<List<RoutingMode>> = _availableRoutingModes

    private val _activeRoutingMode = MutableStateFlow(_presetRoutingMode.value)

    /**
     * The mode the UI shows: what the kernel reports when it has reported, otherwise the preset.
     */
    val activeRoutingMode: StateFlow<RoutingMode> = _activeRoutingMode

    /** Nodes page layout: grid (default) or list; persisted. */
    private val _nodesGridView = MutableStateFlow(Settings.nodesGridView)
    val nodesGridView: StateFlow<Boolean> = _nodesGridView

    fun setNodesGridView(value: Boolean) {
        if (value == _nodesGridView.value) return
        Settings.nodesGridView = value
        _nodesGridView.value = value
    }

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** True while a subscription URL/text import is in flight (dialog spinner). */
    private val _addingSub = MutableStateFlow(false)
    val addingSub: StateFlow<Boolean> = _addingSub

    private var addSubJob: kotlinx.coroutines.Job? = null

    /** Last import failure, surfaced INSIDE the add dialog (modal covers page toasts). */
    private val _addSubError = MutableStateFlow<String?>(null)
    val addSubError: StateFlow<String?> = _addSubError

    /** Abort an in-flight subscription import (dialog 取消). */
    fun cancelAddSubscription() {
        addSubJob?.cancel()
        addSubJob = null
        _addingSub.value = false
        _addSubError.value = null
        _message.value = str(com.interstellar.proxy.R.string.vm_import_cancelled)
    }

    /** Drops the last import failure, so a reopened add dialog starts clean. */
    fun clearAddSubError() {
        _addSubError.value = null
    }

    /** True while any subscription refresh triggered by pull-to-refresh runs. */
    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    private val _toast = MutableStateFlow<UiToast?>(null)
    val toast: StateFlow<UiToast?> = _toast

    private var toastClearJob: Job? = null

    fun showToast(text: String, kind: UiToast.Kind) {
        _toast.value = UiToast(text, kind)
        toastClearJob?.cancel()
        toastClearJob = viewModelScope.launch {
            delay(2800)
            _toast.value = null
        }
    }

    /**
     * One operation, two results, one pill.
     *
     * The config half is the primary line because it decides what the core is running; the provider
     * half follows as the secondary line. The pill is an error as soon as either half failed - a
     * refused config must not look green because the provider refresh happened to succeed.
     */
    fun showUpdateToast(primary: Pair<String, UiToast.Kind>?, secondary: Pair<String, UiToast.Kind>?) {
        if (primary == null && secondary == null) return
        val first = primary ?: secondary!!
        val second = if (primary == null) null else secondary
        _toast.value = UiToast(
            text = first.first,
            kind = if (first.second == UiToast.Kind.Error || second?.second == UiToast.Kind.Error) {
                UiToast.Kind.Error
            } else {
                UiToast.Kind.Success
            },
            secondary = second?.first,
        )
        toastClearJob?.cancel()
        toastClearJob = viewModelScope.launch {
            delay(3600)
            _toast.value = null
        }
    }

    /**
     * Subscriptions with an update in flight, so a double tap coalesces into one request.
     *
     * The set is the whole concurrency contract for one subscription: the second tap is ignored
     * (not queued, not sent) while the first fetch is running. Two operations that target the same
     * ACTIVE pool from different entry points (single vs. update-all) are not serialised here -
     * they are separated by the instance snapshot each one carries, so only the one that still owns
     * the instance at its boundary may act on the Box.
     */
    private val updatesInFlight: MutableSet<String> =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun beginUpdate(id: String): Boolean = updatesInFlight.add(id)

    private fun endUpdate(id: String) {
        updatesInFlight.remove(id)
    }


    private var pollJob: Job? = null
    private var startingWatchdog: Job? = null
    private var stoppedReceiver: BroadcastReceiver? = null
    private var autoTested = false
    @Volatile private var probing = false
    private var startupRecoveryGeneration = 0L
    @Volatile private var startupRecoveryAttempted = false

    /**
     * When the UI's command-socket client should be on, and whether its failure may drive UI
     * status. The rules live in that class so they are provable in a plain JVM test; the side
     * effects stay here. See [UiClientLifetime] for why backgrounding must not be allowed to
     * look like a socket drop.
     */
    private val uiLifetime = UiClientLifetime()

    /** Set by onConnected while probing: the headless command socket is up. */
    @Volatile private var probeSocketUp = false

    private companion object {
        const val GROUP_TAG = "proxy"
        const val STARTING_TIMEOUT_MS = 15_000L
        const val SOCKET_DROP_TIMEOUT_MS = 400L

        /**
         * The kernel's active-probe budget (`constant.TCPTimeout` in the pinned core).
         *
         * Used only to derive a safety bound for the headless completion wait; it is never used
         * to decide that a round finished.
         */
        const val KERNEL_PROBE_TIMEOUT_MS = 15_000L

        /** The kernel's per-round probe concurrency (`constant.URLTestConcurrencyLimit`). */
        const val KERNEL_URL_TEST_CONCURRENCY = 10

        /** One budget for the two requests of a lane probe (matches the REST delay API's 5s). */
        const val PROBE_TIMEOUT_MS = 5_000L

        /** App-side lane probes in flight at once — bounded like the TCP ping waves. */
        const val PROBE_LANE_CONCURRENCY = 12
    }

    private val commandClient = CommandClient(
        viewModelScope,
        listOf(
            CommandClient.ConnectionType.Status,
            CommandClient.ConnectionType.Groups,
            // delay updates stream through outbounds, not the groups snapshot
            CommandClient.ConnectionType.Outbounds,
            // The kernel's routing mode IS state the UI must not re-derive. Subscribing here
            // turns the previously dead ClashMode plumbing into the single read path: the mode
            // list says which routing modes the ACTIVE config can honour, and updateClashMode
            // says which one the kernel is actually on. Both are pushed, so the app never has to
            // guess or poll - and a mode it cannot apply stops looking applied.
            CommandClient.ConnectionType.ClashMode,
        ),
        object : CommandClient.Handler {
            override fun onConnected() {
                if (probing) {
                    // headless probe: don't promote the UI to connected, just
                    // flag that the command socket is reachable
                    probeSocketUp = true
                    return
                }
                // App relaunch while the core is already up.
                if (_status.value == Status.Stopped) {
                    markStarted()
                }
            }

            override fun onDisconnected() {
                // An intentional suspend fires this callback too - CommandClient.disconnect()
                // notifies handlers on the deliberate path, un-gated, because it IS deliberate.
                // Treating it as a socket drop is what would kill the tunnel 400 ms after the
                // user pressed Home, so the deliberate case must be excluded here rather than
                // papered over at the call site.
                autoTested = false
                if (uiLifetime.mayReportSocketLoss(probing)) applySocketDrop()
            }

            override fun onConnectionError(kind: CommandClient.ConnectionErrorKind, message: String) {
                if (uiLifetime.mayReportSocketLoss(probing)) applySocketDrop()
            }

            /**
             * The kernel's mode list plus the mode it restored: sent once per attach.
             *
             * This is the only capability statement the app has, and it is authoritative because
             * the kernel derives it from the ACTIVE config (`clashmode.CalculateModeList` scans
             * the route and DNS rules for `clash_mode` values). A generated config declares
             * Direct and Global, so all three modes appear; a raw config that declares none
             * yields `["Rule"]` - and that is exactly the case the UI must not pretend
             * otherwise about, because `SetClashMode` is a silent no-op for a mode that is not
             * in the list.
             *
             * `unknown` and `only Rule` are therefore kept distinguishable: an empty list means
             * the kernel did not report (a raw config with no mode rules still reports `Rule`),
             * so nothing is disabled on a list we never received.
             */
            override fun initializeClashMode(modeList: List<String>, currentMode: String) {
                if (probing) return
                onKernelModeList(modeList)
                onKernelMode(currentMode, alignPreset = true)
            }

            /** The kernel changed its mode - by our command, or by anything else. */
            override fun updateClashMode(newMode: String) {
                if (probing) return
                onKernelMode(newMode, alignPreset = false)
            }

            override fun updateStatus(status: StatusMessage) {                if (probing) return
                // Status ticks only after the tun is actually running — this is
                // what promotes Starting → Started, so a socket bounce during
                // boot cannot flash Stopped.
                if (_status.value == Status.Starting) {
                    markStarted()
                }
                _speed.value = SpeedState(
                    uplinkPerSecond = status.uplink,
                    downlinkPerSecond = status.downlink,
                    uplinkTotal = status.uplinkTotal,
                    downlinkTotal = status.downlinkTotal,
                    // A kernel without the traffic manager reports 0 here AND sets
                    // this false — the two must be carried together or the UI cannot
                    // tell "idle" from "not measured".
                    trafficAvailable = status.trafficAvailable,
                )
                _runtime.value = RuntimeState(
                    memoryBytes = status.memory,
                    goroutines = status.goroutines,
                )
                val sample = status.downlink to status.uplink
                _history.value = (_history.value + sample).takeLast(60)
            }

            override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
                _groups.value = newGroups.map(::convertGroup)
                restorePendingSelection()
            }

            override fun updateOutbounds(outbounds: List<io.nekohasekai.libbox.OutboundGroupItem>) {
                // ONE full snapshot -> ONE complete result map. Each pair is copied out of the
                // same entry, and a non-empty map REPLACES the previous one, so no delay can be
                // read beside another result's time and a tag that is gone from the snapshot
                // cannot keep a dead core's value.
                val update = urlTestResultsUpdate(
                    outbounds.map { CoreGroupItem(it.tag, it.type, it.urlTestDelay, it.urlTestTime) },
                )
                if (update == null) {
                    // The stream's "service not started" frame (zero-length list). Keeping the
                    // last results is what lets an offline test's timeout/delay survive the stop
                    // of its temporary core; a running config always lists at least one outbound,
                    // so this is not a measurement of a live instance.
                    return
                }
                _urlTestResults.value = update
                // Progress and summary are measured over the SAME set the run submitted. Nothing
                // here reads outbounds.size: that snapshot also carries `direct`, `block`,
                // selectors and nodes no run ever submits, none of which can report a result.
                //
                // Nothing here touches `_testing` either: this stream cannot know whether the RPC
                // is still in flight. A member's terminal state - a FAILURE now included, because
                // it carries a completion time - is what ends that member's pending progress; the
                // RPC's own finally owns the run's testing state.
                publishTestRunResults(update)
            }

        },
    )

    /** libbox group snapshot → neutral CoreGroup. */
    private fun convertGroup(group: OutboundGroup): CoreGroup {
        val items = group.items.map { item ->
            CoreGroupItem(item.tag, item.type, item.urlTestDelay, item.urlTestTime)
        }
        return CoreGroup(
            tag = group.tag,
            type = group.type,
            selected = group.selected.takeIf { it.isNotBlank() },
            items = items,
        )
    }

    init {
        // the nodes page shows these until the core runs and live groups arrive
        refreshStaticGroups()
    }

    /**
     * The UI's subscription to the app foreground fact.
     *
     * Registered with `PlatformFacts`, which is the single writer of that fact, rather than derived
     * here from a Compose lifecycle effect. Deriving it here would be a second writer of one fact,
     * and it would get a specific case wrong: a configuration change - a theme switch, a UI-mode
     * change, a display-size or font-scale change - stops and restarts the Activity, so a Compose
     * ON_STOP/ON_START pair would suspend and resume the UI client, and re-create the composition,
     * for a transition in which the app never left the foreground. The tracker behind `PlatformFacts`
     * is the component that knows the difference
     * (`ActivityForegroundTracker.onActivityStopped(isChangingConfigurations)`), so the edge is taken
     * from there.
     *
     * The canonical value is delivered immediately on subscribe, so a cold start and a re-subscribe
     * both converge without guessing, and the guard in `UiClientLifetime` is what stops that
     * immediate delivery from being read as a transition.
     */
    private val foregroundListener: (Boolean) -> Unit = { foreground ->
        if (foreground) resumeUiClient() else suspendUiClient()
    }

    /**
     * Idempotent. connect() is re-entered on every resume, and the registry has no de-duplication,
     * so an unconditional subscribe added a copy per resume while disconnect() removes only one -
     * leaving stale copies that both outlive their ViewModel and let a foreground edge run connect()'s
     * side effects on a dead instance (registering a SERVICE_STOPPED receiver that is never
     * unregistered). The flag makes subscribe/unsubscribe a balanced pair.
     */
    private var foregroundSubscribed = false

    private fun subscribeForeground() {
        if (foregroundSubscribed) return
        foregroundSubscribed = true
        com.interstellar.proxy.bg.PlatformFacts.addForegroundListener(foregroundListener)
    }

    private fun unsubscribeForeground() {
        if (!foregroundSubscribed) return
        foregroundSubscribed = false
        com.interstellar.proxy.bg.PlatformFacts.removeForegroundListener(foregroundListener)
    }

    fun connect() {
        uiLifetime.onClientConnected()
        subscribeForeground()
        // THE GATE. Everything below is decided by the canonical lifetime verdict, read AFTER the
        // subscription, because `subscribeForeground()` replays the canonical foreground value
        // synchronously: a `false` replay calls `suspendUiClient()`, which marks the lifetime
        // suspended and disconnects the client before `connect()` has even returned.
        //
        // Without this gate the replay was undone immediately. The sequence was:
        //
        //   connect() -> subscribeForeground() -> addForegroundListener()
        //     -> canonical replay false -> suspendUiClient() -> lifetime = suspended, client off
        //   -> back in connect() -> commandClient.connect()   <-- unconditionally
        //
        // so the canonical state said "the app is in the background and must not have a UI client"
        // and `connect()` built one anyway. The poll's own `mayReconnect()` gate did not save it
        // either: the poll is the *second* path, and the first one had already connected.
        //
        // Note what this is NOT. Moving `commandClient.connect()` above `subscribeForeground()`
        // would only narrow the window; it does not answer the question, and the replay would then
        // suspend a client that had just been created. The verdict decides, not the ordering.
        val wantsClient = uiLifetime.wantsClient()
        if (wantsClient) {
            // Establish the client HERE, not only from the poll below.
            //
            // The poll only fires when the status is Starting or Stopped, so on a resume with the core
            // already Started nothing would ever re-open the socket: the UI would render the last known
            // speed/history/groups as if they were live, and the 400 ms dead-core detector
            // (`applySocketDrop` -> `armStartingWatchdog`) could never fire again because it is driven by
            // this client's callbacks. That is a silent, permanent freeze rather than a visible failure,
            // which is why the client is established immediately whenever the verdict allows it.
            commandClient.connect()
            registerStoppedReceiver()
        }
        // Backgrounded at entry: there is no UI client to serve and no poll to run. The client is
        // deliberately not created, and no reconnect poll is started - a poll here would be the very
        // resurrection the lifetime gate exists to prevent. `resumeUiClient()` re-enters `connect()`
        // when the foreground edge arrives, which is what brings both back.
        if (!wantsClient) return
        // poll-reconnect: the box may start/stop at any time, and a failed
        // connect (server not up yet) must be retried to reflect the state
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive) {
                delay(2000)
                // A suspended client must not be resurrected by its own poll: the loop
                // would re-connect within 2 s of the user backgrounding the app.
                if (!uiLifetime.mayReconnect()) continue
                if (_status.value == Status.Starting || _status.value == Status.Stopped) {
                    commandClient.connect()
                }
            }
        }
    }

    fun disconnect() {
        pollJob?.cancel()
        pollJob = null
        startingWatchdog?.cancel()
        startingWatchdog = null
        unregisterStoppedReceiver()
        // Set before the client is disconnected: that call fires onDisconnected() synchronously, and
        // without this the handler re-arms the watchdog this function just cancelled.
        uiLifetime.onTearingDown()
        unsubscribeForeground()
        commandClient.disconnect()
    }

    /**
     * App UI went to the background: stop the UI telemetry/control-plane client, its
     * reconnect polling and its chart sampling, and nothing else.
     *
     * Deliberately does NOT go through [disconnect], because that also cancels
     * [startingWatchdog] and unregisters the SERVICE_STOPPED receiver — while backgrounded
     * that broadcast is the only way [Status] converges, so losing it would strand the UI on
     * a stale status. It also deliberately leaves `status`, `speed` and `history` untouched:
     * a backgrounded app has not learned anything new about the core, so the last known
     * values stay on screen and nothing is fabricated.
     *
     * Idempotent: the second background edge does nothing.
     */
    fun suspendUiClient() {
        // A headless url-test drives this same client and signals readiness only through
        // onConnected(); switching it off mid-probe would make the probe time out. The probe is
        // short-lived and the UI is gone anyway, so it keeps the socket.
        // The reconnect poll belongs to the UI, not to the core and not to a probe, so it stops on
        // every background edge - including one taken during a headless url-test, where the probe
        // keeps the socket but the UI must not keep polling.
        pollJob?.cancel()
        pollJob = null
        if (!uiLifetime.onBackground(probing)) return
        pollJob = null
        commandClient.disconnect()
    }

    /**
     * Re-apply a suspend that was owed because the app went to the background during a headless
     * url-test.
     *
     * The probe's finally clears `probing`; without this call the background edge would have been
     * consumed by the probe and the UI client would have kept running in the background for good -
     * the ON_STOP edge fires once and nothing would re-apply it.
     */
    fun reapplyOwedSuspend() {
        if (!uiLifetime.owesSuspend) return
        suspendUiClient()
    }

    /**
     * App UI came back to the foreground: restore the UI client and re-align with the core.
     *
     * Idempotent: a repeat foreground edge while already online does nothing, and an edge that
     * arrives after a real [connect] does not open a second session.
     */
    fun resumeUiClient() {

        if (!uiLifetime.onForeground()) return
        connect()
    }

    private fun registerStoppedReceiver() {
        if (stoppedReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Action.SERVICE_STOPPED) markStopped()
            }
        }
        stoppedReceiver = receiver
        ContextCompat.registerReceiver(
            getApplication(),
            receiver,
            IntentFilter(Action.SERVICE_STOPPED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun unregisterStoppedReceiver() {
        val receiver = stoppedReceiver ?: return
        stoppedReceiver = null
        runCatching { getApplication<Application>().unregisterReceiver(receiver) }
    }


    private fun markStarted() {
        startingWatchdog?.cancel()
        startingWatchdog = null
        if (_status.value == Status.Started) return
        _status.value = Status.Started
        _connectedAt.value = System.currentTimeMillis()
        Settings.tileActive = true
        if (!autoTested) {
            autoTested = true
            viewModelScope.launch(Dispatchers.IO) {
                // Smart-mode auto-test. It goes through runKernelUrlTest so it shares the mutex
                // with a manual run (the two must not overlap), and it passes manual = false so
                // it cannot open the manual spinner or clear the manual run's progress. It used
                // to call the client directly here, which meant a smart test could interleave
                // with a manual one.
                runKernelUrlTest(target = MinimalConfigBuilder.AUTO_TAG, manual = false, scopeTags = null)
            }
        }
    }

    private fun markStopped() {
        startingWatchdog?.cancel()
        startingWatchdog = null
        autoTested = false
        // A fresh core must be allowed to restore the stored pick again.
        selectionRestoreAttempted = false
        // A core is gone, so the kernel is no longer reporting a mode: drop the reported state
        // and forget the alignment. What the dashboard shows in the gap is the preset, which is
        // what the next attach will ask for - not the mode of the core that just died.
        presetAligned = false
        _kernelRoutingMode.value = null
        _availableRoutingModes.value = RoutingMode.entries.toList()
        _activeRoutingMode.value = _presetRoutingMode.value
        if (_status.value != Status.Stopped) {
            _status.value = Status.Stopped
        }
        _connectedAt.value = 0L
        _runtime.value = RuntimeState()
        Settings.tileActive = false
    }

    private fun armStartingWatchdog(timeoutMs: Long) {
        startingWatchdog?.cancel()
        startingWatchdog = viewModelScope.launch {
            delay(timeoutMs)
            if (_status.value == Status.Starting || _status.value == Status.Started) {
                markStopped()
                com.interstellar.proxy.bg.BoxService.stop()
            }
        }
    }

    /**
     * Command socket drops during core start/reload. Stay on the current
     * face until SERVICE_STOPPED arrives, or a short grace expires.
     * Do not flip Started → Starting — that is the "连接中" hang.
     */
    private fun applySocketDrop() {
        // connection errors from the (sing-box only) command client must not
        // tear down a healthy sidecar engine

        when (_status.value) {
            Status.Stopping -> markStopped()
            Status.Started -> armStartingWatchdog(SOCKET_DROP_TIMEOUT_MS)
            else -> Unit
        }
    }

    fun startProxy() {
        startupRecoveryAttempted = false
        startProxyInternal()
    }

    private fun startProxyInternal() {
        android.util.Log.d("InterstellarUI", "startProxy invoked")
        val generation = ++startupRecoveryGeneration
        if (probing) {
            probing = false
            com.interstellar.proxy.bg.BoxService.stop()
        }
        _status.value = Status.Starting
        armStartingWatchdog(STARTING_TIMEOUT_MS)
        _message.value = null
        viewModelScope.launch(Dispatchers.IO) {
            _busy.value = true
            try {
                delay(250)
                android.util.Log.d("InterstellarUI", "activeSub=" + (SubscriptionRepository.activeSubscription()?.name ?: "null"))
                if (SubscriptionRepository.subscriptions.isEmpty()) {
                    _message.value = str(com.interstellar.proxy.R.string.vm_need_subscription)
                    markStopped()
                    return@launch
                }
                val config = SubscriptionRepository.regenerateActiveConfig()
                if (config == null) {
                    _message.value = SubscriptionRepository.lastConfigError
                        ?: str(com.interstellar.proxy.R.string.vm_config_gen_failed_no_nodes)
                    markStopped()
                    return@launch
                }
                android.util.Log.d("InterstellarUI", "config ok length=" + config.length)
                com.interstellar.proxy.bg.BoxService.start()
                watchStartupFailure(
                    generation = generation,
                    revision = ConfigStore.activeConfigRevision(),
                    owner = SubscriptionRepository.activeSubscription()?.id,
                    allowRecovery = !startupRecoveryAttempted,
                )
                // Same client, same lifetime as every other establish in this file: `commandClient`
                // is ONE socket, and the guarded `connect()` above hands it to the UI. So the
                // startup establish is a UI-client establish too, and it needs the same verdict.
                //
                // This call is not decoration - `onConnected()` and the Status tick are what
                // promote Starting -> Started and cancel `startingWatchdog`, so the client has to
                // exist for the start to be observed at all. That is why the fix is a verdict and
                // not a removal.
                //
                // It is also reachable while suspended, which is what makes the verdict necessary
                // rather than tidy. startProxy() is invoked from the Compose UI, so it begins in
                // the foreground, but everything below runs on Dispatchers.IO after `delay(250)`:
                // tapping start and immediately pressing Home lets the background edge land first,
                // and `suspendUiClient()` has by then already disconnected the client and set the
                // verdict to "not wanted" (measured: onBackground -> true, wantsClient -> false).
                // An unguarded connect here then rebuilt it, after the disconnect, with no later
                // edge to correct it - `resumeUiClient()` only fires when the user returns, and
                // `mayReconnect()` gates new polls without ever closing an existing client. The
                // result was a backgrounded app holding a UI command socket for the rest of the
                // session. Reading the verdict here, at the last moment before the establish,
                // means the decision uses the canonical state rather than the state at entry.
                //
                // When the verdict refuses, nothing else is needed: `suspendUiClient()` has already
                // run `commandClient.disconnect()`, and the status converges through
                // `SERVICE_STOPPED` plus `startingWatchdog` exactly as it would have anyway.
                if (uiLifetime.wantsClient()) {
                    commandClient.connect()
                }
            } catch (e: Exception) {
                _message.value = str(com.interstellar.proxy.R.string.vm_start_failed, e.message ?: "")
                markStopped()
            } finally {
                _busy.value = false
            }
        }
    }

    /**
     * Waits for this start attempt's outcome, and once restores the last-good config if the core
     * refused the candidate at startup.
     *
     * Only a [BoxService.StartFailure] carrying the exact revision/owner of this attempt is
     * eligible: a stop, a watchdog expiry, a permission failure or a newer write must not be
     * mistaken for the offline candidate. [allowRecovery] makes the retry single-shot; the journal
     * is consumed by [StartupRecovery.restore] before the retry, so a bad candidate cannot loop.
     */
    private fun watchStartupFailure(
        generation: Long,
        revision: Long,
        owner: String?,
        allowRecovery: Boolean,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + STARTING_TIMEOUT_MS
            while (generation == startupRecoveryGeneration && System.currentTimeMillis() < deadline) {
                if (_status.value == Status.Started) return@launch
                val failure = com.interstellar.proxy.bg.BoxService.lastStartFailure
                val stopped = _status.value == Status.Stopped
                if (stopped && failure != null &&
                    failure.revision == revision &&
                    failure.ownerSubscriptionId == owner &&
                    failure.alert == Alert.CreateService
                ) {
                    if (!allowRecovery || startupRecoveryAttempted) {
                        android.util.Log.w("InterstellarUI", "startup failed; no second recovery attempt")
                        return@launch
                    }
                    when (val result = StartupRecovery.restore(revision, owner)) {
                        is StartupRecovery.Result.Restored -> {
                            android.util.Log.w(
                                "InterstellarUI",
                                "startup failed at revision=$revision; restored revision=${result.revision}",
                            )
                            startupRecoveryAttempted = true
                            startProxyInternal()
                        }
                        StartupRecovery.Result.Nothing ->
                            android.util.Log.w("InterstellarUI", "startup failed; no last-good candidate to restore")
                        StartupRecovery.Result.Superseded ->
                            android.util.Log.w("InterstellarUI", "startup recovery superseded; leaving newer state")
                    }
                    return@launch
                }
                delay(100)
            }
        }
    }

    fun stopProxy() {
        startingWatchdog?.cancel()
        startingWatchdog = null
        _status.value = Status.Stopping
        com.interstellar.proxy.bg.BoxService.stop()
    }

    /**
     * Regenerates the active config from current settings (node pick, mix pool,
     * system proxy…) and hot-reloads the running core.
     *
     * The reload only runs for the revision this call committed, and a refusal by the core is
     * reported (and the previous document restored) instead of being swallowed as a successful
     * reload.
     */
    fun refreshProxyConfig() {
        viewModelScope.launch(Dispatchers.IO) {
            val start = instanceSnapshot()
            val before = ConfigStore.readActiveConfig()
            val ownerBefore = ConfigStore.readActiveConfigOwner()
            val activeId = start.activeSubscriptionId
            val rawBefore = activeId.takeIf { it.isNotBlank() }?.let { SubscriptionRepository.readRawBody(it) }
            val config = SubscriptionRepository.regenerateActiveConfig()
            if (config == null) {
                _message.value = SubscriptionRepository.lastConfigError
                    ?: str(com.interstellar.proxy.R.string.vm_config_update_failed)
                return@launch
            }
            _staticGroups.value = parseStaticGroups(config)
            // A changed config is a replaced outbound set; results measured against the old set
            // (or its core instance) must not survive as if they described this one. The new
            // core's outbounds snapshot is the authority and repopulates the map. An unchanged
            // regeneration keeps them: nothing it describes was replaced.
            if (before != config) _urlTestResults.value = emptyMap()
            // a switch during Starting would otherwise be silently dropped: the
            // in-flight start already consumed the previous config and no
            // reload fires — wait for the start to settle, then apply
            waitForStartSettle()
            if (_status.value != Status.Started) return@launch
            val expectedRevision = ConfigStore.activeConfigRevision()
            if (!SubscriptionUpdateCoordinator.stillOwns(start, instanceSnapshot(), expectedRevision)) return@launch
            if (!SubscriptionUpdateCoordinator.configChanged(before, config)) return@launch
            val committed = ConfigStore.snapshot()
            val committedRawBody =
                activeId.takeIf { it.isNotBlank() }?.let { SubscriptionRepository.readRawBody(it) }
            when (val outcome = reloadVerdict(expectedRevision)) {
                is ReloadOutcome.Applied -> Unit
                is ReloadOutcome.Failed -> {
                    val recovery = recoverRefusedReload(
                        ActiveConfigRecovery.FailedCandidate(
                            committedRevision = expectedRevision,
                            committedOwner = committed.meta.ownerSubscriptionId,
                            previousConfig = before,
                            previousOwner = ownerBefore,
                            rawOwnerId = activeId.takeIf { it.isNotBlank() },
                            committedRawBody = committedRawBody,
                            previousRawBody = rawBefore,
                        ),
                        outcome.error,
                    )
                    _message.value = str(
                        if (recovery == RecoveryOutcome.Restored) {
                            com.interstellar.proxy.R.string.vm_config_apply_restored
                        } else {
                            com.interstellar.proxy.R.string.vm_config_apply_failed
                        },
                    )
                }

                is ReloadOutcome.Unconfirmed ->
                    _message.value = outcome.error
                        ?: str(com.interstellar.proxy.R.string.vm_config_apply_unconfirmed)

                // A newer write or instance owns the config; this refresh says nothing about it.
                ReloadOutcome.Superseded -> Unit
            }
        }
    }

    /**
     * Waits out an in-flight start so a reload is not dropped by the start that
     * already consumed the previous config. Bounded by the same 20s budget as the
     * original inline loop.
     */
    private suspend fun waitForStartSettle() {
        if (_status.value != Status.Starting) return
        var waited = 0
        while (_status.value == Status.Starting && waited < 20_000) {
            delay(200)
            waited += 200
        }
    }

    /** What happened to the active config after a manual subscription update. */
    private enum class ActiveConfigOutcome { Unchanged, Reloaded, SavedOnly, Failed, Unconfirmed, Restored, Superseded }

    /** What the core said about the revision this client asked it to apply. */
    private sealed interface ReloadOutcome {
        data class Applied(val revision: Long) : ReloadOutcome

        /** The receipt is this request's refusal: recovery may undo it while it still owns it. */
        data class Failed(val error: String?, val revision: Long) : ReloadOutcome

        /** A newer write/instance owns the config; this result must not touch it. */
        data object Superseded : ReloadOutcome

        /** The RPC failed without a matching receipt; what the Box did is unknown. */
        data class Unconfirmed(val error: String?) : ReloadOutcome
    }

    /** Identity of the live instance plus the config generation it was asked to serve. */
    private fun instanceSnapshot(): SubscriptionUpdateCoordinator.InstanceSnapshot =
        SubscriptionUpdateCoordinator.InstanceSnapshot(
            activeSubscriptionId = SubscriptionRepository.activeSubscriptionId,
            mixEnabled = Settings.mixEnabled,
            mixSubscriptionIds = Settings.mixSubscriptionIds,
            engineGeneration = CoreRuntime.engineGeneration,
            configRevision = ConfigStore.activeConfigRevision(),
        )

    /**
     * Asks the core to reload [expectedRevision] and reads back whether THAT request applied it.
     *
     * `serviceReload()` is void on the wire, so a returned RPC is not a verdict: the failure path
     * stops the service inside the handler. Before the call this registers a request intent for the
     * revision, and [ActiveConfigApply.classify] compares the Box's receipt against that intent, the
     * current revision and the live engine. A receipt that belongs to another request, a revision
     * that moved while it was in flight, or a newer Box is [ReloadOutcome.Superseded] - never an
     * applied config and never a failure the caller may roll back.
     */
    private fun reloadVerdict(expectedRevision: Long): ReloadOutcome {
        val intent = com.interstellar.proxy.bg.BoxService.registerReloadIntent(expectedRevision)
        val request = ReloadRequest(
            requestId = intent.id,
            revision = expectedRevision,
            engineGenerationBefore = CoreRuntime.engineGeneration,
        )
        val rpc = runCatching { CommandTarget.standaloneClient().serviceReload() }
        val receipt = com.interstellar.proxy.bg.BoxService.receiptFor(intent.id)
        return when (
            ActiveConfigApply.classify(
                request = request,
                rpcSucceeded = rpc.isSuccess,
                receipt = receipt,
                currentRevision = ConfigStore.activeConfigRevision(),
                currentGeneration = CoreRuntime.engineGeneration,
                appliedRevision = CoreRuntime.appliedConfigRevision,
            )
        ) {
            ActiveConfigApply.Verdict.APPLIED -> ReloadOutcome.Applied(expectedRevision)
            ActiveConfigApply.Verdict.REFUSED ->
                ReloadOutcome.Failed(receipt?.error, expectedRevision)
            ActiveConfigApply.Verdict.SUPERSEDED -> ReloadOutcome.Superseded
            ActiveConfigApply.Verdict.UNCONFIRMED ->
                ReloadOutcome.Unconfirmed(
                    rpc.exceptionOrNull()?.message
                        ?: str(com.interstellar.proxy.R.string.vm_config_apply_unconfirmed),
                )
        }
    }

    /** What a refused reload's recovery actually did. */
    private enum class RecoveryOutcome { Restored, Superseded, Failed }

    /**
     * Puts the previous document back after the core refused a config, and starts the core from it.
     *
     * The kernel releases the old Box before building the replacement, so an uninterrupted swap is
     * not available to the client: what it CAN do is keep the old bytes and bring a Box back with
     * them. Both the subscription's retained body and the active config are restored, so a later
     * start (and the next subscription read) sees the good document, not the refused one.
     *
     * The restore only happens while [candidate]'s committed revision is still the active one:
     * [ActiveConfigRecovery] does the revision check and the write as one compare-and-swap, so a
     * failure that lands after another operation committed a newer config (C) leaves C in place and
     * reports [RecoveryOutcome.Superseded] instead of rolling it back. The same path is used by the
     * periodic worker.
     */
    private suspend fun recoverRefusedReload(
        candidate: ActiveConfigRecovery.FailedCandidate,
        failure: String?,
    ): RecoveryOutcome {
        android.util.Log.w("InterstellarUI", "core refused the new config: $failure")
        return when (val result = ActiveConfigRecovery.restore(candidate)) {
            is ActiveConfigRecovery.Result.Restored -> {
                com.interstellar.proxy.core.AppLog.log(
                    "config",
                    "refused new config" + (failure?.let { " ($it)" } ?: "") +
                        "; restored previous revision=${result.revision}" +
                        (if (result.rawRestored) " and its retained body" else ""),
                )
                if (startStoredConfig()) RecoveryOutcome.Restored else RecoveryOutcome.Failed
            }

            ActiveConfigRecovery.Result.Superseded -> {
                com.interstellar.proxy.core.AppLog.log(
                    "config",
                    "refused new config" + (failure?.let { " ($it)" } ?: "") +
                        "; a newer commit owns the active config, nothing restored",
                )
                RecoveryOutcome.Superseded
            }

            ActiveConfigRecovery.Result.NothingToRestore -> {
                com.interstellar.proxy.core.AppLog.log(
                    "config",
                    "refused new config" + (failure?.let { " ($it)" } ?: "") +
                        "; no previous document to restore",
                )
                RecoveryOutcome.Failed
            }
        }
    }

    /** Starts the core from whatever config is on disk, without regenerating it. */
    private suspend fun startStoredConfig(): Boolean {
        val content = ConfigStore.readActiveConfig() ?: return false
        if (content.isBlank()) return false
        // A failed reload already released the old Box (`stopAndAlert`), and the status may not have
        // converged to Stopped yet - so "looks started" is not evidence that anything is running.
        // The applied revision is: only the restore path reaches here with a mismatch.
        if (CoreRuntime.appliedConfigRevision == ConfigStore.activeConfigRevision()) return true
        // Reuse the production start path: it sets Starting, arms the watchdog, starts the service,
        // connects the UI client and lets the binder promote Starting -> Started.
        startProxy()
        var waited = 0L
        while (waited < 25_000) {
            delay(250)
            waited += 250
            if (_status.value == Status.Started) return true
            if (waited > 4_000 && _status.value == Status.Stopped) return false
        }
        return false
    }

    /** True when the live Box is serving exactly [revision] and no later write moved past it. */
    private fun servingCommittedRevision(revision: Long): Boolean =
        ConfigStore.activeConfigRevision() == revision && CoreRuntime.appliedConfigRevision == revision

    /**
     * Applies the active config a manual update just regenerated.
     *
     * [before] is the config bytes captured before the refresh. A change while
     * the core is running is hot-reloaded; a change while it is stopped is only
     * persisted (it applies on the next start); no change never reloads. This is
     * the "配置" half of the two results a manual update reports.
     *
     * Every boundary is checked against [start]: the bytes may only be installed while this attempt
     * still owns the instance, the reload may only run for the revision it committed, and a reload
     * that the core refused is restored from the previous document instead of being reported as
     * applied.
     */
    private suspend fun applyActiveConfigIfChanged(
        before: String?,
        previousOwner: String?,
        rawOwnerId: String?,
        previousRaw: String?,
        start: SubscriptionUpdateCoordinator.InstanceSnapshot,
        expectedRevision: Long,
    ): ActiveConfigOutcome {
        waitForStartSettle()
        // Bytes and revision from ONE snapshot. `expectedRevision` is the revision this operation
        // committed; if the store has moved past it, the config is no longer ours to apply.
        val committed = ConfigStore.snapshot()
        val after = committed.content ?: return ActiveConfigOutcome.Failed
        if (committed.meta.revision != expectedRevision) return ActiveConfigOutcome.Superseded
        if (!SubscriptionUpdateCoordinator.stillOwns(start, instanceSnapshot(), expectedRevision)) {
            return ActiveConfigOutcome.Superseded
        }
        return when (
            SubscriptionUpdateCoordinator.action(
                changed = SubscriptionUpdateCoordinator.configChanged(before, after),
                running = _status.value == Status.Started,
            )
        ) {
            ActiveConfigAction.None -> ActiveConfigOutcome.Unchanged
            ActiveConfigAction.SavedOnly -> ActiveConfigOutcome.SavedOnly
            ActiveConfigAction.Reload -> {
                // The body this operation stored, captured before the reload can be refused. The
                // recovery may only put the old body back while this one is still on disk.
                val committedRawBody = rawOwnerId?.let { SubscriptionRepository.readRawBody(it) }
                when (val outcome = reloadVerdict(expectedRevision)) {
                    is ReloadOutcome.Failed -> when (
                        recoverRefusedReload(
                            ActiveConfigRecovery.FailedCandidate(
                                committedRevision = expectedRevision,
                                committedOwner = committed.meta.ownerSubscriptionId,
                                previousConfig = before,
                                previousOwner = previousOwner,
                                rawOwnerId = rawOwnerId,
                                committedRawBody = committedRawBody,
                                previousRawBody = previousRaw,
                            ),
                            outcome.error,
                        )
                    ) {
                        RecoveryOutcome.Restored -> ActiveConfigOutcome.Restored
                        RecoveryOutcome.Superseded -> ActiveConfigOutcome.Superseded
                        RecoveryOutcome.Failed -> ActiveConfigOutcome.Failed
                    }

                    // The reload itself replaces the kernel Box, so ownership is judged by what the
                    // live instance is SERVING: this exact revision. A third write or reload between
                    // our request and its completion makes it stale, and it is not reported as applied.
                    is ReloadOutcome.Applied ->
                        if (!servingCommittedRevision(outcome.revision)) {
                            ActiveConfigOutcome.Superseded
                        } else {
                            ActiveConfigOutcome.Reloaded
                        }

                    ReloadOutcome.Superseded -> ActiveConfigOutcome.Superseded
                    // "Not confirmed" is not "failed": the RPC returned but nothing proves which
                    // document is running. Saying the reload failed would claim evidence we do not
                    // have, and saying it applied would claim success we do not have either.
                    is ReloadOutcome.Unconfirmed -> ActiveConfigOutcome.Unconfirmed
                }
            }
        }
    }

    /**
     * Refreshes the current remote providers on the live core. Returns null when
     * no core is running or the command failed; the caller reports that case as
     * "unavailable" rather than as an empty success.
     */
    private suspend fun refreshProvidersNow(timeoutMilliseconds: Long = 30_000): ProviderRefreshSummary? {
        if (_status.value != Status.Started) return null
        return runCatching {
            val raw = CommandTarget.standaloneClient().refreshRemoteProviders("", timeoutMilliseconds)
            // The raw summary is the only record of what the kernel actually decided (statuses,
            // pending tags, restartRequired); it is kept for diagnostics on the app's log page.
            com.interstellar.proxy.core.AppLog.log("provider", "refresh result: $raw")
            ProviderRefresh.parse(raw)
        }.getOrNull()
    }

    /** The config half of an update result, as text for the combined pill. */
    private fun activeConfigMessage(outcome: ActiveConfigOutcome): Pair<String, UiToast.Kind> = when (outcome) {
        ActiveConfigOutcome.Unchanged ->
            str(com.interstellar.proxy.R.string.vm_config_unchanged) to UiToast.Kind.Success
        ActiveConfigOutcome.Reloaded ->
            str(com.interstellar.proxy.R.string.vm_config_reloaded) to UiToast.Kind.Success
        // Saved is a real result, but it is not "applied": keeping it out of the success tone is
        // what stops a stopped core from looking like a completed update.
        ActiveConfigOutcome.SavedOnly ->
            str(com.interstellar.proxy.R.string.vm_config_saved) to UiToast.Kind.Error
        ActiveConfigOutcome.Failed ->
            str(com.interstellar.proxy.R.string.vm_config_apply_failed) to UiToast.Kind.Error
        ActiveConfigOutcome.Unconfirmed ->
            str(com.interstellar.proxy.R.string.vm_config_apply_unconfirmed) to UiToast.Kind.Error
        ActiveConfigOutcome.Restored ->
            str(com.interstellar.proxy.R.string.vm_config_apply_restored) to UiToast.Kind.Error
        ActiveConfigOutcome.Superseded ->
            str(com.interstellar.proxy.R.string.vm_config_apply_superseded) to UiToast.Kind.Error
    }

    /** The provider half of an update result, as text for the combined pill. */
    private fun providerMessage(summary: ProviderRefreshSummary?): Pair<String, UiToast.Kind> {
        if (summary == null) {
            return str(com.interstellar.proxy.R.string.vm_provider_unavailable) to UiToast.Kind.Error
        }
        if (summary.boxChanged) {
            return str(com.interstellar.proxy.R.string.vm_provider_box_changed) to UiToast.Kind.Error
        }
        if (summary.cancelled) {
            return str(com.interstellar.proxy.R.string.vm_provider_cancelled) to UiToast.Kind.Error
        }
        val counts = ProviderRefresh.counts(summary)
        if (counts.total == 0) {
            return str(com.interstellar.proxy.R.string.vm_provider_none) to UiToast.Kind.Success
        }
        // A document the live graph refused comes back as `published` with pending tags and
        // `restartRequired`; counting only `published` would present it as a clean success.
        val partial = ProviderRefresh.partlyApplied(counts)
        val unknown = counts.total -
            (counts.published + counts.unchanged + counts.failed + counts.skipped + counts.busy)
        // Only meaningful counts: "0 unchanged, 0 failed, 0 skipped" is noise, not a result.
        val parts = mutableListOf<String>()
        if (counts.published > 0) {
            parts += str(com.interstellar.proxy.R.string.vm_provider_count_published, counts.published)
        }
        if (counts.unchanged > 0) {
            parts += str(com.interstellar.proxy.R.string.vm_provider_count_unchanged, counts.unchanged)
        }
        if (counts.failed > 0) {
            parts += str(com.interstellar.proxy.R.string.vm_provider_count_failed, counts.failed)
        }
        if (counts.skipped > 0) {
            parts += str(com.interstellar.proxy.R.string.vm_provider_count_skipped, counts.skipped)
        }
        if (counts.busy > 0) {
            parts += str(com.interstellar.proxy.R.string.vm_provider_count_busy, counts.busy)
        }
        if (unknown > 0) {
            parts += str(com.interstellar.proxy.R.string.vm_provider_count_unknown, unknown)
        }
        if (partial) {
            if (counts.pendingTags > 0) {
                parts += str(com.interstellar.proxy.R.string.vm_provider_count_pending, counts.pendingTags)
            }
            if (counts.restartRequired > 0) {
                parts += str(com.interstellar.proxy.R.string.vm_provider_count_restart, counts.restartRequired)
            }
        }
        val text =
            if (parts.isEmpty()) {
                str(
                    if (partial) {
                        com.interstellar.proxy.R.string.vm_provider_partial_no_counts
                    } else {
                        com.interstellar.proxy.R.string.vm_provider_no_counts
                    },
                )
            } else {
                val prefix =
                    if (partial) {
                        com.interstellar.proxy.R.string.vm_provider_partial_prefix
                    } else {
                        com.interstellar.proxy.R.string.vm_provider_prefix
                    }
                str(prefix) +
                    parts.joinToString(str(com.interstellar.proxy.R.string.vm_provider_separator))
            }
        val kind =
            if (partial || counts.failed > 0 || counts.busy > 0 || unknown > 0) {
                UiToast.Kind.Error
            } else {
                UiToast.Kind.Success
            }
        return text to kind
    }

    /**
     * Reports the two outcomes of a manual update that touched the active pool:
     * the config application and the provider refresh.
     *
     * The halves come from [UpdateReport], which keeps them independent: providers are refreshed
     * for every attempt that targets the active pool, so an unchanged subscription — and a
     * subscription whose download failed outright — still gets a fresh remote document on the
     * instance that is actually running. A failure there is reported next to the subscription
     * failure instead of replacing it: both lines are composed here and shown in ONE pill, because
     * two `showToast` calls raced and the later one always won.
     */
    private suspend fun reportManualUpdateOutcome(
        activeBefore: String?,
        ownerBefore: String?,
        activeIdBefore: String,
        rawBefore: String?,
        start: SubscriptionUpdateCoordinator.InstanceSnapshot,
        expectedRevision: Long,
        report: UpdateReport,
    ) {
        var configOutcome: ActiveConfigOutcome? = null
        if (report.config) {
            configOutcome = applyActiveConfigIfChanged(
                before = activeBefore,
                previousOwner = ownerBefore,
                rawOwnerId = activeIdBefore.takeIf { it.isNotBlank() },
                previousRaw = rawBefore,
                start = start,
                expectedRevision = expectedRevision,
            )
        }
        val configHalf: Pair<String, UiToast.Kind>? = when {
            // The body was downloaded but the repository refused it as a config: the previous
            // active config is still on disk and still serving. Say that, not "unchanged".
            report.configError != null -> report.configError to UiToast.Kind.Error
            configOutcome != null -> activeConfigMessage(configOutcome)
            else -> null
        }

        var providerHalf: Pair<String, UiToast.Kind>? = null
        if (report.providers) {
            // A restore is part of THIS operation: it rewrote the active config (back to the last
            // good one) and restarted the core, so the revision the provider RPC has to match is the
            // restored one, not the one the failed reload was asked for.
            val providerRevision =
                if (configOutcome == ActiveConfigOutcome.Restored) ConfigStore.activeConfigRevision() else expectedRevision
            // The provider RPC must reach the instance that is serving the revision this operation
            // committed: a different revision means another write or reload happened in between, and
            // a stopped core is "not running" rather than "superseded".
            providerHalf = when {
                // A stopped core is not a failed provider refresh: nothing was attempted. The
                // config line already says the update was only saved, so this line names the skip.
                _status.value != Status.Started ->
                    str(com.interstellar.proxy.R.string.vm_provider_not_running) to UiToast.Kind.Error
                !servingCommittedRevision(providerRevision) ->
                    str(com.interstellar.proxy.R.string.vm_provider_superseded) to UiToast.Kind.Error
                else -> providerMessage(refreshProvidersNow())
            }
        }

        showUpdateToast(configHalf, providerHalf)
    }

    /** Re-reads whatever config is on disk (startup / core switch). */
    fun refreshStaticGroups() {
        val refresh = staticGroupsRefresh.incrementAndGet()
        viewModelScope.launch(Dispatchers.IO) {
            val snapshot = ConfigStore.snapshot()
            val groups = snapshot.content?.let { parseStaticGroups(it) } ?: emptyList()
            if (staticGroupsRefresh.get() != refresh) return@launch
            val revision = snapshot.meta.revision
            val previousRevision = staticGroupsRevision
            staticGroupsRevision = revision
            if (dropLiveGroupsOnRefresh(previousRevision, revision, CoreRuntime.appliedConfigRevision)) {
                // A snapshot from the previous profile must not feed the new structure: the
                // reload's own group push repopulates the runtime half. The runtime url-test
                // results belong to the same replaced instance, so they go with it.
                _groups.value = emptyList()
                _urlTestResults.value = emptyMap()
            }
            // Clear first, then publish the structure: the other order lets one frame see the
            // new structure with the previous profile's members.
            _staticGroups.value = groups
        }
    }

    fun selectNode(groupTag: String, itemTag: String) {
        Settings.selectedOutboundTag = itemTag
        // Stored with the group: restoring a pick needs to know WHICH selector it belonged
        // to, and a tag alone does not say (see pendingSelectionRestore).
        Settings.selectedOutboundGroup = groupTag
        _selectedOutboundTag.value = itemTag
        viewModelScope.launch(Dispatchers.IO) {
            if (_status.value == Status.Started) {
                selectNodeWithIdentity(groupTag, itemTag)
            } else {
                // stopped: this rewrite bakes the pick into the selector's `default` for a
                // *generated* config. A *raw* user config is passed through untouched, so
                // for those the pick is instead restored once the core is up and its groups
                // are known (restorePendingSelection). The comment here used to promise the
                // bake unconditionally, which was simply untrue for a raw config - the pick
                // was dropped and the page kept showing a node the core was not using.
                val config = SubscriptionRepository.regenerateActiveConfig()
                if (config != null) {
                    _staticGroups.value = parseStaticGroups(config)
                }
                _selectedOutboundTag.value = Settings.selectedOutboundTag
            }
        }
    }

    /** Numbers selection attempts process-wide so two clients cannot share an identity. */
    private val selectionRequestCounter = AtomicLong(0)

    /** The latest attempt per group: an answer for a replaced attempt must change nothing. */
    private val latestSelectionRequest = ConcurrentHashMap<String, Long>()

    /** The revision the kernel reported for a group, used as the next expectedRevision. */
    private val selectionRevisions = ConcurrentHashMap<String, Long>()

    private val selectionJson = Json { ignoreUnknownKeys = true }

    /**
     * Sends one selection with its request identity and applies only the read-back that still owns
     * the row.
     *
     * `selectOutbound(tag, tag)` returned nothing, so the UI could not tell its own confirmation
     * from a late answer to a replaced attempt, and it trusted the tag it had just written. The
     * kernel now names the attempt, the member the group actually holds and the revision after the
     * selection; `supported = false` (old core) is a capability answer and leaves the group stream
     * as the authority instead of inventing a revision.
     */
    private fun selectNodeWithIdentity(
        groupTag: String,
        itemTag: String,
        onApplied: ((SelectOutboundReadBack) -> Unit)? = null,
    ) {
        val requestId = selectionRequestCounter.incrementAndGet()
        latestSelectionRequest[groupTag] = requestId
        val expectedRevision = selectionRevisions[groupTag] ?: 0L
        viewModelScope.launch(Dispatchers.IO) {
            val box = runCatching {
                CommandTarget.standaloneClient()
                    .selectOutboundWithRequest(groupTag, itemTag, requestId, expectedRevision)
            }.getOrElse { failure ->
                withContext(Dispatchers.Main) {
                    if (latestSelectionRequest[groupTag] == requestId) {
                        _message.value = str(
                            com.interstellar.proxy.R.string.vm_switch_failed,
                            failure.message ?: "",
                        )
                    }
                }
                return@launch
            }
            val document = box
            val readBack = runCatching {
                selectionJson.decodeFromString<SelectOutboundReadBack>(document)
            }.getOrNull()
            withContext(Dispatchers.Main) {
                if (latestSelectionRequest[groupTag] != requestId) {
                    // A newer tap owns this group; applying this answer is the defect the request
                    // identity exists to remove.
                    return@withContext
                }
                val appliedReadBack = readBack ?: return@withContext
                if (!appliedReadBack.supported || appliedReadBack.unconfirmed) {
                    return@withContext
                }
                selectionRevisions[groupTag] = appliedReadBack.appliedRevision
                appliedReadBack.appliedOutboundTag?.takeIf { it.isNotBlank() }?.let { applied ->
                    // The row follows what the group HOLDS, not what was requested: a hard switch
                    // or a refusing group can end on another member.
                    Settings.selectedOutboundTag = applied
                    _selectedOutboundTag.value = applied
                }
                onApplied?.invoke(appliedReadBack)
            }
        }
    }

    /**
     * A node tap inside a group tab whose node the main selector does not carry
     * (raw airport configs): pin the node inside the group's own selector, then
     * route the main selector through the group — traffic rides the tapped node
     * and the stored selection lands on the group.
     *
     * The two selections go through [selectNodeWithIdentity] so the same
     * request-identity/read-back rules guard them: the main→group step runs only
     * after the group confirmed it holds the node.
     */
    fun selectNodeViaGroup(groupTag: String, nodeTag: String) {
        val mainTag = wholePoolMainSelector() ?: return
        Settings.selectedOutboundGroup = mainTag
        Settings.selectedOutboundTag = groupTag
        _selectedOutboundTag.value = groupTag
        viewModelScope.launch(Dispatchers.IO) {
            if (_status.value == Status.Started) {
                selectNodeWithIdentity(groupTag, nodeTag) {
                    selectNodeWithIdentity(mainTag, groupTag)
                    // The stored tuple describes the main selector riding the group.
                    Settings.selectedOutboundGroup = mainTag
                    Settings.selectedOutboundTag = groupTag
                    _selectedOutboundTag.value = groupTag
                }
            } else {
                // stopped: a generated config bakes the pick; a raw config is passed
                // through untouched and restored once the core is up.
                val config = SubscriptionRepository.regenerateActiveConfig()
                if (config != null) {
                    _staticGroups.value = parseStaticGroups(config)
                }
                _selectedOutboundTag.value = Settings.selectedOutboundTag
            }
        }
    }

    /** The main selector as the configs name it (generated tag, else first selector). */
    private fun wholePoolMainSelector(): String? =
        _staticGroups.value.find { it.tag == MinimalConfigBuilder.GROUP_TAG }?.tag
            ?: _groups.value.find { it.tag == MinimalConfigBuilder.GROUP_TAG }?.tag
            ?: _staticGroups.value.firstOrNull { it.type.equals("selector", ignoreCase = true) }?.tag
            ?: _groups.value.firstOrNull { it.type.equals("selector", ignoreCase = true) }?.tag

    /**
     * True once a restore has been attempted for the current core.
     *
     * Reset when the core stops. It exists so the stream of group snapshots cannot push the
     * stored pick again *after* the user has made a different choice in the same session.
     *
     * Written from the UI thread (the stop path) and read from the command client's
     * callback thread (the group stream), so the reset has to be published rather than
     * hoped for - otherwise a restart can silently skip the restore.
     */
    @Volatile
    private var selectionRestoreAttempted = false

    /**
     * Push the node the user picked while the core was stopped.
     *
     * Driven by the group stream rather than by a "started" callback: those snapshots arrive
     * *over the command channel*, so running here means that channel is already usable.
     * Sending from the start callback instead would race the very socket it needs.
     */
    private fun restorePendingSelection() {
        if (selectionRestoreAttempted) return
        val pending = pendingSelectionRestore(
            Settings.selectedOutboundGroup,
            Settings.selectedOutboundTag,
            _groups.value,
        ) ?: return
        selectionRestoreAttempted = true
        selectNodeWithIdentity(pending.first, pending.second) { readBack ->
            // Positive confirmation. Until this line existed the restore was observable only by
            // its ABSENCE (no vm_switch_failed), so "the stored pick reached the core" and
            // "nothing was ever sent" looked identical in the logs - which is exactly the
            // ambiguity that made this behaviour hard to trust.
            com.interstellar.proxy.core.AppLog.log(
                "ui",
                str(
                    com.interstellar.proxy.R.string.vm_switch_restored,
                    readBack.appliedOutboundTag ?: pending.second,
                    pending.first,
                ),
            )
        }
    }

    // ---- routing mode ----
    //
    // The app does not track the routing mode by inference any more. The kernel already owns it
    // and already pushes it: `CommandClient.ConnectionType.ClashMode` delivers
    // `initializeClashMode(modeList, currentMode)` once per attach and `updateClashMode(newMode)`
    // on every change. Everything below consumes those two callbacks, so there is one authority
    // and no reconciliation heuristic:
    //
    //   kernel modeList  -> which modes the ACTIVE config can honour  (capability)
    //   kernel currentMode -> the mode actually routing traffic       (running state)
    //   Settings.routingMode -> the preset for when there is no kernel (intent, one-way)

    /** Serialises mode commands so concurrent taps cannot reach the core out of order. */
    private val routingModeSend = Mutex()

    /**
     * Record what the kernel says it can honour.
     *
     * An empty list is treated as "no information" rather than "nothing available": the kernel
     * answers with the mode list of the running config, and a config with no `clash_mode` rule
     * still yields `["Rule"]`. An empty answer therefore means the query did not land, and
     * disabling everything on the strength of it would be a fabricated restriction.
     */
    private fun onKernelModeList(modeList: List<String>) {
        if (modeList.isEmpty()) return
        val known = modeList.mapNotNull { RoutingMode.fromWire(it) }
        if (known.isEmpty()) return
        _availableRoutingModes.value = known
    }

    /**
     * Record the mode the kernel is on, and optionally align the preset to it.
     *
     * # Why the kernel wins here
     *
     * The kernel persists its own mode (`cache.db`, bucket `clash_mode`) and restores it at
     * start, so on a fresh attach it is reporting real restored state. That is the state the
     * user is actually getting, and the dashboard must show it rather than a stored guess - the
     * two agreeing is the normal case, and where they disagree the kernel is the one carrying
     * traffic. Adopting it also means a mode set by anything else (another client, a raw
     * config's own default) is reflected instead of being silently contradicted.
     *
     * # `alignPreset`
     *
     * True only for the once-per-attach initialize callback, which is the single moment the app
     * is allowed to close the gap between "what was chosen while the VPN was off" and "what the
     * core came up with". If the preset names a mode the kernel can honour and is not already on
     * it, it is sent - so a preset chosen with the VPN down still takes effect. Every other
     * report only observes.
     *
     * This is deliberately not a retry loop: it fires on a kernel-initiated callback, so there is
     * no polling, no backoff, and no possibility of a dial storm. A send that fails leaves the
     * kernel as the reported truth and is surfaced once.
     */
    private fun onKernelMode(rawMode: String, alignPreset: Boolean) {
        val kernelMode = RoutingMode.fromWire(rawMode)
        com.interstellar.proxy.core.AppLog.log(
            "ui",
            "kernel routing mode: ${rawMode.ifBlank { "(none)" }} " +
                "→ ${kernelMode?.wire ?: "unrecognised"} " +
                "(available: ${_availableRoutingModes.value.joinToString(",") { it.wire }})",
        )
        _kernelRoutingMode.value = kernelMode
        if (kernelMode != null) {
            _activeRoutingMode.value = kernelMode
        }
        if (!alignPreset) return
        val preset = _presetRoutingMode.value
        // Nothing to align when the kernel cannot honour the preset, when it already agrees, or
        // when it did not report a mode this client understands.
        if (kernelMode == null || preset == kernelMode) return
        if (!_availableRoutingModes.value.contains(preset)) return
        // Already applied once for this attach: the initialize callback can be re-delivered on a
        // reconnect, and re-sending a decision the user has since changed would undo it.
        if (presetAligned) return
        presetAligned = true
        viewModelScope.launch(Dispatchers.IO) { sendRoutingMode(preset) }
    }

    /** One preset alignment per attach; reset whenever a core goes away. */
    @Volatile
    private var presetAligned = false

    /**
     * The ONE place a user's routing-mode choice is acted on.
     *
     * The preset is written unconditionally, because it has to be answerable with the VPN off -
     * but it is only *asserted* over a running core. With no core the choice is simply the next
     * preset, and [onKernelMode] applies it when one attaches.
     *
     * There is no optimistic running-state update and no rollback, because the running state is
     * not this function's to claim: it is whatever `updateClashMode` reports. If the kernel
     * refuses the mode - a raw config whose mode list does not contain it, where `SetClashMode`
     * is a silent no-op - the UI keeps showing the mode the kernel is really on, and the preset
     * stands as intent. That is the honest outcome; inventing a rollback would only re-derive
     * state the kernel already owns.
     */
    fun setRoutingMode(mode: RoutingMode) {
        if (mode == _presetRoutingMode.value) return
        Settings.routingMode = mode.wire
        _presetRoutingMode.value = mode
        // A fresh choice is a fresh decision: allow the next attach to align it even if an
        // earlier one already consumed this session's alignment.
        presetAligned = false
        if (_status.value != Status.Started) {
            // No core to command. The preset is the visible value until one reports.
            if (_kernelRoutingMode.value == null) _activeRoutingMode.value = mode
            return
        }
        viewModelScope.launch(Dispatchers.IO) { sendRoutingMode(mode) }
    }

    /**
     * Send [mode] on the existing runtime channel. No reload, no restart, no second control
     * channel: the kernel's clash-mode manager is runtime state and a route rule reads it per
     * connection.
     */
    private suspend fun sendRoutingMode(mode: RoutingMode) {
        runCatching {
            routingModeSend.withLock {
                CommandTarget.standaloneClient().setClashMode(mode.wire)
            }
        }.onSuccess {
            com.interstellar.proxy.core.AppLog.log(
                "ui",
                str(com.interstellar.proxy.R.string.vm_routing_mode_applied, mode.wire),
            )
        }.onFailure {
            _message.value = str(
                com.interstellar.proxy.R.string.vm_routing_mode_failed,
                mode.wire,
                it.message ?: "",
            )
        }
    }





    /**
     * Resolve the group a manual url-test should target.
     *
     * A group tab names the group to test directly, so a region tab's run covers
     * only that group. An unknown tag (or one from a config that has gone away)
     * falls back to [resolveUrlTestTarget] (the main entry stays whole-pool via
     * [wholePoolTestTag]).
     */
    private fun urlTestTarget(groupTag: String): String {
        if (groupTag.isNotBlank() &&
            (_groups.value.any { it.tag == groupTag } || _staticGroups.value.any { it.tag == groupTag })
        ) {
            return groupTag
        }
        return resolveUrlTestTarget(groupTag, _groups.value)
    }

    /**
     * Kernel-side tag a whole-pool run should test: `auto` when the config carries
     * our urltest-all group (its flat member list IS every node), else the main
     * selector — raw configs name theirs anything, and a partial pass over it
     * beats a command against a group that doesn't exist.
     */
    private fun wholePoolTestTag(): String {
        val live = _groups.value
        val static = _staticGroups.value
        if (live.any { it.tag == MinimalConfigBuilder.AUTO_TAG } ||
            static.any { it.tag == MinimalConfigBuilder.AUTO_TAG }
        ) {
            return MinimalConfigBuilder.AUTO_TAG
        }
        return static.find { it.tag == MinimalConfigBuilder.GROUP_TAG }?.tag
            ?: live.find { it.tag == MinimalConfigBuilder.GROUP_TAG }?.tag
            ?: static.firstOrNull { it.type.equals("selector", ignoreCase = true) }?.tag
            ?: live.firstOrNull { it.type.equals("selector", ignoreCase = true) }?.tag
            ?: resolveUrlTestTarget(MinimalConfigBuilder.GROUP_TAG, live)
    }

    /**
     * Manual URL Test.
     *
     * [groupTag] null = the whole pool (main tab / dashboard): the app's own
     * `auto` urltest group when the config has one. A group tab passes its own
     * tag, so the run covers only that group's members.
     *
     * [scopeTags] optionally narrows the members the UI accounts for — the node
     * tags the page's group tab maps into the stored pool.
     */
    fun urlTest(groupTag: String?) = urlTest(groupTag, null)

    fun urlTest(groupTag: String?, scopeTags: List<String>?) {
        val target = if (groupTag == null) wholePoolTestTag() else urlTestTarget(groupTag)
        viewModelScope.launch(Dispatchers.IO) {
            if (_status.value == Status.Started) {
                // Unified delay: a generated config carries a loopback probe lane
                // (ProbeLane), so per-node warm-request probes run app-side in
                // bounded waves and stream results as they land. A raw config has
                // no lane → the kernel's urltest RPC stays the path for it.
                val lane = ProbeLane.ofConfig(ConfigStore.readActiveConfig())
                if (lane != null && runUnifiedDelayUrlTest(lane, target, scopeTags)) return@launch
                runKernelUrlTest(target = target, manual = true, scopeTags = scopeTags)?.let { failure ->
                    _message.value = str(com.interstellar.proxy.R.string.vm_test_failed, failure)
                }
            } else {
                // The headless probe path owns its own core, so it keeps its own error handling;
                // it reaches the kernel through the same single call.
                beginTestRun(target, scopeTags)
                _testing.value = true
                _testProgress.value = initialProgress(target, scopeTags)
                try {
                    runDisconnectedUrlTest(target)
                } catch (e: Exception) {
                    _message.value = str(com.interstellar.proxy.R.string.vm_test_failed, e.message ?: "")
                } finally {
                    _testing.value = false
                    _testProgress.value = null
                }
            }
        }
    }

    /** Members of a run: an explicit UI scope when one was given, else the target's eligible items. */
    private fun testMemberTags(target: String, scopeTags: List<String>?): List<String> =
        scopeTags?.takeIf { it.isNotEmpty() }?.distinct() ?: eligibleUrlTestTags(target)

    /**
     * The nodes a batch url-test actually submits, resolved once for the whole run.
     *
     * Delegates to the pure [eligibleUrlTestTags] so the counting rules are unit-testable; this
     * wrapper only supplies the live group snapshot.
     */
    private fun eligibleUrlTestTags(target: String): List<String> =
        com.interstellar.proxy.ui.eligibleUrlTestTags(
            _groups.value.find { it.tag == target }?.items.orEmpty(),
        )

    /**
     * The denominator for [target], or null when it cannot be established.
     *
     * Null rather than a guess: a wrong "47 / 52" is worse than no count, and the page says
     * 测速中… instead. This is also the reason there is no delay-cache-size fallback any more - a
     * historical delay cache is not this run's member set, so using it made the total describe
     * nodes that were never submitted.
     */
    private fun urlTestTotal(target: String, scopeTags: List<String>? = null): Int? {
        val eligible = if (scopeTags.isNullOrEmpty()) eligibleUrlTestTags(target) else scopeTags.distinct()
        return eligible.size.takeIf { it > 0 }
    }

    /** Progress to publish when a manual run starts; null = show 测速中… without numbers. */
    private fun initialProgress(target: String, scopeTags: List<String>? = null): Pair<Int, Int>? =
        urlTestTotal(target, scopeTags)?.let { 0 to it }

    /**
     * Drop the finished run's result banner.
     *
     * Pure display state: clearing it cannot affect any run, and the next run repopulates both
     * streams from scratch in [beginTestRun].
     */
    fun dismissTestSummary() {
        _testTags.value = emptyList()
        _testResult.value = emptyMap()
        _testProgress.value = null
    }

    /**
     * Start a run's display bookkeeping for [target]. The only place a run's node set, its epoch
     * and its per-node timeline are established.
     *
     * Note what this is NOT: it does not mark the client as testing, it does not schedule any
     * timeout, and nothing polls it to decide the run is over. It exists so the progress numbers
     * and the summary describe the run that was just requested, using the target that was
     * actually submitted.
     */
    private fun beginTestRun(target: String, scopeTags: List<String>? = null) {
        val eligible = testMemberTags(target, scopeTags)
        testRunReported.clear()
        testRunTags = eligible.toSet()
        _testTags.value = eligible
        _testResult.value = emptyMap()
        testRunStartedAtMs = System.currentTimeMillis()
        // Results completed at or after this belong to this run. Attribution filter only - see
        // testStartEpoch. Same-second results are accepted (`>=`), never guessed at.
        testStartEpoch = System.currentTimeMillis() / 1000
        com.interstellar.proxy.core.AppLog.log(
            "test",
            "batch start: ${eligible.size} node(s) in group '$target': ${eligible.joinToString()}",
        )
    }

    /** The probe lane refused or vanished mid-run — abort the app-side sweep, fall back to the kernel. */
    private class LaneUnavailableException(message: String) : Exception(message)

    /**
     * Unified-delay run over the generated config's probe lane (see [UnifiedDelay]).
     *
     * The lane is the config's loopback-only mixed inbound: one account per node,
     * one route rule per account. Each node is measured with a warm request (two
     * HEADs over one connection, the second timed) in waves of
     * [PROBE_LANE_CONCURRENCY]; results stream into [urlTestResults] under
     * [unifiedResultLock], then [publishTestRunResults] updates the run's own
     * outcome map and progress from that same snapshot.
     *
     * Returns false when there is nothing to probe or the lane stops confirming
     * tunnels; the caller then falls back to the kernel's urltest round for the
     * whole target. Raw configs never enter here — they carry no lane.
     */
    private suspend fun runUnifiedDelayUrlTest(
        lane: ProbeLane,
        target: String,
        scopeTags: List<String>?,
    ): Boolean = kernelUrlTestMutex.withLock {
        val tags = testMemberTags(target, scopeTags)
        if (tags.isEmpty()) return@withLock false
        beginTestRun(target, scopeTags)
        _testing.value = true
        _testProgress.value = initialProgress(target, scopeTags)
        val laneLost = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            val semaphore = Semaphore(PROBE_LANE_CONCURRENCY)
            coroutineScope {
                tags.forEach { tag ->
                    launch {
                        semaphore.withPermit {
                            when (val outcome = UnifiedDelay.measure(lane, tag, UnifiedDelay.TEST_URL, PROBE_TIMEOUT_MS)) {
                                is UnifiedDelay.Outcome.Measured -> recordUnifiedDelay(tag, outcome.millis)
                                // A node that could not carry the request is this run's terminal failure.
                                is UnifiedDelay.Outcome.NodeFailed -> recordUnifiedDelay(tag, 0)
                                is UnifiedDelay.Outcome.LaneUnavailable -> {
                                    laneLost.set(true)
                                    throw LaneUnavailableException(outcome.reason)
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: LaneUnavailableException) {
            com.interstellar.proxy.core.AppLog.log(
                "test",
                "unified probe lane unavailable for '$target': ${e.message}",
            )
        } finally {
            _testing.value = false
            _testProgress.value = null
        }
        !laneLost.get()
    }

    /** One node's warm-request outcome: `delay > 0` success, `0` a terminal failure, same-second allowed. */
    private suspend fun recordUnifiedDelay(tag: String, delayMs: Int) {
        val result = UrlTestResult(delayMs, System.currentTimeMillis() / 1000)
        unifiedResultLock.withLock {
            _urlTestResults.value = _urlTestResults.value.toMutableMap().also { it[tag] = result }
            publishTestRunResults(_urlTestResults.value)
        }
    }

    /**
     * Publish this run's outcomes from ONE complete result snapshot.
     *
     * Both the count and the published pairs come from the same snapshot, so a member can only
     * ever be counted with its own delay/time pair. A member is "reported" once its completion
     * time is at or after the request second - a FAILURE is reported too, because the kernel
     * gives it a completion time; that is what ends its pending progress instead of leaving the
     * run stuck at N-1/N. A member with no terminal result is left out of [_testResult] rather
     * than recorded as 0: the summary treats it as pending, not as failed.
     *
     * Nothing here touches `_testing` or resets the epoch - this is display/progress bookkeeping
     * fed by a stream that cannot know whether the RPC is still in flight.
     */
    private fun publishTestRunResults(results: Map<String, UrlTestResult>) {
        val eligible = testRunTags
        if (testStartEpoch <= 0L || eligible.isEmpty()) return
        val startedAt = testRunStartedAtMs
        val reported = eligible.filter { tag ->
            (results[tag]?.completedAt ?: 0L) >= testStartEpoch
        }
        for (tag in reported) {
            if (startedAt > 0 && testRunReported.add(tag)) {
                val result = results.getValue(tag)
                com.interstellar.proxy.core.AppLog.log(
                    "test",
                    "  $tag → ${result.delay}ms at +${System.currentTimeMillis() - startedAt}ms",
                )
            }
        }
        _testResult.value = reported.associateWith { results.getValue(it) }
        if (reported.size >= eligible.size) {
            // Display complete. The RPC may be long done - the core schedules its round and
            // returns at once - so this only closes the progress window, never the run.
            val elapsed = if (startedAt > 0) System.currentTimeMillis() - startedAt else 0
            com.interstellar.proxy.core.AppLog.log(
                "test",
                "batch results complete: ${reported.size}/${eligible.size} in ${elapsed}ms",
            )
            _testProgress.value = null
        } else {
            _testProgress.value = reported.size to eligible.size
        }
    }

    /**
     * Adopt the member set the probe core reports for a headless run.
     *
     * A headless run starts while no core is running, so [beginTestRun] may not have known the
     * target's members (the live group snapshot can be empty on a cold start). The probe core
     * publishes them through the ordinary groups stream; adopting them here is what lets the
     * offline run's progress, summary and completion wait use the set that was really submitted.
     * Online runs already know their set, so this is a no-op for them.
     */
    private fun adoptHeadlessTestRunMembers(members: List<String>) {
        if (members.isEmpty()) return
        val submitted = members.toSet()
        if (testRunTags == submitted) return
        testRunTags = submitted
        _testTags.value = members
        // Results may already have arrived before the member set did; count them now so the
        // progress is not left at 0/N just because no further snapshot is pushed.
        publishTestRunResults(_urlTestResults.value)
    }

    /**
     * One kernel url-test run: mark, call, clear. Nothing else.
     *
     * The official client's whole implementation is
     * `testingGroups + tag` -> `CommandClient.urlTest(tag)` -> `finally { testingGroups - tag }`,
     * and this is that shape. Everything the previous version added around the call -
     * an epoch to attribute stamps to, a `done >= total` gate that could never be satisfied, and
     * a 15 s + 10 s settle poll after the RPC had already returned - was the client trying to
     * decide whether the kernel had finished. It cannot know, and it does not need to: the call
     * returning is the end of the client's involvement, and the delays arrive on the outbounds
     * stream afterwards.
     *
     * The mutex is kept, and is only a serialization of manual against smart-mode runs. It no
     * longer carries any completion meaning.
     *
     * A non-null result is the failure to report. The cause is kept rather than collapsed into a
     * Boolean: a libbox failure reads "url test: get command client: <cause>", which names the
     * boundary that actually failed - no command socket, core gone, dial rejected.
     */
    private suspend fun runKernelUrlTest(
        target: String,
        manual: Boolean,
        scopeTags: List<String>?,
    ): String? =
        kernelUrlTestMutex.withLock {
            if (manual) {
                beginTestRun(target, scopeTags)
                _testing.value = true
                _testProgress.value = initialProgress(target, scopeTags)
            } else {
                // An automatic run must not touch the manual test's UI state. It still needs the
                // display bookkeeping, so the stream can attribute its results to the right target
                // without ever touching _testing.
                beginTestRun(target, scopeTags)
            }
            try {
                CommandTarget.standaloneClient().urlTest(target)
                null
            } catch (e: Exception) {
                e.message ?: e.toString()
            } finally {
                if (manual) {
                    // The RPC is the lifecycle: whatever happened above, the client is done here.
                    _testing.value = false
                }
            }
        }

    /**
     * Spin up the core without TUN so url-test can run while the UI stays
     * 未连接. [target] is the group resolved for this run (a region tab's own
     * group when scoped). Restores the previous config afterwards.
     */
    private suspend fun runDisconnectedUrlTest(target: String = MinimalConfigBuilder.AUTO_TAG) {
        probing = true
        probeSocketUp = false
        val previous = ConfigStore.readActiveConfig()
        try {
            SubscriptionRepository.regenerateActiveConfig(includeTun = false)
                ?: throw IllegalStateException(
                    SubscriptionRepository.lastConfigError
                        ?: str(com.interstellar.proxy.R.string.vm_no_test_config),
                )
            com.interstellar.proxy.bg.BoxService.startHeadless()
            commandClient.connect()
            // Wait for the command socket. Cold boot (FGS scheduling, rule-set
            // init) can take well over 6s — probing a raw command client is a
            // slow-failing gRPC dial, so key off our own connection instead.
            var connected = false
            for (i in 0 until 150) { // 150 × 200ms = 30s budget
                delay(200)
                if (_status.value == Status.Starting || _status.value == Status.Started) return
                if (probeSocketUp) {
                    connected = true
                    break
                }
                // a failed dial is not retried inside CommandClient — re-kick it
                if (i > 0 && i % 10 == 0) commandClient.connect()
            }
            if (!connected) throw IllegalStateException(str(com.interstellar.proxy.R.string.vm_test_service_timeout))
            // The RPC only SCHEDULES the round: the kernel returns an empty response before any
            // probe has necessarily finished. The temporary core must stay alive until the
            // members' real terminal states arrive, so the wait below uses the subscription data
            // this headless path already receives. (It used to be the reverse mistake: a fixed
            // 15 s + 10 s client-side poll. This wait adds no settle delay; it ends on results.)
            val failure = runCatching {
                CommandTarget.standaloneClient().urlTest(target)
            }.exceptionOrNull()
            if (failure != null) {
                throw IllegalStateException(
                    str(
                        com.interstellar.proxy.R.string.vm_test_failed,
                        failure.message ?: failure.toString(),
                    ),
                )
            }
            when (val completion = awaitHeadlessUrlTestCompletion(target)) {
                HeadlessWaitOutcome.Completed -> Unit
                // A real connection took over; the core is no longer ours to stop and the
                // probe's results are not a failure to report.
                HeadlessWaitOutcome.TakenOver -> Unit
                // The caller wraps this in the existing "test failed" message, so the detail is
                // passed unwrapped and names exactly which members never reported.
                is HeadlessWaitOutcome.Unproven -> throw IllegalStateException(completion.detail)
            }
        } finally {
            probeSocketUp = false
            // Clear the probe flag and re-apply any owed suspend FIRST, before anything suspendable.
            //
            // This used to sit after a `delay(250)` further down, which made it skippable: on
            // `viewModelScope` cancellation the delay throws out of the `finally`, so neither
            // `probing = false` nor the re-apply ran, and the background edge the probe had consumed
            // stayed lost. Nothing here suspends, so the sequence cannot be interrupted.
            probing = false
            reapplyOwedSuspend()
            val takenOver = _status.value == Status.Starting || _status.value == Status.Started
            if (!takenOver) {
                com.interstellar.proxy.bg.BoxService.stop()
                delay(250)
                if (previous != null) ConfigStore.writeActiveConfig(previous)
                else SubscriptionRepository.regenerateActiveConfig()
            }
        }
    }

    /** What the headless wait could establish about the round it submitted. */
    private sealed interface HeadlessWaitOutcome {
        /** Every submitted member reported a terminal state belonging to this request. */
        data object Completed : HeadlessWaitOutcome

        /** A real connection took over; the temporary core is no longer this operation's to stop. */
        data object TakenOver : HeadlessWaitOutcome

        /** The wait could not be proven complete, with the concrete detail to report. */
        data class Unproven(val detail: String) : HeadlessWaitOutcome
    }

    /** One emission of the streams the headless wait watches, plus the take-over edge. */
    private data class HeadlessWaitObservation(
        val progress: HeadlessProbeProgress,
        val takenOver: Boolean,
    )

    /**
     * Wait until the headless round's probes have really finished.
     *
     * # Why this exists
     *
     * `StartedService.URLTest` schedules its round with `go ...` and answers with an empty
     * response. The host used to treat that response as completion and stop the temporary core in
     * the caller's `finally` - possibly while the probes it had just submitted were still running,
     * which could tear an offline test down mid-round.
     *
     * # What proves completion
     *
     * Only the data the headless path already receives: the probe core publishes its groups and
     * every finished member's complete `delay + completion time` pair (a failure has a time too).
     * A member counts once it has a terminal pair completed at or after this request's start.
     * The wait ends on that condition; there is no fixed settle delay and no guessed number of
     * seconds. If the member set is never published, or members never report, the wait returns
     * [HeadlessWaitOutcome.Unproven] naming exactly what was missing instead of pretending.
     *
     * # Cleanup
     *
     * A real connection taking over ends the wait immediately; the caller's `finally` already
     * skips stopping the core in that case. Cancellation propagates out of the flow and the
     * `finally` still runs. [headlessCompletionBudgetMs] is a safety valve so a lost round cannot
     * keep a temporary core alive forever - expiry is reported as unproven, never as success.
     */
    private suspend fun awaitHeadlessUrlTestCompletion(target: String): HeadlessWaitOutcome {
        val requestEpoch = testStartEpoch
        // The submitted members can only be known from the probe core itself on a cold start
        // (no live snapshot exists while nothing is running). Bounded by the service-start
        // budget: this answers "did the core publish its groups", it does not time the probes.
        val membership = withTimeoutOrNull(STARTING_TIMEOUT_MS) {
            combine(_groups, _status) { groups, status -> groups to status }
                .first { (groups, status) ->
                    status == Status.Starting || status == Status.Started ||
                        groups.any { it.tag == target && it.items.isNotEmpty() }
                }
        }
        if (membership == null) {
            return HeadlessWaitOutcome.Unproven(
                "the probe core published no members for group '$target'",
            )
        }
        val (groups, status) = membership
        if (status == Status.Starting || status == Status.Started) {
            return HeadlessWaitOutcome.TakenOver
        }
        val firstProgress = headlessProbeProgress(
            target,
            requestEpoch,
            groups,
            _urlTestResults.value,
        )
        if (firstProgress.unprovable.isNotEmpty()) {
            // A nested group the core did not publish: its leaves were submitted by the round but
            // cannot even be named, so waiting could never be proven. Say what is missing instead
            // of stopping on a guess or burning the whole budget.
            com.interstellar.proxy.core.AppLog.log(
                "test",
                "headless completion unprovable for '$target': " +
                    firstProgress.unprovable.joinToString(),
            )
            return HeadlessWaitOutcome.Unproven(
                "cannot enumerate member(s) of '$target': nested group(s) not published by the " +
                    "probe core: " +
                    firstProgress.unprovable.take(3).joinToString() +
                    if (firstProgress.unprovable.size > 3) "…" else "",
            )
        }
        if (firstProgress.members.isEmpty()) {
            return HeadlessWaitOutcome.Unproven("group '$target' has no measurable members")
        }
        // Make the offline run's progress/summary describe the set the probe core really submitted.
        adoptHeadlessTestRunMembers(firstProgress.members)

        val observation = withTimeoutOrNull(headlessCompletionBudgetMs(firstProgress.members.size)) {
            combine(_groups, _urlTestResults, _status) { latestGroups, results, latestStatus ->
                HeadlessWaitObservation(
                    progress = headlessProbeProgress(target, requestEpoch, latestGroups, results),
                    takenOver = latestStatus == Status.Starting || latestStatus == Status.Started,
                )
            }.first { it.takenOver || it.progress.complete }
        }
        if (observation == null) {
            val progress = headlessProbeProgress(
                target,
                requestEpoch,
                _groups.value,
                _urlTestResults.value,
            )
            com.interstellar.proxy.core.AppLog.log(
                "test",
                "headless completion unproven: ${progress.pending.size}/${progress.members.size} " +
                    "member(s) without a terminal result in '$target': " +
                    progress.pending.joinToString(),
            )
            return HeadlessWaitOutcome.Unproven(
                "no terminal result for ${progress.pending.size}/${progress.members.size} " +
                    "node(s) in '$target': ${progress.pending.take(3).joinToString()}" +
                    if (progress.pending.size > 3) "…" else "",
            )
        }
        return if (observation.takenOver) {
            HeadlessWaitOutcome.TakenOver
        } else {
            HeadlessWaitOutcome.Completed
        }
    }

    /**
     * Safety bound for [awaitHeadlessUrlTestCompletion], NOT a completion criterion.
     *
     * Every result ends the wait as soon as it arrives; this only stops a round that will never
     * publish from keeping the temporary core alive forever. It is derived from the kernel's own
     * limits rather than a guessed latency: one active probe is bounded by `TCPTimeout` (15 s) and
     * a URLTest round runs at most ten probes at once (`newProbeBatch(cancelRound, 10, 20)` in
     * `protocol/group/urltest.go`), so [members] need at most ceil(n / 10) probe budgets. One
     * extra budget covers waiting for the Box's other allowed round (`maxConcurrentRounds = 2`).
     */
    private fun headlessCompletionBudgetMs(members: Int): Long {
        val probeRounds = (members + KERNEL_URL_TEST_CONCURRENCY - 1) / KERNEL_URL_TEST_CONCURRENCY
        return (probeRounds + 1).toLong() * KERNEL_PROBE_TIMEOUT_MS
    }

    fun addSubscriptionFromUrl(name: String, url: String, announce: Boolean = false) {
        addSubJob = viewModelScope.launch(Dispatchers.IO) {
            _busy.value = true
            _addingSub.value = true
            _addSubError.value = null
            try {
                val result = SubscriptionFetcher.fetch(url)
                importContent(
                    name.ifBlank { result.suggestedName ?: urlHost(url) },
                    url,
                    result.body,
                    result,
                    announce,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = str(com.interstellar.proxy.R.string.vm_download_failed, e.message ?: "")
                _message.value = msg
                _addSubError.value = msg
            } finally {
                addSubJob = null
                _busy.value = false
                _addingSub.value = false
            }
        }
    }

    fun addSubscriptionFromText(name: String, text: String, announce: Boolean = false) {
        // Tracked like the URL path so Cancel can actually abort a text import
        // (previously addSubJob was only assigned here in the URL branch, so
        // cancelling a paste let the import complete anyway).
        addSubJob = viewModelScope.launch(Dispatchers.IO) {
            _busy.value = true
            _addingSub.value = true
            _addSubError.value = null
            try {
                importContent(name.ifBlank { str(com.interstellar.proxy.R.string.vm_local_subscription) }, null, text, null, announce)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = str(com.interstellar.proxy.R.string.vm_download_failed, e.message ?: "")
                _message.value = msg
                _addSubError.value = msg
            } finally {
                addSubJob = null
                _busy.value = false
                _addingSub.value = false
            }
        }
    }

    private fun unsupportedConfigMessage(reason: String): String = when {
        reason == "xray" -> str(com.interstellar.proxy.R.string.repo_unsupported_xray)
        reason.startsWith("unsupported_protocol:") -> str(
            com.interstellar.proxy.R.string.repo_unsupported_protocol,
            reason.substringAfter(':'),
        )
        else -> str(com.interstellar.proxy.R.string.repo_unsupported_no_tun)
    }

    /**
     * @param announce also raise the page toast on success — for imports the
     * user did not type in (QR scan), where the dialog closes on its own and
     * the new card lands at the end of the list, possibly off-screen.
     */
    private fun importContent(
        name: String,
        url: String?,
        body: String,
        traffic: SubscriptionFetcher.FetchResult?,
        announce: Boolean = false,
    ) {
        // stamp the subscription id on nodes up front so mix source labels work
        val subId = SubscriptionRepository.newSubscriptionId()
        val detected = com.interstellar.proxy.data.subscription.RawConfigDetector.detect(body)
        val parsed = SubscriptionParser.parse(body, subId)
        val parsedError = when (com.interstellar.proxy.data.subscription.RefreshGuard.decide(detected, parsed)) {
            com.interstellar.proxy.data.subscription.RefreshGuard.Decision.ACCEPT -> null
            com.interstellar.proxy.data.subscription.RefreshGuard.Decision.UNSUPPORTED ->
                unsupportedConfigMessage((parsed as SubscriptionParser.Result.Unsupported).reason)
            com.interstellar.proxy.data.subscription.RefreshGuard.Decision.TOO_MANY_NODES ->
                str(
                    com.interstellar.proxy.R.string.repo_too_many_nodes,
                    (parsed as SubscriptionParser.Result.TooManyNodes).limit,
                )
            com.interstellar.proxy.data.subscription.RefreshGuard.Decision.EMPTY_UNPARSABLE ->
                str(com.interstellar.proxy.R.string.vm_unrecognized_content)
        }
        if (parsedError != null) {
            // Parse/classify before commitFetchedBody touches the disk: an unusable
            // body must not create or replace any file.
            _message.value = parsedError
            _addSubError.value = parsedError
            return
        }
        val commit = SubscriptionRepository.commitFetchedBody(subId, body)
        if (commit is SubscriptionRepository.BodyCommit.Refused) {
            // An import is a promise that the subscription can be used; a body the core refuses
            // cannot be that, so it is rejected instead of being stored as a broken profile.
            _message.value = commit.error
            _addSubError.value = commit.error
            SubscriptionRepository.rawFileOf(subId).delete()
            return
        }
        val accepted = commit as SubscriptionRepository.BodyCommit.Accepted
        val format = accepted.format
        val committedRaw = accepted.rawBody
        when (parsed) {
            is SubscriptionParser.Result.Nodes -> {
                val sub = SubscriptionRepository.Subscription(
                    id = subId,
                    name = name,
                    url = url,
                    nodes = parsed.nodes,
                    uploadBytes = traffic?.uploadBytes ?: 0,
                    downloadBytes = traffic?.downloadBytes ?: 0,
                    totalBytes = traffic?.totalBytes ?: 0,
                    expireSeconds = traffic?.expireSeconds ?: 0,
                    lastUpdated = System.currentTimeMillis(),
                    configFormat = format,
                )
                if (!SubscriptionRepository.upsert(sub)) {
                    // The raw file was written during commit; undo it through the
                    // same CAS the refresh path uses (there is no previous body for
                    // a brand-new subscription id). If even removal fails, the raw
                    // is blocked from being applied and the message says so.
                    val recovery = SubscriptionRepository.recoverRawBodyIfCurrent(subId, committedRaw, null)
                    val failure = SubscriptionRepository.rawRecoveryMessage(recovery)
                    _message.value = failure
                    _addSubError.value = failure
                    return
                }
                if (Settings.selectedOutboundTag.isBlank()) {
                    Settings.selectedOutboundTag = com.interstellar.proxy.data.config.MinimalConfigBuilder.AUTO_TAG
                }
                // NOT auto-checked into the mix pool: the user ticks it in the
                // subscription list (toggleMixSubscription → applyPoolChange
                // regenerates and the node list syncs from the state flow)
                val imported = str(com.interstellar.proxy.R.string.vm_imported_nodes, parsed.nodes.size)
                _message.value = imported
                if (announce) showToast(imported, UiToast.Kind.Success)
            }

            SubscriptionParser.Result.Empty -> {
                // Reached only for a raw sing-box profile with no extractable nodes.
                if (format != null) {
                    val saved = SubscriptionRepository.upsert(
                        SubscriptionRepository.Subscription(
                            id = subId,
                            name = name,
                            url = url,
                            lastUpdated = System.currentTimeMillis(),
                            configFormat = format,
                        ),
                    )
                    if (!saved) {
                        val recovery = SubscriptionRepository.recoverRawBodyIfCurrent(subId, committedRaw, null)
                        val failure = SubscriptionRepository.rawRecoveryMessage(recovery)
                        _message.value = failure
                        _addSubError.value = failure
                        return
                    }
                    val imported = str(
                        com.interstellar.proxy.R.string.vm_imported_raw,
                        name,
                        com.interstellar.proxy.data.subscription.RawConfigFormat.from(format)?.label ?: "",
                    )
                    _message.value = imported
                    if (announce) showToast(imported, UiToast.Kind.Success)
                } else {
                    SubscriptionRepository.rawFileOf(subId).delete()
                    _message.value = str(com.interstellar.proxy.R.string.vm_unrecognized_content)
                    _addSubError.value = str(com.interstellar.proxy.R.string.vm_unrecognized_content)
                }
            }

            else -> error("parsed error result reached the import commit branch")
        }
        _subscriptions.value = SubscriptionRepository.subscriptions.toList()
        _activeSubscriptionId.value = SubscriptionRepository.activeSubscriptionId
        _mixSubscriptionIds.value = Settings.mixSubscriptionIds
    }

    /**
     * One manual update, from download to the two results.
     *
     * The whole operation is bound to the instance it started against ([start]): the download
     * commits its body through the repository's validator (a refused body never replaces the
     * subscription's last good one), the config half re-checks ownership before it writes/reloads,
     * and the provider half re-checks it again at the RPC boundary. A result that lost ownership
     * keeps its downloaded bytes but touches neither the Box nor the UI result of another profile.
     */
    fun refreshSubscription(id: String, fromPull: Boolean = false) {
        val sub = SubscriptionRepository.get(id) ?: return
        if (sub.url == null) {
            showToast(str(com.interstellar.proxy.R.string.vm_local_no_refresh), UiToast.Kind.Error)
            return
        }
        // Coalesce a double tap: the second tap joins nothing, it is ignored while the first is
        // still in flight. The alternative (queueing) would run the fetch twice for one request the
        // user meant to send once, and would apply two commits of the same body.
        if (!beginUpdate(id)) {
            showToast(str(com.interstellar.proxy.R.string.vm_update_in_progress, sub.name), UiToast.Kind.Error)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (fromPull) _refreshing.value = true
            _busy.value = true
            val start = instanceSnapshot()
            val activeBefore = ConfigStore.readActiveConfig()
            val ownerBefore = ConfigStore.readActiveConfigOwner()
            val activeIdBefore = start.activeSubscriptionId
            // The retained body of the subscription whose config is live, so a runtime refusal can
            // put it back together with the config bytes.
            val rawBefore = activeIdBefore.takeIf { it.isNotBlank() }?.let { SubscriptionRepository.readRawBody(it) }
            val affectsActive = SubscriptionUpdateCoordinator.affectsActiveConfig(
                listOf(id),
                start.activeSubscriptionId,
                start.mixEnabled,
                start.mixSubscriptionIds,
            )
            var updated = false
            var commitError: String? = null
            try {
                // Reuse the repository's parse -> validate -> commit path (including
                // the CAS restore of the raw body if metadata persistence fails).
                // This screen only owns instance identity, the in-flight slot and
                // the decision about when the active config is regenerated.
                val refresh = SubscriptionRepository.refresh(id, regenerate = false)
                val outcome = com.interstellar.proxy.data.subscription.RefreshOutcome.single(refresh)
                updated = outcome.updated
                if (!outcome.updated) commitError = outcome.error
            } catch (e: Exception) {
                // Do not show this now: the provider half still runs for an active profile and its
                // toast would replace this failure. Carry the reason into the same combined report
                // every other outcome uses, so the two halves arrive in one pill.
                commitError = str(
                    com.interstellar.proxy.R.string.vm_refresh_failed,
                    sub.name,
                    e.message?.takeUnless { it.isBlank() }
                        ?: str(com.interstellar.proxy.R.string.vm_refresh_failed_unknown),
                )
            } finally {
                endUpdate(id)
                _busy.value = false
                _refreshing.value = false
                // upsert regenerated the active config behind refreshProxyConfig's back
                refreshStaticGroups()
                _subscriptions.value = SubscriptionRepository.subscriptions.toList()
                _activeSubscriptionId.value = SubscriptionRepository.activeSubscriptionId
            }
            // The revision this operation committed (unchanged when it committed nothing): a later
            // writer moves past it and makes this result stale, even under the same profile id.
            var owns = SubscriptionUpdateCoordinator.ownsInstance(
                affectsActive,
                start,
                instanceSnapshot(),
                ConfigStore.activeConfigRevision(),
            )
            if (affectsActive && !owns) {
                // Nothing was written to the active config: the subscription's bytes are stored, but
                // the disk still describes the instance that actually ran (the violation this check
                // exists for was a write that happened BEFORE it).
                showToast(
                    str(com.interstellar.proxy.R.string.vm_update_superseded, sub.name),
                    UiToast.Kind.Error,
                )
                return@launch
            }
            if (owns && affectsActive && updated) {
                // Commit the new active config only now that this attempt is known to own the live
                // instance; a result that lost it must not leave the file ahead of the Box.
                SubscriptionRepository.regenerateActiveConfig()
                commitError = commitError ?: SubscriptionRepository.takeConfigError()
                owns = SubscriptionUpdateCoordinator.stillOwns(
                    start,
                    instanceSnapshot(),
                    ConfigStore.activeConfigRevision(),
                )
            }
            val expectedRevision = ConfigStore.activeConfigRevision()
            val report = SubscriptionUpdateCoordinator.report(
                owns,
                configUpdated = updated,
                configError = commitError,
            )
            if (report.providers || report.configError != null) {
                reportManualUpdateOutcome(
                    activeBefore = activeBefore,
                    ownerBefore = ownerBefore,
                    activeIdBefore = activeIdBefore,
                    rawBefore = rawBefore,
                    start = start,
                    expectedRevision = expectedRevision,
                    report = report,
                )
            } else if (updated) {
                // An update outside the active pool has no live result to report; the download
                // itself is the outcome the user asked for.
                showToast(str(com.interstellar.proxy.R.string.vm_config_kept, sub.name), UiToast.Kind.Success)
            }
        }
    }

    /**
     * Refresh every URL subscription, then one aggregate result.
     *
     * A subscription with an individual update already in flight is skipped (the individual
     * operation owns it and will report); the rest are fetched under the same repository validator
     * as the single path. The batch carries one instance snapshot for all of it: either the whole
     * batch still owns the live instance at its boundaries, or it acts on nothing but the stored
     * bytes.
     */
    fun refreshAll() {
        val subs = SubscriptionRepository.subscriptions.filter { it.url != null }
        if (subs.isEmpty()) {
            showToast(str(com.interstellar.proxy.R.string.vm_no_sub_to_update), UiToast.Kind.Error)
            return
        }
        val targets = subs.filter { beginUpdate(it.id) }
        if (targets.isEmpty()) {
            showToast(str(com.interstellar.proxy.R.string.vm_no_sub_to_update), UiToast.Kind.Error)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _refreshing.value = true
            _busy.value = true
            val start = instanceSnapshot()
            val activeBefore = ConfigStore.readActiveConfig()
            val ownerBefore = ConfigStore.readActiveConfigOwner()
            val activeIdBefore = start.activeSubscriptionId
            val rawBefore = activeIdBefore.takeIf { it.isNotBlank() }?.let { SubscriptionRepository.readRawBody(it) }
            val affectsActive = SubscriptionUpdateCoordinator.affectsActiveConfig(
                targets.map { it.id },
                start.activeSubscriptionId,
                start.mixEnabled,
                start.mixSubscriptionIds,
            )
            val semaphore = kotlinx.coroutines.sync.Semaphore(3)
            val commits =
                java.util.Collections.synchronizedList(
                    mutableListOf<SubscriptionRepository.RefreshCommit?>(),
                )
            // The repository normally turns a failed fetch into a non-committed RefreshCommit, but
            // an exception (or a subscription removed mid-batch) is still a failure. `getOrNull()`
            // used to drop it entirely, leaving the batch with fewer successes and no reason.
            val failures = java.util.Collections.synchronizedList(mutableListOf<String>())
            try {
                kotlinx.coroutines.coroutineScope {
                    targets.forEach { sub ->
                        launch {
                            semaphore.withPermit {
                                // Same repository path as the single refresh, so a
                                // persistence failure returns committed=false and is
                                // never counted by the batch.
                                val refreshed = runCatching {
                                    SubscriptionRepository.refresh(sub.id, regenerate = false)
                                }
                                val commit = refreshed.getOrNull()
                                if (commit == null) {
                                    failures.add(
                                        str(
                                            com.interstellar.proxy.R.string.vm_refresh_failed,
                                            sub.name,
                                            refreshed.exceptionOrNull()?.message
                                                ?.takeUnless { it.isBlank() }
                                                ?: str(com.interstellar.proxy.R.string.vm_refresh_failed_unknown),
                                        ),
                                    )
                                }
                                commits.add(commit)
                            }
                        }
                    }
                }
            } finally {
                targets.forEach { endUpdate(it.id) }
                _busy.value = false
                _refreshing.value = false
                // upserts regenerated the active config behind refreshProxyConfig's back
                refreshStaticGroups()
                _subscriptions.value = SubscriptionRepository.subscriptions.toList()
                _activeSubscriptionId.value = SubscriptionRepository.activeSubscriptionId
            }
            // Same ownership rule as the single-item update: a batch whose result is appended after
            // another profile became active may keep the downloaded bytes, but must not rewrite the
            // active config, reload, or refresh the instance that profile owns.
            val outcome = com.interstellar.proxy.data.subscription.RefreshOutcome.batch(commits.toList())
            val ok = outcome.succeeded
            // Every failed subscription must keep its reason: the repository's message for a
            // non-committed result, and the thrown/absent result captured above. The full list is
            // logged; the pill carries the first reason and the number of others.
            val errors = outcome.errors + failures.toList()
            errors.forEach { com.interstellar.proxy.core.AppLog.log("subscription", "batch update failed: $it") }
            var owns = SubscriptionUpdateCoordinator.ownsInstance(
                affectsActive,
                start,
                instanceSnapshot(),
                ConfigStore.activeConfigRevision(),
            )
            if (affectsActive && !owns) {
                showToast(str(com.interstellar.proxy.R.string.vm_update_all_superseded), UiToast.Kind.Error)
                return@launch
            }
            var configError = errors.firstOrNull()
            if (configError != null && errors.size > 1) {
                configError = configError + str(
                    com.interstellar.proxy.R.string.vm_batch_more_failures,
                    errors.size - 1,
                )
            }
            if (owns && affectsActive && ok > 0) {
                SubscriptionRepository.regenerateActiveConfig()
                configError = configError ?: SubscriptionRepository.takeConfigError()
                owns = SubscriptionUpdateCoordinator.stillOwns(
                    start,
                    instanceSnapshot(),
                    ConfigStore.activeConfigRevision(),
                )
            }
            val expectedRevision = ConfigStore.activeConfigRevision()
            val report = SubscriptionUpdateCoordinator.report(
                owns,
                configUpdated = ok > 0,
                configError = configError,
            )
            if (report.providers || report.configError != null) {
                reportManualUpdateOutcome(
                    activeBefore = activeBefore,
                    ownerBefore = ownerBefore,
                    activeIdBefore = activeIdBefore,
                    rawBefore = rawBefore,
                    start = start,
                    expectedRevision = expectedRevision,
                    report = report,
                )
            } else {
                if (ok == targets.size) {
                    showToast(str(com.interstellar.proxy.R.string.vm_updated_all, ok), UiToast.Kind.Success)
                } else {
                    showToast(
                        str(com.interstellar.proxy.R.string.vm_updated_partial, ok, targets.size),
                        // A short batch is not a green result just because some subscriptions
                        // committed: the missing ones are exactly the failures the user needs.
                        if (ok == targets.size) UiToast.Kind.Success else UiToast.Kind.Error,
                    )
                }
            }
        }
    }

    /** Edits an existing subscription's name / url. */
    fun updateSubscription(id: String, name: String, url: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val sub = SubscriptionRepository.get(id) ?: return@launch
            val saved = SubscriptionRepository.upsert(
                sub.copy(
                    name = name.trim().ifBlank { sub.name },
                    url = url?.trim()?.takeIf { it.isNotBlank() } ?: sub.url,
                ),
            )
            if (!saved) {
                showToast(str(com.interstellar.proxy.R.string.repo_raw_write_failed), UiToast.Kind.Error)
                return@launch
            }
            _subscriptions.value = SubscriptionRepository.subscriptions.toList()
            _activeSubscriptionId.value = SubscriptionRepository.activeSubscriptionId
        }
    }

    fun removeSubscription(id: String) {
        val wasActive = id == SubscriptionRepository.activeSubscriptionId
        SubscriptionRepository.remove(id)
        // Removing a subscription removes or renumbers node tags, so every stored result is no
        // longer attributable to the displayed pool. Drop them rather than let a deleted node's
        // timeout (or a renamed node's old delay) describe whatever takes its place; the next
        // outbounds snapshot repopulates the map from the core that is still running.
        _urlTestResults.value = emptyMap()
        when {
            SubscriptionRepository.subscriptions.isEmpty() -> {
                // 删光了:节点/分组全清,停掉还在吃旧配置的内核
                _groups.value = emptyList()
                _staticGroups.value = emptyList()
                if (_status.value == Status.Started || _status.value == Status.Starting) {
                    com.interstellar.proxy.bg.BoxService.stop()
                }
            }

            // 删除的是激活订阅 → 激活项已顺延,重建配置并热重载
            wasActive -> refreshProxyConfig()
        }
        refreshStaticGroups()
        _subscriptions.value = SubscriptionRepository.subscriptions.toList()
        _activeSubscriptionId.value = SubscriptionRepository.activeSubscriptionId
        _mixSubscriptionIds.value = Settings.mixSubscriptionIds
    }

    fun activateSubscription(id: String) {
        if (id == _activeSubscriptionId.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _busy.value = true
            val start = instanceSnapshot()
            val previousId = SubscriptionRepository.activeSubscriptionId
            val activeBefore = ConfigStore.readActiveConfig()
            val ownerBefore = ConfigStore.readActiveConfigOwner()
            val targetName = SubscriptionRepository.get(id)?.name ?: id
            val previousName = SubscriptionRepository.get(previousId)?.name ?: previousId
            try {
                // Build and validate the candidate BEFORE the switch. Naming the new profile first
                // and only then discovering that its config cannot run is what made the active
                // card, the file on disk and the running Box name three different profiles.
                val candidate = SubscriptionRepository.buildActiveConfig(
                    activeId = id,
                    mixEnabled = Settings.mixEnabled,
                    mixIds = Settings.mixSubscriptionIds,
                    commit = false,
                )
                if (candidate.content == null) {
                    // Nothing was committed, so the active slot, the file and the Box still name
                    // the previous subscription; only the refusal is new.
                    showToast(
                        str(
                            com.interstellar.proxy.R.string.vm_activate_refused,
                            targetName,
                            candidate.error ?: str(com.interstellar.proxy.R.string.vm_config_update_failed),
                            previousName,
                        ),
                        UiToast.Kind.Error,
                    )
                    return@launch
                }
                // Commit order: name the profile, then install its config. A reader that observes
                // the new id can only ever observe the config that belongs to it.
                SubscriptionRepository.activeSubscriptionId = id
                _activeSubscriptionId.value = id
                val revision = ConfigStore.writeActiveConfig(candidate.content, candidate.ownerId ?: id)
                refreshStaticGroups()
                if (_status.value != Status.Started && _status.value != Status.Starting) {
                    showToast(str(com.interstellar.proxy.R.string.vm_config_saved), UiToast.Kind.Success)
                    return@launch
                }
                waitForStartSettle()
                // The switch ITSELF changes the active id, so the identity to hold the reload to is
                // the one this method just committed: same new id, same mix pool, same engine, and
                // exactly the revision written above. Comparing against the pre-switch snapshot
                // would refuse every activation - which is what left the UI on B while the Box kept
                // running A's config, with the old Box answering B's provider refresh.
                val committed = start.copy(activeSubscriptionId = id, configRevision = revision)
                if (!SubscriptionUpdateCoordinator.stillOwns(committed, instanceSnapshot(), revision)) {
                    showToast(
                        str(com.interstellar.proxy.R.string.vm_config_apply_superseded),
                        UiToast.Kind.Error,
                    )
                    return@launch
                }
                when (val outcome = reloadVerdict(revision)) {
                    is ReloadOutcome.Applied ->
                        showToast(str(com.interstellar.proxy.R.string.vm_config_reloaded), UiToast.Kind.Success)

                    is ReloadOutcome.Failed -> {
                        // The core refused the candidate. Recovery is CAS-guarded: if another
                        // activation/write committed a newer config while this reload was in flight,
                        // nothing is restored and the newer state stays exactly as it is.
                        val recovery = recoverRefusedReload(
                            ActiveConfigRecovery.FailedCandidate(
                                committedRevision = revision,
                                committedOwner = candidate.ownerId ?: id,
                                previousConfig = activeBefore,
                                previousOwner = ownerBefore,
                                rawOwnerId = null,
                                committedRawBody = null,
                                previousRawBody = null,
                            ),
                            outcome.error,
                        )
                        if (recovery == RecoveryOutcome.Restored) {
                            // Only now, and only while the UI still names the candidate, put the
                            // previous profile back: the config CAS above already proved the store
                            // was still the candidate this operation wrote.
                            if (SubscriptionRepository.activeSubscriptionId == id) {
                                SubscriptionRepository.activeSubscriptionId = previousId
                                _activeSubscriptionId.value = previousId
                            }
                            showToast(
                                str(
                                    com.interstellar.proxy.R.string.vm_activate_refused_restored,
                                    targetName,
                                    outcome.error ?: str(com.interstellar.proxy.R.string.vm_config_apply_failed),
                                    previousName,
                                ),
                                UiToast.Kind.Error,
                            )
                        } else if (recovery == RecoveryOutcome.Superseded) {
                            showToast(
                                str(com.interstellar.proxy.R.string.vm_config_apply_superseded),
                                UiToast.Kind.Error,
                            )
                        } else {
                            showToast(
                                str(
                                    com.interstellar.proxy.R.string.vm_activate_refused,
                                    targetName,
                                    outcome.error ?: str(com.interstellar.proxy.R.string.vm_config_apply_failed),
                                    previousName,
                                ),
                                UiToast.Kind.Error,
                            )
                        }
                    }

                    // No matching receipt: the Box's state is unknown. Leave the committed id and
                    // config alone (rolling them back would be an unverified second guess) and say
                    // the application was not confirmed.
                    is ReloadOutcome.Unconfirmed ->
                        showToast(
                            outcome.error ?: str(com.interstellar.proxy.R.string.vm_config_apply_unconfirmed),
                            UiToast.Kind.Error,
                        )

                    ReloadOutcome.Superseded ->
                        showToast(
                            str(com.interstellar.proxy.R.string.vm_config_apply_superseded),
                            UiToast.Kind.Error,
                        )
                }
            } finally {
                _busy.value = false
                _subscriptions.value = SubscriptionRepository.subscriptions.toList()
                _activeSubscriptionId.value = SubscriptionRepository.activeSubscriptionId
                _mixSubscriptionIds.value = Settings.mixSubscriptionIds
            }
        }
    }

    /**
     * Toggles mix mode. Enabling with no (valid) checks defaults to every
     * subscription, so the pool is never silently empty on first use.
     */
    fun setMixEnabled(enabled: Boolean) {
        if (enabled == _mixEnabled.value) return
        if (enabled &&
            Settings.mixSubscriptionIds.none { id -> SubscriptionRepository.get(id) != null }
        ) {
            Settings.mixSubscriptionIds =
                SubscriptionRepository.subscriptions.map { it.id }.toSet()
            _mixSubscriptionIds.value = Settings.mixSubscriptionIds
        }
        Settings.mixEnabled = enabled
        _mixEnabled.value = enabled
        applyPoolChange()
    }

    /** Checks / unchecks one subscription in the mix pool; at least one stays checked. */
    fun toggleMixSubscription(id: String) {
        if (!_mixEnabled.value) return
        val current = _mixSubscriptionIds.value
        if (id in current && current.size <= 1) {
            _message.value = str(com.interstellar.proxy.R.string.vm_keep_one_sub)
            return
        }
        val next = if (id in current) current - id else current + id
        Settings.mixSubscriptionIds = next
        _mixSubscriptionIds.value = next
        applyPoolChange()
    }

    /** Rebuilds the config from the new pool and hot-reloads the running core. */
    private fun applyPoolChange() {
        // refreshProxyConfig regenerates from the new pool and reloads the core
        refreshProxyConfig()
    }

    fun clearMessage() {
        _message.value = null
    }

    private fun urlHost(url: String): String = runCatching {
        java.net.URI(url).host ?: url
    }.getOrDefault(url)
}
