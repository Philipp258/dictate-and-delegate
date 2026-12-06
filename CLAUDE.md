# Dictate & Delegate: instructions for agents

- **Principles first.** [docs/PRINCIPLES.md](docs/PRINCIPLES.md) holds Philipp's rules for the app. Read it before changing anything. Every change (Android, Mac, the skills in `app/src/main/assets/skills/`) is reviewed against it by a separate reviewer before release: each principle kept, broken, or not touched. A change that breaks one isn't released; ask him instead. Add new rules he sets there, in his words with the date; never add rules of your own.
- Also before release: a separate failure-case review (wrong tap, service offline, repeated or cancelled actions, no network, app killed; every case ends visibly and in a clean state), and for anything with a UI a separate review as a user (his real goal, his real screen sizes: hierarchy, clarity, standard patterns, wasted space).
- Not enforced by a script: whoever releases (`scripts/publish.sh`) makes sure these reviews happened and names the result in the release report.
- Build and release: [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md); Mac port conventions: [macos/CONVENTIONS.md](macos/CONVENTIONS.md). Behaviour changes go into both apps.
