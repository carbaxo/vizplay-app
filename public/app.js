// ===================== Config / API =====================
// API_BASE permite alojar el frontend en GitHub Pages apuntando a un backend
// Node en otro dominio. Se define en public/config.js (window.TCV_API_BASE)
// o en localStorage; por defecto, mismo origen ('').
const API_BASE = (window.TCV_API_BASE || localStorage.getItem('tcv_api_base') || '').replace(/\/$/, '')
// Todas las llamadas llevan el perfil activo en la cabecera x-profile
const api = (path, opts = {}) => fetch(API_BASE + path, {
  credentials: 'include',
  ...opts,
  headers: {
    ...(ACTIVE_PROFILE ? { 'x-profile': ACTIVE_PROFILE.id } : {}),
    ...(opts.headers || {})
  }
})

let CONFIG = { search: false, catalogs: false, allowRegistration: true }
let CURRENT_USER = null
let LAST_RESULTS = []
let LAST_WHERE = {}
let QUALITY_FILTER = 'all'
let CATALOG_TYPE = 'movie'
let pollTimer = null

// Estado por usuario sincronizado con el servidor (favoritos, progreso, ajustes)
let MY = { favorites: [], progress: [], settings: {} }
let FAV_IDS = new Set()
let LAST_CATALOGS = []

// Perfiles de la cuenta y contexto de navegación
let PROFILES = []
let ACTIVE_PROFILE = null
let RD = { configured: false }
let RD_DOWNLOADS = [] // descargas a disco vía Real-Debrid
let SEARCH_CONTEXT = null // { wid: 'movie:123', title } del póster clicado
const KIDS = () => !!(ACTIVE_PROFILE && ACTIVE_PROFILE.kids)
// Reglas de lo visto, compartidas con el servidor y con la app (history.js)
let H = null
const historyReady = import('./history.js').then((m) => { H = m })
// Velocidad de internet: decide qué enlace se pone (speed.js)
let SP = null
import('./speed.js').then((m) => { SP = m }).catch(() => {})
let SPEED = null // { mbps, at }
let speedJob = null
// Películas vistas (wid = 'movie:123'). Una serie no se marca entera por haber
// visto un capítulo: eso se ve capítulo a capítulo en su ficha.
const watchedWids = () => new Set(MY.progress.filter((p) => p.watched && p.type !== 'series').map((p) => p.titleId))

// ===================== Firebase (Google + Firestore) =====================
// El SDK se sirve autoalojado desde /vendor. Si no hay configuración
// (window.TCV_FIREBASE) la app funciona igual con cuentas locales.
let FB = null // { auth, db }

function initFirebase () {
  if (!window.TCV_FIREBASE || typeof firebase === 'undefined') return
  try {
    firebase.initializeApp(window.TCV_FIREBASE)
    FB = { auth: firebase.auth(), db: firebase.firestore() }
    $('login-alt').classList.remove('hidden')
  } catch (err) {
    console.error('[firebase] init:', err)
  }
}

// Espera a que Firebase restaure (o no) la sesión guardada
function fbUserReady () {
  return new Promise((resolve) => {
    if (!FB) return resolve(null)
    const off = FB.auth.onAuthStateChanged((u) => { off(); resolve(u) })
  })
}

// --- Sincronización del estado con Firestore ---
// Documento por usuario: { profiles: [...], states: { [profileId]: {favorites, progress, settings} } }
let cloudRef = null
let CLOUD_DOC = null

// Lee el documento del usuario (perfiles + estados de todos los perfiles)
async function connectCloudDoc () {
  cloudRef = null
  CLOUD_DOC = null
  if (!FB) return
  const fbUser = await fbUserReady()
  if (!fbUser) return // sesión local sin Google: solo almacenamiento local
  cloudRef = FB.db.collection('users').doc(fbUser.uid)
  try {
    const snap = await cloudRef.get()
    if (snap.exists) {
      CLOUD_DOC = snap.data() || {}
      // Migración del formato antiguo (estado sin perfiles en la raíz)
      if (Array.isArray(CLOUD_DOC.favorites) || CLOUD_DOC.progress || (CLOUD_DOC.settings && !CLOUD_DOC.states)) {
        CLOUD_DOC = {
          profiles: [],
          states: {
            default: {
              favorites: CLOUD_DOC.favorites || [],
              progress: CLOUD_DOC.progress || [],
              settings: CLOUD_DOC.settings || {}
            }
          }
        }
      }
      if (Array.isArray(CLOUD_DOC.profiles) && CLOUD_DOC.profiles.length) {
        PROFILES = CLOUD_DOC.profiles
      }
    }
  } catch (err) {
    console.error('[cloud] lectura:', err)
  }
}

// Al elegir perfil se JUNTA lo de aquí con lo de la nube. Antes ganaba la nube
// entera y lo visto sin conexión se perdía.
function adoptCloudState () {
  if (!cloudRef || !ACTIVE_PROFILE) return
  const s = CLOUD_DOC && CLOUD_DOC.states && CLOUD_DOC.states[ACTIVE_PROFILE.id]
  const local = MY.progress
  if (s) {
    const cloud = Array.isArray(s.progress) ? s.progress : []
    MY = {
      favorites: Array.isArray(s.favorites) ? s.favorites : [],
      progress: H.merge(local, cloud),
      settings: s.settings && typeof s.settings === 'object' ? s.settings : {}
    }
    FAV_IDS = new Set(MY.favorites.map((f) => f.id))
    if (cloud.length) pushLocal(cloud)
    const have = new Map(cloud.map((p) => [p.key, p.updatedAt || '']))
    const missing = local.filter((p) => (p.updatedAt || '') > (have.get(p.key) || ''))
    if (missing.length) cloudEdit((st) => ({ progress: H.merge(st.progress, missing) }))
  } else {
    // Primer aparato con este perfil: sube lo que hay aquí
    const mine = MY
    cloudEdit(() => ({ favorites: mine.favorites, progress: mine.progress, settings: mine.settings }))
  }
}

// Cambia ALGO del perfil activo en la nube, partiendo de lo que haya en ese
// momento. Antes se subía el documento entero tal como se leyó al arrancar, y
// eso borraba lo que se hubiera visto entretanto en el móvil o en la tele.
function cloudEdit (change) {
  if (!cloudRef || !ACTIVE_PROFILE) return
  const ref = cloudRef
  const pid = ACTIVE_PROFILE.id
  FB.db.runTransaction(async (tx) => {
    const snap = await tx.get(ref)
    const st = ((snap.data() || {}).states || {})[pid] || {}
    const patch = change({ favorites: st.favorites || [], progress: st.progress || [], settings: st.settings || {} })
    tx.set(ref, { states: { [pid]: patch }, updatedAt: new Date().toISOString() }, { merge: true })
  }).catch((err) => console.error('[cloud] guardado:', err))
}

// La lista de perfiles (al crear, borrar o cambiar uno)
function cloudSaveProfiles () {
  if (!cloudRef) return
  cloudRef.set({ profiles: PROFILES, updatedAt: new Date().toISOString() }, { merge: true })
    .catch((err) => console.error('[cloud] perfiles:', err))
}

const pushLocal = (entries) => api('/api/me/progress', {
  method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ entries })
}).catch(() => {})

// Apunta entradas de lo visto: aquí, en el servidor y en la nube.
function saveEntries (entries) {
  MY.progress = H.merge(entries, MY.progress)
  pushLocal(entries)
  cloudEdit((st) => ({ progress: H.merge(st.progress, entries) }))
  renderContinueRow()
}

// --- Token de Real-Debrid compartido entre dispositivos (account.rdToken) ---
// Mismo campo que usa la app Android: users/{uid}.account.rdToken
function cloudSaveRdToken (token) {
  if (!cloudRef) return
  const value = token || firebase.firestore.FieldValue.delete()
  cloudRef.set({ account: { rdToken: value } }, { merge: true })
    .catch((err) => console.error('[cloud] rdToken:', err))
}

// Si la nube tiene un token RD (p. ej. conectado desde el móvil) y este
// servidor aún no, lo adopta automáticamente.
async function adoptCloudRdToken () {
  const token = CLOUD_DOC && CLOUD_DOC.account && CLOUD_DOC.account.rdToken
  if (!cloudRef || !token || typeof token !== 'string') return
  try {
    const st = await api('/api/rd/status').then((r) => (r.ok ? r.json() : null))
    if (!st || st.configured) return
    const res = await api('/api/rd/token', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token })
    })
    if (res.ok) {
      RD = await res.json()
      renderRdConfig()
      toast('⚡ Real-Debrid conectado (sincronizado desde tu cuenta).')
    }
  } catch {}
}

// ===================== Utilidades =====================
function fmtBytes (bytes) {
  if (!bytes || bytes < 0) return '0 B'
  const units = ['B', 'KB', 'MB', 'GB', 'TB']
  let i = 0; let n = bytes
  while (n >= 1024 && i < units.length - 1) { n /= 1024; i++ }
  return `${n.toFixed(n >= 10 || i === 0 ? 0 : 1)} ${units[i]}`
}
// Segundos -> "1:23:45" o "23:45"
function fmtTime (s) {
  s = Math.max(0, Math.round(s || 0))
  const h = Math.floor(s / 3600)
  const m = Math.floor((s % 3600) / 60)
  const sec = String(s % 60).padStart(2, '0')
  return h ? `${h}:${String(m).padStart(2, '0')}:${sec}` : `${m}:${sec}`
}
function escapeHtml (str) {
  return String(str)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;')
}
function $ (id) { return document.getElementById(id) }

// ===================== Navegación (sidebar) =====================
const VIEW_TITLES = { discover: 'Inicio', search: 'Buscar', favorites: 'Biblioteca', downloads: 'Descargas', settings: 'Ajustes', detail: 'Detalle', browse: 'Explorar' }
let CURRENT_VIEW = 'discover'

function switchView (view) {
  CURRENT_VIEW = view
  document.querySelectorAll('.nav-item').forEach((b) => b.classList.toggle('active', b.dataset.view === view))
  document.querySelectorAll('.view').forEach((v) => v.classList.toggle('hidden', v.id !== 'view-' + view))
  $('view-title').textContent = VIEW_TITLES[view] || ''
  if (view === 'favorites') renderFavoritesView()
  window.scrollTo({ top: 0 })
}
document.querySelectorAll('.nav-item').forEach((b) => b.addEventListener('click', () => switchView(b.dataset.view)))

// ===================== Toasts =====================
function toast (msg, isError = false) {
  const el = document.createElement('div')
  el.className = 'toast' + (isError ? ' error' : '')
  el.textContent = msg
  $('toasts').appendChild(el)
  requestAnimationFrame(() => el.classList.add('show'))
  setTimeout(() => {
    el.classList.remove('show')
    setTimeout(() => el.remove(), 300)
  }, 3200)
}

// ===================== Autenticación =====================
const loginView = $('login-view')
const appView = $('app-view')

async function checkSession () {
  try {
    const res = await api('/api/auth/me')
    if (res.ok) {
      const { user } = await res.json()
      onLoggedIn(user)
      return
    }
    // Un backend real responde 401 aquí; un 404 significa que detrás de este
    // origen no hay backend (p.ej. frontend en GitHub Pages sin configurar).
    if (res.status === 404) backendMissing()
  } catch {
    backendMissing()
  }
  showLogin()
}

function backendMissing () {
  const st = $('login-status')
  st.classList.add('error')
  st.textContent = API_BASE
    ? `No hay conexión con el servidor (${API_BASE}). Comprueba que está encendido y accesible.`
    : 'No hay conexión con el backend. Pulsa "Conectar a un servidor" para indicar su dirección.'
}

// Configuración de la URL del backend (para el cliente de escritorio/Android
// que apunta a un servidor remoto). Se guarda en localStorage y recarga.
$('server-config-btn').addEventListener('click', () => {
  const current = localStorage.getItem('tcv_api_base') || API_BASE || ''
  const url = prompt('Dirección del servidor (déjalo vacío para usar este mismo sitio):\n\nEj.: http://192.168.1.50:3000', current)
  if (url === null) return
  const clean = url.trim().replace(/\/$/, '')
  if (clean) localStorage.setItem('tcv_api_base', clean)
  else localStorage.removeItem('tcv_api_base')
  location.reload()
})

function showLogin () {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = null }
  appView.classList.add('hidden')
  loginView.classList.remove('hidden')
}

async function onLoggedIn (user) {
  CURRENT_USER = user
  loginView.classList.add('hidden')
  $('user-name').textContent = user.username
  $('user-avatar').textContent = (user.username || '?').charAt(0).toUpperCase()
  await Promise.all([loadConfig(), historyReady])
  // Perfiles: primero la nube (si hay sesión Google), después el servidor local
  await connectCloudDoc()
  adoptCloudRdToken() // en segundo plano: adopta el token RD guardado en la nube
  if (!PROFILES.length) await loadProfilesLocal()
  syncProfilesToLocal()
  const savedId = localStorage.getItem('tcv_profile_' + user.id)
  const saved = PROFILES.find((p) => p.id === savedId)
  if (saved) selectProfile(saved)
  else if (PROFILES.length === 1) selectProfile(PROFILES[0])
  else showProfilePicker()
}

