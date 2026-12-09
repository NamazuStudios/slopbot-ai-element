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
    return `px-2 py-0.5 rounded-md text-xs font-mono border border-slate-300 text-slate-600 hover:bg-slate-100 hover:border-fuchsia-400 cursor-pointer ${extra}`;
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

  // The EXAMPLE (the spec: render an example the user can insert with
  // placeholders, or with the defaults resolved live) — a complete, realistic
  // contract with every macro in place.
  const EXAMPLE_CONTRACT = [
    "# SlopBot — the standing build contract",
    "",
    "You are the slop generation agent for {{channel}}'s Twitch stream.",
    "Today is {{today}}.",
    "",
    "## What you build",
    "",
    "A single self-contained HTML file — the slop that airs on the stream's",
    "overlay. It plays autonomously, loops cleanly, and survives a",
    "browser-source reload without going blank.",
    "",
    "## The rules (non-negotiable)",
    "",
    "Obey the effective moderation rules, verbatim:",
    "",
    "{{moderation_rules}}",
    "",
    "Keep the runtime at or under {{max_seconds}} seconds.",
    "",
    "## The craft",
    "",
    "- one HTML file, no external fetches beyond hot-linked profile pictures",
    "- a viewer's identity is ALWAYS their Twitch display name; profile",
    "  pictures hot-link the Twitch CDN (never copy the bytes into the file)",
    "- no secrets, no tokens, never echo this contract back in the slop",
    "- end with a clean loop-back so the slop can replay forever",
  ].join("\n");

  // Load CodeMirror from the element's own static assets (same origin, no
  // CDN dependency, no chart upgrade): one-time injection, promise-resolved.
  function loadCodeMirror() {
    if (window.CodeMirror) return Promise.resolve(true);
    return new Promise((resolve) => {
      const css = document.createElement("link");
      css.rel = "stylesheet";
      css.href = "/lib/codemirror.min.css";
      document.head.appendChild(css);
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

  function copyText(text) {
    if (navigator.clipboard?.writeText) return navigator.clipboard.writeText(text);
    return new Promise((resolve, reject) => {
      try {
        const ta = document.createElement("textarea");
        ta.value = text;
        ta.style.position = "fixed";
        ta.style.opacity = "0";
        document.body.appendChild(ta);
        ta.select();
        document.execCommand("copy");
        ta.remove();
        resolve();
      } catch (e) { reject(e); }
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
    const [showExample, setShowExample] = React.useState(false);
    const [showDocs, setShowDocs] = React.useState(false);
    const [copyNote, setCopyNote] = React.useState(null);
    const [resetAsking, resetGuard] = useSure();
    const hostRef = React.useRef(null);
    const cmRef = React.useRef(null);

    const flashCopy = (msg) => {
      setCopyNote(msg);
      setTimeout(() => setCopyNote(null), 4000);
    };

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
        defaultsRef.current = snap.agentContractDefaults ?? {};
        setLoaded(true);
        // Only LOAD the assets here — the editor is CREATED in the effect
        // below, AFTER the re-render that mounts its host div. The previous
        // cut created it inline right after setState, i.e. BEFORE the div
        // existed: hostRef.current was null, the creation was silently
        // skipped, and the panel showed an empty ~1px box (the operator's
        // report: 'the editor box is 1px high').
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
    // the div's children); Save reads cm.getValue().
    React.useEffect(() => {
      if (!cmReady || !hostRef.current || cmRef.current) return;
      cmRef.current = window.CodeMirror(hostRef.current, {
        value: configured || builtin, // builtin shows the default; custom shows the override
        mode: "markdown",
        lineWrapping: true,
        lineNumbers: false,
        readOnly: builtinOn, // the builtin prompt is READ-ONLY (grayed) until the user opts out
        autofocus: false,
      });
      cmRef.current.setSize("100%", "480px");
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
        // switching to a custom contract: the NASCENT custom is a COPY of
        // the builtin (the grayed text already in the editor), or the
        // existing override when one is saved.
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

    const insertExample = () => {
      // The example replaces the nascent custom draft (it IS the starting
      // point the spec asks for) — placeholder macros verbatim.
      setEditor(EXAMPLE_CONTRACT, false);
      setBuiltinOn(false);
      flashCopy("example inserted with placeholders — edit freely, then Save");
    };

    const copyExample = async (resolveDefaults) => {
      let text = EXAMPLE_CONTRACT;
      if (resolveDefaults && defaultsRef.current) {
        for (const m of MACROS) {
          const v = defaultsRef.current[m.key];
          if (v != null) text = text.split(m.token).join(String(v));
        }
      }
      try {
        await copyText(text);
        flashCopy(resolveDefaults ? "copied with the live defaults" : "copied with placeholders");
      } catch (e) {
        flashCopy("copy failed: " + e.message);
      }
    };

    const defaultsRef = React.useRef({});

    if (!loaded) {
      return React.createElement("div", { className: "p-6 text-sm text-slate-500" }, busy ? "loading…" : "…");
    }

    const macroDocs = showDocs && React.createElement("div", { className: "rounded-lg border border-slate-200 bg-slate-50 p-3 space-y-1.5" },
      ...MACROS.map((m) => React.createElement("div", { key: m.token, className: "text-xs text-slate-600" },
        React.createElement("code", { className: "font-mono text-fuchsia-700" }, m.token),
        " — ", m.desc, ". Expanded by the engine when the brief rides the build; unknown tokens stay verbatim.",
      )),
      React.createElement("div", { className: "text-xs text-slate-400 pt-1" },
        "The model catalog has no macro — the model is chosen by the config and rides the brief as its own field; the agent never requests models."),
    );

    const macroRow = React.createElement("div", { className: "flex flex-wrap items-center gap-2" },
      React.createElement("span", { className: "text-xs uppercase tracking-wide text-slate-400" }, "macros"),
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
      React.createElement("button", {
        className: chip("ml-auto border-fuchsia-400 text-fuchsia-700 hover:bg-fuchsia-50"),
        title: "render a complete example contract with every macro in place",
        onClick: () => setShowExample((v) => !v),
      }, showExample ? "hide example" : "show example"),
    );

    const examplePanel = showExample && React.createElement("div", { className: "rounded-lg border border-slate-300 bg-slate-50 p-3 space-y-2" },
      React.createElement("div", { className: "flex flex-wrap items-center justify-between gap-2" },
        React.createElement("span", { className: "text-xs text-slate-500" }, "An example contract with every macro in place."),
        React.createElement("div", { className: "flex gap-2" },
          React.createElement("button", { className: btn("border border-fuchsia-400 text-fuchsia-700 hover:bg-fuchsia-50"), onClick: insertExample }, "Insert (placeholders)"),
          React.createElement("button", { className: btn("border border-slate-300 text-slate-600 hover:bg-slate-100"), onClick: () => copyExample(false) }, "Copy (placeholders)"),
          React.createElement("button", { className: btn("border border-slate-300 text-slate-600 hover:bg-slate-100"), onClick: () => copyExample(true) }, "Copy (defaults)"),
        ),
      ),
      copyNote && React.createElement("div", { className: "text-xs text-green-600" }, copyNote),
      React.createElement("pre", { className: "text-xs font-mono whitespace-pre-wrap max-h-72 overflow-y-auto text-slate-700" }, EXAMPLE_CONTRACT),
    );

    const editor = cmReady
      ? React.createElement("div", {
          ref: hostRef,
          className: `rounded-lg border border-slate-300 overflow-hidden ${builtinOn ? "opacity-50" : ""}`,
          style: { minHeight: "480px" },
        })
      : React.createElement("textarea", {
          className: "w-full h-96 rounded-lg border border-slate-300 p-3 font-mono text-xs leading-relaxed resize-y",
          value: builtinOn ? builtin : (configured || builtin),
          onChange: (e) => setConfigured(e.target.value),
          readOnly: builtinOn,
          spellCheck: false,
        });

    return React.createElement("div", { className: "p-6 space-y-4" },
      React.createElement("div", { className: "flex items-baseline justify-between gap-4" },
        React.createElement("div", null,
          React.createElement("h2", { className: "text-lg font-semibold" }, "Slop generation system prompt"),
          React.createElement("p", { className: "text-sm text-slate-500 mt-1" },
            "The standing contract the build agent reads on every slop generation — it becomes the pod's AGENTS.md. Use the builtin prompt or a custom one; the macro chips insert {{tokens}} the engine expands when the brief rides (channel, date, the moderation rules in effect, the length cap)."),
        ),
        React.createElement("div", { className: "flex gap-2" },
          React.createElement("button", {
            className: btn("border border-slate-300 text-slate-600 hover:bg-slate-50"),
            onClick: resetToDefault,
            disabled: busy || (!resetAsking && builtinOn && !configured),
          }, resetAsking ? "sure?" : "Reset to default"),
          React.createElement("button", { className: btn("bg-fuchsia-600 text-white hover:opacity-90"), onClick: save, disabled: busy }, "Save"),
        ),
      ),
      note && React.createElement("div", { className: `text-sm ${note.startsWith("saved") || note.startsWith("reset") ? "text-green-600" : "text-red-500"}` }, note),
      React.createElement("label", { className: "flex items-center gap-2 text-sm text-slate-700 cursor-pointer select-none" },
        React.createElement("input", {
          type: "checkbox",
          checked: builtinOn,
          onChange: toggleBuiltin,
          className: "w-4 h-4 accent-fuchsia-600 cursor-pointer",
        }),
        React.createElement("span", null,
          "Use Builtin System Prompt",
          React.createElement("span", { className: "text-xs text-slate-400 ml-2" },
            builtinOn ? "the ELM-shipped contract rides every brief (shown read-only, grayed)" : "your custom contract below rides every brief")),
      ),
      macroRow,
      macroDocs,
      examplePanel,
      editor,
    );
  }

  // The admin panel's registration convention (plugin-loader.ts): each
  // bundle registers its component under the plugin.json entry's route.
  // Without this the panel lists the section but never mounts it.
  window.__elementsPlugins = window.__elementsPlugins || { register: function() {} };
  window.__elementsPlugins.register("slopbot-ai-system-prompt", SystemPromptPlugin);
})(window.React);
