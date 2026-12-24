(function () {
  'use strict';

  // ---------------------------------------------------------------------------
  // Arcode Desktop preload shim.
  //
  // The bundled renderer expects an Electron main process on the other end of a
  // MessageChannel announced with a `desktop-rpc-port` window message. Here that
  // "main process" is ArcodeNativeBridge in Kotlin, reached through the
  // `ArcodeNative` @JavascriptInterface.
  // ---------------------------------------------------------------------------

  var native = window.ArcodeNative || null;

  // Synchronous state the renderer reads before any RPC (desktop preload parity).
  var state = { windowID: 'main', baseUrl: '', bootstrap: { id: 'main', firstLaunchPending: true, packaged: true }, storageSnapshot: {}, plugins: [] };
  try {
    if (native && native.preload) {
      var raw = native.preload();
      if (raw) {
        var parsed = JSON.parse(raw);
        if (parsed.windowID) state.windowID = parsed.windowID;
        if (parsed.baseUrl) state.baseUrl = parsed.baseUrl;
        if (parsed.bootstrap) state.bootstrap = parsed.bootstrap;
        if (parsed.storageSnapshot) state.storageSnapshot = parsed.storageSnapshot;
        if (parsed.plugins) state.plugins = parsed.plugins;
      }
    }
  } catch (e) {
    console.error('[arcode] preload state failed', e);
  }

  // ---------------------------------------------------------------------------
  // Serialization: the renderer sends structured values (possibly Uint8Array);
  // Kotlin parses JSON, so binary has to become a plain array first.
  // ---------------------------------------------------------------------------
  function normalize(value) {
    if (value == null) return value;
    if (value instanceof Uint8Array || value instanceof Int8Array ||
        value instanceof Uint8ClampedArray || value instanceof Int16Array ||
        value instanceof Uint16Array || value instanceof Int32Array ||
        value instanceof Uint32Array || value instanceof Float32Array ||
        value instanceof Float64Array) {
      return Array.prototype.slice.call(value);
    }
    if (value instanceof ArrayBuffer) {
      return Array.prototype.slice.call(new Uint8Array(value));
    }
    if (Array.isArray(value)) return value.map(normalize);
    if (typeof value === 'object') {
      var out = {};
      for (var k in value) {
        if (Object.prototype.hasOwnProperty.call(value, k)) out[k] = normalize(value[k]);
      }
      return out;
    }
    return value;
  }

  function fromBase64(b64) {
    var binary = atob(b64);
    var bytes = new Uint8Array(binary.length);
    for (var i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
    return bytes;
  }

  // Calls whose result is binary in the desktop contract.
  var BINARY_RESULT = {
    'DraftsGetBlob': true,
    'FilesReadPickedFile': true
  };

  function decodeResult(tag, value) {
    if (!BINARY_RESULT[tag] || typeof value !== 'string' || !value) return value;
    try {
      return fromBase64(value);
    } catch (e) {
      return null;
    }
  }

  // ---------------------------------------------------------------------------
  // MessageChannel handshake + transport
  // ---------------------------------------------------------------------------
  var pendingTag = {};
  var channel = null;
  var rendererPort = null;

  function startHandshake() {
    if (channel) return;
    channel = new MessageChannel();
    rendererPort = channel.port1;

    channel.port2.onmessage = function (event) {
      var msg = event.data;
      if (!msg || msg._tag !== 'Request') return;

      var id = String(msg.id);
      var tag = msg.tag;
      pendingTag[id] = tag;

      try {
        if (!native || !native.invoke) throw new Error('native bridge unavailable');
        native.invoke(id, tag, JSON.stringify(normalize(msg.payload == null ? {} : msg.payload)));
      } catch (e) {
        deliver({
          requestId: id,
          kind: 'exit',
          exit: { _tag: 'Failure', cause: [{ _tag: 'Fail', error: String(e && e.message || e) }] }
        });
      }
    };
    if (channel.port2.start) channel.port2.start();

    // Announce the port exactly like Electron main does after did-finish-load.
    try {
      window.postMessage('desktop-rpc-port', '*', [channel.port1]);
    } catch (e) {
      console.error('[arcode] port handshake failed', e);
    }
  }

  // Kotlin calls this for every chunk and exit.
  window.__arcodeDeliver = function (json) {
    var envelope;
    try {
      envelope = typeof json === 'string' ? JSON.parse(json) : json;
    } catch (e) {
      console.error('[arcode] bad envelope', e);
      return;
    }
    deliver(envelope);
  };

  function deliver(envelope) {
    if (!rendererPort) return;
    var id = envelope.requestId;
    var numericId = Number(id);

    if (envelope.kind === 'chunk') {
      rendererPort.postMessage({ _tag: 'Chunk', requestId: numericId, values: envelope.values || [] });
      return;
    }

    if (envelope.kind === 'exit') {
      var exit = envelope.exit || { _tag: 'Success', value: null };
      if (exit._tag === 'Success') {
        exit = { _tag: 'Success', value: decodeResult(pendingTag[id], exit.value) };
      }
      rendererPort.postMessage({ _tag: 'Exit', requestId: numericId, exit: exit });
      delete pendingTag[id];
    }
  }

  // The renderer registers its listener while its module evaluates, so announce on load.
  if (document.readyState === 'complete') {
    setTimeout(startHandshake, 0);
  } else {
    window.addEventListener('load', function () { setTimeout(startHandshake, 0); }, { once: true });
  }

  // ---------------------------------------------------------------------------
  // window.electron: the synchronous contract the renderer reads directly.
  // ---------------------------------------------------------------------------
  var electron = {
    windowID: state.windowID,
    bootstrap: state.bootstrap,
    storageSnapshot: Promise.resolve(state.storageSnapshot),
    plugins: Promise.resolve(state.plugins),
    getPathForFile: function (file) {
      return file && (file.path || file.name) ? String(file.path || file.name) : '';
    },
    arcode: {
      themeGet: function () { return rpc('arcode:theme-get'); },
      themeSet: function (theme) { return rpc('arcode:theme-set', { theme: theme }); },
      licenseStatus: function () { return rpc('arcode:license-status'); },
      licenseFullKey: function () { return rpc('arcode:license-full-key'); },
      openLicenseManage: function () { return rpc('arcode:license-manage-open'); },
      backdropLuminance: function () { return rpc('arcode:backdrop-luminance'); },
      updateStatus: function () { return rpc('arcode:update-status'); },
      installUpdate: function () { return rpc('arcode:update-install'); },
      confirmUpdate: function (v) { return rpc('arcode:update-confirm', { version: v }); },
      appVersion: function () { return rpc('arcode:app-version'); },
      openWebsite: function (url) { return rpc('arcode:open-website', { url: url }); },
      openPrivate: function (url) { return rpc('arcode:open-private', { url: url }); },
      onUpdateReady: function () { return function () {}; },
      onUpdateProgress: function () { return function () {}; }
    }
  };
  window.electron = window.electron || electron;

  // Direct RPC helper (used by the license gate below and by page scripts).
  var nextDirectId = 1000000;
  function rpc(tag, payload) {
    return new Promise(function (resolve, reject) {
      if (!native || !native.invoke) { reject(new Error('native bridge unavailable')); return; }
      var id = nextDirectId++;
      pendingTag[String(id)] = tag;
      var previous = window.__arcodeDeliver;
      function finish(value) {
        delete pendingTag[String(id)];
        resolve(value);
      }
      // Reuse the envelope pipeline by tagging this call's result.
      var originalDeliver = window.__arcodeDeliver;
      window.__arcodeDeliver = function (json) {
        var env = typeof json === 'string' ? JSON.parse(json) : json;
        if (String(env.requestId) !== String(id)) { originalDeliver(json); return; }
        window.__arcodeDeliver = originalDeliver;
        if (env.kind === 'chunk') return;
        var exit = env.exit || {};
        if (exit._tag === 'Success') finish(decodeResult(tag, exit.value));
        else reject(new Error('desktop rpc failed: ' + tag));
      };
      try {
        native.invoke(String(id), tag, JSON.stringify(normalize(payload == null ? {} : payload)));
      } catch (e) {
        window.__arcodeDeliver = originalDeliver;
        reject(e);
      }
    });
  }

  // ---------------------------------------------------------------------------
  // License gate (ported Arcode activation screen) + /auth/connect pairing.
  // ---------------------------------------------------------------------------
  var licenseShown = false;

  function gate() { return document.getElementById('license-gate'); }

  function hideGate() { var g = gate(); if (g) g.style.display = 'none'; }

  function markActivated(key) {
    try {
      localStorage.setItem('arcode_license_key', key || '');
      localStorage.setItem('arcode_license_activated', '1');
    } catch (e) {}
    hideGate();
    window.dispatchEvent(new CustomEvent('arcode:license-activated', { detail: { valid: true, key: key } }));
  }

  function showLicenseGate() {
    var g = gate();
    if (!g || licenseShown) return;
    licenseShown = true;
    g.style.display = 'block';

    var status = document.getElementById('license-status');
    var activate = document.getElementById('activate-license');
    var skip = document.getElementById('skip-license');

    if (activate) activate.onclick = function () {
      var input = document.getElementById('license-key');
      var key = input ? input.value.trim() : '';
      if (!key) { if (status) status.textContent = 'Please enter a license key'; return; }
      rpc('arcode:license-full-key').then(function (result) {
        if (result && result.activated) { markActivated(key); }
        else { if (status) status.textContent = 'Invalid license key'; }
      }).catch(function (err) {
        if (status) status.textContent = 'License check failed: ' + (err.message || 'unknown');
      });
    };

    if (skip) skip.onclick = function () {
      try {
        localStorage.setItem('arcode_license_activated', '0');
        localStorage.setItem('arcode_license_skipped', '1');
      } catch (e) {}
      hideGate();
      window.dispatchEvent(new CustomEvent('arcode:license-skipped'));
    };
  }

  function checkLicense() {
    var activated = null, skipped = null;
    try {
      activated = localStorage.getItem('arcode_license_activated');
      skipped = localStorage.getItem('arcode_license_skipped');
    } catch (e) {}
    if (activated === '1' || skipped === '1') return;
    if (document.readyState === 'complete') setTimeout(showLicenseGate, 400);
    else window.addEventListener('load', function () { setTimeout(showLicenseGate, 400); }, { once: true });
  }

  function generatePairingCode() {
    var chars = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
    var code = '';
    for (var i = 0; i < 12; i++) code += chars.charAt(Math.floor(Math.random() * chars.length));
    return code;
  }

  function tryPairingCode(code) {
    return rpc('arcode:license-status').then(function (result) {
      if (result && (result.activated || result.skipped)) {
        markActivated(code);
        return true;
      }
      return false;
    });
  }

  window.__arcodeBridge = {
    rpc: rpc,
    showLicenseGate: showLicenseGate,
    checkLicense: checkLicense,
    generatePairingCode: generatePairingCode,
    tryPairingCode: tryPairingCode
  };

  checkLicense();
})();
