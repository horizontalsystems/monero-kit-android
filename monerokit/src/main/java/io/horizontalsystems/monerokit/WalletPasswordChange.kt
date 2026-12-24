package io.horizontalsystems.monerokit

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Gives a wallet that was made with another password the one it is to have from now on.
 *
 * The file that holds the keys is copied aside first, and the copy stays until the wallet has
 * opened with the new password. Whatever stops the change in between, the wallet opens with
 * one of the two: the next run puts the copy back and makes the change again.
 */
internal class WalletPasswordChange(
    private val keysFile: File,
    private val engine: Engine,
) {
    interface Engine {
        /** Opens the wallet with [from], gives it the password [to] and closes it. */
        fun changePassword(from: String, to: String): Result
    }

    enum class Result {
        Changed,

        /** [from] does not open the wallet; its file is as it was. */
        NotOpened,

        /** The wallet opened and did not take the password; its file is as it was. */
        Failed,
    }

    private val keptFile = File(keysFile.parentFile, keysFile.name + KEPT_SUFFIX)

    fun run(from: String, to: String): Result {
        // A copy still there is the file as it was before a change nobody confirmed
        putBack()
        copy(keysFile, keptFile)

        val result = try {
            engine.changePassword(from, to)
        } catch (e: Throwable) {
            putBack()
            throw e
        }
        if (result != Result.Changed) putBack()
        return result
    }

    /** The wallet has opened with its new password: the copy is not needed any more. */
    fun confirm() {
        keptFile.delete()
    }

    /** The file as it was before the change, where there is a copy of it. */
    fun putBack() {
        if (!keptFile.exists()) return
        copy(keptFile, keysFile)
        keptFile.delete()
    }

    // Written under another name and renamed, so the target is never a part of a file
    private fun copy(from: File, to: File) {
        val partial = File(to.parentFile, to.name + PARTIAL_SUFFIX)
        from.inputStream().use { input ->
            FileOutputStream(partial).use { output ->
                input.copyTo(output)
                output.fd.sync()
            }
        }
        if (!partial.renameTo(to)) {
            partial.delete()
            throw IOException("Could not write ${to.name}")
        }
    }

    companion object {
        const val KEPT_SUFFIX = ".before-password"
        private const val PARTIAL_SUFFIX = ".part"

        /** What a change that was cut short may have left beside the file. */
        fun leftovers(keysFile: File): List<File> {
            val dir = keysFile.parentFile
            val kept = keysFile.name + KEPT_SUFFIX
            return listOf(kept, kept + PARTIAL_SUFFIX, keysFile.name + PARTIAL_SUFFIX).map { File(dir, it) }
        }
    }
}
