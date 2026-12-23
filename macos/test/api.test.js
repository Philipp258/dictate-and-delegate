'use strict';
// The main window's API: its pure helpers (usage per month, Home's card, the money formats).
// The settings file has its own test. api.js loads Electron only in registerApi,
// so no mock is needed for these.

const test = require('node:test');
const assert = require('node:assert/strict');
const { HistoryEntry } = require('../src/core/history-entry');
const api = require('../src/main/api');
const { sameAccelerator } = require('../src/core/settings-file');

const entry = (json) => new HistoryEntry({ requests: 1, status: 'complete', ...json });
const at = (y, m, d, h = 12) => new Date(y, m, d, h).getTime();

test('usageForMonthCountsOnlyThatMonth', () => {
  const from = at(2026, 9, 1, 0);
  const to = at(2026, 10, 1, 0);
  const entries = [
    entry({ id: 'a', created: at(2026, 9, 3), model: 'm/speech', duration: 60, knownCost: '0.002' }),
    entry({ id: 'b', created: at(2026, 8, 30), model: 'm/speech', duration: 600, knownCost: '1' }),
    entry({ id: 'c', created: at(2026, 10, 1), model: 'm/speech', duration: 600, knownCost: '1' }),
  ];
  const u = api.usageForMonth(entries, from, to);
  assert.equal(u.spent, 0.002);
  assert.equal(u.seconds, 60);
  assert.equal(u.count, 1);
  assert.equal(u.partial, false);
});

test('usageForMonthSplitsCostByModel', () => {
  const e = entry({
    id: 'n1',
    created: at(2026, 9, 5),
    model: 'microsoft/mai-transcribe-2',
    duration: 30,
    knownCost: '0.00107',
    textModel: 'anthropic/claude-sonnet-5.5',
    textCost: '0.000323',
    jevCost: '0.00002',
    voiceModel: 'hexgrad/kokoro-82m',
    voiceCost: '0.0001',
    anthropicCost: '0.004',
  });
  const u = api.usageForMonth([e], at(2026, 9, 1, 0), at(2026, 10, 1, 0));
  const by = Object.fromEntries(u.byModel.map((m) => [m.id, m]));
  assert.equal(by['microsoft/mai-transcribe-2'].cost, 0.000627); // 0.00107 − text − Jev − voice
  assert.equal(by['microsoft/mai-transcribe-2'].seconds, 30);
  assert.equal(by['anthropic/claude-sonnet-5.5'].cost, 0.000323);
  assert.equal(by['~typesafe/jev-latest'].cost, 0.00002);
  assert.equal(by['hexgrad/kokoro-82m'].cost, 0.0001);
  // Anthropic credits are kept apart, never in the total.
  assert.equal(u.spent, 0.00107);
  assert.equal(u.credits, 0.004);
  // Sorted by id, as Android's TreeMap.
  assert.deepEqual(u.byModel.map((m) => m.id), [...u.byModel.map((m) => m.id)].sort());
});

test('usageForMonthCountsRedoneVersionsOnceForTime', () => {
  const first = entry({ id: 'r1', created: at(2026, 9, 5), model: 'a/x', duration: 40, knownCost: '0.001' });
  const redo = entry({ id: 'r2', recordingId: 'r1', created: at(2026, 9, 5, 13), model: 'b/y', duration: 40, knownCost: '0.003' });
  const u = api.usageForMonth([first, redo], at(2026, 9, 1, 0), at(2026, 10, 1, 0));
  assert.equal(u.seconds, 40);
  assert.equal(u.count, 1);
  assert.equal(u.spent, 0.004);
});

test('usageForMonthMarksUnreportedCosts', () => {
  const e = entry({ id: 'p', created: at(2026, 9, 5), model: 'a/x', duration: 10, knownCost: '0', unpriced: 1 });
  assert.equal(api.usageForMonth([e], at(2026, 9, 1, 0), at(2026, 10, 1, 0)).partial, true);
});

