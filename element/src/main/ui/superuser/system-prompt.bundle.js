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

  function SystemPromptPlugin() {
    const [effective, setEffective] = React.useState("");
    const [configured, setConfigured] = React.useState(null);
    const [draft, setDraft] = React.useState("");
    const [busy, setBusy] = React.useState(false);
    const [loaded, setLoaded] = React.useState(false);
    const [note, setNote] = React.useState(null);

    async function load() {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop");
        if (!res.ok) throw new Error(`${res.status}`);
        const snap = await res.json();
        setEffective(snap.agentContract ?? "");
        setConfigured(snap.config?.agentInstructions ?? "");
        setDraft(snap.agentContract ?? "");
        setLoaded(true);
      } catch (e) {
        setNote(`load failed: ${e.message}`);
      }
      setBusy(false);
    }

    React.useEffect(() => { load(); }, []);

    async function save() {
      setBusy(true); setNote(null);
      try {
        const res = await api("/slop/api/slop/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ agentInstructions: draft }),
        });
        if (!res.ok) throw new Error(`${res.status}`);
        setConfigured(draft);
        setNote("saved — every subsequent build brief carries it");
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
        setDraft(effective);
        setNote("reset — the ELM-shipped default rides every brief");
      } catch (e) {
        setNote(`reset failed: ${e.message}`);
      }
      setBusy(false);
    }

    if (!loaded) {
      return React.createElement("div", { className: "p-6 text-sm text-slate-500" }, busy ? "loading…" : "…");
    }

    return React.createElement("div", { className: "p-6 space-y-4" },
      React.createElement("div", { className: "flex items-baseline justify-between gap-4" },
        React.createElement("div", null,
          React.createElement("h2", { className: "text-lg font-semibold" }, "Slop generation system prompt"),
          React.createElement("p", { className: "text-sm text-slate-500 mt-1" },
            "The standing contract the build agent reads on every slop generation. Edit as markdown — no chart upgrade, no code deploy, no image rebuild. The panel value always overrides the ELM default; an empty value means the ELM-shipped default rides every brief."),
        ),
        React.createElement("div", { className: "flex gap-2" },
          React.createElement("button", { className: btn("border border-slate-300 text-slate-600 hover:bg-slate-50"), onClick: resetToDefault, disabled: busy }, "Reset to default"),
          React.createElement("button", { className: btn("bg-fuchsia-600 text-white hover:opacity-90"), onClick: save, disabled: busy }, "Save"),
        ),
      ),
      note && React.createElement("div", { className: `text-sm ${note.startsWith("saved") || note.startsWith("reset") ? "text-green-600" : "text-red-500"}` }, note),
      React.createElement("div", { className: "text-xs text-slate-400" },
        configured ? "override active (the configured value rides every brief)" : "empty — the ELM-shipped default (shown below) rides every brief"),
      React.createElement("textarea", {
        className: "w-full h-96 rounded-lg border border-slate-300 p-3 font-mono text-xs leading-relaxed resize-y",
        value: draft,
        onChange: (e) => setDraft(e.target.value),
        spellCheck: false,
      }),
    );
  }

  // The admin panel's registration convention (plugin-loader.ts): each
  // bundle registers its component under the plugin.json entry's route.
  // Without this the panel lists the section but never mounts it.
  window.__elementsPlugins = window.__elementsPlugins || { register: function() {} };
  window.__elementsPlugins.register("slopbot-ai-system-prompt", SystemPromptPlugin);
})(window.React);