// ===================== Perfiles =====================
// Contenido de un avatar: imagen (data-URL/https) o emoji/inicial
function avatarInner (p) {
  const av = (p && p.avatar) || (p && p.kids ? '🧒' : ((p && p.name) || '?').charAt(0).toUpperCase())
  if (typeof av === 'string' && (av.startsWith('data:image/') || av.startsWith('https://'))) {
    return `<img class="avatar-img" src="${escapeHtml(av)}" alt="" />`
  }
  return escapeHtml(av)
}

async function loadProfilesLocal () {
  try {
    const res = await api('/api/me/profiles')
    if (res.ok) PROFILES = (await res.json()).profiles || []
  } catch {}
}

// Crea en el servidor local los perfiles que solo existen en la nube
// (conservando su id) para que el estado local use los mismos buckets.
function syncProfilesToLocal () {
  api('/api/me/profiles').then((r) => r.ok ? r.json() : { profiles: [] }).then(({ profiles }) => {
    const localIds = new Set((profiles || []).map((p) => p.id))
    for (const p of PROFILES) {
      if (!localIds.has(p.id)) {
        api('/api/me/profiles', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ id: p.id, name: p.name, kids: p.kids, avatar: p.avatar })
        }).catch(() => {})
      }
    }
  }).catch(() => {})
}

async function selectProfile (profile) {
  ACTIVE_PROFILE = profile
  localStorage.setItem('tcv_profile_' + CURRENT_USER.id, profile.id)
  hideProfilePicker()
  appView.classList.remove('hidden')
  $('user-name').textContent = `${CURRENT_USER.username} · ${profile.name}`
  $('user-avatar').innerHTML = avatarInner(profile)
  applyKidsMode()
  await loadMyState()
  adoptCloudState()
  applySettings()
  renderMyList()
  loadContinueEpisodes()
  renderFavoritesView()
  switchView(CONFIG.catalogs ? 'discover' : (KIDS() ? 'downloads' : 'search'))
  render()
  // Sin torrents locales lo único que cambia es el progreso de las descargas
  // de RD, así que no hace falta refrescar cada segundo.
  if (!pollTimer) pollTimer = setInterval(render, 2500)
  if (CONFIG.catalogs) { loadCatalogs(); loadRecommendations(); loadGenres() }
  if (!KIDS()) { loadRdStatus(); loadServerDirs() }
  renderProfilesSettings()
  checkEpisodeAlerts() // en segundo plano: avisos de episodios nuevos
}

// --- Alertas de episodios nuevos (paridad con EpisodeAlerts.kt de Android) ---
// Compara el último episodio emitido de tus series favoritas (máx. 12) con el
// último que se conocía; solo avisa si ya conocíamos uno anterior distinto.
let episodeAlertsRan = false
async function checkEpisodeAlerts () {
  if (episodeAlertsRan || !CONFIG.catalogs || KIDS()) return
  episodeAlertsRan = true
  const series = MY.favorites.filter((f) => f.type === 'series').slice(0, 12)
  if (!series.length) return
  const storeKey = 'tcv_last_ep_' + (CURRENT_USER ? CURRENT_USER.id : '')
  let known = {}
  try { known = JSON.parse(localStorage.getItem(storeKey) || '{}') } catch {}
  const fresh = []
  for (const f of series) {
    const m = /^tmdb:(\d+)$/.exec(f.id || '')
    if (!m) continue
    try {
      const params = MY.settings.language ? '?lang=' + encodeURIComponent(MY.settings.language) : ''
      const res = await api(`/api/title/series/${m[1]}` + params)
      if (!res.ok) continue
      const d = await res.json()
      const ep = d && d.lastEpisode
      if (!ep) continue
      const tag = `T${ep.season}E${ep.episode}`
      const prev = known[m[1]]
      if (prev && prev !== tag) fresh.push(`${d.title || f.title} (${tag})`)
      known[m[1]] = tag
    } catch {}
  }
  try { localStorage.setItem(storeKey, JSON.stringify(known)) } catch {}
  if (fresh.length) toast('📺 Episodios nuevos: ' + fresh.join(' · '))
}

function applyKidsMode () {
  document.body.classList.toggle('kids-mode', KIDS())
}

function showProfilePicker () {
  renderProfileCards()
  $('profile-overlay').classList.remove('hidden')
}
function hideProfilePicker () {
  $('profile-overlay').classList.add('hidden')
}

function renderProfileCards () {
  const el = $('profile-cards')
  el.innerHTML = PROFILES.map((p) => `
    <button class="profile-card" data-pid="${escapeHtml(p.id)}">
      <span class="profile-avatar ${p.kids ? 'kids' : ''}">${avatarInner(p)}</span>
      <span class="profile-name">${escapeHtml(p.name)}</span>
      ${p.kids ? '<span class="profile-tag">infantil</span>' : ''}
    </button>`).join('') + (PROFILES.length < 5
    ? '<button class="profile-card add" id="profile-add-btn"><span class="profile-avatar plus">＋</span><span class="profile-name">Nuevo perfil</span></button>'
    : '')
  el.querySelectorAll('.profile-card[data-pid]').forEach((c) => c.addEventListener('click', () => {
    const p = PROFILES.find((x) => x.id === c.dataset.pid)
    if (p) selectProfile(p)
  }))
  const addBtn = $('profile-add-btn')
  if (addBtn) addBtn.addEventListener('click', () => $('profile-new').classList.toggle('hidden'))
}

let NEW_PROFILE_AVATAR = ''
$('profile-new-avatar').addEventListener('click', () => {
  openAvatarEditor(NEW_PROFILE_AVATAR || ($('profile-new-kids').checked ? '🧒' : '🍿'), (val) => {
    NEW_PROFILE_AVATAR = val
    $('profile-new-avatar').querySelector('.profile-avatar').innerHTML = avatarInner({ avatar: val })
  })
})

$('profile-new').addEventListener('submit', async (e) => {
  e.preventDefault()
  const name = $('profile-new-name').value.trim()
  if (!name) return
  const kids = $('profile-new-kids').checked
  try {
    const res = await api('/api/me/profiles', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name, kids, avatar: NEW_PROFILE_AVATAR || undefined })
    })
    const data = await res.json()
    if (!res.ok) throw new Error(data.error || 'Error')
    PROFILES.push(data.profile)
    cloudSaveProfiles()
    $('profile-new-name').value = ''
    $('profile-new-kids').checked = false
    NEW_PROFILE_AVATAR = ''
    $('profile-new-avatar').querySelector('.profile-avatar').innerHTML = '🍿'
    $('profile-new').classList.add('hidden')
    renderProfileCards()
    renderProfilesSettings()
  } catch (err) { toast(err.message, true) }
})

// El avatar abre el selector de perfiles
$('user-avatar').addEventListener('click', () => { if (CURRENT_USER) showProfilePicker() })

// ===================== Editor de avatar (emoji / subida / URL) =====================
let avatarValue = ''
let avatarOnSave = null

function openAvatarEditor (current, onSave) {
  avatarValue = current || ''
  avatarOnSave = onSave
  const grid = $('avatar-emojis')
  const emojis = (CONFIG.avatars && CONFIG.avatars.length) ? CONFIG.avatars : ['🍿', '🎬', '🎮', '🦄', '🐱', '🐶', '🦊', '🐼', '👾', '🚀', '⚽', '🌈', '🧸', '🎧', '🦁', '🐸']
  grid.innerHTML = emojis.map((e) => `<button type="button" class="avatar-emoji" data-emoji="${e}">${e}</button>`).join('')
  grid.querySelectorAll('.avatar-emoji').forEach((b) => b.addEventListener('click', () => setAvatarValue(b.dataset.emoji)))
  $('avatar-url').value = /^https:\/\//.test(avatarValue) ? avatarValue : ''
  updateAvatarPreview()
  $('avatar-overlay').classList.remove('hidden')
}

function setAvatarValue (v) {
  avatarValue = v
  updateAvatarPreview()
}
function updateAvatarPreview () {
  $('avatar-preview').innerHTML = avatarInner({ avatar: avatarValue })
}

// Redimensiona la imagen subida a 128px (cuadrada, recorte central) y la
// convierte a JPEG para que quepa holgadamente en Firestore.
$('avatar-file').addEventListener('change', () => {
  const file = $('avatar-file').files[0]
  if (!file) return
  const reader = new FileReader()
  reader.onload = () => {
    const img = new Image()
    img.onload = () => {
      const size = 128
      const canvas = document.createElement('canvas')
      canvas.width = size; canvas.height = size
      const ctx = canvas.getContext('2d')
      const side = Math.min(img.width, img.height)
      ctx.drawImage(img, (img.width - side) / 2, (img.height - side) / 2, side, side, 0, 0, size, size)
      setAvatarValue(canvas.toDataURL('image/jpeg', 0.82))
    }
    img.onerror = () => toast('No se pudo leer la imagen.', true)
    img.src = reader.result
  }
  reader.readAsDataURL(file)
})

$('avatar-url').addEventListener('input', () => {
  const v = $('avatar-url').value.trim()
  if (/^https:\/\//.test(v)) setAvatarValue(v)
})

$('avatar-cancel').addEventListener('click', () => $('avatar-overlay').classList.add('hidden'))
$('avatar-overlay').addEventListener('click', (e) => { if (e.target === $('avatar-overlay')) $('avatar-overlay').classList.add('hidden') })
$('avatar-save').addEventListener('click', () => {
  $('avatar-overlay').classList.add('hidden')
  if (avatarOnSave) avatarOnSave(avatarValue)
})

// ===================== Estado por usuario =====================
async function loadMyState () {
  try {
    const res = await api('/api/me/state')
    if (res.ok) {
      const data = await res.json()
      MY = { favorites: data.favorites || [], progress: data.progress || [], settings: data.settings || {} }
      FAV_IDS = new Set(MY.favorites.map((f) => f.id))
    }
  } catch {}
}

function applySettings () {
  const s = MY.settings || {}
  if (s.searchType === 'movie' || s.searchType === 'series') $('search-type').value = s.searchType
  if (['all', 'torrentio', 'peerflix'].includes(s.searchSource)) $('search-source').value = s.searchSource
  if (s.catalogType === 'movie' || s.catalogType === 'series') {
    CATALOG_TYPE = s.catalogType
    $('catalog-type').querySelectorAll('button').forEach((x) => x.classList.toggle('active', x.dataset.ctype === CATALOG_TYPE))
  }
  $('setting-lang').value = ['es-ES', 'en-US'].includes(s.language) ? s.language : 'es-ES'
  $('setting-source-lang').value = ['es-ES', 'es-LA', 'en'].includes(s.sourceLang) ? s.sourceLang : ''
  toggleSeasonFields()
}

// --- Idioma de las fuentes (paridad con la app Android) ---
const LANG_META = {
  'es-ES': { flag: '🇪🇸', label: 'Español (España)' },
  'es-LA': { flag: '🇲🇽', label: 'Español (Latino)' },
  en: { flag: '🇬🇧', label: 'Inglés' },
  multi: { flag: '🌍', label: 'Multi-idioma' }
}

// Con preferencia: primero tu idioma, luego multi, luego el resto; a igualdad,
// más seeders. Sin preferencia se respeta el orden del servidor (seeders).
function sortStreamsByLang (streams) {
  const pref = MY.settings.sourceLang
  if (!pref) return streams
  const rank = (l) => (l === pref ? 0 : l === 'multi' ? 1 : l ? 2 : 3)
  return [...streams].sort((a, b) => (rank(a.lang) - rank(b.lang)) || (b.seeders - a.seeders))
}

function saveSettings (patch) {
  Object.assign(MY.settings, patch)
  api('/api/me/settings', {
    method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(patch)
  }).catch(() => {})
  cloudEdit((st) => ({ settings: { ...st.settings, ...patch } }))
}

// ===================== App nativa (APK de Android) =====================
// La app nativa da mejor experiencia que el navegador (MKV con DTS/AC3,
// Chromecast, descargas en segundo plano y offline), así que la ofrecemos:
// un banner en Android (descartable) y una tarjeta fija en Ajustes.
const APK_URL = (window.TCV_APK_URL || '').trim()
const APK_DISMISSED_KEY = 'tcv_apk_banner_dismissed'

// Android sí, pero no un iPad/iPhone (que a veces se anuncian raro) ni la app
// de Electron, donde ofrecer un APK no tiene sentido.
function isAndroidBrowser () {
  const ua = navigator.userAgent || ''
  if (/Electron/i.test(ua)) return false
  return /Android/i.test(ua)
}

function setupApkOffer () {
  const panel = $('apk-panel')
  const banner = $('apk-banner')
  if (!APK_URL) {
    // Sin URL configurada no ofrecemos nada (ni banner ni tarjeta)
    if (panel) panel.classList.add('hidden')
    return
  }
  const link = $('apk-link')
  if (link) link.href = APK_URL

  if (!banner) return
  const bannerLink = $('apk-banner-link')
  if (bannerLink) bannerLink.href = APK_URL

  let dismissed = false
  try { dismissed = localStorage.getItem(APK_DISMISSED_KEY) === '1' } catch {}
  if (isAndroidBrowser() && !dismissed) banner.classList.remove('hidden')

  const close = $('apk-banner-close')
  if (close) {
    close.addEventListener('click', () => {
      banner.classList.add('hidden')
      try { localStorage.setItem(APK_DISMISSED_KEY, '1') } catch {}
    })
  }
}

async function loadConfig () {
  try { CONFIG = await (await api('/api/config')).json() } catch {}
  // Ajusta UI según capacidades
  if (!CONFIG.catalogs) {
    $('catalog-panel').classList.add('hidden')
    const navDiscover = document.querySelector('.nav-item[data-view="discover"]')
    if (navDiscover) navDiscover.classList.add('hidden')
    // Sin catálogos no se puede entrar en Descubrir, así que "continuar viendo"
    // se muda a Descargas para no quedar inaccesible.
    const cont = $('continue-row')
    const dl = $('view-downloads')
    if (cont && dl) dl.insertBefore(cont, dl.firstChild)
  }
}

// Tabs login/register
let authMode = 'login'
$('tab-login').addEventListener('click', () => setAuthMode('login'))
$('tab-register').addEventListener('click', () => setAuthMode('register'))
function setAuthMode (mode) {
  authMode = mode
  $('tab-login').classList.toggle('active', mode === 'login')
  $('tab-register').classList.toggle('active', mode === 'register')
  $('login-submit').textContent = mode === 'login' ? 'Entrar' : 'Crear cuenta'
  $('login-status').textContent = ''
}

$('login-form').addEventListener('submit', async (e) => {
  e.preventDefault()
  const username = $('login-user').value.trim()
  const password = $('login-pass').value
  const statusEl = $('login-status')
  statusEl.classList.remove('error')
  statusEl.textContent = authMode === 'login' ? 'Entrando…' : 'Creando cuenta…'
  try {
    const res = await api('/api/auth/' + authMode, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, password })
    })
    const data = await res.json()
    if (!res.ok) throw new Error(data.error || 'Error')
    statusEl.textContent = ''
    $('login-pass').value = ''
    onLoggedIn(data.user)
  } catch (err) {
    statusEl.classList.add('error')
    statusEl.textContent = err.message
  }
})

