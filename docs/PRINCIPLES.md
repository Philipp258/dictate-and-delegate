# Dictate & Delegate: principles

The rules for how Dictate & Delegate behaves. Each has its reason and a check to hold a change
against. The numbers stay the same, since code and other documents refer to them.

**Every change to the app (Android, Mac) is checked against this file before it's released.** A
separate reviewer reads each principle and says, for the change, whether it keeps it, breaks it, or
doesn't touch it. A change that breaks one isn't released. If a principle seems to be in the way,
ask the maintainer; new principles are the maintainer's to add.

## Talking with an assistant

1. **You can interrupt the assistant; the assistant never interrupts you.**
   Why: you talk to think, with pauses, for as long as you like. A voice that comes in while you're
   thinking breaks the thought. The floor is yours, the assistant's, or nobody's, and only you can
   take it from someone.
   Check: nothing the assistant sends starts playing while you're talking or pausing within your
   turn; thinking pauses are part of your turn.

2. **You can interrupt a reply any time, with real words.**
   Why: a thought comes while you listen, also on the phone's speaker and not just with headphones.
   The assistant has to know that you cut in, and where. What counts as an interruption: see 4.
   Check: your words over a reply stop it, and your next message says how far you heard.

3. **A reply you didn't hear is never played later; the assistant knows it was dropped and says it
   again if it still matters.**
   Why: something from before you spoke, played after it, makes no sense. In a conversation an
   interrupted sentence isn't replayed either; whoever was interrupted decides whether it's still
   worth saying.
   Check: once your turn has words, no reply that hasn't played is kept for later; an interrupted
   reply is never replayed; the assistant is told what didn't play.

4. **Noise isn't you: only real words of yours are an interruption.**
   Why: calls happen while you cook, clean or drive. If every clatter counted, noise would stop the
   replies and you'd never hear one.
   Check: noise neither stops a reply nor cancels replies for good; your turn starts with 2 words of
   yours; outside your turn a waiting reply plays during noise; in your turn it waits.
   Live text shows your words only after a moment (about 2.2 s measured), so the app waits up to 3 s
   at the start of a sound (`NOISE_MS`) before it plays a reply. Slower live text, or one word and
   a pause, can still let a reply start.
   An answer comes in pieces: a sound still going on as one ends doesn't hold the next, only words stop
   the answer. If the next piece comes late, a sound that has just begun still gets its 3 s.
   Check: the wait at the start of a sound stays 3 s; drums played through a whole answer hold none of
   its pieces after the first.

5. **Your turn ends only when you clearly say so, and then fast.**
   Why: a pause isn't an end, however long, and a send word can also be an ordinary word in a
   sentence. So a pause never sends. Only the send word does ("over", or a likely mishearing of it,
   checked by the decision model), or Send, or ending the recording, or a clock you switched on
   for it (every so many minutes). "Over" acts after 1.5 s of quiet with
   no word added: when it was meant mid-sentence, the next words usually come within a second.
   Check: no send on a timeout or a pause, however long; only the send word (checked by the decision
   model), Send, Stop, or the clock you switched on send; "over" acts within about 2 seconds; a word inside a sentence
   doesn't cut you off.

6. **Talking with an assistant is for giving information and getting information back, not for conversation.**
   Why: what counts is that everything you say arrives and every answer finds its way back. An
   answer may come later. Small talk to bridge the wait only takes the floor away from you.
   Check: a slow reply is no fault and is shown as waiting; nothing fills the silence.

## Everything

7. **Every state and the reason for it is visible; nothing fails silently; the UI stays simple.**
   Why: failing silently is worse than not working at all. Someone who talks for ten minutes while
   nothing is picked up has lost ten minutes. Details don't belong on the main screen, but they have
   to be reachable.
   Check: every failure or wait shows where you'll see it, with what and why; details are reachable;
   retries are visible.

