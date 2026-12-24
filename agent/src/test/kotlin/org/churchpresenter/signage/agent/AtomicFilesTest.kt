package org.churchpresenter.signage.agent

import kotlinx.serialization.builtins.serializer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalPathApi::class)
class AtomicFilesTest {
    private val root = createTempDirectory("atomic")

    @AfterTest
    fun cleanUp() = root.deleteRecursively()

    /** Windows refuses to replace, or to open, a file for the instant another thread has hold of it. */
    @Test
    fun aFileBeingReadCanStillBeReplacedAndIsNeverReadAsMissing() {
        val file = root.resolve("value.json")
        AtomicFiles.write(file, String.serializer(), "value")
        val writing = AtomicBoolean(true)
        var missed = 0
        val reader = thread {
            while (writing.get()) if (AtomicFiles.read(file, String.serializer()) != "value") missed++
        }
        try {
            repeat(WRITES) { AtomicFiles.write(file, String.serializer(), "value") }
        } finally {
            writing.set(false)
            reader.join()
        }
        assertEquals(0, missed)
    }

    private companion object {
        const val WRITES = 2_000
    }
}