// Login con Google (Firebase) -> ID token -> sesión propia del backend
$('google-btn').addEventListener('click', async () => {
  if (!FB) return
  const statusEl = $('login-status')
  statusEl.classList.remove('error')
  statusEl.textContent = 'Abriendo Google…'
  try {
    const cred = await FB.auth.signInWithPopup(new firebase.auth.GoogleAuthProvider())
    const idToken = await cred.user.getIdToken()
    const res = await api('/api/auth/firebase', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ idToken })
    })
    const data = await res.json()
    if (!res.ok) throw new Error(data.error || 'Error')
    statusEl.textContent = ''
    onLoggedIn(data.user)
  } catch (err) {
    if (err && (err.code === 'auth/popup-closed-by-user' || err.code === 'auth/cancelled-popup-request')) {
      statusEl.textContent = ''
      return
    }
    statusEl.classList.add('error')
    statusEl.textContent = err.message || 'No se pudo iniciar sesión con Google.'
  }
})

$('logout-btn').addEventListener('click', async () => {
  try { await api('/api/auth/logout', { method: 'POST' }) } catch {}
  if (FB) { try { await FB.auth.signOut() } catch {} }
  cloudRef = null
  CLOUD_DOC = null
  CURRENT_USER = null
  PROFILES = []
  ACTIVE_PROFILE = null
  MY = { favorites: [], progress: [], settings: {} }
  FAV_IDS = new Set()
  LAST_CATALOGS = []
  lastContinueHtml = ''
  clearInterval(heroTimer)
  document.body.classList.remove('kids-mode')
  $('search-results').innerHTML = ''
  $('catalogs').innerHTML = ''
  $('my-list').innerHTML = ''
  $('recs-row').innerHTML = ''
  $('favorites-grid').innerHTML = ''
  $('continue-row').innerHTML = ''
  hideProfilePicker()
  showLogin()
})

// ===================== Catálogos (TMDB) =====================
const catalogsEl = $('catalogs')
const catalogStatus = $('catalog-status')
const catalogLoader = $('catalog-loader')

$('catalog-type').querySelectorAll('button').forEach((b) => {
  b.addEventListener('click', () => {
    CATALOG_TYPE = b.dataset.ctype
    $('catalog-type').querySelectorAll('button').forEach((x) => x.classList.toggle('active', x === b))
    saveSettings({ catalogType: CATALOG_TYPE })
    renderContinueRow()
    loadCatalogs()
  })
})
$('catalog-reload').addEventListener('click', () => loadCatalogs())

async function loadCatalogs () {
  if (!CONFIG.catalogs) return
  catalogStatus.textContent = ''
  catalogStatus.classList.remove('error')
  catalogsEl.innerHTML = ''
  catalogLoader.classList.remove('hidden')
  try {
    const params = new URLSearchParams({ type: CATALOG_TYPE })
    if (MY.settings.language) params.set('lang', MY.settings.language)
    if (KIDS()) params.set('kids', '1')
    const res = await api('/api/catalogs?' + params.toString())
    const data = await res.json()
    if (!res.ok || !data.success) throw new Error(data.error || 'No se pudieron cargar los catálogos.')
    renderCatalogs(data.catalogs)
    if (data.warnings) catalogStatus.textContent = 'Aviso: ' + data.warnings.join(' · ')
  } catch (err) {
    catalogStatus.classList.add('error')
    catalogStatus.textContent = err.message
  } finally {
    catalogLoader.classList.add('hidden')
  }
}

function renderCatalogs (catalogs) {
  LAST_CATALOGS = catalogs
  renderHero(catalogs)
  catalogsEl.innerHTML = catalogs.map((cat) => `
    <div class="catalog-row">
      <div class="catalog-head">
        <span class="dot" style="background:${cat.color};color:${cat.color}"></span>${escapeHtml(cat.name)}
        <button class="see-more" data-provider="${escapeHtml(cat.platform)}" data-name="${escapeHtml(cat.name)}" data-type="${escapeHtml(cat.type)}">Ver más ›</button>
      </div>
      <div class="poster-row">${cat.items.map(posterCardHtml).join('')}</div>
    </div>`).join('')
  wirePosterCards(catalogsEl)
  catalogsEl.querySelectorAll('.see-more').forEach((b) => b.addEventListener('click', () =>
    openBrowse({ title: b.dataset.name, provider: b.dataset.provider, type: b.dataset.type })))
}

// La cabecera grande de Inicio: lo más popular que tenga buena imagen
let heroTimer = null
function renderHero (catalogs) {
  const el = $('hero')
  clearInterval(heroTimer)
  const items = catalogs.map((c) => c.items.find((i) => i.backdrop && i.overview)).filter(Boolean)
    .filter((x, i, l) => l.findIndex((y) => y.tmdbId === x.tmdbId) === i).slice(0, 5)
  el.classList.toggle('hidden', !items.length)
  if (!items.length) return
  let at = 0
  const show = () => {
    const it = items[at]
    el.innerHTML = `
      <div class="hero-img" style="background-image:url('${escapeHtml(it.backdrop)}')"></div>
      <div class="hero-text">
        <h2>${escapeHtml(it.title)}</h2>
        <p class="hero-meta">${[it.type === 'series' ? 'Serie' : 'Película', it.year, it.rating ? '★ ' + it.rating : ''].filter(Boolean).map((x) => escapeHtml(String(x))).join('  ·  ')}</p>
        <p class="hero-overview">${escapeHtml(it.overview)}</p>
        <div class="detail-actions">
          <button class="btn-primary btn-big" data-hero="play">${PLAY_ICON}<span>Ver</span></button>
          <button class="btn-ghost btn-big" data-hero="info">Más información</button>
        </div>
      </div>
      <div class="hero-dots">${items.map((_, i) => `<button class="${i === at ? 'on' : ''}" data-dot="${i}" aria-label="Destacado ${i + 1}"></button>`).join('')}</div>`
    const open = (play) => openDetail({ wid: widOf(it), title: it.title, type: it.type }, play ? {} : null)
    el.querySelector('[data-hero=play]').addEventListener('click', () => open(true))
    el.querySelector('[data-hero=info]').addEventListener('click', () => open(false))
    el.querySelectorAll('[data-dot]').forEach((b) => b.addEventListener('click', () => { at = Number(b.dataset.dot); show() }))
  }
  show()
  // Pasa sola, salvo que se esté encima o en otra pantalla
  if (items.length > 1 && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
    heroTimer = setInterval(() => {
      if (CURRENT_VIEW !== 'discover' || document.hidden || el.matches(':hover, :focus-within')) return
      at = (at + 1) % items.length
      show()
    }, 9000)
  }
}

// ===================== Pósters + favoritos =====================
const PLAY_ICON = '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M8 5v14l11-7z"/></svg>'
const HEART_ICON = '<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 21.35l-1.45-1.32C5.4 15.36 2 12.28 2 8.5 2 5.42 4.42 3 7.5 3c1.74 0 3.41.81 4.5 2.09C13.09 3.81 14.76 3 16.5 3 19.58 3 22 5.42 22 8.5c0 3.78-3.4 6.86-8.55 11.54L12 21.35z"/></svg>'

// Identificador estable de un título (para favoritos)
const favId = (it) => it.id || (it.tmdbId ? 'tmdb:' + it.tmdbId : `${it.type}:${it.title}:${it.year || ''}`)

// Identificador tipo:tmdbId para enlazar título <-> torrent <-> visto
const widOf = (it) => {
  const type = it.type === 'series' ? 'series' : 'movie'
  if (it.tmdbId) return `${type}:${it.tmdbId}`
  if (it.id && /^tmdb:\d+$/.test(it.id)) return `${type}:${it.id.slice(5)}`
  return ''
}

function posterCardHtml (it) {
  const id = favId(it)
  const isFav = FAV_IDS.has(id)
  const wid = widOf(it)
  const watched = wid && watchedWids().has(wid)
  return `
    <button class="poster-card" data-id="${escapeHtml(id)}" data-title="${escapeHtml(it.title)}"
      data-type="${it.type === 'series' ? 'series' : 'movie'}" data-year="${escapeHtml(it.year || '')}"
      data-poster="${escapeHtml(it.poster || '')}" data-rating="${it.rating ?? ''}" data-wid="${escapeHtml(wid)}">
      <div class="poster-img">
        ${it.poster ? `<img loading="lazy" src="${escapeHtml(it.poster)}" alt="${escapeHtml(it.title)}" />` : '<div class="poster-ph">🎬</div>'}
        <span class="poster-play">${PLAY_ICON}</span>
        <span class="poster-fav ${isFav ? 'active' : ''}" role="button" title="${isFav ? 'Quitar de favoritos' : 'Añadir a favoritos'}">${HEART_ICON}</span>
        ${watched ? '<span class="poster-watched" title="Ya lo has visto">✓ Visto</span>' : ''}
      </div>
      <div class="poster-meta">
        <span class="poster-title">${escapeHtml(it.title)}</span>
        <span class="poster-year">${escapeHtml(it.year || '')}${it.rating ? ' · ⭐ ' + it.rating : ''}</span>
      </div>
    </button>`
}

function wirePosterCards (root) {
  root.querySelectorAll('.poster-card').forEach((c) => {
    c.addEventListener('click', (e) => {
      if (e.target.closest('.poster-fav')) { toggleFavorite(c); return }
      openDetail({
        wid: c.dataset.wid || null,
        title: c.dataset.title,
        type: c.dataset.type,
        year: c.dataset.year,
        poster: c.dataset.poster,
        rating: c.dataset.rating
      })
    })
  })
}

// ===================== Ficha de detalle (estilo Stremio) =====================
let PREV_VIEW = 'discover'
let DETAIL = null // { tmdbId, type, title, seasons?, season? }

const fmtRuntime = (min) => min >= 60 ? `${Math.floor(min / 60)}h ${min % 60}min` : `${min}min`

