package com.carbaxo.torrentbox

import android.content.Intent
import androidx.media3.common.C
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** La máquina en la que corre el emulador: ahí emite el canal de prueba `scripts/emisor.sh`. */
private const val HOST = "10.0.2.2"

/** El motor de Ace Stream de verdad: recibe un canal de otra máquina y se ve en el reproductor. */
@RunWith(AndroidJUnit4::class)
class AceTest {

    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    @After fun quitarLoDePrueba() { AceStream.testEnv = emptyMap(); AceStream.testId = null }

    @Test fun unCanalSeVeYLuegoElMotorSePara() {
        // Si queda en marcha el de la otra prueba, no haría caso de los ajustes de esta
        val free = System.currentTimeMillis() + 20_000
        while (AceStream.running && System.currentTimeMillis() < free) Thread.sleep(500)
        val video = inst.context.assets.open("directo.ts").use { it.readBytes() }
        val sock = Socket(HOST, 7801)
        val out = sock.getOutputStream()
        out.write("PUT /broadcast/prueba HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: ${video.size}\r\n\r\n".toByteArray())
        // A la velocidad de un directo: 60 segundos de vídeo
        val step = 188 * 330
        out.write(video, 0, step)
        val buf = ByteArray(4000)
        val answer = String(buf, 0, sock.getInputStream().read(buf))
        thread(isDaemon = true) {
            runCatching {
                for (i in step until video.size step step) {
                    out.write(video, i, minOf(step, video.size - i)); Thread.sleep(800)
                }
            }
        }
        assertTrue(answer, answer.contains("\"content_id\""))
        // La ficha del canal, que en un canal público llegaría de la red
        val con = URL("http://$HOST:7801/broadcast/prueba").openConnection().apply { setRequestProperty("Host", "127.0.0.1:7801") }
        val card = File(ctx.noBackupFilesDir, "prueba.acelive").apply { writeBytes(con.getInputStream().use { it.readBytes() }) }
        AceStream.testEnv = mapOf(
            "OUTPACE_PRIVATE_PEERS" to "$HOST:8621",
            "OUTPACE_PRIVATE_DESCRIPTORS" to "{\"prueba\":\"${card.path}\"}"
        )
        AceStream.testId = "local:prueba"

        var state = "sin reproductor"
        var ok = false
        val intent = Intent(ctx, PlayerActivity::class.java).putExtra("url", "acestream://0123456789abcdef0123456789abcdef01234567").putExtra("name", "Prueba")
        ActivityScenario.launch<PlayerActivity>(intent).use { s ->
            val end = System.currentTimeMillis() + 60_000
            while (!ok && System.currentTimeMillis() < end) {
                Thread.sleep(300)
                s.onActivity { a ->
                    val p = a.player ?: return@onActivity
                    val image = p.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                    val sound = p.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                    state = "imágenes $image, trozos de audio $sound, directo ${p.isCurrentMediaItemLive}, error ${p.playerError}"
                    ok = image > 50 && sound > 50 && p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                }
            }
        }
        println("canal: $state")
        assertTrue(state + "\n" + AceStream.lastLog, ok)

        val end = System.currentTimeMillis() + 20_000
        while (AceStream.running && System.currentTimeMillis() < end) Thread.sleep(500)
        assertFalse("el motor sigue en marcha", AceStream.running)
        val ps = Runtime.getRuntime().exec("ps -A -o ARGS").inputStream.bufferedReader().readText()
        assertFalse(ps, ps.contains("liboutpace"))
    }

    @Test fun unCanalQueNoExisteLoDice() {
        val done = CountDownLatch(1)
        var url: String? = null
        var error: String? = null
        inst.runOnMainSync {
            AceStream.acquire()
            AceStream.open(ctx, "acestream://0123456789abcdef0123456789abcdef01234567", {}) { u, e -> url = u; error = e; done.countDown() }
        }
        assertTrue("sin respuesta", done.await(110, TimeUnit.SECONDS))
        inst.runOnMainSync { AceStream.release() }
        println("no existe: $url, $error")
        assertTrue("$url $error", url == null && !error.isNullOrBlank())
    }
}
