package com.nodal.app.data.connection

import com.nodal.app.domain.connection.ConnectionControlProtocol as Protocol
import com.nodal.app.domain.connection.ConnectionTransport
import java.nio.ByteBuffer
import java.security.cert.X509Certificate
import java.util.UUID
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The outer carrier is only stream framing. JSSE owns handshake, encryption and replay checks. */
internal object TlsCarrier {
    private val stream = UUID(0, 0)
    fun wrap(bytes: ByteArray): ByteArray = Protocol.encode(Protocol.Frame(Protocol.Type.TLS, stream, 0, bytes))
    fun unwrap(frame: ByteArray): ByteArray? = Protocol.decode(frame)?.takeIf {
        it.type == Protocol.Type.TLS && it.sessionId == stream && it.requestId == 0L && it.payload.isNotEmpty()
    }?.payload
}

internal class TlsControlLink(
    scope: CoroutineScope,
    private val wire: ConnectionTransport,
    private val context: () -> SSLContext,
    private val client: Boolean,
    private val authenticated: suspend (TlsPeer) -> Unit,
    private val receive: (ByteArray) -> Unit,
    private val failure: () -> Unit,
    private val offerContactsProtocol: Boolean = true,
    private val offerWifiHandoff: Boolean = true,
    private val offerDeletion: Boolean = offerWifiHandoff,
    private val offerAttachments: Boolean = offerDeletion,
    private val offerRelay: Boolean = offerAttachments,
) : ConnectionTransport {
    private sealed interface Event {
        class Wire(val bytes: ByteArray) : Event
        class Send(val frame: ByteArray, val complete: (Boolean) -> Unit) : Event
    }
    private val foreground = scope.coroutineContext.minusKey(Job)
    private val events = Channel<Event>(64)
    private var worker: Job? = null
    @Volatile private var closed = false
    @Volatile private var ready = false
    private val owner = scope

    fun start() {
        check(worker == null)
        worker = owner.launch(Dispatchers.IO) {
            try {
                val engine = context().createSSLEngine().apply {
                    useClientMode = client
                    enabledProtocols = arrayOf("TLSv1.3")
                    if (offerContactsProtocol) {
                        sslParameters = sslParameters.apply {
                            applicationProtocols = when {
                                offerWifiHandoff && offerDeletion && offerAttachments && offerRelay -> arrayOf("nodal-contacts/5", "nodal-contacts/4", "nodal-contacts/3", "nodal-contacts/2", "nodal-contacts/1")
                                offerWifiHandoff && offerDeletion && offerAttachments -> arrayOf("nodal-contacts/4", "nodal-contacts/3", "nodal-contacts/2", "nodal-contacts/1")
                                offerWifiHandoff && offerDeletion -> arrayOf("nodal-contacts/3", "nodal-contacts/2", "nodal-contacts/1")
                                offerWifiHandoff -> arrayOf("nodal-contacts/2", "nodal-contacts/1")
                                else -> arrayOf("nodal-contacts/1")
                            }
                        }
                    }
                    if (!client) needClientAuth = true
                    beginHandshake()
                }
                Pump(engine).run()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                withContext(foreground) { if (!closed) failure() }
            }
        }
    }

    fun input(frame: ByteArray): Boolean {
        val bytes = TlsCarrier.unwrap(frame) ?: return false
        return !closed && events.trySend(Event.Wire(bytes)).isSuccess
    }

    override fun send(frame: ByteArray) = sendTerminal(frame) {}
    override fun sendTerminal(frame: ByteArray, finished: (Boolean) -> Unit): Boolean =
        ready && !closed && frame.size in Protocol.HEADER_BYTES..Protocol.MAX_FRAME_BYTES &&
            events.trySend(Event.Send(frame, finished)).isSuccess

    override fun close() {
        if (closed) return
        closed = true
        events.cancel()
        worker?.cancel()
        wire.close()
    }

    private inner class Pump(private val engine: SSLEngine) {
        private val network = ByteBuffer.allocate(65_536)
        private val output = ByteBuffer.allocate(65_536)
        private val clear = ByteBuffer.allocate(65_536)
        private val empty = ByteBuffer.allocate(0)

        suspend fun run() {
            progress()
            for (event in events) when (event) {
                is Event.Wire -> {
                    if (event.bytes.size > network.remaining()) throw SSLException("TLS input exceeds limit")
                    network.put(event.bytes)
                    progress()
                }
                is Event.Send -> {
                    val framed = ByteBuffer.allocate(event.frame.size + 2)
                    framed.putShort(event.frame.size.toShort()).put(event.frame).flip()
                    while (framed.hasRemaining()) {
                        if (wrap(framed) == 0) throw SSLException("TLS stalled during write")
                    }
                    withContext(foreground) { if (!closed) event.complete(true) }
                }
            }
        }

        private suspend fun progress() {
            while (true) {
                when (engine.handshakeStatus) {
                    HandshakeStatus.NEED_TASK -> {
                        val task = engine.delegatedTask ?: throw SSLException("TLS task unavailable")
                        task.run()
                    }
                    HandshakeStatus.NEED_WRAP -> wrap(empty)
                    HandshakeStatus.NEED_UNWRAP -> if (!unwrap()) return
                    HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> {
                        if (!ready) {
                            val leaf = engine.session.peerCertificates.single() as X509Certificate
                            val protocol = engine.applicationProtocol
                            val peer = tlsPeer(leaf).copy(contactsProtocol = protocol in setOf("nodal-contacts/1", "nodal-contacts/2", "nodal-contacts/3", "nodal-contacts/4", "nodal-contacts/5"),
                                wifiHandoffProtocol = protocol in setOf("nodal-contacts/2", "nodal-contacts/3", "nodal-contacts/4", "nodal-contacts/5"),
                                deletionProtocol = protocol in setOf("nodal-contacts/3", "nodal-contacts/4", "nodal-contacts/5"),
                                attachmentProtocol = protocol in setOf("nodal-contacts/4", "nodal-contacts/5"), relayProtocol = protocol == "nodal-contacts/5")
                            withContext(foreground) {
                                if (!closed) {
                                    ready = true
                                    authenticated(peer)
                                }
                            }
                        }
                        deliver()
                        if (network.position() == 0 || !unwrap()) return
                    }
                    else -> throw SSLException("Unsupported TLS handshake state")
                }
            }
        }

        private suspend fun wrap(input: ByteBuffer): Int {
            output.clear()
            val result = engine.wrap(input, output)
            if (result.status != Status.OK) throw SSLException("TLS write failed")
            if (result.bytesConsumed() == 0 && result.bytesProduced() == 0 &&
                engine.handshakeStatus == HandshakeStatus.NEED_WRAP) throw SSLException("TLS write stalled")
            output.flip()
            while (output.hasRemaining()) {
                val bytes = ByteArray(minOf(output.remaining(), Protocol.MAX_PAYLOAD_BYTES))
                output.get(bytes)
                val done = CompletableDeferred<Boolean>()
                withContext(foreground) {
                    if (closed || !wire.sendTerminal(TlsCarrier.wrap(bytes)) { done.complete(it) }) done.complete(false)
                }
                if (withTimeoutOrNull(8_000) { done.await() } != true) throw SSLException("TLS carrier write failed")
            }
            return result.bytesConsumed()
        }

        private fun unwrap(): Boolean {
            val before = engine.handshakeStatus
            network.flip()
            val result = try { engine.unwrap(network, clear) } finally { network.compact() }
            return when (result.status) {
                Status.BUFFER_UNDERFLOW -> false
                Status.OK -> result.bytesConsumed() != 0 || result.bytesProduced() != 0 || before != engine.handshakeStatus
                else -> throw SSLException("TLS read failed")
            }
        }

        private suspend fun deliver() {
            clear.flip()
            try {
                while (clear.remaining() >= 2) {
                    clear.mark()
                    val size = clear.short.toInt() and 0xffff
                    if (size !in Protocol.HEADER_BYTES..Protocol.MAX_FRAME_BYTES) throw SSLException("Invalid protected frame")
                    if (clear.remaining() < size) {
                        clear.reset()
                        break
                    }
                    val frame = ByteArray(size).also(clear::get)
                    withContext(foreground) { if (!closed) receive(frame) }
                }
            } finally {
                clear.compact()
            }
        }
    }
}
