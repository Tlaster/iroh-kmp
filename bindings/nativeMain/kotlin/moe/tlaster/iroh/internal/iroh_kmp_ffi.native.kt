

@file:Suppress("RemoveRedundantBackticks")
@file:OptIn(ExperimentalForeignApi::class)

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

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointerVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CValue
import kotlinx.cinterop.DoubleVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.FloatVar
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.ShortVar
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.useContents
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.cValue
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.usePinned
import kotlin.experimental.ExperimentalNativeApi
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.value
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.write
import kotlin.coroutines.resume
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.native.ref.createCleaner
import kotlinx.atomicfu.AtomicBoolean
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext


internal typealias Pointer = CPointer<out kotlinx.cinterop.CPointed>
internal val NullPointer: Pointer? = null
internal fun Pointer.toLong(): Long = rawValue.toLong()
internal fun kotlin.Long.toPointer(): Pointer = requireNotNull(this.toCPointer())


internal class ByteBuffer(
    internal val pointer: CPointer<kotlinx.cinterop.ByteVar>,
    internal val capacity: Int,
    internal var position: Int = 0,
) {
    public fun position(): Int = position

    public fun hasRemaining(): Boolean = capacity != position

    private fun checkRemaining(bytes: Int) {
        val remaining = capacity - position
        require(bytes <= remaining) { 
            "buffer is exhausted: required: $bytes, remaining: $remaining, capacity: $capacity, position: $position" 
        }
    }

    public fun get(): Byte {
        checkRemaining(1)
        return pointer[position++]
    }

    public fun get(bytesToRead: Int): ByteArray {
        checkRemaining(bytesToRead)
        val result = ByteArray(bytesToRead)
        if (result.isNotEmpty()) {
            result.usePinned { pinned ->
                memcpy(pinned.addressOf(0), pointer + position, bytesToRead.convert())
            }
            position += bytesToRead
        }
        return result
    }

    public fun getShort(): Short {
        checkRemaining(2)
        return (((pointer[position++].toInt() and 0xff) shl 8)
                or (pointer[position++].toInt() and 0xff)).toShort()
    }

    public fun getInt(): Int {
        checkRemaining(4)
        return (((pointer[position++].toInt() and 0xff) shl 24)
                or ((pointer[position++].toInt() and 0xff) shl 16)
                or ((pointer[position++].toInt() and 0xff) shl 8)
                or (pointer[position++].toInt() and 0xff))
    }

    public fun getLong(): Long {
        checkRemaining(8)
        return (((pointer[position++].toLong() and 0xffL) shl 56)
                or ((pointer[position++].toLong() and 0xffL) shl 48)
                or ((pointer[position++].toLong() and 0xffL) shl 40)
                or ((pointer[position++].toLong() and 0xffL) shl 32)
                or ((pointer[position++].toLong() and 0xffL) shl 24)
                or ((pointer[position++].toLong() and 0xffL) shl 16)
                or ((pointer[position++].toLong() and 0xffL) shl 8)
                or (pointer[position++].toLong() and 0xffL))
    }

    public fun getFloat(): Float = Float.fromBits(getInt())

    public fun getDouble(): Double = Double.fromBits(getLong())

    public fun put(value: Byte) {
        checkRemaining(1)
        pointer[position++] = value
    }

    public fun put(src: ByteArray) {
        checkRemaining(src.size)
        if (src.isNotEmpty()) {
            src.usePinned { pinned ->
                memcpy(pointer + position, pinned.addressOf(0), src.size.convert())
            }
            position += src.size
        }
    }

    public fun putShort(value: Short) {
        checkRemaining(2)
        pointer[position++] = (value.toInt() ushr 8 and 0xff).toByte()
        pointer[position++] = (value.toInt() and 0xff).toByte()
    }

    public fun putInt(value: Int) {
        checkRemaining(4)
        pointer[position++] = (value ushr 24 and 0xff).toByte()
        pointer[position++] = (value ushr 16 and 0xff).toByte()
        pointer[position++] = (value ushr 8 and 0xff).toByte()
        pointer[position++] = (value and 0xff).toByte()
    }

    public fun putLong(value: Long) {
        checkRemaining(8)
        pointer[position++] = (value ushr 56 and 0xffL).toByte()
        pointer[position++] = (value ushr 48 and 0xffL).toByte()
        pointer[position++] = (value ushr 40 and 0xffL).toByte()
        pointer[position++] = (value ushr 32 and 0xffL).toByte()
        pointer[position++] = (value ushr 24 and 0xffL).toByte()
        pointer[position++] = (value ushr 16 and 0xffL).toByte()
        pointer[position++] = (value ushr 8 and 0xffL).toByte()
        pointer[position++] = (value and 0xffL).toByte()
    }

    public fun putFloat(value: Float): Unit = putInt(value.toRawBits())

    public fun putDouble(value: Double): Unit = putLong(value.toRawBits())
}
internal fun RustBuffer.setValue(array: RustBufferByValue) {
    this.data = array.data
    this.len = array.len
    this.capacity = array.capacity
}

internal object RustBufferHelper {
    internal fun allocValue(size: ULong = 0UL): RustBufferByValue = uniffiRustCall { status ->
        // Note: need to convert the size to a `Long` value to make this work with JVM.
        UniffiLib.ffi_iroh_kmp_ffi_rustbuffer_alloc(size.toLong(), status)
    }.also {
        if(it.data == null) {
            throw RuntimeException("RustBuffer.alloc() returned null data pointer (size=${size})")
        }
    }

    internal fun free(buf: RustBufferByValue) = uniffiRustCall { status ->
        UniffiLib.ffi_iroh_kmp_ffi_rustbuffer_free(buf, status)
    }
}

internal typealias RustBuffer = CPointer<iroh_kmp_ffi.cinterop.RustBuffer>

internal var RustBuffer.capacity: Long
    get() = pointed.capacity
    set(value) { pointed.capacity = value }
internal var RustBuffer.len: Long
    get() = pointed.len
    set(value) { pointed.len = value }
internal var RustBuffer.data: Pointer?
    get() = pointed.data
    set(value) { pointed.data = value?.reinterpret() }
internal fun RustBuffer.asByteBuffer(): ByteBuffer? {
    require(pointed.len <= Int.MAX_VALUE) {
        val length = pointed.len
        "cannot handle RustBuffer longer than Int.MAX_VALUE bytes: length is $length"
    }
    return ByteBuffer(
        pointed.data?.reinterpret<kotlinx.cinterop.ByteVar>() ?: return null,
        pointed.len.toInt(),
    )
}

internal typealias RustBufferByValue = CValue<iroh_kmp_ffi.cinterop.RustBuffer>
internal fun RustBufferByValue(
    capacity: Long,
    len: Long,
    data: Pointer?,
): RustBufferByValue {
    return cValue<iroh_kmp_ffi.cinterop.RustBuffer> {
        this.capacity = capacity
        this.len = len
        this.data = data?.reinterpret()
    }
}
internal val RustBufferByValue.capacity: Long
    get() = useContents { capacity }
internal val RustBufferByValue.len: Long
    get() = useContents { len }
internal val RustBufferByValue.data: Pointer?
    get() = useContents { data }
internal fun RustBufferByValue.asByteBuffer(): ByteBuffer? {
    require(len <= Int.MAX_VALUE) {
        val length = len
        "cannot handle RustBuffer longer than Int.MAX_VALUE bytes: length is $length"
    }
    return ByteBuffer(
        data?.reinterpret<kotlinx.cinterop.ByteVar>() ?: return null,
        len.toInt(),
    )
}

internal typealias ForeignBytes = CPointer<iroh_kmp_ffi.cinterop.ForeignBytes>
internal var ForeignBytes.len: Int
    get() = pointed.len
    set(value) { pointed.len = value }
internal var ForeignBytes.data: Pointer?
    get() = pointed.data
    set(value) { pointed.data = value?.reinterpret() }

internal typealias ForeignBytesByValue = CValue<iroh_kmp_ffi.cinterop.ForeignBytes>
internal val ForeignBytesByValue.len: Int
    get() = useContents { len }
internal val ForeignBytesByValue.data: Pointer?
    get() = useContents { data }

