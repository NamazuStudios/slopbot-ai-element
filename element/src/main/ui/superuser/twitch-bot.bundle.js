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
  function TwitchBotPlugin() {
    const [status, setStatus] = React.useState(null);
    const [error, setError] = React.useState(null);
    const [loading, setLoading] = React.useState(true);
    const [busy, setBusy] = React.useState(false);
    async function load() {
      setLoading(true);
      setError(null);
      try {
        const res = await api("/slop/api/twitch/status");
        if (res.status === 401) throw new Error("this panel session is not a SlopBot session — log in as the streamer's account");
        if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
        setStatus(await res.json());
      } catch (e) {
        setError(e.message);
      } finally {
        setLoading(false);
      }
    }
    React.useEffect(() => { load(); }, []);
    async function disconnect() {
      setBusy(true);
      setError(null);
      try {
        const res = await api("/slop/api/twitch/revoke", { method: "POST" });
        if (!res.ok) throw new Error(`${res.status} ${res.statusText}`);
        await load();
      } catch (e) {
        setError(e.message);
      } finally {
        setBusy(false);
      }
    }
    const connected = status?.authorized;
    return /* @__PURE__ */ React.createElement("div", { className: "p-6 max-w-xl space-y-4" },
      /* @__PURE__ */ React.createElement("div", null,
        /* @__PURE__ */ React.createElement("h2", { className: "text-lg font-semibold" }, "Twitch bot connection"),
        /* @__PURE__ */ React.createElement("p", { className: "text-sm text-muted-foreground" },
          "The broadcaster's own Twitch credentials the worker pod posts chat and listens to EventSub with. One consent round-trip; revocable at any time.")),
      loading ? /* @__PURE__ */ React.createElement("div", { className: "text-sm text-muted-foreground" }, "Loading…")
        : error ? /* @__PURE__ */ React.createElement("div", { className: "text-sm text-destructive" }, error)
        : /* @__PURE__ */ React.createElement(React.Fragment, null,
        /* @__PURE__ */ React.createElement("div", { className: "rounded-md border p-4 space-y-2" },
          /* @__PURE__ */ React.createElement("div", { className: "flex items-center gap-2" },
            connected
              ? /* @__PURE__ */ React.createElement("span", { className: "text-sm font-medium text-green-600" }, "● connected")
              : /* @__PURE__ */ React.createElement("span", { className: "text-sm text-muted-foreground" }, "○ not connected")),
          connected && /* @__PURE__ */ React.createElement("div", { className: "text-sm" },
            /* @__PURE__ */ React.createElement("span", { className: "text-muted-foreground" }, "Broadcasting as: "),
            /* @__PURE__ */ React.createElement("span", { className: "font-medium" }, status.broadcasterLogin || "—")),
          connected && status.obtainedAt > 0 && /* @__PURE__ */ React.createElement("div", { className: "text-sm text-muted-foreground" },
            "Authorized ", new Date(status.obtainedAt).toLocaleString())),
        /* @__PURE__ */ React.createElement("div", { className: "flex gap-2" },
          connected
            ? /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy, onClick: disconnect }, busy ? "Disconnecting…" : "Disconnect bot")
            : /* @__PURE__ */ React.createElement("button", {
                className: btn("bg-primary text-primary-foreground hover:opacity-90"),
                onClick: () => { window.location.href = "/slop/api/twitch/authorize"; }
              }, "Connect bot"),
          /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || loading, onClick: load }, "Refresh")),
        !connected && /* @__PURE__ */ React.createElement("p", { className: "text-xs text-muted-foreground" },
          "The consent round-trip runs in this browser against the streamer's dashboard session — make sure you are logged into the SlopBot dashboard in the same browser before connecting. Twitch must also have this instance's callback URL registered.")),
    );
  }
  (_a = window.__elementsPlugins) == null ? void 0 : _a.register("slopbot-ai-twitch-bot", TwitchBotPlugin);
})(window.React);
