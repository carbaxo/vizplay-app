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
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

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

/** Título con el que se abrió la última ficha: al cerrarla, el foco vuelve a él. */
object TvVuelta { var key = "" }

/**
 * Se asegura de que al entrar en una pantalla ALGO tenga el foco del mando. Pedirlo una
 * vez no basta: si se pide mientras la ficha se está cerrando se pierde con ella, y sin
 * foco el mando no hace nada. Se insiste hasta que la animación ha terminado; primero lo
 * que se quería enfocar ([wanted]) y, si no está en pantalla, lo primero que haya.
 *
 * Con [ready] a falso espera: mientras carga, lo primero que hay no es lo que se busca.
 * Devuelve el modificador que hay que poner en el contenedor.
 */
@Composable
fun tvEnterFocus(key: Any?, wanted: FocusRequester?, ready: Boolean = true): Modifier {
    if (!Tv.isTv) return Modifier
    val view = LocalView.current
    val all = remember { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(key, ready) {
        if (!ready) return@LaunchedEffect
        var steady = 0
        for (i in 0 until 14) {
            delay(100)
            if (inside) { if (++steady >= 5) break else continue }
            steady = 0
            if (!view.hasFocus()) view.requestFocus()
            if (wanted != null) runCatching { wanted.requestFocus() }
            if (!inside && (wanted == null || i >= 4)) runCatching { all.requestFocus() }
        }
    }
    return Modifier.onFocusChanged { inside = it.hasFocus }.focusRequester(all).focusGroup()
}

/**
 * En qué carátula de una fila estaba el mando al salir de ella, para volver a la misma.
 * Hace lo de `focusRestorer`, que sujeta la fila en la lista y cerraba la app al cambiar
 * de Películas a Series y bajar.
 */
class RowFocus {
    private val cards = HashMap<Any, FocusRequester>()
    var last: Any? = null
    fun card(key: Any) = cards.getOrPut(key) { FocusRequester() }
}

/** [row] solo manda si su carátula sigue a la vista en [state]; si no, entra por la más cercana. */
@OptIn(ExperimentalComposeUiApi::class)
fun Modifier.tvRowFocus(row: RowFocus, state: LazyListState): Modifier = this
    .focusProperties {
        enter = {
            val k = row.last
            if (k != null && state.layoutInfo.visibleItemsInfo.any { it.key == k }) row.card(k) else FocusRequester.Default
        }
    }
    .focusGroup()
