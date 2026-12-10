'use strict';
// deck-lite.js — the deck's look-and-feel pass: registry + the two queues,
// split panes, no OBS scene switcher, no countdown timer. Live data from
// /slop/api/slop when the ELM answers; placeholder data otherwise (the
// look-and-feel evaluation runs on placeholder per the designer).

const BASE = window.location.pathname.startsWith('/slop') ? '/slop/api' : '/slop/api';

const PLACEHOLDER = {
  registered: [
    { name: 'rubbery-hotdog.js', title: 'Rubbery Hotdog', author: 'viewerdude', suspended: false },
    { name: 'cuck-chair-monsoon.js', title: 'Cuck Chair Monsoon', author: 'chatgremlin', suspended: false },
    { name: 'pixel-cat-pounce.js', title: 'Pixel Cat Pounce', author: 'lurkerno9', suspended: false },
    { name: 'spiky-pine-scam-hour.js', title: 'Spiky Pine Scam Hour', author: 'modlyperson', suspended: true },
    { name: 'tomato-tribunal.js', title: 'Tomato Tribunal', author: 'savorysailor', suspended: false },
    { name: 'got-milk-bandit.js', title: 'Got Milk Bandit', author: 'absurdsage', suspended: false },
  ],
  queue: [
    { id: 'q1', text: 'a raccoon DJ drops a beat', status: 'building' },
    { id: 'q2', text: 'the chat decides the streamer fate', status: 'pending' },
  ],
  plays: {
    current: { name: 'got-milk-bandit.js', title: 'Got Milk Bandit' },
    upcoming: [
      { name: 'pixel-cat-pounce.js', title: 'Pixel Cat Pounce' },
      { name: 'tomato-tribunal.js', title: 'Tomato Tribunal' },
    ],
    paused: false,
  },
};

const el = (id) => document.getElementById(id);
const esc = (s) => String(s ?? '').replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
const short = (e) => e.short || String(e.name || '').replace(/\.js$/, '');

function renderRegistry(entries) {
  const list = el('registry-list');
  list.innerHTML = '';
  // The search filter (the 2026-12-09 ruling): title/name match, live.
  const q = (registrySearch.value || '').trim().toLowerCase();
  let shown = entries.filter((e) => !q || (e.title || '').toLowerCase().includes(q) || (e.name || '').toLowerCase().includes(q));
  // REJECTED slops never appear in the deck registry (the 2026-12-09
  // ruling) — they're glassed in the dashboard, invisible here.
  shown = shown.filter((e) => (e.moderation || 'APPROVED') !== 'REJECTED');
  // Pending first (the 2026-12-09 ruling): quick access to review.
  shown = [...shown].sort((a, b) => (a.pending === b.pending) ? 0 : (a.pending ? -1 : 1));
  el('reg-count').textContent = `· ${shown.length}`;
  if (!shown.length) { list.innerHTML = q ? '<div class="empty">No match.</div>' : '<div class="empty">No slops yet — your chat fixes that.</div>'; return; }
  for (const e of shown) {
    const d = document.createElement('div');
    d.className = 'item';
    // The play control shows ONLY for Ready slops (the 2026-12-07 ruling:
    // not here, not in the deck, unless the slop is Ready) — pending,
    // rejected and suspended entries get none.
    const ready = !e.pending && !e.suspended && (e.moderation || 'APPROVED') !== 'REJECTED';
    d.innerHTML = `
      <div class="t"><b>${esc(e.title || short(e))}</b><span>by ${esc(e.author || 'unknown')} · cd ${e.cooldownSeconds ?? 60}s${e.slopCommand === false ? ' · !slop off' : ''}</span></div>
      <button class="gear" data-pane="${esc(e.name)}" title="preview + triggers">⚙</button>
      ${e.pending ? `<button class="rev" data-review="${esc(e.name)}" title="review in the preview pane">⚖ review</button>` : ''}
      ${!e.pending && e.moderation === 'REJECTED' ? '<span class="st pill rejected">rejected</span>' : ''}
      ${e.suspended ? '<span class="st pill rejected">suspended</span>' : ''}
      <div class="act">${ready ? `<button data-play="${esc(short(e))}">Play</button>` : ''}</div>`;
    list.appendChild(d);
  }
}

