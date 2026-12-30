'use strict';
// The computer's sound in a recording (src/main/recorder.js): the chat has to know that it's on, to tell who speaks.
const test = require('node:test');
const assert = require('node:assert/strict');
const Module = require('node:module');

const load = Module._load;
Module._load = (name, ...more) => (name === 'electron' ? { powerSaveBlocker: { start: () => 1, stop() {} } } : load(name, ...more));
const { Recorder } = require('../src/main/recorder');
Module._load = load;

/** A recording that goes on; refused: why the computer's sound can't be had. */
async function recording(refused = '') {
  const told = [];
  let sink;
  const audio = {
    listenStart: async (_what, s) => ((sink = s), { label: 'Microphone' }),
    listenSwitch: async () => refused,
    listenStop() {},
  };
  const r = { id: 'rec', computer: (on) => told.push((r.computerSound = on)), computerSound: false };
  const recorder = new Recorder({ ctx: { prefs: { get: (_key, other) => other }, log() {} }, audio, tell() {} });
  recorder.hub = { now: r, changed() {} };
  await recorder.open(r, false);
  clearInterval(recorder.watching);
  return { recorder, r, told, sink };
}

test('theChatKnowsWhetherTheComputersSoundIsOn', async () => {
  const { recorder, told } = await recording();
  await recorder.computerSound(true);
  await recorder.computerSound(false);
  assert.deepEqual(told, [true, false]);
});

test('theChatKnowsWhenTheComputersSoundStopsByItself', async () => {
  const { recorder, r, told, sink } = await recording();
  await recorder.computerSound(true);
  sink.computerStopped('It stopped.');
  assert.deepEqual(told, [true, false]);
  assert.equal(r.computerSound, false);
});

test('aRefusedComputersSoundIsNotOn', async () => {
  const { recorder, r, told } = await recording('not allowed');
  await recorder.computerSound(true);
  assert.deepEqual(told, [false]);
  assert.equal(r.computerNote, 'not allowed');
});
