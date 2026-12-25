# WhatsApp Automotive

WhatsApp Web for the head unit of a Jaecoo 7 (Android Automotive 11), laid out for driving. Each account is locked to
one person's phone: it opens, and announces messages, only while that phone is connected to the car by Bluetooth.
English and Brazilian Portuguese.

Unofficial and for personal use: not made or endorsed by WhatsApp or Meta. It shows WhatsApp's own web client in a
bundled browser engine (GeckoView, because the car's WebView is too old). Sending through anything but WhatsApp's own
apps is at the account owner's risk.

## What it does

- **Setup.** Before WhatsApp opens, the person picks their phone among the ones connected right now and gives a name.
  The tie cannot be changed later: another phone means removing the account and linking again. Then they scan
  WhatsApp's code (or use WhatsApp's "log in with phone number"). WhatsApp loads behind the setup page, so the code is
  up by the time they are done with it.
- **Lock.** When the phone leaves, the chat screen and the notifications are gone at once, and the page is closed a
  minute later. Several people can have an account; each has browser storage of its own.
- **Car layout.** Everything 1.6 times its desktop size, dark, one pane at a time, with a bar at the bottom of a conversation: back,
  speak, send. *People › Car layout* turns it off, should a WhatsApp update break it.
- **Always on.** A service runs from boot, with the screen closed too, and Android restarts it if it is killed. Nothing
  that arrives while the car is on and the phone is connected is lost on the way: once a minute, and whenever a page or
  the phone comes back, whatever is unread since the phone connected and has no notification gets one (not what was
  swiped away or arrived in the conversation open on screen; the chat list does get one). Ages are told by WhatsApp's
  own clock and the time since the car started, never by the car's time of day, which can be wrong. What arrived before it connected, or while the driver was away with it, only shows
  as unread; a gap of up to 2 minutes is a blink of the link and counts as connected. Messages to a connected account become Android message notifications
  (conversation style, reply, mark as read, and mute where the chat can be muted), by WhatsApp's own rules: a muted or archived chat is silent, except that in a
  group a mention of you or an answer to you gets through. Locked chats, channels and status updates are always silent.
  For a minute and a half after a new sign-in nothing is announced: the chats arrive before their mutes.
- **Staying signed in.** An account not seen for 12 hours is opened silently for a minute, so WhatsApp does not drop the
  linked device. Nothing of it is announced. Open pages are checked every minute and reloaded if they hang.
- **Opening.** The browser starts with the app's process, a page loads at full pace even with nobody looking, and one
  that found no internet tries again the moment it is back.
- **Little kept.** WhatsApp Web stores months of messages and an index of every word in them, over a gigabyte. Three
  minutes after a page has opened, and every 12 hours, the app takes the old ones out of the car's own copy: it keeps the
  last 50 messages of each chat used in the last 30 days, the last 5 of the others, and whatever is unread, starred or
  pinned. The word index is emptied (chats are still found by name), and saved media goes once it passes 30 MB. The phone
  and other devices are not told and keep everything. *People › Storage* shows what the app takes, and clears it at once.
- **Sound.** Voice messages and the page's other sounds play where the navigation's voice does: a short chime, the music
  lowered, then the sound. Videos play on the media channel, as the page plays them.
- **QuickSettings** shows the notifications as a card over any app and takes spoken replies; its assistant can list,
  read and send messages, and play voice messages. The car's own screen does not show notifications, so without
  QuickSettings, or without its notification access (one adb command, in its README), nothing shows: the chat list
  then says so. *People › New messages* sends a test one; under it are the page's state, how far the car's clock is
  off, and what became of the last messages (notified, on screen, muted, old…), never a word of them.

## Install on the car

