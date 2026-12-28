package com.carbaxo.torrentbox

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

/**
 * Todo lo que hace que la app se pueda manejar con el MANDO de una tele.
 *
 * El problema en una Smart TV no es el diseño, es que **no se ve dónde estás**:
 * sin ratón ni dedo, lo único que te sitúa es el foco, y Material3 lo señala de
 * una forma pensada para el móvil (casi invisible a tres metros). Aquí se
 * resuelve con un anillo blanco grueso + un pequeño zoom, al estilo de Stremio
 * para TV, y con una barra de secciones a la izquierda en vez de abajo.
 */
object Tv {

    /** Se ejecuta en una tele (Android TV, Google TV, Fire TV…). */
    var isTv: Boolean = false
        private set

    fun init(ctx: Context) {
        val pm = ctx.packageManager
        val leanback = pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature("android.hardware.type.television")
        val uiMode = runCatching {
            (ctx.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType ==
                Configuration.UI_MODE_TYPE_TELEVISION
        }.getOrDefault(false)
        isTv = leanback || uiMode
    }

    // El anillo de foco: blanco puro, que es lo que mejor se ve en cualquier
    // tele y con cualquier carátula debajo.
    val Ring = Color.White
    val RingSoft = Color(0x33FFFFFF)

    /** Margen de seguridad: las teles recortan los bordes de la imagen. */
    val overscan = 14.dp

    /**
     * Separación entre cosas en la tele. Más apretada que en el móvil a
     * propósito: en una pantalla de 50" el aire de sobra no se lee como
     * elegante, se lee como que cabe la mitad de lo que debería.
     */
    val gap = 7.dp

    /** Ancho de la carátula en la ficha (columna izquierda). */
    val posterWidth = 170.dp
}

/**
 * Anillo de foco SIN hacer nada más. Para lo que ya es enfocable de por sí
 * (Button, FilterChip, TextButton…): solo le añade la señal visual.
 */
@Composable
fun Modifier.tvFocusRing(
    shape: Shape = RoundedCornerShape(10.dp),
    scale: Float = 1.06f,
    focusRequester: FocusRequester? = null
): Modifier {
    var focused by remember { mutableStateOf(false) }
    var m: Modifier = this
    if (focusRequester != null) m = m.focusRequester(focusRequester)
    return m.onFocusChanged { focused = it.isFocused }.tvRing(focused, shape, scale)
}

/** Solo el dibujo del anillo y el zoom, cuando el foco lo tiene otro (la tarjeta entera). */
@Composable
fun Modifier.tvRing(focused: Boolean, shape: Shape, scale: Float): Modifier {
    val s by animateFloatAsState(if (focused) scale else 1f, tween(120), label = "tvRing")
    return this
        .graphicsLayer { scaleX = s; scaleY = s }
        .border(BorderStroke(if (focused) 3.dp else 0.dp, if (focused) Tv.Ring else Color.Transparent), shape)
}

/**
 * Una carátula con su texto debajo: se enfoca y se pulsa entera, pero el anillo lo
 * dibuja ella solo alrededor de la imagen ([tvRing]). Rodeándolo todo tapaba el título.
 * En la tele va sin el velo gris de Material, que oscurecía la carátula enfocada.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.tvCard(focusRequester: FocusRequester?, onLongClick: () -> Unit, onClick: () -> Unit): Modifier {
    val m = if (focusRequester != null) this.focusRequester(focusRequester) else this
    return if (!Tv.isTv) m.combinedClickable(onClick = onClick, onLongClick = onLongClick)
    else m.combinedClickable(
        interactionSource = remember { MutableInteractionSource() }, indication = null,
        onClick = onClick, onLongClick = onLongClick
    )
}

/**
 * Hasta dónde se mueve una lista para enseñar lo que tiene el foco.
 *
 * El de serie en las teles lleva lo enfocado a un punto EXACTO de la pantalla, y con el
 * zoom del foco y los píxeles redondeados no llega nunca: la lista se quedaba corrigiendo
 * décimas sin parar y el mando iba a tirones. Este se conforma con quedarse a dos píxeles.
 */
@OptIn(ExperimentalFoundationApi::class)
object TvScroll : BringIntoViewSpec {
    val traza = java.util.concurrent.ConcurrentLinkedDeque<String>()   // TEMPORAL
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val hueco = containerSize - size
        val punto = (containerSize * 0.3f).coerceAtMost(hueco.coerceAtLeast(0f))
        val d = offset - punto
        traza.addLast("${System.nanoTime() / 1_000_000 % 1_000_000} off=$offset size=$size cont=$containerSize d=$d"); if (traza.size > 60) traza.pollFirst()
        return if (kotlin.math.abs(d) < 2f) 0f else d
    }
}

/**
 * Hace enfocable y pulsable un elemento que no lo era (una tarjeta, una
 * carátula, una fila), con su anillo de foco. Sustituye a `Modifier.clickable`.
 *
 * En el móvil se comporta exactamente igual que antes: como nunca hay foco, el
 * anillo no llega a dibujarse.
 */
@Composable
fun Modifier.tvClickable(
    shape: Shape = RoundedCornerShape(10.dp),
    scale: Float = 1.06f,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit
): Modifier = this
    .tvFocusRing(shape, scale, focusRequester)
    .clickable(onClick = onClick)

/**
 * Como [tvClickable] pero con PULSACIÓN LARGA.
 *
 * Con el mando de la tele funciona igual que con el dedo: mantener pulsado el
 * botón central cuenta como pulsación larga, así que no hace falta una pantalla
 * aparte para las acciones secundarias.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.tvClickableLong(
    shape: Shape = RoundedCornerShape(10.dp),
    scale: Float = 1.06f,
    focusRequester: FocusRequester? = null,
    onLongClick: () -> Unit,
    onClick: () -> Unit
): Modifier = this
    .tvFocusRing(shape, scale, focusRequester)
    .combinedClickable(onClick = onClick, onLongClick = onLongClick)

/**
 * Igual que [tvFocusRing] pero además tiñe el fondo al enfocar. Para las filas
 * de una lista, donde el anillo solo se pierde entre el resto de líneas.
 */
@Composable
fun Modifier.tvRow(
    shape: Shape = RoundedCornerShape(10.dp),
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit
): Modifier {
    var focused by remember { mutableStateOf(false) }
    var m: Modifier = this
    if (focusRequester != null) m = m.focusRequester(focusRequester)
    return m
        .onFocusChanged { focused = it.isFocused }
        .clip(shape)
        .background(if (focused) Tv.RingSoft else Color.Transparent)
        .border(BorderStroke(if (focused) 3.dp else 0.dp, if (focused) Tv.Ring else Color.Transparent), shape)
        .clickable(onClick = onClick)
}

/** Enfocable sin pulsar (contenedores que solo deben poder recibir el foco). */
@Composable
fun Modifier.tvFocusable(): Modifier = this.focusable()

/** Pide el foco al entrar en la pantalla; en el móvil no hace nada. */
@Composable
fun rememberTvFocus(): FocusRequester = remember { FocusRequester() }
