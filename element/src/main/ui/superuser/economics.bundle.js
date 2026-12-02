(function(React) {
  "use strict";

  // The SlopBot Build Economics panel — ADMIN-ONLY. The full cost/metrics
  // analysis over the recorded builds (the driver reports the opencode
  // session's actuals per build via the builds.metrics MCP tool):
  //   • the per-model averages — the baseline-pricing view
  //   • the per-build records — the full token/cost detail
  // End users NEVER see any of this: the user-facing registry entry carries
  // only the total generation time (buildSeconds).

  function authHeaders() {
    var _a, _b;
    var token = ((_b = (_a = window.__elementsApiClient) == null ? void 0 : _a.getSessionToken) == null ? void 0 : _b.call(_a)) ?? null;
    var headers = { "Elements-SessionSecret": token ?? "" };
    if (!token) delete headers["Elements-SessionSecret"];
    return headers;
  }

  async function api(path) {
    return fetch(path, { credentials: "include", headers: authHeaders() });
  }

  function el(tag, props) {
    var children = Array.prototype.slice.call(arguments, 2);
    return React.createElement.apply(React, [tag, props || null].concat(children));
  }

  function money(v) {
    if (v == null) return "—";
    return "$" + Number(v).toFixed(4);
  }

  function secs(ms) {
    if (ms == null) return "—";
    var s = Number(ms) / 1000;
    return s >= 60 ? Math.floor(s / 60) + "m " + Math.round(s % 60) + "s" : s.toFixed(1) + "s";
  }

  function fmt(n) {
    if (n == null) return "—";
    return Number(n).toLocaleString();
  }

  function BuildEconomicsPlugin() {
    var state = React.useState({ rates: [], builds: [] });
    var data = state[0], setData = state[1];
    var errState = React.useState(null);
    var error = errState[0], setError = errState[1];
    var busyState = React.useState(false);
    var busy = busyState[0], setBusy = busyState[1];

    function load() {
      setBusy(true);
      Promise.all([
        api("/slop/api/admin/slop/model-rates").then(function(r) { return r.json(); }),
        api("/slop/api/admin/slop/build-metrics").then(function(r) { return r.json(); }),
      ]).then(function(results) {
        setData({ rates: results[0] || [], builds: (results[1] || []).slice().reverse() });
        setError(null);
      }).catch(function(e) {
        setError(String(e.message || e));
      }).finally(function() { setBusy(false); });
    }

    React.useEffect(function() { load(); }, []);

    var th = function(text, extra) {
      return el("th", { className: "text-left font-medium px-2 py-1.5", ...(extra || {}) }, text);
    };
    var td = function(text, extra) {
      return el("td", { className: "px-2 py-1.5", ...(extra || {}) }, text);
    };

    var rateRows = (data.rates || []).map(function(r) {
      return el("tr", { key: r.model, className: "border-t" },
        td(el("span", { className: "font-mono text-xs" }, r.model)),
        td(fmt(r.count)),
        td(secs(r.avgDurationMs)),
        td(secs(r.avgTotalMs)),
        td(money(r.avgCostUsd)),
        td(money(r.totalCostUsd)),
      );
    });

    var buildRows = (data.builds || []).map(function(b, i) {
      return el("tr", { key: (b.name || "") + i, className: "border-t" },
        td(el("span", { className: "font-mono text-xs" }, (b.name || "").slice(0, 34))),
        td(el("span", { className: "font-mono text-xs" }, b.model || "—")),
        td(secs(b.durationMs)),
        td(secs(b.totalMs)),
        td(fmt(b.tokensOut)),
        td(fmt((b.tokensIn || 0) + (b.tokensOut || 0) + (b.tokensReasoning || 0))),
        td(money(b.costUsd)),
      );
    });

    return el("div", { className: "p-6 space-y-6" },
      el("div", { className: "flex items-center justify-between" },
        el("h1", { className: "text-lg font-semibold" }, "SlopBot — Build Economics"),
        el("button", { className: "px-3 py-1.5 rounded-md border text-sm", onClick: load, disabled: busy },
          busy ? "loading…" : "refresh"),
      ),
      el("p", { className: "text-sm text-muted-foreground" },
        "Admin-only. End users see only the total generation time on each slop. The averages here are the baseline-pricing input (the cost per build per model)."),
      error && el("div", { className: "text-sm text-red-500" }, error),

      el("div", null,
        el("h2", { className: "font-semibold mb-2" }, "Per-model averages"),
        el("table", { className: "w-full text-sm" },
          el("thead", null, el("tr", null,
            th("model"), th("builds"), th("avg turn"), th("avg total wait"), th("avg cost"), th("total cost"))),
          el("tbody", null, rateRows),
        ),
      ),

      el("div", null,
        el("h2", { className: "font-semibold mb-2" }, "Builds"),
        el("table", { className: "w-full text-sm" },
          el("thead", null, el("tr", null,
            th("slop"), th("model"), th("turn"), th("total"), th("tokens out"), th("tokens total"), th("cost"))),
          el("tbody", null, buildRows.length ? buildRows : el("tr", null, td("no builds recorded yet — run a generate"))),
        ),
      ),
    );
  }

  window.__elementsPlugins = window.__elementsPlugins || { register: function() {} };
  window.__elementsPlugins.register("slopbot-ai-economics", BuildEconomicsPlugin);
})(window.React);
