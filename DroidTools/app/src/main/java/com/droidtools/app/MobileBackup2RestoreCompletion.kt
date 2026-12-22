package com.droidtools.app

/**
 * Combines the completed raw file-transfer summary with the final
 * MobileBackup2 operation result.
 *
 * This is an offline completion assessor. It does not send protocol messages,
 * write files, reboot, or modify a device.
 */
internal class MobileBackup2RestoreCompletion {
    enum class State { WAITING_FOR_TRANSFER, WAITING_FOR_RESULT, COMPLETE }
    enum class Outcome { SUCCESS, TRANSFER_ERRORS, DEVICE_REJECTED }

    data class Assessment(
        val outcome: Outcome,
        val transfer: MobileBackup2FileTransferProcessor.Summary,
        val operation: MobileBackup2OperationResult.Result
    )

    @Volatile
    var state: State = State.WAITING_FOR_TRANSFER
        private set

    private var transferSummary: MobileBackup2FileTransferProcessor.Summary? = null
    private var finalAssessment: Assessment? = null

    @Synchronized
    fun acceptTransfer(summary: MobileBackup2FileTransferProcessor.Summary) {
        check(state == State.WAITING_FOR_TRANSFER) {
            "Transfer summary can only be accepted once"
        }
        require(summary.recordsRead >= 0) { "Transfer record count cannot be negative" }
        require(summary.filesCompleted >= 0L) { "Completed file count cannot be negative" }
        require(summary.fileDataBytes >= 0L) { "Transferred byte count cannot be negative" }
        require(summary.fileErrors >= 0) { "Transfer error count cannot be negative" }
        transferSummary = summary
        state = State.WAITING_FOR_RESULT
    }

    @Synchronized
    fun acceptOperationResult(
        result: MobileBackup2OperationResult.Result
    ): Assessment {
        check(state == State.WAITING_FOR_RESULT) {
            "Final operation result requires a completed transfer summary"
        }
        val transfer = requireNotNull(transferSummary)
        val outcome = when {
            result.outcome == MobileBackup2OperationResult.Outcome.FAILURE ->
                Outcome.DEVICE_REJECTED
            transfer.fileErrors > 0 -> Outcome.TRANSFER_ERRORS
            else -> Outcome.SUCCESS
        }
        return Assessment(outcome, transfer, result).also {
            finalAssessment = it
            state = State.COMPLETE
        }
    }

    fun assessment(): Assessment? = finalAssessment
}
