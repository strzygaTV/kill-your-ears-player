// Okno aplikacji na Windows: ładuje zawsze najnowszą wersję z GitHub Pages,
// a bez internetu otwiera wersję wbudowaną (odtwarzacz plików działa offline).
const { app, BrowserWindow, shell, Menu, Tray, nativeImage, protocol, net } = require('electron');
/* na zewnątrz tylko zwykłe strony i poczta */
const otworzNaZewnatrz = url => { try { if (/^(https?|mailto):$/.test(new URL(url).protocol)) shell.openExternal(url); } catch (e) { } };
// Stacje nadające tylko po HTTP: strona jest na HTTPS, więc Chromium by je blokował albo podmieniał na HTTPS.
// Dźwięk idzie przez własny bezpieczny adres kyes://s/?u=<adres>, który pobiera strumień w tle.
protocol.registerSchemesAsPrivileged([{ scheme: 'kyes', privileges: { standard: true, secure: true, stream: true, supportFetchAPI: true, corsEnabled: true, bypassCSP: true } }]);
const fs = require('fs');
let autoUpdater = null;
try { autoUpdater = require('electron-updater').autoUpdater; } catch (e) { }
const path = require('path');
const START_URL = 'https://strzygatv.github.io/kill-your-ears-player/#radio';
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');
if (!app.requestSingleInstanceLock()) app.quit();
let win, tray, quitting = false;
// Ustawienia zasobnika (zapisywane w profilu użytkownika)
const CFG = () => path.join(app.getPath('userData'), 'tray.json');
let tcfg = { minToTray: true, closeToTray: false };
try { tcfg = Object.assign(tcfg, JSON.parse(fs.readFileSync(CFG(), 'utf8'))); } catch (e) { }
const saveCfg = () => { try { fs.writeFileSync(CFG(), JSON.stringify(tcfg)); } catch (e) { } };
const cmd = c => { if (win) win.webContents.executeJavaScript(`window.__kyeCmd&&window.__kyeCmd(${JSON.stringify(c)})`).catch(() => {}); };
const show = () => { if (!win) return; win.show(); if (win.isMinimized()) win.restore(); win.focus(); };
let playing = false, nowTitle = '';
function trayMenu() {
  if (!tray) return;
  tray.setToolTip(nowTitle ? ('KILL YOUR EARS — ' + nowTitle).slice(0, 120) : 'strzygatv KILL YOUR EARS player');
  tray.setContextMenu(Menu.buildFromTemplate([
    { label: nowTitle ? nowTitle.slice(0, 60) : 'Nic nie gra', enabled: false },
    { type: 'separator' },
    { label: playing ? '❚❚  Pauza' : '▶  Odtwarzaj', click: () => cmd('toggle') },
    { label: '▶▶  Następny', click: () => cmd('next') },
    { label: '◀◀  Poprzedni', click: () => cmd('prev') },
    { label: '■  Stop', click: () => cmd('stop') },
    { type: 'separator' },
    { label: 'Pokaż okno', click: show },
    { label: 'Minimalizuj do zasobnika', type: 'checkbox', checked: tcfg.minToTray, click: i => { tcfg.minToTray = i.checked; saveCfg(); } },
    { label: 'Zamknięcie okna chowa do zasobnika', type: 'checkbox', checked: tcfg.closeToTray, click: i => { tcfg.closeToTray = i.checked; saveCfg(); } },
    { type: 'separator' },
    { label: 'Zakończ', click: () => { quitting = true; app.quit(); } }
  ]));
}
function makeTray() {
  const img = nativeImage.createFromPath(path.join(__dirname, 'icon.png')).resize({ width: 16, height: 16 });
  tray = new Tray(img);
  tray.on('click', () => { if (win && win.isVisible() && !win.isMinimized()) win.hide(); else show(); });
  tray.on('double-click', show);
  trayMenu();
}
async function poll() {
  if (!win) return;
  try {
    const s = await win.webContents.executeJavaScript('window.__kyeState?window.__kyeState():null');
    if (s) {
      const p = s.mode === 'play' || s.mode === 'load', t = s.mode === 'stop' && !p ? '' : [s.title, s.sub].filter(Boolean).join(' — ');
      if (p !== playing || t !== nowTitle) { playing = p; nowTitle = t; trayMenu(); }
    }
  } catch (e) { }
}
// Tytuły utworów (ICY / RDS): prosimy serwer o metadane, wycinamy je ze strumienia i podajemy stronie pod kyes://meta/?u=
const icyTitles = new Map();
function icyDemux(body, metaint, key) {
  const rd = body.getReader(); let left = metaint, mlen = -1, mbuf = null, mpos = 0;
  return new ReadableStream({
    async pull(ctl) {
     for (;;) {   // czytaj dalej, aż będzie co oddać (sam kawałek metadanych nie może zatrzymać strumienia)
      const { done, value } = await rd.read();
      if (done) { ctl.close(); return; }
      const out = []; let i = 0;
      while (i < value.length) {
        if (mlen < 0 && left > 0) { const n = Math.min(left, value.length - i); out.push(value.subarray(i, i + n)); i += n; left -= n; }
        else if (mlen < 0) { mlen = value[i++] * 16; mbuf = Buffer.alloc(mlen); mpos = 0; if (mlen === 0) { mlen = -1; left = metaint; } }
        else { const n = Math.min(mlen - mpos, value.length - i); value.subarray(i, i + n).forEach((v, k) => { mbuf[mpos + k] = v; }); mpos += n; i += n;
          if (mpos >= mlen) { const t = (mbuf.toString('utf8').match(/StreamTitle='([^;]*)';/) || [])[1]; if (t !== undefined && t.trim()) icyTitles.set(key, t.trim()); mlen = -1; left = metaint; } }
      }
      if (out.length) { ctl.enqueue(Buffer.concat(out)); return; }
     }
    },
    cancel() { try { rd.cancel(); } catch (e) { } }
  });
}

