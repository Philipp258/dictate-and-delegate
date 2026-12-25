'use strict';
// How costs read: dollars with your own keys, credits in cloud mode (1,000 credits are one dollar
// of what the services cost), never dollars there.

const CREDITS = 1000;
let inCloud = () => false;

/** on(): is the cloud used right now? */
const useCredits = (on) => (inCloud = on);

/** 1.7 → "1.7 credits"; next to nothing isn't shown as 0. */
function credits(n) {
  const v = Number(n) || 0;
  if (v > 0 && v < 0.05) return 'under 0.1 credits';
  const text = new Intl.NumberFormat('en-US', { maximumFractionDigits: Math.abs(v) < 100 ? 1 : 0 }).format(v);
  return text + (text === '1' ? ' credit' : ' credits');
}

/** An amount in dollars with this many decimals ("$7.14"), or what it is in credits. */
function money(value, decimals) {
  if (inCloud()) return credits((Number(value) || 0) * CREDITS);
  return new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD', minimumFractionDigits: decimals, maximumFractionDigits: decimals }).format(Number(value) || 0);
}

module.exports = { money, credits, useCredits };
