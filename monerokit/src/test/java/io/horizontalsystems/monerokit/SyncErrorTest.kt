package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.Wallet
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncErrorTest {

    private val buildError = "failed to get output distribution"
    private val syncError = "no connection to daemon"

    @Test
    fun errorOfTheSync_isTheSyncs() {
        val about = statusError(syncError, buildingTransfer = false, transferError = null, sendInProgress = false)

        assertEquals(StatusError.OfTheSync, about)
    }

    @Test
    fun errorLeftByATransferThatWasNotBuilt_isTheTransfers() {
        val about = statusError(buildError, buildingTransfer = false, transferError = buildError, sendInProgress = false)

        assertEquals(StatusError.OfATransfer, about)
    }

    @Test
    fun errorSeenWhileATransferIsBeingBuilt_isTheTransfers() {
        val about = statusError(buildError, buildingTransfer = true, transferError = null, sendInProgress = true)

        assertEquals(StatusError.OfATransfer, about)
    }

    @Test
    fun errorOfTheSyncAfterATransferThatWasNotBuilt_isTheSyncs() {
        val about = statusError(syncError, buildingTransfer = false, transferError = buildError, sendInProgress = false)

        assertEquals(StatusError.OfTheSync, about)
    }

    @Test
    fun errorOfTheSyncDuringASend_isHeldBack() {
        val about = statusError(syncError, buildingTransfer = false, transferError = null, sendInProgress = true)

        assertEquals(StatusError.HeldBack, about)
    }

    // A transfer's error and a daemon that is gone can sit in the same status

    private fun status(connection: Wallet.ConnectionStatus?) = Wallet.Status().apply { connectionStatus = connection }

    @Test
    fun transferErrorIsDropped_theLostConnectionIsNot() {
        val left = withoutTheTransferError(status(Wallet.ConnectionStatus.ConnectionStatus_Disconnected))

        assertEquals(false, left.isOk)
        assertEquals(Wallet.ConnectionStatus.ConnectionStatus_Disconnected, left.connectionStatus)
    }

    @Test
    fun transferErrorIsDropped_aLiveConnectionLeavesTheStatusOk() {
        assertEquals(true, withoutTheTransferError(status(Wallet.ConnectionStatus.ConnectionStatus_Connected)).isOk)
        assertEquals(true, withoutTheTransferError(status(null)).isOk)
    }
}
