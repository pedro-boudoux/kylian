package com.kylian.dictation.session

/** What [FieldTyper] needs from a text field. Lengths are in characters, as in [String.length]. */
interface Field {
    /** False for a field that takes one line only. */
    val multiLine: Boolean
    val hasSelection: Boolean

    /** The text around the cursor, or null when the field does not tell. */
    fun before(length: Int): CharSequence?
    fun after(length: Int): CharSequence?

    /** Types [text], after removing [remove] characters before the cursor. */
    fun type(text: String, remove: Int = 0): Boolean
}

/**
 * Types one text into one field, all at once or while it is still being written. It only adds to the
 * end, like a person would, so apps see nothing unusual. What it typed is only replaced or removed
 * while it is still right before the cursor.
 */
class FieldTyper(private val field: Field) {
    private var typed = ""
    private var before: CharSequence? = null

    /** Some editors never tell what they contain. An empty field elsewhere means that the text is gone. */
    private var hidden = false

    /** Whether the text typed so far is certain to be right before the cursor. */
    fun isInPlace(): Boolean {
        val found = if (typed.isEmpty()) null else field.before(typed.length)
        return !found.isNullOrBlank() && TextJoiner.wasInserted(typed, before, found)
    }

    /** Adds what is new in [text]. Does nothing in a field where that could not be undone. */
    fun type(text: String) {
        if (typed.isEmpty()) {
            if (field.hasSelection) return
            before = field.before(1) ?: return
        } else if (!hidden && !isInPlace()) {
            return
        }
        val joined = TextJoiner.join(before, text, null, field.multiLine)
        if (joined.length <= typed.length || !joined.startsWith(typed) || !field.type(joined.substring(typed.length))) return
        if (typed.isEmpty()) hidden = field.before(joined.length)?.isBlank() == true
        typed = joined
    }

    /**
     * Returns false when the text did not arrive as a whole, as far as the field can tell right now. Trying
     * again later types only what is missing.
     */
    fun finish(text: String): Boolean {
        if (typed.isEmpty()) before = field.before(1) else if (!hidden && !isInPlace()) return false
        val joined = TextJoiner.join(before, text, field.after(1), field.multiLine)
        val worked = when {
            joined == typed -> true
            joined.startsWith(typed) -> field.type(joined.substring(typed.length))
            canRemove() -> field.type(joined, remove = typed.length)
            else -> false
        }
        if (worked) typed = joined
        // Reading back also waits until the app has handled the text, before the keyboard changes.
        return worked && TextJoiner.wasInserted(joined, before, field.before(READ_BACK_LENGTH))
    }

    fun takeBack() {
        if (canRemove()) field.type("", remove = typed.length)
        typed = ""
    }

    /** To the letter: anything else before the cursor is not ours to remove. */
    private fun canRemove() = typed.isNotEmpty() && field.before(typed.length)?.toString() == typed

    private companion object {
        const val READ_BACK_LENGTH = 100
    }
}
