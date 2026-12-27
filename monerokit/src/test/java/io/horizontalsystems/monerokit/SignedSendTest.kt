package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SignedSendTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val files by lazy { SigningFiles(File(folder.root, "signing")).also { it.prepare() } }

    // A watch-only wallet that does what it is asked, unless told to fail a step
    private class Wallet : WatchWallet {
        val calls = mutableListOf<String>()
        var commitError: String? = null
        var exportError: String? = null
        val submitAnswers = ArrayDeque<String?>()
        var pending = setOf<String>()
        var sentId: String? = "tx-new"

        override fun commitUnsigned(file: File): String? {
            calls += "commit"
            return commitError
        }

        override fun exportOutputs(file: File): String? {
            calls += "outputs"
            return exportError
        }

        override fun submit(file: File): String? {
            calls += "submit"
            val error = if (submitAnswers.isEmpty()) null else submitAnswers.removeFirst()
            if (error == null) sentId?.let { pending = pending + it }
            return error
        }

        override fun pendingSentIds(): Set<String> = pending
    }

    private class SpendKey(var signError: String? = null) : SpendKeyHolder {
        var signed = 0

        override fun sign(files: SigningFiles): String? {
            signed++
            return signError
        }

        override fun exportKeyImages(files: SigningFiles): String? = null
    }

    private val wallet = Wallet()
    private val spendKey = SpendKey()
    private val send by lazy { SignedSend(files, spendKey) }

    @Test
    fun theTransferIsWritten_signed_andHandedOver_inThatOrder() {
        val answer = send.broadcast(wallet)

        assertEquals(listOf("commit", "outputs", "submit"), wallet.calls)
        assertEquals(1, spendKey.signed)
        assertEquals(Broadcast.Taken("tx-new"), answer)
    }

    @Test
    fun theIdIsTheTransferThatWasNotPendingBefore() {
        wallet.pending = setOf("tx-old")

        assertEquals(Broadcast.Taken("tx-new"), send.broadcast(wallet))
    }

    @Test
    fun aTransferTheWalletDoesNotList_isOutWithoutAnId() {
        wallet.sentId = null

        assertEquals(Broadcast.Taken(""), send.broadcast(wallet))
    }

    @Test
    fun aTransferThatWasNotWritten_isRefused_andNeitherSignedNorHandedOver() {
        wallet.commitError = "no transaction was built"

        val answer = send.broadcast(wallet)

        assertEquals(Broadcast.Why.Rejected, (answer as Broadcast.Refused).why)
        assertEquals(0, spendKey.signed)
        assertFalse("submit" in wallet.calls)
    }

    @Test
    fun outputsThatWereNotExported_refuseTheTransfer() {
        wallet.exportError = "failed"

        val answer = send.broadcast(wallet)

        assertTrue(answer is Broadcast.Refused)
        assertEquals(0, spendKey.signed)
        assertFalse("submit" in wallet.calls)
    }

    @Test
    fun aTransferThatWasNotSigned_isRefused_andNotHandedOver() {
        spendKey.signError = "Failed to load unsigned transactions"

        val answer = send.broadcast(wallet)

        assertEquals(Broadcast.Why.Rejected, (answer as Broadcast.Refused).why)
        assertTrue(answer.message.contains("Failed to load unsigned transactions"))
        assertFalse("submit" in wallet.calls)
    }

    @Test
    fun aDaemonThatGaveNoAnswer_leavesOpenWhetherTheTransferIsOut() {
        wallet.submitAnswers += "no connection to daemon"

        val answer = send.broadcast(wallet)

        assertEquals(Broadcast.Unanswered(null, "Send Transaction failed: no connection to daemon"), answer)
    }

    @Test
    fun aDaemonThatTurnedTheTransferDown_refusesIt() {
        wallet.submitAnswers += "transaction <abc> was rejected by daemon with status: Failed"

        assertEquals(Broadcast.Why.Rejected, (send.broadcast(wallet) as Broadcast.Refused).why)
    }

    @Test
    fun theSameTransferGoesToTheNextDaemon_signedOnce() {
        wallet.submitAnswers += "daemon is busy"

        val first = send.broadcast(wallet)
        val second = send.broadcast(wallet)

        assertEquals(Broadcast.Why.DaemonBusy, (first as Broadcast.Refused).why)
        assertEquals(Broadcast.Taken("tx-new"), second)
        assertEquals(1, spendKey.signed)
        assertEquals(listOf("commit", "outputs", "submit", "submit"), wallet.calls)
    }

    @Test
    fun aTransferThatWasNotSigned_isSignedOnTheNextTry() {
        spendKey.signError = "failed"
        send.broadcast(wallet)
        spendKey.signError = null

        assertEquals(Broadcast.Taken("tx-new"), send.broadcast(wallet))
        assertEquals(2, spendKey.signed)
    }

    @Test
    fun theFilesOfATransfer_areGoneAfterIt() {
        files.unsigned.writeText("unsigned")
        files.signed.writeText("signed")
        files.outputs.writeText("outputs")
        files.keyImages.writeText("key images")

        files.delete()

        assertFalse(File(folder.root, "signing").exists())
    }

    @Test
    fun whatAnEarlierTransferLeft_isGoneBeforeTheNext() {
        files.signed.writeText("of an earlier transfer")

        files.prepare()

        assertFalse(files.signed.exists())
        assertTrue(File(folder.root, "signing").isDirectory)
    }

    @Test
    fun aKeyIsPassedOnAsLowercaseHex() {
        assertEquals("00017f80ff", byteArrayOf(0, 1, 127, -128, -1).toHex())
    }
}
