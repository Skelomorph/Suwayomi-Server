(function () {
  "use strict";
  if (window.__suwayomiThrottleWidgetLoaded) return;
  window.__suwayomiThrottleWidgetLoaded = true;

  var CARD_ID = "suwayomi-throttle-widget";
  var STATUS_URL = "/throttle-status.json";
  var REFRESH_MS = 15000;
  var STALE_AFTER_S = 180;
  var lastStatus = null;
  var lastFetchAt = 0;
  var fetchInFlight = false;
  var fetchError = null;
  var card = null;
  var refs = {};
  var lastThemeAt = 0;
  var resetInfo = "";

  var CSS =
    "#suwayomi-throttle-widget{" +
      "--stw-bg:#0f1322;--stw-fg:#fff;--stw-muted:rgba(255,255,255,.66);" +
      "--stw-border:rgba(255,255,255,.10);--stw-track:rgba(255,255,255,.10);" +
      "--stw-tile:rgba(255,255,255,.04);--stw-accent:#7c8cff;" +
      "--stw-ok:#4ade80;--stw-warn:#fbbf24;--stw-bad:#f87171;" +
      "margin:14px 16px 10px 16px;padding:14px 16px 12px;border:1px solid var(--stw-border);" +
      "border-radius:8px;background:var(--stw-bg);color:var(--stw-fg);box-sizing:border-box;" +
      "font-family:inherit;line-height:1.35;text-align:left;}" +
    "#suwayomi-throttle-widget *{box-sizing:border-box;}" +
    "#suwayomi-throttle-widget .stw-head{display:flex;align-items:center;justify-content:space-between;" +
      "gap:10px;margin-bottom:10px;flex-wrap:wrap;}" +
    "#suwayomi-throttle-widget .stw-title{font-size:15px;font-weight:600;letter-spacing:.01em;}" +
    "#suwayomi-throttle-widget .stw-chip{font-size:11px;font-weight:600;padding:3px 9px;border-radius:999px;" +
      "white-space:nowrap;background:var(--stw-track);color:var(--stw-muted);}" +
    "#suwayomi-throttle-widget .stw-chip.ok{color:var(--stw-ok);background:rgba(74,222,128,.16);}" +
    "#suwayomi-throttle-widget .stw-chip.warn{color:var(--stw-warn);background:rgba(251,191,36,.18);}" +
    "#suwayomi-throttle-widget .stw-chip.off{color:var(--stw-bad);background:rgba(248,113,113,.16);}" +
    "#suwayomi-throttle-widget .stw-grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px;}" +
    "#suwayomi-throttle-widget .stw-subhead{font-size:10.5px;text-transform:uppercase;letter-spacing:.07em;" +
      "color:var(--stw-muted);font-weight:600;margin:12px 0 6px;}" +
    "#suwayomi-throttle-widget .stw-archive-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px;}" +
    "#suwayomi-throttle-widget .stw-tile{background:var(--stw-tile);border:1px solid var(--stw-border);" +
      "border-radius:6px;padding:10px 12px;min-width:0;}" +
    "#suwayomi-throttle-widget .stw-tile.stw-mini{padding:8px 10px;}" +
    "#suwayomi-throttle-widget .stw-label{font-size:10.5px;text-transform:uppercase;letter-spacing:.07em;" +
      "color:var(--stw-muted);font-weight:600;}" +
    "#suwayomi-throttle-widget .stw-value{font-size:26px;font-weight:600;line-height:1.15;margin-top:4px;" +
      "display:flex;flex-wrap:wrap;align-items:baseline;gap:2px 8px;}" +
    "#suwayomi-throttle-widget .stw-mini .stw-value{font-size:20px;margin-top:2px;}" +
    "#suwayomi-throttle-widget .stw-unit{font-size:12px;font-weight:400;color:var(--stw-muted);line-height:1.3;}" +
    "#suwayomi-throttle-widget .stw-mini .stw-unit{font-size:11px;}" +
    "#suwayomi-throttle-widget .stw-bar{height:6px;border-radius:3px;background:var(--stw-track);margin-top:8px;overflow:hidden;}" +
    "#suwayomi-throttle-widget .stw-fill{height:100%;width:0;border-radius:3px;background:var(--stw-accent);transition:width .4s ease;}" +
    "#suwayomi-throttle-widget .stw-fill.stw-warn{background:var(--stw-warn);}" +
    "#suwayomi-throttle-widget .stw-sub{font-size:12px;color:var(--stw-muted);margin-top:6px;overflow-wrap:anywhere;white-space:pre-line;}" +
    "#suwayomi-throttle-widget .stw-mini .stw-sub{font-size:11px;margin-top:4px;}" +
    "#suwayomi-throttle-widget .stw-foot{display:flex;flex-wrap:wrap;justify-content:space-between;gap:4px 14px;" +
      "font-size:12px;color:var(--stw-muted);margin-top:10px;padding-top:8px;border-top:1px solid var(--stw-border);}" +
    "#suwayomi-throttle-widget .stw-stale{color:var(--stw-warn);}" +
    "#suwayomi-throttle-widget .stw-history{margin-top:10px;font-size:12px;}" +
    "#suwayomi-throttle-widget .stw-history summary{cursor:pointer;color:var(--stw-muted);font-weight:600;" +
      "user-select:none;outline:none;}" +
    "#suwayomi-throttle-widget .stw-history-wrap{overflow-x:auto;margin-top:6px;}" +
    "#suwayomi-throttle-widget .stw-history table{width:100%;border-collapse:collapse;font-size:11px;min-width:430px;}" +
    "#suwayomi-throttle-widget .stw-history th{font-weight:600;color:var(--stw-muted);text-align:right;" +
      "padding:3px 4px;border-bottom:1px solid var(--stw-border);white-space:nowrap;}" +
    "#suwayomi-throttle-widget .stw-history th:first-child,#suwayomi-throttle-widget .stw-history td:first-child{text-align:left;}" +
    "#suwayomi-throttle-widget .stw-history td{text-align:right;padding:3px 4px;border-bottom:1px solid var(--stw-border);" +
      "white-space:nowrap;font-variant-numeric:tabular-nums;}" +
    "@media (max-width:640px){#suwayomi-throttle-widget .stw-grid{grid-template-columns:1fr;}" +
      "#suwayomi-throttle-widget .stw-archive-grid{grid-template-columns:repeat(2,minmax(0,1fr));}}";

  function injectStyles() {
    if (document.getElementById("suwayomi-throttle-widget-style")) return;
    var style = document.createElement("style");
    style.id = "suwayomi-throttle-widget-style";
    style.textContent = CSS;
    (document.head || document.documentElement).appendChild(style);
  }

  function parseRgb(str) {
    if (!str) return null;
    var m = String(str).match(/rgba?\(\s*([\d.]+)[,\s]+([\d.]+)[,\s]+([\d.]+)/i);
    if (!m) return null;
    return [Math.round(+m[1]), Math.round(+m[2]), Math.round(+m[3])];
  }

  function mixRgb(rgb, toward, amount) {
    return "rgb(" + rgb.map(function (v, i) {
      return Math.round(v + (toward[i] - v) * amount);
    }).join(",") + ")";
  }

  function luminance(rgb) {
    return 0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2];
  }

  function applyTheme() {
    if (!card) return;
    var bodyCs = getComputedStyle(document.body);
    var bg = parseRgb(bodyCs.backgroundColor) || [3, 5, 12];
    var fg = parseRgb(bodyCs.color) || [255, 255, 255];
    var dark = luminance(bg) < 128;
    var cardBg = mixRgb(bg, dark ? [255, 255, 255] : [0, 0, 0], dark ? 0.07 : 0.04);
    var accent = null;
    var candidates = [".MuiLinearProgress-bar", ".MuiButton-containedPrimary", ".MuiTab-root[aria-selected=\"true\"]"];
    for (var i = 0; i < candidates.length && !accent; i++) {
      var el = document.querySelector(candidates[i]);
      if (el) {
        var c = parseRgb(getComputedStyle(el).backgroundColor);
        if (c && !(c[0] === 0 && c[1] === 0 && c[2] === 0)) accent = "rgb(" + c.join(",") + ")";
      }
    }
    if (!accent) accent = dark ? "#7c8cff" : "#4f46e5";
    card.style.setProperty("--stw-bg", cardBg);
    card.style.setProperty("--stw-fg", "rgb(" + fg.join(",") + ")");
    card.style.setProperty("--stw-muted", dark ? "rgba(255,255,255,.66)" : "rgba(0,0,0,.62)");
    card.style.setProperty("--stw-border", dark ? "rgba(255,255,255,.10)" : "rgba(0,0,0,.12)");
    card.style.setProperty("--stw-track", dark ? "rgba(255,255,255,.10)" : "rgba(0,0,0,.10)");
    card.style.setProperty("--stw-tile", dark ? "rgba(255,255,255,.04)" : "rgba(0,0,0,.03)");
    card.style.setProperty("--stw-accent", accent);
    card.style.setProperty("--stw-ok", dark ? "#4ade80" : "#15803d");
    card.style.setProperty("--stw-warn", dark ? "#fbbf24" : "#b45309");
    card.style.setProperty("--stw-bad", dark ? "#f87171" : "#b91c1c");
    card.classList.toggle("stw-light", !dark);
  }

  function buildCard() {
    var el = document.createElement("section");
    el.id = CARD_ID;
    el.setAttribute("role", "region");
    el.setAttribute("aria-label", "Download and archive status");
    el.innerHTML =
      '<div class="stw-head"><div class="stw-title">Downloads &amp; archive</div>' +
      '<span class="stw-chip" data-el="chip">Loading…</span></div>' +
      '<div class="stw-grid">' +
        '<div class="stw-tile">' +
          '<div class="stw-label">Downloaded total</div>' +
          '<div class="stw-value"><span data-el="todayTotal">—</span>' +
          '<span class="stw-unit">chapters</span></div>' +
          '<div class="stw-sub" data-el="todaySub">—</div>' +
        '</div>' +
        '<div class="stw-tile">' +
          '<div class="stw-label">Local chapters</div>' +
          '<div class="stw-value"><span data-el="localChapters">—</span>' +
          '<span class="stw-unit">on server</span></div>' +
          '<div class="stw-sub" data-el="localSub">—</div>' +
        '</div>' +
        '<div class="stw-tile">' +
          '<div class="stw-label">Free space</div>' +
          '<div class="stw-value"><span data-el="freeSpace">—</span>' +
          '<span class="stw-unit">GiB free</span></div>' +
          '<div class="stw-bar"><div class="stw-fill" data-el="storageBar"></div></div>' +
          '<div class="stw-sub" data-el="freeSub">—</div>' +
        '</div>' +
      '</div>' +
      '<div class="stw-subhead">Archive activity</div>' +
      '<div class="stw-archive-grid">' +
        '<div class="stw-tile stw-mini">' +
          '<div class="stw-label">Archived</div>' +
          '<div class="stw-value"><span data-el="archiveEntries">—</span></div>' +
          '<div class="stw-sub" data-el="archivedSub">—</div>' +
        '</div>' +
        '<div class="stw-tile stw-mini">' +
          '<div class="stw-label">Unarchived</div>' +
          '<div class="stw-value"><span data-el="unarchivedTotal">—</span></div>' +
          '<div class="stw-sub" data-el="unarchivedSub">—</div>' +
        '</div>' +
        '<div class="stw-tile stw-mini">' +
          '<div class="stw-label">Purged</div>' +
          '<div class="stw-value"><span data-el="purgedTotal">—</span></div>' +
          '<div class="stw-sub" data-el="purgedSub">—</div>' +
        '</div>' +
        '<div class="stw-tile stw-mini">' +
          '<div class="stw-label">Repurged</div>' +
          '<div class="stw-value"><span data-el="repurgedTotal">—</span></div>' +
          '<div class="stw-sub" data-el="repurgedSub">—</div>' +
        '</div>' +
      '</div>' +
      '<details class="stw-history"><summary>Cumulative history</summary>' +
        '<div class="stw-history-wrap"><table>' +
          '<thead><tr><th>Period</th><th>Downloaded</th><th>Archived</th><th>Unarchived</th><th>Purged</th><th>Repurged</th></tr></thead>' +
          '<tbody data-el="historyBody"></tbody>' +
        '</table></div>' +
      '</details>' +
      '<div class="stw-sub" data-el="sources" style="display:none"></div>' +
      '<div class="stw-foot"><span data-el="queue">-</span><span data-el="reset">-</span><span data-el="updated">-</span></div>';
    refs = {};
    Array.prototype.forEach.call(el.querySelectorAll("[data-el]"), function (n) {
      refs[n.getAttribute("data-el")] = n;
    });
    return el;
  }

  function fmtInt(n) {
    n = Number(n);
    if (!isFinite(n)) n = 0;
    return Math.round(n).toLocaleString("en-US");
  }

  function fmtAgo(sec) {
    if (sec < 5) return "just now";
    if (sec < 60) return sec + "s ago";
    var m = Math.floor(sec / 60);
    if (m < 60) return m + "m ago";
    var h = Math.floor(m / 60);
    return h + "h " + String(m % 60).padStart(2, "0") + "m ago";
  }

  var distToken = null;
  var distTimer = null;
  var distData = null;
  var distError = null;
  var distLoading = false;
  var distLastFetch = 0;
  var distOverlay = null;
  var distRefs = {};
  var distTheme = null;

  function parseStoredToken(raw) {
    if (!raw) return null;
    try {
      var v = JSON.parse(raw);
      if (typeof v === "string") return v;
      if (v && typeof v.value === "string") return v.value;
      if (v && typeof v.token === "string") return v.token;
    } catch (e) {}
    return String(raw);
  }

  function storedRefreshToken() {
    try {
      return (
        parseStoredToken(localStorage.getItem("suwayomi_webui__auth-refresh-token")) ||
        parseStoredToken(localStorage.getItem("auth-refresh-token"))
      );
    } catch (e) {
      return null;
    }
  }

  function refreshAccessToken() {
    var refresh = storedRefreshToken();
    if (!refresh) return Promise.resolve(null);
    return fetch("/api/graphql", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        query: "mutation($t:String!){refreshToken(input:{refreshToken:$t}){accessToken}}",
        variables: { t: refresh },
      }),
    })
      .then(function (r) { return r.json(); })
      .then(function (j) {
        var tok = j && j.data && j.data.refreshToken && j.data.refreshToken.accessToken;
        if (tok) distToken = tok;
        return tok || null;
      })
      .catch(function () { return null; });
  }

  function distFetchJson(path, forceToken) {
    var run = function () {
      var headers = {};
      if (distToken) headers.Authorization = "Bearer " + distToken;
      return fetch(path, { headers: headers, cache: "no-store" });
    };
    var ensureToken = function () {
      if (forceToken) return refreshAccessToken();
      if (distToken) return Promise.resolve(distToken);
      if (storedRefreshToken()) return refreshAccessToken();
      return Promise.resolve(null);
    };
    return ensureToken()
      .then(function () { return run(); })
      .then(function (r) {
        if (r.status === 401 && !forceToken) {
          return refreshAccessToken().then(function () { return run(); });
        }
        return r;
      })
      .then(function (r) {
        if (!r.ok) throw new Error("HTTP " + r.status);
        return r.json();
      });
  }

  function distBytes(n) {
    n = Number(n) || 0;
    if (n >= 1073741824) return (n / 1073741824).toFixed(2) + " GiB";
    if (n >= 1048576) return (n / 1048576).toFixed(1) + " MiB";
    if (n >= 1024) return (n / 1024).toFixed(1) + " KiB";
    return n + " B";
  }

  function distFmtTime(iso) {
    try {
      var d = new Date(iso);
      return d.toLocaleTimeString("en-US", { hour: "numeric", minute: "2-digit", second: "2-digit", hour12: false });
    } catch (e) { return String(iso || ""); }
  }

  function distAgo(ms) {
    ms = Math.max(0, Number(ms) || 0);
    if (ms < 1000) return Math.round(ms) + " ms";
    if (ms < 60000) return (ms / 1000).toFixed(1) + " s";
    return Math.floor(ms / 60000) + "m " + String(Math.floor((ms % 60000) / 1000)).padStart(2, "0") + "s";
  }

  function distThemeColors() {
    var bodyCs = getComputedStyle(document.body);
    var bg = parseRgb(bodyCs.backgroundColor) || [12, 14, 22];
    var fg = parseRgb(bodyCs.color) || [235, 238, 245];
    var dark = luminance(bg) < 128;
    var accent = null;
    var candidates = [".MuiTab-root[aria-selected=\"true\"]", ".MuiButton-containedPrimary", ".MuiLinearProgress-bar"];
    for (var i = 0; i < candidates.length && !accent; i++) {
      var el = document.querySelector(candidates[i]);
      if (el) {
        var c = parseRgb(getComputedStyle(el).backgroundColor);
        if (c && !(c[0] === 0 && c[1] === 0 && c[2] === 0)) accent = "rgb(" + c.join(",") + ")";
      }
    }
    if (!accent) accent = dark ? "#7c8cff" : "#4f46e5";
    return {
      bg: "rgb(" + bg.join(",") + ")",
      card: mixRgb(bg, dark ? [255, 255, 255] : [0, 0, 0], dark ? 0.07 : 0.04),
      fg: "rgb(" + fg.join(",") + ")",
      muted: dark ? "rgba(255,255,255,.64)" : "rgba(0,0,0,.62)",
      border: dark ? "rgba(255,255,255,.11)" : "rgba(0,0,0,.13)",
      tile: dark ? "rgba(255,255,255,.035)" : "rgba(0,0,0,.03)",
      accent: accent,
      ok: dark ? "#4ade80" : "#15803d",
      warn: dark ? "#fbbf24" : "#b45309",
      bad: dark ? "#f87171" : "#b91c1c",
    };
  }

  function distInjectStyle() {
    if (document.getElementById("suwayomi-mod-dist-style")) return;
    var style = document.createElement("style");
    style.id = "suwayomi-mod-dist-style";
    style.textContent =
      "#suwayomi-mod-dist-overlay{position:fixed;top:0;right:0;bottom:0;left:0;z-index:1400;" +
        "background:var(--sd-bg);color:var(--sd-fg);overflow:auto;padding:22px 28px 40px 28px;box-sizing:border-box;" +
        "font-family:system-ui,Segoe UI,Roboto,sans-serif;line-height:1.4;}" +
      "#suwayomi-mod-dist-overlay *{box-sizing:border-box;}" +
      "#suwayomi-mod-dist-overlay .sd-head{display:flex;justify-content:space-between;align-items:flex-start;gap:16px;flex-wrap:wrap;margin-bottom:18px;}" +
      "#suwayomi-mod-dist-overlay h2{margin:0;font-size:24px;font-weight:600;letter-spacing:.01em;}" +
      "#suwayomi-mod-dist-overlay .sd-sub{color:var(--sd-muted);font-size:13px;margin-top:4px;}" +
      "#suwayomi-mod-dist-overlay .sd-actions{display:flex;align-items:center;gap:8px;flex-wrap:wrap;}" +
      "#suwayomi-mod-dist-overlay button{background:var(--sd-tile);color:var(--sd-fg);border:1px solid var(--sd-border);" +
        "border-radius:7px;padding:7px 13px;font:inherit;font-size:13px;cursor:pointer;}" +
      "#suwayomi-mod-dist-overlay button:hover{border-color:var(--sd-accent);}" +
      "#suwayomi-mod-dist-overlay button.sd-primary{background:var(--sd-accent);border-color:var(--sd-accent);color:#fff;}" +
      "#suwayomi-mod-dist-overlay .sd-meta{color:var(--sd-muted);font-size:12px;}" +
      "#suwayomi-mod-dist-overlay .sd-cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:10px;margin-bottom:18px;}" +
      "#suwayomi-mod-dist-overlay .sd-card{background:var(--sd-card);border:1px solid var(--sd-border);border-radius:9px;padding:11px 14px;min-width:0;}" +
      "#suwayomi-mod-dist-overlay .sd-label{font-size:10.5px;text-transform:uppercase;letter-spacing:.07em;color:var(--sd-muted);font-weight:600;}" +
      "#suwayomi-mod-dist-overlay .sd-value{font-size:24px;font-weight:600;margin-top:3px;font-variant-numeric:tabular-nums;}" +
      "#suwayomi-mod-dist-overlay .sd-section{font-size:13px;font-weight:600;letter-spacing:.04em;text-transform:uppercase;color:var(--sd-muted);margin:18px 0 8px;}" +
      "#suwayomi-mod-dist-overlay .sd-devices{display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:10px;}" +
      "#suwayomi-mod-dist-overlay .sd-device{background:var(--sd-card);border:1px solid var(--sd-border);border-radius:9px;padding:12px 14px;}" +
      "#suwayomi-mod-dist-overlay .sd-device-head{display:flex;justify-content:space-between;gap:8px;align-items:center;}" +
      "#suwayomi-mod-dist-overlay .sd-device-name{font-weight:600;font-size:14px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;}" +
      "#suwayomi-mod-dist-overlay .sd-chip{font-size:10.5px;font-weight:600;padding:2px 8px;border-radius:999px;background:var(--sd-tile);color:var(--sd-muted);white-space:nowrap;}" +
      "#suwayomi-mod-dist-overlay .sd-chip.ok{color:var(--sd-ok);} .sd-chip.bad{color:var(--sd-bad);} .sd-chip.warn{color:var(--sd-warn);}" +
      "#suwayomi-mod-dist-overlay .sd-device-line{font-size:12px;color:var(--sd-muted);margin-top:5px;overflow-wrap:anywhere;}" +
      "#suwayomi-mod-dist-overlay .sd-bar{height:5px;border-radius:3px;background:var(--sd-tile);margin-top:7px;overflow:hidden;}" +
      "#suwayomi-mod-dist-overlay .sd-fill{height:100%;background:var(--sd-accent);border-radius:3px;}" +
      "#suwayomi-mod-dist-overlay .sd-table-wrap{background:var(--sd-card);border:1px solid var(--sd-border);border-radius:9px;overflow:auto;}" +
      "#suwayomi-mod-dist-overlay table{width:100%;border-collapse:collapse;font-size:12.5px;min-width:760px;}" +
      "#suwayomi-mod-dist-overlay th{position:sticky;top:0;background:var(--sd-card);text-align:left;padding:8px 10px;color:var(--sd-muted);font-weight:600;border-bottom:1px solid var(--sd-border);white-space:nowrap;}" +
      "#suwayomi-mod-dist-overlay td{padding:7px 10px;border-bottom:1px solid var(--sd-border);white-space:nowrap;}" +
      "#suwayomi-mod-dist-overlay tr:last-child td{border-bottom:none;}" +
      "#suwayomi-mod-dist-overlay .sd-num{font-variant-numeric:tabular-nums;text-align:right;}" +
      "#suwayomi-mod-dist-overlay .sd-ok{color:var(--sd-ok);} #suwayomi-mod-dist-overlay .sd-bad{color:var(--sd-bad);} #suwayomi-mod-dist-overlay .sd-warn{color:var(--sd-warn);}" +
      "#suwayomi-mod-dist-overlay .sd-empty{color:var(--sd-muted);font-size:13px;padding:14px;}" +
      "#suwayomi-mod-dist-overlay .sd-note{color:var(--sd-muted);font-size:11.5px;margin-top:8px;}" +
      "@media(max-width:760px){#suwayomi-mod-dist-overlay{left:0 !important;padding:14px;}}";
    (document.head || document.documentElement).appendChild(style);
  }

  function distBuildOverlay() {
    distInjectStyle();
    var el = document.createElement("section");
    el.id = "suwayomi-mod-dist-overlay";
    el.setAttribute("role", "region");
    el.setAttribute("aria-label", "Distribution — transfers to devices");
    el.innerHTML =
      '<div class="sd-head">' +
        '<div><h2>Distribution</h2><div class="sd-sub">Live page transfers and device sync activity from this server</div></div>' +
        '<div class="sd-actions"><span class="sd-meta" data-d="meta">Loading…</span>' +
        '<button data-d="close">Close</button><button class="sd-primary" data-d="refresh">Refresh</button></div>' +
      '</div>' +
      '<div class="sd-cards" data-d="cards"></div>' +
      '<div class="sd-section">Devices</div>' +
      '<div class="sd-devices" data-d="devices"></div>' +
      '<div class="sd-section">Active page transfers</div>' +
      '<div class="sd-table-wrap"><table><thead><tr><th>Started</th><th>Device</th><th>Manga</th><th>Chapter / Page</th><th>Route</th><th>Elapsed</th></tr></thead><tbody data-d="active"></tbody></table></div>' +
      '<div class="sd-section">Recent sends &amp; archive activity</div>' +
      '<div class="sd-table-wrap"><table><thead><tr><th>Time</th><th>Kind</th><th>Device</th><th>Manga</th><th>Chapter / Page</th><th>Route</th><th>Status</th><th>Bytes</th><th>Duration</th><th>Detail</th></tr></thead><tbody data-d="recent"></tbody></table></div>' +
      '<div class="sd-note">Routes: local = server downloads folder; archive restored = restored from host archive; source online = fetched from the source. Archive restores with no device belong to the server download queue; page sends show the requesting device from Tsumiru Mod clients.</div>';
    distRefs = {};
    Array.prototype.forEach.call(el.querySelectorAll("[data-d]"), function (n) {
      distRefs[n.getAttribute("data-d")] = n;
    });
    distRefs.refresh.addEventListener("click", function () { distLoad(true); });
    distRefs.close.addEventListener("click", closeDistributionPage);
    return el;
  }

  function distFmtDevice(e) {
    var name = e.deviceName || e.deviceId;
    if (name) return name;
    if (e.kind === "archive_restore") return "Server queue";
    return "Unknown device";
  }

  function distStatusClass(status) {
    if (status === "served" || status === "restored" || status === "ok") return "sd-ok";
    if (status === "not_archived") return "sd-warn";
    return "sd-bad";
  }

  function distRouteLabel(route) {
    if (route === "local") return "Local";
    if (route === "archive_restored") return "Archive restored";
    if (route === "source_online") return "Source online";
    return route ? String(route) : "—";
  }

  function distRender() {
    if (!distOverlay || !distOverlay.isConnected) return;
    var c = distTheme || distThemeColors();
    distOverlay.style.setProperty("--sd-bg", c.bg);
    distOverlay.style.setProperty("--sd-card", c.card);
    distOverlay.style.setProperty("--sd-fg", c.fg);
    distOverlay.style.setProperty("--sd-muted", c.muted);
    distOverlay.style.setProperty("--sd-border", c.border);
    distOverlay.style.setProperty("--sd-tile", c.tile);
    distOverlay.style.setProperty("--sd-accent", c.accent);
    distOverlay.style.setProperty("--sd-ok", c.ok);
    distOverlay.style.setProperty("--sd-warn", c.warn);
    distOverlay.style.setProperty("--sd-bad", c.bad);
    if (!distData) {
      distRefs.meta.textContent = distLoading ? "Loading…" : (distError || "Waiting for data…");
      return;
    }
    var d = distData.distribution || {};
    var counters = d.counters || {};
    var cache = distData.archiveCache || {};
    var devices = distData.devices || [];
    var active = d.active || [];
    var recent = (d.recent || []).slice().reverse();
    var online = devices.filter(function (x) { return x.online === true; }).length;
    distRefs.meta.textContent = (distError ? "Refresh error: " + distError + " · " : "") +
      "Updated " + distFmtTime(d.serverTime || new Date().toISOString());
    var cards = [
      ["Active transfers", counters.activeTransfers || active.length || 0],
      ["Devices online", online + " / " + devices.length],
      ["Pages served", fmtInt(counters.pagesServed)],
      ["Data served", distBytes(counters.bytesServed)],
      ["Page errors", fmtInt(counters.pageErrors)],
      ["Local pages", fmtInt(counters.localPages)],
      ["Archive-restored pages", fmtInt(counters.archiveRestoredPages)],
      ["Source-online pages", fmtInt(counters.sourceOnlinePages)],
      ["Archive restores", fmtInt(counters.archiveRestores)],
      ["Archive misses", fmtInt(counters.archiveRestoreMisses)],
      ["Restore errors", fmtInt(counters.archiveRestoreErrors)],
      ["Cache evictions", fmtInt(cache.evictionsTotal)],
      ["Cache evicted", distBytes(cache.evictedBytesTotal)],
      ["Cache free", typeof cache.freeBytes === "number" ? distBytes(cache.freeBytes) : "—"],
    ];
    while (distRefs.cards.firstChild) distRefs.cards.removeChild(distRefs.cards.firstChild);
    cards.forEach(function (kv) {
      var card = document.createElement("div");
      card.className = "sd-card";
      var l = document.createElement("div");
      l.className = "sd-label";
      l.textContent = kv[0];
      var v = document.createElement("div");
      v.className = "sd-value";
      v.textContent = String(kv[1]);
      card.appendChild(l); card.appendChild(v); distRefs.cards.appendChild(card);
    });
    // Devices
    while (distRefs.devices.firstChild) distRefs.devices.removeChild(distRefs.devices.firstChild);
    if (!devices.length) {
      var emptyD = document.createElement("div");
      emptyD.className = "sd-empty";
      emptyD.textContent = "No devices have synced their state yet.";
      distRefs.devices.appendChild(emptyD);
    }
    devices.forEach(function (dev) {
      var box = document.createElement("div");
      box.className = "sd-device";
      var head = document.createElement("div");
      head.className = "sd-device-head";
      var nm = document.createElement("div");
      nm.className = "sd-device-name";
      nm.textContent = dev.name || "Device";
      var chip = document.createElement("span");
      chip.className = "sd-chip " + (dev.online === true ? "ok" : "bad");
      chip.textContent = dev.online === true ? "Online" : "Offline";
      head.appendChild(nm); head.appendChild(chip); box.appendChild(head);
      var lines = [];
      lines.push("Downloaded " + fmtInt((dev.downloadedChapterIds || []).length) +
        " · Queued " + fmtInt((dev.queuedChapterIds || []).length) +
        " · Downloading " + fmtInt((dev.downloadingChapterIds || []).length) +
        " · Failed " + fmtInt((dev.failedChapterIds || []).length));
      if (dev.currentChapterName) {
        var pct = typeof dev.currentProgress === "number" ? " (" + Math.round(dev.currentProgress * 100) + "%)" : "";
        lines.push("Current: " + dev.currentChapterName + pct);
      }
      if (typeof dev.storageUsedBytes === "number") {
        lines.push("Storage: " + distBytes(dev.storageUsedBytes) +
          (typeof dev.storageFreeBytes === "number" ? " used · " + distBytes(dev.storageFreeBytes) + " free" : " used") +
          (typeof dev.storageTotalBytes === "number" && dev.storageTotalBytes > 0 ? " · " + distBytes(dev.storageTotalBytes) + " total" : ""));
      }
      if (dev.lastError) lines.push("Last error: " + dev.lastError);
      if (dev.clientVersion) lines.push("Client: " + dev.clientVersion);
      if (dev.updatedAt) lines.push("Last seen: " + dev.updatedAt);
      lines.forEach(function (line) {
        var p = document.createElement("div");
        p.className = "sd-device-line";
        p.textContent = line;
        box.appendChild(p);
      });
      if (typeof dev.currentProgress === "number" && dev.currentChapterName) {
        var bar = document.createElement("div");
        bar.className = "sd-bar";
        var fill = document.createElement("div");
        fill.className = "sd-fill";
        fill.style.width = Math.max(0, Math.min(100, dev.currentProgress * 100)).toFixed(1) + "%";
        bar.appendChild(fill); box.appendChild(bar);
      }
      distRefs.devices.appendChild(box);
    });
    // Active
    while (distRefs.active.firstChild) distRefs.active.removeChild(distRefs.active.firstChild);
    if (!active.length) {
      var trE = document.createElement("tr");
      trE.innerHTML = '<td colspan="6" class="sd-empty">No page transfers in flight right now.</td>';
      distRefs.active.appendChild(trE);
    }
    active.forEach(function (a) {
      var tr = document.createElement("tr");
      var cells = [
        distFmtTime(a.startedAt),
        a.deviceName || a.deviceId || "Unknown device",
        String(a.mangaId ?? "-"),
        String((a.chapterIndex ?? "-") + " / " + (a.pageIndex ?? "-")),
        distRouteLabel(a.route),
        distAgo(a.elapsedMs),
      ];
      cells.forEach(function (txt) {
        var td = document.createElement("td");
        td.textContent = txt;
        tr.appendChild(td);
      });
      distRefs.active.appendChild(tr);
    });
    // Recent
    while (distRefs.recent.firstChild) distRefs.recent.removeChild(distRefs.recent.firstChild);
    if (!recent.length) {
      var trR = document.createElement("tr");
      trR.innerHTML = '<td colspan="10" class="sd-empty">No activity recorded since the server started.</td>';
      distRefs.recent.appendChild(trR);
    }
    recent.forEach(function (e) {
      var tr = document.createElement("tr");
      var kind = e.kind === "page" ? "Page send" : (e.kind === "archive_restore" ? "Archive restore" : String(e.kind || ""));
      var chapterPage = e.kind === "page"
        ? (e.chapterIndex ?? "-") + " / " + (e.pageIndex ?? "-")
        : (e.chapterId ?? "-");
      var cells = [
        distFmtTime(e.at),
        kind,
        distFmtDevice(e),
        String(e.mangaId ?? "-"),
        String(chapterPage),
        distRouteLabel(e.route),
        String(e.status || ""),
        e.kind === "page" ? distBytes(e.bytes) : "—",
        distAgo(e.durationMs),
        e.detail || "",
      ];
      cells.forEach(function (txt, idx) {
        var td = document.createElement("td");
        td.textContent = txt;
        if (idx === 6) td.className = distStatusClass(e.status);
        if (idx === 7 || idx === 8) td.className = "sd-num";
        tr.appendChild(td);
      });
      distRefs.recent.appendChild(tr);
    });
  }

  function distLoad(force) {
    if (distLoading) return;
    distLoading = true;
    if (distRefs.meta) distRefs.meta.textContent = "Loading…";
    distFetchJson("/api/v1/mod/distribution", !!force)
      .then(function (json) {
        distData = json;
        distError = null;
        distLastFetch = Date.now();
      })
      .catch(function (err) {
        distError = String((err && err.message) || err);
      })
      .then(function () {
        distLoading = false;
        distRender();
      });
  }

  function openDistributionPage(ev) {
    if (ev) ev.preventDefault();
    distTheme = distThemeColors();
    if (!distOverlay) distOverlay = distBuildOverlay();
    if (!distOverlay.isConnected) document.body.appendChild(distOverlay);
    var sidebar = document.querySelector('a[href$="/downloads"]');
    var ul = sidebar && sidebar.parentElement ? sidebar.parentElement : null;
    var left = 0;
    if (ul && window.innerWidth > 760) {
      var r = ul.getBoundingClientRect();
      if (r && r.right > 0 && r.right < window.innerWidth / 2) left = Math.round(r.right);
    }
    distOverlay.style.left = left + "px";
    distRender();
    distLoad(false);
    if (distTimer) clearInterval(distTimer);
    distTimer = setInterval(function () {
      if (distOverlay && distOverlay.isConnected) distLoad(false);
    }, 3000);
  }

  function closeDistributionPage() {
    if (distTimer) { clearInterval(distTimer); distTimer = null; }
    if (distOverlay && distOverlay.parentNode) distOverlay.parentNode.removeChild(distOverlay);
  }

  function ensureDistributionNavLink() {
    var existing = document.getElementById("suwayomi-mod-distribution-link");
    if (existing && existing.isConnected && existing.getAttribute("data-mod-version") === "2") return;
    if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
    var anchors = Array.prototype.slice.call(document.querySelectorAll("a[href]"));
    var anchor = null;
    for (var i = 0; i < anchors.length; i++) {
      var a = anchors[i];
      var href = a.getAttribute("href") || "";
      if (/\/downloads\/?$/.test(href) && a.offsetParent !== null) {
        anchor = a;
        break;
      }
    }
    if (!anchor) return;
    var clone = anchor.cloneNode(true);
    clone.id = "suwayomi-mod-distribution-link";
    clone.setAttribute("data-mod-version", "2");
    clone.setAttribute("href", "#");
    clone.setAttribute("title", "Distribution — transfers to devices");
    clone.setAttribute("aria-label", "Distribution");
    clone.classList.remove("Mui-selected");
    clone.removeAttribute("aria-current");
    var primary = clone.querySelector(".MuiListItemText-primary");
    if (primary) {
      primary.textContent = "Distribution";
    } else {
      clone.textContent = "Distribution";
    }
    var secondary = clone.querySelector(".MuiListItemText-secondary");
    if (secondary) secondary.remove();
    var badge = clone.querySelector(".MuiBadge-badge");
    if (badge) badge.remove();
    var path = clone.querySelector("svg path");
    if (path) path.setAttribute("d", "M2 21l21-9L2 3v7l15 2-15 2z");
    clone.addEventListener("click", openDistributionPage);
    if (anchor.parentNode) anchor.parentNode.insertBefore(clone, anchor.nextSibling);
  }

  function isDownloadsPage() {
    var p = location.pathname.replace(/\/+$/, "");
    return p === "/downloads" || /\/downloads$/.test(p);
  }

  function ensureMounted() {
    injectStyles();
    if (!isDownloadsPage()) {
      if (card && card.isConnected) card.remove();
      return false;
    }
    var main = document.querySelector("main");
    if (!main) return false;
    if (!card) card = buildCard();
    if (card.parentNode !== main || main.firstElementChild !== card) {
      main.insertBefore(card, main.firstChild);
      applyTheme();
      lastThemeAt = Date.now();
      if (!lastFetchAt) fetchStatus();
    }
    return true;
  }

  function fmtIn(sec) {
    sec = Math.max(0, Number(sec) || 0);
    if (sec < 60) return sec + "s";
    if (sec < 3600) return Math.floor(sec / 60) + "m";
    var h = Math.floor(sec / 3600);
    return h + "h " + String(Math.floor((sec % 3600) / 60)).padStart(2, "0") + "m";
  }

  function chipInfo(s) {
    if (!s.enabled) return ["Throttle off", "off"];
    if (s.queue_stalled) return ["Stalled - no recent downloads", "warn"];
    var reason = String(s.reason || "");
    if (reason.indexOf("daily-limit") === 0) return ["Paused — daily limit", "warn"];
    if (reason.indexOf("local-chapters-limit") === 0) return ["Paused — local chapter cap", "warn"];
    if (reason.indexOf("disk-guard") === 0) return ["Paused — storage full", "warn"];
    if (reason.indexOf("source-cooldown") === 0) return ["Waiting — source parked", "warn"];
    if (s.state === "STARTED") return [Number(s.queue_total) > 0 ? "Downloading" : "Running", "ok"];
    if (Number(s.queue_total) > 0) return ["Queued", "idle"];
    return ["Idle — queue empty", "idle"];
  }

  function render() {
    if (!card || !card.isConnected) return;
    var s = lastStatus;
    if (!s) {
      refs.chip.className = "stw-chip";
      refs.chip.textContent = "Waiting";
      refs.updated.textContent = fetchError ? "Status unavailable (" + fetchError + ")" : "Waiting for status…";
      refs.updated.className = "";
      return;
    }

    var chip = chipInfo(s);
    refs.chip.className = "stw-chip " + chip[1];
    refs.chip.textContent = chip[0];

    // Downloaded totals / today
    var backfill = Number(s.backfill_today) || 0;
    var recent = Number(s.recent_today) || 0;
    var dlTotal = Number(s.downloaded_total);
    if (!isFinite(dlTotal)) dlTotal = backfill + recent;
    var dlToday = Number(s.downloaded_today);
    if (!isFinite(dlToday)) dlToday = backfill + recent;
    refs.todayTotal.textContent = fmtInt(dlTotal);
    var localNew = s.local_new_chapters != null ? Number(s.local_new_chapters) : (Number(s.local_chapters) || 0);
    refs.todaySub.textContent = "+" + fmtInt(dlToday) + " today · " + fmtInt(localNew) + " local now";

    // Local chapters / queue
    var localCh = Number(s.local_chapters) || 0;
    var maxLocal = Number(s.max_local_chapters) || 0;
    refs.localChapters.textContent = fmtInt(localCh);
    var pending = Number(s.pending_total) || 0;
    refs.localSub.textContent = (maxLocal > 0 ? "of " + fmtInt(maxLocal) + " local cap · " : "") +
      fmtInt(Number(s.queue_total) || 0) + " in queue" +
      (pending > 0 ? " · " + fmtInt(pending) + " pending" : "") + " · " +
      fmtInt(Number(s.archive_packs) || 0) + " archive pack" + ((Number(s.archive_packs) || 0) === 1 ? "" : "s");

    // Free space
    var maxUsed = Number(s.max_used_gb) || 6.5;
    var usedDisk = Number(s.disk_used_gib) || 0;
    var free = Number(s.disk_free_gib) || 0;
    var totalVol = Number(s.volume_total_gib) || 0;
    refs.freeSpace.textContent = free.toFixed(2);
    var sBar = totalVol > 0 ? Math.min(100, (usedDisk / totalVol) * 100) : 0;
    refs.storageBar.style.width = sBar.toFixed(1) + "%";
    refs.storageBar.classList.toggle("stw-warn", free <= 1.0);
    refs.freeSub.textContent = usedDisk.toFixed(2) + " GiB used of " + totalVol.toFixed(1) + " GiB volume";

    // Archive counters (lifetime totals + today delta)
    var archivedTotal = Number(s.archived_added_total);
    if (!isFinite(archivedTotal)) archivedTotal = Number(s.archive_entries) || 0;
    refs.archiveEntries.textContent = fmtInt(archivedTotal);
    refs.archivedSub.textContent = "+" + fmtInt(Number(s.archived_added_today) || 0) + " today · " +
      fmtInt(Number(s.archive_entries) || 0) + " in archive";
    refs.unarchivedTotal.textContent = fmtInt(Number(s.unarchived_total) || 0);
    refs.unarchivedSub.textContent = "+" + fmtInt(Number(s.unarchived_today) || 0) + " today";
    refs.purgedTotal.textContent = fmtInt(Number(s.purged_total) || 0);
    refs.purgedSub.textContent = "+" + fmtInt(Number(s.purged_today) || 0) + " today";
    refs.repurgedTotal.textContent = fmtInt(Number(s.repurged_total) || 0);
    refs.repurgedSub.textContent = "+" + fmtInt(Number(s.repurged_today) || 0) + " today";
    renderHistory(s);

    // Queue + reset + updated footer
    var q = Number(s.queue_total) || 0;
    var pendingQ = Number(s.pending_total) || 0;
    var state = String(s.state || "").toLowerCase();
    var stateLabel = state === "started" ? "running" : state === "stopped" ? "stopped" : (state || "unknown");
    refs.queue.textContent = "Queue: " + fmtInt(q) + " chapter" + (q === 1 ? "" : "s") +
      (pendingQ > 0 ? " · " + fmtInt(pendingQ) + " pending" : "") +
      " · Downloader: " + stateLabel;
    // Per-source paused / parked states
    if (refs.sources) {
      var lines = [];
      (Array.isArray(s.paused_sources) ? s.paused_sources : []).forEach(function (p) {
        var until = String(p.pausedUntil || "").replace("T", " ").slice(0, 16);
        lines.push("Paused: " + (p.sourceName || p.sourceId) + " until " + until +
          " UTC · " + fmtInt(Number(p.pendingCount) || 0) + " pending" + (p.reason ? " · " + p.reason : ""));
      });
      (Array.isArray(s.source_parks) ? s.source_parks : []).forEach(function (p) {
        lines.push("Parked: " + (p.sourceName || p.kind || "source " + p.sourceId) + " – " +
          (p.message || ("HTTP " + (p.status || "?"))) +
          " · retry in " + fmtIn(Number(p.retryInS) || 0));
      });
      refs.sources.style.display = lines.length ? "" : "none";
      refs.sources.textContent = lines.join("\n");
    }
    updateCountdown();
    updateFooter();
  }

  function renderHistory(s) {
    if (!refs.historyBody) return;
    var rows = Array.isArray(s.history_periods) ? s.history_periods : [];
    while (refs.historyBody.firstChild) refs.historyBody.removeChild(refs.historyBody.firstChild);
    rows.forEach(function (r) {
      var tr = document.createElement("tr");
      ["label", "downloaded", "archived_added", "unarchived", "purged", "repurged"].forEach(function (k, i) {
        var td = document.createElement("td");
        td.textContent = i === 0 ? String(r[k] || "") : fmtInt(r[k]);
        tr.appendChild(td);
      });
      refs.historyBody.appendChild(tr);
    });
  }

  function updateCountdown() {
    var s = lastStatus;
    if (!card || !card.isConnected || !s) return;
    var resetAt = Number(s.next_reset_at) || 0;
    var diff = Math.max(0, resetAt - Math.floor(Date.now() / 1000));
    var cd;
    if (diff <= 0) {
      cd = "resetting…";
    } else if (diff >= 3600) {
      cd = Math.floor(diff / 3600) + "h " + String(Math.floor((diff % 3600) / 60)).padStart(2, "0") + "m";
    } else {
      cd = Math.floor(diff / 60) + "m " + String(diff % 60).padStart(2, "0") + "s";
    }
    if (!resetInfo) {
      try {
        var d = new Date(resetAt * 1000);
        var tz = s.timezone || "local";
        resetInfo = d.toLocaleTimeString("en-US", { hour: "numeric", minute: "2-digit", timeZone: tz }) +
          " (" + tz + ")";
      } catch (e) {
        resetInfo = "10:00 PM";
      }
    }
    refs.reset.textContent = "Daily reset " + resetInfo + " · in " + cd;
    refs.reset.title = "Daily counters reset at " + resetInfo;
  }

  function updateFooter() {
    var s = lastStatus;
    if (!refs.updated || !s) return;
    var age = Math.max(0, Math.floor(Date.now() / 1000) - (Number(s.generated_at) || 0));
    var timeStr = "";
    try {
      timeStr = new Date((Number(s.generated_at) || 0) * 1000).toLocaleTimeString("en-US", {
        hour: "numeric", minute: "2-digit", second: "2-digit", hour12: true, timeZone: s.timezone || undefined
      });
    } catch (e) {}
    var txt = "Throttle check " + timeStr + " · updated " + fmtAgo(age);
    if (age > STALE_AFTER_S) txt += " (stale)";
    if (fetchError) txt += " · refresh error";
    refs.updated.textContent = txt;
    refs.updated.className = age > STALE_AFTER_S ? "stw-stale" : "";
  }

  function fetchStatus() {
    if (fetchInFlight) return;
    fetchInFlight = true;
    lastFetchAt = Date.now();
    fetch(STATUS_URL + "?_=" + Date.now(), { cache: "no-store" })
      .then(function (r) {
        if (!r.ok) throw new Error("HTTP " + r.status);
        return r.json();
      })
      .then(function (data) {
        lastStatus = data;
        fetchError = null;
      })
      .catch(function (err) {
        fetchError = String((err && err.message) || err);
      })
      .then(function () {
        fetchInFlight = false;
        if (card && card.isConnected) {
          if (Date.now() - lastThemeAt > 30000) {
            applyTheme();
            lastThemeAt = Date.now();
          }
          render();
        }
      });
  }

  function tick() {
    ensureDistributionNavLink();
    var mounted = ensureMounted();
    if (!mounted) return;
    if (!lastFetchAt || Date.now() - lastFetchAt >= REFRESH_MS) fetchStatus();
    render();
  }

  injectStyles();
  setInterval(tick, 1000);
  try {
    new MutationObserver(function () { ensureDistributionNavLink(); })
      .observe(document.body || document.documentElement, { childList: true, subtree: true });
  } catch (e) {}
  tick();
})();