const registrySearch = document.createElement('input');
registrySearch.placeholder = 'search…';
registrySearch.className = 'reg-search';
registrySearch.addEventListener('input', () => { if (last) renderRegistry(last.registered || []); });
// inject into the DOM: beside the registry heading
{ const host = document.querySelector('#pane-registry h3'); if (host) host.appendChild(registrySearch); }

const hiddenGen = new Set();
const hiddenPlay = new Set();

function renderGeneration(queue) {
  queue = (queue || []).filter((x) => !hiddenGen.has(x.id ?? x.input ?? x.prompt ?? x.text));
  const list = el('generation-list');
  list.innerHTML = '';
  el('gen-count').textContent = `· ${queue.length}`;
  if (!queue.length) { list.innerHTML = '<div class="empty">Nothing building. Chat prompts land here.</div>'; return; }
  queue.forEach((q, i) => {
    const d = document.createElement('div');
    d.className = 'item';
    // The 2026-12-09 ruling: a COMPLETE build opens the preview pane for its
    // verdict — the deck reuses the dashboard's pane via a deep link.
    const review = (q.status === 'complete' && q.slopName)
      ? `<button class="rev" data-review="${esc(q.slopName)}" title="review in the preview pane">⚖ review</button>`
      : '';
    d.innerHTML = `
      <span class="badge">${i + 1}</span>
      <div class="t"><b>${esc(q.input || q.text || q.prompt || '(no prompt)')}</b><span>${esc(q.status || 'queued')}</span></div>
      <span class="st">${esc(q.status || '')}</span>
      ${review}
      <div class="act"><button data-cancel="${esc(q.id ?? q.input ?? q.prompt ?? ('i' + i))}" title="cancel this build">✕</button></div>`;
    list.appendChild(d);
  });
}

function renderPlayback(plays) {
  plays = plays || {};
  plays.upcoming = (plays.upcoming || []).filter((x) => !hiddenPlay.has(x.name));
  plays.current = plays.current && !hiddenPlay.has(plays.current.name) ? plays.current : null;
  const list = el('playback-list');
  list.innerHTML = '';
  const current = plays.current ? [plays.current] : [];
  const upcoming = plays.upcoming || [];
  el('play-count').textContent = `· ${current.length + upcoming.length}${plays.paused ? ' (paused)' : ''}`;
  if (!current.length && !upcoming.length) { list.innerHTML = '<div class="empty">Nothing queued to play.</div>'; return; }
  for (const p of current) {
    const d = document.createElement('div');
    d.className = 'item';
    d.style.borderColor = 'rgba(46, 230, 168, .45)';
    d.innerHTML = `
      <span class="chip"><span class="dot"></span> now</span>
      <div class="t"><b>${esc(p.title || short(p))}</b><span>on screen now</span></div>
      <div class="act"><button data-stop-current title="stop this slop now">■</button></div>`;
    list.appendChild(d);
  }
  upcoming.forEach((p, i) => {
    const d = document.createElement('div');
    d.className = 'item';
    d.innerHTML = `
      <span class="badge">${i + 1}</span>
      <div class="t"><b>${esc(p.title || short(p))}</b><span>up next${plays.paused ? ' · paused' : ''}</span></div>
      <div class="act"><button data-unqueue="${esc(p.name ?? ('i' + i))}" title="remove from queue">✕</button></div>`;
    list.appendChild(d);
  });
}

function renderCounts(s) {
  el('counts').textContent = `${(s.registered || []).length} slops · ${(s.queue || []).length} building · ${(s.plays?.upcoming || []).length} queued`;
}

// The generator pod indicator (the designer's ruling): green Ready, yellow
// Standby — across the top of every page.
function renderPodPill(state) {
  const pill = document.getElementById('pod-pill');
  if (!pill) return;
  const ready = state === 'ready';
  pill.className = 'pod-pill ' + (ready ? 'ready' : 'standby');
  pill.textContent = ready ? 'Generator: Ready' : 'Generator: Standby';
}

