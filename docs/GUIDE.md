# Using Dictate & Delegate

This guide is for the Android app, from version 5.0. The app for Mac, Windows and Linux works the same way and has its own page: [desktop/README.md](../desktop/README.md).

## The idea

You start, and what is said is written down while you talk. It has two places:

- **The text**, on a light sheet: exactly what Insert and Copy take. When you dictate it is what you said. An assistant can put another text there, and so can you by changing it. What you say to an assistant isn't put there: it's a message in the chat, with a copy button beside it.
- **The chat**, with bubbles: what you and an assistant say to each other, and what other people say. It is only there when somebody else is in it.

When there are both, **Text** and **Chat** are two tabs, in the small window and on the whole screen; a dot on one says that something new is in it.

There are no separate modes. Dictating, tidying up a text, talking with an assistant, a conversation in two languages and subtitles are the same thing with different parts switched on. The app calls it by what it is: a dictation, a chat with your assistant, or a conversation.

## Set up

Install the APK (Android 14+) and open the app. The first pages take you through it:

1. **An account or your own keys.** With an invite you sign in and need no keys. Otherwise the app uses your own [OpenRouter](https://openrouter.ai) key (with a few dollars of credit) and, if you want live text that tells voices and languages apart as well as possible, your own [Soniox](https://soniox.com) key.
2. **The microphone**, and what leaves your phone.
3. **Try it**: say a sentence and see it written down.
4. **Over other apps** (optional): the small window, the volume key or the Quick Settings tile to start, and Insert, which puts the text where the cursor is. For Insert, the volume key and screenshots Android opens its Accessibility settings; tap Dictate & Delegate there and turn it on. If Android calls the setting restricted: App info → ⋮ → Allow restricted settings.
5. **Connect an assistant** (optional), see [Assistants](#assistants).

## Record

Start with the volume key (hold it), the Quick Settings tile, or **Start** in the app. A small window appears over whatever you're doing; in the app itself the recording is the whole screen.

The window has one row of buttons, and below it what was said last. Its size never changes by itself. Expand it for the whole chat; the handle at the bottom sets its height, the corner beside it height and width, and both are remembered. Upright, a phone's window already has the whole width, so there the corner only makes it narrower.

While you talk with an assistant, the button that expands the window has a third size: after the whole chat comes a slim bar without the conversation, and then the small window again. The bar has Stop, the camera, Send and the time. Below the time stand your words until they're sent, and otherwise how it stands: listening, answering, reading aloud, or what doesn't work. For everything else (translation, reading aloud, sending by itself, closing it) go back to the small window. What came last stands there first: a new answer before an older message that failed. Answers aren't shown in it. A tap on that line brings the small window back; when it offers something to show or to try again, the tap does that. The next talk begins as the bar if you left it as one; a dictation always shows its text.

| While you record | |
| --- | --- |
| **■** | Stop |
| **Microphone and sound** | What it hears. Tap to hear what the phone plays too, a video or a video call (not phone or WhatsApp calls, Android keeps those to itself). Android asks each time. |
| **Globe** | Translation on or off, also while an assistant is chosen |
| **Camera** | A screenshot for what you send next, see [Attachments](#attachments). In the small window and the bar. |
| **Screen with a dot** | Records the screen for your assistant, see [Attachments](#attachments). Beside the camera, when a connected assistant takes such recordings. |
| **Robots** | Your assistants. Tap one and it joins the chat. |
| **✕** | Ends the recording. It stays in the history and goes to nobody. |

**After Stop** the text you saw while talking is the text, and the window offers **Insert** and **Copy**. Tap **Built-in**, or one of your own assistants, to hand it over. If it was said to an assistant, the window shows the chat.

Only you end a recording. If the app or the phone goes down, what was recorded is written down at the next start.

## Assistants

At most three: one is built in, two can be connected. You choose one by tapping its robot; nothing ever goes to one because of what you said. Without one, a recording stays on the phone (apart from being written down).

**The built-in assistant** works out what your text is for and improves it towards that: a message, an email, a reply, a summary, a translation, an answer. Say what you want while you talk, or afterwards with the small microphone. Assistants → Built-in assistant has your standing instructions, your templates and the model it uses. A **template** is a text you write again and again: name it while you talk, and it is filled in.

**A connected assistant** is an agent of your own, on your computer or a server. The app knows it by one link, an address and a key: Assistants → **Connect an assistant** → paste the link, or open or scan it on the phone. The app tries it at once and says in plain words what works or doesn't. Each device needs a link of its own. [dd-link](https://github.com/Philipp258/dd-link) is a service that makes such links.

### While you talk

Once an assistant is in the chat, the row changes:

- **Send** hands over what was said since the last time, and the recording goes on. **Saying the send word** at the end ("over") does the same; a decision model checks that you meant it. When the live text ends with another word, the app listens to the last five seconds once more, as the live text often writes "or" or "hold on" for "over". Two short rising notes tell you that the message has reached the assistant's side (the built-in one: that it was handed over). A pause never sends. The send word acts only while an assistant is chosen, and never stops the recording.
- **The clock** sends by itself every 10 seconds, 30 seconds, minute or 3 minutes, for a talk or a discussion it should follow. ✕ in its list switches it off.
- **The speech bubble** reads its answers aloud. It waits for silence and never interrupts anyone. When you start to speak it gets quieter, then pauses, and two words of yours stop it; if no words come, it goes on. Noise that isn't a voice doesn't disturb it, but a television counts as a voice. The system's own voice on Android, Windows and Linux can't do that: only your words stop it. What you didn't hear isn't played later, the assistant is told how far you heard. If the connection breaks while this is on, you can go on talking: after a few seconds three falling notes tell you that nothing is being written down for now, and three rising ones when it is again. What you said in between is kept and written down then.
- **Stop** hands over the rest and ends. Tap the robot again to let the assistant go first.

Answers appear in the chat. A text an assistant made for you is on the sheet instead, and the chat only has a sign with its name; tap it to see the text. While you're talking, your words stay in view and a dot says that there's something new.

### Afterwards

**Text** and **Chat** switch between the two. The text is in front when you dictated or an answer brought one, the chat when the answer is talk; a line above the text says what the assistant wrote with it. The button beside a message copies all of it. If there is no text to insert, there is only the chat. What you dictated and then gave to the built-in assistant can still be inserted as you said it, also if it fails.

**Insert** and **Copy** take what stands on the sheet. Beside it stands what it is, for example "Email to Mr. Weber · 2 of 2"; the arrows go to the versions before it, and the first is always what you said. A second Insert replaces the first, as long as that still stands where it was put. In the full screen the pencil changes the text, which makes another version, and holding an answer offers **Use as the text**.

The small microphone lets you say more, in the same chat. An answer that comes later is in the chat when you open it from the history; the app sends no notifications about answers.

If a message can't be sent, the chat says why. It goes by itself for 15 minutes; after that it waits for your tap. It never arrives twice.

## Two languages, and subtitles

Tap the **globe**. Your own language is set in Settings; the other one is recognised. What others say appears in your language below their words, while they speak. As soon as both languages were heard, what you say is translated into theirs too, so they can read along. Add the phone's sound for subtitles of a video.

Until another language is heard there is nothing to translate, and the line under the buttons says that it's waiting for one. After that it names both languages and what translates (with an assistant chosen only what translates, beside how to send): **Soniox** does it by itself, word by word, when it is the live service; a line it leaves out, or one from before the other language was known, goes to a text model (Qwen, through OpenRouter). If ElevenLabs writes, Qwen translates each sentence once it's finished. MAI and Inworld can't tell languages apart, so one of these two writes while you translate.

What stands there keeps its place while you read: original and translation take turns line by line, and the view moves only when a new bubble needs room or a long one runs out of it. Scroll up and it stays where you are. Only the small window that isn't unfolded has no room for that: two lines fit, so it moves up a line when a third one begins.

Translation goes on when you choose an assistant; the globe stays there to switch it off.

Voices get their own bubbles as well as the live service can tell them apart.

## Without internet

The app records all the same and says so. What was said is written down once there is a connection, and a missing stretch in the middle is marked and filled in later. It isn't handed to an assistant by itself if that took more than 15 minutes.

## Attachments

📎 adds what you copied, images, PDFs or text files (several at once, up to 10 MB each) for the assistant: in the expanded window, and in the full screen. They stay on the phone for 7 days, like the sound.

**Screenshots.** While you record, the camera button in the small window or the bar takes a picture of what is on the screen, without the window itself. Each tap takes one, up to 12 attachments at once; the number on the button says how many go along. They go with what you send next: Send, the send word or Stop, also while answers are read aloud. Tap the line "Screenshot added" to see or remove one; later the list is behind the paper clip of the expanded window. On the phone it needs the Accessibility permission, the same as Insert; when it is off, the window says so, and a tap opens Android's setting. The app's own pages, which are otherwise hidden from screenshots, can be taken this way too, except those where a key, a password or a link is entered: they are in no picture at all. On a Mac, macOS asks to allow screen recording at the first one, and lets the app use it after you quit and open it again. Some apps (banking, for example) allow no screenshots, and no permission changes that; the window then says so.

A picture that doesn't get through doesn't hold back your words: they go without it, the assistant is told which one is missing, and the window says so. It then waits and goes along with what you say next in the same recording. A message waits for its pictures at most 45 seconds, and says so after a moment. A screenshot needs words: with none, Send, the send word and Stop say so, and it goes to nobody. It never goes along in another recording.

**Recording the screen.** The button beside the camera records what the screen shows, while you record or are in a call. Android asks each time. A red dot and the time stand in the row meanwhile, and the same button ends it. Then there is one line: "Screen recording", how long it is, **Delete** and **Send**. Nothing else sends it: not the send word, not sending by itself, not Stop. What you say while the screen is recorded stays with it and goes when you tap its Send; the call goes on meanwhile. Delete removes the video; your words stay in the chat, unsent. If you don't decide, it waits in the recording, and the history says so.

The video has no sound, at most 10 minutes and 85 MB; at the limit only the recording of the screen ends, and its line stands there. It also ends when you lock the phone, as Android then stops the sharing; what there is by then is kept, also when Android closes the app. The small window is a black place in it, and so are apps that allow no screenshots. Turn the phone and the picture gets smaller, with black beside it. If it doesn't get there, both your words and the video wait: the line is back, with the reason at your message. What an assistant answered is removed from the phone a day later.

## History

At the top: what this month cost, how long you recorded, and the last 14 days as bars. With your own keys that is what you paid; what MAI's live text used of your credit at Vercel stands apart, in yellow, with what is left. In a cloud it is the credits used and left. ≈ means that a part is estimated: the live services don't report their cost, so it is reckoned from their list prices and the time. Tap it for what each service cost, month by month.

Each recording's line says what it cost, all of it: the live text, writing down what was missed, the assistant, translating, reading aloud. Behind a yellow dot stands what came from credit (at Vercel or Anthropic). **+ ?** means it was more: versions before 5.5 didn't count the live text, translating and reading aloud.

One list for everything, also what earlier versions kept as notes, calls, conversations and live transcripts. Open one to read, copy, edit, share or delete it, to say more, or to give it to an assistant. The menu's **Sound, costs and log** shows what each step cost and why something failed, and writes the recording down again with a more accurate model while its sound is kept.

**Share the sound** (same menu) gives a recording's sound to another app or to a connected assistant, as a FLAC file: half an hour is about 30 MB. An assistant takes up to 90 MB; if it is more, or it doesn't go through, the app says so.

## Settings

Settings is a short menu. What a page does is behind its **i**.

- **General:** the version and updates, the app's language (on a computer: starting with the computer, going back to the version before), the source code.
- **Speech:** your language; names and words, so that they are spelled right; the microphone, and on the phone what a Bluetooth car, speaker or headset is used for while answers are read aloud; the word that sends what you said to your assistant.
- **Shortcuts:** how a recording starts: on the phone a volume key or the Quick Settings tile, on a computer your shortcuts. On a computer also whether what you dictated is inserted by itself.
- **Assistants:** the same ones as in the tab.
- **Models and keys:** cloud or own keys, the keys (OpenRouter; Soniox, Vercel and Anthropic are optional), and which model does what: **Live transcription** writes while you talk, **If it fails** is who takes over, **After recording** writes down what was missed, then the built-in assistant and reading aloud.
- **Permissions:** what the app is allowed to do.
- **Data:** keeping audio, settings to and from a file, privacy, deleting.
- **Debugging:** what the app did in each recording, its network log, and reports.

What it cost is on the first page: tap the month.

**What live transcription costs:** A live service is billed by the minute, also through silences of up to about two and a half minutes; after that it is disconnected until someone speaks. MAI at pauses is billed by the sound in its requests, and silence isn't sent. As each request holds the sound before it too, many short pauses cost more than few long ones: about $0.30 an hour in ordinary speech, up to about twice that with a pause after every few words.

**Who writes while you talk:** Soniox, Inworld, ElevenLabs Scribe, MAI at pauses or MAI, each with its price and the key it needs. A change counts from the next recording on. All the others you have a key for are tried one after the other, in an order you can change (↑), and each can be switched off. The next one takes over when the one before refuses, for example because its credit is used up, or can't be reached several times in a row; the recording then says who writes and why. Inworld, ElevenLabs and MAI at pauses run on the same OpenRouter key: when that one's credit is used up, none of them works. Until you choose, Soniox writes if you have a key for it, otherwise ElevenLabs, and the order is Soniox, Inworld, ElevenLabs, MAI at pauses, and MAI, which costs the most. **MAI at pauses** needs no lasting connection, which helps where the network often drops: each time you pause, what you said goes out as one request, together with up to 25 seconds before it. Your words appear at every pause, not one by one, and later words can still correct the ones before. With all of them off, what is missing is written down from the sound after Stop. Inworld and MAI don't tell languages apart, so while you translate, Soniox or ElevenLabs writes instead, and the window says which. The same happens while the phone's or computer's sound is heard if you chose MAI at pauses, as it can't tell voices apart. Through a cloud you choose between Soniox and ElevenLabs, and no other one takes over.

## Data

Everything Dictate & Delegate keeps is on the phone, in its private storage, which other apps can't read and which isn't backed up. Your keys and your assistants' links are also encrypted with a key in Android's Keystore; recordings and templates are not, so the app opens quickly however many there are. Settings → **Data**: **Keep audio for 7 days** (on by default) keeps their sound, to share it or write them down again, at most 1 GB (about nine hours; less on a full phone), and **Delete kept audio** keeps text and costs. **Delete everything** removes recordings, templates, words, About you, your keys, your assistants' links and settings from the phone; your accounts at OpenRouter and Anthropic and what your assistants already have stay as they are. Dictate & Delegate's own language follows the system or Settings → General → **App language**.

**With a cloud:** what you record and give to the built-in assistant goes through the server you were invited to, and from there to the same providers. The server keeps no speech and no text, only your name, your devices, and how many credits were used when and for what. Recordings stay on the phone.

**Settings on another device:** **Export settings** (under Data) writes all settings, with your templates and words, to one file; **Import settings** reads it on another phone or on a computer, and the other way round. The settings there are replaced, templates and words are added. The file has no keys, assistants' links or recordings: enter those there.

**Telling your assistant about problems:** if your (first) assistant's side takes it, the app sends times, sizes, models and error kinds of its requests and recordings there by itself, so whoever looks after it sees its speed and problems. Never text, audio, names, keys, addresses or error messages. It waits in the app while there's no network (at most 1,000 events, 14 days). Settings → **Debugging** has the switch (**Automatic reports to …**) and shows when it last went and why not; its **i** says what is sent.

**Send report to …** (same place) sends one assistant what the app knows about its problems; with two assistants connected there is a row for each. In the message are the network log and each recent recording's steps without its text, and, if ticked, the recordings that couldn't be written down. Recordings meant for the other assistant are left out. Without a network it waits and goes by itself; until then you can take it back.

**Network log:** to find out why a message didn't arrive or a reply didn't come, the app keeps a line for every network request it makes: when it started (local time with milliseconds and the UTC offset), what it was for, the request ID, the host and path, the HTTP status or the kind of failure (DNS failure, connect or read timeout, TLS error, connection reset, 502…), how long it took, the retry and the network at that moment (Wi-Fi or mobile, the carrier and whether it's the data SIM, IPv4/IPv6). For your assistants: each connection (`link connect`), what went over it and how long it took to be there (`link send`), and files (`link file`). For an error answer it also keeps the body (what the server said, e.g. OpenRouter's provider and message for a 429) and the headers that say when to try again (Retry-After, rate limits), and each line names the recording it was for. Never keys, message text or audio. It keeps the last 1,000 entries of the last 7 days. Settings → Debugging → **Network log** shows it, with a button to copy it, and a recording's own lines are in its details. Delete everything removes it too.

**Updates:** about once a day the app asks GitHub whether there's a newer version (only that; no account, nothing about you). If there is, the first page shows **Update to …** with what's new; tap **Update**: it downloads the APK, checks it (checksum, and that it's signed like your app) and hands it to Android, which asks you to confirm. The first time, Android asks you to allow installs from Dictate & Delegate. Settings → General → **Version** checks at once.

Settings → Data → **Privacy** says where your voice and text go, with your own keys and with a cloud. **Source code** (MIT License) is under General, **Report on GitHub** under Debugging.
