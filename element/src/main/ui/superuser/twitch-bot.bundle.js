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
    async function connect() {
      setBusy(true);
      setError(null);
      try {
        // The consent round-trip authenticates with the streamer's dashboard
        // session cookie (a bare navigation carries no Elements session
        // header) — check it BEFORE sending the browser to Twitch.
        const me = await fetch("/slop/api/me", { credentials: "include" });
        if (me.status === 401) throw new Error("log into the SlopBot dashboard in this browser first — the consent round-trip needs that session");
        // Fetch the Twitch authorize URL (built server-side: client id,
        // redirect, scopes, state) and walk the browser straight to Twitch.
        const res = await api("/slop/api/twitch/authorize-url");
        if (!res.ok) throw new Error(`could not build the authorize URL (${res.status})`);
        const data = await res.json();
        window.location.href = data.authorizeUrl;
      } catch (e) {
        setError(e.message);
        setBusy(false);
      }
    }
    const connected = status?.authorized;
    return /* @__PURE__ */ React.createElement("div", { className: "p-6 max-w-xl space-y-4" },
      /* @__PURE__ */ React.createElement("div", null,
        /* @__PURE__ */ React.createElement("h2", { className: "text-lg font-semibold" }, "Twitch bot (a second user)"),
        /* @__PURE__ */ React.createElement("p", { className: "text-sm text-muted-foreground" },
          "The bot is its own Twitch account — separate from yours and from the streamers it serves. Its credentials are what the worker pods use to post chat and listen to EventSub in each streamer's channel.")),
      loading ? /* @__PURE__ */ React.createElement("div", { className: "text-sm text-muted-foreground" }, "Loading…")
        : error ? /* @__PURE__ */ React.createElement("div", { className: "text-sm text-destructive" }, error)
        : /* @__PURE__ */ React.createElement(React.Fragment, null,
        /* @__PURE__ */ React.createElement("div", { className: "rounded-md border p-4 space-y-2" },
          /* @__PURE__ */ React.createElement("div", { className: "flex items-center gap-2" },
            connected
              ? /* @__PURE__ */ React.createElement("span", { className: "text-sm font-medium text-green-600" }, "● connected")
              : /* @__PURE__ */ React.createElement("span", { className: "text-sm text-muted-foreground" }, "○ not connected")),
          connected && /* @__PURE__ */ React.createElement("div", { className: "text-sm" },
            /* @__PURE__ */ React.createElement("span", { className: "text-muted-foreground" }, "Bot account: "),
            /* @__PURE__ */ React.createElement("span", { className: "font-medium" }, status.broadcasterLogin || "—")),
          connected && status.obtainedAt > 0 && /* @__PURE__ */ React.createElement("div", { className: "text-sm text-muted-foreground" },
            "Authorized ", new Date(status.obtainedAt).toLocaleString())),
        /* @__PURE__ */ React.createElement("div", { className: "flex gap-2" },
          connected
            ? /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy, onClick: disconnect }, busy ? "Disconnecting…" : "Disconnect bot")
            : /* @__PURE__ */ React.createElement("button", { className: btn("bg-primary text-primary-foreground hover:opacity-90"), disabled: busy, onClick: connect }, busy ? "Opening Twitch…" : "Connect bot"),
          /* @__PURE__ */ React.createElement("button", { className: btn("border hover:opacity-90"), disabled: busy || loading, onClick: load }, "Refresh")),
        !connected && /* @__PURE__ */ React.createElement("p", { className: "text-xs text-muted-foreground" },
          "Connect bot opens the Twitch consent screen — log in AS THE BOT'S account (the second user), not your own. Each streamer the bot serves must grant it moderator for the redemption/follow EventSub scopes to fire. The return trip validates the streamer's dashboard session — stay logged into the SlopBot dashboard in this browser, and make sure the instance's callback URL is registered in the Twitch developer console.")),
    );
  }
  (_a = window.__elementsPlugins) == null ? void 0 : _a.register("slopbot-ai-twitch-bot", TwitchBotPlugin);
})(window.React);
