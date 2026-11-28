package validation

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import moe.tlaster.iroh.IrohAddress
import moe.tlaster.iroh.IrohException
import moe.tlaster.iroh.IrohEndpoint
import moe.tlaster.iroh.IrohPath
import moe.tlaster.iroh.IrohStream

private suspend fun IrohStream.expectBytes(payload: ByteArray) {
    var position = 0
    while (true) {
        val chunk = read(8192) ?: break
        check(chunk.isNotEmpty() && chunk.size <= 8192 && chunk.size <= payload.size - position)
        check(chunk.contentEquals(payload.copyOfRange(position, position + chunk.size)))
        position += chunk.size
    }
    check(position == payload.size)
}

// Called from the native, JVM and Android-device test entry points.
suspend fun exchange() = withTimeout(30_000) {
    val alpn = "iroh-kmp/test/1".encodeToByteArray()
    val server = IrohEndpoint.bind(alpn)
    try {
        val client = IrohEndpoint.bind(alpn)
        try {
            val pending = launch(start = CoroutineStart.UNDISPATCHED) { server.accept() }
            pending.cancelAndJoin()
            val address = server.currentAddress()
            check(address.id == server.id && address.ipAddresses.isNotEmpty())
            val invalid = IrohAddress(server.id, relayUrls = listOf("https://unconfigured.invalid"))
            check(runCatching { client.dial(invalid) }.exceptionOrNull() is IllegalArgumentException)

            val accepted = async { server.accept() }
            val outbound = client.dial(address)
            val inbound = accepted.await()
            try {
                check(inbound.peerId == client.id && outbound.peerId == server.id)
                check(outbound.selectedPath.first { it != null } == IrohPath.DIRECT)
                val payload = ByteArray(135_731) { (it % 251).toByte() }
                coroutineScope {
                    val held = outbound.openBi()
                    held.writeAll(byteArrayOf(17))
                    val peerHeld = inbound.acceptBi()
                    check(peerHeld.read(1)?.single() == 17.toByte())
                    val cancelledRead = launch(start = CoroutineStart.UNDISPATCHED) { held.read(1) }
                    cancelledRead.cancelAndJoin()
                    peerHeld.writeAll(byteArrayOf(23))
                    check(held.read(1)?.single() == 23.toByte())
                    val blockedRead = async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { held.read(1) }.exceptionOrNull()
                    }

                    val echo = launch {
                        repeat(2) {
                            val stream = inbound.acceptBi()
                            stream.expectBytes(payload)
                            stream.writeAll(payload)
                            stream.finishWrite()
                        }
                    }
                    repeat(2) { index ->
                        val stream = outbound.openBi()
                        stream.writeAll(payload)
                        stream.finishWrite()
                        if (index == 0) {
                            check(!blockedRead.isCompleted)
                            held.cancel()
                            check(blockedRead.await() is IrohException)
                            peerHeld.cancel()
                        }
                        stream.expectBytes(payload)
                    }
                    echo.join()
                }
            } finally {
                inbound.close()
                outbound.close()
            }
        } finally {
            client.shutdown()
        }
    } finally {
        server.shutdown()
    }
}
