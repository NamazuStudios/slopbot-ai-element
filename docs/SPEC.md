# SlopBot AI Element — Implementation SPEC (first pass)

The design of record is the **AI Slop Bot design notebook** (Namazu Cloud); this file is the distilled, implementation-ready contract for this repository. Reference implementation (behavioral oracle, JS): `NamazuStudios/slopbot-ai` — **reference only, never shipped**. All review decisions below are binding (from the designer, 2026-11-24).

## Architecture in one paragraph

SlopBot AI is the slop engine as a service: any Twitch user is a self-serve tenant (login == their Twitch channel; they see only their own slops). The Elements deployment runs this element (**the ELM**) as the control plane: the data authority (Morphia/MongoDB + GridFS), the MCP tool surface (the ONLY way agents read/write data), the relay (OBS overlay websocket ↔ pod webserver), and the dispatcher (Twitch events → Conductor job → per-stream worker pod). The per-stream pod's main container (the **worker**) runs this same element in worker mode: it monitors the streamer's chat/EventSub, evaluates triggers, and triggers slops directly — persisting everything through the ELM's MCP surface.

## Binding decisions (do not revisit)

- **Kotlin.** The engine is re-implemented in Kotlin in this element. The JS is reference-only. Parity harness: the regression suite in `NamazuStudios/slopbot-ai` (`scripts/regression.js`).
- **All data lives in the database.** One shared `slopbot` DB, tenant-scoped; this element's APIs are the data authority. The pod holds no data.
- **Identity: instance-local OIDC.** Sessions are Elements-issued (Twitch-only login; login == channel). No Namazu Cloud in the trust path.
- **Endpoint rule:** every endpoint lives under the element's REST root with `slop` in the path (e.g. `/slop/api/...`). No system-endpoint collisions.
- **MCP tools execute inside this ELM**; agent pods call them over the network; OIDC enforces.
- **Asset access:** `assets.read` returns the large-object id (fetch via the Large Object API); 8 MiB cap.
- **`slops.update` keeps a running history of 50 modifications.**
- **Assets:** one shared pool (Namazu-provided) for now; schema must not preclude per-tenant assets later. Replace = new revision, slops pinned to old.
- **No mock agent.**
- **Superuser** = an Elements user with SUPERUSER status; impersonation = acting-identity header; audit = append-only, superuser-readable; impersonation is main-dashboard only; admins can reassign slop fields (owner, creator).
- **Remarks (two kinds, both records):** `agentRemarks` (process: narration, CHAT SUMMARY, build notes) and `contentRemarks` (about the contents) — both searchable via the MetadataSpec; a remark may be a separately linked document.

## Repository layout (Maven multi-module, element-example conventions)

```
slopbot-ai-element/
  pom.xml                  # parent: dev.slopbot:element-aggregator
  api/                     # exported interfaces + DTOs (classified jar)
  element/                 # impl: entities, DAO, REST, MCP, engine, guice → builds the .elm
  docs/                    # this spec
```

> **SCOPE CHANGE (designer decision, 2026-11-24 — "thin forwarder"):** the former
> `worker/` module (a Kotlin `WorkerMain` pod runner) is **REMOVED**. The pod's
> main container is a thin Node forwarder implemented in the POD repo
> (NamazuStudios/slopbot-ai-pod); this element repo ships ONLY the ELM server
> side. All trigger evaluation runs ELM-side, via the worker event-ingestion
> surface below. The spec's earlier "in the pod's worker, the live bot" split is
> withdrawn; the engine is one ELM-side engine plus the ingestion surface.

