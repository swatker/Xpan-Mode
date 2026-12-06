package com.xpanmode.camera

import com.xpanmode.camera.model.AiEnhanceLevel
import com.xpanmode.camera.model.ColorFilter
import com.xpanmode.camera.processing.CaptureJob
import com.xpanmode.camera.processing.CaptureJobStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files

class CaptureJobStoreTest {

    @Test
    fun persistsAndReadsJobsInFifoOrder() {
        val tempDir = Files.createTempDirectory("xpan_job_store_test").toFile()
        try {
            val store = CaptureJobStore(tempDir)
            val job1 = CaptureJob(
                jobId = "job-1",
                mediaUri = "content://media/external/images/media/101",
                framePaths = listOf("C:\\cache\\f1_0.jpg", "C:\\cache\\f1_1.jpg"),
                aiLevel = AiEnhanceLevel.STRONG,
                filter = ColorFilter.CLASSIC,
                xpanCrop = true,
                createdAtMs = 1700000001000L
            )
            val job2 = CaptureJob(
                jobId = "job-2",
                mediaUri = "content://media/external/images/media/102",
                framePaths = listOf("/tmp/f2_0.jpg"),
                aiLevel = AiEnhanceLevel.LIGHT,
                filter = ColorFilter.NATURAL,
                xpanCrop = false,
                createdAtMs = 1700000002000L
            )

            store.enqueue(job1)
            store.enqueue(job2)
            assertEquals(2, store.count())

            // Re-open store from disk to verify persistence
            val reopened = CaptureJobStore(tempDir)
            assertEquals(2, reopened.count())
            assertEquals(job1, reopened.peek())

            reopened.remove("job-1")
            assertEquals(1, reopened.count())
            assertEquals(job2, reopened.peek())

            reopened.remove("job-2")
            assertEquals(0, reopened.count())
            assertNull(reopened.peek())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
