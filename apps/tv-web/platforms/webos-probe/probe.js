// The first page of the "Cablegram Test" LG app (scripts/package-webos-probe.mjs). It finds out where the normal app stops
// on a TV that only shows a black screen. Nothing leaves the TV except the requests below; the result is a photo.
// Plain ES5: this page has to run on every webOS version.
(function () {
  "use strict";
  var SITE = "https://tv.cablegram.app/";
  var PICTURE = SITE + "img/cablegram_brand_mark.png";
  var WAIT_MS = 15000;
  var TARGETS = ["app/index.html", PICTURE, "https://cablegram.app/lg", SITE];
  var LAST = "cablegram.probe.last";
  var box = document.getElementById("checks");
  var lines = [];

  function draw() { box.textContent = lines.join("\n"); }
  function line(text) { lines.push(text); draw(); return lines.length - 1; }

  /** Runs work(done) and shows how it ended, or that it never answered. */
  function check(name, work) {
    var at = line("…    " + name), started = Date.now(), ended = false;
    function done(ok, detail) {
      if (ended) return;
      ended = true;
      lines[at] = (ok ? "ok   " : "FAIL ") + name + (detail ? ": " + detail : "") + " (" + (Date.now() - started) + " ms)";
      draw();
    }
    setTimeout(function () { done(false, "no answer"); }, WAIT_MS);
    try { work(done); } catch (e) { done(false, String(e)); }
  }

  /** "no-cors": the answer can't be read, but it only arrives when the network, certificate and server are fine. */
  function reach(url) {
    return function (done) {
      fetch(url, { mode: "no-cors", cache: "no-store" }).then(function () { done(true); }, function (e) { done(false, String(e)); });
    };
  }

  line(navigator.userAgent);
  line("window " + window.innerWidth + "x" + window.innerHeight + ", screen " + screen.width + "x" + screen.height + ", TV clock " + new Date().toISOString());
  try {
    var last = localStorage.getItem(LAST);
    if (last) line("last test: " + last);
  } catch (e) { line("FAIL storage: " + e); }
  check("tv.cablegram.app answers", reach(SITE));
  check("api.cablegram.app answers", reach("https://api.cablegram.app/api/auth/methods"));
  check("picture from tv.cablegram.app", function (done) {
    var img = new Image();
    img.onload = function () { done(true, img.width + "x" + img.height); };
    img.onerror = function () { done(false, "did not load"); };
    img.src = PICTURE + "?t=" + Date.now();
  });

  function note(text) { try { localStorage.setItem(LAST, text); } catch (e) { /* storage blocked */ } }
  function run(i) {
    var text = (i + 1) + " at " + new Date().toISOString().slice(11, 19);
    note(text + ", this page was never left");
    window.addEventListener("pagehide", function () { note(text + ", this page was left"); });
    if (i === 0) location.href = TARGETS[i];
    else location.replace(TARGETS[i]); // what the normal package does
  }

  var tests = document.querySelectorAll(".test"), at = 0;
  function focus(i) { at = (i + tests.length) % tests.length; tests[at].focus(); }
  for (var i = 0; i < tests.length; i++) (function (n) { tests[n].onclick = function () { run(n); }; })(i);
  document.addEventListener("keydown", function (e) {
    var k = e.keyCode;
    if (k >= 49 && k <= 52) run(k - 49);
    else if (k === 38) focus(at - 1);
    else if (k === 40) focus(at + 1);
    else if (k === 13) run(at);
    else return;
    e.preventDefault();
  });
  focus(0);
})();
