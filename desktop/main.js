// Okno aplikacji na Windows: ładuje zawsze najnowszą wersję z GitHub Pages,
// a bez internetu otwiera wersję wbudowaną (odtwarzacz plików działa offline).
const { app, BrowserWindow, shell, Menu } = require('electron');
const path = require('path');
const URL = 'https://strzygatv.github.io/kill-your-ears-player/#radio';
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');
if (!app.requestSingleInstanceLock()) app.quit();
let win;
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
  win.webContents.setUserAgent(win.webContents.getUserAgent() + ' KillYourEarsApp/desktop');
  win.webContents.setWindowOpenHandler(({ url }) => { shell.openExternal(url); return { action: 'deny' }; });
  win.webContents.on('will-navigate', (e, url) => { if (!url.startsWith('https://strzygatv.github.io/') && !url.startsWith('file:')) { e.preventDefault(); shell.openExternal(url); } });
  win.webContents.on('did-fail-load', (e, code, desc, url, isMain) => { if (isMain && !url.startsWith('file:')) win.loadFile(path.join(__dirname, 'app', 'index.html'), { hash: 'pliki' }); });
  win.webContents.on('before-input-event', (e, i) => { if (i.key === 'F11' && i.type === 'keyDown') win.setFullScreen(!win.isFullScreen()); if (i.key === 'F5' && i.type === 'keyDown') win.webContents.reloadIgnoringCache(); });
  win.loadURL(URL);
}
app.on('second-instance', () => { if (win) { if (win.isMinimized()) win.restore(); win.focus(); } });
app.whenReady().then(create);
app.on('window-all-closed', () => app.quit());