let last = PLACEHOLDER;
function render(s) {
  last = s;
  renderPodPill(s.pod?.state);
  renderRegistry(s.registered || []);
  renderGeneration(s.queue || []);
  renderPlayback(s.plays || {});
  renderCounts(s);
}

let es = null;
let current = PLACEHOLDER;

async function tick() {
  // LIVE: the SSE event stream carries registry/plays/queue pushes; the
  // snapshot fetch only bootstraps (and re-syncs every 30s as a safety net).
  try {
    const res = await fetch(`${BASE}/slop`);
    if (!res.ok) throw new Error(res.status);
    current = await res.json();
    if (!es) connectEvents();
    render(current);
  } catch {
    current = PLACEHOLDER;
    render(current);
  }
}

function connectEvents() {
  es = new EventSource(`${BASE}/slop/events`);
  // The 'play' type (the 2026-12-09 fix): the engine broadcasts "play"
  // (singular) when a slop TAKES the stage — "plays" only fires on
  // end/queue/pause transitions, so the now-playing card never rendered
  // until a second slop queued. Both shapes carry current+upcoming.
  for (const type of ['registry', 'plays', 'play', 'queue', 'note', 'complete', 'cooldowns', 'presented', 'stageclear', 'stream', 'dismissed']) {
    es.addEventListener(type, (e) => {
      let data = {};
      try { data = JSON.parse(e.data); } catch (_) { /* keep {} */ }
      if (type === 'registry' && data.registered) current.registered = data.registered;
      if ((type === 'plays' || type === 'play') && data.current !== undefined) {
        current.plays = { ...current.plays, current: data.current, upcoming: data.upcoming ?? current.plays.upcoming, paused: type === 'plays' ? data.paused : current.plays.paused };
      }
      if (type === 'queue' && data.queue) current.queue = data.queue;
      render(current);
    });
  }
}

