package io.horizontalsystems.monerokit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.WalletManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A wallet that was given a daemon login and is then moved, with the wallet open, to a daemon
 * that has none must not offer the first daemon's login to the second.
 *
 * Both daemons are the test's own, on the device's loopback, and both ask for a login the way
 * a daemon does: with a 401 and a digest challenge. A wallet that holds a login answers the
 * challenge with it; one that holds none has nothing to answer with.
 *
 * The move is made on the wallet itself, the way WalletService.changeDaemon() makes it, so it
 * shows what the engine does. The kit relies on it: it moves a wallet in place from a daemon
 * with a login to one without.
 */
@RunWith(AndroidJUnit4::class)
class DaemonLoginTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val daemons = mutableListOf<LoginDaemon>()
    private var kit: MoneroKit? = null

    @After
    fun tearDown() {
        daemons.forEach { it.close() }
        kit?.stop()
        await("the wallet to close", 300_000) { !WalletService.running }
    }

    @Test
    fun loginOfTheDaemonLeft_isNotOfferedToTheNextOne() {
        val first = daemon()
        val second = daemon()

        val kit = MoneroKit.getInstance(
            context, SEED, "2026-10-01", "daemon-login-${System.nanoTime()}",
            "$USER:$PASSWORD@127.0.0.1:${first.port}/mainnet/first", false
        )
        this.kit = kit
        kit.start()

        // The check that the test can see a login at all: the first daemon is offered its own
        await("the first daemon to be offered its login", 120_000) { first.logins.isNotEmpty() }
        assertTrue("logins offered to the first daemon: ${first.logins}", first.logins.all { USER in it })

        val wallet = walletOf(kit)
        wallet.pauseRefresh()
        WalletManager.getInstance().setDaemon(NodeInfo.fromString("127.0.0.1:${second.port}/mainnet/second"))
        wallet.interruptDaemon()
        val initialised = wallet.init(0, "")
        wallet.startRefresh()
        assertTrue("the wallet did not take the second daemon", initialised)

        // The wallet asks its new daemon, is asked for a login, and comes back with one if it
        // holds one. Two challenges and some time are more than that takes
        await("the second daemon to be asked", 120_000) { second.challenges.get() >= 2 || second.logins.isNotEmpty() }
        Thread.sleep(10_000)

        Log.i(TAG, "first: ${first.challenges.get()} challenges, logins ${first.logins}")
        Log.i(TAG, "second: ${second.challenges.get()} challenges, logins ${second.logins}")
        assertEquals("logins offered to the second daemon", emptyList<String>(), second.logins.toList())
    }

    private fun walletOf(kit: MoneroKit): Wallet {
        val service = MoneroKit::class.java.getDeclaredField("walletService")
            .apply { isAccessible = true }
            .get(kit) as WalletService
        await("the wallet to open", 120_000) { service.wallet != null }
        return service.wallet!!
    }

    private fun daemon() = LoginDaemon().also { daemons += it }

    private fun await(what: String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("waited $timeoutMs ms for $what")
            Thread.sleep(50)
        }
    }

    private companion object {
        const val TAG = "DaemonLoginTest"
        const val USER = "alice"
        const val PASSWORD = "not-a-real-password"
        val SEED = Seed.Bip39(List(11) { "abandon" } + "about", "")
    }
}

/**
 * A plain HTTP daemon that asks every request for a digest login and notes what it is offered.
 * A request that comes with a login is answered if it is one a wallet makes to see that a
 * daemon is there, and kept otherwise.
 */
private class LoginDaemon : Closeable {

    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()

    val port: Int get() = server.localPort

    /** Requests that came without a login and were answered with a challenge. */
    val challenges = AtomicInteger()

    /** The Authorization header of every request that came with one. */
    val logins = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true, name = "login-daemon-$port") {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (e: IOException) {
                    break
                }
                sockets += client
                thread(isDaemon = true, name = "login-daemon-$port-conn") {
                    try {
                        serve(client)
                    } catch (e: IOException) {
                        // either side went away
                    } finally {
                        client.closeQuietly()
                    }
                }
            }
        }
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream().buffered()

        // A wallet that tries TLS first is turned away and comes back without
        input.mark(1)
        val first = input.read()
        input.reset()
        if (first < 0 || first == TLS_HANDSHAKE) return

        while (true) {
            val request = readRequest(input) ?: return
            val login = Regex("(?im)^authorization:\\s*(.+)$").find(request)?.groupValues?.get(1)?.trim()
            val what = request.lineSequence().first() + " " + method(request).orEmpty()

            if (login == null) {
                challenges.incrementAndGet()
                Log.i(TAG, "$port: $what -> asked for a login")
                client.write(
                    "HTTP/1.1 401 Unauthorized\r\n" +
                        "WWW-Authenticate: Digest qop=\"auth\",algorithm=MD5,realm=\"monero-rpc\",nonce=\"${nonce()}\",stale=false\r\n" +
                        "Content-Length: 0\r\n\r\n"
                )
                continue
            }

            logins += login
            Log.i(TAG, "$port: $what -> came with a login")
            val answer = answerTo(request) ?: continue
            client.write("HTTP/1.1 200 Ok\r\nContent-Type: application/json\r\nContent-Length: ${answer.length}\r\n\r\n$answer")
        }
    }

    private fun Socket.write(text: String) = getOutputStream().apply {
        write(text.toByteArray())
        flush()
    }

    private fun nonce() = "bm9uY2U" + System.nanoTime().toString(36)

    private fun answerTo(request: String): String? = when (method(request)) {
        "get_version" -> result(
            """"version":${3 shl 16 or 16},"release":true,"current_height":$HEIGHT,"target_height":$HEIGHT,""" +
                """"hard_forks":[${(1..MAINNET_HARD_FORKS).joinToString(",") { """{"hf_version":$it,"height":$it}""" }}]"""
        )

        "get_info" -> result(
            """"height":$HEIGHT,"target_height":$HEIGHT,"mainnet":true,"nettype":"mainnet",""" +
                """"block_size_limit":600000,"block_weight_limit":600000,"synchronized":true,""" +
                """"adjusted_time":${System.currentTimeMillis() / 1000},"credits":0,"top_hash":"""""
        )

        else -> null
    }

    private fun result(fields: String) = """{"id":"0","jsonrpc":"2.0","result":{$fields,"status":"OK","untrusted":false}}"""

    private fun method(request: String): String? =
        Regex(""""method"\s*:\s*"([a-z_]+)"""").find(request)?.groupValues?.get(1)

    // Headers and body of one request, or null when the wallet closed the connection
    private fun readRequest(input: InputStream): String? {
        val head = ByteArrayOutputStream()
        while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) {
            val byte = input.read()
            if (byte < 0) return null
            head.write(byte)
        }
        val headers = head.toString("ISO-8859-1")
        val length = Regex("(?i)content-length:\\s*(\\d+)").find(headers)?.groupValues?.get(1)?.toInt() ?: 0
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return null
            read += n
        }
        return headers + String(body, Charsets.ISO_8859_1)
    }

    override fun close() {
        server.closeQuietly()
        sockets.forEach { it.closeQuietly() }
    }

    private fun Closeable.closeQuietly() {
        try {
            close()
        } catch (e: IOException) {
            // closing
        }
    }

    private companion object {
        const val TAG = "DaemonLoginTest"
        const val TLS_HANDSHAKE = 0x16
        const val HEIGHT = 5_000_000L
        const val MAINNET_HARD_FORKS = 16
    }
}
