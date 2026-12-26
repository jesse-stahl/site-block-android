package today.siteblock.android.data

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/**
 * A small text file written atomically (temp + rename, fsynced), so a crash mid-write never corrupts it. A write of
 * the same text this instance last read or wrote is skipped, so unchanged state costs no disk write.
 */
class JsonFile(private val file: File) {
    private val atomic = AtomicFile(file)
    @Volatile private var lastText: String? = null

    /** Contents, or null if the file doesn't exist yet. */
    @Throws(IOException::class)
    fun read(): String? = try {
        atomic.readFully().toString(Charsets.UTF_8).also { lastText = it }
    } catch (e: FileNotFoundException) {
        null
    }

    @Throws(IOException::class)
    fun write(text: String) {
        if (text == lastText) return
        val out = atomic.startWrite()
        try {
            out.write(text.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
            lastText = text
        } catch (e: IOException) {
            atomic.failWrite(out)
            lastText = null
            throw e
        }
    }

    /** Keep a copy of an unreadable file for diagnosis. */
    fun backupTo(name: String) {
        runCatching { file.copyTo(File(file.parentFile, name), overwrite = true) }
    }
}
