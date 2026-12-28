package de.cekay.mertenknx.logging

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LogFilesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val name = "knx-bus-20261228-155000.txt"

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent) = requireNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))

    private fun read(uri: Uri): ByteArray = requireNotNull(resolver.openInputStream(uri)).use { it.readBytes() }

    @Test
    fun shareGrantsOnlyReadAccessToSeparateUtf8Snapshots() {
        val text = "Marke −\nKüche 20,5 °C → 1/2/3\n"
        val send = LogFiles.share(context, name, text)
        val first = stream(send)
        val second = stream(LogFiles.share(context, name, "Neu"))
        try {
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags)
            assertEquals("content", first.scheme)
            assertEquals("${context.packageName}.fileprovider", first.authority)
            assertEquals(first, requireNotNull(send.clipData).getItemAt(0).uri)
            assertFalse(send.hasExtra(Intent.EXTRA_TEXT))
            assertEquals("text/plain", resolver.getType(first))
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
            requireNotNull(resolver.query(first, columns, null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals(name, it.getString(0))
            }
            assertNotEquals(first, second)
            assertArrayEquals(text.toByteArray(Charsets.UTF_8), read(first))
            assertArrayEquals("Neu".toByteArray(), read(second))
        } finally {
            resolver.delete(first, null, null)
            resolver.delete(second, null, null)
        }
    }

    @Test
    fun documentWriteTruncatesAndRejectsBadDestinations() {
        // Use the owning app's provider to exercise Android streams without external storage.
        val uri = stream(LogFiles.share(context, name, "Langer alter Text".repeat(12)))
        val text = "Taster −\n19,0 °C"
        try {
            LogFiles.write(context, uri, text)
            assertArrayEquals(text.toByteArray(Charsets.UTF_8), read(uri))
            assertTrue(runCatching { LogFiles.write(context, Uri.EMPTY, text) }.isFailure)
            assertTrue(runCatching { LogFiles.share(context, "../ota/file.txt", text) }.isFailure)
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
