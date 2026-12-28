package com.carbaxo.torrentbox

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Entrar en un aparato nuevo (la tablet, una tele) escaneando un QR con el móvil en el que
 * ya se ha entrado. Así no hay que escribir la contraseña con el mando.
 *
 * El aparato nuevo enseña en el QR su dirección en la wifi y una clave de un solo uso; el
 * móvil le manda la sesión cifrada con ella, directamente, sin pasar por ningún servidor.
 * La clave solo está en la pantalla: quien no vea el QR no puede leer ni mandar nada.
 *
 * Los dos tienen que estar en la misma wifi (vale la que comparte el móvil).
 */
object QrLogin {

    const val SCHEME = "vizplay"
    private const val MAX = 16 * 1024

    /** Lo que dice el QR: a quién mandarle la sesión y con qué clave. */
    data class Target(val host: String, val port: Int, val key: ByteArray, val name: String)

    /** Un QR de otro aparato leído con la cámara: falta confirmarlo. */
    var pending by mutableStateOf<Target?>(null)

    fun offer(text: String?): Boolean {
        val t = parse(text) ?: return false
        pending = t
        return true
    }

    fun text(t: Target): String = Uri.Builder().scheme(SCHEME).authority("entrar")
        .appendQueryParameter("h", t.host).appendQueryParameter("p", t.port.toString())
        .appendQueryParameter("k", Base64.encodeToString(t.key, FLAGS)).appendQueryParameter("n", t.name)
        .build().toString()

    /**
     * null si no es un QR nuestro. Solo valen direcciones de la red de casa: un QR
     * preparado por otra persona no puede llevarse la sesión fuera.
     */
    fun parse(text: String?): Target? = runCatching {
        val u = Uri.parse(text!!.trim())
        require(u.scheme == SCHEME && u.host == "entrar")
        val host = u.getQueryParameter("h")!!
        require(Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(host))
        require(InetAddress.getByName(host).let { it.isSiteLocalAddress || it.isLoopbackAddress })
        val key = Base64.decode(u.getQueryParameter("k")!!, FLAGS)
        require(key.size == 32)
        Target(host, u.getQueryParameter("p")!!.toInt(), key, u.getQueryParameter("n").orEmpty().take(40).ifBlank { "otro aparato" })
    }.getOrNull()

    private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

    fun bitmap(text: String, size: Int = 512): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 2))
        val px = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }

    fun deviceName(ctx: Context): String =
        runCatching { Settings.Global.getString(ctx.contentResolver, "device_name") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()

    // ------------------------------------------------------------------
    // Cifrado: AES-256-GCM. Lo de ida y lo de vuelta van marcados distinto, para que nadie
    // pueda devolver como respuesta lo mismo que ha oído.
    // ------------------------------------------------------------------

    private fun crypt(mode: Int, key: ByteArray, iv: ByteArray, tag: String, data: ByteArray): ByteArray =
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(tag.toByteArray())
            doFinal(data)
        }

    private fun DataOutputStream.send(key: ByteArray, tag: String, o: JSONObject) {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val b = iv + crypt(Cipher.ENCRYPT_MODE, key, iv, tag, o.toString().toByteArray())
        writeInt(b.size); write(b); flush()
    }

    private fun DataInputStream.receive(key: ByteArray, tag: String): JSONObject {
        val n = readInt()
        require(n in 13..MAX)
        val b = ByteArray(n).also { readFully(it) }
        return JSONObject(String(crypt(Cipher.DECRYPT_MODE, key, b.copyOf(12), tag, b.copyOfRange(12, n))))
    }

    // ------------------------------------------------------------------
    // El aparato nuevo
    // ------------------------------------------------------------------

    /**
     * Espera a que el móvil mande la sesión. [signIn] entra con ella y contesta por su
     * función: null si ha ido bien, o el motivo. Se cierra al entrar o con [close].
     */
    class Host(host: String, name: String, private val signIn: (JSONObject, (String?) -> Unit) -> Unit) {
        private val server = ServerSocket(0)
        val target = Target(host, server.localPort, ByteArray(32).also { SecureRandom().nextBytes(it) }, name)

        init {
            kotlin.concurrent.thread(isDaemon = true, name = "qr") {
                while (!server.isClosed) runCatching { server.accept().use { serve(it) } }
            }
        }

        private fun serve(s: Socket) {
            s.soTimeout = 15_000
            // Lo que no venga cifrado con la clave del QR falla aquí y no hace nada
            val m = DataInputStream(s.getInputStream()).receive(target.key, "ida")
            val lock = java.util.concurrent.CountDownLatch(1)
            var err: String? = "No ha contestado a tiempo."
            signIn(m) { err = it; lock.countDown() }
            lock.await(30, java.util.concurrent.TimeUnit.SECONDS)
            DataOutputStream(s.getOutputStream()).send(target.key, "vuelta", JSONObject().put("error", err ?: ""))
            if (err == null) close()
        }

        fun close() { runCatching { server.close() } }
    }

    // ------------------------------------------------------------------
    // El móvil
    // ------------------------------------------------------------------

    private val io = Executors.newSingleThreadExecutor()

    /** Manda la sesión. [onDone] recibe null si el otro ha entrado, o el motivo. */
    fun send(ctx: Context, t: Target, session: JSONObject, onDone: (String?) -> Unit) {
        io.submit { onDone(exchange(ctx, t, session)) }
    }

    internal fun exchange(ctx: Context, t: Target, session: JSONObject): String? {
        val s = connect(ctx, t) ?: return "No llego a «${t.name}». Comprueba que los dos están en la misma wifi y que el código sigue en pantalla."
        return runCatching {
            s.use {
                it.soTimeout = 40_000
                DataOutputStream(it.getOutputStream()).send(t.key, "ida", session)
                DataInputStream(it.getInputStream()).receive(t.key, "vuelta").optString("error").ifBlank { null }
            }
        }.getOrElse { "Se ha cortado la conexión con «${t.name}». Prueba otra vez." }
    }

    /** Primero por la wifi, aunque haya una VPN puesta; si no, por donde salga. */
    @Suppress("DEPRECATION")
    private fun connect(ctx: Context, t: Target): Socket? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifi = runCatching {
            cm.allNetworks.firstOrNull { n ->
                cm.getNetworkCapabilities(n)?.let {
                    it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !it.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                } == true
            }
        }.getOrNull()
        for (make in listOfNotNull<() -> Socket>(wifi?.let { n -> { n.socketFactory.createSocket() } }, { Socket() }))
            runCatching { return make().apply { connect(InetSocketAddress(t.host, t.port), 5000) } }
        return null
    }
}
