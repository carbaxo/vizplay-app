package com.carbaxo.torrentbox

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

private val main = android.os.Handler(android.os.Looper.getMainLooper())
private fun onMain(b: () -> Unit) { main.post(b) }

/** En el aparato nuevo: «Entrar con un QR». */
@Composable
fun QrLoginButton() {
    var open by remember { mutableStateOf(false) }
    Button(onClick = { open = true }, shape = NfShape, modifier = Modifier.tvFocusRing(NfShape)) {
        Icon(Icons.Filled.QrCode2, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("Entrar con un QR")
    }
    if (open) QrLoginDialog { open = false }
}

@Composable
internal fun QrLoginDialog(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var status by remember { mutableStateOf("") }
    val host = remember {
        CastProxy.localIp()?.let { ip ->
            runCatching {
                QrLogin.Host(ip, QrLogin.deviceName(ctx)) { m, done ->
                    onMain { status = "Entrando…" }
                    Sync.signInWith(m) { err -> onMain { status = err.orEmpty() }; done(err) }
                }
            }.getOrNull()
        }
    }
    DisposableEffect(Unit) { onDispose { host?.close() } }
    LaunchedEffect(Sync.email) { if (Sync.email != null) onClose() }
    val qr = remember { host?.let { QrLogin.bitmap(QrLogin.text(it.target)).asImageBitmap() } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Entrar con un QR") },
        text = {
            if (qr == null) Text("Conecta este aparato a la wifi y vuelve a probar.")
            else Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Image(qr, "Código QR para entrar", Modifier.size(if (Tv.isTv) 210.dp else 240.dp).clip(NfShape), filterQuality = FilterQuality.None)
                Text(
                    "En tu móvil abre VizPlay → Ajustes → «Conectar otro aparato» y apunta aquí. Los dos en la misma wifi.",
                    style = MaterialTheme.typography.bodySmall, color = Muted, textAlign = TextAlign.Center
                )
                if (status.isNotBlank()) Text(status, color = WarnAmber, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            }
        },
        confirmButton = { TextButton(onClick = onClose, modifier = Modifier.tvFocusRing()) { Text("Cerrar") } }
    )
}

/** En el móvil con la sesión puesta: «Conectar otro aparato». En una tele no hay cámara. */
@Composable
fun QrScanButton() {
    if (Tv.isTv) return
    val ctx = LocalContext.current
    var msg by remember { mutableStateOf("") }
    OutlinedButton(
        onClick = {
            msg = ""
            val opt = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).enableAutoZoom().build()
            runCatching {
                GmsBarcodeScanning.getClient(ctx, opt).startScan()
                    .addOnSuccessListener { if (!QrLogin.offer(it.rawValue)) msg = "Ese QR no es de VizPlay. En el otro aparato: Ajustes → «Entrar con un QR»." }
                    .addOnFailureListener { msg = "No se ha podido abrir el lector. Prueba a escanear el QR con la cámara del móvil." }
            }.onFailure { msg = "No se ha podido abrir el lector. Prueba a escanear el QR con la cámara del móvil." }
        },
        shape = NfShape
    ) { Icon(Icons.Filled.QrCodeScanner, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("Conectar otro aparato") }
    Text(
        "Escanea el QR que sale en la tablet o en la tele y entrará con tu cuenta.",
        color = Muted, style = MaterialTheme.typography.labelSmall
    )
    if (msg.isNotBlank()) Text(msg, color = WarnAmber, style = MaterialTheme.typography.labelSmall)
}

/** Confirmar antes de dar la sesión: el QR puede venir también de la cámara del móvil. */
@Composable
fun QrConfirm() {
    val t = QrLogin.pending ?: return
    val ctx = LocalContext.current
    var busy by remember(t) { mutableStateOf(false) }
    var ok by remember(t) { mutableStateOf(false) }
    var msg by remember(t) { mutableStateOf("") }
    var pass by remember(t) { mutableStateOf("") }
    val close = { QrLogin.pending = null }
    val mail = Sync.email
    val needsPass = mail != null && !Sync.withGoogle

    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (ok) "Listo" else "¿Entrar en «${t.name}»?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    when {
                        ok -> "«${t.name}» ya ha entrado con tu cuenta."
                        mail == null -> "Primero entra con tu cuenta en este móvil, en Ajustes, y vuelve a escanear el código."
                        else -> "Entrará con $mail, con tus perfiles y tu Real-Debrid. Hazlo solo si el aparato es tuyo o de alguien de confianza."
                    }
                )
                if (needsPass && !ok) OutlinedTextField(
                    value = pass, onValueChange = { pass = it }, singleLine = true,
                    label = { Text("Tu contraseña de VizPlay") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth()
                )
                if (msg.isNotBlank()) Text(msg, color = WarnAmber, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            if (ok || mail == null) TextButton(onClick = close) { Text("Cerrar") }
            else Button(
                enabled = !busy && (!needsPass || pass.length >= Sync.MIN_PASS), shape = NfShape,
                onClick = {
                    busy = true; msg = "Conectando…"
                    Sync.session(pass) { s, err ->
                        if (s == null) onMain { busy = false; msg = err ?: "No se ha podido." }
                        else QrLogin.send(ctx.applicationContext, t, s) { e -> onMain { busy = false; ok = e == null; msg = e.orEmpty() } }
                    }
                }
            ) { Text("Entrar") }
        },
        dismissButton = { if (!ok && mail != null) TextButton(onClick = close) { Text("Cancelar") } }
    )
}
