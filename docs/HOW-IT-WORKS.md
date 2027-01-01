# How Dictate & Delegate works

The short version is in the [README](../README.md), how to use it in the [guide](GUIDE.md). This page describes the Android app from version 5.0. The app for Mac, Windows and Linux (from 2.0) has the same logic; what differs is in [desktop/README.md](../desktop/README.md).

## One thing: a recording, as a chat

```mermaid
flowchart LR
    rec["🎙️ You talk<br/>(and others, or the phone's sound)"] --> live["Live service<br/>Soniox, Inworld, MAI or ElevenLabs Scribe,<br/>or a request at each pause"]
    live --> text["📄 The text<br/>what you said"]
    live --> chat["💬 The chat<br/>a bubble for each voice"]
    chat -. "🌐 on" .-> tr["The other language<br/>below the words"]
    chat -. "🤖 chosen: Send, the send word,<br/>the clock, or Stop" .-> a["An assistant<br/>built in, or your own agent"]
    a -- "talk" --> chat
    a -- "a text to use" --> text
    text --> ins["📥 Insert or copy"]
```

The text and the chat are kept apart: Insert and Copy only ever take the text. Its first version is what was said, and an assistant's text, or your own change, is another version next to it; nothing takes the place of what was said. A connected assistant puts a text there with `<insert title="…">…</insert>`, the built-in one does it by itself. Everything else they write is talk and stays in the chat. Without an assistant, other people or a translation there is no chat, only the text.

What used to be separate modes are switches on it:

| You want | Switched on |
|---|---|
| Your words in a text field | nothing: Start, Stop, Insert |
| A finished text from them | the built-in assistant |
| To talk with your agent | your assistant, and reading aloud |
| Your agent to follow a discussion | your assistant, and the clock |
| A conversation in two languages | the globe (Soniox translates by itself; beside ElevenLabs a text model does) |
| Subtitles of a video | the phone's sound, and the globe if it's in another language |

Nothing goes to an assistant because of what you said: you tap it. The send word sends only while an assistant is chosen, and Jev, a small decision model, checks that you meant it. While one is chosen, the last five seconds before each longer pause also go to MAI-Transcribe 2.5 through OpenRouter: it tells "over" from an "or", which the live text mixes up. That costs about $0.0002 each time.

## The text

While you talk, the live service writes. The sound is written to the phone at the same time, so nothing depends on the connection.

When the live service refuses or can't be reached several times in a row, the next one you have a key for takes over where it left off, in the order set under Models and keys → If it fails, and the recording says so.

What was written is the text: nothing is changed after Stop. The sound is written down by a second model (MAI-Transcribe 2.5 by default) only where the live service got nothing, or when you ask for it on the recording's page.

If the live service was away for a moment, that stretch is marked and written down from the sound. Without internet the whole recording is, once there is a connection. OpenRouter sets $0.50 aside for each live connection and lets all of them take at most half your balance: with less than about $1 of credit there is no live text, unless a service with another key takes over, or MAI at pauses, which holds no connection. The app says so, keeps recording and trying, and writes the rest down from the sound.

### Without a live connection: MAI at pauses

A live service needs one connection that holds for as long as you talk. **MAI at pauses** makes an ordinary request to MAI-Transcribe 2.5 (through OpenRouter) each time you pause instead. If a request breaks, it is made once more. If that fails too, it counts as a break like any other: what is written stays, and the rest is heard again once there is a connection. Without an answer for 5 seconds the app already says that there is no connection, while the request goes on.

- **Cut at pauses.** 0.7 seconds without a voice end a piece, and what holds no voice isn't sent. A whisper that the noise around it drowns can be missed that way; the recording keeps it. Without a pause it is cut after 12 seconds, where it is quietest.
- **With the sound before it.** A short piece alone is written down badly. So each request has all the sound since the last fixed point, up to 25 seconds, and its text replaces the one before. Before it gets longer, after 8 seconds of quiet, and when something is sent, the text is fixed.
- **When somebody waits for the words**, because you talk over an answer, or a sound follows the send word, it doesn't wait for a pause.
- **It tells neither voices nor languages apart.** While you translate, or while the phone's sound is heard, Soniox or ElevenLabs writes instead of it when you chose it. When it has only taken over for another service, it writes what the phone plays, too.
- **It stays when there is no network.** The others would hold a connection even worse there. They take over when OpenRouter or MAI doesn't answer or refuses.

