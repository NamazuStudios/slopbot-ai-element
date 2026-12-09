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

  // The contract MACROS (the 2026-12-09 admin-panel ruling): the stored
  // prompt may carry {{tokens}}; the ENGINE expands them when the contract
  // rides the build brief, so the pod's AGENTS.md reads with the real values.
  const MACROS = [
    { token: "{{channel}}", desc: "the streamer's Twitch channel — whose stream this slop airs on" },
    { token: "{{today}}", desc: "the build date (ISO) — the agent knows when it's writing" },
    { token: "{{moderation_rules}}", desc: "the effective moderation tier's rules + the streamer's standing custom rules, verbatim" },
    { token: "{{max_seconds}}", desc: "the effective slop length cap, in seconds" },
    { token: "{{models}}", desc: "the approved model catalog, comma-separated" },
  ];

  // The one-click EXAMPLE (the ruling: render an example that can be easily
  // copied) — a complete, realistic contract with every macro in place.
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
    "Keep the runtime at or under {{max_seconds}} seconds. The approved",
    "models you may request: {{models}}.",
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

  function SystemPromptPlugin() {
    const [effective, setEffective] = React.useState("");
    const [configured, setConfigured] = React.useState(null);
    const [busy, setBusy] = React.useState(false);
    const [loaded, setLoaded] = React.useState(false);
    const [note, setNote] = React.useState(null);
    const [cmReady, setCmReady] = React.useState(false);
    const [showExample, setShowExample] = React.useState(false);
    const [copyNote, setCopyNote] = React.useState(null);
    const hostRef = React.useRef(null);
    const cmRef = React.useRef(null);

    async function load() {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop");
        if (!res.ok) throw new Error(`${res.status}`);
        const snap = await res.json();
        const eff = snap.agentContract ?? "";
        setEffective(eff);
        setConfigured(snap.config?.agentInstructions ?? "");
        setLoaded(true);
        // The editor holds the contract OUTSIDE React's render cycle (the
        // bare controlled textarea proved un-editable inside the panel):
        // CodeMirror owns its DOM; Save reads cm.getValue().
        const ok = await loadCodeMirror();
        setCmReady(ok);
        if (ok && hostRef.current && !cmRef.current) {
          cmRef.current = window.CodeMirror(hostRef.current, {
            value: eff,
            mode: "markdown",
            lineWrapping: true,
            lineNumbers: false,
            autofocus: false,
          });
          cmRef.current.setSize("100%", "480px");
        }
      } catch (e) {
        setNote(`load failed: ${e.message}`);
      }
      setBusy(false);
    }

    React.useEffect(() => { load(); }, []);

    const draftValue = () => (cmRef.current ? cmRef.current.getValue() : effective);

    async function save() {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ agentInstructions: draftValue() }),
        });
        if (!res.ok) throw new Error(`${res.status}`);
        setConfigured(draftValue());
        setNote("saved — every subsequent build brief carries it (macros expand at serve time)");
      } catch (e) {
        setNote(`save failed: ${e.message}`);
      }
      setBusy(false);
    }

    async function resetToDefault() {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ agentInstructions: "" }),
        });
        if (!res.ok) throw new Error(`${res.status}`);
        setConfigured("");
        if (cmRef.current) cmRef.current.setValue(effective);
        setNote("reset — the ELM-shipped default rides every brief");
      } catch (e) {
        setNote(`reset failed: ${e.message}`);
      }
      setBusy(false);
    }

    const insertMacro = (token) => {
      if (!cmRef.current) return;
      cmRef.current.replaceSelection(token);
      cmRef.current.focus();
    };

    const copyExample = async () => {
      try {
        await copyText(EXAMPLE_CONTRACT);
        setCopyNote("copied — paste it into the editor and edit freely");
        setTimeout(() => setCopyNote(null), 4000);
      } catch (e) {
        setCopyNote("copy failed: " + e.message);
        setTimeout(() => setCopyNote(null), 4000);
      }
    };

    if (!loaded) {
      return React.createElement("div", { className: "p-6 text-sm text-slate-500" }, busy ? "loading…" : "…");
    }

    const macroRow = React.createElement("div", { className: "flex flex-wrap items-center gap-2" },
      React.createElement("span", { className: "text-xs uppercase tracking-wide text-slate-400" }, "macros"),
      ...MACROS.map((m) => React.createElement("button", {
        key: m.token,
        className: chip(""),
        title: m.desc + " — the engine expands it when the brief rides",
        onClick: () => insertMacro(m.token),
      }, m.token)),
      React.createElement("button", {
        className: chip("ml-auto border-fuchsia-400 text-fuchsia-700 hover:bg-fuchsia-50"),
        title: "render a complete example contract with every macro in place",
        onClick: () => setShowExample((v) => !v),
      }, showExample ? "hide example" : "show example"),
    );

    const examplePanel = showExample && React.createElement("div", { className: "rounded-lg border border-slate-300 bg-slate-50 p-3 space-y-2" },
      React.createElement("div", { className: "flex items-center justify-between gap-2" },
        React.createElement("span", { className: "text-xs text-slate-500" }, "An example contract with every macro in place — copy it, paste it into the editor, and edit freely."),
        React.createElement("button", { className: btn("border border-slate-300 text-slate-600 hover:bg-slate-100"), onClick: copyExample }, copyNote ? "copied ✓" : "Copy example"),
      ),
      copyNote && React.createElement("div", { className: "text-xs text-green-600" }, copyNote),
      React.createElement("pre", { className: "text-xs font-mono whitespace-pre-wrap max-h-72 overflow-y-auto text-slate-700" }, EXAMPLE_CONTRACT),
    );

    const editor = cmReady
      ? React.createElement("div", { ref: hostRef, className: "rounded-lg border border-slate-300 overflow-hidden" })
      : React.createElement("textarea", {
          className: "w-full h-96 rounded-lg border border-slate-300 p-3 font-mono text-xs leading-relaxed resize-y",
          value: effective,
          onChange: (e) => setEffective(e.target.value),
          spellCheck: false,
        });

    return React.createElement("div", { className: "p-6 space-y-4" },
      React.createElement("div", { className: "flex items-baseline justify-between gap-4" },
        React.createElement("div", null,
          React.createElement("h2", { className: "text-lg font-semibold" }, "Slop generation system prompt"),
          React.createElement("p", { className: "text-sm text-slate-500 mt-1" },
            "The standing contract the build agent reads on every slop generation — it becomes the pod's AGENTS.md. Edit as markdown; the macro chips insert {{tokens}} the engine expands when the brief rides (channel, date, the moderation rules in effect, the length cap, the model catalog). The panel value always overrides the ELM default; an empty value means the ELM-shipped default rides every brief."),
        ),
        React.createElement("div", { className: "flex gap-2" },
          React.createElement("button", { className: btn("border border-slate-300 text-slate-600 hover:bg-slate-50"), onClick: resetToDefault, disabled: busy }, "Reset to default"),
          React.createElement("button", { className: btn("bg-fuchsia-600 text-white hover:opacity-90"), onClick: save, disabled: busy }, "Save"),
        ),
      ),
      note && React.createElement("div", { className: `text-sm ${note.startsWith("saved") || note.startsWith("reset") ? "text-green-600" : "text-red-500"}` }, note),
      React.createElement("div", { className: "text-xs text-slate-400" },
        configured ? "override active (the configured value rides every brief)" : "empty — the ELM-shipped default (shown below) rides every brief"),
      macroRow,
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
