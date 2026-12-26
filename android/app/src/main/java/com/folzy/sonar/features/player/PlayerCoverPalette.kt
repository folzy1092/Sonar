package com.folzy.sonar.features.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import coil3.request.CachePolicy
import com.folzy.sonar.core.stats.Rgb
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Смена трека A → B → A создаёт три разные заявки, даже при повторе URL. */
internal class PlayerCoverRequest(url: String?, local: File?, offline: Boolean) {
    val source: Any? = local ?: url?.takeIf { it.isNotBlank() }
    // Сохраняем доступ к кэшу Coil. Перед сетевым вызовом Http.client повторно сверяет офлайн.
    val network = if (offline || local != null) CachePolicy.DISABLED else CachePolicy.ENABLED
}

/** Владелец в главном потоке. Проверяем заявку и при завершении, и до первого кадра нового трека. */
internal class PlayerCoverSamples<T : Any> {
    private var active: PlayerCoverRequest? = null
    private var sample by mutableStateOf<Pair<PlayerCoverRequest, T>?>(null)

    fun current(request: PlayerCoverRequest): T? = sample?.takeIf { it.first === request }?.second

    suspend fun update(request: PlayerCoverRequest, read: suspend (Any, CachePolicy) -> T?) {
        active = request
        sample = null
        val source = request.source ?: return
        val result = try {
            read(source, request.network)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        currentCoroutineContext().ensureActive()
        if (active === request && result != null) sample = request to result
    }
}

/** Интерполируем уже проверенные цвета поверхностей. Повторный расчёт OKLCH на каждом кадре не нужен. */
@ConsistentCopyVisibility
internal data class PlayerCoverPalette private constructor(private val colors: List<Rgb>) {
    operator fun get(role: PlayerSurfaceRole): Rgb = colors[role.ordinal]

    fun towards(target: PlayerCoverPalette, progress: Float): PlayerCoverPalette = when {
        progress <= 0f -> this
        progress >= 1f -> target
        else -> PlayerCoverPalette(PlayerSurfaceRole.entries.map { role ->
            PlayerSurfacePolicy.mix(this[role], target[role], progress.toDouble())
        })
    }

    companion object {
        fun from(accent: Rgb?, light: Boolean) = PlayerCoverPalette(
            PlayerSurfaceRole.entries.map { PlayerSurfacePolicy.tint(accent, it, light) },
        )
    }
}
