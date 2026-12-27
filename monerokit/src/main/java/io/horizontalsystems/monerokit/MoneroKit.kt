package io.horizontalsystems.monerokit

import android.content.Context
import android.util.Log
import io.horizontalsystems.monerokit.KitManager.KitState
import io.horizontalsystems.monerokit.storage.MoneroDatabase
import io.horizontalsystems.monerokit.storage.MoneroStorage
import io.horizontalsystems.monerokit.MoneroKit.Companion.MONERO_LEGACY_MNEMONIC_COUNT
import io.horizontalsystems.monerokit.data.MoneroAccount
import io.horizontalsystems.monerokit.data.MoneroOutput
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.data.Subaddress
import io.horizontalsystems.monerokit.util.NodePinger
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.data.UserNotes
import io.horizontalsystems.monerokit.model.CoinsInfo
import io.horizontalsystems.monerokit.model.NetworkType
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.TransactionInfo
import io.horizontalsystems.monerokit.model.Transfer
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.Wallet.ConnectionStatus.ConnectionStatus_Connected
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import io.horizontalsystems.monerokit.util.NetCipherHelper
import io.horizontalsystems.monerokit.util.RestoreHeight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MoneroKit(
    private val context: Context,
    private val seed: Seed,
    private val restoreHeight: Long,
    private val walletId: String,
    private val walletService: WalletService,
    private val storage: MoneroStorage,
    node: String,
    trustNode: Boolean,
    // Other daemons a send may go on through when the wallet's own fails it
    private val fallbackNodes: () -> List<DaemonNode> = { emptyList() },
    // What the wallet's file, which holds its keys, is encrypted with. The app makes it up and
    // keeps it; the kit only passes it on
    private val walletPassword: String = "",
    // The password a wallet made by an earlier version has. Such a wallet is given
    // [walletPassword] the first time it is opened. Null when there is no such wallet
    private val legacyWalletPassword: String? = null,
) : WalletService.Observer {

    private val kitId = UUID.randomUUID().toString()
    private val lifecycleDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val lifecycleScope = CoroutineScope(lifecycleDispatcher + SupervisorJob())
    private var started = false
    private var synced = false

    private val _syncStateFlow = MutableStateFlow<SyncState>(SyncState.NotSynced(SyncError.NotStarted))
    val syncStateFlow = _syncStateFlow.asStateFlow()

    private val _balanceFlow = MutableStateFlow(storage.getBalance() ?: Balance(0, 0))
    val balanceFlow = _balanceFlow.asStateFlow()

    private val _lastBlockUpdatedFlow = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val lastBlockUpdatedFlow = _lastBlockUpdatedFlow.asSharedFlow()

    private val _allTransactionsFlow = MutableStateFlow(storage.getTransactions())
    val allTransactionsFlow: StateFlow<List<TransactionInfo>> = _allTransactionsFlow

    // Destinations of self-sends read from the wallet's own outputs, by transaction hash.
    // An empty list marks a self-send whose amount can't be told, so it isn't read again.
    private val recoveredTransfers = ConcurrentHashMap<String, List<Transfer>>().apply {
        _allTransactionsFlow.value
            .filter { it.direction == TransactionInfo.Direction.Direction_Out && it.amount == 0L && !it.transfers.isNullOrEmpty() }
            .forEach { put(it.hash, it.transfers) }
    }

    // The copy given for a self-send, with the wallet's transaction it was made from
    private val recoveredCopies = ConcurrentHashMap<String, Pair<TransactionInfo, TransactionInfo>>()

    private val _accountsFlow = MutableStateFlow(storage.getAccounts())
    val accountsFlow = _accountsFlow.asStateFlow()

    private var nodeInfo: NodeInfo? = null

    private val _nodeFlow = MutableStateFlow(DaemonNode(node, trustNode))

    /**
     * The daemon the wallet syncs from. It changes when [setNode] is called, and when a send
     * or a fee estimate had to move to one of the fallback daemons.
     */
    val nodeFlow: StateFlow<DaemonNode> = _nodeFlow.asStateFlow()

    private val _openedWithPasswordFlow = MutableStateFlow(false)

    /**
     * True once the wallet has opened with the password given to the kit, a wallet made by an
     * earlier version after it was given that password. From then on no legacy password is
     * needed for it.
     */
    val openedWithPasswordFlow: StateFlow<Boolean> = _openedWithPasswordFlow.asStateFlow()

    // Held while the wallet is given a daemon: at start, and for every change after it
    private val nodeMutex = Mutex()

    // One send at a time: the wallet holds a single built transfer, and a second send would
    // replace it under the first one's broadcast
    private val sendMutex = Mutex()

    // Stops that have been asked for and have not run yet
    private val pendingStops = AtomicInteger()

    // The last start left no open wallet; only another start brings one
    @Volatile
    private var startFailed = false

    val balance: Balance
        get() = _balanceFlow.value

    val lastBlockHeight: Long?
        get() = if (walletService.getConnectionStatus() == ConnectionStatus_Connected)
            walletService.getDaemonHeight()
        else
            null

    fun start() { lifecycleScope.launch { _start() } }
    fun stop() {
        // A start or a daemon change that waits for its daemon keeps the stop waiting. It may
        // only begin to wait after this call, while the wallet is still being opened, so it is
        // watched for until the stop has run
        pendingStops.incrementAndGet()
        lifecycleScope.launch(Dispatchers.IO) {
            while (pendingStops.get() > 0) cutShortWhatAsksTheDaemon()
        }
        lifecycleScope.launch {
            try {
                _stop()
            } finally {
                pendingStops.decrementAndGet()
            }
        }
    }

    // One look for a start or a daemon change that is asking its daemon
    private suspend fun cutShortWhatAsksTheDaemon() {
        walletService.startAskingDaemon()?.let { cutStartShort(it) }
        delay(20)
    }

    // init() lets daemon requests through again, so this goes on until the call has let go
    private suspend fun cutStartShort(start: Int) {
        while (walletService.cutStartShort(start)) delay(20)
    }

    private suspend fun _start() {
        if (started) return
        started = true

        _syncStateFlow.update { SyncState.Connecting(true) }

        var kitState = KitManager.checkAndGetInitialState(kitId)
        while (kitState == KitState.Waiting) {
            delay(1000)
            if (!started) return  // stop() was called while waiting
            kitState = KitManager.checkAndGetState(kitId)
        }

        if (kitState != KitState.Running) return

        // Global lock (shared across ALL kits) taken only here, AFTER the
        // KitManager wait loop, so a concurrent stop() can still flip `started`
        // (polled by the loop above) to break us out of waiting — no deadlock.
        KitManager.lifecycleMutex.withLock {
            if (!started) return  // stop() superseded us before we opened anything
            _syncStateFlow.update { SyncState.Connecting(false) }
            startInternal()
        }
    }

    private suspend fun _stop() {
        if (!started) return
        started = false
        // Same lock _start() uses. _stop is otherwise atomic (stopInternal() is
        // blocking JNI, no suspension), but _start is not — it suspends inside
        // startInternal() (withContext(IO)). Without the lock, this _stop could run
        // in that gap and tear down a wallet mid-open. Holding the lock makes any
        // in-flight startInternal() finish first, then stopInternal() runs on a
        // fully-opened wallet, so close() never frees the daemon SSL context while
        // the wallet's native refresh/long-poll threads are live (X509_STORE_free
        // crash). stopInternal() always runs: every started wallet is stopped, no
        // skipping.
        KitManager.lifecycleMutex.withLock {
            stopInternal()
            KitManager.removeRunning(kitId)
        }
    }

    private suspend fun startInternal(): Boolean = nodeMutex.withLock {
        openAndStart().also { startFailed = !it }
    }

    private suspend fun openAndStart(): Boolean {
        try {
            createWalletIfNotExists()

            walletService.setObserver(this@MoneroKit)
            var wallet = openWallet()

            if (wallet == null || wallet.restoreHeight != restoreHeight) {
                val why = wallet?.let { "its restore height is ${it.restoreHeight}, $restoreHeight is asked for" } ?: "it did not open"
                Log.w("MoneroKit", "the wallet is made again from its seed: $why")
                wallet = recreateAndOpenWallet()
                if (wallet == null) {
                    _syncStateFlow.update { SyncState.NotSynced(SyncError.InvalidNode("Invalid wallet")) }
                    return false
                }
            }
            _openedWithPasswordFlow.value = walletPassword.isNotEmpty()

            val daemon = _nodeFlow.value
            val selectedNode = NodeInfo.fromString(daemon.node)

            if (selectedNode == null) {
                _syncStateFlow.update { SyncState.NotSynced(SyncError.InvalidNode("Invalid node")) }
                return false
            }

            nodeInfo = selectedNode
            WalletManager.getInstance().setDaemon(selectedNode)

            val status = walletService.start(wallet, daemon.trusted)

            // setNode() or stop() let go of a start that waited for its daemon. No wallet is
            // open; what happens next is theirs to say
            if (walletService.startCutShort) return false

            if (status == null || !status.isOk) {
                _syncStateFlow.update { SyncState.NotSynced(SyncError.StartError(status?.toString() ?: "Wallet is NULL")) }
                return false
            }

            // a previous run may have died between freeze and thaw of a coin-controlled
            // send; the kit never freezes outputs durably, so thaw whatever is left over
            runCatching { wallet.thawAllCoins() }
                .onFailure { Log.e("MoneroKit", "thawAllCoins failed", it) }

            return true
        } catch (ex: Exception) {
            _syncStateFlow.update { SyncState.NotSynced(SyncError.StartError(ex.message ?: ex.javaClass.simpleName)) }
            return false
        }
    }

    private suspend fun recreateAndOpenWallet(): Wallet? {
        walletService.stop()
        storage.clearAll()
        deleteWalletFiles(context, walletId)
        createWalletIfNotExists()
        walletService.setObserver(this@MoneroKit)
        return walletService.openWallet(walletId, walletPassword)
    }

    /**
     * Opens the wallet with its password. A wallet that still has the legacy password is given
     * the new one first.
     *
     * Null when neither password opens the file: it is of no use then, and the caller makes the
     * wallet again from its seed. A wallet that opens with the legacy password and could not be
     * given the new one is not that: its file is left as it was and this throws, so the next
     * start tries again.
     */
    private fun openWallet(): Wallet? {
        val change = WalletPasswordChange(keysFile(context, walletId), passwordEngine(context, walletId))

        walletService.openWallet(walletId, walletPassword)?.let {
            change.confirm()
            return it
        }

        val legacyPassword = legacyWalletPassword?.takeIf { it != walletPassword } ?: return null

        return when (change.run(legacyPassword, walletPassword)) {
            WalletPasswordChange.Result.NotOpened -> null
            WalletPasswordChange.Result.Failed -> throw IllegalStateException("The wallet did not take its password")
            WalletPasswordChange.Result.Changed -> {
                val wallet = walletService.openWallet(walletId, walletPassword)
                if (wallet == null) {
                    change.putBack()
                    throw IllegalStateException("The wallet did not open with its password")
                }
                change.confirm()
                Log.i("MoneroKit", "the wallet was given its password")
                wallet
            }
        }
    }

    private fun stopInternal() {
        try {
            walletService.stop()
        } catch (err: Throwable) {
            Log.e("MoneroKit", "error in service.stop()", err)
        }
    }

    fun saveState() {
        walletService.requestSave()
    }

    /**
     * Sends, and says how it ended. A daemon that fails the send is dealt with here: see
     * [SendFlow]. Blocks for seconds on decoy fetching and signing, and for longer on a daemon
     * that does not answer.
     *
     * @param amount in piconero, or [SEND_ALL] to send everything the account can spend (the
     * selected outputs, when [selectedOutputs] is given) less the fee.
     */
    suspend fun send(
        amount: Long,
        address: String,
        memo: String?,
        selectedOutputs: List<String>? = null,
        accountIndex: Int = 0
    ): SendResult = withContext(Dispatchers.IO) {
        val txData = try {
            buildTxData(amount, address, memo, selectedOutputs, accountIndex)
        } catch (e: IllegalStateException) {
            // only a closed wallet is reported this way
            return@withContext SendResult.NotSent(SendResult.Reason.WalletClosed, e.message)
        } catch (e: IllegalArgumentException) {
            return@withContext SendResult.NotSent(SendResult.Reason.Failed, e.message)
        }

        walletService.duringSend {
            sendMutex.withLock {
                SendFlow(
                    build = { walletService.createTransaction(txData) },
                    broadcast = { walletService.broadcastTransaction(memo) },
                    discard = walletService::discardTransaction,
                    currentDaemon = { _nodeFlow.value },
                    otherDaemonsThatAnswer = ::otherDaemonsThatAnswer,
                    moveTo = ::moveForSend,
                    // The one trace of the outcome when the caller was cancelled meanwhile
                    settled = { Log.i("MoneroKit", "send settled: ${it.describe()}") },
                ).run()
            }
        }
    }

    /**
     * Sends from a watch-only wallet, as [send] does from a wallet that holds its spend key.
     * The transfer is built on the watch-only wallet and signed in a wallet that is made from
     * [spendKey] in memory for this call and closed before the transfer goes out. The spend
     * key reaches no file.
     *
     * @param spendKey the wallet's private spend key, 32 bytes. It is the caller's: the kit
     * keeps no reference to it past this call, and the caller wipes it.
     */
    suspend fun send(
        amount: Long,
        address: String,
        memo: String?,
        spendKey: ByteArray,
        selectedOutputs: List<String>? = null,
        accountIndex: Int = 0
    ): SendResult = withContext(Dispatchers.IO) {
        val signer = try {
            spendKeyHolder(spendKey)
        } catch (e: IllegalStateException) {
            return@withContext SendResult.NotSent(SendResult.Reason.Failed, e.message)
        }
        val txData = try {
            buildTxData(amount, address, memo, selectedOutputs, accountIndex)
        } catch (e: IllegalStateException) {
            // only a closed wallet is reported this way
            return@withContext SendResult.NotSent(SendResult.Reason.WalletClosed, e.message)
        } catch (e: IllegalArgumentException) {
            return@withContext SendResult.NotSent(SendResult.Reason.Failed, e.message)
        }

        sendSigned(signer, memo, "send") { walletService.createTransaction(txData) }
    }

    /**
     * Sends the transfer [estimate] describes from a watch-only wallet: as [sendAll], signed
     * as in [send] with a spend key.
     */
    suspend fun sendAll(estimate: SendAllEstimate, memo: String?, spendKey: ByteArray): SendResult = withContext(Dispatchers.IO) {
        val signer = try {
            spendKeyHolder(spendKey)
        } catch (e: IllegalStateException) {
            return@withContext SendResult.NotSent(SendResult.Reason.Failed, e.message)
        }

        sendSigned(signer, memo, "send all") { walletService.takeKept(estimate.transactionIds) }
    }

    private suspend fun sendSigned(signer: SpendKeyHolder, memo: String?, what: String, build: suspend () -> Unit): SendResult =
        walletService.duringSend {
            sendMutex.withLock {
                val files = signingFiles()
                try {
                    files.prepare()
                    val signedSend = SignedSend(files, signer)
                    SendFlow(
                        build = build,
                        broadcast = { walletService.broadcastSigned(signedSend, memo) },
                        discard = walletService::discardTransaction,
                        currentDaemon = { _nodeFlow.value },
                        otherDaemonsThatAnswer = ::otherDaemonsThatAnswer,
                        moveTo = ::moveForSend,
                        settled = { Log.i("MoneroKit", "$what settled: ${it.describe()}") },
                    ).run()
                } catch (e: IllegalStateException) {
                    SendResult.NotSent(SendResult.Reason.Failed, e.message)
                } finally {
                    files.delete()
                }
            }
        }

    /**
     * Has a watch-only wallet learn which of its outputs are spent. It sees what comes in, and
     * tells a spent output from an unspent one only by its key image, which takes the spend
     * key to make: until then its balance counts spent outputs too. A send with a spend key
     * leaves the wallet with the key images of all it has seen so far, so this is needed for a
     * wallet that was synced or rescanned without one, and for what was spent elsewhere.
     *
     * The wallet asks its daemon which of the key images are spent, and so shows the daemon
     * that these outputs belong to one wallet. A wallet that holds its spend key never does.
     *
     * @param spendKey as in [send].
     * @throws IllegalStateException with the reason when the wallet did not take the key images.
     */
    suspend fun importKeyImages(spendKey: ByteArray) = withContext(Dispatchers.IO) {
        val signer = spendKeyHolder(spendKey)
        walletService.duringSend {
            sendMutex.withLock {
                val files = signingFiles()
                try {
                    files.prepare()
                    walletService.importKeyImages(files, signer)?.let { error("The key images were not taken: $it") }
                } finally {
                    files.delete()
                }
            }
        }
    }

    // Under the directory Android leaves out of backups and device transfers
    private fun signingFiles() = signingFiles(context, walletId)

    private fun spendKeyHolder(spendKey: ByteArray): SpendKeyHolder {
        val watchOnly = seed as? Seed.WatchOnly ?: error("The wallet holds its spend key")
        check(spendKey.size == SPEND_KEY_BYTES) { "The spend key is not $SPEND_KEY_BYTES bytes" }
        check(Wallet.isPrivateSpendKeyValid(spendKey.toHex(), watchOnly.address) == null) { "The spend key is not this wallet's" }
        return SigningWallet(watchOnly.address, watchOnly.viewPrivateKey, spendKey)
    }

    private fun SendResult.describe(): String = when (this) {
        is SendResult.Sent -> "sent $transactionHash"
        is SendResult.NotSent -> "not sent ($reason)"
        is SendResult.Unknown -> "unknown, transaction ${transactionHash ?: "not named"}"
    }

    /**
     * Moves the wallet to another daemon. An open wallet stays open and goes on from the
     * height it has. A wallet that cannot take the daemon that way is closed and opened again
     * on it, as is one whose last start failed.
     */
    suspend fun setNode(node: String, trustNode: Boolean) = withContext(Dispatchers.IO) {
        val target = DaemonNode(node, trustNode)
        val info = NodeInfo.fromString(node)

        // A start or a daemon change that waits for the node being left holds nodeMutex for as
        // long as it waits, and may only begin to wait after this call. So it is watched for
        // until the mutex is had. A start cut short leaves no open wallet, and the wallet is
        // opened on the new node below
        val leaving = info != null && target.node != _nodeFlow.value.node
        val reopen = coroutineScope {
            val watch = if (leaving) launch { while (isActive) cutShortWhatAsksTheDaemon() } else null
            try {
                nodeMutex.lock()
            } finally {
                watch?.cancel()
            }
            try {
                changeNode(target, info, trustNode)
            } finally {
                nodeMutex.unlock()
            }
        }
        if (reopen) {
            lifecycleScope.launch {
                if (started) {
                    _stop()
                    _start()
                }
            }
        }
    }

    // With nodeMutex held. Whether the wallet has to be opened again to be on the node
    private fun changeNode(target: DaemonNode, info: NodeInfo?, trustNode: Boolean): Boolean {
        val current = _nodeFlow.value
        if (target == current) return false

        if (info == null) {
            Log.e("MoneroKit", "setNode: not a node: ${target.node.substringAfter('@')}")
            return false
        }

        val change = if (target.node == current.node) {
            walletService.setTrustedDaemon(trustNode)
            WalletService.DaemonChange.Moved
        } else {
            walletService.changeDaemon(info, trustNode)
        }
        _nodeFlow.value = target
        nodeInfo = info
        Log.i("MoneroKit", "setNode: ${info.name} -> $change")

        return when (change) {
            WalletService.DaemonChange.Moved -> false
            WalletService.DaemonChange.NoWallet -> startFailed
            WalletService.DaemonChange.NeedsReopen -> true
        }
    }

    // For a send in progress: the wallet has to be on the daemon when this returns, so a
    // daemon it could only be reopened on is passed over
    private suspend fun moveForSend(target: DaemonNode): Boolean = nodeMutex.withLock {
        if (target.node != _nodeFlow.value.node) {
            val info = NodeInfo.fromString(target.node) ?: return@withLock false
            if (walletService.changeDaemon(info, target.trusted) != WalletService.DaemonChange.Moved) {
                return@withLock false
            }
            _nodeFlow.value = target
            nodeInfo = info
        }
        walletService.reconnect().also { Log.i("MoneroKit", "send: on ${nodeInfo?.name}, answers: $it") }
    }

    // The other daemons the kit may use that are ready for a wallet, fastest first
    private suspend fun otherDaemonsThatAnswer(): List<DaemonNode> {
        val current = _nodeFlow.value.node
        val others = fallbackNodes().filter { it.node != current }.associateBy { it.node }
        if (others.isEmpty()) return emptyList()

        val walletHeight = walletService.withOpenWallet { it.blockChainHeight } ?: 0L
        return daemonsReadyForSend(pingNodes(context, others.keys.toList()), walletHeight)
            .mapNotNull { others[it] }
    }

    fun getUnspentOutputs(accountIndex: Int = 0): List<MoneroOutput> {
        val coins = walletService.withOpenWallet { it.getCoinsInfos(accountIndex, true) } ?: return emptyList()

        return coins
            .filter { it.isKeyImageKnown }
            .map { coin ->
                MoneroOutput(
                    keyImage = coin.keyImage,
                    amount = coin.amount,
                    txHash = coin.txHash,
                    subaddressIndex = coin.addressIndex,
                    blockHeight = coin.blockheight,
                    frozen = coin.isFrozen,
                    unlocked = coin.isUnlocked
                )
            }
    }

    fun createAccount(label: String? = null): MoneroAccount {
        val newIndex = walletService.withOpenWallet { wallet ->
            if (label.isNullOrBlank()) {
                wallet.addAccount()
            } else {
                wallet.addAccount(label)
            }
            walletService.requestSave()
            updateAccounts(wallet)
            wallet.numAccounts - 1
        } ?: throw IllegalStateException("Wallet is NULL")

        return _accountsFlow.value.first { it.index == newIndex }
    }

    fun setAccountLabel(accountIndex: Int, label: String) {
        walletService.withOpenWallet { wallet ->
            wallet.setAccountLabel(accountIndex, label)
            walletService.requestSave()
            updateAccounts(wallet)
        } ?: throw IllegalStateException("Wallet is NULL")
    }

    fun receiveAddress(accountIndex: Int): String {
        val address = walletService.withOpenWallet { wallet ->
            val lastUnusedSubaddress = getSubaddresses(wallet, accountIndex).drop(1).lastOrNull { it.txsCount == 0L }
            lastUnusedSubaddress?.address ?: wallet.getNewSubaddress(accountIndex) ?: ""
        }
        if (address != null) return address

        // before the wallet opens, only the primary account is known to exist;
        // offline fallbacks are limited to it
        if (accountIndex != 0) throw IllegalStateException("Wallet is NULL")
        return if (seed is Seed.WatchOnly) {
            seed.address
        } else {
            getAddress(seed, 0, 1)
        }
    }

    private fun updateAccounts(wallet: Wallet) {
        val accounts = (0 until wallet.numAccounts).map { index ->
            MoneroAccount(
                index = index,
                label = wallet.getAccountLabel(index),
                balance = Balance(wallet.getBalance(index), wallet.getUnlockedBalance(index))
            )
        }
        _accountsFlow.update { accounts }
        storage.updateAccounts(accounts)
    }

    /**
     * The fee for a transfer, worked out from what the daemon tells the wallet. When the daemon
     * fails the wallet moves to a fallback daemon that answers and asks that one.
     */
    suspend fun estimateFee(
        amount: Long,
        address: String,
        memo: String?,
        accountIndex: Int = 0
    ): Long = withContext(Dispatchers.IO) {
        val txData = buildTxData(amount, address, memo, accountIndex = accountIndex)

        try {
            walletService.duringSend {
                DaemonFailover(::otherDaemonsThatAnswer, ::moveForSend).run { walletService.estimateFee(txData) }
            }
        } catch (e: NodeUnreachableException) {
            throw e.cause ?: IllegalStateException(e.message)
        }
    }

    /**
     * Builds and signs the transfer of everything the account can spend (the selected outputs,
     * when [selectedOutputs] is given), less the fee, and says what it comes to. Nothing is sent:
     * the wallet keeps the signed transfer, and [sendAll] broadcasts those same bytes once the
     * user has seen this amount and fee. The fee of a transfer depends on how many outputs it
     * spends, which [estimateFee] does not know (it prices one). Blocks for seconds on decoy
     * fetching and signing, as a send does.
     *
     * The wallet holds one built transfer at a time: building another one (any send, or the next
     * call to this) drops it, and [sendAll] then reports [SendResult.Reason.EstimateExpired].
     *
     * When the daemon fails the wallet moves to a fallback daemon that answers and builds there.
     *
     * @throws IllegalStateException with the wallet's words when the transfer cannot be built,
     * ending in "Wallet is NULL" when the wallet is not open.
     */
    suspend fun estimateSendAll(
        address: String,
        memo: String?,
        selectedOutputs: List<String>? = null,
        accountIndex: Int = 0
    ): SendAllEstimate = withContext(Dispatchers.IO) {
        val txData = try {
            buildTxData(SEND_ALL, address, memo, selectedOutputs, accountIndex)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException(e.message)
        }

        try {
            walletService.duringSend {
                // The wallet holds one built transfer at a time; a send in progress keeps its own
                sendMutex.withLock {
                    DaemonFailover(::otherDaemonsThatAnswer, ::moveForSend).run {
                        walletService.buildAndKeep(txData)
                    }
                }
            }
        } catch (e: NodeUnreachableException) {
            throw IllegalStateException(e.message, e)
        } catch (e: TransferNotBuiltException) {
            throw IllegalStateException(e.message)
        }
    }

    /**
     * Broadcasts the transfer [estimate] describes, as [estimateSendAll] built and signed it, and
     * says how it ended. Nothing is built here: when the wallet no longer holds that transfer the
     * result is [SendResult.NotSent] with [SendResult.Reason.EstimateExpired], and a new estimate
     * is to be shown to the user before sending. A daemon that fails the broadcast is dealt with
     * as in [send].
     */
    suspend fun sendAll(estimate: SendAllEstimate, memo: String?): SendResult = withContext(Dispatchers.IO) {
        walletService.duringSend {
            sendMutex.withLock {
                SendFlow(
                    build = { walletService.takeKept(estimate.transactionIds) },
                    broadcast = { walletService.broadcastTransaction(memo) },
                    discard = walletService::discardTransaction,
                    currentDaemon = { _nodeFlow.value },
                    otherDaemonsThatAnswer = ::otherDaemonsThatAnswer,
                    moveTo = ::moveForSend,
                    settled = { Log.i("MoneroKit", "send all settled: ${it.describe()}") },
                ).run()
            }
        }
    }

    fun getSubaddresses(): List<Subaddress> {
        return getSubaddresses(0)
    }

    fun getSubaddresses(accountIndex: Int): List<Subaddress> {
        walletService.withOpenWallet { getSubaddresses(it, accountIndex) }?.let { return it }

        // before the wallet opens, only the primary account is known to exist;
        // offline fallbacks are limited to it
        if (accountIndex != 0) return emptyList()
        if (seed is Seed.WatchOnly) {
            return listOf(Subaddress(0, 0, seed.address, ""))
        }
        return generateSubaddresses(seed, 0, 2)
    }

    private fun getSubaddresses(wallet: Wallet, accountIndex: Int): List<Subaddress> {
        val list = mutableListOf<Subaddress>()
        for (i in 0..wallet.getNumSubaddresses(accountIndex)) {
            wallet.getSubaddressObjectFor(accountIndex, i)?.let {
                list.add(it)
            }
        }
        return list
    }

    fun getSubaddress(accountIndex: Int, subaddressIndex: Int): Subaddress? {
        return walletService.withOpenWallet { it.getSubaddressObject(accountIndex, subaddressIndex) }
    }

    fun getKeys(): Keys? = walletService.withOpenWallet { wallet ->
        Keys(
            privateSpendKey = wallet.secretSpendKey,
            publicSpendKey = wallet.publicSpendKey,
            privateViewKey = wallet.secretViewKey,
            publicViewKey = wallet.publicViewKey
        )
    }

    fun getTxKey(txHash: String): String? {
        val key = walletService.withOpenWallet { it.getTxKey(txHash) }
        return if (key.isNullOrEmpty()) null else key
    }

    private fun buildTxData(
        amount: Long,
        destination: String,
        memo: String?,
        selectedOutputs: List<String>? = null,
        accountIndex: Int = 0
    ) = TxData().apply {
        // with a manual selection, "spend everything" means the selection sum, not the
        // account balance: SWEEP_ALL then sweeps just the selected outputs because all
        // others get frozen during transaction creation
        val spendableAmount = if (selectedOutputs != null) {
            val selectedAmount = selectedOutputsAmount(selectedOutputs, accountIndex)
            require(amount == SEND_ALL || amount <= selectedAmount) {
                "Amount $amount exceeds total of selected outputs $selectedAmount"
            }
            selectedAmount
        } else if (amount == SEND_ALL) {
            0L
        } else {
            walletService.withOpenWallet { it.getUnlockedBalance(accountIndex) } ?: balance.unlocked
        }
        this.amount = if (amount == SEND_ALL || amount == spendableAmount) Wallet.SWEEP_ALL else amount
        this.destination = destination
        mixin = MIXIN
        priority = PendingTransaction.Priority.Priority_Medium
        if (!memo.isNullOrEmpty()) {
            userNotes = UserNotes(memo)
        }
        selectedKeyImages = selectedOutputs?.toTypedArray()
        this.accountIndex = accountIndex
    }

    private fun selectedOutputsAmount(selectedOutputs: List<String>, accountIndex: Int): Long {
        require(selectedOutputs.isNotEmpty()) { "No outputs selected" }
        val coins = walletService.withOpenWallet { it.getCoinsInfos(accountIndex, true) }
            ?: throw IllegalStateException("Wallet is NULL")

        val coinsByKeyImage = coins
            .filter { it.isKeyImageKnown }
            .associateBy { it.keyImage }

        var total = 0L
        for (keyImage in selectedOutputs) {
            val coin = coinsByKeyImage[keyImage]
                ?: throw IllegalArgumentException("Unknown output: $keyImage")
            if (!coin.isSpendable || coin.isFrozen) {
                throw IllegalArgumentException("Output is locked or not spendable: $keyImage")
            }
            total += coin.amount
        }
        return total
    }

    private suspend fun createWalletIfNotExists() = withContext(Dispatchers.IO) {
        val walletFolder: File = Helper.getWalletRoot(context)
        if (!walletFolder.isDirectory) {
            return@withContext
        }
        val keysFile = File(walletFolder, "$walletId.keys")

        // walletExists() in the native layer checks only the .keys file
        if (keysFile.exists()) {
            return@withContext
        }

        val newWalletFile = File(walletFolder, walletId)
        val success = when (seed) {
            is Seed.Bip39,
            is Seed.Electrum -> {
                val electrum = seed.toElectrum()
                val offset = electrum.passphrase
                val mnemonic = electrum.mnemonic.joinToString(" ")
                val newWallet = WalletManager.getInstance().recoveryWallet(newWalletFile, walletPassword, mnemonic, offset, restoreHeight)
                val success = checkAndCloseWallet(newWallet)

                val walletFile = File(walletFolder, walletId)
                walletFile.delete()

                success
            }

            is Seed.WatchOnly -> {
                val newWallet = WalletManager.getInstance().createWalletWithKeys(
                    /* aFile = */ newWalletFile,
                    /* password = */ walletPassword,
                    /* language = */ "",
                    /* restoreHeight = */ restoreHeight,
                    /* addressString = */ seed.address,
                    /* viewKeyString = */ seed.viewPrivateKey,
                    /* spendKeyString = */ ""
                )

                checkAndCloseWallet(newWallet)
            }
        }

        return@withContext
    }

    // Observer ====================================

    private var firstBlock: Long = 0

    override fun onRefreshed(wallet: Wallet, fullStatus: Wallet.Status, full: Boolean): Boolean {
        if (!fullStatus.isOk) {
            _syncStateFlow.update {
                SyncState.NotSynced(IllegalStateException(fullStatus.toString()))
            }
            return false
        }

        val historyAll = wallet.history.all?.filterNotNull()?.let { withRecoveredSelfSends(wallet, it) }

        if (historyAll != null) {
            _allTransactionsFlow.update { historyAll }
        }

        if (wallet.isSynchronized && !synced) {
            synced = true
            walletService.requestSave()
        }

        if (!wallet.isSynchronized) {
            val daemonHeight: Long = walletService.getDaemonHeight()
            val walletHeight = wallet.getBlockChainHeight()
            val remainingBlocks = daemonHeight - walletHeight

            if (firstBlock == 0L) {
                firstBlock = walletHeight
            }

            val totalBlocks = daemonHeight - restoreHeight
            val progress: Double = if (totalBlocks > 0) {
                1 - remainingBlocks.toDouble() / totalBlocks
            } else {
                1.0
            }

            if (daemonHeight <= 0L || totalBlocks <= 0L || progress <= 0) {
                _syncStateFlow.update {
                    SyncState.Syncing(null, null)
                }
            } else if (remainingBlocks <= 0L) {
                _syncStateFlow.update {
                    SyncState.Syncing(1.0, 0)
                }
            } else {
                _syncStateFlow.update {
                    SyncState.Syncing(progress, remainingBlocks)
                }
            }
        } else {
            _syncStateFlow.update {
                SyncState.Synced
            }
        }

        _lastBlockUpdatedFlow.tryEmit(Unit)

        // balanceFlow carries the wallet-wide total; per-account balances go to accountsFlow
        val newBalance = Balance(wallet.balanceAll, wallet.unlockedBalanceAll)
        _balanceFlow.update { newBalance }
        storage.updateBalance(newBalance)

        runCatching { updateAccounts(wallet) }
            .onFailure { Log.e("MoneroKit", "updateAccounts failed", it) }

        if (historyAll != null) {
            storage.updateTransactions(historyAll)
        }

        return true
    }

    override fun onInitialWalletState(wallet: Wallet, balance: Balance, txs: List<TransactionInfo?>?) {
        _balanceFlow.update { balance }
        storage.updateBalance(balance)

        txs?.let {
            val list = withRecoveredSelfSends(wallet, it.filterNotNull())
            _allTransactionsFlow.update { list }
            storage.updateTransactions(list)
        }
    }

    // Gives a mined self-send that has no destinations the ones read from its own outputs,
    // so its sent amount isn't lost (see SelfSendRecovery). Outputs are read only for
    // transactions that haven't been looked at yet.
    private fun withRecoveredSelfSends(wallet: Wallet, txs: List<TransactionInfo>): List<TransactionInfo> {
        val selfSends = txs.filter { SelfSendRecovery.needsRecovery(it) }
        if (selfSends.isEmpty()) return txs

        selfSends
            .filter { !recoveredTransfers.containsKey(it.hash) }
            .groupBy { it.accountIndex }
            .forEach { (accountIndex, unread) -> recoverTransfers(wallet, accountIndex, unread) }

        return txs.map { tx ->
            val transfers = recoveredTransfers[tx.hash]?.takeIf { it.isNotEmpty() && SelfSendRecovery.needsRecovery(tx) }
                ?: return@map tx
            // the same copy while the wallet's history is the same, so an unchanged list
            // doesn't look new to the transactions flow
            val cached = recoveredCopies[tx.hash]?.takeIf { it.first === tx }
            cached?.second ?: SelfSendRecovery.withTransfers(tx, transfers).also { recoveredCopies[tx.hash] = tx to it }
        }
    }

    private fun recoverTransfers(wallet: Wallet, accountIndex: Int, txs: List<TransactionInfo>) {
        // null when the native listing failed; nothing is cached then, so it is tried again
        val coins: List<CoinsInfo>? = runCatching { wallet.getCoinsInfos(accountIndex, false) }
            .onFailure { Log.e("MoneroKit", "Listing outputs for self-sends failed", it) }
            .getOrNull()
        if (coins == null) return

        val outputsByHash = coins.groupBy { it.txHash }
        txs.forEach { tx ->
            val outputs = outputsByHash[tx.hash].orEmpty().map { OwnedOutput(it.addressIndex, it.amount) }
            val sent = SelfSendRecovery.sentOutputs(outputs)
            val transfers = sent?.map { output ->
                val address = runCatching { wallet.getSubaddress(accountIndex, output.subaddressIndex) }.getOrNull()
                Transfer(output.amount, address)
            }
            // an address that couldn't be read leaves the transaction to be tried again
            if (transfers != null && transfers.any { it.address.isNullOrBlank() }) return@forEach
            recoveredTransfers[tx.hash] = transfers.orEmpty()
        }
    }

    private fun checkAndCloseWallet(aWallet: Wallet): Boolean {
        val walletStatus = aWallet.status
        if (!walletStatus.isOk) {
            throw IllegalStateException("Wallet recovery error: ${walletStatus.errorString}")
        }
        aWallet.close()
        return walletStatus.isOk
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Node"] = nodeInfo?.name?.let { "$it (${if (_nodeFlow.value.trusted) "trusted" else "untrusted"})" } ?: "NULL"
        statusInfo["Wallet Status"] = walletService.withOpenWallet { it.status } ?: "NULL"
        statusInfo["Sync State"] = _syncStateFlow.value.description
        statusInfo["Last Block Height"] = lastBlockHeight ?: 0L
        statusInfo["Wallet Height"] = walletService.withOpenWallet { it.blockChainHeight } ?: 0L
        statusInfo["Daemon Height"] = walletService.getDaemonHeight()
        statusInfo["Connection Status"] = walletService.getConnectionStatus()
        statusInfo["Kit started"] = started
        statusInfo["Service running"] = WalletService.running

        return statusInfo
    }

    sealed class SyncError : Error() {
        object NotStarted : SyncError() {
            override val message = "Not Started"
        }

        data class InvalidNode(override val message: String) : SyncError()
        data class StartError(override val message: String) : SyncError()
    }

    companion object {
        const val MIXIN: Int = 0

        /** The amount for [send] that sends everything the account can spend, less the fee. */
        const val SEND_ALL: Long = Wallet.SWEEP_ALL
        private const val SPEND_KEY_BYTES = 32
        const val MONERO_LEGACY_MNEMONIC_COUNT = 25

        /**
         * @param walletPassword what the wallet's file, which holds its keys, is encrypted
         * with: made up and kept by the app, and the same on every start. Not empty.
         * @param legacyWalletPassword the password of a wallet an earlier version made, which
         * was the empty one. The wallet is given [walletPassword] the first time it is opened,
         * and [MoneroKit.openedWithPasswordFlow] tells when that is done. Null when the wallet
         * has been opened with [walletPassword] before.
         */
        fun getInstance(
            context: Context,
            seed: Seed,
            restoreDateOrHeight: String,
            walletId: String,
            walletPassword: String,
            node: String,
            trustNode: Boolean,
            legacyWalletPassword: String? = null,
            // Other daemons a send may go on through when the wallet's own fails it. Asked at
            // the time of the send. Empty keeps every transfer on the daemon the wallet is on.
            fallbackNodes: () -> List<DaemonNode> = { emptyList() },
        ): MoneroKit {
            require(walletPassword.isNotEmpty()) { "The wallet password is empty" }
            return newInstance(context, seed, restoreDateOrHeight, walletId, node, trustNode, fallbackNodes, walletPassword, legacyWalletPassword)
        }

        @Deprecated("Leaves the wallet's keys in a file anyone can open. Give a wallet password.")
        fun getInstance(
            context: Context,
            seed: Seed.Bip39,
            restoreDateOrHeight: String,
            walletId: String,
            node: String,
            trustNode: Boolean,
            fallbackNodes: () -> List<DaemonNode> = { emptyList() },
        ): MoneroKit {
            return newInstance(context, seed.toElectrum(), restoreDateOrHeight, walletId, node, trustNode, fallbackNodes, "", null)
        }

        @Deprecated("Leaves the wallet's keys in a file anyone can open. Give a wallet password.")
        fun getInstance(
            context: Context,
            seed: Seed,
            restoreDateOrHeight: String,
            walletId: String,
            node: String,
            trustNode: Boolean,
            fallbackNodes: () -> List<DaemonNode> = { emptyList() },
        ): MoneroKit {
            return newInstance(context, seed, restoreDateOrHeight, walletId, node, trustNode, fallbackNodes, "", null)
        }

        private fun newInstance(
            context: Context,
            seed: Seed,
            restoreDateOrHeight: String,
            walletId: String,
            node: String,
            trustNode: Boolean,
            fallbackNodes: () -> List<DaemonNode>,
            walletPassword: String,
            legacyWalletPassword: String?,
        ): MoneroKit {
            val walletService = WalletService(context)
            val restoreHeight = getHeight(restoreDateOrHeight)
            val db = MoneroDatabase.build(context, "Monero-$walletId")
            val storage = MoneroStorage(db)

            NetCipherHelper.createInstance(context)

            return MoneroKit(
                context, seed, restoreHeight, walletId, walletService, storage, node, trustNode, fallbackNodes,
                walletPassword, legacyWalletPassword,
            )
        }

        private fun keysFile(context: Context, walletId: String) = File(Helper.getWalletRoot(context), "$walletId.keys")

        /** The ids of the wallets that have files on this device, running or not. */
        fun walletIds(context: Context): List<String> =
            Helper.getWalletRoot(context).listFiles { file -> file.isFile && file.name.endsWith(".keys") }.orEmpty()
                .map { it.name.removeSuffix(".keys") }

        /**
         * Gives the keys file of a wallet that is not running its password, as a start of its
         * kit would: see [getInstance]. For the wallets the app does not open.
         *
         * @return true when the keys file opens with [walletPassword] now. A failure is false
         * as well, and leaves the keys file as it was.
         */
        suspend fun setWalletPassword(
            context: Context,
            walletId: String,
            walletPassword: String,
            legacyWalletPassword: String?,
        ): Boolean {
            require(walletPassword.isNotEmpty()) { "The wallet password is empty" }
            // The lock every kit opens and closes its wallet under
            return KitManager.lifecycleMutex.withLock {
                withContext(Dispatchers.IO) {
                    try {
                        setWalletPassword(keysFile(context, walletId), context, walletId, walletPassword, legacyWalletPassword)
                    } catch (e: Exception) {
                        Log.e("MoneroKit", "the wallet file was not given its password", e)
                        false
                    }
                }
            }
        }

        private fun setWalletPassword(
            keysFile: File,
            context: Context,
            walletId: String,
            walletPassword: String,
            legacyWalletPassword: String?,
        ): Boolean {
            if (!keysFile.exists()) return false

            val manager = WalletManager.getInstance()
            val change = WalletPasswordChange(keysFile, passwordEngine(context, walletId))
            if (manager.verifyWalletPasswordOnly(keysFile.absolutePath, walletPassword)) {
                change.confirm()
                return true
            }
            val legacyPassword = legacyWalletPassword?.takeIf { it != walletPassword } ?: return false
            if (change.run(legacyPassword, walletPassword) != WalletPasswordChange.Result.Changed) return false

            // The engine has already read the keys file back with the new password
            change.confirm()
            return true
        }

        private fun passwordEngine(context: Context, walletId: String) = object : WalletPasswordChange.Engine {
            override fun changePassword(from: String, to: String): WalletPasswordChange.Result {
                val manager = WalletManager.getInstance()
                val path = Helper.getWalletFile(context, walletId).absolutePath
                if (!manager.walletExists(path)) return WalletPasswordChange.Result.NotOpened

                val wallet = manager.openWallet(path, from)
                if (!wallet.status.isOk) {
                    manager.close(wallet)
                    return WalletPasswordChange.Result.NotOpened
                }
                // The engine changes the password by saving the wallet over its own files, and
                // fails when one of them is missing. A wallet that was never saved has no cache
                // file yet, so it is saved first.
                if (!File(path).exists()) wallet.store()

                // setPassword() writes the keys file; store() the rest of the wallet
                val taken = wallet.setPassword(to) && wallet.store()
                val error = wallet.status.errorString
                wallet.close()

                // The keys file is what the password protects, so it has the last word
                val keysPath = keysFile(context, walletId).absolutePath
                return if (taken && manager.verifyWalletPasswordOnly(keysPath, to)) {
                    WalletPasswordChange.Result.Changed
                } else {
                    Log.e("MoneroKit", "the wallet did not take its password: $error")
                    WalletPasswordChange.Result.Failed
                }
            }
        }

        fun validateAddress(address: String) {
            if (!Wallet.isAddressValid(address)) {
                throw IllegalArgumentException("Invalid address")
            }
        }

        fun validatePrivateViewKey(privateViewKey: String, address: String) {
            val error = Wallet.isPrivateViewKeyValid(privateViewKey, address)
            check(error == null) { error }
        }

        fun validatePrivateSpendKey(privateSpendKey: String, address: String) {
            val error = Wallet.isPrivateSpendKeyValid(privateSpendKey, address)
            check(error == null) { error }
        }

        fun getKeys(seed: Seed): Keys {
            val electrumSeed = seed.toElectrum()
            val mnemonic = electrumSeed.mnemonic.joinToString(" ")
            val passphrase = electrumSeed.passphrase

            val privateSpendKey = WalletManager.getPrivateSpendKey(mnemonic, passphrase)
            val publicSpendKey = WalletManager.getPublicSpendKey(mnemonic, passphrase)
            val privateViewKey = WalletManager.getPrivateViewKey(mnemonic, passphrase)
            val publicViewKey = WalletManager.getPublicViewKey(mnemonic, passphrase)

            return Keys(privateSpendKey, publicSpendKey, privateViewKey, publicViewKey)
        }

        fun getAddress(seed: Seed, accountIndex: Int, addressIndex: Int): String {
            val electrumSeed = seed.toElectrum()
            val mnemonic = electrumSeed.mnemonic.joinToString(" ")
            val passphrase = electrumSeed.passphrase

            return WalletManager.getAddress(mnemonic, passphrase, accountIndex, addressIndex)
        }

        private fun generateSubaddresses(seed: Seed, accountIndex: Int, count: Int): List<Subaddress> {
            val electrumSeed = seed.toElectrum()
            val mnemonic = electrumSeed.mnemonic.joinToString(" ")
            val passphrase = electrumSeed.passphrase

            val subaddresses = mutableListOf<Subaddress>()
            for (i in 0 until count) {
                val address = WalletManager.getAddress(mnemonic, passphrase, accountIndex, i)
                val subaddress = Subaddress(accountIndex, i, address, "")
                subaddresses.add(subaddress)
            }
            return subaddresses
        }

        fun restoreHeightForNewWallet(): Long {
            return RestoreHeight.getInstance().getHeight(Calendar.getInstance().getTime())
        }

        fun restoreHeightForDate(date: Date): Long {
            return RestoreHeight.getInstance().getHeight(date)
        }

        fun dateForRestoreHeight(height: Long): Date? {
            return RestoreHeight.getInstance().getDate(height)
        }

        private fun getHeight(input: String): Long {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return -1

            val walletManager = WalletManager.getInstance()
            val restoreHeight = RestoreHeight.getInstance()

            var height = -1L

            if (walletManager.networkType == NetworkType.NetworkType_Mainnet) {
                // Try parsing as date (yyyy-MM-dd)
                height = runCatching {
                    SimpleDateFormat("yyyy-MM-dd").apply { isLenient = false }.parse(trimmed)?.let { restoreHeight.getHeight(it) }
                }.getOrNull() ?: -1

                // Try parsing as date (yyyyMMdd) if previous failed
                if (height < 0 && trimmed.length == 8) {
                    height = runCatching {
                        SimpleDateFormat("yyyyMMdd").apply { isLenient = false }.parse(trimmed)?.let { restoreHeight.getHeight(it) }
                    }.getOrNull() ?: -1
                }
            }

            // If still invalid, try numeric height
            if (height < 0) {
                height = trimmed.toLongOrNull() ?: -1
            }

            return height
        }

        suspend fun pingNodes(context: Context, nodes: List<String>): List<NodePingResult> = withContext(Dispatchers.IO) {
            // pingNodes can be called without an active wallet (e.g. at app startup),
            // so make sure the OkHttp client is initialized before any request.
            NetCipherHelper.createInstance(context)
            val pairs = nodes.mapNotNull { serialized ->
                val nodeInfo = NodeInfo.fromString(serialized)
                if (nodeInfo == null) {
                    Log.w("MoneroKit/ping", "failed to parse: $serialized")
                }
                nodeInfo?.let { serialized to it }
            }
            NodePinger.execute(pairs.map { it.second }) { nodeInfo ->
                Log.d("MoneroKit/ping", "done: ${nodeInfo.host} valid=${nodeInfo.isValid} rt=${nodeInfo.getResponseTime().toInt()}ms h=${nodeInfo.getHeight()}")
            }
            pairs.map { (serialized, nodeInfo) ->
                NodePingResult(
                    serialized = serialized,
                    responseTime = nodeInfo.getResponseTime(),
                    height = nodeInfo.getHeight(),
                    isValid = nodeInfo.isValid
                )
            }
        }

        fun deleteWallet(context: Context, walletId: String): Boolean {
            context.deleteDatabase("Monero-$walletId")
            // what a send that was cut short left of its transfer
            signingFiles(context, walletId).delete()
            return deleteWalletFiles(context, walletId)
        }

        private fun signingFiles(context: Context, walletId: String) =
            SigningFiles(File(context.noBackupFilesDir, "monero-signing/$walletId"))

        private fun deleteWalletFiles(context: Context, walletId: String): Boolean {
            val walletFile: File = Helper.getWalletFile(context, walletId)
            return deleteWallet(walletFile)
        }

        private fun deleteWallet(walletFile: File): Boolean {
            val dir = walletFile.getParentFile()
            val name = walletFile.getName()
            var success = true
            val cacheFile = File(dir, name)
            if (cacheFile.exists()) {
                success = cacheFile.delete()
            }
            success = File(dir, "$name.keys").delete() && success
            WalletPasswordChange.leftovers(File(dir, "$name.keys")).forEach { it.delete() }
            val addressFile = File(dir, "$name.address.txt")
            if (addressFile.exists()) {
                success = addressFile.delete() && success
            }
            return success
        }

    }
}

