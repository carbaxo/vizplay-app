import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

// Inicio (Home.kt). El selector Películas / Series manda en los catálogos, «Mi
// lista» y «Recomendado para ti»; «Continuar viendo» lleva siempre las dos cosas.
Item {
    id: pag
    property string tipo: "movie"
    property var filas: []
    property string estado: ""
    property var recs: []
    property var avisos: []
    // Explorar una plataforma o un género en rejilla: {provider|genre, name}
    property var explorar: null
    property bool avisosPedidos: false

    readonly property var generos: tipo === "movie"
        ? [[28, "Acción"], [35, "Comedia"], [18, "Drama"], [27, "Terror"], [878, "Ciencia ficción"],
           [16, "Animación"], [53, "Thriller"], [10749, "Romance"], [12, "Aventura"], [80, "Crimen"],
           [99, "Documental"], [14, "Fantasía"]]
        : [[10759, "Acción y aventura"], [35, "Comedia"], [18, "Drama"], [16, "Animación"], [80, "Crimen"],
           [9648, "Misterio"], [10765, "Ciencia ficción y fantasía"], [99, "Documental"], [10751, "Familia"]]

    // Películas y series JUNTAS: lo que se estaba viendo, sea lo que sea, es lo
    // primero que se busca al abrir la app
    readonly property var continuar: (App.st.continuar || []).filter(p => p.name)
    // La portada: lo más destacado de los catálogos que tenga fondo
    readonly property var portada: {
        for (const f of filas) for (const t of f.items) if (t.backdrop) return t
        return null
    }
    readonly property var miLista: (App.st.favorites || []).filter(f => f.type === tipo)

    function cargar() {
        if (!App.st.prefs.tmdbKey) { filas = []; estado = ""; return }
        estado = "Cargando catálogos…"
        filas = []
        const t = tipo
        App.llamar("catalogs", { type: t, kids: App.kids }, function (m) {
            if (t !== pag.tipo) return
            filas = m.ok ? m.data : []
            estado = m.ok ? "" : m.error
        })
    }
    function cargarRecs() {
        if (!App.st.prefs.tmdbKey || App.kids) { recs = []; return }
        const t = tipo
        App.llamar("recs", { type: t }, function (m) { if (t === pag.tipo) recs = m.ok ? m.data : [] })
    }
    onTipoChanged: { cargar(); cargarRecs() }
    Component.onCompleted: { cargar(); cargarRecs() }
    Connections {
        target: App
        function onKidsChanged() { pag.cargar(); pag.cargarRecs() }
    }
    // Las recomendaciones se recalculan con lo que se va viendo y guardando
    property int nProg: (App.st.progress || []).length
    property int nFav: (App.st.favorites || []).length
    onNProgChanged: recsTimer.restart()
    onNFavChanged: {
        recsTimer.restart()
        // Avisos de episodios nuevos: una vez por sesión, cuando llega Mi lista
        if (nFav > 0 && !avisosPedidos) {
            avisosPedidos = true
            App.llamar("alerts", {}, m => { if (m.ok) pag.avisos = m.data })
        }
    }
    Timer { id: recsTimer; interval: 1500; onTriggered: pag.cargarRecs() }
    property bool claveTmdb: App.st.prefs.tmdbKey
    onClaveTmdbChanged: { cargar(); cargarRecs() }

    Pagina {
        id: pagina
        anchors.fill: parent
        visible: pag.explorar === null

        RowLayout {
            Layout.fillWidth: true
            spacing: Tema.px(16)
            Etiqueta { text: "Inicio"; estilo: "headlineSmall"; Layout.fillWidth: true }
            Segmentado {
                opciones: [["movie", "Películas"], ["series", "Series"]]
                valor: pag.tipo
                onElegido: v => pag.tipo = v
            }
        }

        // Sin clave de TMDB no hay catálogos: decirlo y llevar a donde se arregla
        Tarjeta {
            visible: !App.st.prefs.tmdbKey
            titulo: "Falta la clave de TMDB"
            Etiqueta {
                Layout.fillWidth: true
                secundario: true
                estilo: "bodySmall"
                text: "Los catálogos, las carátulas y las fichas salen de TMDB, que pide una clave gratuita. En la app de Android va dentro del APK; aquí se pega una vez en Ajustes."
            }
            Boton { text: "Ir a Ajustes"; onClicked: App.irA(App.pagAjustes) }
        }

        // Portada
        Item {
            id: hero
            visible: pag.portada !== null
            Layout.fillWidth: true
            Layout.preferredHeight: Math.max(Tema.px(280), Math.min(Tema.px(460), pag.height * 0.46))
            Imagen {
                id: fondoHero
                anchors.fill: parent
                source: pag.portada ? pag.portada.backdrop : ""
                radio: Tema.radioTarjeta
                anchoFuente: 1280
            }
            Rectangle {
                anchors.fill: parent
                radius: Tema.radioTarjeta
                gradient: Gradient {
                    orientation: Gradient.Horizontal
                    GradientStop { position: 0; color: "#f0141414" }
                    GradientStop { position: 0.45; color: "#99141414" }
                    GradientStop { position: 0.85; color: "#00141414" }
                }
            }
            ColumnLayout {
                anchors.left: parent.left
                anchors.bottom: parent.bottom
                anchors.margins: Tema.px(28)
                width: Math.min(parent.width - Tema.px(56), Tema.px(560))
                spacing: Tema.px(10)
                Etiqueta { Layout.fillWidth: true; text: pag.portada ? pag.portada.title : ""; estilo: "headlineLarge"; maximumLineCount: 2 }
                Etiqueta {
                    Layout.fillWidth: true
                    visible: text !== ""
                    text: pag.portada ? pag.portada.overview || "" : ""
                    estilo: "bodyMedium"; maximumLineCount: 3; lineHeight: 1.2
                }
                Row {
                    spacing: Tema.px(10)
                    Boton { text: "Ver"; icono: "play"; onClicked: App.abrirFicha(Object.assign({ verYa: true }, pag.portada)) }
                    Boton { text: "Más información"; icono: "info"; tipo: "secundario"; onClicked: App.abrirFicha(pag.portada) }
                }
            }
        }

        Etiqueta { visible: pag.estado !== ""; text: pag.estado; secundario: true; estilo: "bodySmall" }

        // Episodios nuevos de las series de Mi lista
        Repeater {
            model: pag.avisos
            Rectangle {
                required property var modelData
                Layout.fillWidth: true
                implicitHeight: filaAviso.implicitHeight + Tema.px(20)
                radius: Tema.radioTarjeta
                color: "#2ee50914"
                RowLayout {
                    id: filaAviso
                    anchors.fill: parent
                    anchors.margins: Tema.px(10)
                    spacing: Tema.px(12)
                    Etiqueta { text: "🔔"; estilo: "titleMedium" }
                    ColumnLayout {
                        Layout.fillWidth: true
                        spacing: 0
                        Etiqueta { text: modelData.title; estilo: "titleSmall" }
                        Etiqueta { text: modelData.text; estilo: "labelSmall"; secundario: true }
                    }
                    Boton {
                        text: "Ver"; compacto: true
                        onClicked: App.abrirFicha({ tmdbId: modelData.tmdbId, title: modelData.title,
                                                    originalTitle: modelData.title, year: "", poster: modelData.poster,
                                                    rating: 0, type: "series" })
                    }
                    Boton {
                        text: "Cerrar"; tipo: "texto"; compacto: true
                        onClicked: pag.avisos = pag.avisos.filter(a => a.tmdbId !== modelData.tmdbId)
                    }
                }
            }
        }

        FilaCarteles {
            visible: pag.continuar.length > 0
            titulo: "Continuar viendo"
            items: pag.continuar
            continuar: true
            // Un clic y sigue: abre la ficha y se pone solo por donde iba
            onAbrir: p => App.abrirFicha({ tmdbId: p.tmdbId, title: p.name, originalTitle: p.name, year: "",
                                           poster: p.poster, rating: 0, type: p.type, verYa: true })
            onQuitar: p => { App.llamar("ocultar", { key: p.key }); App.aviso("Quitado de «Continuar viendo»") }
        }
        FilaCarteles {
            visible: pag.miLista.length > 0
            titulo: "Mi lista"
            items: pag.miLista
            onAbrir: t => App.abrirFicha(t)
        }
        FilaCarteles {
            visible: pag.recs.length > 0 && !App.kids
            titulo: "Recomendado para ti"
            items: pag.recs
            onAbrir: t => App.abrirFicha(t)
        }
        // Géneros (fuera en modo infantil: solo catálogos familiares)
        ColumnLayout {
            visible: App.st.prefs.tmdbKey && !App.kids
            Layout.fillWidth: true
            spacing: Tema.px(6)
            Etiqueta { text: "Géneros"; estilo: "labelMedium"; secundario: true }
            Flow {
                Layout.fillWidth: true
                spacing: Tema.px(8)
                Repeater {
                    model: pag.generos
                    Chip {
                        required property var modelData
                        text: modelData[1]
                        onClicked: pag.explorar = { genre: modelData[0], name: modelData[1] }
                    }
                }
            }
        }

        Repeater {
            model: pag.filas
            FilaCarteles {
                required property var modelData
                titulo: modelData.name
                items: modelData.items
                verMas: true
                onAbrir: t => App.abrirFicha(t)
                onPedirMas: pag.explorar = { provider: modelData.provider, name: modelData.name }
            }
        }
        Item { Layout.preferredHeight: Tema.px(12) }
    }

    Loader {
        anchors.fill: parent
        active: pag.explorar !== null
        sourceComponent: PaginaExplorar {
            filtro: pag.explorar
            tipo: pag.tipo
            onVolver: pag.explorar = null
        }
    }
    function atras() {
        if (explorar !== null) { explorar = null; return true }
        return false
    }
}
