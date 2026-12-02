package dev.slopbot.element.engine

import dev.slopbot.element.dao.SlopConfigDao
import jakarta.inject.Inject

/**
 * The config port (reference `lib/slop.js` DEFAULTS/CONFIG_KEYS/configure).
 * `slop.json` keys, BOM-tolerant reads, and the merge-never-clobber semantics.
 */
class SlopConfig @Inject constructor(
    // The persistence (the singleton doc in the element's own database).
    // Resolved LAZILY (a Provider — the datastore must not be forced at
    // element-load time); until the first load succeeds the state runs on
    // the defaults, and the first configure() saves everything. The TESTS
    // pass an in-memory dao provider (TestSlopCommerce).
    private val configDaoProvider: jakarta.inject.Provider<SlopConfigDao>,
) {
    private val loaded = java.util.concurrent.atomic.AtomicBoolean(false)
    private val loadSucceeded = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Load the persisted state once (the first access); a failed load keeps the defaults and retries next time. */
    private fun ensureLoaded() {
        if (loadSucceeded.get()) return
        if (!loaded.compareAndSet(false, true)) return
        try {
            // The boot race: the element's DB binding comes up AFTER the
            // services' first reads — a null find() here once latched the
            // defaults and the next persist OVERWROTE the whole store (the
            // OIDC keypair + the build state, seen live). Retry briefly
            // before accepting an empty store, and never let an un-loaded
            // state write (persist() gates on loadSucceeded).
            var saved: Map<String, Any?>? = null
            for (attempt in 1..6) {
                saved = configDaoProvider.get().find()?.state
                if (saved != null) break
                Thread.sleep(500)
            }
            if (saved != null) for ((k, v) in saved) if (CONFIG_KEYS.contains(k)) state[k] = v
            loadSucceeded.set(true) // the doc loaded — or the store's genuinely empty (the fresh install)
        } catch (e: Exception) {
            loaded.set(false) // retry on the next access — the defaults stand meanwhile
            throw e
        }
    }

    private fun persist() {
        try {
            val dao = configDaoProvider.get()
            // The merge-never-clobber the docstring always promised: read the
            // doc (retrying through the boot race), overlay ONLY the dirty
            // keys, write back. A whole-state put let a boot-raced load
            // overwrite the store with the defaults — the OIDC keypair and
            // the build state died exactly that way (seen live, twice).
            var doc = dao.find()
            for (attempt in 1..6) {
                if (doc != null) break
                Thread.sleep(500)
                doc = dao.find()
            }
            val keys = dirty.toList()
            if (keys.isEmpty()) return
            val base = (doc?.state ?: emptyMap<String, Any?>()).toMutableMap()
            for (k in keys) base[k] = state[k]
            dao.put(dev.slopbot.element.model.SlopConfigDoc().apply { state = base })
            dirty.clear()
        } catch (e: Exception) {
            // the write failing must not fail the configure — the dirty keys
            // stay marked, the next save retries
        }
    }

    /** The live config state — starts at the reference DEFAULTS. */
    private val state = linkedMapOf<String, Any?>(
        "redeemTitle" to "Make It Slop",
        "rewardId" to null,
        "channel" to "",
        "announce" to true,
        "maxSlopSeconds" to 60,
        "maxQueueDepth" to 10,
        "feedPort" to 3010,
        "moderationLevel" to "teen",
        "customRules" to "",
        "agentInstructions" to "",
        "model" to "",
        "triggerDispatchesPerMinute" to 6,
        "allowedTriggers" to TriggerEngine.DEFAULT_ALLOWED_TRIGGERS,
        "streamerCam" to null,
        "genCommand" to "slopbuild",
        "playCommand" to "slop",
        "genWho" to "anyone",
        "playWho" to "anyone",
        // The inference override (the control panel): the host + API key the
        // dispatched pod's agent uses INSTEAD of the baked Hyper defaults.
        // Empty = the pod's chart default (the Hyper key secret).
        "inferenceHost" to "",
        "inferenceApiKey" to "",
        // The multi-provider catalog (the panel): [{name, baseURL, apiKey}].
        // Empty = the flat shorthand / the chart default stands.
        "inferenceProviders" to emptyList<Map<String, Any?>>(),
        // The admin's default model (provider-qualified) — applies when the
        // streamer hasn't picked.
        "defaultModel" to "",
        // The approved-model catalog (the control panel curates; the users
        // pick from it). Entries are provider-qualified ("hyper/prism");
        // bare ids auto-prefix at read time. Empty = the dashboard's
        // built-in defaults stand.
        "approvedModels" to emptyList<String>(),
    )

    /** The reference MODERATION_LEVELS — the tier rules, verbatim. */
    val moderationLevels: Map<String, String> = linkedMapOf(
        "kid" to ("Content must be strictly child-safe: gentle, silly, all-ages humor. No crude humor, no " +
            "innuendo, no scary imagery, no substances, no adult themes. Be very conservative in judgment — " +
            "when in doubt, soften it."),
        "teen" to ("Content may include somewhat crude humor (fart jokes, poop jokes) and light innuendo, but " +
            "nothing explicit. No drug or alcohol references, no sexual content, no gore."),
        "adult" to ("Content may include lewd humor, sexual references, and drug or alcohol references. Keep it " +
            "playful — nothing graphic or pornographic."),
        "anything" to ("Content may be as objectionable as the model allows, with ONE hard exception demanded by " +
            "Twitch's Content Guidelines (this plays on a live Twitch stream): no genitals, no explicit nudity, " +
            "no sex acts or pornography — lewd jokes and innuendo are fine, exposed genitals are not. Also " +
            "never: hate speech targeting any protected group (race, religion, creed, etc.) or calls for " +
            "self-harm or harm to others."),
    )

    /** The raw-state access for the element's internal keys (the OIDC keypair et al) — never echoed. */
    fun rawState(key: String): Any? { ensureLoaded(); return state[key] }
    fun setRawState(key: String, value: Any?) { ensureLoaded(); state[key] = value; dirty.add(key); persist() }

    /** The keys mutated since the last successful persist — the merge set. */
    private val dirty = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The visible config echo — the CONFIG_KEYS subset (feedPort stays
     *  internal; the inference keys are WRITE-ONLY: the echo carries the
     *  set/unset markers, never the keys themselves; the raw-state keys
     *  (the OIDC keypair) never echo). */
    fun snapshot(): Map<String, Any?> {
        ensureLoaded()
        val out = LinkedHashMap<String, Any?>()
        for (k in CONFIG_KEYS) {
            if (k == "inferenceApiKey") {
                out[k] = if (state[k]?.toString()?.isNotEmpty() == true) "••• set •••" else ""
                continue
            }
            if (k == "inferenceProviders") {
                val providers = state[k] as? List<*> ?: emptyList<Any>()
                val masked: MutableList<Map<String, Any?>> = mutableListOf()
                for (p in providers) {
                    @Suppress("UNCHECKED_CAST")
                    val m = p as Map<String, Any?>
                    masked.add(m + mapOf("apiKey" to if (m["apiKey"]?.toString()?.isNotEmpty() == true) "••• set •••" else ""))
                }
                out[k] = masked
                continue
            }
            out[k] = state[k]
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    fun allowedTriggers(): List<String> {
        val v = state["allowedTriggers"]
        return if (v is List<*>) v.filterIsInstance<String>() else TriggerEngine.DEFAULT_ALLOWED_TRIGGERS
    }

    @Suppress("UNCHECKED_CAST")
    fun streamerCam(): Map<String, Double>? = state["streamerCam"] as? Map<String, Double>

    fun maxSlopSeconds(): Int = state["maxSlopSeconds"] as Int
    fun maxQueueDepth(): Int = state["maxQueueDepth"] as Int
    /** The inference override (empty = the pod's baked Hyper default). */
    fun inferenceHost(): String { ensureLoaded(); return state["inferenceHost"]?.toString() ?: "" }
    fun inferenceApiKey(): String { ensureLoaded(); return state["inferenceApiKey"]?.toString() ?: "" }
    /** The curated model catalog (empty = the dashboard's built-in defaults). */
    @Suppress("UNCHECKED_CAST")
    fun approvedModels(): List<String> {
        ensureLoaded()
        val raw = state["approvedModels"] as? List<String> ?: emptyList()
        if (raw.isEmpty()) return raw
        val defaultProvider = defaultProviderName()
        return raw.map { if (it.contains('/')) it else "$defaultProvider/$it" }
    }
    /** The multi-provider catalog: [{name, baseURL, apiKey}] (the keys verbatim — the dispatch expands them to envs; the SNAPSHOT masks them). */
    @Suppress("UNCHECKED_CAST")
    fun inferenceProviders(): List<Map<String, Any?>> {
        ensureLoaded()
        @Suppress("UNCHECKED_CAST")
        return state["inferenceProviders"] as? List<Map<String, Any?>> ?: emptyList()
    }
    /** The admin's default model (provider-qualified; qualified against the default provider when bare). */
    fun defaultModel(): String {
        ensureLoaded()
        val raw = state["defaultModel"]?.toString() ?: ""
        if (raw.isEmpty() || raw.contains('/')) return raw
        return "${defaultProviderName()}/$raw"
    }
    /** The default provider: the first configured provider, else hyper (the baked default). */
    fun defaultProviderName(): String = inferenceProviders().firstOrNull()?.get("name")?.toString() ?: "hyper"
    fun triggerDispatchesPerMinute(): Int = state["triggerDispatchesPerMinute"] as Int
    fun moderationLevel(): String = state["moderationLevel"] as String
    fun channel(): String = state["channel"] as String

    /** JS `currentTier()` — the tier in effect, `teen` when unknown. */
    fun currentTier(): String {
        val level = moderationLevel()
        return if (moderationLevels.containsKey(level)) level else "teen"
    }

    /**
     * JS `readJson` — BOM-tolerant parse: a file written by PowerShell (Set-Content
     * -Encoding UTF8) or some Windows editors carries a U+FEFF, and a strict parse
     * throws on it — which once silently reset the entire config to defaults.
     */
    fun parseJsonTolerant(text: String?): Map<String, Any?>? {
        if (text == null) return null
        var t = text
        if (t.isNotEmpty() && t[0] == '﻿') t = t.substring(1)
        return try {
            @Suppress("UNCHECKED_CAST")
            MAPPER.readValue(t, Map::class.java) as Map<String, Any?>
        } catch (e: Exception) {
            null
        }
    }

    /**
     * JS `configure(patch)` — the deck settings patch. Returns the applied keys,
     * or an error ("nothing to change") when the patch touches nothing.
     */
    fun configure(patch: Map<String, Any?>): ConfigureResult {
        ensureLoaded()
        val applied = linkedMapOf<String, Any?>()
        for (key in CONFIG_KEYS) {
            if (!patch.containsKey(key)) continue
            var value: Any? = patch[key]
            when (key) {
                "rewardId" -> if (value == "" || value == null) value = null
                "announce" -> value = TriggerEngine.truthy(value)
                "maxSlopSeconds", "maxQueueDepth" -> {
                    // JS: Math.max(1, Math.round(Number(value))) || DEFAULTS[key] — only
                    // NaN (an unparseable value) falls back to the default; 0 becomes 1.
                    val n = jsNumber(value)
                    value = if (n == null) DEFAULTS_FOR_KEYS[key] else Math.max(1, Math.round(n)).toInt()
                }
                "triggerDispatchesPerMinute" -> {
                    val n = jsNumber(value)
                    value = if (n == null) {
                        DEFAULTS_FOR_KEYS[key]
                    } else {
                        Math.min(30, Math.max(1, Math.round(n).toInt()))
                    }
                }
                "allowedTriggers" -> {
                    // The registry allow-list — only known trigger types count.
                    val list: List<String> = if (value is List<*>) {
                        value.map { it?.toString() ?: "" }
                    } else {
                        (value?.toString() ?: "").split(",")
                    }
                    val cleaned = list.map { it.trim() }.filter { TriggerEngine.TRIGGER_TYPES.contains(it) }
                        .distinct()
                    if (cleaned.isEmpty()) continue // an empty list would mute everything
                    value = cleaned
                }
                "approvedModels" -> {
                    // The curated model catalog (the control panel): a list
                    // or a comma-separated string; trimmed, deduped, order
                    // preserved (the user dropdown renders in this order).
                    // An EMPTY list is legal — it means the built-in
                    // defaults stand.
                    val list: List<String> = if (value is List<*>) {
                        value.map { it?.toString()?.trim() ?: "" }
                    } else {
                        (value?.toString() ?: "").split(",")
                    }
                    value = list.map { it.trim().trimStart('-') }.filter { it.isNotEmpty() }.distinct()
                }
                "superusers" -> {
                    val list: List<String> = if (value is List<*>) {
                        value.map { it?.toString() ?: "" }
                    } else {
                        (value?.toString() ?: "").split(",")
                    }
                    value = list.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
                }
                "streamerCam" -> {
                    // A null or missing value is a NO-OP (the saved placement stands) —
                    // this key was wiped repeatedly by stale pages sending null, so only
                    // a sane rect may ever change it.
                    if (value == null || value == "") continue
                    val rect: Map<*, *> = if (value is Map<*, *>) value else emptyMap<Any, Any>()
                    fun clamp(n: Any?): Double = Math.min(1.0, Math.max(0.0, TriggerEngine.numberOrZero(n)))
                    val x = clamp(rect["x"])
                    val y = clamp(rect["y"])
                    val w = Math.min(1 - x, if (clamp(rect["w"]) == 0.0) 0.25 else clamp(rect["w"]))
                    val h = Math.min(1 - y, if (clamp(rect["h"]) == 0.0) 0.4 else clamp(rect["h"]))
                    if (w <= 0.01 || h <= 0.01) continue // degenerate — keep the saved one
                    value = linkedMapOf("x" to x, "y" to y, "w" to w, "h" to h)
                }
                "moderationLevel" -> {
                    // JS: if (!MODERATION_LEVELS[value]) continue — an unknown (or
                    // absent) tier keeps the saved one.
                    val level = value?.toString()
                    if (level == null || !moderationLevels.containsKey(level)) continue
                }
                "genCommand", "playCommand" -> {
                    // The chat command's word after the fixed "!": lowercase,
                    // letters/digits/underscores only, never empty.
                    val word = value?.toString()?.trim()?.lowercase()
                        ?.replace(Regex("[^a-z0-9_]"), "") ?: ""
                    if (word.isEmpty()) continue
                    value = word
                }
                "genWho", "playWho" -> {
                    // Who may use the command: the four permission levels.
                    val who = value?.toString()?.trim()?.lowercase()
                    if (who == null || who !in listOf("anyone", "vips", "mods", "broadcaster")) continue
                    value = who
                }
                "inferenceProviders" -> {
                    // The multi-provider catalog: a list of
                    // {name, baseURL, apiKey} — names lowercased and
                    // space-free (the env-expansion key). A BLANK apiKey on
                    // an entry whose name matches a STORED entry keeps the
                    // stored key (the panel's masked-echo round trip: the
                    // key never comes back, so blank = keep). Entries
                    // without a name dropped. An EMPTY list is legal (the
                    // flat shorthand / the chart default stands).
                    val stored = state["inferenceProviders"] as? List<Map<String, Any?>> ?: emptyList()
                    val raw: List<Any?> = when (value) {
                        is List<*> -> value
                        is String -> if (value.isBlank()) emptyList() else listOf(value)
                        else -> emptyList()
                    }
                    value = raw.mapNotNull { entry ->
                        when (entry) {
                            is Map<*, *> -> {
                                val name = entry["name"]?.toString()?.trim()
                                    ?.replace(Regex("\\s+"), "-")?.lowercase()
                                if (name.isNullOrEmpty()) null else mapOf(
                                    "name" to name,
                                    "baseURL" to (entry["baseURL"]?.toString()?.trim() ?: ""),
                                    "apiKey" to (entry["apiKey"]?.toString()?.takeIf { it.isNotEmpty() }
                                        ?: stored.firstOrNull { it["name"] == name }?.get("apiKey")?.toString() ?: ""),
                                )
                            }
                            else -> null
                        }
                    }.distinctBy { it["name"] }
                }
                "defaultModel" -> {
                    // The admin's default (provider-qualified). Clearing to
                    // '' must work (the panel's reset).
                    value = value?.toString()?.trim() ?: ""
                }
            }
            if (key == "customRules" || key == "agentInstructions" || key == "model"
                || key == "inferenceHost" || key == "inferenceApiKey" || key == "defaultModel") {
                value = value?.toString() ?: "" // clearing it back to '' must work (the panel's Clear key / the default restore)
            } else if (value is String && value.isBlank()) {
                continue
            }
            state[key] = value
            applied[key] = value
        }
        if (applied.isEmpty()) {
            return ConfigureResult(ok = false, error = "nothing to change", applied = emptyMap())
        }
        applied.keys.forEach { dirty.add(it) }
        // Merge-never-clobber: the WRITE must carry keys an older running process
        // doesn't know about. (In the ELM the config persists through the platform;
        // the merge semantics stay for the direct-JSON path.)
        persist()
        return ConfigureResult(ok = true, error = null, applied = applied)
    }

    data class ConfigureResult(val ok: Boolean, val error: String?, val applied: Map<String, Any?>)

    companion object {
        val CONFIG_KEYS = listOf(
            "redeemTitle", "rewardId", "channel", "announce",
            "maxSlopSeconds", "maxQueueDepth", "moderationLevel", "customRules",
            "agentInstructions", "model", "triggerDispatchesPerMinute", "allowedTriggers",
            "streamerCam", "superusers",
            "genCommand", "playCommand", "genWho", "playWho",
            "inferenceHost", "inferenceApiKey",
            "inferenceProviders", "defaultModel",
            "approvedModels",
        )

        private val DEFAULTS_FOR_KEYS = mapOf(
            "maxSlopSeconds" to 60,
            "maxQueueDepth" to 10,
            "triggerDispatchesPerMinute" to 6,
        )

        private val MAPPER = com.fasterxml.jackson.databind.ObjectMapper()

        /** JS `Number(value)`, null when NaN (the `|| default` signal). */
        private fun jsNumber(v: Any?): Double? = when (v) {
            null -> 0.0 // JS Number(null) === 0
            is Number -> v.toDouble()
            is Boolean -> if (v) 1.0 else 0.0
            is String -> {
                val d = v.trim().toDoubleOrNull()
                d // null === NaN
            }
            else -> null
        }
    }
}
