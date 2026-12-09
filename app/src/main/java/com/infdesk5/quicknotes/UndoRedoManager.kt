package com.infdesk5.quicknotes

/**
 * Edit-based undo/redo, modelled on desktop editors (Ctrl+Z / Ctrl+Y).
 *
 * Every text change is recorded as a replacement of [Step.removed] by [Step.inserted]
 * at [Step.start]. Consecutive edits are merged into one step the way desktop editors do:
 * typing is grouped per word, consecutive backspaces/deletes are grouped, while pastes,
 * new lines, replacing a selection and editing somewhere else start a new step.
 *
 * Merging also covers keyboards (IMEs) that rewrite the word being composed on every
 * keystroke: an edit that falls inside the text inserted by the current step is folded
 * into it.
 *
 * Undo returns the selection that existed before the step, redo puts the cursor after
 * the re-inserted text.
 */
class UndoRedoManager(
    private val maxSteps: Int = 300
) {

    data class Step(
        var start: Int,
        var removed: String,
        var inserted: String,
        val selectionStartBefore: Int,
        val selectionEndBefore: Int
    ) {
        val insertedEnd: Int get() = start + inserted.length
    }

    /** Result of an undo or redo: the edit to apply to the text and the selection to set afterwards. */
    data class Change(
        val start: Int,
        val end: Int,
        val replacement: String,
        val selectionStart: Int,
        val selectionEnd: Int
    )

    private val undoStack = ArrayDeque<Step>()
    private val redoStack = ArrayDeque<Step>()

    /** When true, the next recorded edit always starts a new step. */
    private var sealed = true

    var onAvailabilityChanged: (() -> Unit)? = null

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    /** Records a user edit: [removed] at [start] was replaced by [inserted]. */
    fun record(start: Int, removed: String, inserted: String, selectionStart: Int, selectionEnd: Int) {
        if (removed == inserted) return

        val hadRedo = redoStack.isNotEmpty()
        redoStack.clear()

        val last = undoStack.lastOrNull()

        // The cursor was moved or text was selected since the last edit: start a new step.
        if (last != null && (selectionStart != selectionEnd || selectionStart != expectedCursor(last))) {
            sealed = true
        }

        if (!sealed && last != null && tryMerge(last, start, removed, inserted)) {
            if (last.removed.isEmpty() && last.inserted.isEmpty()) {
                // Typed and then deleted the same text: nothing left to undo in this step.
                undoStack.removeLast()
                sealed = true
                notifyChanged()
            } else if (hadRedo) {
                notifyChanged()
            }
            return
        }

        val selStart = selectionStart.coerceAtLeast(0)
        val selEnd = selectionEnd.coerceAtLeast(0)

        undoStack.addLast(
            Step(
                start = start,
                removed = removed,
                inserted = inserted,
                selectionStartBefore = minOf(selStart, selEnd),
                selectionEndBefore = maxOf(selStart, selEnd)
            )
        )

        while (undoStack.size > maxSteps) {
            undoStack.removeFirst()
        }

        // A paste, a new line or replacing a selection is a step of its own.
        sealed = inserted.contains('\n') || (inserted.length > 1 && removed.isEmpty())

        notifyChanged()
    }

    /** Forces the next edit into a new step, e.g. after the cursor was moved. */
    fun seal() {
        sealed = true
    }

    /**
     * Undoes the last step if [text] still matches it.
     * Returns null when there is nothing to undo or the history no longer matches the text.
     */
    fun undo(text: CharSequence): Change? {
        val step = undoStack.lastOrNull() ?: return null

        if (!matches(text, step.start, step.inserted)) {
            clear()
            return null
        }

        undoStack.removeLast()
        redoStack.addLast(step)
        sealed = true
        notifyChanged()

        return Change(
            start = step.start,
            end = step.insertedEnd,
            replacement = step.removed,
            selectionStart = step.selectionStartBefore,
            selectionEnd = step.selectionEndBefore
        )
    }

    /**
     * Redoes the last undone step if [text] still matches it.
     * Returns null when there is nothing to redo or the history no longer matches the text.
     */
    fun redo(text: CharSequence): Change? {
        val step = redoStack.lastOrNull() ?: return null

        if (!matches(text, step.start, step.removed)) {
            clear()
            return null
        }

        redoStack.removeLast()
        undoStack.addLast(step)
        sealed = true
        notifyChanged()

        val cursor = step.insertedEnd

        return Change(
            start = step.start,
            end = step.start + step.removed.length,
            replacement = step.inserted,
            selectionStart = cursor,
            selectionEnd = cursor
        )
    }

    fun clear() {
        undoStack.clear()
        redoStack.clear()
        sealed = true
        notifyChanged()
    }

    private fun tryMerge(step: Step, start: Int, removed: String, inserted: String): Boolean {
        val end = start + removed.length

        // A new line, a paste or a multi-character insert always starts a new step.
        if (inserted.contains('\n')) return false
        if (removed.isEmpty() && inserted.length > 1) return false

        // Word boundary: after whitespace, typing a new word starts a new step.
        if (
            removed.isEmpty() &&
            start == step.insertedEnd &&
            step.inserted.isNotEmpty() &&
            step.inserted.last().isWhitespace() &&
            inserted.isNotEmpty() &&
            !inserted.first().isWhitespace()
        ) {
            return false
        }

        // The edit lies within the text this step inserted (typing on, backspacing
        // over the fresh text, or the keyboard rewriting the composing word).
        if (start >= step.start && end <= step.insertedEnd) {
            val offset = start - step.start
            step.inserted = step.inserted.substring(0, offset) +
                inserted +
                step.inserted.substring(offset + removed.length)
            return true
        }

        // Pure deletions that continue a deletion step.
        if (step.inserted.isEmpty() && inserted.isEmpty() && removed.isNotEmpty()) {
            // Backspace: deleting the text just before the step.
            if (end == step.start) {
                step.removed = removed + step.removed
                step.start = start
                return true
            }

            // Forward delete: deleting the text at the same position.
            if (start == step.start) {
                step.removed = step.removed + removed
                return true
            }
        }

        // Backspacing past the beginning of the text typed in this step.
        if (inserted.isEmpty() && end > step.start && end <= step.insertedEnd && start < step.start) {
            val deletedBefore = removed.substring(0, step.start - start)
            step.inserted = step.inserted.substring(end - step.start)
            step.removed = deletedBefore + step.removed
            step.start = start
            return true
        }

        return false
    }

    /** Where the cursor sits right after the edits of [step]. */
    private fun expectedCursor(step: Step): Int =
        if (step.inserted.isNotEmpty()) step.insertedEnd else step.start

    private fun matches(text: CharSequence, start: Int, expected: String): Boolean {
        val end = start + expected.length
        if (start < 0 || end > text.length) return false
        return text.subSequence(start, end).toString() == expected
    }

    private fun notifyChanged() {
        onAvailabilityChanged?.invoke()
    }
}
