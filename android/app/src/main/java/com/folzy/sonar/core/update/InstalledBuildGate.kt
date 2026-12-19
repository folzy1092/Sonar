package com.folzy.sonar.core.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class BuildAccessReply(
    val platform: String, val build: Int, val tag: String, val allowed: Boolean, val reason: String,
    val channel: String? = null, @SerialName("valid_until_ms") val until: Long? = null,
    @SerialName("fallback_channel") val fallback: String,
    @SerialName("offline_until_ms") val offlineUntil: Long? = null,
)

/** Cold-start external intents must not cross an account boundary while the gate is being resolved. */
internal class PendingSessionAction<T>(private val epoch: Long, private val value: T) {
    fun forSession(current: Long): T? = value.takeIf { current == epoch }
}

internal sealed interface BuildAccessState {
    data object Public : BuildAccessState
    data class Private(val deadline: Long, val wallDeadline: Long) : BuildAccessState
    data object Checking : BuildAccessState
    data object Denied : BuildAccessState
    data object Offline : BuildAccessState
}

/** Installed build identity never comes from settings/update channel. The only durable grant is public release.
 * Private leases live in this process only. The monotonic deadline cannot be extended by moving the wall clock back.
 * The generation isolates both session changes (even same-account re-login) and reordered foreground requests. */
internal class InstalledBuildGate(
    private val enabled: Boolean, private val build: Int, wasPublic: Boolean,
    private val persistPublic: (Boolean) -> Unit, private val elapsed: () -> Long,
    private val wall: () -> Long,
) {
    private var generation = 0L
    private var public = wasPublic
    private var offlineLease: BuildAccessState.Private? = null
    private val initial get() = if (!enabled || public) BuildAccessState.Public else BuildAccessState.Checking
    private val mutable = MutableStateFlow<BuildAccessState>(initial)
    val state = mutable.asStateFlow()

    internal class Request(val generation: Long, val start: Long)
    @Synchronized fun begin() = Request(++generation, elapsed())
    @Synchronized fun invalidate() { generation++; offlineLease = null; mutable.value = initial }
    @Synchronized fun permits() = when (val v = mutable.value) {
        BuildAccessState.Public -> true
        is BuildAccessState.Private -> valid(v)
        else -> false
    }

    private fun valid(lease: BuildAccessState.Private) = elapsed() < lease.deadline && wall() < lease.wallDeadline

    @Synchronized fun accept(r: Request, session: Boolean, reply: BuildAccessReply) {
        if (!enabled || r.generation != generation) return
        if (reply.platform != "android" || reply.build != build || reply.tag != "android-build-$build" ||
            reply.fallback != "release") { reject(r); return }
        offlineLease = null
        if (reply.allowed && reply.reason == "public" && reply.channel == "release" && reply.until == null && reply.offlineUntil == null) {
            if (!public) persistPublic(true)
            public = true
            mutable.value = BuildAccessState.Public
            return
        }
        // An authoritative non-public verdict supersedes even a previous public receipt.
        if (public) persistPublic(false)
        public = false
        if (reply.allowed && session && reply.reason == "entitled" &&
            reply.channel in setOf("dev", "beta", "release") && reply.until != null) {
            val now = wall()
            val tick = elapsed()
            fun lease(until: Long, budget: Long): BuildAccessState.Private? {
                if (now < 0 || until <= now || tick < 0 || tick > Long.MAX_VALUE - budget) return null
                val left = minOf(until - now, budget)
                return BuildAccessState.Private(minOf(tick + left, r.start + budget), minOf(until, now + left))
                    .takeIf(::valid)
            }
            if (reply.offlineUntil == null || reply.offlineUntil >= reply.until) {
                val online = lease(reply.until, MAX_LEASE_MS)
                if (online != null) {
                    offlineLease = reply.offlineUntil?.let { lease(it, MAX_OFFLINE_MS) }
                    mutable.value = online
                    return
                }
            }
        }
        mutable.value = BuildAccessState.Denied
    }

    @Synchronized fun fail(r: Request) {
        if (!enabled || r.generation != generation) return
        offlineLease?.takeIf(::valid)?.let { mutable.value = it; return }
        offlineLease = null
        if (!permits()) mutable.value = BuildAccessState.Offline
    }

    @Synchronized fun reject(r: Request) {
        if (!enabled || r.generation != generation) return
        offlineLease = null
        if (public) persistPublic(false)
        public = false
        mutable.value = BuildAccessState.Denied
    }

    @Synchronized fun expire(lease: BuildAccessState.Private) {
        if (mutable.value == lease && !valid(lease)) mutable.value = BuildAccessState.Offline
    }

    companion object {
        const val MAX_LEASE_MS = 300_000L
        const val MAX_OFFLINE_MS = 3_600_000L
        const val RECHECK_MS = 30_000L
        // Never send an account credential to another service or accept its durable "public" claim.
        const val OFFICIAL_API = "https://try-sonar.ru/api"
        fun trustedApi(configuredAccountApi: String?): String? = OFFICIAL_API.takeIf { configuredAccountApi == it }
    }
}
