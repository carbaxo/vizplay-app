// Descargas a disco de enlaces directos de Real-Debrid (paridad con la app
// Android). Mantiene un registro persistente en JSON y descarga por HTTP con
// reanudación mediante Range. El fetch se inyecta para poder testear sin red.

import fs from 'fs'
import path from 'path'
import crypto from 'crypto'
import { Readable } from 'stream'
import { pipeline } from 'stream/promises'

// Nombre de archivo seguro en Windows/Linux
export function sanitizeFilename (name) {
  const clean = String(name || 'video')
    .replace(/[<>:"/\\|?*\x00-\x1f]/g, '_')
    .replace(/^\.+/, '_')
    .trim()
    .slice(0, 180)
  return clean || 'video'
}

export function createRdDownloads ({ file, fetchImpl } = {}) {
  const doFetch = fetchImpl || globalThis.fetch
  let data = []
  try {
    const parsed = JSON.parse(fs.readFileSync(file, 'utf8'))
    if (Array.isArray(parsed)) data = parsed
  } catch {
    // fichero inexistente o corrupto -> empezamos vacío
  }

  // Las que quedaron a medias en el último apagado se marcan interrumpidas;
  // se reanudan bajo demanda (el enlace RD puede haber caducado y entonces
  // hay que regenerarlo con el magnet).
  for (const e of data) {
    if (e.status === 'downloading' || e.status === 'starting') {
      e.status = 'interrupted'
    }
  }

  const controllers = new Map() // id -> AbortController

  let timer = null
  function writeNow () {
    clearTimeout(timer)
    timer = null
    try {
      fs.mkdirSync(path.dirname(file), { recursive: true })
      fs.writeFileSync(file + '.tmp', JSON.stringify(data, null, 2))
      fs.renameSync(file + '.tmp', file)
    } catch (err) {
      console.error('[rd-downloads] no se pudo guardar:', err.message)
    }
  }
  function persist () {
    clearTimeout(timer)
    timer = setTimeout(writeNow, 400)
    if (timer.unref) timer.unref()
  }

  // Descarga (o reanuda) el archivo de una entrada
  async function run (entry) {
    if (controllers.has(entry.id)) return // ya está descargando
    const ctrl = new AbortController()
    controllers.set(entry.id, ctrl)
    entry.status = 'starting'
    entry.error = null
    persist()
    try {
      let start = 0
      try { start = fs.statSync(entry.path).size } catch {}
      const res = await doFetch(entry.url, {
        headers: start > 0 ? { Range: `bytes=${start}-` } : {},
        signal: ctrl.signal
      })
      if (res.status === 416) {
        // El servidor dice que ya no queda rango: la descarga estaba completa
        entry.downloaded = start
        entry.size = entry.size || start
        entry.status = 'done'
        return
      }
      if (!res.ok || !res.body) throw new Error(`el servidor respondió ${res.status}`)
      const resumed = res.status === 206 && start > 0
      const len = Number(res.headers.get('content-length') || 0)
      if (len) entry.size = len + (resumed ? start : 0)
      entry.downloaded = resumed ? start : 0
      entry.status = 'downloading'
      persist()
      const body = Readable.fromWeb(res.body)
      let lastPersist = Date.now()
      body.on('data', (chunk) => {
        entry.downloaded += chunk.length
        if (Date.now() - lastPersist > 3000) { lastPersist = Date.now(); persist() }
      })
      await pipeline(body, fs.createWriteStream(entry.path, resumed ? { flags: 'a' } : {}))
      entry.status = 'done'
      if (!entry.size) entry.size = entry.downloaded
    } catch (err) {
      if (ctrl.signal.aborted) {
        // pausada o eliminada: el estado ya lo puso quien abortó
        if (entry.status === 'downloading' || entry.status === 'starting') entry.status = 'interrupted'
      } else {
        entry.status = 'error'
        entry.error = err.message
      }
    } finally {
      controllers.delete(entry.id)
      persist()
    }
  }

  // Registra y arranca una descarga nueva. Si ya existe una del mismo usuario
  // con el mismo magnet/nombre no la duplica: la reanuda.
  function add ({ userId, url, filename, magnet, pick, dir, title }) {
    const name = sanitizeFilename(filename)
    const existing = data.find((e) => e.userId === userId &&
      // De un mismo pack se pueden bajar varios capítulos: no basta con el magnet
      e.name === name && (!magnet || !e.magnet || e.magnet === magnet))
    if (existing) {
      existing.url = url // enlace fresco recién generado
      if (existing.status !== 'done') run(existing)
      return { ...existing }
    }
    // No pisar un archivo de otra descarga distinta
    let dest = path.join(dir, name)
    if (data.some((e) => e.path === dest) || fs.existsSync(dest)) {
      const e = path.extname(name)
      dest = path.join(dir, `${path.basename(name, e)}-${Date.now().toString(36)}${e}`)
    }
    const entry = {
      id: crypto.randomUUID(),
      userId,
      name,
      magnet: magnet || null,
      // Qué archivo del pack es, para regenerar el enlace del MISMO al reanudar
      pick: pick || null,
      // Título al que pertenece (tmdbId/type/season/episode), para poder
      // guardar el progreso al reproducir el archivo ya descargado.
      title: title || null,
      url,
      path: dest,
      size: 0,
      downloaded: 0,
      status: 'starting',
      error: null,
      addedAt: new Date().toISOString()
    }
    data.push(entry)
    persist()
    run(entry)
    return { ...entry }
  }

  function get (id, userId) {
    return data.find((e) => e.id === id && e.userId === userId) || null
  }

  // Vista pública (sin el enlace directo ni el magnet)
  function toPublic (e) {
    return {
      id: e.id,
      name: e.name,
      size: e.size,
      downloaded: e.downloaded,
      status: e.status,
      error: e.error,
      title: e.title || null,
      addedAt: e.addedAt,
      canRetry: e.status === 'error' || e.status === 'interrupted'
    }
  }

  function listFor (userId) {
    return data.filter((e) => e.userId === userId).map(toPublic)
  }

  // Reanuda una descarga (opcionalmente con un enlace regenerado)
  function resume (id, userId, freshUrl) {
    const entry = get(id, userId)
    if (!entry) return null
    if (freshUrl) entry.url = freshUrl
    if (entry.status !== 'done') run(entry)
    return toPublic(entry)
  }

  function remove (id, userId, deleteFile) {
    const entry = get(id, userId)
    if (!entry) return false
    const ctrl = controllers.get(id)
    entry.status = 'removed'
    if (ctrl) ctrl.abort()
    data = data.filter((e) => e !== entry)
    if (deleteFile) fs.unlink(entry.path, () => {})
    persist()
    return true
  }

  function flush () { writeNow() }

  return { add, get, toPublic, listFor, resume, remove, flush }
}
