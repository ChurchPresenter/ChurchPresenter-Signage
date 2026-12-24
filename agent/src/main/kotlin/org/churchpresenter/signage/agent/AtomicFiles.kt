package org.churchpresenter.signage.agent

import kotlinx.serialization.KSerializer
import org.churchpresenter.signage.core.SignageJson
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * JSON files written so a power cut leaves the old file or the new one, never half of one: each write
 * goes to a temporary file beside the target and is renamed over it.
 */
internal object AtomicFiles {
    fun <T> read(file: Path, serializer: KSerializer<T>): T? {
        return try {
            SignageJson.decodeFromString(serializer, unlessInUse { file.readText() })
        } catch (_: NoSuchFileException) {
            null
        } catch (e: IOException) {
            Log.warn("Could not read ${file.name}", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.warn("Ignoring unreadable ${file.name}", e)
            null
        }
    }

    fun <T> write(file: Path, serializer: KSerializer<T>, value: T) {
        val temp = file.resolveSibling(".${file.name}.next")
        temp.writeText(SignageJson.encodeToString(serializer, value))
        move(temp, file)
    }

    fun move(from: Path, to: Path) {
        unlessInUse {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    /**
     * Windows refuses to open or replace a file for the instant another thread has hold of it, so
     * [action] is tried again, up to [IN_USE_TRIES] times, before the refusal is passed on.
     */
    private fun <T> unlessInUse(action: () -> T): T {
        repeat(IN_USE_TRIES - 1) {
            try {
                return action()
            } catch (_: AccessDeniedException) {
                Thread.sleep(IN_USE_PAUSE_MS)
            }
        }
        return action()
    }

    private const val IN_USE_TRIES = 50
    private const val IN_USE_PAUSE_MS = 5L
}
