'use strict';
// fetch for one request on a connection of its own, never a kept-alive one: one the network forgot
// breaks off, and whether bb ran the tool would be unknown. Node's fetch can't do that ("Connection:
// close" still goes over an idle connection, and only then closes it). For string bodies.

const http = require('http');
const https = require('https');
const { Readable } = require('stream');

function freshFetch(url, { method = 'GET', headers = {}, body = '', signal } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const req = (u.protocol === 'https:' ? https : http).request(
      u,
      { method, headers: { ...headers, 'Content-Length': Buffer.byteLength(body), Connection: 'close' }, agent: false, signal },
      (res) => {
        const h = new Headers();
        for (let i = 0; i < res.rawHeaders.length; i += 2) h.append(res.rawHeaders[i], res.rawHeaders[i + 1]);
        const empty = [204, 205, 304].includes(res.statusCode);
        if (empty) res.resume();
        resolve(new Response(empty ? null : Readable.toWeb(res), { status: res.statusCode, headers: h }));
      },
    );
    // A timeout is told as fetch tells it: by the signal's own reason.
    req.on('error', (ex) => reject(signal && signal.aborted ? signal.reason : ex));
    req.end(body);
  });
}

module.exports = { freshFetch };
