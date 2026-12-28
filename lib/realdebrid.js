// Cliente de Real-Debrid (https://api.real-debrid.com). El token es POR
// CUENTA: lo guarda el servidor en userdata (nivel account) y jamás sale
// al navegador. Flujo de streaming: addMagnet -> selectFiles -> poll hasta
// "downloaded" -> unrestrict del enlace -> URL HTTPS directa reproducible.

import { choose, isArchive, isVideo, videos } from './packs.js'

const API = 'https://api.real-debrid.com/rest/1.0'

export class RdError extends Error {
  constructor (code, message, status = 502) {
    super(message)
    this.code = code
    this.status = status
  }
}

const DEAD = ['magnet_error', 'error', 'virus', 'dead']
const COMPRESSED = 'Este enlace viene comprimido (.rar o .zip) y no se puede ver directamente. Prueba otro.'
const NO_VIDEO = 'Este enlace no trae ningún vídeo.'

export function createRealDebrid ({ fetchImpl, pollMs = 1500, pollTries = 10 } = {}) {
  const doFetch = fetchImpl || globalThis.fetch

  async function rd (token, method, path, form) {
    const res = await doFetch(API + path, {
      method,
      headers: {
        Authorization: `Bearer ${token}`,
        ...(form ? { 'Content-Type': 'application/x-www-form-urlencoded' } : {})
      },
      body: form ? new URLSearchParams(form).toString() : undefined
    })
    if (res.status === 401) throw new RdError('BAD_TOKEN', 'Token de Real-Debrid inválido o caducado.', 401)
    if (res.status === 403) throw new RdError('NO_PREMIUM', 'La cuenta de Real-Debrid no es premium o está bloqueada.', 403)
    if (!res.ok && res.status !== 204) {
      let detail = ''
      try { detail = (await res.json()).error || '' } catch {}
      throw new RdError('RD_ERROR', `Real-Debrid respondió ${res.status}${detail ? ': ' + detail : ''}.`)
    }
    if (res.status === 204) return null
    try { return await res.json() } catch { return null }
  }

  // Valida el token y devuelve datos básicos de la cuenta
  async function getUser (token) {
    const u = await rd(token, 'GET', '/user')
    return { username: u.username, premium: u.type === 'premium', expiration: u.expiration }
  }

  const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

  const hashOf = (magnet) => (/btih:([a-z0-9]+)/i.exec(magnet)?.[1] || magnet).toLowerCase()
  const filesOf = (info) => (info.files || []).map((f) => ({
    id: f.id, path: String(f.path || ''), bytes: f.bytes || 0, selected: f.selected === undefined || f.selected === 1
  }))
  const known = new Map() // token|hash[#archivo] -> id: no repetir torrents en la cuenta

  // El mismo torrent, si ya está en la cuenta
  async function existing (token, hash) {
    try {
      const l = (await rd(token, 'GET', '/torrents?limit=100')) || []
      const same = l.filter((t) => String(t.hash).toLowerCase() === hash && !DEAD.includes(t.status))
      return (same.find((t) => t.status === 'downloaded') || same[0])?.id || null
    } catch (err) {
      if (err.code === 'BAD_TOKEN' || err.code === 'NO_PREMIUM') throw err
      return null
    }
  }

  async function add (token, magnet) {
    const id = (await rd(token, 'POST', '/torrents/addMagnet', { magnet }))?.id
    if (!id) throw new RdError('ADD_FAILED', 'Real-Debrid no aceptó el enlace.')
    return id
  }

  // Espera a que esté listo, marcando los archivos cuando RD lo pida:
  // solo `only`, o todos los vídeos.
  async function settle (token, id, only) {
    let info = await rd(token, 'GET', `/torrents/info/${id}`)
    let marked = false
    for (let i = 0; i < pollTries && info.status !== 'downloaded'; i++) {
      if (DEAD.includes(info.status)) {
        throw new RdError('RD_TORRENT_ERROR', info.status === 'dead'
          ? 'Nadie está compartiendo este enlace. Prueba otro.'
          : 'Real-Debrid no ha podido con este enlace. Prueba otro.')
      }
      if (info.status === 'waiting_files_selection' && !marked) {
        const files = filesOf(info)
        const vids = videos(files)
        if (!vids.length) {
          await rd(token, 'DELETE', `/torrents/delete/${id}`).catch(() => {})
          throw new RdError('NO_VIDEO', files.some((f) => isArchive(f.path)) ? COMPRESSED : NO_VIDEO, 422)
        }
        await rd(token, 'POST', `/torrents/selectFiles/${id}`, { files: only ? String(only) : vids.map((f) => f.id).join(',') })
        marked = true
      } else {
        await sleep(pollMs)
      }
      info = await rd(token, 'GET', `/torrents/info/${id}`)
    }
    return info
  }

  const waiting = (info) => ({ ready: false, status: info.status, progress: info.progress || 0 })

  async function unrestrict (token, link) {
    const un = await rd(token, 'POST', '/unrestrict/link', { link })
    if (!un || !un.download) throw new RdError('UNRESTRICT_FAILED', 'No se pudo generar el enlace directo.')
    return { ready: true, url: un.download, filename: un.filename || 'video' }
  }
  const packed = (o) => isArchive(o.filename) || isArchive(o.url.split('?')[0])

  // Real-Debrid, con varios archivos marcados, a veces los mete en un .rar. En vez
  // de bajarlo y descomprimirlo, se le vuelve a pedir SOLO el archivo que toca:
  // así lo da suelto y se ve al momento.
  async function alone (token, magnet, fileId) {
    const key = `${token}|${hashOf(magnet)}#${fileId}`
    const id = known.get(key) || await add(token, magnet)
    known.set(key, id)
    const info = await settle(token, id, fileId).catch((err) => { known.delete(key); throw err })
    if (info.status !== 'downloaded') return waiting(info)
    if (!info.links?.length) throw new RdError('NO_LINKS', 'Real-Debrid no devolvió enlaces.')
    const out = await unrestrict(token, info.links[0])
    if (packed(out)) throw new RdError('COMPRESSED', COMPRESSED, 422)
    return out
  }

  // magnet -> URL directa del vídeo pedido. Devuelve una de tres cosas:
  //   { ready: true, url, filename }
  //   { ready: false, status, progress }   RD aún lo está bajando
  //   { ready: false, pick: [{ id, name, bytes }] }   hay varios y no está claro
  // opts: { fileIdx, season, episode } del buscador, o { fileId } ya elegido.
  async function streamMagnet (token, magnet, opts = {}) {
    if (opts.fileId) return alone(token, magnet, opts.fileId)
    const hash = hashOf(magnet)
    const key = `${token}|${hash}`
    const id = known.get(key) || await existing(token, hash) || await add(token, magnet)
    known.set(key, id)
    const info = await settle(token, id).catch((err) => { known.delete(key); throw err })
    if (info.status !== 'downloaded') return waiting(info)

    const files = filesOf(info)
    const links = info.links || []
    // RD da los enlaces en el orden de los archivos marcados; si no cuadran, es que
    // los ha comprimido.
    const sel = files.filter((f) => f.selected)
    if (!files.length && links.length) return { ...(await unrestrict(token, links[0])) }
    const linkOf = (f) => (links.length === sel.length ? links[sel.findIndex((x) => x.id === f.id)] : null)

    const c = choose(files, opts)
    if (c.compressed || c.nothing) throw new RdError('NO_VIDEO', c.compressed ? COMPRESSED : NO_VIDEO, 422)
    if (c.ask) return { ready: false, pick: c.ask.map((f) => ({ id: f.id, name: f.path.replace(/^\/+/, ''), bytes: f.bytes })) }
    const link = linkOf(c.file)
    if (link && isVideo(c.file.path)) {
      const out = await unrestrict(token, link)
      if (!packed(out)) return out
    }
    return alone(token, magnet, c.file.id)
  }

  return { getUser, streamMagnet }
}
