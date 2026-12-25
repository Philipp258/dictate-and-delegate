# Dictate & Delegate

**Talk in any app on your Android phone or Mac. Get your words as text, a finished text made from them, or hand the task to an AI agent of your own.**

You press a key and talk; a small panel stays next to what you're doing. The app uses your own keys at the model providers, with no account, subscription or server of its own. With an invite it can also work through a cloud, with an account instead of keys.

- **Android** 14 or newer, in eight languages: [install](#android) · [how to use it](docs/GUIDE.md)
- **macOS** 12 or newer, Apple Silicon and Intel, in English: [install](#mac) · [how to use it](macos/README.md)

The pictures show the phone. On the Mac the panel is the same and a keyboard shortcut starts it.

### Dictate while you do anything

*Example: a friend sends a place, you talk while you look at it, and your words land in the chat.*

<table>
<tr>
<td width="25%" valign="top"><img src="docs/images/steps/talk-1.png" width="200" alt="A chat with Sam, who sends a link to a café"></td>
<td width="25%" valign="top"><img src="docs/images/steps/talk-2.png" width="200" alt="The café page, while you talk about it"></td>
<td width="25%" valign="top"><img src="docs/images/steps/talk-3.png" width="200" alt="The chat with your reply written into the message field"></td>
<td width="25%" valign="top"><img src="docs/images/steps/talk-4.png" width="200" alt="The chat with the reply sent and Sam answering"></td>
</tr>
<tr>
<td valign="top">① A friend sends you a place for Saturday.</td>
<td valign="top">② Start talking while you look at it.</td>
<td valign="top">③ Your words appear in the chat.</td>
<td valign="top">④ Send.</td>
</tr>
</table>

### Turn your words into any text

One call to a text model that follows your instructions, with templates if you like.

*Example: a return request to a shop, from your template and what you say about the order.*

<table>
<tr>
<td width="25%" valign="top"><img src="docs/images/steps/refine-1.png" width="200" alt="A return request saved as a template"></td>
<td width="25%" valign="top"><img src="docs/images/steps/refine-2.png" width="200" alt="The order of a green table lamp, while you talk about it"></td>
<td width="25%" valign="top"><img src="docs/images/steps/refine-3.png" width="200" alt="The panel says that the refined text is ready"></td>
<td width="25%" valign="top"><img src="docs/images/steps/refine-4.png" width="200" alt="The message to the shop, filled with the finished return request"></td>
</tr>
<tr>
<td valign="top">① Save your return request once as a template.</td>
<td valign="top">② Talk while you look at the order and tap ✨: <i>"Use my return request for order 2214, the green lamp. The shade is cracked, and I want the same one again, no refund."</i></td>
<td valign="top">③ It writes the request from your template.</td>
<td valign="top">④ You insert it into the message field. Sending is up to you.</td>
</tr>
</table>

### Hand bigger tasks to an agent of your own

The app passes on what you say; your agent works on your computer or a server. You bring the agent, and a service that connects it ([what that takes](#your-own-agent-over-one-link)).

*Example: you ask Ada, your agent, for a snake game, and give feedback while you play.*

<table>
<tr>
<td width="25%" valign="top"><img src="docs/images/steps/agent-1.png" width="200" alt="On the phone, you ask Ada, your agent, for a snake game"></td>
<td width="25%" valign="top"><img src="docs/images/steps/agent-2.png" width="200" alt="The computer, where Ada plans, writes and tests the game"></td>
<td width="25%" valign="top"><img src="docs/images/steps/agent-3.png" width="200" alt="A message from Ada on the phone: your game is ready"></td>
<td width="25%" valign="top"><img src="docs/images/steps/agent-4.png" width="200" alt="Playing the game while asking Ada for changes"></td>
</tr>
<tr>
<td valign="top">① Tap 🧑‍💼 and say: <i>"Ada, build me a little snake game."</i></td>
<td valign="top">② Ada builds it on your computer.</td>
<td valign="top">③ Ada tells you when it's ready, in your conversation with her. The app doesn't notify you of answers.</td>
<td valign="top">④ Give feedback while you play: <i>"Ada, make it faster each level and add a high score."</i></td>
</tr>
</table>

### Talk with your agent hands-free

A hands-free call is for when you can't use your hands: you talk, pause as long as you like, and say "over" to send. The answers are read aloud, and you can talk over them; the assistant never talks over you. "End the call" ends it.

- **Made for English, and German works too.** The words that send and end are English at first; you can change them in the settings. Other languages aren't tried. Live words from ElevenLabs and the phone's own backup voice expect English.
- **Live words need a key of your own** at [AssemblyAI](https://www.assemblyai.com) or [ElevenLabs](https://elevenlabs.io): with it, what you say appears while you say it, and "over" is noticed at once. Without one, calls work too, but what you said is written down only at your longer pauses.
- It needs a connected agent, like the example above.

### Live transcript

Writes down a conversation or a meeting while it's going on and tells the speakers apart. On the phone it hears the microphone, on the Mac also what the Mac plays. It uses your own AssemblyAI key, or without one Soniox or your OpenRouter key.

### Conversation in two languages

Two people talk, each in their own language; everyone reads (and, if you like, hears) the other in theirs. It works with your OpenRouter key: each sentence is translated once it's finished. With a [Soniox](https://soniox.com) key you also read along while someone is still speaking.

## How it works

<img src="docs/images/how-it-works.svg" width="100%" alt="Your phone sends audio to a speech-to-text model; the transcript always comes back to insert. Then you decide: one text-model call that comes back in seconds to insert, or an independent agent on its own machine, whose answer comes minutes to hours later, aloud in a call or as text to insert.">

Your words always come back to you first, a few seconds after you stop talking. From there, you decide with one tap whether the text goes on to a text model for a finished text, or to an agent of your own. Nothing goes on because of what you said.

### The floating panel

Hold a volume key or tap a Quick Settings tile (on the Mac: ⌃⇧Space) in any app and talk. A small floating panel stays next to whatever you're doing, so you can keep browsing, reading or testing while you speak. When you're done, you can use the transcript anywhere.

<img src="docs/images/panel-still.png" width="240" alt="The floating panel recording over a web page, with a speech bubble of what you say">

### Refine: one model call, any instruction

**✨ Refine** sends what you said through a single call to a text model. It makes the text you need, based on:

- a default prompt (roughly "find the intention of the text and improve it towards it"),
- your own text templates (like a return request),
- any instruction you dictate ("Turn it into bullet points", "translate it to German").

### Your own agent, over one link

Without an agent, Dictate & Delegate is a dictation app, and everything above except the agent and the calls works.

With one, it sends what you say to that agent, on your computer or a server. The app knows nothing about it but one link: an address and a key you paste once. Calls, dictations with their attachments, answers read aloud and text to insert all go over that one connection. On Android you can connect two, say one for personal things and one for work; the panel then has a button for each.

The link comes from a service that runs next to your agent and speaks the app's protocol. [dd-link](https://github.com/Philipp258/dd-link) is one: it connects Claude Code, a chat in [bb](https://getbb.app) or any program of yours. How it all fits together, with an inbox and tasks for your agents: [agent-system](https://github.com/Philipp258/agent-system).

### Models and cost

Speech goes to MAI-Transcribe 2.5 by default (65 languages according to its provider, also mixed within a sentence), or to another model you pick. You pay the providers directly, per use. MAI-Transcribe 2.5 costs $0.10 per hour of audio at OpenRouter (December 2026), so half an hour of talking a day comes to about $1.50 a month. Refine and the voices in calls cost extra, live words $0.15 to $0.45 per hour depending on the model. Every note shows what it cost, as far as the provider reports it.

### Open source

It's MIT licensed, so you can read exactly what it sends, or build it yourself. With your own keys, your voice and text go only to the providers you choose and to your own agent; nothing goes through a server of this app. If you sign in to a cloud with an invite, they go through that cloud's server to the providers. If your agent's side accepts it, the app also sends it technical data about speed and failures, never text or audio; [what exactly](docs/DEVELOPMENT.md), and a switch for it is in the settings.

### The app's rules

How the app has to behave, each rule with its reason and how to check it, is in [docs/PRINCIPLES.md](docs/PRINCIPLES.md). The first one: you can interrupt the assistant, it never interrupts you.

## Install

**You need** an [OpenRouter](https://openrouter.ai) key with a few dollars of credit. Everything else is optional: an AssemblyAI or ElevenLabs key for live words, an Anthropic key for Refine, a Soniox key for conversations, a link to your own agent.

Both apps are on one [Releases](https://github.com/Philipp258/dictate-and-delegate/releases) page. Versions with the tag **`v…`** (like `v4.1.1`) are for Android, those with **`mac-v…`** (like `mac-v1.1.0`) for the Mac. The one GitHub marks as "Latest" may be for the other platform, so go by the tag.

### Android

1. Download the `.apk` from the newest `v…` release and open it on your phone. Android asks you to allow installs from your browser.
2. Open Dictate & Delegate and paste your OpenRouter key. Setup walks you through the microphone, the start key and Insert.
3. Optional: paste your agent's link (Settings → **Assistant**), or open or scan it on the phone.

### Mac

1. Download the `.dmg` from the newest `mac-v…` release: `mac-arm64` for Apple Silicon, `mac-x64` for Intel. Drag the app into **Applications**.
2. The app isn't signed with an Apple certificate, so macOS blocks it the first time: open **System Settings → Privacy & Security** and click **Open Anyway**. [macos/README.md](macos/README.md#install-and-first-start) has the details.
3. Setup asks for your OpenRouter key, the microphone and Accessibility (so Insert can paste into other apps).

After that both apps look for new versions on GitHub about once a day and offer them with one tap; Android asks you to confirm the install.

## More

- [Using the Android app](docs/GUIDE.md) · [Using the Mac app](macos/README.md)
- [How it works in detail](docs/HOW-IT-WORKS.md)
- [Principles](docs/PRINCIPLES.md) · [Build and test](docs/DEVELOPMENT.md) · [Release notes](docs/releases)
