// Las REGLAS de lo visto y de «Continuar viendo». Las mismas que aplican la app de
// Android (History.kt) y la de escritorio (nucleo/watch_store.py): los tres
// comparten la lista en la nube, así que si cambia una tienen que cambiar todas.
//
// Vive en public/ porque la usan el navegador y el servidor (lib/history.js).
//
// Una entrada: { key, titleId, tmdbId, type, season?, episode?, name, poster,
//   position, duration, watched, updatedAt, hidden? }
//   key     = "movie:<tmdb>"  |  "series:<tmdb>:<season>:<episode>"
//   titleId = "movie:<tmdb>"  |  "series:<tmdb>"

/** A partir de aquí se da por visto: los créditos no los ve casi nadie. */
export const WATCHED_AT = 0.9
/** Menos de esto (segundos) es haberlo abierto sin querer. */
export const MIN_POS = 20
export const MAX = 1000

export const keyOf = (type, tmdbId, season, episode) =>
  type === 'series' && season > 0
    ? `series:${tmdbId}:${season}:${episode > 0 ? episode : 1}`
    : `movie:${tmdbId}`

export const titleIdOf = (type, tmdbId, season) =>
  `${type === 'series' && season > 0 ? 'series' : 'movie'}:${tmdbId}`

const isSeries = (p) => p.type === 'series' && p.season > 0

/** Empezado y sin acabar; también algo ya visto que se está volviendo a ver. */
export const inProgress = (p) =>
  p.position > MIN_POS && (p.duration > 0 ? p.position / p.duration < WATCHED_AT : !p.watched)

/** La marca que deja «quitar visto»: se guarda para que no la resucite otro aparato. */
export const isBlank = (p) => !p.watched && !(p.position > 0)

const newest = (a, b) => (b.updatedAt || '').localeCompare(a.updatedAt || '')

/** Une dos listas: de cada entrada, la MÁS RECIENTE. */
export function merge (a, b) {
  const out = new Map()
  for (const p of [...(a || []), ...(b || [])]) {
    if (!p || !p.key) continue
    const prev = out.get(p.key)
    if (!prev || (p.updatedAt || '') > (prev.updatedAt || '')) out.set(p.key, p)
  }
  return [...out.values()].sort(newest).slice(0, MAX)
}

/** Apunta por dónde se va. El «visto» es permanente: volver a verlo no lo quita. */
export function advance (prev, next) {
  const duration = next.duration > 0 ? next.duration : (prev?.duration || 0)
  const out = {
    ...next,
    name: next.name || prev?.name || '',
    poster: next.poster || prev?.poster || null,
    duration,
    watched: (next.duration > 0 && next.position / next.duration >= WATCHED_AT) || prev?.watched === true
  }
  delete out.hidden
  return out
}

/** El capítulo que va después; null si era el último. `episodes` = { temporada: nº } */
export function nextEpisode (episodes, season, episode) {
  if (episode < (episodes[season] || 0)) return { season, episode: episode + 1 }
  const later = Object.keys(episodes).map(Number).filter((s) => s > season && episodes[s] > 0)
  return later.length ? { season: Math.min(...later), episode: 1 } : null
}

/**
 * «Continuar viendo»: UNA tarjeta por título, la de lo último que se tocó; al
 * acabar un capítulo, la del siguiente.
 * @param episodesOf capítulos emitidos de una serie, o null si aún no se saben.
 * @returns [{ prog, season, episode, isNext }]
 */
export function continueItems (list, episodesOf) {
  const seen = new Set(list.filter((p) => p.watched).map((p) => p.key))
  const titles = new Set()
  const out = []
  for (const p of list.filter((x) => !isBlank(x)).sort(newest)) {
    if (titles.has(p.titleId)) continue
    titles.add(p.titleId)
    if (p.hidden) continue
    if (inProgress(p)) {
      out.push({ prog: p, season: p.season, episode: p.episode, isNext: false })
    } else if (isSeries(p) && p.watched) {
      const eps = episodesOf(p.tmdbId)
      if (!eps) continue
      let n = nextEpisode(eps, p.season, p.episode || 1)
      while (n && seen.has(keyOf('series', p.tmdbId, n.season, n.episode))) n = nextEpisode(eps, n.season, n.episode)
      if (n) out.push({ prog: p, ...n, isNext: true })
    }
  }
  return out
}

/** Lo visto y lo empezado, una entrada por título, lo último primero. */
export function titles (list) {
  const ids = new Set()
  return list.filter((p) => p.watched || inProgress(p)).sort(newest)
    .filter((p) => !ids.has(p.titleId) && ids.add(p.titleId))
}
