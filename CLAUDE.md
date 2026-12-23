# Dictate & Delegate: instructions for agents

- **Principles first.** [docs/PRINCIPLES.md](docs/PRINCIPLES.md) holds the rules for the app. Read it before changing anything. Every change (Android, Mac) is reviewed against it by a separate reviewer before release: each principle kept, broken, or not touched. A change that breaks one isn't released; ask first.
- **Invariants on every change.** The invariants at the end of [docs/PRINCIPLES.md](docs/PRINCIPLES.md) (only you end your turn or the call; no audio or transcription is ever lost) are checked on every change by an independent agent (not the one that made the change): kept or broken for each, with every path in the change that could break one. A broken invariant blocks the release.
- Also before release: a separate failure-case review (wrong tap, service offline, repeated or cancelled actions, no network, app killed; every case ends visibly and in a clean state), and for anything with a UI a separate review as a user (a real goal, real screen sizes: hierarchy, clarity, standard patterns, wasted space).
- Not enforced by a script: whoever releases (`scripts/publish.sh`) makes sure these reviews happened and names the result in the release report.
- Build and release: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md); Mac port conventions: [macos/CONVENTIONS.md](macos/CONVENTIONS.md). Behaviour changes go into both apps.
