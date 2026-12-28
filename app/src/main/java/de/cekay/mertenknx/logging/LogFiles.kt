package de.cekay.mertenknx.logging

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException

/** Blocking I/O. The caller supplies an immutable snapshot and handles destination errors. */
internal object LogFiles {
    private const val MAX_FILES = 16
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private val namePattern = Regex("""[A-Za-z0-9][A-Za-z0-9._-]{0,95}\.txt""")

    fun write(context: Context, uri: Uri, text: String) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank()) {
            "Ungültiges Speicherziel."
        }
        val stream = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("Das gewählte Dokument konnte nicht geöffnet werden.")
        stream.bufferedWriter(Charsets.UTF_8).use { it.write(text) }
    }

    // A previous recipient may still be reading a file with the same display name.
    @Synchronized
    fun share(context: Context, fileName: String, text: String): Intent {
        require(namePattern.matches(fileName) && ".." !in fileName) { "Ungültiger Dateiname." }
        val directory = File(context.cacheDir, "shared-logs")
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Protokollordner nicht verfügbar.")
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        val files = directory.listFiles() ?: throw IOException("Protokollordner nicht lesbar.")
        files.sortedByDescending { it.lastModified() }.forEachIndexed { index, old ->
            if (index >= MAX_FILES - 1 || old.lastModified() < cutoff) old.delete()
        }
        val copy = File.createTempFile("knx-", ".txt", directory)
        try {
            copy.writeText(text, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", copy, fileName)
            return Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(context.contentResolver, fileName, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) {
            copy.delete()
            throw e
        }
    }
}
