# QuickNotes

QuickNotes is a fast, minimal note-taking app for Android.

## Features

- Opens the last opened note on startup and restores its cursor/selection and scroll position.
- Autosaves while typing and saves when the app goes to the background.
- Saves notes as plain `.txt` or `.md` files. No database required.
- Note slot bar along the top for quick switching between notes; drag to reorder, assign slots and per-note slot colors.
- Search within the current note or across all notes.
- Undo / redo.
- Rename, delete, and create home-screen shortcuts to individual notes.
- Customizable app color, search highlight colors, top area height, fast scroller, slot count and slot length.

## Storage

QuickNotes has two storage modes, switchable in **Settings → Storage**:

- **Local** (default): notes are stored in the app's private internal storage. No permissions needed.
- **External**: notes are stored in a folder you choose via Android's Storage Access Framework. No special storage permissions are required; access is granted only to the selected folder.

With an external folder chosen, you can also:

- **Sync notes**: two-way sync between local and external notes, matched by file name; the newer copy wins.
- **Export backup**: writes a zip of all local notes to `backups/` inside the external folder.
- **Import backup**: restores notes from a zip file into local storage.

## Package

```text
com.infdesk5.quicknotes
```

## Build

Requires JDK 17.

Make sure the Gradle wrapper is executable:

```bash
chmod +x gradlew
```

Then build:

```bash
./gradlew assembleDebug
```

The debug APK will be generated under:

```text
app/build/outputs/apk/debug/app-debug.apk
```

Releases are built by the manually triggered **Android Release** GitHub Actions workflow, which attaches the APK to a GitHub Release.

## Notes

Settings, the storage mode, the selected folder URI, note order/slot metadata and the last opened note are stored in app preferences.

If app data is cleared, QuickNotes forgets these settings. Notes in an external folder remain there, but notes in local storage are deleted along with the app data. Export a backup first if you use local storage.
