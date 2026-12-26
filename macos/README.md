# Dictate & Delegate for macOS

The Android app's features on the Mac: a global shortcut to dictate into any app, Refine, and, with a
link to your own assistant, sending it what you said, text it sends back to insert, and hands-free
calls. It uses the same providers as the phone, with your own keys and no server of its own. With an
invite it can instead be used in cloud mode, where speech and text go through a cloud's server to those providers.

Apple Silicon and Intel, macOS 12 or later.

## Install and first start

The app is signed with its own certificate, not Apple's, so macOS asks once before opening it:

1. Unzip `Dictate-and-Delegate-<version>-mac-arm64.zip` (Apple Silicon) or `…-x64.zip` (Intel), or
   open the `.dmg`, and drag **Dictate & Delegate** into **Applications**.
2. Open it. macOS says it can't check it for malicious software: click **Done**, then open
   **System Settings → Privacy & Security**, scroll to "Dictate & Delegate was blocked" and click
   **Open Anyway** (on macOS 14 and earlier, right-click the app → **Open** works too). Or in
   Terminal: `xattr -dr com.apple.quarantine "/Applications/Dictate & Delegate.app"`.
3. Setup walks you through the rest:
   - **OpenRouter key** (stored in the app's data folder, readable only by your user account).
   - **Microphone**: allow it when macOS asks.
   - **Accessibility** (System Settings → Privacy & Security → Accessibility → turn on
     Dictate & Delegate): lets Insert type into the app you're in with ⌘V. Without it, Insert
     copies and the panel says "Copied instead, paste with ⌘V".
   - **Notifications**: allow them when macOS asks: they say what wasn't written down or sent, and
     when there's an update. Answers don't notify you: they stand in your
     conversation with your assistant.
   - **Your assistant** (optional): paste the link its service gave you for this Mac (it works once), or open that
     link here. See below.

Updates come from the app: it checks GitHub's releases at start (once the last check is a day
old) and once a day, and Settings → About → **Check for updates** checks now. When there's a newer
version, Home shows **Update to X** with what's new (and macOS shows one notification); **Update**
downloads it, checks it (its SHA-256 from the release, its code signature with the app's one
certificate, the bundle and the version), replaces the app in place and starts it again. Settings,
keys and notes stay. The checks are anonymous requests to GitHub's API; nothing else is sent. The
app must be somewhere it can replace itself, like Applications. Every build is signed with the same
certificate, so macOS keeps the microphone and Accessibility permissions. Keys and the link's key
are kept in `secrets.json` in the app's data folder, readable only by your user account, not in
the Keychain (since 0.5.9: the Keychain made macOS ask after every update, as the app has no Apple
Team ID). The first start of 0.5.9 moves them out of the Keychain once: macOS asks one last time.

## Use

- **⌃⇧Space** (Settings → Start) starts dictating, **⌃⇧Space** again stops: like the Android
  volume key. (Not ⌥Space: macOS 15 refuses global shortcuts with only ⌥ or ⌥⇧.) The floating panel then offers 📥 Insert, ✨ Refine, 🧑‍💼 Send and ✕; tap ✨ or 🧑‍💼 while
  still talking to queue them. The panel never takes the focus, so Insert goes to the app you were
  typing in. **Insert automatically** (Settings → Start) inserts as soon as the text is ready.
- **⌃⌥⇧Space** starts or ends a **hands-free call** (or 📞 on the panel while dictating; pressed
  while dictating, the call takes the dictation over). The call bar shows the state, Send now and
  the red hang-up; during a call ⌃⇧Space and the headset's play/pause button send.
- The Dock icon opens the window with everything else: notes, settings, and the call.
- **Live transcript** (Home → 📝 Live transcript of the mic and the Mac; Mac only): your microphone
  and everything the Mac plays (a meeting in the browser or an app, a video), mixed and written down
  live by AssemblyAI (STT-3.7 Realtime with speaker labels, about $0.42 an hour while recording,
  with your AssemblyAI key). Speakers are told apart by voice ("Speaker A", "Speaker B"), not by
  microphone or Mac. Start, Pause and New; past transcripts are listed and searchable, and Copy or
  Save… export one as Markdown. Kept as JSON in the app's data folder (`transcripts/`). The first
  Start asks macOS to allow recording what the Mac plays (Privacy & Security → Screen & System
  Audio Recording). Code: `src/core/live-transcript.js`, `src/main/transcript.js`.
