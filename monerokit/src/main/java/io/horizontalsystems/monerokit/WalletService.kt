package io.horizontalsystems.monerokit

import android.content.Context
import android.util.Log
import com.google.common.net.HostAndPort
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.TransactionInfo
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.Wallet.Status
import io.horizontalsystems.monerokit.model.WalletListener
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import io.horizontalsystems.monerokit.util.NetCipherHelper
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock

class WalletService(private val context: Context) {

    companion object {
        var running: Boolean = false
        private const val STATUS_UPDATE_INTERVAL = 120_000L // 120s

        // How long stop() waits for a call that is inside the wallet before it closes anyway
        private const val CLOSE_WAIT_SECONDS = 60L
    }

    private var observer: Observer? = null
    private var listener: MyWalletListener? = null
    private val pendingSave = AtomicBoolean(false)

    private var daemonHeight: Long = 0
    private var lastDaemonStatusUpdate: Long = 0
    private var connectionStatus: Wallet.ConnectionStatus = Wallet.ConnectionStatus.ConnectionStatus_Disconnected

    // The ids of the transfer that is built and not yet out, kept over repeated broadcasts. A
    // transfer the wallet had to split has several, and the wallet drops each one a daemon took
    private var builtTxIds: List<String> = emptyList()
    private var broadcastTried = false

    // Held, shared, by every call that uses the open wallet outside the monitor: a send, a fee
    // estimate, a reconnect. stop() takes it alone before it closes the wallet, so the wallet
    // is never freed under a call that is still inside it
    private val walletUse = ReentrantReadWriteLock()

    // Set while stop() waits for those calls: no new one begins
    @Volatile
    private var closing = false

    // Null when the wallet is closed or being closed
    private inline fun <T> usingWallet(call: (Wallet) -> T): T? {
        if (closing) return null
        val lock = walletUse.readLock()
        lock.lock()
        try {
            val wallet = wallet?.takeUnless { closing } ?: return null
            return call(wallet)
        } finally {
            lock.unlock()
        }
    }

    /**
     * Runs a read or a local change on the open wallet, so stop() doesn't free the wallet under
     * it. Null when the wallet is closed or being closed.
     */
    internal fun <T> withOpenWallet(call: (Wallet) -> T): T? = usingWallet(call)

    // The wallet has one status for all its calls, so a transfer that was not built leaves
    // its error where the sync callback reads it. These two tell that error from the sync's own
    @Volatile
    private var buildingTransfer = false

    @Volatile
    private var transferError: String? = null

    private val sendsInProgress = AtomicInteger()

    // start() asks the daemon while it holds the monitor, so what lets go of it comes without
    // the monitor. This lock is what keeps the wallet open under that call instead
    private val startLock = Any()
    private var starts = 0

    // The number of the init that is asking its daemon, 0 when none is: a start's, or that of
    // a daemon change
    private var startAsking = 0
    private var askingIsAStart = false

    /** Whether the last start was let go of by [cutStartShort]. It left no open wallet. */
    @Volatile
    var startCutShort = false
        private set

    // True while changeDaemon() has the wallet's daemon requests fail. A sync round that ends
    // then failed by the kit's doing, not the daemon's
    @Volatile
    private var daemonRequestsCut = false

    /**
     * Runs a send or a fee estimate. While one runs, a failed sync round is not reported: the
     * call moves the wallet off a daemon that fails, and the next round tells where it stands.
     */
    internal suspend fun <T> duringSend(call: suspend () -> T): T {
        sendsInProgress.incrementAndGet()
        try {
            return call()
        } finally {
            sendsInProgress.decrementAndGet()
        }
    }

    var wallet: Wallet? = null
        private set

    interface Observer {
        fun onRefreshed(wallet: Wallet, fullStatus: Status, full: Boolean): Boolean
        fun onInitialWalletState(wallet: Wallet, balance: Balance, txs: List<TransactionInfo?>?)
    }

    fun setObserver(obs: Observer?) {
        observer = obs
    }

