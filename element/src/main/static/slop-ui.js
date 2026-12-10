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

  // --- the reaction renderer (the slop-reactions design, revised & ruled 2026-12-10)
  // ONE common control everywhere — the cards' corner, the preview pane's
  // header, the share page: the main body one-taps LIKE always (the
  // designer's ruling), the chevron expands to the three-emote choice view,
  // and right-click anywhere on the control expands on desktop (never the
  // only path). Elements declare themselves declaratively:
  //   <span data-reactions="<name>" data-role="pill|button"
  //         data-like data-laugh data-love data-mine></span>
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

    // The leading emote — ties resolve Like → Laugh → Love (the design's
    // rule). It is the DISPLAY only: one tap always casts Like (the ruling).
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

    // Only one menu open at a time, document-wide; Esc and an outside click
    // close it (the design's states rule).
    let openMenu = null;
    const closeMenu = () => {
      if (!openMenu) return;
      const el = openMenu;
      el.dataset.open = '0';
      const chev = el.querySelector('.react-chev');
      if (chev) chev.setAttribute('aria-expanded', 'false');
      const menu = el.querySelector('.react-menu');
      if (menu) menu.hidden = true;
      openMenu = null;
    };
    document.addEventListener('click', (ev) => {
      if (openMenu && !openMenu.contains(ev.target)) closeMenu();
    });
    document.addEventListener('keydown', (ev) => {
      if (ev.key === 'Escape' && openMenu) closeMenu();
    });

    const toggleMenu = (el, force) => {
      const want = force !== undefined ? force : el.dataset.open !== '1';
      if (openMenu && openMenu !== el) closeMenu();
      el.dataset.open = want ? '1' : '0';
      const chev = el.querySelector('.react-chev');
      const menu = el.querySelector('.react-menu');
      if (chev) { chev.setAttribute('aria-expanded', String(want)); chev.classList.toggle('open', want); }
      if (menu) menu.hidden = !want;
      openMenu = want ? el : null;
    };

    const paint = (el) => {
      const { name, c, mine } = stateOf(el);
      const e = lead(c);
      const open = el.dataset.open === '1';
      const total = c.total;
      const menu = EMOTES.map((em) => {
        const n = c[em.key];
        const on = mine === em.key;
        // Icon + count only (the designer's ruling, 2026-12-10) — the word
        // rides the aria-label, never the visible button.
        return `<button type="button" class="btn react-btn${on ? ' on' : ''}" data-emote="${em.key}"
          aria-label="${em.label}, ${n} reaction${n === 1 ? '' : 's'}${on ? ', your reaction' : ''}"
          title="${on ? 'click to clear your ' + em.label.toLowerCase() : em.label.toLowerCase() + ' this slop'}">${em.glyph} <b>${n}</b></button>`;
      }).join('');
      el.innerHTML =
        `<span class="react-body" role="button" tabindex="0"
           aria-label="like — ${total} reaction${total === 1 ? '' : 's'}${mine ? `; yours is ${mine}` : ''}"
           title="one tap likes (👍) — open the arrow for Laugh or Love, or right-click">${e ? e.glyph : '☆'} <b>${total}</b></span>` +
        `<span class="react-chev${open ? ' open' : ''}" role="button" tabindex="0" aria-expanded="${open}"
           aria-label="choose your reaction type" title="choose your reaction type">▾</span>` +
        `<span class="react-menu" ${open ? '' : 'hidden'}>${menu}</span>`;
      el.querySelector('.react-body').addEventListener('click', () => cast(el, 'like'));
      el.querySelector('.react-chev').addEventListener('click', () => toggleMenu(el));
      el.querySelectorAll('[data-emote]').forEach((b) => {
        b.addEventListener('click', () => { cast(el, b.dataset.emote); closeMenu(); });
      });
    };

    // Every [data-reactions] element for the same slop stays in sync — the
    // card corner, the pane's header, the share page's corner.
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
      emote = mine === emote ? null : emote;   // clicking the active emote clears
      if (!emote && !mine) return;            // clearing with nothing cast is a no-op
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
        if (e.status === 429) toast('Easy there — reactions are capped at 100 a minute.', true);
        else if (e.status === 401) { if (typeof el.__onAnonymous === 'function') el.__onAnonymous(); else toast('Sign in to react.', true); }
        else toast('Could not save that reaction: ' + e.message, true);
      }
    }

    return {
      EMOTES,
      counts,
      lead,
      // The declarative markup helper: 'pill' for the cards' corner,
      // 'button' for the pane/share header cluster.
      html: (name, role, raw, mine) => {
        const c = counts(raw);
        const cls = role === 'button' ? 'reactions-btn' : 'pill reactions-pill';
        return `<span class="reactions-ctl ${cls}" data-reactions="${name}" data-role="${role}" data-like="${c.like}" data-laugh="${c.laugh}" data-love="${c.love}" data-mine="${mine || ''}" data-open="0"></span>`;
      },
      // Wire every reaction control under root (call once per render pass).
      bind: (root, opts = {}) => {
        root.querySelectorAll('[data-reactions]').forEach((el) => {
          el.__onAnonymous = opts.onAnonymous || null;
          paint(el);
          el.addEventListener('contextmenu', (ev) => { ev.preventDefault(); toggleMenu(el, true); });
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
        toast(!on ? 'Saved — assign triggers to make it play on your stream.' : 'Bookmark removed.');
        if (typeof el.__onChange === 'function') el.__onChange(!on);
      } catch (e) {
        applyToAll(el, name, on);
        if (e.status === 401) { if (typeof el.__onAnonymous === 'function') el.__onAnonymous(); else toast('Sign in to bookmark.', true); }
        else toast('Could not save the bookmark: ' + e.message, true);
      }
    }

    return {
      html: (name, on) => `<button type="button" class="bm-ico${on ? ' on' : ''}" data-bookmark="${name}" data-on="${on ? '1' : '0'}" aria-pressed="${!!on}" title="save to your list — it cannot play until you assign triggers">🔖</button>`,
      bind: (root, opts = {}) => {
        root.querySelectorAll('[data-bookmark]').forEach((el) => {
          el.__onAnonymous = opts.onAnonymous || null;
          el.addEventListener('click', () => toggle(el));
        });
      },
    };
  })();

  return { api, me, snapshot, events, toast, reactions, bookmark };
})();
