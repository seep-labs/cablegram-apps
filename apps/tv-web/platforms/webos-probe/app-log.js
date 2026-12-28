// Runs before the bundled app in test 1: a strip at the bottom of the screen with every error and what the app shows. Plain ES5.
(function () {
  "use strict";
  var started = Date.now(), lines = [], shown = "", beats = 0;
  var strip = document.createElement("div");
  strip.style.cssText = "position:fixed;left:0;right:0;bottom:0;z-index:99999;padding:12px 24px;background:#12305c;color:#fff;font:22px/30px monospace;white-space:pre-wrap;word-wrap:break-word;pointer-events:none";
  document.documentElement.appendChild(strip);
  function draw() { strip.textContent = "TEST 1, alive " + beats + " s, " + lines.length + " events\n" + lines.slice(-8).join("\n"); }
  function log(text) { lines.push(((Date.now() - started) / 1000).toFixed(1) + " " + String(text).slice(0, 300)); draw(); }
  window.addEventListener("error", function (e) {
    var t = e.target;
    if (t && t !== window && t.tagName) log("NOT LOADED " + t.tagName + " " + (t.src || t.href));
    else log("ERROR " + e.message + " at " + String(e.filename).split("/").pop() + ":" + e.lineno + ":" + e.colno);
  }, true);
  window.addEventListener("unhandledrejection", function (e) { log("REJECTED " + ((e.reason && (e.reason.stack || e.reason.message)) || e.reason)); });
  function look() {
    var app = document.getElementById("app");
    var text = app ? (app.textContent || "").replace(/\s+/g, " ").replace(/\d{6}/, "[PIN]").slice(0, 100) : "no #app";
    if (text !== shown) { shown = text; log("SHOWS " + (text || "(nothing)")); }
  }
  setInterval(function () { beats++; look(); draw(); }, 1000);
  log("page started, " + window.innerWidth + "x" + window.innerHeight);
  window.__probeLog = log;
})();