async function openDetail (d, resumeEp) {
  EPISODE_CTX = null // el de la ficha anterior no vale para esta
  const m = /^(movie|series):(\d+)$/.exec(d.wid || '')
  if (!m) {
    DETAIL = null // si no, el progreso se apuntaría al último título abierto
    // Sin id de TMDB (p.ej. búsqueda manual): cae a la búsqueda clásica.
    // Los catálogos infantiles siempre traen id, así que aquí no hace falta
    // bloquear: si llegara sin id en un perfil infantil, no abrimos búsqueda libre.
    if (KIDS()) { toast('Abre este título desde el catálogo.'); return }
    SEARCH_CONTEXT = { wid: null, title: d.title }
    $('search-input').value = d.title
    $('search-type').value = d.type
    toggleSeasonFields()
    switchView('search')
    $('search-form').dispatchEvent(new Event('submit', { cancelable: true }))
    return
  }
  const type = m[1]
  const tmdbId = Number(m[2])
  if (CURRENT_VIEW !== 'detail') PREV_VIEW = CURRENT_VIEW
  SEARCH_CONTEXT = { wid: d.wid, title: d.title }
  DETAIL = { type, tmdbId, title: d.title }
  switchView('detail')
  $('view-title').textContent = d.title
  $('detail-content').innerHTML = '<div class="loader"><span></span><span></span><span></span></div>'
  try {
    const params = MY.settings.language ? '?lang=' + encodeURIComponent(MY.settings.language) : ''
    const res = await api(`/api/title/${type}/${tmdbId}` + params)
    const data = await res.json()
    if (!res.ok || !data.success) throw new Error(data.error || 'No se pudo cargar la ficha.')
    DETAIL = { ...DETAIL, ...data, title: data.title || d.title }
    SEARCH_CONTEXT = { wid: d.wid, title: DETAIL.title }
    renderDetail(DETAIL)
    if (type === 'movie') {
      loadDetailSources({})
      if (resumeEp) playBest()
    } else if (DETAIL.seasons && DETAIL.seasons.length) {
      SERIES_EPISODES[tmdbId] = airedOf(DETAIL)
      // Se abre por donde se va; si se viene de «continuar viendo», se pone ya
      const at = resumeEp && DETAIL.seasons.some((x) => x.season === resumeEp.season) ? resumeEp : seriesPoint(DETAIL)
      DETAIL.point = at
      updatePlayButton()
      await selectSeason(at.season)
      if (resumeEp) playBest(at)
    }
  } catch (err) {
    $('detail-content').innerHTML = `<p class="empty">${escapeHtml(err.message)}</p>`
  }
}

function renderDetail (d) {
  const favIdVal = 'tmdb:' + d.tmdbId
  const isFav = FAV_IDS.has(favIdVal)
  const meta = [
    d.type === 'series' ? 'Serie' : 'Película',
    d.year,
    d.rating ? '⭐ ' + d.rating : '',
    d.runtime ? fmtRuntime(d.runtime) : '',
    ...(d.genres || [])
  ].filter(Boolean)

  $('detail-content').innerHTML = `
    <div class="detail-hero" ${d.backdrop ? `style="background-image:linear-gradient(to top, var(--bg) 2%, rgba(20,20,20,.55) 55%, rgba(20,20,20,.2) 100%), linear-gradient(to right, rgba(20,20,20,.8), transparent 70%), url('${escapeHtml(d.backdrop)}')"` : ''}>
      <button id="detail-back" class="btn-ghost detail-back">← Volver</button>
      <div class="detail-head">
        ${d.poster ? `<img class="detail-poster" src="${escapeHtml(d.poster)}" alt="" />` : ''}
        <div class="detail-info">
          <h2 class="detail-title">${escapeHtml(d.title)}</h2>
          <div class="detail-meta">${meta.map((x) => `<span>${escapeHtml(String(x))}</span>`).join('')}</div>
          ${d.tagline ? `<p class="detail-tagline">${escapeHtml(d.tagline)}</p>` : ''}
          <p class="detail-overview">${escapeHtml(d.overview || 'Sin descripción disponible.')}</p>
          <div id="detail-progress" class="detail-progress hidden"></div>
          <p id="detail-speed" class="hint"></p>
          <div class="detail-actions">
            <button id="detail-play" class="btn-primary btn-big"></button>
            <button id="detail-fav" class="btn-ghost">${isFav ? '✓ En mi lista' : '＋ Mi lista'}</button>
            ${d.type === 'movie' ? '<button id="detail-watched" class="btn-ghost"></button>' : ''}
            ${d.trailer ? '<button id="detail-trailer" class="btn-ghost">▶ Tráiler</button>' : ''}
          </div>
        </div>
      </div>
    </div>
    ${d.type === 'series' && d.seasons && d.seasons.length ? `
      <div class="detail-block">
        <h3 class="row-title">Temporadas</h3>
        <div id="season-chips" class="quality-filters">
          ${d.seasons.map((s) => `<button class="chip" data-season="${s.season}" title="${escapeHtml(s.name)} · ${s.episodes} ep.">T${s.season}</button>`).join('')}
        </div>
        <div id="episodes-list" class="episodes-list"></div>
      </div>` : ''}
    <div class="detail-block ${d.type === 'series' ? 'hidden' : ''}" id="sources-block">
      <h3 class="row-title" id="sources-title">Enlaces</h3>
      <p id="detail-sources-status" class="status"></p>
      <div id="detail-sources-loader" class="loader hidden"><span></span><span></span><span></span></div>
      <div id="detail-sources" class="results-grid"></div>
    </div>
  `

  updatePlayButton()
  if (RD.configured) checkSpeed()
  $('detail-play').addEventListener('click', () => playBest(d.type === 'series' ? DETAIL.point : undefined))
  const seenBtn = $('detail-watched')
  if (seenBtn) {
    seenBtn.addEventListener('click', () => {
      const p = progOf('movie', d.tmdbId)
      setWatched([{ type: 'movie', tmdbId: d.tmdbId, name: d.title, poster: d.poster }], !(p && p.watched))
      updatePlayButton()
    })
  }
  $('detail-back').addEventListener('click', () => switchView(PREV_VIEW || 'discover'))
  $('detail-fav').addEventListener('click', async () => {
    await toggleFavorite({
      dataset: {
        id: favIdVal,
        title: d.title,
        year: d.year || '',
        type: d.type,
        poster: d.poster || '',
        rating: d.rating != null ? String(d.rating) : ''
      }
    })
    $('detail-fav').textContent = FAV_IDS.has(favIdVal) ? '✓ En mi lista' : '＋ Mi lista'
  })
  const trailerBtn = $('detail-trailer')
  if (trailerBtn) {
    // En Electron los enlaces externos se abren en el navegador del sistema
    trailerBtn.addEventListener('click', () => window.open(d.trailer, '_blank', 'noopener'))
  }
  const chips = $('season-chips')
  if (chips) {
    chips.querySelectorAll('.chip').forEach((c) =>
      c.addEventListener('click', () => selectSeason(Number(c.dataset.season))))
  }
}

// Capítulos ya EMITIDOS por temporada: TMDB cuenta también los anunciados
let SERIES_EPISODES = {}
function airedOf (d) {
  const last = d.lastEpisode
  const out = {}
  for (const s of d.seasons || []) {
    if (last && s.season > last.season) continue
    out[s.season] = last && s.season === last.season ? Math.min(s.episodes, last.episode) : s.episodes
  }
  return out
}

const progOf = (type, tmdbId, season, episode) => {
  const key = H.keyOf(type, tmdbId, season, episode)
  return MY.progress.find((p) => p.key === key) || null
}

// Por qué capítulo va una serie: el que esté a medias, el siguiente al último
// visto, o el primero.
function seriesPoint (d) {
  const eps = SERIES_EPISODES[d.tmdbId] || airedOf(d)
  const last = MY.progress.find((p) => p.titleId === 'series:' + d.tmdbId && !H.isBlank(p))
  const first = { season: d.seasons[0].season, episode: 1 }
  if (!last) return first
  if (H.inProgress(last)) return { season: last.season, episode: last.episode }
  return H.nextEpisode(eps, last.season, last.episode) || first
}

// El botón grande dice exactamente qué va a poner
function updatePlayButton () {
  const b = $('detail-play')
  if (!b || !DETAIL) return
  const at = DETAIL.type === 'series' ? DETAIL.point : null
  b.classList.toggle('hidden', DETAIL.type === 'series' && !at)
  if (DETAIL.type === 'series' && !at) return
  const p = progOf(DETAIL.type, DETAIL.tmdbId, at && at.season, at && at.episode)
  const mid = p && H.inProgress(p)
  b.innerHTML = `${PLAY_ICON}<span>${mid ? 'Seguir viendo' : p && p.watched ? 'Ver otra vez' : 'Ver'}${at ? ` T${at.season} E${at.episode}` : ''}</span>`
  const bar = $('detail-progress')
  bar.classList.toggle('hidden', !mid)
  if (mid) {
    const left = p.duration ? Math.max(1, Math.round((p.duration - p.position) / 60)) : 0
    bar.innerHTML = `<div class="continue-bar"><div style="width:${p.duration ? Math.round(p.position / p.duration * 100) : 0}%"></div></div><span>${left ? `Quedan ${left} min` : ''}</span>`
  }
  const w = $('detail-watched')
  if (w) w.textContent = p && p.watched ? '✓ Vista' : 'Marcar como vista'
}

// Marca o desmarca como visto. Desmarcar deja una marca vacía con fecha, para que
// otro aparato no lo vuelva a poner al sincronizar.
function setWatched (list, on) {
  const now = new Date().toISOString()
  saveEntries(list.map(({ type, tmdbId, season, episode, name, poster }) => {
    const prev = progOf(type, tmdbId, season, episode)
    return {
      key: H.keyOf(type, tmdbId, season, episode),
      titleId: H.titleIdOf(type, tmdbId, season),
      tmdbId,
      type,
      ...(season > 0 ? { season, episode } : {}),
      name: name || (prev && prev.name) || '',
      poster: poster || (prev && prev.poster) || null,
      position: 0,
      duration: (prev && prev.duration) || 0,
      watched: on,
      updatedAt: now
    }
  }))
}

const today = () => new Date().toISOString().slice(0, 10)

async function selectSeason (n) {
  if (!DETAIL) return
  const detail = DETAIL
  detail.season = n
  const chips = $('season-chips')
  if (chips) chips.querySelectorAll('.chip').forEach((c) => c.classList.toggle('active', Number(c.dataset.season) === n))
  const list = $('episodes-list')
  list.innerHTML = '<div class="skeleton-row"></div>'.repeat(4)
  try {
    const params = MY.settings.language ? '?lang=' + encodeURIComponent(MY.settings.language) : ''
    const res = await api(`/api/title/series/${detail.tmdbId}/season/${n}` + params)
    const data = await res.json()
    if (!res.ok || !data.success) throw new Error(data.error || 'No se pudieron cargar los episodios.')
    if (DETAIL !== detail || detail.season !== n) return // ya se ha cambiado de sitio
    detail.episodes = data.episodes
    renderEpisodes()
  } catch (err) {
    if (DETAIL === detail) list.innerHTML = `<p class="empty">${escapeHtml(err.message)}</p>`
  }
}

function renderEpisodes () {
  const list = $('episodes-list')
  if (!list || !DETAIL || !DETAIL.episodes) return
  const d = DETAIL
  const n = d.season
  list.innerHTML = d.episodes.map((e) => {
    const p = progOf('series', d.tmdbId, n, e.episode)
    const upcoming = e.airDate && e.airDate > today()
    const pct = p && H.inProgress(p) && p.duration ? Math.round(p.position / p.duration * 100) : 0
    const here = d.point && d.point.season === n && d.point.episode === e.episode
    return `
      <div class="episode-row ${here ? 'active' : ''} ${p && p.watched && !pct ? 'seen' : ''}" data-ep="${e.episode}">
        <button class="episode-main" ${upcoming ? 'disabled' : ''} aria-label="Ver el capítulo ${e.episode}">
          <span class="episode-shot">
            ${e.still ? `<img loading="lazy" src="${escapeHtml(e.still)}" alt="" />` : ''}
            <span class="poster-play">${PLAY_ICON}</span>
            ${pct ? `<span class="shot-bar"><i style="width:${pct}%"></i></span>` : ''}
          </span>
          <span class="episode-info">
            <span class="episode-name">${e.episode}. ${escapeHtml(e.name)}</span>
            <span class="episode-overview">${upcoming ? 'Se estrena el ' + escapeHtml(e.airDate.split('-').reverse().join('/')) : escapeHtml(e.overview)}</span>
          </span>
        </button>
        ${upcoming ? '' : `
        <span class="episode-tools">
          <button class="btn-icon" data-seen title="${p && p.watched ? 'Quitar de vistos' : 'Marcar como visto'}" aria-pressed="${!!(p && p.watched)}">✓</button>
          <button class="btn-icon" data-links title="Elegir enlace">☰</button>
        </span>`}
      </div>`
  }).join('') || '<p class="empty">Esta temporada no tiene episodios listados.</p>'
  list.querySelectorAll('.episode-row').forEach((r) => {
    const episode = Number(r.dataset.ep)
    r.querySelector('.episode-main').addEventListener('click', () => playBest({ season: n, episode }))
    const seen = r.querySelector('[data-seen]')
    if (!seen) return
    seen.addEventListener('click', () => {
      const p = progOf('series', d.tmdbId, n, episode)
      setWatched([{ type: 'series', tmdbId: d.tmdbId, season: n, episode, name: d.title, poster: d.poster }], !(p && p.watched))
      d.point = seriesPoint(d)
      renderEpisodes()
      updatePlayButton()
    })
    r.querySelector('[data-links]').addEventListener('click', () => {
      loadDetailSources({ season: n, episode, scroll: true })
    })
  })
}

