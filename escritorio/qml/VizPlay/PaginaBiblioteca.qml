import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

// Biblioteca (LibraryScreen): lo guardado en Mi lista y todo lo que se ha visto o
// empezado, para volver a encontrarlo.
Item {
    id: b
    property string ver: App.conSesion ? "lista" : "historial"
    readonly property var titulos: ver === "lista" ? (App.st.favorites || [])
        : (App.st.vistos || []).filter(p => p.name).map(p => ({
            tmdbId: p.tmdbId, type: p.type, title: p.name, originalTitle: p.name, year: "", poster: p.poster, rating: 0,
            pie: (p.season ? "T" + p.season + " E" + p.episode + " · " : "") + (App.aMedias(p) ? "a medias" : "visto"),
            avance: App.aMedias(p) && p.duration > 0 ? p.position / p.duration : -1 }))

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: Tema.px(28)
        anchors.topMargin: Tema.px(18)
        spacing: Tema.px(12)
        RowLayout {
            Layout.fillWidth: true
            Etiqueta { text: "Biblioteca"; estilo: "headlineSmall"; Layout.fillWidth: true }
            Segmentado {
                opciones: [["lista", "Mi lista"], ["historial", "Historial"]]
                valor: b.ver
                onElegido: v => b.ver = v
            }
        }
        Etiqueta {
            visible: b.titulos.length === 0
            Layout.fillWidth: true
            secundario: true
            text: b.ver === "historial" ? "Aquí sale lo que vayas viendo."
                : App.conSesion ? "Guarda títulos con «Añadir a Mi lista» y los tendrás aquí, también en el móvil y la tele."
                : "Entra con tu cuenta en Ajustes para guardar títulos en Mi lista."
        }
        GridView {
            id: rejilla
            Layout.fillWidth: true
            Layout.fillHeight: true
            clip: true
            readonly property int columnas: Math.max(2, Math.floor(width / (Tema.posterGrid + Tema.px(20))))
            cellWidth: Math.floor(width / columnas)
            cellHeight: Math.round(Tema.posterGrid * 1.5) + Tema.px(74)
            model: b.titulos
            keyNavigationEnabled: true
            topMargin: Tema.px(8)
            boundsBehavior: Flickable.StopAtBounds
            ScrollBar.vertical: BarraScroll {}
            delegate: Item {
                required property var modelData
                required property int index
                width: rejilla.cellWidth
                height: rejilla.cellHeight
                Poster {
                    anchors.horizontalCenter: parent.horizontalCenter
                    y: Tema.px(6)
                    ancho: Tema.posterGrid
                    titulo: modelData
                    subtitulo: modelData.pie || ""
                    progreso: modelData.avance === undefined ? -1 : modelData.avance
                    visto: App.vistoTitulo(modelData)
                    onClicked: App.abrirFicha(modelData)
                    onActiveFocusChanged: if (activeFocus) rejilla.currentIndex = index
                }
            }
        }
    }
}
