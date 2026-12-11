/* slop-pane.js — the shared Slop preview & properties pane (the 2026-12-09
 * refactor ruling: ONE pane definition, reused by the dashboard AND the deck).
 * Host pages wire window.SlopPane.host = { api, toast, snapshot, me, currentSlops,
 * reload, escapeHtml } and call window.SlopPane.open(name).
 * Requires slop-confirm.js (the Sure? standard) already loaded. */
(function () {
  'use strict';
  let host = null;
  function requireHost() { if (!host) throw new Error('SlopPane.host not wired'); return host; }

  // ---- the vocab (host-independent; both pages share these) ----
  const CHAT_MODES = [
    ['contains', 'contains'],
    ['starts', 'begins with'],
    ['ends', 'ends with'],
    ['word', 'whole word'],
  ];
  const TRIGGER_TYPES = [
    ['firstchat', 'first-time chatter'], ['follow', 'follow'], ['firstfollow', 'first-time follower'],
    ['sub', 'new sub'], ['resub', 'resub'], ['subgift', 'sub gift'],
    ['raid', 'raid'], ['redemption', 'redemption'],
    ['http', 'http post'],
  ];
  const WHO_LABELS = { anyone: 'anyone', vips: 'VIPs', mods: 'mods+streamer', broadcaster: 'streamer only' };
  // `playslop` is the !{playback command} trigger — every slop carries one,
  // enabled by default; it is what makes the slop eligible for !slop <name>.
  const playslopTrigger = () => ({ id: 'ps-' + Math.random().toString(36).slice(2, 6), type: 'playslop', enabled: true });
  const withPlayslop = (extra) => [playslopTrigger(), ...extra];
  const TRIGGERS = {
    'Rubbery Hotdog': withPlayslop([
      { id: 't1', type: 'chat', enabled: true, mode: 'contains', patterns: ['raccoon'], who: 'anyone' },
    ]),
    'Cuck Chair Monsoon': withPlayslop([
      { id: 't3', type: 'chat', enabled: true, mode: 'exact', patterns: ['monsoon'], who: 'mods' },
      { id: 't4', type: 'raid', enabled: true, minViewers: 5 },
    ]),
    'Pixel Cat Pounce': withPlayslop([
      { id: 't5', type: 'firstchat', enabled: true, mode: 'contains', patterns: ['meow'], who: 'anyone' },
    ]),
    'Spiky Pine Scam Hour': withPlayslop([
      { id: 't6', type: 'chat', enabled: false, mode: 'starts', patterns: ['scam'], who: 'anyone' },
    ]),
    'Tomato Tribunal': withPlayslop([
      { id: 't7', type: 'redemption', enabled: true, reward: '' },
    ]),
    'Got Milk Bandit': withPlayslop([
      { id: 't8', type: 'subgift', enabled: true, tiers: { 1: true, 2: true, 3: true } },
      { id: 't9', type: 'follow', enabled: true },
    ]),
  };
  const trigDetail = (t) => {
    if (t.type === 'playslop') return `makes this slop eligible for the !${host.snapshot()?.config?.playCommand || 'slop'} command`;
    if (t.type === 'chat' || t.type === 'firstchat') {
      const pats = (t.patterns || []).map((p) => `"${p}"`).join(', ') || 'no patterns';
      return t.type === 'firstchat' ? 'the viewer’s first chat message — unconditional' : `${t.mode} · ${pats} · ${WHO_LABELS[t.who] || 'anyone'}`;
    }
    if (t.type === 'raid') return `min ${t.minViewers ?? 0} viewers`;
    if (t.type === 'cheer') return `min ${t.minBits ?? 0} bits`;
    if (t.type === 'resub') return `min ${t.minMonths ?? 0} months · ${tierText(t)}`;
    if (t.type === 'subgift') return tierText(t);
    if (t.type === 'sub') {
      const on = t.tiers && [1, 2, 3].filter((n) => t.tiers[n]);
      return on && on.length ? tierText(t) : 'any tier';
    }
    if (t.type === 'redemption') return t.reward ? `reward: "${t.reward}"` : '⚠ reward name required';
    if (t.type === 'http') return '';
    return 'any time';
  };
  const tierText = (t) => {
    const on = [1, 2, 3].filter((n) => t.tiers?.[n]);
    return on.length === 3 ? 'tiers 1-3' : (on.map((n) => 'tier ' + n).join(', ') || 'no tiers');
  };
  const trigLabel = (t) => {
    if (t.type === 'playslop') return `!${host.snapshot()?.config?.playCommand || 'slop'} (playback command)`;
    return (TRIGGER_TYPES.find(([k]) => k === t.type) || [t.type, t.type])[1];
  };
  const newTrigger = (type) => {
    const base = { id: 't' + Math.random().toString(36).slice(2, 8), type, enabled: true };
    if (type === 'chat') return { ...base, mode: 'contains', patterns: ['pog'], who: 'anyone' };
    // firstchat carries NO conditions (the 2026-12-08 ruling): a first-time
    // chatter is a first-time chatter — no patterns, no who-gating.
    if (type === 'firstchat') return { ...base };
    if (type === 'raid') return { ...base, minViewers: 0 };
    if (type === 'resub') return { ...base, minMonths: 0, tiers: { 1: true, 2: true, 3: true } };
    if (type === 'subgift') return { ...base, tiers: { 1: true, 2: true, 3: true } };
    if (type === 'sub') return { ...base, tiers: { 1: true, 2: true, 3: true } };
    if (type === 'redemption') return { ...base, reward: '' };
    if (type === 'http') return { ...base };
    return base;
  };
  // does the chat line trip this chat trigger? (the monolith's matcher,
  // reduced to the four supported modes)
  function lineMatches(t, line) {
    if (t.type !== 'chat' && t.type !== 'firstchat') return false;
    const L = t.caseSensitive ? line : line.toLowerCase();
    return (t.patterns || []).some((p) => {
      const pat = t.caseSensitive ? p : p.toLowerCase();
      const esc = (s) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      switch (t.mode) {
        case 'starts': return L.startsWith(pat);
        case 'ends': return L.endsWith(pat);
        case 'word': return new RegExp(`\\b${esc(pat)}\\b`).test(L);
        default: return L.includes(pat);
      }
    });
  }

  // ---- the pane ----
  let previewRestartTimer = null;
  // The MM:SS formatter for the free-regeneration countdown (the 2026-12-09
  // ruling) — DECLARED IN THE LIB (the deck's 2026-12-09 crash: the bare
  // template reference resolved only against the dashboard's window.fmtMMS;
  // opening any slop inside the mulligan grace threw here and the pane never
  // mounted — "review has no effect").
  const fmtMMS = (secs) => {
    const m = Math.floor(secs / 60);
    const s = secs % 60;
    return `${m}:${String(s).padStart(2, '0')}`;
  };
  // The synthetic trigger event for the ▶ test path — ALSO LIB-LOCAL (the
  // same leak class: the dashboard's helper was invisible on the deck).
  const syntheticEventFor = (t) => {
    switch (t.type) {
      case 'follow': return { type: 'follow', user: 'testviewer', first: false };
      case 'firstfollow': return { type: 'follow', user: 'testviewer', first: true };
      case 'firstchat': return { type: 'firstchat', user: 'testviewer', text: 'hello!' };
      case 'sub': return { type: 'sub', user: 'testviewer', tier: 1, months: 1 };
      case 'resub': return { type: 'sub', user: 'testviewer', tier: 1, months: t.minMonths || 5 };
      case 'subgift': return { type: 'subgift', user: 'testviewer', tier: 1 };
      case 'raid': return { type: 'raid', user: 'testraider', viewers: Math.max(t.minViewers || 0, 10) };
      case 'redemption': return { type: 'redemption', user: 'testviewer', reward: t.reward || 'test reward' };
      default: return { type: 'chat', user: 'testviewer', text: 'test' };
    }
  };
  // The preview's file-scope state — DECLARED HERE (the deck's 2026-12-09
  // non-responsiveness: these were bare references that resolved only
  // against the dashboard's own script scope; on the deck every pane open
  // died mid-function with "previewMount is not defined" — the modal
  // mounted but no listener ever wired).
  let previewMount = null;
  let previewBundle = null;
  let previewMountStage = null;
  async function startPreviewMount(stage, triggerOverride) {
    if (!previewBundle || !stage) return;
    try {
      const { mountSlop } = await import('/lib/slop-sandbox.js');
      // cancel any queued loop-restart: an explicit remount (the play button,
      // a trigger test) supersedes it
      if (previewRestartTimer) { clearTimeout(previewRestartTimer); previewRestartTimer = null; }
      previewMount?.stop();
      previewMount = mountSlop(stage, triggerOverride
        ? { ...previewBundle, trigger: triggerOverride }
        : previewBundle, {
        reportEnded: false, // a local preview — never touches the play queue
        muted: true,
        stageBg: '#0d1335',
        onEnded: (reason) => {
          // The end policy (the 2026-12-08 ruling): HOW the run ended
          // decides what happens next.
          //  - 'done' — the slop ended ITSELF (ctx.done()): a one-shot
          //    routine. HOLD the final frame and offer a replay. Auto-
          //    restarting one-shots was the ~1s flash.
          //  - 'fuse' — the max-seconds cap burned on an ambient slop that
          //    never ends itself: loop it (asynchronously — the sync
          //    recursion used to freeze the tab), de-duplicated, dropped
          //    when the stage has left the DOM.
          //  - 'stop' — the host tore it down (close, remount): nothing.
          if (reason === 'fuse') {
            if (previewRestartTimer) return;
            previewRestartTimer = setTimeout(() => {
              previewRestartTimer = null;
              if (stage.isConnected) startPreviewMount(stage);
            }, 400);
            return;
          }
          if (reason === 'done') showPreviewReplay(stage);
        },
      });
      previewMountStage = stage;
    } catch (err) { host.toast('Preview failed: ' + err.message, true); }
  }

  // A one-shot slop ended: the final frame stays; a ↻ affordance returns so
  // the reviewer replays it (with the same trigger context they last used —
  // the modal registers its own bootPreview here: this function is
  // top-level, so reaching the modal's closure directly was a ReferenceError
  // — the reported 'replay has no effect').
  let previewReplayFn = null;
  function showPreviewReplay(stage) {
    if (!stage?.isConnected || stage.querySelector('.play')) return;
    const b = document.createElement('button');
    b.className = 'play';
    b.title = 'replay this slop';
    b.innerHTML = '<span>↻</span>';
    b.addEventListener('click', (e) => {
      e.stopPropagation();
      previewReplayFn?.(window.__lastPreviewTrigger ?? undefined);
    });
    stage.appendChild(b);
  }

  // (visLabel/visTitle/publishNote are retired with the two-state ruling:
  //  the ONE Public checkbox toasts its own state, and there is no private
  //  state and no suspended state left to explain — 2026-12-11.)

  async function openSlopSettings(name) {
    window.__lastPreviewTrigger = undefined; // a fresh pane starts at base state
    const slop = host.currentSlops().find((s) => s.name === name) || { name, title: name, nsfw: false };
    let list = [];
    let cooldownSeconds = null;
    let slopCommand = true;
    let loaded = false;
    let promptText = null;
    let mulligan = null;
    let slopTriggerKey = null;
    let channelEnabled = true;  // the per-channel binding's enabled (a TRIGGER function)
    if (host.snapshot()) {
      try {
        // The unified-trigger ruling (2026-12-10): the pane's trigger list IS
        // the viewer's channel binding — one editor for every channel, the
        // owner's included. The record route answers the read-only context.
        const who = await (typeof SLOP !== 'undefined' && SLOP.me ? SLOP.me() : Promise.resolve(null));
        const myChannel = (who && who.name) || host.snapshot()?.config?.channel || null;
        if (myChannel) {
          try {
            const mine = await host.api('/slop/api/slop/bindings');
            const found = (mine.bindings || []).find((b) => b && b.name === name);
            if (found && found.binding) {
              list = (found.binding.triggers || []).map((t) => ({ ...t, tiers: t.tiers ? { ...t.tiers } : undefined }));
              cooldownSeconds = found.binding.cooldownSeconds ?? 60;
              channelEnabled = found.binding.enabled !== false;
            }
          } catch (_) { /* a fresh binding — the defaults stand */ }
        }
        // The record's trigger context is OWNER-GATED — the share page
        // mounts this pane for any visitor, and its read failing (a 403 for
        // a non-owner) must NOT kill the editor: the binding list above is
        // the visitor's own, the defaults stand, and the pane stays loaded.
        // (2026-12-11 — the share-page embed ruling.)
        try {
          const api = await host.api(`/slop/api/slop/triggers/${encodeURIComponent(name)}`);
          slopCommand = api.slopCommand !== false;
          promptText = api.prompt || null;
          mulligan = api.mulligan || null;
          slopTriggerKey = api.triggerKey || null;
        } catch (_) { /* not this viewer's record context — the defaults stand */ }
        loaded = true;
      } catch (e) { host.toast('Could not load the pane: ' + e.message, true); }
    } else {
      list = (TRIGGERS[name] || []).map((t) => ({ ...t, tiers: t.tiers ? { ...t.tiers } : undefined }));
    }
    // the !{playback command} eligibility is the slop's slopCommand flag —
    // shown as the synthetic first row, saved back as slopCommand
    let playslopOn = slopCommand;
    let title = slop.title;
    // The reactions renderer is optional on purpose (the design's
    // never-on-stream rule): the deck mounts this pane WITHOUT slop-ui.js,
    // so there is no SLOP.reactions there and the row simply never renders.
    const REACT = (typeof SLOP !== 'undefined' && SLOP.reactions) || null;
    // The completed build's queue item (the review linkage): the Accept /
    // Reject buttons on TOP of the modal act through the queue action when
    // the slop came from a build (removing the queue card with it), else
    // through the name-scoped pending routes.
    const queueItem = (host.snapshot()?.queue ?? []).find((q) => q.slopName === name && q.status === 'complete');
    const regEntry = (host.snapshot()?.registered ?? []).find((r) => r.name === name) || {};
    const moderation = regEntry.moderation || (slop.pending ? 'PENDING' : 'APPROVED');
    const accepted = moderation === 'APPROVED';
    const rejected = moderation === 'REJECTED';

    const backdrop = document.createElement('div');
    backdrop.className = 'confirm-backdrop';
    backdrop.innerHTML = `
      <div class="slop-modal">
        <!-- The header (the designer's rulings, 2026-12-10/11):
             Row 1: the title + the ✕ dismiss (always the upper right).
             Row 2: the verdict actions LEFT — Accept/Close, Reject, Delete,
             Regenerate, height-matched to the heart strip — with the heart
             and bookmark RIGHT. The 🔗 share rides the PREVIEW COLUMN's own
             top-right corner, not the panel header. -->
        <div class="spt-head">
          <h4><span class="ttl" data-title>${title}</span><button class="pencil" data-pencil title="rename this slop">✎</button></h4>
          <button class="x" data-x="close" title="close">✕</button>
        </div>
        <div class="spt-topbtns">
          <span class="spt-tb-left">
            <button class="btn spt-hdr-verdict" data-verdict-accept title="${accepted ? 'the slop is accepted — close the pane' : rejected ? 're-approve — it can air again' : 'approve — it can air'}">${accepted ? 'Close' : 'Accept'}</button>
            <button class="btn ghost spt-hdr-verdict" data-verdict-reject${rejected ? ' disabled' : ''} title="reject — glassed, out of plays, re-approvable">Reject</button>
            <button class="btn ghost danger spt-hdr-verdict" data-verdict-delete title="delete this slop">Delete</button>
            <button class="btn ghost spt-hdr-verdict" data-verdict-regenerate title="re-run the build from this slop's original prompt${mulligan?.free ? ' — free within the mulligan window' : ' — beyond the mulligan window it bills the slop account'}">Regenerate</button>
          </span>
          <span class="spt-head-actions">
            ${REACT ? SLOP.heart.html(name, 'hdr', regEntry.reactionCount ?? 0, regEntry.mine ?? false) : ''}
            <button type="button" class="x bm-slot" data-bm-slot hidden title="bookmark"></button>
            <a class="btn ghost spt-hdr-verdict" data-permalink href="${regEntry.id ? '/share.html?s=' + regEntry.id : '#'}" target="_blank" rel="noopener" title="the permanent share link — one click copies it">🔗</a>
          </span>
        </div>
        <div class="spt-cols">
          <div class="spt-left">
            ${mulligan?.free ? `<div class="mulligan-topline" data-mulligan-countdown data-grace-remaining="${mulligan.graceRemainingMs ?? 0}">Free Regeneration Available for ${fmtMMS(Math.floor((mulligan.graceRemainingMs ?? 0) * 2 / 3 / 1000))}</div>` : ''}
            <div class="spt-stage" data-stage>
              <span class="scene-title">${title}</span>
              <button class="play" title="preview this slop"><span>▶</span></button>
            </div>
            <div class="spt-test">
              <div class="lbl">Test a chat line — Enter sends it to the running slop; a matching trigger plays it</div>
              <input class="set-input" data-test placeholder="e.g. I love raccoons" spellcheck="false" autocomplete="off">
            </div>
            <!-- The record-level "Slop enabled" row is RETIRED (the
                 2026-12-11 ruling): Enabled is a TRIGGER function — the
                 per-channel toggle rides the triggers column's header, and
                 the record has no separate suspend (a superuser deletes). -->
            <div class="spt-enabled card set-card">
              <div class="set-row">
                <div class="lab"><b>NSFW</b><span>the card renders glassed in the dashboard until revealed</span></div>
                <div class="set-ctl"><button type="button" class="toggle${slop.nsfw ? ' on' : ''}" data-nsfw title="the NSFW flag — saves immediately"></button></div>
              </div>
              <!-- Sharing (the public-slops design): the ONE Public toggle —
                   a checkbox. Publishing needs an APPROVED slop; unlisting
                   PRESERVES every binding and bookmark. -->
              <div class="set-row" style="margin-top:.6rem; padding-top:.6rem; border-top:1px solid var(--line);" data-sharing>
                <div class="lab"><b>Public</b><span>public slops are available for everyone to use</span></div>
                <div class="set-ctl" style="display:flex; align-items:center;">
                  <button type="button" class="toggle${regEntry.visibility === 'PUBLIC' ? ' on' : ''}" data-vis="PUBLIC" title="public slops are available for everyone to use — saves immediately"></button>
                </div>
              </div>
            </div>
            <!-- the informational readout (the 2026-12-08 rulings): two framed
                 boxes — the stats on the left, the ORIGINAL PROMPT in full on
                 the right -->
            <div class="spt-info">
              <div class="spt-info-box" data-stats>
                <div class="row-info"><span class="k">moderation</span><span>${moderation.toLowerCase()}</span></div>
                <div class="row-info"><span class="k">level</span><span>${regEntry.moderationLevel || '—'}</span></div>
                <div class="row-info"><span class="k">build time</span><span>${regEntry.buildSeconds ? regEntry.buildSeconds + 's' : '—'}</span></div>
                <div class="row-info" title="qualified plays — the rating basis: chat users other than you, on stream, actually presented"><span class="k">qualified plays</span><span>${regEntry.qualifiedPlays ?? 0}</span></div>
                <div class="row-info" title="qualified plays in the last 7 days — the public gallery's default sort"><span class="k">this week</span><span>${regEntry.qualifiedPlays7d ?? 0}</span></div>
                <div class="row-info" title="channels with a trigger assignment on this slop"><span class="k">used on</span><span>${regEntry.assignmentCount ?? 0} channel${(regEntry.assignmentCount ?? 0) === 1 ? '' : 's'}</span></div>
                <div class="row-info" title="hearts — one per user, toggled"><span class="k">hearts</span><span>${regEntry.reactionCount ?? 0}</span></div>
              </div>
              <div class="spt-info-box">
                <b>prompt</b>
                <div class="prompt-text">${promptText || '—'}</div>
              </div>
            </div>
          </div>
          <div class="spt-right">
            <!-- The triggers column (the 2026-12-11 rulings): the "Triggers"
                 heading sits at the TOP of ITS OWN column, left-aligned —
                 with Enabled (a TRIGGER function: per-channel, saved through
                 the binding route) and the cooldown in the SAME header row. -->
            <div class="spt-right-head">
              <span class="trig-label">Triggers</span>
              <span class="spt-right-ctl">
                <label class="spt-kv" title="Enabled is a TRIGGER function (per-channel): off keeps the triggers but this slop cannot fire on this channel — saved immediately through the binding route">
                  <button type="button" class="toggle${channelEnabled !== false ? ' on' : ''}" data-channel-enabled></button> Enabled
                </label>
                <label class="spt-cd" title="the per-channel cooldown between plays on this channel — 0 is off">
                  cooldown <button type="button" class="toggle${(cooldownSeconds ?? 60) > 0 ? ' on' : ''}" data-cooldown-toggle title="the per-channel cooldown — click to turn it off (0) or on"></button>
                  <input class="set-input" type="text" inputmode="numeric" data-cooldown value="${cooldownSeconds ?? 60}">
                </label>
              </span>
            </div>
            <div class="spt-list"></div>
            <div class="spt-add">
              <select class="set-input" data-add-type>
                ${TRIGGER_TYPES.map(([v, l]) => `<option value="${v}">${l}</option>`).join('')}
              </select>
              <button class="btn ghost" data-add title="add a trigger">+</button>
            </div>
            <!-- The button row lives INSIDE the right column (it saves the
                 triggers) but pins to the BOTTOM of the row — level with the
                 left column's last content (the 2026-12-08 ruling). -->
            <div class="spt-btnrow">
              <button class="btn ghost" data-x="cancel">Cancel</button>
              <button class="btn" data-x="save">Close</button>
            </div>
          </div>
        </div>
      </div>`;
    document.body.appendChild(backdrop);
    // Wire the reaction row where the renderer exists (the dashboard; the
    // deck never mounts it — the design's never-on-stream rule).
    if (REACT) SLOP.heart.bind(backdrop, typeof host.onAnonymous === 'function' ? { onAnonymous: host.onAnonymous } : undefined);
    // The modal handle comes FIRST — every wiring below hangs off it. (The
    // 2026-12-11 fix: the old order touched `modal` before its declaration,
    // and that TDZ throw killed EVERY handler after it — the verdicts, Save,
    // and the ✕ all rendered dead.)
    const modal = backdrop.querySelector('.slop-modal');
    const listBox = modal.querySelector('.spt-list');
    const nsfwBox = modal.querySelector('[data-nsfw]');
    // --- sharing (the public-slops design): the ONE Public checkbox -----------
    // (The Share Link row is retired; the 🔗 on the preview's corner is the
    // one share affordance.)
    let visibility = regEntry.visibility || 'UNLISTED';
    // Ownership (the registry ruling, 2026-12-11): the pane opens THIS
    // engine's records — the operator's library — so every local record is
    // operable; the SHARE PAGE overrides it (host.viewerOwns → false — the
    // visitor is never the operator). Declared AT THE WIRING HEAD because
    // everything below reads it — canPublish first of all (the 2026-12-11
    // fix: a late declaration left canPublish reading `owned` across a
    // 370-line gap, the builder aborted on a TDZ ReferenceError, and every
    // button, the preview, and the share page died with it).
    const owned = host.viewerOwns?.() !== false;
    const canPublish = owned && accepted && !rejected;
    // The per-channel Enabled toggle (the designer's rulings, 2026-12-10/11):
    // a TRIGGER function — on/off on YOUR channel while PRESERVING the
    // triggers, saved IMMEDIATELY through the binding route (the same PUT
    // the trigger editor saves through). The record-level suspend is
    // retired; a superuser deletes. Optimistic, reverted on failure.
    const chEnabledBox = modal.querySelector('[data-channel-enabled]');
    if (chEnabledBox) {
      chEnabledBox.classList.toggle('on', channelEnabled !== false);
      chEnabledBox.addEventListener('click', async () => {
        const target = !chEnabledBox.classList.contains('on');
        chEnabledBox.classList.toggle('on', target);   // optimistic
        try {
          await host.api(`/slop/api/slop/bindings/${encodeURIComponent(name)}`, { method: 'PUT', body: { enabled: target } });
          channelEnabled = target;
          host.reload?.();  // the binding's on/off is On My Stream membership — refresh
        } catch (e) {
          chEnabledBox.classList.toggle('on', !target);  // revert — the save failed
          if (e.status === 401 && typeof host.onUnauthorized === 'function') { host.onUnauthorized(); return; }
          host.toast('Could not change Enabled: ' + e.message, true);
        }
      });
    }
    const visButtons = [...modal.querySelectorAll('[data-vis]')];
    function paintSharing() {
      // The ONE Public toggle (2026-12-10): ON = public, OFF = unlisted —
      // there is no private state; unlisting PRESERVES every binding.
      visButtons.forEach((b) => {
        const isPublic = visibility === 'PUBLIC';
        b.classList.toggle('on', isPublic);
        b.disabled = !canPublish;
      });
      // (No share-row readout to refresh — the 🔗 popup owns the link.)
    }
    paintSharing();
    for (const b of visButtons) {
      b.addEventListener('click', async () => {
        if (b.disabled) return;
        // The slider IS the affordance (2026-12-11): on = public, off =
        // unlisted. No private state; unlisting PRESERVES every binding.
        const target = b.classList.contains('on') ? 'UNLISTED' : 'PUBLIC';
        b.classList.toggle('on', target === 'PUBLIC');   // optimistic
        try {
          await host.api(`/slop/api/slop/${encodeURIComponent(name)}/visibility`, { method: 'POST', body: { visibility: target } });
          visibility = target;
          regEntry.visibility = visibility;
          host.reload?.();
        } catch (e) {
          b.classList.toggle('on', target !== 'PUBLIC');  // revert
          host.toast('Could not change sharing: ' + e.message, true);
        }
        paintSharing();
      });
    }
    // (The stale click handler is retired — a checkbox's change event IS the
    // affordance; the old armed-'sure?' path double-fired beside it and
    // forced PUBLIC on every second click. 2026-12-11.)
    // The 🔗 share popup (the designer's ruling, 2026-12-10): a small dialog
    // carrying the DIRECT PERMALINK — clicking the link opens it in a new
    // tab, and a copy button sits beside it. The permalink is the record's
    // id, built locally — no readout call, so a viewer on someone else's
    // public slop shares the same link the owner's readout shows.
    // The share link, simplified (the designer's ruling, 2026-12-11): ONE
    // click COPIES the permalink — no dialog, no navigation. The href stays
    // live for middle/ctrl-click, and the glyph flashes ✓ inline (no toast
    // revival).
    modal.querySelector('[data-permalink]')?.addEventListener('click', (e) => {
      e.preventDefault();
      const id = regEntry.id || '';
      if (!id) return;
      const url = new URL(`/share.html?s=${id}`, location.origin).href;
      navigator.clipboard?.writeText(url)
        .then(() => {
          const btn = e.target.closest('[data-permalink]');
          if (!btn || btn.dataset.copied) return;
          btn.dataset.copied = '1';
          btn.textContent = '\u2713';
          setTimeout(() => { btn.textContent = '\ud83d\udd17'; delete btn.dataset.copied; }, 1200);
        })
        .catch(() => host.toast('Copy failed — right-click the link and choose Copy Link Address.', true));
    });
    // The bookmark slot (the designer's ruling): shown only for slops the
    // viewer can bookmark — public or unlisted and NOT their own. The state
    // comes from the viewer's bindings, fetched once on open.
    // The bookmark slot (2026-12-10): on EVERY slop — the owner may bookmark
    // their own (a subset of your own you wish to bookmark); the binding
    // route accepts the owner's channel now.
    const bmSlot = modal.querySelector('[data-bm-slot]');
    if (REACT && bmSlot && regEntry.id) {
      Promise.all([window.SLOP.me(), host.api('/slop/api/slop/bindings').catch(() => ({}))])
        .then(([meObj, r]) => {
          if (!meObj) return; // anonymous — no bookmark affordance in the pane
          const list = Array.isArray(r?.bindings) ? r.bindings : [];
          const found = list.find((b) => b && b.name === name);
          const bookmarked = Boolean(found && found.bookmarked);
          bmSlot.outerHTML = window.SLOP.bookmark.html(name, bookmarked);
          window.SLOP.bookmark.bind(modal, typeof host.onAnonymous === 'function' ? { onAnonymous: host.onAnonymous } : undefined);
        })
        .catch(() => { /* transient — the slot stays hidden */ });
    }
    const cooldownBox = modal.querySelector('[data-cooldown]');
    const cdToggle = modal.querySelector('[data-cooldown-toggle]');
    let cooldownOn = (cooldownSeconds ?? 60) > 0;
    const syncCd = () => {
      cdToggle?.classList.toggle('on', cooldownOn);
      if (cooldownBox) cooldownBox.disabled = !cooldownOn;
    };
    cdToggle?.addEventListener('click', () => { cooldownOn = !cooldownOn; syncCd(); markDirty(); });
    cooldownBox?.addEventListener('input', () => { if (cooldownOn) cooldownSeconds = Math.max(0, Number(cooldownBox.value) || 0); });
    syncCd();

    // Dirty tracking (the 2026-12-08 rulings): the primary button is
    // state-aware — "Close" when everything is saved, flipping to "Save"
    // the moment something changes (trigger edits, adds/removes, toggles,
    // tiers, the cooldown). Cancel applies the Sure? standard when there are
    // unsaved changes. The immediately-saving controls (the title pencil,
    // the NSFW/Enabled/sharing toggles, the test-chat box) never dirty the pane.
    let dirty = false;
    const saveBtn = modal.querySelector('[data-x="save"]');
    const markDirty = () => {
      if (dirty) return;
      dirty = true;
      if (saveBtn) { saveBtn.textContent = 'Save'; saveBtn.classList.add('dirty-btn'); }
    };
    const IMMEDIATE_SAVE = '[data-nsfw], [data-test], .spt-head input, [data-reject-reason], [data-channel-enabled], [data-vis]';
    modal.addEventListener('input', (e) => { if (!e.target.closest?.(IMMEDIATE_SAVE)) markDirty(); });
    modal.addEventListener('change', (e) => { if (!e.target.closest?.(IMMEDIATE_SAVE)) markDirty(); });

    function paint() {
      listBox.innerHTML = '';
      if (!list.length) {
        listBox.innerHTML = '<div class="spt-row"><div class="spt-line1"><b>No triggers</b></div><div class="spt-line2"><div class="det"><span>add one below — this slop never plays without one</span></div></div></div>';
        return;
      }
      for (const t of list) {
        const row = document.createElement('div');
        row.className = 'spt-row' + (t.enabled ? '' : ' off');
        row.dataset.id = t.id;
        const removable = t.type !== 'playslop';
        // The two-line collapsible row (the 2026-12-08 ruling): line 1 the
        // type label, line 2 the ESSENTIAL controls (test / enable / remove)
        // — always visible; expanding reveals the detail editors.
        row.innerHTML = `
          <div class="spt-line1" title="expand to edit the details">
            <span class="chev">›</span><b>${trigLabel(t)}</b>
          </div>
          <div class="spt-line2">
            ${t.type !== 'playslop' ? '<button class="tst" title="test this trigger in the preview loop">▶</button>' : ''}
            <button type="button" class="toggle${t.enabled ? ' on' : ''}" data-row-toggle title="enable/disable this trigger — saved with the trigger set (the Save button)"></button>
            <div class="det"><span data-det></span></div>
            ${removable ? '<button class="rm" title="Remove this trigger">✕</button>' : ''}
          </div>`;
        if (t.type === 'playslop') t.__onPlayslop = () => { playslopOn = t.enabled; };
        row.querySelector('.spt-line1').addEventListener('click', () => {
          row.classList.toggle('open');
          if (row.classList.contains('open')) paintDetail();
        });
        if (t.__open) row.classList.add('open');
        row.querySelector('.tst')?.addEventListener('click', () => testTrigger(t));
        row.querySelector('[data-row-toggle]')?.addEventListener('click', () => {
          t.enabled = !t.enabled;
          row.querySelector('[data-row-toggle]').classList.toggle('on', t.enabled);
          row.classList.toggle('off', !t.enabled);
          if (t.__onPlayslop) t.__onPlayslop();
          markDirty();
        });
        const det = row.querySelector('[data-det]');
        function paintDetail() {
          det.textContent = trigDetail(t);
          // type-specific editors under the detail line — the previous block
          // is removed at the ROW scope (the append target): a stale
          // parentElement-scoped query never found them, so the editors
          // DOUBLED on every repaint (the reported bug).
          det.closest('.spt-row').querySelectorAll('.spt-edit').forEach((n) => n.remove());
          const edit = document.createElement('div');
          edit.className = 'spt-edit';
          if (t.type === 'chat') {
            edit.innerHTML = `
              <select class="set-input" data-mode>${CHAT_MODES.map(([v, l]) => `<option value="${v}"${t.mode === v ? ' selected' : ''}>${l}</option>`).join('')}</select>
              <input class="set-input" data-patterns value="${(t.patterns || []).join(', ')}" placeholder='chat line — comma separated' spellcheck="false">
              <select class="set-input" data-who>
                ${Object.entries(WHO_LABELS).map(([v, l]) => `<option value="${v}"${(t.who || 'anyone') === v ? ' selected' : ''}>${l}</option>`).join('')}
              </select>`;
            edit.querySelector('[data-mode]').addEventListener('change', (e) => { t.mode = e.target.value; paintDetail(); });
            edit.querySelector('[data-patterns]').addEventListener('input', (e) => {
              t.patterns = e.target.value.split(',').map((s) => s.trim()).filter(Boolean);
              paintRowMeta(row, t);
            });
            edit.querySelector('[data-who]').addEventListener('change', (e) => { t.who = e.target.value; paintRowMeta(row, t); });
          } else if (t.type === 'raid') {
            edit.innerHTML = `<label class="spt-kv">min viewers <input class="set-input num" data-raid-min type="text" inputmode="numeric" pattern="[0-9]*" value="${t.minViewers ?? 0}"></label>`;
            edit.querySelector('[data-raid-min]').addEventListener('input', (e) => { t.minViewers = Math.max(0, Number(e.target.value) || 0); paintRowMeta(row, t); });
          } else if (t.type === 'subgift' || t.type === 'resub' || t.type === 'sub') {
            edit.innerHTML = [1, 2, 3].map((n) => `
              <button type="button" class="spt-tier${t.tiers?.[n] ? ' on' : ''}" data-tier="${n}">tier ${n}</button>`).join('');
            edit.querySelectorAll('[data-tier]').forEach((c) => c.addEventListener('click', () => {
              t.tiers = t.tiers || { 1: false, 2: false, 3: false };
              t.tiers[c.dataset.tier] = !t.tiers[c.dataset.tier];
              c.classList.toggle('on', t.tiers[c.dataset.tier]);
              paintRowMeta(row, t);
              markDirty();
            }));
            if (t.type === 'resub') {
              const months = document.createElement('label');
              months.className = 'spt-kv';
              months.innerHTML = `min months <input class="set-input num" data-months type="text" inputmode="numeric" pattern="[0-9]*" value="${t.minMonths ?? 0}">`;
              months.querySelector('[data-months]').addEventListener('input', (e) => { t.minMonths = Math.max(0, Number(e.target.value) || 0); paintRowMeta(row, t); });
              edit.appendChild(months);
            }
          } else if (t.type === 'redemption') {
            edit.innerHTML = `<input class="set-input${t.reward ? '' : ' err'}" data-reward value="${t.reward || ''}" placeholder="reward name — required" spellcheck="false">`;
            edit.querySelector('[data-reward]').addEventListener('input', (e) => {
              t.reward = e.target.value.trim();
              e.target.classList.toggle('err', !t.reward);
              paintRowMeta(row, t);
            });
          } else if (t.type === 'http') {
            // The http post trigger's key ('HTTP Trigger Key' design): a
            // SENSITIVE field — password-masked with an explicit reveal (the
            // embedded eyeball), full row width; copy + rotate right-aligned
            // below. The key mints server-side when the triggers are SAVED.
            edit.innerHTML = `<div class="key-wrap">
                <input class="set-input" type="password" data-http-key readonly value="${slopTriggerKey || ''}" placeholder="mints when the triggers are saved" spellcheck="false" autocomplete="off">
                <button type="button" class="key-eye" data-key-eye title="reveal the key">👁</button>
              </div>
              <div class="key-actions">
                <button class="btn ghost" data-key-copy title="copy the key">copy</button>
                <button class="btn ghost" data-key-rotate title="generate a fresh key — the old one stops working immediately">rotate</button>
              </div>`;
            const keyInput = edit.querySelector('[data-http-key]');
            edit.querySelector('[data-key-eye]')?.addEventListener('click', () => {
              const revealed = keyInput.type === 'text';
              keyInput.type = revealed ? 'password' : 'text';
              edit.querySelector('[data-key-eye]').textContent = revealed ? '👁' : '🔒';
            });
            edit.querySelector('[data-key-copy]')?.addEventListener('click', () => {
              if (!keyInput.value) { host.toast('No key yet — save the triggers first.'); return; }
              navigator.clipboard?.writeText(keyInput.value)
                .catch(() => host.toast('Copy failed — select the field manually.', true));
            });
            edit.querySelector('[data-key-rotate]')?.addEventListener('click', async () => {
              if (!slopTriggerKey) { host.toast('No key to rotate — save the triggers first.'); return; }
              try {
                const res = await host.api(`/slop/api/slop/triggers/${encodeURIComponent(name)}/rotate-key`, { method: 'POST' });
                slopTriggerKey = res.triggerKey;
                keyInput.value = res.triggerKey;
              } catch (e) { host.toast('Rotate failed: ' + e.message, true); }
            });
          }
          if (edit.childNodes.length) det.closest('.spt-row').appendChild(edit);
          paintRowMeta(row, t);
        }
        function paintRowMeta(row, t) {
          det.textContent = trigDetail(t);
          det.classList.toggle('warn', t.type === 'redemption' && !t.reward);
        }
        paintDetail();
        const rm = row.querySelector('.rm');
        if (rm) rm.addEventListener('click', () => {
          // the confirmation standard: first click asks "sure?", the second removes
          if (rm.dataset.asking === '1') {
            window.slopSureReset(rm);
            list.splice(list.indexOf(t), 1);
            markDirty();
            paint();
            return;
          }
          window.slopSure(rm);
        });
        listBox.appendChild(row);
      }
      // triggers stay fully editable while the slop is disabled — the
      // checkbox only governs triggerability and !slop search visibility
    }
    paint();

    nsfwBox.addEventListener('click', () => {
      const target = !nsfwBox.classList.contains('on');
      nsfwBox.classList.toggle('on', target);   // optimistic
      slop.nsfw = target;
      if (loaded) {
        host.api(`/slop/api/slop/nsfw/${encodeURIComponent(name)}`, { body: { nsfw: target } })
          .catch((e) => { nsfwBox.classList.toggle('on', !target); host.toast('NSFW update failed: ' + e.message, true); });
      }
    });
    modal.querySelector('[data-add]').addEventListener('click', () => {
      list.push(newTrigger(modal.querySelector('[data-add-type]').value));
      markDirty();
      paint();
    });
    modal.querySelector('.spt-test input').addEventListener('input', (e) => {
      // as-you-type: the matching rows light up (which chat trigger would fire)
      const line = e.target.value;
      for (const row of listBox.querySelectorAll('.spt-row[data-id]')) {
        const t = list.find((x) => x.id === row.dataset.id);
        row.classList.toggle('matched', Boolean(t && line && lineMatches(t, line)));
      }
    });
    // The chat simulator (the 2026-12-08 ruling): Enter SENDS the line as a
    // chat event — delivered live to the running slop's onChat (the same
    // relay the overlay performs). A line matching an enabled chat trigger
    // PLAYS the slop from the beginning with that trigger's event (the
    // ruling: triggers always play).
    modal.querySelector('.spt-test input').addEventListener('keydown', (e) => {
      if (e.key !== 'Enter') return;
      const input = e.target;
      const line = input.value.trim();
      if (!line) return;
      input.value = '';
      const hit = list.find((t) => t.enabled && lineMatches(t, line));
      if (hit) { bootPreview({ type: 'chat', user: 'you', text: line }); return; }
      const live = previewMount && previewMountStage?.isConnected
        && previewMountStage._slopMount?.handle === previewMount;
      if (live) previewMount.sendChat({ user: 'you', text: line });
      else bootPreview(); // nothing running — start the loop so chat has a target
    });
    // ---------- the playback: mount the slop on a loop ----------
    const stageEl = modal.querySelector('[data-stage]');
    previewBundle = null;
    previewMount?.stop();
    previewMount = null;
    const bootPreview = async (triggerOverride) => {
      try {
        if (!previewBundle) {
          const res = await fetch('/slop/api/slop/bundle/' + encodeURIComponent(name), { credentials: 'include' });
          if (!res.ok) throw new Error('bundle failed (' + res.status + ')');
          previewBundle = await res.json();
        }
        // the replay affordance replays the same context (base or the last
        // trigger event) the reviewer last watched
        window.__lastPreviewTrigger = triggerOverride ?? null;
        modal.querySelector('.scene-title')?.remove();
        modal.querySelector('.play')?.remove();
        await startPreviewMount(stageEl, triggerOverride);
      } catch (err) { host.toast('Preview failed: ' + err.message, true); }
    };
    previewReplayFn = bootPreview; // the ↻ affordance reaches this modal's boot
    modal.querySelector('.play')?.addEventListener('click', () => bootPreview());
    if (loaded) bootPreview(); // auto-start: the pane opens with the slop in motion

    // The verdict row (the 2026-12-08 ruling): Accept / Reject / Delete —
    // TOP above the canvas, left-aligned, always present. Accept disabled
    // when accepted; Reject disabled when rejected; Delete always visible.
    // Every action is gated with the "Sure?" morph-confirm and the pane
    // STAYS OPEN, refreshing its own state (the reviewer keeps watching).
    const acceptBtn = modal.querySelector('[data-verdict-accept]');
    const rejectBtn = modal.querySelector('[data-verdict-reject]');
    const deleteBtn = modal.querySelector('[data-verdict-delete]');
    // Ownership (the designer's ruling, 2026-12-10): the moderation buttons
    // disable on slops this viewer does not own — a superuser's registry
    const rejectBody = () => ({}); // the reason input was removed (the 2026-12-08 revision)
    // The LIVE verdict (the 2026-12-09 fix): the stale `accepted` snapshot
    // captured at open never flipped after an approve — so the freshly
    // relabeled "Close" morphed to "sure?" and re-fired the approve route.
    // Declared BEFORE refreshVerdictState (its first call) — the button
    // reads the live state: an approved slop's primary is "Close" and
    // closes IMMEDIATELY — never a morph, never a re-approve.
    let liveVerdict = moderation;
    const refreshVerdictState = () => {
      const fresh = (host.snapshot()?.registered ?? []).find((r) => r.name === name);
      const m = fresh?.moderation || moderation;
      liveVerdict = m;
      // The 2026-12-09 ruling: an accepted slop's primary reads "Close" —
      // never disabled. Reject disables only when already rejected.
      // The 2026-12-10 ruling layers on top: BOTH disable on slops this
      // viewer does not own, with the reason on the title.
      acceptBtn.disabled = !owned;
      acceptBtn.textContent = m === 'APPROVED' ? 'Close' : 'Accept';
      acceptBtn.title = owned ? '' : 'not yours — the owner (or the admin surface) moderates this slop';
      rejectBtn.disabled = !owned || m === 'REJECTED';
      rejectBtn.title = owned ? '' : 'not yours — the owner (or the admin surface) moderates this slop';
      if (deleteBtn) { if (!owned) { deleteBtn.disabled = true; deleteBtn.title = 'not yours — only the owner deletes this slop'; } }
      // Regenerate is enabled ALWAYS for the owner (the 2026-12-11 ruling:
      // the mulligan window is a billing hint, not a gate) — only a
      // non-owner's pane (the share page) keeps it inert.
      if (regenBtn) {
        regenBtn.disabled = !owned;
        if (!owned) regenBtn.title = 'the owner regenerates this slop';
      }
    };
    const acted = async () => {
      await host.reload();
      refreshVerdictState();
      // refresh the stats box in place (the prompt box is static)
      const fresh = (host.snapshot()?.registered ?? []).find((r) => r.name === name);
      const stats = modal.querySelector('[data-stats]');
      if (fresh && stats) {
        // The stats box keeps a PLAIN count readout (the designer's revision,
        // 2026-12-10) — the interactive control is the header's common button.
        const rTotal = fresh.reactionCount ?? 0;
        stats.innerHTML =
          `<div class="row-info"><span class="k">moderation</span><span>${(fresh.moderation || 'APPROVED').toLowerCase()}</span></div>
           <div class="row-info"><span class="k">level</span><span>${fresh.moderationLevel || '—'}</span></div>
           <div class="row-info"><span class="k">build time</span><span>${fresh.buildSeconds ? fresh.buildSeconds + 's' : '—'}</span></div>
           <div class="row-info"><span class="k">plays</span><span>${fresh.playCount ?? 0}</span></div>
           <div class="row-info" title="hearts — one per user, toggled"><span class="k">hearts</span><span>${rTotal}</span></div>`;
      }
    };
    const sureAct = (btn, fn) => btn.addEventListener('click', () => {
      if (btn.disabled) return;
      // The slopbot confirmation standard: first click → "sure?", second
      // click → the action; reverts on its own after 2s of quiet.
      if (btn.dataset.asking === '1') { window.slopSureReset(btn); fn(); return; }
      window.slopSure(btn);
    });
    acceptBtn.addEventListener('click', () => {
      if (acceptBtn.disabled) return;
      if (liveVerdict === 'APPROVED') { closePane(); return; }
      const fire = async () => {
        try {
          if (queueItem) await host.api(`/slop/api/slop/queue/${encodeURIComponent(queueItem.id)}/accept`, { method: 'POST' });
          else await host.api(`/slop/api/slop/pending/approve/${encodeURIComponent(name)}`, { method: 'POST' });
          liveVerdict = 'APPROVED';
          await acted('Accepted — it can air.');
        } catch (e) { host.toast('Accept failed: ' + e.message, true); }
      };
      if (acceptBtn.dataset.asking === '1') { window.slopSureReset(acceptBtn); fire(); return; }
      window.slopSure(acceptBtn);
    });
    sureAct(rejectBtn, async () => {
      // The 2026-12-09 ruling: rejecting ALWAYS closes the preview and
      // discards any unsaved trigger edits.
      try {
        if (queueItem) await host.api(`/slop/api/slop/queue/${encodeURIComponent(queueItem.id)}/decline`, { method: 'POST' });
        else await host.api(`/slop/api/slop/pending/reject/${encodeURIComponent(name)}`, { method: 'POST', body: rejectBody() });
        dirty = false;
        if (previewRestartTimer) { clearTimeout(previewRestartTimer); previewRestartTimer = null; }
        previewMount?.stop(); previewMount = null;
        previewReplayFn = null;
        backdrop.remove();
        await host.reload();
      } catch (e) { host.toast('Reject failed: ' + e.message, true); }
    });
    sureAct(deleteBtn, async () => {
      try {
        if (queueItem) await host.api(`/slop/api/slop/queue/${encodeURIComponent(queueItem.id)}/decline`, { method: 'POST' });
        await host.api(`/slop/api/slop/delete/${encodeURIComponent(name)}`, { method: 'POST' });
        if (previewRestartTimer) { clearTimeout(previewRestartTimer); previewRestartTimer = null; }
        previewMount?.stop(); previewMount = null;
        backdrop.remove();
        await host.reload();
      } catch (e) { host.toast('Delete failed: ' + e.message, true); }
    });

    // Regenerate (the 2026-12-08 ruling): re-run the build from the slop's
    // ORIGINAL prompt — free within the mulligan grace window (up to 5),
    // billed to the streamer's slop account beyond it. Sure?-confirmed.
    const regenBtn = modal.querySelector('[data-verdict-regenerate]');
    sureAct(regenBtn, async () => {
      regenBtn.disabled = true;
      try {
        const res = await host.api(`/slop/api/slop/regenerate/${encodeURIComponent(name)}`, { method: 'POST', body: {} });
        if (res.ok) {
          if (previewRestartTimer) { clearTimeout(previewRestartTimer); previewRestartTimer = null; }
          previewMount?.stop(); previewMount = null;
          previewReplayFn = null;
          backdrop.remove();
          await host.reload();
        } else {
          host.toast('Regenerate failed: ' + (res.error || 'unknown'), true);
          regenBtn.disabled = false;
        }
      } catch (e) { host.toast('Regenerate failed: ' + e.message, true); regenBtn.disabled = false; }
    });

    // The mulligan countdown (the 2026-12-09 ruling): ABOVE the preview,
    // right-aligned, "Free Regeneration Available for MM:SS" — displayed at
    // 2/3 of the REAL grace window (the advertised deadline deliberately
    // under-promises).
    const cdEl = modal.querySelector('[data-mulligan-countdown]');
    if (cdEl) {
      let remaining = Math.floor((Number(cdEl.dataset.graceRemaining) || 0) * 2 / 3 / 1000);
      const tick = setInterval(() => {
        remaining -= 1;
        if (remaining <= 0 || !cdEl.isConnected) { clearInterval(tick); cdEl.remove(); return; }
        cdEl.textContent = `Free Regeneration Available for ${fmtMMS(remaining)}`;
      }, 1000);
      cdEl.textContent = `Free Regeneration Available for ${fmtMMS(remaining)}`;
    }

    // The title's pencil edit (the 2026-12-08 ruling): inline rename, saved
    // through the title patch route.
    const titleSpan = modal.querySelector('[data-title]');
    modal.querySelector('[data-pencil]')?.addEventListener('click', () => {
      const input = document.createElement('input');
      input.className = 'set-input';
      input.value = titleSpan.textContent;
      input.spellcheck = false;
      titleSpan.replaceWith(input);
      input.focus();
      input.select();
      const commit = async () => {
        const v = input.value.trim();
        if (v && v !== title) {
          try {
            await host.api(`/slop/api/slop/title/${encodeURIComponent(name)}`, { method: 'POST', body: { title: v } });
            title = v;
          } catch (e) { host.toast('Rename failed: ' + e.message, true); }
        }
        input.replaceWith(titleSpan);
        titleSpan.textContent = title;
      };
      input.addEventListener('keydown', (e) => {
        if (e.key === 'Enter') commit();
        if (e.key === 'Escape') { input.replaceWith(titleSpan); titleSpan.textContent = title; }
      });
      input.addEventListener('blur', commit);
    });

    // The trigger test: each declared trigger row gains a ▶ that remounts
    // the preview with a synthetic event of that type (the design's
    // trigger simulator — the reviewer watches each reaction).
    function testTrigger(t) {
      // The trigger test PLAYS THE SLOP FROM THE BEGINNING with this
      // trigger's event — exactly what a live dispatch does (the event
      // STARTS the play: onTrigger fires at boot with the event's inputs).
      // The reviewer verifies "what happens at this event" end-to-end.
      // (The earlier flash was the synchronous restart recursion — fixed;
      // the remount itself is safe. The sandbox's live sendTrigger stays
      // part of the runtime contract for interactive slops, and the chat
      // test line forwards live.)
      bootPreview(syntheticEventFor(t));
    }

    const saveHint = document.createElement('div');
    saveHint.className = 'spt-save-hint';
    saveHint.textContent = 'Redemption triggers need a reward name — fill it in or remove them.';
    modal.querySelector('.spt-btnrow').before(saveHint);
    const hint = modal.querySelector('.spt-save-hint');

    // persist(): the triggers/cooldown write-through WITHOUT closing. The
    // 2026-12-08 ruling: Save saves and STAYS (the button then flips to
    // Close, in sync with the database); Close only ever closes.
    const persist = async () => {
      // a redemption trigger without a reward name can't fire — block the save
      const unnamed = list.filter((t) => t.type === 'redemption' && t.enabled && !t.reward);
      if (unnamed.length) {
        hint.classList.add('show');
        for (const row of listBox.querySelectorAll('.spt-row[data-id]')) {
          const t = list.find((x) => x.id === row.dataset.id);
          const input = row.querySelector('[data-reward]');
          if (t && input) input.classList.toggle('err', !t.reward);
        }
        return false; // stay open, stay dirty
      }
      if (loaded) {
        try {
          // The unified-trigger save: the channel binding is the live list.
          const who2 = await (typeof SLOP !== 'undefined' && SLOP.me ? SLOP.me() : Promise.resolve(null));
          const myChannel2 = (who2 && who2.name) || host.snapshot()?.config?.channel || null;
          if (myChannel2) {
            await host.api(`/slop/api/slop/bindings/${encodeURIComponent(name)}`, { method: 'PUT', body: {
              triggers: list.filter((t) => t.type !== 'playslop'),
              cooldownSeconds: cooldownOn ? Math.max(0, cooldownSeconds ?? 60) : 0,
              enabled: channelEnabled !== false,
            } });
          }
          // The RECORD's saved list is the owner's write alone (2026-12-11,
          // the share-page embed): a visitor's Save persists their own
          // binding — above — and never the record's list.
          if (owned) {
            const payload = { triggers: list.filter((t) => t.type !== 'playslop'), slopCommand: playslopOn, cooldownSeconds: cooldownOn ? Math.max(0, cooldownSeconds ?? 60) : 0 };
            const res = await host.api(`/slop/api/slop/triggers/${encodeURIComponent(name)}`, { body: payload });
            // a freshly minted (or retired) http key rides the response —
            // refresh the pane's key editor in place
            if (res && res.triggerKey !== undefined) {
              slopTriggerKey = res.triggerKey || null;
              const keyInput = modal.querySelector('[data-http-key]');
              if (keyInput) keyInput.value = slopTriggerKey || '';
            }
          }
        } catch (e) {
          if (e.status === 401 && typeof host.onUnauthorized === 'function') { host.onUnauthorized(); return false; }
          host.toast('Save failed: ' + e.message, true);
          return false; // stay open, stay dirty
        }
      }
      return true;
    };

    const closePane = async () => {
      backdrop.remove();
      if (previewRestartTimer) { clearTimeout(previewRestartTimer); previewRestartTimer = null; }
      previewReplayFn = null; // this modal's ↻ is gone with it
      previewMount?.stop(); // the preview loop dies with the modal
      previewMount = null;
      host.reload();
    };

    backdrop.addEventListener('click', (e) => {
      if (e.target === backdrop) return closePane();
      const b = e.target.closest('[data-x]');
      if (!b) return;
      if (b.dataset.x === 'save') {
        // the state-aware primary (the ruling): Save when dirty — it
        // persists and STAYS OPEN, flipping the button back to Close;
        // Close when clean — it just closes.
        if (dirty) {
          (async () => {
            if (await persist()) {
              dirty = false;
              saveBtn.textContent = 'Close';
              saveBtn.classList.remove('dirty-btn');
              // The binding changed: the grid's views (On My Stream, the
              // bound pill) read it — refresh through the host (2026-12-11:
              // the reported "saving a trigger doesn't show up" was exactly
              // this missing reload).
              host.reload?.();
            }
          })();
          return;
        }
        closePane();
        return;
      }
      if (b.dataset.x === 'cancel') {
        // unsaved changes: the confirmation standard — the first click asks
        // "sure?", the second discards; a clean pane cancels immediately
        if (b.dataset.asking === '1') { window.slopSureReset(b); closePane(); return; }
        if (dirty) { window.slopSure(b, 2000); return; }
        closePane();
        return;
      }
      closePane(); // the close ✕
    });
  }

  function open(name) { return openSlopSettings(name); }

  
// ---- the pane CSS (injected once; the host's :root vars win where defined) ----
(function () {
  if (document.getElementById('slop-pane-style')) return;
  var st = document.createElement('style');
  st.id = 'slop-pane-style';
  st.textContent = ":where(:root) {\n  --line: #2a3570; --muted: #8a93c8; --panel: #141a45; --panel-2: #0a0f2c;\n  --pink: #ff0099; --pink-soft: #ff7ac2; --warn: #ffd166;\n}\n/* The backdrop chrome rides the injection too (2026-12-11): hosts that\n   never load the dashboard stylesheet (the share page) still get the\n   fixed, dimmed, centering backdrop — identical values to the shared\n   sheet's, so pages that have both see no change. */\n.confirm-backdrop {\n   position: fixed; inset: 0; z-index: 50;\n   background: rgba(4, 7, 22, .7);\n   display: grid; place-items: center;\n}\n/* The NEVER-SCROLL pane (the 2026-12-11 ruling): the modal is a fixed\n   flex column pinned to the viewport — the header rows and the columns\n   skeleton hold their places, and the ONLY scroll anywhere is the\n   triggers list. */\n.slop-modal {\n      width: min(80vw, 1180px); max-height: calc(100vh - 3rem);\n    background: linear-gradient(180deg, var(--panel) 0%, var(--panel-2) 100%);\n    border: 1px solid var(--line); border-radius: 14px;\n    padding: 1.1rem 1.2rem;\n    box-shadow: 0 24px 60px rgba(0, 0, 0, .5);\n    display: flex; flex-direction: column; overflow: hidden;\n}\n.spt-head {\n   display: grid; grid-template-columns: 1fr auto; gap: .8rem; align-items: center; margin-bottom: .4rem;\n}\n.spt-topbtns {\n   display: flex; justify-content: space-between; align-items: center; gap: .6rem; margin-bottom: .8rem;\n}\n.spt-topbtns .spt-tb-left {\n   display: inline-flex; gap: .35rem; align-items: center; flex: none;\n}\n.spt-head h4 {\n   margin: 0; font-size: 1.02rem; display: flex; align-items: center; gap: .5rem; min-width: 0;\n}\n.spt-head h4 .ttl {\n   overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0;\n}\n.spt-head h4 .pencil {\n   border: 0; background: transparent; color: var(--muted); cursor: pointer; font-size: .85rem; padding: .15rem .4rem; border-radius: 6px; flex: none;\n}\n.spt-head h4 .pencil:hover {\n   color: #fff; background: rgba(255,255,255,.08);\n}\n.spt-head .x:hover {\n   color: #fff; background: rgba(255,255,255,.08);\n}\n.spt-head-actions {\n   display: inline-flex; gap: .3rem; align-items: center; flex: none;\n}\n.spt-topbtns .spt-hdr-verdict {\n   padding: .18rem .55rem; font-size: .8rem; flex: none; line-height: 1.2;\n}\n/* (The share dialog's CSS retires with the 2026-12-11 copy ruling — one\n   click copies the link; no dialog anywhere.) */\n.spt-head-actions .reactions-btn {\n   display: inline-flex; align-items: center; gap: .1rem;\n   border: 1px solid var(--line); border-radius: 999px;\n   padding: .12rem .3rem; font-size: .82rem; color: #fff;\n   background: rgba(10, 15, 44, .5);\n}\n.spt-head-actions .bm-slot, .spt-head-actions [data-bookmark] {\n   border: 0; background: transparent; color: var(--muted); cursor: pointer;\n   font-size: .95rem; padding: .2rem .45rem; border-radius: 6px;\n}\n.spt-head-actions [data-bookmark]:hover { color: #fff; }\n.spt-head-actions [data-bookmark].on { color: var(--pink); }\n.spt-head h4 input.set-input {\n   max-width: 420px;\n}\n.spt-head .x {\n   border: 0; background: transparent; color: var(--muted); font-size: 1.1rem; cursor: pointer; padding: .2rem .5rem; border-radius: 8px;\n}\n.spt-head .x:hover {\n   color: #fff; background: rgba(255,255,255,.08);\n}\n.slop-modal .btn:disabled {\n   opacity: .4; cursor: default;\n}\n.slop-modal .btn.dirty-btn {\n   background: rgba(255, 0, 153, .22); border-color: var(--pink); color: #fff;\n}\n.spt-verdicts {\n   display: flex; gap: .5rem; align-items: center; margin-bottom: .8rem;\n}\n.spt-verdicts .btn {\n   padding: .35rem 1rem;\n}\n.spt-verdicts .btn:disabled {\n   opacity: .4; cursor: default;\n}\n.spt-verdicts .btn.danger {\n   border-color: #ff5c7a; color: #ff5c7a;\n}\n.spt-cols {\n   display: grid; grid-template-columns: 2fr 1fr; gap: 1.1rem; align-items: stretch;\n   flex: 1 1 auto; min-height: 0; overflow: hidden;\n}\n/* The VERTICAL layout (2026-12-11): below 900px the pane becomes a\n   near-fullscreen sheet — the columns stack, the rows that cannot fit\n   one line WRAP (the verdicts, the heart/bookmark/share cluster, the\n   triggers header), the info boxes collapse to one column, and the\n   MODAL scrolls as the single scroller (nested scrolls are worse\n   than one on a phone). */\n@media (max-width: 900px) {\n.slop-modal {\n   width: calc(100vw - .8rem); max-height: calc(100dvh - .8rem);\n   padding: .8rem .7rem; overflow-y: auto;\n}\n.spt-topbtns { flex-wrap: wrap; row-gap: .4rem; }\n.spt-topbtns .spt-tb-left { flex-wrap: wrap; }\n.spt-head-actions { flex-wrap: wrap; }\n.spt-cols { grid-template-columns: 1fr; overflow-y: visible; }\n.spt-right-head { flex-wrap: wrap; row-gap: .4rem; }\n.spt-right-ctl { flex-wrap: wrap; }\n.spt-info { grid-template-columns: 1fr; }\n}}\n.spt-left, .spt-right {\n   min-width: 0;\n}\n/* The left column (2026-12-11, amended the same day): the stage is the\n   flex-shrinking item — a short viewport scales the player down first —\n   and the column then scrolls ONLY IF it would clip (overflow-y: auto:\n   no scrollbar while it fits). The triggers list stays the pane's own\n   scroll; the modal itself still never scrolls. */\n.spt-left {\n   display: flex; flex-direction: column; min-height: 0; overflow-y: auto;\n   scrollbar-width: thin; scrollbar-color: var(--line) transparent;\n}\n.spt-right {\n   border: 1px solid var(--line); border-radius: 12px; padding: .8rem .9rem; background: rgba(10, 15, 44, .35); display: flex; flex-direction: column; min-height: 0;\n}\n.spt-right .spt-list {\n   flex: 1 1 auto; min-height: 0;\n}\n.spt-stage {\n      position: relative; aspect-ratio: 16 / 9; border-radius: 12px; overflow: hidden;\n    border: 1px solid var(--line); display: grid; place-items: center;\n    flex: 0 1 auto; min-height: 110px; max-height: 44vh;\n    background:\n      repeating-linear-gradient(0deg, rgba(255,255,255,.02) 0 2px, transparent 2px 4px),\n      radial-gradient(500px 260px at 65% 20%, #1a2150 0%, transparent 60%),\n      linear-gradient(160deg, #131a45 0%, #0a0f2c 70%);\n}\n.spt-stage .scene-title {\n   font-weight: 800; letter-spacing: .18em; color: #3a4685; text-transform: uppercase; font-size: .82rem;\n}\n.spt-stage .play {\n      position: absolute; inset: 0; display: grid; place-items: center;\n    background: rgba(4, 7, 22, .3); border: 0; cursor: pointer;\n}\n.spt-stage .play span {\n      width: 62px; height: 62px; border-radius: 50%;\n    background: rgba(255, 0, 153, .85); display: grid; place-items: center;\n    font-size: 1.5rem; color: #fff;\n}\n.spt-stage .play:hover span {\n   background: var(--pink);\n}\n.spt-stage iframe {\n   position: absolute; inset: 0; width: 100%; height: 100%; border: 0;\n}\n.spt-row .tst {\n   border: 0; background: transparent; color: var(--muted); cursor: pointer; padding: .1rem .4rem; border-radius: 6px; font-size: .8rem; flex: none;\n}\n.spt-row .tst:hover {\n   color: #fff; background: rgba(255,255,255,.08);\n}\n.spt-list {\n   display: flex; flex-direction: column; gap: .4rem; margin: .6rem 0 .5rem;\n   flex: 1 1 auto; min-height: 0; overflow-y: auto; scrollbar-width: thin; scrollbar-color: var(--line) transparent; padding-right: .2rem;\n}\n.spt-list::-webkit-scrollbar {\n   width: 8px;\n}\n.spt-list::-webkit-scrollbar-track {\n   background: transparent;\n}\n.spt-list::-webkit-scrollbar-thumb {\n   background: var(--line); border-radius: 4px;\n}\n.spt-row {\n      display: flex; flex-direction: column; gap: .3rem;\n    border: 1px solid var(--line); border-radius: 10px; padding: .5rem .7rem;\n    background: rgba(10, 15, 44, .5);\n}\n.spt-row.off {\n   opacity: .45;\n}\n.spt-row.matched {\n   border-color: var(--pink); box-shadow: 0 0 0 1px var(--pink);\n}\n.spt-row .spt-line1 {\n   display: flex; align-items: center; gap: .5rem; cursor: pointer; user-select: none;\n}\n.spt-row .spt-line1 .chev {\n   color: var(--muted); font-size: .7rem; transition: transform .15s; flex: none;\n}\n.spt-row.open .spt-line1 .chev {\n   transform: rotate(90deg);\n}\n.spt-row .spt-line1 b {\n   flex: 1; min-width: 0; font-size: .88rem; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;\n}\n.spt-row .spt-line2 {\n   display: flex; align-items: center; gap: .7rem; padding-left: 1.1rem;\n}\n.spt-row .spt-line2 .det {\n   flex: 1; min-width: 0;\n}\n.spt-row .spt-line2 .det span {\n   color: var(--muted); font-size: .76rem;\n}\n.spt-row .spt-line2 .det span.warn {\n   color: var(--warn);\n}\n.spt-row .rm {\n   border: 0; background: transparent; color: var(--muted); cursor: pointer; font-size: .95rem; padding: .15rem .45rem; border-radius: 6px; flex: none;\n}\n.spt-row .rm:hover {\n   color: #ff5c7a; background: rgba(255, 59, 92, .12);\n}\n.spt-add {\n   display: flex; gap: .5rem; margin-top: auto; padding-top: .6rem;\n}\n.spt-add select {\n   flex: 1;\n}\n.spt-add button[data-add] {\n   flex: none; min-width: 2.4rem; font-size: 1.05rem; font-weight: 700;\n   align-self: stretch; display: grid; place-items: center;\n}\n.spt-test input {\n   width: 100%;\n}\n.spt-test .lbl {\n   color: var(--muted); font-size: .78rem; margin-bottom: .3rem;\n}\n.spt-test {\n   margin: .8rem 0 .4rem;\n}\n.spt-right-head {\n   display: flex; align-items: center; justify-content: space-between; gap: .6rem; margin-top: .2rem;\n}\n.spt-right-head .trig-label {\n   font-size: .95rem; font-weight: 700; color: #fff; white-space: nowrap;\n}\n.spt-right-ctl {\n   display: inline-flex; align-items: center; gap: .7rem; flex: none;\n}\n.spt-right-head label.spt-kv {\n   display: inline-flex; align-items: center; gap: .4rem; color: var(--muted); font-size: .78rem; white-space: nowrap;\n}\n.spt-right-head label.spt-cd {\n   display: inline-flex; align-items: center; gap: .5rem; color: var(--muted); font-size: .76rem; white-space: nowrap;\n}\n.spt-right-head label.spt-cd input {\n   width: 56px;\n}\n.spt-right-head label.spt-cd input:disabled {\n   opacity: .4;\n}\n/* The ONE slider spec (2026-12-11) — identical to slopbot-ui.css so\n   every surface renders the same toggle; this scoped copy exists\n   because the deck and the share page never load that stylesheet. */\n.slop-modal .toggle {\n   position: relative; width: 30px; height: 17px; border-radius: 999px;\n   border: 1px solid var(--line); background: rgba(255,255,255,.08);\n   cursor: pointer; padding: 0; transition: background .15s, border-color .15s;\n}\n.slop-modal .toggle::after {\n   content: ''; position: absolute; width: 13px; height: 13px; border-radius: 50%;\n   top: 1px; left: 1px; background: var(--muted); transition: left .15s, background .15s;\n}\n.slop-modal .toggle.on { border-color: var(--pink); background: rgba(255, 0, 153, .18); }\n.slop-modal .toggle.on::after { left: 15px; background: var(--pink); }\n/* The row + input chrome rides the injection too (2026-12-11): the\n   NSFW/Public rows and the test/cooldown inputs leaned on the inline\n   styles of the dashboard page — hosts without them (the share page)\n   rendered run-together labels and a browser-white test box. Same\n   values as that sheet, scoped to the modal. */\n.slop-modal .set-row {\n   display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 1rem;\n}\n.slop-modal .set-row .lab b {\n   display: block; font-size: .95rem;\n}\n.slop-modal .set-row .lab span {\n   color: var(--muted); font-size: .82rem;\n}\n.slop-modal .set-ctl {\n   display: flex; align-items: center; gap: .7rem; min-height: 38px; justify-content: flex-end;\n}\n.slop-modal select.set-input, .slop-modal input.set-input {\n   border-radius: 8px; border: 1px solid var(--line);\n   background: #0a0f2c; color: #fff; padding: .45rem .7rem; font: inherit;\n   height: 38px;\n}\n.spt-info {\n   margin-top: .6rem; color: var(--muted); font-size: .78rem; line-height: 1.5; display: grid; grid-template-columns: minmax(160px, auto) 1fr; gap: .6rem;\n}\n.spt-info b {\n   color: #fff; font-size: .78rem;\n}\n.spt-info .row-info {\n   display: flex; gap: .4rem; align-items: baseline;\n}\n.spt-info .row-info .k {\n   min-width: 78px; color: var(--muted);\n}\n.spt-info-box {\n   border: 1px solid var(--line); border-radius: 10px; padding: .55rem .75rem; background: rgba(10, 15, 44, .35); min-width: 0;\n}\n.spt-info-box .prompt-text {\n   color: #fff; white-space: pre-wrap; word-break: break-word; max-height: 108px; overflow-y: auto; scrollbar-width: thin; scrollbar-color: var(--line) transparent; margin-top: .25rem;\n}\n.mulligan-topline {\n      display: flex; justify-content: flex-end;\n    color: var(--pink-soft, #ff7ac2); font-weight: 600; font-size: .82rem;\n    margin-bottom: .4rem; font-variant-numeric: tabular-nums;\n}\n\n.slop-modal .btns {\n   display: flex; justify-content: flex-end; gap: .6rem; margin-top: 1rem;\n}\n.slop-modal .react-menu .react-btn.on {\n   border-color: var(--pink); color: #fff; background: rgba(255, 0, 153, .14);\n}\n.spt-btnrow {\n   display: flex; justify-content: flex-end; gap: .6rem; margin-top: .9rem;\n}\n.spt-check {\n   width: 18px; height: 18px; accent-color: var(--pink); cursor: pointer;\n}\n.spt-enabled {\n   margin: .8rem 0 .5rem;\n}\n.spt-row .spt-edit {\n   display: none;\n}\n.spt-row.open .spt-edit {\n   display: flex; flex-wrap: wrap; gap: .45rem; align-items: center; margin-top: .45rem; width: 100%; border-top: 1px solid var(--line); padding-top: .45rem;\n}\n.spt-row .spt-edit .key-wrap {\n   position: relative; width: 100%;\n}\n.spt-row .spt-edit .key-wrap input {\n   width: 100%; padding-right: 2.4rem;\n}\n.spt-row .spt-edit .key-wrap .key-eye {\n      position: absolute; right: .45rem; top: 50%; transform: translateY(-50%);\n    border: 0; background: transparent; color: var(--muted); cursor: pointer;\n    font-size: .95rem; padding: .2rem .3rem; border-radius: 6px;\n}\n.spt-row .spt-edit .key-wrap .key-eye:hover {\n   color: #fff; background: rgba(255,255,255,.08);\n}\n.spt-row .spt-edit .key-actions {\n   display: flex; justify-content: flex-end; gap: .4rem; width: 100%;\n}\n.spt-row .spt-edit select {\n   width: auto; min-width: 118px;\n}\n.spt-row .spt-edit input[data-patterns] {\n   flex: 1; min-width: 160px;\n}\n.spt-row .spt-edit .spt-kv {\n   display: inline-flex; align-items: center; gap: .45rem; color: var(--muted); font-size: .8rem;\n}\n.spt-row .spt-edit .spt-tier {\n      display: inline-flex; align-items: center; gap: .35rem;\n    color: var(--muted); font-size: .8rem; font-weight: 600;\n    border: 1px solid var(--line); border-radius: 999px; padding: .25rem .7rem;\n    background: transparent; cursor: pointer; font-family: inherit;\n}\n.spt-row .spt-edit .spt-tier:hover {\n   color: #fff;\n}\n.spt-row .spt-edit .spt-tier.on {\n   border-color: var(--pink); color: #fff; background: rgba(255, 0, 153, .14);\n}\n.spt-list.disabled-list {\n   opacity: .5;\n}\n.spt-row .det span.warn {\n   color: var(--warn);\n}\ninput.err {\n   border-color: #ff5c7a !important;\n}\n.spt-save-hint {\n   color: #ff5c7a; font-size: .8rem; margin-top: .6rem; display: none;\n}\n.spt-save-hint.show {\n   display: block;\n}\n/* The Public checkbox (2026-12-11): the sharing control is a CHECKBOX. */\n.slop-modal input[type=\"checkbox\"][data-vis] {\n   width: 18px; height: 18px; accent-color: var(--pink); cursor: pointer;\n}\n.slop-modal input[type=\"checkbox\"][data-vis]:disabled {\n   opacity: .4; cursor: default;\n}";
  document.head.appendChild(st);
})();

  window.SlopPane = {
    open,
    setHost(h) { host = h; },
    get host() { return host; },
    // the shared vocab/helpers (hosts pass these through their adapters)
    lineMatches,
    triggersPlaceholder: (name) => (TRIGGERS[name] || []),
    vocab: { CHAT_MODES, TRIGGER_TYPES, WHO_LABELS },
  };
})();