// ---- Darle a Ver y que se vea ----
// Prueba los mejores enlaces, uno detrás de otro, hasta que uno está listo. Elegir
// enlace a mano sigue estando, pero ya no es obligatorio.
const lastKey = (d) => `tcv_last_${d.type}_${d.tmdbId}`
let playToken = 0

const speedNow = () => (SPEED && Date.now() - SPEED.at < 30 * 60000 ? SPEED.mbps : null)
if (navigator.connection) navigator.connection.addEventListener('change', () => { SPEED = null })

/** Mide si hace falta y lo enseña en la ficha. */
function checkSpeed () {
  if (!SP) return Promise.resolve()
  if (!speedNow() && !speedJob) {
    speedJob = SP.measure().then((mbps) => { if (mbps) SPEED = { mbps, at: Date.now() } })
      .finally(() => { speedJob = null; showSpeed() })
  }
  showSpeed()
  return speedJob || Promise.resolve()
}

function showSpeed () {
  const el = $('detail-speed')
  const v = speedNow()
  if (el) el.textContent = v ? `Tu internet: ${SP.text(v)} · irá bien hasta ${SP.best(v)}` : speedJob ? 'Midiendo tu internet…' : ''
}

function minutesOf (d, at) {
  const ep = at && at.episode && (d.episodes || []).find((e) => e.episode === at.episode && (e.season === undefined || e.season === at.season))
  return (at ? ep && ep.runtime : d.runtime) || (d.type === 'series' ? 45 : 110)
}

function rankStreams (streams, d, at) {
  let last = {}
  try { last = JSON.parse(localStorage.getItem(lastKey(d)) || '{}') } catch {}
  const pref = MY.settings.sourceLang || 'es-ES'
  const speed = SP && speedNow()
  const minutes = minutesOf(d, at)
  const score = (s) =>
    (last.hash && s.infoHash === last.hash ? 2000 : 0) +
    (s.lang === (last.lang || pref) ? 420 : s.lang === pref ? 400 : s.lang === 'multi' ? 200 : s.lang ? 0 : 60) +
    // 1080p antes que 4K: pesa la cuarta parte y el navegador puede con él
    ({ '1080p': 110, '720p': 90, '4K': 40, '480p': 30 }[s.quality] || 0) +
    Math.min(60, Math.log2(1 + (s.seeders || 0)) * 8) +
    (SP ? SP.bonus(SP.need(s, minutes), speed) : 0)
  const sorted = [...streams].sort((a, b) => score(b) - score(a))
  // Lo que no vaya a ir fluido pasa detrás, aunque sea el de la última vez
  return speed ? SP.order(sorted, minutes, speed) : sorted
}

async function playBest (at) {
  if (!DETAIL) return
  if (!RD.configured) { toast('Conecta tu cuenta de Real-Debrid en Ajustes para poder ver.', true); return }
  const d = DETAIL
  const token = ++playToken
  const b = $('detail-play')
  const say = (t) => { if (b && token === playToken) { b.disabled = true; b.innerHTML = `<span class="spin"></span><span>${escapeHtml(t)}</span>` } }
  const where = at ? { season: at.season, episode: at.episode } : {}
  try {
    say('Buscando…')
    const streams = await loadDetailSources(where)
    if (token !== playToken || DETAIL !== d) return
    if (!streams || !streams.length) throw new Error('No hay enlaces para esto ahora mismo.')
    if (speedJob) say('Comprobando tu velocidad…')
    await Promise.race([checkSpeed(), new Promise((resolve) => setTimeout(resolve, 4000))])
    if (token !== playToken || DETAIL !== d) return
    const ctx = currentPlayCtx()
    const epCtx = EPISODE_CTX
    let waiting = null
    for (const s of rankStreams(streams, d, at).slice(0, 6)) {
      say('Preparando…')
      const r = await rdStream(s, where).catch((err) => ({ error: err.message }))
      if (token !== playToken || DETAIL !== d) return
      if (r.ready) { remember(d, s); startPlayer(r, ctx, epCtx); return }
      if (r.pick) { pickFile(s, r.pick, ctx, epCtx, d); return }
      if (r.error && /token|premium/i.test(r.error)) throw new Error(r.error)
      if (!r.error) waiting = waiting || r
    }
    throw new Error(waiting
      ? `Real-Debrid lo está bajando a sus servidores (${Math.round(waiting.progress)}%). Prueba en un rato.`
      : 'Ninguno de los mejores enlaces funciona. Elige otro de la lista.')
  } catch (err) {
    if (token === playToken) toast(err.message, true)
  } finally {
    if (token === playToken) { if (b) b.disabled = false; updatePlayButton() }
  }
}

const remember = (d, s) => {
  try { localStorage.setItem(lastKey(d), JSON.stringify({ hash: s.infoHash, quality: s.quality, lang: s.lang })) } catch {}
}

async function rdStream (s, extra = {}) {
  const res = await api('/api/rd/stream', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ magnet: s.url, fileIdx: s.fileIdx, ...extra })
  })
  const data = await res.json()
  if (!res.ok) throw new Error(data.error || 'Error con Real-Debrid')
  return data
}

function startPlayer (r, ctx, epCtx) {
  openPlayerDirect(r.url, ctx ? ctx.name + (ctx.episode > 0 ? ` · T${ctx.season} E${ctx.episode}` : '') : r.filename, null, ctx)
  PLAYING_EPISODE = epCtx
}

// Un pack en el que no está claro cuál es: se elige y se pide solo ese.
function pickFile (s, files, ctx, epCtx, d) {
  const box = $('pick-overlay')
  $('pick-list').innerHTML = files.map((f) =>
    `<button class="pick-row" data-id="${f.id}"><span>${escapeHtml(f.name.split('/').pop())}</span><small>${fmtBytes(f.bytes)}</small></button>`).join('')
  box.classList.remove('hidden')
  $('pick-list').querySelector('button').focus()
  $('pick-list').querySelectorAll('button').forEach((b) => b.addEventListener('click', async () => {
    b.classList.add('loading')
    try {
      const r = await rdStream(s, { fileId: Number(b.dataset.id) })
      if (!r.ready) { toast('Real-Debrid lo está sacando del pack. Prueba en un momento.'); return }
      if (d) remember(d, s)
      startPlayer(r, ctx, epCtx)
    } catch (err) { toast(err.message, true) } finally { box.classList.add('hidden') }
  }))
}
$('pick-close').addEventListener('click', () => $('pick-overlay').classList.add('hidden'))
$('pick-overlay').addEventListener('click', (e) => { if (e.target === $('pick-overlay')) $('pick-overlay').classList.add('hidden') })

// Busca torrents para la película o para un episodio concreto y los pinta
// en la sección "Fuentes" de la ficha (botones Ver / Descargar / RD).
async function loadDetailSources ({ season, episode, scroll } = {}) {
  const el = $('detail-sources')
  if (!el || !DETAIL) return
  const st = $('detail-sources-status')
  const ld = $('detail-sources-loader')
  const detail = DETAIL
  $('sources-block').classList.remove('hidden')
  if (scroll) $('sources-title').scrollIntoView({ behavior: 'smooth', block: 'start' })
  $('sources-title').textContent = episode ? `Enlaces · T${season} E${episode}` : 'Enlaces'
  // Contexto para "siguiente episodio" en el reproductor
  EPISODE_CTX = episode
    ? { tmdbId: DETAIL.tmdbId, query: DETAIL.originalTitle || DETAIL.title, title: DETAIL.title, poster: DETAIL.poster || null, season, episode, episodes: airedOf(DETAIL) }
    : null
  st.textContent = ''
  st.classList.remove('error')
  el.innerHTML = ''
  ld.classList.remove('hidden')
  // Se busca con el título original (los torrents se publican con él)
  const params = new URLSearchParams({ query: DETAIL.originalTitle || DETAIL.title, type: DETAIL.type, source: 'all' })
  if (season) params.set('season', season)
  if (episode) params.set('episode', episode)
  try {
    const res = await api('/api/search?' + params.toString())
    const data = await res.json()
    if (DETAIL !== detail) return null
    if (!res.ok || !data.success) throw new Error(data.error || 'No se pudieron cargar los enlaces.')
    if (!data.streams.length) { st.textContent = 'No hay enlaces por ahora.'; return [] }
    const sorted = rankStreams(data.streams, detail)
    el.innerHTML = sorted.map(resultCardHtml).join('')
    wireResultActions(el, sorted, { season, episode })
    let msg = `${data.streams.length} enlaces, los mejores primero`
    if (data.warnings) msg += ' · aviso: ' + data.warnings.join(', ')
    st.textContent = msg
    return sorted
  } catch (err) {
    st.classList.add('error')
    st.textContent = err.message
  } finally {
    ld.classList.add('hidden')
  }
}

// ===================== Vista Favoritos =====================
function renderFavoritesView () {
  const el = $('favorites-grid')
  el.innerHTML = MY.favorites.length
    ? MY.favorites.map(posterCardHtml).join('')
    : '<p class="empty">Aquí sale lo que guardes con <b>＋ Mi lista</b>.</p>'
  wirePosterCards(el)
  const seen = $('history-grid')
  const list = H ? H.titles(MY.progress).slice(0, 60) : []
  $('history-title').classList.toggle('hidden', !list.length)
  seen.innerHTML = list.map((p) => posterCardHtml({ tmdbId: p.tmdbId, type: p.type, title: p.name, poster: p.poster })).join('')
  wirePosterCards(seen)
}

// ===================== Recomendaciones =====================
async function loadRecommendations () {
  const el = $('recs-row')
  if (!CONFIG.catalogs || KIDS()) { el.innerHTML = ''; return }
  // Semillas: favoritos con tmdbId + títulos vistos, los más recientes primero
  const seeds = []
  for (const f of MY.favorites) { const w = widOf(f); if (w) seeds.push(w) }
  for (const p of H.titles(MY.progress)) seeds.push(p.titleId)
  const unique = [...new Set(seeds)].slice(0, 6)
  if (!unique.length) { el.innerHTML = ''; return }
  try {
    const params = new URLSearchParams({ ids: unique.join(',') })
    if (MY.settings.language) params.set('lang', MY.settings.language)
    const res = await api('/api/recommendations?' + params.toString())
    const data = await res.json()
    if (!res.ok || !data.success || !data.items.length) { el.innerHTML = ''; return }
    el.innerHTML = `
      <div class="catalog-row">
        <div class="catalog-head"><span class="dot" style="background:#a78bfa;color:#a78bfa"></span>Recomendado para ti</div>
        <div class="poster-row">${data.items.map(posterCardHtml).join('')}</div>
      </div>`
    wirePosterCards(el)
  } catch { el.innerHTML = '' }
}

// ===================== Explorar (Ver más / por categoría) =====================
let BROWSE = null

async function openBrowse (opts) {
  // opts: { title, provider?, genre?, type }
  if (CURRENT_VIEW !== 'browse' && CURRENT_VIEW !== 'detail') PREV_VIEW = CURRENT_VIEW
  BROWSE = {
    title: opts.title,
    provider: opts.provider || null,
    genre: opts.genre || null,
    type: opts.type === 'series' ? 'series' : 'movie',
    page: 0, totalPages: 1, items: []
  }
  switchView('browse')
  $('view-title').textContent = opts.title
  // El tipo (película/serie) lo fija el contexto de origen (pestaña de
  // Descubrir o selector de Buscar); los IDs de género difieren entre tipos,
  // así que no ofrecemos aquí un toggle que los mezclaría.
  $('browse-type').classList.add('hidden')
  $('browse-grid').innerHTML = ''
  $('browse-status').textContent = ''
  $('browse-status').classList.remove('error')
  await loadMoreBrowse(true)
}

async function loadMoreBrowse (reset) {
  if (!BROWSE) return
  if (!reset && BROWSE.page >= BROWSE.totalPages) return
  $('browse-more-btn').classList.add('hidden')
  $('browse-loader').classList.remove('hidden')
  try {
    const params = new URLSearchParams({ type: BROWSE.type, page: String(BROWSE.page + 1) })
    if (BROWSE.provider) params.set('provider', BROWSE.provider)
    if (BROWSE.genre) params.set('genre', BROWSE.genre)
    if (MY.settings.language) params.set('lang', MY.settings.language)
    if (KIDS()) params.set('kids', '1')
    const res = await api('/api/discover?' + params.toString())
    const data = await res.json()
    if (!res.ok || !data.success) throw new Error(data.error || 'No se pudo cargar.')
    BROWSE.page = data.page
    BROWSE.totalPages = data.totalPages
    const seen = new Set(BROWSE.items.map((i) => i.tmdbId))
    for (const it of data.items) if (!seen.has(it.tmdbId)) BROWSE.items.push(it)
    renderBrowse()
    if (!BROWSE.items.length) $('browse-status').textContent = 'Sin resultados.'
  } catch (err) {
    $('browse-status').classList.add('error')
    $('browse-status').textContent = err.message
  } finally {
    $('browse-loader').classList.add('hidden')
  }
}

