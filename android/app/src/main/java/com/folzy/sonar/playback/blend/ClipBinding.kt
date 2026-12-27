package com.folzy.sonar.playback.blend

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext

/** Снимок на момент открытия. Повторная сверка нужна и после декодирования обеих проб. */
internal class ClipBinding private constructor(
    val edit: ClipEdit,
    val id: String,
    val store: ClipStore,
    private val resolve: (String) -> File?,
) {
    suspend fun verify(current: () -> Boolean) {
        check(id == identity(edit, resolve, current))
    }

    companion object {
        suspend fun open(edit: ClipEdit, root: File, key: String, resolve: (String) -> File?,
                         current: () -> Boolean) = withContext(Dispatchers.IO) {
            val id = identity(edit, resolve, current)
            ClipBinding(edit, id, ClipStore(root, key), resolve)
        }

        private suspend fun identity(edit: ClipEdit, resolve: (String) -> File?, valid: () -> Boolean) =
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                fun current() = job.isActive && valid()
                check(current())
                val a = edit.a.ref
                val b = edit.b.ref
                StitchReaders.reading(a) {
                    StitchReaders.reading(b) {
                        val first = checkNotNull(resolve(a))
                        val second = checkNotNull(resolve(b))
                        val stampA = first.lastModified() to first.length()
                        val stampB = second.lastModified() to second.length()
                        val left = ClipRecipe.fileId(first, ::current)
                        val right = if (first == second) left else ClipRecipe.fileId(second, ::current)
                        check(current() && first == resolve(a) && second == resolve(b))
                        check(stampA == (first.lastModified() to first.length()) &&
                            stampB == (second.lastModified() to second.length()))
                        ClipRecipe.edition(edit, left, right)
                    }
                }
            }
    }
}
