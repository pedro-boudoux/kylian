package com.kylian.dictation.cleanup

import com.kylian.dictation.api.ApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** A language model that proposes a cleaned up version of what was said. */
interface CleanupModel {
    /** Whether to spend power on a passage that may not need it, or that the user may still be adding to. */
    val writesAhead: Boolean

    /** Returns once the model is loaded, or throws an [ApiException]. */
    suspend fun prepareCleanup()

    suspend fun cleanUp(passage: String): String
}

/**
 * Cleans up one dictation, passage by passage, while the user is still talking. When they are done, it only
 * waits for the [model] where something sounds like it needs a change, and never for long: the rest is typed
 * with only the fillers removed. [model] is null on phones without one.
 *
 * Every function must be called on [scope]'s thread.
 */
class LiveCleanup(
    private val scope: CoroutineScope,
    private val tone: Tone,
    private val capitals: Boolean,
    private val removesFillers: Boolean,
    private val model: CleanupModel?,
    vocabulary: suspend () -> List<String>,
) {
    private val names = scope.async {
        try {
            vocabulary()
        } catch (_: ApiException) {
            emptyList()
        }
    }

    /** Completed with whether the model can be used. */
    private var ready = prepare()

    /** By the letters of what was said, because Parakeet still changes its mind about punctuation. */
    private val passages = mutableMapOf<String, Cleaning>()
    private val oneAtATime = Mutex()
    private var latest = emptyList<String>()

    /** What was typed early for a passage. It has to stay that way. */
    private val typed = mutableMapOf<String, String>()
    private var userIsDone = false

    /** Undispatched, because the keyboard is about to draw itself, and the model can use that time. */
    private fun prepare(): Deferred<Boolean> = scope.async(start = CoroutineStart.UNDISPATCHED) {
        try {
            model?.prepareCleanup()
            model != null
        } catch (_: ApiException) {
            false
        }
    }

    /** A passage that the model is working on or has finished. [isLikely] says that it probably needs a change. */
    private class Cleaning(val result: Deferred<String>, val isLikely: Boolean)

    /** Starts on everything in [text] that is complete. After a pause that is all of it. */
    fun heard(text: String, paused: Boolean) {
        val all = split(text)
        latest = all
        start(if (paused && model?.writesAhead == true) all else all.dropLast(1), keep = all)
    }

    /**
     * The user has said everything. From here on the model only works on what is worth waiting for, which
     * also leaves the processor to the last words that are still being transcribed. [onText] gets all that
     * is certain already. In a long dictation that is nearly everything.
     */
    fun hurry(surroundings: Surroundings?, onText: (String) -> Unit) {
        userIsDone = true
        for ((key, cleaning) in passages.toMap()) {
            if (cleaning.result.isCompleted || (cleaning.isLikely && ready.isCompleted)) continue
            cleaning.result.cancel()
            passages.remove(key)
        }
        if (!names.isCompleted) return
        val certain = mutableListOf<String>()
        for (passage in latest.dropLast(UNCERTAIN)) {
            val text = readyText(passage) ?: break
            typed[keyOf(passage)] = text
            certain += text
        }
        if (certain.isNotEmpty()) onText(write(certain, surroundings, isWhole = false))
    }

    /**
     * The text to type for all that was said, into the field with these [surroundings]. [onText] gets the
     * beginning of it when the rest takes a moment.
     */
    suspend fun finish(text: String, surroundings: Surroundings?, onText: (String) -> Unit): String {
        val all = split(text)
        names.join()
        userIsDone = true
        start(all, keep = all)
        val done = mutableListOf<String>()
        withTimeoutOrNull(LIMIT_MS) {
            for (passage in all) {
                done += readyText(passage) ?: run {
                    // Only before a wait, because an app can take a while for every piece of text.
                    if (done.isNotEmpty()) onText(write(done, surroundings, isWhole = false))
                    passages.getValue(keyOf(passage)).result.await()
                }
            }
        }
        stop()
        return write(done + all.drop(done.size), surroundings, isWhole = true)
    }

    /** What will be typed for a [passage], or null when that is worth waiting for. */
    @OptIn(ExperimentalCoroutinesApi::class) // For getCompleted.
    private fun readyText(passage: String): String? {
        val key = keyOf(passage)
        val cleaning = passages[key]
        return typed[key] ?: when {
            cleaning == null -> passage
            cleaning.result.isCompleted -> cleaning.result.getCompleted()
            // A model that is still loading can take seconds. Dictation without one does not wait either.
            else -> passage.takeUnless { cleaning.isLikely && ready.isCompleted }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // For getCompleted.
    private fun write(passages: List<String>, surroundings: Surroundings?, isWhole: Boolean): String {
        val names = names.getCompleted()
        val written = tone.apply(passages.joinToString(" "), names, capitals, isWhole)
        // Formal starts its sentences with a capital in every field.
        return if (surroundings == null) written else Capitals.fit(written, surroundings, tone != Tone.FORMAL, names)
    }

    fun stop() {
        ready.cancel()
        passages.values.forEach { it.result.cancel() }
        passages.clear()
    }

    private fun split(text: String) = if (removesFillers) Passages.split(Corrections.apply(Fillers.remove(text))) else listOf(text)

    private fun keyOf(passage: String) = passage.filter(Char::isLetterOrDigit).lowercase()

    private fun start(wanted: List<String>, keep: List<String>) {
        val current = keep.map(::keyOf).toSet()
        // The model warms up the phone, which slows down Parakeet. In a long dictation it only does what matters.
        val isLong = keep.sumOf(String::length) > LONG
        passages.keys.filterNot(current::contains).forEach { passages.remove(it)?.result?.cancel() }
        for (passage in wanted) {
            val key = keyOf(passage)
            val isLikely = Edits.areLikely(passage)
            if (model == null || key in passages || (userIsDone && !(isLikely && ready.isCompleted)) || (isLong && !isLikely)) continue
            passages[key] = Cleaning(scope.async { cleanUp(passage) }, isLikely)
        }
    }

    private suspend fun cleanUp(passage: String): String {
        if (model == null) return passage
        val words = passage.count { it == ' ' } + 1
        val isWorthIt = if (Edits.areLikely(passage)) words >= SHORTEST_CORRECTED else words >= SHORTEST && model.writesAhead
        if (!isWorthIt || !ready.await()) return passage
        val proposed = try {
            oneAtATime.withLock { model.cleanUp(passage) }
        } catch (_: ApiException) {
            // It may have crashed, and then it has to load again.
            ready = prepare()
            return passage
        }
        return Edits.review(passage, proposed, names.await())
    }

    companion object {
        /** In characters, which is about a minute. */
        private const val LONG = 900

        /** So many passages at the end can still change when the last words come in. */
        private const val UNCERTAIN = 2

        /** From the moment the user is done. A long sentence takes about two seconds. */
        const val LIMIT_MS = 4_000L

        /** Numbers of words. There is nothing to clean up in "What do you think?", but there is in "Two, no, three." */
        private const val SHORTEST = 5
        private const val SHORTEST_CORRECTED = 3
    }
}