internal interface FfiConverter<KotlinType, FfiType> {
    // Convert an FFI type to a Kotlin type
    public fun lift(value: FfiType): KotlinType

    // Convert an Kotlin type to an FFI type
    public fun lower(value: KotlinType): FfiType

    // Read a Kotlin type from a `ByteBuffer`
    public fun read(buf: ByteBuffer): KotlinType

    // Calculate bytes to allocate when creating a `RustBuffer`
    //
    // This must return at least as many bytes as the write() function will
    // write. It can return more bytes than needed, for example when writing
    // Strings we can't know the exact bytes needed until we the UTF-8
    // encoding, so we pessimistically allocate the largest size possible (3
    // bytes per codepoint).  Allocating extra bytes is not really a big deal
    // because the `RustBuffer` is short-lived.
    public fun allocationSize(value: KotlinType): ULong

    // Write a Kotlin type to a `ByteBuffer`
    public fun write(value: KotlinType, buf: ByteBuffer)

    // Lower a value into a `RustBuffer`
    //
    // This method lowers a value into a `RustBuffer` rather than the normal
    // FfiType.  It's used by the callback interface code.  Callback interface
    // returns are always serialized into a `RustBuffer` regardless of their
    // normal FFI type.
    public fun lowerIntoRustBuffer(value: KotlinType): RustBufferByValue {
        val rbuf = RustBufferHelper.allocValue(allocationSize(value))
        val bbuf = rbuf.asByteBuffer()!!
        write(value, bbuf)
        return RustBufferByValue(
            capacity = rbuf.capacity,
            len = bbuf.position().toLong(),
            data = rbuf.data,
        )
    }

    // Lift a value from a `RustBuffer`.
    //
    // This here mostly because of the symmetry with `lowerIntoRustBuffer()`.
    // It's currently only used by the `FfiConverterRustBuffer` class below.
    public fun liftFromRustBuffer(rbuf: RustBufferByValue): KotlinType {
        val byteBuf = rbuf.asByteBuffer()!!
        try {
           val item = read(byteBuf)
           if (byteBuf.hasRemaining()) {
               throw RuntimeException("junk remaining in buffer after lifting, something is very wrong!!")
           }
           return item
        } finally {
            RustBufferHelper.free(rbuf)
        }
    }
}

// FfiConverter that uses `RustBuffer` as the FfiType
internal interface FfiConverterRustBuffer<KotlinType>: FfiConverter<KotlinType, RustBufferByValue> {
    override fun lift(value: RustBufferByValue): KotlinType = liftFromRustBuffer(value)
    override fun lower(value: KotlinType): RustBufferByValue = lowerIntoRustBuffer(value)
}

internal const val UNIFFI_CALL_SUCCESS = 0.toByte()
internal const val UNIFFI_CALL_ERROR = 1.toByte()
internal const val UNIFFI_CALL_UNEXPECTED_ERROR = 2.toByte()

// Default Implementations
internal fun UniffiRustCallStatus.isSuccess(): Boolean
    = code == UNIFFI_CALL_SUCCESS

internal fun UniffiRustCallStatus.isError(): Boolean
    = code == UNIFFI_CALL_ERROR

internal fun UniffiRustCallStatus.isPanic(): Boolean
    = code == UNIFFI_CALL_UNEXPECTED_ERROR

internal fun UniffiRustCallStatusByValue.isSuccess(): Boolean
    = code == UNIFFI_CALL_SUCCESS

internal fun UniffiRustCallStatusByValue.isError(): Boolean
    = code == UNIFFI_CALL_ERROR

internal fun UniffiRustCallStatusByValue.isPanic(): Boolean
    = code == UNIFFI_CALL_UNEXPECTED_ERROR

// Each top-level error class has a companion object that can lift the error from the call status's rust buffer
internal interface UniffiRustCallStatusErrorHandler<E> {
    public fun lift(errorBuf: RustBufferByValue): E
}

// Helpers for calling Rust
// In practice we usually need to be synchronized to call this safely, so it doesn't
// synchronize itself

// Call a rust function that returns a Result<>.  Pass in the Error class companion that corresponds to the Err
internal inline fun <U, E: kotlin.Exception> uniffiRustCallWithError(errorHandler: UniffiRustCallStatusErrorHandler<E>, crossinline callback: (UniffiRustCallStatus) -> U): U {
    return UniffiRustCallStatusHelper.withReference() { status ->
        val returnValue = callback(status)
        uniffiCheckCallStatus(errorHandler, status)
        returnValue
    }
}

// Check `status` and throw an error if the call wasn't successful
internal fun<E: kotlin.Exception> uniffiCheckCallStatus(errorHandler: UniffiRustCallStatusErrorHandler<E>, status: UniffiRustCallStatus) {
    if (status.isSuccess()) {
        return
    } else if (status.isError()) {
        throw errorHandler.lift(status.errorBuf)
    } else if (status.isPanic()) {
        // when the rust code sees a panic, it tries to construct a rustbuffer
        // with the message.  but if that code panics, then it just sends back
        // an empty buffer.
        if (status.errorBuf.len > 0) {
            throw InternalException(FfiConverterString.lift(status.errorBuf))
        } else {
            throw InternalException("Rust panic")
        }
    } else {
        throw InternalException("Unknown rust call status: $status.code")
    }
}

// UniffiRustCallStatusErrorHandler implementation for times when we don't expect a CALL_ERROR
internal object UniffiNullRustCallStatusErrorHandler: UniffiRustCallStatusErrorHandler<InternalException> {
    override fun lift(errorBuf: RustBufferByValue): InternalException {
        RustBufferHelper.free(errorBuf)
        return InternalException("Unexpected CALL_ERROR")
    }
}

// Call a rust function that returns a plain value
internal inline fun <U> uniffiRustCall(crossinline callback: (UniffiRustCallStatus) -> U): U {
    return uniffiRustCallWithError(UniffiNullRustCallStatusErrorHandler, callback)
}

internal inline fun<T> uniffiTraitInterfaceCall(
    callStatus: UniffiRustCallStatus,
    makeCall: () -> T,
    writeReturn: (T) -> Unit,
) {
    try {
        writeReturn(makeCall())
    } catch(e: kotlin.Exception) {
        callStatus.code = UNIFFI_CALL_UNEXPECTED_ERROR
        callStatus.errorBuf = FfiConverterString.lower(e.toString())
    }
}

internal inline fun<T, reified E: Throwable> uniffiTraitInterfaceCallWithError(
    callStatus: UniffiRustCallStatus,
    makeCall: () -> T,
    writeReturn: (T) -> Unit,
    lowerError: (E) -> RustBufferByValue
) {
    try {
        writeReturn(makeCall())
    } catch(e: kotlin.Exception) {
        if (e is E) {
            callStatus.code = UNIFFI_CALL_ERROR
            callStatus.errorBuf = lowerError(e)
        } else {
            callStatus.code = UNIFFI_CALL_UNEXPECTED_ERROR
            callStatus.errorBuf = FfiConverterString.lower(e.toString())
        }
    }
}

internal typealias UniffiRustCallStatus = CPointer<iroh_kmp_ffi.cinterop.UniffiRustCallStatus>
internal var UniffiRustCallStatus.code: Byte
    get() = pointed.code
    set(value) { pointed.code = value }
internal var UniffiRustCallStatus.errorBuf: RustBufferByValue
    get() = pointed.errorBuf.readValue()
    set(value) { value.place(pointed.errorBuf.ptr) }

internal typealias UniffiRustCallStatusByValue = CValue<iroh_kmp_ffi.cinterop.UniffiRustCallStatus>
internal fun UniffiRustCallStatusByValue(
    code: Byte,
    errorBuf: RustBufferByValue
): UniffiRustCallStatusByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiRustCallStatus> {
        this.code = code
        errorBuf.write(this.errorBuf.rawPtr)
    }
}
internal val UniffiRustCallStatusByValue.code: Byte
    get() = useContents { code }
internal val UniffiRustCallStatusByValue.errorBuf: RustBufferByValue
    get() = useContents { errorBuf.readValue() }

