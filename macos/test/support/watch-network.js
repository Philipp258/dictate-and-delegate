'use strict';
// Loaded before the app (electron -r): notes every request of the main process and every address it
// connects to, from the first moment on. For scripts/upgrade.sh.
const net = require('net');
global.__sent = [];
global.__hosts = [];
const connect = net.Socket.prototype.connect;
net.Socket.prototype.connect = function (...args) {
  const o = Array.isArray(args[0]) ? args[0][0] : args[0];
  if (o && typeof o === 'object' && !o.path) global.__hosts.push(`${o.host || o.hostname || 'localhost'}:${o.port}`);
  return connect.apply(this, args);
};
const real = globalThis.fetch;
globalThis.fetch = (url, o = {}) => {
  global.__sent.push({ method: o.method || 'GET', url: String(url), headers: { ...(o.headers || {}) }, body: typeof o.body === 'string' ? o.body : null });
  return real(url, o);
};
