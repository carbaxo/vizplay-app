import QtQuick
import QtQuick.Controls.Basic
import QtQuick.Layouts

// Una descarga en una línea (JobRow): carátula, avance, cuánto queda y el botón de lo
// evidente. «Continuar» no reempieza: sigue desde el byte que haya en disco, y si el
// enlace de Real-Debrid ha caducado se pide otro por dentro.
Rectangle {
    id: t
    property var d: ({})
    property int varias: 1             // capítulos de la misma serie que resume
    property real media: 0
    property bool enSerie: false       // dentro de su serie: sin carátula ni título
    property var prog: null
    signal ver()
    signal borrar()
    signal abrir()
    readonly property bool hecha: d.state === "done"
    readonly property bool enMarcha: d.state === "running" || d.state === "queued"
    readonly property bool conocido: d.total > 0
    readonly property bool aMedias: App.aMedias(prog) && prog.duration > 0
    readonly property string cual: d.e > 0 ? "T" + d.s + " E" + d.e : ""
    Layout.fillWidth: true
    implicitHeight: fila.implicitHeight + Tema.px(20)
    radius: Tema.radioTarjeta
    color: Tema.surface1

    function queda() {
        if (!(d.speed > 0) || !(d.total > d.bytes)) return ""
        const s = (d.total - d.bytes) / d.speed
        return s < 60 ? "menos de 1 min" : s < 3600 ? Math.ceil(s / 60) + " min" : s < 172800 ? Math.floor(s / 3600) + " h " + Math.floor(s % 3600 / 60) + " min" : ""
    }
    function estado() {
        const pct = Math.floor(d.pct * 100) + " %"
        if (varias > 1) return "Bajando " + varias + " capítulos"
        if (d.rota) return "Incompleta: solo hay " + App.tamano(d.total)
        if (hecha) return [aMedias ? "A medias" : prog && prog.watched ? "✓ Visto" : "", App.tamano(d.total)].filter(x => x).join("  ·  ")
        if (d.state === "error") return d.error || "Se ha parado. Pulsa «Continuar»."
        if (d.state === "paused") return conocido ? "En pausa  ·  " + pct + "  ·  " + App.tamano(d.total) : "En pausa"
        if (d.state === "queued") return "En cola"
        if (d.error) return d.error
        if (conocido) return [pct, queda() ? "quedan " + queda() : "", App.tamano(d.total)].filter(x => x).join("  ·  ")
        return d.bytes > 0 ? "Descargando  ·  " + App.tamano(d.bytes) : "Empezando"
    }

    RowLayout {
        id: fila
        anchors.left: parent.left; anchors.right: parent.right
        anchors.verticalCenter: parent.verticalCenter
        anchors.margins: Tema.px(10)
        spacing: Tema.px(14)
        Imagen {
            visible: !t.enSerie
            Layout.preferredWidth: Tema.px(54); Layout.preferredHeight: Tema.px(81)
            source: t.d.ctx && t.d.ctx.poster || ""
        }
        ColumnLayout {
            Layout.fillWidth: true
            spacing: Tema.px(7)
            Etiqueta {
                Layout.fillWidth: true
                text: t.enSerie ? (t.d.e > 0 ? "Capítulo " + t.d.e : t.d.titulo) : t.d.titulo + (t.cual && t.varias === 1 ? "  ·  " + t.cual : "")
                estilo: "titleSmall"; maximumLineCount: 1; wrapMode: Text.WrapAnywhere
            }
            Barra {
                Layout.fillWidth: true
                visible: !t.hecha || t.aMedias
                valor: t.varias > 1 ? t.media : t.hecha ? (t.aMedias ? t.prog.position / t.prog.duration : 0) : t.d.pct || 0
                indeterminada: t.varias === 1 && t.d.state === "running" && !t.conocido
                tinta: t.hecha || t.enMarcha || t.varias > 1 ? Tema.accent : "#8a8a8a"
            }
            Etiqueta {
                Layout.fillWidth: true
                text: t.estado()
                secundario: true; estilo: "labelMedium"
                color: t.d.state === "error" || t.d.rota ? Tema.warn : Tema.muted
            }
        }
        Boton { visible: t.varias > 1; text: "Ver capítulos"; icono: "derecha"; tipo: "secundario"; onClicked: t.abrir() }
        Boton { visible: t.varias === 1 && t.hecha; text: "Ver"; icono: "play"; onClicked: t.ver() }
        Boton { visible: t.varias === 1 && t.enMarcha; text: "Pausar"; icono: "pausa"; tipo: "secundario"; onClicked: App.llamar("dlPause", { id: t.d.id }) }
        Boton { visible: t.varias === 1 && !t.hecha && !t.enMarcha; text: "Continuar"; icono: "play"; onClicked: App.llamar("dlResume", { id: t.d.id }) }
        // Un fichero a medias se puede ir viendo
        Boton { visible: t.varias === 1 && !t.hecha && t.d.bytes > 0; text: "Ver lo bajado"; tipo: "texto"; onClicked: t.ver() }
        Boton { visible: t.varias === 1; icono: "borrar"; text: ""; tipo: "texto"; Accessible.name: "Borrar"; onClicked: t.borrar() }
    }
}