1. Copy both APKs to a USB stick: this app, from its [latest release](../../releases/latest), and
   [QuickSettings](https://github.com/carlosrpg/QuickSettings/releases/latest) 0.1.40 or newer (signed with the same key).
2. Install them with a file manager. No adb command is needed for this app.
3. Connect your phone to the car by Bluetooth, open WhatsApp Automotive and follow the screen.

## For assistants and other apps

| To | Send |
|---|---|
| Write to someone | `com.carlosrpg.whatsappauto.action.SEND`, extras `to` (name or number) and `text` |
| Answer whoever wrote last | `com.carlosrpg.whatsappauto.action.REPLY`, extra `text` (and `to` for someone else) |
| Open a conversation | `com.carlosrpg.whatsappauto.action.OPEN_CHAT`, extra `to` |
| The usual links | `https://wa.me/<number>?text=`, `https://api.whatsapp.com/send`, `whatsapp://send`, `smsto:`, shared text |

SEND and REPLY always show the person and the text and wait for a tap on **Send**, since any app can start them. With
no `text` they take it by voice; with a name that fits several people they ask which. `RESULT_OK` means it was sent.

The provider `com.carlosrpg.whatsappauto.assistant` lists contacts, reads and sends messages and places calls without a
screen (`AssistantProvider.kt` lists its methods). Apps signed with the same key use it at once. Any other app:

1. declares `<queries><provider android:authorities="com.carlosrpg.whatsappauto.assistant" /></queries>` and calls it, as in
   `contentResolver.call(Uri.parse("content://com.carlosrpg.whatsappauto.assistant"), "chats", "{}", null)`;
2. gets `{"ok": false, "error": "not_allowed"}` the first time, and can open `MainActivity` with the extra `access`;
3. is let in, or shut out again, by the driver on the **People** page. One yes covers everything, and holds only for the
   app as signed then. A locked account stays locked for it too.

Its `call` starts a voice call in the page, seen or not. `CallService` holds the microphone, pauses the music and shows
the call with an **End call** button. The caller asks its user first, and starts `CallService` just before: Android 11
gives an app off screen no microphone otherwise.

## How it works

`assets/extension/` is a built-in browser extension. `car.css` is the layout. `car.js` runs among WhatsApp's own
scripts and reaches its internal modules (`require("WAWebCollections")`, ...), which are not a public API: an update can
rename them. The app then says so on the chat screen, *People* lists the missing ones, and WhatsApp's own web
notifications are used meanwhile. `Hub.kt` holds the one lock everything passes.

## Contributing and releases

`main` takes changes only through a pull request whose `test` check passes. GitVersion numbers each merge from the last
tag: the next patch, or `+semver: minor` / `+semver: major` in the commit message. CI then
builds the signed APK and publishes the release at once.

## Build

JDK 21 and the Android SDK (`sdk.dir` in `local.properties`). On a PC dependencies come from a private Maven mirror: see `settings.gradle.kts`;
without it only `--offline` builds run, from the Gradle cache.

```bash
./gradlew --offline :app:testDebugUnitTest :app:lintDebug :app:assembleRelease    # the car (arm64), signed
./gradlew --offline :app:assembleDebug -PabiFilters=x86_64                        # the emulator, real site
node --test tools/car.test.mjs                                                    # the page script
```

Without an account, against a stand-in page:

```bash
./gradlew --offline :app:assembleDebug -PabiFilters=x86_64 -PwaUrl=http://localhost:8099/
node tools/fake-whatsapp/serve.mjs
adb reverse tcp:8099 tcp:8099
adb shell am broadcast --user 10 -n com.carlosrpg.whatsappauto/.DebugReceiver --es devices AA:BB:CC:DD:EE:01=Ana
curl -d "fake.receive('ana','oi')" localhost:8099/run
```

`tools/page-eval.mjs` runs an expression in the page of a debug build, after
`adb forward tcp:6080 localabstract:com.carlosrpg.whatsappauto/firefox-debugger-socket`. WhatsApp's own page has its
modules loaded before anyone signs in, so their functions can be read without an account. Signing reads `RELEASE_STORE_FILE`,
`RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`; use QuickSettings' key.
