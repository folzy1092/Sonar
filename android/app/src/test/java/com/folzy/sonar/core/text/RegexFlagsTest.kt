package com.folzy.sonar.core.text

import org.junit.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * Тесты идут на обычной JVM, где `(?U)` (UNICODE_CHARACTER_CLASS) разрешён, а на Android движок ICU его не знает:
 * шаблон падает при создании, и приложение вылетает. Здесь ловим такие флаги в исходниках.
 */
class RegexFlagsTest {
    private val inlineFlags = Regex("""\(\?[a-zA-Z]*U[a-zA-Z]*[:)]""")

    @Test
    fun noUnicodeCharacterClassFlag() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "app/src/main/java") }
            .firstOrNull { it.isDirectory }
        assertTrue(root != null, "не нашли app/src/main/java")
        val bad = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().withIndex()
                    .filter { inlineFlags.containsMatchIn(it.value) }
                    .map { "${file.name}:${it.index + 1}" }
            }
            .toList()
        assertTrue(bad.isEmpty(), "флаг (?U) не работает на Android, замени на (?u): $bad")
    }
}
