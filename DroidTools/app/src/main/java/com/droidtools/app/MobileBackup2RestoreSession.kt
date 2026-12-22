package com.droidtools.app

/**
 * One-shot MobileBackup2 Restore message exchange over an already-established
 * DeviceLink channel. This does not establish USBMux, Lockdown, or TLS.
 */
internal class MobileBackup2RestoreSession(
    private val channel: DeviceLinkMessageChannel,
    private val targetIdentifier: String,
    private val sourceIdentifier: String,
    private val options: Map<String, *>
) {
    enum class State { NEW, REQUEST_SENT, ACCEPTED, REJECTED, FAILED }

    data class Result(
        val response: MobileBackup2RestoreProtocol.Response,
        val accepted: Boolean
    )

    @Volatile
    var state: State = State.NEW
        private set

    @Synchronized
    fun exchange(): Result {
        check(state == State.NEW) { "Restore session can only be used once" }
        return try {
            val request = MobileBackup2RestoreProtocol.createRestoreRequest(
                targetIdentifier,
                sourceIdentifier,
                options
            )
            channel.sendProcessMessage(request)
            state = State.REQUEST_SENT

            val response = MobileBackup2RestoreProtocol.parseResponse(
                channel.receiveProcessMessage()
            )
            val accepted = response.errorCode == 0L
            state = if (accepted) State.ACCEPTED else State.REJECTED
            Result(response, accepted)
        } catch (failure: Throwable) {
            state = State.FAILED
            throw failure
        }
    }
}
