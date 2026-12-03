package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class KeptTransferTest {

    // The wallet still holds what the estimate built: those bytes are broadcast
    @Test
    fun sameTransactionsAreTheKeptTransfer() {
        checkKept(listOf("aa", "bb"), listOf("aa", "bb"))
    }

    // Another transfer was built since: the estimate the user saw no longer describes it
    @Test
    fun otherTransactionsAreNotTheKeptTransfer() {
        assertExpired(held = listOf("cc"), estimated = listOf("aa"))
    }

    // A wallet opened again, or a send that ended, holds nothing
    @Test
    fun nothingHeldIsNotTheKeptTransfer() {
        assertExpired(held = emptyList(), estimated = listOf("aa"))
    }

    // A split transfer is the same one only with all its transactions in the same order
    @Test
    fun partOfASplitTransferIsNotTheKeptTransfer() {
        assertExpired(held = listOf("aa"), estimated = listOf("aa", "bb"))
    }

    // An estimate without transactions names nothing to send
    @Test
    fun anEstimateWithoutTransactionsNamesNothing() {
        assertExpired(held = emptyList(), estimated = emptyList())
    }

    private fun assertExpired(held: List<String>, estimated: List<String>) {
        val error = assertThrows(TransferNotBuiltException::class.java) { checkKept(held, estimated) }
        assertEquals(SendResult.Reason.EstimateExpired, error.reason)
    }
}
