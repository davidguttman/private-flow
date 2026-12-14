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
    @Test fun onlyTouchesTextAroundRemovals() {
        // Found on real messages: spacing/indentation/punctuation elsewhere must survive untouched.
        assertEquals("Ship it.  \n\n  - item one\n    - nested ,odd spacing .", on("Ship it.  \n\n  - item one\n    - nested ,odd spacing ."))
        assertEquals("Ship it. Then  we test.", on("Ship it.  Um, then  we test."))
        assertEquals("Okay. Let's go.", on("Okay. Um. Let's go."))
        assertEquals("Hi there.", on("Um. Hi there."))
    }
    @Test fun corpusRegressions() {
        // Each case below mirrors a mistake found by running the cleanup over a large set of real dictations.
        val url = "see https://cdn.example.com/a.jpg?ex=6a&is=6b&hm=6f and um that"
        assertEquals("see https://cdn.example.com/a.jpg?ex=6a&is=6b&hm=6f and that", on(url))
        assertEquals("take him to the ER right away", on("take him to the ER right away"))
        assertEquals("version 7Okay, done", on("version 7Okay, done"))
        assertEquals("Bear The Long Road North", on("Bear The Long Road North"))
        assertEquals("And now when I cook dinner", on("And now When I cook dinner"))
        assertEquals("So like if I'm on the train", on("So like If I'm on the train"))
        assertEquals("Yeah, one more thing.", on("Yeah, I mean, one more thing."))
        assertEquals("Well, I think so.", on("Well, I mean, I think so."))
        assertEquals("Hey, yeah, okay, so I think", on("Hey, yeah, um, okay, so I think"))
        assertEquals("we finished the review I'm going to merge it", on("we finished the review, um, I'm going to merge it"))
        assertEquals("a file at ~/um/notes.md", on("a file at ~/um/notes.md"))
    }
    @Test fun offLeavesFillers() {
        assertEquals("Um, so I think, you know, yes.", off("Um, so I think, you know, yes."))
    }
}
