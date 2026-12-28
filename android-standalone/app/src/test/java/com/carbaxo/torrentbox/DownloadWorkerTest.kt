package com.carbaxo.torrentbox

import android.content.Context
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.net.URI
import kotlin.concurrent.thread

/** Descarga de verdad contra un servidor local, con los casos que la dejaban rota. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DownloadWorkerTest {
    private val video = ByteArray(3_000_000) { (it * 31 + it / 977).toByte() }

    /** Como el de Real-Debrid: si se pide más allá del final contesta con la longitud en negativo. */
    private fun server(): Int {
        val s = ServerSocket(0)
        thread(isDaemon = true) {
            while (true) s.accept().use { c ->
                val r = c.getInputStream().bufferedReader()
                var range: String? = null
                while (true) { val l = r.readLine() ?: break; if (l.isEmpty()) break; if (l.startsWith("Range:", true)) range = l.substringAfter("bytes=") }
                val at = range?.substringBefore("-")?.toInt() ?: 0
                val end = range?.substringAfter("-")?.toIntOrNull() ?: (video.size - 1)
                val out = c.getOutputStream()
                out.write("HTTP/1.1 ${if (range == null) 200 else 206} OK\r\nContent-Length: ${end + 1 - at}\r\nConnection: close\r\n\r\n".toByteArray())
                if (at <= end) out.write(video, at, end + 1 - at)
                out.flush()
            }
        }
        return s.localPort
    }

    @Test fun `continua, y arregla las que tenian de mas`() {
        val ctx = RuntimeEnvironment.getApplication()
        val url = URI("http://127.0.0.1:${server()}/v.mkv")
        val cases = mapOf(
            "nueva" to ByteArray(0), "a-medias" to video.copyOf(1_000_000),
            "el-doble" to video + video, "otra-cosa" to ByteArray(5_000_000) { 7 }
        )
        val dir = File(ctx.cacheDir, "dl").apply { mkdirs() }
        cases.forEach { (n, b) -> File(dir, n).writeBytes(b) }
        ctx.getSharedPreferences("torrentbox_dl", Context.MODE_PRIVATE).edit().putString(
            "jobs", cases.keys.joinToString(",", "[", "]") {
                """{"id":"$it","name":"$it.mkv","file":"${File(dir, it).path}","url":"$url","state":"paused"}"""
            }
        ).commit()
        Downloads.init(ctx)
        cases.keys.forEach { n ->
            runBlocking { TestListenableWorkerBuilder<DownloadWorker>(ctx).setInputData(workDataOf("id" to n)).build().doWork() }
            assertEquals(n, "done ", Downloads.get(n)!!.let { it.state + " " + it.error })
            assertEquals(n, video.size.toLong(), Downloads.get(n)!!.total)
            assertArrayEquals(n, video, File(dir, n).readBytes())
        }
    }
}
