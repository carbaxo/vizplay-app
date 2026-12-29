package com.carbaxo.torrentbox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.compose.setContent
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.File
import java.time.Duration

/**
 * Recorre la app de verdad en tamaño móvil, tableta y tele y guarda una imagen de cada
 * pantalla, para revisar las proporciones sin tener los aparatos delante. Necesita red
 * y la clave de TMDB, así que solo corre si se pide:
 *
 *     CAPTURAS=1 ./gradlew testDebugUnitTest --tests '*Capturas*' -PTMDB_KEY=…
 *
 * Las deja en app/build/capturas. Cada recorrido es una clase con su propio proceso
 * (forkEvery): el reloj de Compose no sobrevive de una prueba a la siguiente.
 */
abstract class Capturas {
    protected lateinit var a: MainActivity

    protected fun abrir(tele: Boolean) {
        assumeTrue(System.getenv("CAPTURAS") == "1")
        val ctx = RuntimeEnvironment.getApplication()
        if (tele) shadowOf(ctx.packageManager).setSystemFeature("android.software.leanback", true)
        val posters = mapOf(
            "Interstellar" to "gEU2QniE6E77NI6lCU6MxlNBvIx.jpg", "Breaking Bad" to "ggFHVNu6YYI5L9pCfOacjizRGt.jpg",
            "Pulp Fiction" to "d5iIlFn5s0ImszYzBPb8JPIfbXD.jpg", "Matrix" to "f89U3ADr1oiB1s9GkdPOEpXUk5H.jpg"
        )
        fun p(key: String, name: String, pos: Int, at: Int, s: Int? = null, e: Int? = null) =
            """{"key":"$key","titleId":"${key.split(":").take(2).joinToString(":")}","name":"$name","position":$pos,""" +
                """"poster":"https://image.tmdb.org/t/p/w342/${posters[name]}",""" +
                """"duration":7200,"watched":${pos > 6500},"updatedAt":"2025-01-0$at"""" +
                (if (s != null) ""","season":$s,"episode":$e""" else "") + "}"
        ctx.getSharedPreferences("tcv_prefs", Context.MODE_PRIVATE).edit().putString(
            "progress",
            "[" + listOf(
                p("movie:157336", "Interstellar", 2500, 9), p("series:1396:1:2", "Breaking Bad", 7100, 8, 1, 2),
                p("movie:680", "Pulp Fiction", 5400, 7), p("movie:603", "Matrix", 7100, 6)
            ).joinToString(",") + "]"
        ).commit()
        fun d(id: Int, name: String, estado: String, gb: Double, hecho: Double = 1.0, e: Int = -1) =
            """{"id":"d$id$e","name":"$name.1080p.mkv","file":"/x/$id$e","state":"$estado","bytes":${(gb * hecho * 1e9).toLong()},""" +
                """"total":${(gb * 1e9).toLong()},"tmdbId":$id,"type":"${if (e > 0) "series" else "movie"}","season":${if (e > 0) 1 else -1},""" +
                """"episode":$e,"title":"$name","poster":"https://image.tmdb.org/t/p/w342/${posters[name]}"}"""
        ctx.getSharedPreferences("torrentbox_dl", Context.MODE_PRIVATE).edit().putString(
            "jobs",
            "[" + listOf(
                d(603, "Matrix", "done", 3.1), d(1396, "Breaking Bad", "done", 1.4, e = 2), d(1396, "Breaking Bad", "done", 1.5, e = 1),
                d(680, "Pulp Fiction", "done", 4.2), """{"id":"x","name":"Boda de Ana.mp4","file":"/x/b","state":"done","bytes":900000000,"total":900000000}""",
                """{"id":"r","name":"RobotsM1080.www.newpct.com.mkv","file":"/x/r","state":"done","bytes":892000,"total":892000}""",
                """{"id":"p7","name":"Los.Protegidos.1x07.DVB.XviD.[www.DivxTotaL.com].avi","file":"/x/p7","state":"done","bytes":837000000,"total":837000000}""",
                """{"id":"p6","name":"Los.Protegidos.1x06.DVB.XviD.[www.DivxTotaL.com].avi","file":"/x/p6","state":"done","bytes":799000000,"total":799000000}""",
                d(157336, "Interstellar", "running", 6.3, 0.42), d(1396, "Breaking Bad", "paused", 1.3, 0.7, 3)
            ).joinToString(",") + "]"
        ).commit()
        // Si algo se queda dando vueltas, que se sepa dónde en vez de esperar sin fin
        val yo = Thread.currentThread()
        kotlin.concurrent.thread(isDaemon = true) {
            Thread.sleep(110_000)
            repeat(4) {
                File("build/capturas").mkdirs()
                File("build/capturas/atasco-${javaClass.simpleName}.txt")
                    .appendText(yo.stackTrace.take(70).joinToString("\n") + "\n\n----\n\n")
                Thread.sleep(700)
            }
            Runtime.getRuntime().halt(3)
        }
        // Sin mapas de bits de hardware: no se pueden pintar en una imagen
        coil.Coil.setImageLoader(
            coil.ImageLoader.Builder(ctx).allowHardware(false).build()
        )
        org.robolectric.shadows.ShadowLog.stream = System.out
        // Una tele no tiene modo táctil; con él puesto, Compose no enfoca nada
        if (tele) androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        a = Robolectric.buildActivity(MainActivity::class.java).setup().windowFocusChanged(true).get()
        // Un fotograma cada 16 ms, como un aparato. Por defecto el reloj no avanza entre
        // fotogramas y un desplazamiento se queda dando vueltas en el primero.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    /** Al arrancar nada puede estar bajando: se le hace avanzar aquí. */
    protected fun bajando() {
        Downloads.mark("d157336-1", Downloads.RUNNING)
        Downloads.progress("d157336-1", 2_646_000_000, 6_300_000_000, 8_400_000)
    }

    /** Deja pasar tiempo de verdad (red) y de animaciones a la vez. */
    protected fun espera(ms: Int) = repeat(ms / 16) { i ->
        Thread.sleep(8)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        // Aquí nadie repinta la ventana, y Compose coloca lo nuevo al pintar: sin esto,
        // las pantallas recién abiertas no existen para el foco ni piden sus imágenes
        if (i % 5 == 0) a.window.decorView.draw(Canvas(lienzo))
    }
    private val lienzo by lazy { Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888) }

