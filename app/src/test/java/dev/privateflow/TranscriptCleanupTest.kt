package dev.privateflow

import org.junit.Assert.assertEquals
import org.junit.Test

class TranscriptCleanupTest {
    private fun on(s: String) = TranscriptCleanup.clean(s, true)
    private fun off(s: String) = TranscriptCleanup.clean(s, false)

    @Test fun typicalDictation() {
        assertEquals(
            "I mean I wrote this to send notes to the team and yeah, it's pretty handy.",
            on("I mean I wrote this to send, you know, notes to the team and Yeah, it's pretty handy."))
    }
    @Test fun hesitations() {
        assertEquals("So I think we should go.", on("Um, so I think we should go."))
        assertEquals("I was thinking we could meet.", on("I was, uh, thinking we could meet."))
        assertEquals("I was thinking we could meet.", on("I was uh thinking we could meet."))
        assertEquals("That's fine.", on("That's fine, um."))
        assertEquals("Okay. Let's do it.", on("Okay. Uh, let's do it."))
        assertEquals("We should ship it.", on("We should, ummm, uh, ship it."))
        assertEquals("Call me later.", on("Uh... call me later."))
        assertEquals("", on("Um."))
        assertEquals("Interesting? Sure.", on("Hmm, interesting? Sure."))
    }
    @Test fun asidesOnlyWhenSetOff() {
        assertEquals("It was fine.", on("It was, you know, fine."))
        assertEquals("It was fine.", on("It was fine, you know."))
        assertEquals("We should go.", on("I mean, we should go."))
        assertEquals("It was huge.", on("It was, like, huge."))
        assertEquals("I mean it.", on("I mean it."))
        assertEquals("I like that idea.", on("I like that idea."))
        assertEquals("Do you know him?", on("Do you know him?"))
        assertEquals("It looks like rain.", on("It looks like rain."))
    }
    @Test fun keepsRealWords() {
        listOf("The umbrella is here.", "Uhura was great.", "Ahead of time.", "Mmm-hmm sounds odd.", "Erm's not a word.", "Uh-huh, sure.")
            .forEach { assertEquals(it, on(it)) }
    }
    @Test fun capitalizationAlwaysFixedButNamesKept() {
        assertEquals("Lunch and yeah, it works.", off("Lunch and Yeah, it works."))
        assertEquals("Ok so the plan is fine.", off("Ok So The plan is fine."))
        assertEquals("Ask Priya and Tom.", off("Ask Priya and Tom."))
        assertEquals("It's done. Yeah, really.", off("It's done. Yeah, really."))
        assertEquals("Then I said hi.", off("Then I said hi."))
        assertEquals("Use the API and OK.", off("Use the API and OK."))
    }
    @Test fun offLeavesFillers() {
        assertEquals("Um, so I think, you know, yes.", off("Um, so I think, you know, yes."))
    }
}
