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
  function InferencePlugin() {
    const [config, setConfig] = React.useState(null);
    const [host, setHost] = React.useState("");
    const [apiKey, setApiKey] = React.useState("");
    const [models, setModels] = React.useState([]);
    const [newModel, setNewModel] = React.useState("");
    const [error, setError] = React.useState(null);
    const [notice, setNotice] = React.useState(null);
    const [busy, setBusy] = React.useState(false);
    async function load() {
      setError(null);
      try {
        const res = await api("/slop/api/config");
        if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
        const cfg = await res.json();
        setConfig(cfg);
        setHost(cfg.inferenceHost ?? "");
        setModels(cfg.approvedModels ?? []);
        // The key echoes masked — never prefill the field itself.
        setApiKey("");
      } catch (e) {
        setError(e.message);
      }
    }
    React.useEffect(() => { load(); }, []);
    async function save(patch) {
      setBusy(true);
      setError(null);
      setNotice(null);
      try {
        const res = await api("/slop/api/config", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(patch),
        });
        const data = await res.json();
        if (!res.ok || !data.ok) throw new Error(data.error || `${res.status}`);
        return data;
      } catch (e) {
        setError(e.message);
        return null;
      } finally {
        setBusy(false);
      }
    }
    async function saveInference() {
      // Merge semantics: send the host always; the key only when typed
      // (an empty key field means "keep the stored one").
      const patch = { inferenceHost: host.trim() };
      if (apiKey.trim() !== "") patch.inferenceApiKey = apiKey.trim();
      const r = await save(patch);
      if (r) setNotice("saved — the NEXT dispatched pod picks it up (live pods keep their current inference)");
      await load();
    }
    async function clearKey() {
      const r = await save({ inferenceApiKey: "" });
      if (r) setNotice("the custom key cleared — the pod's Hyper key default stands");
      await load();
    }
    async function saveModels(list) {
      const cleaned = list.map((m) => m.trim()).filter(Boolean);
      const r = await save({ approvedModels: cleaned.join(",") });
      if (r) setNotice(`model catalog saved (${cleaned.length} approved) — new picks apply to the NEXT build`);
      await load();
    }
    function addModel() {
      const m = newModel.trim();
      if (!m) return;
      if (models.includes(m)) { setNewModel(""); return; }
      setModels([...models, m]);
      setNewModel("");
    }
    const keySet = (config?.inferenceApiKey ?? "") !== "";
    const curated = (config?.approvedModels ?? []).length > 0;
    return /* @__PURE__ */ React.createElement("div", { className: "p-6 max-w-xl space-y-4" },
      /* @__PURE__ */ React.createElement("div", null,
        /* @__PURE__ */ React.createElement("h2", { className: "text-lg font-semibold" }, "Inference host & API key"),
        /* @__PURE__ */ React.createElement("p", { className: "text-sm text-muted-foreground" },
          "The dispatched pod's agent uses this OpenAI-compatible endpoint instead of the baked Hyper defaults. Rides the dispatch env (SLOP_INFERENCE_HOST / SLOP_INFERENCE_API_KEY) — live pods keep their current inference.")),
      error && /* @__PURE__ */ React.createElement("div", { className: "text-sm text-destructive" }, error),
      notice && /* @__PURE__ */ React.createElement("div", { className: "text-sm text-green-600" }, notice),
      !config ? /* @__PURE__ */ React.createElement("div", { className: "text-sm text-muted-foreground" }, "Loading…") : /* @__PURE__ */ React.createElement(React.Fragment, null,
        /* @__PURE__ */ React.createElement("label", { className: "text-sm space-y-1 block" },
          /* @__PURE__ */ React.createElement("span", { className: "text-muted-foreground" }, "Inference host (the OpenAI-compatible base URL)"),
          /* @__PURE__ */ React.createElement("input", {
            className: "w-full rounded-md border bg-transparent px-2 py-1 text-sm",
            value: host,
            onChange: (e) => setHost(e.target.value),
            placeholder: "https://hyper.charm.land/v1 (default)"
          })),
        /* @__PURE__ */ React.createElement("label", { className: "text-sm space-y-1 block" },
          /* @__PURE__ */ React.createElement("span", { className: "text-muted-foreground" }, "API key ", keySet && /* @__PURE__ */ React.createElement("span", { className: "text-green-600" }, "(a custom key is set)")),
          /* @__PURE__ */ React.createElement("input", {
            className: "w-full rounded-md border bg-transparent px-2 py-1 text-sm",
            type: "password",
            value: apiKey,
            onChange: (e) => setApiKey(e.target.value),
            placeholder: keySet ? "leave blank to keep the stored key" : "the Hyper default stands until set"
          })),
        /* @__PURE__ */ React.createElement("div", { className: "flex gap-2" },
          /* @__PURE__ */ React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy, onClick: saveInference }, busy ? "Saving…" : "Save"),
          keySet && /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy, onClick: clearKey }, "Clear key"),
          /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy, onClick: load }, "Refresh")),
        /* @__PURE__ */ React.createElement("div", { className: "rounded-md border p-4 space-y-2" },
          /* @__PURE__ */ React.createElement("div", { className: "text-sm font-medium" }, "Approved models",
            !curated && /* @__PURE__ */ React.createElement("span", { className: "text-muted-foreground font-normal" }, " — none curated; users see the built-in defaults")),
          curated && /* @__PURE__ */ React.createElement("div", { className: "flex flex-wrap gap-1" },
            models.map((m) => /* @__PURE__ */ React.createElement("span", { key: m, className: "inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-xs" },
              m,
              /* @__PURE__ */ React.createElement("button", { className: "text-muted-foreground hover:text-destructive", disabled: busy, onClick: () => saveModels(models.filter((x) => x !== m)), title: "remove" }, "×")))),
          /* @__PURE__ */ React.createElement("div", { className: "flex gap-2" },
            /* @__PURE__ */ React.createElement("input", {
              className: "flex-1 rounded-md border bg-transparent px-2 py-1 text-sm",
              value: newModel,
              onChange: (e) => setNewModel(e.target.value),
              onKeyDown: (e) => { if (e.key === "Enter") { e.preventDefault(); addModel(); } },
              placeholder: "model id on the provider (e.g. qwen3.8-flash)"
            }),
            /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || !newModel.trim(), onClick: addModel }, "Add")),
          models.length > 0 && /* @__PURE__ */ React.createElement("div", { className: "flex gap-2" },
            /* @__PURE__ */ React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy, onClick: () => saveModels(models) }, busy ? "Saving…" : "Save catalog"),
            /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy, onClick: () => saveModels([]) }, "Reset to defaults"))),
      ),
    );
  }
  (_a = window.__elementsPlugins) == null ? void 0 : _a.register("slopbot-ai-inference", InferencePlugin);
})(window.React);
