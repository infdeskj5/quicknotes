# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

QuickNotes is a minimal Android note-taking app (package `com.infdesk5.quicknotes`), written in Kotlin with plain Android Views (no Compose, no database, no DI). Single module `:app`; AGP 8.5.2, Kotlin 1.9.24, Gradle 8.7, Java 17, minSdk 21 / target+compileSdk 34.

## Core principles (from the owner)

Every UI change must respect these:

1. **Dark theme** everywhere.
2. **Controls at the bottom of the screen.** Toolbar, slot bar and dialogs (`Gravity.BOTTOM`) stay reachable with a thumb in portrait. Don't add controls that require reaching the top. The one deliberate exception is the fixed note-name bar, which is mainly for display.
3. **Fast to use.** Reaching a note or an option should take as few taps as possible. Prefer one-tap actions with sensible defaults (rename afterwards) over confirmation or naming dialogs.

## Commands

```bash
./gradlew assembleDebug        # APK -> app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug         # install on a connected device/emulator
./gradlew lint                 # Android lint
```

On Windows use `gradlew.bat`. There are no tests in the repo (no `src/test` or `src/androidTest`). The only CI is `.github/workflows/android.yml`, a manually triggered (`workflow_dispatch`) job that builds the **bench** APK (`./gradlew assembleBench`: release-like, optimized, not debuggable) and attaches it to a GitHub Release. CI signs it with the permanent key from the repo secrets `QN_KEYSTORE_BASE64`, `QN_KEYSTORE_PASSWORD`, `QN_KEY_ALIAS`, `QN_KEY_PASSWORD`, so each release installs over the previous one. Without those secrets it falls back to a per-run debug key, which forces an uninstall (and loses local notes). The owner keeps the key outside the repo; never commit it.

## Architecture

### MainActivity is the app
`MainActivity.kt` (~2300 lines) holds almost all UI and behavior: the editor, toolbar, notes menu, settings menu, search (in-note and across notes), color pickers, shortcuts, keyboard handling, scroll/selection restore and autosave. Most feature changes land here.

- **Autosave**: a `TextWatcher` debounces saves with `AUTOSAVE_DELAY_MS` (700 ms) through `saveJob` on `lifecycleScope`. The activity also saves in `onPause`/`onStop`. `isProgrammaticTextChange` and `isLoading` guard against treating programmatic `setText` as a user edit. Keep these guards in place when you set editor text.
- **Undo/redo**: `UndoRedoManager` is edit-based, not snapshot-based. The text watcher records each change as (start, removed, inserted, selection before), and edits merge desktop-style: per word, consecutive backspaces, and keyboard rewrites of the word being composed. A paste, a new line, a selection replace or a cursor move starts a new step. `applyUndoRedoChange()` replaces only the changed range, restores the cursor/selection and scrolls it into view. Any programmatic text change must set `isProgrammaticTextChange` (or use `setTextWithoutWatcher` plus `undoRedo.clear()`), or the undo history goes out of sync.
- **Settings menu**: `buildSettingsItems()` returns a list of `SettingsItem`(label, `opensPicker`, action). Add or reorder entries there; nothing depends on positions.
- **Note name bar**: `note_title` is a fixed bar above the scroll view, so it doesn't scroll with the text. It is shown when `NoteManager.showNoteTitle` is on (the default). Tapping it renames the note.
- **Dialogs are bottom sheets**: every `AlertDialog` is shown through `showAsSheet(dialog, keyboard)`. It places the sheet at the bottom before it appears, shows it with no open/close animation, colors its buttons with the app color and caps long lists. A capped list keeps the lines under the title and above the buttons always visible (`pinSheetDividers`). The look (rounded top, colors, row height) comes from `AppTheme.Sheet` in `values/themes.xml`. New dialogs must go through `showAsSheet` too.
- **Design tokens**: colors live in `values/colors.xml` (`background` < `surface` < `sheet` < `surface_variant`, plus `outline`, `divider`, `text_*`, `icon`). The user's app color (`NoteManager.appColor`) is the accent at runtime: current slot, note-name dot, scroll thumb and sheet buttons. Use `readableAccent()` for text in the accent. Toolbar icons are vector drawables in `res/drawable/ic_*.xml`.
- **Notes menu**: its button row has two icons, filter (`showNotesFilterMenu`: a saved sort in `NoteManager.notesSort`, plus a name filter that opening the menu from the toolbar clears) and global search. Android keeps no file creation date, so `NoteManager` records one per note id (set on create, moved on rename, first-seen modification time for notes made elsewhere).
- **In-note search** highlights only a window of matches around the current one (`HIGHLIGHT_WINDOW_HALF`) and moves just the current-match span on next/previous, so notes with thousands of matches stay fast.
- **Launcher shortcuts** open a specific note through the `extra_note_id` intent extra, handled in `onCreate`/`onNewIntent`.

### `helpers/` is currently unused
`helpers/` (`SearchHelper`, `SettingsHelper`, `NoteDialogHelper`, `BottomDialogHelper`, `KeyboardHelper`) is an unfinished extraction of MainActivity logic. The classes only reference each other, and MainActivity has its own copies of the same functionality. Editing them has no effect on the running app unless you also wire them into MainActivity.

### Storage
- `storage/NoteRepository` is a suspend interface with two implementations:
  - `LocalNoteRepository`: files in `context.filesDir/quicknotes/`. This is the **default** mode.
  - `ExternalNoteRepository`: a user-picked folder through the Storage Access Framework (`DocumentFile` tree URI, persisted permission).
- `storage/NoteManager` is the central facade. It owns both repos and routes calls to `activeRepository` based on `storageMode` (`LOCAL`/`EXTERNAL`). It also holds **all SharedPreferences-backed settings** as properties (colors, sizes, toggles, last note/scroll/selection), so a new persisted setting goes here as a `KEY_*` constant plus a property. It also implements:
  - `syncNotes()`: two-way sync between local and external, matched by file name, with last-modified wins.
  - `exportBackup()`/`importBackup()`/`importBackupFromUri()`: zip backups written to `backups/` inside the external folder. Imports always go into the **local** repo.
- Only `.txt` and `.md` files count as notes. A name entered without an extension gets `.txt`.

### Note identity and slot ordering
- `model/Note.id` depends on the backend: the file name without its extension for local notes, the full file name for external ones. Renames change the id, so code that keys on `id` (metadata, `lastNoteId`, shortcuts) needs updating on rename.
- `model/NoteMetadata` is stored as JSON in prefs (`note_metadata`). It records the user's note order, per-note slot color, and `slotCount`. `MainActivity.refreshNotes()` merges the repo listing with the metadata order, appending notes the metadata doesn't know about. `saveNoteOrder()` rewrites the metadata from `allNotes`.
- **Slots** are the first `slotCount()` notes of `allNotes`, where `slotCount()` is `metadata.slotCount` clamped to the number of notes. There is no maximum. The "+" at the end of `ui/NoteSlotBar` (`showAddToNewSlotMenu`) lists the notes outside the slots; the one tapped opens in a new slot through `placeInNewSlot()`. When every note is already in a slot, or there are no notes, it opens the usual name dialog (`createNewNote(inNewSlot = true)`). Assign, unassign and delete adjust the count through `setSlotCount()` and then `saveNoteOrder()`. Notes past the slots are reachable only through the Notes menu. `NoteSlotBar` supports tap to open and drag to reorder through listener callbacks.

### Other custom views
`ObservableScrollView` (scroll callbacks for the editor), `FastScrollController` (draggable fast-scroll thumb), `MaxHeightListView`.