fun ByteArray?.toRawHexString(): String {
    return this?.joinToString(separator = "") {
        it.toInt().and(0xff).toString(16).padStart(2, '0')
    } ?: ""
}

fun ByteArray?.toHexString(): String {
    val rawHex = this?.toRawHexString() ?: return ""
    return "0x$rawHex"
}

data class NodePingResult(
    val serialized: String,
    val responseTime: Double,   // milliseconds; Double.MAX_VALUE means unreachable
    val height: Long,
    val isValid: Boolean
) {
    companion object {
        const val PING_GOOD = 333.0    // ms
        const val PING_MEDIUM = 667.0  // ms
    }
}

data class Balance(
    val all: Long,
    val unlocked: Long
)

/**
 * A transfer of everything that can be spent, as built and signed: what reaches the recipient
 * and the fee, both in piconero, and the ids of its transactions, which [MoneroKit.sendAll] uses
 * to find it again.
 */
data class SendAllEstimate(
    val amount: Long,
    val fee: Long,
    val transactionIds: List<String>
)

data class Keys(
    val privateSpendKey: String,
    val publicSpendKey: String,
    val privateViewKey: String,
    val publicViewKey: String
)

sealed class Seed {
    data class Electrum(val mnemonic: List<String>, val passphrase: String) : Seed() {
        init {
            check(mnemonic.size == MONERO_LEGACY_MNEMONIC_COUNT) { "Illegal Electrum Seed" }
        }
    }

    data class Bip39(val mnemonic: List<String>, val passphrase: String) : Seed() {
        init {
            check(mnemonic.size in listOf(12, 18, 24)) { "Illegal Bip39 Seed" }
        }
    }

    data class WatchOnly(val address: String, val viewPrivateKey: String) : Seed()
}

fun Seed.toElectrum() = when (this) {
    is Seed.Bip39 -> {
        val moneroMnemonic = CakeWalletStyleConverter.getLegacySeedFromBip39(mnemonic, passphrase)
            ?: throw IllegalArgumentException("BIP39 mnemonic can't be converted to Monero Legacy Mnemonic")
        Seed.Electrum(moneroMnemonic, "")
    }

    is Seed.WatchOnly -> {
        throw IllegalArgumentException("WatchOnly can't be converted to Monero Legacy Mnemonic")
    }

    is Seed.Electrum -> this
}
