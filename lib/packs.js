// Elegir QUÉ archivo de un torrent es el que se ha pedido. Las mismas reglas que
// Packs.kt (Android) y nucleo/packs.py (escritorio).
//
// Un archivo: { id, path, bytes, selected }

const VIDEO = /\.(mp4|mkv|avi|m4v|webm|mov|wmv|mpg|mpeg|ts|m2ts|flv)$/i
const ARCHIVE = /\.(rar|zip|7z|r\d\d|tar|gz)$/i
const EXTRA = /(^|[\W_])(sample|muestra|trailer|tr[aá]iler|extras?|featurettes?|making[\W_]?of|proof)([\W_]|$)/i

export const isVideo = (p) => VIDEO.test(p || '')
export const isArchive = (p) => ARCHIVE.test(p || '')
const baseName = (p) => p.slice(p.lastIndexOf('/') + 1)

/** Los vídeos de verdad: sin muestras ni tráilers, en orden natural. */
export function videos (files) {
  const v = files.filter((f) => isVideo(f.path))
  const biggest = Math.max(0, ...v.map((f) => f.bytes || 0))
  // Solo se aparta si además es pequeño: hay películas que se llaman «The Trailer»
  const good = v.filter((f) => !(EXTRA.test(f.path) && (f.bytes || 0) < biggest / 3))
  return (good.length ? good : v).sort((a, b) => a.path.localeCompare(b.path, 'es', { numeric: true }))
}

const flat = (s) => String(s).toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').replace(/[._\-[\]()]+/g, ' ')

/** Todas las referencias a capítulos que hay en un nombre: [[temporada, capítulo]] */
export function episodesIn (name) {
  const n = flat(name)
  const out = []
  for (const m of n.matchAll(/\bs(\d{1,2}) ?e(\d{1,3})(?: ?e(\d{1,3}))?\b/g)) {
    out.push([+m[1], +m[2]])
    if (m[3]) out.push([+m[1], +m[3]])
  }
  for (const m of n.matchAll(/\b(\d{1,2})x(\d{1,3})\b/g)) out.push([+m[1], +m[2]])
  for (const m of n.matchAll(/\bcap (\d{3,4})(?: (\d{3,4}))?\b/g)) {
    for (const d of [m[1], m[2]]) if (d) out.push([+d.slice(0, -2), +d.slice(-2)])
  }
  return out
}

/** El capítulo de un archivo, si su nombre apunta a UNO solo. */
export function episodeOf (name) {
  const l = [...new Set(episodesIn(name).map((x) => x.join(':')))]
  return l.length === 1 ? l[0].split(':').map(Number) : null
}

/**
 * ¿Sirve este torrent para un capítulo? false = es de otro. Los buscadores
 * devuelven a veces capítulos sueltos distintos del pedido.
 */
export function fits (name, season, episode) {
  const l = episodesIn(name)
  if (l.length) {
    if (l.some(([s, e]) => s === season && e === episode)) return true
    const same = l.filter(([s]) => s === season).map(([, e]) => e)
    return same.length > 1 && episode >= Math.min(...same) && episode <= Math.max(...same)
  }
  // «Temporadas 1-3», «S01-S05», «Temporada 2»
  const n = flat(name)
  const range = /\b(?:temporadas?|temps?|seasons?|s) ?(\d{1,2}) (?:a |al |to )?(?:s|season |temporada )?(\d{1,2})\b(?! ?(?:p|bits?))/.exec(n)
  if (range && +range[2] > +range[1]) return season >= +range[1] && season <= +range[2]
  const one = /\b(?:temporada|temp|season|s) ?(\d{1,2})\b|\b(\d{1,2}) ?a? temporada\b/.exec(n)
  return one ? +(one[1] || one[2]) === season : true
}

/** Capítulo de un archivo sin temporada en el nombre: «Temporada 2/05 - Título.mkv» */
function loose (f) {
  const m = /\b(?:e|ep|episodio|episode|capitulo|cap) ?(\d{1,3})\b|^ *(\d{1,3})\b/.exec(flat(baseName(f.path).replace(/\.[^.]*$/, '')))
  if (!m) return null
  const dir = f.path.includes('/') ? flat(f.path.slice(0, f.path.lastIndexOf('/'))) : ''
  const s = /\b(?:temporada|temp|season|s) ?(\d{1,2})\b|\b(\d{1,2}) ?a? temporada\b/.exec(dir)
  return { season: s ? +(s[1] || s[2]) : null, episode: +(m[1] || m[2]) }
}

/**
 * @param fileIdx número de archivo que da el buscador (desde 0), si lo da.
 * @returns { file } | { ask: [archivos] } | { compressed: true } | { nothing: true }
 */
export function choose (files, { fileIdx = null, season = null, episode = null } = {}) {
  const vids = videos(files)
  if (!vids.length) return files.some((f) => isArchive(f.path)) ? { compressed: true } : { nothing: true }
  const hinted = fileIdx == null ? null : files.find((f) => f.id === fileIdx + 1 && isVideo(f.path))

  if (!season || !episode) {
    if (hinted) return { file: hinted }
    if (vids.length === 1) return { file: vids[0] }
    const bySize = [...vids].sort((a, b) => (b.bytes || 0) - (a.bytes || 0))
    // Varias de tamaño parecido = trilogía, o la película en dos partes
    return bySize[1].bytes > bySize[0].bytes / 2 ? { ask: vids } : { file: bySize[0] }
  }

  const named = vids.filter((f) => { const e = episodeOf(baseName(f.path)); return e && e[0] === season && e[1] === episode })
    .sort((a, b) => (b.bytes || 0) - (a.bytes || 0))
  if (named.length) return { file: named[0] }
  if (hinted && !episodeOf(baseName(hinted.path))) return { file: hinted }
  const byNumber = vids.filter((f) => {
    if (episodeOf(baseName(f.path))) return false
    const l = loose(f)
    return l && l.episode === episode && (l.season == null || l.season === season)
  })
  if (byNumber.length === 1) return { file: byNumber[0] }
  if (vids.length === 1 && !episodeOf(baseName(vids[0].path))) return { file: vids[0] }
  return { ask: vids }
}
