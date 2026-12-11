package com.infdesk5.quicknotes

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.Spannable
import android.text.TextWatcher
import android.text.style.BackgroundColorSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.Toolbar
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.infdesk5.quicknotes.model.Note
import com.infdesk5.quicknotes.storage.NoteManager
import com.infdesk5.quicknotes.storage.StorageMode
import com.infdesk5.quicknotes.ui.NoteSlotBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    companion object {
        private const val KEY_CURRENT_NOTE_ID = "current_note_id"
        private const val KEY_EDIT_TEXT = "edit_text"
        private const val KEY_LAST_SAVED_TEXT = "last_saved_text"
        private const val AUTOSAVE_DELAY_MS = 700L
        private const val SCROLL_TO_END_TIMEOUT_MS = 1200L
        private const val MAX_TOP_INSET_PERCENT = 90
        private const val SHEET_MAX_LIST_FRACTION = 0.45
        /** Settings, Notes and the new-slot picker stay shorter, as before the redesign. */
        private const val MENU_MAX_LIST_FRACTION = 0.40

        /** Swatches in the color settings, first the default app green. */
        private val COLOR_PALETTE = intArrayOf(
            0xFF1E8E3E.toInt(), 0xFF00BFA5.toInt(), 0xFF00ACC1.toInt(), 0xFF1E88E5.toInt(),
            0xFF3949AB.toInt(), 0xFF7E57C2.toInt(), 0xFFAB47BC.toInt(), 0xFFEC407A.toInt(),
            0xFFE53935.toInt(), 0xFFFF7043.toInt(), 0xFFFB8C00.toInt(), 0xFFFDD835.toInt(),
            0xFFC0CA33.toInt(), 0xFF8D6E63.toInt(), 0xFF78909C.toInt(), 0xFFBDBDBD.toInt()
        )
        private const val PALETTE_COLUMNS = 8
        /** Matches highlighted on each side of the current one during an in-note search. */
        private const val HIGHLIGHT_WINDOW_HALF = 150
        /** Rebuild the highlight window when the current match gets this close to its edge. */
        private const val HIGHLIGHT_WINDOW_MARGIN = 30
        private const val EXTRA_NOTE_ID = "extra_note_id"
    }

    private data class SearchMatch(
        val start: Int,
        val length: Int
    )

    private data class ParsedQuery(
        val raw: String,
        val exactPhrase: Boolean,
        val terms: List<String>
    )

    private data class GlobalSearchResult(
        val note: Note,
        val snippet: String,
        val targetIndex: Int
    )

    private lateinit var noteManager: NoteManager
    private lateinit var rootLayout: View
    private lateinit var editText: EditText
    private lateinit var noteTitle: TextView
    private lateinit var noteScroll: ObservableScrollView
    private lateinit var noteSlotBar: NoteSlotBar
    private lateinit var searchBar: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var fastScroller: View
    private lateinit var btnSave: View
    private lateinit var btnNew: View
    private lateinit var btnSearchNote: View
    private lateinit var btnNotes: View
    private lateinit var btnUndo: View
    private lateinit var btnRedo: View
    private lateinit var btnSettings: View

    private var currentNote: Note? = null
    private var allNotes: List<Note> = emptyList()
    private var saveJob: Job? = null
    private var isLoading = false
    private var isProgrammaticTextChange = false
    private var lastSavedText = ""
    private var isTextSelectionActionMode = false
    private var scrollToEndUntil = 0L
    private var scrollToEndWhenKeyboardVisible = false
    private var restoringLastNote = false
    private var pendingKeyboardOnResume = false
    private var showKeyboardRunnable: Runnable? = null
    private var keyboardRetryRunnable: Runnable? = null

    private var searchMatches = mutableListOf<SearchMatch>()
    private var currentSearchIndex = 0
    private var currentSearchQuery = ""

    // In-note search highlights cover only a window of matches around the current one, so
    // a search with thousands of matches stays fast. Normal spans by match index:
    private val searchSpans = HashMap<Int, BackgroundColorSpan>()
    private var highlightWindow = IntRange.EMPTY
    private var currentMatchSpan: BackgroundColorSpan? = null
    private var currentMatchSpanIndex = -1
    /** The editor's own selection color, restored when the search closes. */
    private val defaultSelectionColor by lazy { editText.highlightColor }
    private var searchCount: TextView? = null

    private var suppressNextOpenNoteKeyboard = false
    private var suppressNextOpenNoteScrollToEnd = false
    private var pendingExternalStorageSwitch = false
    private var pendingSyncAfterFolder = false

    private val undoRedo = UndoRedoManager()

    private val globalLayoutListener = ViewTreeObserver.OnGlobalLayoutListener {
        scrollToEndIfRequested()
        updateFastScroller()
    }

    private val textWatcher = object : TextWatcher {
        private var pendingRemoved = ""
        private var pendingSelectionStart = 0
        private var pendingSelectionEnd = 0

        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
            if (isProgrammaticTextChange || isLoading || s == null) return

            pendingRemoved = s.subSequence(start, start + count).toString()
            pendingSelectionStart = editText.selectionStart
            pendingSelectionEnd = editText.selectionEnd
        }

        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
            if (isProgrammaticTextChange || isLoading || s == null) return

            undoRedo.record(
                start = start,
                removed = pendingRemoved,
                inserted = s.subSequence(start, start + count).toString(),
                selectionStart = pendingSelectionStart,
                selectionEnd = pendingSelectionEnd
            )
        }

        override fun afterTextChanged(s: Editable?) {
            if (!isProgrammaticTextChange && !isLoading) scheduleSave()
        }
    }

    private val importBackupLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult

            lifecycleScope.launch {
                if (noteManager.importBackupFromUri(uri)) {
                    toast(getString(R.string.backup_imported))
                    refreshNotes()
                } else {
                    toast(getString(R.string.backup_failed))
                }
            }
        }

    private val pickFolderLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
            if (uri == null) {
                pendingExternalStorageSwitch = false
                pendingSyncAfterFolder = false
                return@registerForActivityResult
            }
    
            lifecycleScope.launch {
                try {
                    val granted = noteManager.externalRepo.handlePermissionResult(uri)
                    noteManager.setTreeUri(uri)
    
                    if (granted) {
                        pendingSyncAfterFolder = false

                        if (pendingExternalStorageSwitch) {
                            noteManager.storageMode = StorageMode.EXTERNAL
                            refreshNotes()
                            openLastNote()
                            updateToolbarButtons()
                        }

                        // Sync right away, so there is no need to open Settings again for it.
                        syncNotes()
                    } else {
                        toast(getString(R.string.save_failed_choose_folder))
                    }
                } catch (e: Exception) {
                    toast(getString(R.string.save_failed_choose_folder))
                } finally {
                    pendingExternalStorageSwitch = false
                    pendingSyncAfterFolder = false
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        setActionBar(findViewById<Toolbar>(R.id.toolbar))
        actionBar?.setDisplayShowTitleEnabled(false)
        actionBar?.setDisplayShowHomeEnabled(false)

        rootLayout = findViewById(R.id.root_layout)
        noteScroll = findViewById(R.id.note_scroll)
        editText = findViewById(R.id.note_edit)
        noteTitle = findViewById(R.id.note_title)
        noteTitle.setOnClickListener { currentNote?.let { renameNote(it) } }
        noteSlotBar = findViewById(R.id.note_slot_bar)
        searchBar = findViewById(R.id.search_bar)
        searchInput = findViewById(R.id.search_input)
        searchCount = findViewById(R.id.search_count)
        searchCount?.visibility = View.GONE
        fastScroller = findViewById(R.id.fast_scroller)

        btnSave = findViewById(R.id.btn_save)
        btnNew = findViewById(R.id.btn_new)
        btnSearchNote = findViewById(R.id.btn_search_note)
        btnNotes = findViewById(R.id.btn_notes)
        btnUndo = findViewById(R.id.btn_undo)
        btnRedo = findViewById(R.id.btn_redo)
        btnSettings = findViewById(R.id.btn_settings)

        editText.showSoftInputOnFocus = false
        searchInput.showSoftInputOnFocus = false

        noteManager = NoteManager(this, getPreferences(MODE_PRIVATE))

        setupToolbarButtons()
        setupFastScroller()
        setupClickToFocus()
        setupSearchBar()
        setupNoteSlotBar()

        undoRedo.onAvailabilityChanged = { updateToolbarButtons() }
        updateToolbarButtons()

        noteScroll.setSmoothScrollingEnabled(false)

        applyTopInset()
        applyAppColor()
        applyScrollerSize()
        applyScrollerVisibility()

        noteScroll.onScrollChangedListener = { _, _ -> updateFastScroller() }

        rootLayout.viewTreeObserver.addOnGlobalLayoutListener(globalLayoutListener)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            if (insets.isVisible(WindowInsetsCompat.Type.ime())) {
                if (scrollToEndWhenKeyboardVisible) {
                    noteScroll.post { scrollToEnd() }
                    scrollToEndWhenKeyboardVisible = false
                }

                if (
                    currentNote != null &&
                    searchBar.visibility != View.VISIBLE &&
                    !isTextSelectionActionMode
                ) {
                    bringCursorIntoView()
                }
            }

            ViewCompat.onApplyWindowInsets(view, insets)
        }

        editText.addTextChangedListener(textWatcher)

        val shortcutNoteId = intent.getStringExtra(EXTRA_NOTE_ID)

        if (savedInstanceState != null) {
            val noteId = savedInstanceState.getString(KEY_CURRENT_NOTE_ID)
            val text = savedInstanceState.getString(KEY_EDIT_TEXT) ?: ""
            lastSavedText = savedInstanceState.getString(KEY_LAST_SAVED_TEXT) ?: text

            setTextWithoutWatcher(text)
            undoRedo.clear()

            lifecycleScope.launch {
                refreshNotes()

                if (noteId != null) {
                    restoringLastNote = noteManager.lastNoteId == noteId
                    openNoteById(noteId)
                } else {
                    restoringLastNote = true
                    openLastNote()
                }
            }
        } else {
            lifecycleScope.launch {
                refreshNotes()

                if (shortcutNoteId != null) {
                    openNoteById(shortcutNoteId)
                } else {
                    restoringLastNote = true
                    openLastNote()
                }
            }
        }
    }

    override fun onDestroy() {
        rootLayout.viewTreeObserver.removeOnGlobalLayoutListener(globalLayoutListener)
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_NOTE_ID, currentNote?.id)
        outState.putString(KEY_EDIT_TEXT, editText.text.toString())
        outState.putString(KEY_LAST_SAVED_TEXT, lastSavedText)
    }

    override fun onPause() {
        pendingKeyboardOnResume = false
        cancelKeyboardRetries()
        saveLastUiState()
        saveJob?.cancel()
        saveCurrentNoteBlocking()
        super.onPause()
    }

    override fun onStop() {
        saveCurrentNoteBlocking()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()

        if (
            currentNote != null &&
            searchBar.visibility != View.VISIBLE &&
            noteManager.showKeyboardOnOpenNote
        ) {
            if (hasWindowFocus()) {
                rootLayout.post { showKeyboardReliably() }
            } else {
                pendingKeyboardOnResume = true
            }
        } else {
            pendingKeyboardOnResume = false
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)

        if (hasFocus && pendingKeyboardOnResume) {
            pendingKeyboardOnResume = false

            if (
                currentNote != null &&
                searchBar.visibility != View.VISIBLE &&
                noteManager.showKeyboardOnOpenNote
            ) {
                rootLayout.post { showKeyboardReliably() }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)

        rootLayout.post {
            applyTopInset()
            applyScrollerSize()
            applyScrollerVisibility()
            updateFastScroller()
            updateSlotBar()
            updateToolbarButtons()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        intent.getStringExtra(EXTRA_NOTE_ID)?.let { id ->
            lifecycleScope.launch { openNoteById(id) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (searchBar.visibility == View.VISIBLE) {
            hideSearch()
        } else {
            finish()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            scrollToEndUntil = 0L
            scrollToEndWhenKeyboardVisible = false
            cancelKeyboardRetries()
        }
        return super.dispatchTouchEvent(ev)
    }

    // ===== TEXT SELECTION / ACTION MODE =====

    override fun onActionModeStarted(mode: ActionMode?) {
        super.onActionModeStarted(mode)
        isTextSelectionActionMode = true

        showKeyboardRunnable?.let {
            editText.removeCallbacks(it)
            showKeyboardRunnable = null
        }

        cancelKeyboardRetries()

        if (noteManager.keyboardOnSelect) {
            showKeyboard()
        } else {
            hideKeyboard()
        }
    }

    override fun onActionModeFinished(mode: ActionMode?) {
        super.onActionModeFinished(mode)
        isTextSelectionActionMode = false
    }

    // ===== CUSTOM TOOLBAR =====

    private fun setupToolbarButtons() {
        btnSave.setOnClickListener {
            lifecycleScope.launch {
                saveCurrentNoteNow()
                toast(getString(R.string.saved))
            }
        }

        btnNew.setOnClickListener {
            createNewNote()
        }

        btnSearchNote.setOnClickListener {
            showInNoteSearch()
        }

        btnNotes.setOnClickListener {
            showNotesMenu()
        }

        btnUndo.setOnClickListener {
            undo()
        }

        btnRedo.setOnClickListener {
            redo()
        }

        btnSettings.setOnClickListener {
            showSettingsMenu()
        }
    }

    private fun updateToolbarButtons() {
        btnUndo.isEnabled = undoRedo.canUndo
        btnRedo.isEnabled = undoRedo.canRedo
        btnUndo.alpha = if (undoRedo.canUndo) 1f else 0.35f
        btnRedo.alpha = if (undoRedo.canRedo) 1f else 0.35f
    }

    // ===== SETTINGS BOTTOM MENU =====

    private class SettingsItem(
        val label: () -> String,
        /** Opens a system picker: close Settings first so dialogs do not stack behind it. */
        val opensPicker: Boolean = false,
        val action: () -> Unit
    )

    private fun toggleLabel(label: String, enabled: Boolean): String =
        "$label: " + getString(if (enabled) R.string.enabled else R.string.disabled)

    private fun buildSettingsItems(): List<SettingsItem> = listOf(
        SettingsItem({ toggleLabel(getString(R.string.show_note_title), noteManager.showNoteTitle) }) {
            noteManager.showNoteTitle = !noteManager.showNoteTitle
            updateNoteTitle()
        },
        SettingsItem({ getString(R.string.top_height) }) { showTopHeightDialog() },
        SettingsItem({ getString(R.string.scroller_size) }) { showScrollerSizeDialog() },
        SettingsItem({ toggleLabel(getString(R.string.show_scroller), noteManager.showScroller) }) {
            noteManager.showScroller = !noteManager.showScroller
            applyScrollerVisibility()
        },
        SettingsItem({ toggleLabel(getString(R.string.close_settings_on_select), noteManager.closeSettingsOnSelect) }) {
            noteManager.closeSettingsOnSelect = !noteManager.closeSettingsOnSelect
            toast(toggleLabel(getString(R.string.close_settings_on_select), noteManager.closeSettingsOnSelect))
        },
        SettingsItem({ getString(R.string.slot_length) }) { showSlotLengthDialog() },
        SettingsItem({ getString(R.string.app_color) }) { showColorPicker() },
        SettingsItem({ getString(R.string.search_highlight_color) }) { showSearchColorPicker(false) },
        SettingsItem({ getString(R.string.current_search_color) }) { showSearchColorPicker(true) },
        SettingsItem({ toggleLabel(getString(R.string.keyboard_on_select), noteManager.keyboardOnSelect) }) {
            noteManager.keyboardOnSelect = !noteManager.keyboardOnSelect
            toast(toggleLabel(getString(R.string.keyboard_on_select), noteManager.keyboardOnSelect))
        },
        SettingsItem({ toggleLabel(getString(R.string.show_keyboard_on_open), noteManager.showKeyboardOnOpenNote) }) {
            noteManager.showKeyboardOnOpenNote = !noteManager.showKeyboardOnOpenNote
            toast(toggleLabel(getString(R.string.show_keyboard_on_open), noteManager.showKeyboardOnOpenNote))
        },
        SettingsItem({
            getString(
                R.string.storage_mode,
                if (noteManager.storageMode == StorageMode.LOCAL) {
                    getString(R.string.storage_local)
                } else {
                    getString(R.string.storage_external)
                }
            )
        }) { toggleStorageMode() },
        SettingsItem({ getString(R.string.sync_notes) }, opensPicker = true) { syncNotes() },
        SettingsItem({ getString(R.string.import_backup) }, opensPicker = true) {
            importBackupLauncher.launch(arrayOf("application/zip"))
        },
        SettingsItem({ getString(R.string.export_backup) }) { exportBackup() },
        SettingsItem({ getString(R.string.choose_folder) }, opensPicker = true) {
            pickFolderLauncher.launch(null)
        }
    )

    private fun showSettingsMenu() {
        hideKeyboard()

        val items = buildSettingsItems()
        fun labels(): Array<String> = items.map { it.label() }.toTypedArray()

        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.settings))
            .setItems(labels()) { _, _ ->
                // Intentionally empty.
                // We replace the ListView click listener below so we can control
                // whether the Settings popup closes or stays open.
            }
            .setNegativeButton(getString(R.string.cancel), null)

        val dialog = builder.create()
        showAsSheet(dialog, maxListFraction = MENU_MAX_LIST_FRACTION)

        val listView = dialog.listView

        listView?.setOnItemClickListener { _, _, position, _ ->
            val item = items.getOrNull(position) ?: return@setOnItemClickListener

            if (item.opensPicker) {
                dialog.dismiss()
            }

            item.action()

            if (!item.opensPicker) {
                if (noteManager.closeSettingsOnSelect) {
                    dialog.dismiss()
                } else {
                    // Refresh labels so toggles and the storage mode show their new state.
                    listView.post {
                        try {
                            @Suppress("UNCHECKED_CAST")
                            val adapter = listView.adapter as? android.widget.ArrayAdapter<String>

                            if (adapter != null) {
                                adapter.clear()
                                adapter.addAll(*labels())
                                adapter.notifyDataSetChanged()
                            }
                        } catch (_: Exception) {
                            // If the internal AlertDialog adapter cannot be modified
                            // on some device/version, ignore it safely.
                        }
                    }
                }
            }
        }

    }

    // ===== BOTTOM DIALOG HELPER =====

    /**
     * Shows [dialog] as a bottom sheet: full width, attached to the bottom edge and placed
     * there before it appears, without any open/close animation (see AppTheme.Sheet).
     * Long lists are capped so the sheet stays within thumb reach.
     *
     * @param keyboard true for sheets with a text field, so the keyboard may open.
     * @param maxListFraction the tallest a list may be, as a fraction of the screen height.
     */
    private fun showAsSheet(
        dialog: AlertDialog,
        keyboard: Boolean = false,
        maxListFraction: Double = SHEET_MAX_LIST_FRACTION
    ) {
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setWindowAnimations(R.style.SheetNoAnimation)

            if (!keyboard) {
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            }
        }

        // Cap long lists before showing. Capping after the first frame made the sheet appear
        // tall and then shrink, which looked like it was sliding down. create() builds the
        // dialog's layout first; until then the list has no layout params to cap.
        dialog.create()
        dialog.listView?.let { listView ->
            listView.divider = null
            listView.isVerticalScrollBarEnabled = false

            val maxHeight = (resources.displayMetrics.heightPixels * maxListFraction).toInt()
            if (measureListHeight(listView, maxHeight) > maxHeight) {
                listView.layoutParams = listView.layoutParams?.apply { height = maxHeight }
                pinSheetDividers(dialog, listView)
            }
        }

        dialog.show()

        // Some versions reset the size while showing; keep it full width.
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        // Buttons follow the app color.
        listOf(
            AlertDialog.BUTTON_POSITIVE,
            AlertDialog.BUTTON_NEGATIVE,
            AlertDialog.BUTTON_NEUTRAL
        ).forEach { which ->
            dialog.getButton(which)?.setTextColor(
                if (which == AlertDialog.BUTTON_NEGATIVE) {
                    ContextCompat.getColor(this, R.color.text_secondary)
                } else {
                    readableAccent()
                }
            )
        }
    }

    /**
     * Keeps the lines between a scrolling list and the sheet's title and buttons always
     * visible. Android's own lines hide when the list reaches its top or bottom, so they are
     * turned off and the same lines are drawn on the list's edges instead.
     */
    private fun pinSheetDividers(dialog: AlertDialog, listView: android.widget.ListView) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return

        fun frameworkView(name: String): View? {
            val id = resources.getIdentifier(name, "id", "android")
            return if (id != 0) dialog.findViewById(id) else null
        }

        val hasTitle = frameworkView("topPanel")?.visibility == View.VISIBLE
        val hasButtons = frameworkView("buttonPanel")?.visibility == View.VISIBLE
        if (!hasTitle && !hasButtons) return

        // Turn off Android's lines, both kinds it may use, and the overscroll glow/stretch,
        // which drew over the lines at the list's ends.
        listView.scrollIndicators = 0
        listView.overScrollMode = View.OVER_SCROLL_NEVER
        frameworkView("scrollIndicatorUp")?.alpha = 0f
        frameworkView("scrollIndicatorDown")?.alpha = 0f

        listView.foreground = EdgeLinesDrawable(
            color = ContextCompat.getColor(this, R.color.sheet_divider),
            thickness = dp(1),
            top = hasTitle,
            bottom = hasButtons
        )
    }

    /** Draws a line along the top and/or bottom edge of its bounds. */
    private class EdgeLinesDrawable(
        color: Int,
        private val thickness: Int,
        private val top: Boolean,
        private val bottom: Boolean
    ) : android.graphics.drawable.Drawable() {
        private val paint = Paint().apply { this.color = color }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (top) {
                canvas.drawRect(
                    b.left.toFloat(), b.top.toFloat(),
                    b.right.toFloat(), (b.top + thickness).toFloat(), paint
                )
            }
            if (bottom) {
                canvas.drawRect(
                    b.left.toFloat(), (b.bottom - thickness).toFloat(),
                    b.right.toFloat(), b.bottom.toFloat(), paint
                )
            }
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    /** Height of the list's rows at full sheet width, stopping once it passes [limit]. */
    private fun measureListHeight(listView: android.widget.ListView, limit: Int): Int {
        val adapter = listView.adapter ?: return 0
        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            resources.displayMetrics.widthPixels,
            View.MeasureSpec.AT_MOST
        )
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

        var total = 0
        for (position in 0 until adapter.count) {
            val row = adapter.getView(position, null, listView)
            if (row.layoutParams == null) {
                row.layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            row.measure(widthSpec, heightSpec)
            total += row.measuredHeight
            if (total > limit) break
        }

        return total
    }

    /** The app color, lightened when it is too dark to read on the dark sheets. */
    private fun readableAccent(): Int = readableOnSheet(noteManager.appColor)

    /** [base] made opaque, and lightened when it is too dark to read on the dark sheets. */
    private fun readableOnSheet(base: Int): Int {
        val color = androidx.core.graphics.ColorUtils.setAlphaComponent(base, 0xFF)
        return if (androidx.core.graphics.ColorUtils.calculateLuminance(color) < 0.12) {
            androidx.core.graphics.ColorUtils.blendARGB(color, Color.WHITE, 0.45f)
        } else {
            color
        }
    }

    private fun showBottomDialog(
        title: String,
        view: View,
        positiveText: String? = null,
        onPositive: (() -> Unit)? = null
    ): AlertDialog {
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(view)
            .setNegativeButton(getString(R.string.cancel), null)

        if (positiveText != null && onPositive != null) {
            builder.setPositiveButton(positiveText) { _, _ ->
                onPositive()
            }
        }

        val dialog = builder.create()
        showAsSheet(dialog, keyboard = true)
        return dialog
    }

    private fun showBottomDialogSimple(
        title: String,
        items: Array<String>,
        onItemClick: (Int) -> Unit
    ) {
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(items) { _, which ->
                onItemClick(which)
            }
            .setNegativeButton(getString(R.string.cancel), null)

        val dialog = builder.create()
        showAsSheet(dialog)

    }

    // ===== NOTE MANAGEMENT =====

    private suspend fun refreshNotes() {
        val rawNotes = noteManager.listNotes()
        noteManager.rememberCreatedTimes(rawNotes)
        val metaEntries = noteManager.metadata.notes

        val orderedNotes = mutableListOf<Note>()

        for (meta in metaEntries) {
            val note = rawNotes.find { it.id == meta.id }
            if (note != null) {
                note.slotColor = meta.slotColor
                orderedNotes.add(note)
            }
        }

        for (note in rawNotes) {
            if (metaEntries.none { it.id == note.id }) {
                orderedNotes.add(note)
            }
        }

        allNotes = orderedNotes

        // Without a saved order the list follows modification time, which would make
        // slots jump around while editing: save the current order once.
        if (metaEntries.isEmpty() && orderedNotes.isNotEmpty()) {
            saveNoteOrder()
        }

        updateSlotBar()
    }

    /** Number of notes shown in the slot bar: the first N notes of [allNotes]. */
    private fun slotCount(): Int = noteManager.metadata.slotCount.coerceIn(0, allNotes.size)

    private fun setSlotCount(count: Int) {
        noteManager.metadata = noteManager.metadata.copy(slotCount = count.coerceAtLeast(0))
    }

    private fun updateSlotBar() {
        noteSlotBar.setNotes(
            allNotes,
            slotCount(),
            noteManager.appColor,
            currentNote?.id,
            noteManager.slotMaxChars
        )

        val x = noteManager.slotScrollX
        noteSlotBar.post {
            noteSlotBar.scrollTo(x, 0)
        }
    }

    private fun setupNoteSlotBar() {
        noteSlotBar.onScrollChangedListener = { x ->
            noteManager.slotScrollX = x
        }

        noteSlotBar.setOnSlotClickListener { note ->
            lifecycleScope.launch { openNote(note) }
        }

        noteSlotBar.setOnAddSlotListener {
            showAddToNewSlotMenu()
        }

        noteSlotBar.setOnSlotReorderListener { from, to ->
            lifecycleScope.launch {
                val mutableNotes = allNotes.toMutableList()

                if (from >= 0 && from < mutableNotes.size && from != to) {
                    val item = mutableNotes.removeAt(from)

                    if (to >= 0 && to < mutableNotes.size) {
                        mutableNotes.add(to, item)
                    } else {
                        mutableNotes.add(item)
                    }

                    allNotes = mutableNotes
                    updateSlotBar()
                    saveNoteOrder()
                }
            }
        }
    }

    private fun saveNoteOrder() {
        noteManager.metadata.notes.clear()

        allNotes.forEachIndexed { i, n ->
            noteManager.metadata.notes.add(
                com.infdesk5.quicknotes.model.NoteMetaEntry(
                    n.id,
                    n.name,
                    i,
                    n.slotColor
                )
            )
        }

        noteManager.saveMetadata()
    }

    private suspend fun openNote(note: Note) {
        saveCurrentNoteNow()

        val text = withContext(Dispatchers.IO) { noteManager.readNote(note) }
        if (text == null) {
            toast(getString(R.string.could_not_open_note))
            return
        }

        val suppressKeyboard = suppressNextOpenNoteKeyboard
        val suppressScrollToEnd = suppressNextOpenNoteScrollToEnd

        suppressNextOpenNoteKeyboard = false
        suppressNextOpenNoteScrollToEnd = false

        val isRestore = restoringLastNote && noteManager.lastNoteId == note.id

        currentNote = note
        noteManager.lastNoteId = note.id

        editText.visibility = View.INVISIBLE
        setTextWithoutWatcher(text)
        undoRedo.clear()
        lastSavedText = text

        editText.post {
            if (suppressScrollToEnd) {
                editText.visibility = View.VISIBLE
                noteScroll.scrollTo(0, 0)
            } else if (isRestore && !noteManager.showKeyboardOnOpenNote) {
                scrollToEndUntil = 0L
                scrollToEndWhenKeyboardVisible = false

                val savedStart = noteManager.lastSelectionStart.coerceIn(0, text.length)
                val savedEnd = noteManager.lastSelectionEnd.coerceIn(0, text.length)
                val start = minOf(savedStart, savedEnd)
                val end = maxOf(savedStart, savedEnd)

                try {
                    editText.setSelection(start, end)
                } catch (_: Exception) {
                }

                val restoreScroll = {
                    noteScroll.scrollTo(
                        0,
                        noteManager.lastScrollY.coerceIn(0, noteScroll.getMaxScroll())
                    )
                }

                noteScroll.post(restoreScroll)
                noteScroll.postDelayed(restoreScroll, 150)

                editText.visibility = View.VISIBLE
            } else {
                try {
                    editText.setSelection(text.length)
                } catch (_: Exception) {
                }

                noteScroll.scrollTo(0, noteScroll.getMaxScroll())
                editText.visibility = View.VISIBLE

                requestScrollToEnd()

                if (!suppressKeyboard) {
                    requestNoteKeyboard()
                }
            }
        }

        restoringLastNote = false
        updateNoteTitle()
        updateSlotBar()
    }

    private suspend fun openNoteById(noteId: String) {
        val note = allNotes.find { it.id == noteId }

        if (note != null) {
            openNote(note)
        } else {
            refreshNotes()
            allNotes.find { it.id == noteId }?.let {
                openNote(it)
            } ?: openLastNote()
        }
    }

    private suspend fun openLastNote() {
        if (allNotes.isEmpty()) refreshNotes()

        val note = noteManager.lastNoteId?.let { id ->
            allNotes.find { it.id == id }
        } ?: allNotes.firstOrNull()

        if (note != null) {
            openNote(note)
        } else {
            createNewNote()
        }
    }

    private fun createNewNote(inNewSlot: Boolean = false) {
        val input = EditText(this)
        val defaultName = NoteUtils.newNoteName()
        input.setText(defaultName)

        val dotIndex = defaultName.lastIndexOf('.')
        if (dotIndex > 0) {
            input.setSelection(0, dotIndex)
        } else {
            input.selectAll()
        }

        showBottomDialog(
            getString(R.string.new_note),
            wrapInPadding(input),
            getString(R.string.create)
        ) {
            val name = input.text.toString().trim()
            if (name.isEmpty()) {
                toast(getString(R.string.name_cannot_be_empty))
                return@showBottomDialog
            }

            val fullName = if (name.contains('.')) name else "$name.txt"

            lifecycleScope.launch {
                saveCurrentNoteNow()

                val note = noteManager.createNote(fullName)
                if (note == null) {
                    toast(getString(R.string.could_not_create_note))
                    return@launch
                }

                startEditingNewNote(note)
                refreshNotes()

                // refreshNotes() lists new objects; keep currentNote pointing at the listed one.
                allNotes.find { it.id == note.id }?.let { currentNote = it }

                if (inNewSlot) placeInNewSlot(note.id)
            }
        }

        input.postDelayed({
            input.requestFocus()
            input.selectAll()
            showKeyboardFor(input)
        }, 300)
    }

    private fun startEditingNewNote(note: Note) {
        currentNote = note
        noteManager.lastNoteId = note.id

        setTextWithoutWatcher("")
        undoRedo.clear()
        lastSavedText = ""

        updateNoteTitle()
        setCursorEndAndShowKeyboard()
    }

    /**
     * The "+" after the last slot: lists the notes that are not in a slot; the one tapped
     * goes into a new slot at the end and opens. With no such note, it asks for a name and
     * creates a new note in the new slot instead.
     */
    private fun showAddToNewSlotMenu() {
        hideKeyboard()

        lifecycleScope.launch {
            saveCurrentNoteNow()
            refreshNotes()

            val candidates = allNotes.drop(slotCount())
            if (candidates.isEmpty()) {
                createNewNote(inNewSlot = true)
                return@launch
            }

            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(getString(R.string.add_to_new_slot))
                .setItems(candidates.map { it.displayName }.toTypedArray()) { _, which ->
                    lifecycleScope.launch {
                        val note = candidates[which]
                        openNote(note)
                        placeInNewSlot(note.id)
                    }
                }
                .setNeutralButton(getString(R.string.new_note)) { _, _ ->
                    createNewNote(inNewSlot = true)
                }
                .setNegativeButton(getString(R.string.cancel), null)
                .create()

            showAsSheet(dialog, maxListFraction = MENU_MAX_LIST_FRACTION)
        }
    }

    /** Puts the note with [noteId] into a new slot after the last one, if it is not in a slot yet. */
    private fun placeInNewSlot(noteId: String) {
        val slots = slotCount()
        val index = allNotes.indexOfFirst { it.id == noteId }

        if (index >= slots) {
            moveNote(index, slots)
            setSlotCount(slots + 1)
            saveNoteOrder()
        }

        updateSlotBar()
        noteSlotBar.scrollToEnd()
    }

    /** Moves the note at [from] to [to] in [allNotes] and saves the order. */
    private fun moveNote(from: Int, to: Int) {
        val notes = allNotes.toMutableList()
        if (from !in notes.indices) return

        val note = notes.removeAt(from)
        notes.add(to.coerceIn(0, notes.size), note)

        allNotes = notes
    }

    private fun wrapInPadding(view: View): View {
        return LinearLayout(this).apply {
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(
                view,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    /** Orders the Notes menu can use. The choice is saved; the first is the default. */
    private enum class NotesSort(val labelRes: Int) {
        MODIFIED_NEWEST(R.string.sort_modified_newest),
        MODIFIED_OLDEST(R.string.sort_modified_oldest),
        CREATED_NEWEST(R.string.sort_created_newest),
        CREATED_OLDEST(R.string.sort_created_oldest),
        NAME_AZ(R.string.sort_name_az),
        NAME_ZA(R.string.sort_name_za),
        SLOT_ORDER(R.string.sort_slot_order)
    }

    /** Text the Notes menu keeps note names to. Opening the menu from the toolbar clears it. */
    private var notesNameFilter = ""

    private fun currentNotesSort(): NotesSort =
        NotesSort.values().firstOrNull { it.name == noteManager.notesSort } ?: NotesSort.MODIFIED_NEWEST

    private fun sortForNotesMenu(notes: List<Note>): List<Note> {
        val byName = compareBy(String.CASE_INSENSITIVE_ORDER) { note: Note -> note.displayName }

        return when (currentNotesSort()) {
            NotesSort.MODIFIED_NEWEST -> notes.sortedByDescending { it.lastModified }
            NotesSort.MODIFIED_OLDEST -> notes.sortedBy { it.lastModified }
            NotesSort.CREATED_NEWEST, NotesSort.CREATED_OLDEST -> {
                val created = noteManager.createdTimes()
                val sorted = notes.sortedBy { created[it.id] ?: it.lastModified }
                if (currentNotesSort() == NotesSort.CREATED_NEWEST) sorted.reversed() else sorted
            }
            NotesSort.NAME_AZ -> notes.sortedWith(byName)
            NotesSort.NAME_ZA -> notes.sortedWith(byName.reversed())
            NotesSort.SLOT_ORDER -> {
                val order = allNotes.withIndex().associate { (i, note) -> note.id to i }
                notes.sortedBy { order[it.id] ?: Int.MAX_VALUE }
            }
        }
    }

    /** @param fromToolbar true when the user opens the menu, which clears the name filter. */
    private fun showNotesMenu(fromToolbar: Boolean = true) {
        if (fromToolbar) notesNameFilter = ""
        hideKeyboard()

        lifecycleScope.launch {
            saveCurrentNoteNow()

            val allListed = noteManager.listNotes()
            if (allListed.isEmpty()) {
                toast(getString(R.string.no_notes_found))
                return@launch
            }
            noteManager.rememberCreatedTimes(allListed)

            val filter = notesNameFilter
            val notes = sortForNotesMenu(allListed).filter {
                filter.isEmpty() || it.displayName.contains(filter, ignoreCase = true)
            }
            val names = notes.map { it.displayName }.toTypedArray()

            val builder = AlertDialog.Builder(this@MainActivity)
                .setTitle(
                    if (filter.isEmpty()) getString(R.string.notes)
                    else getString(R.string.notes_named, filter, notes.size)
                )
                .setNegativeButton(getString(R.string.cancel), null)

            if (notes.isEmpty()) {
                builder.setMessage(getString(R.string.no_matching_notes))
            } else {
                builder.setItems(names) { _, which ->
                    lifecycleScope.launch { openNote(notes[which]) }
                }
            }

            val dialog = builder.create()
            showAsSheet(dialog, maxListFraction = MENU_MAX_LIST_FRACTION)

            // Filter and global search as icons at the left of the button row.
            val filterActive = filter.isNotEmpty() || currentNotesSort() != NotesSort.MODIFIED_NEWEST
            addSheetIconButtons(
                dialog,
                listOf(
                    SheetIcon(R.drawable.ic_filter, R.string.filter_notes, filterActive) {
                        dialog.dismiss()
                        showNotesFilterMenu()
                    },
                    SheetIcon(R.drawable.ic_search, R.string.search_all_notes, false) {
                        dialog.dismiss()
                        showCrossNoteSearch()
                    }
                )
            )

            // Long press to open note options.
            dialog.listView?.setOnItemLongClickListener { _, _, position, _ ->
                dialog.dismiss()
                showNoteOptionsDialog(notes[position])
                true
            }
        }
    }

    private class SheetIcon(
        val icon: Int,
        val description: Int,
        val active: Boolean,
        val onClick: () -> Unit
    )

    /**
     * Puts [icons] at the start of a shown sheet's button row, where the neutral button
     * would be. Active icons take the app color.
     */
    private fun addSheetIconButtons(dialog: AlertDialog, icons: List<SheetIcon>) {
        val anchor = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            ?: dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            ?: return
        val row = anchor.parent as? ViewGroup ?: return
        var position = row.indexOfChild(anchor)

        val ripple = TypedValue().also {
            dialog.context.theme.resolveAttribute(
                android.R.attr.selectableItemBackgroundBorderless, it, true
            )
        }.resourceId

        for (icon in icons) {
            val button = ImageButton(dialog.context).apply {
                setImageResource(icon.icon)
                imageTintList = android.content.res.ColorStateList.valueOf(
                    if (icon.active) readableAccent()
                    else ContextCompat.getColor(this@MainActivity, R.color.icon)
                )
                if (ripple != 0) setBackgroundResource(ripple) else background = null
                contentDescription = getString(icon.description)
                layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply {
                    gravity = Gravity.CENTER_VERTICAL
                }
                setOnClickListener { icon.onClick() }
            }
            row.addView(button, position++)
        }
    }

    /** Sort choices for the Notes menu, plus a name filter. Each choice returns to the menu. */
    private fun showNotesFilterMenu() {
        val sorts = NotesSort.values()
        val labels = sorts.map { getString(it.labelRes) }.toTypedArray()

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.filter_notes))
            .setSingleChoiceItems(labels, sorts.indexOf(currentNotesSort())) { dialog, which ->
                noteManager.notesSort = sorts[which].name
                dialog.dismiss()
                showNotesMenu(fromToolbar = false)
            }
            .setNeutralButton(getString(R.string.by_name)) { _, _ -> showNotesNameFilter() }
            .setNegativeButton(getString(R.string.back)) { _, _ -> showNotesMenu(fromToolbar = false) }
            .create()

        showAsSheet(dialog)
    }

    /** Asks for text the note names must contain; an empty field shows every note again. */
    private fun showNotesNameFilter() {
        val input = EditText(this)
        input.hint = getString(R.string.name_contains)
        input.setSingleLine()
        input.setText(notesNameFilter)
        input.setSelection(input.text.length)

        showBottomDialog(
            getString(R.string.by_name),
            wrapInPadding(input),
            getString(R.string.ok)
        ) {
            notesNameFilter = input.text.toString().trim()
            showNotesMenu(fromToolbar = false)
        }

        input.postDelayed({
            input.requestFocus()
            showKeyboardFor(input)
        }, 300)
    }

    private fun showNoteOptionsDialog(note: Note) {
        val inSlots = allNotes.indexOfFirst { it.id == note.id } in 0 until slotCount()

        val options = mutableListOf<Pair<String, () -> Unit>>(
            getString(R.string.assign_to_slot) to { assignNoteToSlot(note) }
        )

        if (inSlots) {
            options.add(getString(R.string.unassign_from_slot) to { removeNoteFromSlots(note) })
        }

        options.add(getString(R.string.delete) to { deleteNote(note) })
        options.add(getString(R.string.rename) to { renameNote(note) })
        options.add(getString(R.string.create_shortcut) to { createNoteShortcut(note) })

        showBottomDialogSimple(note.displayName, options.map { it.first }.toTypedArray()) { which ->
            options[which].second()
        }
    }

    private fun assignNoteToSlot(note: Note) {
        val slots = slotCount()
        val options = (1..slots).map { "Slot $it" } + getString(R.string.new_slot)

        showBottomDialogSimple(getString(R.string.assign_to_slot), options.toTypedArray()) { which ->
            val sourceIndex = allNotes.indexOfFirst { it.id == note.id }
            if (sourceIndex == -1) return@showBottomDialogSimple

            if (which < slots) {
                if (sourceIndex == which) return@showBottomDialogSimple

                // Swap with the note currently in that slot.
                val notes = allNotes.toMutableList()
                val displaced = notes[which]
                notes[which] = notes[sourceIndex]
                notes[sourceIndex] = displaced
                allNotes = notes
            } else if (sourceIndex < slots) {
                // Already in a slot: move it to the last slot.
                moveNote(sourceIndex, slots - 1)
            } else {
                moveNote(sourceIndex, slots)
                setSlotCount(slots + 1)
            }

            saveNoteOrder()
            updateSlotBar()
        }
    }

    private fun removeNoteFromSlots(note: Note) {
        val slots = slotCount()
        val index = allNotes.indexOfFirst { it.id == note.id }
        if (index !in 0 until slots) return

        // Right after the remaining slots, i.e. first among the notes outside the slots.
        moveNote(index, slots - 1)
        setSlotCount(slots - 1)
        saveNoteOrder()
        updateSlotBar()
    }

    private fun deleteNote(note: Note) {
        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.delete))
            .setMessage(getString(R.string.delete_note_confirm))
            .setPositiveButton(getString(R.string.delete)) { _, _ ->
                lifecycleScope.launch {
                    val wasInSlots = allNotes.indexOfFirst { it.id == note.id } in 0 until slotCount()
                    val isCurrent = currentNote?.id == note.id

                    // A pending autosave would write the deleted file back.
                    if (isCurrent) saveJob?.cancel()

                    if (noteManager.deleteNote(note)) {
                        toast(getString(R.string.note_deleted))

                        if (wasInSlots) setSlotCount(slotCount() - 1)

                        allNotes = allNotes.filter { it.id != note.id }
                        if (wasInSlots) saveNoteOrder()

                        if (isCurrent) {
                            currentNote = null
                            updateNoteTitle()
                            openLastNote()
                        }

                        refreshNotes()
                    }
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)

        showAsSheet(builder.create())
    }

    private fun renameNote(note: Note) {
        val input = EditText(this)
        input.setText(note.displayName)
        input.selectAll()

        showBottomDialog(
            getString(R.string.rename_note),
            wrapInPadding(input),
            getString(R.string.rename)
        ) {
            val newName = input.text.toString().trim()
            if (newName.isEmpty()) {
                toast(getString(R.string.name_cannot_be_empty))
                return@showBottomDialog
            }

            val fullName = NoteUtils.buildNewName(newName, note.name)
            if (fullName == note.name) return@showBottomDialog

            lifecycleScope.launch {
                val oldId = note.id
                val isCurrent = currentNote?.id == oldId

                if (isCurrent) {
                    saveJob?.cancel()
                    saveCurrentNoteNow()
                }

                if (!noteManager.renameNote(note, fullName)) {
                    toast(getString(R.string.rename_failed))
                    return@launch
                }

                // Keep the note's place in the slots and its slot color.
                val index = noteManager.metadata.notes.indexOfFirst { it.id == oldId }
                if (index != -1) {
                    noteManager.metadata.notes[index] =
                        noteManager.metadata.notes[index].copy(id = note.id, name = note.name)
                    noteManager.saveMetadata()
                }

                if (isCurrent) {
                    // currentNote may be an older object for the same file; point it at the renamed one.
                    currentNote = note
                    noteManager.lastNoteId = note.id
                }

                refreshNotes()
                updateNoteTitle()
            }
        }

        input.postDelayed({
            input.requestFocus()
            input.selectAll()
            showKeyboardFor(input)
        }, 300)
    }

    private fun createNoteShortcut(note: Note) {
        try {
            val manager = getSystemService(ShortcutManager::class.java)

            if (manager.isRequestPinShortcutSupported) {
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    putExtra(EXTRA_NOTE_ID, note.id)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TASK or
                            Intent.FLAG_ACTIVITY_NEW_DOCUMENT or
                            Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                }

                val size = (48 * resources.displayMetrics.density).toInt()
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)

                val bgPaint = Paint().apply {
                    color = Color.BLACK
                    isAntiAlias = true
                }

                canvas.drawCircle(size / 2f, size / 2f, size / 2f, bgPaint)

                val pencil = ContextCompat.getDrawable(this, android.R.drawable.ic_menu_edit)
                pencil?.setTint(0xFF9C27B0.toInt())
                pencil?.setBounds(size / 4, size / 4, size * 3 / 4, size * 3 / 4)
                pencil?.draw(canvas)

                val shortcut = ShortcutInfo.Builder(this, note.id)
                    .setShortLabel(note.displayName)
                    .setIcon(android.graphics.drawable.Icon.createWithBitmap(bitmap))
                    .setIntent(intent)
                    .build()

                manager.requestPinShortcut(shortcut, null)
                toast(getString(R.string.shortcut_created))
            }
        } catch (e: Exception) {
            toast("Shortcut creation failed")
        }
    }

    // ===== SEARCH =====

    private fun setupSearchBar() {
        findViewById<ImageButton>(R.id.search_prev).setOnClickListener { navigateSearch(-1) }
        findViewById<ImageButton>(R.id.search_next).setOnClickListener { navigateSearch(1) }
        findViewById<ImageButton>(R.id.search_close).setOnClickListener { hideSearch() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                performInNoteSearch(s?.toString() ?: "")
            }

            override fun afterTextChanged(s: Editable?) {}
        })

        // The search field doesn't open the keyboard on focus (it stays closed when opening a
        // global search result), so a tap opens it, also after the user closed it.
        searchInput.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                searchInput.post {
                    if (!searchInput.hasFocus()) searchInput.requestFocus()
                    showKeyboardFor(searchInput)
                }
            }
            false
        }
    }

    private fun showInNoteSearch() {
        searchBar.visibility = View.VISIBLE
        noteSlotBar.visibility = View.GONE
        searchInput.requestFocus()
        showKeyboardFor(searchInput)
        updateSearchCount()
    }

    private fun hideSearch() {
        searchBar.visibility = View.GONE
        noteSlotBar.visibility = View.VISIBLE
        searchInput.text.clear()
        clearSearchHighlights()
        editText.highlightColor = defaultSelectionColor
        hideKeyboard()
        editText.requestFocus()

        currentSearchQuery = ""
        currentSearchIndex = 0
        searchMatches.clear()
        updateSearchCount()
    }

    private fun parseSearchQuery(raw: String): ParsedQuery {
        val trimmed = raw.trim()

        if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            val phrase = trimmed.removeSurrounding("\"").trim()
            if (phrase.isEmpty()) {
                return ParsedQuery(raw, true, emptyList())
            }
            return ParsedQuery(raw, true, listOf(phrase))
        }

        val terms = trimmed
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }

        return ParsedQuery(raw, false, terms)
    }

    private fun performInNoteSearch(query: String) {
        clearSearchHighlights()
        searchMatches.clear()
        currentSearchIndex = 0
        currentSearchQuery = query

        val parsed = parseSearchQuery(query)

        if (parsed.terms.isEmpty()) {
            updateSearchCount()
            return
        }

        val text = editText.text.toString()
        val lowerText = text.lowercase()

        if (parsed.exactPhrase || parsed.terms.size == 1) {
            val term = parsed.terms.first()
            val lowerTerm = term.lowercase()

            if (lowerTerm.isEmpty()) {
                updateSearchCount()
                return
            }

            var index = lowerText.indexOf(lowerTerm)

            while (index >= 0) {
                searchMatches.add(SearchMatch(index, term.length))
                index = lowerText.indexOf(lowerTerm, index + term.length)
            }
        } else {
            val allPresent = parsed.terms.all { lowerText.contains(it.lowercase()) }

            if (!allPresent) {
                updateSearchCount()
                return
            }

            for (term in parsed.terms) {
                val lowerTerm = term.lowercase()
                var index = lowerText.indexOf(lowerTerm)

                while (index >= 0) {
                    searchMatches.add(SearchMatch(index, term.length))
                    index = lowerText.indexOf(lowerTerm, index + term.length)
                }
            }

            searchMatches.sortBy { it.start }
        }

        if (searchMatches.isNotEmpty()) {
            navigateSearch(0)
        } else {
            updateSearchCount()
        }
    }

    private fun navigateSearch(direction: Int) {
        if (searchMatches.isEmpty()) {
            updateSearchCount()
            return
        }

        currentSearchIndex = when {
            direction > 0 -> (currentSearchIndex + 1) % searchMatches.size
            direction < 0 -> if (currentSearchIndex <= 0) searchMatches.size - 1 else currentSearchIndex - 1
            else -> currentSearchIndex
        }

        highlightCurrentMatch()
        updateSearchCount()

        val match = searchMatches[currentSearchIndex]

        try {
            editText.setSelection(match.start, match.start + match.length)
        } catch (_: Exception) {
        }

        scrollToSearchMatch(match.start)
    }

    private fun updateSearchCount() {
        val countView = searchCount ?: return

        if (currentSearchQuery.isEmpty()) {
            countView.text = ""
            countView.visibility = View.GONE
            return
        }

        countView.visibility = View.VISIBLE

        countView.text = if (searchMatches.isEmpty()) {
            "0/0"
        } else {
            "${currentSearchIndex + 1}/${searchMatches.size}"
        }
    }

    private fun highlightCurrentMatch() {
        val spannable = editText.text as? Spannable ?: return
        if (searchMatches.isEmpty() || currentSearchIndex >= searchMatches.size) return

        val index = currentSearchIndex
        val currentColor = noteManager.searchCurrentHighlightColor

        // The current match is also selected; color that selection the same way. Reading
        // defaultSelectionColor first keeps the editor's own color for when search closes.
        if (editText.highlightColor != currentColor && defaultSelectionColor != currentColor) {
            editText.highlightColor = currentColor
        }

        val nearWindowEdge =
            (index - highlightWindow.first < HIGHLIGHT_WINDOW_MARGIN && highlightWindow.first > 0) ||
                (highlightWindow.last - index < HIGHLIGHT_WINDOW_MARGIN &&
                    highlightWindow.last < searchMatches.lastIndex)

        if (index !in highlightWindow || nearWindowEdge) {
            clearSearchHighlights()

            highlightWindow = (index - HIGHLIGHT_WINDOW_HALF).coerceAtLeast(0)..
                (index + HIGHLIGHT_WINDOW_HALF).coerceAtMost(searchMatches.lastIndex)

            for (i in highlightWindow) {
                addSearchSpan(spannable, i, noteManager.searchHighlightColor)?.let { searchSpans[i] = it }
            }
        }

        if (currentMatchSpanIndex == index) return

        // Give the previous current match its normal color back, then mark the new one.
        currentMatchSpan?.let { spannable.removeSpan(it) }
        if (currentMatchSpanIndex in highlightWindow) {
            addSearchSpan(spannable, currentMatchSpanIndex, noteManager.searchHighlightColor)
                ?.let { searchSpans[currentMatchSpanIndex] = it }
        }

        searchSpans.remove(index)?.let { spannable.removeSpan(it) }
        currentMatchSpan = addSearchSpan(spannable, index, currentColor)
        currentMatchSpanIndex = index
    }

    private fun addSearchSpan(spannable: Spannable, matchIndex: Int, color: Int): BackgroundColorSpan? {
        val match = searchMatches.getOrNull(matchIndex) ?: return null
        val end = match.start + match.length
        if (match.start < 0 || end > spannable.length) return null

        val span = BackgroundColorSpan(color)
        spannable.setSpan(span, match.start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        return span
    }

    private fun clearSearchHighlights() {
        val spannable = editText.text as? Spannable

        if (spannable != null) {
            searchSpans.values.forEach { spannable.removeSpan(it) }
            currentMatchSpan?.let { spannable.removeSpan(it) }
        }

        searchSpans.clear()
        currentMatchSpan = null
        currentMatchSpanIndex = -1
        highlightWindow = IntRange.EMPTY
    }

    private fun showCrossNoteSearch() {
        val input = EditText(this)
        input.hint = getString(R.string.search_all_notes)

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.search_all_notes))
            .setView(wrapInPadding(input))
            .setPositiveButton(getString(R.string.ok)) { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotEmpty()) {
                    performCrossNoteSearch(query)
                }
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()

        showAsSheet(dialog, keyboard = true)

        input.postDelayed({
            input.requestFocus()
            showKeyboardForcedFor(input)
        }, 120)
    }

    private fun showKeyboardForcedFor(view: EditText) {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(view, InputMethodManager.SHOW_FORCED)
    }

    private fun performCrossNoteSearch(query: String) {
        val parsed = parseSearchQuery(query)

        if (parsed.terms.isEmpty()) {
            toast(getString(R.string.no_search_results))
            return
        }

        lifecycleScope.launch {
            val results = mutableListOf<GlobalSearchResult>()

            for (note in allNotes) {
                val content = noteManager.readNote(note) ?: continue
                val lowerContent = content.lowercase()

                if (parsed.exactPhrase || parsed.terms.size == 1) {
                    val term = parsed.terms.first()
                    val lowerTerm = term.lowercase()

                    if (lowerTerm.isEmpty()) continue

                    var index = lowerContent.indexOf(lowerTerm)

                    while (index >= 0) {
                        val snippet = buildSnippetAround(
                            content,
                            index,
                            index + term.length
                        )

                        results.add(
                            GlobalSearchResult(
                                note = note,
                                snippet = snippet,
                                targetIndex = index
                            )
                        )

                        index = lowerContent.indexOf(lowerTerm, index + term.length)
                    }
                } else {
                    val ranges = mutableListOf<IntRange>()
                    var targetIndex = -1
                    var allFound = true

                    for (term in parsed.terms) {
                        val lowerTerm = term.lowercase()
                        val index = lowerContent.indexOf(lowerTerm)

                        if (index < 0) {
                            allFound = false
                            break
                        }

                        ranges.add(index until index + term.length)

                        if (targetIndex == -1 || index < targetIndex) {
                            targetIndex = index
                        }
                    }

                    if (!allFound) continue

                    val snippet = buildMultiWordSnippet(content, ranges)

                    results.add(
                        GlobalSearchResult(
                            note = note,
                            snippet = snippet,
                            targetIndex = targetIndex
                        )
                    )
                }
            }

            if (results.isEmpty()) {
                toast(getString(R.string.no_search_results))
                return@launch
            }

            hideKeyboard()

            rootLayout.postDelayed({
                hideKeyboard()
                showGlobalSearchResultsDialog(query, parsed.terms, results)
            }, 150)
        }
    }

    private fun cleanSnippet(text: String): String {
        return text
            .replace(Regex("[\\r\\n\\t]+"), " ")
            .trim()
    }

    private fun buildSnippetAround(
        content: String,
        matchStart: Int,
        matchEnd: Int
    ): String {
        val before = 45
        val after = 75

        val start = maxOf(0, matchStart - before)
        val end = minOf(content.length, matchEnd + after)

        val prefix = if (start > 0) "..." else ""
        val suffix = if (end < content.length) "..." else ""
        val body = cleanSnippet(content.substring(start, end))

        return prefix + body + suffix
    }

    private fun buildMultiWordSnippet(
        content: String,
        ranges: List<IntRange>
    ): String {
        if (ranges.isEmpty()) return ""

        val sorted = ranges.sortedBy { it.first }
        val context = 25
        val mergeDistance = 35

        val groups = mutableListOf<IntRange>()
        var current = sorted.first()

        for (range in sorted.drop(1)) {
            if (range.first <= current.last + mergeDistance) {
                current = minOf(current.first, range.first)..maxOf(current.last, range.last)
            } else {
                groups.add(current)
                current = range
            }
        }

        groups.add(current)

        val parts = mutableListOf<String>()

        for (group in groups) {
            val start = maxOf(0, group.first - context)
            val end = minOf(content.length, group.last + context)

            val prefix = if (start > 0) "..." else ""
            val suffix = if (end < content.length) "..." else ""
            val body = cleanSnippet(content.substring(start, end))

            parts.add(prefix + body + suffix)
        }

        var snippet = parts.joinToString(" ... ")

        if (snippet.length > 350) {
            snippet = snippet.take(347) + "..."
        }

        return snippet
    }

    private fun showGlobalSearchResultsDialog(
        query: String,
        terms: List<String>,
        results: List<GlobalSearchResult>
    ) {
        // Same color as the in-note search highlight (Settings), as readable text.
        val highlightColor = readableOnSheet(noteManager.searchHighlightColor)

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = results.size

            override fun getItem(position: Int): Any = results[position]

            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView ?: LayoutInflater.from(this@MainActivity)
                    .inflate(android.R.layout.simple_list_item_2, parent, false)

                val item = results[position]

                val text1 = view.findViewById<TextView>(android.R.id.text1)
                val text2 = view.findViewById<TextView>(android.R.id.text2)

                text1?.text = item.note.displayName
                text2?.text = highlightTerms(item.snippet, terms, highlightColor)

                // Note name in the app color, snippet in a softer text color.
                text1?.setTextColor(readableAccent())
                text2?.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))

                text1?.textSize = 15f
                text2?.textSize = 13f
                text1?.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)

                val padding = dp(24)
                view.setPadding(padding, dp(10), padding, dp(10))

                if (text1 != null) {
                    text1.maxLines = 1
                    text1.ellipsize = android.text.TextUtils.TruncateAt.END
                }

                if (text2 != null) {
                    text2.maxLines = 3
                    text2.ellipsize = android.text.TextUtils.TruncateAt.END
                }

                return view
            }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(
                getString(
                    R.string.search_results,
                    results.size,
                    results.map { it.note }.distinct().size
                )
            )
            .setAdapter(adapter) { _, which ->
                openGlobalSearchResult(query, results[which])
            }
            .setNegativeButton(getString(R.string.cancel), null)

        val dialog = builder.create()
        showAsSheet(dialog)

    }

    /** [text] with every case-insensitive occurrence of [terms] in [color] and bold. */
    private fun highlightTerms(text: String, terms: List<String>, color: Int): CharSequence {
        val spannable = android.text.SpannableString(text)

        for (term in terms) {
            if (term.isBlank()) continue
            var index = text.indexOf(term, ignoreCase = true)

            while (index >= 0) {
                val end = index + term.length
                spannable.setSpan(
                    android.text.style.ForegroundColorSpan(color),
                    index, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                    index, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                index = text.indexOf(term, end, ignoreCase = true)
            }
        }

        return spannable
    }

    private fun openGlobalSearchResult(
        query: String,
        result: GlobalSearchResult
    ) {
        val note = result.note
        val matchIndex = result.targetIndex

        lifecycleScope.launch {
            suppressNextOpenNoteKeyboard = true
            suppressNextOpenNoteScrollToEnd = true

            openNote(note)

            searchBar.visibility = View.VISIBLE
            noteSlotBar.visibility = View.GONE

            hideKeyboard()

            searchInput.setText(query)
            updateSearchCount()

            editText.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed

                if (searchMatches.isEmpty()) {
                    return@postDelayed
                }

                var targetIdx = searchMatches.indexOfFirst { it.start >= matchIndex }

                if (targetIdx == -1) {
                    targetIdx = searchMatches.indexOfLast { it.start <= matchIndex }
                }

                if (targetIdx == -1) {
                    targetIdx = 0
                }

                currentSearchIndex = targetIdx
                highlightCurrentMatch()
                updateSearchCount()

                val match = searchMatches[currentSearchIndex]

                try {
                    editText.setSelection(match.start, match.start + match.length)
                } catch (_: Exception) {
                }

                scrollToSearchMatch(match.start)
            }, 250)
        }
    }

    private fun scrollToSearchMatch(position: Int) {
        editText.post {
            if (isFinishing || isDestroyed) return@post

            val layout = editText.layout
            if (layout == null || noteScroll.height == 0) {
                editText.postDelayed({ scrollToSearchMatch(position) }, 50)
                return@post
            }

            val line = layout.getLineForOffset(position)
            val lineTop = layout.getLineTop(line)

            val topInContent = getTopInScrollContent(editText)
            val extraTopPadding = editText.paddingTop

            val viewportHeight = noteScroll.height
            val offset = viewportHeight / 2

            val target = topInContent + extraTopPadding + lineTop - offset
            val maxScroll = noteScroll.getMaxScroll().coerceAtLeast(0)

            noteScroll.scrollTo(0, target.coerceIn(0, maxScroll))
        }
    }

    private fun getTopInScrollContent(view: View): Int {
        var top = 0
        var current = view

        while (current.parent is ViewGroup) {
            val parent = current.parent as ViewGroup
            top += current.top

            if (parent == noteScroll) {
                break
            }

            current = parent
        }

        return top
    }

    // ===== SETTINGS DIALOGS =====

    private fun toggleStorageMode() {
        val newMode = if (noteManager.storageMode == StorageMode.LOCAL) {
            StorageMode.EXTERNAL
        } else {
            StorageMode.LOCAL
        }
    
        if (newMode == StorageMode.EXTERNAL && !noteManager.externalRepo.hasPermission()) {
            pendingExternalStorageSwitch = true
            pickFolderLauncher.launch(null)
            return
        }
    
        pendingExternalStorageSwitch = false
        noteManager.storageMode = newMode
    
        lifecycleScope.launch {
            refreshNotes()
            openLastNote()
        }
    
        updateToolbarButtons()
    }

    private fun syncNotes() {
        if (!noteManager.externalRepo.hasPermission()) {
            toast(getString(R.string.folder_needed))
            pendingSyncAfterFolder = true
            pickFolderLauncher.launch(null)
            return
        }
    
        lifecycleScope.launch {
            toast("Syncing...")

            // Sync works on the files: write pending edits first so they take part.
            saveJob?.cancel()
            saveCurrentNoteNow()

            val result = noteManager.syncNotes()
            toast(getString(R.string.sync_complete, result.copied, result.updated))

            refreshNotes()
            reloadCurrentNoteIfChangedOnDisk()
        }
    }

    /**
     * After a sync the open note's file may hold a newer version from the other storage.
     * Show it, unless the editor has edits that are not saved yet.
     */
    private suspend fun reloadCurrentNoteIfChangedOnDisk() {
        val note = currentNote ?: return
        if (editText.text.toString() != lastSavedText) return

        val text = withContext(Dispatchers.IO) { noteManager.readNote(note) } ?: return
        if (text == lastSavedText) return

        val selection = editText.selectionEnd.coerceIn(0, text.length)
        setTextWithoutWatcher(text)
        undoRedo.clear()
        lastSavedText = text

        try {
            editText.setSelection(selection)
        } catch (_: Exception) {
        }
    }

    private fun exportBackup() {
        lifecycleScope.launch {
            val path = noteManager.exportBackup()

            if (path != null) {
                toast(getString(R.string.backup_exported, path))
            } else {
                toast(getString(R.string.backup_failed))
            }
        }
    }

    private fun showTopHeightDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_top_height, null)
        val valueText = view.findViewById<TextView>(R.id.top_height_value)
        val seekBar = view.findViewById<SeekBar>(R.id.top_height_seek)

        seekBar.max = MAX_TOP_INSET_PERCENT
        seekBar.progress = noteManager.topInsetPercent.coerceIn(0, MAX_TOP_INSET_PERCENT)
        valueText.text = getString(R.string.top_height_value, seekBar.progress)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                valueText.text = getString(R.string.top_height_value, p)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        showBottomDialog(
            getString(R.string.top_height),
            view,
            getString(R.string.save)
        ) {
            noteManager.topInsetPercent = seekBar.progress
            applyTopInset()
        }
    }

    private fun showScrollerSizeDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_top_height, null)
        val valueText = view.findViewById<TextView>(R.id.top_height_value)
        val seekBar = view.findViewById<SeekBar>(R.id.top_height_seek)

        seekBar.max = 150
        seekBar.progress = noteManager.scrollerSizePercent - 50
        valueText.text = getString(R.string.scroller_size_value, noteManager.scrollerSizePercent)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                valueText.text = getString(R.string.scroller_size_value, p + 50)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        showBottomDialog(
            getString(R.string.scroller_size),
            view,
            getString(R.string.save)
        ) {
            noteManager.scrollerSizePercent = seekBar.progress + 50
            applyScrollerSize()
        }
    }

    private fun showSlotLengthDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_top_height, null)
        val valueText = view.findViewById<TextView>(R.id.top_height_value)
        val seekBar = view.findViewById<SeekBar>(R.id.top_height_seek)

        seekBar.max = 10

        val current = noteManager.slotMaxChars
        seekBar.progress = if (current <= 0) {
            0
        } else {
            (current - 2).coerceIn(1, 10)
        }

        valueText.text = if (seekBar.progress == 0) {
            getString(R.string.slot_length_off)
        } else {
            getString(R.string.slot_length_chars, seekBar.progress + 2)
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                valueText.text = if (progress == 0) {
                    getString(R.string.slot_length_off)
                } else {
                    getString(R.string.slot_length_chars, progress + 2)
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        showBottomDialog(
            getString(R.string.slot_length),
            view,
            getString(R.string.save)
        ) {
            noteManager.slotMaxChars = if (seekBar.progress == 0) {
                0
            } else {
                seekBar.progress + 2
            }

            updateSlotBar()
        }
    }

    private fun showColorPicker() {
        val input = EditText(this)
        input.hint = "#RRGGBB"
        input.setText(String.format("#%06X", 0xFFFFFF and noteManager.appColor))
        input.setSelection(input.text.length)

        fun save(color: Int) {
            noteManager.appColor = ColorUtils.setAlphaComponent(color, 0xFF)
            applyAppColor()
            updateSlotBar()
        }

        lateinit var dialog: AlertDialog
        val picker = colorPickerView(input, noteManager.appColor) { color ->
            save(color)
            dialog.dismiss()
        }

        dialog = showBottomDialog(
            getString(R.string.app_color),
            picker,
            getString(R.string.save)
        ) {
            try {
                save(Color.parseColor(input.text.toString().trim()))
            } catch (e: Exception) {
                toast("Invalid color format")
            }
        }
    }

    private fun showSearchColorPicker(isCurrent: Boolean) {
        val input = EditText(this)
        input.hint = "#AARRGGBB or #RRGGBB"

        val currentColor = if (isCurrent) {
            noteManager.searchCurrentHighlightColor
        } else {
            noteManager.searchHighlightColor
        }

        input.setText(String.format("#%08X", currentColor))
        input.setSelection(input.text.length)

        fun save(color: Int) {
            if (isCurrent) {
                // Saving the shown color unchanged keeps it following the highlight color.
                if (color != noteManager.searchCurrentHighlightColor) {
                    noteManager.searchCurrentHighlightColor = color
                }
            } else {
                noteManager.searchHighlightColor = color
            }

            if (searchBar.visibility == View.VISIBLE && currentSearchQuery.isNotEmpty()) {
                // Redraw every highlight in the new colors.
                clearSearchHighlights()
                highlightCurrentMatch()
            }
        }

        // Palette colors are see-through like the defaults, so the text stays readable:
        // lighter for every match, stronger for the current one.
        val paletteAlpha = if (isCurrent) 0xCC else 0x80

        lateinit var dialog: AlertDialog
        val picker = colorPickerView(input, currentColor) { color ->
            save(ColorUtils.setAlphaComponent(color, paletteAlpha))
            dialog.dismiss()
        }

        dialog = showBottomDialog(
            getString(
                if (isCurrent) R.string.current_search_color
                else R.string.search_highlight_color
            ),
            picker,
            getString(R.string.save)
        ) {
            try {
                save(Color.parseColor(input.text.toString().trim()))
            } catch (e: Exception) {
                toast("Invalid color format")
            }
        }
    }

    /**
     * A palette of swatches above the hex [input]. Tapping a swatch calls [onPick] with that
     * color (opaque); the swatch matching [selected] has a ring.
     */
    private fun colorPickerView(input: EditText, selected: Int, onPick: (Int) -> Unit): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }

        val selectedRgb = 0xFFFFFF and selected

        for (rowColors in COLOR_PALETTE.toList().chunked(PALETTE_COLUMNS)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

            for (color in rowColors) {
                val isSelected = (0xFFFFFF and color) == selectedRgb

                val swatch = View(this).apply {
                    background = android.graphics.drawable.GradientDrawable().apply {
                        shape = android.graphics.drawable.GradientDrawable.OVAL
                        setColor(color)
                        if (isSelected) {
                            setStroke(dp(3), ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                        } else {
                            setStroke(dp(1), ContextCompat.getColor(this@MainActivity, R.color.outline))
                        }
                    }
                    contentDescription = String.format("#%06X", 0xFFFFFF and color)
                    setOnClickListener { onPick(color) }
                }

                val cell = android.widget.FrameLayout(this).apply {
                    addView(swatch, android.widget.FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER))
                }
                row.addView(cell, LinearLayout.LayoutParams(0, dp(46), 1f))
            }

            root.addView(row)
        }

        root.addView(
            input,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        )

        return root
    }

    // ===== APPLY SETTINGS =====

    private fun applyTopInset() {
        val basePadding = dp(16)
        val percent = noteManager.topInsetPercent.coerceIn(0, MAX_TOP_INSET_PERCENT)

        val height = if (rootLayout.height > 0) {
            rootLayout.height
        } else {
            resources.displayMetrics.heightPixels
        }

        val topInset = (height * percent / 100f).toInt()
        editText.setPadding(basePadding, topInset, basePadding, basePadding)
    }

    /** Shows the current note's name in the fixed top bar when enabled in settings. */
    private fun updateNoteTitle() {
        val note = currentNote
        val show = noteManager.showNoteTitle && note != null

        noteTitle.text = note?.displayName ?: ""

        noteTitle.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun applyScrollerSize() {
        val percent = noteManager.scrollerSizePercent
        val density = resources.displayMetrics.density

        val scrollerWidth = (24 * density * percent / 100f).toInt()
        val thumbWidth = (8 * density * percent / 100f).toInt()
        val thumbHeight = (56 * density * percent / 100f).toInt()

        fastScroller.layoutParams = fastScroller.layoutParams.apply {
            width = scrollerWidth
        }

        findViewById<View>(R.id.scroll_thumb).layoutParams =
            findViewById<View>(R.id.scroll_thumb).layoutParams.apply {
                width = thumbWidth
                height = thumbHeight
            }

        fastScroller.requestLayout()
    }

    private fun applyScrollerVisibility() {
        fastScroller.visibility = if (noteManager.showScroller) View.INVISIBLE else View.GONE
    }

    private fun applyAppColor() {
        findViewById<View>(R.id.scroll_thumb)?.background?.setTint(noteManager.appColor)
        noteTitle.compoundDrawablesRelative[0]?.mutate()?.setTint(noteManager.appColor)
    }

    // ===== CORE LOGIC =====

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = lifecycleScope.launch {
            delay(AUTOSAVE_DELAY_MS)
            saveCurrentNoteNow()
        }
    }

    private suspend fun saveCurrentNoteNow() {
        val note = currentNote ?: return
        val text = withContext(Dispatchers.Main) { editText.text.toString() }

        if (text == lastSavedText) return

        if (withContext(Dispatchers.IO) { noteManager.writeNote(note, text) }) {
            lastSavedText = text
        } else {
            withContext(Dispatchers.Main) {
                toast(getString(R.string.save_failed_choose_folder))
            }
        }
    }

    private fun saveCurrentNoteBlocking() {
        val note = currentNote ?: return
        val text = editText.text.toString()

        if (text == lastSavedText) return

        if (runBlocking(Dispatchers.IO) { noteManager.writeNote(note, text) }) {
            lastSavedText = text
        }
    }

    private fun saveLastUiState() {
        if (currentNote != null) {
            noteManager.lastScrollY = noteScroll.scrollY
            noteManager.lastSelectionStart = editText.selectionStart.coerceAtLeast(0)
            noteManager.lastSelectionEnd = editText.selectionEnd.coerceAtLeast(0)
            noteManager.slotScrollX = noteSlotBar.scrollX
        }
    }

    private fun undo() {
        applyUndoRedoChange(undoRedo.undo(editText.text))
    }

    private fun redo() {
        applyUndoRedoChange(undoRedo.redo(editText.text))
    }

    /**
     * Applies an undo/redo edit in place (only the changed range is replaced, like a
     * desktop editor), restores the cursor/selection it carries and scrolls it into view.
     */
    private fun applyUndoRedoChange(change: UndoRedoManager.Change?) {
        if (change == null) {
            updateToolbarButtons()
            return
        }

        val editable = editText.text

        isProgrammaticTextChange = true
        try {
            editable.replace(change.start, change.end, change.replacement)
        } finally {
            isProgrammaticTextChange = false
        }

        val length = editable.length
        try {
            editText.setSelection(
                change.selectionStart.coerceIn(0, length),
                change.selectionEnd.coerceIn(0, length)
            )
        } catch (_: Exception) {
        }

        // Let the keyboard drop the word it was composing and re-read the text.
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(editText)

        if (!editText.hasFocus()) editText.requestFocus()
        scrollToEndUntil = 0L
        scrollToEndWhenKeyboardVisible = false
        editText.post { bringSelectionIntoView(change.selectionStart, change.selectionEnd) }

        scheduleSave()
        updateToolbarButtons()
    }

    /** Scrolls the note so the given selection is visible, keeping some context around it. */
    private fun bringSelectionIntoView(selectionStart: Int, selectionEnd: Int) {
        val layout = editText.layout ?: return
        val length = editText.text.length

        val startLine = layout.getLineForOffset(selectionStart.coerceIn(0, length))
        val endLine = layout.getLineForOffset(selectionEnd.coerceIn(0, length))

        val editTop = getTopInScrollContent(editText) + editText.totalPaddingTop
        val top = editTop + layout.getLineTop(startLine)
        val bottom = editTop + layout.getLineBottom(endLine)

        val visibleTop = noteScroll.scrollY
        val visibleHeight = noteScroll.height
        val margin = editText.lineHeight * 2

        val target = when {
            top < visibleTop + margin -> top - margin
            bottom > visibleTop + visibleHeight - margin -> bottom - visibleHeight + margin
            else -> return
        }

        noteScroll.scrollTo(0, target.coerceIn(0, noteScroll.getMaxScroll()))
    }

    private fun requestScrollToEnd() {
        scrollToEndUntil = System.currentTimeMillis() + SCROLL_TO_END_TIMEOUT_MS
        scrollToEndWhenKeyboardVisible = true
        scrollToEndIfRequested()

        for (d in listOf(50L, 150L, 300L, 600L, 900L)) {
            noteScroll.postDelayed({ scrollToEndIfRequested() }, d)
        }
    }

    private fun scrollToEndIfRequested() {
        if (isFinishing || isDestroyed) return

        if (System.currentTimeMillis() < scrollToEndUntil) {
            scrollToEnd()
        }
    }

    private fun scrollToEnd() {
        val maxScroll = noteScroll.getMaxScroll()
        if (maxScroll > 0) {
            noteScroll.scrollTo(0, maxScroll)
        }
    }

    private fun setupFastScroller() {
        val scrollThumb = findViewById<View>(R.id.scroll_thumb)
        val controller = FastScrollController(noteScroll, fastScroller, scrollThumb)
        controller.setup()
        controller.setTopMargin(
            (resources.displayMetrics.heightPixels * 45 / 100f).toInt()
        )
    }

    private fun updateFastScroller() {
        if (!noteManager.showScroller) return

        val scrollThumb = findViewById<View>(R.id.scroll_thumb)
        FastScrollController(noteScroll, fastScroller, scrollThumb)
            .update(noteScroll.scrollY, noteScroll.getMaxScroll())
    }

    // ===== CLICK TO FOCUS =====

    private fun setupClickToFocus() {
        findViewById<View>(R.id.note_content).setOnClickListener {
            if (!isTextSelectionActionMode) {
                editText.requestFocus()
                editText.setSelection(editText.text.length)
                showKeyboard()
            }
        }

        editText.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                showKeyboardRunnable?.let { editText.removeCallbacks(it) }

                val action = Runnable {
                    val isSelecting = isTextSelectionActionMode ||
                            editText.selectionStart != editText.selectionEnd

                    if (!isSelecting) {
                        if (!editText.hasFocus()) editText.requestFocus()
                        showKeyboard()
                    }
                }

                showKeyboardRunnable = action
                editText.postDelayed(action, 150)
            }

            false
        }
    }

    private fun setTextWithoutWatcher(text: String) {
        isLoading = true
        isProgrammaticTextChange = true

        editText.removeTextChangedListener(textWatcher)
        editText.setText(text)
        editText.addTextChangedListener(textWatcher)

        isLoading = false
        isProgrammaticTextChange = false
    }

    private fun setCursorEndAndShowKeyboard() {
        editText.post {
            try {
                editText.setSelection(editText.text.length)
            } catch (_: Exception) {
            }

            // Same as opening a note: keep the end of the note (for a new note, the empty
            // first line with the hint) just above the bottom bars while the keyboard opens.
            requestScrollToEnd()

            requestNoteKeyboard()
        }
    }

    // ===== KEYBOARD UTILITIES =====

    private fun isKeyboardVisible(): Boolean =
        ViewCompat.getRootWindowInsets(rootLayout)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    private fun requestNoteKeyboard() {
        if (!noteManager.showKeyboardOnOpenNote) return
        if (searchBar.visibility == View.VISIBLE) return
        if (isTextSelectionActionMode && !noteManager.keyboardOnSelect) return

        if (!hasWindowFocus()) {
            pendingKeyboardOnResume = true
        }

        showKeyboardReliably()
    }

    private fun showKeyboard() {
        if (isTextSelectionActionMode && !noteManager.keyboardOnSelect) return

        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun bringCursorIntoView() {
        if (isFinishing || isDestroyed) return
        if (searchBar.visibility == View.VISIBLE) return
        if (isTextSelectionActionMode && !noteManager.keyboardOnSelect) return

        val position = maxOf(editText.selectionStart, editText.selectionEnd).coerceAtLeast(0)

        editText.post {
            if (!isFinishing && !isDestroyed) {
                editText.bringPointIntoView(position)
            }
        }
    }

    private fun showKeyboardForced() {
        if (isTextSelectionActionMode && !noteManager.keyboardOnSelect) return

        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(editText, InputMethodManager.SHOW_FORCED)
    }

    private fun showKeyboardFor(view: EditText) {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        cancelKeyboardRetries()

        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager

        val token = currentFocus?.windowToken
            ?: rootLayout.windowToken
            ?: editText.windowToken

        if (token != null) {
            imm.hideSoftInputFromWindow(token, 0)
        }
    }

    private fun showKeyboardReliably() {
        if (isTextSelectionActionMode && !noteManager.keyboardOnSelect) return
        if (searchBar.visibility == View.VISIBLE) return

        editText.requestFocus()
        showKeyboard()

        editText.postDelayed({
            if (!isFinishing && !isDestroyed && isKeyboardVisible()) {
                bringCursorIntoView()
            }
        }, 250)

        cancelKeyboardRetries()

        val delays = listOf(120L, 320L, 650L, 1100L)
        var attempt = 0

        val runnable = object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                if (currentNote == null) return
                if (searchBar.visibility == View.VISIBLE) return

                if (!isKeyboardVisible()) {
                    editText.requestFocus()
                    showKeyboardForced()
                }

                editText.postDelayed({
                    if (!isFinishing && !isDestroyed && isKeyboardVisible()) {
                        bringCursorIntoView()
                    }
                }, 150)

                attempt += 1

                if (attempt < delays.size && !isKeyboardVisible()) {
                    editText.postDelayed(this, delays[attempt])
                }
            }
        }

        keyboardRetryRunnable = runnable
        editText.postDelayed(runnable, delays[0])
    }

    private fun cancelKeyboardRetries() {
        keyboardRetryRunnable?.let { editText.removeCallbacks(it) }
        keyboardRetryRunnable = null
    }

    private fun toast(message: String) {
        if (!isFinishing && !isDestroyed) {
            runOnUiThread {
                Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
