package io.horizontalsystems.monerokit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.net.HostAndPort
import io.horizontalsystems.monerokit.storage.MoneroDatabase
import io.horizontalsystems.monerokit.storage.MoneroStorage
import io.horizontalsystems.monerokit.util.Helper
import io.horizontalsystems.monerokit.util.NetCipherHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A wallet restored from a birthday height has to scan every block from that height on, however
 * often it is closed and opened before it gets there.
 *
 * The engine takes a wallet that has a cache file and no block in it for one that was just
 * created, and moves its scan start to the daemon's height when it is initialised. The kit
 * deletes the cache after it creates a wallet so that the first open is not taken that way;
 * these tests save the wallet before its first block has come in, as the app's adapter does on
 * every stop, and open it again.
 *
 * The daemons are the test's own, on the device's loopback. The last test passes a real
 * daemon through one of them and needs its address:
 * `-Pandroid.testInstrumentationRunnerArguments.upstream=host:port`
 */
@RunWith(AndroidJUnit4::class)
class SavedBeforeFirstSyncTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val walletId = "saved-before-sync-${System.nanoTime()}"
    private val cache: File get() = Helper.getWalletFile(context, walletId)
    private val daemons = mutableListOf<TestDaemon>()
    private var open: Run? = null

    private class Run(val kit: MoneroKit, val service: WalletService)

    @After
    fun tearDown() {
        daemons.forEach { it.close() }
        open?.kit?.stop()
        await("the wallet to close", 300_000) { !WalletService.running }
        MoneroKit.deleteWallet(context, walletId)
    }

    // A node change or an account switch in the app stops the adapter, which asks for a save
    // and stops the kit. Here that comes while the start still waits for its daemon
    @Test
    fun stoppedWhileItsStartWaitsForADaemon_scansFromItsBirthdayWhenOpenedAgain() {
        val silent = daemon().apply { mode = TestDaemon.Mode.Silent }
        val first = run(silent)
        first.kit.start()
        await("the start to ask the daemon on ${silent.port}", 60_000) { silent.withheld.get() > 0 }
        Thread.sleep(SETTLE_MS)
        Log.i(TAG, "stopped with ${height(first)} block(s), state ${first.kit.syncStateFlow.value.description}")

        first.kit.saveState()
        close(first)
        Log.i(TAG, "the wallet was saved: ${cache.exists()}")

        val second = start(daemon())
        assertEquals("the wallet scans from", BIRTHDAY, scansFrom(second))
    }

    // The app asks for a save when it goes to the background. The request is still there when
    // a start finds no daemon and closes the wallet again
    @Test
    fun savedOnAStartThatFoundNoDaemon_scansFromItsBirthdayOnceOneIsThere() {
        savedWithNoDaemon(BIRTHDAY)

        val second = start(daemon())
        val from = scansFrom(second)
        Log.i(TAG, "opened again: scans from $from, its birthday is $BIRTHDAY")

        // The kit recreates a wallet whose keys file has another height than its birthday.
        // It does not see this one: it is opened again as it is
        second.kit.saveState()
        close(second)
        val third = start(daemon())
        Log.i(TAG, "opened a third time: scans from ${scansFrom(third)}")

        assertEquals("the wallet scans from", BIRTHDAY, from)
    }

    // Stopped by the adapter while the first answer of a sync is on its way. A wallet whose
    // birthday is above the engine's last checkpoint already counts the blocks up to that
    // checkpoint by then; one from before it has none
    @Test
    fun stoppedBeforeItsFirstBlock_scansFromItsBirthdayWhenOpenedAgain_recentBirthday() {
        stoppedBeforeItsFirstBlock(BIRTHDAY)
    }

    @Test
    fun stoppedBeforeItsFirstBlock_scansFromItsBirthdayWhenOpenedAgain_oldBirthday() {
        stoppedBeforeItsFirstBlock(OLD_BIRTHDAY)
    }

    // What the app gives the kit for a restored wallet with no birthday height
    @Test
    fun stoppedBeforeItsFirstBlock_scansFromItsBirthdayWhenOpenedAgain_noBirthday() {
        stoppedBeforeItsFirstBlock(0)
    }

    // The same without the save: nothing is wrong with a wallet that is only closed
    @Test
    fun closedBeforeItsFirstBlock_scansFromItsBirthdayWhenOpenedAgain() {
        val first = start(daemon(), OLD_BIRTHDAY)
        close(first)
        assertFalse("the wallet was saved", cache.exists())

        val second = start(daemon(), OLD_BIRTHDAY)
        assertEquals("the wallet scans from", OLD_BIRTHDAY, scansFrom(second))
    }

    // On a real daemon: what the wallet tells once it has been opened again
    @Test
    fun savedOnAStartThatFoundNoDaemon_isNotSyncedWithoutTheBlocksSinceItsBirthday() {
        val upstream = upstream()
        val tip = heightOf(upstream)
        val birthday = tip - BLOCKS_BEHIND
        Log.i(TAG, "the daemon is at $tip, the wallet's birthday is $birthday")

        savedWithNoDaemon(birthday)

        val second = run(daemon(upstream).apply { mode = TestDaemon.Mode.Relay }, birthday)
        val started = System.currentTimeMillis()
        second.kit.start()
        await("the wallet to be told synced", 900_000) {
            failed(second.kit)?.let { throw AssertionError("the wallet did not start: $it") }
            second.kit.syncStateFlow.value is SyncState.Synced
        }
        val took = System.currentTimeMillis() - started
        val from = scansFrom(second)
        Log.i(
            TAG, "synced after $took ms: scans from $from, has ${height(second)} blocks, " +
                    "${second.kit.allTransactionsFlow.value.size} transactions"
        )
        second.kit.saveState()
        close(second)

        // No rescan on the next start: the wallet is where it was left
        val third = run(daemon(upstream).apply { mode = TestDaemon.Mode.Relay }, birthday)
        third.kit.start()
        await("the wallet to open", 60_000) { height(third) != null }
        Log.i(TAG, "opened again: has ${height(third)} blocks, scans from ${scansFrom(third)}")

        assertTrue("the wallet was told synced having scanned from $from, $birthday is its birthday", from!! <= birthday)
    }

    private fun stoppedBeforeItsFirstBlock(birthday: Long) {
        val first = start(daemon(), birthday)
        Log.i(TAG, "birthday $birthday: stopped with ${height(first)} block(s), scanning from ${scansFrom(first)}")
        first.kit.saveState()
        close(first)
        assertTrue("the wallet was not saved", cache.exists())

        val second = start(daemon(), birthday)
        Log.i(TAG, "birthday $birthday: opened again with ${height(second)} block(s), scanning from ${scansFrom(second)}")
        assertEquals("the wallet scans from", birthday, scansFrom(second))
    }

    // A save is asked for, and the start that follows finds no daemon: it closes the wallet,
    // and the save is made on the way
    private fun savedWithNoDaemon(birthday: Long) {
        val gone = daemon().also { it.close() }
        val first = run(gone, birthday)
        first.kit.saveState()
        first.kit.start()
        await("the wallet to be saved", 60_000) { cache.exists() }
        await("the start to be over", 60_000) { !WalletService.running }
        Log.i(TAG, "saved on a start that ended as: ${first.kit.syncStateFlow.value.description}")
        close(first)
    }

    private fun run(daemon: TestDaemon, birthday: Long = BIRTHDAY): Run {
        val service = WalletService(context)
        val storage = MoneroStorage(MoneroDatabase.build(context, "Monero-$walletId"))
        NetCipherHelper.createInstance(context)
        val kit = MoneroKit(context, SEED, birthday, walletId, service, storage, daemon.node, false)
        return Run(kit, service).also { open = it }
    }

    // Started, and left waiting for its first sync answer: no block has come in
    private fun start(daemon: TestDaemon, birthday: Long = BIRTHDAY): Run {
        val run = run(daemon, birthday)
        run.kit.start()
        await("the wallet to ask the daemon on ${daemon.port}", 60_000) {
            failed(run.kit)?.let { throw AssertionError("the wallet did not start: $it") }
            daemon.withheld.get() > 0
        }
        Log.i(TAG, "the daemon on ${daemon.port} keeps: ${daemon.unanswered}")
        Thread.sleep(SETTLE_MS)
        return run
    }

    private fun failed(kit: MoneroKit): String? {
        val error = (kit.syncStateFlow.value as? SyncState.NotSynced)?.error
        return error?.takeIf { it is MoneroKit.SyncError && it !is MoneroKit.SyncError.NotStarted }?.message
    }

    private fun close(run: Run) {
        run.kit.stop()
        await("the wallet to close", 300_000) { !WalletService.running }
        open = null
    }

    private fun scansFrom(run: Run): Long? = run.service.withOpenWallet { it.restoreHeight }

    private fun height(run: Run): Long? = run.service.withOpenWallet { it.blockChainHeight }

    private fun daemon(upstream: InetSocketAddress? = null) = TestDaemon(upstream).also { daemons += it }

    private fun upstream(): InetSocketAddress {
        val given = InstrumentationRegistry.getArguments().getString("upstream")
        assumeTrue("no upstream daemon given", given != null)
        val hostAndPort = HostAndPort.fromString(given!!).withDefaultPort(18081)
        val address = InetSocketAddress(hostAndPort.host, hostAndPort.port)
        val answers = runCatching { Socket().use { it.connect(address, 10_000) } }.isSuccess
        assumeTrue("$given is not reachable from the device", answers)
        return address
    }

    // Over a plain socket: the test app may not make cleartext HTTP requests the usual way
    private fun heightOf(daemon: InetSocketAddress): Long = Socket().use { socket ->
        socket.connect(daemon, 10_000)
        socket.soTimeout = 15_000
        socket.getOutputStream().apply {
            write("GET /get_info HTTP/1.0\r\nHost: ${daemon.hostString}\r\n\r\n".toByteArray())
            flush()
        }
        // the daemon keeps the connection open, so this reads no further than the height
        val height = Regex(""""height"\s*:\s*(\d+)\D""")
        val input = socket.getInputStream()
        val answer = StringBuilder()
        val buffer = ByteArray(4096)
        while (height.find(answer) == null) {
            val read = input.read(buffer)
            if (read < 0) throw AssertionError("no height from $daemon: ${answer.take(200)}")
            answer.append(String(buffer, 0, read, Charsets.ISO_8859_1))
        }
        height.find(answer)!!.groupValues[1].toLong()
    }

    private fun await(what: String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("waited $timeoutMs ms for $what")
            Thread.sleep(50)
        }
    }

    private companion object {
        const val TAG = "SavedBeforeFirstSync"
        const val SETTLE_MS = 500L
        const val BIRTHDAY = 3_500_000L
        const val OLD_BIRTHDAY = 3_000_000L

        // About a day and a half of blocks: enough to tell a scan from none, soon synced
        const val BLOCKS_BEHIND = 1_000L

        // The BIP39 test vector: a wallet nobody keeps funds in
        val SEED = Seed.Bip39(List(11) { "abandon" } + "about", "")
    }
}