8. **When a voice or speech model fails, show the error; no hidden chain of fallbacks.**
   Why: the fix is making the model work. Fallbacks nobody sees hide that it doesn't, and make
   failures hard to understand. The ones there are (trying again, a backup speech model, Android's
   voice when the voice model is slow or fails) say so when they step in.
   Check: no new hidden fallbacks; retries and backups are visible.

9. **State isn't lost between steps, and nothing old is sent by surprise.**
   Why: writing down and sending are separate steps, and either can fail. What you said has to
   survive that, but a message from long ago that suddenly goes out does harm. And a retry is no
   reason to make you wait.
   Check: each step's state is saved, not only in memory; after 15 minutes a message waits for your
   tap; retries never block a new dictation.

10. **You choose who you talk to; the app doesn't route by what you say.**
    Why: a button is certain, a guess from your words isn't, and a wrong guess sends something to the
    wrong place.
    Check: nothing is changed or sent because of its content; the assistant gets the text as you said
    it.

## How changes are made

11. **The app brings no instructions for your agent.**
    Why: whoever installs the app brings their own agent, and how that one works is settled on its
    side.
    Check: the app installs, changes and says nothing about how an agent works. It knows its assistant
    only by the link and the name that comes over it.

12. **Normal releases with a one-tap update; fixes are released directly.**
    Why: no beta track to look after or to be stuck on. A fix reaches everyone the same way, and a
    release that breaks something is followed by the next one.
    Check: one plain version per platform, installed from within the app.

13. **Nothing private in the public repository.**
    Why: what was pushed once stays public, also in the history.
    Check: no personal data, no real dictations or call transcripts, no keys, no private addresses in
    code, tests, documents or pictures. Test sentences are made up.

## What the app is

16. **Telling you something later isn't the app's job.**
    Why: it's a dictation app that can hand things to an agent. Reaching you when you aren't using it
    is something your agent can do in its own way, for every channel you have.
    Check: the app records, sends, reads answers aloud when you want it, and offers text to insert while it's
    open; it sends no notifications about answers and doesn't read the assistant's conversation
    otherwise. An answer that comes while you hang up isn't lost: the end of the recording names the
    messages whose answers weren't heard, so your agent can tell you.

17. **Android and Mac work the same, unless decided otherwise.**
    Why: what you learned on one works on the other. The differences there are now are listed in
    [macos/README.md](../macos/README.md#differences-from-android).
    Check: a change on one side comes to the other in the same release, or it's written down that it
    doesn't.

## Invariants (checked on every change)

On every change (Android, Mac), someone or some agent that didn't make it checks it against each
invariant below, says kept or broken for each, and names every path in the changed code that could
break one. A change that breaks one isn't released; the maintainer is asked.

14. **Only you end your turn or the call.** Your turn ends only when you say the send word or press
    Send; the call ends only when you hang up or say the end words. Nothing else ends either, under
    any conditions.
    Why: anything the app ends by itself, it will some day end in the middle of your thought.
    Check: no timeout, silence, lost connection, failure, app restart or decision of the app sends
    your turn or ends the call; only "over" (checked by the decision model, see 5), Send, your end
    words (checked by the decision model) and your hang-up do.
    What follows: a forgotten call stays open, with the microphone and the phone kept awake, until you
    hang up. Paid live transcription closes after a minute without speech, except while words are
    unsent (words said while it opens again could be lost: 15 comes first).

15. **No audio and no transcription is ever lost.** Whatever you said is kept, as text, or as audio
    when it couldn't be written down, where you can get at it later, even when it never reached the
    assistant.
    Why: you can't say the same thing twice. When nothing can be recovered automatically, the audio is
    still there to recover by hand.
    Check: every path that drops, replaces or lets go of audio or text (a failed or slow
    transcription, a lost connection, no internet, a silence, the call's end, the app killed, a text
    written down twice) keeps it (audio or text) where you can reach it, and says so.
    The gaps known today are listed at the end of [DEVELOPMENT.md](DEVELOPMENT.md).