    protected fun foto(nombre: String, v: android.view.View = a.window.decorView) {
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        val f = File("build/capturas/$nombre.jpg").apply { parentFile!!.mkdirs() }
        f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) }
    }

    /** Un diálogo es una ventana aparte: se pinta esa y no la de la pantalla. */
    protected fun dialogo(nombre: String, c: @androidx.compose.runtime.Composable () -> Unit) {
        a.setContent { VizTheme { c() } }
        espera(1000)
        val v = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
        repeat(8) { v.draw(Canvas(lienzo)); espera(500) }
        foto(nombre, v)
    }

    protected fun tecla(k: Int, veces: Int = 1) = repeat(veces) {
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, k))
        a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, k))
        espera(700)
    }

    /** En fracciones de la pantalla. */
    protected fun toca(x: Double, y: Double) {
        val v = a.window.decorView
        val t = SystemClock.uptimeMillis()
        for (ac in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            a.dispatchTouchEvent(MotionEvent.obtain(t, SystemClock.uptimeMillis(), ac, (x * v.width).toFloat(), (y * v.height).toFloat(), 0))
            espera(100)
        }
    }

    protected fun tactil(n: String, abajo: Boolean) {
        espera(12000); bajando(); foto("$n-1-inicio")
        // Las pestañas: abajo en el móvil, a la izquierda en lo ancho
        for (i in 1..5) {
            if (abajo) toca((i + 0.5) / 6, 0.965) else toca(0.03, listOf(0.0, 0.36, 0.45, 0.53, 0.61, 0.69)[i])
            espera(if (i == 4) 5000 else 1200); foto("$n-${i + 1}-pestana")
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
class CapturasMovilTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(false)
        tactil("movil", true)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
class CapturasMovilFichaTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(false)
        espera(12000)
        toca(0.5, 0.2)
        Speed.test()     // sin Real-Debrid no se mide sola
        espera(12000)
        foto("movil-6-pelicula")
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1280dp-h800dp-land-mdpi")
class CapturasTabletaTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(false)
        tactil("tableta", false)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class CapturasTeleTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(true)
        espera(12000)
        foto("tele-1-inicio")
        tecla(KeyEvent.KEYCODE_DPAD_RIGHT)
        foto("tele-2-derecha")
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        foto("tele-2b-abajo")
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        espera(1500)
        foto("tele-3-abajo")
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        Speed.test()
        espera(12000)
        foto("tele-4-ficha")
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        foto("tele-5-ficha-abajo")
        tecla(KeyEvent.KEYCODE_BACK)
        espera(1500)
        foto("tele-6-vuelta")
        tecla(KeyEvent.KEYCODE_DPAD_LEFT, 3)
        espera(800)
        foto("tele-7-menu")
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        espera(1500)
        foto("tele-8-buscar")
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class CapturasTeleSerieTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(true)
        // El «Siguiente» de la serie sale segundo, cuando TMDB ha dado los capítulos
        espera(12000)
        // «Continuar viendo» lleva solo lo del tipo elegido: se pasa a Series
        tecla(KeyEvent.KEYCODE_DPAD_UP)
        tecla(KeyEvent.KEYCODE_DPAD_RIGHT)
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        espera(6000)
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        foto("tele-9-antes")
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        espera(12000)
        foto("tele-9-serie")
        tecla(KeyEvent.KEYCODE_DPAD_RIGHT)
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        foto("tele-9b-episodios")
    }
}