internal object UniffiRustCallStatusHelper {
    fun allocValue() = cValue<iroh_kmp_ffi.cinterop.UniffiRustCallStatus>()
    fun <U> withReference(
        block: (UniffiRustCallStatus) -> U
    ): U {
        return memScoped {
            val status = alloc<iroh_kmp_ffi.cinterop.UniffiRustCallStatus>()
            block(status.ptr)
        }
    }
}

internal class UniffiHandleMap<T: Any> {
    private val mapLock = kotlinx.atomicfu.locks.ReentrantLock()
    private val map = HashMap<Long, T>()

    // We'll start at 1L to prevent "Null Pointers" in native's `interpretCPointer`
    private val counter: kotlinx.atomicfu.AtomicLong = kotlinx.atomicfu.atomic(1L)

    internal val size: Int
        get() = map.size

    // Insert a new object into the handle map and get a handle for it
    internal fun insert(obj: T): Long {
        val handle = counter.getAndAdd(1)
        syncAccess { map.put(handle, obj) }
        return handle
    }

    // Get an object from the handle map
    internal fun get(handle: Long): T {
        return syncAccess { map.get(handle) } ?: throw InternalException("UniffiHandleMap.get: Invalid handle")
    }

    // Remove an entry from the handlemap and get the Kotlin object back
    internal fun remove(handle: Long): T {
        return syncAccess { map.remove(handle) } ?: throw InternalException("UniffiHandleMap.remove: Invalid handle")
    }

    internal fun <T> syncAccess(block: () -> T): T {
        mapLock.lock()
        try {
            return block()
        } finally {
            mapLock.unlock()
        }
    }
}

internal typealias ByteByReference = CPointer<ByteVar>
internal fun ByteByReference.setValue(value: Byte) {
    this.pointed.value = value
}
internal fun ByteByReference.getValue() : Byte {
    return this.pointed.value
}

internal typealias DoubleByReference = CPointer<DoubleVar>
internal fun DoubleByReference.setValue(value: Double) {
    this.pointed.value = value
}
internal fun DoubleByReference.getValue() : Double {
    return this.pointed.value
}

internal typealias FloatByReference = CPointer<FloatVar>
internal fun FloatByReference.setValue(value: Float) {
    this.pointed.value = value
}
internal fun FloatByReference.getValue() : Float {
    return this.pointed.value
}

internal typealias IntByReference = CPointer<IntVar>
internal fun IntByReference.setValue(value: Int) {
    this.pointed.value = value
}
internal fun IntByReference.getValue() : Int {
    return this.pointed.value
}

internal typealias LongByReference = CPointer<LongVar>
internal fun LongByReference.setValue(value: Long) {
    this.pointed.value = value
}
internal fun LongByReference.getValue() : Long {
    return this.pointed.value
}

internal typealias PointerByReference = CPointer<COpaquePointerVar>
internal fun PointerByReference.setValue(value: Pointer?) {
    this.pointed.value = value
}
internal fun PointerByReference.getValue(): Pointer? {
    return this.pointed.value
}

internal typealias ShortByReference = CPointer<ShortVar>
internal fun ShortByReference.setValue(value: Short) {
    this.pointed.value = value
}
internal fun ShortByReference.getValue(): Short {
    return this.pointed.value
}

// Contains loading, initialization code,
// and the FFI Function declarations.

internal typealias UniffiRustFutureContinuationCallback = iroh_kmp_ffi.cinterop.UniffiRustFutureContinuationCallback
internal typealias UniffiForeignFutureFree = iroh_kmp_ffi.cinterop.UniffiForeignFutureFree
internal typealias UniffiCallbackInterfaceFree = iroh_kmp_ffi.cinterop.UniffiCallbackInterfaceFree
internal typealias UniffiForeignFuture = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFuture>

internal var UniffiForeignFuture.`handle`: Long
    get() = pointed.`handle`
    set(value) {
        pointed.`handle` = value
    }

internal var UniffiForeignFuture.`free`: UniffiForeignFutureFree?
    get() = pointed.`free`
    set(value) {
        pointed.`free` = value
    }


internal fun UniffiForeignFuture.uniffiSetValue(other: UniffiForeignFuture) {
    `handle` = other.`handle`
    `free` = other.`free`
}
internal fun UniffiForeignFuture.uniffiSetValue(other: UniffiForeignFutureUniffiByValue) {
    `handle` = other.`handle`
    `free` = other.`free`
}

internal typealias UniffiForeignFutureUniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFuture>
internal fun UniffiForeignFutureUniffiByValue(
    `handle`: Long,
    `free`: UniffiForeignFutureFree?,
): UniffiForeignFutureUniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFuture> {
        this.`handle` = `handle`
        this.`free` = `free`
    }
}


internal val UniffiForeignFutureUniffiByValue.`handle`: Long
    get() = useContents { `handle` }

internal val UniffiForeignFutureUniffiByValue.`free`: UniffiForeignFutureFree?
    get() = useContents { `free` }

internal typealias UniffiForeignFutureStructU8 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU8>

