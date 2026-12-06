# Dictate & Delegate: principles

These are Philipp's rules for how Dictate & Delegate behaves. Each one is his, in his words where
they were recorded, with the date he set it. Nothing here was made up by an agent: a rule that
isn't his doesn't belong in this file.

**Every change to the app (Android, Mac, the skills it installs) is checked against this file
before it's released.** The reviewer reads each principle and says, for the change, whether it
keeps it, breaks it, or doesn't touch it. A change that breaks one isn't released; if a principle
seems to be in the way, that's a question for Philipp, not a judgment call. When Philipp sets a new
rule for the app, it's added here (his words, the date).

## Calls (hands-free)

1. **He can interrupt the assistant; the assistant never interrupts him. That always holds.**
   "make it a rule like I can interrupt you, you can't interrupt me. That should always hold."
   (6 December 2026). Earlier: "not good if I think about something and you come in with something
   else"; a reply should only play in the assistant's turn, with three states: "my turn, your
   turn, silence" (24 October 2026). Thinking pauses are part of his turn.

2. **He can talk any time, also over a reply.** He wants to interrupt the chief's reply whenever a
   thought comes; the chief gets the interruption plus what he heard so far (19 October 2026). It
   must work on the phone speaker, not just headphones (19 October 2026).

3. **A reply he didn't hear is dropped, never played later; the assistant learns it and brings it
   up again if needed.** "it should be dropped and you should know it was dropped and if needed
   tell me again like a natural conversation where STH was interrupted. Playing sth random from
   before after I talk makes no sense" (6 December 2026). "no queuing, just always canceled"
   (2 November 2026). "when I interrupt you, it stupidly just plays again what I interrupted"
   (27 November 2026): an interrupted reply is never replayed.

4. **Noise is not him.** Noise only pauses a reply, it doesn't cancel it (2 November 2026). "you
   should see like 2 words or something and know it's real words to know it's an interruption.
   Not when I do some noise while working in the house" (27 November 2026).

5. **His message goes exactly when he says so, and fast.** He wants it to send exactly when he
   says so (20 October 2026). Sending on a spoken word is "by far the best choice" (25 October
   2026); the send word is a short word ("over"), and when it's heard a quick check (Jev) asks
   whether he has really finished (27 October 2026). "Over" and "end the call" must react fast
   (19 October 2026). A word in the middle of a sentence must not cut him off (25 October 2026:
   "…until the period is over" was sent).

6. **What it is: him relaying information and getting information back.** It's built around him
   talking whenever he wants, everything relayed to the chief, quick feedback first and more
   later, lost bits re-sent. Slowness is fine. "It just needs to work; we need to understand why
   it's not working." (21 October 2026)

## Everything

7. **Every state and the reason for it is visible; nothing fails silently.** The real problem was
   that state was invisible and things failed silently; he wants every state and the reason for it
   visible (21 October 2026). "Failure is still not visible" (11 November 2026). A failure shows
   where he'll see it, says what failed and why; details (logs, requests, errors) are in the app
   when he wants them; failing silently is worse than not working.

8. **No fancy backup chains: show the error and fix the real cause.** "just show an error; the
   real fix is making the model work" (23 October 2026). He'd rather have more model options than
   retries (21 October 2026).

9. **State isn't lost between steps.** "find a good mechanism … transcription and then the
   sending … state should not be lost in between … not built on a good model" (11 November 2026);
   an old message must never be retried by surprise ("Why would this message from ages ago be
   retried now", same day).

10. **He routes, not the app.** No automatic routing of what he says to agents; the chief always
    gets the raw text (17 October 2026).

11. **Skills are fixed in the app.** A fix made only to the installed skill on the server gets
    overwritten by the app's skill install, so skill changes go into the app's templates
    (29 October 2026).

12. **Releases are normal releases with a one-tap update, no betas.** "stop having beta versions,
    it is just me using it for now. Basically a click and then it updates like other apps"
    (30 October 2026). Fixes are released directly; he tests and it's re-released if broken.

13. **The old private repo stays private.** `Philipp258/drift-dictation` must never be made
    public, and nothing from it goes to the public repo; public commits use his GitHub noreply
    address (17 October 2026).
