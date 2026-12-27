package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.WalletManager
import java.io.File
import java.security.SecureRandom

/**
 * The files a watch-only wallet and the wallet that holds its spend key pass each other. The
 * engine has no other way to hand these over. None of them holds the spend key.
 */
internal class SigningFiles(private val dir: File) {
    /** The outputs the watch-only wallet has seen: what the other wallet makes key images of. */
    val outputs = File(dir, "outputs")

    /** The transfer as the watch-only wallet built it. */
    val unsigned = File(dir, "unsigned")

    /** The transfer signed, with the key images of the wallet's outputs. */
    val signed = File(dir, "signed")

    val keyImages = File(dir, "key-images")

    fun prepare() {
        delete()
        check(dir.mkdirs() || dir.isDirectory) { "No directory for the transfer: $dir" }
    }

    fun delete() {
        dir.deleteRecursively()
    }
}

/** What only the spend key can do for a watch-only wallet. Each gives null when done, else why not. */
internal interface SpendKeyHolder {
    /** Signs [SigningFiles.unsigned] into [SigningFiles.signed]; takes [SigningFiles.outputs] first. */
    fun sign(files: SigningFiles): String?

    /** Writes the key images of [SigningFiles.outputs] to [SigningFiles.keyImages]. */
    fun exportKeyImages(files: SigningFiles): String?
}

/**
 * The wallet that holds the spend key, for the length of one call. It is made from the keys in
 * memory and closed again: with no path the engine writes no keys file and no cache, so the
 * spend key reaches no file. It never asks a daemon.
 *
 * The key goes to the engine as text, and the engine keeps its own copy while the wallet is
 * open, so the caller wiping [spendKey] afterwards is the best that can be done here.
 */
internal class SigningWallet(
    private val address: String,
    private val viewKey: String,
    private val spendKey: ByteArray,
    private val manager: WalletManager = WalletManager.getInstance(),
) : SpendKeyHolder {

    override fun sign(files: SigningFiles): String? = withWallet { wallet ->
        // The transfer names its inputs by their place among the wallet's outputs
        if (!wallet.importOutputs(files.outputs.path)) return@withWallet wallet.error("The outputs were not taken")
        wallet.signUnsignedTx(files.unsigned.path, files.signed.path)
    }

    override fun exportKeyImages(files: SigningFiles): String? = withWallet { wallet ->
        when {
            !wallet.importOutputs(files.outputs.path) -> wallet.error("The outputs were not taken")
            !wallet.exportKeyImages(files.keyImages.path, true) -> wallet.error("The key images were not made")
            else -> null
        }
    }

    private fun withWallet(call: (Wallet) -> String?): String? {
        val wallet = manager.createWalletInMemory(randomPassword(), address, viewKey, spendKey.toHex())
        try {
            val status = wallet.status
            if (!status.isOk) return "The signing wallet was not made: ${status.errorString}"
            return call(wallet)
        } finally {
            manager.close(wallet)
        }
    }

    private fun Wallet.error(what: String) = "$what: ${status.errorString}"

    // The engine encrypts the keys it holds in memory with it; nothing is ever opened with it
    private fun randomPassword() = ByteArray(32).also(SecureRandom()::nextBytes).toHex()
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** The calls a signed send makes on the open watch-only wallet. Each gives null when done, else why not. */
internal interface WatchWallet {
    /** Writes the built transfer, unsigned, to [file]. */
    fun commitUnsigned(file: File): String?

    fun exportOutputs(file: File): String?

    /** Hands the signed transfer to the daemon. */
    fun submit(file: File): String?

    /** The ids of the wallet's own transfers that are out and not in a block yet. */
    fun pendingSentIds(): Set<String>
}

/**
 * One transfer of a watch-only wallet on its way out: signed once with the spend key, then
 * handed to as many daemons as the send goes through. A daemon that has it already answers
 * that it took it, as for a transfer the wallet signed itself.
 */
internal class SignedSend(
    private val files: SigningFiles,
    private val spendKey: SpendKeyHolder,
) {
    private var signed = false
    private var pendingBefore: Set<String> = emptySet()

    fun broadcast(wallet: WatchWallet): Broadcast {
        if (!signed) {
            // Nothing can be out before the first submit, so each failure here is a refusal
            sign(wallet)?.let { return Broadcast.Refused(Broadcast.Why.Rejected, "Send Transaction failed: $it") }
            pendingBefore = wallet.pendingSentIds()
            signed = true
        }

        // The engine does not say which transaction it handed over, so it is not known here
        // when the daemon gives no answer
        wallet.submit(files.signed)?.let { return broadcastFailure(it, hash = null) }

        // The signature is part of what the id is made of, so the id is first known to the
        // watch-only wallet when the transfer is out: it is the one that was not pending before
        val sent = wallet.pendingSentIds() - pendingBefore
        return Broadcast.Taken(sent.firstOrNull().orEmpty())
    }

    private fun sign(wallet: WatchWallet): String? =
        wallet.commitUnsigned(files.unsigned)
            ?: wallet.exportOutputs(files.outputs)
            ?: spendKey.sign(files)
}