internal var UniffiForeignFutureStructU8.`returnValue`: Byte
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructU8.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructU8.uniffiSetValue(other: UniffiForeignFutureStructU8) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructU8.uniffiSetValue(other: UniffiForeignFutureStructU8UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructU8UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU8>
internal fun UniffiForeignFutureStructU8UniffiByValue(
    `returnValue`: Byte,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructU8UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU8> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructU8UniffiByValue.`returnValue`: Byte
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructU8UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteU8 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteU8
internal typealias UniffiForeignFutureStructI8 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI8>

internal var UniffiForeignFutureStructI8.`returnValue`: Byte
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructI8.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructI8.uniffiSetValue(other: UniffiForeignFutureStructI8) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructI8.uniffiSetValue(other: UniffiForeignFutureStructI8UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructI8UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI8>
internal fun UniffiForeignFutureStructI8UniffiByValue(
    `returnValue`: Byte,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructI8UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI8> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructI8UniffiByValue.`returnValue`: Byte
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructI8UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteI8 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteI8
internal typealias UniffiForeignFutureStructU16 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU16>

internal var UniffiForeignFutureStructU16.`returnValue`: Short
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructU16.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructU16.uniffiSetValue(other: UniffiForeignFutureStructU16) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructU16.uniffiSetValue(other: UniffiForeignFutureStructU16UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructU16UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU16>
internal fun UniffiForeignFutureStructU16UniffiByValue(
    `returnValue`: Short,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructU16UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU16> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructU16UniffiByValue.`returnValue`: Short
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructU16UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteU16 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteU16
internal typealias UniffiForeignFutureStructI16 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI16>

internal var UniffiForeignFutureStructI16.`returnValue`: Short
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructI16.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructI16.uniffiSetValue(other: UniffiForeignFutureStructI16) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructI16.uniffiSetValue(other: UniffiForeignFutureStructI16UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructI16UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI16>
internal fun UniffiForeignFutureStructI16UniffiByValue(
    `returnValue`: Short,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructI16UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI16> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructI16UniffiByValue.`returnValue`: Short
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructI16UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteI16 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteI16
internal typealias UniffiForeignFutureStructU32 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU32>

internal var UniffiForeignFutureStructU32.`returnValue`: Int
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructU32.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructU32.uniffiSetValue(other: UniffiForeignFutureStructU32) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructU32.uniffiSetValue(other: UniffiForeignFutureStructU32UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructU32UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU32>
internal fun UniffiForeignFutureStructU32UniffiByValue(
    `returnValue`: Int,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructU32UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU32> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructU32UniffiByValue.`returnValue`: Int
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructU32UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteU32 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteU32
internal typealias UniffiForeignFutureStructI32 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI32>

internal var UniffiForeignFutureStructI32.`returnValue`: Int
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructI32.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructI32.uniffiSetValue(other: UniffiForeignFutureStructI32) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructI32.uniffiSetValue(other: UniffiForeignFutureStructI32UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructI32UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI32>
internal fun UniffiForeignFutureStructI32UniffiByValue(
    `returnValue`: Int,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructI32UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI32> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructI32UniffiByValue.`returnValue`: Int
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructI32UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteI32 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteI32
internal typealias UniffiForeignFutureStructU64 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU64>

internal var UniffiForeignFutureStructU64.`returnValue`: Long
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructU64.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructU64.uniffiSetValue(other: UniffiForeignFutureStructU64) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructU64.uniffiSetValue(other: UniffiForeignFutureStructU64UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructU64UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU64>
internal fun UniffiForeignFutureStructU64UniffiByValue(
    `returnValue`: Long,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructU64UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructU64> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructU64UniffiByValue.`returnValue`: Long
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructU64UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteU64 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteU64
internal typealias UniffiForeignFutureStructI64 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI64>

internal var UniffiForeignFutureStructI64.`returnValue`: Long
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructI64.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructI64.uniffiSetValue(other: UniffiForeignFutureStructI64) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructI64.uniffiSetValue(other: UniffiForeignFutureStructI64UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructI64UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI64>
internal fun UniffiForeignFutureStructI64UniffiByValue(
    `returnValue`: Long,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructI64UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructI64> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructI64UniffiByValue.`returnValue`: Long
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructI64UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteI64 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteI64
internal typealias UniffiForeignFutureStructF32 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructF32>

internal var UniffiForeignFutureStructF32.`returnValue`: Float
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructF32.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructF32.uniffiSetValue(other: UniffiForeignFutureStructF32) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructF32.uniffiSetValue(other: UniffiForeignFutureStructF32UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructF32UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructF32>
internal fun UniffiForeignFutureStructF32UniffiByValue(
    `returnValue`: Float,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructF32UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructF32> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructF32UniffiByValue.`returnValue`: Float
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructF32UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteF32 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteF32
internal typealias UniffiForeignFutureStructF64 = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructF64>

internal var UniffiForeignFutureStructF64.`returnValue`: Double
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructF64.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructF64.uniffiSetValue(other: UniffiForeignFutureStructF64) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructF64.uniffiSetValue(other: UniffiForeignFutureStructF64UniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructF64UniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructF64>
internal fun UniffiForeignFutureStructF64UniffiByValue(
    `returnValue`: Double,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructF64UniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructF64> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructF64UniffiByValue.`returnValue`: Double
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructF64UniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteF64 = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteF64
internal typealias UniffiForeignFutureStructPointer = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructPointer>

internal var UniffiForeignFutureStructPointer.`returnValue`: Pointer?
    get() = pointed.`returnValue`
    set(value) {
        pointed.`returnValue` = value
    }

internal var UniffiForeignFutureStructPointer.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructPointer.uniffiSetValue(other: UniffiForeignFutureStructPointer) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructPointer.uniffiSetValue(other: UniffiForeignFutureStructPointerUniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructPointerUniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructPointer>
internal fun UniffiForeignFutureStructPointerUniffiByValue(
    `returnValue`: Pointer?,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructPointerUniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructPointer> {
        this.`returnValue` = `returnValue`
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructPointerUniffiByValue.`returnValue`: Pointer?
    get() = useContents { `returnValue` }

internal val UniffiForeignFutureStructPointerUniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompletePointer = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompletePointer
internal typealias UniffiForeignFutureStructRustBuffer = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructRustBuffer>

internal var UniffiForeignFutureStructRustBuffer.`returnValue`: RustBufferByValue
    get() = pointed.`returnValue`.readValue()
    set(value) {
        value.write(pointed.`returnValue`.rawPtr)
    }

internal var UniffiForeignFutureStructRustBuffer.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructRustBuffer.uniffiSetValue(other: UniffiForeignFutureStructRustBuffer) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructRustBuffer.uniffiSetValue(other: UniffiForeignFutureStructRustBufferUniffiByValue) {
    `returnValue` = other.`returnValue`
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructRustBufferUniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructRustBuffer>
internal fun UniffiForeignFutureStructRustBufferUniffiByValue(
    `returnValue`: RustBufferByValue,
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructRustBufferUniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructRustBuffer> {
        `returnValue`.write(this.`returnValue`.rawPtr)
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructRustBufferUniffiByValue.`returnValue`: RustBufferByValue
    get() = useContents { `returnValue`.readValue() }

internal val UniffiForeignFutureStructRustBufferUniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteRustBuffer = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteRustBuffer
internal typealias UniffiForeignFutureStructVoid = CPointer<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructVoid>

internal var UniffiForeignFutureStructVoid.`callStatus`: UniffiRustCallStatusByValue
    get() = pointed.`callStatus`.readValue()
    set(value) {
        value.write(pointed.`callStatus`.rawPtr)
    }


internal fun UniffiForeignFutureStructVoid.uniffiSetValue(other: UniffiForeignFutureStructVoid) {
    `callStatus` = other.`callStatus`
}
internal fun UniffiForeignFutureStructVoid.uniffiSetValue(other: UniffiForeignFutureStructVoidUniffiByValue) {
    `callStatus` = other.`callStatus`
}

internal typealias UniffiForeignFutureStructVoidUniffiByValue = CValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructVoid>
internal fun UniffiForeignFutureStructVoidUniffiByValue(
    `callStatus`: UniffiRustCallStatusByValue,
): UniffiForeignFutureStructVoidUniffiByValue {
    return cValue<iroh_kmp_ffi.cinterop.UniffiForeignFutureStructVoid> {
        `callStatus`.write(this.`callStatus`.rawPtr)
    }
}


internal val UniffiForeignFutureStructVoidUniffiByValue.`callStatus`: UniffiRustCallStatusByValue
    get() = useContents { `callStatus`.readValue() }

internal typealias UniffiForeignFutureCompleteVoid = iroh_kmp_ffi.cinterop.UniffiForeignFutureCompleteVoid






























































































internal object UniffiLib {
    init {
    }
    // The Cleaner for the whole library
    internal val CLEANER: UniffiCleaner by lazy {
        UniffiCleaner.create()
    }

    fun uniffi_iroh_kmp_ffi_fn_clone_nativeconnection(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Pointer? = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_clone_nativeconnection(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_free_nativeconnection(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Unit = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_free_nativeconnection(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeconnection_accept_bi(
        `ptr`: Pointer?,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_accept_bi(
        `ptr`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeconnection_close_connection(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Unit = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_close_connection(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeconnection_next_path(
        `ptr`: Pointer?,
        `previous`: RustBufferByValue,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_next_path(
        `ptr`,
        `previous`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeconnection_open_bi(
        `ptr`: Pointer?,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_open_bi(
        `ptr`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeconnection_peer_id(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_peer_id(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_clone_nativeendpoint(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Pointer? = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_clone_nativeendpoint(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_free_nativeendpoint(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Unit = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_free_nativeendpoint(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_constructor_nativeendpoint_bind(
        `alpn`: RustBufferByValue,
        `secretKey`: RustBufferByValue,
        `relayUrls`: RustBufferByValue,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_constructor_nativeendpoint_bind(
        `alpn`,
        `secretKey`,
        `relayUrls`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_accept(
        `ptr`: Pointer?,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_accept(
        `ptr`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_current_address(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_current_address(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_dial(
        `ptr`: Pointer?,
        `peer`: RustBufferByValue,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_dial(
        `ptr`,
        `peer`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_id(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_id(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_shutdown(
        `ptr`: Pointer?,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_shutdown(
        `ptr`,
    )
    fun uniffi_iroh_kmp_ffi_fn_clone_nativestream(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Pointer? = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_clone_nativestream(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_free_nativestream(
        `ptr`: Pointer?,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Unit = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_free_nativestream(
        `ptr`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativestream_cancel(
        `ptr`: Pointer?,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativestream_cancel(
        `ptr`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativestream_finish_write(
        `ptr`: Pointer?,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativestream_finish_write(
        `ptr`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativestream_read(
        `ptr`: Pointer?,
        `maxBytes`: Int,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativestream_read(
        `ptr`,
        `maxBytes`,
    )
    fun uniffi_iroh_kmp_ffi_fn_method_nativestream_write_chunk(
        `ptr`: Pointer?,
        `bytes`: RustBufferByValue,
    ): Long = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_fn_method_nativestream_write_chunk(
        `ptr`,
        `bytes`,
    )
    fun ffi_iroh_kmp_ffi_rustbuffer_alloc(
        `size`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rustbuffer_alloc(
        `size`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rustbuffer_from_bytes(
        `bytes`: ForeignBytesByValue,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rustbuffer_from_bytes(
        `bytes`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rustbuffer_free(
        `buf`: RustBufferByValue,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rustbuffer_free(
        `buf`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rustbuffer_reserve(
        `buf`: RustBufferByValue,
        `additional`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rustbuffer_reserve(
        `buf`,
        `additional`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_u8(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_u8(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_u8(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_u8(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_u8(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_u8(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_u8(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Byte = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_u8(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_i8(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_i8(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_i8(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_i8(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_i8(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_i8(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_i8(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Byte = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_i8(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_u16(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_u16(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_u16(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_u16(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_u16(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_u16(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_u16(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Short = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_u16(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_i16(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_i16(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_i16(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_i16(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_i16(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_i16(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_i16(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Short = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_i16(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_u32(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_u32(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_u32(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_u32(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_u32(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_u32(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_u32(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Int = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_u32(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_i32(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_i32(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_i32(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_i32(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_i32(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_i32(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_i32(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Int = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_i32(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_u64(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_u64(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_u64(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_u64(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_u64(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_u64(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_u64(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Long = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_u64(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_i64(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_i64(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_i64(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_i64(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_i64(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_i64(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_i64(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Long = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_i64(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_f32(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_f32(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_f32(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_f32(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_f32(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_f32(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_f32(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Float = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_f32(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_f64(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_f64(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_f64(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_f64(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_f64(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_f64(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_f64(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Double = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_f64(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_pointer(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_pointer(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_pointer(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_pointer(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_pointer(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_pointer(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_pointer(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Pointer? = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_pointer(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_rust_buffer(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_rust_buffer(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_rust_buffer(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_rust_buffer(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_rust_buffer(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_rust_buffer(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_rust_buffer(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): RustBufferByValue = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_rust_buffer(
        `handle`,
        uniffiCallStatus,
    )
    fun ffi_iroh_kmp_ffi_rust_future_poll_void(
        `handle`: Long,
        `callback`: UniffiRustFutureContinuationCallback,
        `callbackData`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_poll_void(
        `handle`,
        `callback`,
        `callbackData`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_cancel_void(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_cancel_void(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_free_void(
        `handle`: Long,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_free_void(
        `handle`,
    )
    fun ffi_iroh_kmp_ffi_rust_future_complete_void(
        `handle`: Long,
        uniffiCallStatus: UniffiRustCallStatus,
    ): Unit = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_rust_future_complete_void(
        `handle`,
        uniffiCallStatus,
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_accept_bi(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_accept_bi(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_close_connection(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_close_connection(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_next_path(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_next_path(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_open_bi(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_open_bi(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_peer_id(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeconnection_peer_id(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_accept(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_accept(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_current_address(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_current_address(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_dial(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_dial(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_id(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_id(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_shutdown(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativeendpoint_shutdown(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativestream_cancel(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativestream_cancel(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativestream_finish_write(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativestream_finish_write(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativestream_read(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativestream_read(
    )
    fun uniffi_iroh_kmp_ffi_checksum_method_nativestream_write_chunk(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_method_nativestream_write_chunk(
    )
    fun uniffi_iroh_kmp_ffi_checksum_constructor_nativeendpoint_bind(
    ): Short = iroh_kmp_ffi.cinterop.uniffi_iroh_kmp_ffi_checksum_constructor_nativeendpoint_bind(
    )
    fun ffi_iroh_kmp_ffi_uniffi_contract_version(
    ): Int = iroh_kmp_ffi.cinterop.ffi_iroh_kmp_ffi_uniffi_contract_version(
    )
    
}

internal fun uniffiEnsureInitialized() {
    UniffiLib
}

// Public interface members begin here.

// The cleaner interface for Object finalization code to run.
// This is the entry point to any implementation that we're using.
//
// The cleaner registers disposables and returns cleanables, so now we are
// defining a `UniffiCleaner` with a `UniffiClenaer.Cleanable` to abstract the
// different implementations available at compile time.
internal interface UniffiCleaner {
    public interface Cleanable {
        public fun clean()
    }

    public fun register(resource: Any, disposable: Disposable): UniffiCleaner.Cleanable

    public companion object
}

private class NativeCleaner : UniffiCleaner {
    override fun register(resource: Any, disposable: Disposable): UniffiCleaner.Cleanable =
        // Ignore value here. In Kotlin/Native, if a cleaner object is referenced by the resource
        // object, both objects might leak and cleanupAction won't be called.
        //
        // Since this cleanable instance will be referenced by the resource instance, ignoring
        // the resource and making the cleaner only reference the disposable prevents the cleaner
        // from making a reference cycle thus able to destroy the disposable at a proper moment.
        UniffiNativeCleanable(disposable)
}

private class UniffiNativeCleanable(val disposable: Disposable) : UniffiCleaner.Cleanable {
    private val cleanAction = UniffiNativeCleanAction(disposable)

    @Suppress("unused")
    @OptIn(ExperimentalNativeApi::class)
    private val cleaner = createCleaner(cleanAction, UniffiNativeCleanAction::clean)

    override fun clean() {
        cleanAction.clean()
    }

    private class UniffiNativeCleanAction(private val disposable: Disposable) {
        private val cleaned = atomic(false)
        fun clean() {
            if (cleaned.compareAndSet(false, true)) {
                disposable.destroy()
            }
        }
    }
}

private fun UniffiCleaner.Companion.create(): UniffiCleaner =
    NativeCleaner()


internal object FfiConverterInt: FfiConverter<Int, Int> {
    override fun lift(value: Int): Int {
        return value
    }

    override fun read(buf: ByteBuffer): Int {
        return buf.getInt()
    }

    override fun lower(value: Int): Int {
        return value
    }

    override fun allocationSize(value: Int): ULong = 4UL

    override fun write(value: Int, buf: ByteBuffer) {
        buf.putInt(value)
    }
}


internal object FfiConverterString: FfiConverter<String, RustBufferByValue> {
    // Note: we don't inherit from FfiConverterRustBuffer, because we use a
    // special encoding when lowering/lifting.  We can use `RustBuffer.len` to
    // store our length and avoid writing it out to the buffer.
    override fun lift(value: RustBufferByValue): String {
        try {
            require(value.len <= Int.MAX_VALUE) {
        val length = value.len
        "cannot handle RustBuffer longer than Int.MAX_VALUE bytes: length is $length"
    }
            val byteArr =  value.asByteBuffer()!!.get(value.len.toInt())
            return byteArr.decodeToString()
        } finally {
            RustBufferHelper.free(value)
        }
    }

    override fun read(buf: ByteBuffer): String {
        val len = buf.getInt()
        val byteArr = buf.get(len)
        return byteArr.decodeToString()
    }

    override fun lower(value: String): RustBufferByValue {
        // TODO: prevent allocating a new byte array here
        val encoded = value.encodeToByteArray(throwOnInvalidSequence = true)
        return RustBufferHelper.allocValue(encoded.size.toULong()).apply {
            asByteBuffer()!!.put(encoded)
        }
    }

    // We aren't sure exactly how many bytes our string will be once it's UTF-8
    // encoded.  Allocate 3 bytes per UTF-16 code unit which will always be
    // enough.
    override fun allocationSize(value: String): ULong {
        val sizeForLength = 4UL
        val sizeForString = value.length.toULong() * 3UL
        return sizeForLength + sizeForString
    }

    override fun write(value: String, buf: ByteBuffer) {
        // TODO: prevent allocating a new byte array here
        val encoded = value.encodeToByteArray(throwOnInvalidSequence = true)
        buf.putInt(encoded.size)
        buf.put(encoded)
    }
}


internal object FfiConverterByteArray: FfiConverterRustBuffer<ByteArray> {
    override fun read(buf: ByteBuffer): ByteArray {
        val len = buf.getInt()
        val byteArr = buf.get(len)
        return byteArr
    }
    override fun allocationSize(value: ByteArray): ULong {
        return 4UL + value.size.toULong()
    }
    override fun write(value: ByteArray, buf: ByteBuffer) {
        buf.putInt(value.size)
        buf.put(value)
    }
}



internal actual open class NativeConnection: Disposable, NativeConnectionInterface {

    public constructor(pointer: Pointer) {
        this.pointer = pointer
        this.cleanable = UniffiLib.CLEANER.register(this, UniffiPointerDestroyer(pointer))
    }

    /**
     * This constructor can be used to instantiate a fake object. Only used for tests. Any
     * attempt to actually use an object constructed this way will fail as there is no
     * connected Rust object.
     */
    public actual constructor(noPointer: NoPointer) {
        this.pointer = null
        this.cleanable = UniffiLib.CLEANER.register(this, UniffiPointerDestroyer(null))
    }

    protected val pointer: Pointer?
    protected val cleanable: UniffiCleaner.Cleanable

    private val wasDestroyed: kotlinx.atomicfu.AtomicBoolean = kotlinx.atomicfu.atomic(false)
    private val callCounter: kotlinx.atomicfu.AtomicLong = kotlinx.atomicfu.atomic(1L)

    private val lock = kotlinx.atomicfu.locks.ReentrantLock()

    private fun <T> synchronized(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    actual override fun destroy() {
        // Only allow a single call to this method.
        // TODO: maybe we should log a warning if called more than once?
        if (this.wasDestroyed.compareAndSet(false, true)) {
            // This decrement always matches the initial count of 1 given at creation time.
            if (this.callCounter.decrementAndGet() == 0L) {
                cleanable.clean()
            }
        }
    }

    actual override fun close() {
        synchronized { this.destroy() }
    }

    internal inline fun <R> callWithPointer(block: (ptr: Pointer) -> R): R {
        // Check and increment the call counter, to keep the object alive.
        // This needs a compare-and-set retry loop in case of concurrent updates.
        do {
            val c = this.callCounter.value
            if (c == 0L) {
                throw IllegalStateException("${this::class::simpleName} object has already been destroyed")
            }
            if (c == Long.MAX_VALUE) {
                throw IllegalStateException("${this::class::simpleName} call counter would overflow")
            }
        } while (! this.callCounter.compareAndSet(c, c + 1L))
        // Now we can safely do the method call without the pointer being freed concurrently.
        try {
            return block(this.uniffiClonePointer())
        } finally {
            // This decrement always matches the increment we performed above.
            if (this.callCounter.decrementAndGet() == 0L) {
                cleanable.clean()
            }
        }
    }

    // Use a static inner class instead of a closure so as not to accidentally
    // capture `this` as part of the cleanable's action.
    private class UniffiPointerDestroyer(private val pointer: Pointer?) : Disposable {
        override fun destroy() {
            pointer?.let { ptr ->
                uniffiRustCall { status ->
                    UniffiLib.uniffi_iroh_kmp_ffi_fn_free_nativeconnection(ptr, status)
                }
            }
        }
    }

    public fun uniffiClonePointer(): Pointer {
        return uniffiRustCall { status ->
            UniffiLib.uniffi_iroh_kmp_ffi_fn_clone_nativeconnection(pointer!!, status)
        }!!
    }

    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `acceptBi`(): NativeStream {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_accept_bi(
                    thisPtr,
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_pointer(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_pointer(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_pointer(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_pointer(future) },
            // lift function
            { FfiConverterTypeNativeStream.lift(it!!) },
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }

    public actual override fun `closeConnection`() {
        callWithPointer {
            uniffiRustCall { uniffiRustCallStatus ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_close_connection(
                    it,
                    uniffiRustCallStatus,
                )
            }
        }
    }

    public actual override suspend fun `nextPath`(`previous`: NativePath?): NativePath? {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_next_path(
                    thisPtr,
                    FfiConverterOptionalTypeNativePath.lower(`previous`),
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_rust_buffer(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_rust_buffer(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_rust_buffer(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_rust_buffer(future) },
            // lift function
            { FfiConverterOptionalTypeNativePath.lift(it) },
            // Error FFI converter
            UniffiNullRustCallStatusErrorHandler,
        )
    }

    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `openBi`(): NativeStream {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_open_bi(
                    thisPtr,
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_pointer(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_pointer(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_pointer(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_pointer(future) },
            // lift function
            { FfiConverterTypeNativeStream.lift(it!!) },
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }

    public actual override fun `peerId`(): kotlin.String {
        return FfiConverterString.lift(callWithPointer {
            uniffiRustCall { uniffiRustCallStatus ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeconnection_peer_id(
                    it,
                    uniffiRustCallStatus,
                )
            }
        })
    }


    
    
    public actual companion object
    
}





internal object FfiConverterTypeNativeConnection: FfiConverter<NativeConnection, Pointer> {

    override fun lower(value: NativeConnection): Pointer {
        return value.uniffiClonePointer()
    }

    override fun lift(value: Pointer): NativeConnection {
        return NativeConnection(value)
    }

    override fun read(buf: ByteBuffer): NativeConnection {
        // The Rust code always writes pointers as 8 bytes, and will
        // fail to compile if they don't fit.
        return lift(buf.getLong().toPointer())
    }

    override fun allocationSize(value: NativeConnection): ULong = 8UL

    override fun write(value: NativeConnection, buf: ByteBuffer) {
        // The Rust code always expects pointers written as 8 bytes,
        // and will fail to compile if they don't fit.
        buf.putLong(lower(value).toLong())
    }
}



internal actual open class NativeEndpoint: Disposable, NativeEndpointInterface {

    public constructor(pointer: Pointer) {
        this.pointer = pointer
        this.cleanable = UniffiLib.CLEANER.register(this, UniffiPointerDestroyer(pointer))
    }

    /**
     * This constructor can be used to instantiate a fake object. Only used for tests. Any
     * attempt to actually use an object constructed this way will fail as there is no
     * connected Rust object.
     */
    public actual constructor(noPointer: NoPointer) {
        this.pointer = null
        this.cleanable = UniffiLib.CLEANER.register(this, UniffiPointerDestroyer(null))
    }

    protected val pointer: Pointer?
    protected val cleanable: UniffiCleaner.Cleanable

    private val wasDestroyed: kotlinx.atomicfu.AtomicBoolean = kotlinx.atomicfu.atomic(false)
    private val callCounter: kotlinx.atomicfu.AtomicLong = kotlinx.atomicfu.atomic(1L)

    private val lock = kotlinx.atomicfu.locks.ReentrantLock()

    private fun <T> synchronized(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    actual override fun destroy() {
        // Only allow a single call to this method.
        // TODO: maybe we should log a warning if called more than once?
        if (this.wasDestroyed.compareAndSet(false, true)) {
            // This decrement always matches the initial count of 1 given at creation time.
            if (this.callCounter.decrementAndGet() == 0L) {
                cleanable.clean()
            }
        }
    }

    actual override fun close() {
        synchronized { this.destroy() }
    }

    internal inline fun <R> callWithPointer(block: (ptr: Pointer) -> R): R {
        // Check and increment the call counter, to keep the object alive.
        // This needs a compare-and-set retry loop in case of concurrent updates.
        do {
            val c = this.callCounter.value
            if (c == 0L) {
                throw IllegalStateException("${this::class::simpleName} object has already been destroyed")
            }
            if (c == Long.MAX_VALUE) {
                throw IllegalStateException("${this::class::simpleName} call counter would overflow")
            }
        } while (! this.callCounter.compareAndSet(c, c + 1L))
        // Now we can safely do the method call without the pointer being freed concurrently.
        try {
            return block(this.uniffiClonePointer())
        } finally {
            // This decrement always matches the increment we performed above.
            if (this.callCounter.decrementAndGet() == 0L) {
                cleanable.clean()
            }
        }
    }

    // Use a static inner class instead of a closure so as not to accidentally
    // capture `this` as part of the cleanable's action.
    private class UniffiPointerDestroyer(private val pointer: Pointer?) : Disposable {
        override fun destroy() {
            pointer?.let { ptr ->
                uniffiRustCall { status ->
                    UniffiLib.uniffi_iroh_kmp_ffi_fn_free_nativeendpoint(ptr, status)
                }
            }
        }
    }

    public fun uniffiClonePointer(): Pointer {
        return uniffiRustCall { status ->
            UniffiLib.uniffi_iroh_kmp_ffi_fn_clone_nativeendpoint(pointer!!, status)
        }!!
    }

    
    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `accept`(): NativeConnection {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_accept(
                    thisPtr,
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_pointer(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_pointer(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_pointer(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_pointer(future) },
            // lift function
            { FfiConverterTypeNativeConnection.lift(it!!) },
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }

    public actual override fun `currentAddress`(): NativeAddress {
        return FfiConverterTypeNativeAddress.lift(callWithPointer {
            uniffiRustCall { uniffiRustCallStatus ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_current_address(
                    it,
                    uniffiRustCallStatus,
                )
            }
        })
    }

    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `dial`(`peer`: NativeAddress): NativeConnection {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_dial(
                    thisPtr,
                    FfiConverterTypeNativeAddress.lower(`peer`),
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_pointer(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_pointer(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_pointer(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_pointer(future) },
            // lift function
            { FfiConverterTypeNativeConnection.lift(it!!) },
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }

    public actual override fun `id`(): kotlin.String {
        return FfiConverterString.lift(callWithPointer {
            uniffiRustCall { uniffiRustCallStatus ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_id(
                    it,
                    uniffiRustCallStatus,
                )
            }
        })
    }

    public actual override suspend fun `shutdown`() {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativeendpoint_shutdown(
                    thisPtr,
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_void(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_void(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_void(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_void(future) },
            // lift function
            { Unit },
            
            // Error FFI converter
            UniffiNullRustCallStatusErrorHandler,
        )
    }


    
    public actual companion object {
        
        @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
        public actual suspend fun `bind`(`alpn`: kotlin.ByteArray, `secretKey`: kotlin.ByteArray?, `relayUrls`: List<kotlin.String>): NativeEndpoint {
            return uniffiRustCallAsync(
                UniffiLib.uniffi_iroh_kmp_ffi_fn_constructor_nativeendpoint_bind(
                    FfiConverterByteArray.lower(`alpn`),
                    FfiConverterOptionalByteArray.lower(`secretKey`),
                    FfiConverterSequenceString.lower(`relayUrls`),
                ),
                { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_pointer(future, callback, continuation) },
                { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_pointer(future, continuation) },
                { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_pointer(future) },
                { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_pointer(future) },
                // lift function
                { FfiConverterTypeNativeEndpoint.lift(it!!) },
                // Error FFI converter
                BridgeExceptionErrorHandler,
            )
        }

        
    }
    
}





internal object FfiConverterTypeNativeEndpoint: FfiConverter<NativeEndpoint, Pointer> {

    override fun lower(value: NativeEndpoint): Pointer {
        return value.uniffiClonePointer()
    }

    override fun lift(value: Pointer): NativeEndpoint {
        return NativeEndpoint(value)
    }

    override fun read(buf: ByteBuffer): NativeEndpoint {
        // The Rust code always writes pointers as 8 bytes, and will
        // fail to compile if they don't fit.
        return lift(buf.getLong().toPointer())
    }

    override fun allocationSize(value: NativeEndpoint): ULong = 8UL

    override fun write(value: NativeEndpoint, buf: ByteBuffer) {
        // The Rust code always expects pointers written as 8 bytes,
        // and will fail to compile if they don't fit.
        buf.putLong(lower(value).toLong())
    }
}



internal actual open class NativeStream: Disposable, NativeStreamInterface {

    public constructor(pointer: Pointer) {
        this.pointer = pointer
        this.cleanable = UniffiLib.CLEANER.register(this, UniffiPointerDestroyer(pointer))
    }

    /**
     * This constructor can be used to instantiate a fake object. Only used for tests. Any
     * attempt to actually use an object constructed this way will fail as there is no
     * connected Rust object.
     */
    public actual constructor(noPointer: NoPointer) {
        this.pointer = null
        this.cleanable = UniffiLib.CLEANER.register(this, UniffiPointerDestroyer(null))
    }

    protected val pointer: Pointer?
    protected val cleanable: UniffiCleaner.Cleanable

    private val wasDestroyed: kotlinx.atomicfu.AtomicBoolean = kotlinx.atomicfu.atomic(false)
    private val callCounter: kotlinx.atomicfu.AtomicLong = kotlinx.atomicfu.atomic(1L)

    private val lock = kotlinx.atomicfu.locks.ReentrantLock()

    private fun <T> synchronized(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    actual override fun destroy() {
        // Only allow a single call to this method.
        // TODO: maybe we should log a warning if called more than once?
        if (this.wasDestroyed.compareAndSet(false, true)) {
            // This decrement always matches the initial count of 1 given at creation time.
            if (this.callCounter.decrementAndGet() == 0L) {
                cleanable.clean()
            }
        }
    }

    actual override fun close() {
        synchronized { this.destroy() }
    }

    internal inline fun <R> callWithPointer(block: (ptr: Pointer) -> R): R {
        // Check and increment the call counter, to keep the object alive.
        // This needs a compare-and-set retry loop in case of concurrent updates.
        do {
            val c = this.callCounter.value
            if (c == 0L) {
                throw IllegalStateException("${this::class::simpleName} object has already been destroyed")
            }
            if (c == Long.MAX_VALUE) {
                throw IllegalStateException("${this::class::simpleName} call counter would overflow")
            }
        } while (! this.callCounter.compareAndSet(c, c + 1L))
        // Now we can safely do the method call without the pointer being freed concurrently.
        try {
            return block(this.uniffiClonePointer())
        } finally {
            // This decrement always matches the increment we performed above.
            if (this.callCounter.decrementAndGet() == 0L) {
                cleanable.clean()
            }
        }
    }

    // Use a static inner class instead of a closure so as not to accidentally
    // capture `this` as part of the cleanable's action.
    private class UniffiPointerDestroyer(private val pointer: Pointer?) : Disposable {
        override fun destroy() {
            pointer?.let { ptr ->
                uniffiRustCall { status ->
                    UniffiLib.uniffi_iroh_kmp_ffi_fn_free_nativestream(ptr, status)
                }
            }
        }
    }

    public fun uniffiClonePointer(): Pointer {
        return uniffiRustCall { status ->
            UniffiLib.uniffi_iroh_kmp_ffi_fn_clone_nativestream(pointer!!, status)
        }!!
    }

    
    public actual override suspend fun `cancel`() {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativestream_cancel(
                    thisPtr,
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_void(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_void(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_void(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_void(future) },
            // lift function
            { Unit },
            
            // Error FFI converter
            UniffiNullRustCallStatusErrorHandler,
        )
    }

    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `finishWrite`() {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativestream_finish_write(
                    thisPtr,
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_void(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_void(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_void(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_void(future) },
            // lift function
            { Unit },
            
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }

    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `read`(`maxBytes`: kotlin.Int): kotlin.ByteArray? {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativestream_read(
                    thisPtr,
                    FfiConverterInt.lower(`maxBytes`),
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_rust_buffer(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_rust_buffer(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_rust_buffer(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_rust_buffer(future) },
            // lift function
            { FfiConverterOptionalByteArray.lift(it) },
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }

    @Throws(BridgeException::class, kotlin.coroutines.cancellation.CancellationException::class)
    public actual override suspend fun `writeChunk`(`bytes`: kotlin.ByteArray) {
        return uniffiRustCallAsync(
            callWithPointer { thisPtr ->
                UniffiLib.uniffi_iroh_kmp_ffi_fn_method_nativestream_write_chunk(
                    thisPtr,
                    FfiConverterByteArray.lower(`bytes`),
                )
            },
            { future, callback, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_poll_void(future, callback, continuation) },
            { future, continuation -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_complete_void(future, continuation) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_free_void(future) },
            { future -> UniffiLib.ffi_iroh_kmp_ffi_rust_future_cancel_void(future) },
            // lift function
            { Unit },
            
            // Error FFI converter
            BridgeExceptionErrorHandler,
        )
    }


    
    
    public actual companion object
    
}





internal object FfiConverterTypeNativeStream: FfiConverter<NativeStream, Pointer> {

    override fun lower(value: NativeStream): Pointer {
        return value.uniffiClonePointer()
    }

    override fun lift(value: Pointer): NativeStream {
        return NativeStream(value)
    }

    override fun read(buf: ByteBuffer): NativeStream {
        // The Rust code always writes pointers as 8 bytes, and will
        // fail to compile if they don't fit.
        return lift(buf.getLong().toPointer())
    }

    override fun allocationSize(value: NativeStream): ULong = 8UL

    override fun write(value: NativeStream, buf: ByteBuffer) {
        // The Rust code always expects pointers written as 8 bytes,
        // and will fail to compile if they don't fit.
        buf.putLong(lower(value).toLong())
    }
}




internal object FfiConverterTypeNativeAddress: FfiConverterRustBuffer<NativeAddress> {
    override fun read(buf: ByteBuffer): NativeAddress {
        return NativeAddress(
            FfiConverterString.read(buf),
            FfiConverterSequenceString.read(buf),
            FfiConverterSequenceString.read(buf),
        )
    }

    override fun allocationSize(value: NativeAddress): ULong = (
            FfiConverterString.allocationSize(value.`id`) +
            FfiConverterSequenceString.allocationSize(value.`ipAddresses`) +
            FfiConverterSequenceString.allocationSize(value.`relayUrls`)
    )

    override fun write(value: NativeAddress, buf: ByteBuffer) {
        FfiConverterString.write(value.`id`, buf)
        FfiConverterSequenceString.write(value.`ipAddresses`, buf)
        FfiConverterSequenceString.write(value.`relayUrls`, buf)
    }
}




internal object BridgeExceptionErrorHandler : UniffiRustCallStatusErrorHandler<BridgeException> {
    override fun lift(errorBuf: RustBufferByValue): BridgeException = FfiConverterTypeBridgeError.lift(errorBuf)
}

internal object FfiConverterTypeBridgeError : FfiConverterRustBuffer<BridgeException> {
    override fun read(buf: ByteBuffer): BridgeException {
        return when (buf.getInt()) {
            1 -> BridgeException.InvalidInput(
                FfiConverterString.read(buf),
                )
            2 -> BridgeException.Closed()
            3 -> BridgeException.Transport(
                FfiConverterString.read(buf),
                )
            else -> throw RuntimeException("invalid error enum value, something is very wrong!!")
        }
    }

    override fun allocationSize(value: BridgeException): ULong {
        return when (value) {
            is BridgeException.InvalidInput -> (
                // Add the size for the Int that specifies the variant plus the size needed for all fields
                4UL
                + FfiConverterString.allocationSize(value.`detail`)
            )
            is BridgeException.Closed -> (
                // Add the size for the Int that specifies the variant plus the size needed for all fields
                4UL
            )
            is BridgeException.Transport -> (
                // Add the size for the Int that specifies the variant plus the size needed for all fields
                4UL
                + FfiConverterString.allocationSize(value.`detail`)
            )
        }
    }

    override fun write(value: BridgeException, buf: ByteBuffer) {
        when (value) {
            is BridgeException.InvalidInput -> {
                buf.putInt(1)
                FfiConverterString.write(value.`detail`, buf)
                Unit
            }
            is BridgeException.Closed -> {
                buf.putInt(2)
                Unit
            }
            is BridgeException.Transport -> {
                buf.putInt(3)
                FfiConverterString.write(value.`detail`, buf)
                Unit
            }
        }.let { /* this makes the `when` an expression, which ensures it is exhaustive */ }
    }
}





internal object FfiConverterTypeNativePath: FfiConverterRustBuffer<NativePath> {
    override fun read(buf: ByteBuffer): NativePath = try {
        NativePath.values()[buf.getInt() - 1]
    } catch (e: IndexOutOfBoundsException) {
        throw RuntimeException("invalid enum value, something is very wrong!!", e)
    }

    override fun allocationSize(value: NativePath): ULong = 4UL

    override fun write(value: NativePath, buf: ByteBuffer) {
        buf.putInt(value.ordinal + 1)
    }
}




internal object FfiConverterOptionalByteArray: FfiConverterRustBuffer<kotlin.ByteArray?> {
    override fun read(buf: ByteBuffer): kotlin.ByteArray? {
        if (buf.get().toInt() == 0) {
            return null
        }
        return FfiConverterByteArray.read(buf)
    }

    override fun allocationSize(value: kotlin.ByteArray?): ULong {
        if (value == null) {
            return 1UL
        } else {
            return 1UL + FfiConverterByteArray.allocationSize(value)
        }
    }

    override fun write(value: kotlin.ByteArray?, buf: ByteBuffer) {
        if (value == null) {
            buf.put(0)
        } else {
            buf.put(1)
            FfiConverterByteArray.write(value, buf)
        }
    }
}




internal object FfiConverterOptionalTypeNativePath: FfiConverterRustBuffer<NativePath?> {
    override fun read(buf: ByteBuffer): NativePath? {
        if (buf.get().toInt() == 0) {
            return null
        }
        return FfiConverterTypeNativePath.read(buf)
    }

    override fun allocationSize(value: NativePath?): ULong {
        if (value == null) {
            return 1UL
        } else {
            return 1UL + FfiConverterTypeNativePath.allocationSize(value)
        }
    }

    override fun write(value: NativePath?, buf: ByteBuffer) {
        if (value == null) {
            buf.put(0)
        } else {
            buf.put(1)
            FfiConverterTypeNativePath.write(value, buf)
        }
    }
}




internal object FfiConverterSequenceString: FfiConverterRustBuffer<List<kotlin.String>> {
    override fun read(buf: ByteBuffer): List<kotlin.String> {
        val len = buf.getInt()
        return List<kotlin.String>(len) {
            FfiConverterString.read(buf)
        }
    }

    override fun allocationSize(value: List<kotlin.String>): ULong {
        val sizeForLength = 4UL
        val sizeForItems = value.sumOf { FfiConverterString.allocationSize(it) }
        return sizeForLength + sizeForItems
    }

    override fun write(value: List<kotlin.String>, buf: ByteBuffer) {
        buf.putInt(value.size)
        value.iterator().forEach {
            FfiConverterString.write(it, buf)
        }
    }
}














// Async support

internal const val UNIFFI_RUST_FUTURE_POLL_READY = 0.toByte()
internal const val UNIFFI_RUST_FUTURE_POLL_MAYBE_READY = 1.toByte()

internal val uniffiContinuationHandleMap = UniffiHandleMap<CancellableContinuation<Byte>>()

// FFI type for Rust future continuations
internal suspend fun<T, F, E: kotlin.Exception> uniffiRustCallAsync(
    rustFuture: Long,
    pollFunc: (Long, UniffiRustFutureContinuationCallback, Long) -> Unit,
    completeFunc: (Long, UniffiRustCallStatus) -> F,
    freeFunc: (Long) -> Unit,
    cancelFunc: (Long) -> Unit,
    liftFunc: (F) -> T,
    errorHandler: UniffiRustCallStatusErrorHandler<E>
): T {
    return withContext(Dispatchers.IO) {
        try {
            do {
                val pollResult = suspendCancellableCoroutine<Byte> { continuation ->
                    val handle = uniffiContinuationHandleMap.insert(continuation)
                    continuation.invokeOnCancellation {
                        cancelFunc(rustFuture)
                    }
                    pollFunc(
                        rustFuture,
                        uniffiRustFutureContinuationCallbackCallback,
                        handle
                    )
                }
            } while (pollResult != UNIFFI_RUST_FUTURE_POLL_READY);

            return@withContext liftFunc(
                uniffiRustCallWithError(errorHandler) { status -> completeFunc(rustFuture, status) }
            )
        } finally {
            freeFunc(rustFuture)
        }
    }
}

internal val uniffiRustFutureContinuationCallbackCallback = staticCFunction { handle: Long, pollResult: Byte ->
    uniffiContinuationHandleMap.remove(handle).resume(pollResult)
}