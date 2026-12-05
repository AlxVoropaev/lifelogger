package com.lifelogger.app

import android.system.Os
import android.util.AtomicFile
import com.lifelogger.storage.syncDirectory
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Publication succeeded, but crash durability could not be confirmed. Keep the sources. */
internal class PublishedWriteException(cause: Exception) : IOException(cause)

/** Keep reading legacy AtomicFile files, but propagate all failures when publishing new data. */
internal fun <T> AtomicFile.writeChecked(write: (FileOutputStream) -> T): T {
    val destination = baseFile
    val directory = requireNotNull(destination.parentFile)
    val temporary = File.createTempFile(".${destination.name}-", ".tmp", directory)
    try {
        val result = FileOutputStream(temporary).use { output ->
            write(output).also { output.fd.sync() }
        }
        val legacyBackup = File(destination.path + ".bak")
        if (legacyBackup.exists()) Os.rename(legacyBackup.path, destination.path)
        Os.rename(temporary.path, destination.path)
        try {
            syncDirectory(directory)
        } catch (error: Exception) {
            throw PublishedWriteException(error)
        }
        return result
    } finally {
        temporary.delete()
    }
}
