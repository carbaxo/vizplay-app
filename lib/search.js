// Búsqueda de torrents con dos motores:
//  - torrentio: nombre -> IMDb ID (OMDb) -> streams (Torrentio)
//  - peerflix:  scrapers públicos (apibay/TPB), extensible a más fuentes
// El fetch se inyecta para poder testear sin red y para reusar la config.

import { fits } from './packs.js'

const DEFAULT_TRACKERS = [
  'udp://tracker.opentrackr.org:1337/announce',
  'udp://open.tracker.cl:1337/announce',
  'udp://tracker.torrent.eu.org:451/announce',
  'udp://exodus.desync.com:6969/announce',
  'udp://open.stealth.si:80/announce'
]

const MAX_RESULTS_PER_ENGINE = 20
const MAX_RESULTS_TOTAL = 100
const MAX_CACHE_ENTRIES = 200

// --- Sanitización y validación -----------------------------------------

export function sanitizeQuery (raw) {
  return String(raw == null ? '' : raw)
    .replace(/<[^>]*>/g, '') // eliminar etiquetas HTML
    .replace(/[\x00-\x1f\x7f]/g, '') // caracteres de control
    .replace(/\s+/g, ' ')
    .trim()
    .slice(0, 200)
}

export function normalizeType (type) {
  return type === 'series' ? 'series' : 'movie'
}

export function normalizeSource (source) {
  return source === 'torrentio' || source === 'peerflix' ? source : 'all'
}

// season/episode -> enteros válidos (o null)
export function normalizeInt (v) {
  const n = parseInt(v, 10)
  return Number.isInteger(n) && n >= 0 && n < 100000 ? n : null
}

// Un magnet válido: esquema magnet + hash btih (40 hex o 32 base32).
export function isValidMagnet (s) {
  return typeof s === 'string' &&
    /^magnet:\?/i.test(s) &&
    /xt=urn:btih:[0-9a-z]{32,40}/i.test(s)
}

export function isValidInfoHash (h) {
  return typeof h === 'string' && /^[0-9a-f]{40}$/i.test(h)
}

// --- Extractores --------------------------------------------------------

const QUALITY_PATTERNS = [
  // «1080p.UHD.BluRay» es un 1080p sacado de un disco 4K, no un 4K
  { regex: /\b(4k|2160p)\b|^(?!.*\b(1080|720)p).*\buhd\b/is, label: '4K' },
  { regex: /\b(1080p|fhd)\b/i, label: '1080p' },
  { regex: /\b(720p|hdtv|hd)\b/i, label: '720p' },
  { regex: /\b480p\b/i, label: '480p' },
  { regex: /\b(sd|dvdrip|cam|ts|360p)\b/i, label: 'SD' }
]

export function extractQuality (text) {
  const t = String(text || '')
  for (const q of QUALITY_PATTERNS) {
    if (q.regex.test(t)) return q.label
  }
  return 'Unknown'
}

export function extractSeeders (text) {
  const t = String(text || '')
  // Formato emoji de Torrentio (👤 152) o texto ("152 seeders")
  const emoji = t.match(/👤\s*([\d,.]+)/)
  if (emoji) return parseInt(emoji[1].replace(/[.,]/g, ''), 10) || 0
  const words = t.match(/([\d,.]+)\s*seeders?/i)
  if (words) return parseInt(words[1].replace(/[.,]/g, ''), 10) || 0
  return 0
}

export function extractSize (text) {
  const t = String(text || '')
  // 💾 2.18 GB  ó  2.1GB
  const m = t.match(/([\d.]+)\s*(TB|GB|MB|KB)/i)
  return m ? `${m[1]} ${m[2].toUpperCase()}` : 'Unknown'
}

// Bytes -> "2.18 GB" (apibay devuelve el tamaño en bytes)
export function humanSize (bytes) {
  const n = Number(bytes)
  if (!isFinite(n) || n <= 0) return 'Unknown'
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  let i = 0
  let v = n
  while (v >= 1024 && i < units.length - 1) { v /= 1024; i++ }
  return `${v.toFixed(v >= 10 || i === 0 ? 0 : 2)} ${units[i]}`
}

// Nombre/archivo del torrent = primera línea del título de Torrentio
function extractFilename (title) {
  return String(title || '').split('\n')[0].trim()
}

// --- Idioma de las fuentes (paridad con Lang.kt de la app Android) -------

export const LANGS = [
  { code: 'es-ES', label: 'Español (España)', flag: '🇪🇸', keywords: ['castellano', 'espanol', 'español', 'spanish', 'cast.', '[cast]', ' esp ', ' es '] },
  { code: 'es-LA', label: 'Español (Latino)', flag: '🇲🇽', keywords: ['latino', 'latin', ' lat ', '[lat]', 'espanol latino'] },
  { code: 'en', label: 'Inglés', flag: '🇬🇧', keywords: ['english', ' eng ', '[eng]', '.eng.', 'vose', 'v.o.s', 'subs'] },
  { code: 'multi', label: 'Multi-idioma', flag: '🌍', keywords: ['multi', 'dual'] }
]

