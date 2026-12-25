// SPDX-License-Identifier: BSD-3-Clause
package cash.ombre.wallet.logic

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.Socket

/**
 * Asks a node one question after another, over one connection as long as the node keeps it open.
 *
 * It speaks as much HTTP/1.1 as Ombre's nodes do and the web servers that can stand in front of them. It follows no
 * redirection, keeps no cookies, and does not say what program it is. What it reads has a limit.
 */
internal class HttpConnection(private val host: String, private val open: () -> Socket) : Closeable {
    private var socket: Socket? = null
    private var input: InputStream? = null

    /** The body of the answer to a POST request. */
    fun post(path: String, body: String): String {
        val isNew = socket == null
        return try {
            exchange(path, body.encodeToByteArray())
        } catch (e: IOException) {
            close()
            if (isNew || e is ConnectionException) throw e
            exchange(path, body.encodeToByteArray())   // the node had closed the connection in the meantime
        }
    }

    private fun exchange(path: String, body: ByteArray): String {
        val socket = socket ?: open().also {
            socket = it
            input = BufferedInputStream(it.getInputStream())
        }
        val head = "POST $path HTTP/1.1\r\nHost: $host\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\n\r\n"
        socket.getOutputStream().write(head.encodeToByteArray() + body)

        var status: Int
        val fields = HashMap<String, String>()
        do {   // answers from 100 to 199 only say that the real one follows
            status = STATUS.find(line())?.groupValues?.get(1)?.toInt() ?: throw notANode()
            fields.clear()
            for (i in 0..MOST_FIELDS) {
                val line = line().ifEmpty { break }
                if (i == MOST_FIELDS) throw notANode()
                fields[line.substringBefore(':').lowercase()] = line.substringAfter(':', "").trim().lowercase()
            }
        } while (status in 100..199)

        val size = fields["content-length"]
        val answer = when {
            fields["transfer-encoding"]?.endsWith("chunked") == true -> chunks()
            size != null -> bytes(size.toIntOrNull() ?: throw notANode())
            else -> untilTheEnd()
        }
        if (size == null && "transfer-encoding" !in fields || fields["connection"] == "close") close()
        if (status == 401) throw ConnectionException(ConnectionProblem.LOGIN)
        if (status != 200) throw notANode()
        return answer.decodeToString()
    }

    private fun line(): String {
        val line = StringBuilder()
        while (true) {
            when (val byte = input!!.read()) {
                -1 -> if (line.isEmpty()) throw EOFException() else throw notANode()
                '\n'.code -> return line.removeSuffix("\r").toString()
                else -> line.append(byte.toChar())
            }
            if (line.length > LONGEST_LINE) throw notANode()
        }
    }

    private fun bytes(size: Int): ByteArray {
        if (size !in 0..LONGEST_ANSWER) throw notANode()
        val bytes = ByteArray(size)
        var done = 0
        while (done < size) {
            val count = input!!.read(bytes, done, size - done)
            if (count < 0) throw IOException("the answer broke off")
            done += count
        }
        return bytes
    }

    private fun chunks(): ByteArray {
        val all = ByteArrayOutputStream()
        while (true) {
            val size = line().substringBefore(';').trim().toIntOrNull(16) ?: throw notANode()
            if (size == 0) break
            if (all.size() + size.toLong() > LONGEST_ANSWER) throw notANode()
            all.write(bytes(size))
            if (line().isNotEmpty()) throw notANode()
        }
        for (i in 0..MOST_FIELDS) if (line().isEmpty()) return all.toByteArray()   // more fields can follow
        throw notANode()
    }

    private fun untilTheEnd(): ByteArray {
        val all = ByteArrayOutputStream()
        val part = ByteArray(8192)
        while (true) {
            val count = input!!.read(part)
            if (count < 0) return all.toByteArray()
            all.write(part, 0, count)
            if (all.size() > LONGEST_ANSWER) throw notANode()
        }
    }

    override fun close() {
        socket?.close()
        socket = null
        input = null
    }

    private fun notANode() = ConnectionException(ConnectionProblem.NOT_A_NODE)

    private companion object {
        val STATUS = Regex("^HTTP/1\\.[01] ([1-5][0-9]{2})( |$)")
        const val MOST_FIELDS = 100
        const val LONGEST_LINE = 8192
        const val LONGEST_ANSWER = 1 shl 18
    }
}
