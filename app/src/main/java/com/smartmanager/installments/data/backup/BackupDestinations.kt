package com.smartmanager.installments.data.backup

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class StoredBackup(val name: String, val sizeBytes: Long, val modifiedMs: Long)

/** Where encrypted backup files go. Implementations never see plaintext: files are already encrypted. */
interface BackupDestination {
    val label: String
    suspend fun write(name: String, bytes: ByteArray)
    suspend fun read(name: String): ByteArray?
    suspend fun list(): List<StoredBackup>
    suspend fun delete(name: String)
}

const val BACKUP_PREFIX = "smartmanager-backup-"
const val BACKUP_EXT = ".smib"

/** Plain directory (used on Android 8-9 inside the app's own external folder, and as the test double). */
class DirectoryDestination(private val dir: File, override val label: String = "app-folder") : BackupDestination {
    override suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val tmp = File(dir, "$name.part")
        tmp.writeBytes(bytes)
        val target = File(dir, name)
        if (!tmp.renameTo(target)) { target.delete(); check(tmp.renameTo(target)) { "rename failed" } }
    }
    override suspend fun read(name: String): ByteArray? = withContext(Dispatchers.IO) { File(dir, name).takeIf { it.isFile }?.readBytes() }
    override suspend fun list(): List<StoredBackup> = withContext(Dispatchers.IO) {
        dir.listFiles()?.filter { it.isFile && it.name.endsWith(BACKUP_EXT) }?.map { StoredBackup(it.name, it.length(), it.lastModified()) }.orEmpty()
    }
    override suspend fun delete(name: String) { withContext(Dispatchers.IO) { File(dir, name).delete() } }
}

/**
 * Automatic local backups in the public folder Documents/SmartManager Installments/Backups/ (Android 10+, no storage permission:
 * the app only touches files it created). On Android 8-9 the app's own external folder is used (no permission needed either).
 * Limitation: after an uninstall Android 10+ no longer lets the new install list these files; restore picks the file manually.
 */
class LocalDestination private constructor(private val delegate: BackupDestination) : BackupDestination by delegate {
    companion object {
        const val RELATIVE = "Documents/SmartManager Installments/Backups/"
        fun create(context: Context): BackupDestination =
            if (Build.VERSION.SDK_INT >= 29) MediaStoreDestination(context)
            else DirectoryDestination(File(context.getExternalFilesDir("Documents") ?: context.filesDir, "Backups"), "app-external-folder")
    }
}

class MediaStoreDestination(private val context: Context) : BackupDestination {
    override val label = "Documents/SmartManager Installments/Backups"
    private val collection: Uri get() = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    private fun find(name: String): Uri? = context.contentResolver.query(
        collection, arrayOf(MediaStore.MediaColumns._ID),
        "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(name, LocalDestination.RELATIVE), null,
    )?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(collection, c.getLong(0)) else null }

    override suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        find(name)?.let { context.contentResolver.delete(it, null, null) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, LocalDestination.RELATIVE)
        }
        val uri = context.contentResolver.insert(collection, values) ?: error("MediaStore insert failed")
        context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(bytes) }
    }

    override suspend fun read(name: String): ByteArray? = withContext(Dispatchers.IO) {
        find(name)?.let { context.contentResolver.openInputStream(it)?.use { s -> s.readBytes() } }
    }

    override suspend fun list(): List<StoredBackup> = withContext(Dispatchers.IO) {
        val out = ArrayList<StoredBackup>()
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_MODIFIED),
            "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf(LocalDestination.RELATIVE, "%$BACKUP_EXT"), null,
        )?.use { c -> while (c.moveToNext()) out += StoredBackup(c.getString(0), c.getLong(1), c.getLong(2) * 1000) }
        out
    }

    override suspend fun delete(name: String) { withContext(Dispatchers.IO) { find(name)?.let { context.contentResolver.delete(it, null, null) } } }
}

/**
 * A folder the OWNER picked with the system folder picker (Storage Access Framework): Google Drive, Dropbox, OneDrive, USB,
 * SD card… whichever app provides it. The app stores only the folder URI + the persisted permission grant — never a
 * password or OAuth token. Providers behave differently; every write is read back and verified by [BackupManager].
 */
class SafFolderDestination(private val context: Context, private val treeUri: Uri) : BackupDestination {
    override val label = "folder"
    private fun root(): DocumentFile = DocumentFile.fromTreeUri(context, treeUri)?.takeIf { it.exists() && it.canWrite() }
        ?: throw FolderUnavailable()

    override suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val r = root()
        r.findFile(name)?.delete()
        val f = r.createFile("application/octet-stream", name) ?: throw FolderUnavailable()
        context.contentResolver.openOutputStream(f.uri, "wt")?.use { it.write(bytes) } ?: throw FolderUnavailable()
    }
    override suspend fun read(name: String): ByteArray? = withContext(Dispatchers.IO) {
        root().listFiles().firstOrNull { it.name == name }?.let { context.contentResolver.openInputStream(it.uri)?.use { s -> s.readBytes() } }
    }
    override suspend fun list(): List<StoredBackup> = withContext(Dispatchers.IO) {
        root().listFiles().filter { it.isFile && (it.name ?: "").endsWith(BACKUP_EXT) }.map { StoredBackup(it.name!!, it.length(), it.lastModified()) }
    }
    override suspend fun delete(name: String) { withContext(Dispatchers.IO) { root().listFiles().firstOrNull { it.name == name }?.delete() } }
}

/**
 * ONE file the owner created with the system "Save as" picker inside Google Drive, Dropbox, OneDrive or any other storage app.
 * Many cloud apps (Google Drive especially) do not let apps pick a whole FOLDER, but they all support picking a file location, so this
 * is the way that works everywhere. Each backup overwrites that same file with the newest encrypted backup (the file name is ignored).
 */
class SafFileDestination(private val context: Context, private val fileUri: Uri) : BackupDestination {
    override val label = "cloud file"
    override suspend fun write(name: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openOutputStream(fileUri, "wt")?.use { it.write(bytes) } ?: throw FolderUnavailable()
        } catch (e: SecurityException) { throw FolderUnavailable() } catch (e: java.io.FileNotFoundException) { throw FolderUnavailable() }
    }
    override suspend fun read(name: String): ByteArray? = withContext(Dispatchers.IO) {
        try { context.contentResolver.openInputStream(fileUri)?.use { it.readBytes() } } catch (e: Exception) { null }
    }
    override suspend fun list(): List<StoredBackup> = withContext(Dispatchers.IO) {
        val size = runCatching { context.contentResolver.openInputStream(fileUri)?.use { it.readBytes().size.toLong() } }.getOrNull() ?: return@withContext emptyList()
        listOf(StoredBackup(BACKUP_PREFIX + "cloud" + BACKUP_EXT, size, 0L))
    }
    override suspend fun delete(name: String) {}
}

/** The chosen folder is gone, offline, or the permission was revoked. The user must pick a folder again. */
class FolderUnavailable : Exception("backup folder unavailable")