document.addEventListener('click', (e) => {
  // The ⚙ pane affordance (the 2026-12-09 refactor ruling): every registry row
  // opens the SHARED preview & properties pane — the same definition the
  // dashboard uses (preview loop, trigger editor, cooldown, verdicts).
  const pane = e.target.closest('[data-pane]');
  if (pane) { SlopPane.open(pane.dataset.pane); return; }
  // The review chip (the 2026-12-09 ruling): open the preview pane INLINE
  // on the deck — no workshop round-trip. The modal plays the slop on a
  // loop with the verdict buttons.
  const review = e.target.closest('[data-review]');
  if (review) { SlopPane.open(review.dataset.review); return; }
  // The slopbot confirmation standard (2026-12-08): first click → "sure?",
  // second click → the action; reverts on its own after 2s of quiet.
  const cancel = e.target.closest('[data-cancel]');
  if (cancel) {
    if (cancel.dataset.asking === '1') {
      window.slopSureReset(cancel);
      hiddenGen.add(cancel.dataset.cancel);
      render(current);
      return;
    }
    window.slopSure(cancel);
    return;
  }
  const unqueue = e.target.closest('[data-unqueue]');
  if (unqueue) {
    if (unqueue.dataset.asking === '1') {
      window.slopSureReset(unqueue);
      hiddenPlay.add(unqueue.dataset.unqueue);
      render(current);
      return;
    }
    window.slopSure(unqueue);
    return;
  }
  const b = e.target.closest('[data-play]');
  if (!b) return;
  fetch(`${BASE}/slop/play/${encodeURIComponent(b.dataset.play)}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ via: 'deck' }),
  }).catch(() => {});
});

// ---------- The deck's shared-pane host adapter (the 2026-12-09 refactor) ----------
// The deck wires the SAME pane the dashboard uses to its own data host:
// the live snapshot (tick's current), the deck-local toast, and the
// registry entries mapped into the pane's entry shape.
function deckCurrentSlops() {
  const reg = (current.registered || []);
  const same = (a, b) => String(a ?? '').toLowerCase() === String(b ?? '').toLowerCase();
  return reg.map((e) => ({
    name: e.name,
    title: e.title || e.name,
    by: e.author || 'unknown',
    state: e.pending ? 'Pending Approval' : (e.moderation === 'REJECTED' ? 'Rejected' : 'Ready'),
    stateKind: e.pending ? 'pending' : (e.moderation === 'REJECTED' ? 'rejected' : (e.suspended ? 'suspended' : 'ready')),
    rejected: e.moderation === 'REJECTED',
    plays: e.playCount ?? 0,
    enabled: !e.suspended,
    nsfw: Boolean(e.nsfw),
    short: e.short || e.name,
    suspended: Boolean(e.suspended),
    cooldownSeconds: e.cooldownSeconds ?? 60,
    buildSeconds: e.buildSeconds ?? null,
  }));
}
SlopPane.setHost({
  api: async (path, opts) => {
    const res = await fetch(path, { ...opts, credentials: 'include' });
    if (!res.ok) throw Object.assign(new Error(`${res.status} on ${path}`), { status: res.status });
    return res.json();
  },
  toast: (text, bad) => SLOPDeckToast(text, bad),
  snapshot: () => current,
  me: () => null,
  currentSlops: deckCurrentSlops,
  reload: async () => { await tick(); },
  escapeHtml: esc,
  lineMatches: SlopPane.lineMatches,
  triggersPlaceholder: SlopPane.triggersPlaceholder,
});

// ---------- the deck's inline preview modal (RETIRED by the refactor:
// the review chip now opens the shared pane) ----------
function SLOPDeckToast(text, bad = false) {
  let host = document.getElementById('drv-toast-host');
  if (!host) {
    host = document.createElement('div');
    host.id = 'drv-toast-host';
    host.style.cssText = 'position:fixed; top:1rem; right:1rem; z-index:80; display:flex; flex-direction:column; gap:.5rem;';
    document.body.appendChild(host);
  }
  const t = document.createElement('div');
  t.className = 'card';
  t.style.cssText = `padding:.6rem 1rem; font-size:.85rem; max-width:340px; color:#fff;
    border-color:${bad ? '#ff5c7a' : 'var(--pink, #ff0099)'}; background:rgba(16,23,64,.95)`;
  t.textContent = text;
  host.appendChild(t);
  setTimeout(() => t.remove(), 4200);
}

// The ■ Stop button (the 2026-12-09 ruling: a simple Stop button
// represented by a square — the old "✕ cancel all" label is gone):
// IMMEDIATELY stop ALL playback — the current leaves the stage and the
// queue drains — the confirmation standard on the click.
document.getElementById('deck-cancel-all')?.addEventListener('click', (e) => {
  const btn = e.currentTarget;
  if (btn.dataset.asking === '1') {
    window.slopSureReset(btn);
    fetch(`${BASE}/slop/plays/cancel-all`, { method: 'POST', credentials: 'include' })
      .then(async () => { SLOPDeckToast('All playback stopped.'); await tick(); })
      .catch((err) => SLOPDeckToast('Stop failed: ' + err.message, true));
    return;
  }
  window.slopSure(btn);
});

// The now-playing card's own ■: stop ONLY the current slop — the queue
// behind it is untouched and the next play takes the stage.
document.getElementById('playback-list')?.addEventListener('click', (e) => {
  if (!e.target.closest('[data-stop-current]')) return;
  const btn = e.target.closest('[data-stop-current]');
  if (btn.dataset.asking === '1') {
    window.slopSureReset(btn);
    fetch(`${BASE}/slop/plays/stop`, { method: 'POST', credentials: 'include' })
      .then(async () => { SLOPDeckToast('Stopped.'); await tick(); })
      .catch((err) => SLOPDeckToast('Stop failed: ' + err.message, true));
    return;
  }
  window.slopSure(btn);
});

// ---------- The deck's Create Slop modal (the 2026-12-09 ruling) ----------
// The workshop's authoring surface, deck-local: the prompt + the same
// per-build override inputs, submitted through the same generate route.
document.getElementById('deck-create-btn')?.addEventListener('click', () => {
  const backdrop = document.createElement('div');
  backdrop.className = 'confirm-backdrop';
  backdrop.innerHTML = `
    <div class="deck-create-modal">
      <div class="drv-head">
        <h4>Create Slop</h4>
        <button class="drv-x" data-dc-close title="close">✕</button>
      </div>
      <label class="f">Prompt</label>
      <textarea class="dset" id="dc-prompt" placeholder="e.g. a raccoon DJ drops a beat when someone follows"></textarea>
      <label class="f">Model</label>
      <select class="dset" id="dc-model"></select>
      <label class="f">Moderation tier</label>
      <select class="dset" id="dc-mod">
        <option value="">— inherit from settings —</option>
        <option value="kid">Kid Friendly</option>
        <option value="teen">Teen</option>
        <option value="adult">Adult</option>
        <option value="anything">Anything Goes</option>
      </select>
      <label class="f">Agent notes (optional)</label>
      <textarea class="dset" id="dc-notes" placeholder="e.g. lean into late-night chat in-jokes"></textarea>
      <label class="f">Max seconds</label>
      <input class="dset" id="dc-max" type="text" inputmode="numeric" placeholder="60">
      <div style="display:flex; justify-content:flex-end; gap:.5rem; margin-top:.4rem;">
        <button class="drv-btn ghost" data-dc-cancel>Cancel</button>
        <button class="drv-btn" data-dc-send>Send to build</button>
      </div>
    </div>`;
  document.body.appendChild(backdrop);
  // The model select (the 2026-12-09 ruling: the quick create lets the deck
  // pick a model): the approved catalog from the live config — the same
  // vocabulary the workshop uses, provider-qualified, with an inherit option.
  {
    const sel = document.getElementById('dc-model');
    const c = (current && current.config) || {};
    const MODEL_DEFAULTS = ["prism", "prism-flash", "prism-core", "qwen3.8-flash", "qwen3.6-plus", "qwen3.5-plus", "deepseek-v4.1-flash", "deepseek-v4.1-flash-1017"];
    const approved = (c.approvedModels ?? []).filter(Boolean);
    const qualified = approved.length ? approved : MODEL_DEFAULTS.map((m) => `hyper/${m}`);
    sel.innerHTML = `<option value="">— inherit from settings —</option>` + qualified.map((m) => {
      const slash = m.indexOf('/');
      const label = slash > 0 ? `${m.slice(0, slash)} / ${m.slice(slash + 1)}` : m;
      return `<option value="${esc(m)}">${esc(label)}</option>`;
    }).join('');
  }
  const close = () => backdrop.remove();
  backdrop.querySelector('[data-dc-close]').addEventListener('click', close);
  backdrop.querySelector('[data-dc-cancel]').addEventListener('click', close);
  backdrop.addEventListener('click', (e) => { if (e.target === backdrop) close(); });
  backdrop.querySelector('[data-dc-send]').addEventListener('click', async () => {
    const prompt = document.getElementById('dc-prompt').value.trim();
    if (!prompt) { SLOPDeckToast('Write a prompt first.', true); return; }
    const body = { text: prompt };
    const mod = document.getElementById('dc-mod').value;
    const model = document.getElementById('dc-model').value;
    const notes = document.getElementById('dc-notes').value.trim();
    const maxS = parseInt(document.getElementById('dc-max').value, 10);
    if (mod) body.moderationLevel = mod;
    if (model) body.model = model;
    if (notes) body.agentNotes = notes;
    if (maxS > 0) body.maxSeconds = maxS;
    try {
      const res = await fetch(`${BASE}/slop/generate`, {
        method: 'POST', credentials: 'include',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
      });
      if (!res.ok) throw new Error((await res.json()).error || `${res.status}`);
      SLOPDeckToast('Build queued.');
      close();
      tick();
    } catch (e) { SLOPDeckToast('The build was rejected: ' + e.message, true); }
  });
});

render(PLACEHOLDER);
tick();
setInterval(tick, 30000); // the SSE stream does the real-time work
