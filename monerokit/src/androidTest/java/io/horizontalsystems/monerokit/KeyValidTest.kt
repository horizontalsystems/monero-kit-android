package io.horizontalsystems.monerokit

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.horizontalsystems.monerokit.model.Wallet
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/** A key is checked as the kind it is said to be: a spend key against the address's spend key. */
@RunWith(AndroidJUnit4::class)
class KeyValidTest {

    private val words = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about".split(" ")

    @Test
    fun aWalletsOwnKeys_matchItsAddress_withAndWithoutAPassphrase() {
        for (passphrase in listOf("", "a passphrase")) {
            val seed = Seed.Bip39(words, passphrase)
            val keys = MoneroKit.getKeys(seed)
            val address = MoneroKit.getAddress(seed, 0, 0)

            assertNull(Wallet.isPrivateSpendKeyValid(keys.privateSpendKey, address))
            assertNull(Wallet.isPrivateViewKeyValid(keys.privateViewKey, address))
        }
    }

    @Test
    fun aViewKey_isNotTakenForTheSpendKey_norTheOtherWayRound() {
        val seed = Seed.Bip39(words, "")
        val keys = MoneroKit.getKeys(seed)
        val address = MoneroKit.getAddress(seed, 0, 0)

        assertNotNull(Wallet.isPrivateSpendKeyValid(keys.privateViewKey, address))
        assertNotNull(Wallet.isPrivateViewKeyValid(keys.privateSpendKey, address))
    }
}
