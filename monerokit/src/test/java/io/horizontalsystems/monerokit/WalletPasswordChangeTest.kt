package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WalletPasswordChangeTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val keysFile by lazy { File(folder.root, "wallet.keys") }
    private val keptFile by lazy { File(folder.root, "wallet.keys" + WalletPasswordChange.KEPT_SUFFIX) }

    // A keys file here is the password that opens it, and a line that stands for the keys
    private fun write(password: String) = keysFile.writeText("$password\nkeys")

    private fun password() = keysFile.readLines().first()

    private inner class Engine(
        private val failAfterWriting: Boolean = false,
        private val refuse: Boolean = false,
        private val dieAfterWriting: Boolean = false,
    ) : WalletPasswordChange.Engine {
        var keptWhileChanging: String? = null

        override fun changePassword(from: String, to: String): WalletPasswordChange.Result {
            keptWhileChanging = keptFile.takeIf { it.exists() }?.readText()
            if (password() != from) return WalletPasswordChange.Result.NotOpened
            if (refuse) return WalletPasswordChange.Result.Failed
            write(to)
            if (dieAfterWriting) throw IllegalStateException("killed")
            return if (failAfterWriting) WalletPasswordChange.Result.Failed else WalletPasswordChange.Result.Changed
        }
    }

    @Test
    fun aLegacyWalletIsGivenThePassword_andItsOldFileIsKeptUntilConfirmed() {
        write("")
        val engine = Engine()
        val change = WalletPasswordChange(keysFile, engine)

        assertEquals(WalletPasswordChange.Result.Changed, change.run("", "new"))

        assertEquals("new", password())
        assertEquals("\nkeys", engine.keptWhileChanging)
        assertEquals("\nkeys", keptFile.readText())

        change.confirm()
        assertFalse(keptFile.exists())
        assertEquals("new", password())
    }

    @Test
    fun aChangedWalletThatDoesNotOpen_isPutBack() {
        write("")
        val change = WalletPasswordChange(keysFile, Engine())
        change.run("", "new")

        change.putBack()

        assertEquals("", password())
        assertFalse(keptFile.exists())
    }

    @Test
    fun aWalletTheLegacyPasswordDoesNotOpen_isLeftAsItIs() {
        write("other")
        val change = WalletPasswordChange(keysFile, Engine())

        assertEquals(WalletPasswordChange.Result.NotOpened, change.run("", "new"))

        assertEquals("other\nkeys", keysFile.readText())
        assertFalse(keptFile.exists())
    }

    @Test
    fun aWalletThatRefusesThePassword_isLeftAsItIs() {
        write("")
        val change = WalletPasswordChange(keysFile, Engine(refuse = true))

        assertEquals(WalletPasswordChange.Result.Failed, change.run("", "new"))

        assertEquals("", password())
        assertFalse(keptFile.exists())
    }

    @Test
    fun aChangeThatFailsAfterItWroteTheFile_isUndone() {
        write("")
        val change = WalletPasswordChange(keysFile, Engine(failAfterWriting = true))

        assertEquals(WalletPasswordChange.Result.Failed, change.run("", "new"))

        assertEquals("", password())
    }

    @Test
    fun aChangeThatThrows_isUndone() {
        write("")
        val change = WalletPasswordChange(keysFile, Engine(dieAfterWriting = true))

        assertThrows(IllegalStateException::class.java) { change.run("", "new") }

        assertEquals("", password())
        assertFalse(keptFile.exists())
    }

    // The process died between the change and the open that confirms it, and the file the
    // change left is one neither password opens
    @Test
    fun aChangeCutShort_startsAgainFromTheKeptFile() {
        write("")
        WalletPasswordChange(keysFile, Engine()).run("", "new")
        keysFile.writeText("garbage")

        val change = WalletPasswordChange(keysFile, Engine())
        assertEquals(WalletPasswordChange.Result.Changed, change.run("", "new"))

        assertEquals("new\nkeys", keysFile.readText())
        assertTrue(keptFile.exists())
    }

    @Test
    fun nothingIsPutBack_whenNothingWasKept() {
        write("new")

        WalletPasswordChange(keysFile, Engine()).putBack()

        assertEquals("new", password())
    }
}
