package dev.sebastiano.indexino.engine

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MacFseventsWatcherTest {
    @Test
    fun `native stream reports workspace changes`() {
        if (!System.getProperty("os.name").startsWith("Mac")) return
        val workspace = Files.createTempDirectory(Path.of("/tmp"), "indexino-fsevents-")
        val events = AtomicInteger()
        val watcher = MacFseventsWatcher(workspace, { events.incrementAndGet() }, {})
        watcher.use {
            Thread.sleep(STARTUP_SETTLE_MILLIS)
            Files.writeString(workspace.resolve("changed.kt"), "class Changed")
            watcher.flushForTests()
            repeat(WAIT_ATTEMPTS) {
                if (events.get() > 0) return
                Thread.sleep(WAIT_MILLIS)
            }
        }
        val diagnostic =
            "Timed out waiting for FSEvents callback " +
                "(bridge callbacks=${watcher.callbackCountForTests()}, " +
                "id=${watcher.callbackIdForTests()})"
        assertTrue(events.get() > 0, diagnostic)
        workspace.toFile().deleteRecursively()
    }

    @Test
    fun `recent source write and replacement signal early flush without unrelated child hints`() {
        if (!System.getProperty("os.name").startsWith("Mac")) return
        val workspace = Files.createTempDirectory(Path.of("/tmp"), "indexino-hot-file-")
        val source = workspace.resolve("Panel.kt")
        Files.writeString(source, "class Original")
        val signals = AtomicInteger()
        try {
            MacFseventsHotFiles(workspace) { signals.incrementAndGet() }.use { hotFiles ->
                hotFiles.observe(source)
                Thread.sleep(STARTUP_SETTLE_MILLIS)
                Files.writeString(source, "class Edited")
                assertTrue(awaitSignal(signals, 1), "A watched source write did not request a flush")

                Thread.sleep(STARTUP_SETTLE_MILLIS)
                val afterEdit = signals.get()
                Files.writeString(workspace.resolve("Unwatched.kt"), "class Unwatched")
                Thread.sleep(STARTUP_SETTLE_MILLIS)
                assertEquals(afterEdit, signals.get(), "An unrelated child must not flush the stream")

                val replacement = workspace.resolve("Panel.kt.tmp")
                Files.writeString(replacement, "class Replacement")
                Files.move(replacement, source, ATOMIC_MOVE, REPLACE_EXISTING)
                assertTrue(
                    awaitSignal(signals, afterEdit + 1),
                    "Replacing the source inode did not request a flush",
                )

                Thread.sleep(STARTUP_SETTLE_MILLIS)
                val afterReplacement = signals.get()
                Files.writeString(source, "class AfterReplacement")
                assertTrue(
                    awaitSignal(signals, afterReplacement + 1),
                    "The replacement inode was not watched",
                )
            }
        } finally {
            workspace.toFile().deleteRecursively()
        }
    }

    private fun awaitSignal(signals: AtomicInteger, expected: Int): Boolean {
        repeat(WAIT_ATTEMPTS) {
            if (signals.get() >= expected) return true
            Thread.sleep(WAIT_MILLIS)
        }
        return signals.get() >= expected
    }

    private companion object {
        const val WAIT_ATTEMPTS = 100
        const val WAIT_MILLIS = 50L
        const val STARTUP_SETTLE_MILLIS = 250L
    }
}
