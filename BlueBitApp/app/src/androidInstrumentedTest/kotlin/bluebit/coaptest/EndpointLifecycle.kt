package bluebit.coaptest

import com.fitbit.goldengate.bindings.DataSinkDataSource
import com.fitbit.goldengate.bindings.coap.CoapEndpoint
import com.fitbit.goldengate.bindings.coap.ResourceHandlerRegistration
import com.fitbit.goldengate.bindings.coap.handler.ResourceHandler

/**
 * Test-only lifecycle guard around one real production CoapEndpoint, using the production
 * registration/unregistration API. It enforces the Phase 14 ordering contract and prevents
 * repeated native lifecycle calls in tests.
 */
enum class EndpointLifecycleState {
    CREATED,
    ATTACHED,
    REGISTERED,
    UNREGISTERED,
    DETACHED,
    CLOSED,
}

class EndpointLifecycle(
    val endpoint: CoapEndpoint,
    private val attachFn: (CoapEndpoint, DataSinkDataSource) -> Unit,
    private val registerFn: (CoapEndpoint, String, ResourceHandler, Byte) -> ResourceHandlerRegistration,
    private val unregisterFn: (CoapEndpoint, String) -> Boolean,
    private val detachFn: (CoapEndpoint) -> Unit = { it.detach() },
    private val closeFn: (CoapEndpoint) -> Unit = { it.close() },
) {
    var state: EndpointLifecycleState = EndpointLifecycleState.CREATED
        private set

    var isAttached: Boolean = false
        private set

    val history: MutableList<EndpointLifecycleState> = mutableListOf(EndpointLifecycleState.CREATED)
    private val handlers = linkedMapOf<String, ResourceHandlerRegistration>()

    fun registeredPaths(): Set<String> = handlers.keys.toSet()

    fun attach(link: DataSinkDataSource) {
        check(state == EndpointLifecycleState.CREATED) { "attach requires CREATED, was $state" }
        check(!isAttached) { "endpoint is already attached" }
        attachFn(endpoint, link)
        isAttached = true
        transition(EndpointLifecycleState.ATTACHED)
    }

    fun register(
        path: String,
        handler: ResourceHandler,
        group: Byte = 0,
    ): ResourceHandlerRegistration {
        check(
            state == EndpointLifecycleState.CREATED ||
                state == EndpointLifecycleState.ATTACHED ||
                state == EndpointLifecycleState.REGISTERED ||
                state == EndpointLifecycleState.UNREGISTERED,
        ) { "register not allowed in state $state" }
        check(!handlers.containsKey(path)) { "duplicate registration for path '$path'" }
        val registration = registerFn(endpoint, path, handler, group)
        check(registration.isRegistered) { "registration is not active after registration" }
        handlers[path] = registration
        transition(EndpointLifecycleState.REGISTERED)
        return registration
    }

    /**
     * Returns true only when a native unregister call was made. Repeated calls after the handler
     * has been removed are intentional no-ops and never touch a freed native reference.
     */
    fun unregister(path: String): Boolean {
        if (state == EndpointLifecycleState.CREATED ||
            state == EndpointLifecycleState.DETACHED ||
            state == EndpointLifecycleState.CLOSED
        ) {
            return false
        }
        handlers[path] ?: return false
        val result = unregisterFn(endpoint, path)
        check(result) { "production unregister returned false for '$path'" }
        handlers.remove(path)
        if (handlers.isEmpty()) {
            transition(EndpointLifecycleState.UNREGISTERED)
        }
        return true
    }

    /** Returns false for repeated detach calls and does not issue a second native detach. */
    fun detach(): Boolean {
        if (!isAttached || state == EndpointLifecycleState.DETACHED || state == EndpointLifecycleState.CLOSED) {
            return false
        }
        check(handlers.isEmpty()) { "cannot detach while handlers are registered: ${handlers.keys}" }
        detachFn(endpoint)
        isAttached = false
        transition(EndpointLifecycleState.DETACHED)
        return true
    }

    /** Returns false for repeated close calls and does not issue a second native destroy. */
    fun close(): Boolean {
        if (state == EndpointLifecycleState.CLOSED) {
            return false
        }
        check(handlers.isEmpty()) { "cannot close while handlers are registered: ${handlers.keys}" }
        if (isAttached) {
            check(state == EndpointLifecycleState.DETACHED) {
                "attached endpoint must detach before close; state=$state"
            }
        }
        closeFn(endpoint)
        transition(EndpointLifecycleState.CLOSED)
        return true
    }

    /** Best-effort ordered cleanup for test finally blocks. */
    fun cleanup() {
        handlers.keys.toList().forEach { runCatching { unregister(it) } }
        if (isAttached && state != EndpointLifecycleState.CLOSED) {
            runCatching { detach() }
        }
        if (state != EndpointLifecycleState.CLOSED) {
            runCatching { close() }
        }
    }

    private fun transition(next: EndpointLifecycleState) {
        state = next
        history.add(next)
    }
}