function renderBrowse () {
  const el = $('browse-grid')
  el.innerHTML = BROWSE.items.map(posterCardHtml).join('')
  wirePosterCards(el)
  $('browse-more-btn').classList.toggle('hidden', BROWSE.page >= BROWSE.totalPages)
}

$('browse-back').addEventListener('click', () => switchView(PREV_VIEW || 'discover'))
$('browse-more-btn').addEventListener('click', () => loadMoreBrowse(false))
$('browse-type').querySelectorAll('button').forEach((b) => b.addEventListener('click', () => {
  if (!BROWSE || b.dataset.btype === BROWSE.type) return
  BROWSE.type = b.dataset.btype
  $('browse-type').querySelectorAll('button').forEach((x) => x.classList.toggle('active', x === b))
  BROWSE.page = 0; BROWSE.totalPages = 1; BROWSE.items = []
  $('browse-grid').innerHTML = ''
  loadMoreBrowse(true)
}))

// ===================== Filtros de categoría (Buscar) =====================
async function loadGenres () {
  const block = $('genre-filters').closest('.genre-block')
  if (!CONFIG.catalogs) { if (block) block.classList.add('hidden'); return }
  const type = searchType.value === 'series' ? 'series' : 'movie'
  try {
    const params = new URLSearchParams({ type })
    if (MY.settings.language) params.set('lang', MY.settings.language)
    const res = await api('/api/genres?' + params.toString())
    const data = await res.json()
    if (!res.ok || !data.success || !data.genres.length) { if (block) block.classList.add('hidden'); return }
    if (block) block.classList.remove('hidden')
    const el = $('genre-filters')
    el.innerHTML = data.genres.map((g) =>
      `<button class="chip" data-genre="${g.id}" data-name="${escapeHtml(g.name)}">${escapeHtml(g.name)}</button>`).join('')
    el.querySelectorAll('.chip').forEach((c) => c.addEventListener('click', () =>
      openBrowse({ title: c.dataset.name, genre: c.dataset.genre, type })))
  } catch { if (block) block.classList.add('hidden') }
}

async function toggleFavorite (card) {
  const id = card.dataset.id
  try {
    if (FAV_IDS.has(id)) {
      FAV_IDS.delete(id)
      MY.favorites = MY.favorites.filter((f) => f.id !== id)
      await api('/api/me/favorites/' + encodeURIComponent(id), { method: 'DELETE' })
    } else {
      const fav = {
        id,
        title: card.dataset.title,
        year: card.dataset.year,
        type: card.dataset.type,
        poster: card.dataset.poster || null,
        rating: card.dataset.rating ? Number(card.dataset.rating) : null
      }
      FAV_IDS.add(id)
      MY.favorites = [fav, ...MY.favorites.filter((f) => f.id !== id)]
      await api('/api/me/favorites', {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(fav)
      })
    }
  } catch {}
  // Solo ESTE cambio, sobre lo que haya ahora en la nube
  const fav = MY.favorites.find((f) => f.id === id)
  cloudEdit((st) => {
    const rest = st.favorites.filter((f) => f.id !== id)
    return { favorites: fav ? [fav, ...rest] : rest }
  })
  renderMyList()
  refreshFavHearts()
  if (CURRENT_VIEW === 'favorites') renderFavoritesView()
}

// Actualiza los corazones de todos los pósters visibles sin re-renderizar
function refreshFavHearts () {
  document.querySelectorAll('.poster-card').forEach((c) => {
    const isFav = FAV_IDS.has(c.dataset.id)
    const heart = c.querySelector('.poster-fav')
    if (heart) {
      heart.classList.toggle('active', isFav)
      heart.title = isFav ? 'Quitar de Mi lista' : 'Añadir a Mi lista'
    }
  })
}

function renderMyList () {
  const el = $('my-list')
  if (!MY.favorites.length) { el.innerHTML = ''; return }
  el.innerHTML = `
    <div class="catalog-row">
      <div class="catalog-head"><span class="dot" style="background:#f43f5e;color:#f43f5e"></span>Mi lista</div>
      <div class="poster-row">${MY.favorites.map(posterCardHtml).join('')}</div>
    </div>`
  wirePosterCards(el)
}

// ===================== Buscador =====================
const searchForm = $('search-form')
const searchInput = $('search-input')
const searchType = $('search-type')
const searchSource = $('search-source')
const searchBtn = $('search-btn')
const searchStatusEl = $('search-status')
const searchLoader = $('search-loader')
const searchResults = $('search-results')

function searchStatus (msg, isError = false) {
  searchStatusEl.textContent = msg
  searchStatusEl.classList.toggle('error', isError)
}

searchType.addEventListener('change', () => {
  toggleSeasonFields()
  saveSettings({ searchType: searchType.value })
  loadGenres()
})
searchSource.addEventListener('change', () => saveSettings({ searchSource: searchSource.value }))
function toggleSeasonFields () {
  $('se-fields').classList.toggle('hidden', searchType.value !== 'series')
}

searchForm.addEventListener('submit', async (e) => {
  e.preventDefault()
  const query = searchInput.value.replace(/<[^>]*>/g, '').trim()
  if (!query) { searchStatus('Escribe algo para buscar.', true); return }
  DETAIL = null // una búsqueda libre no es del último título abierto
  EPISODE_CTX = null
  // El contexto de título (para marcar "visto") solo vale si la búsqueda no cambió
  if (SEARCH_CONTEXT && SEARCH_CONTEXT.title !== query) SEARCH_CONTEXT = null

  searchStatus('')
  searchResults.innerHTML = ''
  $('quality-filters').innerHTML = ''
  searchLoader.classList.remove('hidden')
  searchBtn.disabled = true

  const params = new URLSearchParams({ query, type: searchType.value, source: searchSource.value })
  if (searchType.value === 'series') {
    if ($('search-season').value) params.set('season', $('search-season').value)
    if ($('search-episode').value) params.set('episode', $('search-episode').value)
  }

  try {
    const res = await api('/api/search?' + params.toString())
    const data = await res.json()
    if (!res.ok || !data.success) throw new Error(data.error || 'No se pudo completar la búsqueda.')
    LAST_RESULTS = data.streams
    LAST_WHERE = { season: data.season, episode: data.episode }
    QUALITY_FILTER = 'all'
    renderQualityFilters(data.streams)
    renderResults(data.streams)
    let msg = data.streams.length
      ? `${data.streams.length} resultados para "${data.title || query}"${data.imdbId ? ' (' + data.imdbId + ')' : ''}${data.cached ? ' · caché' : ''}`
      : 'Sin resultados.'
    if (data.warnings) msg += ' · aviso: ' + data.warnings.join(', ')
    searchStatus(msg)
  } catch (err) {
    searchStatus(err.message, true)
  } finally {
    searchLoader.classList.add('hidden')
    searchBtn.disabled = false
  }
})

function renderQualityFilters (streams) {
  const present = ['4K', '1080p', '720p', '480p', 'SD', 'Unknown'].filter((q) => streams.some((s) => s.quality === q))
  if (present.length <= 1) { $('quality-filters').innerHTML = ''; return }
  const chips = ['all', ...present]
  $('quality-filters').innerHTML = chips.map((q) =>
    `<button class="chip ${q === QUALITY_FILTER ? 'active' : ''}" data-q="${q}">${q === 'all' ? 'Todas' : q}</button>`).join('')
  $('quality-filters').querySelectorAll('.chip').forEach((c) =>
    c.addEventListener('click', () => {
      QUALITY_FILTER = c.dataset.q
      $('quality-filters').querySelectorAll('.chip').forEach((x) => x.classList.toggle('active', x === c))
      renderResults(LAST_RESULTS)
    }))
}

// Tarjeta de una fuente (compartida entre Buscar y la ficha de detalle)
function resultCardHtml (s, i) {
  const qClass = 'q-' + s.quality.toLowerCase().replace(/[^a-z0-9]/g, '')
  const srcClass = s.source === 'peerflix' ? 'src-peerflix' : 'src-torrentio'
  return `
    <div class="result-card" style="animation-delay:${Math.min(i * 30, 300)}ms">
      <div class="result-top">
        <span class="badge source ${srcClass}">${escapeHtml(s.name || s.source)}</span>
        <span class="badge quality ${qClass}">${escapeHtml(s.quality)}</span>
      </div>
      <div class="result-name">${escapeHtml(s.filename)}</div>
      <div class="result-badges">
        ${s.lang && LANG_META[s.lang] ? `<span class="badge lang" title="${LANG_META[s.lang].label}">${LANG_META[s.lang].flag} ${escapeHtml(LANG_META[s.lang].label)}</span>` : ''}
        <span class="badge size">${escapeHtml(s.size)}</span>
        <span class="badge seeders">▲ ${s.seeders} seeders</span>
      </div>
      <div class="result-actions">
        ${RD.configured
          ? `<button class="btn-rd" data-i="${i}">▶ Ver</button>
        <button class="btn-rd-dl" data-i="${i}">⬇ Descargar</button>`
          : '<span class="badge warn">Conecta Real-Debrid en Ajustes para ver o descargar</span>'}
        <button class="btn-copy" data-magnet="${escapeHtml(s.url)}" title="Copiar magnet">📋</button>
      </div>
    </div>`
}

// `where` = { season, episode } del capítulo que se busca, para dar con su archivo
// dentro de un pack.
function wireResultActions (root, streams, where) {
  root.querySelectorAll('.btn-rd').forEach((b) =>
    b.addEventListener('click', () => rdWatch(streams[b.dataset.i], where, b)))
  root.querySelectorAll('.btn-rd-dl').forEach((b) =>
    b.addEventListener('click', () => rdDownload(streams[b.dataset.i], where, b)))
  root.querySelectorAll('.btn-copy').forEach((b) =>
    b.addEventListener('click', () => copyMagnet(b.dataset.magnet, b)))
}

function renderResults (streams) {
  const filtered = QUALITY_FILTER === 'all' ? streams : streams.filter((s) => s.quality === QUALITY_FILTER)
  if (!filtered.length) { searchResults.innerHTML = '<p class="empty">No hay resultados con ese filtro.</p>'; return }
  const sorted = sortStreamsByLang(filtered)
  searchResults.innerHTML = sorted.map(resultCardHtml).join('')
  wireResultActions(searchResults, sorted, LAST_WHERE)
}

// Contexto del título en curso, para guardar el progreso por título (igual que
// la app Android). Sale de la ficha abierta y del episodio cuyas fuentes se
// están viendo; en una búsqueda libre sin ficha no hay tmdbId y no se guarda.
function currentPlayCtx () {
  if (!DETAIL || !DETAIL.tmdbId) return null
  const ep = EPISODE_CTX
  return {
    tmdbId: DETAIL.tmdbId,
    type: DETAIL.type,
    season: ep ? ep.season : -1,
    episode: ep ? ep.episode : -1,
    name: DETAIL.title,
    poster: DETAIL.poster || null
  }
}

// Ver un enlace elegido a mano
async function rdWatch (s, where, btn) {
  // Se apunta ANTES de esperar: entretanto se puede abrir otra ficha
  const ctx = currentPlayCtx()
  const epCtx = EPISODE_CTX
  const d = DETAIL
  btn.disabled = true
  const old = btn.textContent
  btn.textContent = 'Preparando…'
  try {
    const r = await rdStream(s, where)
    if (r.pick) { pickFile(s, r.pick, ctx, epCtx, d); return }
    if (!r.ready) {
      toast(`Real-Debrid lo está bajando a sus servidores (${Math.round(r.progress || 0)}%). Vuelve a probar en un rato.`)
      return
    }
    if (d) remember(d, s)
    startPlayer(r, ctx, epCtx)
  } catch (err) {
    toast(err.message, true)
  } finally {
    btn.disabled = false
    btn.textContent = old
  }
}

// "⚡ Descargar RD": el servidor baja el archivo a disco desde el enlace
// directo de Real-Debrid (queda en la carpeta de descargas, como en Android)
async function rdDownload (s, where, btn) {
  btn.disabled = true
  const old = btn.textContent
  btn.textContent = 'Preparando…'
  try {
    const res = await api('/api/rd/download', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ magnet: s.url, fileIdx: s.fileIdx, ...where, title: currentPlayCtx() })
    })
    const data = await res.json()
    if (!res.ok) throw new Error(data.error || 'Error con Real-Debrid')
    if (data.pick) { toast('Este pack trae varios vídeos: dale a Ver para elegir uno.'); return }
    if (!data.ready) {
      toast(`Real-Debrid lo está bajando a sus servidores (${Math.round(data.progress || 0)}%). Vuelve a probar en un rato.`)
      return
    }
    btn.textContent = '✓ Descargando'
    toast(`⚡ Descargando en tu equipo: ${data.download.name}. Puedes seguirlo en Descargas.`)
    render()
    return
  } catch (err) {
    toast(err.message, true)
  } finally {
    if (btn.textContent === 'Preparando…') { btn.disabled = false; btn.textContent = old }
  }
}

