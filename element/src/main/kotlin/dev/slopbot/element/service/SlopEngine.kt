package dev.slopbot.element.service

import dev.slopbot.api.slop.PlayItem
import dev.slopbot.api.slop.SlopEngineService
import dev.slopbot.api.slop.SlopSnapshot
import dev.slopbot.api.slop.SlopSummary
import dev.slopbot.api.slop.SlopTriggerEvent
import dev.slopbot.element.dao.SlopAssetDao
import dev.getelements.elements.sdk.ElementSupplier
import dev.slopbot.element.dao.SlopDao
import dev.slopbot.element.dao.SlopHistoryDao
import dev.slopbot.element.dao.SlopReactionDao
import dev.slopbot.element.dao.SlopModification
import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.model.BuildMetrics
import dev.slopbot.element.engine.CooldownRegistry
import dev.slopbot.element.engine.FirstEverTracker
import dev.slopbot.element.engine.FloodCap
import dev.slopbot.element.engine.QualifiedPlays
import dev.slopbot.element.engine.ReactionRateCap
import dev.slopbot.element.engine.RegistryEntry
import dev.slopbot.element.engine.SlopBouncer
import dev.slopbot.element.engine.SlopConfig
import dev.slopbot.element.engine.SlopEvents
import dev.slopbot.element.engine.SlopMetaParser
import dev.slopbot.element.engine.SlopNamer
import dev.slopbot.element.engine.SlopReferenceScanner
import dev.slopbot.element.engine.TriggerEngine
import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.Remark
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopAsset
import dev.slopbot.element.model.SlopPlay
import dev.slopbot.element.model.SlopReaction
import dev.slopbot.element.model.Trigger
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlin.collections.ArrayDeque
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A queued redemption item (the review trail). */
/** The queue-item states — CONSTANTS, not scattered strings (the designer's
 * ruling): the wire values stay stable (the persisted buildState's history
 * and the frontend's display map both key on them), and the user-facing
 * labels render per "The Workshop Page — Design" (Queued / Generating /
 * Pending Approval / Failed). */
object QueueStatus {
    const val PENDING = "pending"           // the redeem-review lane (pre-existing)
    const val PRESENTED = "presented"       // the redeem-review lane (pre-existing)
    const val QUEUED = "buildqueued"        // waiting for the pod to begin work
    const val GENERATING = "generating"     // the pod's driver took the brief
    const val COMPLETE = "complete"         // built — Pending Approval (vanishes only on review)
    const val FAILED = "failed"
    const val REJECTED = "rejected"
    const val REMOVED = "removed"
}

/** The regenerate ruling (2026-12-08): within the mulligan grace window of a
 *  build, up to MAX_MULLIGANS regenerations are free; beyond either bound,
 *  each regeneration bills the streamer's slop account like a fresh build. */
const val MULLIGAN_GRACE_MS = 10 * 60 * 1000L
const val MAX_MULLIGANS = 5

data class QueueItem(
    var id: String = "",
    var at: Long = 0,
    var user: Participant? = null,
    var input: String = "",
    var rewardId: String? = null,
    var rewardTitle: String? = null,
    var rewardCost: Long = 0,
    var redemptionId: String? = null,
    var synthetic: Boolean = false,
    var status: String = QueueStatus.PENDING,
    var model: String = "",
    var target: Target? = null,
    var reason: String? = null,
    /** The workshop's per-build overrides (moderationLevel/model/agentNotes/maxSeconds). */
    var overrides: Map<String, Any?>? = null,

    /** The slop this build produced (set at buildDone — the metrics linkage). */
    var slopName: String? = null,

    /** When the build completed (the totalMs's endpoint). */
    var doneAt: Long? = null,

    /** The build's cost/metrics (admin-only — see BuildMetrics). */
    var metrics: BuildMetrics? = null,

    /** Did this build actually BURN a token? (The 2026-12-09 economy fix:
     *  the credit-back lands ONLY when a burn did — an unbilled build can
     *  never mint +1 back, which is how the wallet once ran backwards.) */
    var billed: Boolean = false,
) {
    data class Target(var name: String = "", var mode: String = "")
}

/** The play on the stage, or queued for it. */
data class CurrentPlay(
    var playId: String = "",
    var name: String = "",
    var title: String = "",
    var author: String = "",
    var startedAt: Long = 0,
    var chained: Boolean = false,
    var via: String = "",
    var redeem: QueueItem? = null,
    var triggerEvent: SlopTriggerEvent? = null,
    /** The FIRST play of this slop in its approved state — the fanfare
     *  ("New Slop Unlocked", the 2026-12-09 ruling) rides the bundle. */
    var firstPlay: Boolean = false,
    /** The event the QUALIFIED-PLAY credit is evaluated against. For a
     *  trigger play this is the dispatch event; a cameo inherits its parent's
     *  event (the design's rule); manual/resume plays carry null. Kept apart
     *  from [triggerEvent] so a cameo never receives the parent's event in
     *  its runtime `ctx.trigger`. */
    var creditEvent: SlopTriggerEvent? = null,
    /** Whether this play already finalized its credit decision (a bundle fetch
     *  and the end report both finalize; the first one wins). */
    var creditFinalized: Boolean = false,
    /** Whether the finalized decision credited (carried across a pause/resume). */
    var credited: Boolean = false,
    /** The play rode a public-slop trigger assignment (the using channel's binding). */
    var viaBinding: Boolean = false,
)

/** The generation slot — one build at a time. `lastActivity` rides the
 * watchdog: every agent MCP tool call refreshes it (the driver's builds.next
 * polling does NOT — it's the pod's keepalive, not the agent's work). */
data class Generation(var itemId: String, var startedAt: Long, var text: String?, var model: String?, var lastActivity: Long = startedAt)

/**
 * The slop engine — the ELM's control-plane state machine, ported from the
 * reference `lib/slop.js`. All durable state writes through the DAO layer
 * (the DB is the authority); the in-memory state here mirrors the reference.
 */
