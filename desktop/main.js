// Okno aplikacji na Windows: ładuje zawsze najnowszą wersję z GitHub Pages,
// a bez internetu otwiera wersję wbudowaną (odtwarzacz plików działa offline).
const { app, BrowserWindow, shell, Menu, Tray, nativeImage, protocol, net } = require('electron');
// Stacje nadające tylko po HTTP: strona jest na HTTPS, więc Chromium by je blokował albo podmieniał na HTTPS.
// Dźwięk idzie przez własny bezpieczny adres kyes://s/?u=<adres>, który pobiera strumień w tle.
protocol.registerSchemesAsPrivileged([{ scheme: 'kyes', privileges: { standard: true, secure: true, stream: true, supportFetchAPI: true, corsEnabled: true, bypassCSP: true } }]);
const fs = require('fs');
let autoUpdater = null;
try { autoUpdater = require('electron-updater').autoUpdater; } catch (e) { }
const path = require('path');
const URL = 'https://strzygatv.github.io/kill-your-ears-player/#radio';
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
function kyeProto() {
  protocol.handle('kyes', async req => {
    try {
      const q = new URL(req.url), u = q.searchParams.get('u') || '';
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
  win.webContents.setUserAgent(win.webContents.getUserAgent() + ' KillYourEarsApp/desktop KyeHttp/1 KyeIcy2/1 KyeVer/' + app.getVersion() + (autoUpdater && !process.env.PORTABLE_EXECUTABLE_DIR && app.isPackaged ? ' KyeAuto/1' : ''));
  win.webContents.setWindowOpenHandler(({ url }) => { shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('https://strzygatv.github.io/') && !url.startsWith('file:')) { e.preventDefault(); shell.openExternal(url); } });
  win.webContents.on('did-fail-load', (e, code, desc, url, isMain) => { if (isMain && !url.startsWith('file:')) win.loadFile(path.join(__dirname, 'app', 'index.html'), { hash: 'pliki' }); });
  win.webContents.on('before-input-event', (e, i) => { if (i.key === 'F11' && i.type === 'keyDown') win.setFullScreen(!win.isFullScreen()); if (i.key === 'F5' && i.type === 'keyDown') win.webContents.reloadIgnoringCache(); });
  // Bateria laptopa: schowane okno nie rysuje wskaźników (muzyka gra dalej).
  const bg = b => { if (win) win.webContents.executeJavaScript('window.__kyeBg&&window.__kyeBg(' + b + ')').catch(() => {}); };
  win.on('hide', () => bg(true)); win.on('minimize', () => bg(true)); win.on('show', () => bg(false)); win.on('restore', () => bg(false));
  win.on('minimize', e => { if (tcfg.minToTray && tray) { e.preventDefault(); win.hide(); } });
  win.on('close', e => { if (!quitting && tcfg.closeToTray && tray) { e.preventDefault(); win.hide(); } });
  win.loadURL(URL);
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
