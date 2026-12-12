package com.smartmanager.installments.data.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class BackupRecord(
    val atMs: Long,
    /** MANUAL, DAILY, CHANGE */
    val trigger: String,
    /** LOCAL, FOLDER */
    val destination: String,
    val name: String,
    val ok: Boolean,
    val verified: Boolean = false,
    val sizeBytes: Long = 0,
    val error: String = "",
)

/** Small JSON log kept next to the app data (not in Room, so no schema migration is needed). Keeps the latest [max] entries. */
class BackupHistory(private val file: File, private val max: Int = 60) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(BackupRecord.serializer())

    @Synchronized fun all(): List<BackupRecord> = try {
        if (file.isFile) json.decodeFromString(serializer, file.readText()) else emptyList()
    } catch (e: Exception) { emptyList() }

    @Synchronized fun add(r: BackupRecord) {
        val next = (listOf(r) + all()).take(max)
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.encodeToString(serializer, next))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }

    fun lastSuccess(): BackupRecord? = all().firstOrNull { it.ok && it.verified }
    fun lastFailure(): BackupRecord? = all().firstOrNull { !it.ok }
}
