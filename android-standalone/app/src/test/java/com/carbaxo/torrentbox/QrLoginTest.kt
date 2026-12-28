package com.carbaxo.torrentbox

import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Los dos lados de verdad, hablando por la red de este equipo; solo falta la cámara. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class QrLoginTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test fun `el movil lee el QR y el otro recibe la sesion`() {
        var got: JSONObject? = null
        val h = QrLogin.Host("127.0.0.1", "Tablet de Ana & Co") { m, done -> got = m; done(null) }
        // Del dibujo al texto, como haría la cámara
        val b = QrLogin.bitmap(QrLogin.text(h.target))
        val px = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
        val read = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(b.width, b.height, px)))).text
        val t = QrLogin.parse(read)!!
        assertEquals("Tablet de Ana & Co", t.name)
        assertArrayEquals(h.target.key, t.key)
        assertNull(QrLogin.exchange(ctx, t, JSONObject().put("google", "abc")))
        assertEquals("abc", got!!.getString("google"))
        // Es de un solo uso
        assertNotNull(QrLogin.exchange(ctx, t, JSONObject().put("google", "abc")))
    }

    @Test fun `si no puede entrar se dice por que y se puede repetir`() {
        var err: String? = "Contraseña incorrecta."
        val h = QrLogin.Host("127.0.0.1", "Tele") { _, done -> done(err) }
        assertEquals("Contraseña incorrecta.", QrLogin.exchange(ctx, h.target, JSONObject()))
        err = null
        assertNull(QrLogin.exchange(ctx, h.target, JSONObject()))
    }

    @Test fun `sin la clave del QR no se entra`() {
        var used = false
        val h = QrLogin.Host("127.0.0.1", "Tele") { _, done -> used = true; done(null) }
        assertNotNull(QrLogin.exchange(ctx, h.target.copy(key = ByteArray(32)), JSONObject()))
        assertTrue(!used)
        h.close()
    }

    @Test fun `solo valen los QR de VizPlay y de la red de casa`() {
        val key = ByteArray(32) { 1 }
        assertNotNull(QrLogin.parse(QrLogin.text(QrLogin.Target("192.168.1.20", 4000, key, "x"))))
        assertNull(QrLogin.parse(QrLogin.text(QrLogin.Target("8.8.8.8", 4000, key, "x"))))
        assertNull(QrLogin.parse(QrLogin.text(QrLogin.Target("192.168.1.20", 4000, ByteArray(5), "x"))))
        assertNull(QrLogin.parse("https://example.com"))
        assertNull(QrLogin.parse(null))
    }
}
