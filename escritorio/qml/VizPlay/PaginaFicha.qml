import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

// La ficha de un título (DetailScreen), con la disposición de la TELE: la
// carátula ENTERA a la izquierda con sus acciones debajo, y a la derecha la ficha
// y los enlaces, que así se ven de entrada. Detrás, el fondo del título
// difuminado.
//
// Lo primero es el botón grande de «Ver» (o «Seguir viendo T1 E3»), que elige el
// enlace solo. Para quien quiera escoger, los enlaces de una película salen debajo y
// los de un capítulo con su botón «Enlaces».
Item {
    id: ficha
    objectName: "ficha"
    property var titulo: ({})
    signal volver()

    property var detalle: null
    property string imdb: ""
    property bool imdbListo: false
    property string trailer: ""
    property string estado: "Cargando…"
    property var episodios: []
    property int temporada: -1
    property int abierto: -1           // episodio desplegado (-1 ninguno)
    property var fuentes: []
    property bool buscando: false
    property string etiqueta: ""
    property int ctxT: -1
    property int ctxE: -1
    property string nombreEp: ""
    property int carga: 0
    property int busqueda: 0           // para descartar respuestas de búsquedas viejas

    readonly property bool serie: !!titulo && titulo.type === "series"
    readonly property var d: detalle || titulo

    // Se recarga TODO si cambia el título con la ficha abierta
    onTituloChanged: cargar()
    Component.onCompleted: cargar()
    function cargar() {
        if (!titulo || !titulo.tmdbId) return
        busqueda++
        cancelarVer()
        errorVer = ""
        const n = ++carga
        detalle = null; imdb = ""; imdbListo = false; trailer = ""; estado = "Cargando…"
        episodios = []; temporada = -1; abierto = -1; fuentes = []; buscando = false; etiqueta = ""
        App.llamar("detail", { type: titulo.type, tmdbId: titulo.tmdbId }, function (m) {
            if (n !== ficha.carga) return
            if (!m.ok) { ficha.estado = m.error; return }
            ficha.detalle = m.data.detail
            ficha.imdb = m.data.imdb || ""
            ficha.imdbListo = true
            ficha.trailer = m.data.trailer || ""
            ficha.estado = ""
            if (ficha.serie && m.data.detail.seasons.length > 0) {
                // Se abre en la temporada que se estaba viendo, si la hay
                let t = m.data.detail.seasons[0].season
                for (const p of (App.st.progress || []))
                    if (p.tmdbId === ficha.titulo.tmdbId && p.season) { t = p.season; break }
                ficha.temporada = t
            } else if (!ficha.serie) ficha.buscar(ficha.d.title, null, null)
            if (App.rd) App.llamar("velocidad", { siHaceFalta: true }, m => {})
            if (ficha.titulo.verYa) ficha.ver(ficha.toca.s, ficha.toca.e, "")
        })
    }
    onTemporadaChanged: {
        abierto = -1
        episodios = []
        if (temporada < 0) return
        const t = temporada
        App.llamar("episodes", { tmdbId: titulo.tmdbId, season: t }, m => { if (t === ficha.temporada) ficha.episodios = m.ok ? m.data : [] })
    }

    function buscar(etq, s, e) {
        busqueda++
        const n = busqueda
        buscando = true
        fuentes = []
        etiqueta = etq
        ctxT = s === null ? -1 : s
        ctxE = e === null ? -1 : e
        App.llamar("fuentes", { title: d.title || titulo.title, type: titulo.type, imdb: imdb || null,
                                season: s, episode: e }, function (m) {
            if (n !== ficha.busqueda) return
            if (!m.ok) { buscando = false; ficha.estado = m.error; return }
            if (!m.fin) { ficha.fuentes = m.data.items; if (m.data.fin) ficha.buscando = false; return }
            ficha.buscando = false
            if (m.data && m.data.error) ficha.estado = m.data.error
            else if (ficha.fuentes.length === 0) ficha.estado = "Sin fuentes"
        })
    }

    // Contexto para el reproductor: marcar visto, reanudar y el siguiente episodio
    function ctxDe(s, e, nombre) {
        const serieEp = serie && s > 0
        return { tmdbId: titulo.tmdbId, type: titulo.type, season: serieEp ? s : null, episode: serieEp ? e : null,
                 name: d.title || titulo.title, poster: d.poster || titulo.poster || null,
                 resume: App.reanudar(App.clave(titulo.tmdbId, titulo.type, s, e)),
                 subtitle: serieEp ? "T" + s + " · E" + e + (nombre ? " · " + nombre : "") : "" }
    }
    function ctx() { return ctxDe(ctxT, ctxE, nombreEp) }

    // Lo que toca ver al darle al botón grande: {s, e, texto, avance}
    readonly property var toca: {
        if (!titulo || !titulo.tmdbId) return { s: -1, e: -1, texto: "Ver", avance: 0 }
        const avance = p => App.aMedias(p) && p.duration > 0 ? p.position / p.duration : 0
        if (!serie) {
            const p = App.progresoDe("movie:" + titulo.tmdbId)
            return { s: -1, e: -1, avance: avance(p),
                     texto: App.aMedias(p) ? "Seguir viendo" : p && p.watched ? "Ver otra vez" : "Ver" }
        }
        const emitidos = detalle && detalle.aired ? detalle.aired : {}
        const temporadas = Object.keys(emitidos).map(Number).filter(n => emitidos[n] > 0).sort((a, b) => a - b)
        const ult = (App.st.progress || []).find(p => p.tmdbId === titulo.tmdbId && p.season && (p.watched || App.aMedias(p)))
        if (ult && App.aMedias(ult))
            return { s: ult.season, e: ult.episode, texto: "Seguir viendo T" + ult.season + " E" + ult.episode, avance: avance(ult) }
        let s = ult ? ult.season : (temporadas[0] || 1), e = ult ? ult.episode : 0
        for (;;) {
            if (e < (emitidos[s] || 0)) e++
            else {
                const sig = temporadas.find(n => n > s)
                if (!sig) break
                s = sig; e = 1
            }
            if (!App.vistoEpisodio(titulo.tmdbId, s, e)) return { s: s, e: e, texto: "Ver T" + s + " E" + e, avance: 0 }
        }
        const t0 = temporadas[0] || 1
        return { s: t0, e: 1, texto: ult ? "Ver desde el principio" : "Ver T" + t0 + " E1", avance: 0 }
    }

    // Darle a Ver y que se vea: busca y prueba los mejores enlaces por dentro
    property string viendo: ""         // lo que está haciendo ("" = nada)
    property string errorVer: ""
    property int intentoVer: 0
    property var ctxVer: ({})
    function ver(s, e, nombre) {
        errorVer = ""
        // Ya descargado: no se gasta internet
        const hay = App.descargaDe(titulo.tmdbId, s, e)
        if (hay && hay.state === "done") { App.reproducir(Object.assign({}, ctxDe(s, e, nombre), { url: backend.urlLocal(hay.file) })); return }
        viendo = "Buscando…"
        const n = ++intentoVer
        ctxVer = ctxDe(s, e, nombre)
        App.llamar("ver", { title: d.title || titulo.title, type: titulo.type, tmdbId: titulo.tmdbId, imdb: imdb || null,
                            season: ctxVer.season, episode: ctxVer.episode, minutos: minutosDe(s, e) }, function (m) {
            if (n !== ficha.intentoVer) return            // cancelado
            if (m.ok && !m.fin) { ficha.viendo = m.data.estado; return }
            ficha.viendo = ""
            const r = m.ok ? m.data : { error: m.error }
            if (r.url) App.reproducir(Object.assign({}, ficha.ctxVer, { url: r.url }))
            else if (r.pick) directo.preguntar(r.result, r.pick, false)
            else ficha.errorVer = r.error || "No se pudo preparar el vídeo."
        })
    }
    /** Lo que dura, para saber cuánta conexión pide cada enlace (0 = no se sabe). */
    function minutosDe(s, e) {
        if (!serie) return detalle && detalle.runtime || 0
        const ep = s === temporada ? episodios.find(x => x.episode === e) : null
        return ep && ep.runtime || 0
    }
    // Descargar, eligiendo el enlace solo. Si ya está en ello, a verlo
    property string bajando: ""        // lo que está haciendo ("" = nada)
    function descargar(s, e) {
        if (App.descargaDe(titulo.tmdbId, s, e)) { App.irA(App.pagDescargas); return }
        errorVer = ""
        bajando = "Buscando…"
        App.llamar("descargar", datosDescarga({ season: s > 0 ? s : null, episode: e > 0 ? e : null, minutos: minutosDe(s, e) }), function (m) {
            if (m.ok && !m.fin) { ficha.bajando = m.data.estado; return }
            ficha.bajando = ""
            const err = m.ok ? m.data.error : m.error
            if (err) ficha.errorVer = err
            else App.aviso("Descargando. Lo tienes en Descargas.")
        })
    }
    function datosDescarga(mas) {
        return Object.assign({ title: d.title || titulo.title, type: titulo.type, tmdbId: titulo.tmdbId, imdb: imdb || null,
                               poster: d.poster || titulo.poster || null }, mas)
    }
    readonly property var faltan: serie ? episodios.filter(x => !(x.airDate > new Date().toISOString().slice(0, 10)) && !App.descargaDe(titulo.tmdbId, temporada, x.episode)) : []
    readonly property var preparando: App.st.temporada && App.st.temporada.tmdbId === titulo.tmdbId && App.st.temporada.season === temporada ? App.st.temporada : null
    function descargarTemporada(eps) {
        App.llamar("temporada", datosDescarga({ season: temporada, episodes: eps.map(x => ({ episode: x.episode, runtime: x.runtime || 0 })) }), function (m) {
            const r = m.ok ? m.data : { error: m.error }
            if (r.error) App.aviso(r.error)
            else if (r.fallos.length > 0) App.aviso("Sin enlace para los capítulos: " + r.fallos.join(", "))
        })
    }
    Dialogo {
        id: dialogoTemporada
        readonly property var sinVer: ficha.faltan.filter(x => !App.vistoEpisodio(ficha.titulo.tmdbId, ficha.temporada, x.episode))
        titulo: "Descargar la temporada " + ficha.temporada
        Etiqueta { Layout.fillWidth: true; text: "Se elige el mejor enlace de cada capítulo. Quedan " + App.st.freeSpace + " libres."; secundario: true }
        pie: [
            Boton { text: "Todo lo que falta (" + ficha.faltan.length + ")"; icono: "descargar"; onClicked: { dialogoTemporada.close(); ficha.descargarTemporada(ficha.faltan) } },
            Boton {
                visible: dialogoTemporada.sinVer.length > 0 && dialogoTemporada.sinVer.length < ficha.faltan.length
                text: "Solo sin ver (" + dialogoTemporada.sinVer.length + ")"; tipo: "secundario"
                onClicked: { dialogoTemporada.close(); ficha.descargarTemporada(dialogoTemporada.sinVer) }
            },
            Boton { text: "Cancelar"; tipo: "texto"; onClicked: dialogoTemporada.close() }
        ]
    }

    function cancelarVer() { intentoVer++; viendo = "" }
    function marcar(s, e, visto) {
        const c = ctxDe(s, e, "")
        App.llamar("marcar", { tmdbId: c.tmdbId, type: c.type, season: c.season, episode: c.episode,
                               name: c.name, poster: c.poster, visto: visto })
    }
    function enlacesDe(ep) {
        if (abierto === ep.episode) { abierto = -1; return }
        abierto = ep.episode
        nombreEp = ep.name
        estado = ""
        buscar(d.title + " · T" + temporada + "E" + ep.episode + " · " + ep.name, temporada, ep.episode)
    }

    // ----------------------------------------------------------- fondo
    Imagen {
        anchors.top: parent.top
        anchors.right: parent.right
        width: parent.width * 0.72
        height: width * 9 / 16
        source: ficha.d.backdrop || ""
        radio: 0
        anchoFuente: 1280
        opacity: 0.35
        hueco: false
    }
    Rectangle {
        anchors.fill: parent
        gradient: Gradient {
            orientation: Gradient.Horizontal
            GradientStop { position: 0.25; color: Tema.bg }
            GradientStop { position: 1.0; color: "#00141414" }
        }
    }
    Rectangle {
        anchors.left: parent.left; anchors.right: parent.right
        y: parent.width * 0.72 * 9 / 16 * 0.55
        height: parent.width * 0.72 * 9 / 16 * 0.45 + 2
        gradient: Gradient {
            GradientStop { position: 0; color: "#00141414" }
            GradientStop { position: 1; color: Tema.bg }
        }
    }

    RowLayout {
        anchors.fill: parent
        anchors.margins: Tema.px(24)
        spacing: Tema.px(28)

        // ---------------------------------- carátula y acciones
        ColumnLayout {
            // Ancho FIJO: un texto con fillWidth reclama el ancho de su línea
            // entera sin cortar y, sin tope, la columna se comía la ventana.
            Layout.preferredWidth: Tema.px(230)
            Layout.minimumWidth: Tema.px(230)
            Layout.maximumWidth: Tema.px(230)
            Layout.fillHeight: true
            Layout.alignment: Qt.AlignTop
            spacing: Tema.px(12)
            Boton { id: volverBtn; text: "Volver"; icono: "atras"; tipo: "texto"; onClicked: ficha.volver(); focus: true }
            Imagen {
                Layout.fillWidth: true
                Layout.preferredHeight: Tema.px(230) * 1.5
                source: ficha.d.poster || ""
                alternativo: ficha.d.title || ""
                radio: Tema.px(10)
            }
            Boton {
                visible: ficha.trailer !== ""
                Layout.fillWidth: true
                text: "Tráiler"; icono: "play"; tipo: "secundario"
                onClicked: backend.abrirUrl("https://www.youtube.com/watch?v=" + ficha.trailer)
            }
            Boton {
                visible: App.conSesion && App.st.sync.active
                Layout.fillWidth: true
                tipo: "secundario"
                icono: App.esFav(ficha.titulo) ? "corazonLleno" : "corazon"
                text: App.esFav(ficha.titulo) ? "En Mi lista" : "Añadir a Mi lista"
                onClicked: App.llamar("favToggle", { title: {
                    tmdbId: ficha.titulo.tmdbId, title: ficha.d.title, originalTitle: ficha.d.originalTitle || ficha.d.title,
                    year: ficha.d.year || "", poster: ficha.d.poster || null, type: ficha.titulo.type,
                    rating: ficha.d.rating || 0 } }, m => { if (m.ok && m.data.error) App.aviso(m.data.error) })
            }
            Etiqueta {
                visible: !App.conSesion
                Layout.fillWidth: true
                Layout.preferredWidth: 1
                text: "Entra con tu cuenta (Ajustes) para usar Mi lista y seguir por donde ibas en el móvil."
                secundario: true; estilo: "labelSmall"
            }
            Item { Layout.fillHeight: true }
        }

        // ---------------------------------- ficha y enlaces
        Pagina {
            id: derecha
            Layout.fillWidth: true
            Layout.fillHeight: true
            margen: 0

            Etiqueta { text: ficha.d.title || ""; estilo: "headlineMedium"; Layout.fillWidth: true }
            Etiqueta {
                Layout.fillWidth: true
                secundario: true
                estilo: "bodySmall"
                text: [ficha.serie ? "Serie" : "Película", ficha.d.year || "",
                       ficha.d.rating > 0 ? "★ " + ficha.d.rating : "",
                       ficha.detalle && ficha.detalle.runtime ? ficha.detalle.runtime + " min" : "",
                       ficha.detalle ? ficha.detalle.genres.join(" · ") : ""].filter(x => x).join("  ·  ")
            }
            Etiqueta {
                visible: text !== ""
                Layout.fillWidth: true
                Layout.maximumWidth: Tema.px(820)
                text: ficha.detalle ? ficha.detalle.overview : ""
                estilo: "bodyMedium"
                lineHeight: 1.2
            }
            // ----------------------------- el botón grande
            Flow {
                visible: ficha.detalle !== null
                Layout.fillWidth: true
                Layout.topMargin: Tema.px(6)
                spacing: Tema.px(10)
                Boton {
                    id: botonVer
                    text: ficha.viendo !== "" ? ficha.viendo : ficha.toca.texto
                    icono: "play"
                    tipo: "acento"
                    cargando: ficha.viendo !== ""
                    enabled: App.rd && !cargando
                    topPadding: Tema.px(14); bottomPadding: Tema.px(14)
                    leftPadding: Tema.px(28)
                    onClicked: ficha.ver(ficha.toca.s, ficha.toca.e, "")
                    onVisibleChanged: if (visible) forceActiveFocus()
                    Barra {
                        visible: ficha.toca.avance > 0
                        anchors.left: parent.left; anchors.right: parent.right; anchors.bottom: parent.bottom
                        valor: ficha.toca.avance
                        radius: 0
                    }
                }
                Boton {
                    visible: ficha.viendo !== ""
                    text: "Cancelar"; tipo: "texto"
                    topPadding: Tema.px(14); bottomPadding: Tema.px(14)
                    onClicked: ficha.cancelarVer()
                }
                Boton {
                    readonly property var dl: ficha.titulo ? App.descargaDe(ficha.titulo.tmdbId, -1, -1) : null
                    visible: !ficha.serie
                    text: ficha.bajando !== "" ? ficha.bajando : App.textoDescarga(dl)
                    cargando: ficha.bajando !== ""
                    icono: dl && dl.state === "done" ? "ok" : "descargar"; tipo: "secundario"
                    enabled: App.rd && !cargando
                    topPadding: Tema.px(14); bottomPadding: Tema.px(14)
                    onClicked: ficha.descargar(-1, -1)
                    Barra {
                        visible: !!parent.dl && parent.dl.state !== "done"
                        anchors.left: parent.left; anchors.right: parent.right; anchors.bottom: parent.bottom
                        valor: parent.dl ? parent.dl.pct : 0
                    }
                }
                Boton {
                    readonly property bool visto: App.vistoTitulo(ficha.titulo)
                    visible: !ficha.serie
                    text: visto ? "Vista" : "Marcar como vista"
                    icono: visto ? "ok" : "ver"; tipo: "secundario"
                    topPadding: Tema.px(14); bottomPadding: Tema.px(14)
                    onClicked: ficha.marcar(-1, -1, !visto)
                }
            }
            Etiqueta {
                visible: text !== ""
                Layout.fillWidth: true
                text: !App.rd ? "Conecta Real-Debrid en Ajustes para poder ver." : ficha.errorVer
                color: Tema.warn; estilo: "bodySmall"
            }
            Etiqueta {
                readonly property var vel: App.st.velocidad || ({})
                visible: App.rd && ficha.detalle !== null && text !== ""
                text: vel.texto ? "Tu internet: " + vel.texto + "  ·  irá bien hasta " + vel.mejor : vel.midiendo ? "Midiendo tu internet…" : ""
                secundario: true; estilo: "labelSmall"
            }
            // Solo pone los diálogos del botón grande (elegir archivo, espera…)
            Fuentes { id: directo; visible: false; titulo: ficha.d; construirCtx: () => Object.assign({}, ficha.ctxVer) }

            Etiqueta { visible: ficha.estado !== ""; text: ficha.estado; secundario: true; estilo: "bodySmall" }

            // ----------------------------- película
            RowLayout {
                visible: !ficha.serie && ficha.detalle !== null
                Layout.fillWidth: true
                Layout.topMargin: Tema.px(8)
                Etiqueta { text: ficha.buscando ? "Buscando fuentes…" : "Enlaces"; estilo: "titleSmall"; Layout.fillWidth: true }
                Boton {
                    visible: !ficha.buscando
                    text: "Recargar"; icono: "recargar"; tipo: "texto"; compacto: true
                    onClicked: { ficha.estado = ""; ficha.buscar(ficha.d.title, null, null) }
                }
            }
            Fuentes {
                visible: !ficha.serie
                Layout.fillWidth: true
                fuentes: ficha.fuentes
                cargando: ficha.buscando
                etiqueta: ficha.etiqueta
                titulo: ficha.d
                construirCtx: ficha.ctx
            }

            // ----------------------------- serie
            Etiqueta {
                visible: ficha.serie && ficha.detalle !== null
                text: "Temporadas"; estilo: "titleSmall"
                Layout.topMargin: Tema.px(8)
            }
            Flow {
                visible: ficha.serie && ficha.detalle !== null
                Layout.fillWidth: true
                spacing: Tema.px(8)
                Repeater {
                    model: ficha.detalle ? ficha.detalle.seasons : []
                    Chip {
                        required property var modelData
                        text: "T" + modelData.season + " · " + modelData.episodes + " ep."
                        seleccionado: ficha.temporada === modelData.season
                        onClicked: ficha.temporada = modelData.season
                    }
                }
            }
            Boton {
                visible: ficha.serie && ficha.episodios.length > 0
                enabled: App.rd && (ficha.preparando !== null || !App.st.temporada)
                tipo: "secundario"
                icono: ficha.preparando ? "cerrar" : ficha.faltan.length === 0 ? "ok" : "descargar"
                text: ficha.preparando ? "Buscando enlaces: " + ficha.preparando.hechos + " de " + ficha.preparando.total + "  ·  Parar"
                    : ficha.faltan.length === 0 ? "Temporada " + ficha.temporada + " en Descargas" : "Descargar temporada " + ficha.temporada
                onClicked: ficha.preparando ? App.llamar("temporadaParar", {}) : ficha.faltan.length === 0 ? App.irA(App.pagDescargas) : dialogoTemporada.open()
            }
            Etiqueta {
                visible: ficha.serie && ficha.episodios.length > 0
                text: "Pulsa un episodio para verlo. Con «Enlaces» eliges tú la fuente."
                secundario: true; estilo: "labelSmall"
            }
            Repeater {
                model: ficha.serie ? ficha.episodios : []
                ColumnLayout {
                    id: ep
                    required property var modelData
                    readonly property bool abierto: ficha.abierto === modelData.episode
                    readonly property bool visto: App.vistoEpisodio(ficha.titulo.tmdbId, ficha.temporada, modelData.episode)
                    readonly property var prog: App.progresoDe("series:" + ficha.titulo.tmdbId + ":" + ficha.temporada + ":" + modelData.episode)
                    Layout.fillWidth: true
                    spacing: Tema.px(6)
                    AbstractButton {
                        id: filaEp
                        Layout.fillWidth: true
                        focusPolicy: Qt.StrongFocus
                        hoverEnabled: true
                        padding: Tema.px(10)
                        Keys.onReturnPressed: clicked()
                        enabled: App.rd || !ep.abierto
                        onClicked: App.rd ? ficha.ver(ficha.temporada, ep.modelData.episode, ep.modelData.name) : ficha.enlacesDe(ep.modelData)
                        background: Rectangle {
                            radius: Tema.radioTarjeta
                            color: filaEp.hovered ? Tema.surface2 : Tema.surface1
                            Anillo { activo: filaEp.visualFocus; radio: Tema.radioTarjeta }
                        }
                        contentItem: RowLayout {
                            spacing: Tema.px(14)
                            Imagen {
                                visible: !!ep.modelData.still
                                Layout.preferredWidth: Tema.px(150)
                                Layout.preferredHeight: Tema.px(84)
                                source: ep.modelData.still || ""
                                anchoFuente: 300
                                Barra {
                                    visible: App.aMedias(ep.prog) && ep.prog.duration > 0
                                    anchors.left: parent.left; anchors.right: parent.right; anchors.bottom: parent.bottom
                                    valor: ep.prog ? ep.prog.position / Math.max(1, ep.prog.duration) : 0
                                    radius: 0
                                }
                            }
                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: Tema.px(3)
                                Etiqueta {
                                    Layout.fillWidth: true
                                    text: (ep.visto ? "✓ " : "") + ep.modelData.episode + ". " + ep.modelData.name
                                    color: ep.visto ? Tema.ok : "white"
                                    estilo: "bodyMedium"
                                    font.weight: Font.DemiBold
                                    maximumLineCount: 1
                                    wrapMode: Text.NoWrap
                                }
                                Etiqueta {
                                    visible: text !== ""
                                    Layout.fillWidth: true
                                    text: ep.modelData.overview
                                    secundario: true; estilo: "labelSmall"
                                    maximumLineCount: 2
                                }
                            }
                            Boton {
                                readonly property var dl: App.descargaDe(ficha.titulo.tmdbId, ficha.temporada, ep.modelData.episode)
                                compacto: true; tipo: "texto"
                                enabled: App.rd && ficha.bajando === ""
                                icono: dl && dl.state === "done" ? "ok" : "descargar"
                                text: dl && dl.state === "done" ? "Descargado" : App.textoDescarga(dl)
                                onClicked: ficha.descargar(ficha.temporada, ep.modelData.episode)
                            }
                            Boton {
                                compacto: true; tipo: "texto"
                                icono: ep.visto ? "ok" : "ver"
                                text: ep.visto ? "Visto" : "Marcar visto"
                                onClicked: ficha.marcar(ficha.temporada, ep.modelData.episode, !ep.visto)
                            }
                            Boton {
                                compacto: true; tipo: "secundario"
                                icono: ep.abierto ? "arriba" : "abajo"
                                text: "Enlaces"
                                onClicked: ficha.enlacesDe(ep.modelData)
                            }
                        }
                    }
                    // Enlaces JUSTO debajo del episodio elegido
                    Fuentes {
                        visible: ep.abierto
                        Layout.fillWidth: true
                        Layout.leftMargin: Tema.px(12)
                        fuentes: ep.abierto ? ficha.fuentes : []
                        cargando: ep.abierto && ficha.buscando
                        etiqueta: ficha.etiqueta
                        titulo: ficha.d
                        construirCtx: ficha.ctx
                    }
                }
            }
            Item { Layout.preferredHeight: Tema.px(24) }
        }
    }
}