async function copyMagnet (magnet, btn) {
  try {
    await navigator.clipboard.writeText(magnet)
    const old = btn.textContent; btn.textContent = '✓ Copiado'
    setTimeout(() => { btn.textContent = old }, 1500)
  } catch {
    // Fallback
    const ta = document.createElement('textarea'); ta.value = magnet
    document.body.appendChild(ta); ta.select()
    try { document.execCommand('copy') } catch {}
    document.body.removeChild(ta)
  }
}

// ===================== Reproductor =====================
const overlay = $('player-overlay')
const player = $('player')
const playerTitle = $('player-title')
const playerNote = $('player-note')
const playerSubs = $('player-subs')

// Título en curso: { tmdbId, type, season, episode, name, poster }. El progreso
// se guarda POR TÍTULO (no por torrent), igual que la app Android.
let PLAYING = null
let lastProgressSave = 0
let EPISODE_CTX = null // episodio cuyas fuentes se están viendo en la ficha
let PLAYING_EPISODE = null // episodio que se está reproduciendo (para "siguiente")

// Guarda la posición de reproducción en el servidor (throttled vía llamador)
function saveProgress () {
  if (!PLAYING || !CURRENT_USER) return
  const position = player.currentTime
  if (!position || position < 5) return
  const duration = isFinite(player.duration) ? player.duration : 0
  const { tmdbId, type, season, episode, name, poster } = PLAYING
  const prev = progOf(type, tmdbId, season, episode)
  saveEntries([H.advance(prev, {
    key: H.keyOf(type, tmdbId, season, episode),
    titleId: H.titleIdOf(type, tmdbId, season),
    tmdbId,
    type,
    ...(season > 0 ? { season, episode: episode > 0 ? episode : 1 } : {}),
    name,
    poster,
    position: Math.round(position),
    duration: Math.round(duration),
    updatedAt: new Date().toISOString()
  })])
}

player.addEventListener('timeupdate', () => {
  if (!PLAYING || Date.now() - lastProgressSave < 10000) return
  lastProgressSave = Date.now()
  saveProgress()
})
player.addEventListener('pause', () => { if (PLAYING) saveProgress() })

// ---- Siguiente capítulo ----
function nextEpisodeOf (ctx) {
  const n = ctx && H.nextEpisode(ctx.episodes || {}, ctx.season, ctx.episode)
  return n ? { ...ctx, ...n } : null
}

let nextTimer = null
function showNext (countdown) {
  const next = nextEpisodeOf(PLAYING_EPISODE)
  const btn = $('player-next')
  if (!next) return
  const label = `▶ Siguiente: T${next.season} E${next.episode}`
  btn.disabled = false
  btn.classList.remove('hidden')
  if (!countdown) { btn.textContent = label; return }
  let left = 6
  clearInterval(nextTimer)
  const tick = () => {
    btn.textContent = `${label} (${left})`
    if (left-- === 0) { clearInterval(nextTimer); btn.click() }
  }
  tick()
  nextTimer = setInterval(tick, 1000)
}
// Aparece en los créditos, sin esperar a que acaben
player.addEventListener('timeupdate', () => {
  if (player.duration > 300 && player.duration - player.currentTime < 40 && $('player-next').classList.contains('hidden')) showNext(false)
})
player.addEventListener('ended', () => { saveProgress(); showNext(true) })
player.addEventListener('error', () => {
  if (!player.getAttribute('src')) return
  playerNote.textContent = 'El navegador no puede con este vídeo (suele ser el formato o el audio Dolby). Prueba otro enlace.'
})

$('player-next').addEventListener('click', async () => {
  const next = nextEpisodeOf(PLAYING_EPISODE)
  if (!next) return
  const btn = $('player-next')
  clearInterval(nextTimer)
  btn.disabled = true
  btn.textContent = `Buscando T${next.season} E${next.episode}…`
  try {
    const params = new URLSearchParams({
      query: next.query, type: 'series', source: 'all',
      season: next.season, episode: next.episode
    })
    const res = await api('/api/search?' + params.toString())
    const data = await res.json()
    if (!res.ok || !data.success || !data.streams.length) {
      throw new Error('No hay fuentes para el siguiente episodio.')
    }
    if (!RD.configured) throw new Error('Conecta Real-Debrid en Ajustes para el siguiente capítulo.')
    const d = { type: 'series', tmdbId: next.tmdbId }
    const where = { season: next.season, episode: next.episode }
    let r = null
    for (const s of rankStreams(data.streams, d, where).slice(0, 5)) {
      r = await rdStream(s, where).catch(() => null)
      if (r && r.ready) { remember(d, s); break }
    }
    if (overlay.classList.contains('hidden')) return // se ha cerrado mientras tanto
    if (!r || !r.ready) throw new Error('El siguiente capítulo todavía no está listo en Real-Debrid. Prueba en un rato.')
    saveProgress()
    startPlayer(r, {
      tmdbId: next.tmdbId, type: 'series', season: next.season, episode: next.episode, name: next.title, poster: next.poster
    }, next)
    EPISODE_CTX = next
  } catch (err) {
    toast(err.message, true)
    btn.classList.add('hidden')
  }
})

// Cambiar de enlace con el vídeo puesto: se elige otro y sigue por donde iba.
$('player-links').addEventListener('click', async () => {
  const now = PLAYING
  if (!now) return
  const where = now.episode > 0 ? { season: now.season, episode: now.episode } : {}
  const d = { type: now.type, tmdbId: now.tmdbId }
  const same = DETAIL && DETAIL.type === d.type && DETAIL.tmdbId === d.tmdbId ? DETAIL : null
  const query = (PLAYING_EPISODE && PLAYING_EPISODE.query) || (same && (same.originalTitle || same.title)) || now.name
  const btn = $('player-links')
  const wasPlaying = !player.paused
  btn.disabled = true
  btn.textContent = 'Buscando…'
  try {
    const res = await api('/api/search?' + new URLSearchParams({ query, type: d.type, source: 'all', ...where }))
    const data = await res.json()
    if (PLAYING !== now) return
    if (!res.ok || !data.success || !data.streams.length) throw new Error('No se han encontrado más enlaces.')
    let last = {}
    try { last = JSON.parse(localStorage.getItem(lastKey(d)) || '{}') } catch {}
    const list = rankStreams(data.streams, same ? { ...same } : d, where.episode ? where : undefined).slice(0, 40)
    player.pause()
    const box = $('pick-overlay')
    $('pick-list').innerHTML = list.map((s, i) =>
      `<button class="pick-row" data-i="${i}"><span>${escapeHtml(s.name || s.title)}</span><small>${s.infoHash === last.hash ? 'Viendo ahora · ' : ''}${escapeHtml([s.quality, s.size].filter((x) => x && x !== 'Unknown').join(' · '))}</small></button>`).join('')
    box.classList.remove('hidden')
    $('pick-list').querySelector('button').focus()
    $('pick-list').querySelectorAll('button').forEach((b) => b.addEventListener('click', async () => {
      const s = list[Number(b.dataset.i)]
      b.classList.add('loading')
      try {
        const r = await rdStream(s, where)
        if (PLAYING !== now) return
        if (!r.ready) { toast('Real-Debrid todavía no tiene ese. Prueba otro.', true); return }
        remember(d, s)
        const at = player.currentTime
        saveProgress()
        player.addEventListener('loadedmetadata', () => { try { player.currentTime = at } catch {} }, { once: true })
        player.src = r.url
        player.play().catch(() => {})
        box.classList.add('hidden')
      } catch (err) { toast(err.message, true) } finally { b.classList.remove('loading') }
    }))
  } catch (err) {
    toast(err.message, true)
    if (wasPlaying) player.play().catch(() => {})
  } finally {
    btn.disabled = false
    btn.textContent = 'Cambiar enlace'
  }
})

// Reproducción de la URL directa de Real-Debrid. `ctx` identifica el título
// para guardar el progreso ("continuar viendo" y "visto").
function openPlayerDirect (url, title, note, ctx) {
  playerTitle.textContent = title || 'Vídeo'
  playerSubs.innerHTML = ''
  clearInterval(nextTimer)
  PLAYING_EPISODE = null // quien conozca el episodio lo fija tras abrir
  $('player-next').classList.add('hidden')

  PLAYING = ctx && ctx.tmdbId > 0
    ? {
        tmdbId: ctx.tmdbId,
        type: ctx.type === 'series' ? 'series' : 'movie',
        season: ctx.season > 0 ? ctx.season : -1,
        episode: ctx.episode > 0 ? ctx.episode : -1,
        name: ctx.name || title || '',
        poster: ctx.poster || null
      }
    : null
  $('player-links').classList.toggle('hidden', !PLAYING || !RD.configured)
  lastProgressSave = Date.now()

  // Reanudar donde se quedó (ignora posiciones triviales o ya "vistas")
  if (PLAYING) {
    const saved = progOf(PLAYING.type, PLAYING.tmdbId, PLAYING.season, PLAYING.episode)
    if (saved && H.inProgress(saved)) {
      const target = saved.position
      player.addEventListener('loadedmetadata', function seekOnce () {
        player.removeEventListener('loadedmetadata', seekOnce)
        try { player.currentTime = target } catch {}
      })
      toast(`Reanudando en ${fmtTime(target)}`)
    }
  }

  player.src = url
  overlay.classList.remove('hidden')
  playerNote.textContent = note || 'Streaming directo desde Real-Debrid. Puedes adelantar.'
  player.play().catch(() => {})
}

function closePlayer () {
  saveProgress()
  clearInterval(nextTimer)
  PLAYING = null
  overlay.classList.add('hidden')
  player.pause()
  player.removeAttribute('src')
  player.load()
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {})
  // La ficha se pone al día con lo que se acaba de ver
  if (CURRENT_VIEW === 'detail' && DETAIL) {
    if (DETAIL.type === 'series' && DETAIL.seasons) {
      DETAIL.point = seriesPoint(DETAIL)
      if (DETAIL.point.season !== DETAIL.season) selectSeason(DETAIL.point.season)
      else renderEpisodes()
    }
    updatePlayButton()
  }
}
window.addEventListener('pagehide', () => { if (PLAYING) saveProgress() })
$('player-close').addEventListener('click', closePlayer)
overlay.addEventListener('click', (e) => { if (e.target === overlay) closePlayer() })
document.addEventListener('keydown', (e) => { if (e.key === 'Escape' && !overlay.classList.contains('hidden')) closePlayer() })

// ===================== Render de descargas y "continuar viendo" ==========
const globalStatsEl = $('global-stats')

function render () {
  if (!CURRENT_USER) return
  api('/api/rd/downloads').then((r) => (r.ok ? r.json() : null)).then((d) => {
    if (d && Array.isArray(d.downloads)) {
      RD_DOWNLOADS = d.downloads
      renderRdDownloads()
      updateGlobalStats()
    }
  }).catch(() => {})
  renderContinueRow()
}

// El backend no expone velocidad instantánea de las descargas de RD, así que
// mostramos solo cuántas hay en curso (y no una velocidad inventada).
function updateGlobalStats () {
  const active = RD_DOWNLOADS.filter((d) => d.status === 'downloading' || d.status === 'starting')
  globalStatsEl.innerHTML = RD_DOWNLOADS.length
    ? `<span class="stat-chip">${active.length} descargando · ${RD_DOWNLOADS.length} total</span>`
    : ''
  const badge = $('nav-lib-badge')
  badge.textContent = active.length
  badge.classList.toggle('hidden', active.length === 0)
}

// ---- Continuar viendo ----
// El progreso va por TÍTULO, así que reanudar abre la ficha del título (donde
// se eligen las fuentes) en el episodio correcto, igual que la app Android.
let lastContinueHtml = ''

const continueList = () => H ? H.continueItems(MY.progress, (id) => SERIES_EPISODES[id] || null).filter((i) => !CONFIG.catalogs || i.prog.type === CATALOG_TYPE).slice(0, 20) : []

// Para ofrecer el capítulo siguiente hay que saber cuántos hay emitidos
async function loadContinueEpisodes () {
  if (!CONFIG.catalogs) return
  const ids = H.titles(MY.progress).filter((p) => p.type === 'series' && p.watched && !p.hidden).map((p) => p.tmdbId)
    .filter((id) => !SERIES_EPISODES[id]).slice(0, 12)
  await Promise.all(ids.map(async (id) => {
    try {
      const d = await (await api('/api/title/series/' + id)).json()
      if (d.success) SERIES_EPISODES[id] = airedOf(d)
    } catch {}
  }))
  if (ids.length) renderContinueRow()
}

