'use strict';
// slop-ui.js — the shared API client for the slopbot.gg pages. Same-origin
// credentials ride the adopted slop_session cookie automatically; the
// whoami is cached; errors surface as a branded toast.
window.SLOP = (() => {
  let mePromise = null;

  // The heart's own two-state skin, injected ONCE — this module is shared by
  // every page (the dashboard, the deck, the share page), and the share page
  // loads no stylesheet that defines it. The designer's rulings
  // (2026-12-10/11): translucent ALWAYS — never a solid fill in either
  // state; OFF = the quiet translucent base, ON (liked) = the translucent
  // pink highlight with the pink border and glyph. The background toggles
  // with the class, and nothing overrides it solid.
  (function () {
    if (document.getElementById('slop-heart-style')) return;
    var st = document.createElement('style');
    st.id = 'slop-heart-style';
    st.textContent = [
      '/* The heart (2026-12-11): its resting state IS the .btn ghost box the',
      '   other action buttons use \u2014 no separate skin, matching play/settings',
      '   exactly. Only the LIKED state differs: the translucent pink highlight,',
      '   never solid. */',
      '.heart-btn.on { border-color: var(--pink, #ff0099); color: var(--pink-soft, #ff7ac2); background: rgba(255, 0, 153, .12) !important; }',
      '.heart-btn.on:hover, .heart-btn.on:active { background: rgba(255, 0, 153, .16) !important; }',
      '.heart-btn.hdr { padding: .18rem .55rem; font-size: .8rem; line-height: 1.2; }',
    ].join('\n');
    document.head.appendChild(st);
  })();

  function toast(text, bad = false) {
    let host = document.getElementById('slop-toast-host');
    if (!host) {
      host = document.createElement('div');
      host.id = 'slop-toast-host';
      host.style.cssText = 'position:fixed; top:1rem; right:1rem; z-index:80; display:flex; flex-direction:column; gap:.5rem;';
      document.body.appendChild(host);
    }
    const t = document.createElement('div');
    t.className = 'card';
    t.style.cssText = `padding:.6rem 1rem; font-size:.85rem; max-width:340px; color:#fff;
      border-color:${bad ? '#ff5c7a' : 'var(--pink)'}; background:rgba(16,23,64,.95)`;
    t.textContent = text;
    host.appendChild(t);
    setTimeout(() => t.remove(), 4200);
  }

  async function api(path, opts = {}) {
    const res = await fetch(path, {
      method: opts.method || (opts.body ? 'POST' : 'GET'),
      headers: opts.body ? { 'Content-Type': 'application/json' } : undefined,
      body: opts.body ? JSON.stringify(opts.body) : undefined,
      credentials: 'same-origin',
    });
    if (res.status === 401 && !opts.quiet401) throw Object.assign(new Error('authentication required'), { status: 401 });
    if (!res.ok) throw Object.assign(new Error(`${res.status} on ${path}`), { status: res.status });
    return res.json();
  }

  /** The session user (cached) — null when anonymous. */
  function me() {
    if (!mePromise) {
      mePromise = fetch('/slop/api/me', { credentials: 'same-origin' })
        .then((r) => (r.ok ? r.json() : null))
        .catch(() => null);
    }
    return mePromise;
  }

  /** The live engine snapshot — registry, queues, plays, config. */
  function snapshot() { return api('/slop/api/slop'); }

  /** The live event stream (SSE). Returns the EventSource. */
  function events(onEvent) {
    const es = new EventSource('/slop/api/slop/events');
    for (const type of ['registry', 'plays', 'queue', 'note', 'complete', 'cooldowns', 'presented', 'stageclear', 'stream', 'dismissed']) {
      es.addEventListener(type, (e) => {
        let data = {};
        try { data = JSON.parse(e.data); } catch (_) { /* keep {} */ }
        onEvent(type, data);
      });
    }
    return es;
  }

  // --- the share dialog (the 2026-12-11 ruling): every share affordance --
  // --- pops the link with copy and open options, never a bare navigate. ---
  // The pane carries its own copy (it must run on the deck without this
  // module); this one serves the dashboard cards and the share page.
  const shareDialog = (url) => {
    const pop = document.createElement('div');
    pop.className = 'confirm-backdrop';
    pop.innerHTML = `<div class="slop-modal share-pop">
        <div class="share-pop-head"><b>Share link</b><button class="x" data-x="close" title="close">\u2715</button></div>
        <div class="det" style="color:var(--muted); font-size:.78rem; margin:.2rem 0 .6rem">this slop's permanent link \u2014 anyone who holds it can preview the slop and assign it to their stream</div>
        <div style="display:flex; gap:.4rem; align-items:center;">
          <a class="set-input share-link" href="${url}" target="_blank" rel="noopener" title="the share page">${url}</a>
          <button type="button" class="btn ghost" data-copy title="copy the link">Copy</button>
          <button type="button" class="btn ghost" data-open title="open the share page in a new tab">Open \u2197</button>
        </div>
      </div>`;
    document.body.appendChild(pop);
    const close = () => pop.remove();
    pop.querySelector('[data-x]').addEventListener('click', close);
    pop.addEventListener('click', (e) => { if (e.target === pop) close(); });
    pop.querySelector('[data-copy]').addEventListener('click', () => {
      navigator.clipboard?.writeText(url)
        .catch(() => toast('Copy failed \u2014 select the link text instead.', true));
    });
    pop.querySelector('[data-open]').addEventListener('click', () => { window.open(url, '_blank', 'noopener'); close(); });
    return close;
  };

  // --- the heart (the simplified reactions design, 2026-12-10): ONE
  // toggle per user per slop — the emote vocabulary, the choice menu, and
  // the per-emote counters are retired. One click hearts, a second clears.
  // Elements: <button class="heart-btn[ on]" data-heart="<name>" data-count="N">.
  const heart = (() => {
    const stateOf = (el) => ({ name: el.dataset.heart, count: Number(el.dataset.count ?? 0), mine: el.classList.contains('on') });

    const paint = (el) => {
      const { count, mine } = stateOf(el);
      el.classList.toggle('on', mine);
      el.setAttribute('aria-pressed', String(!!mine));
      el.setAttribute('aria-label', `${count} heart${count === 1 ? '' : 's'}${mine ? ' — yours' : ''}`);
      el.title = mine ? 'click to remove your heart' : 'heart this slop';
      const b = el.querySelector('b') || document.createElement('b');
      b.textContent = String(count);
      if (!b.isConnected) el.appendChild(b);
    };

    // Every [data-heart] for the same slop stays in sync — the card row, the
    // pane header, the share corner.
    function applyToAll(origin, name, state) {
      const root = origin.closest('[data-reactions-root]') || document;
      root.querySelectorAll(`[data-heart="${CSS.escape(name)}"]`).forEach((el) => {
        el.dataset.count = state.count ?? 0;
        el.classList.toggle('on', !!state.mine);
        paint(el);
      });
    }

    async function toggle(el) {
      const { name, count, mine } = stateOf(el);
      const before = { count, mine };
      const next = mine ? { count: Math.max(0, count - 1), mine: false } : { count: count + 1, mine: true };
      applyToAll(el, name, next);
      let who = null;
      try { who = await me(); } catch (_) { /* anonymous */ }
      if (!who) {
        applyToAll(el, name, before);
        if (typeof el.__onAnonymous === 'function') el.__onAnonymous();
        else toast('Sign in to heart this slop.', true);
        return;
      }
      try {
        const res = mine
          ? await api(`/slop/api/slop/${encodeURIComponent(name)}/reaction`, { method: 'DELETE' })
          : await api(`/slop/api/slop/${encodeURIComponent(name)}/reaction`, { method: 'POST' });
        const c = Number(res?.hearts?.count ?? next.count);
        applyToAll(el, name, { count: c, mine: !!res?.mine });
      } catch (e) {
        applyToAll(el, name, before);
        if (e.status === 429) toast('Easy there — hearts are capped at 100 a minute.', true);
        else if (e.status === 401) { if (typeof el.__onAnonymous === 'function') el.__onAnonymous(); else toast('Sign in to heart this slop.', true); }
        else toast('Could not save that heart: ' + e.message, true);
      }
    }

    return {
      // The declarative markup helper: 'row' for the action row (icon +
      // count in the button strip), 'hdr' for the pane header.
      html: (name, role, count, mine) => {
        // ghost (2026-12-11): the unliked heart matches play/settings — the
        // gray translucent ghost box — never the primary pink.
        const cls = role === 'hdr' ? 'btn ghost heart-btn hdr' : 'btn ghost heart-btn';
        return `<button type="button" class="${cls}${mine ? ' on' : ''}" data-heart="${name}" data-count="${Number(count ?? 0)}">❤<b>${Number(count ?? 0)}</b></button>`;
      },
      bind: (root, opts = {}) => {
        root.querySelectorAll('[data-heart]').forEach((el) => {
          el.__onAnonymous = opts.onAnonymous || null;
          paint(el);
          el.addEventListener('click', () => toggle(el));
        });
      },
    };
  })();

  // --- the bookmark toggle (the designer's ruling, 2026-12-10: the upper
  // right of every card carries a bookmark icon; the pane gets the same).
  // Elements: <button class="bm-ico" data-bookmark="<name>" data-on="1|0">.
  // It rides the public-slops binding route — one bookmark per (channel, slop).
  const bookmark = (() => {
    const applyToAll = (origin, name, on) => {
      const root = origin.closest('[data-reactions-root]') || document;
      root.querySelectorAll(`[data-bookmark="${CSS.escape(name)}"]`).forEach((el) => {
        el.dataset.on = on ? '1' : '0';
        el.classList.toggle('on', !!on);
        el.setAttribute('aria-pressed', String(!!on));
        el.setAttribute('aria-label', on ? 'remove the bookmark' : 'save this slop to your list');
        el.title = on ? 'bookmarked — click to remove' : 'save to your list — it cannot play until you assign triggers';
      });
    };

    async function toggle(el) {
      const name = el.dataset.bookmark;
      const on = el.dataset.on === '1';
      applyToAll(el, name, !on);
      let who = null;
      try { who = await me(); } catch (_) { /* anonymous */ }
      if (!who) {
        applyToAll(el, name, on);
        if (typeof el.__onAnonymous === 'function') el.__onAnonymous();
        else toast('Sign in to bookmark.', true);
        return;
      }
      try {
        await api(`/slop/api/slop/bindings/${encodeURIComponent(name)}`, { method: 'PUT', body: { bookmarked: !on } });
        if (typeof el.__onChange === 'function') el.__onChange(!on);
      } catch (e) {
        applyToAll(el, name, on);
        if (e.status === 401) { if (typeof el.__onAnonymous === 'function') el.__onAnonymous(); else toast('Sign in to bookmark.', true); }
        else toast('Could not save the bookmark: ' + e.message, true);
      }
    }

    return {
      html: (name, on) => `<button type="button" class="bm-ico${on ? ' on' : ''}" data-bookmark="${name}" data-on="${on ? '1' : '0'}" aria-pressed="${!!on}" title="${on ? 'bookmarked — click to remove' : 'save to your list'}"><svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z"/></svg></button>`,
      bind: (root, opts = {}) => {
        root.querySelectorAll('[data-bookmark]').forEach((el) => {
          el.__onAnonymous = opts.onAnonymous || null;
          el.addEventListener('click', () => toggle(el));
        });
      },
    };
  })();

  return { api, me, snapshot, events, toast, reactions: heart, heart, bookmark, share: { dialog: shareDialog } };
})();
