package app.pagedrop.share

import android.net.TestUri
import app.pagedrop.data.SendFormatSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareHandlerUriTest {
    @Test
    fun onlyContentUrisAreAcceptedFromShareIntents() {
        assertTrue(ShareHandler.isAcceptedShareUri(TestUri("content://com.example.files/book.epub")))
        assertTrue(ShareHandler.isAcceptedShareUri(TestUri("CONTENT://x/y", scheme = "CONTENT")))
    }

    @Test
    fun fileAndOtherSchemesAreRejected() {
        assertFalse(ShareHandler.isAcceptedShareUri(TestUri("file:///data/data/app.pagedrop/shared_prefs/x.xml", scheme = "file")))
        assertFalse(ShareHandler.isAcceptedShareUri(TestUri("https://example.com/a.epub", scheme = "https")))
        assertFalse(ShareHandler.isAcceptedShareUri(TestUri("/sdcard/book.epub", scheme = null)))
        assertFalse(ShareHandler.isAcceptedShareUri(null))
    }

    @Test
    fun sharedFilesFollowTheSendFormatSetting() {
        listOf("EPUB", "PDF", "TXT").forEach {
            assertTrue(it, ShareHandler.shouldConvertShared(it, SendFormatSetting.CONVERT))
            assertFalse(it, ShareHandler.shouldConvertShared(it, SendFormatSetting.KEEP_ORIGINAL))
        }
    }

    @Test
    fun kindleFormatsAndUnconvertibleFilesAreNeverConverted() {
        listOf("MOBI", "AZW3", "AZW", "PRC", "CBZ").forEach {
            assertFalse(it, ShareHandler.shouldConvertShared(it, SendFormatSetting.CONVERT))
        }
    }
}

class ShareHandlerClassifyTest {
    private val a = TestUri("content://x/a.epub")
    private val b = TestUri("content://x/b.epub")

    @Test
    fun oneFileOpensTheAddSheetEvenWhenSentAsMultiple() {
        // android.net.Uri.equals is a stub in unit tests, so compare by identity.
        val share = ShareHandler.classify(listOf(a), null)
        assertTrue(share is ShareHandler.Share.File && share.uri === a)
    }

    @Test
    fun severalFilesAreOneShare() {
        val share = ShareHandler.classify(listOf(a, b), "ignored text")
        assertTrue(share is ShareHandler.Share.Files && share.uris.size == 2 && share.uris[0] === a && share.uris[1] === b)
    }

    @Test
    fun aLinkInSharedTextGoesToSendArticle() {
        assertEquals(
            ShareHandler.Share.Link("https://example.com/story"),
            ShareHandler.classify(emptyList(), "Great read: https://example.com/story via @someone"),
        )
        assertEquals("http://example.com/a", ShareHandler.firstWebLink("(http://example.com/a)"))
        assertNull(ShareHandler.firstWebLink("ftp://example.com and httpd"))
    }

    @Test
    fun plainTextBecomesANote() {
        assertEquals(ShareHandler.Share.Text("Buy milk"), ShareHandler.classify(emptyList(), "Buy milk"))
        assertNull(ShareHandler.classify(emptyList(), "  "))
        assertNull(ShareHandler.classify(emptyList(), null))
    }

    @Test
    fun failuresNameTheFileInPlainWords() {
        val msg = ShareHandler.failureMessage("Dune.epub", java.io.FileNotFoundException("/proc/self/fd/42"))
        assertEquals("Dune.epub: PageDrop couldn't open it. Try sharing it again.", msg)
        val unknown = ShareHandler.failureMessage(null, IllegalStateException("boom"))
        assertTrue(unknown, unknown.startsWith("A shared file: "))
        assertFalse(unknown.contains("boom"))
        assertFalse(ShareHandler.failureMessage("x.cbr", IllegalStateException("CBR files cannot be converted to MOBI")).contains("MOBI"))
    }

    @Test
    fun noteTitleUsesTheFirstLine() {
        assertEquals("Shopping list", ShareHandler.noteTitle("\n  Shopping list\nmilk"))
        assertEquals("Shared note", ShareHandler.noteTitle("   "))
        assertTrue(ShareHandler.noteTitle("word ".repeat(30)).endsWith("…"))
    }
}
