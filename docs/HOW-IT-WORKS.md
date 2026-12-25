# How Dictate & Delegate works

The short version is in the [README](../README.md). This page has the details: the features, the diagrams, and how the link to your assistant works. It describes the Android app; the Mac app works the same way, with a keyboard shortcut instead of the volume keys and one assistant instead of two ([what else differs](../macos/README.md#differences-from-android)).

## Features
| | |
|---|---|
| **Start anywhere** | Hold volume down or up (Accessibility), tap the Quick Settings tile, or use the button in the app. A short press still changes the volume. With a second assistant, the other volume key starts a dictation for it. |
| **Floating panel** | Appears over any app, never takes focus, and can be dragged anywhere. While you record: ■ stop, ✨ Refine, 🧑‍💼 your assistant, ✕ cancel, 📎 attach. Tap ✨ or 🧑‍💼 while still talking, and it runs as soon as the transcript is ready. Nothing runs or goes anywhere unless you tap it. |
| **📥 Insert** | Pastes the text at the cursor of the app you're in, through the clipboard; what you had copied is put back when Android allows it, otherwise the panel says the text is on the clipboard too. If Insert can't reach a field it copies instead, and the panel tells you. |
| **✨ Refine** | One call to Claude Sonnet 5.5 (or the model you pick) works out what the text is for (message, email, note, reply), follows what you asked, fills in a template you named, and keeps your language and facts. **Insert refined** then replaces the raw transcript in place, if you haven't changed it. Runs through OpenRouter, or through Anthropic directly with your own Anthropic key. |
| **Templates** | Texts you write again and again (a return request, a standard reply). Say "use my return request for…", tap ✨ Refine, and it fills it in. |
| **📎 Attach** | Talking about something, like an offer you're replying to? While you record, add what you copied, an image or a PDF. Refine reads it, and your assistant gets it too. |
| **🧑‍💼 Your assistant** | Sends what you said, plus anything you attached with 📎 (copied text, images, PDFs), to an agent of your own, over one link you paste once. In a call it reads the answers aloud; outside one, telling you is up to your agent. |
| **Two assistants** | A second agent with its own link, say "Personal" and "Work". The panel then has one round button for each, its initial in its colour (tap: send to it, hold while recording: call it), so it stays one row; holding the other volume key starts a dictation for the second (it only puts its buttons first). Calls, notes and failure reports stay with their assistant. |
| **🎧 Hands-free calls** | Talk with your assistant without touching the phone (made for English, German works too): "over" sends what you said, its answers are read aloud, and you can talk over them. Words appear while you speak with your own AssemblyAI or ElevenLabs key; without one they're written down at your pauses. [More](GUIDE.md#hands-free-with-your-assistant) |
| **📝 Live transcript** | Writes down a conversation or a meeting while it's going on and tells the speakers apart; uses your own AssemblyAI key, or without one Soniox or your OpenRouter key. If your assistant's side takes meetings, it can follow along. [More](GUIDE.md#live-transcript-and-meetings) |
| **🗣 Conversation** | Two people, two languages: each reads, and hears if wanted, the other in their own. Works with your OpenRouter key, sentence by sentence; with a Soniox key also while someone is still speaking. [More](GUIDE.md#conversation-in-two-languages) |
| **Text back** | When your assistant sends something for you to paste, the panel offers to insert it, and the note keeps it. |
| **Costs in view** | Every note shows what it cost, usually a fraction of a cent. Activity shows which model did what and how long it took. |
| **Notes** | Every dictation is kept on the phone, in the app's private storage: what you said and the refined version. Redo a note with a more accurate speech model. |

Eight languages in the app: English, German, French, Spanish, Italian, Portuguese, Dutch, Polish. The speech model understands many more, and you can switch languages mid-sentence.


## One start, three ways on

```mermaid
flowchart LR
    rec["🎙️ You talk<br/>(volume key or tile, over any app)"] --> stt["Speech model<br/>MAI-Transcribe 2.5"]
    stt --> panel["Floating panel<br/>✕ · 📥 Insert · ✨ Refine · 🧑‍💼 Assistant"]
    stt -.->|"only with templates"| jev{"Jev<br/>decision model"}
    jev -.->|"the template<br/>you named"| x
    panel -->|"📥 Insert"| t["📝 Transcript<br/>at the cursor"]
    panel -->|"✨ Refine"| x["✍️ Refined text<br/>Claude Sonnet 5.5<br/>→ Insert refined"]
    panel -->|"🧑‍💼 Assistant"| c["🧑‍💼 Your own agent<br/>on your computer or a server"]
    c -.->|"text to insert"| back["📥 Insert it"]
```

You choose where the transcript goes: nothing is refined or sent because of what you said. If you have templates, Jev (about 0.3 s, a tiny fraction of a cent) answers one question after the transcript: which template does it name? A Refine you tap then uses it; if Jev fails, Refine runs without one. With two assistants, the panel has a button for each (its initial), and the dictation goes to the one you tap.

## Who talks to whom

With your own keys, nothing goes through a server of this app. It talks directly to the services you set up, with your own accounts (with an invite to a cloud it's different, see [below](#with-a-cloud-instead-of-keys)):

```mermaid
flowchart TB
    app["📱 Dictate & Delegate"]
    subgraph cloud["Internet"]
        or["OpenRouter<br/>speech, Jev, Refine"]
        an["Anthropic (optional)<br/>Refine with your own key"]
        live["AssemblyAI or ElevenLabs (optional)<br/>live words, with your own key"]
    end
    subgraph mac["💻 Your computer or server"]
        svc["The service behind your link"]
        agent["Your agent"]
    end
    app -- "audio & text,<br/>your OpenRouter key" --> or
    app -. "Refine text,<br/>your Anthropic key" .-> an
    app -. "audio while it's said,<br/>your key there" .-> live
    app <-- "one connection, your link's key:<br/>what you say, files, answers, text to insert" --> svc
    svc <--> agent
```

- **OpenRouter** runs speech, Jev and Refine. You pay OpenRouter directly for what you use; a one-minute note usually costs well under a cent. With your own **Anthropic** key, Refine goes to Anthropic directly on your Anthropic credits, with OpenRouter as the fallback.
- **AssemblyAI or ElevenLabs** (optional, your own key) write down what you say in a hands-free call while you say it; the live transcript uses AssemblyAI. You pay them directly.
- **Your assistant** is whatever is behind the link: the app knows its address, its key and the name it gives itself, nothing else, and installs nothing there. How it works, which conversation a message goes to and what the agent has to know is settled on that side.
- **Notifications** of answers don't come from the app: in a call they are read aloud, otherwise they stand in your conversation with your agent.
- **A second assistant** is a second link. A hands-free call hears only the assistant it's with.

### With a cloud instead of keys

With an invite you can sign in to a cloud in the app (Settings → **Cloud or own keys**). Speech and text then go to that cloud's server, which passes them on to the providers with its own keys and counts them in credits. The link to your assistant isn't part of that: it stays a direct connection. Your own keys stay saved on the phone, and you can go back to them at any time.

## Handing off a task

```mermaid
sequenceDiagram
    actor You
    participant TR as Dictate & Delegate
    participant OR as OpenRouter
    participant A as Your assistant
    You->>TR: "Find three Italian places near the office", tap 🧑‍💼
    Note over TR,A: connected since you started talking
    TR->>OR: transcribe
    OR-->>TR: the transcript
    TR->>A: what you said + attachments
    A-->>TR: got it (kept there from now on)
    TR-->>You: "Sent to Ada"
    A->>A: works
    opt text for you to paste
        A-->>TR: text to insert
        TR-->>You: panel: insert it; the note keeps it
    end
    A-->>TR: done
```

Every note keeps its own journey, saved on the note, never only in memory: what it's for (just a dictation, or a request to your assistant, saved the moment you tap the assistant's button, also while recording), and two steps, writing it down and sending it, each with its state, every try, and the real error. Closing the panel, a retry, the app being stopped or a restart can't lose any of it. The note page says in one line where it is ("For Personal: not written down: … The audio is kept.", "Sent to Personal at 10:20 · request ab12cd"), **Details** under it shows every step and try with what the server answered, and the network log's lines for that note, to copy. Home lists what needs you under **Needs you**, one line each, and a phone notification says so too until it's resolved.

If the speech model can't be reached or the connection breaks off while the recording is going up (mobile data does this), the app tries again by itself for about a minute and a half, only while that can't cost twice: once OpenRouter could have the whole recording, a break isn't retried, since the model may already be working. If the model answers busy or rate-limited (HTTP 429) or with a server error (5xx), it's tried again twice, then with a second model from another provider on the same OpenRouter key (GPT Transcribe by default; Speech model → When it's busy), then both once more, over about a minute; the note says which model wrote it down. A recording that still isn't written down stays in your notes with its audio and **Retry** / **Discard**, with the error as the model's host gave it. Retry acts on that one recording only and never takes over the panel; once it's written down it goes on to the assistant it was meant for. None of this holds you up: each recording is written down on its own, so you can record the next one at once, and ✕ on the panel stops trying (nothing then goes on by itself).

If the assistant can't be reached, the note keeps what you said, says why, and it goes by itself as soon as the connection is back, also after a restart, but only while it's fresh: within 15 minutes of the recording ending, your tap on the assistant's button, or your Send. After that it never goes by itself; it waits, with a notification, until you read it and tap **Send** or **Don't send**. A recording cut off without Stop, or one you stopped with ✕, also waits for you. A message keeps its ID however often it's sent, so it never counts twice there. **Retry now** and **Send report** are on the note. What failed on the way goes to the assistant's side as a report, if it takes those. With two assistants, one being down doesn't hold up the other's notes, and each failure is reported where it belongs; one that belongs to neither (a recording that wasn't written down) goes to the first.

## The link to your assistant

A link is an address and a key: `https://…/#key`. The same with `dictate-delegate://` instead of `https://` opens the app, for a button or a QR code. The app keeps it encrypted on the phone. A link can be an invitation: at the first connection the other side gives the app a new key, which is stored in place of the one from the link and used from then on, so the link is worthless afterwards.

Over it runs one WebSocket, opened when a recording or a call starts and closed once nothing is expected any more (10 minutes after a message at most, not all day). What you say is written down on the phone before it goes and stays there until the other side says it has it; after a drop it goes again with the same ID. What comes back is numbered: after a drop the app says how far it got, so nothing is lost and nothing comes twice. A text that can't be stored (the phone is full) is tried again every minute and holds up nothing behind it. In a call the app also tells how far each answer was heard. Lost connections are noticed within seconds and tried again after 1, 2, 5 and then every 10 seconds, at once when the phone's network changes. After a drop an answer still plays if it's for your newest message; news from before something you've said since doesn't, and your next message tells that it didn't.
