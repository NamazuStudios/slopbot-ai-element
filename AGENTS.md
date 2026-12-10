# SlopBot AI Element — Project Context

The slop engine as a Namazu Elements Element (the ELM): the server-side
control plane (moderation queue, dispatch, OIDC issuer, MCP server,
commerce, the config store) plus the user-facing web UI. The worker pod
repo is `slopbot-ai-pod`; the reference implementation is `slopbot-ai`.

## UI vocabulary — the two surfaces (designer ruling, 2026-12-09)

There are exactly two UIs. Never conflate them:

- **The Admin Panel** = the Elements plugin UI — the platform's superuser
  panel served at `/admin/`. The element's contributions live in
  `element/src/main/ui/superuser/` (the `plugin.json` entries + the
  `.bundle.js` React bundles) and render as the "SlopBot AI …" sections:
  Assets, Twitch Bot, Inference, Build Economics, **System Prompt**.
  Admin-panel surfaces are SUPERUSER-facing: system prompt editing, the
  bot authorization, the inference provider keys, the build economics.
  They authenticate through the platform's session (the admin panel's
  `__elementsApiClient` session token → the `Elements-SessionSecret`
  header on API calls).

- **The Dashboard** = the user-facing UI — `dashboard.html` (served at
  `/`), the streamer's own surface: the Slops gallery, the Workshop
  (authoring + the build queue), the Settings pane, the Account pane.
  Everything here is the STREAMER's own configuration — moderation
  defaults, commands, cooldowns, templates, the overlay URL. The drawer
  links out to the Deck (`/deck.html` — the operator's on-stream
  screen) and the Overlay (`/slop.html` — the OBS browser source).

When a ruling says "admin panel," it means the plugin UI — never a
settings section of the dashboard. When it says "dashboard," it means
`dashboard.html` — never the Elements admin panel. A feature's home is
decided by its audience: system-level configuration belongs to the
admin panel; the streamer's own channel configuration belongs to the
dashboard.

## The system prompt (the generation contract)

The slop-generation system prompt — what the build agent reads on every
build — is edited ONLY from the Admin Panel's "SlopBot AI System
Prompt" section. The ELM ships the default as a resource
(`element/src/main/resources/slop-agents-default.md`: the pod's standing
AGENTS.md contract + the text-encoding and NSFW rulings); it rides every
build brief when the panel's `agentInstructions` config is EMPTY — a
panel override always wins. The dashboard's Settings page never touches
this value.

## Confirmation standard

Every destructive or revealing action uses the two-click Sure? — the
button morphs to "sure?" on the first click, the second click confirms,
~2s of quiet reverts it. No yes/no chips. Applies across the dashboard,
the deck, and the drawer.

## The routes

The element's REST root is `/slop/api`. Session-scoped routes
authenticate via the platform filter (the `Elements-SessionSecret`
header) OR the adopted `slop_session` cookie (the browser flows) — the
auth helper resolves the header first, then the cookie fallback. Open
routes (the snapshot, SSE, the bundle, `POST /trigger`, the public gallery
`/slop/public` (with `sort` + `dir`), the share payload `/slop/share/{token}`,
the reaction tally `/slop/{name}/reactions`) carry no session: the
overlay's key and the http trigger's token are the credentials. The
public-slops routes (visibility, share link, bindings, reports) are
session-scoped; the admin state/delete/restore routes are SUPERUSER.
The heart writes (`POST|DELETE /slop/{name}/reaction` — one
heart per user, no body) are
session-scoped with a 100-writes/minute/user cap (429), and the admin
recount route (`POST /admin/slop/{name}/reactions/recount`) is
SUPERUSER. The share link is the record's PERMANENT ID (`/slop/<id>`,
`SlopDao.findById`) — nothing is minted, the rotate route is retired,
and legacy 16-char token links keep resolving. See docs/SPEC.md
"Public slops — as-built", "Slop reactions — as-built", "Designer
revisions — as-built", and "The greenlit revision set — as-built"
(the heart, the two-state visibility, the unified per-channel
triggers, and the pane restructure).
