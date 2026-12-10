'use strict';
// slop-ui.js — the shared API client for the slopbot.gg pages. Same-origin
// credentials ride the adopted slop_session cookie automatically; the
// whoami is cached; errors surface as a branded toast.
window.SLOP = (() => {
  let mePromise = null;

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

  // --- the reaction renderer (the slop-reactions design, GREENLIT 2026-12-10)
  // One shared implementation for every surface: the card pill and the
  // three-button row render from the same counts, and cast / switch / clear
  // ride one handler. Elements declare themselves declaratively:
  //   <span class="pill reactions-pill" data-reactions="<name>" data-role="pill"
  //         data-like data-laugh data-love data-mine></span>
  //   <div class="reactions-row" data-reactions="<name>" data-role="row" ...></div>
  // and a page calls SLOP.reactions.bind(root, { onAnonymous }) per render.
  const reactions = (() => {
    const EMOTES = [
      { key: 'like', glyph: '👍', label: 'Like' },
      { key: 'laugh', glyph: '😂', label: 'Laugh' },
      { key: 'love', glyph: '❤️', label: 'Love' },
    ];

    const counts = (raw) => {
      const c = raw || {};
      const like = Number(c.like ?? 0);
      const laugh = Number(c.laugh ?? 0);
      const love = Number(c.love ?? 0);
      return { like, laugh, love, total: typeof c.total === 'number' ? c.total : like + laugh + love };
    };

    // The leading emote — ties resolve Like → Laugh → Love (the design's rule).
    const lead = (raw) => {
      const c = counts(raw);
      let best = 'like';
      if (c.laugh > c[best]) best = 'laugh';
      if (c.love > c[best]) best = 'love';
      return EMOTES.find((e) => e.key === best);
    };

    const stateOf = (el) => ({
      name: el.dataset.reactions,
      c: counts({ like: el.dataset.like, laugh: el.dataset.laugh, love: el.dataset.love }),
      mine: el.dataset.mine || null,
    });

    const paint = (el) => {
      const { c, mine } = stateOf(el);
      if (el.dataset.role === 'pill') {
        const e = c.total ? lead(c) : null;
        el.innerHTML = e ? `${e.glyph} <b>${c.total}</b>` : `☆ <b>${c.total}</b>`;
        el.classList.toggle('mine', !!mine);
        el.setAttribute('role', 'button');
        el.setAttribute('tabindex', '0');
        el.setAttribute('aria-label', `${c.total} reaction${c.total === 1 ? '' : 's'}${mine ? ` — yours is ${mine}` : ''}`);
        el.title = c.total
          ? `reactions — click to ${mine === lead(c).key ? `clear your ${mine}` : `react ${lead(c).key}`}`
          : 'react — click to be the first';
      } else {
        el.innerHTML = EMOTES.map((e) => {
          const n = c[e.key];
          const on = mine === e.key;
          return `<button type="button" class="btn react-btn${on ? ' on' : ''}" data-emote="${e.key}"
            aria-label="${e.label}, ${n} reaction${n === 1 ? '' : 's'}${on ? ', your reaction' : ''}"
            title="${on ? 'click to clear your reaction' : `${e.label.toLowerCase()} this slop`}">${e.glyph} ${e.label} <b>${n}</b></button>`;
        }).join('');
        el.querySelectorAll('[data-emote]').forEach((b) => {
          b.addEventListener('click', () => cast(el, b.dataset.emote));
        });
      }
    };

    // Every [data-reactions] element for the same slop stays in sync — the
    // card pill, the pane's row, the share page's row.
    function applyToAll(origin, name, state) {
      const root = origin.closest('[data-reactions-root]') || document;
      root.querySelectorAll(`[data-reactions="${CSS.escape(name)}"]`).forEach((el) => {
        el.dataset.like = state.like ?? 0;
        el.dataset.laugh = state.laugh ?? 0;
        el.dataset.love = state.love ?? 0;
        el.dataset.mine = state.mine || '';
        paint(el);
      });
    }

    // The one write path: PUT casts/switches, DELETE clears. The DOM updates
    // optimistically and reverts on failure (the design's states rule).
    async function cast(el, emote) {
      const { name, c, mine } = stateOf(el);
      if (el.dataset.role === 'pill') {
        // The pill casts the leading emote (or Like when empty); the active
        // leading emote toggles off.
        const l = c.total ? lead(c).key : 'like';
        emote = mine === l ? null : l;
      } else {
        emote = mine === emote ? null : emote;
      }
      if (!emote && !mine) return; // clicking clear with nothing cast is a no-op
      const before = { ...c, mine };
      const next = emote
        ? {
            like: c.like + (emote === 'like' ? 1 : 0) - (mine === 'like' ? 1 : 0),
            laugh: c.laugh + (emote === 'laugh' ? 1 : 0) - (mine === 'laugh' ? 1 : 0),
            love: c.love + (emote === 'love' ? 1 : 0) - (mine === 'love' ? 1 : 0),
            mine: emote,
          }
        : {
            like: c.like - (mine === 'like' ? 1 : 0),
            laugh: c.laugh - (mine === 'laugh' ? 1 : 0),
            love: c.love - (mine === 'love' ? 1 : 0),
            mine: null,
          };
      next.total = next.like + next.laugh + next.love;
      applyToAll(el, name, next);
      let who = null;
      try { who = await me(); } catch (_) { /* anonymous */ }
      if (!who) {
        applyToAll(el, name, before);
        if (typeof el.__onAnonymous === 'function') el.__onAnonymous();
        else toast('Sign in to react.', true);
        return;
      }
      try {
        const res = emote
          ? await api(`/slop/api/slop/${encodeURIComponent(name)}/reaction`, { method: 'PUT', body: { emote } })
          : await api(`/slop/api/slop/${encodeURIComponent(name)}/reaction`, { method: 'DELETE' });
        applyToAll(el, name, { ...counts(res.reactions), mine: res.emote ?? null });
      } catch (e) {
        applyToAll(el, name, before);
        if (e.status === 429) toast('Easy there — reactions are capped at 10 a minute.', true);
        else if (e.status === 401) { if (typeof el.__onAnonymous === 'function') el.__onAnonymous(); else toast('Sign in to react.', true); }
        else toast('Could not save that reaction: ' + e.message, true);
      }
    }

    return {
      EMOTES,
      counts,
      lead,
      // The declarative markup helper: the pill for cards, the row for panes.
      html: (name, role, raw, mine) => {
        const c = counts(raw);
        const cls = role === 'pill' ? 'pill reactions-pill' : 'reactions-row';
        return `<span class="${cls}" data-reactions="${name}" data-role="${role}" data-like="${c.like}" data-laugh="${c.laugh}" data-love="${c.love}" data-mine="${mine || ''}"></span>`;
      },
      // Wire every reaction element under root (call once per render pass).
      bind: (root, opts = {}) => {
        root.querySelectorAll('[data-reactions]').forEach((el) => {
          el.__onAnonymous = opts.onAnonymous || null;
          paint(el);
          if (el.dataset.role === 'pill') {
            el.addEventListener('click', () => cast(el, 'pill'));
            el.addEventListener('keydown', (ev) => { if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); cast(el, 'pill'); } });
          }
        });
      },
    };
  })();

  return { api, me, snapshot, events, toast, reactions };
})();
