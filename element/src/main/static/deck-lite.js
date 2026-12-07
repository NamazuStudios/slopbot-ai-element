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
  el('reg-count').textContent = `· ${entries.length}`;
  if (!entries.length) { list.innerHTML = '<div class="empty">No slops yet — your chat fixes that.</div>'; return; }
  for (const e of entries) {
    const d = document.createElement('div');
    d.className = 'item';
    // The play control shows ONLY for Ready slops (the 2026-12-07 ruling:
    // not here, not in the deck, unless the slop is Ready) — pending,
    // rejected and suspended entries get none.
    const ready = !e.pending && !e.suspended && (e.moderation || 'APPROVED') !== 'REJECTED';
    d.innerHTML = `
      <div class="t"><b>${esc(e.title || short(e))}</b><span>by ${esc(e.author || 'unknown')} · ${esc(e.name)}</span></div>
      ${e.pending ? '<span class="st pill pending">pending</span>' : ''}
      ${!e.pending && e.moderation === 'REJECTED' ? '<span class="st pill rejected">rejected</span>' : ''}
      ${e.suspended ? '<span class="st pill rejected">suspended</span>' : ''}
      <div class="act">${ready ? `<button data-play="${esc(short(e))}">Play</button>` : ''}</div>`;
    list.appendChild(d);
  }
}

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
    d.innerHTML = `
      <span class="badge">${i + 1}</span>
      <div class="t"><b>${esc(q.text || q.prompt || '(no prompt)')}</b><span>${esc(q.status || 'queued')}</span></div>
      <span class="st">${esc(q.status || '')}</span>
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
  const cancel = e.target.closest('[data-cancel]');
  if (cancel) {
    const yes = e.target.closest('[data-yes]');
    const no = e.target.closest('[data-no]');
    if (yes) {
      window.slopSureReset(cancel);
      hiddenGen.add(cancel.dataset.cancel);
      render(current);
      return;
    }
    if (no || cancel.dataset.asking === '1') { window.slopSureReset(cancel); return; }
    window.slopSure(cancel);
    return;
  }
  const unqueue = e.target.closest('[data-unqueue]');
  if (unqueue) {
    const yes = e.target.closest('[data-yes]');
    const no = e.target.closest('[data-no]');
    if (yes) {
      window.slopSureReset(unqueue);
      hiddenPlay.add(unqueue.dataset.unqueue);
      render(current);
      return;
    }
    if (no || unqueue.dataset.asking === '1') { window.slopSureReset(unqueue); return; }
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

render(PLACEHOLDER);
tick();
setInterval(tick, 30000); // the SSE stream does the real-time work
