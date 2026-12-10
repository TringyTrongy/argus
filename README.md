# Argus

An offline voice assistant for Android. Speech recognition, the language model and the voice all run on the phone. The internet is used only for web searches, and a lamp in the UI lights whenever it is. On the phone the app is called Sago, and that is the name it answers to.

Built for and tested on a OnePlus 15 (Snapdragon 8 Elite Gen 5, 16 GB, Android 16).

## What it does

- **Talk or type.** Push to talk or say "Hey Sago". Interrupt it any time by speaking.
- **Default assistant.** It replaces the system assistant, so a long press opens it over any app, and it can see the screen you're on.
- **Phone control.** Opens apps and settings, searches inside apps, sets timers and alarms, and controls the torch and volume. With its accessibility service on, it taps, scrolls and types for you. Say "command, …" for a run of actions.
- **Only my voice.** Optionally answers only the owner's voice, from a voiceprint trained on five sentences.
- **Depth camera.** With an Intel RealSense D455 on the USB-C port, "what's in front of me?" gives measured distances and a description written for someone who can't see. A live colour and depth view is one tap away.
- **Fresh answers.** It searches the web only when a question needs it: free sources first, then Exa or Brave if you add a key, then DuckDuckGo.

## Stack

Kotlin and Jetpack Compose (Material 3).

| Part | What runs it |
|---|---|
| Language model | Gemma 4 E4B or E2B on LiteRT-LM (GPU) |
| Speech to text | Parakeet Unified EN 0.6B (sherpa-onnx) for final transcripts and the wake word; Moonshine for live text |
| Speech detection | Silero VAD |
| Voice | Android's offline TTS, or Kokoro, Pocket or Supertonic (sherpa-onnx) |
| Voiceprint | WeSpeaker ResNet34 |
| Depth camera | librealsense 2.50, built from source |

## Modules

| Module | Contents |
|---|---|
| `:app` | The app (`dev.sago.app`) |
| `:core` | Model and speech engines |
| `:realsense` | The RealSense camera: native librealsense and a Kotlin wrapper |
| `:bench` | A benchmark app for the models and speech engines |

## Building

You need JDK 21 and the Android SDK, with platform 37, build-tools 37, NDK r28c (28.2.13676358) and CMake 3.31.6. The app targets arm64 phones on Android 13 or later. From PowerShell:

```powershell
.\scripts\fetch-deps.ps1            # once: sherpa-onnx and librealsense, SHA-256 checked
.\gradlew.bat :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

## Models

Model files are not in this repo or in the APK.

- **Language model:** Gemma 4 E2B or E4B as a `.litertlm` file. The first-run setup screen can import it from the phone's storage.
- **Speech models:** fetch them with `fetch-parakeet.ps1` and `fetch-speaker-model.ps1`, then copy everything to the phone with `push-models.ps1`. Pass `-ModelsDir` to each script to say where the models live on your PC.

The app loads models from `/sdcard/Android/data/dev.sago.app/files/models/`. It picks E4B when it is present and the phone has 12 GB of RAM or more, and E2B otherwise.
