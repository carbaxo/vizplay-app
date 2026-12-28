package com.carbaxo.torrentbox

import android.content.Intent
import android.net.Uri
import androidx.media3.common.C
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Abre vídeos cortos con cada tipo de audio en el reproductor de verdad y comprueba que
 * avanza y que el audio se descomprime. Hace falta un aparato o un emulador:
 *
 *     ./gradlew connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class AudioTest {

    @Test fun dts() = suena("dts.mkv")
    @Test fun trueHd() = suena("truehd.mkv")
    @Test fun ac3() = suena("ac3.mkv")
    @Test fun eac3() = suena("eac3.mkv")
    @Test fun aviXvid() = suena("xvid.avi")

    private fun suena(asset: String) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val f = File(ctx.cacheDir, asset)
        inst.context.assets.open(asset).use { i -> f.outputStream().use { i.copyTo(it) } }
        val intent = Intent(ctx, PlayerActivity::class.java).putExtra("url", Uri.fromFile(f).toString()).putExtra("name", asset)
        ActivityScenario.launch<PlayerActivity>(intent).use { s ->
            var state = "sin reproductor"
            var ok = false
            val end = System.currentTimeMillis() + 30_000
            while (!ok && System.currentTimeMillis() < end) {
                Thread.sleep(200)
                s.onActivity { a ->
                    val p = a.player ?: return@onActivity
                    val video = p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
                    val sound = p.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                    state = "posición ${p.currentPosition}, imagen $video, trozos de audio $sound, ${p.audioFormat?.sampleMimeType}, error ${p.playerError}"
                    ok = p.currentPosition > 2000 && video && sound > 10
                }
            }
            println("$asset: $state")
            assertTrue("$asset: $state", ok)
        }
    }
}
