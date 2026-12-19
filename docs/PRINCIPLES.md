# Dictate & Delegate: principles

Philipp's rules for how Dictate & Delegate behaves. His words are in quotes, with the date; each
principle starts with one plain line to check a change against (a summary of what he decided).
Only rules he set belong here: an agent's own idea doesn't, and neither does a design an agent
proposed that he never confirmed.

**Every change to the app (Android, Mac, the skills it installs) is checked against this file
before it's released.** A separate reviewer reads each principle and says, for the change, whether
it keeps it, breaks it, or doesn't touch it. A change that breaks one isn't released; if a
principle seems to be in the way, ask Philipp, don't decide. When he sets a new rule for the app,
add it here (his words, the date).

## Calls (hands-free)

1. **He can interrupt the assistant; the assistant never interrupts him. Always.**
   "So I basically make it a rule like I can interrupt you, you can't interrupt me. That should
   always hold." (6 December 2026). "I would find it quite annoying if I think and pause and then
   the model talks." (18 October 2026). "It's not good if I think about something and you come in
   with something else." and "there are 3 states … my turn … your turn … or it can be silent"
   (24 October 2026). "the experience I want to have is that I can just talk as long as I want to
   without you doing anything until I'm done." (2 November 2026).
   Check: nothing the assistant sends starts playing while he is talking or pausing within his
   turn; thinking pauses are part of his turn.

2. **He can interrupt a reply any time, with real words.**
   "I should always be able to interrupt you. You should always know when I interrupted you."
   (2 November 2026). He wants to cut into a reply whenever a thought comes, also on the phone
   speaker, not just headphones (19 October 2026, summary). What counts as an interruption: see 4.
   Check: his words over a reply stop it, and his next message says how far he heard.

3. **A reply he didn't hear is never played later; the assistant knows it was dropped and says it
   again if needed.**
   "I want everything to be canceled and you resend everything relevant when I talk … there should
   be no queuing … It's just always canceled" (2 November 2026). "when I interrupt you, it stupidly
   just plays again what I interrupted" (27 November 2026). "Wtf why would it wait it should be
   dropped and you should know it was dropped and if needed tell me again like a natural
   conversation where STH was interrupted. Playing sth random from before after I talk makes no
   sense" (6 December 2026).
   Check: once his turn has words, no reply that hasn't played is kept for later; an interrupted
   reply is never replayed; the chief is told what didn't play.

4. **Noise is not him: a sound is not an interruption, only real words of his are.**
   "you should see like 2 words or something and know it's real words to know it's an
   interruption. Not when I do some noise while working in the house, that shouldn't be an
   interruption." (27 November 2026). The bug he reported: "whenever I make any noise, I stop all
   the answers forever … then I never hear you." (2 November 2026).
   What a sound outside his turn does: "If it's my turn, it should wait. If it's not my turn, you
   can play and the turn detection should use 2 words for cutoff." (6 December 2026).
   Check: noise neither stops a reply nor cancels replies for good; his turn starts with 2 words
   of his; outside his turn a waiting reply plays during noise; in his turn it waits.
   Live text shows his words only after a moment (2.2 s measured on 6 December 2026), so the app
   waits up to 3 s at the start of a sound (LIVE_LAG_MS) before playing; slower live text, or one
   word and a pause, can still let a reply start. He decided to keep the 3 s wait (6 December
   2026, summary, relayed by his chief of staff).
   Check: the wait at the start of a sound stays 3 s.

5. **His turn ends only when he clearly says so, and then fast.**
   "there should be a very safe way to detect the end of turns. This shouldn't even be a timeout …
   If I'm silent for 2 minutes … you can end the call. Shouldn't even send in that case. … if I use
   the keyword or if I'm silent for 5 seconds … you do a decision model call, and only if I clearly
   indicate at the end of turn, then the turn is over." (2 November 2026). Sending on a spoken word
   is "by far the best choice" (25 October 2026, after "…until the period is" was sent mid-sentence
   on "over"); the word is a short "over", checked by the decision model whether he's really done
   (27 October 2026, summary). "Over" and "end the call" must react fast (19 October 2026,
   summary).
   A pause never sends, only the send word does: "I thought it would just keep listening until
   I'm done" and "make over or a likely mistranscription the only way" (10 December 2026, in his
   work version of the app); "A pause should never end. That's good." (16 December 2026, in a
   call, deciding for that rule when the two versions were merged). So a pause doesn't ask the
   decision model whether he's done any more (the rule of 2 November 2026 above); only "over"
   (or a likely mishearing of it, checked by the decision model), Send, or ending the call send.
   "Over" acts after 1.5 s of quiet with no word added (his work version, 10 December 2026, kept
   with that decision: said mid-sentence, his next words came within a second).
   Check: no send on a timeout or a pause, however long; only the send word (checked by the
   decision model), Send or the call's end send; "over" acts within about 2 seconds; a word
   inside a sentence doesn't cut him off.

