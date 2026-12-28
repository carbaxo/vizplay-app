package com.carbaxo.torrentbox

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Guarda por qué se cerró la app la última vez, para verlo en Ajustes. Se queda en el
 * aparato: no se manda a ningún sitio.
 */
object CrashLog {
    private var file: File? = null

    fun init(ctx: Context) {
        if (file != null) return
        file = File(ctx.filesDir, "ultimo-fallo.txt")
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { file?.writeText(describe(e)) }
            before?.uncaughtException(t, e)
        }
    }

    /** Sin direcciones: los enlaces de Real-Debrid son personales. */
    internal fun describe(e: Throwable): String =
        ("VizPlay ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} · " +
            SimpleDateFormat("d/M HH:mm", Locale.US).format(Date()) + "\n" + e.stackTraceToString())
            .replace(Regex("""\w+://\S+"""), "(enlace)").take(3000)

    fun last(): String? = runCatching { file?.takeIf { it.exists() }?.readText() }.getOrNull()?.ifBlank { null }
    fun clear() { runCatching { file?.delete() } }
}