    fun getDaemonHeight(): Long = daemonHeight
    fun getConnectionStatus(): Wallet.ConnectionStatus = connectionStatus

    @Synchronized
    fun start(wallet: Wallet, trustNode: Boolean): Status? {
        running = true
        this.wallet = wallet

        synchronized(startLock) {
            startCutShort = false
            startAsking = ++starts
            askingIsAStart = true
        }
        val walletStatus = try {
            initWallet(wallet, trustNode)
            wallet.fullStatus
        } finally {
            // the wallet may be closed from here on, so no cutStartShort() gets to it any more
            synchronized(startLock) { startAsking = 0 }
        }

        // One that came after the daemon had answered still stands: who cut it goes on as
        // if no wallet were open
        if (startCutShort || !walletStatus.isOk) {
            stop()
            return walletStatus
        }

        listener = MyWalletListener().apply { start() }
        return walletStatus
    }

    /** The start or daemon change that is asking its daemon now, if one is. */
    internal fun startAskingDaemon(): Int? = synchronized(startLock) { startAsking.takeIf { it != 0 } }

    /**
     * Lets go of a start or a daemon change that waits for its daemon. A start ends as a failed
     * one and leaves no open wallet; a daemon change goes on without its daemon's answer. A
     * daemon that takes the request and never answers it keeps the call, and with it the
     * monitor, until the request times out minutes later.
     *
     * Not synchronized, for that reason. init() lets daemon requests through again, so a
     * call that comes before it is lost: the caller repeats it for as long as it is true.
     *
     * @param start what [startAskingDaemon] gave.
     * @return whether that call is still asking its daemon.
     */
    internal fun cutStartShort(start: Int): Boolean = synchronized(startLock) {
        if (startAsking != start) return false
        if (askingIsAStart) startCutShort = true
        wallet?.interruptDaemon()
        true
    }

    fun requestSave() {
        pendingSave.set(true)
    }