6. **Calls are him relaying information and getting information back, not a conversation.**
   "it's not meant to be a conversation. It's meant to be kind of me relaying information, all the
   information I have, and then getting information back. Whenever I interrupt, like, the
   information could just come later. … It just needs to work, I think. We need to understand why
   it's not working." (21 October 2026). Slow replies are fine (21 October 2026, summary). No one
   fills the silence: he turned the talker off (31 October 2026).

## Everything

7. **Every state and the reason for it is visible; nothing fails silently; the UI stays simple.**
   "I would like to see for everything why it happens." (21 October 2026). "things should fail
   loudly, DD just had retries and I can't see any info. I want the responses etc, all info. But
   apps should be easy to use UI wise, just don't hide details in a way that makes them not
   accessible at all. … Failing silently is a bigger problem than STH not working at all."
   (11 November 2026). In a call: "it would be nice if I can see if it transcribes at all or not …
   if I just talk for 10 minutes and nothing is picked up, that is quite frustrating" (6 November
   2026).
   Check: every failure or wait shows where he'll see it, with what and why; details are
   reachable; retries are visible.

8. **When a voice or speech model fails, show the error; the fix is making the model work, not a
   fancy backup chain.**
   "it's way too fancy, like we can just show an error, and that's, that's all we need. The actual
   fix is like making the model work." (23 October 2026, about a backup voice). Since then he asked
   for send retries and an automatic report to the chief (31 October 2026) and kept the paid
   backup speech model on by default (11 November 2026).
   Check: no new hidden fallbacks; retries and backups only where he asked for them, and visible.

9. **State isn't lost between steps, and nothing old is sent by surprise.**
   "There's a transcription and then the sending … it should also not be that the state is lost in
   between … my feeling is it's not built on a good model" (11 November 2026); a message "from ages
   ago" must not be retried unexpectedly (same day). "I wouldn't block new dictations because of
   retries." (5 November 2026).

10. **He chooses who he talks to; the app doesn't route by what he says.**
    "I always use the button, so I always choose in the UI who I want to talk to … routing via the
    content of what I say. It's not needed." (6 November 2026). The chief always gets the raw text
    (17 October 2026, summary).

## How changes are made

11. **Skills are fixed in the app.** "Yeah, fix everything in the app." (29 October 2026), after
    he pointed out that a fix on the server is overwritten by the skill the app installs.

12. **Normal releases with a one-tap update; fixes are released directly.** "stop having beta
    versions, it is just me using it for now. Basically a click and then it updates like other
    apps" (30 October 2026). "we have no users. You can just release it and I test it and then we
    release again if it's broken." (6 November 2026).

13. **The old private repo stays private.** `Philipp258/drift-dictation` must never be made public
    and nothing from it goes to the public repo; public commits use his GitHub noreply address
    (17 October 2026, summary).

## Invariants (checked on every change)

Philipp asked for these as invariants with an automated check: "there should be a kind of check
basically on every change. An independent subagent should check …" and "we want to have kind of
some invariants or some, like, some automated check by an independent agent for like a principle
or like an invariant" (18 December 2026, in a call). On every change (Android, Mac, the skills),
an agent that didn't make the change checks it against each invariant below, says kept or broken
for each, and names every path in the changed code that could break one; a change that breaks one
isn't released, he is asked.

14. **Only he ends his turn or the call.** His turn ends only when he says the send word or
    presses Send; the call ends only when he hangs up by hand or says the end words. Nothing else
    ends either, under all conditions.
    "there's never something ending besides a manual hangup. Or the keyboard … Like the over
    thing, but otherwise, like, the rule we have is quite good, I think. … besides me explicitly
    ending the call with words or me clicking the send button. Only those 2 things should end the
    turn, nothing else under all conditions." (18 December 2026, in a call.) Earlier that evening:
    "I don't like silence rules. I think for me, I just, I want to explicitly end on every end."
    Read into it (he said "I guess I didn't formulate it fully well"): "keyboard" is most likely
    the dictation of "keyword", i.e. the send word ("over") and the end words; "end the turn"
    covers both his turn going (sent) and the call ending.
    Check: no timeout, silence, lost connection, failure, app restart or decision of the app
    sends his turn or ends the call; only "over" (checked by the decision model, see 5), Send, his
    end words (checked by the decision model) and his hang-up do.
    Not settled yet: the call still ends by itself after 2 minutes of silence (`hfSilenceEndMs`,
    from his rule of 2 November 2026 quoted in 5: "If I'm silent for 2 minutes … you can end the
    call"); that contradicts this invariant and waits for his decision.

15. **No audio and no transcription is ever lost.**
    "the app should never lose any audio or any transcription. In the worst case, I should be able
    to recover from the audio at a later point. There's really no automatic recovery possible. In
    other cases, I want just a text. Maybe it's not going to the agent." (18 December 2026, in a
    call.)
    Read into it (he said "I guess I didn't formulate it fully well"): whatever he said is kept,
    as text, or as audio when it couldn't be written down, where he can get at it later, even when
    it never reached the chief; when it can't be recovered automatically, the audio stays so he
    can recover it by hand.
    Check: every path that drops, replaces or lets go of audio or text (a failed or slow
    transcription, a lost connection, no internet, a silence, the call's end, the app killed, a
    text written down twice) keeps it (audio or text) where he can reach it, and says so.
