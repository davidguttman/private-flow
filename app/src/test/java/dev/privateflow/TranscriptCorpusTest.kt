package dev.privateflow

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt-in: run cleanup over real dictated text (one message per line) and write every change for review.
 *  ./gradlew :app:testDebugUnitTest --tests '*TranscriptCorpusTest*' -Dcorpus.in=FILE -Dcorpus.out=FILE */
class TranscriptCorpusTest {
    @Test fun dumpChanges() {
        val input = System.getProperty("corpus.in")?.let(::File)
        assumeTrue(input != null && input.exists())
        val out = StringBuilder()
        var changed = 0
        input!!.readLines().filter { it.isNotBlank() }.forEach { line ->
            val cleaned = TranscriptCleanup.clean(line, true)
            if (cleaned != line) { changed++; out.append("- ").append(line).append('\n').append("+ ").append(cleaned).append("\n\n") }
        }
        File(System.getProperty("corpus.out")!!).writeText("changed $changed\n\n$out")
    }
}
