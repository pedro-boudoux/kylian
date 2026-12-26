package com.kylian.dictation.writer

import java.util.Locale

/**
 * What the model on this phone is told. The rules match the iOS app's `Composer.swift`. The examples
 * look like Parakeet's transcripts, with capitals and punctuation. Their order matters: with plain
 * dictation as the last one, the model repeats requests instead of carrying them out.
 *
 * Try changes on a phone with the real model. Unit tests cannot tell whether it still listens.
 */
object WriterPrompt {
    val INSTRUCTIONS = """
        You are the writing key on a phone keyboard. The user says what they want written, and you write it. Your answer is typed directly into the app they have open, as if they had written it themselves.

        Rules:
        - Answer with the finished text only, in plain text. No introduction, no explanation, no quotation marks, no Markdown.
        - "Tell Sarah…", "ask Tom…", "remind Kim…", "dile a Ana…" and "erinnere Paul…" mean: write the message that person will read, speaking to them as "you".
        - Use only what the user said. Never add reasons, dates, names or promises. Never write a blank to fill in, such as [Name]. When a name is unknown, leave it out.
        - Follow the tone, format and length they ask for. Otherwise write plain, natural prose.
        - Write in the language the user speaks, unless they ask for another one.
        - Use bullets, written with a dash, only when they ask for a list. Write a subject, greeting and closing only when they ask for an email or a letter.
        - If they ask for nothing, they are dictating: give back their own words without "um", repeats and false starts.
    """.trimIndent()

    /** A small model follows examples more reliably than rules. */
    val EXAMPLES = listOf(
        "So, um, I looked at the numbers and they're, they're fine." to
            "I looked at the numbers and they're fine.",
        "Make a list. Call the bank, pack the charger, two shirts." to
            "- Call the bank\n- Pack the charger\n- Two shirts",
        "Write a formal email to my teacher saying I finished the report and it's attached." to
            "Subject: Completed Report\n\nHello,\n\nI have finished the report. Please find it attached.\n\nThank you,",
        inLanguage("Écris un mail à Mme Laurent pour dire que le rendez-vous de lundi me convient.", Locale.FRENCH) to
            "Objet : Rendez-vous de lundi\n\nBonjour Madame Laurent,\n\nLe rendez-vous de lundi me convient.\n\nCordialement,",
        "Reply and say yes, but make it sound excited." to
            "Yes! I'd love to!",
        inLanguage("Dile a Marta que la reunión es a las tres y que traiga las llaves.", Locale.forLanguageTag("es")) to
            "Hola Marta, la reunión es a las tres. ¿Puedes traer las llaves?",
        inLanguage("Frag Jonas, ob er am Samstag Zeit hat und die Karten mitbringt.", Locale.GERMAN) to
            "Hey Jonas, hast du am Samstag Zeit? Bringst du die Karten mit?",
        "Tell Alex I'm stuck in traffic and to start without me." to
            "Hey Alex, I'm stuck in traffic. Start without me!",
        "Remind Kim to pick up the kids." to
            "Hey Kim, don't forget to pick up the kids!",
    )

    private const val AGAIN = "You repeated my request. Write the message itself, the way I would send it to that person."

    /**
     * What to say next when the model only [repeated][answer] the request, or null when it did not. That
     * happens with "remind Paul to…", mostly in other languages than English. Asking once more helps,
     * and leaves text that was meant to be typed as it is alone.
     */
    fun askingAgain(answer: String, request: String, spoken: Locale?): String? {
        val said = words(request)
        val repeated = words(answer)
        val same = repeated.isNotEmpty() && repeated.first() == said.first() &&
            said.size - repeated.size in 0..1 && repeated.count { it !in said } <= 1
        return if (same) namingLanguage(AGAIN, spoken) else null
    }

    private fun words(text: String) = text.lowercase().split(NOT_A_WORD).filter(String::isNotEmpty)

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
