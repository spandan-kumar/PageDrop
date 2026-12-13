package app.pagedrop.transfer.sftp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendProgressTest {

    @Test
    fun describe_usesPlainWordsForEachStep() {
        assertEquals("Connecting to your Kindle…", SendProgress(SendStep.Connecting, 0, 3).describe())
        assertEquals("Sending 2 of 5: Emma", SendProgress(SendStep.Sending, 1, 5, "Emma").describe())
        assertEquals("Sending: Emma", SendProgress(SendStep.Sending, 0, 1, "Emma").describe())
        assertEquals("Refreshing the Kindle's library…", SendProgress(SendStep.Refreshing, 5, 5).describe())
    }

    @Test
    fun fraction_isUnknownWhileConnecting() {
        assertNull(SendProgress(SendStep.Checking, 0, 3).fraction)
        assertNull(SendProgress(SendStep.Connecting, 0, 3).fraction)
    }

    @Test
    fun fraction_countsBooksAndTheCurrentBooksBytes() {
        assertEquals(0.25f, SendProgress(SendStep.Sending, 0, 2, bytesSent = 50, bytesTotal = 100).fraction!!, 0.001f)
        assertEquals(0.5f, SendProgress(SendStep.Sending, 1, 2).fraction!!, 0.001f)
        assertEquals(1f, SendProgress(SendStep.Finishing, 2, 2).fraction!!, 0.001f)
    }

    @Test
    fun byteCounter_reportsAtMostOncePerPercent() {
        val reports = mutableListOf<Long>()
        val counter = KindleSftpClient.ByteCounter(1000) { reports += it }
        repeat(100) { counter.count(1) } // 100 bytes in 1-byte steps = 10 percent
        assertEquals(11, reports.size) // the first byte (0%), then once each for 1%..10%
        assertTrue(reports.last() == 100L)
    }
}
