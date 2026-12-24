# KickCash Word Search Reference Image

## Add your puzzle screenshot here

Upload the original KickCash puzzle screenshot to this same folder and name it:

`kickcash-reference.png`

Expected repository path:

`android/app/src/test/resources/wordsearch/kickcash-reference.png`

## How to upload from an Android phone

1. Open this folder in GitHub:
   `https://github.com/AnkitKSaini/Pilot-ai-agent/tree/ main/android/app/src/test/resources/wordsearch`
2. Tap **Add file** → **Upload files**.
3. Choose the puzzle screenshot from your phone's Gallery or Files app.
4. If GitHub keeps the original filename, rename the file to `kickcash-reference.png` before committing (or upload it with that filename).
5. Scroll down and tap **Commit changes**.

If the folder page does not open yet, open the repository first, then use **Add file** → **Create new file** and enter this exact filename:
`android/app/src/test/resources/wordsearch/kickcash-reference.png`
For an image, prefer **Upload files** rather than Create new file.

## What the reference is for

The screenshot is a test fixture for identifying only these two regions:
- **Target Words Box**: the list of words to find.
- **Puzzle Grid Box**: the rectangular letter grid.

Ignore all other screen content, including level, score, navigation, buttons, advertisements, page text, and decorative UI.

The scanner must not swipe unless both regions are independently identified, the grid is complete and rectangular, every target word is read confidently, and every proposed path is validated against the grid.

## Important

This image is a calibration/test example, not a guarantee that fixed pixel coordinates will work on every device, level, or screen size. The implementation should use relative region detection and must fail safely with **NO SWIPE** whenever either region is uncertain.

After uploading, share the GitHub file link in the chat. The reference image can then be inspected and used to add a proper regression test.