@Singleton
class SlopEngine @Inject constructor(
    private val slopDao: SlopDao,
    private val reactionDao: SlopReactionDao,
    private val assetDao: SlopAssetDao,
    private val historyDao: SlopHistoryDao,
    val events: SlopEvents,
    val config: SlopConfig,
    // The commerce ops resolve PER CALL (per-request construction inside the
    // caller's scope — the singleton engine must not hold a frozen one).
    private val commerceProvider: jakarta.inject.Provider<SlopCommerce>,
    private val commerceScopes: SlopCommerceScopes,
    private val userDao: dev.getelements.elements.sdk.dao.UserDao,
) : SlopEngineService {

    /** The fresh commerce ops for this call — constructed inside the system scope (the platform's providers demand SUPERUSER at construction). */
    private fun commerce(block: (SlopCommerce) -> Boolean): Boolean = commerceScopes.asSystem(block)

    // --- the reaction write cap (the slop-reactions design, pass 2) -----------
    // 10 reaction writes (casts, switches, clears) per user per minute —
    // best-effort and in-memory (the FloodCap's posture): spamming the
    // switch button stays cheap to absorb, never a denial-of-tally.
    private val reactionCap = ReactionRateCap()

    // The watchdog timer: the generation watchdog (the stale-slot check)
    // only ran when startNextBuild was CALLED — a stuck build with nothing
    // new queued never failed (seen live: a build sat "generating"
    // forever). Sweep every 60s.
    private val watchdogTimer: java.util.Timer = java.util.Timer("slop-watchdog", true).apply {
        schedule(object : java.util.TimerTask() {
            override fun run() {
                // Throwable, not Exception: a single escaped Error would
                // terminate the Timer thread silently and every future sweep
                // with it (seen live via the credit-back's scope bootstrap).
                try { startNextBuild(); persistBuildState() } catch (e: Throwable) { log.warn("the watchdog sweep failed: {}", e.toString()) }
            }
        }, 60_000L, 60_000L)
    }

    private val log = org.slf4j.LoggerFactory.getLogger(SlopEngine::class.java)

    // The pod dispatcher (Pod Boot Mechanics): the first queued slop and the
    // stream-live notice both fire it. Fail-open — a build never blocks on a
    // dispatch failure; the lease is best-effort.
    private val podRegistry: SlopPodRegistry? by lazy {
        try {
            ElementSupplier.getElementLocal(SlopEngine::class.java).get()
                .getServiceLocator().getInstance(SlopPodRegistry::class.java)
        } catch (e: Exception) {
            log.warn("pod registry unavailable — dispatch disabled: {}", e.toString())
            null
        }
    }

    private fun maybeDispatchPod(streamerLogin: String?, mode: String, reason: String) {
        if (streamerLogin.isNullOrBlank()) return
        try {
            val r = podRegistry?.dispatch(streamerLogin, mode, reason)
            if (r?.get("dispatched") == true) {
                log.info("pod dispatched for {} ({}): conductor={}, podToken delivered via the dispatch env",
                    streamerLogin, reason, r["conductor"])
                if (r["conductor"]?.let { c -> (c as? Map<*, *>)?.containsKey("error") } == true)
                    log.warn("the Conductor call failed inside the dispatch: {}", r["conductor"])
            }
        } catch (e: Exception) {
            log.warn("pod dispatch failed (the build keeps waiting)", e)
        }
    }

    private fun now(): Long = System.currentTimeMillis()
    private val random = java.util.Random()

    private val registered = ConcurrentHashMap<String, RegistryEntry>()
    private val sourceCache = ConcurrentHashMap<String, String>()

    private val queue = LinkedHashMap<String, QueueItem>()
    private val history = ArrayDeque<QueueItem>()
    private val buildQueue = ArrayDeque<String>()
    private var generation: Generation? = null

    // The build-state durability: the engine's queue/slot state rides the
    // config store, because EVERY element deploy bumps the version and
    // reloads the element — an in-memory-only queue burned the user's charge
    // silently on every deploy (seen live: a mid-build reload emptied the
    // queue; the charge vanished with no mulligan). The generation slot
    // reopens on boot with a fresh idle window — the POD's driver re-takes
    // the brief via builds.next and a fresh agent rebuilds it.
    init { rehydrateBuildState() }

    private val playQueue = ArrayDeque<CurrentPlay>()
    @Volatile
    var paused = false
        private set
    private var pausedPlay: CurrentPlay? = null
    private var currentPlay: CurrentPlay? = null

    @Volatile
    var overlaySeenAt: Long = now()
        private set

    /** Stream state, as noticed by the worker's ingestion surface. */
    @Volatile
    var streamLive: Boolean = false
        private set

    @Volatile
    var ircLastTrafficAt: Long = 0

    @Volatile
    var ircConnected: Boolean = false

    private val seq = AtomicLong(0)

    val cooldowns = CooldownRegistry(this::now)
    /** Cooldowns of trigger ASSIGNMENTS — keyed `channel/slop`, isolated per
     *  channel so one channel's plays never cool the slop elsewhere. */
    val bindingCooldowns = CooldownRegistry(this::now)
    val seenUsers = FirstEverTracker()
    val floodCap = FloodCap(this::now)

    // The boot registry load — the store is the authority. loadRegistry()
    // previously had NO CALLER: a fresh element process served an EMPTY
    // registry until a new create happened in-process, so every deploy
    // blanked the dashboard's gallery (seen live — the registry showed one
    // slop, the one created post-boot, while the DB held 21). The init sits
    // AFTER every property register() touches (registered, sourceCache,
    // cooldowns — Kotlin's declaration order).
    init {
        try {
            loadRegistry()
            log.info("the registry loaded at boot: {} slops", registered.size)
        } catch (e: Throwable) {
            log.warn("the boot registry load failed: {}", e.toString())
        }
    }

    // --- registration ------------------------------------------------------------

    /**
     * Builds the registry entry for a Slop record and caches its source — the
     * reference's `register` (the store write-through happens in the caller).
     */
    fun register(doc: Slop): RegistryEntry {
        val code = slopDao.readSource(doc.name) ?: ""
        val meta = SlopMetaParser.metaOf(code)
        val short = SlopNamer.shortName(doc.name, meta.author)
        val entry = RegistryEntry(
            id = doc.id.toString(),
            name = doc.name,
            title = doc.displayName,
            author = meta.author ?: "anonymous",
            short = short,
            summary = doc.metadata.summary,
            controls = doc.metadata.controls,
            moderationLevel = doc.metadata.moderationLevel,
            nsfw = doc.nsfw,
            triggers = mergedTriggers(doc, code),
            cooldownSeconds = doc.cooldownSeconds,
            cooldownUntil = cooldowns.of(doc.name).until,
            slopCommand = doc.slopCommand,
            pending = doc.moderation == Slop.MODERATION_PENDING,
            moderation = doc.moderation,
            creator = doc.creator,
            streamer = doc.streamer,
            createdAt = doc.timestamp,
            playCount = doc.playCount,
            buildSeconds = doc.buildMetrics?.totalSeconds,
            visibility = doc.visibility,
            publishedAt = doc.publishedAt,
            qualifiedPlays = doc.qualifiedPlays,
            qualifiedPlays7d = doc.qualifiedPlays7d,
            qualifiedPlays30d = doc.qualifiedPlays30d,
            lastQualifiedAt = doc.lastQualifiedAt,
            assignmentCount = doc.assignmentCount,
            reactionCount = doc.reactionCount,
        )
        registered[doc.name] = entry
        sourceCache[doc.name] = code
        if (doc.cooldownSeconds > 0) cooldowns.setDuration(doc.name, doc.cooldownSeconds)
        seedOwnerBinding(doc, code)
        return entry
    }

    /**
     * The unified-trigger migration (2026-12-10), run per registration so it
     * covers boot, tests, and every later re-register: if this slop's owner
     * has no channel binding yet and the record carries saved triggers, the
     * record's list becomes the owner's binding — nothing lost, and the
     * owner's editor is the same binding editor everyone gets. Idempotent:
     * an existing binding is never touched.
     */
    private fun seedOwnerBinding(doc: Slop, code: String) {
        try {
            val owner = doc.streamer?.login ?: return
            if (slopDao.findBinding(owner, doc.name) != null) return
            // Only SAVED streamer triggers seed the owner's binding — the
            // auto-slug (mergedTriggers' synthetic !{slug} for a bare slop)
            // is a proposal, not a saved list; a bare slop gets no binding
            // until the owner saves triggers through the binding editor.
            val saved = savedTriggers(doc)
            if (saved.isEmpty()) return
            val binding = dev.slopbot.element.model.SlopBinding().apply {
                channel = owner
                slopId = doc.id.toHexString()
                slopName = doc.name
                this.triggers = saved.toMutableList()
                cooldownSeconds = doc.cooldownSeconds
                createdAt = now()
                updatedAt = now()
            }
            slopDao.putBinding(binding)
        } catch (e: Throwable) {
            log.warn("the owner-binding seed for {} failed: {}", doc.name, e.toString())
        }
    }

    /** Boot-time load — the store is the authority (`loadRegistry`).
     *  REJECTED slops stay in the registry (the 2026-12-07 ruling: glassed,
     *  re-approvable); hidden (soft-deleted) slops stay out of every
     *  user-facing surface — the record is retained, never erased. The heart
     *  repair sweep rides the boot (also the one-time migration: the legacy
     *  per-emote counters fold into the single heart count). */
    fun loadRegistry() {
        for (doc in slopDao.list()) {
            if (doc.hidden) continue
            register(doc)
        }
        repairHeartCaches()
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
    }

    fun registryEntry(name: String): RegistryEntry? = registered[name]

    fun registryNames(): Set<String> = registered.keys.toSet()

    // --- triggers ----------------------------------------------------------------

    /**
     * The streamer's saved set — the triggers in the record authored by the
     * streamer. A saved (even empty) list is the streamer's word; creator
     * proposals are re-derived from the source's meta at every registration.
     */
    private fun savedTriggers(doc: Slop): List<Trigger> = doc.triggers.filter { it.source == "streamer" }

    /**
     * The live trigger list of a slop: the streamer's saved set plus the
     * creator's meta.triggers proposal (gated by the allow-list, refreshed from
     * the source's meta at every (re)registration — an agent edit replaces its
     * earlier proposals; streamer entries survive untouched). A proposal the
     * streamer has already adopted is not re-appended. When nothing else is
     * specified, a default activation command rides along: "!<short-name>".
     */
    fun mergedTriggers(doc: Slop, code: String): List<Trigger> {
        val meta = SlopMetaParser.metaOf(code)
        val proposals: List<Any?> = if (meta.triggers is List<*>) meta.triggers else emptyList()
        val streamerList = savedTriggers(doc)
        val streamerHasSaved = doc.triggers.any { it.source == "streamer" }
        var effective = proposals
        if (proposals.isEmpty() && streamerList.isEmpty() && !streamerHasSaved) {
            val slug = SlopNamer.shortName(doc.name, meta.author)
                .lowercase()
                .replace(Regex("[^a-z0-9-]+"), "-")
                .replace(Regex("^-+|-+$"), "")
            if (slug.isNotEmpty()) {
                effective = listOf(mapOf("type" to "chat", "mode" to "word", "patterns" to listOf("!$slug")))
            }
        }

        fun keyOf(t: Trigger): String = listOf(
            t.type, t.mode, t.patterns, t.caseSensitive, t.who,
            t.minViewers, t.minBits, t.tier, t.minMonths, t.rewardId,
        ).toString()

        val adopted = streamerList.map { keyOf(it) }.toSet()
        val creator = mutableListOf<Trigger>()
        for (i in effective.indices) {
            val trigger = TriggerEngine.normalizeTrigger(effective[i], i, "creator") ?: continue // malformed — dropped, gate stays shut
            if (adopted.contains(keyOf(trigger))) continue // the streamer already took it
            if (!TriggerEngine.triggerAllowed(trigger, config.allowedTriggers())) {
                trigger.enabled = false
                trigger.held = true // "waiting on the registry allow-list" badge
            }
            creator.add(trigger)
        }
        return (streamerList + creator).take(TriggerEngine.MAX_TRIGGERS_PER_SLOP)
    }

    private fun triggersFor(entry: RegistryEntry): List<Trigger> = entry.triggers

    // The suspended state is RETIRED (the 2026-12-11 ruling: the per-channel
    // Enabled toggle is the trigger on/off, and the superuser deletes). The
    // MODERATION VERDICT gates dispatch — a rejected slop never fires.
    private fun eligibleForTrigger(entry: RegistryEntry): Boolean =
        !entry.pending && entry.moderation != Slop.MODERATION_REJECTED

    /**
     * An event arrived: find every slop whose triggers match (allow-list
     * respected), pick one at random, then play it — queued like `!slop`, or
     * immediate when the matched trigger says so. First-ever tracking (chat
     * and follow) marks the event `first` on the user's first-ever event.
     */
    override fun dispatchTrigger(event: SlopTriggerEvent): Boolean {
        if (event.synthetic.not() && (event.type == "follow" || event.type == "chat")) {
            if (!event.first && seenUsers.markSeen(event.type, event.userId)) event.first = true
        }
        class Candidate(val entry: RegistryEntry, val trigger: Trigger, val binding: dev.slopbot.element.model.SlopBinding?)
        val candidates = mutableListOf<Candidate>()
        // The unified-trigger ruling (2026-12-10): the triggers SEPARATED from
        // the slop — dispatch is BINDING-ONLY for every channel, the owner's
        // included. One mechanism, one code path, no duplicate data: the
        // playing channel's bindings (its own slops' rows and other channels'
        // assignments alike) are the only live trigger lists.
        val channel = playingChannel()
        if (channel != null) {
            for (binding in slopDao.listBindings(channel)) {
                if (!binding.enabled || binding.triggers.isEmpty()) continue
                val entry = registered[binding.slopName] ?: continue
                if (!eligibleForTrigger(entry)) continue  // moderation gates; visibility no longer has a private state
                val key = bindingKey(channel, binding.slopName)
                bindingCooldowns.setDuration(key, binding.cooldownSeconds)
                val cooled = bindingCooldowns.onCooldown(key)
                val matched = binding.triggers.find { trigger ->
                    if (!TriggerEngine.triggerAllowed(trigger, config.allowedTriggers())) return@find false
                    if (!TriggerEngine.triggerMatches(trigger, event)) return@find false
                    if (cooled && !trigger.bypassCooldown) return@find false
                    true
                }
                if (matched != null) candidates.add(Candidate(entry, matched, binding))
            }
        }
        if (candidates.isEmpty()) return false
        if (!floodCap.take(config.triggerDispatchesPerMinute(), this::noteBroadcast)) return false
        val pick = candidates[random.nextInt(candidates.size)]
        val via = "trigger: ${event.type}"
        val played = if (pick.trigger.dispatch == "immediate") {
            playImmediate(pick.entry.name, via, event, viaBinding = pick.binding != null)
        } else {
            play(pick.entry.name, via, chained = false, redeem = null, triggerEvent = event, viaBinding = pick.binding != null)
        }
        if (played) {
            // The play arms the cooldown window (unless this trigger bypasses it).
            if (!pick.trigger.bypassCooldown) {
                if (pick.binding != null) {
                    channel?.let { bindingCooldowns.arm(bindingKey(it, pick.entry.name)) }
                } else {
                    cooldowns.arm(pick.entry.name)
                }
            }
            broadcastCooldowns()
        }
        return played
    }

    private fun bindingKey(channel: String, slopName: String) = "$channel/$slopName"

    /**
     * The channel this engine is playing — the configured `channel`, else the
     * one tenant among the registered slops. Trigger assignments are scoped to
     * it: a binding belongs to the channel that saved it.
     */
    fun playingChannel(): String? {
        val configured = config.snapshot()["channel"]?.toString()?.trim().orEmpty()
        if (configured.isNotEmpty()) return configured
        return registered.values.mapNotNull { it.streamer?.login }.distinct().singleOrNull()
    }

    private fun noteBroadcast(text: String) {
        events.broadcast("note", mapOf("text" to text))
    }

    /**
     * Immediate dispatch (issue #4): the triggered slop takes the stage NOW —
     * the current one stops and goes back to the FRONT of the queue.
     */
    fun playImmediate(name: String, via: String, triggerEvent: SlopTriggerEvent?, viaBinding: Boolean = false): Boolean {
        val entry = registered[name] ?: return false
        if (!viaBinding && !manualPlayAllowed(name)) {
            events.broadcast("note", mapOf("text" to "${entry.title} plays here only through its triggers"))
            return false
        }
        if (entry.moderation == Slop.MODERATION_REJECTED) {
            events.broadcast("note", mapOf("text" to "${entry.title} is rejected — re-approve it to air"))
            return false
        }
        val busy = currentPlay
        if (busy != null) {
            currentPlay = null
            if (playQueue.size >= config.maxQueueDepth()) {
                events.broadcast(
                    "note",
                    mapOf("text" to "${busy.title} was interrupted for ${entry.title} — the queue is full, it won't resume"),
                )
            } else {
                // Redeem already aired at its original start — the resume is silent.
                // The interrupt keeps its own trigger event (it replays with its data).
                playQueue.addFirst(
                    CurrentPlay(
                        playId = busy.playId,
                        name = busy.name,
                        title = busy.title,
                        author = busy.author,
                        startedAt = busy.startedAt,
                        chained = busy.chained,
                        via = "resume",
                        redeem = null,
                        triggerEvent = busy.triggerEvent,
                    ),
                )
            }
            events.broadcast("stageclear", emptyMap())
        }
        // The first-play flag at REQUEST time (the 2026-12-09 ruling): the
        // immediate dispatch path bypasses play()'s gating, so the flag and
        // the counted bump are computed here identically.
        val firstCountedImmediate = entry.playCount == 0L && streamLive && entry.moderation == Slop.MODERATION_APPROVED
        if (streamLive && entry.moderation == Slop.MODERATION_APPROVED) slopDao.bumpPlay(name)
        if (paused) {
            // Frozen pipeline: the immediate lines up in front instead of forcing
            // through the pause — the streamer's freeze outranks any trigger.
            if (playQueue.size >= config.maxQueueDepth()) {
                events.broadcast("note", mapOf("text" to "the play queue is full"))
                return false
            }
            playQueue.addLast(
                CurrentPlay(
                    name = entry.name,
                    title = entry.title,
                    author = entry.author,
                    via = via,
                    triggerEvent = triggerEvent,
                    firstPlay = firstCountedImmediate,
                    creditEvent = triggerEvent,
                    viaBinding = viaBinding,
                ),
            )
            events.broadcast(
                "plays",
                mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to true, "pausedPlay" to pausedPlay),
            )
            events.broadcast("note", mapOf("text" to "${entry.title} queued — playback is paused"))
            return true
        }
        startPlay(entry, via, chained = false, redeem = null, triggerEvent = triggerEvent, firstPlay = firstCountedImmediate, viaBinding = viaBinding)
        return true
    }

    /**
     * The deck settings screen's matcher test — same server-side matcher, so
     * what the streamer sees is exactly what an event would hit.
     */
    override fun testTriggers(name: String, text: String): List<String> {
        val entry = registered[name] ?: return emptyList()
        val event = SlopTriggerEvent(type = "chat", text = text, login = "deck-test", mod = true, broadcaster = true)
        return triggersFor(entry).filter { TriggerEngine.triggerMatches(it, event) }.map { it.id }
    }

    override fun play(name: String, via: String, chained: Boolean): Boolean =
        play(name, via, chained, redeem = null, triggerEvent = null)

    /**
     * The full play path (deck buttons, `!slop`, cameos, trigger dispatches).
     * Cameos — `chained = true` — obey the cooldown window (a cameo can never
     * bypass it) and refuse a repeat of the slop already on stage; the chain
     * depth is 1: a cameo cannot chain further.
     */
    fun play(
        name: String,
        via: String,
        chained: Boolean,
        redeem: QueueItem?,
        triggerEvent: SlopTriggerEvent?,
        viaBinding: Boolean = false,
    ): Boolean {
        val entry = registered[name]
        if (entry == null) {
            events.broadcast("note", mapOf("text" to "no slop named $name"))
            return false
        }
        // The trigger-only gate: a public slop assigned to this channel plays
        // ONLY through its binding triggers — never from the deck or `!slop`.
        if (!viaBinding && !manualPlayAllowed(name)) {
            events.broadcast("note", mapOf("text" to "${entry.title} plays here only through its triggers"))
            return false
        }
        // The play-count ruling (the 2026-12-09): a play COUNTS only when
        // the streamer is LIVE and the slop is APPROVED. The first such
        // counted play of a freshly approved slop sets the firstPlay flag —
        // the bundle carries it and the overlay renders the fanfare.
        val firstCountedPlay = entry.playCount == 0L && streamLive && entry.moderation == Slop.MODERATION_APPROVED
        // A cameo inherits its parent play's credit event (the qualified-play
        // rule) — captured now, while the parent is still the current play.
        val inheritedCredit = if (chained) currentPlay?.creditEvent else null
        if (streamLive && entry.moderation == Slop.MODERATION_APPROVED) {
            slopDao.bumpPlay(name) // play statistics ride in the record (ticket 03)
        }
        // The moderation gates (the 2026-12-07 ruling): REJECTED slops stay
        // out of plays (glassed in the library, re-approvable); PENDING
        // slops haven't been cleared to air either.
        if (entry.moderation == Slop.MODERATION_REJECTED) {
            events.broadcast("note", mapOf("text" to "${entry.title} is rejected — re-approve it to air"))
            return false
        }
        if (entry.pending) {
            events.broadcast("note", mapOf("text" to "${entry.title} is awaiting approval"))
            return false
        }
        if (chained) {
            // Cameo rules: cooldowns apply, and the slop already on stage does
            // not cameo itself (no immediate repeats).
            if (cooldowns.onCooldown(name)) {
                events.broadcast("note", mapOf("text" to "${entry.title} is cooling down"))
                return false
            }
            if (currentPlay?.name == name) {
                events.broadcast("note", mapOf("text" to "${entry.title} is already playing"))
                return false
            }
        }
        // A stalled stage (overlay closed → no fuse report) auto-advances, so the
        // queue can't deadlock behind a play that ended nobody-knows-when.
        val busy = currentPlay
        if (busy != null && now() - busy.startedAt > (config.maxSlopSeconds() + 15) * 1000L) {
            playEnded(busy.name, busy.playId)
        }
        if (currentPlay != null || paused) {
            // The stage is busy — the request lines up instead of replacing. Any
            // slop queues at any time; the timeout only decides when it starts.
            if (playQueue.size >= config.maxQueueDepth()) {
                events.broadcast("note", mapOf("text" to "the play queue is full"))
                return false
            }
            if (playQueue.any { it.name == name }) {
                events.broadcast("note", mapOf("text" to "${entry.title} is already queued to play"))
                return false
            }
            playQueue.addLast(
                CurrentPlay(
                    name = entry.name,
                    title = entry.title,
                    author = entry.author,
                    via = via,
                    chained = chained,
                    redeem = redeem,
                    triggerEvent = triggerEvent,
                    firstPlay = firstCountedPlay,
                    creditEvent = triggerEvent ?: inheritedCredit,
                    viaBinding = viaBinding,
                ),
            )
            if (paused) {
                events.broadcast(
                    "plays",
                    mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to true, "pausedPlay" to pausedPlay),
                )
                events.broadcast("note", mapOf("text" to "${entry.title} queued — playback is paused"))
            } else {
                events.broadcast("plays", mapOf("current" to currentPlay, "upcoming" to playQueue.toList()))
                events.broadcast("note", mapOf("text" to "${entry.title} queued to play"))
            }
            return true
        }
        startPlay(entry, via, chained, redeem, triggerEvent, firstCountedPlay, creditEvent = triggerEvent ?: inheritedCredit, viaBinding = viaBinding)
        return true
    }

    /**
     * Pause the play pipeline: the current slop leaves the stage immediately
     * (remembered), queued plays freeze. Resume restarts the interrupted slop
     * from the beginning, then the queue continues.
     */
    /**
     * The IMMEDIATE cancel-all (the 2026-12-09 ruling): the current slop
     * leaves the stage NOW (the overlay's fuse dies with it), the upcoming
     * queue drains entirely, and a paused resume (if any) is forgotten.
     */
    fun cancelAllPlays(): Boolean {
        val had = currentPlay != null || playQueue.isNotEmpty() || pausedPlay != null
        // The queue drains BEFORE playEnded — playEnded dequeues the next
        // slop, and a cancel-all must not start it on its way out (seen
        // live: the successor mounted on the overlay after the clear).
        currentPlay = null
        pausedPlay = null
        playQueue.clear()
        cancelPlayWatchdog()
        events.broadcast("stageclear", emptyMap())
        events.broadcast("plays", mapOf("current" to null, "upcoming" to emptyList<CurrentPlay>(), "paused" to paused, "pausedPlay" to null))
        events.broadcast("note", mapOf("text" to "all playback stopped"))
        return had
    }

    /**
     * The single-slop stop (the 2026-12-09 ruling): the CURRENT slop leaves
     * the stage immediately — the queued plays are untouched and the next
     * one takes the stage as if this slop had simply ended. Delegates to
     * playRemove (the existing stage-clear path — stageclear rides BEFORE
     * the successor's "play" event so the overlay never mounts the stopped
     * slop's replacement out from under the clear).
     */
    fun stopCurrentPlay(): Boolean {
        val busy = currentPlay ?: return false
        cancelPlayWatchdog()
        return playRemove(busy.name)
    }

    // --- the play watchdog -------------------------------------------------------
    //
    // "Playback is kind of flighty, it seems to get stuck easily" (the
    // 2026-12-09 report): the overlay signals POST /ended when a slop
    // finishes, and if that signal is missed (the tab closed mid-play, an
    // OBS source reload, an SSE reconnect dropping the end frame) the play
    // sticks on the stage FOREVER and the queue behind it wedges. The
    // watchdog is the structural cure: every play gets a fuse of its
    // maxSeconds + a grace margin; if no /ended arrives by then, the engine
    // ends the play itself.
    private var playWatchdogTask: java.util.TimerTask? = null

    private fun schedulePlayWatchdog(play: CurrentPlay) {
        cancelPlayWatchdog()
        val fuseMs = (config.maxSlopSeconds() + 45) * 1000L
        val task = object : java.util.TimerTask() {
            override fun run() {
                try {
                    val busy = currentPlay
                    if (busy != null && busy.playId == play.playId) {
                        log.warn("play {} ({}) missed its end signal — the watchdog clears the stage", play.playId, play.title)
                        playEnded(busy.name, busy.playId)
                        playWatchdogTask = null
                        events.broadcast("stageclear", emptyMap())
                        events.broadcast("note", mapOf("text" to "${busy.title}'s fuse ran out — the stage cleared"))
                    }
                } catch (e: Throwable) { log.warn("the play watchdog fired badly: {}", e.toString()) }
            }
        }
        playWatchdogTask = task
        watchdogTimer.schedule(task, fuseMs)
    }

    private fun cancelPlayWatchdog() {
        playWatchdogTask?.cancel()
        playWatchdogTask = null
    }

    fun setPaused(value: Boolean): Boolean {
        paused = value
        if (paused) {
            val busy = currentPlay
            if (busy != null) {
                pausedPlay = busy
                currentPlay = null
                cancelPlayWatchdog() // the play is off-stage while paused; resume reschedules
                events.broadcast("stageclear", emptyMap()) // the stage drops right now
            }
            events.broadcast(
                "plays",
                mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to true, "pausedPlay" to pausedPlay),
            )
            events.broadcast("note", mapOf("text" to "slop playback paused"))
        } else {
            val resume = pausedPlay
            pausedPlay = null
            events.broadcast(
                "plays",
                mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to false, "pausedPlay" to null),
            )
            events.broadcast("note", mapOf("text" to "slop playback resumed"))
            val resumeEntry = resume?.let { registered[it.name] }
            if (resumeEntry != null) {
                startPlay(resumeEntry, "resume", chained = false, redeem = null, triggerEvent = null, creditEvent = resume?.creditEvent, viaBinding = resume?.viaBinding == true)
                currentPlay?.let {
                    it.creditFinalized = resume?.creditFinalized == true
                    it.credited = resume?.credited == true
                }
            }
        }
        return true
    }

    /** ✕ in the stage monitor: un-queue a lined-up slop, or stop the playing/paused one. */
    fun playRemove(name: String): Boolean {
        val index = playQueue.indexOfFirst { it.name == name }
        if (index != -1) {
            val removed = playQueue.removeAt(index)
            events.broadcast(
                "plays",
                mapOf("current" to currentPlay, "upcoming" to playQueue.toList(), "paused" to paused, "pausedPlay" to pausedPlay),
            )
            events.broadcast("note", mapOf("text" to "${removed.title} removed from the play queue"))
            return true
        }
        val busy = currentPlay
        if (busy != null && busy.name == name) {
            currentPlay = null
            events.broadcast("stageclear", emptyMap())
            events.broadcast(
                "plays",
                mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to paused, "pausedPlay" to null),
            )
            events.broadcast("note", mapOf("text" to "${busy.title} stopped"))
            if (!paused) tryDequeue() // the next queued play takes the stage
            return true
        }
        val pausedOne = pausedPlay
        if (pausedOne != null && pausedOne.name == name) {
            pausedPlay = null
            events.broadcast("plays", mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to true, "pausedPlay" to null))
            events.broadcast("note", mapOf("text" to "the paused slop will not resume"))
            return true
        }
        return false
    }

    /** A slop's play ended — the next queued play takes the stage. */
    fun playEnded(name: String, playId: String?): Boolean {
        val busy = currentPlay ?: return false
        if (busy.name != name) return false
        // A replay of the same slop collides by name — the report must carry the
        // play instance id of the stage it describes.
        if (!playId.isNullOrEmpty() && busy.playId != playId) return false
        finalizeCredit(busy) // the end report: the play ran on the stage
        currentPlay = null
        cancelPlayWatchdog()
        events.broadcast("plays", mapOf("current" to null, "upcoming" to playQueue.toList(), "paused" to paused, "pausedPlay" to pausedPlay))
        if (paused) return true
        tryDequeue()
        return true
    }

    /** Advance the stage: the first queued play starts; the rest keep waiting. */
    fun tryDequeue(): Boolean {
        if (paused || currentPlay != null) return false
        val rotations = playQueue.size
        for (i in 0 until rotations) {
            val next = playQueue.removeFirst()
            val entry = registered[next.name] ?: continue
            startPlay(entry, next.via, next.chained, next.redeem, next.triggerEvent, next.firstPlay, creditEvent = next.creditEvent, viaBinding = next.viaBinding)
            currentPlay?.let {
                it.creditFinalized = next.creditFinalized
                it.credited = next.credited
            }
            return true
        }
        events.broadcast("plays", mapOf("current" to null, "upcoming" to playQueue.toList()))
        return false
    }

    fun startPlay(entry: RegistryEntry, via: String, chained: Boolean, redeem: QueueItem?, triggerEvent: SlopTriggerEvent?, firstPlay: Boolean = false, creditEvent: SlopTriggerEvent? = triggerEvent, viaBinding: Boolean = false) {
        currentPlay = CurrentPlay(
            playId = newPlayId(),
            name = entry.name,
            title = entry.title,
            author = entry.author,
            startedAt = now(),
            chained = chained,
            via = via,
            redeem = redeem,
            triggerEvent = triggerEvent,
            firstPlay = firstPlay,
            creditEvent = creditEvent,
            viaBinding = viaBinding,
        )
        if (redeem != null) {
            // A built slop taking the stage is the moment it "airs".
            events.broadcast("complete", mapOf("name" to entry.name, "title" to entry.title, "author" to entry.author))
        }
        schedulePlayWatchdog(currentPlay!!) // the fuse: maxSeconds + grace, then the stage clears itself
        events.broadcast(
            "play",
            mapOf(
                "name" to entry.name,
                "title" to entry.title,
                "author" to entry.author,
                "via" to via,
                "chained" to chained,
                "current" to currentPlay,
                "upcoming" to playQueue.toList(),
            ),
        )
    }

    private fun newPlayId(): String = "play-${now().toString(36)}-${seq.getAndIncrement()}"

    // --- the qualified-play credit trail (the public-slops design, pass 1) -------------

    /**
     * Finalizes a play's credit decision — the first of the overlay's
     * presentation signals (the bundle fetch for THIS play, or the end report)
     * runs it exactly once. A queued play cancelled before either signal is
     * never recorded at all: it never happened on stream.
     */
    private fun finalizeCredit(play: CurrentPlay) {
        if (play.creditFinalized) return
        play.creditFinalized = true
        val entry = registered[play.name] ?: return
        val at = now()
        // A bound public slop plays on the USING channel — that streamer is the
        // one excluded as actor, and that channel is recorded on the credit.
        val channel = if (play.viaBinding) (playingChannel() ?: entry.streamer?.login) else entry.streamer?.login
        val actor = play.creditEvent?.login
        val deduped = if (channel != null && actor != null && actor.isNotBlank()) {
            slopDao.hasQualifiedPlay(play.name, channel, actor, at - QualifiedPlays.DEFAULT_WINDOW_MS)
        } else false
        val decision = QualifiedPlays.evaluate(
            actorLogin = actor,
            channelStreamerLogin = channel,
            broadcaster = play.creditEvent?.broadcaster == true,
            synthetic = play.creditEvent?.synthetic == true,
            live = streamLive,
            deduped = deduped,
        )
        // The append-only trail: every presented/ended play lands here.
        slopDao.recordPlay(
            SlopPlay().apply {
                slopId = entry.id
                slopName = play.name
                this.channel = channel ?: ""
                this.actorLogin = actor
                triggerType = play.creditEvent?.type ?: play.via
                this.via = play.via
                this.viaBinding = play.viaBinding
                timestamp = at
                qualified = decision.qualified
                reason = decision.reason
            },
        )
        if (decision.qualified) {
            slopDao.creditQualifiedPlay(play.name, QualifiedPlays.dayOf(at), at)
            entry.qualifiedPlays += 1
            entry.qualifiedPlays7d += 1
            entry.lastQualifiedAt = at
        }
        play.credited = decision.qualified
    }

    // --- cooldowns ----------------------------------------------------------------

    /** The broadcast of the live cooldown state so the deck's countdown chips stay true. */
    fun broadcastCooldowns() {
        for ((name, entry) in registered) {
            entry.cooldownUntil = cooldowns.of(name).until
            entry.cooldownSeconds = cooldowns.of(name).duration
        }
        events.broadcast("cooldowns", mapOf("cooldownUntil" to cooldowns.liveUntil()))
    }

    /** The streamer's reset: any slop, cleared immediately. */
    fun cooldownClear(name: String): Boolean {
        val entry = registered[name] ?: return false
        cooldowns.clear(name)
        // The unified-trigger ruling (2026-12-10): a trigger dispatch arms the
        // CHANNEL's binding cooldown — the clear sweeps every channel's key for
        // this slop (the owner sees one "cleared" for the whole record).
        val channels = slopDao.list().mapNotNull { it.streamer?.login } +
            slopDao.list().flatMap { slopDao.listBindings(it.streamer?.login ?: "") }.map { it.channel }
        (channels).distinct().forEach { ch -> bindingCooldowns.remove(bindingKey(ch, name)) }
        entry.cooldownUntil = 0
        broadcastCooldowns()
        events.broadcast("note", mapOf("text" to "${entry.title}'s cooldown cleared"))
        return true
    }

    // --- suspend / moderation verdicts / delete --------------------------------------

    /** The NSFW flag — glassed cards in the dashboard; the owner's write. */
    fun setNsfw(name: String, nsfw: Boolean): Boolean {
        val entry = registered[name] ?: return false
        if (!slopDao.update(name, SlopPatch(nsfw = nsfw)).let { it != null }) return false
        entry.nsfw = nsfw
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        return true
    }

    // (The record-level suspend is RETIRED — the 2026-12-11 ruling: the
    // per-channel Enabled toggle is the trigger on/off; the superuser deletes.)


    /** The pane's mulligan readout: the grace window, the used count, and
     *  whether regeneration is currently free. The UI's countdown advertises
     *  2/3 of the real window (the 2026-12-08 ruling) — the displayed
     *  deadline deliberately under-promises the engine's. */
    fun mulliganInfo(name: String): Map<String, Any?> {
        val entry = registered[name] ?: return mapOf("free" to false, "used" to 0, "max" to MAX_MULLIGANS, "graceMs" to MULLIGAN_GRACE_MS)
        val builtAt = entry.createdAt ?: 0L
        val inGrace = now() - builtAt < MULLIGAN_GRACE_MS
        val used = mulligansUsed(name)
        val free = inGrace && used < MAX_MULLIGANS
        return mapOf(
            "free" to free,
            "used" to used,
            "max" to MAX_MULLIGANS,
            "graceMs" to MULLIGAN_GRACE_MS,
            "graceRemainingMs" to maxOf(0L, MULLIGAN_GRACE_MS - (now() - builtAt)),
            "builtAt" to builtAt,
        )
    }

    /** The original build prompt for a slop, in order of preference: the
     *  captured metadata value (builds since the capture landed), the
     *  persisted build history (the queue item's input), or — for the older
     *  slops that predate both — the brief embedded in the first
     *  AGENT_BUILD remark ("(prompt: …; tier: …)"), which the MCP build flow
     *  has recorded from the start. */
    fun promptFor(name: String): String? {
        registered[name] ?: return null
        val doc = slopDao.findByName(name) ?: return null
        doc.metadata.prompt?.let { return it }
        history.firstOrNull { it.slopName == name }?.input?.let { return it }
        val firstBuild = doc.agentRemarks.firstOrNull { it.kind == Remark.KIND_AGENT_BUILD } ?: return null
        val briefRemark = Regex("\\(prompt: (.*?); tier").find(firstBuild.text)
            ?: Regex("Build prompt: '(.*)'").find(firstBuild.text)
            ?: return null
        return briefRemark.groupValues.getOrNull(1)?.trim()?.ifEmpty { null }
    }

    /**
     * Regenerate (the 2026-12-08 ruling): re-run the build that produced
     * this slop, from its ORIGINAL prompt. Within the MULLIGAN GRACE PERIOD
     * (10 minutes of the build) up to 5 regenerations are free; beyond the
     * window or the count, each regeneration bills the streamer's slop
     * account (the standard build burn — fail-closed when the balance is
     * empty, exactly like a fresh generate).
     */
    fun regenerateSlop(name: String, user: Participant?): Map<String, Any?> {
        val entry = registered[name]
            ?: return mapOf("ok" to false, "error" to "no such slop")
        val prompt = promptFor(name)
        if (prompt.isNullOrBlank()) {
            return mapOf("ok" to false, "error" to "no recorded prompt to regenerate from")
        }
        val builtAt = entry.createdAt ?: 0L
        val inGrace = now() - builtAt < MULLIGAN_GRACE_MS
        val used = mulligansUsed(name)
        val free = inGrace && used < MAX_MULLIGANS
        if (free) recordMulligan(name)
        // The billing rides the generate() call itself (charge = !free — the
        // 2026-12-09 economy fix): ONE burn for a paid regen, ZERO for a
        // free mulligan. The old explicit burn here double-billed every paid
        // regen once the burn actually started resolving.
        val queued = generate(text = prompt, user = user, overrides = null, charge = !free)
        if (!queued) return mapOf("ok" to false, "error" to "the build could not be queued")
        return mapOf(
            "ok" to true,
            "billed" to !free,
            "mulligans" to used + (if (free) 1 else 0),
            "mulligansRemaining" to if (free) (MAX_MULLIGANS - used - 1) else 0,
        )
    }

    private fun mulligansUsed(name: String): Int {
        val m = (config.rawState("mulligans") as? Map<String, Any?>) ?: return 0
        return (m[name] as? Number)?.toInt() ?: 0
    }

    private fun recordMulligan(name: String) {
        val m = ((config.rawState("mulligans") as? Map<String, Any?>)?.toMutableMap() ?: mutableMapOf<String, Any?>())
        m[name] = mulligansUsed(name) + 1
        try { config.setRawState("mulligans", m) } catch (e: Exception) { log.warn("the mulligan record failed: {}", e.toString()) }
    }

    /** The operator's verdict: approve airs it (confetti + play). A REJECTED
     *  slop can be re-approved later (the 2026-12-07 ruling: rejection is a
     *  reversible state, not a deletion). A no-op when already APPROVED. */
    fun approvePending(name: String): Boolean {
        val entry = registered[name] ?: return false
        if (entry.moderation == Slop.MODERATION_APPROVED) return false
        entry.pending = false
        entry.moderation = Slop.MODERATION_APPROVED
        slopDao.update(name, SlopPatch(pending = false, moderation = Slop.MODERATION_APPROVED))
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        events.broadcast("complete", mapOf("name" to name, "title" to entry.title, "author" to entry.author))
        play(name, "slop")
        return true
    }

    /**
     * Rejection RETAINS the slop (the 2026-12-07 ruling): the moderation
     * becomes REJECTED — the queue entry vanishes, the slop stays in the
     * registry glassed, re-approvable later. The optional reason is
     * recorded in the slop's content remarks. NO deletion happens here.
     * The pane's verdict row (2026-12-08 ruling) keeps Reject enabled for
     * every state except already-REJECTED — an APPROVED slop can be
     * rejected (it simply leaves plays until re-approved).
     */
    fun rejectPending(name: String, reason: String? = null): Boolean {
        val entry = registered[name] ?: return false
        if (entry.moderation == Slop.MODERATION_REJECTED) return false
        entry.pending = false
        entry.moderation = Slop.MODERATION_REJECTED
        val doc = slopDao.update(name, SlopPatch(pending = false, moderation = Slop.MODERATION_REJECTED))
        pullFromPublic(name, "rejected") // the verdict outranks publishing
        if (!reason.isNullOrBlank() && doc != null) {
            try {
                doc.contentRemarks = (doc.contentRemarks ?: mutableListOf()).toMutableList().apply {
                    add(Remark(text = "rejected: $reason", kind = Remark.KIND_CONTENT, timestamp = System.currentTimeMillis()))
                }
                slopDao.update(name, SlopPatch(contentRemarks = doc.contentRemarks))
            } catch (_: Exception) { /* the reason is best-effort */ }
        }
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        events.broadcast("note", mapOf("text" to "${entry.title} rejected — glassed, re-approvable"))
        return true
    }

    /** Reject and delete: REJECTED **and** hidden (soft-deleted — the record
     *  and source are retained per the ruling; the user never sees it again). */
    fun rejectAndDelete(name: String, reason: String? = null): Boolean {
        val rejected = rejectPending(name, reason)
        if (rejected) deleteSlop(name)
        return rejected
    }

    /**
     * Delete a registered slop — the SOFT delete (the 2026-12-07 ruling):
     * the slop is hidden from the users, but we retain the copy (record +
     * source + assets stay in the store). It leaves the live registry; the
     * boot load skips hidden records. Nothing is destroyed.
     */
    fun deleteSlop(name: String): Boolean {
        val entry = registered[name] ?: return false
        registered.remove(name)
        sourceCache.remove(name)
        cooldowns.remove(name)
        slopDao.update(name, SlopPatch(hidden = true))
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        events.broadcast("note", mapOf("text" to "${entry.title} deleted"))
        return true
    }

    /** Rename a slop (the pane's pencil edit — the 2026-12-08 ruling): the
     *  display title patches through the store and the registry entry. */
    fun setTitle(name: String, newTitle: String): Boolean {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return false
        val entry = registered[name] ?: return false
        val doc = slopDao.update(name, SlopPatch(title = trimmed)) ?: return false
        entry.title = doc.displayName
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        return true
    }

    // --- MCP create / update ------------------------------------------------------------

    /**
     * `slops.create` — runs the bouncer then `metaOf`, assigns the name
     * server-side (author-slug of the title, capped 39 chars, `-2`/`-3`…
     * collision counters), records the creator, lands `moderation: PENDING`.
     * Returns the assigned name.
     */
    fun createSlop(
        code: String,
        creator: Participant?,
        streamerLogin: String,
        agentRemarks: List<Remark> = emptyList(),
        contentRemarks: List<Remark> = emptyList(),
        nowMs: Long = now(),
    ): String {
        SlopBouncer.inspect(code)
        val meta = SlopMetaParser.metaOf(code)
        val knownNames = slopDao.names()
        val name = SlopNamer.assignName(
            metaAuthor = meta.author,
            fallbackAuthor = creator?.login,
            title = meta.title,
            nameTaken = { n -> knownNames.contains(n) },
            nowMs = nowMs,
        )
        // The tier in effect at build time is stamped on the result even if the
        // agent omitted it.
        val doc = Slop()
        doc.name = name
        doc.displayName = meta.title ?: name
        doc.moderation = Slop.MODERATION_PENDING
        doc.creator = creator
        doc.metadata.short = SlopNamer.shortName(name, meta.author)
        doc.metadata.author = meta.author
        doc.metadata.controls = meta.controls
        doc.metadata.moderationLevel = meta.moderationLevel ?: config.currentTier()
        // The ORIGINAL build prompt — captured from the live generation brief
        // (the streamer's authored input that produced this slop).
        doc.metadata.prompt = generation?.text
        // The NSFW self-judgment (the 2026-12-08 ruling): the generating agent
        // declares meta.nsfw — the engine sets the record's flag at creation.
        doc.nsfw = meta.nsfw ?: false
        doc.agentRemarks = agentRemarks.toMutableList()
        doc.contentRemarks = contentRemarks.toMutableList()
        val saved = slopDao.put(doc, code, tags = emptyList(), streamerLogin = streamerLogin)
        register(saved)
        events.broadcast(
            "built",
            mapOf("name" to name, "title" to doc.displayName, "author" to meta.author, "pending" to true),
        )
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        // A successful creation IS the build's completion (Phase C): the
        // generation slot frees, the queue advances, and the build-mode pod
        // is told its work is done (the worker exits 0 on 'buildDone').
        val gen = generation
        if (gen != null) {
            generation = null
            queue[gen.itemId]?.let {
                it.status = QueueStatus.COMPLETE
                it.slopName = name
                it.doneAt = now()
                // The completed build STAYS in the queue as a Pending
                // Approval card — the queue IS the moderation surface (the
                // designer's ruling): the entry vanishes only on the review
                // decision (acceptBuild / declineBuild), not the moment the
                // slop lands. The earlier drop-to-history made the queue
                // read as if nothing had landed.
            }
            events.broadcast("buildDone", mapOf("itemId" to gen.itemId, "name" to name))
            events.broadcast("queue", mapOf("queue" to queue.values.toList()))
            startNextBuild()
            persistBuildState()
        }
        return name
    }

    /**
     * `slops.update` — same bouncer + meta pipeline on the same name; a running
     * history of 50 modifications (previous source revisions kept in
     * large-object history). Updates land back in `PENDING` (the reference's
     * modify flow re-enters approval).
     */
    fun updateSlop(
        name: String,
        code: String,
        actor: String? = null,
        agentRemarks: List<Remark> = emptyList(),
        contentRemarks: List<Remark> = emptyList(),
    ): String? {
        val doc = slopDao.findByName(name) ?: return null
        SlopBouncer.inspect(code)
        val meta = SlopMetaParser.metaOf(code)

        // The running history: the previous source revision is kept in
        // large-object history (a new large object per revision).
        val existing = historyDao.list(name, 1)
        val nextIndex = (existing.firstOrNull()?.index ?: 0L) + 1L
        val modification = SlopModification()
        modification.name = name
        modification.index = nextIndex
        modification.timestamp = now()
        modification.actor = actor
        modification.previousSource = doc.source
        modification.changes = "source + metadata"
        historyDao.record(modification)

        doc.displayName = meta.title ?: doc.displayName
        doc.metadata.short = SlopNamer.shortName(name, meta.author)
        doc.metadata.author = meta.author
        doc.metadata.controls = meta.controls
        doc.metadata.moderationLevel = meta.moderationLevel ?: config.currentTier()
        // The NSFW re-judgment (the 2026-12-08 ruling): a regenerated source's
        // meta.nsfw updates the record's flag; an absent declaration leaves
        // the streamer's existing setting untouched.
        if (meta.nsfw != null) doc.nsfw = meta.nsfw
        if (agentRemarks.isNotEmpty()) doc.agentRemarks = agentRemarks.toMutableList()
        if (contentRemarks.isNotEmpty()) doc.contentRemarks = contentRemarks.toMutableList()
        doc.moderation = Slop.MODERATION_PENDING
        val saved = slopDao.put(doc, code, tags = emptyList(), streamerLogin = doc.streamer?.login)
        register(saved)

        // The cap: 50 modifications — the newest 50 survive.
        historyDao.trim(name, 50)

        events.broadcast(
            "built",
            mapOf("name" to name, "title" to doc.displayName, "author" to meta.author, "pending" to true),
        )
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        return name
    }

    // --- bundle ---------------------------------------------------------------------

    /**
     * The playable bundle: the gated code (base64) plus the slop's own assets
     * and the shared sound library inlined, the streamer cam, the hard cap,
     * the on-screen controls, and the triggering event. Cameos (chained plays)
     * cannot chain further.
     */
    fun bundle(name: String, chained: Boolean, playId: String?): Map<String, Any?> {
        val entry = registered[name] ?: throw IllegalArgumentException("no registered slop named $name")
        val code = sourceCache[name] ?: throw IllegalArgumentException("no source in store for $name")
        SlopBouncer.inspect(code)

        // The triggering event (if any) rides along for a specific playId —
        // strict match: a preview or unknown play gets no trigger context.
        val play = if (currentPlay != null && !playId.isNullOrEmpty() && currentPlay?.playId == playId) currentPlay else null
        // The overlay pulling the bundle for THIS play is the presentation
        // signal — the qualified-play credit finalizes here; the end report is
        // the fallback for a play whose bundle came from a cache.
        if (play != null) finalizeCredit(play)
        val trigger = triggerEventForSlop(play?.triggerEvent)

        var total = 0
        val assets = mutableListOf<Map<String, Any?>>()
        // The slop's own assets (tagged ["slop", "<file name>"]). A retired or
        // missing asset is logged and skipped — never a bundle failure.
        for (asset in assetDao.list(name)) {
            if (asset.state == SlopAsset.STATE_RETIRED) {
                log.info("asset {}: retired — skipping in bundle {}", asset.name, name)
                continue
            }
            val bytes = assetDao.readBytes(asset)
            if (bytes == null) {
                log.info("asset {}: no bytes in store — skipping in bundle {}", asset.name, name)
                continue
            }
            total += bytes.size
            if (total > MAX_ASSET_BYTES) {
                throw IllegalArgumentException("asset bundle exceeds ${MAX_ASSET_BYTES / (1024 * 1024)} MB")
            }
            assets.add(
                mapOf(
                    "name" to asset.displayName,
                    "file" to (asset.metadata.originalFilename ?: asset.name),
                    "kind" to asset.kind.lowercase(),
                    "mime" to asset.mimeType,
                    "base64" to Base64.getEncoder().encodeToString(bytes),
                ),
            )
        }
        // Shared library: whatever the slop samples by name is inlined here, so
        // slops get a full effect library without bundling files — sounds via
        // `sound.sample('name')`, videos via `ctx.media.video('name')`. The
        // same scan powers the admin surface's referenced-by counts.
        val refs = SlopReferenceScanner.allRefs(code)
        val shared = assetDao.list("shared").groupBy { it.displayName.lowercase() }
        for (ref in refs) {
            if (assets.any { it["name"] == ref }) continue
            val asset = shared[ref]?.firstOrNull()
            if (asset == null || asset.state == SlopAsset.STATE_RETIRED) continue
            val bytes = assetDao.readBytes(asset)
            if (bytes == null) {
                log.info("asset {}: no bytes in store — skipping in bundle {}", asset.name, name)
                continue
            }
            total += bytes.size
            if (total > MAX_ASSET_BYTES) {
                throw IllegalArgumentException("asset bundle exceeds ${MAX_ASSET_BYTES / (1024 * 1024)} MB")
            }
            assets.add(
                mapOf(
                    "name" to ref,
                    "file" to (asset.metadata.originalFilename ?: asset.name),
                    "kind" to asset.kind.lowercase(),
                    "mime" to asset.mimeType,
                    "base64" to Base64.getEncoder().encodeToString(bytes),
                ),
            )
        }
        return mapOf(
            "name" to name,
            "chained" to chained,
            "playId" to playId,
            // The FIRST counted play of a freshly approved slop (the
            // 2026-12-09 ruling): the overlay renders the "New Slop
            // Unlocked" fanfare with stars.
            "firstPlay" to (play?.firstPlay == true),
            "codeBase64" to Base64.getEncoder().encodeToString(code.toByteArray(Charsets.UTF_8)),
            "assets" to assets,
            "maxSeconds" to config.maxSlopSeconds(),
            "controls" to entry.controls,
            "trigger" to trigger,
            "streamerCam" to config.streamerCam(),
            "ctx" to mapOf("streamer" to entry.streamer),
        )
    }

    // --- publishing, share links & the public gallery (the public-slops design, pass 2) --
    //
    // Visibility is the third axis next to moderation and suspension. The owner
    // (or a superuser) publishes; the agent never does. Unpublishing is total:
    // there are no copies, so every assignment stops at once — and an owner's
    // unpublish clears the bookmarks and assignments outright (the designer's
    // ruling), while a platform verdict merely leaves them inert.

    // NB: the share-token minter is GONE (the designer's permalink ruling,
    // 2026-12-10): the share link is the record's database id — nothing is
    // minted and nothing rotates. Legacy tokens on old records keep resolving.

    // The two-state ruling (2026-12-10): PRIVATE is dropped.
    private val visibilities = setOf(Slop.VISIBILITY_PUBLIC, Slop.VISIBILITY_UNLISTED)

    /**
     * The owner's (or a superuser's) publish / unpublish. Leaving PRIVATE
     * requires APPROVED; the share link is the record's
     * PERMANENT ID (the designer's ruling, 2026-12-10) — nothing is minted
     * and nothing retires, so going PRIVATE 404s the same link and returning
     * re-arms it. When a published slop goes PRIVATE, every bookmark and
     * trigger assignment on it clears (the owner's withdrawal leaves nothing
     * of the slop on other channels).
     */
    fun setVisibility(name: String, visibility: String): Map<String, Any?> {
        val entry = registered[name]
        val doc = slopDao.findByName(name)
        if (entry == null || doc == null) return mapOf("ok" to false, "error" to "no such slop")
        val state = visibility.trim().uppercase()
        if (state !in visibilities) return mapOf("ok" to false, "error" to "unknown visibility")
        if (doc.hidden) return mapOf("ok" to false, "error" to "a deleted slop cannot be published")
        if (doc.moderation != Slop.MODERATION_APPROVED) return mapOf("ok" to false, "error" to "only approved slops can be published")
        // The permalink is the record's id: no minting, no rotation, no
        // retiring. The two-state ruling (2026-12-10): PUBLIC \u2192 UNLISTED
        // PRESERVES every binding and bookmark (confirmed \u2014 the permalink
        // still resolves, so only list membership changes; nothing is
        // withdrawn from anyone who already holds the link).
        slopDao.update(name, SlopPatch(visibility = state, publishedAt = doc.publishedAt ?: now()))
        entry.visibility = state
        entry.publishedAt = doc.publishedAt ?: now()
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        return mapOf(
            "ok" to true,
            "visibility" to state,
            // The id IS the share link (2026-12-11: always the database id —
            // the name form still resolves for public, but is never handed out).
            "shareUrl" to "/share.html?s=${doc.id.toHexString()}",
        )
    }

    /**
     * A moderation verdict pulls a public slop PRIVATE: the share page goes
     * 404 and every assignment stops — but the bindings stay saved (inert), so
     * a reinstatement does not silently strip every channel's setup. The
     * permalink (the record's id) is untouched — visibility gates it.
     */
    private fun pullFromPublic(name: String, why: String) {
        // The two-state ruling (2026-12-10): there is no PRIVATE to pull to.
        // A moderation verdict (reject) flips the slop UNLISTED —
        // out of the public list — while the share page itself is gated by
        // the MODERATION state (a rejected slop 404s), and every
        // binding goes inert through the existing moderation checks.
        val doc = slopDao.findByName(name) ?: return
        if (doc.visibility == Slop.VISIBILITY_UNLISTED) return
        slopDao.update(name, SlopPatch(visibility = Slop.VISIBILITY_UNLISTED))
        registered[name]?.visibility = Slop.VISIBILITY_UNLISTED
        log.info("slop {} pulled from the public surface: {}", name, why)
    }

    /** The owner's share-link readout (manage-gated — the link never rides an open surface). */
    fun shareLink(name: String): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("ok" to false, "error" to "no such slop")
        val canonical = doc.visibility == Slop.VISIBILITY_PUBLIC
        return mapOf(
            "ok" to true,
            "visibility" to doc.visibility,
            // The permalink: the record's id — permanent by construction (the
            // designer's ruling, 2026-12-10; 2026-12-11: ALWAYS the id — the
            // name form still resolves for public but is never handed out).
            "shareUrl" to "/share.html?s=${doc.id.toHexString()}",
            "permalink" to "/slop/${doc.id.toHexString()}",
            // Legacy tokens (pre-revision links) still resolve; none are minted.
            "shareToken" to doc.shareToken,
        )
    }

    /**
     * The open share-page payload. The permalink (the designer's ruling,
     * 2026-12-10) is the record's id; the resolve order is: a legacy token
     * (pre-revision links, kept alive — a link that worked yesterday must
     * never die), the canonical name (PUBLIC only), then the id (any
     * non-private, non-hidden slop). Everything is gated by visibility.
     */
    fun sharePayload(tokenOrName: String, viewer: dev.slopbot.element.model.ReactionActor? = null): Map<String, Any?>? {
        val doc = slopDao.findByShareToken(tokenOrName)
            ?: slopDao.findByName(tokenOrName)?.takeIf { it.visibility == Slop.VISIBILITY_PUBLIC }
            ?: slopDao.findById(tokenOrName)
            ?: return null
        // Moderation gates the share page (the two-state ruling): there is
        // no private state — a hidden or rejected slop 404s.
        if (doc.hidden || doc.moderation == Slop.MODERATION_REJECTED) return null
        // The permalink (the designer's ruling, 2026-12-10): PUBLIC carries the
        // canonical name link; everything else carries the record's ID —
        // permanent, nothing minted. A legacy token still resolves this
        // payload, but the link it hands back is the id permalink.
        val card = publicCard(doc, mine = (viewer?.let { reactionDao.find(doc.id.toHexString(), it.id) != null } ?: false)).toMutableMap()
        card["shareUrl"] = "/share.html?s=${doc.id.toHexString()}"   // the id, always (2026-12-11)
        return card
    }

    /** One PUBLIC slop's card — null (404) unless it is public. */
    fun publicCard(name: String, viewer: dev.slopbot.element.model.ReactionActor? = null): Map<String, Any?>? {
        val doc = slopDao.findByName(name) ?: return null
        if (doc.visibility != Slop.VISIBILITY_PUBLIC || doc.hidden) return null
        return publicCard(doc, mine = (viewer?.let { reactionDao.find(doc.id.toHexString(), it.id) != null } ?: false))
    }

    /** The card shape shared by the gallery, the share page, and the public
     *  card route — public fields only: never the source, never a share token,
     *  never a trigger key. */
    private fun publicCard(doc: Slop, channel: String? = null, mine: Boolean = false): Map<String, Any?> {
        val binding = channel?.let { slopDao.findBinding(it, doc.name) }
        return mapOf(
        "name" to doc.name,
        "title" to doc.displayName,
        "author" to (doc.metadata.author ?: doc.creator?.login ?: "anonymous"),
        "owner" to doc.streamer?.let { mapOf("login" to it.login, "displayName" to it.displayName) },
        "creator" to doc.creator?.let { mapOf("login" to it.login, "displayName" to it.displayName) },
        "rating" to doc.qualifiedPlays,
        "momentum7d" to doc.qualifiedPlays7d,
        "momentum30d" to doc.qualifiedPlays30d,
        "tags" to doc.tags,
        "moderationLevel" to doc.metadata.moderationLevel,
        "nsfw" to doc.nsfw,
        "visibility" to doc.visibility,
        "publishedAt" to doc.publishedAt,
        "summary" to doc.metadata.summary,
        "controls" to doc.metadata.controls,
        "buildSeconds" to doc.buildMetrics?.totalSeconds,
        "previewUrl" to "/slop/api/slop/bundle/${doc.name}",
        // The card's share link (2026-12-11): PUBLIC carries the canonical
        // name link; everything else the record's ID — the permanent form.
        // The id, always (2026-12-11) — the permanent permalink.
        "shareUrl" to "/share.html?s=${doc.id.toHexString()}",
        // The reaction tally (the slop-reactions design): the shared total is
        // derived — one cache read per card, no per-card fan-out.
        "hearts" to heartCounts(doc),
        // Per-requester, from this channel's trigger assignment.
        // The superuser's extended read (2026-12-11): the deleted state rides
        // the card so the recover-and-republish flow is usable in place. It
        // reads FALSE on every ordinary card (a hidden doc never reaches one);
        // TRUE only ever appears inside a deleted view, where the merge
        // filters guarantee the viewer is the owner or a superuser.
        "deleted" to (doc.hidden),
        // The consolidated views (2026-12-11): `own` = the record is in this
        // engine's own library (the registry, hidden included for the deleted
        // view), session-scoped — it picks the card's action row; the
        // moderation state drives the status pill.
        "own" to (channel != null && isLibraryRecord(doc)),
        "moderation" to doc.moderation,
        "bound" to (binding?.enabled == true && binding.triggers.isNotEmpty()),
        "bookmarked" to (binding?.bookmarked == true),
        // Per-requester: the viewer's own emote (lowercase wire form; null when anonymous).
        "mine" to mine,
        // The creator's proposed triggers — offered in the binding editor as a
        // starting template (held per the allow-list once saved).
        "suggestedTriggers" to (registered[doc.name]?.triggers.orEmpty().filter { it.source == "creator" }.map {
            mapOf("type" to it.type, "mode" to it.mode, "patterns" to it.patterns, "who" to it.who, "dispatch" to it.dispatch)
        }),
    )
    }

    /** The heart map riding every card shape — the count is the one cache. */
    private fun heartCounts(doc: Slop): Map<String, Any?> = mapOf(
        "count" to doc.reactionCount,
    )

    /** The library test the consolidated views ride (the 2026-12-11 fix):
     *  "yours" means THIS ENGINE'S OWN REGISTRY — every local record, the
     *  same membership the old registry view rendered — NOT a login string
     *  match (which silently dropped records seeded under other logins and
     *  emptied the page). A signed-in session scopes it. */
    private fun isLibraryRecord(doc: Slop): Boolean =
        doc.hidden || registered.containsKey(doc.name)

    /**
     * The open public gallery — every PUBLIC slop, filtered and ranked. The
     * default sort is Current popular (7-day qualified plays); the windows read
     * the daily rollups, never the raw events.
     */
    fun publicGallery(
        sort: String? = null,
        dir: String? = null,
        q: String? = null,
        tags: List<String>? = null,
        moderationLevel: String? = null,
        nsfw: Boolean = false,
        scope: String? = null,
        cursor: Int = 0,
        limit: Int = 24,
        channel: String? = null,
        viewer: dev.slopbot.element.model.ReactionActor? = null,
        includeDeleted: Boolean = false,
        includeUnlisted: Boolean = false,
    ): Map<String, Any?> {
        // The feed: the public feed by default; with includeDeleted the
        // viewer's OWN hidden slops merge in (the superuser gets every
        // hidden slop — they can recover any of them).
        var docs = slopDao.listPublic().asSequence()
        // The deleted view (the 2026-12-11 ruling): with includeDeleted, a
        // viewer's OWN hidden slops merge back in — never anyone else's. A
        // SUPERUSER additionally sees ALL hidden slops (recoverable) and can
        // flip any of them PUBLIC. The superuser's extended read also carries
        // further filtering options — other visibility classes (unlisted
        // slops in the list, for example) surface only to them.
        val suSeeAll = viewer?.superuser == true
        if (includeDeleted && viewer != null) {
            val hidden = slopDao.list().asSequence().filter { it.hidden &&
                (suSeeAll || it.streamer?.login.equals(viewer.login ?: "", ignoreCase = true)) }
            docs = (docs + hidden)   // a superuser gets every hidden slop; anyone else only their own
        }
        // The superuser's unlisted view (the 2026-12-11 remark): UNLISTED
        // records join the list for a superuser only — everyone else's list
        // stays the public feed, and the permalink remains the only ordinary
        // path to an unlisted slop.
        if (includeUnlisted && suSeeAll) {
            val unlisted = slopDao.list().asSequence().filter {
                !it.hidden && it.visibility == Slop.VISIBILITY_UNLISTED &&
                    it.moderation == Slop.MODERATION_APPROVED
            }
            docs = (docs + unlisted)
        }
        // The viewer's LIBRARY joins the feed (the consolidated-views ruling,
        // 2026-12-11, corrected the same day): every non-hidden local record —
        // the registry's membership, whatever login seeded it — so All and My
        // Slops show exactly what the old registry view showed. Anonymous
        // visitors keep the plain public feed.
        if (channel != null) {
            docs = (docs + slopDao.list().asSequence().filter { !it.hidden })
                .distinctBy { it.id }
        }
        val query = q?.trim()?.lowercase().orEmpty()
        if (query.isNotEmpty()) {
            docs = docs.filter { d ->
                d.displayName.lowercase().contains(query) ||
                    (d.metadata.author ?: "").lowercase().contains(query) ||
                    (d.creator?.login ?: "").lowercase().contains(query) ||
                    d.tags.any { it.lowercase().contains(query) }
            }
        }
        val wantedTags = tags?.map { it.trim().lowercase() }?.filter { it.isNotEmpty() }.orEmpty()
        if (wantedTags.isNotEmpty()) docs = docs.filter { d -> d.tags.any { it.lowercase() in wantedTags } }
        if (!moderationLevel.isNullOrBlank()) {
            docs = docs.filter { it.metadata.moderationLevel.equals(moderationLevel.trim(), ignoreCase = true) }
        }
        // NSFW stays behind the glass toggle — one exemption (the
        // consolidated-views ruling, 2026-12-11): the viewer's LIBRARY always
        // shows (glassed), whatever the toggle says. Session-scoped — the
        // anonymous feed keeps the plain gate.
        if (!nsfw) docs = docs.filter { !it.nsfw || (channel != null && isLibraryRecord(it)) }
        // `mine` = the viewer's own records only; `available` = this channel
        // has a firing trigger assignment; `bookmarked` = this channel saved
        // it. Anonymous → empty for all three.
        val scoped = when (scope) {
            "mine" -> {
                if (channel == null) return mapOf("items" to emptyList<Any>(), "sort" to (sort ?: "popular7"), "total" to 0, "nextCursor" to null)
                docs.filter { isLibraryRecord(it) }
            }
            "available", "bookmarked" -> {
                val ch = channel ?: return mapOf("items" to emptyList<Any>(), "sort" to (sort ?: "popular7"), "total" to 0, "nextCursor" to null)
                val wanted = slopDao.listBindings(ch)
                    .filter { b -> if (scope == "available") b.enabled && b.triggers.isNotEmpty() else b.bookmarked }
                    .map { it.slopName }.toSet()
                docs.filter { it.name in wanted }
            }
            else -> docs
        }
        // The sort control (the designer's revision, 2026-12-10): a FIELD plus
        // an explicit direction — `dir=asc|desc` overrides each field's
        // default; the labels name the field, never the direction.
        //   views = the qualified-play tally (the designer's ruling: the view
        //   concept this document already tallies — "allTime" stays as the
        //   legacy alias); created replaces oldest/newest; title replaces A–Z.
        val explicitDesc = when (dir?.trim()?.lowercase()) {
            "asc" -> false
            "desc" -> true
            else -> null
        }
        fun ordered(desc: Boolean, key: (Slop) -> Comparable<*>): List<Slop> {
            val byName = compareBy<Slop> { it.name }
            val base = compareBy(key)
            return scoped.sortedWith((if (desc) base.reversed() else base).thenBy { it.name }).toList()
        }
        val sorted: List<Slop> = when (sort) {
            "popular30" -> ordered(explicitDesc ?: true) { it.qualifiedPlays30d }
            // views — the qualified-play tally; allTime is the legacy alias.
            "views", "allTime" -> ordered(explicitDesc ?: true) { it.qualifiedPlays }
            // likes — the shared reaction tally (the reactions design's metric).
            "liked" -> ordered(explicitDesc ?: true) { it.reactionCount }
            // created date (replaces oldest/newest); default newest first.
            "created", "new" -> ordered(explicitDesc ?: true) { it.timestamp }
            // title (replaces A–Z); default ascending.
            "title", "az" -> ordered(explicitDesc ?: false) { it.displayName.lowercase() }
            else -> ordered(explicitDesc ?: true) { it.qualifiedPlays7d }   // current popular (default)
        }
        val page = sorted.drop(cursor).take(limit.coerceIn(1, 100))
        // One mineFor lookup for the whole page — the viewer's emote per card.
        val mineBySlop = viewer?.let { v ->
            reactionDao.mineFor(page.map { it.id.toHexString() }, v.id)
        } ?: emptySet<String>()
        val next = cursor + page.size
        return mapOf(
            "items" to page.map { publicCard(it, channel, mine = it.id.toHexString() in mineBySlop) },
            "sort" to (sort ?: "popular7"),
            "total" to sorted.size,
            "nextCursor" to if (next < sorted.size) next else null,
        )
    }

    // --- reactions (the slop-reactions design, GREENLIT 2026-12-10, pass 2) ------
    //
    // One reaction per user per slop, three emotes (LIKE/LAUGH/LOVE) counting
    // into one shared tally — a social signal that never touches the rating
    // (the qualified-play count) or the gallery's default sort.

    /**
     * The visibility gate: PUBLIC and UNLISTED slops are reactable by any
     * signed-in user; a PRIVATE slop is the owner's own surface; and hidden,
     * rejected, or pending slops stay reactable only through the
     * owner's surface (or a superuser's — SUPERUSER is comprehensive).
     */
    private fun reactionGate(doc: Slop, actor: dev.slopbot.element.model.ReactionActor): Boolean {
        if (actor.superuser) return true
        val owner = doc.streamer?.login?.equals(actor.login ?: "", ignoreCase = true) == true
        if (owner) return true
        if (doc.hidden || doc.moderation != Slop.MODERATION_APPROVED) return false
        if (doc.moderation != Slop.MODERATION_APPROVED) return false
        return doc.visibility == Slop.VISIBILITY_PUBLIC || doc.visibility == Slop.VISIBILITY_UNLISTED
    }

    /** The hidden-reads-as-absent rule (the 2026-12-07 soft-delete shape). */
    private fun reactionHiddenFrom(doc: Slop, actor: dev.slopbot.element.model.ReactionActor): Boolean =
        doc.hidden && !actor.superuser && doc.streamer?.login?.equals(actor.login ?: "", ignoreCase = true) != true

    /**
     * Cast or switch my reaction. The previous emote rides back from the
     * cast's single findAndModify round trip, and the derived counter delta
     * lands as one database-side atomic `$inc`. Idempotent: re-casting the
     * active emote changes nothing (200).
     */
    /**
     * Set my heart — the simplified reaction (the 2026-12-10 ruling: ONE
     * heart per user per slop, no emote vocabulary). Idempotent: hearting an
     * already-hearted slop answers 200 with the unchanged count.
     */
    fun react(name: String, actor: dev.slopbot.element.model.ReactionActor): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("error" to "no such slop")
        if (reactionHiddenFrom(doc, actor)) return mapOf("error" to "no such slop")
        if (!reactionGate(doc, actor)) return mapOf("error" to "not reactable")
        if (!reactionCap.take(actor.id)) return mapOf("error" to "slow down")

        // FALSE = the heart already stood (the idempotent no-op, no +1).
        val created = reactionDao.heart(doc.id.toHexString(), name, actor.id, actor.login ?: "")
        if (created) applyHeartDelta(name, +1)
        val fresh = slopDao.findByName(name) ?: doc
        return mapOf("ok" to true, "mine" to true, "hearts" to heartCounts(fresh))
    }

    /**
     * Clear my heart — idempotent (already-clear answers 200 with the
     * unchanged count).
     */
    fun unreact(name: String, actor: dev.slopbot.element.model.ReactionActor): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("error" to "no such slop")
        if (reactionHiddenFrom(doc, actor)) return mapOf("error" to "no such slop")
        if (!reactionGate(doc, actor)) return mapOf("error" to "not reactable")
        if (!reactionCap.take(actor.id)) return mapOf("error" to "slow down")

        val removed = reactionDao.clear(doc.id.toHexString(), actor.id)
        if (removed) applyHeartDelta(name, -1)
        val fresh = slopDao.findByName(name) ?: doc
        return mapOf("ok" to true, "mine" to false, "hearts" to heartCounts(fresh))
    }

    /**
     * The OPEN tally read — the count for everyone; `mine` as true/false when
     * the caller carries a session. Reads follow the same gate as writes.
     */
    fun reactionsOf(name: String, viewer: dev.slopbot.element.model.ReactionActor? = null): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("error" to "no such slop")
        if (viewer == null || !reactionGate(doc, viewer) || reactionHiddenFrom(doc, viewer)) {
            if (viewer != null) return mapOf("error" to "not reactable")
            // Anonymous: the open read stands only for the open surfaces.
            if (doc.hidden || doc.moderation != Slop.MODERATION_APPROVED ||
                (doc.visibility != Slop.VISIBILITY_PUBLIC && doc.visibility != Slop.VISIBILITY_UNLISTED)
            ) return mapOf("error" to "not reactable")
        }
        val mine = viewer?.let { reactionDao.find(doc.id.toHexString(), it.id) != null } ?: false
        return mapOf("hearts" to heartCounts(doc), "mine" to mine)
    }

    /**
     * The recount repair — SUPERUSER maintenance (the route gates and audits
     * it): the count tallied off the reaction documents (the record) repairs
     * the heart cache, never the other way around.
     */
    fun recountReactions(name: String): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("ok" to false)
        val count = reactionDao.tally(doc.id.toHexString())
        slopDao.setHeartCount(name, count, null)
        registered[name]?.let { it.reactionCount = count }
        val fresh = slopDao.findByName(name) ?: doc
        return mapOf("ok" to true, "hearts" to heartCounts(fresh))
    }

    /**
     * The boot repair sweep — also the one-time migration: every slop's heart
     * cache is recounted from the reaction documents, so the three legacy
     * per-emote counters fold into the single `reactionCount` implicitly
     * (the documents never changed — only their meaning, a heart, did).
     */
    fun repairHeartCaches() {
        try {
            val repaired = reactionDao.repairAll(slopDao.list())
            if (repaired > 0) log.info("repaired {} slop heart caches from the reaction records", repaired)
        } catch (e: Throwable) {
            log.warn("the heart-cache repair sweep failed: {}", e.toString())
        }
    }

    /**
     * Applies one heart transition: the database-side atomic `$inc` on the
     * record (clamped at zero — the never-below-zero invariant), mirrored
     * onto the live registry entry in place — the same in-place pattern the
     * qualified-play credit uses, so the snapshot never serves a stale count.
     */
    private fun applyHeartDelta(name: String, delta: Long) {
        if (delta == 0L) return
        slopDao.applyHeartDelta(name, delta, System.currentTimeMillis())
        registered[name]?.let { it.reactionCount += delta }
    }

    // --- trigger assignments — using a public slop (pass 3) ----------------------------
    //
    // There is no import. A public slop plays on another channel ONLY through
    // the triggers that channel saved on a binding: no copy, no alias, no
    // manual play, no `!slop` hit. One binding per (channel, slop) — no variants.

    /**
     * The trigger-only gate. A slop owned by another channel can play here only
     * through its binding triggers; the owner's own slops play as always. (When
     * the engine cannot tell its channel — more than one tenant registered and
     * no configured channel — the legacy behavior stands.)
     */
    fun manualPlayAllowed(name: String): Boolean {
        val entry = registered[name] ?: return false
        val channel = playingChannel() ?: return true
        return entry.streamer?.login.equals(channel, ignoreCase = true)
    }

    /** The names `!slop` and the deck may resolve — bound public slops are excluded. */
    fun searchableNames(): Set<String> = registered.keys.filter { manualPlayAllowed(it) }.toSet()

    /** A channel's bindings, each with the slop's card data. */
    fun bindings(channel: String): List<Map<String, Any?>> =
        slopDao.listBindings(channel).map { binding ->
            val card = slopDao.findByName(binding.slopName)?.let { publicCard(it, channel) } ?: emptyMap()
            card + mapOf(
                "binding" to mapOf(
                    "enabled" to binding.enabled,
                    "bookmarked" to binding.bookmarked,
                    "cooldownSeconds" to binding.cooldownSeconds,
                    "triggers" to binding.triggers,
                    "updatedAt" to binding.updatedAt,
                ),
            )
        }

    /**
     * Create or edit the channel's binding on a public slop. The triggers are
     * the streamer's own (source `streamer` — authoritative), validated by the
     * shared normalizer; the cooldown clamps to 0–86400. An own slop cannot be
     * assigned (edit its own triggers instead); a private slop cannot.
     */
    fun upsertBinding(
        channel: String,
        name: String,
        triggersRaw: List<*>?,
        cooldownSeconds: Any?,
        enabled: Any?,
        bookmarked: Any?,
    ): Map<String, Any?> {
        val entry = registered[name]
        val doc = slopDao.findByName(name)
        if (entry == null || doc == null) return mapOf("ok" to false, "error" to "no such slop")
        if (doc.hidden) return mapOf("ok" to false, "error" to "this slop is not available")
        // The unified-trigger ruling (2026-12-10): the owner is a CHANNEL —
        // the old "your own slop" guard is RETIRED. Every channel, the
        // owner's included, assigns triggers through this one binding route;
        // bookmarking one's own slops is allowed on the same row.
        val triggers = mutableListOf<Trigger>()
        if (triggersRaw != null) {
            for (i in triggersRaw.indices) {
                val t = TriggerEngine.normalizeTrigger(triggersRaw[i], i, "streamer") ?: continue
                triggers.add(t)
            }
        }
        val existing = slopDao.findBinding(channel, name)
        val binding = existing ?: dev.slopbot.element.model.SlopBinding().apply {
            this.channel = channel
            slopId = doc.id.toHexString()
            slopName = name
            createdAt = now()
        }
        if (triggersRaw != null) binding.triggers = triggers.take(TriggerEngine.MAX_TRIGGERS_PER_SLOP).toMutableList()
        if (cooldownSeconds != null) binding.cooldownSeconds = TriggerEngine.numberOrZero(cooldownSeconds).toInt().coerceIn(0, 86400)
        if (enabled != null) binding.enabled = TriggerEngine.truthy(enabled)
        if (bookmarked != null) binding.bookmarked = TriggerEngine.truthy(bookmarked)
        binding.updatedAt = now()
        slopDao.putBinding(binding)
        refreshAssignmentCount(name)
        return mapOf("ok" to true, "binding" to mapOf(
            "enabled" to binding.enabled,
            "bookmarked" to binding.bookmarked,
            "cooldownSeconds" to binding.cooldownSeconds,
            "triggers" to binding.triggers,
        ))
    }

    /** Remove the channel's binding — the slop stops playing here. */
    fun removeBinding(channel: String, name: String): Map<String, Any?> {
        val removed = slopDao.deleteBinding(channel, name)
        if (removed) {
            refreshAssignmentCount(name)
            bindingCooldowns.remove(bindingKey(channel, name))
        }
        return mapOf("ok" to removed)
    }

    // --- admin authority (pass 5) — SUPERUSER is comprehensive --------------------------
    //
    // The designer's ruling (2026-12-10): an admin can do anything an admin
    // needs on any slop — set its state, publish or unpublish it, delete or
    // restore it, archived/deleted records included. Every action is audited
    // by the resource layer with the acting identity.

    /**
     * Admin delete: any slop, archived or not — the soft delete (hidden,
     * retained, never erased), pulled from the public surface on the way out.
     */
    fun adminDelete(name: String): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("ok" to false, "error" to "no such slop")
        pullFromPublic(name, "admin delete")
        registered.remove(name)
        sourceCache.remove(name)
        cooldowns.remove(name)
        slopDao.update(name, SlopPatch(hidden = true))
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        return mapOf("ok" to true, "name" to name, "hidden" to true)
    }

    /**
     * Admin restore: an archived/deleted slop comes back — unhidden, PRIVATE
     * (never silently re-published), re-registered. Its bindings and bookmarks
     * were cleared by the owner-unpublish path; a restore is a clean slate.
     */
    fun adminRestore(name: String): Map<String, Any?> {
        val doc = slopDao.findByName(name) ?: return mapOf("ok" to false, "error" to "no such slop")
        slopDao.update(name, SlopPatch(hidden = false, visibility = Slop.VISIBILITY_UNLISTED))
        slopDao.setShareToken(name, null)
        val fresh = slopDao.findByName(name) ?: return mapOf("ok" to false, "error" to "no such slop")
        if (!doc.hidden) {
            // Already visible — restoring is idempotent; just normalize the state.
        }
        register(fresh)
        events.broadcast("registry", mapOf("registered" to registered.values.toList()))
        return mapOf("ok" to true, "name" to name, "visibility" to Slop.VISIBILITY_UNLISTED)
    }

    /** The owner-facing usage count: channels whose binding can actually fire. */
    private fun refreshAssignmentCount(name: String) {
        val doc = slopDao.findByName(name) ?: return
        // The unified-trigger ruling (2026-12-10): the owner's own binding is
        // their own surface — the owner-facing usage count ("channels using
        // the slop") counts OTHER channels only.
        val ownerLogin = doc.streamer?.login?.lowercase()
        val count = slopDao.activeAssignments(doc.id.toHexString())
            .map { it.channel }
            .filter { it.lowercase() != ownerLogin }
            .distinct().size
        slopDao.update(name, SlopPatch(assignmentCount = count))
        registered[name]?.assignmentCount = count
    }

    // --- snapshot ------------------------------------------------------------------

    /** The overlay's polling state (the SSE's fallback — the subset the keyed pages render). */
    fun snapshotState(): Map<String, Any?> = mapOf(
        "generation" to generation?.let {
            mapOf("id" to it.itemId, "startedAt" to it.startedAt, "text" to it.text, "model" to it.model)
        },
        "plays" to mapOf(
            "current" to currentPlay,
            "upcoming" to playQueue.toList(),
            "paused" to paused,
            "pausedPlay" to pausedPlay,
        ),
        "queue" to queue.values.toList(),
    )

    /**
     * The status snapshot — registry, queue, cooldowns, config echo, and
     * connection liveness (`irc.connected`, `lastTrafficAgoMs`).
     *
     * With a signed-in [viewer], every registry entry is served as a COPY
     * carrying that viewer's `mineEmote` (one mineFor lookup for the whole
     * registry — the shared cached entries are never mutated); anonymous
     * serves the cached entries untouched.
     */
    fun snapshotMap(viewer: dev.slopbot.element.model.ReactionActor? = null): Map<String, Any?> {
        val mineBySlop = viewer?.let { v -> reactionDao.mineFor(registered.values.map { it.id }, v.id) } ?: emptySet<String>()
        val registryView: Any = when (viewer) {
            null -> registered.values.toList()
            else -> registered.values.map { it.copy(mine = it.id in mineBySlop) }
        }
        return mapOf(
        "queue" to queue.values.toList(),
        "pod" to mapOf("state" to podState()),
        "generation" to generation?.let {
            mapOf("id" to it.itemId, "startedAt" to it.startedAt, "text" to it.text, "model" to it.model)
        },
        "plays" to mapOf(
            "current" to currentPlay,
            "upcoming" to playQueue.toList(),
            "paused" to paused,
            "pausedPlay" to pausedPlay,
        ),
        "history" to history.take(10),
        "registered" to registryView,
        "cooldownUntil" to cooldowns.liveUntil(),
        "irc" to mapOf(
            "connected" to ircConnected,
            "lastTrafficAgoMs" to if (ircLastTrafficAt > 0) now() - ircLastTrafficAt else null,
        ),
        "stream" to mapOf("live" to streamLive),
        // The EFFECTIVE slop-generation contract (the 2026-12-09 ruling):
        // the panel's configured agentInstructions when set, else the
        // ELM-shipped default (slop-agents-default.md) — the user-facing
        // input adjusts ONLY the configured value; this echo is what the
        // Settings editor prefills so the standing prompt is always
        // visible and editable.
        "agentContract" to ((config.snapshot()["agentInstructions"] ?: "").toString().ifEmpty { DEFAULT_AGENT_CONTRACT }),
        // The RAW ELM default, always — the admin panel's toggle UX (the
        // 2026-12-09 spec): the builtin prompt must render GRAYED even when
        // a custom override is active, so the default ships alongside. The
        // companion resolution context feeds the panel's example-rendering
        // with defaults (the {{...}} tokens resolved against the live config).
        "agentContractDefault" to DEFAULT_AGENT_CONTRACT,
        "agentContractDefaults" to mapOf(
            "channel" to (config.snapshot()["channel"]?.toString()?.ifEmpty { null } ?: "the streamer's channel"),
            "today" to java.time.LocalDate.now().toString(),
            "moderationRules" to buildString {
                config.moderationLevels[(config.snapshot()["moderationLevel"] ?: "teen").toString()]?.let { append(it) }
                (config.snapshot()["customRules"] ?: "").toString().ifEmpty { null }?.let {
                    if (isNotEmpty()) append("\n\n")
                    append(it)
                }
            },
            "maxSeconds" to (config.snapshot()["maxSlopSeconds"] ?: "60").toString(),
        ),
        "config" to config.snapshot(),
        "overlaySeenAt" to overlaySeenAt,
    )
    }

    override fun snapshot(): SlopSnapshot {
        val plays = mapOf(
            "current" to currentPlay?.let { toPlayItem(it) },
            "upcoming" to playQueue.map { toPlayItem(it) },
        )
        @Suppress("UNCHECKED_CAST")
        return SlopSnapshot(
            registered = registered.values.map { toSummary(it) },
            current = plays["current"] as PlayItem?,
            upcoming = plays["upcoming"] as List<PlayItem>,
            paused = paused,
            cooldownUntil = cooldowns.liveUntil(),
            ircConnected = ircConnected,
            lastTrafficAgoMs = if (ircLastTrafficAt > 0) now() - ircLastTrafficAt else null,
            config = config.snapshot(),
        )
    }

    private fun toSummary(entry: RegistryEntry): SlopSummary = SlopSummary(
        name = entry.name,
        title = entry.title,
        author = entry.author,
        short = entry.short,
        pending = entry.pending,
        moderationLevel = entry.moderationLevel,
        cooldownSeconds = entry.cooldownSeconds,
        cooldownUntil = entry.cooldownUntil,
        slopCommand = entry.slopCommand,
        playCount = entry.playCount,
        createdAt = entry.createdAt,
        summary = entry.summary,
        visibility = entry.visibility,
        qualifiedPlays = entry.qualifiedPlays,
        qualifiedPlays7d = entry.qualifiedPlays7d,
    )

    private fun toPlayItem(play: CurrentPlay): PlayItem = PlayItem(
        playId = play.playId,
        name = play.name,
        title = play.title,
        author = play.author,
        via = play.via,
        startedAt = play.startedAt,
        chained = play.chained,
    )

    // --- the redemption queue ------------------------------------------------------

    fun pendingCount(): Int = queue.values.count { it.status == QueueStatus.PENDING }

    /**
     * The redemption intake — a reward redemption for the slop machine.
     * "@name …" targets an existing slop: modify it, or delete it — but only
     * its creator may touch it (ownership checked at intake).
     */
    fun handleRedemption(
        user: Participant?,
        inputRaw: String?,
        rewardId: String?,
        rewardTitle: String?,
        rewardCost: Long,
        redemptionId: String?,
        synthetic: Boolean = false,
    ): QueueItem {
        val item = QueueItem(
            id = "slop-${now().toString(36)}-${seq.getAndIncrement()}",
            at = now(),
            user = user,
            input = (inputRaw ?: "").trim(),
            rewardId = rewardId,
            rewardTitle = rewardTitle,
            rewardCost = rewardCost,
            redemptionId = redemptionId,
            synthetic = synthetic,
            status = QueueStatus.PENDING,
            model = (config.snapshot()["model"]?.toString() ?: "").ifEmpty { "agent default" },
        )

        fun refuse(reason: String): QueueItem {
            item.status = "refused"
            item.reason = reason
            history.addFirst(item)
            if (history.size > 30) history.removeLast()
            events.broadcast("note", mapOf("text" to "${item.user?.login ?: "someone"}'s slop refused: $reason"))
            return item
        }

        if (item.input.isEmpty()) return refuse("the redeem came without text — nothing to slop")
        if (pendingCount() >= config.maxQueueDepth()) return refuse("the slop queue is full")

        val targetMatch = Regex("""^@([a-z0-9]+(?:-[a-z0-9]+)*)(?:\.js)?\s*[,;—-]*\s*(.*)$""", RegexOption.IGNORE_CASE)
            .find(item.input)
        if (targetMatch != null) {
            val rest = targetMatch.groupValues[2].trim()
            val wantsDelete = Regex("""^(delete|remove|kill|get rid of)\b""", RegexOption.IGNORE_CASE).containsMatchIn(rest)
            val candidates = matchSlopNames(targetMatch.groupValues[1])
            val entry = if (candidates.size == 1) registered[candidates[0]] else null
            if (entry == null) {
                return refuse(
                    if (candidates.size > 1) {
                        "\"${targetMatch.groupValues[1]}\" matches several slops — be more specific"
                    } else {
                        "no slop named \"${targetMatch.groupValues[1]}\" exists"
                    },
                )
            }
            if (entry.author.lowercase() != (item.user?.login ?: "").lowercase()) {
                return refuse("\"${entry.title}\" belongs to ${entry.author} — only its creator can modify or delete it")
            }
            if (!wantsDelete && rest.isEmpty()) {
                return refuse("tell me what to change about \"${entry.title}\" after @${targetMatch.groupValues[1]}")
            }
            item.target = QueueItem.Target(name = entry.name, mode = if (wantsDelete) "delete" else "modify")
            item.input = rest.ifEmpty { "delete this slop" }
        }

        queue[item.id] = item
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        events.broadcast("note", mapOf("text" to "${item.user?.login} queued a slop for review"))
        return item
    }

    fun findItem(id: String): QueueItem? = queue[id]

    fun present(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.PENDING) return false
        item.status = QueueStatus.PRESENTED
        events.broadcast("presented", mapOf("item" to item))
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        return true
    }

    fun dismiss(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.PRESENTED) return false
        item.status = QueueStatus.PENDING
        events.broadcast("dismissed", mapOf("id" to id))
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        return true
    }

    fun reject(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.PRESENTED && item.status != QueueStatus.PENDING) return false
        item.status = QueueStatus.REJECTED
        queue.remove(id)
        history.addFirst(item)
        if (history.size > 30) history.removeLast()
        events.broadcast("dismissed", mapOf("id" to id)) // denied — back to the stream immediately
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        events.broadcast("note", mapOf("text" to "rejected — refunding ${item.rewardCost} points to ${item.user?.login}"))
        return true
    }

    /** Pull an item off the queue without the "rejected" theater. */
    fun remove(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.PRESENTED && item.status != QueueStatus.PENDING) return false
        item.status = QueueStatus.REMOVED
        queue.remove(id)
        history.addFirst(item)
        if (history.size > 30) history.removeLast()
        events.broadcast("dismissed", mapOf("id" to id))
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        events.broadcast("note", mapOf("text" to "removed from queue — ${item.rewardCost} points refunded to ${item.user?.login}"))
        return true
    }

    /** The operator approves a queued redeem — it becomes a build job. */
    fun approve(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != "presented" && item.status != "pending") return false
        events.broadcast("dismissed", mapOf("id" to id)) // review is over the moment it's approved
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))

        // Deleting skips the agent entirely — the review was the point.
        if (item.target?.mode == "delete") {
            val name = item.target!!.name
            deleteSlop(name) // the soft delete — hidden, copy retained
            item.status = QueueStatus.COMPLETE
            queue.remove(id)
            history.addFirst(item)
            if (history.size > 30) history.removeLast()
            events.broadcast("queue", mapOf("queue" to queue.values.toList()))
            events.broadcast("note", mapOf("text" to "$name deleted at its creator's request"))
            events.broadcast("registry", mapOf("registered" to registered.values.toList()))
            return true
        }

        item.status = QueueStatus.QUEUED
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        buildQueue.addLast(id)
        startNextBuild()
        return true
    }

    /** Manual controls for jobs in the build queue: restart a failed/stuck build. */
    fun restartJob(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.FAILED && item.status != QueueStatus.GENERATING) return false
        if (item.status == QueueStatus.GENERATING && generation?.itemId == id) generation = null
        item.status = QueueStatus.QUEUED
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        buildQueue.addLast(id)
        startNextBuild()
        return true
    }

    /** Cancel a build job entirely. */
    fun cancelJob(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.QUEUED && item.status != QueueStatus.GENERATING && item.status != QueueStatus.FAILED) return false
        if (item.status == QueueStatus.GENERATING && generation?.itemId == id) generation = null
        buildQueue.remove(id)
        item.status = "canceled"
        queue.remove(id)
        history.addFirst(item)
        if (history.size > 30) history.removeLast()
        events.broadcast(
            "queue",
            mapOf("queue" to queue.values.toList()),
        )
        events.broadcast(
            "note",
            mapOf("text" to "${item.user?.login ?: "someone"}'s slop canceled"),
        )
        startNextBuild()
        return true
    }

    /** The deck's direct line: build a slop from the deck, no redeem/review. */
    fun buildDirect(text: String?): Boolean = generate(text = text, user = null, overrides = null)

    /**
     * The formal build entry (POST /slop/api/slop/generate): the prompt is
     * attributed to the session user and carries their per-build overrides
     * (the workshop's toggle cards). `buildDirect` is the un-attributed form.
     */
    fun generate(text: String?, user: Participant?, overrides: Map<String, Any?>?, charge: Boolean = true): Boolean {
        val input = (text ?: "").trim()
        if (input.isEmpty()) {
            events.broadcast("note", mapOf("text" to "give the slop a prompt first"))
            return false
        }
        // The burn (Commerce): 1 token per slop, always the STREAMER's
        // balances (viewer-triggered included) — Plan credits first, then
        // the paid wallet; fail closed when both are empty. A `charge=false`
        // caller (the free mulligan) skips it — the item is marked unbilled
        // so its failures can never credit-back a burn that never happened.
        val channel = config.snapshot()["channel"]?.toString()?.ifEmpty { null } ?: user?.login
        var billed = false
        if (charge && channel != null) {
            if (!commerce { it.burnForBuild(channel) }) {
                events.broadcast("note", mapOf("text" to "out of Slop Tokens — the streamer needs credits"))
                events.broadcast("queue", mapOf("queue" to queue.values.toList()))
                return false
            }
            billed = true
        }
        val author = user?.login
            ?: config.snapshot()["channel"]?.toString()?.ifEmpty { "streamer" }
            ?: "streamer"
        val item = QueueItem(
            id = "slop-" + now().toString(36) + "-" + seq.getAndIncrement(),
            at = now(),
            user = user ?: Participant(id = "0", login = author, displayName = author),
            input = input,
            rewardTitle = "Deck build",
            rewardCost = 0,
            synthetic = true,
            status = QueueStatus.QUEUED,
            // The model: the per-build override wins, else the inference
            // panel's default (the `defaultModel` key — the fast-models
            // ruling's knob). The legacy `model` state key is NOT consulted:
            // a stale panel save there (opencode/deepseek — the 3-5-min
            // stall-prone one) drove builds past the SLA (seen live).
            model = (overrides?.get("model") ?: config.defaultModel().ifEmpty { null })?.toString()?.ifEmpty { "agent default" }
                ?: "agent default",
            overrides = overrides,
            billed = billed,
        )
        queue[item.id] = item
        buildQueue.addLast(item.id)
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        maybeDispatchPod(item.user?.login, "build", "the first slop queued")
        startNextBuild()
        persistBuildState()
        return true
    }

    private fun startNextBuild() {
        // One build at a time — the `generation` slot. When the slot is free and
        // jobs are waiting, the oldest queued job becomes the generation; the
        // agent (the MCP client) consumes it.
        generation?.let { gen ->
            // The two bounds (the designer's ruling):
            //   4-min idle — NO driver signals at all: a dead pod, a crashed
            //     driver. A live driver heartbeats builds.status every 30s
            //     (live OR stalling — shepherding is activity), so this only
            //     ever fires when nobody's home.
            //   12-min absolute — the backstop above the driver's own bounds
            //     (10 min of consecutive quiet, nudged every 45s): a build
            //     that's past the nudge window is already doomed; this just
            //     brackets a live-but-looping agent. A miss credits back.
            val idle = now() - gen.lastActivity
            if (idle > 240_000L) {
                log.warn("generation {} exceeded the watchdog — idle {}ms — failing it", gen.itemId, idle)
                failGeneration("no driver activity for 4 minutes — the build was abandoned")
            } else if (now() - gen.startedAt > 720_000L) {
                log.warn("generation {} exceeded the absolute ceiling — failing it", gen.itemId)
                failGeneration("the build exceeded the 12-minute ceiling")
            }
        }
        if (generation != null) return
        while (buildQueue.isNotEmpty()) {
            val id = buildQueue.removeFirst()
            val item = queue[id] ?: continue
            if (item.status != QueueStatus.QUEUED) continue
            generation = Generation(itemId = id, startedAt = now(), text = item.input, model = item.model)
            // The status STAYS Queued here: the slot is only the reservation.
            // The flip to GENERATING happens when the pod's driver actually
            // takes the brief (markBuildTaken on the first non-empty
            // builds.next serve) — the designer's ruling: no "Generating"
            // while no pod exists yet.
            events.broadcast("queue", mapOf("queue" to queue.values.toList()))
            maybeDispatchPod(item.user?.login, "build", "the first slop queued")
            return
        }
    }

    /** The pod's driver took the brief — the build is genuinely generating. */
    fun markBuildTaken(itemId: String) {
        val item = queue[itemId] ?: return
        if (item.status != QueueStatus.QUEUED) return
        item.status = QueueStatus.GENERATING
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        persistBuildState()
    }

    /** The pod's liveness signal (any driver-originated MCP call) — the
     * generator indicator's data: green Ready within the window, else
     * yellow Standby. Tracked separately from the build's idle watchdog
     * (that one measures the DRIVER's shepherding; this one measures the
     * pod's existence). */
    @Volatile private var lastPodSignalAt = 0L
    fun touchPodSignal() { lastPodSignalAt = now() }
    fun podState(): String = if (lastPodSignalAt > 0 && now() - lastPodSignalAt < 45_000L) "ready" else "standby"

    /**
     * The contract MACROS (the 2026-12-09 admin-panel ruling): the stored
     * system prompt may carry {{tokens}} which the engine expands when the
     * contract rides the brief — the pod's AGENTS.md then reads with the
     * real values, never the placeholders. Unknown tokens stay as-is (the
     * contract is never mangled by a typo). NO {{models}} macro — the model
     * rides the brief as its own field; the agent never requests models, so
     * the catalog stays out of the standing contract (the designer's
     * 2026-12-09 ruling).
     */
    private fun expandContractMacros(raw: String, level: String, item: QueueItem?): String {
        val snap = config.snapshot()
        val channel = snap["channel"]?.toString()?.ifEmpty { null } ?: item?.user?.login ?: "this stream"
        val rules = buildString {
            config.moderationLevels[level]?.let { append(it) }
            (snap["customRules"] ?: "").toString().ifEmpty { null }?.let {
                if (isNotEmpty()) append("\n\n")
                append(it)
            }
        }
        val maxSeconds = (item?.overrides?.get("maxSeconds") ?: snap["maxSlopSeconds"])?.toString() ?: "60"
        return raw
            .replace("{{channel}}", channel)
            .replace("{{today}}", java.time.LocalDate.now().toString())
            .replace("{{moderation_rules}}", rules)
            .replace("{{max_seconds}}", maxSeconds)
    }

    fun takeGeneration(): Generation? = generation

    /**
     * The agent's build brief (Phase C): everything the in-pod agent needs
     * to generate — the prompt, the model, the moderation tier IN EFFECT
     * (its rules verbatim), the streamer's additional moderation
     * instructions, the agent instructions, and the per-build overrides.
     * Taking the brief leaves the item "generating" (idempotent — the same
     * brief until the build completes or fails).
     */
    fun generationBrief(): Map<String, Any?>? {
        val gen = generation ?: return null
        val item = queue[gen.itemId]
        val snap = config.snapshot()
        val level = (item?.overrides?.get("moderationLevel") as? String) ?: snap["moderationLevel"]?.toString() ?: "teen"
        val brief = linkedMapOf<String, Any?>(
            "itemId" to gen.itemId,
            "prompt" to (item?.input ?: gen.text),
            "model" to (item?.overrides?.get("model") ?: gen.model ?: ""),
            "user" to mapOf(
                "login" to (item?.user?.login ?: ""),
                "displayName" to (item?.user?.displayName ?: ""),
            ),
            "moderation" to mapOf(
                "level" to level,
                "rules" to (config.moderationLevels[level] ?: ""),
                "additionalInstructions" to (item?.overrides?.get("agentNotes")
                    ?: snap["customRules"] ?: "").toString(),
            ),
            "agentInstructions" to expandContractMacros(
                (snap["agentInstructions"] ?: "").toString().ifEmpty { DEFAULT_AGENT_CONTRACT },
                level,
                item,
            ),
            "allowedTriggers" to snap["allowedTriggers"],
            "maxSeconds" to (item?.overrides?.get("maxSeconds") ?: snap["maxSlopSeconds"]),
        )
        return brief
    }

    // --- the workshop's queue controls (the build card's buttons) ---------

    /**
     * Stop/delete a build: a QUEUED item leaves the queue (the burn
     * credited back — the streamer didn't get the slop); a GENERATING one
     * fails through the standard path (the slot frees, the credit-back);
     * a FAILED one leaves the history.
     */
    fun cancelItem(itemId: String): Map<String, Any?> {
        val item = queue[itemId]
        if (item == null) {
            // Not in the queue — a failed one in the history?
            val inHistory = history.firstOrNull { it.id == itemId }
            if (inHistory != null) history.remove(inHistory)
            return mapOf("ok" to true, "removed" to (inHistory != null), "where" to if (inHistory != null) "history" else "nowhere")
        }
        when (item.status) {
            "generating" -> {
                failGeneration("stopped by the streamer") // the slot frees + the credit-back
                queue.remove(itemId)
            }
            "buildqueued", "pending" -> {
                queue.remove(itemId)
                buildQueue.remove(itemId)
                creditBackForItem(item)
                events.broadcast("queue", mapOf("queue" to queue.values.toList()))
            }
            else -> queue.remove(itemId)
        }
        persistBuildState()
        return mapOf("ok" to true, "removed" to true)
    }

    /**
     * The mulligan (Commerce §viewer protection): re-queue a FAILED build
     * with an optionally-edited prompt. The original burn was credited
     * back on failure; the retry queues through the normal generate path
     * (a fresh burn) — net zero.
     */
    fun regenerateItem(itemId: String, editedPrompt: String?): Map<String, Any?> {
        val original = queue[itemId] ?: history.firstOrNull { it.id == itemId }
            ?: return mapOf("ok" to false, "error" to "no such build")
        if (original.status != "failed") return mapOf("ok" to false, "error" to "only a failed build can regenerate")
        val prompt = editedPrompt?.trim()?.takeIf { it.isNotEmpty() } ?: original.input
        // Drop the failed original from the history (the retry replaces it).
        history.remove(original)
        queue.remove(itemId)
        val ok = generate(text = prompt, user = original.user, overrides = original.overrides)
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        return mapOf("ok" to ok)
    }

    // The workshop templates feature was REMOVED outright (the 2026-12-09
    // ruling) — the REST routes, these engine functions, and the workshop
    // UI are all gone.

    /** The credit-back for a cancelled/failed item (the mulligan's mechanics, best-effort).
     *  The 2026-12-09 economy fix: it lands ONLY when the item was actually
     *  BILLED — an unbilled build must never mint +1 (the wallet ran
     *  backwards exactly because the burn silently skipped while this paid). */
    private fun creditBackForItem(item: QueueItem?) {
        if (item == null || !item.billed) {
            if (item != null && !item.billed) log.info("the credit-back skipped: item {} was never billed", item.id)
            return
        }
        try {
            val channel = config.snapshot()["channel"]?.toString()?.ifEmpty { null }
                ?: item?.user?.login ?: return
            val payer = userDao.findUserByNameOrEmail(channel).orElse(null)
                ?.takeIf { it.level != dev.getelements.elements.sdk.model.user.User.Level.UNPRIVILEGED }
            if (payer != null) {
                commerceScopes.asSystem { it.creditWallet(payer.name ?: channel, 1) }
            } else {
                log.warn("the credit-back skipped: no tenant user resolves for '{}'", channel)
            }
        } catch (e: Exception) {
            log.warn("the credit-back failed (the burn stays spent): {}", e.toString())
        }
    }

    /** The generation's activity ping — every agent MCP tool call refreshes
     * the watchdog's idle clock (the driver's builds.next polling excluded —
     * that's the pod's keepalive, not the agent's work). */
    fun touchGenerationActivity() {
        generation?.lastActivity = now()
    }

    /**
     * The build's cost/metrics report (the driver reads the opencode session's
     * actuals after the turn and reports via the `builds.metrics` MCP tool).
     * Records on the build item (admin-only), patches the slop document, and
     * ticks the per-model rate accumulator (the rate chart's data).
     *
     * **The visibility ruling:** end users see ONLY the total generation time
     * (the registry entry's `buildSeconds`). The cost and every token count
     * are admin-only — they surface exclusively through the superuser
     * registry/panel.
     */
    fun recordBuildMetrics(
        itemId: String,
        model: String?,
        durationMs: Long?,
        tokensIn: Long?,
        tokensOut: Long?,
        tokensReasoning: Long?,
        cacheRead: Long?,
        cacheWrite: Long?,
        costUsd: Double?,
    ): Boolean {
        if (itemId.isEmpty()) return false
        val item = queue[itemId] ?: history.firstOrNull { it.id == itemId } ?: return false
        val doneAt = item.doneAt ?: now()
        val metrics = BuildMetrics(
            model = (model ?: item.model).ifEmpty { null },
            provider = (model ?: item.model).ifEmpty { null }?.substringBefore('/'),
            durationMs = durationMs,
            totalMs = doneAt - item.at,
            tokensIn = tokensIn,
            tokensOut = tokensOut,
            tokensReasoning = tokensReasoning,
            cacheRead = cacheRead,
            cacheWrite = cacheWrite,
            costUsd = costUsd,
        )
        item.metrics = metrics
        // The slop document (the per-slop record) — and the registry entry's
        // user-facing slice (the total seconds) refreshes with it.
        val name = item.slopName
        if (name != null) {
            slopDao.update(name, SlopPatch(metrics = metrics))
            slopDao.findByName(name)?.let { register(it) }
        }
        recordModelRate(metrics)
        persistBuildState()
        return true
    }

    fun buildStatus(itemId: String): Map<String, Any?> {
        touchGenerationActivity()
        val item = queue[itemId] ?: history.firstOrNull { it.id == itemId }
        val status = item?.status ?: if (generation?.itemId == itemId) QueueStatus.GENERATING else null
        return mapOf("status" to (status ?: "unknown"), "slopName" to item?.slopName)
    }

    /**
     * The completed build's review, given directly on the workshop (the
     * designer's ruling: the queue permits moderation; the entry vanishes
     * only now). Accept → the slop approves (and plays, per the deck's
     * approval semantic); Decline → the slop rejects (RETAINED — glassed,
     * re-approvable, per the 2026-12-07 ruling). Both move the queue item
     * to history.
     */
    fun acceptBuild(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.COMPLETE) return false
        val name = item.slopName ?: return false
        queue.remove(id)
        history.addFirst(item)
        if (history.size > 30) history.removeLast()
        persistBuildState()
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        return approvePending(name)
    }

    fun declineBuild(id: String): Boolean {
        val item = queue[id] ?: return false
        if (item.status != QueueStatus.COMPLETE) return false
        val name = item.slopName ?: return false
        queue.remove(id)
        item.status = QueueStatus.REJECTED
        history.addFirst(item)
        if (history.size > 30) history.removeLast()
        persistBuildState()
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        return rejectPending(name)
    }

    /** The per-model rate accumulator — the rate chart's data (the config store). */
    @Suppress("UNCHECKED_CAST")
    private fun recordModelRate(m: BuildMetrics) {
        val model = m.model ?: return
        try {
            val rates = (config.rawState("modelRates") as? Map<String, Any?>)?.toMutableMap() ?: mutableMapOf<String, Any?>()
            val cur = (rates[model] as? Map<String, Any?>)?.toMutableMap() ?: mutableMapOf<String, Any?>()
            cur["count"] = ((cur["count"] as? Number)?.toLong() ?: 0L) + 1L
            cur["sumDurationMs"] = ((cur["sumDurationMs"] as? Number)?.toLong() ?: 0L) + (m.durationMs ?: 0L)
            cur["sumTotalMs"] = ((cur["sumTotalMs"] as? Number)?.toLong() ?: 0L) + (m.totalMs ?: 0L)
            cur["sumCostUsd"] = ((cur["sumCostUsd"] as? Number)?.toDouble() ?: 0.0) + (m.costUsd ?: 0.0)
            cur["sumTokensOut"] = ((cur["sumTokensOut"] as? Number)?.toLong() ?: 0L) + (m.tokensOut ?: 0L)
            rates[model] = cur
            config.setRawState("modelRates", rates)
            // The provider rollup (the designer's ask): the same accumulation,
            // keyed by provider — the Economics panel's provider-first view.
            val prov = m.provider ?: model.substringBefore('/')
            val pRates = (config.rawState("providerRates") as? Map<String, Any?>)?.toMutableMap() ?: mutableMapOf<String, Any?>()
            val pCur = (pRates[prov] as? Map<String, Any?>)?.toMutableMap() ?: mutableMapOf<String, Any?>()
            pCur["count"] = ((pCur["count"] as? Number)?.toLong() ?: 0L) + 1L
            pCur["sumDurationMs"] = ((pCur["sumDurationMs"] as? Number)?.toLong() ?: 0L) + (m.durationMs ?: 0L)
            pCur["sumTotalMs"] = ((pCur["sumTotalMs"] as? Number)?.toLong() ?: 0L) + (m.totalMs ?: 0L)
            pCur["sumCostUsd"] = ((pCur["sumCostUsd"] as? Number)?.toDouble() ?: 0.0) + (m.costUsd ?: 0.0)
            pRates[prov] = pCur
            config.setRawState("providerRates", pRates)
        } catch (e: Throwable) {
            log.warn("the model-rate recording failed: {}", e.toString())
        }
    }

    /** The per-model rate averages — the admin's baseline-pricing view.
     *  The 2026-12-09 fix: computed LIVE from the slop documents' buildMetrics
     *  (the same source the build-metrics route reads) rather than the
     *  accumulated state blob — the blob's Longs round-trip from Mongo as
     *  BsonInt64 wrappers, so every `as? Number` read failed and the view
     *  rendered EMPTY while the docs held 19 builds of metrics. The
     *  accumulator keeps recording (harmless), but the docs are the truth. */
    fun modelRates(): List<Map<String, Any?>> {
        val byModel = LinkedHashMap<String, LongArray>() // [count, sumDur, sumTot] — cost kept separately for double precision
        val cost = HashMap<String, Double>()
        for (doc in slopDao.list()) {
            val m = doc.buildMetrics ?: continue
            val model = m.model ?: continue
            val arr = byModel.getOrPut(model) { LongArray(3) }
            arr[0] += 1
            arr[1] += m.durationMs ?: 0L
            arr[2] += m.totalMs ?: 0L
            cost[model] = (cost[model] ?: 0.0) + (m.costUsd ?: 0.0)
        }
        return byModel.entries.map { (model, arr) ->
            val count = arr[0].coerceAtLeast(1L)
            mapOf(
                "model" to model,
                "count" to arr[0],
                "avgDurationMs" to arr[1] / count,
                "avgTotalMs" to arr[2] / count,
                "avgCostUsd" to (cost[model] ?: 0.0) / count,
                "totalCostUsd" to (cost[model] ?: 0.0),
            )
        }.sortedBy { it["avgCostUsd"] as? Double ?: 0.0 }
    }

    // --- the build-state durability (see the init block) ---------------------

    private fun buildState(): Map<String, Any?> {
        fun item(q: QueueItem): Map<String, Any?> = mapOf(
            "id" to q.id, "at" to q.at,
            "user" to q.user?.let { mapOf("id" to it.id, "login" to it.login, "displayName" to it.displayName) },
            "input" to q.input, "rewardId" to q.rewardId, "rewardTitle" to q.rewardTitle,
            "rewardCost" to q.rewardCost, "redemptionId" to q.redemptionId, "synthetic" to q.synthetic,
            "status" to q.status, "model" to q.model,
            "target" to q.target?.let { mapOf("name" to it.name, "mode" to it.mode) },
            "reason" to q.reason, "overrides" to q.overrides,
            "slopName" to q.slopName, "doneAt" to q.doneAt,
            "billed" to q.billed,
            "metrics" to q.metrics?.let { m ->
                mapOf("model" to m.model, "durationMs" to m.durationMs, "totalMs" to m.totalMs,
                    "tokensIn" to m.tokensIn, "tokensOut" to m.tokensOut, "tokensReasoning" to m.tokensReasoning,
                    "cacheRead" to m.cacheRead, "cacheWrite" to m.cacheWrite, "costUsd" to m.costUsd)
            },
        )
        return mapOf(
            "queue" to queue.values.map { item(it) },
            "buildQueue" to buildQueue.toList(),
            "generation" to generation?.let { g ->
                mapOf("itemId" to g.itemId, "startedAt" to g.startedAt, "text" to g.text, "model" to g.model, "lastActivity" to g.lastActivity)
            },
            "history" to history.take(25).map { item(it) },
        )
    }

    private fun persistBuildState() {
        try { config.setRawState("buildState", buildState()) } catch (e: Throwable) { log.warn("the build-state persist failed: {}", e.toString()) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun rehydrateBuildState() {
        try {
            val s = config.rawState("buildState") as? Map<String, Any?> ?: return
            fun item(m: Map<String, Any?>): QueueItem = QueueItem(
                id = m["id"]?.toString() ?: "", at = (m["at"] as? Number)?.toLong() ?: 0L,
                user = (m["user"] as? Map<String, Any?>)?.let {
                    Participant(id = it["id"]?.toString(), login = it["login"]?.toString() ?: "", displayName = it["displayName"]?.toString())
                },
                input = m["input"]?.toString() ?: "", rewardId = m["rewardId"]?.toString(),
                rewardTitle = m["rewardTitle"]?.toString(), rewardCost = (m["rewardCost"] as? Number)?.toLong() ?: 0L,
                redemptionId = m["redemptionId"]?.toString(), synthetic = m["synthetic"] == true,
                status = m["status"]?.toString() ?: "pending", model = m["model"]?.toString() ?: "",
                target = (m["target"] as? Map<String, Any?>)?.let { QueueItem.Target(name = it["name"]?.toString() ?: "", mode = it["mode"]?.toString() ?: "") },
                reason = m["reason"]?.toString(), overrides = m["overrides"] as? Map<String, Any?>,
                slopName = m["slopName"]?.toString(), doneAt = (m["doneAt"] as? Number)?.toLong(),
                billed = m["billed"] == true,
                metrics = (m["metrics"] as? Map<String, Any?>)?.let { mm ->
                    BuildMetrics(
                        model = mm["model"]?.toString(),
                        durationMs = (mm["durationMs"] as? Number)?.toLong(),
                        totalMs = (mm["totalMs"] as? Number)?.toLong(),
                        tokensIn = (mm["tokensIn"] as? Number)?.toLong(),
                        tokensOut = (mm["tokensOut"] as? Number)?.toLong(),
                        tokensReasoning = (mm["tokensReasoning"] as? Number)?.toLong(),
                        cacheRead = (mm["cacheRead"] as? Number)?.toLong(),
                        cacheWrite = (mm["cacheWrite"] as? Number)?.toLong(),
                        costUsd = (mm["costUsd"] as? Number)?.toDouble(),
                    )
                },
            )
            for (q in (s["queue"] as? List<Map<String, Any?>>) ?: emptyList()) { val it = item(q); if (it.id.isNotEmpty()) queue[it.id] = it }
            for (id in (s["buildQueue"] as? List<Any>) ?: emptyList()) buildQueue.addLast(id.toString())
            for (m in ((s["history"] as? List<Map<String, Any?>>) ?: emptyList()).asReversed()) { val it = item(m); if (it.id.isNotEmpty()) history.addLast(it) }
            (s["generation"] as? Map<String, Any?>)?.let { g ->
                val id = g["itemId"]?.toString()
                val item = queue[id]
                if (id != null && item != null && item.status == "generating") {
                    // The agent's session died with the old process: the slot
                    // reopens with a FULL idle window — the pod's driver
                    // re-takes the brief via builds.next and a fresh agent
                    // rebuilds it. The user's charge survives the reload.
                    generation = Generation(itemId = id, startedAt = (g["startedAt"] as? Number)?.toLong() ?: now(),
                        text = g["text"]?.toString(), model = g["model"]?.toString())
                }
            }
            if (queue.isNotEmpty() || generation != null) {
                log.info("the build state rehydrated: {} queued, {} build-queued, generation={}", queue.size, buildQueue.size, generation?.itemId)
            }
        } catch (e: Throwable) {
            log.warn("the build-state rehydration failed: {}", e.toString())
        }
    }

    /** The agent reports a build failure: the slot frees, the item fails visibly. */
    fun failGeneration(reason: String?): Boolean {        val gen = generation ?: return false
        val item = queue[gen.itemId]
        generation = null
        if (item != null) {
            item.status = QueueStatus.FAILED
            item.reason = reason ?: "the agent reported a failure"
            history.addFirst(item)
            if (history.size > 50) history.removeLast()
        }
        // The mulligan (Commerce §viewer protection): a failed build credits
        // the burn back — the retry is a fresh generate() charge, net zero.
        // The watchdog runs on a NON-REQUEST thread: the credit-back via
        // the shared helper (the DAO bootstrap + the explicit scope). An
        // uncaught throw here KILLS the java.util.Timer thread (seen live:
        // the scope bootstrap threw, the timer died, builds sat "generating"
        // forever) — best-effort, never fatal to the caller.
        try {
            creditBackForItem(item)
        } catch (e: Throwable) {
            log.warn("the mulligan credit-back failed (best-effort — the build still fails): {}", e.toString())
        }
        events.broadcast("note", mapOf("text" to ("build failed: " + (reason ?: "agent failure"))))
        events.broadcast("queue", mapOf("queue" to queue.values.toList()))
        startNextBuild()
        persistBuildState()
        return true
    }

    // --- triggers save ---------------------------------------------------------------

    /**
     * The deck's trigger save (GET|POST /slop/api/slop/triggers/{name}): the
     * streamer's saved state is authoritative — everything saved here becomes
     * streamer-authored, which also lifts any held creator proposal. The
     * per-slop cooldown duration and the !slop toggle ride along.
     */
    fun setTriggers(
        name: String,
        rawList: List<Any?>?,
        cooldownSecondsInput: Any?,
        slopCommand: Any?,
    ): Map<String, Any?> {
        val doc = slopDao.findByName(name)
            ?: return mapOf("ok" to false, "error" to "no such slop")
        if (rawList == null) return mapOf("ok" to false, "error" to "triggers must be a list")
        if (rawList.size > TriggerEngine.MAX_TRIGGERS_PER_SLOP) {
            return mapOf("ok" to false, "error" to "at most ${TriggerEngine.MAX_TRIGGERS_PER_SLOP} triggers per slop")
        }
        val clean = mutableListOf<Trigger>()
        for (i in rawList.indices) {
            val trigger = TriggerEngine.normalizeTrigger(rawList[i], i, "streamer")
                ?: return mapOf("ok" to false, "error" to "trigger ${i + 1} is invalid (type, mode, patterns, or regex)")
            clean.add(trigger)
        }
        // NOTE: an empty saved list is KEPT (not deleted) — it's the streamer's
        // word that this slop gets no triggers.
        var cooldownSeconds: Int? = null
        if (cooldownSecondsInput != null) {
            // JS: Math.max(0, Math.min(24 * 60 * 60, Math.round(Number(x) || 0)))
            val n = TriggerEngine.numberOrZero(cooldownSecondsInput)
            val seconds = Math.max(0, Math.min(24 * 60 * 60, Math.round(n).toInt()))
            cooldownSeconds = seconds
            cooldowns.setDuration(name, seconds)
            broadcastCooldowns()
        }
        var slopCommandValue: Boolean? = null
        if (slopCommand != null) {
            slopCommandValue = TriggerEngine.truthy(slopCommand)
        }

        // Re-merge with the source's creator proposals (a streamer save may
        // adopt or lift held proposals).
        val code = sourceCache[name] ?: slopDao.readSource(name) ?: ""
        val merged = clean + mergedCreatorOnly(doc, code, clean)
        doc.triggers = merged.toMutableList()
        // The HTTP trigger key lifecycle ('HTTP Trigger Key' design): the key
        // mints when the first http trigger is saved, retires when the last
        // one goes. It rides the response (this route is manage-gated).
        val hasHttp = merged.any { it.type == "http" }
        val keyAfter: String?
        if (hasHttp && doc.triggerKey == null) {
            keyAfter = newTriggerKey()
            slopDao.setTriggerKey(name, keyAfter)
            doc.triggerKey = keyAfter
        } else if (!hasHttp && doc.triggerKey != null) {
            slopDao.setTriggerKey(name, null)
            doc.triggerKey = null
            keyAfter = null
        } else {
            keyAfter = doc.triggerKey
        }
        val saved = slopDao.update(
            name,
            SlopPatch(
                triggers = merged,
                cooldownSeconds = cooldownSeconds,
                slopCommand = slopCommandValue,
            ),
        )
        register(saved ?: doc)

        return mapOf(
            "ok" to true,
            "triggers" to merged,
            "cooldownSeconds" to cooldowns.of(name).duration,
            "slopCommand" to (slopCommandValue ?: doc.slopCommand),
            // the pane's http-trigger editor (manage-gated surface only)
            "triggerKey" to keyAfter,
        )
    }

    /** Mints a fresh HTTP trigger key: 24 random bytes, base64url — 32
     *  URL-safe chars, unique per slop (the collision odds are cosmic). */
    private fun newTriggerKey(): String {
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** Rotates the HTTP trigger key (the pane's rotate button): the previous
     *  key stops working immediately. */
    fun rotateTriggerKey(name: String): String? {
        registered[name] ?: return null
        val fresh = newTriggerKey()
        if (!slopDao.setTriggerKey(name, fresh)) return null
        return fresh
    }

    /** The current HTTP trigger key for the manage-gated reads. */
    fun triggerKeyFor(name: String): String? = slopDao.findByName(name)?.triggerKey

    /**
     * POST /trigger ('HTTP Trigger Key' design): the key both identifies and
     * plays the slop. Constant-time over sha-256 digests — the full scan has
     * no early exit, so a wrong key answers no faster than a right one. The
     * play rides the normal trigger rules: the http trigger's enabled state,
     * suspension/moderation, the per-slop cooldown (and its bypass), the
     * flood cap, and the trigger's dispatch mode. Returns the status plus
     * the cooldown retry-after seconds on a cooldown refusal.
     */
    fun playByTriggerKey(key: String): Pair<String, Long?> {
        val presented = sha256(key.trim())
        var matched: Slop? = null
        for (doc in slopDao.list()) {
            val k = doc.triggerKey ?: continue
            if (java.security.MessageDigest.isEqual(presented, sha256(k))) matched = doc
        }
        if (matched == null) return "not_found" to null
        val name = matched.name
        val entry = registered[name] ?: return "not_found" to null
        val httpTrigger = entry.triggers.firstOrNull { it.type == "http" && it.enabled }
            ?: return "refused" to null
        if (entry.pending || entry.moderation == Slop.MODERATION_REJECTED) {
            return "refused" to null
        }
        val cooled = cooldowns.onCooldown(name)
        if (cooled && !httpTrigger.bypassCooldown) {
            val remainingMs = maxOf(0L, (cooldowns.of(name).until) - now())
            return "refused" to maxOf(1L, remainingMs / 1000)
        }
        if (!floodCap.take(config.triggerDispatchesPerMinute(), this::noteBroadcast)) return "capped" to null
        val event = SlopTriggerEvent(type = "http", synthetic = true)
        val via = "trigger: http"
        val played = if (httpTrigger.dispatch == "immediate") {
            playImmediate(name, via, event)
        } else {
            play(name, via, chained = false, redeem = null, triggerEvent = event)
        }
        if (played && !httpTrigger.bypassCooldown) {
            cooldowns.arm(name)
            broadcastCooldowns()
        }
        return (if (played) "played" else "refused") to null
    }

    private fun sha256(s: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))

    /** The creator proposals for a doc, minus the ones the streamer has adopted. */
    private fun mergedCreatorOnly(doc: Slop, code: String, streamerList: List<Trigger>): List<Trigger> {
        val holder = Slop()
        holder.name = doc.name
        holder.displayName = doc.displayName
        holder.triggers = streamerList.toMutableList()
        holder.metadata = doc.metadata
        val merged = mergedTriggers(holder, code)
        return merged.drop(streamerList.size)
    }

    // --- helpers -------------------------------------------------------------------

    /**
     * Resolve a user-typed slop name: exact filename, a unique suffix match,
     * or a unique all-tokens match — the reference's `matchSlopNames`. Returns
     * the candidate list; callers decide how to treat zero or several.
     */
    fun matchSlopNames(asked: String): List<String> {
        val query = asked.lowercase().trim().replace(Regex("""\.js$"""), "")
        if (query.isEmpty()) return emptyList()
        val names = registered.keys.toList()
        // An exact filename or an exact short handle wins OUTRIGHT —
        // token-subset siblings that share every token must never make an
        // exact name "ambiguous".
        val exact = "$query.js"
        if (names.contains(exact)) return listOf(exact)
        val exactShort = names.filter { n ->
            (registered[n]?.short ?: "").lowercase() == query
        }
        if (exactShort.isNotEmpty()) return exactShort
        return names.filter { n -> query.split("-").all { token -> n.contains(token) } }
    }

    /**
     * The trigger event, sanitized for the slop's eyes: a whitelist of safe,
     * useful fields. Raw chat text and internal ids never cross the boundary —
     * the slop gets what the event means (who, how big, first or not), not the
     * raw traffic.
     */
    fun triggerEventForSlop(event: SlopTriggerEvent?): Map<String, Any?>? {
        if (event == null) return null
        val out = LinkedHashMap<String, Any?>()
        out["type"] = event.type
        event.login?.let { out["login"] = it.take(30) }
        if (event.first) out["first"] = true
        for (key in listOf("viewers", "bits", "tier", "months", "count")) {
            val raw = when (key) {
                "viewers" -> event.viewers
                "bits" -> event.bits
                "tier" -> event.tier
                "months" -> event.months
                else -> event.count
            }
            val n = TriggerEngine.numberOrZero(raw)
            if (n > 0) out[key] = n.toInt()
        }
        event.rewardId?.let { out["rewardId"] = it.take(40) }
        return out
    }

    /** The overlay's liveness ping — the /slop page pings every 2s. */
    fun noteOverlayAlive() {
        overlaySeenAt = now()
    }

    fun noteIrcTraffic() {
        ircLastTrafficAt = now()
        ircConnected = true
    }

    fun noteIrcDisconnected() {
        ircConnected = false
    }

    // --- the worker ingestion surface (the thin forwarder's event feed) --------------

    /**
     * Stream-start notice from the pod: the stream is live. Trigger evaluation
     * resumes; first-ever sets persist (they never reset — first means first
     * ever, not first tonight).
     */
    fun noteStreamStart() {
        streamLive = true
        events.broadcast("stream", mapOf("live" to true))
        events.broadcast("note", mapOf("text" to "the stream is live — triggers armed"))
        maybeDispatchPod(config.snapshot()["channel"]?.toString(), "stream", "the streamer went live")
    }

    /** Stream-end notice from the pod: triggers idle; the queue drains. */
    fun noteStreamEnd() {
        streamLive = false
        events.broadcast("stream", mapOf("live" to false))
        events.broadcast("note", mapOf("text" to "the stream ended — triggers idle"))
    }

    /**
     * One ingested event — the thin forwarder's feed. Runs the trigger loop
     * ELM-side: first-ever tracking, allow-list, cooldowns, the flood cap,
     * then immediate-vs-queued dispatch. Returns the dispatch outcome.
     */
    fun ingest(event: SlopTriggerEvent): Map<String, Any?> {
        val dispatched = try {
            dispatchTrigger(event)
        } catch (e: Exception) {
            return mapOf("ok" to false, "dispatched" to false, "error" to (e.message ?: "dispatch failed"))
        }
        return mapOf("ok" to true, "dispatched" to dispatched)
    }

    companion object {
        const val MAX_ASSET_BYTES = 6 * 1024 * 1024

        /**
         * The DEFAULT slop-generation contract (the pod's AGENTS.md
         * equivalent), shipped as a resource in the ELM
         * (slop-agents-default.md). It rides every build brief when the
         * panel's agentInstructions config is EMPTY - a panel override
         * (the Settings editor) always wins, so the streamer tunes the
         * agent's standing system prompt with zero code, zero chart.
         */
        val DEFAULT_AGENT_CONTRACT: String by lazy {
            try {
                SlopEngine::class.java.classLoader
                    .getResourceAsStream("slop-agents-default.md")
                    ?.readBytes()?.toString(Charsets.UTF_8)?.trim() ?: ""
            } catch (e: Exception) {
                ""
            }
        }
    }
}
