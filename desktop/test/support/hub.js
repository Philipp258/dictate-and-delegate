'use strict';
// A hub on the services of support/app.js, with nothing that records, for what it does with kept recordings.

const fs = require('fs');
const path = require('path');
const { Hub } = require('../../src/core/hub');
const writer = require('../../src/core/writer');

/** ctx: from app(). Gives ctx its hub, and ctx.told: what was told as a problem. */
function hubOn(ctx, { ready = true } = {}) {
  const { data } = ctx.files, tmp = path.join(data, 'tmp');
  ctx.files.recordings = path.join(data, 'recordings-now');
  for (const d of [tmp, ctx.files.recordings]) fs.mkdirSync(d, { recursive: true });
  ctx.told = [];
  ctx.openRouter.ready = () => ready;
  ctx.hub = new Hub({
    prefs: ctx.prefs,
    version: ctx.version,
    log: ctx.log,
    dir: ctx.files.recordings,
    tmp,
    writer: { ...writer.bound(ctx), delete: (id) => writer.delete(ctx, id) },
    links: { quietly: () => null, warm() {}, cool() {} },
    access: { missing: () => '', models: () => null, socket: null, service: (_kind, _translating, speech) => ({ speech }) },
    openRouter: ctx.openRouter,
    attachments: ctx.attachments,
    archive: ctx.archive,
    assistantName: () => 'Ada',
    microphone: { reopen() {}, close() {} },
    problem: (p) => ctx.told.push(p),
    resolved: () => {},
  });
  return ctx.hub;
}

module.exports = { hubOn };