// Banderas emoji (Torrentio las incluye en el título de cada fuente) -> código
const LANG_FLAGS = {
  '🇪🇸': 'es-ES',
  '🇲🇽': 'es-LA',
  '🇦🇷': 'es-LA',
  '🇨🇴': 'es-LA',
  '🇨🇱': 'es-LA',
  '🇵🇪': 'es-LA',
  '🇻🇪': 'es-LA',
  '🇺🇾': 'es-LA',
  '🇺🇸': 'en',
  '🇬🇧': 'en'
}

// Detecta el idioma priorizando las banderas (Torrentio); si no hay, cae a
// las palabras clave del nombre. Varias banderas distintas = "multi".
export function detectLang (text) {
  const t = String(text || '')
  const found = [...new Set(Object.keys(LANG_FLAGS).filter((f) => t.includes(f)).map((f) => LANG_FLAGS[f]))]
  if (found.length >= 2) return 'multi'
  if (found.length === 1) return found[0]
  const n = ' ' + t.toLowerCase().replace(/[._]/g, ' ') + ' '
  const multi = LANGS.find((l) => l.code === 'multi')
  if (multi.keywords.some((k) => n.includes(k))) return 'multi'
  for (const code of ['es-ES', 'es-LA', 'en']) {
    const info = LANGS.find((l) => l.code === code)
    if (info.keywords.some((k) => n.includes(k))) return code
  }
  return null
}

// --- Construcción del magnet -------------------------------------------

export function buildMagnet (infoHash, displayName, sources) {
  if (!infoHash) return null
  const params = [`xt=urn:btih:${infoHash}`]
  if (displayName) params.push(`dn=${encodeURIComponent(displayName)}`)

  const trackers = new Set(DEFAULT_TRACKERS)
  for (const s of sources || []) {
    if (typeof s === 'string' && s.startsWith('tracker:')) {
      trackers.add(s.slice('tracker:'.length))
    }
  }
  for (const tr of trackers) params.push(`tr=${encodeURIComponent(tr)}`)
  return `magnet:?${params.join('&')}`
}

// --- Motor Torrentio: procesado de streams ------------------------------

export function parseStream (stream) {
  if (!stream || !stream.infoHash) return null
  const combined = `${stream.name || ''}\n${stream.title || ''}`
  const filename = extractFilename(stream.title) || stream.name || stream.infoHash
  const quality = extractQuality(combined)
  const size = extractSize(combined)
  const seeders = extractSeeders(combined)
  const infoHash = String(stream.infoHash).toLowerCase()

  return {
    name: 'Torrentio',
    source: 'torrentio',
    title: `${quality} - ${size} - ${seeders} seeders`,
    filename,
    url: buildMagnet(infoHash, filename, stream.sources),
    infoHash,
    // Qué archivo del torrent es el capítulo (desde 0), si el buscador lo sabe
    fileIdx: Number.isInteger(stream.fileIdx) ? stream.fileIdx : null,
    quality,
    size,
    seeders,
    lang: detectLang(combined)
  }
}

export function processStreams (streams) {
  return (Array.isArray(streams) ? streams : [])
    .map(parseStream)
    .filter(Boolean)
    .sort((a, b) => b.seeders - a.seeders)
}

// --- Motor Peerflix: procesado de apibay (The Pirate Bay) ---------------
// apibay devuelve: [{ id, name, info_hash, seeders, leechers, size(bytes),
//                     category, ... }]. Sin resultados devuelve un único
// elemento centinela con info_hash a ceros.

const APIBAY_SERIES_CATS = new Set([205, 208, 212]) // TV, HD TV, UHD TV

export function parseApibay (json, type) {
  const t = normalizeType(type)
  return (Array.isArray(json) ? json : [])
    .filter((e) => e && e.info_hash && !/^0+$/.test(e.info_hash))
    .filter((e) => {
      const cat = Number(e.category) || 0
      if (cat && (cat < 200 || cat >= 300)) return false // solo categorías de vídeo
      if (!cat) return true
      return t === 'series' ? APIBAY_SERIES_CATS.has(cat) : !APIBAY_SERIES_CATS.has(cat)
    })
    .map((e) => {
      const seeders = parseInt(e.seeders, 10) || 0
      const infoHash = String(e.info_hash).toLowerCase()
      const quality = extractQuality(e.name)
      const size = humanSize(e.size)
      return {
        name: 'Peerflix',
        source: 'peerflix',
        title: `${quality} - ${size} - ${seeders} seeders`,
        filename: String(e.name || infoHash),
        url: buildMagnet(infoHash, e.name),
        infoHash,
        quality,
        size,
        seeders,
        lang: detectLang(e.name)
      }
    })
    .filter((e) => e.seeders > 0)
    .sort((a, b) => b.seeders - a.seeders)
    .slice(0, MAX_RESULTS_PER_ENGINE)
}

