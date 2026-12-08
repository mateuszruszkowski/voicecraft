# VoiceCraft Android

Floating dictation bubble for Android. Records audio, posts it to the Studio
`voicecraft-relay` over Tailscale, and inserts the cleaned transcript into the
focused field via Accessibility.

## Test dictation on the phone

On the home screen, start the bubble and follow the gesture shown under
**Test dyktowania**. The bubble records through the normal relay path, and the
transcript appears in that section. The home test also works with the
focused-field-only setting enabled.

## Resuming a disconnected tailnet

After dictation, VoiceCraft can ask the installed Tailscale app to connect,
wait for the configured relay, and transcribe the original recording. Sign
in to Tailscale and approve its VPN configuration on the phone first. If
another VPN is active or the relay stays offline, tap the bubble after fixing
the connection to retry. The pending recording stays in memory until you
retry, discard it from the notification, or stop the service.

## Build

```bash
# from apps/android — needs Android SDK + JDK 17
echo "sdk.dir=$ANDROID_HOME" > local.properties   # gitignored
./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

## Permissions

1. Microphone
2. Display over other apps (overlay bubble)
3. Accessibility — VoiceCraft (focus detection + insert)

## Settings

- Tailscale relay device picker by MagicDNS name (auto-discovered from Tailscale VPN routes + PTR or `/v1/tailscale/peers` relay fallback + `/health` probe; default `studio`, optional backup `rogo`)
- Relay port (default `8893`, editable)
- Relay bearer token (optional inside Tailscale — `voicecraft-relay` verifies the client node via `tailscale whois`)
- Trigger: hold or tap
- Codec: WAV (default) or Opus/WebM (API 29+)
- Only show bubble when a text field is focused

No Codex / ChatGPT secrets on the device.

## Attribution

Bubble overlay UX adapted from [orev7s/bubble](https://github.com/orev7s/bubble)
(MIT) — see [THIRD_PARTY_BUBBLE_LICENSE](THIRD_PARTY_BUBBLE_LICENSE) and the
repo [THIRD_PARTY.md](../../THIRD_PARTY.md).
