(function(React) {
  "use strict";
  var _a;
  function authHeaders() {
    var _a2, _b;
    const token = ((_b = (_a2 = window.__elementsApiClient) == null ? void 0 : _a2.getSessionToken) == null ? void 0 : _b.call(_a2)) ?? null;
    const headers = { "Elements-SessionSecret": token ?? "" };
    if (!token) delete headers["Elements-SessionSecret"];
    return headers;
  }
  async function api(path, init) {
    const res = await fetch(path, {
      ...init,
      credentials: "include",
      headers: { ...authHeaders(), ...(init == null ? void 0 : init.headers) ?? {} }
    });
    return res;
  }
  function btn(extra) {
    return `px-3 py-1.5 rounded-md text-sm font-medium transition-opacity disabled:opacity-50 ${extra}`;
  }

  // The known providers and their default endpoints (mirrored from the
  // sidecar's table — a known provider needs only a key; the host field
  // pre-fills and stays editable).
  const KNOWN_PROVIDERS = {
    hyper: "https://hyper.charm.land/v1",
    opencode: "https://opencode.ai/zen/v1",
    anthropic: "https://api.anthropic.com/v1",
    openrouter: "https://openrouter.ai/api/v1",
    groq: "https://api.groq.com/openai/v1",
    mistral: "https://api.mistral.ai/v1",
    deepseek: "https://api.deepseek.com/v1",
  };

  function InferencePlugin() {
    const [config, setConfig] = React.useState(null);
    const [providers, setProviders] = React.useState([]);
    const [models, setModels] = React.useState([]);
    const [defaultModel, setDefaultModel] = React.useState("");
    const [newModel, setNewModel] = React.useState("");
    const [newProvider, setNewProvider] = React.useState("");
    const [error, setError] = React.useState(null);
    const [notice, setNotice] = React.useState(null);
    const [busy, setBusy] = React.useState(false);
    async function load() {
      setError(null);
      try {
        // The config surface lives under the element's /slop segment (the
        // SlopResource's class-level path) — /slop/api/slop/config.
        const res = await api("/slop/api/slop/config");
        if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
        const cfg = await res.json();
        setConfig(cfg);
        setProviders((cfg.inferenceProviders ?? []).map((p) => ({
          name: p.name, baseURL: p.baseURL ?? "",
          apiKey: "",
          _hadKey: (p.apiKey ?? "") !== "", // the echo carries the masked marker
        })));
        setModels(cfg.approvedModels ?? []);
        setDefaultModel(cfg.defaultModel ?? "");
      } catch (e) {
        setError(e.message);
      }
    }
    React.useEffect(() => { load(); }, []);
    async function save(patch, notice) {
      setBusy(true);
      setError(null);
      setNotice(null);
      try {
        const res = await api("/slop/api/slop/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(patch),
        });
        const data = await res.json();
        if (!res.ok || !data.ok) throw new Error(data.error || `${res.status}`);
        setNotice(notice);
        await load();
        return true;
      } catch (e) {
        setError(e.message);
        return false;
      } finally {
        setBusy(false);
      }
    }
    function setProviderField(idx, field, value) {
      setProviders(providers.map((p, i) => i === idx ? { ...p, [field]: value } : p));
    }
    function addProvider(name) {
      const n = (name ?? "").trim();
      if (!n) return;
      const key = n.toLowerCase();
      if (providers.some((p) => p.name === key)) { setNewProvider(""); return; }
      setProviders([...providers, { name: key, baseURL: KNOWN_PROVIDERS[key] ?? "", apiKey: "" }]);
      setNewProvider("");
    }
    // A provider row's key: blank = keep the stored one (the echo never
    // returns keys); a provider ADDED this session with a blank key is
    // invalid until filled — the save validates.
    function saveProviders() {
      for (const p of providers) {
        if (!p.name.trim()) { setError("every provider needs a name"); return; }
        if (!p.apiKey.trim() && !p._hadKey) { setError(`provider "${p.name}" needs an API key (or remove it)`); return; }
        if (!p.baseURL.trim() && !KNOWN_PROVIDERS[p.name.trim().toLowerCase()]) { setError(`provider "${p.name}" is not a known provider — it needs a host`); return; }
      }
      const patch = {
        inferenceProviders: providers.map((p) => ({
          name: p.name.trim(),
          baseURL: (p.baseURL ?? "").trim(),
          apiKey: p.apiKey.trim(), // blank + _hadKey = keep the stored one (the merge path)
        })),
      };
      // The merge marker: the entries echoed as "••• set •••" mean the
      // stored key stands — the server merges blank keys over the stored
      // list (the configure's inferenceProviders branch keeps stored keys
      // for entries whose apiKey arrives empty when the name matches).
      save({ ...patch, _mergeKeys: true }, `saved — ${providers.length} provider(s); the NEXT dispatched pod picks it up`);
    }
    async function saveModels(list) {
      const cleaned = list.map((m) => m.trim()).filter(Boolean);
      const ok = await save({ approvedModels: cleaned.join(",") }, `model catalog saved (${cleaned.length} approved)`);
      if (ok) await load();
    }
    function addModel() {
      const m = newModel.trim().toLowerCase();
      if (!m) return;
      if (models.includes(m)) { setNewModel(""); return; }
      setModels([...models, m]);
      setNewModel("");
    }
    // The default-model picker's options: the curated catalog (qualified).
    const catalogOptions = (config?.approvedModels ?? []).filter(Boolean);
    const keySet = (config?.inferenceApiKey ?? "") !== "";
    return React.createElement("div", { className: "p-6 max-w-2xl space-y-4" },
      React.createElement("div", null,
        React.createElement("h2", { className: "text-lg font-semibold" }, "Inference providers, keys & the model catalog"),
        React.createElement("p", { className: "text-sm text-muted-foreground" },
          "The dispatched pod's agent uses these OpenAI-compatible providers. Rides the dispatch env per provider (INFERENCE_API_KEY_<P> / INFERENCE_HOST_<P>) — live pods keep their current inference.")),
      error && React.createElement("div", { className: "text-sm text-destructive" }, error),
      notice && React.createElement("div", { className: "text-sm text-green-600" }, notice),
      !config ? React.createElement("div", { className: "text-sm text-muted-foreground" }, "Loading…") : React.createElement(React.Fragment, null,
        React.createElement("div", { className: "rounded-md border p-4 space-y-3" },
          React.createElement("div", { className: "text-sm font-medium" }, "Providers",
            providers.length === 0 && React.createElement("span", { className: "text-muted-foreground font-normal" }, " — none configured; the pod's Hyper default stands")),
          providers.map((p, i) => React.createElement("div", { key: p.name + i, className: "rounded border p-2 space-y-2" },
            React.createElement("div", { className: "flex items-center gap-2" },
              React.createElement("span", { className: "text-sm font-medium" }, p.name),
              KNOWN_PROVIDERS[p.name] && React.createElement("span", { className: "text-xs text-muted-foreground" }, "known — the default host stands when blank"),
              (p._hadKey ?? (config.inferenceProviders ?? []).some((s) => s.name === p.name && s.apiKey)) && React.createElement("span", { className: "text-xs text-green-600" }, "key set"),
              React.createElement("span", { style: { marginLeft: "auto" } },
                React.createElement("button", { className: "text-muted-foreground hover:text-destructive text-sm", disabled: busy, onClick: () => setProviders(providers.filter((_, j) => j !== i)), title: "remove this provider" }, "×"))),
            React.createElement("label", { className: "block text-xs space-y-1" },
              React.createElement("span", { className: "text-muted-foreground" }, "Host", KNOWN_PROVIDERS[p.name] ? ` (default: ${KNOWN_PROVIDERS[p.name]})` : " (required for a custom provider)"),
              React.createElement("input", { className: "w-full rounded-md border bg-transparent px-2 py-1 text-sm", value: p.baseURL ?? "", onChange: (e) => setProviderField(i, "baseURL", e.target.value), placeholder: KNOWN_PROVIDERS[p.name] ?? "https://…/v1" })),
            React.createElement("label", { className: "block text-xs space-y-1" },
              React.createElement("span", { className: "text-muted-foreground" }, "API key", p._hadKey ? " (stored — leave blank to keep)" : ""),
              React.createElement("input", { className: "w-full rounded-md border bg-transparent px-2 py-1 text-sm", type: "password", value: p.apiKey ?? "", onChange: (e) => setProviderField(i, "apiKey", e.target.value), placeholder: p._hadKey ? "••• stored •••" : "the key" }))))),
        React.createElement("div", { className: "flex gap-2 items-center" },
          React.createElement("select", { className: "rounded-md border bg-transparent px-2 py-1 text-sm", value: newProvider, onChange: (e) => { if (e.target.value) { addProvider(e.target.value); e.target.value = ""; } } },
            React.createElement("option", { value: "" }, "add a known provider…"),
            Object.keys(KNOWN_PROVIDERS).filter((k) => !providers.some((p) => p.name === k)).map((k) => React.createElement("option", { key: k, value: k }, k))),
          React.createElement("input", { className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm", value: newProvider, onChange: (e) => setNewProvider(e.target.value), onKeyDown: (e) => { if (e.key === "Enter") { e.preventDefault(); addModel(); } }, placeholder: "…or a custom provider name" }),
          React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || !newProvider.trim(), onClick: () => addProvider(newProvider) }, "Add")),
        React.createElement("div", { className: "flex gap-2" },
          React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy || providers.length === 0, onClick: saveProviders }, busy ? "Saving…" : "Save providers")),
        React.createElement("div", { className: "rounded-md border p-4 space-y-2" },
          React.createElement("div", { className: "text-sm font-medium" }, "Approved models",
            (config?.approvedModels ?? []).length === 0 && React.createElement("span", { className: "text-muted-foreground font-normal" }, " — none curated; users see the built-in defaults")),
          (config?.approvedModels ?? []).length > 0 && React.createElement("div", { className: "flex flex-wrap gap-1" },
            (config.approvedModels).map((m) => React.createElement("span", { key: m, className: "inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-xs" },
              m,
              React.createElement("button", { className: "text-muted-foreground hover:text-destructive", disabled: busy, onClick: () => saveModels((config.approvedModels).filter((x) => x !== m)), title: "remove" }, "×")))),
          React.createElement("div", { className: "flex gap-2" },
            React.createElement("input", { className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm", value: newModel, onChange: (e) => setNewModel(e.target.value), onKeyDown: (e) => { if (e.key === "Enter") { e.preventDefault(); addModel(); } }, placeholder: "provider/model (e.g. openai/gpt-5)" }),
            React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || !newModel.trim(), onClick: addModel }, "Add")),
          (config?.approvedModels ?? []).length > 0 && React.createElement("div", { className: "flex gap-2" },
            React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy, onClick: () => saveModels(config.approvedModels) }, busy ? "Saving…" : "Save catalog"),
            React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy, onClick: () => saveModels([]) }, "Reset to defaults"))),
        React.createElement("div", { className: "rounded-md border p-4 space-y-2" },
          React.createElement("div", { className: "text-sm font-medium" }, "The default model",
            React.createElement("span", { className: "text-muted-foreground font-normal" }, " — applies when the streamer hasn't picked; must be in the approved catalog")),
          React.createElement("div", { className: "flex gap-2 items-center" },
            React.createElement("select", { className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm", value: defaultModel, onChange: (e) => setDefaultModel(e.target.value) },
              React.createElement("option", { value: "" }, "none (the streamer's pick, else the pod's baked default)"),
              catalogOptions.map((m) => React.createElement("option", { key: m, value: m }, m)))),
          React.createElement("div", { className: "flex gap-2" },
            React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy, onClick: () => save({ defaultModel }, "the default model saved — the NEXT build brief carries it") }, busy ? "Saving…" : "Save default"))),
      ),
    );
  }
  (_a = window.__elementsPlugins) == null ? void 0 : _a.register("slopbot-ai-inference", InferencePlugin);
})(window.React);