// --- Dedupe entre motores (gana el de más seeders) ----------------------

export function dedupeStreams (streams) {
  const map = new Map()
  for (const s of streams) {
    const prev = map.get(s.infoHash)
    if (!prev) { map.set(s.infoHash, s); continue }
    const best = s.seeders > prev.seeders ? s : prev
    map.set(s.infoHash, { ...best, fileIdx: prev.fileIdx ?? s.fileIdx ?? null, lang: best.lang || prev.lang || s.lang })
  }
  return [...map.values()].sort((a, b) => b.seeders - a.seeders)
}

// --- Errores tipados ----------------------------------------------------

export class SearchError extends Error {
  constructor (code, message, status = 400) {
    super(message)
    this.code = code
    this.status = status
  }
}

// --- fetch con timeout --------------------------------------------------

export async function fetchJson (fetchImpl, url, timeoutMs = 10000) {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), timeoutMs)
  try {
    const res = await fetchImpl(url, { signal: controller.signal })
    if (!res.ok) {
      throw new SearchError('UPSTREAM', `El servicio respondió ${res.status}`, 502)
    }
    return await res.json()
  } catch (err) {
    if (err.name === 'AbortError') {
      throw new SearchError('TIMEOUT', 'La petición tardó demasiado (timeout).', 504)
    }
    if (err instanceof SearchError) throw err
    throw new SearchError('NETWORK', 'No se pudo contactar con el servicio externo.', 502)
  } finally {
    clearTimeout(timer)
  }
}

// --- Orquestador --------------------------------------------------------

