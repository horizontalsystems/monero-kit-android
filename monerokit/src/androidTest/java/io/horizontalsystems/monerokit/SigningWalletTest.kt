package io.horizontalsystems.monerokit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.WalletManager
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The wallet that holds the spend key for one send, with the engine itself: it lives in
 * memory, and what it passes the watch-only wallet goes through files that hold no spend key.
 */
@RunWith(AndroidJUnit4::class)
class SigningWalletTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = WalletManager.getInstance()
    private val dir = File(context.filesDir, "signing-test-${System.nanoTime()}")
    private val opened = mutableListOf<Wallet>()

    private val address = MoneroKit.getAddress(SEED, 0, 0)
    private val keys = MoneroKit.getKeys(SEED)

    @Before
    fun setUp() {
        check(dir.mkdirs()) { "no directory $dir (parent there: ${dir.parentFile?.exists()}, writable: ${dir.parentFile?.canWrite()})" }
    }

    @After
    fun tearDown() {
        opened.forEach { manager.close(it) }
        dir.deleteRecursively()
    }

    private fun signingWallet() =
        manager.createWalletInMemory("a password", address, keys.privateViewKey, keys.privateSpendKey).also { opened += it }

    private fun watchWallet() =
        manager.createWalletWithKeys(File(dir, "watch"), "a password", "", 0, address, keys.privateViewKey, "").also { opened += it }

    // Every file under the app's own directories, with its size
    private fun appFiles(): Map<String, Long> =
        listOfNotNull(context.dataDir).flatMap { root -> root.walkTopDown().filter { it.isFile }.toList() }
            .filterNot { it.path.contains("/code_cache/") || it.path.contains("/cache/") && it.name.endsWith(".log") }
            .associate { it.path to it.length() }

    @Test
    fun theSigningWallet_holdsTheSpendKey_andWritesNoFile() {
        val before = appFiles()

        val wallet = signingWallet()

        assertTrue(wallet.status.toString(), wallet.status.isOk)
        assertFalse(wallet.isWatchOnly)
        assertEquals(address, wallet.address)
        assertEquals(keys.privateSpendKey, wallet.secretSpendKey)
        assertEquals("", wallet.path)
        assertEquals(before.keys, appFiles().keys)

        assertTrue(manager.close(wallet))
        opened -= wallet
        assertEquals(before.keys, appFiles().keys)
    }

    @Test
    fun theWatchWallet_hasNoSpendKey() {
        val wallet = watchWallet()

        assertTrue(wallet.status.toString(), wallet.status.isOk)
        assertTrue(wallet.isWatchOnly)
        assertEquals(address, wallet.address)
    }

    @Test
    fun outputsGoToTheSigningWallet_andKeyImagesComeBackAsAFile() {
        val watch = watchWallet()
        val signing = signingWallet()
        val outputs = File(dir, "outputs").path
        val keyImages = File(dir, "key-images").path

        assertTrue(watch.status.toString(), watch.exportOutputs(outputs, true))
        assertTrue(signing.status.toString(), signing.importOutputs(outputs))
        assertTrue(signing.status.toString(), signing.exportKeyImages(keyImages, true))

        assertTrue(File(keyImages).length() > 0)
    }

    @Test
    fun aWatchWallet_cannotGiveKeyImages() {
        val watch = watchWallet()

        assertFalse(watch.exportKeyImages(File(dir, "key-images").path, true))
    }

    @Test
    fun aFileThatIsNoUnsignedTransfer_isNotSigned() {
        val signing = signingWallet()
        val unsigned = File(dir, "unsigned").apply { writeText("not a transfer") }
        val signed = File(dir, "signed")

        val error = signing.signUnsignedTx(unsigned.path, signed.path)

        assertTrue(error, !error.isNullOrEmpty())
        assertFalse(signed.exists())
    }

    private fun hexToBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun theSpendKeyAsBytes_makesTheKeyImagesOfTheWatchWalletsOutputs_andLeavesNoWallet() {
        val files = SigningFiles(File(dir, "signing")).also { it.prepare() }
        assertTrue(watchWallet().exportOutputs(files.outputs.path, true))
        val before = appFiles()

        val error = SigningWallet(address, keys.privateViewKey, hexToBytes(keys.privateSpendKey)).exportKeyImages(files)

        assertEquals(null, error)
        assertEquals(before.keys + files.keyImages.path, appFiles().keys)
    }

    @Test
    fun anotherWalletsSpendKey_makesNoSigningWallet() {
        val files = SigningFiles(File(dir, "signing")).also { it.prepare() }
        assertTrue(watchWallet().exportOutputs(files.outputs.path, true))
        val other = MoneroKit.getKeys(Seed.Bip39("legal winner thank year wave sausage worth useful legal winner thank yellow".split(" "), ""))

        val error = SigningWallet(address, keys.privateViewKey, hexToBytes(other.privateSpendKey)).exportKeyImages(files)

        assertTrue(error, !error.isNullOrEmpty())
        assertFalse(files.keyImages.exists())
    }

    @Test
    fun aTransferThatIsNoTransfer_isNotSignedByTheSpendKey() {
        val files = SigningFiles(File(dir, "signing")).also { it.prepare() }
        assertTrue(watchWallet().exportOutputs(files.outputs.path, true))
        files.unsigned.writeText("not a transfer")

        val error = SigningWallet(address, keys.privateViewKey, hexToBytes(keys.privateSpendKey)).sign(files)

        assertTrue(error, !error.isNullOrEmpty())
        assertFalse(files.signed.exists())
    }

    private companion object {
        val SEED = Seed.Bip39(
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" "),
            "",
        )
    }
}
