package dev.slopbot.element.engine

import dev.slopbot.element.dao.InMemorySourceStore
import dev.slopbot.element.dao.SlopDao
import dev.slopbot.element.dao.SlopPatch
import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.Trigger

/**
 * The in-memory Slop DAO — the engine tests' store double. Mirrors the
 * write-through semantics of [StandardSlopDao] without MongoDB.
 */
class InMemorySlopDao : SlopDao {

    val store = InMemorySourceStore()
    private val slops = java.util.concurrent.ConcurrentHashMap<String, Slop>()

    override fun list(): List<Slop> = slops.values.sortedByDescending { it.timestamp }

    override fun findByStreamer(streamerLogin: String): List<Slop> =
        slops.values.filter { it.streamer?.login?.equals(streamerLogin, ignoreCase = true) == true }
            .sortedByDescending { it.timestamp }

    override fun findByName(name: String): Slop? = slops[name]

    override fun findById(id: String): Slop? =
        slops.values.firstOrNull { it.id.toHexString() == id }

    override fun names(): Set<String> = slops.keys.toSet()

    override fun put(slop: Slop, source: String, tags: List<String>, streamerLogin: String?): Slop {
        val previous = slops[slop.name]
        val now = System.currentTimeMillis()
        slop.timestamp = previous?.timestamp ?: slop.timestamp.takeIf { it > 0 } ?: now
        slop.tags = linkedSetOf<String>().apply {
            addAll(previous?.tags ?: emptyList())
            addAll(tags)
        }.toMutableList()
        if (slop.creator == null) slop.creator = previous?.creator
        if (slop.creator == null && slop.metadata.author != null) {
            slop.creator = Participant(id = null, login = slop.metadata.author, displayName = slop.metadata.author)
        }
        if (slop.streamer == null) slop.streamer = previous?.streamer
        if (slop.streamer == null) slop.streamer = Participant(id = null, login = streamerLogin, displayName = null)
        slop.playCount = previous?.playCount ?: 0
        slop.lastPlayedAt = previous?.lastPlayedAt
        slop.visibility = previous?.visibility ?: slop.visibility
        slop.publishedAt = previous?.publishedAt ?: slop.publishedAt
        slop.shareToken = previous?.shareToken ?: slop.shareToken
        slop.qualifiedPlays = previous?.qualifiedPlays ?: 0
        slop.qualifiedPlays7d = previous?.qualifiedPlays7d ?: 0
        slop.qualifiedPlays30d = previous?.qualifiedPlays30d ?: 0
        slop.lastQualifiedAt = previous?.lastQualifiedAt
        slop.assignmentCount = previous?.assignmentCount ?: 0
        slop.reactionLike = previous?.reactionLike ?: 0
        slop.reactionLaugh = previous?.reactionLaugh ?: 0
        slop.reactionLove = previous?.reactionLove ?: 0
        slop.lastReactedAt = previous?.lastReactedAt
        slop.source = store.put(slop.name, "text/javascript", slop.name, source.toByteArray(Charsets.UTF_8))
        slops[slop.name] = slop
        return slop
    }

    override fun update(name: String, patch: SlopPatch): Slop? {
        val slop = slops[name] ?: return null
        var touched = false
        patch.triggers?.let { slop.triggers = it.toMutableList(); touched = true }
        patch.cooldownSeconds?.let { slop.cooldownSeconds = it; touched = true }
        patch.slopCommand?.let { slop.slopCommand = it; touched = true }
        patch.suspended?.let { slop.suspended = it; touched = true }
        patch.nsfw?.let { slop.nsfw = it; touched = true }
        patch.pending?.let { slop.moderation = if (it) Slop.MODERATION_PENDING else Slop.MODERATION_APPROVED; touched = true }
        patch.moderation?.let { slop.moderation = it; touched = true }
        patch.title?.let { slop.displayName = it; touched = true }
        patch.tags?.let { slop.tags = it.toMutableList(); touched = true }
        patch.agentRemarks?.let { slop.agentRemarks = it.toMutableList(); touched = true }
        patch.contentRemarks?.let { slop.contentRemarks = it.toMutableList(); touched = true }
        patch.owner?.let { slop.streamer = it; touched = true }
        patch.creator?.let { slop.creator = it; touched = true }
        patch.hidden?.let { slop.hidden = it; touched = true }
        patch.visibility?.let { slop.visibility = it; touched = true }
        patch.publishedAt?.let { slop.publishedAt = it; touched = true }
        patch.shareToken?.let { slop.shareToken = it; touched = true }
        patch.assignmentCount?.let { slop.assignmentCount = it; touched = true }
        return if (touched) slop else null
    }

    override fun bumpPlay(name: String): Boolean {
        val slop = slops[name] ?: return false
        slop.playCount += 1
        slop.lastPlayedAt = System.currentTimeMillis()
        return true
    }

    // --- the reaction counters (the slop-reactions design, pass 1) ---------------

