# KeyPresser for Android

Touch and macro automation for Android built from `3dworldfreenow/macro-recorder`, preserving the existing KeyPresser engine and web interface.

## Features
- **Sequences & Projects:** Create, rename, copy, delete, and switch between multiple projects and sequences with configurable loops and follow-up actions.
- **Step Types:** Tap (single, double, long press), swipe, key/nav actions, open app, open link, wait, read screen text/numbers, find & tap, count, paste/type (fixed or OCR/read-paired), group (repeat, foreach, multi-account, chance), set variable, if/chance branching, and AI replies (Gemini + ready replies).
- **Variables & Formulas:** Global and project variables with expression support (`Formula`).
- **Floating Overlay:** Draggable status/countdown/pause/stop panel and on-screen point/box pickers while running or editing.
- **Accessibility Service:** `KPService` performs taps, swipes, navigation actions, text reading, character-location targeting, screenshots (Android 11+), and text input.
- **Remote Server Sync:** Signed HMAC-SHA256 heartbeat, remote commands, live screen snapshots, and file sync compatible with the KeyPresser server.

## Notes
- Open Android **Settings → Accessibility → KeyPresser** and enable the service before running sequences.
- Optional: allow **Display over other apps** for floating overlay controls when Accessibility is off.
- Gemini AI replies use a user-provided key entered inside the app's AI step settings.
- Direct external APK sideloading is not used; this project compiles from source into `app/build/outputs/apk/debug/app-debug.apk` for preview installation.
