package com.kylian.dictation.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.kylian.dictation.KylianApp
import com.kylian.dictation.R
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.api.UnsupportedException
import kotlinx.coroutines.launch

/**
 * Offers to add the text selected in another app to the dictionary, without leaving that app. It
 * always asks first, because any app can start this with any text.
 */
class AddTermActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A selection is one phrase, even if it runs over the end of a line.
        val term = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
        if (term.isEmpty()) {
            finish()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.add_to_dictionary)
            .setMessage(term)
            .setPositiveButton(R.string.dictionary_add) { _, _ -> add(term) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { finish() }
            .show()
    }

    private fun add(term: String) {
        val app = application as KylianApp
        app.scope.launch {
            val message = try {
                app.vocabularyStore.addTerms(term)
                app.getString(R.string.added_to_dictionary, term)
            } catch (error: ApiException) {
                error.message
            } catch (_: UnsupportedException) {
                app.getString(R.string.dictionary_unsupported)
            } catch (_: UnreachableException) {
                app.getString(R.string.dictionary_unreachable)
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
        }
    }
}
