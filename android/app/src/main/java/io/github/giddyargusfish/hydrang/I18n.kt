package io.github.giddyargusfish.hydrang

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.zip.CRC32

/**
 * UI text lookup. Source code writes the English text; the string resource
 * name is derived from it (see android/tools/gen_strings.py, which generates
 * values(-xx)/strings_ui.xml with the same rule), so Android's normal locale
 * resolution picks the translation and falls back to English.
 */
object I18n {
    private val ids = HashMap<String, Int>()

    fun key(text: String): String {
        val slug = text.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)
        val crc = CRC32().apply { update(text.toByteArray(Charsets.UTF_8)) }.value
        return "t_" + slug + "_" + String.format("%08x", crc)
    }

    @Synchronized
    fun id(context: Context, text: String): Int = ids.getOrPut(text) {
        context.resources.getIdentifier(key(text), "string", context.packageName)
    }
}

/** Translated [text], or [text] itself when no translation resource exists. */
fun Context.tr(text: String): String {
    val id = I18n.id(this, text)
    return if (id != 0) getString(id) else text
}

@Composable
fun tr(text: String): String {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    return remember(text, configuration) { context.tr(text) }
}