// Pliki z dysku dla eksploratora muzyki: kyes://fs/ls?p=<folder>, kyes://fs/all?p=<folder>, kyes://fs/f?p=<plik>
const AUDX = /\.(mp3|flac|ogg|oga|opus|m4a|aac|wav|webm)$/i;
const MIME = { mp3: 'audio/mpeg', flac: 'audio/flac', ogg: 'audio/ogg', oga: 'audio/ogg', opus: 'audio/ogg', m4a: 'audio/mp4', aac: 'audio/aac', wav: 'audio/wav', webm: 'audio/webm' };
const jres = o => new Response(JSON.stringify(o), { headers: { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*', 'Cache-Control': 'no-store' } });
const cmpPl = (a, b) => a.localeCompare(b, 'pl', { numeric: true, sensitivity: 'base' });
const skip = n => n.startsWith('.') || n.startsWith('$') || /^(System Volume Information|node_modules)$/i.test(n);
async function kyeFs(q, req) {
  const p = q.searchParams.get('p') || '', fsp = fs.promises;
  if (q.pathname === '/ls') {
    if (!p) {
      const dirs = [];
      for (const [n, k] of [['Muzyka', 'music'], ['Pobrane', 'downloads'], ['Pulpit', 'desktop'], ['Folder domowy', 'home']]) { try { const x = app.getPath(k); if (fs.existsSync(x)) dirs.push({ n, p: x, k: 'place' }); } catch (e) { } }
      if (process.platform === 'win32') { for (let c = 67; c <= 90; c++) { const d = String.fromCharCode(c) + ':\\'; try { if (fs.existsSync(d)) dirs.push({ n: 'Dysk ' + d.slice(0, 2), p: d, k: 'drive' }); } catch (e) { } } }
      else dirs.push({ n: 'Dysk /', p: '/', k: 'drive' });
      return jres({ p: '', up: null, dirs, files: [] });
    }
    const ents = await fsp.readdir(p, { withFileTypes: true });
    const dirs = [], files = [];
    for (const e of ents) {
      if (skip(e.name)) continue;
      const fp = path.join(p, e.name);
      let isDir = e.isDirectory(), isFile = e.isFile();
      if (e.isSymbolicLink()) { try { const s = await fsp.stat(fp); isDir = s.isDirectory(); isFile = s.isFile(); } catch (x) { continue; } }
      if (isDir) dirs.push({ n: e.name, p: fp });
      else if (isFile && AUDX.test(e.name)) { let s = 0; try { s = (await fsp.stat(fp)).size; } catch (x) { } files.push({ n: e.name, p: fp, s }); }
    }
    dirs.sort((a, b) => cmpPl(a.n, b.n)); files.sort((a, b) => cmpPl(a.n, b.n));
    const up = path.dirname(p) === p ? '' : path.dirname(p);
    return jres({ p, up, dirs, files });
  }
  if (q.pathname === '/all') {
    const out = [];
    const walk = async (d, depth) => {
      if (out.length >= 20000 || depth > 16) return;
      let ents; try { ents = await fsp.readdir(d, { withFileTypes: true }); } catch (e) { return; }
      const fl = ents.filter(e => e.isFile() && AUDX.test(e.name)).map(e => e.name).sort(cmpPl);
      for (const n of fl) out.push({ p: path.join(d, n), s: 0 });
      const dl = ents.filter(e => e.isDirectory() && !skip(e.name)).map(e => e.name).sort(cmpPl);
      for (const n of dl) await walk(path.join(d, n), depth + 1);
    };
    await walk(p, 0);
    return jres({ p, files: out });
  }
  if (q.pathname === '/f') {
    if (!AUDX.test(p)) return new Response('no', { status: 403 });
    const st = await fsp.stat(p), size = st.size;
    const ext = (p.match(/\.([^.]+)$/) || [, ''])[1].toLowerCase();
    const h = { 'Content-Type': MIME[ext] || 'application/octet-stream', 'Accept-Ranges': 'bytes', 'Access-Control-Allow-Origin': '*' };
    let a = 0, b = size - 1, status = 200;
    if (q.searchParams.has('a')) { a = Math.max(0, +q.searchParams.get('a') || 0); b = Math.min(size, +q.searchParams.get('b') || size) - 1; }
    else { const rg = /bytes=(\d*)-(\d*)/.exec(req.headers.get('range') || ''); if (rg) { if (rg[1] === '') { a = Math.max(0, size - +rg[2]); } else { a = +rg[1]; if (rg[2] !== '') b = Math.min(size - 1, +rg[2]); } status = 206; h['Content-Range'] = 'bytes ' + a + '-' + b + '/' + size; } }
    if (b < a) { h['Content-Length'] = '0'; return new Response('', { status, headers: h }); }
    h['Content-Length'] = String(b - a + 1);
    const { Readable } = require('stream');
    return new Response(Readable.toWeb(fs.createReadStream(p, { start: a, end: b })), { status, headers: h });
  }
  return new Response('bad', { status: 400 });
}
/* Nagrywanie radia: osobne połączenie ze stacją, bajty strumienia prosto do pliku w Muzyka\KillYourEars. */
let recCur = null;
async function kyeRec(q) {
  if (q.pathname === '/stop') {
    const c = recCur; if (!c) return jres({ ok: false });
    c.stop = true; try { c.ac.abort(); } catch (e) { }
    await c.done; recCur = null;
    return jres({ ok: true, path: c.file, bytes: c.n });
  }
  if (q.pathname === '/state') return jres(recCur ? { on: true, path: recCur.file, bytes: recCur.n, t: Date.now() - recCur.at } : { on: false });
  if (q.pathname !== '/start') return jres({ ok: false });
  const u = q.searchParams.get('u') || '';
  if (!/^https?:\/\//i.test(u)) return jres({ ok: false, err: 'adres' });
  if (recCur) return jres({ ok: false, err: 'już nagrywam' });
  const name = (q.searchParams.get('n') || 'Radio').replace(/[\\/:*?"<>|]+/g, ' ').replace(/\s+/g, ' ').trim().slice(0, 120) || 'Radio';
  const ac = new AbortController();
  const r = await net.fetch(u, { headers: { 'User-Agent': 'KillYourEars/1.0' }, redirect: 'follow', bypassCustomProtocolHandlers: true, signal: ac.signal });
  if (!r.ok || !r.body) return jres({ ok: false, err: 'stacja ' + r.status });
  const ct = (r.headers.get('content-type') || '').toLowerCase();
  const ext = /aac|aacp|mp4/.test(ct) ? 'aac' : /ogg|opus/.test(ct) ? 'ogg' : /flac/.test(ct) ? 'flac' : 'mp3';
  const dir = path.join(app.getPath('music'), 'KillYourEars');
  await fs.promises.mkdir(dir, { recursive: true });
  const file = path.join(dir, name + '.' + ext);
  const out = fs.createWriteStream(file);
  const c = { ac, file, n: 0, at: Date.now(), stop: false };
  c.done = (async () => {
    const rd = r.body.getReader();
    try { for (;;) { const { done, value } = await rd.read(); if (done || c.stop) break; c.n += value.length; if (!out.write(Buffer.from(value))) await new Promise(f => out.once('drain', f)); } }
    catch (e) { }
    await new Promise(f => out.end(f));
    if (recCur === c && !c.stop) recCur = null;
  })();
  recCur = c;
  return jres({ ok: true, path: file });
}
function kyeProto() {
  protocol.handle('kyes', async req => {
    try {
      const q = new URL(req.url), u = q.searchParams.get('u') || '';
      if (q.hostname === 'fs') return await kyeFs(q, req);
      if (q.hostname === 'rec') return await kyeRec(q);
      if (q.hostname === 'meta') return new Response(JSON.stringify({ t: icyTitles.get(u) || '' }), { headers: { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*', 'Cache-Control': 'no-store' } });
      if (!/^https?:\/\//i.test(u)) return new Response('bad', { status: 400 });
      const icy = q.searchParams.get('icy') === '1';
      const h = { 'User-Agent': 'KillYourEars/1.0' };
      if (icy) h['Icy-MetaData'] = '1';
      const rg = req.headers.get('range'); if (rg && !icy) h['Range'] = rg;
      let r, icyOn = icy;
      try { r = await net.fetch(u, { headers: h, redirect: 'follow', bypassCustomProtocolHandlers: true }); if (icy && !r.ok) throw new Error('st ' + r.status); }
      catch (e) { if (!icy) throw e; delete h['Icy-MetaData']; icyOn = false; r = await net.fetch(u, { headers: h, redirect: 'follow', bypassCustomProtocolHandlers: true }); }
      const out = new Headers({ 'Access-Control-Allow-Origin': '*', 'Cache-Control': 'no-store' });
      for (const k of ['content-type', 'icy-name', 'icy-br', 'icy-genre']) { const v = r.headers.get(k); if (v) out.set(k, v); }
      if (!icy) for (const k of ['content-length', 'content-range', 'accept-ranges']) { const v = r.headers.get(k); if (v) out.set(k, v); }
      const mi = parseInt(r.headers.get('icy-metaint') || '0', 10);
      const body = icyOn && mi > 0 && r.body ? icyDemux(r.body, mi, u) : r.body;
      return new Response(body, { status: r.status === 206 && icy ? 200 : r.status, headers: out });
    } catch (e) { return new Response('err', { status: 502 }); }
  });
}
function create() {
  win = new BrowserWindow({
    width: 1280, height: 820, minWidth: 720, minHeight: 520,
    backgroundColor: '#17191D', title: 'strzygatv KILL YOUR EARS player',
    icon: path.join(__dirname, 'icon.png'), autoHideMenuBar: true,
    webPreferences: { contextIsolation: true, allowRunningInsecureContent: true, backgroundThrottling: false }
  });
  Menu.setApplicationMenu(null);
  // Strumienie radia: dodaj zgodę CORS, żeby mierniki i korektor dostały dźwięk z każdej stacji.
  win.webContents.session.webRequest.onHeadersReceived((d, cb) => {
    if (!/^(media|xhr|other)$/.test(d.resourceType) || /strzygatv\.github\.io|api\.github\.com|radio-browser|musicbrainz|coverartarchive/.test(d.url)) return cb({});
    const h = {};
    for (const k of Object.keys(d.responseHeaders || {})) if (!/^access-control-allow-/i.test(k)) h[k] = d.responseHeaders[k];
    h['Access-Control-Allow-Origin'] = ['*'];
    cb({ responseHeaders: h });
  });
  win.webContents.setUserAgent(win.webContents.getUserAgent() + ' KillYourEarsApp/desktop KyeHttp/1 KyeIcy2/1 KyeFs/1 KyeRec/1 KyeVer/' + app.getVersion() + (autoUpdater && !process.env.PORTABLE_EXECUTABLE_DIR && app.isPackaged ? ' KyeAuto/1' : ''));
  win.webContents.setWindowOpenHandler(({ url }) => { otworzNaZewnatrz(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('https://strzygatv.github.io/') && !url.startsWith('file:')) { e.preventDefault(); otworzNaZewnatrz(url); } });
  win.webContents.on('did-fail-load', (e, code, desc, url, isMain) => { if (isMain && !url.startsWith('file:')) win.loadFile(path.join(__dirname, 'app', 'index.html'), { hash: 'pliki' }); });
  win.webContents.on('before-input-event', (e, i) => { if (i.key === 'F11' && i.type === 'keyDown') win.setFullScreen(!win.isFullScreen()); if (i.key === 'F5' && i.type === 'keyDown') win.webContents.reloadIgnoringCache(); });
  // Bateria laptopa: schowane okno nie rysuje wskaźników (muzyka gra dalej).
  const bg = b => { if (win) win.webContents.executeJavaScript('window.__kyeBg&&window.__kyeBg(' + b + ')').catch(() => {}); };
  win.on('hide', () => bg(true)); win.on('minimize', () => bg(true)); win.on('show', () => bg(false)); win.on('restore', () => bg(false));
  win.on('minimize', e => { if (tcfg.minToTray && tray) { e.preventDefault(); win.hide(); } });
  win.on('close', e => { if (!quitting && tcfg.closeToTray && tray) { e.preventDefault(); win.hide(); } });
  win.loadURL(START_URL);
}
app.on('second-instance', show);
app.on('before-quit', () => { quitting = true; });
// Automatyczna aktualizacja (wersja z instalatorem): pobiera w tle, podmienia przy pauzie/zamknięciu.
let updReady = false;
function setupUpdates() {
  if (!autoUpdater || process.env.PORTABLE_EXECUTABLE_DIR || !app.isPackaged) return;
  autoUpdater.autoDownload = true;
  autoUpdater.autoInstallOnAppQuit = true;
  autoUpdater.on('update-downloaded', () => {
    updReady = true;
    if (tray) tray.displayBalloon && tray.displayBalloon({ title: 'KILL YOUR EARS', content: 'Nowa wersja pobrana. Zainstaluje się sama przy najbliższej pauzie albo zamknięciu.' });
  });
  autoUpdater.on('error', () => { });
  const check = () => autoUpdater.checkForUpdates().catch(() => { });
  check(); setInterval(check, 3 * 60 * 60 * 1000);
  setInterval(() => { if (updReady && !playing) { quitting = true; autoUpdater.quitAndInstall(true, true); } }, 60 * 1000);
}
app.whenReady().then(() => { kyeProto(); create(); makeTray(); setInterval(poll, 1500); setupUpdates(); });
app.on('window-all-closed', () => app.quit());
