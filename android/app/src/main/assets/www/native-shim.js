/*
 * Прослойка для приложения Android. Подключается перед скриптами страницы и подменяет то,
 * чего нет во встроенном браузере или что он замедляет в фоне:
 *   - navigator.usb (WebUSB) → USB-хост Android;
 *   - setTimeout / setInterval → таймеры Android (браузерные в фоне срабатывают раз в секунду);
 *   - navigator.wakeLock → «не гасить экран»;
 *   - скачивание файлов через <a download> → папка «Загрузки/M54Live»;
 *   - navigator.clipboard.writeText → буфер обмена Android.
 * Кроме того: дополняет старый системный WebView (на магнитолах он часто старее Chrome), собирает ошибки
 * страницы для диагностики и показывает в шапке ненавязчивую отметку, когда вышла новая сборка приложения.
 * В обычном Chrome этот файл не загружается, страница работает как раньше.
 */
(function () {
  'use strict';
  const N = window.M54Native;
  if (!N) return;

  let info = {};
  try { info = JSON.parse(N.info()); } catch (e) {}
  window.M54_APP = info;
  document.documentElement.classList.add('m54-app');

  // ===== вызовы моста
  let seq = 1;
  const pending = new Map();
  window.__m54r = function (id, ok, json) {
    const p = pending.get(id);
    if (!p) return;
    pending.delete(id);
    let v = null;
    try { v = json ? JSON.parse(json) : null; } catch (e) {}
    if (ok) { p[0](v); return; }
    const err = new Error((v && v.message) || 'ошибка USB');
    if (v && v.name) err.name = v.name;
    p[1](err);
  };
  const call = (method, args) => new Promise((resolve, reject) => {
    const id = seq++;
    pending.set(id, [resolve, reject]);
    N.call(id, method, JSON.stringify(args || {}));
  });

  // ===== таймеры
  let nativeTimers = true;
  try { nativeTimers = localStorage.getItem('m54_nativeTimers') !== '0'; } catch (e) {}
  if (nativeTimers) {
    const timers = new Map();
    let nextId = 1;
    const fail = e => { if (typeof reportError === 'function') reportError(e); else console.error(e); };
    window.__m54t = function (id) {
      const t = timers.get(id);
      if (!t) return;
      if (t.every == null) timers.delete(id); else N.timer(id, t.every);
      try {
        if (typeof t.fn === 'function') t.fn.apply(window, t.args);
        else (0, eval)(String(t.fn));
      } catch (e) { fail(e); }
    };
    const add = (fn, ms, args, repeat) => {
      const id = nextId++;
      const delay = Math.max(repeat ? 1 : 0, Number(ms) || 0);
      timers.set(id, { fn, args, every: repeat ? delay : null });
      N.timer(id, Math.round(delay));
      return id;
    };
    const clear = id => { if (timers.delete(id)) N.clearTimer(id); };
    window.setTimeout = (fn, ms, ...args) => add(fn, ms, args, false);
    window.setInterval = (fn, ms, ...args) => add(fn, ms, args, true);
    window.clearTimeout = clear;
    window.clearInterval = clear;
  }

  // ===== WebUSB
  const toHex = data => {
    if (data == null) return '';
    let u;
    if (data instanceof ArrayBuffer) u = new Uint8Array(data);
    else if (ArrayBuffer.isView(data)) u = new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
    else u = Uint8Array.from(data);
    let s = '';
    for (let i = 0; i < u.length; i++) s += (u[i] < 16 ? '0' : '') + u[i].toString(16);
    return s;
  };
  const fromHex = s => {
    const u = new Uint8Array(s.length >> 1);
    for (let i = 0; i < u.length; i++) u[i] = parseInt(s.substr(i * 2, 2), 16);
    return u;
  };
  const TYPES = { standard: 0x00, class: 0x20, vendor: 0x40 };
  const RECIPIENTS = { device: 0, interface: 1, endpoint: 2, other: 3 };
  const requestType = (setup, dirIn) => (dirIn ? 0x80 : 0) | (TYPES[setup.requestType] || 0) | (RECIPIENTS[setup.recipient] || 0);

  class NativeUsbDevice {
    constructor(d) {
      this._id = d.id;
      this.vendorId = d.vendorId;
      this.productId = d.productId;
      this.productName = d.productName || '';
      this.manufacturerName = d.manufacturerName || '';
      this.serialNumber = '';
      this.opened = false;
      const interfaces = (d.interfaces || []).map(it => {
        const alternate = { alternateSetting: 0, interfaceClass: it.interfaceClass, endpoints: it.endpoints };
        return { interfaceNumber: it.interfaceNumber, alternate, alternates: [alternate], claimed: false };
      });
      this.configuration = { configurationValue: 1, configurationName: null, interfaces };
      this.configurations = [this.configuration];
    }
    async open() { await call('open', { id: this._id }); this.opened = true; }
    async close() { this.opened = false; await call('close', { id: this._id }); }
    async selectConfiguration() {}
    async claimInterface(n) {
      await call('claim', { id: this._id, iface: n });
      const it = this.configuration.interfaces.find(i => i.interfaceNumber === n);
      if (it) it.claimed = true;
    }
    async releaseInterface() {}
    async selectAlternateInterface() {}
    async reset() {}
    async forget() {}
    async controlTransferOut(setup, data) {
      const r = await call('ctrlOut', { id: this._id, rt: requestType(setup, false), req: setup.request, val: setup.value, idx: setup.index || 0, d: toHex(data) });
      return { status: 'ok', bytesWritten: r.n };
    }
    async controlTransferIn(setup, length) {
      const r = await call('ctrlIn', { id: this._id, rt: requestType(setup, true), req: setup.request, val: setup.value, idx: setup.index || 0, len: length });
      return { status: 'ok', data: new DataView(fromHex(r.d).buffer) };
    }
    async transferIn(endpoint, length) {
      const r = await call('in', { id: this._id, ep: endpoint, len: length });
      return { status: 'ok', data: new DataView(fromHex(r.d).buffer) };
    }
    async transferOut(endpoint, data) {
      const r = await call('out', { id: this._id, ep: endpoint, d: toHex(data) });
      return { status: 'ok', bytesWritten: r.n };
    }
  }

  const devices = new Map(); // один объект на устройство, как в WebUSB
  const wrap = d => {
    let dev = devices.get(d.id);
    if (!dev) { dev = new NativeUsbDevice(d); devices.set(d.id, dev); }
    return dev;
  };
  const usb = new EventTarget();
  usb.getDevices = async () => (await call('list')).map(wrap);
  usb.requestDevice = async options => wrap(await call('request', { filters: (options && options.filters) || [] }));
  window.__m54usb = function (type, d) {
    const dev = wrap(d);
    if (type === 'disconnect') { dev.opened = false; devices.delete(d.id); }
    const ev = new Event(type);
    ev.device = dev;
    usb.dispatchEvent(ev);
    const handler = usb['on' + type];
    if (typeof handler === 'function') handler.call(usb, ev);
  };
  Object.defineProperty(navigator, 'usb', { value: usb, configurable: true });

  // ===== экран
  const wakeLock = {
    request: async () => {
      N.keepScreen(true);
      const sentinel = new EventTarget();
      sentinel.released = false;
      sentinel.type = 'screen';
      sentinel.release = async () => {
        if (sentinel.released) return;
        sentinel.released = true;
        N.keepScreen(false);
        sentinel.dispatchEvent(new Event('release'));
      };
      return sentinel;
    },
  };
  try { Object.defineProperty(navigator, 'wakeLock', { value: wakeLock, configurable: true }); } catch (e) {}

  // ===== буфер обмена
  try {
    const clip = navigator.clipboard || {};
    clip.writeText = async text => { N.copy(String(text)); };
    if (!navigator.clipboard) Object.defineProperty(navigator, 'clipboard', { value: clip, configurable: true });
  } catch (e) {}

  // ===== скачивание файлов
  const base64 = u => {
    let s = '';
    for (let i = 0; i < u.length; i += 0x8000) s += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000));
    return btoa(s);
  };
  const isLocalFile = a => a.hasAttribute('download') && /^(blob|data):/.test(a.href);
  const save = async a => {
    const name = a.download || 'm54_file';
    const blob = await (await fetch(a.href)).blob();
    N.saveFile(name, blob.type || 'application/octet-stream', base64(new Uint8Array(await blob.arrayBuffer())));
  };
  const nativeClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (isLocalFile(this)) { save(this).catch(e => console.error(e)); return; }
    return nativeClick.call(this);
  };
  document.addEventListener('click', e => {
    const a = e.target && e.target.closest && e.target.closest('a[download]');
    if (a && isLocalFile(a) && e.isTrusted) { e.preventDefault(); save(a).catch(err => console.error(err)); }
  }, true);

  // ===== старый WebView: чего не хватает странице
  // Системный WebView на магнитолах обновляется отдельно от Chrome и бывает заметно старее.
  try {
    const C = window.CanvasRenderingContext2D && CanvasRenderingContext2D.prototype;
    if (C && !C.roundRect) {                     // появился в Chrome 99; без него рисование приборов обрывалось
      C.roundRect = function (x, y, w, h, r) {
        if (w < 0) { x += w; w = -w; }
        if (h < 0) { y += h; h = -h; }
        r = Array.isArray(r) ? Number(r[0]) || 0 : (typeof r === 'object' && r ? Number(r.x) || 0 : Number(r) || 0);
        r = Math.max(0, Math.min(r, w / 2, h / 2));
        this.moveTo(x + r, y);
        this.arcTo(x + w, y, x + w, y + h, r);
        this.arcTo(x + w, y + h, x, y + h, r);
        this.arcTo(x, y + h, x, y, r);
        this.arcTo(x, y, x + w, y, r);
        this.closePath();
      };
    }
    if (!Array.prototype.at) Object.defineProperty(Array.prototype, 'at', { value: function (i) { i = Math.trunc(i) || 0; return this[i < 0 ? this.length + i : i]; }, configurable: true, writable: true });
    if (!Object.hasOwn) Object.hasOwn = (o, k) => Object.prototype.hasOwnProperty.call(o, k);
    if (!String.prototype.replaceAll) String.prototype.replaceAll = function (a, b) { return a instanceof RegExp ? this.replace(a, b) : this.split(a).join(b); };
  } catch (e) {}
  const webview = (/Chrome\/(\d+)/.exec(navigator.userAgent) || [])[1] || '?';

  // ===== ошибки страницы: копим последние, чтобы было что прислать
  const errors = [];
  const noteError = text => {
    text = String(text).slice(0, 300);
    const last = errors[errors.length - 1];
    if (last && last.text === text) { last.n++; } else { errors.push({ text, n: 1, t: new Date().toISOString().slice(11, 19) }); if (errors.length > 20) errors.shift(); }
    renderInfo();
  };
  window.addEventListener('error', e => noteError((e.message || 'ошибка') + (e.filename ? ' @' + String(e.filename).split('/').pop() + ':' + e.lineno : '')));
  window.addEventListener('unhandledrejection', e => noteError('promise: ' + ((e.reason && (e.reason.message || e.reason)) || '?')));

  // ===== отметка о новой сборке и строка о приложении
  const RELEASE_API = 'https://api.github.com/repos/Greemq/m54-live/releases/tags/apk-latest';
  const RELEASE_PAGE = 'https://github.com/Greemq/m54-live/releases/tag/apk-latest';
  let update = null;       // { name, code, url } — если на GitHub сборка новее установленной
  let infoEl = null, chipEl = null;
  function renderInfo() {
    if (infoEl) {
      const n = errors.reduce((s, e) => s + e.n, 0);
      infoEl.textContent = 'Приложение ' + (info.version || '?') + (info.code ? ' (сборка ' + info.code + ')' : '') + ' · WebView ' + webview + ' · Android SDK ' + (info.sdk || '?') +
        ' · ошибок страницы: ' + n + (update ? ' · доступна сборка ' + (update.name || update.code) : '') + '. Нажмите, чтобы скопировать диагностику.';
    }
    if (chipEl) {
      chipEl.hidden = !update;
      if (update) { chipEl.href = update.url; chipEl.title = 'Новая сборка ' + (update.name || update.code) + '. Скачать и установить поверх.'; }
    }
  }
  function diagnostics() {
    return ['M54 Live ' + (info.version || '?') + ' сборка ' + (info.code || '?'), 'SDK ' + (info.sdk || '?') + ', WebView ' + webview, navigator.userAgent,
      'ошибки:'].concat(errors.length ? errors.map(e => e.t + ' ×' + e.n + ' ' + e.text) : ['нет']).join('\n');
  }
  function mountUi() {
    const css = document.createElement('style');
    css.textContent = 'a.m54-upd{display:inline-flex;align-items:center;padding:6px 12px;min-height:44px;border:1px solid var(--ok,#5fd39b);border-radius:10px;' +
      'color:var(--ok,#5fd39b);text-decoration:none;font-size:14px;white-space:nowrap}a.m54-upd[hidden]{display:none}a.m54-upd svg{width:20px;height:20px;fill:currentColor;margin-right:6px}' +
      '.m54-appinfo{font-size:13px;color:var(--fg2,#b07a2e);margin:10px 2px 2px;cursor:pointer}';
    document.head.appendChild(css);
    const bar = document.getElementById('topbar');
    if (bar) {
      chipEl = document.createElement('a');
      chipEl.className = 'm54-upd'; chipEl.hidden = true; chipEl.rel = 'noopener';
      chipEl.innerHTML = '<svg viewBox="0 0 24 24"><path d="M11 4h2v8.2l3.3-3.3 1.4 1.4L12 16l-5.7-5.7 1.4-1.4L11 12.2zM5 18h14v2H5z"/></svg><span>обновление</span>';
      bar.appendChild(chipEl);
    }
    const settings = document.querySelector('details');
    if (settings) {
      infoEl = document.createElement('p');
      infoEl.className = 'm54-appinfo';
      infoEl.addEventListener('click', () => { N.copy(diagnostics()); });
      settings.appendChild(infoEl);
    }
    renderInfo();
  }
  async function checkUpdate() {
    try {
      const r = await fetch(RELEASE_API, { headers: { Accept: 'application/vnd.github+json' }, cache: 'no-store' });
      if (!r.ok) return;
      const j = await r.json();
      const code = Number((/сборка\s+(\d+)/.exec(j.body || '') || [])[1]) || 0;
      const name = (/(\d{4}\.\d\d\.\d\d-[0-9a-f]{7})/.exec(j.name || '') || [])[1] || '';
      const apk = (j.assets || []).find(a => /\.apk$/i.test(a.name || ''));
      const newer = info.code && code ? code > info.code : !!(name && info.version && info.version !== 'dev' && name !== info.version);
      update = newer ? { name, code, url: (apk && apk.browser_download_url) || RELEASE_PAGE } : null;
      renderInfo();
    } catch (e) { /* нет сети: проверим позже */ }
  }
  const startUi = () => {
    mountUi();
    setTimeout(checkUpdate, 4000);
    setInterval(checkUpdate, 30 * 60 * 1000);
    window.addEventListener('online', () => setTimeout(checkUpdate, 3000));
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', startUi); else startUi();
})();
