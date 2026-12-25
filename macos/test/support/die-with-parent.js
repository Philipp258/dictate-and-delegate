'use strict';
// Loaded before the app (electron -r) by the headless runs, which start it as the leader of its own
// process group. Chromium's helpers live on when the app is killed, crashes or loses its display,
// some of them at full load. So a small process beside it watches: when the app or what started it
// is gone, the whole group goes.
require('child_process')
  .spawn('/bin/sh', ['-c', 'while kill -0 "$1" && kill -0 "$2"; do sleep 1; done 2>/dev/null; kill -KILL "-$1" 2>/dev/null', 'die-with-parent', String(process.pid), String(process.ppid)], { detached: true, stdio: 'ignore' })
  .unref();
