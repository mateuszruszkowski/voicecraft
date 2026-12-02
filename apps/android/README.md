# VoiceCraft Android

Floating dictation bubble for Android. Records audio, posts it to the Studio
`voicecraft-relay` over Tailscale, and inserts the cleaned transcript into the
focused field via Accessibility.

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

- Relay base URL (default `http://100.110.110.100:8893`)
- Relay bearer token (same as `VOICECRAFT_RELAY_TOKEN` on Studio)
- Trigger: hold or tap
- Codec: Opus/WebM (default, API 29+) or WAV fallback
- Only show bubble when a text field is focused

No Codex / ChatGPT secrets on the device.

## Attribution

Bubble overlay UX adapted from [orev7s/bubble](https://github.com/orev7s/bubble)
(MIT) — see [THIRD_PARTY_BUBBLE_LICENSE](THIRD_PARTY_BUBBLE_LICENSE) and the
repo [THIRD_PARTY.md](../../THIRD_PARTY.md).
