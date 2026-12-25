// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Writes a file so that it has the old or the new content afterwards, never a part, even if the phone goes off. */
internal fun File.replaceWith(content: ByteArray) {
    val new = File(path + ".new")
    FileOutputStream(new).use {
        it.write(content)
        it.fd.sync()
    }
    Files.move(new.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