    override fun applyReactionDelta(name: String, delta: dev.slopbot.element.model.ReactionDelta, atMs: Long): Boolean {
        val slop = slops[name] ?: return false
        if (delta.none) return true
        slop.reactionLike += delta.like
        slop.reactionLaugh += delta.laugh
        slop.reactionLove += delta.love
        slop.lastReactedAt = atMs
        return true
    }

    override fun setReactionTally(name: String, tally: dev.slopbot.element.model.ReactionTally, atMs: Long?): Boolean {
        val slop = slops[name] ?: return false
        slop.reactionLike = tally.like
        slop.reactionLaugh = tally.laugh
        slop.reactionLove = tally.love
        if (atMs != null) slop.lastReactedAt = atMs
        return true
    }

    // --- the qualified-play credit trail (the public-slops design, pass 1) ------

    /** Every recorded play event — the tests' audit trail. */
    val plays = java.util.concurrent.CopyOnWriteArrayList<dev.slopbot.element.model.SlopPlay>()

    /** The daily rollups, (slopId|day) → count. */
    val playDays = java.util.concurrent.ConcurrentHashMap<String, Long>()

    override fun recordPlay(play: dev.slopbot.element.model.SlopPlay) {
        plays.add(play)
    }

    override fun hasQualifiedPlay(name: String, channel: String, actorLogin: String, sinceMs: Long): Boolean =
        plays.any {
            it.slopName == name && it.channel == channel && it.actorLogin == actorLogin &&
                it.qualified && it.timestamp >= sinceMs
        }

    override fun creditQualifiedPlay(name: String, day: String, atMs: Long) {
        val slop = slops[name] ?: return
        slop.qualifiedPlays += 1
        slop.lastQualifiedAt = atMs
        val slopId = slop.id.toHexString()
        playDays.merge("$slopId|$day", 1L, Long::plus)
        slop.qualifiedPlays7d = qualifiedPlaysSince(name, java.time.LocalDate.parse(day).minusDays(6).toString())
        slop.qualifiedPlays30d = qualifiedPlaysSince(name, java.time.LocalDate.parse(day).minusDays(29).toString())
    }

    override fun qualifiedPlaysSince(name: String, sinceDay: String): Long {
        val slopId = slops[name]?.id?.toHexString() ?: return 0
        return playDays.filterKeys { it.startsWith("$slopId|") && it.substringAfter('|') >= sinceDay }.values.sum()
    }

    // --- publishing & the public gallery (pass 2) ---------------------------------

    /** The trigger assignments — pass 3 populates; pass 2 only clears them. */
    val bindings = java.util.concurrent.CopyOnWriteArrayList<dev.slopbot.element.model.SlopBinding>()

    override fun setShareToken(name: String, token: String?): Boolean {
        val slop = slops[name] ?: return false
        slop.shareToken = token
        return true
    }

    override fun findByShareToken(token: String): Slop? = slops.values.firstOrNull { it.shareToken == token }

    override fun listPublic(): List<Slop> = slops.values.filter {
        it.visibility == Slop.VISIBILITY_PUBLIC && !it.hidden && it.moderation == Slop.MODERATION_APPROVED && !it.suspended
    }

    override fun deleteBindingsForSlop(slopId: String): Int {
        val doomed = bindings.filter { it.slopId == slopId }
        bindings.removeAll(doomed.toSet())
        return doomed.size
    }

    override fun listBindings(channel: String): List<dev.slopbot.element.model.SlopBinding> =
        bindings.filter { it.channel == channel }.sortedBy { it.slopName }

    override fun findBinding(channel: String, slopName: String): dev.slopbot.element.model.SlopBinding? =
        bindings.firstOrNull { it.channel == channel && it.slopName == slopName }

    override fun putBinding(binding: dev.slopbot.element.model.SlopBinding): dev.slopbot.element.model.SlopBinding {
        bindings.removeAll { it.channel == binding.channel && it.slopName == binding.slopName }
        bindings.add(binding)
        return binding
    }

    override fun deleteBinding(channel: String, slopName: String): Boolean =
        bindings.removeIf { it.channel == channel && it.slopName == slopName }

    override fun activeAssignments(slopId: String): List<dev.slopbot.element.model.SlopBinding> =
        bindings.filter { it.slopId == slopId && it.enabled && it.triggers.isNotEmpty() }

    override fun setTriggerKey(name: String, key: String?): Boolean {
        val slop = slops[name] ?: return false
        slop.triggerKey = key
        return true
    }

    override fun delete(name: String): Boolean = slops.remove(name) != null

    override fun readSource(name: String): String? {
        val doc = slops[name] ?: return null
        return store.get(doc.source)?.toString(Charsets.UTF_8)
    }
}

/** Test helper — a minimal valid slop source. */
fun validSlopSource(
    title: String = "Test Slop",
    author: String = "testauthor",
    triggers: String = "",
): String = """
    export const meta = {
        title: '$title',
        author: '$author',
        $triggers
    };
    export function init(ctx) { ctx.clear?.(); }
    export function frame(ctx, dt) { return false; }
""".trimIndent()
