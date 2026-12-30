# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joyride (Gemini Edition)

A recreation of [fundotinc/joyride](https://github.com/fundotinc/joyride) powered by **Google Gemini Live API** (`BidiGenerateContent` over WebSocket) instead of OpenAI Skydive / ChatGPT.

Same Joyride experience — the 3D foil pouch unwrap, animated **Joy** cursor with a **3D Gemini sparkle star**, floating click pulse & ink annotations, Accessibility safety guardrails, Quick Settings tile, Home screen widget, session timer, and mic mute — now running directly with your own **Google AI Studio Gemini API key**.

## What Changed (OpenAI → Gemini)

| Component | Original Joyride (OpenAI) | Joyride Gemini Edition |
| --- | --- | --- |
| **Auth** | ChatGPT PKCE OAuth (`ChatLogin.kt`, `ChatCredentials.kt`, `SignInService.kt`) | Encrypted Gemini API key via Android Keystore AES-GCM (`GeminiAuth.kt`) |
| **Sign-in 3D Art** | ChatGPT hexagonal knot | Sculpted 3D 4-point Gemini sparkle star (`UnwrapMesh.java`, `UnwrapShaders.java`) |
| **Transport** | OpenAI Skydive WebRTC + QuickJS protocol (`SkydiveSignaling.java`, `SkydivePeer.kt`, `SkydiveCalls.kt`) | OkHttp WebSocket to Gemini Live API (`GeminiLiveSession.kt`, `GeminiProtocol.kt`) |
| **Screen Stream** | H.264 WebRTC with `STIME` SEI | `MediaProjection` + `ImageReader` JPEG frames at ~1 fps + post-action refresh (`GeminiScreenCapture.kt`) |
| **Audio** | WebRTC audio module | `AudioRecord` 16kHz PCM16 (with AEC & NS) + `AudioTrack` 24kHz PCM16 with barge-in flush (`GeminiAudio.kt`) |
| **Models** | ChatGPT Pro Skydive | `gemini-live-1` (default), `gemini-4-live`, `gemini-3.8-live` |
| **Voices** | Fixed | `Aoede` (default), `Puck`, `Charon`, `Kore`, `Fenrir` |
| **Package ID** | `inc.fun.joyride` | `inc.fun.joyride.gemini` (installs side-by-side with original) |

## Device Control Tools Exposed to Gemini

All tool calls are routed through Joyride's existing Accessibility service & overlays (`SkydiveForeground`, `SkydiveGesture`, `SkydiveEditor`, `SkydiveOverlays`, `SkydiveWindows`):

- `tap(x, y, long_press?)` — normalized `0..1000` screen coordinates
- `swipe(from_x, from_y, to_x, to_y)` — smooth swipe/drag
- `scroll(direction, amount?)` — `up`, `down`, `left`, `right` (`small`, `medium`, `large`)
- `type_text(text)` — types into focused editable non-password field
- `press_key(key)` — `back`, `enter`, `backspace`, `delete`, `home`, `recents`, `all_apps`, `tab`, `select_all`
- `show_label(text)` — floating banner notification
- `draw_annotation(points, color?, text?)` — ink stroke or caption pill overlay
- `clear_annotations()` — clears ink overlay
- `stop_session(reason?)` — ends the active session

## How to Use

1. Install the built APK on **Android 13+**.
2. Unwrap the foil pouch to meet Joy.
3. Paste your **Gemini API key** from [Google AI Studio](https://aistudio.google.com/apikey) and tap **Save & Continue**.
4. Tap **Enable app access** and turn on **Joyride Controls** in Android Accessibility settings.
5. Tap **Start** (or use the Quick Settings tile / Home screen widget).
6. Use the **•••** menu to switch **Gemini model**, **Voice**, **Session limit** (10/30/60 min), or **Change API key**.

## Build & Test

```sh
./gradlew testDebugUnitTest assembleDebug
```

Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`.

---

Based on [MIT-licensed Joyride](https://github.com/fundotinc/joyride).
