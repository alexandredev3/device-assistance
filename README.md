# Ajuda

## 🚧 Working in progress 🚧

An Android assistant that uses the phone for its owner. The person presses the blue microphone, says what they need in Brazilian Portuguese, and the app opens apps, scrolls, taps and types until it's done. Then it listens again, until the person says "parar".

This version is for testing by the developer. The phone has to stay connected to the computer by USB, because the AI runs through the Claude Code signed in there.

## Try it

You need Node 24, JDK 17, the Android SDK, and Claude Code signed in.

1. On the phone, turn on USB debugging and plug it in.
2. Run `make install-app start` and leave it running.
3. Open Ajuda on the phone and complete the checklist: consent, microphone, screen access.
4. Press the microphone and say "Aumenta a letra do meu celular".

Later, `make start` is enough.

If Android says the screen access setting is restricted, open the app's info screen, tap the three dots, choose "Permitir configurações restritas" and try again.

## The open microphone

- One press opens it. The blue button turns red while it is open. Saying "parar", pressing PARAR or locking the phone closes it.
- It closes by itself after 3 minutes without a request. Speech that isn't meant for the app, such as a conversation in the room, doesn't count as a request. If someone is speaking when the time is up, it waits up to 20 seconds more for them to finish.
- It also listens while the app talks or works. The app isn't interrupted. The panel shows what it has understood ("Ouvi: …"), and once the app has finished, everything said in the meantime becomes one request, so that "não, abre a calculadora" can correct "abre a câmera". If it noticed someone speaking but couldn't understand, it asks once to repeat.
- If the person and the app speak at the same moment, the person may have to say it again. That also goes for "parar", but the PARAR button always works.
- "Parar" also works in the middle of a task or while the app talks. "Parar o alarme" is still a normal request.
- A request ends after 2 seconds without new words.
- While a video or music plays, a request has to include the word "Ajuda".
- When a call starts, the app stops talking, lets go of the microphone and pauses the task. A ringing phone also pauses a task, and the panel moves down, because Android shows an incoming call at the top. PARAR on the screen still works.
- After the call it says that it is listening again, and goes on with the task. After a call longer than 10 minutes it drops the task and says so.
- What people say nearby goes to the phone's speech service, normally Google's. Anything that sounds like a sentence goes on to the AI, which ignores what isn't meant for it.
- The screen stays on while the microphone is open.

This needs Android 13. On older phones the speech service opens the microphone again for each sentence, and some phones beep every time.

## Safety rules

These are enforced by the app, so the AI can't talk its way around them.

- Sending, deleting, calling, buying and granting permissions need a clear spoken "sim" or a tap on SIM. A "sim" that could be a word of the app itself doesn't count, and the app asks again. "Pode" alone isn't enough, because speech recognition can lose the "não" in "não pode". The question shows what is really on the screen.
- Bank and payment apps and the app installer are hidden from the AI.
- Password fields are never read or filled in.
- PARAR ends the task at once. Locking the phone does too.
- Nothing works until the owner agrees on the setup screen, and they can take it back there.

The lists of words and apps behind these rules are not complete yet.

## Development

[docs/development.md](docs/development.md) covers how it works, choosing or adding an AI provider, using an emulator, the tests, and what has to happen before anyone else uses it.
