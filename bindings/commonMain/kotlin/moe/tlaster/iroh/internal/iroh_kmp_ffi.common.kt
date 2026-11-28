

@file:Suppress("RemoveRedundantBackticks")

package moe.tlaster.iroh.internal

// Common helper code.
//
// Ideally this would live in a separate .kt file where it can be unittested etc
// in isolation, and perhaps even published as a re-useable package.
//
// However, it's important that the details of how this helper code works (e.g. the
// way that different builtin types are passed across the FFI) exactly match what's
// expected by the Rust code on the other side of the interface. In practice right
// now that means coming from the exact some version of `uniffi` that was used to
// compile the Rust component. The easiest way to ensure this is to bundle the Kotlin
// helpers directly inline like we're doing here.

internal class InternalException(message: String) : kotlin.Exception(message)

// Public interface members begin here.


// Interface implemented by anything that can contain an object reference.
//
// Such types expose a `destroy()` method that must be called to cleanly
// dispose of the contained objects. Failure to call this method may result
// in memory leaks.
//
// The easiest way to ensure this method is called is to use the `.use`
// helper method to execute a block and destroy the object at the end.
@OptIn(ExperimentalStdlibApi::class)
internal interface Disposable : AutoCloseable {
    public fun destroy()
    override fun close(): Unit = destroy()
    public companion object {
        internal fun destroy(vararg args: Any?) {
            for (arg in args) {
                when (arg) {
                    is Disposable -> arg.destroy()
                    is ArrayList<*> -> {
                        for (idx in arg.indices) {
                            val element = arg[idx]
                            if (element is Disposable) {
                                element.destroy()
                            }
                        }
                    }
                    is Map<*, *> -> {
                        for (element in arg.values) {
                            if (element is Disposable) {
                                element.destroy()
                            }
                        }
                    }
                    is Array<*> -> {
                        for (element in arg) {
                            if (element is Disposable) {
                                element.destroy()
                            }
                        }
                    }
                    is Iterable<*> -> {
                        for (element in arg) {
                            if (element is Disposable) {
                                element.destroy()
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(kotlin.contracts.ExperimentalContracts::class)
internal inline fun <T : Disposable?, R> T.use(block: (T) -> R): R {
    kotlin.contracts.contract {
        callsInPlace(block, kotlin.contracts.InvocationKind.EXACTLY_ONCE)
    }
    return try {
        block(this)
    } finally {
        try {
            // N.B. our implementation is on the nullable type `Disposable?`.
            this?.destroy()
        } catch (e: Throwable) {
            // swallow
        }
    }
}

/** Used to instantiate an interface without an actual pointer, for fakes in tests, mostly. */
internal object NoPointer









internal interface NativeConnectionInterface {
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `acceptBi`(): NativeStream
    
    public fun `closeConnection`()
    
    public suspend fun `nextPath`(`previous`: NativePath?): NativePath?
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `openBi`(): NativeStream
    
    public fun `peerId`(): kotlin.String
    
    public companion object
}


internal expect open class NativeConnection: Disposable, NativeConnectionInterface {
    /**
     * This constructor can be used to instantiate a fake object. Only used for tests. Any
     * attempt to actually use an object constructed this way will fail as there is no
     * connected Rust object.
     */
    @Suppress("ConvertSecondaryConstructorToPrimary")
    public constructor(noPointer: NoPointer)

    

    override fun destroy()
    override fun close()

    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `acceptBi`(): NativeStream
    
    public override fun `closeConnection`()
    
    public override suspend fun `nextPath`(`previous`: NativePath?): NativePath?
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `openBi`(): NativeStream
    
    public override fun `peerId`(): kotlin.String
    

    
    public companion object
}




internal interface NativeEndpointInterface {
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `accept`(): NativeConnection
    
    public fun `currentAddress`(): NativeAddress
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `dial`(`peer`: NativeAddress): NativeConnection
    
    public fun `id`(): kotlin.String
    
    public suspend fun `shutdown`()
    
    public companion object
}


internal expect open class NativeEndpoint: Disposable, NativeEndpointInterface {
    /**
     * This constructor can be used to instantiate a fake object. Only used for tests. Any
     * attempt to actually use an object constructed this way will fail as there is no
     * connected Rust object.
     */
    @Suppress("ConvertSecondaryConstructorToPrimary")
    public constructor(noPointer: NoPointer)

    

    override fun destroy()
    override fun close()

    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `accept`(): NativeConnection
    
    public override fun `currentAddress`(): NativeAddress
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `dial`(`peer`: NativeAddress): NativeConnection
    
    public override fun `id`(): kotlin.String
    
    public override suspend fun `shutdown`()
    

    public companion object {
        
        @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
        public suspend fun `bind`(`alpn`: kotlin.ByteArray, `secretKey`: kotlin.ByteArray?, `relayUrls`: List<kotlin.String>): NativeEndpoint
        
    }
    
}




internal interface NativeStreamInterface {
    
    public suspend fun `cancel`()
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `finishWrite`()
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `read`(`maxBytes`: kotlin.Int): kotlin.ByteArray?
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public suspend fun `writeChunk`(`bytes`: kotlin.ByteArray)
    
    public companion object
}


internal expect open class NativeStream: Disposable, NativeStreamInterface {
    /**
     * This constructor can be used to instantiate a fake object. Only used for tests. Any
     * attempt to actually use an object constructed this way will fail as there is no
     * connected Rust object.
     */
    @Suppress("ConvertSecondaryConstructorToPrimary")
    public constructor(noPointer: NoPointer)

    

    override fun destroy()
    override fun close()

    
    public override suspend fun `cancel`()
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `finishWrite`()
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `read`(`maxBytes`: kotlin.Int): kotlin.ByteArray?
    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public override suspend fun `writeChunk`(`bytes`: kotlin.ByteArray)
    

    
    public companion object
}





internal data class NativeAddress (
    val `id`: kotlin.String, 
    val `ipAddresses`: List<kotlin.String>, 
    val `relayUrls`: List<kotlin.String>
) {
    public companion object
}





internal sealed class BridgeException: kotlin.Exception() {
    
    public class InvalidInput(
        public val `detail`: kotlin.String,
    ) : BridgeException() {
        override val message: String
            get() = "detail=${ `detail` }"
    }
    
    public class Closed(
    ) : BridgeException() {
        override val message: String
            get() = ""
    }
    
    public class Transport(
        public val `detail`: kotlin.String,
    ) : BridgeException() {
        override val message: String
            get() = "detail=${ `detail` }"
    }
    
}






internal enum class NativePath {
    
    NO_SELECTION,
    DIRECT,
    RELAY;
    public companion object
}