## Who talks to whom

With your own keys, nothing goes through a server of this app:

```mermaid
flowchart TB
    app["📱 Dictate & Delegate"]
    subgraph cloud["Internet"]
        so["Soniox (optional)<br/>live text, voices, translation"]
        ve["Vercel AI Gateway (optional)<br/>live text from Microsoft's MAI"]
        or["OpenRouter<br/>live text from Inworld or ElevenLabs, MAI at pauses,<br/>what was missed,<br/>Jev, the built-in assistant, voices"]
        an["Anthropic (optional)<br/>the built-in assistant with your own key"]
    end
    subgraph mac["💻 Your computer or server"]
        svc["The service behind your link"]
        agent["Your agent"]
    end
    app -- "sound while it's said,<br/>your key" --> so
    app -- "sound while it's said,<br/>your key" --> ve
    app -- "sound and text,<br/>your key" --> or
    app -. "text,<br/>your key" .-> an
    app <-- "one connection, your link's key:<br/>what you say, files, answers" --> svc
    svc <--> agent
```

- **Your assistant** is whatever is behind the link: the app knows its address, its key and the name it gives itself, nothing else, and installs nothing there. How it works and what the agent has to know is settled on that side.
- **Notifications** of answers don't come from the app: they are read aloud if you want, and stand in the chat. It notifies you only when something wasn't written down or not sent.

### With a cloud instead of keys

With an invite you can sign in to a cloud in the app (Settings → **Models and keys**). Speech and text then go to that cloud's server, which passes them on to the providers with its own keys and counts them in credits. The link to your assistant isn't part of that: it stays a direct connection. Your own keys stay saved on the phone, and you can go back to them at any time.

## Reading aloud

An answer starts only into silence, and only if you've said nothing more since your message. As soon as a voice begins, it gets quieter; after about half a second of voice it pauses, before the words are written down; two words of anyone stop it. After a short sound it is as loud as before again. Whether something is a voice is told by [Silero VAD](https://github.com/snakers4/silero-vad), a small speech model in the app itself, so clatter doesn't count and nothing is sent anywhere for it. A soft voice, as from the next room or from the answer itself, doesn't make it quieter or pause it; words do stop it. If no words come, it goes on after 3 seconds of quiet, or after 20 seconds when the voice goes on, from a television for example (without a connection only after quiet). That can pause an answer once, but doesn't stop it. The system's own voice on Android, Windows and Linux can't get quieter or pause and reads on. What finds no silence for 30 seconds, or was talked over, isn't played later (the time an answer takes to read doesn't count): the assistant gets told with your next message how far you heard.

## When something fails

Every message keeps its state, saved with the recording, never only in memory. If the assistant can't be reached, the chat says why, and the message goes by itself as soon as the connection is back, also after a restart, but only within 15 minutes. After that it waits for your tap. If it arrived and no answer will come, the chat says that too.

## The link to your assistant

A link is an address and a key: `https://…/#key`. The same with `dictate-delegate://` instead of `https://` opens the app, for a button or a QR code. The app keeps it encrypted on the phone. A link can be an invitation: at the first connection the other side gives the app a new key, which is stored in place of the one from the link and used from then on, so the link is worthless afterwards.

Over it runs one WebSocket, opened when a recording starts and closed once nothing is expected any more (10 minutes after a message at most, not all day). What you say is written down on the phone before it goes and stays there until the other side says it has it; after a drop it goes again with the same ID. What comes back is numbered: after a drop the app says how far it got, so nothing is lost and nothing comes twice. A text that can't be stored (the phone is full) is tried again every minute and holds up nothing behind it. While answers are read aloud the app also tells how far each answer was heard. Lost connections are noticed within seconds and tried again after 1, 2, 5 and then every 10 seconds, at once when the phone's network changes. After a drop an answer still plays if it's for your newest message; news from before something you've said since doesn't, and your next message tells that it didn't.