test('homeStatsSumsMonthAndLastFourteenDays', () => {
  const now = at(2026, 9, 29, 15);
  const s = api.homeStats(
    [
      entry({ id: 't', created: at(2026, 9, 29, 9), duration: 30, knownCost: '0.01' }),
      entry({ id: 'y', created: at(2026, 9, 28, 9), duration: 30, knownCost: '0.02' }),
      entry({ id: 'old', created: at(2026, 9, 10, 9), duration: 30, knownCost: '0.5' }),
      entry({ id: 'last', created: at(2026, 8, 20, 9), duration: 30, knownCost: '1' }),
    ],
    now,
  );
  assert.equal(s.spent, 0.53);
  assert.equal(s.seconds, 90);
  assert.equal(s.days.length, 14);
  assert.equal(s.days[13], 0.01);
  assert.equal(s.days[12], 0.02);
  assert.equal(s.days.reduce((a, b) => a + b, 0), 0.03);
});

test('monthStartGoesBackWithoutOverflow', () => {
  const now = at(2026, 2, 31, 10); // 31 March: February has no 31st.
  assert.equal(new Date(api.monthStart(1, now)).getMonth(), 1);
  assert.equal(new Date(api.monthStart(1, now)).getDate(), 1);
  assert.equal(new Date(api.monthStart(-1, now)).getMonth(), 3);
});

test('moneyFormatsAsAndroid', () => {
  assert.equal(api.amount(0), '$0.00');
  assert.equal(api.amount(0.0123), '$0.0123');
  assert.equal(api.amount(7.137), '$7.14');
  assert.equal(api.cost(0, true), '–');
  assert.equal(api.cost(0.0004, false), '$0.0004');
  assert.equal(api.exact(0.000015), '$0.000015');
  assert.equal(api.exact(0.0003), '$0.0003');
  assert.equal(api.duration(42), '42 s');
  assert.equal(api.duration(600), '10 min');
  assert.equal(api.duration(3900), '1 h 5 min');
});

test('sameAcceleratorIgnoresModifierOrder', () => {
  assert.equal(sameAccelerator('Shift+Alt+Space', 'Alt+Shift+Space'), true);
  assert.equal(sameAccelerator('Cmd+Shift+D', 'Shift+Command+D'), true);
  assert.equal(sameAccelerator('Alt+Space', 'Alt+Shift+Space'), false);
  assert.equal(sameAccelerator('', ''), false);
});

test('routeAndBadgeLikeMainActivity', () => {
  const done = { status: 'complete', text: 'Hi', created: 1, duration: 1 };
  const assistant = entry({ id: 'c', chiefThread: 'service.example', ...done });
  const failed = entry({ id: 'f', route: 'chief', chiefFailed: 'down', chiefTries: 1, ...done });
  const refined = entry({ id: 'r', processed: 'x' });
  assert.equal(api.routeLabel(assistant), 'Sent');
  assert.equal(api.routeLabel(failed), 'Not sent');
  assert.equal(api.routeLabel(refined), 'Refined');
  assert.equal(api.routeLabel(entry({ id: 'p' })), 'Transcript only');
  assert.equal(api.badge({ shown: assistant, versions: [assistant] }), 'Your assistant');
  assert.equal(api.badge({ shown: failed, versions: [failed] }), 'Your assistant · not sent');
  // Not written down: its audio isn't the saved recording here (no dictation), so it's gone.
  assert.equal(api.badge({ shown: entry({ id: 'x', status: 'pending' }), versions: [] }), 'audio gone');
  assert.equal(api.badge({ shown: entry({ id: 'o', version: 'original', ...done }), versions: [1] }), 'as said');
  assert.equal(api.checkDetail('text · Apartment application'), 'Refine · Apartment application');
  assert.equal(api.checkDetail('HTTP 500'), null);
});
