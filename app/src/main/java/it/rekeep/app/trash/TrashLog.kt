package it.rekeep.app.trash

import android.content.Context
import android.util.AtomicFile
import it.rekeep.app.index.IndexedMedia
import it.rekeep.app.index.MediaKind
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class Asked { TRASH, RESTORE }

/** A file that the user sent to the bin from ReKeep, or that the system is being asked to move. */
data class TrashEntry(
    val media: IndexedMedia,
    /** The identical file that stayed, if there was one. */
    val copy: IndexedMedia?,
    /** What was asked to the system. Null once the outcome is known. */
    val asked: Asked?,
)

/** Only MediaStore knows where a file is. This list says which files concern ReKeep, also in a new process. */
internal interface TrashLog {
    suspend fun load(): List<TrashEntry>

    /** Returns when it is written, and fails with an [IOException] otherwise. */
    suspend fun save(entries: List<TrashEntry>)
}

/** One small private file, outside the backups. */
internal class FileTrashLog(context: Context) : TrashLog {
    private val file = AtomicFile(File(context.noBackupFilesDir, NAME))

    override suspend fun load(): List<TrashEntry> = withContext(Dispatchers.IO) {
        val text = try {
            file.readFully().decodeToString()
        } catch (_: FileNotFoundException) {
            return@withContext emptyList()
        }
        // The files of a damaged list are still in the bin of the system, and can be restored from there.
        decodeTrash(text).orEmpty()
    }

    override suspend fun save(entries: List<TrashEntry>) = withContext(Dispatchers.IO) {
        if (entries.isEmpty()) {
            file.delete()
            return@withContext
        }
        val stream = file.startWrite()
        try {
            stream.write(entries.encode().encodeToByteArray())
            file.finishWrite(stream)
        } catch (failure: IOException) {
            file.failWrite(stream)
            throw failure
        }
    }

    internal companion object {
        const val NAME = "trash-log"
    }
}

/** Only the values that are already in the index are written. */
internal fun List<TrashEntry>.encode(): String =
    (listOf("$FORMAT|$size") + map { entry ->
        (listOf(entry.asked) + entry.media.fields() + entry.copy.fields()).joinToString("|") { it?.toString().orEmpty() }
    }).joinToString("\n", postfix = "\n")

/** Null when it cannot be read whole. */
internal fun decodeTrash(text: String): List<TrashEntry>? = try {
    val lines = text.lines().dropLastWhile { it.isEmpty() }
    require(lines.firstOrNull() == "$FORMAT|${lines.size - 1}")
    lines.drop(1).map { line ->
        val fields = line.split('|')
        require(fields.size == 13)
        TrashEntry(
            media = requireNotNull(media(fields.subList(1, 7))),
            copy = media(fields.subList(7, 13)),
            asked = fields[0].takeIf { it.isNotEmpty() }?.let { Asked.valueOf(it) },
        )
    }
} catch (_: IllegalArgumentException) {
    null
}

private fun IndexedMedia?.fields(): List<Any?> =
    if (this == null) List(6) { null } else listOf(volume, id, kind, size, dateModified, generation)

private fun media(fields: List<String>): IndexedMedia? = if (fields[0].isEmpty()) null else IndexedMedia(
    volume = fields[0], id = fields[1].toLong(), kind = MediaKind.valueOf(fields[2]),
    size = fields[3].optionalLong(), dateModified = fields[4].optionalLong(),
    generation = fields[5].optionalLong(), reconciliationToken = "",
)

private fun String.optionalLong(): Long? = if (isEmpty()) null else toLong()

private const val FORMAT = "rekeep-trash-1"