    @Synchronized
    fun stop() {
        setObserver(null)
        listener?.stop()    // pauseRefresh() (no new iterations); listener freed later in close()
        wallet?.stopSync()  // interrupt the in-flight refresh so it releases the lock fast
        // stopSync() is only seen between two daemon requests. A request the daemon never
        // answers holds the refresh lock until it times out, minutes later, and the save
        // and the close below would wait for it. This makes it fail now. The wallet is
        // still open here, and nothing closes it but this method.
        wallet?.interruptDaemon()

        // A send, a fee estimate or a reconnect may be inside the wallet, without the monitor.
        // No new one begins, and the ones under way are waited for: their daemon requests
        // fail now, so what is left of them is short. Closing under them would free the wallet
        // they are using.
        closing = true
        val alone = walletUse.writeLock()
        val waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLOSE_WAIT_SECONDS)
        var held = alone.tryLock()
        while (!held && System.nanoTime() < waitUntil) {
            // a reconnect lets the daemon requests through again
            wallet?.interruptDaemon()
            held = alone.tryLock(50, TimeUnit.MILLISECONDS)
        }
        if (!held) Log.e("WalletService", "stop: a call is still inside the wallet after $CLOSE_WAIT_SECONDS s")
        try {
            if (pendingSave.getAndSet(false)) {
                // storeBlocking() acquires the native refresh lock — now free since the
                // refresh was interrupted — so the save never races refresh mutation.
                wallet?.storeBlocking()
            }
            wallet?.close()
            wallet = null
            listener = null
            running = false
        } finally {
            if (held) alone.unlock()
            closing = false
        }
    }

    fun openWallet(walletName: String, walletPassword: String): Wallet? {
        val path = Helper.getWalletFile(context, walletName).absolutePath
        val walletMgr = WalletManager.getInstance()

        return if (walletMgr.walletExists(path)) {
            val wallet = walletMgr.openWallet(path, walletPassword)
            val status = wallet.status
            if (!status.isOk) {
                // The caller rebuilds the wallet from its seed after this, so this line is all
                // that is left to tell why
                Log.e("WalletService", "openWallet: the wallet did not open: ${status.errorString}")
                walletMgr.close(wallet)
                null
            } else {
                try {
                    wallet.refreshHistory()
                    observer?.onInitialWalletState(wallet, Balance(wallet.balanceAll, wallet.unlockedBalanceAll), wallet.history.all)
                } catch (err: Throwable) {
                    Log.e("WalletService", "error in onInitialWalletState", err)
                }
                this.wallet = wallet
                wallet
            }
        } else {
            null
        }
    }

    private fun initWallet(wallet: Wallet, trustNode: Boolean) {
        initKeepingScanStart(wallet)
        wallet.setTrustedDaemon(trustNode)
    }

    /**
     * init() with the height the wallet scans from left as it was.
     *
     * The engine takes a wallet that has a cache file and no block in it for one that was just
     * made, and init() then moves its scan start to the height of a daemon that is synced. A
     * wallet gets to be that way when it is saved before its first block has come in, and what
     * lies between its birthday and that daemon height would never be scanned: a wallet told
     * synced, with funds and history missing. The keys file still has the birthday, so nothing
     * would bring them back. The kit opens no wallet that is to start from the daemon's height.
     *
     * The sync is not running when this is called, so its next round reads the height put back.
     */
    private fun initKeepingScanStart(wallet: Wallet): Boolean {
        val scanFrom = wallet.restoreHeight
        // init already talks to the daemon, so the proxy has to be in place before it runs
        val initialised = wallet.init(0, currentProxy())
        if (wallet.restoreHeight != scanFrom) {
            Log.w("WalletService", "init moved the scan start from $scanFrom to ${wallet.restoreHeight}; put back")
            wallet.restoreHeight = scanFrom
        }
        return initialised
    }

    internal enum class DaemonChange {
        Moved,

        /** No wallet is open; the daemon is used from the next start. */
        NoWallet,

        /** The open wallet cannot take this daemon; it has to be opened again on it. */
        NeedsReopen,
    }

    /**
     * Moves the open wallet to another daemon. The wallet keeps what it has synced and goes on
     * from there; nothing is closed. This is the call the wallet was initialised with at start,
     * made again with the new address, between two refreshes.
     *
     * It does not wait for the daemon being left. A request that daemon never answers holds
     * the wallet's daemon locks until it times out, three and a half minutes later, and
     * init() takes those locks. So the wallet's daemon requests are made to fail first: the
     * one in flight, and whatever is asked until init() has set the new daemon. A send or a
     * fee estimate that was waiting on the daemon being left sees it as a connection that
     * dropped, which it already answers by moving on.
     */
    @Synchronized
    internal fun changeDaemon(node: NodeInfo, trustNode: Boolean): DaemonChange {
        val wallet = wallet ?: return DaemonChange.NoWallet

        wallet.pauseRefresh()
        try {
            // A daemon without a login takes the previous daemon's away: init() drops the
            // login the wallet holds when it is given none (DaemonLoginTest holds it to that)
            WalletManager.getInstance().setDaemon(node)
            // init() is what lets the requests through again, so nothing that can fail
            // comes between the two
            daemonRequestsCut = true
            wallet.interruptDaemon()
            // A wallet that has synced no block yet asks its new daemon in init(). One that
            // never answers would keep the monitor for minutes, so this can be cut short like
            // a start
            synchronized(startLock) {
                startAsking = ++starts
                askingIsAStart = false
            }
            val initialised = try {
                initKeepingScanStart(wallet)
            } finally {
                synchronized(startLock) { startAsking = 0 }
            }
            if (!initialised) return DaemonChange.NeedsReopen
            wallet.setTrustedDaemon(trustNode)
        } catch (e: RuntimeException) {
            Log.e("WalletService", "changeDaemon failed", e)
            return DaemonChange.NeedsReopen
        } finally {
            daemonRequestsCut = false
            wallet.startRefresh()
        }

        // what is known of the previous daemon says nothing about this one
        lastDaemonStatusUpdate = 0
        listener?.updated = true
        return DaemonChange.Moved
    }

    @Synchronized
    internal fun setTrustedDaemon(trustNode: Boolean) {
        wallet?.setTrustedDaemon(trustNode)
    }

    /**
     * Drops the wallet's daemon connection and opens a new one. epee does not mark a socket
     * the other side closed (recv returns an empty buffer, m_connected stays true), so the
     * wallet would go on using it. setProxy() with the proxy the wallet was opened with is the
     * one exposed call that ends in http client disconnect(); getConnectionStatus() then runs
     * check_connection(), which opens a new socket and invalidates the RPC caches.
     *
     * While an in-app Tor is still reconnecting the JVM proxy points at the blocked port, so
     * this fails closed instead of going out directly.
     *
     * Not synchronized: the connection check can wait for the daemon, and stop() must not
     * wait for it.
     *
     * @return whether the daemon answers.
     */
    internal fun reconnect(): Boolean = usingWallet(::reconnect) ?: false

    private fun reconnect(wallet: Wallet): Boolean =
        try {
            wallet.setProxy(currentProxy())
            wallet.connectionStatus == Wallet.ConnectionStatus.ConnectionStatus_Connected
        } catch (e: RuntimeException) {
            Log.e("WalletService", "reconnect failed", e)
            false
        }

    // Orbot's proxy when it is on, else the JVM SOCKS proxy the in-app Tor installs, else
    // none. Every place that hands wallet2 a proxy must make this same choice, or a
    // reconnect goes out directly while the wallet was opened behind Tor.
    private fun currentProxy(): String = NetCipherHelper.getProxy().ifEmpty { systemSocksProxy() }

    // wallet2 opens its own daemon connections in native code, so the JVM proxy settings an
    // embedded Tor installs only reach it through init, read once when the wallet opens
    private fun systemSocksProxy(): String {
        val host = System.getProperty("socksProxyHost") ?: return ""
        val port = System.getProperty("socksProxyPort") ?: "1080"
        // wallet2 only takes a numeric proxy address, with IPv6 in brackets. Resolving the proxy's
        // own name is fine (only node names must stay with the proxy); if that or the port is bad,
        // the raw value is kept so the wallet fails to connect instead of going out directly
        return try {
            HostAndPort.fromParts(InetAddress.getByName(host).hostAddress, port.toInt()).toString()
        } catch (e: Exception) {
            "$host:$port"
        }
    }

    private fun updateDaemonState(wallet: Wallet, height: Long) {
        val now = System.currentTimeMillis()
        if (height > 0) {
            daemonHeight = height
            connectionStatus = Wallet.ConnectionStatus.ConnectionStatus_Connected
            lastDaemonStatusUpdate = now
        } else if (now - lastDaemonStatusUpdate > STATUS_UPDATE_INTERVAL) {
            lastDaemonStatusUpdate = now
            daemonHeight = wallet.daemonBlockChainHeight
            connectionStatus = if (daemonHeight > 0)
                Wallet.ConnectionStatus.ConnectionStatus_Connected
            else Wallet.ConnectionStatus.ConnectionStatus_Disconnected
        }
    }

    /** Wallet listener handling blockchain updates */
    private inner class MyWalletListener : WalletListener {
        var updated = true
        private var lastBlockTime = 0L
        private var lastTxCount = 0

        fun start() {
            val wallet = wallet ?: throw IllegalStateException("No wallet!")
            wallet.setListener(this)
            wallet.startRefresh()
        }

        fun stop() {
            val wallet = wallet ?: return
            wallet.pauseRefresh()
            // Do NOT setListener(null) here: that deletes the native listener
            // while the in-flight refresh thread may still be invoking callbacks
            // on it (use-after-free). Listener teardown is deferred to
            // wallet.close(), which runs after stopSync() has interrupted the
            // refresh, so the listener is freed only once nothing can call it.
        }

        override fun moneySpent(txId: String, amount: Long) {}
        override fun moneyReceived(txId: String, amount: Long) {}
        override fun unconfirmedMoneyReceived(txId: String, amount: Long) {}

        override fun newBlock(height: Long) {
            val wallet = wallet ?: return

            // don't flood with an update for every block ...
            if (lastBlockTime < System.currentTimeMillis() - 2000) {
                lastBlockTime = System.currentTimeMillis()
                if (observer != null) {
                    var fullRefresh = false
                    updateDaemonState(wallet, if (wallet.isSynchronized) height else 0)
                    if (!wallet.isSynchronized) {
                        updated = true
                        // we want to see our transactions as they come in
                        wallet.refreshHistory()
                        val txCount = wallet.getHistory().getCount()
                        if (txCount > lastTxCount) {
                            // update the transaction list only if we have more than before
                            lastTxCount = txCount
                            fullRefresh = true
                        }
                    }
                    observer?.onRefreshed(wallet, Status(), fullRefresh)
                }
            }
        }

        override fun updated() {
            updated = true
        }

        override fun refreshed() {
            val wallet = wallet ?: return

            // A round that ends while changeDaemon() has the daemon requests fail was cut short
            // by it and says nothing about the daemon the wallet is on now. Reading the status
            // asks the daemon, which would keep this thread until the change is over and make
            // it miss the call that starts the next round, the one that tells where the
            // wallet stands
            if (daemonRequestsCut) return

            val walletStatus = wallet.fullStatus
            // the change may have begun while the status was read
            val cutShort = daemonRequestsCut
            if (!walletStatus.isOk) {
                val about = statusError(
                    walletStatus.errorString, buildingTransfer, transferError, sendsInProgress.get() > 0
                )
                when (about) {
                    StatusError.OfTheSync -> {
                        if (!cutShort) observer?.onRefreshed(wallet, walletStatus, false)
                        return
                    }
                    StatusError.HeldBack -> return
                    // The daemon height asked for below clears it once the daemon answers
                    StatusError.OfATransfer -> Unit
                }
            }
            val walletFullStatus = if (walletStatus.isOk) walletStatus else withoutTheTransferError(walletStatus)
            if (!walletFullStatus.isOk) {
                // Under the transfer's error the daemon is gone as well. A send or a fee
                // estimate under way deals with that itself; otherwise it is told
                if (sendsInProgress.get() == 0 && !cutShort) observer?.onRefreshed(wallet, walletFullStatus, false)
                return
            }

            // refreshed() also fires when refresh() was interrupted before reaching
            // the chain tip (e.g. stopSync() during the initial scan). Only mark the
            // wallet synchronized once it has actually scanned up to the daemon
            // height; otherwise a partially-scanned wallet gets flagged "synced"
            // (zero balance / no transactions). setSynchronized() drives
            // Wallet.isSynchronized(), which is the only signal MoneroKit uses to
            // report Synced. Both getters return 0 on error -> treated as not-at-tip.
            val walletHeight = wallet.blockChainHeight
            val daemonHeight = wallet.daemonBlockChainHeight
            if (daemonHeight > 0 && walletHeight >= daemonHeight) {
                wallet.setSynchronized()
            }
            if (updated) {
                updateDaemonState(wallet, daemonHeight)
                wallet.refreshHistory()
                observer?.let {
                    updated = !it.onRefreshed(wallet, walletFullStatus, true)
                }
            }

            // Drain any pending save request. Called from the C++ callback thread,
            // so store() is safe here — the refresh thread is blocked in this callback.
            if (pendingSave.getAndSet(false)) {
                wallet.store()
            }
        }
    }

    /**
     * The fee the wallet works out from what the daemon tells it. A daemon failure is answered
     * with one reconnect and a second try, as in [createTransaction].
     */
    internal fun estimateFee(txData: TxData): Long =
        usingWallet { estimateFee(it, txData) } ?: throw IllegalStateException("Wallet is NULL")

    private fun estimateFee(wallet: Wallet, txData: TxData): Long {
        try {
            return wallet.estimateTransactionFee(txData)
        } catch (e: RuntimeException) {
            if (!isDaemonError(e.message)) throw e
            Log.w("WalletService", "estimateFee: daemon error, reconnecting and retrying: ${e.message}")
            if (!reconnect(wallet)) throw NodeUnreachableException(e.message, e)
        }
        try {
            return wallet.estimateTransactionFee(txData)
        } catch (e: RuntimeException) {
            if (isDaemonError(e.message)) throw NodeUnreachableException(e.message, e)
            throw e
        }
    }

    /**
     * Builds and signs the transaction and keeps it in the wallet. Nothing is sent.
     *
     * @throws NodeUnreachableException when the daemon did not answer what building needs.
     * @throws TransferNotBuiltException for every other reason.
     */
    internal fun createTransaction(txData: TxData) {
        usingWallet { createTransaction(it, txData) }
            ?: throw TransferNotBuiltException(SendResult.Reason.WalletClosed, "Create Transaction failed: Wallet is NULL")
    }

    private fun createTransaction(wallet: Wallet, txData: TxData) {
        builtTxIds = emptyList()
        broadcastTried = false
        val error = try {
            build(wallet, txData) ?: return
        } catch (e: RuntimeException) {
            throw TransferNotBuiltException(SendResult.Reason.Failed, "Create Transaction failed: ${e.message}")
        }
        if (!isDaemonError(error)) throw notBuilt(error)

        // Building a transaction is the first thing after the fee estimate (served from
        // wallet2's 30 s caches) that talks to the node again, so a daemon connection the
        // node or the network dropped in the meantime is noticed only here: the first RPC
        // fails ("internal error: Failed to get earliest fork height") and wallet2 gives up.
        // Behind the in-app Tor this is the common case: Tor sleeps while the app is in the
        // background and reconnects on return, closing every stream the wallet had. While
        // Tor is still reconnecting the retry fails closed (see reconnect()); the adapter
        // reopens the wallet on the new SOCKS port once Tor reports Connected.
        Log.w("WalletService", "createTransaction: daemon error, reconnecting and retrying: $error")
        if (!reconnect(wallet)) {
            throw NodeUnreachableException("Create Transaction failed: node is unreachable ($error)")
        }

        val retryError = try {
            build(wallet, txData) ?: return
        } catch (e: RuntimeException) {
            throw TransferNotBuiltException(SendResult.Reason.Failed, "Create Transaction failed: ${e.message}")
        }
        if (isDaemonError(retryError)) {
            throw NodeUnreachableException("Create Transaction failed: node is not responding ($retryError)")
        }
        throw notBuilt(retryError)
    }

    /**
     * Builds and signs the transfer as [createTransaction] does and keeps it in the wallet for
     * [takeKept]. Nothing is sent. The wallet keeps one built transfer at a time, so the caller
     * holds the kit's send lock.
     *
     * @throws NodeUnreachableException when the daemon did not answer what building needs.
     * @throws TransferNotBuiltException for every other reason.
     */
    internal fun buildAndKeep(txData: TxData): SendAllEstimate {
        createTransaction(txData)
        val estimate = usingWallet { wallet ->
            wallet.pendingTransaction?.let { SendAllEstimate(amount = it.amount, fee = it.fee, transactionIds = it.txIds()) }
        }
        if (estimate == null || estimate.transactionIds.isEmpty()) {
            discardTransaction()
            throw TransferNotBuiltException(SendResult.Reason.WalletClosed, "Create Transaction failed: Wallet is NULL")
        }
        return estimate
    }

    /**
     * Readies the transfer [buildAndKeep] kept for [broadcastTransaction]. Nothing is built.
     *
     * @throws TransferNotBuiltException when the wallet holds another transfer or none.
     */
    internal fun takeKept(transactionIds: List<String>) {
        val held = usingWallet { wallet -> wallet.pendingTransaction?.txIds().orEmpty() }
            ?: throw TransferNotBuiltException(SendResult.Reason.WalletClosed, "Send Transaction failed: Wallet is NULL")
        checkKept(held, transactionIds)
        builtTxIds = emptyList()
        broadcastTried = false
    }

    // Null when the transaction is built; else the wallet's words for why it is not
    private fun build(wallet: Wallet, txData: TxData): String? {
        wallet.disposePendingTransaction()
        txData.createPocketChange(wallet)

        buildingTransfer = true
        try {
            val pendingTransaction = wallet.createTransaction(txData)
            if (pendingTransaction.status === PendingTransaction.Status.Status_Ok) {
                transferError = null
                return null
            }

            val error = pendingTransaction.getErrorString().orEmpty()
            transferError = error
            wallet.disposePendingTransaction()
            return error
        } finally {
            buildingTransfer = false
        }
    }

    private fun notBuilt(error: String) = TransferNotBuiltException(
        if (isInsufficientFunds(error)) SendResult.Reason.InsufficientFunds else SendResult.Reason.Failed,
        "Create Transaction failed: $error"
    )

    /**
     * Hands the built transaction to the wallet's daemon. It can be called again for the same
     * transaction after an answer that is not [Broadcast.Taken], also once the wallet has been
     * moved to another daemon: the wallet keeps the signed transaction until it is taken or
     * [discardTransaction] drops it, and a daemon that has it already answers that it took it.
     */
    internal fun broadcastTransaction(notes: String?): Broadcast =
        usingWallet { broadcastTransaction(it, notes) } ?: walletClosed()

    private fun broadcastTransaction(wallet: Wallet, notes: String?): Broadcast {
        val pendingTransaction = wallet.pendingTransaction
            ?: return Broadcast.Refused(Broadcast.Why.Rejected, "Send Transaction failed: no transaction was built")

        try {
            // A broadcast that failed leaves the status at error for good, so it tells
            // nothing after the first try
            if (!broadcastTried && pendingTransaction.status !== PendingTransaction.Status.Status_Ok) {
                return Broadcast.Refused(
                    Broadcast.Why.Rejected,
                    "Send Transaction failed: ${pendingTransaction.getErrorString()}"
                )
            }
            if (builtTxIds.isEmpty()) builtTxIds = pendingTransaction.txIds()
            broadcastTried = true

            // The wallet drops each transaction the daemon took, and commit() goes on
            // answering false once a try has failed, so none left is what says all are out
            val taken = pendingTransaction.commit("", true) || pendingTransaction.getTxCount() == 0L
            if (!taken) return broadcastFailure(pendingTransaction.getErrorString(), pendingTransaction)
        } catch (e: RuntimeException) {
            Log.e("WalletService", "broadcast failed", e)
            return broadcastFailure(e.message, pendingTransaction)
        }

        // The transaction is out. Nothing that goes wrong from here on may be reported as a
        // failed send, which the caller would answer by sending again.
        val txId = builtTxIds.firstOrNull().orEmpty()
        runCatching {
            wallet.disposePendingTransaction()
            if (!notes.isNullOrEmpty() && txId.isNotEmpty()) {
                wallet.setUserNote(txId, notes)
            }
            wallet.storeBlocking()
        }.onFailure { Log.e("WalletService", "after the broadcast", it) }
        listener?.updated = true
        return Broadcast.Taken(txId)
    }

    /**
     * Hands the built transfer of a watch-only wallet to the daemon, signed by [send]. As
     * [broadcastTransaction], it can be called again for the same transfer, also on another
     * daemon: it is signed once.
     */
    internal fun broadcastSigned(send: SignedSend, notes: String?): Broadcast =
        usingWallet { broadcastSigned(it, send, notes) } ?: walletClosed()

    private fun broadcastSigned(wallet: Wallet, send: SignedSend, notes: String?): Broadcast {
        val answer = try {
            send.broadcast(watchWallet(wallet))
        } catch (e: RuntimeException) {
            Log.e("WalletService", "broadcast failed", e)
            broadcastFailure(e.message, hash = null)
        }
        if (answer !is Broadcast.Taken) return answer

        // The transaction is out. Nothing that goes wrong from here on may be reported as a
        // failed send, which the caller would answer by sending again.
        runCatching {
            wallet.disposePendingTransaction()
            if (!notes.isNullOrEmpty() && answer.hash.isNotEmpty()) {
                wallet.setUserNote(answer.hash, notes)
            }
            wallet.storeBlocking()
        }.onFailure { Log.e("WalletService", "after the broadcast", it) }
        listener?.updated = true
        return answer
    }

    private fun watchWallet(wallet: Wallet) = object : WatchWallet {
        override fun commitUnsigned(file: File): String? {
            val pendingTransaction = wallet.pendingTransaction ?: return "no transaction was built"
            if (pendingTransaction.status !== PendingTransaction.Status.Status_Ok) return pendingTransaction.getErrorString().orEmpty()
            // With a file name the wallet writes the transfer instead of handing it over
            return if (pendingTransaction.commit(file.path, true)) null else pendingTransaction.getErrorString().orEmpty()
        }

        override fun exportOutputs(file: File): String? =
            if (wallet.exportOutputs(file.path, true)) null else wallet.why()

        override fun submit(file: File): String? =
            if (wallet.submitTransaction(file.path)) null else wallet.why()

        override fun pendingSentIds(): Set<String> {
            wallet.refreshHistory()
            return wallet.history.all.orEmpty().filterNotNull()
                .filter { it.isPending && it.direction == TransactionInfo.Direction.Direction_Out }
                .mapNotNull { it.hash }
                .toSet()
        }
    }

    /**
     * Has the open watch-only wallet learn which of its outputs are spent: it sees what comes
     * in, and tells a spent output from an unspent one only by its key image, which takes the
     * spend key to make.
     *
     * The wallet asks its daemon which of the key images are spent, and so shows the daemon
     * that they belong together. The engine allows that for a trusted daemon only, so the
     * daemon is taken as trusted for this one call.
     *
     * @return null when done, else why not.
     */
    internal fun importKeyImages(files: SigningFiles, spendKey: SpendKeyHolder): String? {
        // usingWallet answers null for a closed wallet, so "done" is the empty text in there
        val error = usingWallet { wallet -> importKeyImages(wallet, files, spendKey).orEmpty() } ?: "Wallet is NULL"
        // The reason is the engine's own text and names no key
        if (error.isNotEmpty()) Log.w("WalletService", "key images not taken: $error")
        return error.ifEmpty { null }
    }

    private fun importKeyImages(wallet: Wallet, files: SigningFiles, spendKey: SpendKeyHolder): String? {
        if (!wallet.exportOutputs(files.outputs.path, true)) return wallet.why()
        spendKey.exportKeyImages(files)?.let { return it }

        val trusted = wallet.trustedDaemon()
        wallet.setTrustedDaemon(true)
        try {
            if (!wallet.importKeyImages(files.keyImages.path)) return wallet.why()
        } finally {
            wallet.setTrustedDaemon(trusted)
        }
        runCatching { wallet.storeBlocking() }.onFailure { Log.e("WalletService", "after the key images", it) }
        listener?.updated = true
        return null
    }

    private fun Wallet.why(): String = status.errorString.orEmpty().ifEmpty { "the wallet gave no reason" }

    private fun walletClosed() =
        Broadcast.Refused(Broadcast.Why.WalletClosed, "Send Transaction failed: Wallet is NULL")

    // What is left of the transfer after a broadcast that failed, and what of it is out
    private fun broadcastFailure(error: String?, pendingTransaction: PendingTransaction): Broadcast {
        // if the wallet cannot say, nothing is known to be out and the first id stands for it
        val left = runCatching { pendingTransaction.txIds() }.getOrDefault(builtTxIds.take(1))
        return broadcastFailure(error, left, builtTxIds - left.toSet())
    }

    private fun PendingTransaction.txIds(): List<String> =
        getTxIdsJ().orEmpty().split(',').filter { it.isNotEmpty() }

    internal fun discardTransaction() {
        builtTxIds = emptyList()
        broadcastTried = false
        usingWallet { it.disposePendingTransaction() }
    }
}
