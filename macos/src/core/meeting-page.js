'use strict';
// The assistant's page of a meeting, closed off: it was written from what people said, so it may do
// what a page alone can (scripts, styles, pictures in it), and reach nothing: no address, no other
// file. Main/transcript.js holds the network shut as well.

const RULES = "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'";
/** WebRTC knows no such rules; the window's session has no way out for it either. */
const ALONE = "for(const k of ['RTCPeerConnection','webkitRTCPeerConnection'])delete window[k];";
/** A click on a link goes to the window, which asks before the browser opens it. */
const LINKS = "addEventListener('click',(e)=>{const a=e.target.closest&&e.target.closest('a[href]');if(a&&/^https?:/.test(a.href))a.target='_top'},true)";

/** The page with its rules before anything else in it. */
function closedOff(html) {
  const head = /^\uFEFF?\s*(?:<!--[^]*?-->\s*)*(?:<!doctype[^>]*>)?/i.exec(html)[0];
  const doctype = (/<!doctype[^>]*>$/i.exec(head) || ['<!doctype html>'])[0];
  return `${doctype}<meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="${RULES}"><meta http-equiv="x-dns-prefetch-control" content="off"><script>${ALONE}${LINKS}</script>` + html.substring(head.length);
}

module.exports = { closedOff };
