package com.fitbit.goldengate.bindings.coap

import android.util.Log
import bluebit.fitbit.protocol.withCoapListenerCleanup
import com.fitbit.goldengate.bindings.DataSinkDataSource
import com.fitbit.goldengate.bindings.NativeReferenceCreationResult
import com.fitbit.goldengate.bindings.NativeReferenceWithCallback
import com.fitbit.goldengate.bindings.coap.data.IncomingResponse
import com.fitbit.goldengate.bindings.coap.data.OutgoingRequest
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandler
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandlerInvoker
import com.fitbit.goldengate.bindings.coap.handler.TrackedResourceHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class CoapEndpoint internal constructor(
    private val addResourceHandlerDelegate:
        ((String, ResourceHandler, Byte) -> AddResourceHandlerResult)?,
    private val removeResourceHandlerDelegate: ((Long) -> Int)?,
) : NativeReferenceWithCallback {

    constructor() : this(null, null)

    companion object {
        private const val TAG = "BlueBitGG_CoapEndpoint"
        const val MAX_RESOURCE_GROUP: Byte = 4
    }

    private var thisPointerWrapper: Long = 0
    private var dataSinkDataSource: DataSinkDataSource? = null
    private val isInitialized = AtomicBoolean(false)
    private val requestFilter = CoapGroupRequestFilter()
    private val schedulerExecutor = ThreadPoolExecutor(0, 1, 10L, TimeUnit.SECONDS, LinkedBlockingQueue())
    private val lifecycleLock = Any()
    private val resourceHandlers = LinkedHashMap<String, ResourceHandlerRegistration>()
    private val activeCallbacks = AtomicInteger(0)
    private var shutdownStarted = false
    private var shutdownCompleted = false

    data class AddResourceHandlerResult(val resultCode: Int, val handlerNativeReference: Long)
    data class ResponseForResult(val resultCode: Int, val nativeResponseListenerReference: Long)

    init {
        val result = create()
        if (result == null || !result.isSuccess) {
            throw RuntimeException("CoapEndpoint create failed: ${result?.resultCode}")
        }
        thisPointerWrapper = result.pointer
        Log.i(TAG, "CoapEndpoint created, ptr=0x${thisPointerWrapper.toString(16)}")

        val filterResult = attachFilter(thisPointerWrapper, requestFilter.getThisPointerWrapper())
        if (filterResult < 0) {
            throw RuntimeException("CoapEndpoint attachFilter failed: $filterResult")
        }
        isInitialized.set(true)
        Log.i(TAG, "CoapEndpoint initialized")
    }

    // Native methods — MUST match Fitbit's JNI signatures exactly
    private external fun create(): NativeReferenceCreationResult?
    private external fun addResourceHandler(j: Long, str: String, resourceHandler: ResourceHandler, b: Byte): AddResourceHandlerResult
    private external fun asDataSink(j: Long): Long
    private external fun asDataSource(j: Long): Long
    private external fun attach(j: Long, j2: Long, j3: Long): Int
    private external fun attachFilter(j: Long, j2: Long): Int
    private external fun destroy(j: Long): Int
    private external fun detach(j: Long, j2: Long): Int
    private external fun removeResourceHandler(j: Long): Int
    private external fun responseFor(j: Long, outgoingRequest: OutgoingRequest, coapResponseListener: CoapResponseListener): ResponseForResult
    private external fun responseForBlockwise(j: Long, outgoingRequest: OutgoingRequest, coapResponseListener: CoapResponseListener): ResponseForResult

    override fun getThisPointer(): Long = thisPointerWrapper

    override fun getThisPointerWrapper(): Long = thisPointerWrapper

    override fun onFree() {
        Log.i(TAG, "onFree called")
        thisPointerWrapper = 0
    }

    override fun setThisPointerWrapper(j: Long) {
        thisPointerWrapper = j
    }

    /**
     * Registers a production Kotlin resource handler for an inbound CoAP URI path.
     *
     * Leading '/' characters are normalized away. Empty/blank paths, trailing '/', empty path
     * segments, and invalid characters are rejected. Duplicate paths are rejected before any
     * native registration call. Native and Kotlin state are updated together; a native failure
     * leaves the Kotlin registration map untouched.
     */
    fun registerResourceHandler(
        path: String,
        handler: ResourceHandler,
        group: Byte = 0,
    ): ResourceHandlerRegistration {
        CoapCallbackContext.assertNotInCallback()
        val canonicalPath = normalizeCoapResourcePath(path)
        require(group in 0..MAX_RESOURCE_GROUP) {
            "Resource handler group must be in 0..$MAX_RESOURCE_GROUP, was $group"
        }

        synchronized(lifecycleLock) {
            if (shutdownStarted) {
                throw CoapResourceHandlerException(
                    "Cannot register resource handler '$canonicalPath': CoapEndpoint shutdown has begun",
                )
            }
            if (thisPointerWrapper == 0L || !isInitialized.get()) {
                throw CoapResourceHandlerException(
                    "Cannot register resource handler '$canonicalPath': CoapEndpoint is not initialized",
                )
            }
            if (resourceHandlers.containsKey(canonicalPath)) {
                throw CoapResourceHandlerException(
                    "Resource handler already registered for path '$canonicalPath'",
                )
            }

            val trackedHandler = TrackedResourceHandler(
                delegate = handler,
                onCallbackStart = { activeCallbacks.incrementAndGet() },
                onCallbackEnd = { activeCallbacks.decrementAndGet() },
            )
            val invoker = ResourceHandlerInvoker(trackedHandler)
            val registration = ResourceHandlerRegistration(
                endpoint = this,
                path = canonicalPath,
                group = group,
                handler = handler,
                trackedHandler = trackedHandler,
                invoker = invoker,
            )

            val result = try {
                addResourceHandlerNative(canonicalPath, trackedHandler, group)
            } catch (t: Throwable) {
                throw CoapResourceHandlerException(
                    "Native resource handler registration threw for path '$canonicalPath'",
                    cause = t,
                )
            }
            if (result.resultCode != 0 || result.handlerNativeReference == 0L) {
                throw CoapResourceHandlerException(
                    "Native resource handler registration failed for path '$canonicalPath' " +
                        "(code=${result.resultCode})",
                    errorCode = result.resultCode,
                )
            }

            registration.bindNativeReference(result.handlerNativeReference)
            try {
                resourceHandlers[canonicalPath] = registration
            } catch (t: Throwable) {
                val rollback = runCatching {
                    removeResourceHandlerNative(result.handlerNativeReference)
                }
                val failure = CoapResourceHandlerException(
                    "Failed to track registered resource handler '$canonicalPath'",
                    cause = t,
                )
                rollback.exceptionOrNull()?.let { failure.addSuppressed(it) }
                throw failure
            }
            return registration
        }
    }

    /**
     * Explicitly unregisters the handler for [path].
     *
     * Returns false for an unknown/already-removed path without calling native code. On native
     * unregistration failure, Kotlin tracking is retained and [CoapResourceHandlerException] is
     * thrown so the caller can decide how to recover.
     */
    fun unregisterResourceHandler(path: String): Boolean {
        CoapCallbackContext.assertNotInCallback()
        val canonicalPath = normalizeCoapResourcePath(path)
        synchronized(lifecycleLock) {
            val registration = resourceHandlers[canonicalPath] ?: return false
            val result = try {
                removeResourceHandlerNative(registration.nativeReference)
            } catch (t: Throwable) {
                throw CoapResourceHandlerException(
                    "Native resource handler unregistration threw for path '$canonicalPath'",
                    cause = t,
                )
            }
            if (result != 0) {
                throw CoapResourceHandlerException(
                    "Native resource handler unregistration failed for path '$canonicalPath' " +
                        "(code=$result)",
                    errorCode = result,
                )
            }
            registration.releaseOwnership()
            resourceHandlers.remove(canonicalPath)
            return true
        }
    }

    fun isResourceHandlerRegistered(path: String): Boolean {
        CoapCallbackContext.assertNotInCallback()
        val canonicalPath = normalizeCoapResourcePath(path)
        return synchronized(lifecycleLock) { resourceHandlers.containsKey(canonicalPath) }
    }

    fun registeredResourceHandlerPaths(): Set<String> {
        CoapCallbackContext.assertNotInCallback()
        return synchronized(lifecycleLock) { resourceHandlers.keys.toSet() }
    }

    /** Applies BlueBit filter-group semantics to the native request filter. */
    fun setRequestFilterGroup(mode: CoapGroupRequestFilterMode) {
        CoapCallbackContext.assertNotInCallback()
        requestFilter.setGroupTo(mode)
    }

    fun attach(dataSinkDataSource: DataSinkDataSource) {
        CoapCallbackContext.assertNotInCallback()
        val sourcePtr = dataSinkDataSource.getAsDataSourcePointer()
        val sinkPtr = dataSinkDataSource.getAsDataSinkPointer()
        if (sourcePtr == 0L || sinkPtr == 0L) {
            throw IllegalArgumentException("Invalid source/sink pointer: source=$sourcePtr sink=$sinkPtr")
        }
        synchronized(lifecycleLock) {
            if (shutdownStarted) {
                throw CoapResourceHandlerException("Cannot attach CoapEndpoint after shutdown has begun")
            }
            val result = attach(thisPointerWrapper, sourcePtr, sinkPtr)
            if (result < 0) {
                throw RuntimeException("CoapEndpoint attach failed: $result")
            }
            this.dataSinkDataSource = dataSinkDataSource
        }
        Log.i(TAG, "CoapEndpoint attached to stack")
    }

    fun detach() {
        CoapCallbackContext.assertNotInCallback()
        synchronized(lifecycleLock) {
            val dsd = dataSinkDataSource
            if (dsd != null && thisPointerWrapper != 0L) {
                val result = detach(thisPointerWrapper, dsd.getAsDataSourcePointer())
                if (result < 0) {
                    Log.w(TAG, "CoapEndpoint detach returned $result")
                }
                dataSinkDataSource = null
                Log.i(TAG, "CoapEndpoint detached from stack")
            }
        }
    }

    suspend fun sendRequest(request: OutgoingRequest): IncomingResponse = withContext(Dispatchers.IO) {
        val deferred = CompletableDeferred<IncomingResponse>()
        val listener = SingleCoapResponseListener { result ->
            result.fold(
                onSuccess = { deferred.complete(it) },
                onFailure = { deferred.completeExceptionally(it) }
            )
        }

        // Always release the native listener exactly once: success, error, exception,
        // timeout/cancellation. SingleCoapResponseListener also cleans up on terminal callbacks;
        // CoapNativeListenerCleanup makes the double call idempotent.
        withCoapListenerCleanup(listener::cleanupNativeListener) {
            val forceNonBlockwise = request.getForceNonBlockwise()
            Log.i(TAG, "Sending CoAP request method=${request.getMethod()} path options=${request.getOptions().size} forceNonBlockwise=$forceNonBlockwise")

            val result = if (forceNonBlockwise) {
                responseFor(thisPointerWrapper, request, listener)
            } else {
                responseForBlockwise(thisPointerWrapper, request, listener)
            }

            if (result.resultCode < 0) {
                throw RuntimeException("responseFor failed: ${result.resultCode}")
            }

            Log.i(TAG, "responseFor queued, nativeListenerRef=${result.nativeResponseListenerReference}")
            deferred.await()
        }
    }

    /**
     * Unregisters every tracked handler, detaches the attached endpoint, and destroys the native
     * endpoint in that order. Repeated calls after successful close are no-ops.
     *
     * If any native unregistration fails, Kotlin tracking is retained and close throws without
     * detaching/destroying the endpoint, preventing destruction with inconsistent handler state.
     */
    fun close() {
        CoapCallbackContext.assertNotInCallback()
        synchronized(lifecycleLock) {
            if (shutdownCompleted) return
            if (!shutdownStarted) {
                shutdownStarted = true
                isInitialized.set(false)
            }

            val failures = mutableListOf<String>()
            var firstErrorCode: Int? = null
            for (path in resourceHandlers.keys.toList()) {
                try {
                    unregisterResourceHandler(path)
                } catch (e: CoapResourceHandlerException) {
                    failures += "${path} (code=${e.errorCode ?: "unknown"})"
                    if (firstErrorCode == null) firstErrorCode = e.errorCode
                } catch (e: Throwable) {
                    failures += "${path} (${e.javaClass.simpleName})"
                }
            }
            if (resourceHandlers.isNotEmpty()) {
                throw CoapResourceHandlerException(
                    "Cannot close CoapEndpoint: resource handler unregistration failed for " +
                        resourceHandlers.keys.joinToString(", ") +
                        if (failures.isEmpty()) "" else " [${failures.joinToString("; ")}]",
                    errorCode = firstErrorCode,
                )
            }
            if (activeCallbacks.get() != 0) {
                throw CoapResourceHandlerException(
                    "Cannot close CoapEndpoint while a resource handler callback is active",
                )
            }

            detach()
            if (thisPointerWrapper != 0L) {
                val pointer = thisPointerWrapper
                destroy(pointer)
                thisPointerWrapper = 0
                Log.i(TAG, "CoapEndpoint destroyed")
            }
            requestFilter.close()
            schedulerExecutor.shutdown()
            shutdownCompleted = true
        }
    }

    private fun addResourceHandlerNative(
        path: String,
        handler: ResourceHandler,
        group: Byte,
    ): AddResourceHandlerResult =
        addResourceHandlerDelegate?.invoke(path, handler, group)
            ?: addResourceHandler(thisPointerWrapper, path, handler, group)

    private fun removeResourceHandlerNative(nativeReference: Long): Int =
        removeResourceHandlerDelegate?.invoke(nativeReference)
            ?: removeResourceHandler(nativeReference)
}

/**
 * Canonicalizes a CoAP resource path to the form native matching uses: no leading '/', no empty
 * segments, no trailing '/', no query/fragment markers, and no NUL/control characters.
 */
internal fun normalizeCoapResourcePath(path: String): String {
    require(path.isNotBlank()) { "CoAP resource path must not be blank" }
    var start = 0
    while (start < path.length && path[start] == '/') {
        start++
    }
    val canonical = path.substring(start)
    require(canonical.isNotEmpty()) { "CoAP resource path must contain at least one segment" }
    require(!canonical.endsWith('/')) { "CoAP resource path must not end with '/'" }
    require(canonical.split('/').all { it.isNotEmpty() }) {
        "CoAP resource path must not contain empty segments"
    }
    require(canonical.none { it == '\u0000' || it.isISOControl() || it == '?' || it == '#' }) {
        "CoAP resource path contains invalid characters"
    }
    return canonical
}
