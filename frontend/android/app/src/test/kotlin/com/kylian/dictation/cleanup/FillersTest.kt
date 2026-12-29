package com.kylian.dictation.cleanup

import org.junit.Assert.assertEquals
import org.junit.Test

class FillersTest {
    private fun check(vararg cases: Pair<String, String>) {
        for ((said, wanted) in cases) assertEquals(wanted, Fillers.remove(said))
    }

    @Test
    fun removesFillersWithTheirCommas() = check(
        "Um, so it works." to "So it works.",
        "It was, um, really good." to "It was really good.",
        "My number is, uh, 416 555 0199." to "My number is 416 555 0199.",
        "I'm not sure, um." to "I'm not sure.",
        "It's done, and, ah, they liked it." to "It's done, and they liked it.",
        "Let's meet at 2, um, no, at 3." to "Let's meet at 2, no, at 3.",
        "Um, um, okay. Uh, let's go." to "Okay. Let's go.",
        "Er, the meeting ran long." to "The meeting ran long.",
    )

    @Test
    fun removesWordsThatWereStartedTwice() = check(
        "I was, I was wondering if you, um, if you still have it." to "I was wondering if you still have it.",
        "We're we're working on it." to "We're working on it.",
        "The, the build is on the, uh, the server." to "The build is on the server.",
        "The hotel is? The hotel is full." to "The hotel is full.",
        "He said that, that it's closed." to "He said that it's closed.",
        "Can you, can you send it?" to "Can you send it?",
        "¿Me puedes, me puedes mandar la, eh, la dirección?" to "¿Me puedes mandar la dirección?",
        "Kannst du, äh, kannst du kommen?" to "Kannst du kommen?",
    )

    @Test
    fun keepsWhatIsSaidTwiceOnPurpose() = check(
        "It was very, very cold." to "It was very, very cold.",
        "No, no, it's fine." to "No, no, it's fine.",
        "What is this for? This is new." to "What is this for? This is new.",
        "I know, I know." to "I know, I know.",
        "He had had enough of that that day." to "He had had enough of that that day.",
        "Nous nous voyons demain." to "Nous nous voyons demain.",
        "That's not what I meant, I meant the other one." to "That's not what I meant, I meant the other one.",
        "We should invite Tom, we should invite Tim." to "We should invite Tom, we should invite Tim.",
    )

    @Test
    fun keepsWordsThatOnlyLookLikeFillers() = check(
        "Wir treffen uns um drei Uhr." to "Wir treffen uns um drei Uhr.",
        "Er kommt um acht, um zu essen." to "Er kommt um acht, um zu essen.",
        "Um homem e um cão." to "Um homem e um cão.",
        "Nice, eh?" to "Nice, eh?",
        "Hmm." to "Hmm.",
        "Ah, I see." to "Ah, I see.",
    )
}
