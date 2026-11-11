package fr.pmietlicki.nonetchat

import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.util.concurrent.Executor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch

/** UI permission ownership is separate from ranging and target indications.
 * The plugin authenticates its original host/account. Neither this host nor an
 * OS grant enables the option; only the still-current Dart setting gesture may
 * do that after its observer has positively closed. */
internal class FindingUwbPermissionHost(
    private val scope: CoroutineScope,
    private val executor: Executor,
    private val bound: (Map<String, Any>) -> Boolean,
    private val activity: () -> ActivityPluginBinding?,
    private val drainCallbacks: suspend () -> Unit,
    private val released: () -> Unit,
) {
    private class Pending(val binding: Map<String, Any>,
        val activity: ActivityPluginBinding?) {
        lateinit var request: FindingUwbPermissionRequest
    }
    private var pending: Pending? = null
    val owned get() = pending != null
    private fun fields(call: MethodCall): Map<String, Any> {
        val raw = call.arguments as Map<*, *>
        require(listOf("id", "grant", "key", "purpose", "parameters", "peerAddress")
            .none { raw.containsKey(it) })
        val result = mutableMapOf<String, Any>()
        for (name in listOf("host", "account", "permissionToken")) {
            val value = raw[name] as? String ?: error("Missing local permission binding")
            val pattern = if (name == "account") "^[0-9a-f]{64}$" else "^[A-Za-z0-9_-]{24}$"
            require(Regex(pattern).matches(value))
            result[name] = value
        }
        return result.toMap()
    }
    private fun echo(binding: Map<String, Any>, state: String) = binding +
        mapOf("version" to 1, state to true)
    private fun close(owner: Pending, attempt: Int?, result: MethodChannel.Result?): Deferred<Unit> {
        val task = owner.request.close(attempt)
        scope.launch {
            try {
                task.await()
                check(owner.request.closed)
                if (pending === owner) { pending = null; released() }
                result?.success(echo(owner.binding, "closed"))
            } catch (_: Exception) {
                result?.error("UNAVAILABLE", "UWB permission observer release unconfirmed", null)
            }
        }
        return task
    }
    fun retireAll() { pending?.let { close(it, null, null) } }
    fun handle(call: MethodCall, result: MethodChannel.Result) {
        val binding = fields(call)
        check(bound(binding))
        when (call.method) {
            "requestUwbPermission" -> {
                val previous = pending
                val owner = if (previous != null) {
                    check(previous.binding == binding)
                    previous
                } else {
                    val original = activity()
                    val fresh = Pending(binding, original)
                    val current = { pending === fresh && bound(binding) &&
                        activity() === original }
                    val port = if (original != null)
                        FindingAndroidUwbPermission(original, executor, current)
                    else object : FindingUwbPermissionPort {
                        override fun readyToAsk() = false
                        override fun granted() = false
                        override fun observer(identity: Any, result: (Any, Boolean) -> Unit): FindingUwbPermissionObserver =
                            error("No foreground activity")
                    }
                    fresh.request = FindingUwbPermissionRequest(scope, port, current, drainCallbacks)
                    pending = fresh // Before listener registration/request/inline callback.
                    fresh
                }
                val task = owner.request.start()
                scope.launch {
                    try {
                        val granted = task.await()
                        result.success(echo(binding, "requested") + mapOf("granted" to
                            (granted && owner.request.accepted && pending === owner && bound(binding) &&
                                activity() === owner.activity)))
                    } catch (_: Exception) {
                        result.error("UNAVAILABLE", "UWB permission unavailable", null)
                    }
                }
            }
            "fenceUwbPermission" -> {
                pending?.takeIf { it.binding == binding }?.let { close(it, 0, null) }
                result.success(echo(binding, "retired"))
            }
            "closeUwbPermission" -> {
                val owner = pending
                if (owner == null) result.success(echo(binding, "closed"))
                else {
                    check(owner.binding == binding)
                    close(owner, call.argument<Int>("attempt") ?: error("Missing permission close attempt"), result)
                }
            }
            else -> error("Unknown local UWB permission method")
        }
    }
}
