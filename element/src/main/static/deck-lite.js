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
  queue = (queue || []).filter((x) => !hiddenGen.has(x.id ?? x.prompt ?? x.text));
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
      <div class="t"><b>${esc(q.text || q.prompt || '(no prompt)')}</b><span>${esc(q.status || 'queued')}</span></div>
      <span class="st">${esc(q.status || '')}</span>
      ${review}
      <div class="act"><button data-cancel="${esc(q.id ?? q.prompt ?? q.text ?? ('i' + i))}" title="cancel this build">✕</button></div>`;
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
      <div class="t"><b>${esc(p.title || short(p))}</b><span>on screen now</span></div>`;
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
  for (const type of ['registry', 'plays', 'queue', 'note', 'complete', 'cooldowns', 'presented', 'stageclear', 'stream', 'dismissed']) {
    es.addEventListener(type, (e) => {
      let data = {};
      try { data = JSON.parse(e.data); } catch (_) { /* keep {} */ }
      if (type === 'registry' && data.registered) current.registered = data.registered;
      if (type === 'plays' && data.current !== undefined) {
        current.plays = { ...current.plays, current: data.current, upcoming: data.upcoming ?? current.plays.upcoming, paused: data.paused };
      }
      if (type === 'queue' && data.queue) current.queue = data.queue;
      render(current);
    });
  }
}

document.addEventListener('click', (e) => {
  // The review chip (the 2026-12-09 ruling): open the preview pane INLINE
  // on the deck — no workshop round-trip. The modal plays the slop on a
  // loop with the verdict buttons.
  const review = e.target.closest('[data-review]');
  if (review) { openDeckReview(review.dataset.review); return; }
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

// ---------- the deck's inline preview pane (the 2026-12-09 ruling) ----------
// The deck reviews pending slops WITHOUT the workshop: a modal that plays
// the slop on a loop (the same sandbox contract as the dashboard's pane)
// with Accept / Reject / Delete verdict buttons (the Sure? standard).
let deckPreviewMount = null;
async function stopDeckPreview() {
  deckPreviewMount?.stop?.();
  deckPreviewMount = null;
}
async function openDeckReview(name) {
  await stopDeckPreview();
  // resolve the entry (title + moderation state) from the live snapshot
  const entry = (current.registered || []).find((r) => r.name === name);
  const title = entry?.title || name;
  const rejected = entry?.moderation === 'REJECTED';
  const accepted = entry?.moderation === 'APPROVED' && !entry?.pending;

  const backdrop = document.createElement('div');
  backdrop.className = 'confirm-backdrop';
  backdrop.innerHTML = `
    <div class="deck-review-modal">
      <div class="drv-head">
        <h4>${esc(title)}</h4>
        <button class="drv-x" data-drv-close title="close">✕</button>
      </div>
      <div class="spt-stage" data-drv-stage>
        <span class="drv-loading">loading…</span>
      </div>
      <div class="drv-verdicts">
        <button class="drv-btn" data-drv-accept${accepted ? ' disabled' : ''} title="approve — it can air">Accept</button>
        <button class="drv-btn ghost" data-drv-reject${rejected ? ' disabled' : ''} title="reject — glassed, re-approvable">Reject</button>
        <button class="drv-btn danger" data-drv-delete title="hide this slop — the copy is retained">Delete</button>
      </div>
    </div>`;
  document.body.appendChild(backdrop);
  const modal = backdrop.querySelector('.deck-review-modal');
  const stage = modal.querySelector('[data-drv-stage]');

  const close = async () => { await stopDeckPreview(); backdrop.remove(); tick(); };
  modal.querySelector('[data-drv-close]').addEventListener('click', close);
  backdrop.addEventListener('click', (e) => { if (e.target === backdrop) close(); });

  // the preview loop: mount the slop in the sandboxed iframe
  (async () => {
    try {
      const res = await fetch(`${BASE}/slop/bundle/${encodeURIComponent(name)}`, { credentials: 'include' });
      if (!res.ok) throw new Error(`bundle failed (${res.status})`);
      const bundle = await res.json();
      const { mountSlop } = await import('/lib/slop-sandbox.js');
      stage.innerHTML = '';
      deckPreviewMount = mountSlop(stage, bundle, {
        reportEnded: false,
        muted: true,
        stageBg: '#0d1335',
        onEnded: () => { /* the fuse/done end policy: one-shot holds, fuse loops */ },
      });
    } catch (err) {
      stage.innerHTML = `<div class="drv-loading" style="color:#ff5c7a">preview failed: ${esc(err.message)}</div>`;
    }
  })();

  // the verdicts: the two-click Sure? standard on each
  const sure = (btn, fn) => btn.addEventListener('click', (e) => {
    if (btn.disabled) return;
    const yes = e.target.closest('[data-yes]');
    const no = e.target.closest('[data-no]');
    if (btn.dataset.asking === '1') {
      if (no) { window.slopSureReset(btn); return; }
      if (yes) { window.slopSureReset(btn); fn(); return; }
    }
    window.slopSure(btn);
  });
  const acted = async (msg) => { SLOPDeckToast(msg); await close(); };
  sure(modal.querySelector('[data-drv-accept]'), async () => {
    try { await fetch(`${BASE}/slop/pending/approve/${encodeURIComponent(name)}`, { method: 'POST', credentials: 'include' }); await acted('Accepted — it can air.'); }
    catch (e) { SLOPDeckToast('Accept failed: ' + e.message, true); }
  });
  sure(modal.querySelector('[data-drv-reject]'), async () => {
    try { await fetch(`${BASE}/slop/pending/reject/${encodeURIComponent(name)}`, { method: 'POST', credentials: 'include', headers: { 'Content-Type': 'application/json' }, body: '{}' }); await acted('Rejected — glassed, re-approvable.'); }
    catch (e) { SLOPDeckToast('Reject failed: ' + e.message, true); }
  });
  sure(modal.querySelector('[data-drv-delete]'), async () => {
    try { await fetch(`${BASE}/slop/delete/${encodeURIComponent(name)}`, { method: 'POST', credentials: 'include' }); await acted('Slop Deleted'); }
    catch (e) { SLOPDeckToast('Delete failed: ' + e.message, true); }
  });
}

// a tiny deck-local toast (the deck has no SLOP host)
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

// The cancel-all button (the 2026-12-09 ruling): IMMEDIATELY cancel ALL
// playback — the confirmation standard on the click.
document.getElementById('deck-cancel-all')?.addEventListener('click', (e) => {
  const btn = e.currentTarget;
  if (btn.dataset.asking === '1') {
    window.slopSureReset(btn);
    fetch(`${BASE}/slop/plays/cancel-all`, { method: 'POST', credentials: 'include' })
      .then(() => SLOPDeckToast('All playback cancelled.'))
      .catch((err) => SLOPDeckToast('Cancel failed: ' + err.message, true));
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
  const close = () => backdrop.remove();
  backdrop.querySelector('[data-dc-close]').addEventListener('click', close);
  backdrop.querySelector('[data-dc-cancel]').addEventListener('click', close);
  backdrop.addEventListener('click', (e) => { if (e.target === backdrop) close(); });
  backdrop.querySelector('[data-dc-send]').addEventListener('click', async () => {
    const prompt = document.getElementById('dc-prompt').value.trim();
    if (!prompt) { SLOPDeckToast('Write a prompt first.', true); return; }
    const body = { text: prompt };
    const mod = document.getElementById('dc-mod').value;
    const notes = document.getElementById('dc-notes').value.trim();
    const maxS = parseInt(document.getElementById('dc-max').value, 10);
    if (mod) body.moderationLevel = mod;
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
