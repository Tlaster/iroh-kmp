package moe.tlaster.iroh

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.tlaster.iroh.internal.BridgeException
import moe.tlaster.iroh.internal.NativeAddress
import moe.tlaster.iroh.internal.NativeConnection
import moe.tlaster.iroh.internal.NativeEndpoint
import moe.tlaster.iroh.internal.NativePath
import moe.tlaster.iroh.internal.NativeStream

/**
 * IP candidates use numeric socket addresses, e.g. `192.0.2.1:1234` or `[2001:db8::1]:1234`.
 * Dial accepts up to 256 candidates of each type. Relay URLs may contain up to 2048 characters.
 */
public data class IrohAddress(
    val id: String,
    val ipAddresses: List<String> = emptyList(),
    val relayUrls: List<String> = emptyList(),
)

// Validate untrusted signaling data before UniFFI allocates its contiguous serialization buffer.
private fun checkCandidates(ipAddresses: List<String>, relayUrls: List<String>) {
    require(ipAddresses.size <= 256 && relayUrls.size <= 256) { "At most 256 candidates of each type are supported" }
    require(ipAddresses.all { it.length <= 64 }) { "IP socket address is too long" }
    require(relayUrls.all { it.length <= 2048 }) { "Relay URL is too long" }
}

public enum class IrohPath { DIRECT, RELAY }

public class IrohException internal constructor(message: String, cause: Throwable) : Exception(message, cause)

private inline fun <T> transport(block: () -> T): T = try {
    block()
} catch (e: BridgeException.InvalidInput) {
    throw IllegalArgumentException(e.detail, e)
} catch (e: BridgeException.Closed) {
    throw IrohException("Endpoint or stream closed", e)
} catch (e: BridgeException.Transport) {
    throw IrohException(e.detail, e)
}

public class IrohEndpoint private constructor(private val native: NativeEndpoint) {
    public val id: String = native.id()

    public companion object {
        /** Uses an ephemeral identity unless given a 32-byte Ed25519 seed. Empty relayUrls selects direct-only transport. */
        public suspend fun bind(
            alpn: ByteArray,
            secretKey: ByteArray? = null,
            relayUrls: List<String> = emptyList(),
        ): IrohEndpoint {
            require(alpn.size in 1..255) { "ALPN must contain 1 to 255 bytes" }
            require(secretKey == null || secretKey.size == 32) { "Secret key must contain 32 bytes" }
            checkCandidates(emptyList(), relayUrls)
            return transport { IrohEndpoint(NativeEndpoint.bind(alpn, secretKey, relayUrls)) }
        }
    }

    /** Snapshot of the current addresses. Relay registration can complete after bind returns. */
    public fun currentAddress(): IrohAddress = native.currentAddress().let {
        IrohAddress(it.id, it.ipAddresses, it.relayUrls)
    }

    /** Completes after the peer proves possession of the private key matching peer.id. */
    public suspend fun dial(peer: IrohAddress): IrohConnection = transport {
        require(peer.id.length <= 64) { "Invalid endpoint ID" }
        checkCandidates(peer.ipAddresses, peer.relayUrls)
        IrohConnection(native.dial(NativeAddress(peer.id, peer.ipAddresses, peer.relayUrls)))
    }

    /** Completes after the incoming handshake. Check peerId against the application's authorized devices. */
    public suspend fun accept(): IrohConnection = transport { IrohConnection(native.accept()) }

    /** Shuts down the endpoint and its connections. Safe to use from finally during cancellation. */
    public suspend fun shutdown(): Unit = withContext(NonCancellable) { native.shutdown() }
}

public class IrohConnection internal constructor(private val native: NativeConnection) {
    public val peerId: String = native.peerId()

    /** Current selected path followed by changes. Emits null while no path is selected and completes on close. */
    public val selectedPath: Flow<IrohPath?> = flow {
        var previous: NativePath? = null
        while (true) {
            val current = native.nextPath(previous) ?: break
            val selected = when (current) {
                NativePath.DIRECT -> IrohPath.DIRECT
                NativePath.RELAY -> IrohPath.RELAY
                NativePath.NO_SELECTION -> null
            }
            emit(selected)
            previous = current
        }
    }

    public suspend fun openBi(): IrohStream = transport { IrohStream(native.openBi()) }
    public suspend fun acceptBi(): IrohStream = transport { IrohStream(native.acceptBi()) }
    public fun close(): Unit = native.closeConnection()
}

public class IrohStream internal constructor(private val native: NativeStream) {
    private val writeLock = Mutex()

    /** Reads at most maxBytes and at most 64 KiB per call. Returns null at EOF. */
    public suspend fun read(maxBytes: Int): ByteArray? {
        require(maxBytes > 0) { "maxBytes must be positive" }
        return transport { native.read(maxBytes) }
    }

    /** Writes in order. Cancellation can leave a prefix delivered to the peer. */
    public suspend fun writeAll(bytes: ByteArray): Unit = writeLock.withLock {
        transport {
            if (bytes.size <= CHUNK_LIMIT) {
                native.writeChunk(bytes)
            } else {
                var start = 0
                while (start < bytes.size) {
                    val end = start + minOf(CHUNK_LIMIT, bytes.size - start)
                    native.writeChunk(bytes.copyOfRange(start, end))
                    start = end
                }
            }
        }
    }

    /** Half-closes the outgoing direction, leaving the incoming direction readable. */
    public suspend fun finishWrite(): Unit = writeLock.withLock { transport { native.finishWrite() } }

    /** Aborts both directions and wakes pending reads and writes. Safe to use from finally during cancellation. */
    public suspend fun cancel(): Unit = withContext(NonCancellable) { native.cancel() }

    private companion object {
        const val CHUNK_LIMIT = 64 * 1024
    }
}