function renderContinueRow () {
  const el = $('continue-row')
  if (!el) return
  const items = continueList()
  const html = items.length
    ? '<div class="catalog-row"><h3 class="catalog-head">Continuar viendo</h3><div class="poster-row">' + items.map(({ prog: p, season, episode, isNext }) => {
      const pct = !isNext && p.duration ? Math.min(100, Math.round(p.position / p.duration * 100)) : 0
      const left = pct ? Math.max(1, Math.round((p.duration - p.position) / 60)) : 0
      const sub = [season > 0 ? `T${season} E${episode}` : '', isNext ? 'Siguiente' : left ? `Quedan ${left} min` : ''].filter(Boolean).join(' · ')
      return `
        <div class="poster-card continue" data-key="${escapeHtml(p.key)}">
          <button class="poster-img" data-resume aria-label="Seguir viendo ${escapeHtml(p.name)}">
            ${p.poster ? `<img loading="lazy" src="${escapeHtml(p.poster)}" alt="" />` : `<span class="poster-ph">${escapeHtml(p.name)}</span>`}
            <span class="poster-play">${PLAY_ICON}</span>
            <span class="shot-bar"><i style="width:${pct}%"></i></span>
          </button>
          <button class="poster-x" data-forget title="Quitar de aquí" aria-label="Quitar de aquí">✕</button>
          <span class="poster-meta">
            <span class="poster-title">${escapeHtml(p.name || 'Vídeo')}</span>
            <span class="poster-year">${sub}</span>
          </span>
        </div>`
    }).join('') + '</div></div>'
    : ''
  if (html === lastContinueHtml) return
  lastContinueHtml = html
  el.innerHTML = html
  el.querySelectorAll('.continue').forEach((c) => {
    const it = items.find((x) => x.prog.key === c.dataset.key)
    c.querySelector('[data-resume]').addEventListener('click', () => openDetail(
      { wid: it.prog.titleId, title: it.prog.name, type: it.prog.type },
      { season: it.season, episode: it.episode }
    ))
    // Se quita de la fila, pero no se pierde ni lo visto ni por dónde se iba
    c.querySelector('[data-forget]').addEventListener('click', () =>
      saveEntries([{ ...it.prog, hidden: true, updatedAt: new Date().toISOString() }]))
  })
}

// ---- Descargas Real-Debrid (archivos bajados a disco desde enlaces RD) ----
let lastRdDownloadsHtml = ''

function renderRdDownloads () {
  const el = $('rd-downloads')
  if (!el) return
  let html = ''
  if (RD_DOWNLOADS.length) {
    html = '<div class="downloads-list">' + RD_DOWNLOADS.map((d) => {
      const pct = d.size ? Math.min(100, Math.round(d.downloaded / d.size * 100)) : 0
      const statusTag = d.status === 'done'
        ? '<span class="tag offline">✓ sin conexión</span>'
        : (d.status === 'downloading' || d.status === 'starting')
            ? `<span class="tag">descargando ${pct}%</span>`
            : d.status === 'error'
              ? `<span class="tag danger">error${d.error ? ': ' + escapeHtml(d.error) : ''}</span>`
              : '<span class="tag">interrumpida</span>'
      let btns = ''
      if (d.status === 'done') btns += `<button class="btn-play" data-rd-play="${d.id}">▶ Ver</button>`
      if (d.canRetry) btns += `<button class="btn-play alt" data-rd-retry="${d.id}">↻ Reanudar</button>`
      btns += `<button class="btn-icon danger" data-rd-remove="${d.id}" title="Eliminar descarga">🗑</button>`
      return `
        <div class="torrent-card">
          <div class="torrent-head">
            <div class="torrent-name">${escapeHtml(d.name)} ${statusTag}</div>
            <div class="torrent-actions">${btns}</div>
          </div>
          ${d.status !== 'done' ? `<div class="continue-bar"><div style="width:${pct}%"></div></div>` : ''}
          <div class="fmeta">${fmtBytes(d.downloaded)}${d.size ? ' / ' + fmtBytes(d.size) : ''}</div>
        </div>`
    }).join('') + '</div>'
  } else html = '<p class="empty">Aquí sale lo que descargues para verlo sin conexión.</p>'
  if (html !== lastRdDownloadsHtml) {
    lastRdDownloadsHtml = html
    el.innerHTML = html
    el.querySelectorAll('[data-rd-play]').forEach((b) => b.addEventListener('click', () => {
      const d = RD_DOWNLOADS.find((x) => x.id === b.dataset.rdPlay)
      if (d) openPlayerDirect(API_BASE + '/rd-file/' + d.id, d.name, 'Archivo descargado en el servidor.', d.title)
    }))
    el.querySelectorAll('[data-rd-retry]').forEach((b) => b.addEventListener('click', async () => {
      try { await api('/api/rd/downloads/' + b.dataset.rdRetry + '/retry', { method: 'POST' }); render() } catch {}
    }))
    el.querySelectorAll('[data-rd-remove]').forEach((b) => b.addEventListener('click', async () => {
      const withFiles = confirm('¿Eliminar también el archivo del disco?\n\nAceptar = borrar archivo · Cancelar = solo quitar de la lista')
      try { await api('/api/rd/downloads/' + b.dataset.rdRemove + '?files=' + withFiles, { method: 'DELETE' }); render() } catch {}
    }))
  }
}

// ===================== Ajustes =====================

// --- Perfiles (gestión) ---
function renderProfilesSettings () {
  const el = $('profiles-list')
  el.innerHTML = PROFILES.map((p) => `
    <div class="profile-row" data-pid="${escapeHtml(p.id)}">
      <button class="profile-avatar small ${p.kids ? 'kids' : ''}" data-edit-avatar="${escapeHtml(p.id)}" title="Cambiar imagen">${avatarInner(p)}</button>
      <span class="profile-row-name">${escapeHtml(p.name)}${ACTIVE_PROFILE && ACTIVE_PROFILE.id === p.id ? ' <span class="tag">activo</span>' : ''}</span>
      <label class="check"><input type="checkbox" data-kids-toggle="${escapeHtml(p.id)}" ${p.kids ? 'checked' : ''}/> Infantil</label>
      <button class="btn-icon danger" data-del-profile="${escapeHtml(p.id)}" ${PROFILES.length <= 1 ? 'disabled' : ''} title="Eliminar perfil">✕</button>
    </div>`).join('')

  el.querySelectorAll('[data-edit-avatar]').forEach((b) => b.addEventListener('click', () => {
    const pid = b.dataset.editAvatar
    const p = PROFILES.find((x) => x.id === pid)
    openAvatarEditor(p && p.avatar, async (val) => {
      try {
        const res = await api('/api/me/profiles/' + encodeURIComponent(pid), {
          method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ avatar: val })
        })
        const data = await res.json()
        if (!res.ok) throw new Error(data.error || 'Error')
        if (p) p.avatar = data.profile.avatar
        if (ACTIVE_PROFILE && ACTIVE_PROFILE.id === pid) { ACTIVE_PROFILE.avatar = data.profile.avatar; $('user-avatar').innerHTML = avatarInner(ACTIVE_PROFILE) }
        cloudSaveProfiles()
        renderProfilesSettings()
        toast('Imagen del perfil actualizada.')
      } catch (err) { toast(err.message, true) }
    })
  }))

  el.querySelectorAll('[data-kids-toggle]').forEach((c) => c.addEventListener('change', async () => {
    const pid = c.dataset.kidsToggle
    try {
      const res = await api('/api/me/profiles/' + encodeURIComponent(pid), {
        method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ kids: c.checked })
      })
      const data = await res.json()
      if (!res.ok) throw new Error(data.error || 'Error')
      const p = PROFILES.find((x) => x.id === pid)
      if (p) p.kids = data.profile.kids
      if (ACTIVE_PROFILE && ACTIVE_PROFILE.id === pid) { ACTIVE_PROFILE.kids = data.profile.kids; applyKidsMode(); loadCatalogs() }
      cloudSaveProfiles()
      toast(`Perfil "${data.profile.name}" ${data.profile.kids ? 'ahora es infantil' : 'ya no es infantil'}.`)
    } catch (err) { toast(err.message, true); c.checked = !c.checked }
  }))

  el.querySelectorAll('[data-del-profile]').forEach((b) => b.addEventListener('click', async () => {
    const pid = b.dataset.delProfile
    const p = PROFILES.find((x) => x.id === pid)
    if (!p || !confirm(`¿Eliminar el perfil "${p.name}" y todos sus favoritos e historial?`)) return
    try {
      const res = await api('/api/me/profiles/' + encodeURIComponent(pid), { method: 'DELETE' })
      const data = await res.json()
      if (!res.ok) throw new Error(data.error || 'Error')
      PROFILES = PROFILES.filter((x) => x.id !== pid)
      if (CLOUD_DOC && CLOUD_DOC.states) delete CLOUD_DOC.states[pid]
      cloudSaveProfiles()
      if (cloudRef) cloudRef.update({ ['states.' + pid]: firebase.firestore.FieldValue.delete() }).catch(() => {})
      renderProfilesSettings()
      if (ACTIVE_PROFILE && ACTIVE_PROFILE.id === pid) selectProfile(PROFILES[0])
    } catch (err) { toast(err.message, true) }
  }))
}

$('switch-profile-btn').addEventListener('click', showProfilePicker)

// --- Idioma de catálogos ---
$('setting-lang').addEventListener('change', () => {
  saveSettings({ language: $('setting-lang').value })
  loadCatalogs()
  loadRecommendations()
  loadGenres()
})

// --- Idioma preferido de las fuentes ---
$('setting-source-lang').addEventListener('change', () => {
  saveSettings({ sourceLang: $('setting-source-lang').value })
  if (LAST_RESULTS.length) renderResults(LAST_RESULTS)
})

// --- Carpetas del servidor ---
async function loadServerDirs () {
  try {
    const res = await api('/api/settings/server')
    if (!res.ok) return
    const d = await res.json()
    $('setting-download-dir').value = d.downloadDir || ''
  } catch {}
}

$('save-dirs-btn').addEventListener('click', async () => {
  const statusEl = $('dirs-status')
  statusEl.classList.remove('error')
  statusEl.textContent = 'Guardando…'
  try {
    const res = await api('/api/settings/server', {
      method: 'PUT',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ downloadDir: $('setting-download-dir').value.trim() })
    })
    const data = await res.json()
    if (!res.ok) throw new Error(data.error || 'Error')
    $('setting-download-dir').value = data.downloadDir
    statusEl.textContent = 'Carpeta guardada. Se aplica a las descargas nuevas.'
  } catch (err) {
    statusEl.classList.add('error')
    statusEl.textContent = err.message
  }
})

// --- Real-Debrid ---
async function loadRdStatus () {
  try {
    const res = await api('/api/rd/status')
    if (res.ok) RD = await res.json()
  } catch {}
  renderRdConfig()
}

function renderRdConfig () {
  const el = $('rd-config')
  if (RD.configured) {
    el.innerHTML = `
      <div class="settings-row">
        <span class="rd-badge">⚡ Conectado</span>
        <span class="mono">${escapeHtml(RD.tokenMask || '')}</span>
        <button id="rd-remove-btn" class="btn-ghost">Desconectar</button>
      </div>`
    $('rd-remove-btn').addEventListener('click', async () => {
      try {
        await api('/api/rd/token', { method: 'DELETE' })
        cloudSaveRdToken(null)
        RD = { configured: false }
        renderRdConfig()
        toast('Token de Real-Debrid eliminado de tu cuenta.')
      } catch {}
    })
  } else {
    el.innerHTML = `
      <div class="settings-row">
        <input type="password" id="rd-token-input" placeholder="Pega aquí tu token de Real-Debrid" autocomplete="off" />
        <button id="rd-save-btn" class="btn-primary">Conectar</button>
      </div>`
    $('rd-save-btn').addEventListener('click', async () => {
      const statusEl = $('rd-status')
      statusEl.classList.remove('error')
      statusEl.textContent = 'Validando token con Real-Debrid…'
      try {
        const token = $('rd-token-input').value.trim()
        const res = await api('/api/rd/token', {
          method: 'PUT', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ token })
        })
        const data = await res.json()
        if (!res.ok) throw new Error(data.error || 'Error')
        RD = data
        cloudSaveRdToken(token)
        renderRdConfig()
        statusEl.textContent = `Conectado como ${data.rdUser.username}${data.rdUser.premium ? ' (premium)' : ' (SIN premium: RD no funcionará)'}.`
      } catch (err) {
        statusEl.classList.add('error')
        statusEl.textContent = err.message
      }
    })
  }
}

// ===================== Init =====================
initFirebase()
toggleSeasonFields()
setupApkOffer()
checkSession()