- **Meeting mode** (in the live transcript's window): **Let … follow** gives your assistant what is
  said from then on, every 3 minutes or at once with **Send now** (then with the words still being
  spoken), and the page it keeps of the meeting shows beside the transcript or fills the window
  (Escape brings the transcript back). **New**, **Stop following** or quitting sends the rest and the
  end; if the app was killed, that goes at its next start. Parts are kept on disk until they arrived;
  one that didn't reach the assistant is shown and goes again with the next. The page is fetched beside
  the connection, so it holds up no answer; what can't be fetched is tried again, and said if it stays
  so; one that comes late is looked for every 15 minutes for two hours. Past transcripts keep their
  page (`meeting-pages/` in the app's data folder). It reaches nothing of the app and nothing on the
  network: the window has a session of its own without any. A link in it opens in the browser only
  after a click and a question that shows the whole address. Only with
  a service that takes meetings: otherwise the window says that nobody follows. Code:
  `src/core/meeting.js`; `scripts/e2e.sh meeting`.
- **Copy network log** (Settings → Data, Hands-free → Recent events) copies a line
  for every network request of the last 7 days (at most 1,000), to find out why something didn't
  arrive: the time with milliseconds and UTC offset, what it was for, the request ID, host and path,
  the HTTP status or kind of failure, how long it took, the retry and the network (Wi-Fi, Ethernet,
  iPhone USB…, IPv4/IPv6). Never keys, tokens, message text or audio. Copy last call adds the
  entries since that call started.
- **Window log** (Settings → Data, off by default): turn it on, reproduce a window or focus problem,
  then **Copy window log**. It lists when macOS activated the app, which windows were shown or
  focused, clicks on the floating panel, and which code opened the main window.

## Differences from Android

**Since Android 5.0** everything there is one kind of recording, a chat that an assistant, a translation and reading aloud are switched on in ([guide](../docs/GUIDE.md)). The Mac comes later; until then it works as Android did up to 4.2, and the rest of this list compares it with that.

- **Costs**: Android 5.5 shows the month's cost on its first page again, with the live services,
  translating and reading aloud in it, and MAI's use of the credit at Vercel apart; since 5.6 each
  recording's line in the history shows all of its cost, with what isn't known marked. The Mac is
  unchanged: it counts as before.
- **Start**: a global shortcut (toggle) instead of holding a volume key; no Quick Settings tile.
- **Insert** pastes with ⌘V and then puts back everything that was on the clipboard (all types),
  unless something else changed it meanwhile; the text is marked transient so clipboard managers
  skip it. Android sets the field's text directly; on the Mac that only works in native text fields
  (not in browsers, Electron apps or terminals), so it's the optional "Type directly" method, which
  checks that it landed and pastes when it didn't. "Insert refined" replaces the transcript in
  place when Accessibility can find it unchanged before the cursor, else inserts at the cursor.
- **Settings file** (Settings → Data): the same file on both apps, so a phone's settings fit the Mac
  and the other way round. What only one of them has (shortcuts, the volume key) is in it too and
  passed over by the other. No keys, links, assistants, notes or recordings: those are entered on
  each device. Templates and words are added to the ones there; the rest is replaced.
  `src/core/settings-file.js` says what is in it.
- **Voices**: "Android's voice" is the Mac's own voice (pick one under Text-to-speech). There's no
  audio focus/ducking of other apps' sound and no call-audio routing: macOS plays on the current
  output.
- **Echo cancelling** during calls is Chromium's (the same engine as in browsers' calls), plus the
  app's own echo check, instead of Android's call audio mode.
- Insert presses the key in the ⌘V position of a US layout (fine for QWERTY and QWERTZ; Dvorak
  needs the "Dvorak – QWERTY ⌘" layout).
- English UI only for now (Android has eight languages); speech in any language as before.
- Not ported (Android only): the Quick Settings tile, the volume-key service, a second assistant.

## Your assistant

Everything for your assistant goes over one connection (a WebSocket, and one upload address for
files) to the address in the link, `https://<host>/#<key>`: what you dictate for it, calls, files,
text to insert, failure reports and technical data. The app knows nothing about what is behind it;
name and the address **Open ↗** opens come from there. The service and the protocol are a project of
their own.

- The connection is made when it's needed: when a recording for it starts, for a whole call, and
  while an answer is awaited. It isn't open all day.
- What you said is kept until the service says it has it. If the connection breaks in a call, the
  call goes on, says so, and connects again by itself. Words that didn't get through within 15
  minutes, with no call on, become a note under Needs you: nothing old goes by surprise.
- What came too late for a call isn't read out later; the service is told what you did and didn't hear.
- Code: `src/core/link.js` (the connection), `link-notes.js` (notes and text to insert),
  `handsfree-call.js` (calls). `test/support/fake-link.js` is a small service for the tests.

## Build (on Linux or a Mac)

```sh
cd macos
npm install
npm test                                  # unit tests (the ported Java tests and the Mac's own)
scripts/e2e.sh dictation                  # the real app, headless, a WAV as microphone (Linux, Xvfb)
DD_WAV_PATTERN=call DD_WAV_SECONDS=7 scripts/e2e.sh handsfree
DD_SIGNING_PEM=<cert+key.pem> RCODESIGN=<rcodesign> node scripts/package.js --arch arm64,x64 --dmg   # --cloud <host>: the cloud the app offers
scripts/e2e.sh translator                 # a conversation with made-up services
DD_FLAVOR=beta scripts/e2e.sh beta        # the beta's first start; needs the cloud service's code (DD_CLOUD_DIR)
node scripts/upgrade.js …                  # what an update from the published version keeps, and the way back
```

**The beta** (`src/main/flavor.js`) is an app of its own beside this one, with the translator and
cloud mode: `node scripts/package.js --beta --app-version 0.1.0 --cloud <host>`. It has its own name,
bundle ID, icon, data folder and link scheme, no shortcuts until you set some, and takes updates only from
`https://<host>/beta/latest.json`. From the repository: `DD_FLAVOR=beta npm start`.

`package.js` wraps the app in Electron for macOS (@electron/packager), signs every binary with
rcodesign and the one self-made certificate (designated requirement: the bundle ID and that
certificate, so macOS treats each build as the same app), and writes zips (and dmgs, built in a
Docker container with libdmg-hfsplus) to `dist/`. The certificate is never committed.

How it's put together: `src/core/` is the Android app's logic ported to Node, file by file
(`CONVENTIONS.md`); `src/main/` is the Electron main process (shortcuts, windows,
the key file secrets.json, insert through koffi FFI); `src/renderer/` the windows, including a hidden audio window
for the microphone and replies.
