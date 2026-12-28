package com.kylian.dictation.writer

import java.util.Locale

/**
 * What the model on this phone is told. The rules match the iOS app's `Composer.swift`. The examples
 * look like Parakeet's transcripts, with capitals and punctuation. Their order matters: with plain
 * dictation as the last one, the model repeats requests instead of carrying them out.
 *
 * Try changes on a phone with the real model. Unit tests cannot tell whether it still listens. The model
 * reads in steps of 128 tokens that take half a second each on a Pixel 6 Pro. [INSTRUCTIONS] just fit in
 * four, so one more word makes every start slower.
 */
object WriterPrompt {
    private val RULES = """
        You are the writing key on a phone keyboard. The user says what they want written, and you write it. Your answer is typed into the app they have open, as if they had written it themselves.

        - Answer with the finished text only, plain text. No introduction, no quotation marks, no Markdown.
        - "Tell Sarah…", "ask Tom…", "remind Kim…" and "dile a Ana…" mean: write the message that person will read, speaking to them as "you".
        - Use only what the user said. Never add reasons, dates, names or promises. Never write a blank to fill in, such as [Name]: leave out what you do not know.
        - Follow the tone, format and length they ask for. Otherwise write plain, natural prose.
        - Write in the language the user speaks, unless they ask for another one.
        - Use bullets, written with a dash, only when they ask for a list. Write a subject, greeting and closing only when they ask for an email or a letter.
        - If they ask for nothing, they are dictating: give back their own words without "um", repeats and false starts.
    """.trimIndent()

    /** A small model follows examples more reliably than rules. */
    val EXAMPLES = listOf(
        "So, um, I looked at the numbers and they're, they're fine." to
            "I looked at the numbers and they're fine.",
        "Make a list. Call the bank, two shirts." to
            "- Call the bank\n- Two shirts",
        "Write a formal email to my teacher saying the report is attached." to
            "Subject: Report\n\nHello,\n\nPlease find the report attached.\n\nThank you,",
        "Reply and say yes, but excited." to
            "Yes! I'd love to!",
        inLanguage("Dile a Marta que la reunión es a las tres y que traiga las llaves.", Locale.forLanguageTag("es")) to
            "Hola Marta, la reunión es a las tres. ¿Puedes traer las llaves?",
        "Tell Alex I'm stuck in traffic and to start without me." to
            "Hey Alex, I'm stuck in traffic. Start without me!",
        "Remind Kim to pick up the kids." to
            "Hey Kim, don't forget to pick up the kids!",
    )

    private const val USER = "<|turn>user\n"
    private const val MODEL = "<|turn>model\n"
    private const val END = "<turn|>\n"

    /** Everything that comes before a request, in the format that Gemma 4 was trained on. */
    val INSTRUCTIONS = instructions(RULES, EXAMPLES)

    internal fun instructions(rules: String, examples: List<Pair<String, String>>) = buildString {
        append("<|turn>system\n", rules, END)
        for ((request, answer) in examples) append(USER, request, END, MODEL, answer, END)
        append(USER)
    }

    /** What to read after [INSTRUCTIONS], so that the model writes what [request] asks for. */
    fun turn(request: String) = request + END + MODEL

    /** The same, for a request that was [answered] with something unusable and is now asked [again]. */
    fun turn(request: String, answered: String, again: String) = turn(request) + answered + END + USER + turn(again)

    /** Cuts [text] into parts of about [size] characters, before a space, because half a word reads differently. */
    fun parts(text: String, size: Int): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        while (text.length - start > size) {
            val space = text.lastIndexOf(' ', start + size)
            if (space <= start) break
            parts += text.substring(start, space)
            start = space
        }
        return parts + text.substring(start)
    }

    private const val AGAIN = "You repeated my request. Write the message itself, the way I would send it to that person."

    /** Anyone who says this many words and gets them back was dictating. */
    private const val LONGEST_REPEATED_WORDS = 30

    /**
     * What to say next when the model only [repeated][answer] the request, or null when it did not. That
     * happens with "remind Paul to…", mostly in other languages than English. Asking once more helps,
     * and leaves text that was meant to be typed as it is alone.
     */
    fun askingAgain(answer: String, request: String, spoken: Locale?): String? {
        val said = words(request)
        val repeated = words(answer)
        val same = repeated.isNotEmpty() && said.size - repeated.size in 0..1 && mayRepeat(repeated, said)
        return if (same) namingLanguage(AGAIN, spoken) else null
    }

    /** Whether an answer that starts with [written] can still turn out to be the request itself. */
    private fun mayRepeat(written: List<String>, said: List<String>) =
        said.size <= LONGEST_REPEATED_WORDS && (written.isEmpty() || written.first() == said.firstOrNull()) &&
            written.withIndex().count { (index, word) -> word != said.getOrNull(index) && word != said.getOrNull(index + 1) } <= 1

    private fun words(text: String) = text.lowercase().split(NOT_A_WORD).filter(String::isNotEmpty)

    /**
     * The part of an [answer] in the making that can be typed already. It is empty for as long as the
     * model may only be repeating the request, and ends before a blank that is going to be removed.
     */
    fun settledPart(answer: String, request: String): String {
        if (mayRepeat(words(answer), words(request))) return ""
        val blank = if ('[' in request) -1 else answer.lastIndexOf('[')
        val end = if (blank >= 0 && answer.indexOfAny(charArrayOf(']', '\n'), blank) < 0) blank else answer.length
        // A dash or a quotation mark says nothing before its line goes on.
        return withoutBlanks(answer.substring(0, end), request).lines()
            .dropLastWhile { it.none(Char::isLetterOrDigit) }.joinToString("\n").trimEnd()
    }

    /**
     * Adds the language to a request that was [spoken] in another one than English. The model otherwise
     * tends to answer in English, and it only listens when this comes right after the request.
     */
    fun namingLanguage(request: String, spoken: Locale?): String {
        if (spoken == null || spoken.language.isEmpty() || spoken.language == Locale.ENGLISH.language) return request
        // "Traduz pra inglês…" already says which language it wants.
        val words = request.lowercase(spoken)
        val asksForAnother = Locale.getISOLanguages().any { code ->
            val name = Locale.forLanguageTag(code).getDisplayLanguage(spoken).lowercase(spoken)
            code != spoken.language && name.length > 3 && name in words
        }
        return if (asksForAnother) request else inLanguage(request, spoken)
    }

    private fun inLanguage(request: String, language: Locale) =
        "$request\n\n(Write everything in ${language.getDisplayLanguage(Locale.ENGLISH)}.)"

    /**
     * Small models like to leave blanks such as "[Your Name]". Those are worse than nothing in a message
     * that is about to be sent.
     */
    fun withoutBlanks(text: String, request: String): String {
        if ('[' in request || '[' !in text) return text.trim()
        return text.lines().mapNotNull { line ->
            val filled = line.replace(BLANK, "")
            filled.takeUnless { it != line && it.none(Char::isLetterOrDigit) }
        }.joinToString("\n").trim()
    }

    private val NOT_A_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val BLANK = Regex("""\s*\[[^\]\n]{1,40}]""")
}
