package com.bestscan.app.data

import com.bestscan.app.util.PageBatchOutcome
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ErrorHandlingTest {

    @Test
    fun lowStorageDetection_identifiesDiskFullErrorsAndNestedCauses() {
        assertTrue(MetadataStore.isLowStorageError(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(MetadataStore.isLowStorageError(IOException("Disk full while saving PDF")))
        assertTrue(
            MetadataStore.isLowStorageError(
                IllegalStateException("Wrapper", IOException("Insufficient storage"))
            )
        )
        assertFalse(MetadataStore.isLowStorageError(IOException("Invalid PDF header")))
        assertFalse(MetadataStore.isLowStorageError(null))
    }

    @Test
    fun pageBatchOutcome_flagsPartialFailureAccurately() {
        val allGood = PageBatchOutcome(totalPages = 3, succeededCount = 3, failedCount = 0)
        assertFalse(allGood.hasPartialFailure)

        val partial = PageBatchOutcome(totalPages = 2, succeededCount = 2, failedCount = 1)
        assertTrue(partial.hasPartialFailure)

        val allFailed = PageBatchOutcome(totalPages = 0, succeededCount = 0, failedCount = 3)
        assertFalse(allFailed.hasPartialFailure)
    }
}
