package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.TransactionInfo

// An output of a transaction received by the account that sent it
internal data class OwnedOutput(val subaddressIndex: Int, val amount: Long)

// wallet2 books every output that returns to the sending account as change, so a mined
// send to the account's own address nets to zero. The sent amount is only kept in the
// destinations, which a wallet restored from seed (or used on another device) doesn't have.
// Then it can still be read from the account's own outputs of that transaction.
internal object SelfSendRecovery {

    fun needsRecovery(tx: TransactionInfo): Boolean =
        tx.direction == TransactionInfo.Direction.Direction_Out &&
            !tx.isPending &&
            !tx.isFailed &&
            tx.amount == 0L &&
            tx.transfers.isNullOrEmpty()

    // The outputs that were sent, or null when they can't be told from the change.
    // wallet2 sends change to subaddress 0 of the spending account, so:
    // - outputs on other subaddresses are exactly what was sent;
    // - a single output on subaddress 0 is a send to the primary address with no change;
    // - several outputs on subaddress 0 mean something was sent there besides the change,
    //   and they can't be told apart, so nothing is guessed, even with other subaddresses.
    fun sentOutputs(outputs: List<OwnedOutput>): List<OwnedOutput>? {
        val paid = outputs.filter { it.amount > 0 }
        if (paid.count { it.subaddressIndex == 0 } > 1) return null
        val toSubaddresses = paid.filter { it.subaddressIndex != 0 }

        val sent = when {
            toSubaddresses.isNotEmpty() -> toSubaddresses
            paid.size == 1 -> paid
            else -> return null
        }

        return sent
            .groupBy { it.subaddressIndex }
            .map { (index, list) -> OwnedOutput(index, list.sumOf { it.amount }) }
            .sortedBy { it.subaddressIndex }
    }
}
