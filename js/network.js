(function (global) {
'use strict';
var BF = global.BF || (global.BF = {});
/* Helpers: core/Physics APIs are resolved at call time, so load order is safe. */
function isNum(v) { return typeof v === 'number' && isFinite(v); }
function num(v, d) { var n = Number(v); return isFinite(n) ? n : d; }
function att(fn, d) { try { var r = fn(); return r === undefined ? d : r; } catch (e) { return d; } }
function firstOk(fns) { for (var i = 0; i < fns.length; i++) { var r = att(fns[i]); if (r !== undefined && r !== null) return r; } return undefined; }
function safeSet(o, p, v) { try { o[p] = v; return true; } catch (e) { return false; } }
function setProps(o, props) { if (o) for (var k in props) safeSet(o, k, props[k]); return o; }
function warn() { try { if (typeof console !== 'undefined' && console.warn) console.warn.apply(console, arguments); } catch (e) {} }
function vx(v) { return v && isNum(v.x) ? v.x : (v && isNum(v.X) ? v.X : 0); }
function vy(v) { return v && isNum(v.y) ? v.y : (v && isNum(v.Y) ? v.Y : 0); }
function vz(v) { return v && isNum(v.z) ? v.z : (v && isNum(v.Z) ? v.Z : 0); }
function isVecLike(v) { return !!v && (isNum(v.x) || isNum(v.X)) && (isNum(v.y) || isNum(v.Y)) && (isNum(v.z) || isNum(v.Z)); }
function makeVec(x, y, z) {
  x = num(x, 0); y = num(y, 0); z = num(z, 0);
  var V = BF.Vector3;
  if (V) { var out = firstOk([function () { return new V(x, y, z); }, function () { if (typeof V.new !== 'function') throw 0; return V.new(x, y, z); }, function () { return V(x, y, z); }]); if (isVecLike(out)) return out; }
  var o = { x: x, y: y, z: z, X: x, Y: y, Z: z };
  o.clone = function () { return makeVec(o.x, o.y, o.z); }; o.Clone = o.clone;
  return o;
}
function cloneVec(v) { return makeVec(vx(v), vy(v), vz(v)); }
function setVecInPlace(v, x, y, z) {
  if (!v) return;
  var pairs = [['x', x], ['X', x], ['y', y], ['Y', y], ['z', z], ['Z', z]];
  for (var i = 0; i < pairs.length; i++) { try { v[pairs[i][0]] = pairs[i][1]; } catch (e) {} }
}
function makeSignal() {
  var S = BF.Signal, out = null;
  if (S) {
    out = firstOk([function () { return typeof S === 'function' ? new S() : null; }, function () { return typeof S.new === 'function' ? S.new() : null; }, function () { return typeof S === 'function' ? S() : null; }]);
    if (out && (typeof out.fire === 'function' || typeof out.Fire === 'function')) return out;
  }
  function FB() { this._listeners = []; }
  FB.prototype.connect = function (fn) { var s = this, e = { fn: fn }; s._listeners.push(e); return { disconnect: function () { var i = s._listeners.indexOf(e); if (i >= 0) s._listeners.splice(i, 1); } }; };
  FB.prototype.Connect = FB.prototype.connect;
  FB.prototype.fire = function () { var a = arguments, l = this._listeners.slice(); for (var i = 0; i < l.length; i++) { try { l[i].fn.apply(null, a); } catch (e) {} } };
  FB.prototype.Fire = FB.prototype.fire;
  return new FB();
}
function fireSignal(sig) {
  if (!sig) return false;
  var a = Array.prototype.slice.call(arguments, 1);
  return att(function () {
    if (typeof sig.fire === 'function') { sig.fire.apply(sig, a); return true; }
    if (typeof sig.Fire === 'function') { sig.Fire.apply(sig, a); return true; }
    if (typeof sig === 'function') { sig.apply(null, a); return true; }
    return false;
  }, false);
}
function classNameOf(inst) {
  var cn = att(function () { return inst && inst.ClassName; }) || att(function () { return inst && inst.className; }) || att(function () { return inst && inst.constructor && inst.constructor.name; });
  return cn ? String(cn) : '';
}
function getChildren(inst) {
  var c = att(function () { return typeof inst.GetChildren === 'function' ? inst.GetChildren() : undefined; }) || att(function () { return typeof inst.getChildren === 'function' ? inst.getChildren() : undefined; });
  if (c) return Array.prototype.slice.call(c);
  var keys = ['children', 'Children', '_children'];
  for (var i = 0; i < keys.length; i++) { var arr = att(function () { return inst[keys[i]]; }); if (Array.isArray(arr)) return arr.slice(); }
  return [];
}
function descendantsOf(root) {
  var out = [], seen = [];
  (function walk(node) { var kids = getChildren(node); for (var i = 0; i < kids.length; i++) { var k = kids[i]; if (!k || seen.indexOf(k) >= 0) continue; seen.push(k); out.push(k); walk(k); } })(root);
  return out;
}
function markRuntimeOne(inst) {
  if (!inst) return;
  if (typeof BF.markRuntime === 'function' && att(function () { BF.markRuntime(inst); return true; })) return;
  if (!att(function () { Object.defineProperty(inst, '_runtime', { value: true, writable: true, configurable: true, enumerable: false }); return true; })) safeSet(inst, '_runtime', true);
}
function markRuntimeRecursive(root) { markRuntimeOne(root); var all = descendantsOf(root); for (var i = 0; i < all.length; i++) markRuntimeOne(all[i]); }
function createInstance(className, parent) {
  var I = BF.Instance, inst = null;
  if (I) inst = firstOk([function () { return typeof I.new === 'function' ? I.new(className, parent) : null; }, function () { return typeof I.create === 'function' ? I.create(className, parent) : null; }, function () { return typeof I === 'function' ? new I(className, parent) : null; }]);
  if (!inst || typeof inst !== 'object') {
    inst = { ClassName: className, Name: '', Parent: parent || null, children: [] };
    if (className === 'Part' || className === 'SpawnLocation') { inst.Position = makeVec(0, 0, 0); inst.Size = makeVec(1, 1, 1); inst.Anchored = false; inst.CanCollide = true; inst.Transparency = 0; }
    if (parent && Array.isArray(parent.children)) parent.children.push(inst);
    return inst;
  }
  if (parent) att(function () { if (inst.Parent !== parent) inst.Parent = parent; });
  return inst;
}
function destroyInstance(inst) {
  if (!inst) return;
  if (att(function () { return typeof inst.Destroy === 'function' ? (inst.Destroy(), true) : undefined; })) return;
  if (att(function () { return typeof inst.destroy === 'function' ? (inst.destroy(), true) : undefined; })) return;
  safeSet(inst, 'Parent', null);
}
function getService(game, name) {
  if (!game) return null;
  return firstOk([function () { return game[name] || null; }, function () { return game[name.toLowerCase()] || null; }, function () { return typeof game.GetService === 'function' ? game.GetService(name) : null; }, function () { return typeof game.getService === 'function' ? game.getService(name) : null; }, function () { return game.Services && game.Services[name] ? game.Services[name] : null; }]) || null;
}
function workspaceOf(game) { return getService(game, 'Workspace'); }
function playersServiceOf(game) { return getService(game, 'Players'); }
function readPos(inst) {
  var cands = [function () { return inst.Position; }, function () { var cf = inst.CFrame; return cf ? (cf.position || cf.Position) : null; }, function () { return inst.position; }];
  for (var i = 0; i < cands.length; i++) { var v = att(cands[i]); if (isVecLike(v)) return cloneVec(v); }
  return makeVec(0, 0, 0);
}
function readSize(inst, dflt) {
  var cands = [function () { return inst.Size; }, function () { return inst.size; }];
  for (var i = 0; i < cands.length; i++) { var v = att(cands[i]); if (isVecLike(v)) return cloneVec(v); }
  return dflt ? cloneVec(dflt) : makeVec(1, 1, 1);
}
function yawOfCFrame(cf) {
  if (!cf) return null;
  var vals = [function () { return cf.yaw; }, function () { return cf._yaw; }, function () { return cf.Yaw; }, function () { return cf.rotation.y; }, function () { return cf.rotation.yaw; }, function () { return cf.rotation.euler.y; }, function () { return cf.Rotation.y; }, function () { return cf.Rotation.Y; }];
  for (var i = 0; i < vals.length; i++) { var v = att(vals[i]); if (isNum(v)) return v; }
  return null;
}
function angleClose(a, b) {
  if (!isNum(a) || !isNum(b)) return false;
  var d = a - b; while (d > Math.PI) d -= Math.PI * 2; while (d < -Math.PI) d += Math.PI * 2;
  return Math.abs(d) < 1e-3;
}
function cframePosMatches(cf, p) { var cp = att(function () { return cf.position || cf.Position; }); return isVecLike(cp) && Math.abs(vx(cp) - p.x) < 1e-4 && Math.abs(vy(cp) - p.y) < 1e-4 && Math.abs(vz(cp) - p.z) < 1e-4; }
function tryMakeCFrame(p, yaw) {
  var CF = BF.CFrame;
  if (!CF) return null;
  var builders = [];
  if (typeof CF.new === 'function') {
    builders.push(function () { return CF.new(cloneVec(p), yaw, 0, 0); }, function () { return CF.new(cloneVec(p), 0, yaw, 0); }); // (pos,yaw,pitch,roll)/(pos,rx,ry,rz)
    builders.push(function () { return CF.new(cloneVec(p), yaw); }, function () { return CF.new(cloneVec(p), { x: 0, y: yaw, z: 0 }); });
    builders.push(function () { return CF.new(p.x, p.y, p.z, 0, yaw, 0); });
  }
  if (typeof CF === 'function') builders.push(function () { return new CF(cloneVec(p), yaw, 0, 0); }, function () { return new CF(cloneVec(p), 0, yaw, 0); }, function () { return new CF(cloneVec(p), { x: 0, y: yaw, z: 0 }); });
  var posOnly = null;
  for (var i = 0; i < builders.length; i++) {
    var cf = att(builders[i]);
    if (!cf || typeof cf !== 'object' || !cframePosMatches(cf, p)) continue;
    if (angleClose(yawOfCFrame(cf), yaw)) return cf;
    if (!posOnly) posOnly = cf;
  }
  return posOnly;
}
function syncPart(part, pos, yaw) {
  if (!part || !pos) return;
  var p = cloneVec(pos); if (!isNum(yaw)) yaw = 0;
  var cf = tryMakeCFrame(p, yaw);
  if (cf && safeSet(part, 'CFrame', cf)) {
    var rp = readPos(part), py = att(function () { return yawOfCFrame(part.CFrame); });
    if (Math.abs(rp.x - p.x) < 1e-4 && Math.abs(rp.y - p.y) < 1e-4 && Math.abs(rp.z - p.z) < 1e-4 && (py === null || angleClose(py, yaw))) return;
  }
  var existing = att(function () { return part.CFrame; });
  if (existing && typeof existing === 'object') {
    if (isVecLike(att(function () { return existing.position; }))) setVecInPlace(existing.position, p.x, p.y, p.z); else safeSet(existing, 'position', cloneVec(p));
    var rot = att(function () { return existing.rotation; });
    if (rot && typeof rot === 'object') { att(function () { rot.y = yaw; }); att(function () { rot.Y = yaw; }); }
    else if (isNum(att(function () { return existing.yaw; }))) safeSet(existing, 'yaw', yaw);
    safeSet(part, 'CFrame', existing);
  }
  safeSet(part, 'Position', cloneVec(p));
}
function healthOf(h) { var v = att(function () { return Number(h.Health); }); return isFinite(v) ? v : 100; }
function damageHumanoid(h, amount) {
  if (!h || att(function () { return typeof h.TakeDamage === 'function' ? (h.TakeDamage(amount), true) : undefined; })) return;
  safeSet(h, 'Health', Math.max(0, healthOf(h) - amount));
}
/* ---------- rng + share codes ---------- */
function rng(seed) {
  var a = (seed === undefined || seed === null) ? 0 : (Number(seed) >>> 0);
  return function () {
    a |= 0; a = (a + 0x6D2B79F5) | 0;
    var t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
function utf8Bytes(str) {
  var enc = att(function () { return typeof TextEncoder !== 'undefined' ? new TextEncoder().encode(String(str)) : undefined; });
  if (enc) return enc;
  var bin = unescape(encodeURIComponent(String(str))), out = new Uint8Array(bin.length);
  for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i) & 0xff;
  return out;
}
function bytesToUtf8(bytes) {
  var dec = att(function () { return typeof TextDecoder !== 'undefined' ? new TextDecoder().decode(bytes) : undefined; });
  if (dec !== undefined) return dec;
  var bin = '';
  for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return decodeURIComponent(escape(bin));
}
function fnv1a32hex8(str) {
  var bytes = utf8Bytes(str), h = 0x811c9dc5;
  for (var i = 0; i < bytes.length; i++) { h ^= bytes[i]; h = Math.imul(h, 0x01000193); }
  var hex = (h >>> 0).toString(16); while (hex.length < 8) hex = '0' + hex;
  return hex;
}
function b64urlEncodeUtf8(str) {
  var bytes = utf8Bytes(str), bin = '', CH = 0x8000;
  for (var i = 0; i < bytes.length; i += CH) bin += String.fromCharCode.apply(null, bytes.subarray(i, i + CH));
  var b64 = att(function () { return typeof btoa === 'function' ? btoa(bin) : undefined; });
  if (b64 === undefined && typeof Buffer !== 'undefined') b64 = Buffer.from(bytes).toString('base64');
  if (b64 === undefined) throw new Error('Invalid BloxIt share code: no base64 encoder available');
  return b64.replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}
function b64urlDecodeUtf8(b64url) {
  var b64 = String(b64url).replace(/-/g, '+').replace(/_/g, '/');
  while (b64.length % 4) b64 += '=';
  if (typeof Buffer !== 'undefined' && typeof atob !== 'function') return Buffer.from(b64, 'base64').toString('utf8');
  var bin = att(function () { return typeof atob === 'function' ? atob(b64) : undefined; });
  if (bin !== undefined) { var bytes = new Uint8Array(bin.length); for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i) & 0xff; return bytesToUtf8(bytes); }
  if (typeof Buffer !== 'undefined') return Buffer.from(b64, 'base64').toString('utf8');
  throw new Error('Invalid BloxIt share code: no base64 decoder available');
}
function invalidShare(reason) { return new Error('Invalid BloxIt share code' + (reason ? ': ' + reason : '')); }
function makeShareCode(obj) { var json = JSON.stringify(obj === undefined ? null : obj); return 'BF1.' + b64urlEncodeUtf8(json) + '.' + fnv1a32hex8(json); }
function decodeShareCode(str) {
  if (typeof str !== 'string' || str.indexOf('BF1.') !== 0) throw invalidShare('bad prefix');
  var parts = str.split('.');
  if (parts.length !== 3 || parts[0] !== 'BF1' || !parts[1] || !parts[2]) throw invalidShare('malformed code');
  var json = att(function () { return b64urlDecodeUtf8(parts[1]); });
  if (json === undefined) throw invalidShare('bad payload encoding');
  if (fnv1a32hex8(json) !== parts[2].toLowerCase()) throw invalidShare('checksum mismatch');
  try { return JSON.parse(json); } catch (e) { throw invalidShare('bad JSON payload'); }
}
function deepCloneJSON(msg) { return msg === undefined ? undefined : JSON.parse(JSON.stringify(msg)); }
function copyTextToClipboard(text) {
  var r = att(function () { var nav = typeof navigator !== 'undefined' ? navigator : null; return nav && nav.clipboard && typeof nav.clipboard.writeText === 'function' ? nav.clipboard.writeText(String(text)) : undefined; });
  if (r && typeof r.then === 'function') return r.then(function () { return true; }, function () { return false; });
  return Promise.resolve(false);
}
/* ---------- Chat ---------- */
var Chat = {
  messages: [], MessageReceived: makeSignal(),
  post: function (author, text) {
    if (text === null || text === undefined) return null;
    var clean = String(text).trim().slice(0, 200);
    if (!clean) return null;
    clean = clean.replace(/\b(fuck|shit|bitch|asshole)/gi, function (m) { return new Array(m.length + 1).join('*'); });
    var msg = { author: (author === null || author === undefined || String(author).trim() === '') ? 'Unknown' : String(author), text: clean, time: Date.now() };
    this.messages.push(msg);
    while (this.messages.length > 100) this.messages.shift();
    fireSignal(this.MessageReceived, msg);
    return msg;
  },
  clear: function () { this.messages.length = 0; }
};
BF.Chat = Chat;
/* ---------- Loopback transport ---------- */
function makeEndpoint(latencyTicks) {
  return {
    latency: latencyTicks, onMessage: null, _queue: [], _peer: null, isLoopbackEndpoint: true,
    send: function (msg) { var copy = att(function () { return deepCloneJSON(msg); }, msg); this._queue.push({ msg: copy, ticksLeft: this.latency }); },
    deliver: function () {
      // Flush this endpoint's outbox to the peer endpoint's onMessage.
      var due = [], remaining = [], i, item;
      for (i = 0; i < this._queue.length; i++) { item = this._queue[i]; item.ticksLeft -= 1; if (item.ticksLeft <= 0) due.push(item); else remaining.push(item); }
      this._queue = remaining;
      var handler = this._peer ? this._peer.onMessage : this.onMessage;
      for (i = 0; i < due.length; i++) { if (typeof handler === 'function') { try { handler(deepCloneJSON(due[i].msg)); } catch (e) { warn('[BF.Network] loopback onMessage error:', e && e.message ? e.message : e); } } }
    }
  };
}
function LoopbackPair(latencyTicks) {
  if (!(this instanceof LoopbackPair)) return new LoopbackPair(latencyTicks);
  var lat = isNum(latencyTicks) ? Math.max(0, Math.floor(latencyTicks)) : 0;
  this.latency = lat; this.latencyTicks = lat;
  this.client = makeEndpoint(lat); this.server = makeEndpoint(lat);
  this.client._peer = this.server; this.server._peer = this.client;
}
LoopbackPair.prototype.tick = function (n) { var count = isNum(n) && n > 0 ? Math.floor(n) : 1; for (var i = 0; i < count; i++) { this.client.deliver(); this.server.deliver(); } };
LoopbackPair.prototype.deliver = function () { this.tick(1); };
function createLoopback(latencyTicks) { var pair = new LoopbackPair(latencyTicks); return { clientTransport: pair.client, serverTransport: pair.server, tick: function (n) { pair.tick(n === undefined ? 1 : n); } }; }
function unwrapTransport(transport, side) {
  if (transport && transport.client && transport.server && typeof transport.send !== 'function') return side === 'server' ? (transport.server || transport) : (transport.client || transport);
  return transport || null;
}
/* ---------- WebSocket transport (client side only) ---------- */
function WebSocketTransport(url) {
  if (!(this instanceof WebSocketTransport)) return new WebSocketTransport(url);
  this.url = url; this.state = 'closed'; this.onMessage = null; this.onState = null;
  this._ws = null; this._sendQueue = []; this._connectPromise = null; this._intentionalClose = false;
}
WebSocketTransport.prototype._setState = function (s) {
  if (this.state === s) return;
  this.state = s;
  if (typeof this.onState === 'function') { var f = this.onState; att(function () { f(s); }); }
};
WebSocketTransport.prototype.connect = function () {
  var self = this;
  function rejected(err) { var p = Promise.reject(err); p.catch(function () {}); return p; }
  if (typeof WebSocket === 'undefined') { this._setState('error'); warn('[BF.Network] WebSocketTransport: WebSocket is not available'); return rejected(new Error('WebSocket is not available')); }
  if (this._ws && (this.state === 'open' || this.state === 'connecting') && this._connectPromise) return this._connectPromise;
  var ws = att(function () { return new WebSocket(self.url); });
  if (!ws) { this._setState('error'); warn('[BF.Network] WebSocketTransport connect failed'); return rejected(new Error('WebSocket connect failed')); }
  this._ws = ws; this._intentionalClose = false; this._setState('connecting');
  var p = new Promise(function (resolve, reject) {
    ws.onopen = function () {
      if (self._ws !== ws) return;
      self._setState('open');
      var q = self._sendQueue; self._sendQueue = [];
      for (var i = 0; i < q.length; i++) att(function () { ws.send(q[i]); });
      resolve(self);
    };
    ws.onmessage = function (ev) {
      if (typeof self.onMessage !== 'function') return;
      var data = ev ? ev.data : ev, msg = data;
      if (typeof data === 'string') { var parsed = att(function () { return JSON.parse(data); }); if (parsed !== undefined) msg = parsed; }
      try { self.onMessage(msg); } catch (e) { warn('[BF.Network] WebSocket onMessage error:', e && e.message ? e.message : e); }
    };
    ws.onerror = function (ev) { if (self._ws !== ws) return; self._setState('error'); warn('[BF.Network] WebSocket error:', (ev && ev.message) || ev || 'unknown error'); reject(ev instanceof Error ? ev : new Error('WebSocket error')); };
    ws.onclose = function () { if (self._ws === ws && !self._intentionalClose && self.state !== 'error') self._setState('closed'); reject(new Error('WebSocket closed before open')); };
  });
  p.catch(function () {});
  this._connectPromise = p;
  return p;
};
WebSocketTransport.prototype.send = function (msg) {
  var frame = att(function () { return JSON.stringify(msg); });
  if (frame === undefined) { warn('[BF.Network] WebSocketTransport.send: unserializable message'); return false; }
  if (this.state === 'open' && this._ws) {
    var sent = att(function () { this._ws.send(frame); return true; }.bind(this));
    if (sent) return true;
    this._setState('error'); warn('[BF.Network] WebSocketTransport.send failed'); return false;
  }
  if (this.state === 'connecting') { this._sendQueue.push(frame); return true; }
  warn('[BF.Network] WebSocketTransport.send dropped, state=' + this.state);
  return false;
};
WebSocketTransport.prototype.close = function () {
  this._intentionalClose = true;
  var ws = this._ws; this._ws = null;
  if (ws) att(function () { ws.close(); });
  this._setState('closed');
};
/* ---------- Bot brain ---------- */
var BOT_CHAT_LINES = ['hi!', 'nice build', 'this obby is fun', 'lol nice jump', 'gl hf!', 'anyone want to team up?', 'cool baseplate', 'lets gooo', 'gg', 'builder mode on'];
function BotBrain(seed, opts) {
  if (!(this instanceof BotBrain)) return new BotBrain(seed, opts);
  opts = opts || {};
  this.rng = typeof seed === 'function' ? seed : rng(seed === undefined ? 1 : seed);
  this.seed = seed; this.target = null; this.lastPos = null;
  this._retarget = 0; this._retargetIn = 0; this._justRetargeted = false;
  this._anchorPos = null; this._anchorTimer = 0;
  this.serverRef = opts.serverRef || null;
  this.chatLines = Array.isArray(opts.chatLines) && opts.chatLines.length ? opts.chatLines : BOT_CHAT_LINES;
}
BotBrain.prototype._pickTarget = function (rec, pos) {
  var server = (rec && rec.serverRef) || this.serverRef || null, roll = this.rng(), target = null;
  var colliders = att(function () { return server && typeof server._colliders === 'function' ? server._colliders() : []; }) || [];
  if (roll < 0.30 && colliders.length) {
    var part = colliders[Math.floor(this.rng() * colliders.length)], pp = readPos(part), ps = readSize(part, makeVec(1, 1, 1));
    var topY = pp.y + Math.abs(ps.y) / 2, cx = pp.x, cz = pp.z, sx = Math.abs(ps.x), sz = Math.abs(ps.z);
    var box = att(function () { return BF.Physics && typeof BF.Physics.worldAABB === 'function' ? BF.Physics.worldAABB(part) : null; });
    if (box && box.max && box.center && box.size) { topY = vy(box.max); cx = vx(box.center); cz = vz(box.center); sx = Math.abs(vx(box.size)); sz = Math.abs(vz(box.size)); }
    target = makeVec(cx + (this.rng() * 2 - 1) * sx * 0.4, topY + 2.5, cz + (this.rng() * 2 - 1) * sz * 0.4);
  } else if (roll < 0.55 && server && typeof server._spawnLocations === 'function') {
    var spawns = att(function () { return server._spawnLocations(); }) || [];
    if (spawns.length) {
      var sp = readPos(spawns[Math.floor(this.rng() * spawns.length)]), ang = this.rng() * Math.PI * 2, dist = Math.sqrt(this.rng()) * 12;
      target = makeVec(sp.x + Math.cos(ang) * dist, pos.y, sp.z + Math.sin(ang) * dist);
    }
  }
  if (!target) { var a2 = this.rng() * Math.PI * 2, d2 = Math.sqrt(this.rng()) * 40; target = makeVec(Math.cos(a2) * d2, pos.y, Math.sin(a2) * d2); }
  this.target = target; this._retargetIn = 2.5 + this.rng() * 2.5; this._retarget = this._retargetIn; this._justRetargeted = true;
  return target;
};
BotBrain.prototype.nextInput = function (dt, rec) {
  dt = isNum(dt) && dt > 0 ? dt : 1 / 60;
  if (!rec) return { vx: 0, vz: 0, jump: false, yaw: 0 };
  var pos = cloneVec(att(function () { return (rec.state && rec.state.position) || readPos(rec.root); }));
  var speed = num(att(function () { return Number(rec.humanoid.WalkSpeed); }), 16);
  if (!(speed > 0)) speed = 16;
  var stuck = false;
  if (!this._anchorPos) { this._anchorPos = cloneVec(pos); this._anchorTimer = 0; }
  this._anchorTimer += dt;
  if (this._anchorTimer >= 1) {
    var adx = pos.x - this._anchorPos.x, adz = pos.z - this._anchorPos.z;
    if (Math.sqrt(adx * adx + adz * adz) < 0.1) stuck = true;
    this._anchorPos = cloneVec(pos); this._anchorTimer = 0;
  }
  this.lastPos = cloneVec(pos); this._retarget -= dt;
  var needPick = !this.target || this._retarget <= 0;
  if (this.target) { var dx0 = this.target.x - pos.x, dz0 = this.target.z - pos.z; if (Math.sqrt(dx0 * dx0 + dz0 * dz0) < 1.2 && Math.abs(this.target.y - pos.y) < 4) needPick = true; }
  if (needPick) this._pickTarget(rec, pos);
  if (stuck) { this.target = null; this._retarget = 0; }
  if (!this.target) return { vx: 0, vz: 0, jump: stuck, yaw: isNum(rec.yaw) ? rec.yaw : 0 };
  var dx = this.target.x - pos.x, dz = this.target.z - pos.z, dist = Math.sqrt(dx * dx + dz * dz);
  var mvx = dist > 0.05 ? dx / dist * speed : 0, mvz = dist > 0.05 ? dz / dist * speed : 0;
  var grounded = !!(rec.grounded || att(function () { return rec.state && rec.state.grounded; }));
  var jump = grounded && (this.target.y > pos.y + 1.5 || this.rng() < 0.02);
  if (stuck) jump = true;
  return { vx: mvx, vz: mvz, jump: !!jump, yaw: (mvx !== 0 || mvz !== 0) ? Math.atan2(mvx, mvz) : (isNum(rec.yaw) ? rec.yaw : 0) };
};
/* ---------- Server (authoritative simulation) ---------- */
var DEFAULT_BOT_NAMES = ['BuilderBob', 'NoobSlayer99', 'Guest1337', 'xXProGamerXx', 'BaconHair', 'SirBlocksALot'];
function Server(game, opts) {
  if (!(this instanceof Server)) return new Server(game, opts);
  opts = opts || {};
  this.game = game || null;
  this.transport = unwrapTransport(opts.transport || null, 'server');
  this.players = new Map(); this._nextId = 1;
  this.PlayerAdded = makeSignal(); this.PlayerRemoving = makeSignal();
  this._rng = rng(((Date.now() >>> 0) ^ 0x9e3779b9) >>> 0);
  this._playersService = playersServiceOf(this.game);
  this._externalPlayerAdded = null; this._externalPlayerRemoving = null;
  var svc = this._playersService;
  if (svc) {
    if (!att(function () { return svc.PlayerAdded; })) safeSet(svc, 'PlayerAdded', this.PlayerAdded);
    else if (svc.PlayerAdded !== this.PlayerAdded) this._externalPlayerAdded = svc.PlayerAdded;
    if (!att(function () { return svc.PlayerRemoving; })) safeSet(svc, 'PlayerRemoving', this.PlayerRemoving);
    else if (svc.PlayerRemoving !== this.PlayerRemoving) this._externalPlayerRemoving = svc.PlayerRemoving;
  }
  if (this.transport) { var self = this; att(function () { self.transport.onMessage = function (msg) { self._onTransportMessage(msg); }; }); }
}
Server.prototype._onTransportMessage = function (msg) {
  if (!msg || typeof msg !== 'object') return;
  if (msg.type === 'input' && msg.input) {
    var id = (msg.id !== undefined && msg.id !== null) ? msg.id : ((msg.playerId !== undefined && msg.playerId !== null) ? msg.playerId : null);
    if (id === null && this.players.size === 1) { var f = this.players.keys().next(); if (!f.done) id = f.value; }
    if (id !== null) this.setInput(id, msg.input);
  } else if (msg.type === 'chat' && typeof msg.text === 'string' && BF.Chat) BF.Chat.post(msg.author || 'Player', msg.text);
};
Server.prototype._firePlayerAdded = function (rec) { fireSignal(this.PlayerAdded, rec.player, rec); if (this._externalPlayerAdded) fireSignal(this._externalPlayerAdded, rec.player, rec); };
Server.prototype._firePlayerRemoving = function (rec) { fireSignal(this.PlayerRemoving, rec.player, rec); if (this._externalPlayerRemoving) fireSignal(this._externalPlayerRemoving, rec.player, rec); };
Server.prototype._spawnLocations = function () {
  var ws = workspaceOf(this.game);
  if (!ws) return [];
  var all = descendantsOf(ws), out = [];
  for (var i = 0; i < all.length; i++) if (classNameOf(all[i]).toLowerCase().indexOf('spawnlocation') >= 0) out.push(all[i]);
  return out;
};
Server.prototype._findSpawnPos = function (rec) {
  var spawns = this._spawnLocations();
  if (spawns.length) {
    var idx = 0;
    if (rec) { var ri = Math.floor(num(rec.respawnIndex, 0)); idx = ((ri % spawns.length) + spawns.length) % spawns.length; }
    var part = spawns[idx], p = readPos(part), s = readSize(part, makeVec(6, 1, 6));
    /* M1: spread characters over the pad (golden-angle ring, inside a 6-stud pad)
       so 10-12 bots do not stack on one spot. Spawn with no record stays centred. */
    var k = rec ? num(rec.id, 0) : 0, ang = k * 2.399963, rad = Math.min(2.0, 0.8 * Math.sqrt(k));
    return makeVec(p.x + Math.cos(ang) * rad, p.y + (Math.abs(s.y) || 1) / 2 + 2.5 + 0.1, p.z + Math.sin(ang) * rad);
  }
  return makeVec(0, 5, 0);
};
Server.prototype.findSpawn = function (rec) { return this._findSpawnPos(rec); };
Server.prototype._makeState = function (pos) {
  var st = att(function () { return BF.Physics && typeof BF.Physics.makeCharacterState === 'function' ? BF.Physics.makeCharacterState(cloneVec(pos)) : null; });
  if (st && typeof st === 'object') {
    if (!isVecLike(st.position)) st.position = cloneVec(pos);
    if (!isVecLike(st.velocity)) st.velocity = makeVec(0, 0, 0);
    if (!isVecLike(st.size)) st.size = makeVec(2, 5, 1);
    if (!('grounded' in st)) st.grounded = false;
    return st;
  }
  return { position: cloneVec(pos), velocity: makeVec(0, 0, 0), size: makeVec(2, 5, 1), grounded: false };
};
Server.prototype._syncCharacterParts = function (rec) {
  if (!rec || !rec.state) return;
  var pos = rec.state.position, yaw = isNum(rec.yaw) ? rec.yaw : 0;
  syncPart(rec.root, pos, yaw);
  if (rec.head) syncPart(rec.head, makeVec(vx(pos), vy(pos) + 1.8, vz(pos)), yaw);
};
Server.prototype.spawnPlayer = function (name, opts) {
  opts = opts || {};
  var playerName = (name === null || name === undefined || String(name) === '') ? ('Player' + this._nextId) : String(name);
  var id = this._nextId++;
  var player = createInstance('Player', (this._playersService || playersServiceOf(this.game)) || undefined);
  setProps(player, { Name: playerName, DisplayName: playerName, UserId: (opts.userId !== undefined && opts.userId !== null) ? opts.userId : id * 1000 });
  if (opts.teamColor !== undefined && opts.teamColor !== null) safeSet(player, 'TeamColor', opts.teamColor);
  var ws = workspaceOf(this.game);
  var rec = {
    id: id, player: player, name: playerName, character: null, humanoid: null, root: null, head: null,
    state: null, yaw: 0, input: { vx: 0, vz: 0, jump: false, yaw: 0 }, bot: null,
    deadTimer: 0, respawnIndex: 0, grounded: false, serverRef: this,
    teamColor: (opts.teamColor !== undefined ? opts.teamColor : null), isBot: !!opts.isBot, _yawExplicit: false
  };
  rec.state = this._makeState(this._findSpawnPos(rec));
  var model = createInstance('Model', ws || undefined);
  safeSet(model, 'Name', playerName + '_Character');
  var root = setProps(createInstance('Part', model), { Name: 'HumanoidRootPart', Size: makeVec(2, 5, 1), Transparency: 1, CanCollide: false, Anchored: true });
  var head = setProps(createInstance('Part', model), { Name: 'Head', Size: makeVec(1.2, 1.2, 1.2), Transparency: 1, CanCollide: false, Anchored: true });
  var humanoid = setProps(createInstance('Humanoid', model), { Name: 'Humanoid', Health: 100, WalkSpeed: 16, JumpPower: 30 });
  rec.character = model; rec.root = root; rec.head = head; rec.humanoid = humanoid;
  markRuntimeRecursive(model); markRuntimeOne(root); markRuntimeOne(head); markRuntimeOne(humanoid);
  this._syncCharacterParts(rec);
  safeSet(player, 'Character', model);
  this.players.set(id, rec);
  this._firePlayerAdded(rec);
  if (this.transport && typeof this.transport.send === 'function') { var sent = att(function () { this.transport.send({ type: 'welcome', id: id }); return true; }.bind(this)); if (!sent) warn('[BF.Network] welcome send failed'); }
  return rec;
};
Server.prototype._resolvePlayer = function (idOrPlayer) {
  if (idOrPlayer === null || idOrPlayer === undefined) return null;
  if (typeof idOrPlayer === 'number') return this.players.get(idOrPlayer) || null;
  if (typeof idOrPlayer === 'string') {
    var byName = this.getPlayerByName(idOrPlayer);
    if (byName) return byName;
    if (/^\d+$/.test(idOrPlayer)) return this.players.get(Number(idOrPlayer)) || null;
    return null;
  }
  if (typeof idOrPlayer === 'object') {
    if (idOrPlayer.id !== undefined && this.players.get(idOrPlayer.id) === idOrPlayer) return idOrPlayer;
    var vals = Array.from(this.players.values());
    for (var i = 0; i < vals.length; i++) { if (vals[i] === idOrPlayer || vals[i].player === idOrPlayer) return vals[i]; if (idOrPlayer.player && vals[i].player === idOrPlayer.player) return vals[i]; }
  }
  return null;
};
Server.prototype.getPlayer = function (id) { return this._resolvePlayer(id); };
Server.prototype.removePlayer = function (idOrPlayer) {
  var rec = this._resolvePlayer(idOrPlayer);
  if (!rec) return false;
  this._firePlayerRemoving(rec); this.players.delete(rec.id);
  if (rec.character) destroyInstance(rec.character);
  if (rec.player) destroyInstance(rec.player);
  return true;
};
Server.prototype.getPlayers = function () { return Array.from(this.players.values()); };
Server.prototype.getPlayerByName = function (name) {
  if (name === null || name === undefined) return null;
  var target = String(name), vals = Array.from(this.players.values()), i, nm;
  for (i = 0; i < vals.length; i++) { nm = vals[i].name || att(function () { return vals[i].player.Name; }); if (nm === target) return vals[i]; }
  for (i = 0; i < vals.length; i++) { nm = vals[i].name || att(function () { return vals[i].player.Name; }); if (nm && String(nm).toLowerCase() === target.toLowerCase()) return vals[i]; }
  return null;
};
Server.prototype.setInput = function (id, input) {
  var rec = this._resolvePlayer(id);
  if (!rec) return null;
  input = input || {};
  var walkSpeed = num(att(function () { return Number(rec.humanoid.WalkSpeed); }), 16);
  if (!(walkSpeed > 0)) walkSpeed = 16;
  var ivx = input.vx, ivz = input.vz;
  if ((ivx === undefined || ivx === null) && isVecLike(input.velocity)) ivx = vx(input.velocity);
  if ((ivz === undefined || ivz === null) && isVecLike(input.velocity)) ivz = vz(input.velocity);
  if ((ivx === undefined || ivx === null) && isVecLike(input.velocityXZ)) ivx = vx(input.velocityXZ);
  if ((ivz === undefined || ivz === null) && isVecLike(input.velocityXZ)) ivz = vz(input.velocityXZ);
  var outVx = num(ivx, 0), outVz = num(ivz, 0), sp = Math.sqrt(outVx * outVx + outVz * outVz);
  if (sp > walkSpeed && sp > 0) { outVx = outVx / sp * walkSpeed; outVz = outVz / sp * walkSpeed; }
  var hasYaw = isNum(input.yaw);
  rec._yawExplicit = hasYaw;
  rec.input = { vx: outVx, vz: outVz, jump: !!input.jump, yaw: hasYaw ? Number(input.yaw) : (isNum(rec.yaw) ? rec.yaw : 0) };
  return rec.input;
};
Server.prototype._colliders = function () {
  var ws = workspaceOf(this.game);
  if (!ws) return [];
  var all = descendantsOf(ws), out = [];
  for (var i = 0; i < all.length; i++) {
    var inst = all[i];
    if (!inst || att(function () { return inst._runtime === true; })) continue;
    var cn = classNameOf(inst), size = att(function () { return isVecLike(inst.Size) ? inst.Size : (isVecLike(inst.size) ? inst.size : null); });
    if (!(cn === 'Part' || cn === 'SpawnLocation' || /Part$/.test(cn)) && !size) continue;
    var can = att(function () { if ('CanCollide' in inst) return !!inst.CanCollide; if ('canCollide' in inst) return !!inst.canCollide; return true; }, true);
    if (!can) continue;
    if (size && Math.abs(vx(size)) === 0 && Math.abs(vy(size)) === 0 && Math.abs(vz(size)) === 0) continue;
    out.push(inst);
  }
  return out;
};
Server.prototype.respawn = function (recOrId) {
  var rec = this._resolvePlayer(recOrId);
  if (!rec) return false;
  var spawns = this._spawnLocations(), pos = this._findSpawnPos(rec);
  if (spawns.length) rec.respawnIndex = (Math.floor(num(rec.respawnIndex, 0)) + 1) % spawns.length;
  if (!rec.state) rec.state = this._makeState(pos);
  else {
    rec.state.position = cloneVec(pos);
    if (isVecLike(rec.state.velocity)) setVecInPlace(rec.state.velocity, 0, 0, 0); else rec.state.velocity = makeVec(0, 0, 0);
    if (!isVecLike(rec.state.size)) rec.state.size = makeVec(2, 5, 1);
    rec.state.grounded = false;
  }
  rec.grounded = false; rec.deadTimer = 0;
  if (rec.humanoid) { att(function () { if (typeof rec.humanoid.Heal === 'function') rec.humanoid.Heal(100); }); if (healthOf(rec.humanoid) !== 100) safeSet(rec.humanoid, 'Health', 100); }
  this._syncCharacterParts(rec);
  return rec;
};
Server.prototype._snapshotPlayers = function () {
  var out = [], vals = Array.from(this.players.values());
  for (var i = 0; i < vals.length; i++) {
    var rec = vals[i];
    var p = (rec.state && rec.state.position) ? rec.state.position : readPos(rec.root);
    out.push({ id: rec.id, name: rec.name || att(function () { return rec.player.Name; }) || '', x: vx(p), y: vy(p), z: vz(p), yaw: isNum(rec.yaw) ? rec.yaw : 0, health: healthOf(rec.humanoid), grounded: !!(rec.grounded || att(function () { return rec.state && rec.state.grounded; })) });
  }
  return out;
};
Server.prototype.step = function (dt) {
  dt = isNum(dt) && dt > 0 ? dt : 1 / 60;
  var gravity = num(att(function () { return Number(workspaceOf(this.game).Gravity); }.bind(this)), 60);
  var colliders = this._colliders(), recs = Array.from(this.players.values());
  for (var i = 0; i < recs.length; i++) {
    var rec = recs[i];
    if (!this.players.has(rec.id)) continue;
    if (rec.bot && typeof rec.bot.nextInput === 'function') {
      var botInput = att(function () { return rec.bot.nextInput(dt, rec); });
      if (botInput) this.setInput(rec.id, botInput);
      if (rec.bot._justRetargeted) {
        rec.bot._justRetargeted = false;
        if (this._rng() < 0.04 && BF.Chat) { var lines = (rec.bot.chatLines && rec.bot.chatLines.length) ? rec.bot.chatLines : BOT_CHAT_LINES; BF.Chat.post(rec.name || 'Bot', lines[Math.floor(this._rng() * lines.length)]); }
      }
    }
    if (healthOf(rec.humanoid) <= 0) {
      rec.deadTimer = num(rec.deadTimer, 0) + dt;
      if (rec.state && isVecLike(rec.state.velocity)) setVecInPlace(rec.state.velocity, 0, 0, 0);
      if (rec.deadTimer > 2) this.respawn(rec); else this._syncCharacterParts(rec);
      continue;
    }
    if (!BF.Physics || typeof BF.Physics.stepCharacter !== 'function') throw new Error('BF.Physics.stepCharacter is not available (physics.js must load before network simulation)');
    if (!rec.state) rec.state = this._makeState(makeVec(0, 5, 0));
    var input = rec.input || { vx: 0, vz: 0, jump: false, yaw: rec.yaw };
    var velocityXZ = makeVec(num(input.vx, 0), 0, num(input.vz, 0));
    var jumpPower = num(att(function () { return Number(rec.humanoid.JumpPower); }), 30);
    var groundedNow = BF.Physics.stepCharacter(rec.state, dt, { gravity: gravity, colliders: colliders, velocityXZ: velocityXZ, jump: !!input.jump && !!rec.state.grounded, jumpPower: jumpPower });
    if (typeof groundedNow === 'boolean') rec.state.grounded = groundedNow;
    rec.grounded = !!rec.state.grounded;
    // Facing: explicit input yaw wins; otherwise face movement (yaw=atan2(dir.x,dir.z)).
    if (rec._yawExplicit && isNum(input.yaw)) rec.yaw = Number(input.yaw);
    else if (velocityXZ.x !== 0 || velocityXZ.z !== 0) rec.yaw = Math.atan2(velocityXZ.x, velocityXZ.z);
    this._syncCharacterParts(rec);
    if (rec.state && vy(rec.state.position) < -60) damageHumanoid(rec.humanoid, 10000);
  }
  var snapshot = { type: 'snapshot', players: this._snapshotPlayers() };
  if (this.transport && typeof this.transport.send === 'function') { var sent = att(function () { this.transport.send(snapshot); return true; }.bind(this)); if (!sent) warn('[BF.Network] snapshot send failed'); }
  return snapshot;
};
Server.prototype.attachBots = function (count, names) {
  var n = isNum(count) ? Math.max(0, Math.floor(count)) : 0, created = [];
  for (var i = 0; i < n; i++) {
    var base, cycle;
    if (Array.isArray(names) && names.length) { base = String(names[i % names.length]); cycle = Math.floor(i / names.length); }
    else { base = DEFAULT_BOT_NAMES[i % DEFAULT_BOT_NAMES.length]; cycle = Math.floor(i / DEFAULT_BOT_NAMES.length); }
    var candidate = cycle > 0 ? base + String(cycle + 1) : base, suffix = 2;
    while (this.getPlayerByName(candidate)) { candidate = base + String(suffix); suffix++; }
    var rec = this.spawnPlayer(candidate, { isBot: true });
    rec.bot = new BotBrain(Math.floor(this._rng() * 4294967296) >>> 0, { serverRef: this });
    rec.bot.name = candidate;
    created.push(rec);
  }
  return created;
};
/* ---------- Client (pure glue over a transport) ---------- */
function Client(transport, name) {
  if (!(this instanceof Client)) return new Client(transport, name);
  this.transport = unwrapTransport(transport || null, 'client');
  this.name = (name === null || name === undefined || String(name) === '') ? 'Player' : String(name);
  this.id = null; this.state = 'disconnected'; this.players = new Map();
  this.onSnapshot = makeSignal(); this.OnSnapshot = this.onSnapshot;
  this.onWelcome = makeSignal(); this.onChat = makeSignal();
  this.lastSnapshot = null; this.lastChat = null;
}
Client.prototype._handleMessage = function (msg) {
  if (!msg || typeof msg !== 'object') return;
  if (msg.type === 'welcome') { this.id = (msg.id !== undefined ? msg.id : null); this.state = 'connected'; fireSignal(this.onWelcome, msg); }
  else if (msg.type === 'snapshot') {
    this.lastSnapshot = msg; this.players.clear();
    var list = Array.isArray(msg.players) ? msg.players : [];
    for (var i = 0; i < list.length; i++) { var p = list[i]; if (p && p.id !== undefined && p.id !== null) this.players.set(p.id, p); }
    fireSignal(this.onSnapshot, msg, list);
  } else if (msg.type === 'chat') { this.lastChat = msg; fireSignal(this.onChat, msg); }
  else if ((msg.type === 'playerRemoving' || msg.type === 'playerLeft') && msg.id !== undefined && msg.id !== null) this.players.delete(msg.id);
};
Client.prototype.connect = function () {
  var self = this;
  if (!this.transport) { this.state = 'disconnected'; return Promise.resolve(this); }
  att(function () { self.transport.onMessage = function (msg) { self._handleMessage(msg); }; });
  if (typeof this.transport.connect === 'function') {
    var result = att(function () { return self.transport.connect(); });
    if (result && typeof result.then === 'function') {
      var handled = result.then(function () {
        if (self.id !== null || !self.transport || self.transport.state === 'open' || self.transport.state === undefined) self.state = 'connected';
        return self;
      }, function () { self.state = 'error'; return self; });
      handled.catch(function () {});
      return handled;
    }
    this.state = (this.id !== null || this.transport.state === 'open' || this.transport.state === undefined) ? 'connected' : 'connecting';
    return Promise.resolve(this);
  }
  if (this.state === 'disconnected') this.state = 'connected';
  return Promise.resolve(this);
};
Client.prototype.sendInput = function (input) {
  if (!this.transport || typeof this.transport.send !== 'function') return false;
  return !!att(function () { this.transport.send({ type: 'input', input: input || {} }); return true; }.bind(this));
};
Client.prototype.disconnect = function () {
  var was = this.state; this.state = 'disconnected';
  if (this.transport && typeof this.transport.close === 'function' && (this.transport.url !== undefined || was === 'connected')) att(function () { this.transport.close(); }.bind(this));
  return true;
};
Client.prototype.getPlayers = function () { return Array.from(this.players.values()); };
Client.prototype.getPlayerByName = function (name) { var vals = Array.from(this.players.values()); for (var i = 0; i < vals.length; i++) if (vals[i].name === name) return vals[i]; return null; };
/* ---------- exports ---------- */
BF.Network = {
  rng: rng, makeShareCode: makeShareCode, decodeShareCode: decodeShareCode,
  encodeShare: makeShareCode, decodeShare: decodeShareCode,
  fnv1a32hex8: fnv1a32hex8, copyShareCode: copyTextToClipboard, copyTextToClipboard: copyTextToClipboard,
  LoopbackPair: LoopbackPair, createLoopback: createLoopback, createLoopbackPair: createLoopback,
  WebSocketTransport: WebSocketTransport,
  createWebSocketTransport: function (url) { return new WebSocketTransport(url); },
  Server: Server, BotBrain: BotBrain, Client: Client
};
})(typeof globalThis !== 'undefined' ? globalThis : this);
