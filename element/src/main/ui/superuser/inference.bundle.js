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
    const [dirty, setDirty] = React.useState(false);
    // The provider's OWN model list (the ELM-proxied /models fetch — the
    // providers don't send CORS headers, so the browser can't ask them
    // directly; the ELM holds the keys).
    const [fetched, setFetched] = React.useState({});
    const [fetching, setFetching] = React.useState(null);

    function markDirty() { setDirty(true); }

    async function load() {
      setError(null);
      try {
        // The config surface lives under the element's /slop segment —
        // /slop/api/slop/config.
        const res = await api("/slop/api/slop/config");
        if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
        const cfg = await res.json();
        setConfig(cfg);
        setProviders((cfg.inferenceProviders ?? []).map((p) => ({
          name: p.name,
          baseURL: p.baseURL ?? "",
          apiKey: "", // never prefill — the echo carries the masked marker
          _hadKey: (p.apiKey ?? "") !== "",
        })));
        setModels(cfg.approvedModels ?? []);
        setDefaultModel(cfg.defaultModel ?? "");
        setDirty(false);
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
      markDirty();
    }
    function addProvider(name) {
      const n = (name ?? "").trim();
      if (!n) return;
      const key = n.toLowerCase();
      if (providers.some((p) => p.name === key)) { setNewProvider(""); return; }
      setProviders([...providers, { name: key, baseURL: KNOWN_PROVIDERS[key] ?? "", apiKey: "" }]);
      setNewProvider("");
      markDirty();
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
      save({
        inferenceProviders: providers.map((p) => ({
          name: p.name.trim(),
          baseURL: (p.baseURL ?? "").trim(),
          apiKey: p.apiKey.trim(), // blank + _hadKey = keep the stored one (the merge path)
        })),
      }, `saved — ${providers.length} provider(s); the NEXT dispatched pod picks it up`);
    }
    async function fetchProviderModels(name) {
      setFetching(name);
      setError(null);
      try {
        const res = await api(`/slop/api/inference/models?provider=${encodeURIComponent(name)}`);
        const data = await res.json();
        if (!res.ok) throw new Error(data.error || `${res.status}`);
        setFetched({ ...fetched, [name]: data.models ?? [] });
      } catch (e) {
        setError(`listing ${name}'s models: ${e.message}`);
      } finally {
        setFetching(null);
      }
    }
    function addModel(m) {
      const v = (m ?? "").trim().toLowerCase();
      if (!v || models.includes(v)) return;
      setModels([...models, v]);
      markDirty();
    }
    function removeModel(m) {
      setModels(models.filter((x) => x !== m));
      if (defaultModel === m) setDefaultModel("");
      markDirty();
    }
    // ONE explicit save for the catalog + the default (nothing persists on
    // add/remove/pick — the designer's ruling).
    async function saveModelsAndDefault() {
      const cleaned = models.map((m) => m.trim()).filter(Boolean);
      const ok = await save(
        { approvedModels: cleaned.join(","), defaultModel: defaultModel.trim() },
        `saved — ${cleaned.length} approved model(s), the default: ${defaultModel || "(none)"} — the NEXT build brief carries it`,
      );
      if (ok) await load();
    }
    const keySet = (config?.inferenceApiKey ?? "") !== "";
    const curated = (config?.approvedModels ?? []).length > 0;
    // The render: FLAT section variables — no deep nesting to miscount.
    const header = React.createElement("div", null,
      React.createElement("h2", { className: "text-lg font-semibold" }, "Inference providers, keys & the model catalog"),
      React.createElement("p", { className: "text-sm text-muted-foreground" },
        "The dispatched pod's agent uses these OpenAI-compatible providers. Rides the dispatch env per provider (INFERENCE_API_KEY_<P> / INFERENCE_HOST_<P>) — live pods keep their current inference."));

    const errorEl = error && React.createElement("div", { className: "text-sm text-destructive" }, error);
    const noticeEl = notice && React.createElement("div", { className: "text-sm text-green-600" }, notice);

    const providerRows = providers.map((p, i) => React.createElement("div", { key: p.name + i, className: "rounded border p-2 space-y-2" },
      React.createElement("div", { className: "flex items-center gap-2" },
        React.createElement("span", { className: "text-sm font-medium" }, p.name),
        KNOWN_PROVIDERS[p.name] && React.createElement("span", { className: "text-xs text-muted-foreground" }, "known — the default host stands when blank"),
        p._hadKey && React.createElement("span", { className: "text-xs text-green-600" }, "key set"),
        React.createElement("span", { style: { marginLeft: "auto" } },
          React.createElement("button", { className: "text-muted-foreground hover:text-destructive text-sm", disabled: busy, onClick: () => { setProviders(providers.filter((_, j) => j !== i)); markDirty(); }, title: "remove this provider" }, "×"))),
      React.createElement("label", { className: "block text-xs space-y-1" },
        React.createElement("span", { className: "text-muted-foreground" }, "Host", KNOWN_PROVIDERS[p.name] ? ` (default: ${KNOWN_PROVIDERS[p.name]})` : " (required for a custom provider)"),
        React.createElement("input", { className: "w-full rounded-md border bg-transparent px-2 py-1 text-sm", value: p.baseURL ?? "", onChange: (e) => setProviderField(i, "baseURL", e.target.value), placeholder: KNOWN_PROVIDERS[p.name] ?? "https://…/v1" })),
      React.createElement("label", { className: "block text-xs space-y-1" },
        React.createElement("span", { className: "text-muted-foreground" }, "API key", p._hadKey ? " (stored — leave blank to keep)" : ""),
        React.createElement("input", { className: "w-full rounded-md border bg-transparent px-2 py-1 text-sm", type: "password", value: p.apiKey ?? "", onChange: (e) => setProviderField(i, "apiKey", e.target.value), placeholder: p._hadKey ? "••• stored •••" : "the key" }))));

    const providersSection = React.createElement("div", { className: "rounded-md border p-4 space-y-3" },
      React.createElement("div", { className: "text-sm font-medium" }, "Providers",
        providers.length === 0 && React.createElement("span", { className: "text-muted-foreground font-normal" }, " — none configured; the pod's Hyper default stands")),
      providerRows,
      React.createElement("div", { className: "flex gap-2 items-center" },
        React.createElement("select", { className: "rounded-md border bg-transparent px-2 py-1 text-sm", value: "", onChange: (e) => { if (e.target.value) { addProvider(e.target.value); e.target.value = ""; } } },
          React.createElement("option", { value: "" }, "add a known provider…"),
          Object.keys(KNOWN_PROVIDERS).filter((k) => !providers.some((p) => p.name === k)).map((k) => React.createElement("option", { key: k, value: k }, k))),
        React.createElement("input", { className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm", value: newProvider, onChange: (e) => setNewProvider(e.target.value), placeholder: "…or a custom provider name" }),
        React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || !newProvider.trim(), onClick: () => addProvider(newProvider) }, "Add")),
      React.createElement("div", { className: "flex gap-2" },
        React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy || providers.length === 0, onClick: saveProviders }, busy ? "Saving…" : "Save providers")));

    const modelChips = (models.length > 0) && React.createElement("div", { className: "flex flex-wrap gap-1" },
      models.map((m) => React.createElement("span", { key: m, className: "inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-xs" },
        m,
        React.createElement("button", { className: "text-muted-foreground hover:text-destructive", disabled: busy, onClick: () => removeModel(m), title: "remove" }, "×"))));

    const modelPickerRows = providers.map((p) => React.createElement("div", { key: "fetch-" + p.name, className: "text-xs space-y-1" },
      React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || fetching === p.name, onClick: () => fetchProviderModels(p.name) },
        fetching === p.name ? `listing ${p.name}…` : `list ${p.name}'s models`),
      (fetched[p.name] ?? []).length > 0 && React.createElement("div", { className: "max-h-40 overflow-auto rounded border p-1 space-y-0.5" },
        fetched[p.name].map((m) => {
          const inCatalog = models.includes(m);
          return React.createElement("div", { key: m, className: "flex items-center justify-between px-1 py-0.5 rounded hover:bg-accent" },
            React.createElement("span", { className: "font-mono" }, m),
            inCatalog
              ? React.createElement("span", { className: "text-green-600 text-xs" }, "approved")
              : React.createElement("button", { className: "text-xs text-primary hover:underline", disabled: busy, onClick: () => addModel(m) }, "+ approve"));
        }))));

    const modelsSection = React.createElement("div", { className: "rounded-md border p-4 space-y-2" },
      React.createElement("div", { className: "text-sm font-medium" }, "Approved models",
        !curated && React.createElement("span", { className: "text-muted-foreground font-normal" }, " — none curated; users see the built-in defaults"),
        dirty && React.createElement("span", { className: "text-amber-500 font-normal" }, " — unsaved changes")),
      modelChips,
      React.createElement("div", { className: "flex gap-2" },
        React.createElement("input", { className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm", value: newModel, onChange: (e) => setNewModel(e.target.value), onKeyDown: (e) => { if (e.key === "Enter") { e.preventDefault(); addModel(newModel); setNewModel(""); } }, placeholder: "provider/model (e.g. opencode/glm-5.3-flash)" }),
        React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || !newModel.trim(), onClick: () => { addModel(newModel); setNewModel(""); } }, "Add")),
      modelPickerRows,
      React.createElement("div", { className: "flex gap-2 items-center" },
        React.createElement("span", { className: "text-xs text-muted-foreground" }, "The default model:"),
        React.createElement("select", { className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm", value: defaultModel, onChange: (e) => { setDefaultModel(e.target.value); markDirty(); } },
          React.createElement("option", { value: "" }, "none (the streamer's pick, else the pod's baked default)"),
          models.map((m) => React.createElement("option", { key: m, value: m }, m)))),
      React.createElement("div", { className: "flex gap-2" },
        React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy || !dirty, onClick: saveModelsAndDefault }, busy ? "Saving…" : "Save models & default")));

    return React.createElement("div", { className: "p-6 max-w-2xl space-y-4" },
      header,
      errorEl,
      noticeEl,
      !config ? React.createElement("div", { className: "text-sm text-muted-foreground" }, "Loading…") : React.createElement(React.Fragment, null,
        providersSection,
        modelsSection));
  }
  (_a = window.__elementsPlugins) == null ? void 0 : _a.register("slopbot-ai-inference", InferencePlugin);
})(window.React);
