package dev.slopbot.element.dao

import dev.slopbot.element.spi.SlopbotDatabase
import dev.slopbot.element.model.Participant
import dev.slopbot.element.model.Slop
import dev.slopbot.element.model.SlopAsset
import dev.morphia.query.filters.Filters
import jakarta.inject.Inject
import jakarta.inject.Singleton

/**
 * The standard [SlopDao] — Morphia against the element's `slopbot` database,
 * write-through semantics ported from the reference `lib/store.js`.
 */
@Singleton
class StandardSlopDao @Inject constructor(
    private val database: SlopbotDatabase,
    private val sourceStore: SourceStore,
    private val assetDao: SlopAssetDao,
) : SlopDao {

    private val SLOP_MIME = "text/javascript"

    private val datastore get() = database.datastore

    override fun list(): List<Slop> =
        datastore.find(Slop::class.java)
            .iterator()
            .toList()
            .sortedByDescending { it.timestamp }

    override fun findByStreamer(streamerLogin: String): List<Slop> =
        datastore.find(Slop::class.java)
            .filter(Filters.eq("streamer.login", streamerLogin))
            .iterator()
            .toList()
            .sortedByDescending { it.timestamp }

    override fun findByName(name: String): Slop? =
        datastore.find(Slop::class.java)
            .filter(Filters.eq("name", name))
            .firstOrNull()

    override fun findById(id: String): Slop? {
        // The permalink's resolve path — anything that is not a valid ObjectId
        // (a name, a legacy token, garbage) simply does not match.
        val oid = try {
            org.bson.types.ObjectId(id)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return datastore.find(Slop::class.java)
            .filter(Filters.eq("_id", oid))
            .firstOrNull()
    }

    override fun names(): Set<String> =
        datastore.find(Slop::class.java)
            .iterator()
            .toList()
            .map { it.name }
            .toSet()

    override fun put(slop: Slop, source: String, tags: List<String>, streamerLogin: String?): Slop {
        val now = System.currentTimeMillis()
        val previous = findByName(slop.name)
        val sourceRef = sourceStore.put(slop.name, SLOP_MIME, slop.name, source.toByteArray(Charsets.UTF_8))

        // JS putSlop: timestamp: previous?.timestamp ?? entry.createdAt ?? now
        slop.timestamp = previous?.timestamp ?: slop.timestamp.takeIf { it > 0 } ?: now
        // JS: tags: [...new Set([...(previous?.tags ?? []), ...tags])]
        slop.tags = linkedSetOf<String>().apply {
            addAll(previous?.tags ?: emptyList())
            addAll(tags)
        }.toMutableList()
        // JS: creator: entry.creator ?? previous?.creator ?? (entry.author ? {...} : null)
        if (slop.creator == null) slop.creator = previous?.creator
        if (slop.creator == null && slop.metadata.author != null) {
            slop.creator = Participant(
                id = null,
                login = slop.metadata.author,
                displayName = slop.metadata.author,
            )
        }
        // JS: streamer: previous?.streamer ?? { id: null, login: streamer ?? null }
        if (slop.streamer == null) slop.streamer = previous?.streamer
        if (slop.streamer == null) slop.streamer = Participant(id = null, login = streamerLogin, displayName = null)
        // JS: playCount: previous?.playCount ?? 0; lastPlayedAt: previous?.lastPlayedAt ?? null
        slop.playCount = previous?.playCount ?: 0
        slop.lastPlayedAt = previous?.lastPlayedAt
        // The public-slops fields ride the record through re-puts (an update
        // re-puts the loaded doc; a fresh object keeps the defaults).
        slop.visibility = previous?.visibility ?: slop.visibility
        slop.publishedAt = previous?.publishedAt ?: slop.publishedAt
        slop.shareToken = previous?.shareToken ?: slop.shareToken
        slop.qualifiedPlays = previous?.qualifiedPlays ?: 0
        slop.qualifiedPlays7d = previous?.qualifiedPlays7d ?: 0
        slop.qualifiedPlays30d = previous?.qualifiedPlays30d ?: 0
        slop.lastQualifiedAt = previous?.lastQualifiedAt
        slop.assignmentCount = previous?.assignmentCount ?: 0
        slop.source = sourceRef

        datastore.save(slop)
        return slop
    }

    override fun update(name: String, patch: SlopPatch): Slop? {
        val slop = findByName(name) ?: return null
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
        patch.metrics?.let { slop.buildMetrics = it; touched = true }
        patch.hidden?.let { slop.hidden = it; touched = true }
        patch.visibility?.let { slop.visibility = it; touched = true }
        patch.publishedAt?.let { slop.publishedAt = it; touched = true }
        patch.shareToken?.let { slop.shareToken = it; touched = true }
        patch.assignmentCount?.let { slop.assignmentCount = it; touched = true }
        if (!touched) return null
        datastore.save(slop)
        return slop
    }

    override fun bumpPlay(name: String): Boolean {
        val slop = findByName(name) ?: return false
        slop.playCount += 1
        slop.lastPlayedAt = System.currentTimeMillis()
        datastore.save(slop)
        return true
    }

    // --- the reaction counters (the slop-reactions design, pass 1) ----------------

    override fun applyReactionDelta(name: String, delta: dev.slopbot.element.model.ReactionDelta, atMs: Long): Boolean {
        // A no-op transition (the idempotent re-cast) never writes.
        if (delta.none) return true
        // DATABASE-SIDE atomic $inc — never read-modify-save: a public slop
        // takes reaction writes from visitors on OTHER streamers' pods, and a
        // load-mutate-save race across pods would corrupt the cache. The
        // `$inc`s and the lastReactedAt stamp land in one server-side write.
        val result = datastore.getCollection(Slop::class.java).updateOne(
            com.mongodb.client.model.Filters.eq("name", name),
            com.mongodb.client.model.Updates.combine(
                com.mongodb.client.model.Updates.inc("reactionLike", delta.like),
                com.mongodb.client.model.Updates.inc("reactionLaugh", delta.laugh),
                com.mongodb.client.model.Updates.inc("reactionLove", delta.love),
                com.mongodb.client.model.Updates.set("lastReactedAt", atMs),
            ),
        )
        return result.matchedCount == 1L
    }

    override fun setReactionTally(
        name: String,
        tally: dev.slopbot.element.model.ReactionTally,
        atMs: Long?,
    ): Boolean {
        // The recount repair: the tally was counted off the reaction
        // documents (the record); it lands on the cache in one write. The
        // values may equal the cache (matched-but-unmodified), so the truth
        // test is the MATCH, not the modification.
        val updates = mutableListOf(
            com.mongodb.client.model.Updates.set("reactionLike", tally.like),
            com.mongodb.client.model.Updates.set("reactionLaugh", tally.laugh),
            com.mongodb.client.model.Updates.set("reactionLove", tally.love),
        )
        if (atMs != null) updates += com.mongodb.client.model.Updates.set("lastReactedAt", atMs)
        val result = datastore.getCollection(Slop::class.java).updateOne(
            com.mongodb.client.model.Filters.eq("name", name),
            com.mongodb.client.model.Updates.combine(*updates.toTypedArray()),
        )
        return result.matchedCount == 1L
    }

    // --- the qualified-play credit trail (pass 1) ---------------------------------

    override fun recordPlay(play: dev.slopbot.element.model.SlopPlay) {
        datastore.save(play)
    }

    override fun hasQualifiedPlay(name: String, channel: String, actorLogin: String, sinceMs: Long): Boolean {
        val slop = findByName(name) ?: return false
        return datastore.find(dev.slopbot.element.model.SlopPlay::class.java)
            .filter(
                Filters.eq("slopId", slop.id.toHexString()),
                Filters.eq("channel", channel),
                Filters.eq("actorLogin", actorLogin),
                Filters.eq("qualified", true),
                Filters.gte("timestamp", sinceMs),
            )
            .firstOrNull() != null
    }

    override fun creditQualifiedPlay(name: String, day: String, atMs: Long) {
        val slop = findByName(name) ?: return
        val slopId = slop.id.toHexString()
        slop.qualifiedPlays += 1
        slop.lastQualifiedAt = atMs
        // The day's rollup (upsert) — the source for the rolling windows.
        val rollup = datastore.find(dev.slopbot.element.model.SlopPlayDay::class.java)
            .filter(Filters.eq("slopId", slopId), Filters.eq("day", day))
            .firstOrNull() ?: dev.slopbot.element.model.SlopPlayDay().apply {
            this.slopId = slopId
            this.day = day
        }
        rollup.qualified += 1
        datastore.save(rollup)
        // Recompute the windows from the rollups (≤ 30 documents — never the events).
        slop.qualifiedPlays7d = rollupsSince(slopId, dayMinus(day, 6))
        slop.qualifiedPlays30d = rollupsSince(slopId, dayMinus(day, 29))
        datastore.save(slop)
    }

    override fun qualifiedPlaysSince(name: String, sinceDay: String): Long {
        val slop = findByName(name) ?: return 0
        return rollupsSince(slop.id.toHexString(), sinceDay)
    }

    private fun rollupsSince(slopId: String, sinceDay: String): Long =
        datastore.find(dev.slopbot.element.model.SlopPlayDay::class.java)
            .filter(Filters.eq("slopId", slopId), Filters.gte("day", sinceDay))
            .iterator()
            .toList()
            .sumOf { it.qualified }

    /** `day` minus [days], as `yyyy-MM-dd` (ISO dates order lexicographically). */
    private fun dayMinus(day: String, days: Int): String =
        java.time.LocalDate.parse(day).minusDays(days.toLong()).toString()

    // --- publishing & the public gallery (pass 2) ---------------------------------

    override fun setShareToken(name: String, token: String?): Boolean {
        val slop = findByName(name) ?: return false
        slop.shareToken = token
        datastore.save(slop)
        return true
    }

    override fun findByShareToken(token: String): Slop? =
        datastore.find(Slop::class.java)
            .filter(Filters.eq("shareToken", token))
            .firstOrNull()

    override fun listPublic(): List<Slop> =
        datastore.find(Slop::class.java)
            .filter(
                Filters.eq("visibility", Slop.VISIBILITY_PUBLIC),
                Filters.eq("hidden", false),
                Filters.eq("moderation", Slop.MODERATION_APPROVED),
                Filters.eq("suspended", false),
            )
            .iterator()
            .toList()

    override fun deleteBindingsForSlop(slopId: String): Int {
        val bindings = datastore.find(dev.slopbot.element.model.SlopBinding::class.java)
            .filter(Filters.eq("slopId", slopId))
            .iterator()
            .toList()
        bindings.forEach { datastore.delete(it) }
        return bindings.size
    }

    private fun bindingKey(channel: String, slopName: String) =
        Filters.and(Filters.eq("channel", channel), Filters.eq("slopName", slopName))

    override fun listBindings(channel: String): List<dev.slopbot.element.model.SlopBinding> =
        datastore.find(dev.slopbot.element.model.SlopBinding::class.java)
            .filter(Filters.eq("channel", channel))
            .iterator()
            .toList()
            .sortedBy { it.slopName }

    override fun findBinding(channel: String, slopName: String): dev.slopbot.element.model.SlopBinding? =
        datastore.find(dev.slopbot.element.model.SlopBinding::class.java)
            .filter(bindingKey(channel, slopName))
            .firstOrNull()

    override fun putBinding(binding: dev.slopbot.element.model.SlopBinding): dev.slopbot.element.model.SlopBinding {
        datastore.save(binding)
        return binding
    }

    override fun deleteBinding(channel: String, slopName: String): Boolean {
        val existing = findBinding(channel, slopName) ?: return false
        datastore.delete(existing)
        return true
    }

    override fun activeAssignments(slopId: String): List<dev.slopbot.element.model.SlopBinding> =
        datastore.find(dev.slopbot.element.model.SlopBinding::class.java)
            .filter(Filters.eq("slopId", slopId), Filters.eq("enabled", true))
            .iterator()
            .toList()
            .filter { it.triggers.isNotEmpty() }

    override fun setTriggerKey(name: String, key: String?): Boolean {
        val slop = findByName(name) ?: return false
        slop.triggerKey = key
        datastore.save(slop)
        return true
    }

    override fun delete(name: String): Boolean {
        val doc = findByName(name) ?: return false
        sourceStore.delete(doc.source)
        datastore.delete(doc)
        // Its own assets go with it (shared pool assets are untouched).
        assetDao.list(name).forEach { assetDao.delete(it.name) }
        return true
    }

    override fun readSource(name: String): String? {
        val doc = findByName(name) ?: return null
        val bytes = sourceStore.get(doc.source ?: return null) ?: return null
        return bytes.toString(Charsets.UTF_8)
    }
}

/**
 * The standard [SlopAssetDao].
 */
@Singleton
class StandardSlopAssetDao @Inject constructor(
    private val database: SlopbotDatabase,
    private val sourceStore: SourceStore,
) : SlopAssetDao {

    private val datastore get() = database.datastore

    override fun list(tag: String?): List<SlopAsset> {
        val query = datastore.find(SlopAsset::class.java)
        if (tag != null) query.filter(Filters.eq("tags", tag))
        return query.iterator().toList()
    }

    override fun findByName(name: String): SlopAsset? =
        datastore.find(SlopAsset::class.java)
            .filter(Filters.eq("name", name))
            .firstOrNull()

    override fun findById(id: String): SlopAsset? = try {
        datastore.find(SlopAsset::class.java)
            .filter(Filters.eq("_id", org.bson.types.ObjectId(id)))
            .firstOrNull()
    } catch (e: IllegalArgumentException) {
        null // not an ObjectId hex string
    }

    override fun put(asset: SlopAsset, bytes: ByteArray): SlopAsset {
        val ref = sourceStore.put(asset.name, asset.mimeType, asset.metadata.originalFilename, bytes)
        asset.source = ref
        asset.timestamp = if (asset.timestamp > 0) asset.timestamp else System.currentTimeMillis()
        datastore.save(asset)
        return asset
    }

    override fun replaceBytes(name: String, bytes: ByteArray): SlopAsset? {
        val asset = findByName(name) ?: return null
        val previous = asset.source
        val ref = sourceStore.put(asset.name, asset.mimeType, asset.metadata.originalFilename, bytes)
        // The previous revision is pinned: it stays in the store and in the
        // record's history — never deleted, so anything holding the old ref
        // (a bundle already inlined, an MCP `assets.read` id in flight) keeps
        // working against the old revision.
        if (previous != null) asset.revisions.add(previous)
        asset.source = ref
        datastore.save(asset)
        return asset
    }

    override fun readBytes(asset: SlopAsset): ByteArray? = sourceStore.get(asset.source)

    override fun setState(name: String, state: String): SlopAsset? {
        val asset = findByName(name) ?: return null
        asset.state = state
        datastore.save(asset)
        return asset
    }

    override fun delete(name: String): Boolean {
        val asset = findByName(name) ?: return false
        sourceStore.delete(asset.source)
        datastore.delete(asset)
        return true
    }
}
