package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.FallbackPlan
import com.folzy.sonar.core.providers.Journal
import com.folzy.sonar.core.providers.TrackMatch
import kotlin.coroutines.cancellation.CancellationException

// Сверка пары одного трека при переносе по ссылке — зеркало iOS `Core/Import/PlaylistImportMatcher.swift`
// (`ImportMatcher`) и ПК `windows/src-tauri/src/services/import.rs` (`import_match` / `keeps_own` / `own_service`) +
// `services/fallback.rs` (`search_twin`). **Менять во всех местах: iOS, Windows, Android.**
// Сама оценка «название / исполнитель / длительность» — `TrackMatch` (`providers/Matching.kt`): длительность ±3 с, исполнитель
// совпадает, название ≥ 0.9, «версии» (remix, live, sped up…) те же. Лучше «не нашёлся», чем чужая версия.

object ImportMatcher {
    /**
     * Играет ли трек в Sonar сам (его сервис ищет и отдаёт поток) — тогда пару искать не нужно. Spotify (без потока),
     * убранный VK и свои файлы — ищутся.
     */
    fun keepsOwn(ref: String): Boolean {
        val parsed = ServiceRegistry.parse(ref) ?: return false
        return parsed.kind == RefKind.Track && parsed.info.id != ServiceID.Local && FallbackPlan.canBackUp(parsed.info)
    }

    /** Сервис трека-источника (неизвестные ref — null): в нём пару не ищем. */
    fun ownService(ref: String): ServiceID? =
        ServiceRegistry.parse(ref)?.takeIf { it.kind == RefKind.Track }?.info?.id

    /** Где искать пару: сервисы порядка без сервиса самого трека; у трека без сервиса — все. */
    fun services(track: Track, order: List<ServiceID>): List<ServiceID> {
        val from = ownService(track.ref) ?: return order
        return FallbackPlan.candidates(order, from, skip = emptyList())
    }

    /**
     * Пара одного трека: свой сервис играет — он сам; иначе первый найденный по порядку сервисов. Сбой сети или ключей
     * одного сервиса — пробуем следующий. Отмена выбрасывается наружу: остановленный импорт больше не ищет.
     */
    suspend fun match(
        track: Track,
        index: Int,
        order: List<ServiceID>,
        backend: ImportBackend,
        journal: Journal = Journal.None,
    ): ImportStep {
        if (keepsOwn(track.ref)) return ImportStep(index, ImportStatus.Kept, track)
        val wanted = TrackMatch.from(track)
        for (service in services(track, order)) {
            try {
                twin(wanted, service, backend, knownExplicit = !(track.ref.startsWith("catalog:apple:") || track.ref.startsWith("catalog:apple-file:") || track.ref.startsWith("catalog:vk-file:")))?.let { return ImportStep(index, ImportStatus.Found, it) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                journal.warn("[import] поиск в ${ServiceRegistry.info(service).name}: ${error.message}")
            }
        }
        return ImportStep(index, ImportStatus.Missing, null)
    }

    /** Тот же трек в выдаче сервиса (не больше двух запросов, `TrackMatch.queries`). */
    suspend fun twin(wanted: TrackMatch, service: ServiceID, backend: ImportBackend, knownExplicit: Boolean = true): Track? {
        for (query in wanted.queries) {
            // Сначала убираем отличающиеся издания. Иначе первый равный балл скрывает правильную запись.
            val found = backend.search(query, service).filter { (!knownExplicit || it.explicit == wanted.explicit) && ownService(it.ref) == service && keepsOwn(it.ref) }
            wanted.best(found, reuploads = service == ServiceID.Sc)?.let { return it }
        }
        return null
    }
}
