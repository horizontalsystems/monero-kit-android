package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.TransactionInfo
import io.horizontalsystems.monerokit.model.Transfer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfSendRecoveryTest {

    private fun out(index: Int, amount: Long) = OwnedOutput(index, amount)

    private fun tx(
        direction: TransactionInfo.Direction = TransactionInfo.Direction.Direction_Out,
        amount: Long = 0,
        pending: Boolean = false,
        failed: Boolean = false,
        transfers: List<Transfer>? = null,
    ) = TransactionInfo(
        direction.ordinal, pending, failed, amount, 30_000_000, 100, "hash", 0, "", 0, 0, 10, 0, "", transfers
    )

    @Test
    fun sendToSubaddress_withChange_isTheSubaddressOutput() {
        val sent = SelfSendRecovery.sentOutputs(listOf(out(0, 700_000_000_000), out(3, 1_000_000_000_000)))

        assertEquals(listOf(out(3, 1_000_000_000_000)), sent)
    }

    @Test
    fun sendToSubaddress_withoutChange_isTheSubaddressOutput() {
        assertEquals(listOf(out(2, 500_000_000_000)), SelfSendRecovery.sentOutputs(listOf(out(2, 500_000_000_000))))
    }

    @Test
    fun outputsOnSeveralSubaddresses_areSummedPerSubaddress() {
        val sent = SelfSendRecovery.sentOutputs(
            listOf(out(5, 200_000_000_000), out(0, 100_000_000_000), out(2, 300_000_000_000), out(5, 400_000_000_000))
        )

        assertEquals(listOf(out(2, 300_000_000_000), out(5, 600_000_000_000)), sent)
    }

    @Test
    fun singleOutputOnPrimaryAddress_isASweepToSelf() {
        assertEquals(listOf(out(0, 900_000_000_000)), SelfSendRecovery.sentOutputs(listOf(out(0, 900_000_000_000))))
    }

    @Test
    fun severalOutputsOnPrimaryAddress_cantBeTold() {
        assertNull(SelfSendRecovery.sentOutputs(listOf(out(0, 1_000_000_000_000), out(0, 700_000_000_000))))
    }

    @Test
    fun sendToPrimaryAndSubaddress_withChange_cantBeTold() {
        // 1 XMR to the primary address and 2 XMR to subaddress 3, with 0.7 XMR change
        assertNull(
            SelfSendRecovery.sentOutputs(
                listOf(out(0, 1_000_000_000_000), out(3, 2_000_000_000_000), out(0, 700_000_000_000))
            )
        )
    }

    @Test
    fun noOutputs_cantBeTold() {
        assertNull(SelfSendRecovery.sentOutputs(emptyList()))
    }

    @Test
    fun zeroAmountOutputs_areIgnored() {
        assertEquals(
            listOf(out(0, 900_000_000_000)),
            SelfSendRecovery.sentOutputs(listOf(out(0, 900_000_000_000), out(0, 0)))
        )
        assertEquals(listOf(out(0, 900_000_000_000)), SelfSendRecovery.sentOutputs(listOf(out(0, 900_000_000_000), out(4, 0))))
    }

    @Test
    fun withTransfers_copiesTheTransaction_andLeavesTheOriginal() {
        val original = tx().apply {
            txKey = "key"
            notes = "note"
            address = "addr"
        }
        val transfers = listOf(Transfer(60_000_000_000, "8sub"))

        val copy = SelfSendRecovery.withTransfers(original, transfers)

        assertNull(original.transfers)
        assertEquals(transfers, copy.transfers)
        assertEquals(original.direction, copy.direction)
        assertEquals(original.hash, copy.hash)
        assertEquals(original.amount, copy.amount)
        assertEquals(original.fee, copy.fee)
        assertEquals(original.blockheight, copy.blockheight)
        assertEquals(original.accountIndex, copy.accountIndex)
        assertEquals(original.confirmations, copy.confirmations)
        assertEquals("key", copy.txKey)
        assertEquals("note", copy.notes)
        assertEquals("addr", copy.address)
        assertFalse(SelfSendRecovery.needsRecovery(copy))
    }

    @Test
    fun minedZeroAmountSendWithoutDestinations_needsRecovery() {
        assertTrue(SelfSendRecovery.needsRecovery(tx()))
        assertTrue(SelfSendRecovery.needsRecovery(tx(transfers = emptyList())))
    }

    @Test
    fun otherTransactions_dontNeedRecovery() {
        assertFalse(SelfSendRecovery.needsRecovery(tx(transfers = listOf(Transfer(1_000_000_000_000, "addr")))))
        assertFalse(SelfSendRecovery.needsRecovery(tx(amount = 1_000_000_000_000)))
        assertFalse(SelfSendRecovery.needsRecovery(tx(pending = true)))
        assertFalse(SelfSendRecovery.needsRecovery(tx(failed = true)))
        assertFalse(SelfSendRecovery.needsRecovery(tx(direction = TransactionInfo.Direction.Direction_In)))
    }
}
