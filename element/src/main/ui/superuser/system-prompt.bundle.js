(function(React) {
  "use strict";
  function authHeaders() {
    const token = window.__elementsApiClient?.getSessionToken?.() ?? null;
    const headers = { "Elements-SessionSecret": token ?? "" };
    if (!token) delete headers["Elements-SessionSecret"];
    return headers;
  }
  async function api(path, init) {
    const res = await fetch(path, {
      ...init,
      credentials: "include",
      headers: { ...authHeaders(), ...(init?.headers) ?? {} }
    });
    return res;
  }
  function btn(extra) {
    return `px-3 py-1.5 rounded-md text-sm font-medium transition-opacity disabled:opacity-50 ${extra}`;
  }
  function chip(extra) {
    return `px-2 py-0.5 rounded-md text-xs font-mono border text-muted-foreground hover:bg-muted cursor-pointer ${extra}`;
  }

  // The contract MACROS (the 2026-12-09 admin-panel spec): the stored prompt
  // may carry {{tokens}}; the ENGINE expands them when the contract rides the
  // build brief, so the pod's AGENTS.md reads with the real values. NO
  // {{models}} — the model rides the brief as its own field; the agent never
  // requests models.
  const MACROS = [
    { token: "{{channel}}", key: "channel", desc: "the streamer's Twitch channel — whose stream this slop airs on" },
    { token: "{{today}}", key: "today", desc: "the build date (ISO) — the agent knows when it's writing" },
    { token: "{{moderation_rules}}", key: "moderationRules", desc: "the effective moderation tier's rules + the streamer's standing custom rules, verbatim" },
    { token: "{{max_seconds}}", key: "maxSeconds", desc: "the effective slop length cap, in seconds" },
  ];

  // Load CodeMirror from the element's own static assets (same origin, no
  // CDN dependency, no chart upgrade): one-time injection, promise-resolved.
  // The SlopBot theme (/lib/cm-slopbot.css) is keyed to the panel's own CSS
  // variables, so the editor follows the panel's light/dark scheme by
  // construction — no JS theme switching.
  function loadCodeMirror() {
    if (window.CodeMirror) return Promise.resolve(true);
    return new Promise((resolve) => {
      for (const sheet of ["/lib/codemirror.min.css", "/lib/cm-slopbot.css"]) {
        const css = document.createElement("link");
        css.rel = "stylesheet";
        css.href = sheet;
        document.head.appendChild(css);
      }
      const core = document.createElement("script");
      core.src = "/lib/codemirror.min.js";
      core.onload = () => {
        const md = document.createElement("script");
        md.src = "/lib/markdown.min.js";
        md.onload = () => resolve(true);
        md.onerror = () => resolve(false);
        document.head.appendChild(md);
      };
      core.onerror = () => resolve(false);
      document.head.appendChild(core);
      // never hang the panel on a missing asset
      setTimeout(() => resolve(Boolean(window.CodeMirror)), 4000);
    });
  }

  // The slopbot confirmation standard (2026-12-08): first click morphs the
  // button to "sure?", the second fires, ~2s of quiet reverts it. The admin
  // panel implements the same contract locally (no shared script here).
  function useSure() {
    const [asking, setAsking] = React.useState(false);
    React.useEffect(() => {
      if (!asking) return;
      const t = setTimeout(() => setAsking(false), 2000);
      return () => clearTimeout(t);
    }, [asking]);
    const guard = (fn) => () => {
      if (asking) { setAsking(false); fn(); return; }
      setAsking(true);
    };
    return [asking, guard];
  }

  function SystemPromptPlugin() {
    const [builtin, setBuiltin] = React.useState("");
    const [configured, setConfigured] = React.useState(null);
    const [builtinOn, setBuiltinOn] = React.useState(true);
    const [busy, setBusy] = React.useState(false);
    const [loaded, setLoaded] = React.useState(false);
    const [note, setNote] = React.useState(null);
    const [cmReady, setCmReady] = React.useState(false);
    const [showDocs, setShowDocs] = React.useState(false);
    const [resetAsking, resetGuard] = useSure();
    const hostRef = React.useRef(null);
    const cmRef = React.useRef(null);

    async function load() {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop");
        if (!res.ok) throw new Error(`${res.status}`);
        const snap = await res.json();
        const def = snap.agentContractDefault ?? snap.agentContract ?? "";
        const conf = snap.config?.agentInstructions ?? "";
        setBuiltin(def);
        setConfigured(conf);
        setBuiltinOn(!conf);
        setLoaded(true);
        // Only LOAD the assets here — the editor is CREATED in the effect
        // below, AFTER the re-render that mounts its host div (the 2026-12-09
        // fix: an inline creation ran before the div existed and left an
        // empty ~1px box).
        const ok = await loadCodeMirror();
        setCmReady(ok);
      } catch (e) {
        setNote(`load failed: ${e.message}`);
      }
      setBusy(false);
    }

    React.useEffect(() => { load(); }, []);

    // The editor mount: runs after the cmReady render has actually attached
    // the host div. CodeMirror owns its DOM from here (React never touches
    // the div's children); Save reads cm.getValue(). viewportMargin: Infinity
    // + auto height = the panel GROWS to its content — the PAGE scrolls the
    // prompt (the sticky header pins during that scroll) instead of a fixed
    // box with its own internal scrollbar occupying the page (the 2026-12-09
    // ruling).
    React.useEffect(() => {
      if (!cmReady || !hostRef.current || cmRef.current) return;
      cmRef.current = window.CodeMirror(hostRef.current, {
        value: configured || builtin, // builtin shows the default; custom shows the override
        mode: "markdown",
        theme: "slopbot", // keyed to the panel's CSS vars — follows light/dark automatically
        lineWrapping: true,
        lineNumbers: false,
        viewportMargin: Infinity, // auto-grow: the whole document renders, the page scrolls it
        readOnly: builtinOn, // the builtin prompt is READ-ONLY (grayed) until the user opts out
        autofocus: false,
      });
      cmRef.current.setSize("100%", null); // height AUTO — content-driven
    }, [cmReady]);

    const editorValue = () => (cmRef.current ? cmRef.current.getValue() : builtin);

    const setEditor = (text, readOnly) => {
      if (cmRef.current) {
        cmRef.current.setValue(text);
        cmRef.current.setOption("readOnly", readOnly);
      }
    };

    // The toggle (the 2026-12-09 spec): ON = the builtin prompt rides,
    // displayed GRAYED and read-only; OFF = a custom contract, and the
    // NASCENT custom is a COPY of the builtin so the user edits from the
    // real thing rather than a blank page.
    const toggleBuiltin = () => {
      if (builtinOn) {
        setEditor(configured || editorValue() || builtin, false);
        setBuiltinOn(false);
      } else {
        // switching back: the builtin rides; whatever is in the editor is
        // kept (grayed) so nothing the user wrote is lost silently —
        // flipping the toggle off again restores it, editable.
        setEditor(editorValue(), true);
        setBuiltinOn(true);
      }
    };

    async function save() {
      setBusy(true); setNote(null);
      try {
        // Builtin ON stores EMPTY (the ELM default rides); custom stores
        // the editor's value verbatim — the {{macros}} stay raw here, the
        // engine expands them when the brief rides.
        const value = builtinOn ? "" : editorValue();
        const res = await api("/slop/api/slop/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ agentInstructions: value }),
        });
        if (!res.ok) throw new Error(`${res.status}`);
        setConfigured(builtinOn ? "" : editorValue());
        setNote(builtinOn
          ? "saved — the builtin (ELM-shipped) contract rides every brief"
          : "saved — the custom contract rides every brief (macros expand at serve time)");
      } catch (e) {
        setNote(`save failed: ${e.message}`);
      }
      setBusy(false);
    }

    const resetToDefault = resetGuard(async () => {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ agentInstructions: "" }),
        });
        if (!res.ok) throw new Error(`${res.status}`);
        setConfigured("");
        setBuiltinOn(true);
        setEditor(builtin, true);
        setNote("reset — the builtin (ELM-shipped) contract rides every brief");
      } catch (e) {
        setNote(`reset failed: ${e.message}`);
      }
      setBusy(false);
    });

    const insertMacro = (token) => {
      if (builtinOn) {
        // inserting into the grayed builtin makes no sense — flip to a
        // custom contract first (seeded from the copy), then insert.
        setEditor(configured || builtin, false);
        setBuiltinOn(false);
      }
      if (!cmRef.current) return;
      cmRef.current.replaceSelection(token);
      cmRef.current.focus();
    };

    if (!loaded) {
      return React.createElement("div", { className: "p-6 text-sm text-muted-foreground" }, busy ? "loading…" : "…");
    }

    const macroDocs = showDocs && React.createElement("div", { className: "rounded-lg border bg-card p-3 space-y-1.5" },
      ...MACROS.map((m) => React.createElement("div", { key: m.token, className: "text-xs text-muted-foreground" },
        React.createElement("code", { className: "font-mono text-primary" }, m.token),
        " — ", m.desc, ". Expanded by the engine when the brief rides the build; unknown tokens stay verbatim.",
      )),
      React.createElement("div", { className: "text-xs text-muted-foreground pt-1" },
        "The model catalog has no macro — the model is chosen by the config and rides the brief as its own field; the agent never requests models."),
    );

    const macroRow = React.createElement("div", { className: "flex flex-wrap items-center gap-2" },
      React.createElement("span", { className: "text-xs uppercase tracking-wide text-muted-foreground" }, "macros"),
      ...MACROS.map((m) => React.createElement("button", {
        key: m.token,
        className: chip(""),
        title: m.desc + " — the engine expands it when the brief rides",
        onClick: () => insertMacro(m.token),
      }, m.token)),
      React.createElement("button", {
        className: chip(""),
        onClick: () => setShowDocs((v) => !v),
      }, showDocs ? "hide macro docs" : "macro docs"),
      // The Save / Reset actions ride the SAME ROW as the macros, pinned
      // upper-right (the 2026-12-09 ruling) — the sticky header keeps them
      // on screen while the prompt scrolls.
      React.createElement("button", {
        className: btn("border hover:opacity-90 ml-auto"),
        onClick: resetToDefault,
        disabled: busy || (!resetAsking && builtinOn && !configured),
      }, resetAsking ? "sure?" : "Reset to default"),
      React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), onClick: save, disabled: busy }, "Save"),
    );

    // The editor grows to its content (auto-height CodeMirror) — the page
    // scrolls it under the sticky header; a modest floor keeps an empty or
    // short contract looking like a panel.
    const editor = cmReady
      ? React.createElement("div", {
          ref: hostRef,
          className: `rounded-lg border overflow-hidden ${builtinOn ? "opacity-50" : ""}`,
        })
      : React.createElement("textarea", {
          className: "min-h-[280px] w-full rounded-lg border bg-card p-3 font-mono text-xs leading-relaxed resize-y text-foreground",
          value: builtinOn ? builtin : (configured || builtin),
          onChange: (e) => setConfigured(e.target.value),
          readOnly: builtinOn,
          spellCheck: false,
        });

    // The sticky header (the 2026-12-09 ruling): the heading, the toggle,
    // and the macros row (with Save/Reset) stay pinned at the top while the
    // prompt scrolls beneath — opaque with the panel's own background so
    // nothing shows through.
    const stickyHeader = React.createElement("div", { className: "sticky top-0 z-10 bg-background pb-2 flex flex-col gap-2" },
      React.createElement("div", null,
        React.createElement("h2", { className: "text-lg font-semibold text-foreground" }, "Slop generation system prompt"),
        React.createElement("p", { className: "text-sm text-muted-foreground mt-1" },
          "The standing contract the build agent reads on every slop generation — it becomes the pod's AGENTS.md. Use the builtin prompt or a custom one; the macro chips insert {{tokens}} the engine expands when the brief rides (channel, date, the moderation rules in effect, the length cap)."),
      ),
      note && React.createElement("div", { className: `text-sm ${note.startsWith("saved") || note.startsWith("reset") ? "text-green-600" : "text-red-500"}` }, note),
      React.createElement("label", { className: "flex items-center gap-2 text-sm text-foreground cursor-pointer select-none" },
        React.createElement("input", {
          type: "checkbox",
          checked: builtinOn,
          onChange: toggleBuiltin,
          className: "w-4 h-4 accent-primary cursor-pointer",
        }),
        React.createElement("span", null,
          "Use Builtin System Prompt",
          React.createElement("span", { className: "text-xs text-muted-foreground ml-2" },
            builtinOn ? "the ELM-shipped contract rides every brief (shown read-only, grayed)" : "your custom contract below rides every brief")),
      ),
      macroRow,
      macroDocs,
    );

    return React.createElement("div", { className: "p-6 flex flex-col gap-4" },
      stickyHeader,
      editor,
    );
  }

  // The admin panel's registration convention (plugin-loader.ts): each
  // bundle registers its component under the plugin.json entry's route.
  // Without this the panel lists the section but never mounts it.
  window.__elementsPlugins = window.__elementsPlugins || { register: function() {} };
  window.__elementsPlugins.register("slopbot-ai-system-prompt", SystemPromptPlugin);
})(window.React);
