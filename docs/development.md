# Development

## How it works

`apps/android/` is the app. It turns the screen into a numbered list, sends it to the server, and performs the action that comes back: tap, type, scroll, swipe, press back or home, open an app, look at a picture of the screen, or ask the person something. The safety rules are in `SafetyGate.kt`.

`apps/server/` passes messages between the phone and the AI.

## The AI provider

The server doesn't know which AI it talks to. Each provider is a file in `apps/server/src/llm/` that follows the contract in `contract.ts`. These settings choose and configure one:

| Setting | Meaning |
|---|---|
| `AJUDA_PROVIDER` | `claude-code` or `anthropic`. The server doesn't start without it. `make start` uses `claude-code` if it isn't set. |
| `AJUDA_API_KEY` | The provider's API key. `claude-code` doesn't use it. |
| `AJUDA_MODEL` | The model, in the provider's own naming. Both providers use Sonnet 5.6 by default. |
| `AJUDA_EFFORT` | How hard the model thinks. Both providers use `low` by default. |

`claude-code` is for development only, and refuses to run when `NODE_ENV` is `production`.

Each sentence that the AI ignores because it wasn't meant for the app costs a little less than one cent at API prices.

### Adding a provider

1. Write `apps/server/src/llm/<name>.ts` with a `CreateProvider` function, and list it in `index.ts`. `anthropic.ts` is the example to copy for an API with a key.
2. Add it to the contract tests in `apps/server/test/llm.test.ts`.
3. The consent text in the app (`MainActivity.kt`) tells the owner that their data goes to Anthropic. If the new provider is another company, change that text and ask for consent again.

## Using an emulator

Start the emulator that is already set up, and let it hear the Mac's microphone:

    ~/Library/Android/sdk/emulator/emulator -avd Ajuda_Teste -no-snapshot -port 5580
    ~/Library/Android/sdk/platform-tools/adb -s emulator-5580 emu avd hostmicon

The emulator's microphone goes dead whenever its loudspeaker stops or stutters. The app notices the silence and starts it again within about half a second, so a syllable can get lost now and then. In the log this is "The microphone went dead". On a real phone that line should be rare.

## Hearing someone over the app's own voice

The microphone hears the phone's loudspeaker too. Two things keep that apart from the person:

- The phone's own echo canceller, if it has one. It removes most of the app's voice from the sound.
- `Echo.kt`, which removes the words that the app has just said from the text.

If both voices are about equally loud and speak at the same moment, the speech service may understand neither. So test this on each kind of phone during the setup: ask "Explica tudo que está na tela" and say something else during the answer. If "Ouvi: …" often doesn't appear, turn the volume down a little.

## Checks and tests

`make lint` runs the type, style and lint checks of both apps, `make test` runs their tests, and `make check` runs both. Add `-server` or `-android` to `make lint` or `make test` to run one side. `make format` fixes the style of both apps. These are the parts:

In `apps/server/`, after `make setup`:

| Command | What it does |
|---|---|
| `npm run check` | Everything below except `format`. |
| `npm run typecheck` | Finds type errors with `tsc`. It writes no files, because Node runs the TypeScript directly. |
| `npm run lint` | ESLint with the type-aware rules. |
| `npm run format` | Formats the code with Prettier. `npm run format:check` only checks it. |
| `npm test` | Runs the tests. |

TypeScript stays on 6.0 until typescript-eslint supports 7.

In `apps/android/`:

| Command | What it does |
|---|---|
| `./gradlew ktlintCheck` | Checks the Kotlin style, which `.editorconfig` sets. |
| `./gradlew ktlintFormat` | Fixes most of what `ktlintCheck` finds. |
| `./gradlew lintDebug` | Finds Android mistakes, such as calls that older phones don't have. Errors fail it, warnings don't. |
| `./gradlew testDebugUnitTest` | Runs the tests. |

`make setup` also turns on the commit hook in `.husky/pre-commit`. It runs `npm run check`, and also `ktlintCheck` and `lintDebug` if the commit changes something in `apps/android/`. It checks the files as they are on disk, including changes you haven't staged.

Test commands for a connected phone are described in `DebugReceiver.kt`.

## Before anyone else uses it

- Run the server with `NODE_ENV=production`, `AJUDA_PROVIDER=anthropic` and an `AJUDA_API_KEY`. Anthropic doesn't allow serving other people through a personal subscription.
- Put the server online with HTTPS and a login per phone. Today it has neither, and only accepts connections from this computer.
- Make a signed release build and keep the key safe. The debug build includes test commands, and Android only accepts updates signed with the same key.
- Check the lists of words and apps in `SafetyGate.kt` against the apps each person really uses. They are not complete.
