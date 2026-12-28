// Qué vídeo aguanta cada conexión. Las mismas reglas que Speed.kt (Android) y
// escritorio/nucleo/velocidad.py.
//
// Lo que necesita un vídeo es su tamaño entre lo que dura; no la resolución. Hay
// 1080p de 2 GB que van con cualquier wifi y otros de 30 GB que piden fibra.

/** Un vídeo no gasta siempre lo mismo y el wifi tampoco: hace falta aire. */
export const MARGIN = 1.4

// Lo que suele pedir cada calidad, en Mbps, para cuando no se sabe el tamaño
const TYPICAL = { '4K': 25, '1080p': 8, '720p': 4, '480p': 2, SD: 2 }
const typical = (q) => TYPICAL[q] || 5

const UNITS = { KB: 1024, MB: 1024 ** 2, GB: 1024 ** 3, TB: 1024 ** 4 }
export function bytesOf (size) {
  const m = String(size || '').match(/([\d.]+)\s*(TB|GB|MB|KB)/i)
  return m ? parseFloat(m[1]) * UNITS[m[2].toUpperCase()] : 0
}

/** Megabits por segundo que pide un enlace. minutes = lo que dura; 0 = no se sabe. */
export function need (s, minutes) {
  const bytes = bytesOf(s.size)
  if (!bytes || !minutes || s.pack) return typical(s.quality)
  const m = bytes * 8 / (minutes * 60) / 1e6
  // Fuera de lo normal es que el tamaño es el del pack entero, o está mal
  return m < 0.3 || m > (s.quality === '4K' ? 110 : 45) ? typical(s.quality) : m
}

export const fits = (n, speed) => n * MARGIN <= speed

/** La calidad que irá bien, para decirlo. */
export const best = (speed) => ['4K', '1080p', '720p'].find((q) => fits(typical(q), speed)) || '480p'

export const text = (mbps) => (mbps < 10 ? mbps.toFixed(1).replace('.', ',') : Math.round(mbps)) + ' Mbps'

/** Puntos de más para lo que va por cualquier wifi, y para lo que va sobrado. */
export const bonus = (n, speed) => (n <= 12 ? 10 : 0) + (speed && n * 3 <= speed ? 15 : 0)

const CAM = /\b(cam|camrip|hdcam|telesync|hdts|screener|telecine)\b/i

/**
 * De la lista ya ordenada, dentro de CADA idioma pone delante lo que la conexión
 * aguanta y detrás lo que no, de menos a más pesado. No mezcla idiomas.
 */
export function order (sorted, minutes, speed) {
  const queues = new Map()
  for (const lang of new Set(sorted.map((s) => s.lang))) {
    const l = sorted.filter((s) => s.lang === lang)
    const cam = l.filter((s) => CAM.test(s.name || ''))
    const good = l.filter((s) => !cam.includes(s))
    const heavy = good.filter((s) => !fits(need(s, minutes), speed))
    heavy.sort((a, b) => need(a, minutes) - need(b, minutes))
    queues.set(lang, [...good.filter((s) => !heavy.includes(s)), ...heavy, ...cam])
  }
  return sorted.map((s) => queues.get(s.lang).shift())
}

const TEST_URL = 'https://speed.cloudflare.com/__down?bytes=40000000'
const RUN_MS = 2200
const WARM_MS = 400

/** Mide bajando un par de segundos. Devuelve Mbps, o null si no se ha podido. */
export async function measure (fetchImpl = fetch) {
  const ctl = new AbortController()
  const stop = setTimeout(() => ctl.abort(), 9000)
  try {
    const res = await fetchImpl(TEST_URL, { signal: ctl.signal, cache: 'no-store', credentials: 'omit' })
    if (!res.ok) return null
    const r = res.body.getReader()
    const t0 = performance.now()
    let all = 0; let warmAt = 0; let warmBytes = 0; let now = t0
    while (now - t0 < RUN_MS) {
      const { done, value } = await r.read()
      if (done) break
      all += value.length
      now = performance.now()
      if (!warmAt && now - t0 >= WARM_MS) { warmAt = now; warmBytes = all }
    }
    const fromWarm = warmAt && now - warmAt > 300
    const ms = fromWarm ? now - warmAt : now - t0
    const bytes = fromWarm ? all - warmBytes : all
    return bytes < 20000 || ms <= 0 ? null : bytes * 8 / ms / 1000
  } catch { return null } finally { clearTimeout(stop); ctl.abort() }
}
