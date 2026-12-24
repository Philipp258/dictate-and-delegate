#!/usr/bin/env node
'use strict';
// How well a call's end of turn is judged: labelled turns ({ id, text, label: "send" | "hold",
// kind: a free-form category, reported per kind }; somebody's real speech, so keep them outside the
// repo) through Jev, with the decision the call makes on them. Compares Jev's question in this
// checkout with an older jev.js, at the thresholds given. Real money: about $0.00003 a turn on your
// own OpenRouter key.
//
//   git show <commit>:macos/src/core/jev.js > old-jev.js   (fix its require paths to src/core/)
//   OPENROUTER_API_KEY=… node scripts/qa/turn-eval.js cases.json old-jev.js [report.md]
const fs = require('fs');
const path = require('path');
const HandsFree = require('../../src/core/handsfree');
const jev = require('../../src/core/jev');

const URL = 'https://openrouter.ai/api/alpha/decisions';
const SEND_WORDS = ['over'], END_WORDS = ['end the call'];
/** The call's thresholds: a pause without a send word needs SEND_AT, one with it the value tried. */
const SEND_AT = 0.7, THRESHOLDS = [0.3, 0.4, 0.5, 0.6];
/** The threshold the call uses: for the odd/even-id split, the per-kind table and the list of wrong decisions. */
const CHOSEN = Number(process.env.TURN_SEND_AT || 0.6);

async function ask(body) {
  for (let attempt = 0; ; attempt++) {
    const r = await fetch(URL, { method: 'POST', headers: { Authorization: 'Bearer ' + process.env.OPENROUTER_API_KEY, 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    const text = await r.text();
    if (r.ok) return jev.turnVerdict(JSON.parse(text));
    if (attempt >= 2) throw new Error(`HTTP ${r.status}: ${text.slice(0, 200)}`);
    await new Promise((res) => setTimeout(res, 1000 * (attempt + 1)));
  }
}

async function pool(items, n, fn) {
  const out = new Array(items.length);
  let next = 0;
  await Promise.all(Array.from({ length: n }, async () => {
    while (next < items.length) {
      const i = next++;
      out[i] = await fn(items[i]);
    }
  }));
  return out;
}

/** Before: only the exact send word counts; it sends unless Jev is under 0.3. */
function decideBefore(c, v) {
  const over = HandsFree.endsWith(c.text, SEND_WORDS) != null;
  if (HandsFree.endings(c.text, SEND_WORDS) >= 2) return true;
  return v.send >= (over ? 0.3 : SEND_AT);
}

/** After: a send word as heard (also "or", "Ova") asks Jev with its context; t is the threshold. */
function decideAfter(c, v, t) {
  const heard = HandsFree.sendCandidates(SEND_WORDS);
  if (HandsFree.onlySendWords(c.text, SEND_WORDS)) return false;
  if (HandsFree.endings(c.text, heard) >= 2) return true;
  return v.send >= (HandsFree.endsWith(c.text, heard) != null ? t : SEND_AT);
}

function score(cases, sent) {
  let tp = 0, fp = 0, fn = 0, tn = 0;
  const wrong = [];
  cases.forEach((c, i) => {
    const s = sent[i], want = c.label === 'send';
    if (s && want) tp++;
    else if (s && !want) (fp++, wrong.push(c));
    else if (!s && want) (fn++, wrong.push(c));
    else tn++;
  });
  return { tp, fp, fn, tn, accuracy: (tp + tn) / cases.length, wrong };
}

async function main() {
  const [casesPath, oldPath, reportPath] = process.argv.slice(2);
  const cases = JSON.parse(fs.readFileSync(casesPath, 'utf8'));
  const old = require(path.resolve(oldPath));
  const heard = HandsFree.sendCandidates(SEND_WORDS);
  const before = await pool(cases, 8, (c) => ask(old.turnBody(c.text, SEND_WORDS, END_WORDS)));
  const after = await pool(cases, 8, (c) => {
    const cut = HandsFree.endsWith(c.text, heard);
    const candidate = cut == null ? '' : HandsFree.normalize(c.text).split(' ').pop();
    return ask(jev.turnBody(c.text, SEND_WORDS, END_WORDS, { candidate, pauseBeforeMs: null, quietAfterMs: null }));
  });
  const lines = [`# End of turn on ${cases.length} turns (${cases.filter((c) => c.label === 'send').length} send, ${cases.filter((c) => c.label === 'hold').length} hold)`, ''];
  const row = (name, s) => `| ${name} | ${s.tp} | ${s.fn} | ${s.fp} | ${s.tn} | ${(100 * s.accuracy).toFixed(0)}% |`;
  lines.push('| | sent right | missed (not sent) | misfired (sent wrongly) | held right | accuracy |', '|---|---|---|---|---|---|');
  const b = score(cases, cases.map((c, i) => decideBefore(c, before[i])));
  lines.push(row('before', b));
  const results = {};
  for (const t of THRESHOLDS) {
    results[t] = score(cases, cases.map((c, i) => decideAfter(c, after[i], t)));
    lines.push(row(`after, send at ${t}`, results[t]));
  }
  // Tuned on the same turns: the halves (odd and even ids) show whether it only fits these.
  for (const [name, odd] of [['odd ids', 1], ['even ids', 0]]) {
    const idx = cases.map((c, i) => (c.id % 2 === odd ? i : -1)).filter((i) => i >= 0);
    const sub = idx.map((i) => cases[i]);
    lines.push(row(`before, ${name}`, score(sub, idx.map((i) => decideBefore(cases[i], before[i])))));
    lines.push(row(`after ${CHOSEN}, ${name}`, score(sub, idx.map((i) => decideAfter(cases[i], after[i], CHOSEN)))));
  }
  const kinds = [...new Set(cases.map((c) => c.kind))];
  lines.push('', `| kind | turns | before right | after right (${CHOSEN}) |`, '|---|---|---|---|');
  for (const k of kinds) {
    const idx = cases.map((c, i) => (c.kind === k ? i : -1)).filter((i) => i >= 0);
    const right = (decide) => idx.filter((i) => decide(i) === (cases[i].label === 'send')).length;
    lines.push(`| ${k} | ${idx.length} | ${right((i) => decideBefore(cases[i], before[i]))} | ${right((i) => decideAfter(cases[i], after[i], CHOSEN))} |`);
  }
  lines.push('', `## Wrong after (send at ${CHOSEN})`, '');
  cases.forEach((c, i) => {
    const s = decideAfter(c, after[i], CHOSEN);
    if (s !== (c.label === 'send')) lines.push(`- ${c.id} (${c.kind}, want ${c.label}): ${after[i].choice} ${after[i].send.toFixed(2)} (before ${before[i].choice} ${before[i].send.toFixed(2)}) …${c.text.slice(-90)}`);
  });
  const report = lines.join('\n') + '\n';
  if (reportPath) fs.writeFileSync(reportPath, report);
  process.stdout.write(report);
}

main().catch((e) => {
  console.error(e);
  process.exit(1);
});
