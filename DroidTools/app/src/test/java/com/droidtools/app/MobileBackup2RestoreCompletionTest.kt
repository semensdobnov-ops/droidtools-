package com.droidtools.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileBackup2RestoreCompletionTest {
    private fun summary(errors: Int = 0) =
        MobileBackup2FileTransferProcessor.Summary(
            recordsRead = 4,
            filesCompleted = 2,
            fileDataBytes = 1024,
            fileErrors = errors
        )

    private fun result(code: Long = 0L) =
        MobileBackup2OperationResult.Result(code, null, null)

    @Test
    fun completesSuccessfullyOnlyAfterTransferAndDeviceSuccess() {
        val completion = MobileBackup2RestoreCompletion()
        assertEquals(MobileBackup2RestoreCompletion.State.WAITING_FOR_TRANSFER, completion.state)
        completion.acceptTransfer(summary())
        assertEquals(MobileBackup2RestoreCompletion.State.WAITING_FOR_RESULT, completion.state)

        val assessment = completion.acceptOperationResult(result())
        assertEquals(MobileBackup2RestoreCompletion.Outcome.SUCCESS, assessment.outcome)
        assertEquals(MobileBackup2RestoreCompletion.State.COMPLETE, completion.state)
        assertEquals(assessment, completion.assessment())
    }

    @Test
    fun reportsDeviceRejectionSeparatelyFromTransferErrors() {
        val completion = MobileBackup2RestoreCompletion()
        completion.acceptTransfer(summary(errors = 1))
        val assessment = completion.acceptOperationResult(result(code = 17L))

        assertEquals(MobileBackup2RestoreCompletion.Outcome.DEVICE_REJECTED, assessment.outcome)
    }

    @Test
    fun reportsTransferErrorsWhenFinalDeviceResultIsSuccessful() {
        val completion = MobileBackup2RestoreCompletion()
        completion.acceptTransfer(summary(errors = 2))
        val assessment = completion.acceptOperationResult(result())

        assertEquals(MobileBackup2RestoreCompletion.Outcome.TRANSFER_ERRORS, assessment.outcome)
    }

    @Test
    fun rejectsFinalResultBeforeTransferSummary() {
        val completion = MobileBackup2RestoreCompletion()
        assertThrows(IllegalStateException::class.java) {
            completion.acceptOperationResult(result())
        }
        assertNull(completion.assessment())
    }

    @Test
    fun rejectsDuplicateTransferOrFinalResult() {
        val completion = MobileBackup2RestoreCompletion()
        completion.acceptTransfer(summary())
        assertThrows(IllegalStateException::class.java) {
            completion.acceptTransfer(summary())
        }
        completion.acceptOperationResult(result())
        assertThrows(IllegalStateException::class.java) {
            completion.acceptOperationResult(result())
        }
    }

    @Test
    fun rejectsNegativeTransferCounters() {
        val completion = MobileBackup2RestoreCompletion()
        assertThrows(IllegalArgumentException::class.java) {
            completion.acceptTransfer(summary().copy(fileDataBytes = -1L))
        }
        assertEquals(MobileBackup2RestoreCompletion.State.WAITING_FOR_TRANSFER, completion.state)
    }
}
