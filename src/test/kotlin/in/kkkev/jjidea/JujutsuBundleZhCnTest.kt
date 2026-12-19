package `in`.kkkev.jjidea

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.text.MessageFormat
import java.util.Properties

/**
 * [JujutsuBundle_zh_CN.properties] must use the same MessageFormat placeholders as the English
 * bundle for every key it translates. [JujutsuBundle] is a [com.intellij.DynamicBundle], which
 * loads `_zh_CN` only when the IDE language is Simplified Chinese and falls back to English for
 * any key the translation does not contain, so this check does not depend on the test JVM's locale.
 */
class JujutsuBundleZhCnTest {
    @Test
    fun `Simplified Chinese bundle matches translated keys and placeholders`() {
        val english = load("messages/JujutsuBundle.properties")
        val chinese = load("messages/JujutsuBundle_zh_CN.properties")

        // load() fails if the resource is missing or Properties cannot parse it.
        chinese.stringPropertyNames().isEmpty() shouldBe false

        val englishKeys = english.stringPropertyNames()
        // Missing English keys are intentional: DynamicBundle falls back to English for
        // untranslated keys, so a new key upstream never blocks development or fails CI.
        val problems = buildList {
            for (key in chinese.stringPropertyNames()) {
                if (key !in englishKeys) {
                    add("$key is not in the English bundle")
                    continue
                }
                val zhValue = chinese.getProperty(key)
                val tokens = placeholders(english.getProperty(key))
                val zhTokens = placeholders(zhValue)
                if (tokens.sorted() != zhTokens.sorted()) {
                    add("$key placeholders: en=$tokens zh=$zhTokens")
                }
                if (tokens.isNotEmpty() && tokens.all(NUMERIC::matches)) {
                    val maxIndex = tokens.maxOf { it.drop(1).takeWhile(Char::isDigit).toInt() }
                    val args = Array<Any>(maxIndex + 1) { it }
                    try {
                        MessageFormat.format(zhValue, *args)
                    } catch (e: IllegalArgumentException) {
                        add("$key MessageFormat: ${e.message}")
                    }
                }
            }
        }
        problems shouldBe emptyList()
    }

    private fun load(resource: String): Properties {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream(resource)) {
            "Missing classpath resource $resource"
        }
        return Properties().apply { stream.reader(Charsets.UTF_8).use { load(it) } }
    }

    private fun placeholders(value: String): List<String> = PLACEHOLDER.findAll(value).map { it.value }.toList()

    private companion object {
        private val PLACEHOLDER = Regex("""\{[^{}]*}""")
        private val NUMERIC = Regex("""\{\d+(?:,[^{}]*)?}""")
    }
}
