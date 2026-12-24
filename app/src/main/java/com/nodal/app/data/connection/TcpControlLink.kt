package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionControlProtocol
import com.nodal.app.domain.connection.ConnectionTransport
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlin.time.TimeSource

internal object TcpControlFrames {
    fun read(input: DataInputStream): ByteArray {
        val length = input.readInt()
        if (length !in ConnectionControlProtocol.HEADER_BYTES..ConnectionControlProtocol.MAX_FRAME_BYTES) {
            throw IOException("Invalid Nodal frame size")
        }
        return ByteArray(length).also { input.readFully(it) }
    }

    fun write(output: DataOutputStream, frame: ByteArray) {
        require(frame.size in ConnectionControlProtocol.HEADER_BYTES..ConnectionControlProtocol.MAX_FRAME_BYTES)
        output.writeInt(frame.size)
        output.write(frame)
        output.flush()
    }

    fun introduction(input: DataInputStream, output: DataOutputStream, requesting: Boolean) {
        output.writeInt(0x4e4f444c)
        output.writeByte(1)
        output.writeByte(if (requesting) 1 else 0)
        output.flush()
        if (input.readInt() != 0x4e4f444c || input.readUnsignedByte() != 1 ||
            input.readUnsignedByte() != (if (requesting) 0 else 1)) {
            throw IOException("Incompatible Nodal endpoint or competing request")
        }
    }
}

/** Owns exactly one socket and its bounded writer. Callbacks return to the foreground scope. */
internal class TcpControlLink(
    scope: CoroutineScope,
    requesting: Boolean,
    ready: () -> Unit,
    receive: (ByteArray) -> Unit,
    failure: () -> Unit,
    port: Int = 47280,
    private val trace: (String) -> Unit = {},
) : ConnectionTransport {
    private companion object {
        const val CLIENT_STARTUP_MS = 10_000L
        const val CONNECT_ATTEMPT_MS = 1_250L
    }

    private val scope = scope
    private val requesting = requesting
    private val ready = ready
    private val receive = receive
    private val failure = failure
    private val port = port
    private class Write(frame: ByteArray, completed: (Boolean) -> Unit) {
        val frame = frame
        val completed = completed
    }
    private val writes = Channel<Write>(16)
    private val lock = Any()
    private var server: ServerSocket? = null
    private var socket: Socket? = null
    private var reader: Job? = null
    private var writer: Job? = null
    @Volatile private var closed = false

    fun start(owner: Boolean, address: InetAddress, localAddress: InetAddress? = null) {
        reader = scope.launch(Dispatchers.IO) {
            try {
                val connection = if (owner) accept(address) else connect(address, localAddress)
                connection.soTimeout = 5_000
                val input = DataInputStream(connection.getInputStream())
                val output = DataOutputStream(connection.getOutputStream())
                TcpControlFrames.introduction(input, output, requesting)
                connection.soTimeout = 0
                withContext(scope.coroutineContext.minusKey(Job)) {
                    if (!closed) {
                        writer = scope.launch(Dispatchers.IO) {
                            try {
                                for (write in writes) {
                                    TcpControlFrames.write(output, write.frame)
                                    withContext(scope.coroutineContext.minusKey(Job)) {
                                        if (!closed) write.completed(true)
                                    }
                                }
                            } catch (_: IOException) {
                                reportFailure()
                            } finally {
                                releaseSockets()
                            }
                        }
                        ready()
                    }
                }
                while (!closed) {
                    val frame = TcpControlFrames.read(input)
                    withContext(scope.coroutineContext.minusKey(Job)) { if (!closed) receive(frame) }
                }
            } catch (_: IOException) {
                reportFailure()
            } catch (_: SecurityException) {
                reportFailure()
            } finally {
                releaseSockets()
            }
        }
    }

    private suspend fun reportFailure() = withContext(scope.coroutineContext.minusKey(Job)) {
        if (!closed) failure()
    }

    private fun accept(address: InetAddress): Socket {
        val listener = synchronized(lock) {
            if (closed) throw IOException("Session closed")
            ServerSocket().also { server = it }
        }
        try {
            listener.soTimeout = 12_000
            listener.bind(InetSocketAddress(address, port), 1)
            val accepted = listener.accept()
            synchronized(lock) {
                if (closed) {
                    accepted.close()
                    throw IOException("Session closed")
                }
                socket = accepted
            }
            return accepted
        } finally {
            listener.close()
        }
    }

    private suspend fun connect(address: InetAddress, localAddress: InetAddress?): Socket {
        // A refused socket can return immediately; bound startup by elapsed time.
        val started = TimeSource.Monotonic.markNow()
        var backoff = 250L
        while (true) {
            val remaining = CLIENT_STARTUP_MS - started.elapsedNow().inWholeMilliseconds
            if (remaining <= 0) throw IOException("TCP startup deadline expired")
            val candidate = synchronized(lock) {
                if (closed) throw IOException("Session closed")
                Socket().also { socket = it }
            }
            try {
                if (localAddress != null) candidate.bind(InetSocketAddress(localAddress, 0))
                candidate.connect(InetSocketAddress(address, port), minOf(remaining, CONNECT_ATTEMPT_MS).toInt())
                return candidate
            } catch (error: IOException) {
                trace("TCP client attempt failed: ${error.javaClass.simpleName}")
                candidate.close()
                if (closed) throw error
                val available = CLIENT_STARTUP_MS - started.elapsedNow().inWholeMilliseconds
                if (available <= 0) throw error
                delay(minOf(backoff, available))
                backoff = minOf(backoff * 2, 1_000L)
            }
        }
    }

    override fun send(frame: ByteArray) = sendTerminal(frame) {}
    override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean =
        !closed && writes.trySend(Write(frame, finished)).isSuccess

    override fun close() {
        closed = true
        writes.cancel()
        releaseSockets()
        reader?.cancel()
        writer?.cancel()
    }

    private fun releaseSockets() = synchronized(lock) {
        runCatching { server?.close() }
        runCatching { socket?.close() }
        server = null
        socket = null
    }

}
