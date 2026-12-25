# Ajuda

An Android assistant that uses the phone for its owner, by voice, in Brazilian Portuguese. The owners are older people and people with disabilities.

- `apps/android/`: the app (Kotlin). It reads the screen, performs the actions and enforces the safety rules.
- `apps/server/`: passes messages between the phone and the AI (TypeScript, run directly by Node 24).
- `scripts/`: what the longer `make` commands run.
- `docs/development.md`: how it works, the AI providers, the emulator, and what a release needs.

## Commands

- `make setup`: install the server's packages, and turn on the commit hook.
- `make check`: `make lint` and `make test`. It has to pass before a commit.
- `make lint`: the type, style and lint checks of both apps. `make lint-server` and `make lint-android` run one side.
- `make test`: the tests of both apps. `make test-server` and `make test-android` run one side.
- `make format`: fix the style of both apps.
- `make start`: run the server for a connected phone or emulator, with Claude Code as the AI.
- `make install-app`: build the app and install it on every connected phone or emulator.

## Rules

- **The server doesn't know which AI it uses.** Everything about a provider stays in its own file in `apps/server/src/llm/`, behind `contract.ts`. Every provider has to pass the contract tests in `apps/server/test/llm.test.ts`.
- **Claude Code is for development only.** Releases use a provider with an API key.
- **The app enforces safety, not the prompt.** Don't move a rule from `SafetyGate.kt` to the prompt, and don't weaken one to make a task work.
- **Screens and speech are private.** Don't log or save what is on the screen, what the person said, or what the AI typed. Log lengths instead.
- **A tool exists on both sides.** Its definition is in `apps/server/src/tools.ts` and its implementation in `Assistant.kt`.
- **Everything the person hears or reads in the app is simple Brazilian Portuguese.** Code, docs and the prompt are in English.

## Code style

- Say it with names and types instead of comments. A comment is only for something outside our code that forces a surprise, such as a vendor's or a platform's behavior.
- Give data from outside a type where it enters. Don't use `any`, and fix a lint error instead of disabling the rule.
- Server code has to run without a build step, so no enums, namespaces or parameter properties.
- Keep implementation details out of `README.md`. They go in `docs/development.md`.
- Pin exact versions of development tools.
