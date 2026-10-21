# Using Dictate & Delegate

## Set up

Install the APK (Android 14+) and open Dictate & Delegate. You need an [OpenRouter](https://openrouter.ai) account with a few dollars of credits: Dictate & Delegate calls the models with your own key and has no server of its own. Setup also shows you how Dictate & Delegate works:

1. **Your OpenRouter key.** Create one at [openrouter.ai/keys](https://openrouter.ai/keys), paste it, tap **Check and save**. Dictate & Delegate checks it with OpenRouter and keeps it encrypted on the phone.
2. **Microphone and privacy.** Allow the microphone and read what leaves your phone.
3. **Transcript first, then you decide.** What the floating panel offers (below).
4. **Start and insert.** Add the Dictate & Delegate tile to Quick Settings in one tap, or choose to start by holding a volume key. Allow the floating panel (display over other apps).
5. **Accessibility.** Lets **Insert** put text at the cursor and lets Dictate & Delegate notice the volume key. Android opens its Accessibility settings; tap Dictate & Delegate and turn it on. If Android says the setting is restricted: App info → ⋮ → Allow restricted settings, then try again. Without it, Insert copies instead.
6. **Try it once.** Start, say a sentence, stop, tap the practice box, then **Insert** on the panel.
7. **Connect bb, Chief of staff, Notifications** (optional, **Later** skips them): see [Your chief of staff in bb](#your-chief-of-staff-in-bb). Without bb, Dictate & Delegate is a dictation app.

Settings → **Models & providers** → **OpenRouter key** replaces or removes the key. Without one, Dictate & Delegate doesn't record.

## Record

Start with the Dictate & Delegate tile in Quick Settings, by holding the volume key you chose, or with **Start dictating** in Dictate & Delegate. Speak, switch apps, read, continue. Silence never stops recording. Stop with ■ on the floating panel, the tile, or by holding (or pressing) the volume key again.

**Volume key:** Settings → **Start** picks off, volume down or volume up, and how long to hold (0.5 s by default). A short press still changes the volume. It works while the screen is on and unlocked, not during calls.

Dictate & Delegate needs no language setting: the speech model recognises the language, also when you switch languages in one note. Settings → **Models & providers** → **Transcription** (or **Speech model** on Home) picks the model (all of them take your words as spelling hints); the default is MAI-Transcribe 2.

## The floating panel

The panel's buttons are icons, named for TalkBack; a long press shows the name. While you record, one compact row shows the timer with ■ (stop), **✨ Refine**, **🧑‍💼 Chief**, ✕ (cancel) and 📎. Tapping Refine or Chief now means "do this when the transcript is ready" (✓); tap again to undo. ✕ throws the recording away: nothing is transcribed or sent, so it costs nothing.

After you stop, your words are transcribed and the panel offers the following. Dictate & Delegate never puts anything on your clipboard by itself, so whatever you copied stays there:

- **📥 Insert:** puts the transcript at the cursor of the field you're typing in, when you tap. You can move the cursor or switch fields first. Insert sets the field's text directly, without the clipboard; only an app that accepts nothing but a paste gets it through the clipboard, and the panel says so. With no field, or without the Accessibility permission, the text is copied instead and the panel says "Copied instead, paste with a long press".
- **✨ Refine:** one call to the text model (Claude Sonnet 5.5 unless you pick another) makes the text you need: it works out what the text is for (message, email, note, reply…) and improves it towards that, follows what you asked ("more formal", "turn it into bullet points", "translate to German"), fills in a template you named, and keeps your language and the facts. Then the button becomes ✨📥, **Insert refined**: if the transcript you inserted is still unchanged in the field, it's replaced in place; otherwise the refined text goes at the cursor.
- **🧑‍💼 Chief:** hands what you said to your chief of staff in bb (below). Then the button becomes 🧑‍💼↗, **Open chat ↗**. Whatever goes to the chief goes as said: a Refine that Jev started is dropped.
- **✕:** closes the panel. The note stays in Dictate & Delegate.

The panel never takes focus, so the cursor stays in your app; drag it anywhere. It hides after a minute without a tap (five while Refine runs or the chief's text is awaited).

**What starts by itself.** Jev, a fast decision model (about 0.3 s and $0.00003 per note), reads the transcript:

- When you ask for a text or name a template, **Refine** starts by itself.
- When your chief's name comes up (Settings → **Chief of staff** → **Your chief's name**, for example "Ada"; it saves as you type and says ✓ Saved), Jev decides whether the dictation is meant for the chief: "Ada, …", "this is for Ada", "I want to talk to Ada about…", "send this to Ada". Then it goes to the chief by itself, and isn't refined. A name that only comes up in what you say ("say hi to Ada from me") stays with you. If Jev isn't sure, or fails, 🧑‍💼 is highlighted instead. The name also matches common mishearings (Henry: Henri, Henrie, Henry's).

Settings → **Models & providers** → **Decisions** turns both off (**Refine automatically**, **Send to chief when addressed**); Settings → **Dictation** → **Refine instructions** edits what Refine is told. If Jev fails, nothing starts by itself; the buttons still work. If Refine fails, the panel and the note say why and offer to try again.

## Your chief of staff in bb

[bb](https://getbb.app) runs coding agents (threads) on your own computer. Dictate & Delegate can hand a task you speak to one bb thread, your **chief of staff**, which handles it or starts child threads for bigger work. When it's done, or when it needs you, it notifies you through [ntfy](https://ntfy.sh); tapping the notification opens the thread in the bb web app, where the answer (and any text to paste) is.

Tap **🧑‍💼 Chief** on the panel, or say it's for your chief by name (above). The dictation as said, plus pasted text from 📎 and a short request ID, goes to the chief; images and PDFs from 📎 go along as attachments, images first, so the chief can look at them. Activity shows how many files went along. If bb doesn't take the upload directly (bb Connect refuses it), they go as base64 text in parts that the chief joins and decodes first; Activity then says "(as base64)" and which HTTP status bb refused the upload with. A file over 3 MB can't go that way; the chief is told it was attached, and the dictation always goes. The panel then offers **Open chat ↗**, and the note shows **Sent to chief of staff ↗** and **What you said**. If bb can't be reached, the note keeps what you said, says why, and offers **Send again**.

**Text back from the chief.** When you ask for something to paste ("draft a reply to Sarah and send me the text"), the chief posts it to your ntfy topic, tagged with the request ID. While the panel is open, Dictate & Delegate reads the topic and shows **Insert from chief**. Otherwise the ntfy notification has a **Copy** button, which hands the request ID to Dictate & Delegate; Dictate & Delegate fetches the text from your topic and copies it (this needs the Accessibility service on, since that's what receives it). The note keeps the chief's text.

Set it up in setup or Settings → **bb**:

1. **Connection.** bb's MCP server (plugin `bb--mcp`) must be on.
   - **bb Connect:** enter your handle (`<handle>.getbb.app`) and tap **Sign in with bb**. Your browser opens bb's account page; approve Dictate & Delegate there and you come back signed in. **Sign out** revokes the sign-in.
   - **Custom address:** an MCP address and an optional bearer token, for example bb's local address `http://127.0.0.1:38886/api/v1/plugins/bb--mcp/http/mcp` reached through your tailnet (Tailscale Serve, HTTPS) or `adb reverse tcp:38886 tcp:38886`. Plain HTTP is allowed only to 127.0.0.1. Also enter the bb web address used for thread links (`https://<handle>.getbb.app`).
   - **Test connection** / **Save and test** checks that bb answers and offers its `run` tool.
2. **Chief of staff.** The chief's instructions are two bb user skills: **chief-of-staff** (how it works for you: small things itself, bigger work in parallel child threads it briefs with context, intent and what done looks like; asks you when a decision is yours) and **dictate-and-delegate** (dictations end with a request ID; one ntfy notification when a request is done or needs you; text to paste as an ntfy message tagged with the request ID, with a Copy button). Dictate & Delegate fills in your name, your ntfy topic and server and the bb links, and installs them in `~/.bb/skills` through a short bb thread, which it archives afterwards. **Create chief of staff** installs them if needed, then starts a thread called "Chief of staff" in Personal (bb's "no project") that only gets "You're my chief of staff. Use the chief-of-staff and dictate-and-delegate skills." Or paste the link or id of a thread you already have; it gets the same line (a chief from before the skills gets it once, after they're installed). Settings → **Connection** shows whether bb has the current skills, asks for **Your name** (optional; without it the skills say "the user"), and **Check the skills in bb** checks again. When the name, the topic, the ntfy server, the bb links or the app version change, Dictate & Delegate updates the skills by itself.
3. **Notifications.** Dictate & Delegate makes a long random ntfy topic once (anyone who knows it can read the notifications). **Open in ntfy** subscribes in the ntfy app (Google Play or F-Droid), **Send test** posts a test message from the phone. Self-hosting ntfy? Enter your server; the chief is told.

Dictate & Delegate itself sends no notifications: the chief runs `curl` to ntfy on your computer.

## Hands-free with your chief

For driving or cooking, in English for now. Start it from Home → **🎧 Hands-free with your chief** → **Start hands-free**, or while dictating with **📞** on the floating panel: what you've said so far becomes the start of your first turn, and it keeps listening. It needs a chief of staff in bb. Talk as you think, with pauses as long as you like; nothing is sent until you say it.

- **What it's doing, and why:** the hands-free screen shows one live line for right now: **Listening**, **Hearing you**, **Checking whether you're done…** (with the seconds when it's slow), **Listening · not sent yet**, **Sending…**, **Sent ✓**, **Waiting for the chief**, **Reply waiting · plays when you pause**, **Reply coming…**, **Playing the reply**, **Reply paused · was that you?** or **Mic paused after the reply**. Below it, **What it decided, and why** lists the latest decisions in plain words, such as "Send ignored: just sent (0.4 s ago)", "Didn't count as speech: too short (260 ms, 400 ms needed)", "Reply waits: you're talking", "Not sent: you seem mid-sentence (4% done)" or "Mic paused 0.8 s after the reply (echo)". Your words ("You: …") are updated at each pause, when they're written down. The call bar floating over other apps shows the same state in short (a dot with **Listening**, **Hearing you**, **Not sent yet**, **Sent ✓**, **Working…**, **Reply waiting**, **Reading**…), a send button (paper plane) whenever you can send, and the red hang-up; the notification shows the state and the latest reason. Switched to with 📞 the bar appears where the dictation panel was; drag it anywhere, and tap the state for the full screen, with your words ("You: …") or the reply ("Chief: …") and what the call has cost so far.
- **Sounds:** quiet, short sounds mark the key moments: a soft tick when it starts hearing you, two rising notes when your message is sent, two falling notes when a reply is coming, and two low notes when something failed. They never count as your speech. Turn them off in Settings → Hands-free.
- **Sending:** just talk, then pause. Nothing is written down while you talk; at each longer pause (1.8 s by default) everything you've said in this turn is written down in one pass and Jev, the decision model, judges whether you're done: a question fully asked, a finished request, "over", "that's it". If you are, it's sent; if you seem mid-sentence or have more to say, it listens on and asks again at the next pause. Writing down shows as **Writing down… N s**; if the speech model hangs for 6 s it's asked once more, and if that hangs too your words are kept for the next pause or Send. The screen says each time what it decided and why ("Sent: you asked your question (98%)", "Not sent: you seem mid-sentence (4% done)"). **Send now** (panel, screen, notification, also on the lock screen) and the headset or car media button always send at once, without asking; Send also writes down sounds that didn't count as speech just before. After a long silence (30 s by default) what you said goes anyway. If Jev can't be asked, "over" still sends.
- **Replies:** your chief first gives a real first answer, then, when the work is done, its final answer; both are read aloud. The chief hears when a call starts and ends, so it only speaks while you're on the call. The full answer stays in the chief's thread.
- **Replies are never dropped:** a reply that arrives while you're talking (or while what you said is being written down) waits, and plays at your next pause of 1.5 seconds, even if you have unsent words; your turn goes on after it. Sending doesn't drop it. When the call ends with replies still waiting, the chief is told once, with the end of the call.
- **Talking over a reply:** you can talk at any time, also on the phone's speaker. When you speak clearly louder than the reply coming back through the microphone, the reply pauses at once and what you said is written down: if it was only the reply's own voice, it plays on; if it was you, the reply stops, your words start your turn, and the reply plays again later from the start of the sentence you were hearing.
- **Taking turns:** whoever starts first gets the turn. You can keep talking while the chief works: that's simply the next message.
- **Ending:** say "end the call" or say goodbye: Jev recognises it at the pause, and what you said before it is sent first. Or tap the red hang-up: whatever you said that wasn't sent yet is sent first, before the chief hears the call ended.
- **How it listens:** the phone notices when you speak and when you pause, without a model. To take the turn your voice has to be clearly louder than the background (3× by default) for 0.4 seconds within 1.5 seconds, so natural speech with its little gaps counts; a short sound ten times louder than the background counts too. Shorter sounds, distant voices and music mostly don't. Once the turn is yours, a short "over" counts. The background is learned again quickly once the noise at the start of a call has passed. Silence between stretches of speech never goes to the speech model (which otherwise invents "Thank you." for it), and the send and end words are given to it as hints.
- **Costs:** each message is kept as a note with its full cost: the transcriptions and the voice that read the replies to it. In your notes a call is one entry with its total cost; tap it to see its messages. Usage and Activity count the voice like the other models.
- **Hearing every word:** half a second of silence plays before each reply, so a phone or Bluetooth route that wakes up with the first sound doesn't swallow the first words; other sound gets quieter while a reply plays, and a reply is never cut while it's still playing.
- **A slow voice never keeps you waiting:** if the voice model hasn't sent a reply's audio within 3 seconds (Kokoro sometimes takes 10 seconds or more; a second request goes out after 1 s), Android's voice reads that reply instead. On a phone without Android's voice (no text-to-speech engine, as on GrapheneOS) the voice model is waited for instead. A reply that still can't be played is tried twice more before your next message tells the chief you didn't hear it.

Settings → **Hands-free** changes the send and end words (clear cues for Jev, and what decides when Jev can't be asked; several allowed, comma-separated), the pause after which it checks whether you're done and the silence before sending anyway, how much louder than the background you have to be and how much voice it takes to take the turn, the sounds, how long the voice model may take before Android's voice reads instead, and shows the recent events with their timings (Copy events for a bug report). The voice is a model like the others: Settings → Models & providers → **Text-to-speech**: Kokoro (cheapest, the default), ElevenLabs Flash v2.5 (best voice, and quick: about half a second) or Android's voice (offline, free; also the fallback when OpenRouter fails or is slow).

## Attachments

Talking about something, like a flat listing you're replying to? While you record, tap the 📎 on the floating panel (or **📎 Add** on Home) and **Paste what you copied** or **Attach a file** (images, PDFs, text, up to 10 MB). Attachments belong to that dictation: Refine gets them (PDFs are read as text by OpenRouter's file parser). Without Refine, they're simply kept with the note. They stay on the phone with the note for 7 days, like its audio.

## Templates

Settings → **Templates** keeps texts you write again and again, like an application for an apartment: a name and the text. Say which one you want and what's different this time, for example "use my return request for the green lamp, the shade is cracked, and mention that I work from home". Jev sees only your template names; only the template you ask for goes to the text model, and naming one starts Refine by itself. Templates are stored encrypted on the phone.

## Notes and costs

Open a note to copy it (**Copy**), edit it, or switch between **Dictate & Delegate's version** and **What you said**. Each note shows what it cost, as OpenRouter reported it for each call; when OpenRouter reports no cost, Dictate & Delegate shows none rather than $0.00. **Redo with a smarter model** transcribes the saved audio again with a more accurate speech model.

Settings → **Costs and activity** → **Activity** lists your latest notes with each step: the transcription (speech model), Jev with what it answered (e.g. "refine 0.82 · chief 0.97"), Refine, and the hand-over to bb, each with the time it took and what it cost (bb costs nothing here), or the error if a step failed. **Usage** shows each month's minutes and cost by model; Home shows this month and the last 14 days. Your OpenRouter account has the authoritative numbers.

## Models and keys

Settings → **Models & providers** has both keys and the model for each job: **Transcription** (the speech model), **Decisions** (Jev, with its two switches; there is no other decision model to pick) and **Refine**. **Refine** lists the text models in OpenRouter's catalog with their prices per million tokens, searchable; the default is Claude Sonnet 5.5.

Have Anthropic API credits? Settings → **Models & providers** → **Anthropic key** (optional) takes your own Anthropic key; Dictate & Delegate checks it with Anthropic and keeps it encrypted. Then ✨ Refine goes to Claude at Anthropic directly, and **Refine** offers the current Claude models (Sonnet 5.5 by default, Opus 5.5, Haiku 5.5, Fable 5.1) in an **Anthropic** tab; the **OpenRouter** tab picks the fallback. Speech and Jev stay on OpenRouter, so the OpenRouter key is still needed. If Anthropic fails (key, credits, an outage), the same request goes through OpenRouter, to the OpenRouter model, and the note says why when it was the key or the credits. Anthropic reports no price, so Dictate & Delegate computes it at the model's list price (Sonnet 5.5: $2 / $10 per million tokens) and marks it "≈". Because it comes out of credits you already have, it's kept apart: the note shows "Refine: Anthropic credits ≈…" on its own line, Usage shows "Anthropic credits used this month", and neither counts in the OpenRouter totals. A fallback through OpenRouter counts as real money.

## Data

Dictate & Delegate has no server, so everything it keeps is on the phone, in its private storage, which other apps can't read and which isn't backed up. Your keys, bb sign-in and ntfy topic are also encrypted with a key in Android's Keystore; notes, templates and the last transcript are not, so the app opens quickly however many notes you have. Settings → **Data on this phone**: **Keep audio for 7 days** (on by default) keeps recordings for redos, at most 100 MB, and **Delete saved audio** keeps text and costs. **Delete local data** removes notes, audio, templates, words, About you, both keys, your bb sign-in and settings from the phone; your accounts at OpenRouter, Anthropic and bb stay as they are. Dictate & Delegate's own language follows the system or Settings → **Using Dictate & Delegate** → **Language**.

Settings → **About** says it in one line: your voice and text go only to the providers you choose, and there's no Dictate & Delegate server. It also has the source code (MIT License) and **Report a problem** (GitHub issues).