export function createSearch ({ fetchImpl, omdbKey, tmdbKey, cache, timeoutMs = 10000 } = {}) {
  const doFetch = fetchImpl || globalThis.fetch
  const store = cache || new Map()
  const TTL = 60 * 60 * 1000 // 1 hora
  const TTL_PARTIAL = 5 * 60 * 1000 // resultados parciales: 5 min

  async function fetchWithRetry (url, retries = 1) {
    try {
      return await fetchJson(doFetch, url, timeoutMs)
    } catch (err) {
      // Un timeout ya consumió su tiempo: no lo reintentamos
      if (retries > 0 && err.code !== 'TIMEOUT') return fetchWithRetry(url, retries - 1)
      throw err
    }
  }

  async function resolveViaOmdb (query, type) {
    const url = `https://www.omdbapi.com/?apikey=${encodeURIComponent(omdbKey)}` +
      `&t=${encodeURIComponent(query)}&type=${type}`
    const data = await fetchJson(doFetch, url, timeoutMs)

    if (!data || data.Response === 'False' || !data.imdbID) {
      throw new SearchError('NOT_FOUND', `No se encontró la ${type === 'series' ? 'serie' : 'película'}: "${query}".`, 404)
    }
    return { imdbId: data.imdbID, title: data.Title || query }
  }

  // Nombre -> TMDB search -> external_ids -> IMDb id (como la app Android)
  async function resolveViaTmdb (query, type) {
    const kind = type === 'series' ? 'tv' : 'movie'
    const base = 'https://api.themoviedb.org/3'
    const key = encodeURIComponent(tmdbKey)
    const found = await fetchJson(doFetch, `${base}/search/${kind}?api_key=${key}&query=${encodeURIComponent(query)}`, timeoutMs)
    const first = found && Array.isArray(found.results) ? found.results.find((r) => r && r.id) : null
    if (!first) {
      throw new SearchError('NOT_FOUND', `No se encontró la ${type === 'series' ? 'serie' : 'película'}: "${query}".`, 404)
    }
    const ext = await fetchJson(doFetch, `${base}/${kind}/${first.id}/external_ids?api_key=${key}`, timeoutMs)
    if (!ext || !/^tt\d+$/.test(ext.imdb_id || '')) {
      throw new SearchError('NOT_FOUND', `"${first.title || first.name || query}" no tiene IMDb id en TMDB.`, 404)
    }
    return { imdbId: ext.imdb_id, title: first.title || first.name || query }
  }

  async function resolveImdbId (query, type) {
    // Si ya es un IMDb ID, lo usamos directamente
    if (/^tt\d+$/i.test(query)) return { imdbId: query.toLowerCase(), title: query }

    if (!omdbKey && !tmdbKey) {
      throw new SearchError(
        'NO_KEY',
        'Falta una API key para resolver títulos. Configura OMDB_API_KEY o TMDB_API_KEY en el servidor.',
        500
      )
    }
    // OMDb primero (búsqueda por título exacto); si falla o no hay clave,
    // TMDB (que además funciona con títulos traducidos).
    if (omdbKey) {
      try {
        return await resolveViaOmdb(query, type)
      } catch (err) {
        if (!tmdbKey) throw err
      }
    }
    return resolveViaTmdb(query, type)
  }

  // Torrentio soporta series con formato imdbId:season:episode
  async function searchTorrentio (query, type, season, episode) {
    const { imdbId, title } = await resolveImdbId(query, type)
    let streamId = imdbId
    if (type === 'series' && season != null) {
      streamId = `${imdbId}:${season}:${episode != null ? episode : 1}`
    }
    const url = `https://torrentio.strem.fun/stream/${type}/${streamId}.json`
    const data = await fetchJson(doFetch, url, timeoutMs)
    return { imdbId, title, streams: processStreams(data && data.streams) }
  }

  async function searchPeerflix (query, type, season, episode) {
    // Para series, afinamos la query con SxxExx si hay temporada/episodio.
    let q = query
    if (type === 'series' && season != null) {
      const s = String(season).padStart(2, '0')
      q += episode != null ? ` S${s}E${String(episode).padStart(2, '0')}` : ` S${s}`
    }
    // Fuentes de scrapers públicos. torrentapi.org (RARBG) cerró en 2023 y
    // torrentdownloads no tiene API JSON estable; la lista queda extensible
    // con apibay (The Pirate Bay) como fuente fiable.
    const sources = [
      `https://apibay.org/q.php?q=${encodeURIComponent(q)}`
    ]
    const settled = await Promise.allSettled(sources.map((u) => fetchWithRetry(u)))
    const streams = settled
      .filter((r) => r.status === 'fulfilled')
      .flatMap((r) => parseApibay(r.value, type))
    if (!streams.length && settled.length && settled.every((r) => r.status === 'rejected')) {
      throw settled[0].reason
    }
    return { streams }
  }

  function cacheSet (key, value, ttl) {
    // Cap sencillo tipo LRU: al superar el máximo, expulsa la entrada más antigua
    if (store.size >= MAX_CACHE_ENTRIES) {
      const oldest = store.keys().next().value
      if (oldest !== undefined) store.delete(oldest)
    }
    store.set(key, { expires: Date.now() + ttl, data: value })
  }

  async function search (rawQuery, rawType, rawSource, opts = {}) {
    const query = sanitizeQuery(rawQuery)
    const type = normalizeType(rawType)
    const source = normalizeSource(rawSource)
    const season = type === 'series' ? normalizeInt(opts.season) : null
    const episode = type === 'series' ? normalizeInt(opts.episode) : null
    if (!query) {
      throw new SearchError('EMPTY', 'La búsqueda no puede estar vacía.', 400)
    }

    const cacheKey = `${source}:${type}:${season}:${episode}:${query.toLowerCase()}`
    const hit = store.get(cacheKey)
    if (hit && hit.expires > Date.now()) {
      return { ...hit.data, cached: true }
    }

    // Lanza los motores seleccionados en paralelo; si uno falla, los
    // resultados del otro sobreviven (con un aviso).
    const engines = []
    if (source === 'torrentio' || source === 'all') {
      engines.push({ name: 'torrentio', run: () => searchTorrentio(query, type, season, episode) })
    }
    if (source === 'peerflix' || source === 'all') {
      engines.push({ name: 'peerflix', run: () => searchPeerflix(query, type, season, episode) })
    }

    const settled = await Promise.allSettled(engines.map((e) => e.run()))

    let imdbId = null
    let title = null
    const warnings = []
    const streams = []
    settled.forEach((r, i) => {
      if (r.status === 'fulfilled') {
        streams.push(...r.value.streams)
        if (r.value.imdbId) { imdbId = r.value.imdbId; title = r.value.title }
      } else {
        warnings.push(`${engines[i].name}: ${r.reason.message}`)
      }
    })

    // Todos los motores fallaron: propaga el error más informativo
    if (warnings.length === engines.length) {
      const best = settled.find((r) => r.reason instanceof SearchError)
      throw (best && best.reason) || settled[0].reason
    }

    const result = {
      success: true,
      imdbId,
      title: title || query,
      type,
      source,
      season,
      episode,
      // Los buscadores devuelven a veces OTRO capítulo suelto; si Torrentio dice qué
      // archivo es, se le cree.
      streams: dedupeStreams(season && episode
        ? streams.filter((s) => s.fileIdx != null || fits(s.filename, season, episode))
        : streams).slice(0, MAX_RESULTS_TOTAL),
      ...(warnings.length ? { warnings } : {})
    }
    cacheSet(cacheKey, result, warnings.length ? TTL_PARTIAL : TTL)
    return result
  }

  return { search, resolveImdbId, cache: store }
}