/** La lista para cambiar de enlace con algo puesto, que es una ventana aparte. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class CapturasTeleEnlacesTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(true)
        Speed.test()
        espera(3000)
        a.setContent { VizTheme { ChangeLink(PlayCtx(157336, "movie", name = "Interstellar"), 169, {}) { _, _ -> } } }
        espera(1000)
        val v = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
        repeat(8) { v.draw(Canvas(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))); espera(1000) }
        foto("tele-10-enlaces", v)
    }
}

/** Descargas con el mando: lo que baja, lo que hay, su menú y los capítulos de una serie. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class CapturasTeleDescargasTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(true)
        espera(8000); bajando()
        tecla(KeyEvent.KEYCODE_DPAD_LEFT, 2)
        tecla(KeyEvent.KEYCODE_DPAD_DOWN, 4)
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        espera(3000)
        tecla(KeyEvent.KEYCODE_DPAD_RIGHT)
        tecla(KeyEvent.KEYCODE_DPAD_DOWN)
        foto("tele-11-descargas")
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        espera(1500)
        foto("tele-12-descargas-serie")
        tecla(KeyEvent.KEYCODE_BACK)
        espera(1500)
        foto("tele-13-descargas-vuelta")
    }
}

/** Una serie en el móvil: descargar un capítulo o la temporada, y sus descargas. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
class CapturasMovilSerieTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(false)
        val t = Tmdb.Title(1396, "Breaking Bad", "Breaking Bad", "2008", null, 8.9, "series")
        a.setContent { VizTheme { DetailScreen(OpenReq(t), {}, { _, _ -> }, {}) } }
        espera(12000)
        foto("movil-7-serie")
        a.setContent { VizTheme { DownloadsScreen({ _, _ -> }, {}, {}) } }
        espera(5000)
        toca(0.18, 0.55)
        espera(1500)
        foto("movil-8-serie-descargada")
    }
}

/** Entrar con un QR: el código en la tele. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class CapturasTeleQrTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(true)
        dialogo("tele-14-qr") { QrLoginDialog {} }
    }
}

/** Entrar con un QR: el código en la tablet y la confirmación en el móvil. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi")
class CapturasMovilQrTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(false)
        dialogo("movil-9-qr") { QrLoginDialog {} }
        dialogo("movil-11-pistas") {
            TrackDialog(
                listOf(CastPlan.Pick("a", "Español"), CastPlan.Pick("b", "Inglés")),
                listOf(CastPlan.Pick("c", "Español"), CastPlan.Pick("d", "Inglés")), "a", "c", false, {}
            ) { _, _ -> }
        }
        Sync.email = "ejemplo@correo.com"
        QrLogin.offer(QrLogin.text(QrLogin.Target("192.168.1.20", 4000, ByteArray(32), "Tablet")))
        dialogo("movil-10-qr-confirmar") { QrConfirm() }
    }
}

/** «En directo» con el mando: del menú a la lista, pasando por el buscador. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class CapturasTeleDirectoTest : Capturas() {
    @Test
    fun recorrido() {
        abrir(true)
        AceStream.add("acestream://0123456789abcdef0123456789abcdef01234567", "Canal de prueba")
        espera(6000)
        tecla(KeyEvent.KEYCODE_DPAD_LEFT, 2)
        tecla(KeyEvent.KEYCODE_DPAD_DOWN, 3)
        tecla(KeyEvent.KEYCODE_DPAD_CENTER)
        espera(1500)
        tecla(KeyEvent.KEYCODE_DPAD_RIGHT)
        foto("tele-15-directo")
        tecla(KeyEvent.KEYCODE_DPAD_DOWN, 3)
        foto("tele-16-directo-abajo")
    }
}
