# GAMEPILOT AI Companion (Android)

Vision-assisted Android companion prototype for Car Park 3D.

## Implemented flow

1. User grants Android MediaProjection screen-capture permission.
2. Companion attempts to open Car Park 3D (package: com.nostel.parking.car).
3. It captures one frame after a short delay and sends it over HTTPS to the GAMEPILOT API.
4. The API uses Gemini Vision to inspect the screenshot and return a cautious normalized swipe proposal.
5. The companion displays the observation. A swipe is sent only after the user taps "Confirm and execute suggested move" and enables the Accessibility service.

## Required server configuration

Set GEMINI_API_KEY in the Render service environment. Optional: set GEMINI_MODEL (defaults to gemini-2.5-flash). The API health response exposes only whether vision is configured, never the key.

Without this key, the Android app can capture a frame but analysis returns VISION_NOT_CONFIGURED.

## Build

Run: gradle --no-daemon :app:assembleDebug

APK output: app/build/outputs/apk/debug/app-debug.apk

## Permissions and limitations

- Screen capture starts only after Android's system consent dialog.
- Screen frames are sent to the GAMEPILOT backend for analysis.
- Touch control requires the user to explicitly enable GAMEPILOT AI Touch Bridge in Android Accessibility settings.
- Every suggested move requires a separate confirmation tap.
- The vision prompt is experimental and may fail to recognize the game or propose an invalid move. Do not use unattended.
- This version analyzes one frame at a time; continuous closed-loop autonomous play is not implemented or guaranteed.
