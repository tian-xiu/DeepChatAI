# DeepChatAI

> A personal Android client for the DeepSeek API — use your own API key, no registration, no third-party relay.
>
> [中文版](README_zh.md)

[![Android](https://img.shields.io/badge/Android-7.0%2B-green.svg)](https://www.android.com)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)
[![Kotlin](https://img.shields.io/badge/Kotlin-1.9.24-blue.svg)](https://kotlinlang.org)

## Screenshots

| Session list | Chat | Settings |
| --- | --- | --- |
| ![Session list](screenshots/1-sessions.png) | ![Chat](screenshots/2-chat.png) | ![Settings](screenshots/3-settings.png) |

> Screenshots are AI-generated UI previews; real-device photos will replace them later.

## Features

- **Multi-session**: chats stored locally in SQLite; sidebar management with pin, search, rename and batch delete
- **Streaming + deep thinking**: thinking process is collapsible, reasoning effort adjustable (low / high / max)
- **Image input**: take a photo or pick an image to send to the model (deepseek-flash vision)
- **Web search**: DeepSeek's official server-side search, answers come with clickable citations
- **Markdown rendering**: headings, bold, italic, strikethrough, inline code, code blocks, lists, quotes, links and images; tables render as real tables (monospace aligned columns, bold header, left / right / centre alignment), and extra-wide tables scroll horizontally
- **Conversation reincarnation**: compress a long conversation into a "stable summary + rolling context of the last 30 turns" with one tap, and keep chatting without losing memory
- **Long-term memory**: automatically extracts profile, preference, project and other facts, brings them into future chats, and lets you view and delete them on the memory page
- **Import official history**: import a history zip exported from the DeepSeek website — imported chats are ordinary conversations you can continue
- **Branching**: branch off from any message to keep multiple lines of thought
- **Transparent costs**: every message shows its token count and estimated cost; balance lookup in Settings

## Privacy

- Your API key is encrypted with the Android Keystore (AES/GCM) and stored on your device only — never uploaded anywhere
- Chats and memory live in local SQLite only; no ads, no analytics
- All requests go directly to `api.deepseek.com`, with no third-party relay

## Install

- Android 7.0 or above
- Download the APK from [Releases](../../releases) and install it, or build it yourself (see below)
- On first launch, enter your own DeepSeek API key in Settings (apply for one at [platform.deepseek.com](https://platform.deepseek.com))

> Note: from v4.0 the package name changed to `com.kristian.deepchatai`, so it is a separate app from the old `com.kristian.deepseekchat` — uninstall the old version before installing.

## Build from source

### Option 1: Gradle (recommended)

```bash
./gradlew assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

Requires Android SDK 34 and JDK 17.

### Option 2: Manual build (when no Gradle environment is available)

This project was developed in a sandbox without Gradle, so a manual build script is kept:

```bash
bash build_manual.sh
# Output: build-manual/app-debug.apk
```

The script compiles directly with `aapt2` / `kotlinc` / `d8`, fetching the AAR dependencies from Google Maven (see the comments in the script). The first build generates a debug signing key `debug.keystore` (already in `.gitignore` — each machine uses its own).

## Settings

| Setting | Description |
| --- | --- |
| API Key | Your DeepSeek key, stored encrypted in the Keystore |
| Model | `deepseek-flash` (default, supports images) / `deepseek-v4-pro`; the latest list can also be fetched from the server |
| Deep thinking | On by default; can be toggled per conversation, reasoning effort low / high / max |
| Web search | Off by default; when on, the model can search the web and cite sources |
| Long-term memory | On by default; master switch + per-conversation switch + character budget |

## Project structure

```
app/src/main/java/com/kristian/deepchatai/
├── MainActivity.kt        Main UI: sessions, streaming chat, branching, reincarnation entry
├── DeepSeekApi.kt         DeepSeek API: streaming, thinking, vision, search, balance, model list
├── Markdown.kt            Lightweight Markdown rendering (including real tables)
├── ChatAdapter.kt         Message list: block rendering, horizontal table scrolling
├── ChatDb.kt              SQLite: sessions, messages, memory
├── HistoryImport.kt       Import DeepSeek official history zip
├── Reincarnate.kt         Conversation reincarnation (compression)
├── MemoryStore.kt         Long-term memory: extraction, dedup, scoring, eviction
├── SettingsActivity.kt    Settings: key, model, prices, memory switches
├── MemoryActivity.kt      Memory management page
└── Crypto.kt              Keystore encryption for the key
tests/jvm/                 JVM tests: stub Android classes run the real Markdown.kt
```

Models and prices follow DeepSeek's official documentation (`api-docs.deepseek.com`); prices are editable inside the app.

## License

MIT License, see [LICENSE](LICENSE).
