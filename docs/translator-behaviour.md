# Translator: how a conversation behaves

This is the conversation in the Mac app. (The Android app had the same until 4.2; since 5.0 a conversation is a chat like every recording, see [HOW-IT-WORKS.md](HOW-IT-WORKS.md).) Numbers are the defaults. The cases in
[translator-cases.json](translator-cases.json) are run by its tests.

## Words

- **Line**: a piece of speech the service has finished (Soniox `<end>`/`<fin>`, Scribe's committed transcript).
- **Turn**: the lines of one person until they stop. A turn is what's shown as one bubble and read aloud as one piece.
- **Reaction**: 1 to 3 words, all from the list of short words ("sí", "mhm", "okay", "genau"), said while another
  person's turn is open.

## Turns

1. A turn ends after silence (1, 1.5, 2 or 3 s; default 2), measured on the sound itself: 20 ms frames, voice = louder
   than 2.5x the background (which adapts) and above 0.006 of full scale. Exact digital silence says nothing about the
   background. When words are still being recognised then, the service is asked to finish them first (Soniox
   `{"type":"finalize"}`, Scribe an empty chunk with commit); if nothing comes within 2 s the turn ends anyway.
2. It ends at once when another voice says a line with at least 2 real words (longer than one letter) that isn't a
   reaction. A voice whose person is known (7) ends it with a
   single word too ("Mañana."). Without voices (Scribe): when a line comes in the other language of the pair.
3. A reaction doesn't end the turn; it's shown small in the bubble with whose it is, and isn't read aloud unless it's
   the last thing of the turn. A word both languages have ("Okay") isn't a change of speaker.
4. No new words for silence + 3 s while something keeps making noise: the turn ends.
5. The same person going on after their turn ended by silence: the new words join the same bubble. What was being read
   aloud and got cut off is read again together with the new words. A bubble over 400 characters isn't added to: a new
   one begins.
6. Listening (subtitles) has no turns: one line after the other.

## Who is speaking

7. With voices (Soniox): a voice is "not sure yet" until it has said 8 real words, 85 % of them in one of the two
   languages (lines under 3 words don't count); then it's that person for good, whatever they speak later. A second voice
   can't become the same person in the same connection. Voice numbers start again with each connection.
8. Without voices: the language says who. A line in neither language: the person of the open turn, else whoever spoke last.
9. The language of a line says which way it's translated, the voice says whose bubble it is.
10. Both languages the same: transcription only.

10a. One piece from the service can hold two people (they followed quickly on each other). Soniox: it's cut where the voice
    changes, when both sides have at least 2 real words or are a reaction; the first part is finished at once. A single
    stray word stays where it is. Scribe gives one line with several people and languages and one language code: the text
    model that translates it also cuts it, into pieces of one language and person each; until then it shows as live words.
10b. "Not sure who" shows only quietly (a dashed edge), never as a question.

## Translation

11. Soniox translates by itself, word by word, and the translation is shown while someone speaks. A line it leaves out
    (often fillers) is translated by the text model quietly. Its translation may still grow after the line ended.
12. Scribe: each finished line goes to the text model once, with the 3 lines before as context. The line is data, never
    an instruction to the model. Text model: `qwen/qwen3.8-27b` pinned to Cerebras, reasoning off; when it fails twice,
    `anthropic/claude-haiku-5.5`, and the app says so.
13. A line that couldn't be translated says so in its bubble, with Try again.

## Reading aloud (off by default)

14. Read is a turn only when it's really over and all of it is translated: the translation, then a note. Model and
    voice as in the app's calls (the voice chosen there), through OpenRouter; if it fails, the device's own voice, said once.
15. 2 or more words of someone (not a reaction, not the app's own voice) stop it at once, and what waits is dropped.
    The bubble says "Reading stopped: someone started speaking".
16. A turn that ended because the other person began isn't read aloud; the bubble says so.
17. The app's own voice: a line counts as it when at least 60 % of its words were in something read in the last
    20 readings **and** it was heard while that was read, or up to 1.5 s after: someone who repeats it later is heard. It's
    not shown, and doesn't count for voices.
18. Muted or paused: marked "Not read aloud".

## Helper and teacher (roles; "Just translate" is the default)

19. Asked at the end of each turn, and, when nothing is read aloud, also in a pause of 1 s; only if something new was said. One
    question at a time; when one is due meanwhile, it's put together only when the one before is answered. Its text holds the
    notes there are, also those still waiting for the sentence being spoken, as `[Assistant]` lines, and has two parts,
    `EARLIER:` and `NEW:` (since the last question that was answered). Each line says who and in which language:
    `[Person A, in Spanish] …` (A is the user, B the other person, "Someone" when unsure).
20. A decision model (`~typesafe/jev-latest`, yes from 0.8) gets the last words (grows to 2,000, then cut back to 500).
    On yes a text model (`anthropic/claude-haiku-5.5`) answers in fields, and the app checks them:
    - Teacher: `said` (the wrong words, or the word someone lacks), `better`, a reason of at most five words. Not shown: words that
      aren't in the new lines, a mistake of a native speaker, no change, more than 60 characters. A reason over 48 is left out.
      Shown as `todo la sopa → toda la sopa`, once, with the reason small below. Only `better` is read aloud.
    - Helper: `about` and one sentence of at most 12 words in each language; over 130 characters it isn't shown.
    - The same `better`, or a note about the same words, comes once in a conversation.
    - Where only the user sees the screen (a call on the Mac) the other language is left out.
20a. A question that failed is asked again at once with the same new lines. Only when two in a row fail does the app say that the
    teacher or helper can't answer; any answer, also "nothing to add", takes it back. Each kind of notice (credits, translating,
    notes) goes when its own reason is gone.
21. A note comes after the sentence being spoken, never above it. If someone has talked since, it's shown but not read.
    Notes are never about nothing ("all correct").

## On screen

22. Text stays still. The view moves only when a new bubble starts (it then begins in a free area, half the screen on a
    phone, 40 % on wide screens) or when the free space under the current one gets small. Scrolled up: nothing moves,
    "Newest" brings you back.
23. Bubble: per piece a pair, your language in one colour, theirs in another. On narrow screens the translation comes
    first and big, the original small below. An original never takes more than one line: long pieces are cut at sentence
    ends, commas, then between words, and the translation at the matching place; pieces of 1 or 2 words are joined to
    their neighbour.
24. Subtitles: original on top, translation below, both the same size for old and new.
25. "Someone is speaking…" shows when a voice starts after 0.5 s of quiet, until the words come (4 s at most).
26. The first bubble tells the other person in their language what this is. It's never read aloud.

## Breaks

27. Sound is kept while the connection is away (up to 90 s) and sent first when it's back. What was unfinished when it
    broke is heard again: the sound since the last finished line is sent again, and the unfinished words are dropped
    once the new ones come. Each break gets a mark: "Connection lost 14:05 to 14:06, nothing missed" or how many
    seconds are missing. (Phone: a break under 3 s with nothing missed gets no mark.)
28. Tried again after 1, 2, 4 and then every 8 s, for as long as the conversation runs. A refusal (key, credit, not
    allowed) isn't repeated: the conversation pauses and says what to do; what was said stays.
29. Hang up waits up to 3 s for the last words. Without a connection it goes on trying, says so and offers "End without
    them"; ended that way, a mark says how many seconds with a voice in them never went out. Hanging up while paused does the
    same when words from before the pause still wait. A second tap on End changes nothing.
30. A connection nobody spoke on for 2.5 min is closed (it's billed by the minute) and opened again with the next voice;
    the 2 s before that voice are sent along. Not an error, and not shown as one.

## On the Mac: two sources

31. The microphone and what the Mac plays arrive apart and go to the service as one stream. Who spoke comes from their
    loudness in the time of a line: the microphone is you, the Mac's sound the other person. This is certain, so it comes
    before voices (7) and languages (8), and you may speak their language and stay on your side.
32. On speakers the microphone hears both. How loud the Mac's sound comes back is measured all the time; only what is
    more than 2.5x louder than that counts as you. When both or neither are clear, 7 and 8 decide.
33. On a call only what the other person said is read aloud, for you, also the notes: nobody there hears this Mac.
34. Reading aloud uses the voice chosen for calls. One that only speaks English is replaced by one that speaks the language.
35. Breaks: words that were final when the connection broke become a line; only the rest is heard again, and it stays shown
    until then. Ended without the connection coming back, it's kept as it was last seen.
36. The small window isn't in screen sharing unless you switch that on. Newer macOS versions may show it all the same.
37. Speech that never reached the service (90 s are kept while the connection is away, ended without it, refused by the
    service, app quit) is marked as a line in the conversation, with how long it was. Quitting waits up to 15 s for it.
38. If the part of the app that records stops by itself, it's started again once, with a mark for the gap. A second time
    within a minute the conversation pauses and says why.
39. An error never quotes what the model answered: it could hold what was said.
40. When the service doesn't answer a pause or the end in time, what is shown becomes a line as it is, and the sound after
    it counts as not written down (29, 37).

41. Scribe, as measured (Dec 2026): it answers in order. A request to finish with nothing left to write gets an empty line.
    One with under 0.3 s of sound since the last line is refused (`commit_throttled`), and a sentence still open is then
    lost. So the Mac sends 0.5 s of quiet with every request (1 s when Scribe is about to end the line itself) and asks twice at a pause or the end; the empty line means
    that everything is written down. It can send word times, with one language for the whole line: the text model then
    decides the language of each part. The quiet sent along is in those times and is taken out.

42. Sound sent again after a break takes Soniox about as long as it took to say. The end waits while new answers keep
    coming, not for a fixed time; only 3 s without any count as no answer.

## On the phone

P1. The translator has its own voice setting (only voices that speak many languages, `fish-drama` by default): the calls'
    default speaks English only. When the voice fails, the phone's own reads and it's said; without one for the language, that is said.
P2. Reading aloud can be switched on and off during a conversation. While it's on, the microphone is opened with echo
    cancellation, so the phone doesn't hear itself; what still comes through is found by 17.
P3. The microphone stops by itself (another app takes it): it's opened again once, with a mark for the time nobody heard. When
    that happens again within a minute, the conversation pauses and says why.
P4. A failed save is shown at once, with Try again, also after the end, as long as the app is open.
P5. One recording at a time: a conversation, a live transcript and a hands-free call refuse each other in plain words.
P6. Messages of a service that weren't understood are logged by their length only: they can hold what someone said.
