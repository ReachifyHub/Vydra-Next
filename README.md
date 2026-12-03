# Vydra

**Vydra** is a free, offline-first mobile non-linear video editor for Android built with Kotlin and Jetpack Compose—purpose-built for YouTube creators, Shorts workflows, and fast automated storytelling.

Almost everything in Vydra runs 100% locally on your device with no credits or paywalls. You can skip sign-in on first launch (**Not now**) and edit, voice, pace, and export freely offline; an account is only needed for optional online word-level caption generation.

---

## Key Features

### Multi-Track Editing & Compositing
- **Multi-track timeline**: Gapless main video track, picture-in-picture overlay lanes, multi-layer audio lanes, and dedicated caption tracks
- **Precision clip editing**: Non-destructive trim, split, reorder, duplicate, freeze frame, speed control (`0.1×`–`10×`), crop, mirror, flip, and audio extraction
- **Keyframes**: Smooth keyframe animation for position, scale, rotation, opacity, and audio volume directly from the editor toolbar
- **Looks, effects & transitions**: Color grading adjustments, filter looks, pixel effects, and animated clip/intro/outro transitions
- **Text, stickers & interactive preview**: Rich text overlays with bundled fonts, vector/emoji stickers, direct preview drag/pinch-to-scale/rotation placement, snap guides, and toggleable **YouTube 16:9 / Shorts 9:16 safe-zone framing guides**

### Offline Creator & YouTube Automation Tools
- **Offline Kokoro AI Voiceover (Sherpa-ONNX)**:
  - Choose between **Fast (`v0.19 INT8`, ~103 MB, 11 voices)** for low-RAM devices and **Studio Pro (`v1.0 FP32`, ~349 MB, 28 voices + English lexicons)**
  - Automatic script normalization and anti-hallucination sentence/clause chunking for long YouTube scripts
  - Voice persona cards with instant inline sample playback, full-script audio preview scrubber, and pace/pitch controls
- **Auto Assemble**: Automatically pair visuals, voiceover narration, background music, beat-synced cuts, and varied Ken Burns motion
- **Auto Audio Ducking**: Automatically lowers background music under voiceovers and spoken clips with configurable attack/release presets (`Subtle`, `Balanced`, `Podcast`)
- **Jump-Cut Silence Remover**: Streaming RMS silence detection trims dead air cleanly while preserving breath padding and keeping captions in sync
- **Retention & Pacing Studio**: One-tap batch Ken Burns motion, batch seamless transitions across main-track cuts, and timed or beat-synced retention punch-in zoom keyframes
- **On-Device Audio Studio**: Microphone voiceover recording, audio denoising, and built-in procedural 48 kHz sound effects (*Whoosh*, *Impact*, *Pop*, *Chime*, and more)

### Online Captions & Updates (Optional)
- **Word-level Online Captions**: Cloud speech transcription with customizable caption position, scale, background box, highlight colors, and animations (*Classic*, *Highlight*, *Pop*, *Word box*, *Fade up*, *Reveal*)
- **In-App Update Checks**: Checks `https://vydra-editor.netlify.app/update.json` for optional and required app updates

### Export & Persistence
- **Hardware-accelerated MP4 export**: Configurable `H.264` + `AAC` rendering in `720p`, `1080p`, or `4K` at `24–60 fps`
- **Full undo/redo history** and self-contained JSON project storage (`project.fcproj`) with local media/proxy management

---

## Tech Stack

- **Language & UI**: Kotlin, Jetpack Compose, Material Design 3
- **Media & DSP**: Android `MediaCodec`, `MediaExtractor`, `MediaMuxer`, `AudioTrack`, `Canvas` compositing, custom pure-Kotlin audio DSP
- **Offline Neural TTS**: [Sherpa-ONNX](https://github.com/k2-fsa/sherpa-onnx) + ONNX Runtime (`Kokoro` v0.19 & v1.0 models downloaded on demand)
- **Platform Targets**: Android 8.0+ (`minSdk = 26`, `targetSdk = 36`, Java 21)

---

## Project Structure

```text
app/src/main/java/boostlyte/vydra/
├── cloud/    # Optional Supabase auth, online caption transcription, and update.json checks
├── core/     # Timeline model, MediaCodec renderer/exporter, Kokoro TTS, audio & pacing automation
├── engine/   # Project/media lifecycle, background jobs, model downloads, undo/redo bridge
└── ui/       # Jetpack Compose screens (Welcome, Home, Editor, Export, Settings, Updates)
```

---

## Building & Testing

```bash
# Build debug APK (automatically fetches the Sherpa-ONNX AAR if not cached)
./gradlew :app:assembleDebug

# Run JVM unit tests
./gradlew :app:testDebugUnitTest
```

---

## Licence

Dual-licensed under [MIT](LICENSE-MIT) OR [Apache-2.0](LICENSE-APACHE). See [NOTICE](NOTICE) and [ATTRIBUTION.md](ATTRIBUTION.md) for third-party, font, icon, and runtime model attributions.
