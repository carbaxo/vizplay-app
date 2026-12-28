import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

// Descargas (Descargas.kt): arriba lo que está bajando, con cuánto le queda; debajo lo
// que ya se puede ver sin internet, con su carátula y separado en series y películas.
// Los capítulos de una serie van juntos en su propia vista.
Item {
    id: pag
    objectName: "descargas"
    readonly property var todas: App.st.downloads || []
    property string abierta: ""        // la serie que se está mirando
    property var preparando: []        // lo que Real-Debrid está bajando a sus servidores
    property var borrar: null          // {titulo, texto, ids}

    // Un grupo por película o por serie. Lo último descargado, primero
    readonly property var grupos: {
        const m = {}, orden = []
        for (const d of todas) {
            if (!m[d.grupo]) { m[d.grupo] = { clave: d.grupo, clase: d.clase, titulo: d.titulo, ctx: d.ctx || {}, lista: [] }; orden.push(m[d.grupo]) }
            m[d.grupo].lista.push(d)
        }
        for (const g of orden) {
            g.lista.sort((a, b) => a.s - b.s || a.e - b.e)
            g.hechas = g.lista.filter(d => d.state === "done")
            g.activas = g.lista.filter(d => d.state !== "done")
        }
        return orden
    }
    readonly property var serie: grupos.find(g => g.clave === abierta && g.clase === "serie") || null
    readonly property var activas: grupos.filter(g => g.activas.length > 0)
    readonly property var vistas: todas.filter(d => d.state === "done" && visto(d))
    readonly property var temporada: App.st.temporada || null

    function claveDe(d) { const c = d.ctx || {}; return c.tmdbId > 0 ? App.clave(c.tmdbId, c.type, c.season, c.episode) : "" }
    function progreso(d) { const k = claveDe(d); return k ? App.progresoDe(k) : null }
    function visto(d) { const p = progreso(d); return !!p && p.watched && !App.aMedias(p) }
    function capitulos(n) { return n === 1 ? "1 capítulo" : n + " capítulos" }
    function suma(l) { return l.reduce((t, d) => t + (d.bytes || 0), 0) }
    function pedirBorrar(titulo, l) {
        borrar = { titulo: titulo, texto: "Se liberan " + App.tamano(suma(l)) + ". Podrás descargarlo otra vez.", ids: l.map(d => d.id) }
        confirmar.open()
    }
    function atras() { if (abierta !== "") { abierta = ""; return true } return false }

    // Lo descargado sabe qué título es: también cuenta como visto, sigue por donde iba
    // y pasa al siguiente capítulo.
    function ver(d) {
        if (d.rota) { pedirBorrar("Solo hay " + App.tamano(d.total) + ": no es el vídeo entero. ¿Borrarlo?", [d]); return }
        const c = d.ctx ? Object.assign({}, d.ctx) : { name: d.titulo, type: "movie", tmdbId: -1 }
        c.url = backend.urlLocal(d.file)
        c.resume = c.tmdbId > 0 ? App.reanudar(claveDe(d)) : 0
        App.reproducir(c)
    }

    function refrescar() { App.llamar("rdTorrents", {}, m => { if (m.ok) pag.preparando = m.data.filter(t => t.working) }) }
    onVisibleChanged: if (visible) refrescar()
    Component.onCompleted: refrescar()
    Timer { running: pag.visible; repeat: true; interval: pag.preparando.length > 0 ? 4000 : 20000; onTriggered: pag.refrescar() }

    Pagina {
        anchors.fill: parent
        visible: pag.serie === null

        RowLayout {
            Layout.fillWidth: true
            spacing: Tema.px(10)
            ColumnLayout {
                Layout.fillWidth: true
                spacing: Tema.px(2)
                Etiqueta { text: "Descargas"; estilo: "headlineSmall" }
                Etiqueta {
                    text: (pag.todas.length > 0 ? "Ocupan " + App.tamano(pag.suma(pag.todas)) + "  ·  q" : "Q") + "uedan " + App.st.freeSpace + " libres"
                    secundario: true; estilo: "bodySmall"
                }
            }
            Item { Layout.fillWidth: true }
            Boton {
                visible: pag.vistas.length > 0
                text: "Borrar vistas (" + pag.vistas.length + ")"; icono: "borrar"; tipo: "texto"
                onClicked: pag.pedirBorrar("¿Borrar lo que ya has visto?", pag.vistas)
            }
            Boton { text: "Abrir carpeta"; icono: "carpeta"; tipo: "texto"; onClicked: backend.abrirCarpeta(App.st.downloadsFolder) }
        }

        // --------------------------------------------- Descargando
        Etiqueta { visible: pag.activas.length + pag.preparando.length > 0 || pag.temporada !== null; text: "Descargando"; estilo: "titleMedium" }
        Rectangle {
            visible: pag.temporada !== null
            Layout.fillWidth: true
            implicitHeight: colT.implicitHeight + Tema.px(24)
            radius: Tema.radioTarjeta; color: Tema.surface1
            ColumnLayout {
                id: colT
                anchors.fill: parent; anchors.margins: Tema.px(12)
                spacing: Tema.px(6)
                Etiqueta { text: pag.temporada ? pag.temporada.titulo + "  ·  Temporada " + pag.temporada.season : ""; estilo: "titleSmall" }
                Barra { Layout.fillWidth: true; valor: pag.temporada ? pag.temporada.hechos / pag.temporada.total : 0 }
                Etiqueta { text: pag.temporada ? "Buscando enlaces: " + pag.temporada.hechos + " de " + pag.temporada.total + " capítulos" : ""; secundario: true; estilo: "labelMedium" }
            }
        }
        Repeater {
            model: pag.activas
            TarjetaDescarga {
                required property var modelData
                readonly property var g: modelData
                d: g.activas[0]
                // Varios capítulos a la vez son una línea: dentro se ve cada uno
                varias: g.activas.length
                media: g.activas.reduce((t, x) => t + x.pct, 0) / g.activas.length
                onAbrir: pag.abierta = g.clave
                onVer: pag.ver(d)
                onBorrar: pag.pedirBorrar("¿Cancelar la descarga?", [d])
            }
        }
        Repeater {
            model: pag.preparando
            Rectangle {
                id: rd
                required property var modelData
                Layout.fillWidth: true
                implicitHeight: colR.implicitHeight + Tema.px(24)
                radius: Tema.radioTarjeta; color: Tema.surface1
                ColumnLayout {
                    id: colR
                    anchors.fill: parent; anchors.margins: Tema.px(12)
                    spacing: Tema.px(6)
                    Etiqueta { Layout.fillWidth: true; text: rd.modelData.name; estilo: "titleSmall"; maximumLineCount: 1; wrapMode: Text.WrapAnywhere }
                    Barra { Layout.fillWidth: true; valor: rd.modelData.progress / 100 }
                    Etiqueta { text: "Real-Debrid lo está preparando  ·  " + rd.modelData.progress + " %"; secundario: true; estilo: "labelMedium" }
                }
            }
        }

        // ---------------------------------------- Para ver sin internet
        Repeater {
            model: [["serie", "Series"], ["peli", "Películas"], ["otro", "Otros vídeos"]]
            ColumnLayout {
                id: sec
                required property var modelData
                readonly property var lista: pag.grupos.filter(g => g.clase === modelData[0] && g.hechas.length > 0)
                visible: lista.length > 0
                Layout.fillWidth: true
                Layout.topMargin: Tema.px(6)
                spacing: Tema.px(10)
                Etiqueta { text: sec.modelData[1]; estilo: "titleMedium" }
                Flow {
                    Layout.fillWidth: true
                    spacing: Tema.px(18)
                    Repeater {
                        model: sec.lista
                        Poster {
                            id: car
                            required property var modelData
                            readonly property var d: modelData.hechas[0]
                            readonly property var p: modelData.clase === "serie" ? null : pag.progreso(d)
                            ancho: Tema.posterGrid
                            titulo: ({ title: modelData.titulo, poster: modelData.ctx.poster || "" })
                            subtitulo: modelData.clase === "serie" ? pag.capitulos(modelData.hechas.length)
                                     : d.rota ? "Incompleta: " + App.tamano(d.total) : App.tamano(d.total)
                            progreso: App.aMedias(p) && p.duration > 0 ? p.position / p.duration : -1
                            visto: modelData.clase !== "serie" && pag.visto(d)
                            quitable: true
                            ayudaQuitar: "Borrar la descarga (Supr)"
                            onQuitar: pag.pedirBorrar("¿Borrar «" + modelData.titulo + "»?", modelData.hechas)
                            onClicked: modelData.clase === "serie" ? pag.abierta = modelData.clave : pag.ver(d)
                        }
                    }
                }
            }
        }

        // ---------------------------------------- Vacío
        ColumnLayout {
            visible: pag.todas.length === 0 && pag.preparando.length === 0 && pag.temporada === null
            Layout.fillWidth: true
            Layout.topMargin: Tema.px(90)
            spacing: Tema.px(12)
            Icono { Layout.alignment: Qt.AlignHCenter; nombre: "descargar"; tam: Tema.px(56); color: "#5a5a5a" }
            Etiqueta { Layout.alignment: Qt.AlignHCenter; text: "Películas y series para ver sin internet"; estilo: "titleMedium" }
            Etiqueta { Layout.alignment: Qt.AlignHCenter; text: "Abre una película o una serie y pulsa «Descargar». Aparecerá aquí."; secundario: true }
            Boton { Layout.alignment: Qt.AlignHCenter; text: "Buscar algo que descargar"; onClicked: App.irA(0) }
        }
        Item { Layout.preferredHeight: Tema.px(16) }
    }

    // --------------------------------------------- los capítulos de una serie
    Pagina {
        anchors.fill: parent
        visible: pag.serie !== null
        Boton { text: "Volver"; icono: "atras"; tipo: "texto"; onClicked: pag.abierta = "" }
        RowLayout {
            spacing: Tema.px(18)
            Imagen {
                Layout.preferredWidth: Tema.px(110); Layout.preferredHeight: Tema.px(165)
                source: pag.serie && pag.serie.ctx.poster || ""
                alternativo: pag.serie ? pag.serie.titulo : ""
            }
            ColumnLayout {
                spacing: Tema.px(8)
                Etiqueta { text: pag.serie ? pag.serie.titulo : ""; estilo: "headlineSmall" }
                Etiqueta { text: pag.serie ? pag.capitulos(pag.serie.lista.length) + "  ·  " + App.tamano(pag.suma(pag.serie.lista)) : ""; secundario: true; estilo: "bodySmall" }
                Row {
                    spacing: Tema.px(8)
                    Boton {
                        visible: !!pag.serie && pag.serie.ctx.tmdbId > 0
                        text: "Ver ficha"; icono: "info"; tipo: "secundario"
                        onClicked: App.abrirFicha({ tmdbId: pag.serie.ctx.tmdbId, type: "series", title: pag.serie.titulo, originalTitle: pag.serie.titulo,
                                                    year: "", poster: pag.serie.ctx.poster || null, rating: 0 })
                    }
                    Boton { text: "Borrar todo"; icono: "borrar"; tipo: "texto"; onClicked: pag.pedirBorrar("¿Borrar toda la serie?", pag.serie.lista) }
                }
            }
        }
        Repeater {
            model: pag.serie ? pag.serie.lista : []
            ColumnLayout {
                id: cap
                required property var modelData
                required property int index
                Layout.fillWidth: true
                spacing: Tema.px(8)
                Etiqueta {
                    visible: cap.modelData.s > 0 && (cap.index === 0 || pag.serie && pag.serie.lista[cap.index - 1] && pag.serie.lista[cap.index - 1].s !== cap.modelData.s)
                    text: "Temporada " + cap.modelData.s; estilo: "titleMedium"
                    Layout.topMargin: Tema.px(6)
                }
                TarjetaDescarga {
                    d: cap.modelData
                    enSerie: true
                    prog: pag.progreso(cap.modelData)
                    onVer: pag.ver(d)
                    onBorrar: pag.pedirBorrar(d.state === "done" ? "¿Borrar la descarga?" : "¿Cancelar la descarga?", [d])
                }
            }
        }
        Item { Layout.preferredHeight: Tema.px(16) }
    }

    Dialogo {
        id: confirmar
        titulo: pag.borrar ? pag.borrar.titulo : ""
        Etiqueta { Layout.fillWidth: true; text: pag.borrar ? pag.borrar.texto : ""; secundario: true }
        pie: [
            Boton { text: "Sí, borrar"; tipo: "acento"; onClicked: { confirmar.close(); for (const id of pag.borrar.ids) App.llamar("dlRemove", { id: id }) } },
            Boton { text: "No"; tipo: "texto"; focus: true; onClicked: confirmar.close() }
        ]
    }
}
