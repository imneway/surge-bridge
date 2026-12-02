package io.nekohasekai.sfa.bg

import android.os.SystemClock
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.sfa.surge.FailoverDecision
import io.nekohasekai.sfa.surge.SmartGroupConfig
import io.nekohasekai.sfa.surge.SmartGroupDecision
import io.nekohasekai.sfa.surge.SurgeConverter
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Lives in the VPN service, not the activity. Native HTTPS probes use each actual outbound. */
class FailoverController(
    private val enabledGroups: List<String>,
    private val smartGroups: List<SmartGroupConfig> = emptyList(),
) : CommandClient.Handler {
    companion object {
        private val mutableStatus = MutableStateFlow("{}")
        val status = mutableStatus.asStateFlow()
        fun report() = JSONObject(mutableStatus.value)

        private val mutableSmartStatus = MutableStateFlow("{}")
        val smartStatus = mutableSmartStatus.asStateFlow()
        fun smartReport() = JSONObject(mutableSmartStatus.value)
    }

    private data class Member(val tag: String, val time: Long)
    private data class Group(val selected: String, val members: List<Member>)
    private data class SmartMember(val tag: String, val time: Long, val delay: Int)
    private data class SmartSnapshot(val selected: String, val members: List<SmartMember>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = CommandClient(scope, listOf(CommandClient.ConnectionType.Groups, CommandClient.ConnectionType.ClashMode), this, localOnly = true)

    @Volatile private var groups = emptyMap<String, Group>()

    @Volatile private var smartSnapshots = emptyMap<String, SmartSnapshot>()

    @Volatile private var mode = "Rule"

    @Volatile private var connected = false

    @Volatile private var deviceIdle = false

    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private val decisions = enabledGroups.associateWith { FailoverDecision() }
    private val smartConfigs = smartGroups.associateBy { it.tag }
    private val smartUpdateSignal = Channel<Unit>(Channel.CONFLATED)
    private val smartWakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val smartProbingActive = AtomicBoolean(false)
    private val reactiveLock = Any()
    private var reactiveEvalJob: Job? = null
    private val smartStatusMap = ConcurrentHashMap<String, JSONObject>()

    fun setDeviceIdle(idle: Boolean) {
        deviceIdle = idle
        if (!idle) smartWakeSignal.trySend(Unit)
    }

    override fun onConnected() {
        connected = true
        smartWakeSignal.trySend(Unit)
    }

    override fun onDisconnected() {
        connected = false
    }

    override fun initializeClashMode(modeList: List<String>, currentMode: String) {
        val wasDirect = mode.equals("Direct", true)
        if (mode != currentMode) epoch.incrementAndGet()
        mode = currentMode
        if (wasDirect && !currentMode.equals("Direct", true)) smartWakeSignal.trySend(Unit)
    }

    override fun updateClashMode(newMode: String) {
        val wasDirect = mode.equals("Direct", true)
        if (mode != newMode) epoch.incrementAndGet()
        mode = newMode
        if (wasDirect && !newMode.equals("Direct", true)) smartWakeSignal.trySend(Unit)
    }

    override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
        syncResolverGroups(newGroups)
        if (smartConfigs.isNotEmpty()) {
            val previousSmart = smartSnapshots
            val nextSmart = linkedMapOf<String, SmartSnapshot>()
            for (group in newGroups) {
                if (group.tag !in smartConfigs) continue
                val members = mutableListOf<SmartMember>()
                val iterator = group.items
                while (iterator.hasNext()) {
                    val item = iterator.next()
                    members.add(SmartMember(item.tag, item.urlTestTime, item.urlTestDelay))
                }
                nextSmart[group.tag] = SmartSnapshot(group.selected, members)
            }
            smartSnapshots = nextSmart
            val metricsChanged = nextSmart.any { (tag, snap) -> previousSmart[tag]?.members != snap.members }
            if (metricsChanged) {
                smartUpdateSignal.trySend(Unit)
                if (!smartProbingActive.get()) scheduleReactiveSmartEvaluation()
            }
        }
        val previous = groups
        val updated = newGroups.filter {
            it.selectable && !SurgeConverter.isInternalGroup(it.tag) && it.tag !in smartConfigs
        }.associate { group ->
            val members = mutableListOf<Member>()
            val iterator = group.items
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.tag != "DIRECT") members.add(Member(item.tag, item.urlTestTime))
            }
            group.tag to Group(group.selected, members)
        }
        if (updated.any { (tag, group) -> previous[tag]?.selected != group.selected }) epoch.incrementAndGet()
        groups = updated
    }

    /**
     * Keeps each hidden `surge-resolver-<group>` selector on the node its group selected, so proxy-side DNS
     * never follows a group onto DIRECT. Idempotent: a converged state issues no command.
     */
    private fun syncResolverGroups(newGroups: List<OutboundGroup>) {
        val byTag = newGroups.associateBy { it.tag }
        val prefix = "${SurgeConverter.RESOLVER_GROUP}-"
        for (mirror in newGroups) {
            if (!mirror.tag.startsWith(prefix)) continue
            val source = byTag[mirror.tag.removePrefix(prefix)] ?: continue
            if (source.selected == "DIRECT") continue
            val desired = if (byTag.containsKey(prefix + source.selected)) prefix + source.selected else source.selected
            if (mirror.selected == desired) continue
            val members = mutableListOf<String>()
            val iterator = mirror.items
            while (iterator.hasNext()) members.add(iterator.next().tag)
            if (desired !in members) continue
            scope.launch { runCatching { Libbox.newStandaloneCommandClient().selectOutbound(mirror.tag, desired) } }
        }
    }

    fun start() {
        // The group subscription also drives resolver mirroring and smart groups, so it connects regardless of failover settings.
        client.connect()
        if (smartConfigs.isEmpty()) {
            mutableSmartStatus.value = "{}"
        } else {
            startSmartLoop()
        }
        if (enabledGroups.isEmpty()) {
            mutableStatus.value = "{}"
            return
        }
        startFailoverLoop()
    }

    private fun startFailoverLoop() {
        scope.launch {
            delay(3000)
            while (isActive) {
                if (!connected || mode.equals("Direct", true)) {
                    decisions.values.forEach { it.reset() }
                    publishAll(if (connected) "paused_direct" else "waiting_for_core")
                    if (!connected) client.connect()
                    delay(5000)
                    continue
                }
                val snapshot = groups
                if (enabledGroups.all { snapshot[it]?.selected == "DIRECT" }) {
                    decisions.values.forEach { it.reset() }
                    publishAll("paused_manual_direct")
                    delay(5000)
                    continue
                }
                val roundEpoch = epoch.get()
                val started = System.currentTimeMillis() / 1000 + 1
                // A new second prevents a previous probe in the same second counting as fresh.
                delay(1100)
                if (!connected || epoch.get() != roundEpoch || mode.equals("Direct", true)) continue
                val requested = enabledGroups.mapNotNull { snapshot[it] }.filter { it.selected != "DIRECT" }.flatMap { it.members }.map { it.tag }.distinct()
                var accepted = true
                for (tag in requested) {
                    ensureActive()
                    if (epoch.get() != roundEpoch || mode.equals("Direct", true)) {
                        accepted = false
                        break
                    }
                    if (runCatching { Libbox.newStandaloneCommandClient().urlTest(tag) }.isFailure) accepted = false
                }
                publishAll("probing")
                // Native URLTest is asynchronous. A round has a bounded wait and only fresh
                // successful observations qualify. Missing/expired results are probe timeouts.
                delay(35_000)
                ensureActive()
                if (accepted && connected && epoch.get() == roundEpoch && !mode.equals("Direct", true)) {
                    val result = JSONObject()
                    for (tag in enabledGroups) {
                        val before = snapshot[tag] ?: continue
                        val current = groups[tag] ?: continue
                        if (before.selected != current.selected) {
                            decisions.getValue(tag).reset()
                            continue
                        }
                        val healthy = current.members.filter { it.time >= started }.map { it.tag }.toSet()
                        val decision = decisions.getValue(tag).evaluate(current.selected, current.members.map { it.tag }, healthy, SystemClock.elapsedRealtime())
                        val entry = JSONObject().put("reason", decision.reason).put("failedRounds", decision.failures)
                            .put("selected", current.selected).put("checkedAt", System.currentTimeMillis())
                        if (decision.next != null) {
                            ensureActive()
                            if (runCatching { Libbox.newStandaloneCommandClient().selectOutbound(tag, decision.next) }.isSuccess) {
                                entry.put("selected", decision.next)
                            } else {
                                decisions.getValue(tag).reset()
                                entry.put("reason", "selection_failed")
                            }
                        }
                        result.put(tag, entry)
                    }
                    mutableStatus.value = result.toString()
                } else {
                    decisions.values.forEach { it.reset() }
                    publishAll("probe_cancelled")
                }
                delay(25_000)
            }
        }
    }

    private fun scheduleReactiveSmartEvaluation() {
        val snapshot = smartSnapshots
        val allFresh = smartConfigs.values.all { config ->
            val snap = snapshot[config.tag] ?: return@all false
            val maxTime = snap.members.maxOfOrNull { it.time } ?: 0L
            maxTime > 0L && snap.members.all { it.time > 0L && maxTime - it.time <= 10L }
        }
        val waitMs = if (allFresh) 200L else 2000L
        synchronized(reactiveLock) {
            reactiveEvalJob?.cancel()
            reactiveEvalJob = scope.launch {
                delay(waitMs)
                if (!connected || deviceIdle || mode.equals("Direct", true) || smartProbingActive.get()) return@launch
                val nowSec = System.currentTimeMillis() / 1000
                for (config in smartConfigs.values) {
                    val current = smartSnapshots[config.tag] ?: continue
                    val delays = current.members
                        .filter { it.delay > 0 && it.time > 0L && nowSec - it.time <= config.intervalSeconds + 60L }
                        .associate { it.tag to it.delay }
                    applySmartDecision(config, current.selected, delays)
                }
            }
        }
    }

    private fun startSmartLoop() {
        val nextDue = mutableMapOf<String, Long>()
        val initialNow = SystemClock.elapsedRealtime()
        // Allow the hidden urltest probe's PostStart check to complete first before scheduling periodic rounds.
        smartConfigs.values.forEach { config ->
            nextDue[config.tag] = initialNow + 15_000L
        }
        scope.launch {
            while (isActive) {
                if (!connected || deviceIdle || mode.equals("Direct", true)) {
                    val reason = when {
                        !connected -> "waiting_for_core"
                        deviceIdle -> "paused_idle"
                        else -> "paused_direct"
                    }
                    publishAllSmart(reason)
                    if (!connected) client.connect()
                    withTimeoutOrNull(5000L) { smartWakeSignal.receive() }
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val due = smartConfigs.values.filter { (nextDue[it.tag] ?: 0L) <= now }
                if (due.isEmpty()) {
                    val sleepMs = (nextDue.values.minOrNull()?.minus(now) ?: 5000L).coerceIn(500L, 5000L)
                    withTimeoutOrNull(sleepMs) { smartWakeSignal.receive() }
                    continue
                }
                val nowSec = System.currentTimeMillis() / 1000
                val needProbe = mutableListOf<SmartGroupConfig>()
                for (config in due) {
                    val snap = smartSnapshots[config.tag]
                    val freshWindow = (config.intervalSeconds / 2).coerceAtLeast(15).toLong()
                    val alreadyFresh = snap != null &&
                        snap.members.size == config.members.size &&
                        snap.members.all { it.time > 0L && nowSec - it.time in 0L..freshWindow }
                    if (alreadyFresh) {
                        nextDue[config.tag] = now + config.intervalSeconds * 1000L
                    } else {
                        needProbe.add(config)
                    }
                }
                if (needProbe.isEmpty()) continue
                runSmartProbeRound(needProbe)
                val after = SystemClock.elapsedRealtime()
                for (config in needProbe) {
                    nextDue[config.tag] = after + config.intervalSeconds * 1000L
                }
            }
        }
    }

    private suspend fun runSmartProbeRound(configs: List<SmartGroupConfig>) {
        smartProbingActive.set(true)
        synchronized(reactiveLock) {
            reactiveEvalJob?.cancel()
            reactiveEvalJob = null
        }
        try {
            val beforeTimes = configs.associate { config ->
                config.tag to (smartSnapshots[config.tag]?.members?.associate { it.tag to it.time } ?: emptyMap())
            }
            val startedSec = System.currentTimeMillis() / 1000 + 1
            delay(1100)
            if (!connected || deviceIdle || mode.equals("Direct", true)) return
            while (smartUpdateSignal.tryReceive().isSuccess) {
                // Drain stale update signals from earlier rounds.
            }
            val probed = mutableListOf<SmartGroupConfig>()
            for (config in configs) {
                currentCoroutineContext().ensureActive()
                if (!connected || deviceIdle || mode.equals("Direct", true)) return
                if (runCatching { Libbox.newStandaloneCommandClient().urlTest(config.probeTag) }.isSuccess) {
                    probed.add(config)
                }
            }
            if (probed.isEmpty()) return
            // sing-box URLTest uses TCPTimeout (15s); wake immediately once all members report.
            val deadline = SystemClock.elapsedRealtime() + 17_000L
            while (currentCoroutineContext().isActive) {
                if (!connected || deviceIdle || mode.equals("Direct", true)) return
                val allDone = probed.all { config ->
                    val snap = smartSnapshots[config.tag] ?: return@all false
                    val prior = beforeTimes[config.tag].orEmpty()
                    config.members.all { memberTag ->
                        val item = snap.members.firstOrNull { it.tag == memberTag }
                        item != null && (
                            (item.time >= startedSec && item.delay > 0) ||
                                (item.time == 0L && (prior[memberTag] ?: 0L) > 0L)
                            )
                    }
                }
                if (allDone) break
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) break
                withTimeoutOrNull(remaining.coerceAtMost(1000L)) {
                    smartUpdateSignal.receive()
                }
            }
            if (!connected || deviceIdle || mode.equals("Direct", true)) return
            for (config in probed) {
                val snap = smartSnapshots[config.tag] ?: continue
                val delays = snap.members
                    .filter { it.delay > 0 && it.time >= startedSec - 20L }
                    .associate { it.tag to it.delay }
                applySmartDecision(config, snap.selected, delays)
            }
        } finally {
            smartProbingActive.set(false)
        }
    }

    private suspend fun applySmartDecision(config: SmartGroupConfig, current: String, delays: Map<String, Int>) {
        val decision = SmartGroupDecision.evaluate(config, current, delays)
        var selected = current
        var reason = decision.reason
        if (decision.next != null) {
            if (runCatching { Libbox.newStandaloneCommandClient().selectOutbound(config.tag, decision.next) }.isSuccess) {
                selected = decision.next
            } else {
                reason = "selection_failed"
            }
        }
        val delaysJson = JSONObject()
        delays.forEach { (k, v) -> delaysJson.put(k, v) }
        val scoresJson = JSONObject()
        decision.scores.forEach { (k, v) -> scoresJson.put(k, v) }
        val weightsJson = JSONObject()
        config.weights.forEach { (k, v) -> weightsJson.put(k, v) }
        smartStatusMap[config.tag] = JSONObject()
            .put("selected", selected)
            .put("reason", reason)
            .put("best", decision.best ?: JSONObject.NULL)
            .put("delays", delaysJson)
            .put("scores", scoresJson)
            .put("weights", weightsJson)
            .put("checkedAt", System.currentTimeMillis())
        publishSmartStatus()
    }

    private fun publishAll(reason: String) {
        mutableStatus.value = JSONObject().apply { enabledGroups.forEach { put(it, JSONObject().put("reason", reason)) } }.toString()
    }

    private fun publishAllSmart(reason: String) {
        smartConfigs.keys.forEach { tag ->
            val current = smartSnapshots[tag]?.selected ?: ""
            smartStatusMap[tag] = JSONObject().put("selected", current).put("reason", reason)
        }
        publishSmartStatus()
    }

    private fun publishSmartStatus() {
        mutableSmartStatus.value = JSONObject().apply {
            smartStatusMap.forEach { (tag, entry) -> put(tag, entry) }
        }.toString()
    }

    fun close() {
        synchronized(reactiveLock) {
            reactiveEvalJob?.cancel()
            reactiveEvalJob = null
        }
        scope.cancel()
        client.disconnect()
        mutableStatus.value = "{}"
        mutableSmartStatus.value = "{}"
    }
}
