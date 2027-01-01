---
name: Bug Report
about: Report a bug in Bob 3D for Android
title: "[BUG] "
labels: bug
assignees: ''
---

## Bug Description

A clear and concise description of what the bug is.

## Environment

- **App version:** (e.g., 0.4.0, versionCode 4)
- **APK ABI:** (arm64-v8a / x86_64 / universal)
- **Android version:** (e.g., Android 15, API 35)
- **Device model:** (e.g., Pixel 8, Samsung Galaxy S24, emulator)
- **Chat provider:** (Gemini / OpenAI-compatible / none)

## Steps to Reproduce

1. Go to '...'
2. Tap on '...'
3. Enter '...'
4. Observe error

## Expected Behavior

What you expected to happen.

## Actual Behavior

What actually happened (include error messages, screenshots if applicable).

## Script / Error Text

If applicable, paste the `.pipe` script that triggers the issue, or the full error text from the error banner (tap to jump, long-press to copy).

```
Paste script or error here
```

## Logs

If available, attach relevant logcat output:

```bash
adb logcat -s BobAndroid
```

## Checklist

- [ ] I have tested on the latest release (0.4.0)
- [ ] I have verified the issue is not a known limitation (see README.md)
- [ ] I have included all relevant environment details above
- [ ] I have attached the `.pipe` script if the issue is script-related