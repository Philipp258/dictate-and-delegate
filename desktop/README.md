# Dictate & Delegate for Mac, Windows and Linux

Talk in any app. Your words come back as text while you speak; click an assistant and they become a
finished text, or go to an agent of your own. One app for the three systems, made from the same parts
as the [Android app](../docs/GUIDE.md), with your own keys, or through a cloud if you have an invite.

| | Needs | Download from the newest `mac-v…` [release](https://github.com/Philipp258/dictate-and-delegate/releases) |
| --- | --- | --- |
| **Mac** | macOS 13 or later | `mac-arm64` (Apple chip) or `mac-x64` (Intel): `.dmg` or `.zip` |
| **Windows** | Windows 10 or 11 | `windows-x64-setup.exe` (or `arm64`); `portable.zip` runs without installing |
| **Linux** | 64-bit, X11 or Wayland | `.deb`, `.rpm`, `.AppImage` or `.tar.gz` |

The tag says `mac-v…` for all three, because the Mac app of before looks for its update there.

## Install

None of the packages is signed with a paid certificate, so each system asks once whether you trust it.

- **Mac:** drag the app into **Applications** and open it. macOS says it can't check it: click
  **Done**, open **System Settings → Privacy & Security**, scroll to "Dictate & Delegate was blocked" and
  click **Open Anyway**. An update from inside the app doesn't ask again.
- **Windows:** SmartScreen says "Windows protected your PC": click **More info → Run anyway**. It
  installs for your user only, without administrator rights.
- **Linux:** `sudo apt install ./Dictate-and-Delegate-….deb` or `sudo dnf install ./….rpm`; or make the
  AppImage executable and start it.

The first start asks for your [OpenRouter](https://openrouter.ai) key (or an invite to a cloud) and the
microphone, and lets you try a recording. Optional: a [Soniox](https://soniox.com) key, a
[Vercel](https://vercel.com/ai-gateway) key for live text from MAI, and your own assistant's link.

## Use

**From any app.** The shortcut starts a recording, and again stops it: **⌃⇧Space** on the Mac,
**Win+Shift+D** (Super+Shift+D) on Windows and Linux. A small window stays on top with your words in
it. It never takes the keyboard, so your cursor stays where it was. Drag it anywhere; pull its
sides to make it wider, unfold it with the arrow and pull its lower edge or a corner to make it higher.
While you talk with an assistant, the same button then makes it a slim bar without the text;
a click on the line in it brings the text back (on Wayland that line moves the window, and the button does it). Close it with ✕ while you talk and the recording ends, is kept, and goes to nobody.

**Then, with one click:**

- **Insert** puts the text where your cursor is. What was on the clipboard is put back.
- **A robot** gives what you said to an assistant. The built-in one works out what your text is for and
  improves it towards that: a message, an email, a summary. Your own one answers, and can send text to insert. You can click it while you still talk.
- **Go on** continues the same recording.

**Everything is one recording,** with these switched on in it, before or while you talk:

- 🌐 a conversation in two languages: yours is set once, the other is recognised, and both stand below each other;
- the **sound of the computer**: a call or a video is written down too;
- the clock: your assistant gets what was said every few minutes;
- **reading aloud**: talk with your assistant. The second shortcut (**⌃⌥⇧Space**, or Win+Ctrl+Shift+D)
  starts such a talk at once; the first one then sends, the second ends it. Or say "over" to send.

**The window** has your recordings on the left, with a search and what the month cost, and the one you
opened on the right: its text, the chat, its sound. Change a text and it's a version of its own. Home, Assistants and
Settings are at the bottom left. Closing the window doesn't quit the app; its icon is in the menu bar or beside the clock.

**Settings → Shortcuts** changes the shortcuts, and has a third one for Insert.

## What works where

Where something doesn't work on your computer, the app says so at that setting and offers the next best way.

| | Mac | Windows | Linux, X11 | Linux, Wayland |
| --- | --- | --- | --- | --- |
| Shortcut in any app | ✓ | ✓ | ✓ | KDE Plasma: ✓. GNOME and others: you set it once in the keyboard settings; the app shows the command |
| Insert at the cursor | ✓ after allowing Accessibility | ✓, but not into programs that run as administrator | ✓ | GNOME: ✓ after you allow it once. KDE Plasma: the same, not tried to the end yet. Others: it copies, you paste with Ctrl+V |
| Small window on top | ✓ | ✓ | ✓ | ✓ with XWayland (most desktops have it); else a normal window |
| Sound of the computer | ✓ from macOS 14.2 | ✓ | ✓ with PipeWire or PulseAudio | ✓ with PipeWire or PulseAudio |
| Where your keys are kept | A file only your user can read | Encrypted by Windows for your user | Encrypted by the desktop's keyring; without one, a file only your user can read | as with X11 |
| Update inside the app | ✓ | ✓ | ✓; for a deb or rpm Linux asks for your password | as with X11 |

**Linux, good to know:**
- With Wayland and no XWayland, the small window can't stay on top or remember where it was.
- GNOME shows the app's icon in its top bar only with the extension AppIndicator (Ubuntu has it).
- Programs don't say what is in their text field. So when a text was inserted and you insert a refined one, it goes to the cursor instead of replacing the first.

**Windows:** the icon may be behind the arrow beside the clock; drag it out to keep it in view. Programs in exclusive full screen (some games) cover the small window.

## Updates

The app asks GitHub for a new version about once a day, says so once, and installs it only when you click
**Update**. It checks what it downloaded first (its SHA-256; on the Mac also the signature of the app, elsewhere the
signature of the list). Settings, keys, recordings and links stay.

**From an earlier Mac app:** everything comes along, also transcripts and what wasn't written down yet. The old
files stay for 30 days (sound you kept of conversations stays until you delete it), and **Settings → General → Back to …** names the one you had and installs it again. If a key for Soniox
or Vercel was only on your phone, live text on the computer comes from ElevenLabs through your OpenRouter key until you add it.

## Where things are

Recordings, settings and keys are in one folder of your user: `~/Library/Application Support/Dictate & Delegate`,
`%APPDATA%\Dictate & Delegate`, `~/.config/Dictate & Delegate`. Sound is kept for 7 days unless you change that.
What leaves the computer, and to whom, is listed under Settings → Data → **Privacy**. When something doesn't
work: Settings → **Debugging** has a log of every request (no keys, text or sound).

**Settings from your phone:** save them to a file there and load it here (Settings → Data → Import settings), or the other way
round. Keys and links aren't in it.

## Differences from Android

- A shortcut starts it, not a volume key; there's no tile.
- The app is in English only. You can speak and translate in any language the service knows.
- On a Mac with a Bluetooth headset, the Mac's own microphone records the first two seconds or so, until the headset's
  microphone gives sound. On the phone, a dictation uses the phone's microphone; when you talk with an assistant over a
  Bluetooth headset, the headset's is used from the start (unless you chose “Phone only” under Settings → Speech → Microphone).
- The computer's sound can be switched on and off at any time while recording, whether or not an assistant is chosen.
  On the phone, the button for the phone's sound is only there while no assistant is chosen: switch it on before
  choosing one; it stays on.
- A screenshot is of the screen the pointer is on. On a Mac it needs macOS's permission for screen recording; on the phone, Accessibility. On Linux with Wayland the desktop asks each time which screen. On the phone, pages where a key, a password or a link is entered are in no screenshot; on the computer they are.
- A recording of the screen (the button beside the camera in the small window) is of the screen the pointer is on, too, with the same permission on a Mac. It is a WebM, at most 2560 pixels wide, with at most 5 pictures a second. On Windows the small window isn't in it; newer macOS versions may show it all the same, and on Linux it is there. When the assistant has answered, the video is deleted here at once.
- The small window's width is set at its sides, also folded; on the phone at the corner of the unfolded one.
- Files are dropped on the window, chosen or pasted (the paper clip); there's no share menu to give the app something from.
- While you speak over an answer, the Mac's own voice gets quieter and pauses like the others. The own voices of Android, Windows and Linux
  can't: they read on until your words are recognised.

## Build

```sh
cd desktop
npm ci
npm test                                   # the logic, without a window
scripts/e2e.sh flows                       # the real app without a screen, a WAV as microphone: dictate, insert, give, translate (Linux, Xvfb)
scripts/e2e.sh talk                        # answers read aloud, the shortcuts
DD_SCREEN=3024x1890 scripts/e2e.sh screen  # a recording of the screen; DD_SCREEN_PAGE=<page>, DD_SCREEN_SECONDS=60, DD_UI_OUT=<folder> keeps the video
DD_UI_OUT=<folder> scripts/e2e.sh look     # pictures of every page; DD_UI_MODE=dark
scripts/upgrade.sh                         # the update from 1.2.0 and the way back, with 1.2.0's own code
node scripts/package.js --platform mac,windows,linux --arch arm64,x64 --dmg   # all packages, on Linux
```

`src/core/` is the Android app's logic, class by class, without Electron; `src/platform/` what each system does its own
way (shortcuts, insert, sound, keys, the icon), with `index.js` as the one description of it; `src/main/` the windows and
what holds them together; `src/renderer/` what you see. See [CONVENTIONS.md](CONVENTIONS.md). `DD_FLAVOR=beta` makes an
app of its own beside this one, with its own data.

**The screen as a video.** `main/screen-recorder.js` opens a hidden window (`renderer/screen.js`) for each recording; it makes the video and hands over a piece every second, which `core/screen-recordings.js` writes at once to `screen-recordings/<id>.webm`, with what it is beside it. So a closed app loses nothing but the last moment, and at its next start the recording waits for Delete or Send (`Hub.recoverScreens`). What is said meanwhile is `held` in the chat: `Chat.unsent()` leaves it out, and only `Hub.sendScreen` takes it along (`withScreen`). Gaps are cut where a recording begins and ends. The video is brought there first, beside the other messages (`Link.recording`, tried again for 15 minutes); without it nothing goes, and the line is back with the reason at the message.

