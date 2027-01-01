'use strict';
// Port of BuiltIn.java. The app's own assistant: a text model that has the chat before it, does what
// you ask, and without a request works out what the text is for and improves it towards that. It has
// no tools and keeps nothing between recordings.

const { tr } = require('./util');
const netLog = require('./net-log');
const openrouter = require('./openrouter');
const textModel = require('./text-model');
const jev = require('./jev');
const { Profile } = require('./profile');
const { said, english, YOU, BUILT_IN } = require('./chat');

const ROLE =
  'You are the assistant inside a voice recording app. A recording is a chat: a speech model writes down what is said (expect the odd misheard word), and the user hands it to you' +
  ' by choosing you. You get the whole chat so far, the newest part last.\n\n';

const TEXT =
  ROLE +
  'Usually the user dictated something and wants the finished text of it, to insert where they are writing. How to make it:\n\n' +
  textModel.DEFAULT_PROMPT.replace(/\n\nReply with the finished text only[^]*/, '') +
  '\n\nBeyond that:\n' +
  '- If you already gave a text in this chat and the user says more, give the complete new text with the change or the addition worked in, not only the new part.\n' +
  '- What was said before you were chosen can be part of the text or only its background: tell from what it is. If several people speak ("Me: …", "Person 2: …"), it is a' +
  ' conversation: do with it what "Me" asks; when nobody asks for anything, summarise it in a few lines.\n\n' +
  'How you answer: the app has two places. The text is a sheet whose content the user puts into the app they are writing in. The chat is where you two talk.\n' +
  '- The text goes between <insert title="…"> and </insert>: exactly the finished text, whole, ready to paste, and nothing else. The title is two to four words, in the user\'s' +
  ' language, that say what it is ("Email to Mr. Weber", "Shorter version").\n' +
  '- Outside of it, for the chat, one short sentence in the language the user speaks: what you did with it ("It\'s a short chat message now.", "It\'s a polite email now."), and anything they' +
  " have to know, such as a name you couldn't make out. Don't repeat the text there.\n" +
  '- If the user speaks to you instead (asks a question, wants something explained or worked out), just answer it there, briefly, without <insert>. Whatever they will use somewhere' +
  ' else (a message, a translation, a summary, a list) is a text.';

const ALOUD =
  ROLE +
  'Right now you are being talked with: your answer is read aloud to the user while they keep listening. Answer in the language they speak to you, in short spoken sentences: no lists, no' +
  ' headings, no markdown, no emoji. Say the answer first. Do what is asked with what you know and with what was said in the chat; you have no tools and no internet, so say plainly when' +
  ' something would need them. If the user dictates a text and wants it written or improved, put exactly that text between <insert title="two to four words that say what it is"> and' +
  " </insert>: it isn't read aloud, it is put where they can take it. It holds nothing they didn't say. Say outside of it in one short sentence that it's there.";

/** After the user's own instructions, which may be from a time when an answer was only the text. */
const PLACES = '\n\nWhatever these say about a text: the text itself stands between <insert title="…"> and </insert>, and one short sentence for the chat outside of it.';

const AGAIN = '[Again, please: another version.]';

