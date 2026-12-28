package com.carbaxo.torrentbox

import android.content.Context
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.NotificationOptions

/**
 * Opciones del SDK de Cast.
 *
 * IMPORTANTE: usa el **Default Media Receiver** (CC1AD845), que es el receptor
 * más permisivo con archivos "sueltos" (MP4/WebM/HLS servidos por HTTP). El que
 * traía media3 por defecto (`DefaultCastOptionsProvider`) apunta al receptor
 * *con DRM* (A12D4273), que rechaza contenidos cuyo tipo no reconoce: la TV
 * conectaba pero no llegaba a reproducir ni vídeo ni audio.
 */
class CastOptionsProvider : OptionsProvider {

    /** ID del Default Media Receiver de Google (CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID). */
    private val defaultReceiver = "CC1AD845"

    override fun getCastOptions(context: Context): CastOptions {
        // Aviso con los mandos en la pantalla de bloqueo, como HBO. Además es lo que
        // mantiene viva la app mientras se emite: sin él, Android la congela al rato
        // de apagar la pantalla y se deja de apuntar por dónde ibas.
        val notif = NotificationOptions.Builder()
            .setTargetActivityClassName(MainActivity::class.java.name)
            .build()
        return CastOptions.Builder()
            .setReceiverApplicationId(defaultReceiver)
            // Al desconectar se deja de emitir (si no, la TV se queda colgada)
            .setStopReceiverApplicationWhenEndingSession(true)
            // Recupera la sesión si la app vuelve al frente
            .setResumeSavedSession(true)
            .setEnableReconnectionService(true)
            .setCastMediaOptions(CastMediaOptions.Builder().setNotificationOptions(notif).build())
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): MutableList<SessionProvider>? = null
}
