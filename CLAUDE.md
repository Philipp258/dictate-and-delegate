# Dictate & Delegate: instructions for agents

- **Principles first.** [docs/PRINCIPLES.md](docs/PRINCIPLES.md) holds Philipp's rules for the app. Read it before changing anything. Every change (Android, Mac, the skills in `app/src/main/assets/skills/`) is reviewed against it by a separate reviewer before release: each principle kept, broken, or not touched. A change that breaks one isn't released; ask him instead. Add new rules he sets there, in his words with the date; never add rules of your own.
- Also before release: a separate failure-case review (wrong tap, service offline, repeated or cancelled actions, no network, app killed; every case ends visibly and in a clean state).
- Build and release: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md); Mac port conventions: [macos/CONVENTIONS.md](macos/CONVENTIONS.md). Behaviour changes go into both apps.