Module conventions (from `NamazuStudios/element-example` — copy its pom shapes):
- `api` — pure interfaces/DTOs; classified jar `dev.slopbot.api`.
- `element` — `@ElementDefinition(recursive = true)` `package-info.java`, `@GuiceElementModule`, element dependencies `dev.getelements.elements.sdk.dao`, `dev.getelements.elements.sdk.service`, `dev.getelements.elements.sdk.mongo`; REST via Jakarta RS registered through an `Application` subclass (`@ElementServiceImplementation` + `@ElementServiceExport`); WebSockets via `@ServerEndpoint`; Morphia entities `@Entity(useDatabase = "slopbot")`; **set the element attribute `dev.getelements.elements.element.rs.root` = `/slop/api`** (via `@ElementDefaultAttribute`).
- `worker` — a main class (`WorkerMain.kt`) that boots the element in worker mode: reads env (`ELEMENTS_*`, `SLOP_STREAMER`, `SLOP_MCP_URL`, `SLOP_OIDC_TOKEN`, Twitch credentials), connects Twitch IRC + EventSub, evaluates triggers, dispatches slop plays, and talks to the ELM over MCP/REST. Runs inside a minimal Elements runtime (mirror `element-example`'s `debug` module pattern — a small runner that loads the built `.elm`).

## Data model (`element/src/main/kotlin/dev/slopbot/model/` + `dao/`)

Morphia entities — `@Entity(useDatabase = "slopbot", value = "slops")` / `"slopAssets"`:

**Slop**: `ObjectId id`; `@Indexed(unique) String name` (e.g. `savorysailor-tomato-tribunal.js`); `String displayName` (title); `Long timestamp`; `List<String> tags` (`["legacy"]`); `@Embedded Participant creator` (`{id, login, displayName}` — the chat user who prompted); `@Embedded Participant streamer` (the tenant owner — the streamer whose chat created it); `String moderation` (`PENDING|APPROVED|REJECTED|SUSPENDED`); `boolean suspended`; `@Embedded List<Trigger> triggers`; `Integer cooldownSeconds`; `boolean slopCommand`; `Integer playCount`; `Long lastPlayedAt`; `@Embedded Metadata metadata` (`{short, author, summary, controls, moderationLevel}`); `@Embedded LargeObjectRef source` (`{ObjectId id, String mimeType, String originalFilename, String state}` → GridFS); `@Embedded List<Remark> agentRemarks`; `@Embedded List<Remark> contentRemarks`.

**SlopAsset**: `ObjectId id`; `@Indexed(unique) String name` (`shared/boing` or `<slop-name>/boing`); `String displayName` (bare sample name); `Long timestamp`; `List<String> tags` (`["shared"]` | `["slop", "<slop-name>"]`); `String kind` (`AUDIO|VIDEO`); `String mimeType`; `@Embedded Metadata metadata` (`{originalFilename}`); `@Embedded LargeObjectRef source`; `@Embedded List<Remark> agentRemarks`; `@Embedded List<Remark> contentRemarks`.

**Remark**: `{ String text; String kind (`AGENT_BUILD`|`CONTENT`); Long timestamp; String author; }` — searchable via the MetadataSpec; a remark may carry a `LargeObjectRef linkedDoc` (a separately linked document).

**Trigger**: `{ String type (`chat|firstchat|follow|firstfollow|sub|resub|subgift|raid|cheer|redemption`); String mode (`exact|contains|starts|ends|word|wildcard|regex`); List<String> patterns; Boolean caseSensitive; String who (`anyone|mods|broadcaster`); Integer minViewers; Integer minBits; String rewardId; boolean enabled; boolean bypassCooldown; String source (`streamer|creator`); }` — creator-sourced triggers are PROPOSALS (see engine rules).

**Metadata/searchability:** register a `MetadataSpec` on the application configuration so `metadata` + remarks are queryable per the Elements manual ("Metadata Spec", queries). Indexed fields stay in `tags`.

DAOs (Guice `PrivateModule`, exposed): `SlopDao`, `SlopAssetDao` — tenant-scoped queries (`streamer.login`); write-through semantics ported from `lib/store.js`: register, triggers save, suspend, cooldown changes, verdicts, `$inc` play statistics; source cache refreshed on registration.

## REST surface (Jakarta RS, all under `/slop/api`)

Session auth = Elements session (`Authorization` bearer / session forms per the manual). Roles: `streamer` (tenant owner), `viewer`, `SUPERUSER` (Elements user level). Management routes: 401 anonymous / 403 viewer. Overlay/viewer routes stay OPEN (no session): snapshot, SSE events, bundles, heartbeat, end reports, cameo plays.

- `GET  /slop/api/slop` — the status snapshot (registry, queue, cooldowns, config echo, connection liveness: `irc.connected`, `lastTrafficAgoMs`).
- `GET  /slop/api/slop/events` — SSE feed (queue/plays/cooldowns broadcasts).
- `GET  /slop/api/slop/bundle/{name}` — the playable bundle: code (base64) + inlined assets + shared sounds + `ctx.streamer` cam + `maxSeconds` + `controls` + `trigger` + `chained` flag (cameos cannot chain).
- `POST /slop/api/slop/queue/{id}/{present|dismiss|reject|approve|restart|cancel}` — queue management (management).
- `POST /slop/api/slop/suspend/{name}` — quick-suspend (management).
- `GET|POST /slop/api/slop/triggers/{name}` — get/save trigger list (management; `normalizeTrigger` validation).
- `POST /slop/api/slop/triggers/{name}/test` — synthetic trigger test (management).
- `POST /slop/api/slop/cooldown/{name}/clear` — cooldown reset (management).
- `POST /slop/api/slop/trigger/dispatch` — synthetic trigger dispatch (management).
- `POST /slop/api/slop/config` — config update (management; BOM-tolerant parse heritage).
- `POST /slop/api/slop/plays/heartbeat` — overlay heartbeat (OPEN).
- `POST /slop/api/slop/plays/pause|resume|remove` — playback queue ops (management for pause/resume/remove; the overlay's own play-remove is OPEN).
- `POST /slop/api/slop/play/{name}` — manual play (OPEN — deck buttons + `!slop` resolve here).
- `POST /slop/api/slop/ended` — overlay end report (OPEN; CORS preflight answered; retry-tolerant).
- `POST /slop/api/slop/pending/{name}/approve|reject` — moderation verdicts (management).
- `POST /slop/api/slop/delete/{name}` — delete (management).
- `POST /slop/api/slop/build` — enqueue a build for the agent (management; one at a time — the `generation` slot).
- **Websockets (TRANSPORT REFINEMENT, 2026-11-24 — supersedes REST batching):**
  - **The ELM runs a websocket CLIENT connecting OUT to the pod's agent-address websocket** (`ws://<pod-webserver>`; the worker runs the websocket SERVER, the ELM is the authenticated client). Inbound: the worker's forwarded events (chat lines, follows/subs/resubs/subgifts/raids/cheers/redemptions, stream-start/end notices — coalesced frames accepted) run the ELM-side trigger loop. Outbound over the SAME websocket: the playback commands (play, stageclear, plays updates, notes). OIDC-verified end to end — the ELM presents its bearer in the client handshake; the worker validates it against the bound instance. Element attributes: `dev.slopbot.element.pod.ws.url` / `.token`.
  - **A websocket SERVER for pages:** each page (the OBS overlay, the deck) holds its own websocket connection to the ELM (mounted under `/slop/ws` — `@ServerEndpoint("/pages")`); the ELM **relays everything through its code** — the pod's events (post trigger evaluation, plus raw passthrough where the design requires) and the playback/queue updates — out to each connected page. Websockets are the primary page transport; the SSE events feed stays as a fallback/compat shim.
- Admin (SUPERUSER + acting-identity header): `POST /slop/api/admin/slop/impersonate {streamer}`; `POST /slop/api/admin/slop/impersonate/exit`; `GET /slop/api/admin/slop/queues`; `GET /slop/api/admin/slop/registry`; `POST /slop/api/admin/slop/{name}/suspend|reinstate|remove`; `GET /slop/api/admin/slop/moderation-queue`; `GET /slop/api/admin/slop/audit`. Every mutating admin route records `actingAs` + `actor` in an append-only `slop_audit` collection (who, whom, what, when, payload digest).

## MCP tool surface (in this ELM; the agent's ONLY data access)

Transport: MCP over HTTP (JSON-RPC; Streamable-HTTP semantics — one endpoint `POST /slop/api/mcp` + SSE stream endpoint `GET /slop/api/mcp/events` is acceptable for the first pass). Auth middleware: bearer OIDC token minted by the bound Elements instance; validate signature/issuer/audience/expiry per call; 401 missing/expired/foreign; 403 wrong scope. The token is **streamer-scoped**: that streamer, and only that streamer, runs that pod.

Tools (8 verbs; JSON-RPC method names `tools/call` with `name`):
1. `slops.search` — query owned slops by name/displayName/creator/tags → summary list (no source).
2. `slops.source` — ONE merged source-reading tool with a scope flag: `scope=owned` → metadata + source of an owned slop (content reference; includes same-channel references); `scope=library` → raw source of ANY slop, read-only (technical/mechanical reference only). Remarks are searchable when finding reference materials.
3. `slops.read` — read one owned slop: metadata + source.
4. `slops.create` — create for this streamer: runs the bouncer (below) then `metaOf`, assigns the name server-side (author-slug of the title, capped 39 chars, `-2`/`-3`… collision counters), records creator (from the call — fed through the prompt), lands `moderation: PENDING`. Returns the assigned name.
5. `slops.update` — update an owned slop's source and/or metadata: same bouncer + meta pipeline; **a running history of 50 modifications** (previous source revisions kept in large-object history).
6. `assets.list` — every asset available to the tenant (shared pool tagged `shared`), with kind/mime/size.
7. `assets.read` — returns the **large-object id** (the agent fetches bytes via the Large Object API); **8 MiB cap**.
8. `slops.submitModeration` — submit a created/updated slop for moderation (not playable until approved).

**The bouncer (`inspectSlopCode` port) — byte-for-byte semantics:** source is a string ≤ 250 KB (`MAX_SLOP_CODE_BYTES = 250*1024`); requires `export const meta`; requires `export function init` or `frame`; denylist regexes (reject): `require(`, `from 'node:` / `from "node:`, `fetch(`, `XMLHttpRequest`, `new WebSocket`, `importScripts(`, `eval(`, `new Function`, `document.cookie`, `localStorage`, `sessionStorage`, `indexedDB`. Error messages match the original ("slop code exceeds the 244 KB cap", "no meta block", "no init/frame exports", "the bouncer says no: <label>").

**`metaOf` port:** regex-extract `title`, `author`, `prompt`, `createdAt`, `moderationLevel` (single-quoted fallbacks: "Untitled slop", "unknown"); `controls` from a backtick template literal (multiline, `\\`` unescaped) else single-line (`\n` unescaped); `triggers` bracket-matched from the source then `JSON.parse`d with trailing-comma tolerance (`,\s*[}\]]` → stripped), malformed → dropped, capped at 12 entries.

**Naming port:** author = meta.author lowercased `[a-z0-9]`-only (fallback `anonymous`); slug = title lowercased, non-alphanumerics → `-`, trimmed, ≤ 25 chars (fallback `slop`); name = `author-slug.js` ≤ 39 chars else `author-<base36 ts>.js` else `slop-<base36 ts>.js`; on collision append `-2`, `-3`… (safe-name regex `^[a-z0-9][a-z0-9-]{0,47}\.js$`).

## Engine semantics (Kotlin port; parity = the regression suite)

- **Trigger matching:** chat criteria modes `exact|contains|starts|ends|word|wildcard|regex` with `caseSensitive`; `who` = anyone/mods/broadcaster; event types map (`chat`→[chat, firstchat], `follow`→[follow, firstfollow], else identity); `firstchat` fires only on first-ever message (allow empty patterns = any first line; `chat` requires patterns); registry allow-list gates creator-proposed triggers only (default allow: chat, firstchat); non-chat creator proposals are stored but held until the streamer enables them.
- **Cooldowns:** per-slop seconds; arm on trigger plays only (`bypassCooldown` skips); manual plays never arm; streamer-resettable.
- **Flood cap:** `triggerDispatchesPerMinute` (default 6) — dropped triggers surface a visible throttled overlay note.
- **First-ever tracking:** firstchat/firstfollower per channel.
- **Immediate vs queued dispatch** per trigger config; playback queue with `maxQueueDepth` (default 10).
- **Cameos:** `ctx.playSlop(name)` — same rules (cooldowns, no immediate repeats, suspended refuse), chain depth 1 (a cameo cannot chain further).
- **Moderation levels:** `teen` default; the tier in effect at build time is stamped on the result even if the agent omitted it.
- **Config:** `slop.json` keys — `redeemTitle`, `channel`, `announce`, `maxSlopSeconds` (60), `maxQueueDepth` (10), `moderationLevel`, `customRules`, `agentInstructions`, `model`, `triggerDispatchesPerMinute` (6), `allowedTriggers`, `streamerCam` — BOM-tolerant reads; `configure()` merges (never clobbers newer keys).

## Worker mode (`worker/`)

> **REMOVED** (thin-forwarder scope change, 2026-11-24). The pod's main
> container is a thin Node forwarder in the POD repo
> (NamazuStudios/slopbot-ai-pod): it monitors the streamer's chat/EventSub and
> forwards events to `POST /slop/api/worker/events`. The trigger loop runs
> ELM-side in this element's engine; playback commands relay back through the
> ELM's `WorkerRelay` chain to the pod's webserver. This repo ships only the
> ELM.

`WorkerMain.kt`: boots a minimal Elements runtime carrying this element (mirror element-example's debug runner); env-injected config (`SLOP_STREAMER`, `SLOP_MCP_URL`, `SLOP_OIDC_TOKEN`, Twitch credentials via the Conductor-injected secret); connects Twitch IRC (keepalive ping every 15s, force-reconnect when pongs stop) + EventSub; runs the trigger loop (evaluate → flood-cap → dispatch immediate/queued); drives inference through the pod-local proxy (OpenCode API behind the security proxy — the ELM connects headlessly); serves a **lightweight webserver** (the relay endpoint the ELM connects to: events relayed, OIDC-verified end to end); lingers ~10 minutes after stream end, then exits. Exit code 0 on clean shutdown — the Conductor job wrapper retries the pod until successful exit.

## Tests (must pass before review)

1. **Bouncer port tests:** every denylist pattern fires; the 250 KB boundary; meta/init/frame requirements.
2. **`metaOf` tests:** extraction; controls (template-literal + single-line); triggers strict-JSON with trailing-comma tolerance; malformed → dropped; 12-entry cap.
3. **Naming tests:** author-slug; 39-char cap; collision counters; safe-name fallbacks.
4. **Trigger tests:** every mode; case sensitivity; who-gating; firstchat semantics; allow-list gating; flood cap; immediate vs queued; bypassCooldown.
5. **Cooldown tests:** arm-on-trigger only; manual plays unaffected; clear endpoint.
6. **Round-trip test:** Slop → GridFS source → bundle → equality (the `store-roundtrip.js` port).
7. **Auth matrix test:** every REST route × (anonymous/viewer/streamer/SUPERUSER) → 401/403/200; overlay routes open; admin routes under the acting-identity header write audit rows.
8. **MCP tests:** token matrix (none/expired/foreign/wrong-scope); create→moderate→play flow with zero filesystem.

## Build

`mvn install` produces `element/target/<artifact>-<version>.elm` (elm plugin per element-example). Java 21, Kotlin 2.1. `mvn verify` runs all tests.

## Implementation notes (first pass, 2026-11-24)

**Status: implemented and green.** `mvn install` succeeds from a clean checkout with all tests passing (see counts below). The engine is one ELM-side engine (Kotlin) plus the thin-forwarder ingestion surface — per the 2026-11-24 scope change. The greenlit **asset-admin panel** (2026-11-24) is implemented on top — see "Asset admin panel" below.

### Scope change — "thin forwarder" (2026-11-24)

- The `worker/` module (Kotlin `WorkerMain.kt`: Twitch IRC/EventSub client, trigger loop, relay webserver, MCP client) is **REMOVED** from this repo. The pod's main container is a thin Node forwarder implemented in NamazuStudios/slopbot-ai-pod.
- **TRANSPORT REFINEMENT (2026-11-24) — websockets end to end, not REST batching.** The interim REST ingestion route (`POST /slop/api/worker/events`) is **dropped**; the ELM implements two websocket surfaces instead:
  - a websocket **CLIENT** connecting OUT to the pod's agent-address websocket (`PodWebsocketClient` + `PodWsProtocol`): inbound frames (the worker's forwarded events, coalesced batches accepted) run the ELM-side trigger loop; outbound command frames on the same websocket carry the playback commands; the ELM presents its OIDC bearer in the handshake and the worker validates it (end-to-end verification);
  - a websocket **SERVER for pages** (`PageWebsocketEndpoint` at `/slop/ws/pages` + `PageRelay`): the overlay and the deck each hold their own connection; the ELM relays everything through its code — post-evaluation events, raw passthrough where the design requires, and playback/queue updates. The SSE events feed remains as a fallback/compat shim.
- The trigger loop, cooldowns, flood cap, queues, and moderation stay ELM-side (unchanged) — only the transport changed.
- Worker env contract (now in the POD repo): `SLOP_STREAMER`, `SLOP_MCP_URL`, `SLOP_OIDC_TOKEN`, **`SLOP_PROXY_AUDIENCE`** (added to the pod's allow-listed env — the audience value the security proxy validates tokens against; the worker presents tokens through the proxy, whose audience claim must match), `SLOP_RELAY_PORT`, `SLOP_LINGER_MINUTES`, Twitch credentials.

### Implemented

- **Modules:** `api` (Kotlin DTOs + `SlopEngineService` interface, classified jar) and `element` (Morphia entities, DAOs, engine ports, REST, MCP, Guice → the `.elm` archive). Platform: `dev.getelements.elements:*:3.9.0`, Java 21, Kotlin 2.1.0, Morphia 2.4.14, MongoDB driver 4.10.2 (the platform's own pinned versions).
- **Entities:** `Slop`, `SlopAsset`, `SlopAudit`, `SlopModification` (Morphia, `@Entity("slops"|"slopAssets"|"slop_audit"|"slop_mod_history")`) with embedded `Participant`, `Trigger`, `Remark` (agentRemarks/contentRemarks split + `linkedDoc`), `Metadata`, `LargeObjectRef`; unique `name` indexes via `@Indexed(options = @IndexOptions(unique = true))`.
- **DAO layer:** `SlopDao`/`SlopAssetDao` (+ `SlopAuditDao`, `SlopHistoryDao`) — tenant-scoped queries (`streamer.login`) and the write-through semantics ported from `lib/store.js` (put upsert, trigger/cooldown/suspend/moderation patches, `$inc` play stats, delete-with-own-assets, source read).
- **Engine ports (behavior-exact against the JS oracle):** the bouncer (`inspectSlopCode` — 250×1024 UTF-16-unit cap, meta/init/frame checks, the full 14-entry denylist with the original messages), `metaOf` (line-anchored scalar extraction, template-literal/single-line controls, bracket-matched triggers with trailing-comma tolerance, 12-entry cap), naming (author-slug, 39-char cap, base-36 timestamp fallbacks, `-2`/`-3` collision counters, safeName/shortName), trigger engine (all 7 chat modes, `triggerTypesFor` mapping, who-gating, firstchat semantics, `normalizeTrigger` with the reference's coercions, allow-list gating), cooldowns (arm-on-trigger only, streamer clear), flood cap (default 6/min with the throttled visible note), first-ever tracking (chat + follow, never reset; synthetic dispatches don't consume slots), immediate-vs-queued dispatch, cameos (cooldown-aware, no self-cameo, chain depth 1), and the redemption-queue/play state machine.
- **REST:** all routes under `/slop/api` (`dev.getelements.elements.element.rs.root = "/slop/api"`), overlay routes OPEN (snapshot, SSE, bundle, play, heartbeat, ended), management routes session-gated (401 anonymous / 403 viewer / 200 streamer-or-superuser), admin routes SUPERUSER + `X-Slop-Acting-As` with append-only audit rows (SHA-256 payload digest).
- **MCP:** `POST /slop/api/mcp` (JSON-RPC `initialize`/`tools/list`/`tools/call`) + `GET /slop/api/mcp/events` (SSE); the 8 verbs backed by the DAOs; OIDC bearer middleware (RS256 via cached JWKS, iss/aud/exp/scope — 401/403 matrix); 8 MiB `assets.read` cap; 50-modification running history with previous source revisions in large-object history.
- **Ingestion transport (websockets end to end):** the ELM's authenticated WS **client** to the pod (`PodWebsocketClient`/`PodWsProtocol` — events in, playback commands out, OIDC bearer in the handshake) and the pages' WS **server** (`PageWebsocketEndpoint` at `/slop/ws/pages` + `PageRelay` — every engine event fanned to each connected page, raw event passthrough, failed pages reaped). The SSE feed stays as a compat shim.
- **Tests:** 161 unit tests green (bouncer 25, metaOf 18, naming 13, trigger engine 39, config 11, engine state machine 15, auth matrix 7, MCP surface 13 incl. the live-JWKS token matrix and create→moderate→play with zero filesystem, websocket transport 9 covering the pod protocol (events in → trigger loop, coalesced frames, stream notices, malformed-frame resilience, cooldowns over the wire), the command frames back to the pod, the pages' relay fan-out + dead-page reaping, and raw passthrough) + 2 integration tests (`SlopDaoRoundTripIT`, `-Pintegration`, `MONGO_URI`-gated) **verified against a real MongoDB**: Slop → GridFS source → read → equality, write-throughs, play stats, tenant scoping, delete-with-assets, and the asset round-trip.

### Asset admin panel (greenlit plan, 2026-11-24)

The superuser asset-admin surface, implemented on top of the first pass (all 164 unit tests green):

- **REST endpoints** (SUPERUSER-gated; all under the element REST root with `slop` in the path — `SlopAssetAdminResource` at `/admin/slop-assets`, plus the reassign route on the existing `AdminResource` at `/admin/slop/{name}/reassign`):
  - `GET  /slop/api/admin/slop-assets?tag=&kind=&slop=&tenant=` — the asset list (filters: pool tag, kind, per-slop, tenant), each row carrying its **referenced-by** count.
  - `POST /slop/api/admin/slop-assets` — upload: multipart (a `file` part + optional `name`/`slop` fields, parsed by the element's own binary-safe `SlopMultipart` parser — no Jersey multipart module dependency) or a raw octet-stream body. The bytes land in the Large Object store (GridFS) and the record in `slopAssets`; 201 on success. Validation: extension/mime allow-list (audio `.mp3/.ogg/.wav`, video `.mp4/.webm`), the **8 MiB** cap, name normalization (lowercase, bare-name — directories stripped — whitespace → `-`, path shapes refused), uniqueness (409 on a duplicate record name `shared/<display>` or `<slop-name>/<display>`).
  - `PUT  /slop/api/admin/slop-assets/{id}/bytes` — replace: a NEW LargeObject revision, the previous revision **pinned** (kept in the store and in the record's `revisions` history — the binding "Replace = new revision, slops pinned to old" decision); the replacement must match the asset's kind.
  - `POST /slop/api/admin/slop-assets/{id}/retire` and `/unretire` — the state flip (`ACTIVE` ↔ `RETIRED`).
  - `DELETE /slop/api/admin/slop-assets/{id}` — guarded: only UNREFERENCED assets (409 with the referencing slops listed otherwise).
  - `POST /slop/api/admin/slop/{name}/reassign` `{owner?, creator?}` — the content-attribution repair (owner = the tenant streamer, creator = the prompting chat user), through the write-through `SlopPatch` (`owner`/`creator` fields), audited with the payload digest.
- **Retire semantics:** the bundler skips RETIRED assets in BOTH loops (the slop's own assets and the shared library) — logged, never a bundle failure. Existing bundles keep working (already-inlined bytes are unaffected), and the pre-existing missing-bytes skip stays graceful too. Unretire puts the asset back in the pool for new bundles.
- **Referenced-by:** `SlopReferenceScanner` — ONE scanner for `sound.sample('name')` / `ctx.media.video('name')`, shared by the bundler (which now also inlines shared **videos** a slop references via `ctx.media.video`, with the asset's real kind) and the admin surface's referenced-by counts (one source scan per slop per list request, `SlopAssetAdmin.sharedReferenceIndex()`). A shared asset is referenced by every slop whose source names its display name; a per-slop asset by its owning slop while that slop exists.
- **Audit:** the append-only `slop_audit` writer is shared (`SlopAuditor`) — `asset-upload`, `asset-replace`, `asset-retire`, `asset-unretire`, `asset-delete`, and `reassign` rows, each with actor/actingAs/target/payload digest.
- **Dashboard UI plugin** (superuser segment, element-example conventions): a `ui/` Vite/TS module builds an IIFE bundle into `element/src/main/ui/superuser/` (`plugin.json` route `slopbot-ai-assets`, label "SlopBot AI Assets"); **the built bundle is committed** (checked-in bundles are this repo's convention; `ui/node_modules/` is ignored). Auth rides `window.__elementsApiClient.getSessionToken()` as the `Elements-SessionSecret` header (the element's REST root is absolute, `/slop/api/...`, so no serve-prefix derivation is needed). Screens: the asset table (name, kind, size, tags, referenced-by, revision, state), the upload dialog with live validation feedback (extension allow-list + 8 MiB cap + path-shape checks mirrored client-side), retire/unretire, the replace flow (file → PUT → new revision), guarded delete, and the slop reassign form. `npm run dev:superuser` proxies `/api`, `/app`, and `/slop` to a running instance for standalone iteration.
- **Model/DAO additions:** `SlopAsset.state` (`ACTIVE|RETIRED`), `SlopAsset.revisions` (previous LargeObject refs, pinned), `SlopAssetDao.findById/replaceBytes/setState` (the standard DAO + every test double updated); `SlopPatch.owner/creator` for the reassign write-through. Build: JDK 21 (the Kotlin 2.1 parser rejects Ubuntu's 4-segment JDK 25 version string — build with a 21 toolchain).
- **Tests:** 14 new (`SlopAssetAdminTest`) — upload→bundle find (the acceptance case: `boing.mp3` + a slop calling `sound.sample('boing')` finds it at the next bundle, byte-for-byte), the video acceptance case (`ctx.media.video`), retire semantics (existing bundle unaffected / new bundle skips / unretire restores), referenced-by counts + the guarded delete (shared and per-slop), replace (new revision + old pinned in the store + the next bundle carries the new bytes + kind-mismatch and oversize rejections), validation rejections (wrong extension, >8 MiB, path shapes, missing extension, mime/extension family mismatch, empty upload), name normalization (lowercase, directory stripping, whitespace → `-`), duplicate refusal, reassign (owner + creator land through the write-through with an audited digest row; nothing-to-change and unknown-slop rejections), and the multipart parser (binary parts with embedded `--` sequences, quoted boundaries, missing-boundary/unterminated failures, zero-byte parts).

### Deviations from the spec (adapted to the real platform API)

1. **`@Entity(useDatabase = "slopbot")` is not expressible** — Morphia 2.4's `@Entity` carries no `useDatabase` attribute. The element instead builds its own private Morphia Datastore over the shared `slopbot` database (`SlopbotDatabase`, from the injected platform `MongoClient`; collections `slops`/`slopAssets`/`slop_audit`/`slop_mod_history` + GridFS bucket `largeObjects` all live there). The spec's intent — one shared `slopbot` DB — is honored on the real API.
2. **The bouncer's size message says "250 KB"** (the JS's dynamic `Math.round(MAX_SLOP_CODE_BYTES / 1024)`), not the spec's quoted "244 KB" — the spec's own binding rule is "error messages match the original", and the original computes 250.
3. **Playback queue depth** uses `maxQueueDepth` (default 10) per the spec; the JS reference hard-codes 5 in `play()`/`playImmediate()`.
4. **Cameo cooldowns:** the spec (binding) says cameos obey cooldowns; the JS's play route never checks them. Cameos (`chained=true`) check the window and refuse a self-cameo; manual plays never do.
5. **Tenant-unscoped management routes** (config, queue ops, build): an authenticated USER passes as the self-serve tenant (every Twitch login IS a streamer identity; data access is DAO-scoped). The viewer→403 case is enforced on tenant-scoped routes (a USER touching another tenant's resource).
6. **First-ever chat tracking** lives in `dispatchTrigger` (the ELM's only chat entry point) rather than the reference's IRC line handler — the worker (now the thin forwarder) has no engine state; synthetic dispatches carry `synthetic=true` so they never consume first-ever slots.
7. **REST resources resolve services via `ElementSupplier`/`getServiceLocator()`** (the element-example pattern — the Jersey runtime doesn't inject Guice directly into resources).
8. **JWKS/OIDC is real but issuer-configured:** the validator fetches+cache-caches JWKS (discovery → `<issuer>/.well-known/openid-configuration`, fallback `/.well-known/jwks.json`), verifies RS256, iss/aud/exp/nbf/scope. The issuer URL is an element attribute (`dev.slopbot.element.oidc.issuer`) — until the deployment wires a real issuer the MCP/ingestion surfaces fail closed (401). This is the "needs the platform" item: the bound instance's OIDC endpoints.
9. **GridFS is used directly** (`GridFSBuckets` on the element's Datastore, bucket `largeObjects`, metadata path/mimeType/state/originalFilename per the manual) rather than the platform `LargeObjectDao` service — the Large Object API wiring (CDN URLs, `assets.read` via `LargeObjectDao.findLargeObject`) is the platform-integration follow-up; the `LargeObjectRef` shape already matches.
10. **First-ever seen-sets persist in-process** for the first pass (the reference persisted them to a JSON file). Durable per-channel first-ever tracking wants a small platform collection — follow-up.

### Needs the platform (follow-ups)

- Real OIDC issuer wiring for the pod/MCP tokens (JWKS endpoint + audience claims minted by the bound instance).
- `LargeObjectDao` integration for CDN-backed asset reads (the MCP `assets.read` returns the large-object id; the fetch path is wired once the platform's Large Object API is bound into the element).
- Durable first-ever tracking and the config persistence (currently in-process; a `slop_config` collection would match the reference's merged-write semantics).
- The moderation build queue consumes MCP clients (the agent polls/creates via MCP); the deck's `generation` slot is ELM-side state.

### Element-loading semantics on 3.9.0-rc-9 — the two bugs found live (2026-11-25)

The element deployed CLEAN but every REST request 500'd with
`SdkServiceNotFoundException`. Two independent root causes, both element-side,
both fixed here; recorded because the failure modes are invisible until they
bite and the platform gives no load-time warning for either.

#### 1. Element-local services must be declared `@ElementService` AND `expose()`d

Resources resolve services through the SDK `ServiceLocator`
(`Element.getServiceLocator().getInstance(...)`). On 3.9.0-rc-9 that resolves
via `GuiceServiceLocator.findInstance` →
`elementInjector.getExistingBinding(key)` — **the element injector's TOP
level**. A key bound only inside the `@GuiceElementModule` `PrivateModule`
(even with the module's own `expose()`) never reaches that top level: the
loader's `GuiceSpiModule` lifts keys upward **only** for services declared in
the element record, i.e. `@ElementService` on `package-info.java` (or
`@ElementServiceImplementation`/`@ElementServiceExport` on a class).

The pair is required — either half alone fails:

- declared but not `expose()`d by the module → the loader's parent-fallback
  path throws `SdkException` **at load time** ("no Element in the parent
  registry provides it").
- bound+exposed in the module but not declared → loads CLEAN, then **every
  request** throws `SdkServiceNotFoundException` (our live symptom: the
  platform filter chain logged
  `HttpServletAuthenticationFilter - Caught exception processing security
  credentials` wrapping the `SdkServiceNotFoundException` from the element's
  own resource — the filter frames in that stack are innocent passthroughs,
  `chain.doFilter` only; read the `Caused by` for the real thrower).

Fixed in `package-info.java` (11 `@ElementService` declarations) +
`SlopModule` (`expose()` for the same 11 keys).

Also borrowed from fake-the-music's `package-info` while there: the element
classloader **default-denies base-classloader packages**, so runtime-riding
packages the element's own code references must be requested explicitly —
`@ElementPackageRequest("java.net.http")` (live-proven: without it the first
MCP POST dies in `OidcValidator.<clinit>` with
`NoClassDefFoundError: java/net/http/HttpClient`) and
`@ElementPackageRequest("com.fasterxml.jackson.databind")` (Jackson rides the
runtime; a bundled copy would conflict).

#### 2. Never construct request-scoped platform services eagerly

`SlopAuth` (the session-auth gate) injects the platform `UserService`, which
is **request-scoped** — the platform resolves the acting User against the
current `ElementScope`. An `asEagerSingleton()` binding for it breaks in both
directions, observed live:

- **Fresh boot** (element loads outside any request — JVM restart with the
  deployment persisted): the eager `UserService` resolution throws
  `IllegalStateException` ("Not in scope.") and the element fails to load
  entirely (Guice `ErrorInCustomProvider` at `ScopedServicesModule` while
  locating `UserService`) — REST 404s until a re-load happens inside a
  request.
- **Load inside a request** (every load triggered by a deployment PUT — the
  normal flow): the resolution succeeds against *that request's* auth scope
  and the frozen identity is baked into the singleton forever. If the loading
  caller was an admin (it is — deployments are PUT by an admin session), the
  gate then treats **every anonymous request as that admin**:
  `requireSuperuser` passed for unauthenticated calls (confirmed via the
  element's audit rows: actor `admin-…` on an anonymous suspend). This is a
  security hole, not a quirk.

Fix: `SlopAuth` is bound **without** `asEagerSingleton()` — resolved lazily
through the ServiceLocator per request, so each request constructs it inside
its own scope. Rule for this element: a binding may be eager **only if its
dependency graph touches no request-scoped platform service** (`UserService`,
`SessionService`, `ProfileService`, …). Everything else resolves at request
time.

#### Verification (live, temporary instance, Elements 3.9.0-rc-9)

- `GET /slop/api/slop` → **200** (snapshot JSON).
- `POST /slop/api/mcp` anonymous → **401** `{"error":"authentication required"}`
  (fail-closed; was 500).
- `GET /slop/api/admin/slop/queues` anonymous → **401** (was 200 as the
  loading admin — hole closed); with the admin session → **200**.
- Fresh `kill 1` restart of the instance's `ws` container → deployment loads
  CLEAN on boot (was `FAILED`/`IllegalStateException`) and all three probes
  above hold before any authenticated request.


## Public slops — as-built (passes 1–6, 2026-12-10)

Design of record: the AI Slop Bot design notebook → *Public Slops, Sharing & Qualified Plays — Design* (GREENLIT 2026-12-10) and its implementation plan. The rulings that bind this build: **owner = the streamer, creator = credit only; gatekeeper = the streamer (channel) with the superuser comprehensive at platform level; no imports/copies/aliases — a public slop is used on another channel only through a trigger assignment.**

### Data
- `Slop` gains `visibility` (`PRIVATE` default / `PUBLIC` / `UNLISTED`), `publishedAt`, `shareToken` (unique, sparse), `qualifiedPlays` / `qualifiedPlays7d` / `qualifiedPlays30d`, `lastQualifiedAt`, `assignmentCount`. `playCount` stays the raw statistic.
- Collections: `slop_plays` (append-only credit trail), `slop_play_days` (daily rollups), `slop_bindings` (one per channel+slop: streamer-source triggers, per-assignment cooldown, `enabled`, `bookmarked`).

### Qualified plays
A play credits only when an identified non-streamer chat user caused it through the trigger pipeline, the channel was live, the overlay presented it (the bundle fetch for that play, or the end report — a play cancelled before presentation is never recorded), and the actor is outside the 10-minute per-`(channel, slop, user)` window. Manual, synthetic (incl. the HTTP key), streamer, and offline plays record their reason. Event-trigger plays (sub/raid/cheer/redemption) count. A cameo inherits its parent's credit event. A binding play credits the one record with the using channel recorded.

### Routes (under `/slop/api`)
- OPEN: `GET /slop/public` (sort `popular7` default / `popular30` / `allTime` / `new` / `az`; `q`, `tags`, `moderationLevel`, `nsfw`, `scope=all|available|bookmarked`, `cursor`, `limit`), `GET /slop/public/{name}`, `GET /slop/share/{tokenOrName}`, `GET /slop/{tokenOrName}` (307 → `/share.html?s=`).
- Session (owner or superuser): `POST /slop/{name}/visibility`, `GET /slop/{name}/share` (the permalink is the record's id — no rotate route exists); session (any user, own channel): `GET /slop/bindings`, `PUT|DELETE /slop/bindings/{name}`, `POST /slop/report/{name}`.
- SUPERUSER: `POST /admin/slop/{name}/visibility` (any state), `/delete`, `/restore`, `GET /admin/slop/reports`.

### Pages
- `dashboard.html`: Slops page tabs My Slops / Public (scope chips, sorts, search, NSFW), public cards (Preview / Save / Assign triggers), the binding editor (`?tab=public&assign=<name>`), the pane's Sharing row + share link + qualified-play readout.
- `share.html?s=<name|token>`: the open share page (card, sandbox preview, Bookmark, Assign triggers, Report, Twitch login prompt).

### Semantics worth remembering
- Leaving PRIVATE requires APPROVED and not suspended. An owner unpublish clears bookmarks and assignments; a verdict (reject/suspend) pulls PRIVATE but leaves bindings saved and inert. Admin restore returns a slop PRIVATE.
- Dispatch is scoped to the playing channel (the configured `channel`, else the single registered tenant); without either, legacy unscoped dispatch stands.
- Public payloads never carry source, share tokens, or trigger keys.

## Slop reactions — as-built (passes 1–4, 2026-12-10)

Design of record: the AI Slop Bot design notebook → *Slop Reactions (Likes) — Design* (GREENLIT 2026-12-10; tickets #18–#20 + #17). The Facebook/Instagram-style like with three emotes — **Like 👍 / Laugh 😂 / Love ❤️** — one per user per slop, all counting into **one shared tally** that never feeds the rating (the rating stays qualified plays) or the gallery's default sort.

### Data
- `slop_reactions` — `{ slopId, slopName, userId, userLogin, emote (LIKE|LAUGH|LOVE), createdAt, updatedAt }`; **unique `(slopId, userId)`** (the one-per-user rule is the database's, not application diligence), `(slopId, emote)`, `(userId, updatedAt)`.
- `Slop` cache: `reactionLike` / `reactionLaugh` / `reactionLove` + `lastReactedAt`; the total is DERIVED, never stored; legacy documents read as zero.
- The write: `cast` is one `findAndModify` upsert returning the PREVIOUS emote (null = new, equal = the idempotent re-cast, other = a switch); `clear` is a `findAndDelete` returning the removed emote; the derived delta lands as a **database-side atomic `$inc`** (`applyReactionDelta`) — never read-modify-save, since public slops take writes from other streamers' pods. **No transaction** (the design's investigation); `setReactionTally` + the recount repair the crash window.

### Routes (under `/slop/api`)
- OPEN: `GET /slop/{name}/reactions` — the tally; `mineEmote` with a session.
- Session: `PUT|DELETE /slop/{name}/reaction` — cast/switch/clear my one reaction; **429** over the 10-writes/minute/user cap (`ReactionRateCap`); 400 unknown emote / 403 not reactable / 404 unknown or hidden-off-the-owner's-surface.
- SUPERUSER (audited): `POST /admin/slop/{name}/reactions/recount` — the reaction documents repair the counter cache.
- Visibility: PUBLIC/UNLISTED reactable by any signed-in user; PRIVATE (and rejected/suspended/pending) is the owner's own surface; SUPERUSER opens every gate.
- Payloads: `reactions {like,laugh,love,total}` + `mineEmote` on the public card, the gallery (one `mineFor` per page), the share payload, and the snapshot entries — a snapshot WITH a viewer serves entry COPIES carrying that viewer's emote (the cached registry is never mutated); every write mirrors the counters in place. Gallery `sort=liked`: total desc, tie-break newest published then name; the default stays Current popular.

### Pages
- `slop-ui.js` → `SLOP.reactions`: the one shared renderer (the card pill — leading emote + total, ties Like → Laugh → Love — and the three-button row), cast/switch/clear in one handler, optimistic with rollback, aria labels, 401 → the page's login prompt, 429 → a toast.
- `dashboard.html`: the pill on both tabs' cards (metadata row — outside the NSFW/rejected glass), "Liked" in the sort switcher, the pane's stats box row. `lib/slop-pane.js` renders the row only where `SLOP.reactions` exists — the deck mounts the pane WITHOUT `slop-ui.js`, so the row never renders on stream (the design's never-on-stream rule, made structural). `share.html`: the row beside Bookmark / Assign, anonymous → the Twitch login flow.

### Semantics worth remembering
- One reaction per (user, slop) is the UNIQUE INDEX; concurrent casts serialize on the document lock and the previous-emote chain makes the derived counter delta exact.
- Reactions survive unpublish / hide / suspend / delete and re-arm on republish — deliberately unlike bookmarks (the design's retention ruling).
- Reaction writes never touch `slop_audit` — the collection is the record (plays made the same call); the recount is the one audited reaction action.
- The MCP surface has NO reaction verbs — agents never react (the same posture as visibility and share tokens).

## Designer revisions — as-built (2026-12-10, the revision pass)

The designer's live-review rulings from trying the feature on the test instance, landed as one stacked pass on the pass-1–4 line.

### The share permalink

- The share link is the record's **database id**: `/slop/<id>` and `/share.html?s=<id>` — permanent by construction, nothing minted, nothing rotated. The `shareToken` minter and the rotate route are **gone** (the route 404s); legacy 16-char token links keep resolving forever (`findByShareToken` stays first in the resolve path — a link that worked yesterday must never die), they just stop being produced. Visibility gates every form: PRIVATE 404s the id link, returning re-arms the SAME link; PUBLIC keeps the canonical `/slop/<name>` alongside. `SlopDao.findById(hex)` is the permalink's resolve path (invalid hex → null).
- The pane's Sharing row keeps the readout + Copy; the header gains the standard share icon (⇱) that copies the permalink — built locally from the entry's id, so a viewer on someone else's public slop copies the same link with no owner-gated call.

### The sort control — one vocabulary, both tabs

- The gallery route gains `dir=asc|desc`; the fields: `popular7` (default, desc) / `popular30` / `views` (the qualified-play tally — "All time" retired, kept only as a legacy alias) / `liked` (the reaction total) / `created` (replaces oldest/newest; desc default = newest first) / `title` (replaces A–Z; asc default). The legacy slugs (`allTime`, `new`, `az`) keep working.
- **Public cards and My Slops are IDENTICAL** (the designer's ruling): one card renderer, one model, one sort vocabulary with the direction arrow on the active chip. The mine tab sorts client-side off the snapshot (the registry entry now carries `qualifiedPlays30d` too); only the action affordances differ by relationship — own slops manage (play / ⚙ / 🗑), public slops use (preview / assign triggers, never a direct play or delete).

### The common reaction control + the corner cluster

- One control everywhere — the cards' **upper-right corner**, the pane's header, the share page: the main body **one-taps LIKE always** (the leading emote stays the display, never the action); the **chevron** opens the three-emote choice menu; **right-click** anywhere on the control opens it on desktop (never the only path). Esc or an outside click closes; one menu open at a time; both zones keyboard-operable.
- The corner's second icon is the **bookmark toggle** (the viewer's list, the binding route): shown on public/unlisted slops that are not the viewer's own — cards, the pane header, and the share page's corner. The public card's old "☆ save" row button is gone; the icon is the affordance.
- The pane's stats box keeps a plain reaction-count readout; the interactive control lives in the header (the deck mounts neither — the never-on-stream rule is structural: no `SLOP` there, no corner).

### The write cap

- **100 reaction writes/minute/user** (casts and clears alike) — the designer's revision from 10, on the Twitch-only-login reasoning. The 429 answer is unchanged.

## The greenlit revision set — as-built (2026-12-10)

The designer's greenlit rulings (ticket #27): the heart, the two-state visibility, unified per-channel triggers, and the pane restructure.

### The heart

- ONE heart per user per slop — the Like/Laugh/Love vocabulary, the choice menu, and the per-emote counters are RETIRED. Storage `{slopId, userId, createdAt, updatedAt}`; the unique `(slopId, userId)` index unchanged; ONE `reactionCount` cache on the record (the boot repair sweep folds the three legacy per-emote counters — every existing reaction simply became a heart).
- Routes: `POST /slop/{name}/reaction` (no body, the idempotent set) + `DELETE` to clear; `GET /slop/{name}/reactions` answers `{hearts: {count}, mine: true|false}`. The 100/min cap (casts and clears), the open reads, the recount, and the never-below-zero clamp (the `$max(0)` guard rides the `$inc`) all stand.
- The UI: one ❤+count toggle everywhere — the card's action row (height-normalized with its siblings), the pane's top button row (right group), the share page's corner. Anonymous sees the tally; clicking prompts login.

### The two-state visibility

- PRIVATE is DROPPED: a slop is UNLISTED (the default — reachable only through its permanent id permalink) or PUBLIC (the general list, available for everyone to use). The one "Public" toggle rides the pane's Sharing row (owner-only set; the share page shows the state read-only to every visitor); moderation (reject/suspend) gates the share page and makes bindings inert — there is no private state to pull to.
- PUBLIC → UNLISTED PRESERVES every binding and bookmark (the permalink still resolves; only list membership changes).
- The share page is the slop's properties page — no import, no public-slops option; assigning triggers is the only use action.

### Unified per-channel triggers

- The triggers SEPARATED from the slop: dispatch is BINDING-ONLY for every channel, the owner's included (one code path). The record's saved streamer triggers become the owner's channel binding at registration (the idempotent seed migration — only SAVED streamer-source triggers seed, never the auto-slug); the binding route accepts the owner's own slops (the old guard is retired); the per-channel Enabled toggle + per-channel cooldown ride the binding.
- The pane's trigger editor loads and saves the viewer's channel binding (`GET /slop/bindings` + `PUT /slop/bindings/{name}`); the record route answers the read-only context (the prompt, the mulligan, the http key).
- `cooldowns` (the record registry) arms only manual plays now; a trigger dispatch arms `bindingCooldowns` under the `channel/name` key.

### The pane restructure

- The title on its OWN header row (the ✕ dismiss at its right); the top button row beneath: LEFT the verdicts (Close/Accept, Reject, Delete, Regenerate), RIGHT the ❤ and the 🔗 share popup.
- The "Triggers" heading aligns LEFT with the triggers column; the per-channel Enabled toggle + cooldown at the column's top.
- The vestigial Share-Link + Copy row is retired — the 🔗 popup (the clickable permalink opening a new tab, with the Copy button) is the one share affordance.
