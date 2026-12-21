# GAMEPILOT AI Companion (Android)

This is the first Android bridge prototype for the GAMEPILOT AI parking-puzzle project.

## Current prototype

- Requests Android's system MediaProjection consent and captures one screenshot frame.
- Stores that frame locally in the app cache as `gamepilot-latest-screen.png`.
- Includes an AccessibilityService that can perform one explicit test tap at X/Y screen-pixel coordinates after the user manually enables it in Android Settings.
- Builds a debug APK through the GitHub Actions workflow.

## Build

Open the `android` folder in Android Studio, or run:

```bash
gradle --no-daemon :app:assembleDebug
```

The APK output is `app/build/outputs/apk/debug/app-debug.apk`.

## Device setup

1. Install the debug APK on your own Android device.
2. Open GAMEPILOT AI Companion.
3. Press **Allow screen capture** and approve Android's system dialog. The app captures one frame and saves it locally.
4. Press **Enable touch bridge**, find GAMEPILOT AI Touch Bridge in Accessibility settings, and enable it only if you want to test the manual tap feature.
5. Enter screen pixel coordinates and press **Send one test tap** to test a single tap.

## Safety and limitations

- The app does not silently capture the screen or perform background taps.
- Screen capture is initiated only after the system consent dialog.
- Touch gestures are only dispatched after the user enables the accessibility service and presses the test button in the app.
- The screenshot is not uploaded to a server in this prototype.
- Automatic game recognition, board extraction, AI decision-making from live screenshots, drag/swipe planning, and autonomous gameplay are not implemented yet.
- Android may display a persistent capture notification while screen capture is active.
