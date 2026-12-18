// FM1-RM: Web MIDI for a web editor in the app's WebView (Android's WebView has none). One input
// and one output, the emulated device on its emulated USB cable, through the app's FM1RM bridge.
// Also: files the page offers for download (an <a download> to a blob: or data: URL) are handed
// to the app, which keeps them in Download/FM1-RM.
(function () {
  'use strict';
  if (window.__fm1rmMidi) return;
  window.__fm1rmMidi = true;
  var B = window.FM1RM;
  if (!B) return;

  function emitter(o) {
    var ls = {};
    o.addEventListener = function (t, f) { (ls[t] = ls[t] || []).push(f); };
    o.removeEventListener = function (t, f) { ls[t] = (ls[t] || []).filter(function (g) { return g !== f; }); };
    o.dispatchEvent = function (ev) {
      var h = o['on' + ev.type];
      if (typeof h === 'function') h.call(o, ev);
      (ls[ev.type] || []).slice().forEach(function (f) { f.call(o, ev); });
      return true;
    };
    return o;
  }

  var access;
  // a port's state changed: the port and the access hear it, as in Chrome (MIDIConnectionEvent)
  function changed(p) {
    var ev = { type: 'statechange', port: p, target: p };
    p.dispatchEvent(ev);
    if (access) access.dispatchEvent({ type: 'statechange', port: p, target: access });
  }

  function port(type) {
    var p = emitter({
      id: 'fm1rm-usb-' + type,
      get name() { return B.name() || 'FM-1'; },
      manufacturer: 'FM1-RM',
      type: type,
      version: '1.0',
      state: 'connected',
      connection: 'closed',
      onstatechange: null,
      open: function () {
        if (p.connection !== 'open') { p.connection = 'open'; changed(p); }
        return Promise.resolve(p);
      },
      close: function () {
        if (p.connection !== 'closed') { p.connection = 'closed'; changed(p); }
        return Promise.resolve(p);
      },
    });
    return p;
  }

  var input = port('input');
  // (a listener for messages opens the input, as the standard says)
  var onmsg = null;
  Object.defineProperty(input, 'onmidimessage', {
    get: function () { return onmsg; },
    set: function (f) { onmsg = f; if (f) input.open(); },
  });
  var addL = input.addEventListener;
  input.addEventListener = function (t, f) { addL(t, f); if (t === 'midimessage') input.open(); };
  var output = port('output');
  output.send = function (data) {
    if (output.connection !== 'open') output.open();
    B.send(Array.prototype.join.call(data, ','));
  };
  output.clear = function () {};

  access = emitter({
    inputs: new Map([[input.id, input]]),
    outputs: new Map([[output.id, output]]),
    sysexEnabled: true,
    onstatechange: null,
  });

  setInterval(function () {
    var s = B.take();
    if (!s) return;
    if (input.connection !== 'open') return;
    s.split(';').forEach(function (m) {
      var data = new Uint8Array(m.split(',').map(Number));
      input.dispatchEvent({ type: 'midimessage', data: data, timeStamp: performance.now(), target: input });
    });
  }, 4);

  // the access once the device is up on the cable (it enumerates a few seconds after power-on)
  navigator.requestMIDIAccess = function () {
    return new Promise(function (resolve) {
      var t0 = Date.now();
      (function wait() {
        if (B.name() || Date.now() - t0 > 20000) resolve(access);
        else setTimeout(wait, 100);
      })();
    });
  };

  // downloads
  function keep(href, name) {
    fetch(href).then(function (r) { return r.blob(); }).then(function (b) {
      var fr = new FileReader();
      fr.onload = function () { B.save(name || 'download', String(fr.result).split(',')[1] || ''); };
      fr.readAsDataURL(b);
    }).catch(function (e) { B.save('', String(e)); });
  }
  function grab(a) {
    return a && a.hasAttribute && a.hasAttribute('download') && /^(blob|data):/.test(a.href || '');
  }
  var click = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (grab(this)) { keep(this.href, this.download); return; }
    return click.call(this);
  };
  document.addEventListener('click', function (ev) {
    var a = ev.target && ev.target.closest ? ev.target.closest('a') : null;
    if (grab(a)) { ev.preventDefault(); keep(a.href, a.download); }
  }, true);
})();
