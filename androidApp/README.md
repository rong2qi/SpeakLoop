# SpeakLoop Android

The module exposes only two intended variants:

- `localQa`: debuggable and allowed to call only loopback HTTP at
  `http://127.0.0.1:8080`. Connect a physical device with
  `adb reverse tcp:8080 tcp:8080` before local end-to-end testing.
- `prodRelease`: non-debuggable and HTTPS-only. Set `speakloop.prodBaseUrl` to the
  future production HTTPS origin.

For a personally signed `prodRelease` APK, provide these environment variables
without committing their values or the keystore:

- `SPEAKLOOP_KEYSTORE_FILE`
- `SPEAKLOOP_KEYSTORE_PASSWORD`
- `SPEAKLOOP_KEY_ALIAS`
- `SPEAKLOOP_KEY_PASSWORD`

The app does not declare a foreground service. Any active audio-capture boundary
is stopped from `MainActivity.onStop`, so microphone work cannot continue after
the Activity leaves the foreground.

Both variants use the same `com.fireprogram.speakloop` application ID. When the
four signing variables are present, both are signed by the personal key. Until
then, `localQa` falls back to Android's debug key for Milestone 1 only;
`prodRelease` remains unsigned and is not a delivery artifact.

## Local pairing

`localQa` is deliberately not open by default. Start the server once, run
`gradle :server:run --args="pairing-window"` in a second terminal, and enter the
printed six-digit code in the future pairing screen within five minutes. The
server never exposes that code over HTTP. Use `pairing-window --replace` only
when intentionally replacing the one paired device.
# Android client

`localQa` is a foreground-only local validation build. It talks to the Ktor server through
`adb reverse tcp:8080 tcp:8080`; it does not contact a commercial speech provider.

1. Start the local server, then run `adb reverse tcp:8080 tcp:8080` with an emulator or USB-debugged device.
2. Install `androidApp/build/outputs/apk/local/qa/androidApp-local-qa.apk` and complete the one-time pairing flow.
3. Grant microphone permission, start a session, record one turn, stop it, and verify the ABSTAINED feedback card.
4. Backgrounding, losing audio focus, or revoking permission immediately releases capture and requires a manual restart.

No emulator/physical-device instrumentation run is claimed by this repository. Provider credentials,
provider privacy approval, and the real provider media spike remain a NO-GO until explicitly enabled.