/** The conversation up to this message, as the text model gets it: you, and what it answered itself. */
function messages(chat, request, names, attached) {
  let last = -1;
  chat.items.forEach((i, n) => {
    if (i.person() && i.request === request) last = n;
  });
  const out = [];
  let user = [],
    talk = [];
  const flush = () => {
    const text = said(talk, english, true);
    talk = [];
    if (text) user.push(text);
  };
  let answered = null; // The message its last answer was for: a sentence and a text are one answer.
  for (const x of chat.items.slice(0, last + 1)) {
    if ((x.held && !x.request) || x.screen) continue; // What belongs to a recording of the screen goes only with that.
    if (x.person()) {
      talk.push(x);
      continue;
    }
    if (x.who !== 'ASSISTANT' || !x.text.trim()) continue;
    flush();
    const own = x.insert ? '<insert title="' + x.title.replace(/"/g, "'") + '">' + x.text.trim() + '</insert>' : x.text.trim();
    if (x.number === YOU) user.push('[The user changed the text by hand. It is now:\n' + x.text.trim() + ']');
    else if (x.number !== BUILT_IN) user.push('[' + names(x) + ', another assistant, answered: ' + x.text.trim() + ']');
    else if (!user.length && x.request === answered) out[out.length - 1].content += '\n' + own;
    else {
      answered = x.request;
      out.push({ role: 'user', content: user.join('\n\n') || AGAIN }, { role: 'assistant', content: own });
      user = [];
    }
  }
  flush();
  const text = user.join('\n\n') || AGAIN;
  out.push({ role: 'user', content: attached.length ? [{ type: 'text', text }, ...attached] : text });
  return out;
}

function system(aloud, own, template, attached, about) {
  return (
    (aloud ? ALOUD : TEXT) +
    (own.trim() ? "\n\nThe user's own instructions, which come first:\n" + own + PLACES : '') +
    template +
    (attached ? textModel.ATTACHED : '') +
    (about.trim() ? '\n\nAbout the user:\n' + about : '')
  );
}

/** The user's own instructions for texts, "" when they are the app's. */
function instructions(prefs) {
  const p = new Profile(prefs).refinePrompt();
  return !p || p === textModel.DEFAULT_PROMPT ? '' : p;
}

const INSERT = /<insert(?:\s([^>]*))?>([^]*?)(?:<\/insert>|$)/gi,
  TITLE = /title\s*=\s*["'“„]([^]*)["'”“]/i;

/** An answer's parts, [{ insert, title, text }]: the talk first, then the texts. fallback: what the chat says when the model gave only a text. */
function parts(answer, fallback) {
  const texts = [];
  let talk = '',
    at = 0;
  for (const m of answer.matchAll(INSERT)) {
    talk += answer.substring(at, m.index) + ' ';
    at = m.index + m[0].length;
    if (m[2].trim()) texts.push({ insert: true, title: title(m[1]), text: m[2].trim() });
  }
  let rest = (talk + answer.substring(at)).trim();
  if (!rest && texts.length) rest = fallback;
  return [...(rest ? [{ insert: false, title: '', text: rest }] : []), ...texts];
}

function title(of) {
  const m = TITLE.exec(of || '');
  return m ? m[1].trim() : '';
}

/** One answer, { parts, by (TextModel's), jev (what asking it cost, null unknown), template }. Throws in words for you. */
async function ask(ctx, chat, request, aloud, names) {
  const attached = ctx.attachments.parts(request);
  const saved = ctx.templates.names();
  let template = '',
    cost = null,
    slow = null;
  if (saved.length && openrouter.ready(ctx)) {
    const mine = said(chat.items.filter((i) => i.person() && i.request === request), english, false);
    for (let n = 0; n < 2; n++) {
      // Normally it takes a third of a second.
      try {
        ({ template, cost } = await jev.ask(ctx.openRouter, mine, saved));
        slow = null;
        break;
      } catch (ex) {
        slow = ex;
        netLog.event('template: not asked', '', String(ex.message), '', request);
      }
    }
  }
  const sys = system(aloud, instructions(ctx.prefs), template ? ctx.templates.prompt(template) : '', attached.length > 0, new Profile(ctx.prefs).context());
  const by = await textModel.ask(ctx, sys, messages(chat, request, names, attached));
  const all = parts(by.text.trim(), tr('Here is the text.'));
  return { parts: slow ? without(all, tr("Your templates couldn't be checked, so none was used. If you asked for one, ask again.")) : all, by, jev: cost, template };
}

/** Said first, so that it is in the line above the text: a template you asked for is missing. */
function without(all, note) {
  const out = [...all];
  const talk = out.length && !out[0].insert ? '\n\n' + out.shift().text : '';
  return [{ insert: false, title: '', text: note + talk }, ...out];
}

module.exports = { TEXT, ALOUD, PLACES, messages, system, instructions, parts, without, ask };
