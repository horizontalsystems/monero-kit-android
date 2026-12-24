package io.horizontalsystems.monerokit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.storage.MoneroDatabase
import io.horizontalsystems.monerokit.storage.MoneroStorage
import io.horizontalsystems.monerokit.util.Helper
import io.horizontalsystems.monerokit.util.NetCipherHelper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The wallet's keys file and its password, with the engine itself.
 *
 * The wallet is opened, and given its password, before a start asks for the daemon. The daemon
 * here is one that is not there, so every start ends when the wallet has been opened.
 */
@RunWith(AndroidJUnit4::class)
class WalletPasswordTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val walletId = "password-${System.nanoTime()}"
    private val keysFile: File get() = File(Helper.getWalletRoot(context), "$walletId.keys")
    private val keptFile: File get() = File(keysFile.path + WalletPasswordChange.KEPT_SUFFIX)
    private val noDaemon = TestDaemon().also { it.close() }
    private val databases = mutableListOf<MoneroDatabase>()

    @After
    fun tearDown() {
        await("the wallet to close") { !WalletService.running }
        databases.forEach { it.close() }
        MoneroKit.deleteWallet(context, walletId)
    }

    // One start of the kit, to its end. Gives whether the wallet opened with the password
    private fun startOnce(password: String, legacyPassword: String? = null, seed: Seed = SEED): Boolean {
        val database = MoneroDatabase.build(context, "Monero-$walletId").also { databases += it }
        NetCipherHelper.createInstance(context)
        val kit = MoneroKit(
            context, seed, BIRTHDAY, walletId, WalletService(context), MoneroStorage(database), noDaemon.node, false,
            walletPassword = password, legacyWalletPassword = legacyPassword,
        )
        kit.start()
        await("the start to be over") {
            val error = (kit.syncStateFlow.value as? SyncState.NotSynced)?.error
            error != null && error !is MoneroKit.SyncError.NotStarted
        }
        kit.stop()
        await("the wallet to close") { !WalletService.running }
        return kit.openedWithPasswordFlow.value
    }

    private fun opensWith(password: String) =
        WalletManager.getInstance().verifyWalletPasswordOnly(keysFile.path, password)

    @Test
    fun aNewWallet_opensOnlyWithItsPassword() {
        assertTrue(startOnce(PASSWORD))

        assertTrue(opensWith(PASSWORD))
        assertFalse(opensWith(""))
    }

    @Test
    fun aNewWatchOnlyWallet_opensOnlyWithItsPassword() {
        val watchOnly = Seed.WatchOnly(MoneroKit.getAddress(SEED, 0, 0), MoneroKit.getKeys(SEED).privateViewKey)

        assertTrue(startOnce(PASSWORD, seed = watchOnly))

        assertTrue(opensWith(PASSWORD))
        assertFalse(opensWith(""))
    }

    @Test
    fun aWalletMadeWithTheEmptyPassword_isGivenThePasswordWhenItIsOpened() {
        assertFalse(startOnce(""))
        assertTrue(opensWith(""))

        assertTrue(startOnce(PASSWORD, legacyPassword = ""))

        assertTrue(opensWith(PASSWORD))
        assertFalse(opensWith(""))
        assertFalse(keptFile.exists())

        // It opens with no legacy password from here on, and is not made again from its seed
        val keys = keysFile.readBytes()
        assertTrue(startOnce(PASSWORD))
        assertArrayEquals(keys, keysFile.readBytes())
    }

    @Test
    fun aWatchOnlyWalletMadeWithTheEmptyPassword_isGivenThePassword() {
        val watchOnly = Seed.WatchOnly(MoneroKit.getAddress(SEED, 0, 0), MoneroKit.getKeys(SEED).privateViewKey)
        startOnce("", seed = watchOnly)
        assertTrue(opensWith(""))

        assertTrue(startOnce(PASSWORD, legacyPassword = "", seed = watchOnly))

        assertTrue(opensWith(PASSWORD))
        assertFalse(opensWith(""))
    }

    // What an interrupted change leaves: the keys as they were, kept beside a file nothing opens
    @Test
    fun aChangeThatWasCutShort_isMadeAgainFromTheKeptFile() {
        startOnce("")
        keysFile.copyTo(keptFile)
        keysFile.writeBytes(ByteArray(keysFile.length().toInt()) { 7 })

        assertTrue(startOnce(PASSWORD, legacyPassword = ""))

        assertTrue(opensWith(PASSWORD))
        assertFalse(opensWith(""))
        assertFalse(keptFile.exists())
    }

    @Test
    fun aWalletThatIsNotRunning_isGivenItsPassword() = runBlocking {
        startOnce("")
        assertTrue(walletId in MoneroKit.walletIds(context))

        assertTrue(MoneroKit.setWalletPassword(context, walletId, PASSWORD, legacyWalletPassword = ""))

        assertTrue(opensWith(PASSWORD))
        assertFalse(opensWith(""))
        assertFalse(keptFile.exists())
        // Asked again, there is nothing to change; and the kit opens it without a legacy password
        val keys = keysFile.readBytes()
        assertTrue(MoneroKit.setWalletPassword(context, walletId, PASSWORD, legacyWalletPassword = ""))
        assertTrue(startOnce(PASSWORD))
        assertArrayEquals(keys, keysFile.readBytes())
    }

    @Test
    fun aWalletNeitherPasswordOpens_isNotGivenOne_andIsLeftAsItIs() = runBlocking {
        startOnce("some other password")
        val keys = keysFile.readBytes()

        assertFalse(MoneroKit.setWalletPassword(context, walletId, PASSWORD, legacyWalletPassword = ""))

        assertArrayEquals(keys, keysFile.readBytes())
        assertFalse(keptFile.exists())
    }

    private fun await(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 120_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("waited two minutes for $what")
            Thread.sleep(50)
        }
    }

    private companion object {
        const val BIRTHDAY = 3_500_000L
        const val PASSWORD = "4f1c7a9e2b6d8035c1e4a7f09b3d6c52e8a1f4b7d0c3962e5a8b1f4c7d0e3a69"

        // The BIP39 test vector: a wallet nobody keeps funds in
        val SEED = Seed.Bip39(List(11) { "abandon" } + "about", "")
    }
}
