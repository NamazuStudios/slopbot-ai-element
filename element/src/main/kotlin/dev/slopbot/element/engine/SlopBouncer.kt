package dev.slopbot.element.engine

/**
 * Thrown by [SlopBouncer.inspect] when the code may not pass. The message is
 * the user-facing reason, ported verbatim from the reference implementation.
 */
class SlopRejectedException(message: String) : Exception(message)

/**
 * The bouncer (`inspectSlopCode` port, `lib/slop.js`) — the static gate every
 * slop's source passes before it may register. Byte-for-byte semantics:
 *
 * - the source is a string of at most 250*1024 UTF-16 code units
 *   ([MAX_SLOP_CODE_BYTES]);
 * - it must export `const meta`;
 * - it must export `function init` or `function frame`;
 * - it must not match any denylist pattern.
 *
 * Error messages match the original: "slop code exceeds the 250 KB cap"
 * (`Math.round(MAX_SLOP_CODE_BYTES / 1024)`), "no meta block",
 * "no init/frame exports", and "the bouncer says no: <label>".
 */
object SlopBouncer {

    /** JS: `const MAX_SLOP_CODE_BYTES = 250 * 1024`. */
    const val MAX_SLOP_CODE_BYTES = 250 * 1024

    /** JS: `Math.round(MAX_SLOP_CODE_BYTES / 1024)` — the number in the size message. */
    const val MAX_SLOP_CODE_KB = MAX_SLOP_CODE_BYTES / 1024

    // JS denylist — [pattern, label], tested in order. The Kotlin regexes mirror the
    // JS patterns exactly (note the escaping: JS `/\brequire\s*\(/` etc.).
    private val DENYLIST: List<Pair<Regex, String>> = listOf(
        Regex("""\brequire\s*\(""") to "require()",
        Regex("""from\s+['"]node:""") to "node: import",
        Regex("""\bfetch\s*\(""") to "fetch()",
        Regex("""\bXMLHttpRequest\b""") to "XMLHttpRequest",
        Regex("""new\s+WebSocket\b""") to "WebSocket",
        Regex("""importScripts\s*\(""") to "importScripts",
        Regex("""\beval\s*\(""") to "eval()",
        Regex("""new\s+Function\b""") to "new Function",
        Regex("""document\s*\.\s*cookie""") to "document.cookie",
        Regex("""\blocalStorage\b""") to "localStorage",
        Regex("""\bsessionStorage\b""") to "sessionStorage",
        Regex("""\bindexedDB\b""") to "indexedDB",
        Regex("""\bpostMessage\s*\(""") to "postMessage",
        Regex("""document\s*\.\s*domain""") to "document.domain",
    )

    private val META_EXPORT = Regex("""export\s+const\s+meta\b""")
    private val INIT_OR_FRAME_EXPORT = Regex("""export\s+function\s+(init|frame)\b""")

    /**
     * The secret-echo guard (the 2026-12-08 ruling on the prompt-instruction
     * channel): slop sources are served OPEN via the bundle route, and the
     * build pod carries env credentials (inference keys, Twitch tokens, the
     * http trigger key). A hostile or careless build could echo one into
     * canvas text where anyone can read it — the bouncer rejects
     * secret-SHAPED strings outright, engine-side, never trusting the
     * prompt. Patterns: provider key prefixes, AWS/Twitch/Slack/GitHub
     * token shapes, 32+ hex runs, 32+ base64url runs, env-var lookups, and
     * the pod's own env names.
     */
    private val SECRET_SHAPED: List<Pair<Regex, String>> = listOf(
        Regex("""\bsk-[A-Za-z0-9_-]{16,}""") to "api key shape (sk-…)",
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}""") to "github token shape",
        Regex("""\bAKIA[0-9A-Z]{16}\b""") to "aws key shape",
        Regex("""\bxox[baprs]-[A-Za-z0-9-]{10,}""") to "slack token shape",
        Regex("""\bAIza[0-9A-Za-z_-]{30,}""") to "google api key shape",
        Regex("""\b[0-9a-fA-F]{32,}\b""") to "hex token run (32+)",
        Regex("""\b[A-Za-z0-9_-]{32,}\b""") to "base64url token run (32+)",
        Regex("""\bBearer\s+[A-Za-z0-9._-]{16,}""") to "bearer token",
        Regex("""process\s*\.\s*env\b""") to "process.env",
        Regex("""\b(SLOP_TWITCH_OAUTH_TOKEN|SLOP_TWITCH_CLIENT_ID|INFERENCE_API_KEY|POD_WS_TOKEN|SLOP_TWITCH_USERNAME)\b""") to "pod credential env name",
    )

    /**
     * Gates the given source. Returns silently when the code passes; throws
     * [SlopRejectedException] with the original error message when it does not.
     */
    fun inspect(code: String?) {
        // JS: `typeof code !== 'string' || code.length > MAX_SLOP_CODE_BYTES` — the length
        // is UTF-16 code units (Kotlin's String.length is the same measure), so a boundary
        // behaves identically.
        if (code == null || code.length > MAX_SLOP_CODE_BYTES) {
            throw SlopRejectedException("slop code exceeds the $MAX_SLOP_CODE_KB KB cap")
        }
        if (!META_EXPORT.containsMatchIn(code)) throw SlopRejectedException("no meta block")
        if (!INIT_OR_FRAME_EXPORT.containsMatchIn(code)) throw SlopRejectedException("no init/frame exports")
        for ((pattern, label) in DENYLIST) {
            if (pattern.containsMatchIn(code)) throw SlopRejectedException("the bouncer says no: $label")
        }
        for ((pattern, label) in SECRET_SHAPED) {
            if (pattern.containsMatchIn(code)) {
                throw SlopRejectedException("the bouncer says no: $label — slop sources are public; never embed secrets")
            }
        }
    }
}
