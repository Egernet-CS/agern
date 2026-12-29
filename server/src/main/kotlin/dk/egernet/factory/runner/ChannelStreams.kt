package dk.egernet.factory.runner

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel

/*
 * Streams of a blocking socket channel that can be read and written at the same time. The ones of java.nio.channels.Channels
 * share a lock before Java 19: a write waits until a pending read returns, which for a request and its answer is never.
 */

internal fun SocketChannel.input(): InputStream = object : InputStream() {
    override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }
    override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else this@input.read(ByteBuffer.wrap(b, off, len))
    override fun close() = this@input.close()
}

internal fun SocketChannel.output(): OutputStream = object : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        val buf = ByteBuffer.wrap(b, off, len)
        while (buf.hasRemaining()) this@output.write(buf)
    }
    override fun close() = this@output.close()
}
