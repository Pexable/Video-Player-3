/* অফলাইন ভিডিও প্লেয়ার — IndexedDB লাইব্রেরি + প্লেয়ার */
(() => {
'use strict';
const $ = id => document.getElementById(id);
const grid = $('grid'), empty = $('empty'), video = $('video'), player = $('player'), ui = $('ui');

const NATIVE = !!(window.Capacitor && ((Capacitor.getPlatform && Capacitor.getPlatform() !== 'web') || (Capacitor.isNativePlatform && Capacitor.isNativePlatform())));
const Lib = NATIVE && Capacitor.Plugins ? Capacitor.Plugins.MediaLibrary : null;
const VERSION = 'v6';
let openFolder = null;
const pref = (k, d) => { try { return localStorage.getItem(k) || d; } catch { return d; } };
const setPref = (k, v) => { try { localStorage.setItem(k, v); } catch {} };
let view = pref('view', 'grid'), sort = pref('sort', 'new');
let wakeLock = null;
let db, items = [], tab = 'folders', query = '', current = null, curUrl = null;
let locked = false, saveTimer = null, hideTimer = null;

/* ---------- IndexedDB ---------- */
function openDB() {
  return new Promise((res, rej) => {
    const r = indexedDB.open('offlinePlayerDB', 1);
    r.onupgradeneeded = () => {
      r.result.createObjectStore('meta', { keyPath: 'id' });
      r.result.createObjectStore('blobs');
    };
    r.onsuccess = () => res(r.result);
    r.onerror = () => rej(r.error);
  });
}
const req = rq => new Promise((res, rej) => { rq.onsuccess = () => res(rq.result); rq.onerror = () => rej(rq.error); });
const store = (n, m = 'readonly') => db.transaction(n, m).objectStore(n);
const getAllMeta = () => req(store('meta').getAll());
const putMeta = m => req(store('meta', 'readwrite').put(m));
const getBlob = id => req(store('blobs').get(id));
const putBlob = (id, b) => req(store('blobs', 'readwrite').put(b, id));
const delMeta = id => req(store('meta', 'readwrite').delete(id));
async function delVideo(id) {
  await req(store('meta', 'readwrite').delete(id));
  await req(store('blobs', 'readwrite').delete(id));
}

/* ---------- Helpers ---------- */
function toast(msg, ms = 2400) {
  const t = $('toast'); t.textContent = msg; t.hidden = false;
  clearTimeout(toast.t); toast.t = setTimeout(() => t.hidden = true, ms);
}
const fmtTime = s => {
  if (!isFinite(s)) return '0:00';
  s = Math.floor(s); const h = Math.floor(s / 3600), m = Math.floor(s % 3600 / 60), x = s % 60;
  return (h ? h + ':' + String(m).padStart(2, '0') : m) + ':' + String(x).padStart(2, '0');
};
const fmtSize = b => b > 1073741824 ? (b / 1073741824).toFixed(2) + ' GB' : (b / 1048576).toFixed(1) + ' MB';

/* ---------- Add videos ---------- */
function probe(file) {
  return new Promise(resolve => {
    const v = document.createElement('video'), url = URL.createObjectURL(file);
    v.muted = true; v.preload = 'metadata'; v.playsInline = true; v.src = url;
    const done = (duration, thumb) => { URL.revokeObjectURL(url); resolve({ duration, thumb }); };
    let dur = 0;
    v.onloadedmetadata = () => { dur = v.duration || 0; v.currentTime = Math.min(1, dur / 4 || 0); };
    v.onseeked = () => {
      try {
        const c = document.createElement('canvas'), w = 320;
        c.width = w; c.height = Math.round(w * (v.videoHeight || 9) / (v.videoWidth || 16));
        c.getContext('2d').drawImage(v, 0, 0, c.width, c.height);
        done(dur, c.toDataURL('image/jpeg', .7));
      } catch { done(dur, ''); }
    };
    v.onerror = () => done(0, '');
    setTimeout(() => done(dur, ''), 12000);
  });
}
async function addFiles(files) {
  let added = 0;
  for (const f of files) {
    if (!f.type.startsWith('video/') && !/\.(mp4|mkv|webm|3gp|mov|avi)$/i.test(f.name)) continue;
    const id = `${f.name}_${f.size}_${f.lastModified}`;
    if (items.some(i => i.id === id)) continue;
    toast(`যোগ হচ্ছে: ${f.name}`, 8000);
    const { duration, thumb } = await probe(f);
    try {
      await putBlob(id, f);
      const m = { id, name: f.name.replace(/\.[^.]+$/, ''), size: f.size, type: f.type, duration, thumb,
                  added: Date.now(), lastPlayed: 0, fav: false, position: 0 };
      await putMeta(m); items.push(m); added++;
    } catch { toast('স্টোরেজ ভরে গেছে বা সংরক্ষণ করা যায়নি'); }
  }
  render();
  if (added) toast(`${added}টি ভিডিও যোগ হয়েছে`);
}
$('fileInput').onchange = e => { addFiles([...e.target.files]); e.target.value = ''; };
$('camInput').onchange = e => { addFiles([...e.target.files]); e.target.value = ''; };

/* ---------- Library UI ---------- */
const sorters = {
  new: (a, b) => b.added - a.added,
  old: (a, b) => a.added - b.added,
  name: (a, b) => a.name.localeCompare(b.name, undefined, { numeric: true }),
  size: (a, b) => b.size - a.size,
  long: (a, b) => (b.duration || 0) - (a.duration || 0)
};
const folderKey = v => v.path ? v.path.slice(0, v.path.lastIndexOf('/')) : 'local';
const folderName = v => v.folder || (v.path ? 'ইন্টারনাল স্টোরেজ' : 'আমার ভিডিও');

function currentList() {
  let list = items.slice();
  if (tab === 'folders' && openFolder) list = list.filter(i => folderKey(i) === openFolder);
  if (query) list = list.filter(i => i.name.toLowerCase().includes(query));
  if (tab === 'recent') return list.filter(i => i.lastPlayed).sort((a, b) => b.lastPlayed - a.lastPlayed);
  if (tab === 'fav') list = list.filter(i => i.fav);
  return list.sort(sorters[sort] || sorters.new);
}

function videoCard(v) {
  const pct = v.duration ? Math.min(100, v.position / v.duration * 100) : 0;
  const el = document.createElement('div'); el.className = 'card'; el.dataset.id = v.id;
  el.innerHTML = `
    <div class="thumb">${v.thumb ? `<img alt="" src="${v.thumb}">` : ''}
      ${v.h ? `<span class="res">${Math.min(v.w, v.h)}p</span>` : ''}<span class="dur">${fmtTime(v.duration)}</span>
      <div class="prog"><i style="width:${pct}%"></i></div></div>
    <div class="meta"><div class="info"><div class="name"></div><div class="size">${fmtSize(v.size)}</div></div>
      <button class="mini fav ${v.fav ? 'on' : ''}" aria-label="প্রিয়">${v.fav ? '♥' : '♡'}</button>
      ${v.src === 'native' ? '' : '<button class="mini del" aria-label="মুছুন">🗑</button>'}</div>`;
  el.querySelector('.name').textContent = v.name;
  el.querySelector('.thumb').onclick = el.querySelector('.info').onclick = () => openPlayer(v.id);
  el.querySelector('.fav').onclick = () => toggleFav(v);
  const delBtn = el.querySelector('.del');
  if (delBtn) delBtn.onclick = async () => {
    if (confirm(`"${v.name}" লাইব্রেরি থেকে মুছে ফেলবেন?`)) {
      await delVideo(v.id); items = items.filter(i => i.id !== v.id); render();
    }
  };
  return el;
}

function folderCard(f) {
  const el = document.createElement('button'); el.className = 'card folder'; el.dataset.folder = f.key;
  el.innerHTML = `
    <span class="ficon"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 6a2 2 0 0 1 2-2h4.5l2 2.5H19a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/></svg></span>
    <span class="info"><span class="name"></span><span class="size">${f.count}টি ভিডিও • ${fmtSize(f.size)}</span></span>`;
  el.querySelector('.name').textContent = f.name;
  el.onclick = () => {
    openFolder = f.key; query = ''; $('search').value = '';
    history.pushState({ f: f.key }, ''); render(); scrollTo(0, 0);
  };
  return el;
}

function render() {
  if (openFolder && !items.some(i => folderKey(i) === openFolder)) openFolder = null;
  const showFolders = tab === 'folders' && !openFolder && !query;
  let nodes;
  if (showFolders) {
    const map = new Map();
    for (const v of items) {
      const key = folderKey(v);
      const f = map.get(key) || { key, name: folderName(v), count: 0, size: 0, added: 0, duration: 0 };
      f.count++; f.size += v.size; f.duration += v.duration || 0; f.added = Math.max(f.added, v.added);
      map.set(key, f);
    }
    nodes = [...map.values()].sort(sorters[sort] || sorters.new).map(folderCard);
  } else nodes = currentList().map(videoCard);

  grid.className = 'grid' + (view === 'list' ? ' list' : '');
  grid.replaceChildren(...nodes);
  const inFolder = tab === 'folders' && openFolder;
  $('upBtn').hidden = !inFolder;
  $('heading').textContent = inFolder ? folderName(items.find(i => folderKey(i) === openFolder)) : 'ভিডিও লাইব্রেরি';
  $('viewBtn').textContent = view === 'grid' ? '☰' : '▦';
  empty.hidden = nodes.length > 0;
  empty.firstElementChild.textContent = items.length ? 'কোনো ভিডিও পাওয়া যায়নি।' : 'এখনো কোনো ভিডিও নেই।';
}
async function toggleFav(v) {
  v.fav = !v.fav; await putMeta(v); render();
  if (current === v) $('favBtn').textContent = v.fav ? '♥' : '♡';
}
$('tabs').onclick = e => {
  const b = e.target.closest('.tab'); if (!b) return;
  tab = b.dataset.tab;
  if (openFolder) { openFolder = null; history.back(); }
  document.querySelectorAll('.tab').forEach(t => t.classList.toggle('active', t === b));
  render();
};
$('viewBtn').onclick = () => { view = view === 'grid' ? 'list' : 'grid'; setPref('view', view); render(); };
$('sortSel').value = sort;
$('sortSel').onchange = e => { sort = e.target.value; setPref('sort', sort); render(); };
$('upBtn').onclick = () => history.back();
$('search').oninput = e => { query = e.target.value.trim().toLowerCase(); render(); };
$('themeBtn').onclick = () => {
  const r = document.documentElement, light = r.dataset.theme !== 'light';
  r.dataset.theme = light ? 'light' : 'dark';
  try { localStorage.setItem('theme', r.dataset.theme); } catch {}
};
try { document.documentElement.dataset.theme = localStorage.getItem('theme') || 'dark'; } catch {}

/* ---------- Player ---------- */
const speeds = [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]; let sIdx = 2;
const fits = [['contain', 'ফিট'], ['cover', 'জুম'], ['fill', 'স্ট্রেচ']]; let fIdx = 0;

async function openPlayer(id) {
 try {
  const m = items.find(i => i.id === id); if (!m) return;
  if (m.src === 'native' && Lib) {
    // বর্তমান তালিকাটাই প্লেলিস্ট (আগের/পরের ভিডিও)
    let list = currentList().filter(i => i.src === 'native');
    if (tab === 'folders' && !openFolder) list = list.filter(i => folderKey(i) === folderKey(m));
    let at = list.indexOf(m);
    if (at < 0) { list = [m]; at = 0; }
    const from = Math.max(0, at - 250); list = list.slice(from, from + 500);
    await Lib.play({ ids: list.map(i => i.id.slice(1)), names: list.map(i => i.name),
      sizes: list.map(i => i.size), positions: list.map(i => i.position || 0), index: at - from });
    return;
  }
  let url;
  if (m.src === 'native') { url = Capacitor.convertFileSrc(m.path.split('/').map(encodeURIComponent).join('/')); curUrl = null; }
  else {
    const blob = await getBlob(id);
    if (!blob) return toast('ভিডিও ফাইল পাওয়া যায়নি');
    curUrl = URL.createObjectURL(blob); url = curUrl;
  }
  current = m; video.src = url; video.playbackRate = speeds[sIdx];
  video.onerror = () => toast(`Error ${video.error?.code}: ${video.error?.message || ''} | ${m.path || m.name}`, 20000);
  $('pTitle').textContent = m.name; $('favBtn').textContent = m.fav ? '♥' : '♡';
  player.hidden = false; setLocked(false);
  history.pushState({ p: 1 }, '');
  video.onloadedmetadata = () => {
    if (m.position > 2 && m.position < video.duration - 3) video.currentTime = m.position;
    video.play().catch(() => {});
  };
  m.lastPlayed = Date.now(); putMeta(m);
  saveTimer = setInterval(savePos, 2000);
  showUI();
 } catch (err) { toast('ভিডিও খোলা যায়নি: ' + (err && err.message || err), 5000); }
}
async function savePos() {
  if (!current || !isFinite(video.duration)) return;
  current.position = video.ended ? 0 : video.currentTime;
  current.duration = video.duration || current.duration;
  await putMeta(current);
}
async function closePlayer(fromPop) {
  if (player.hidden) return;
  video.pause(); await savePos(); clearInterval(saveTimer);
  if (document.pictureInPictureElement) document.exitPictureInPicture().catch(() => {});
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  video.onerror = null;
  video.removeAttribute('src'); video.load();
  if (curUrl) URL.revokeObjectURL(curUrl);
  curUrl = null; current = null; player.hidden = true; render();
  if (!fromPop) history.back();
}
window.addEventListener('popstate', e => {
  if (!player.hidden) return closePlayer(true);
  openFolder = e.state?.f || null; render();
});
document.addEventListener('visibilitychange', () => {
  if (document.hidden) savePos(); else if (NATIVE && player.hidden) { syncState(); scanDevice(false); }
});
$('backBtn').onclick = () => closePlayer(false);
$('favBtn').onclick = () => current && toggleFav(current);

function showUI() {
  if (locked) return;
  ui.classList.remove('hide'); clearTimeout(hideTimer);
  hideTimer = setTimeout(() => { if (!video.paused) ui.classList.add('hide'); }, 3500);
}
function setLocked(v) {
  locked = v; $('unlockBtn').hidden = !v;
  ui.classList.toggle('hide', v);
  $('lockBtn').textContent = v ? '🔒' : '🔓';
  if (!v) showUI();
}
$('lockBtn').onclick = () => setLocked(true);
$('unlockBtn').onclick = () => setLocked(false);

/* গেস্চার: একবার ট্যাপ = কন্ট্রোল, ডাবল ট্যাপ = ±১০ সেকেন্ড, মাঝখানে ডাবল ট্যাপ = প্লে/পজ */
let lastTap = 0, lastSide = '', tapTimer = null;
$('gesture').addEventListener('click', e => {
  if (locked) { $('unlockBtn').hidden = false; return; }
  const x = e.clientX / window.innerWidth, side = x < .35 ? 'L' : x > .65 ? 'R' : 'C', now = Date.now();
  if (now - lastTap < 320 && side === lastSide) {
    clearTimeout(tapTimer); lastTap = 0;
    if (side === 'C') video.paused ? video.play() : video.pause();
    else { skip(side === 'R' ? 10 : -10); flash(side); }
  } else {
    lastTap = now; lastSide = side; clearTimeout(tapTimer);
    tapTimer = setTimeout(() => ui.classList.contains('hide') ? showUI() : ui.classList.add('hide'), 320);
  }
});
function skip(s) { video.currentTime = Math.max(0, Math.min(video.duration || 0, video.currentTime + s)); }
function flash(side) {
  const el = $(side === 'L' ? 'ripL' : 'ripR'); el.classList.add('show');
  clearTimeout(el.t); el.t = setTimeout(() => el.classList.remove('show'), 450);
}

$('playBtn').onclick = () => { video.paused ? video.play() : video.pause(); showUI(); };
video.addEventListener('play', () => { navigator.wakeLock?.request('screen').then(l => wakeLock = l).catch(() => {}); $('playBtn').textContent = '❚❚'; showUI(); });
video.addEventListener('pause', () => { try { wakeLock?.release(); } catch {} wakeLock = null; $('playBtn').textContent = '▶'; ui.classList.remove('hide'); savePos(); });
video.addEventListener('ended', () => { ui.classList.remove('hide'); });
video.addEventListener('timeupdate', () => {
  if (!seeking) $('seek').value = video.duration ? video.currentTime / video.duration * 1000 : 0;
  $('tCur').textContent = fmtTime(video.currentTime);
});
video.addEventListener('durationchange', () => $('tDur').textContent = fmtTime(video.duration));
let seeking = false;
$('seek').addEventListener('input', e => { seeking = true; $('tCur').textContent = fmtTime(e.target.value / 1000 * video.duration); });
$('seek').addEventListener('change', e => { video.currentTime = e.target.value / 1000 * video.duration; seeking = false; showUI(); });

$('speedBtn').onclick = () => {
  sIdx = (sIdx + 1) % speeds.length; video.playbackRate = speeds[sIdx];
  $('speedBtn').textContent = speeds[sIdx] + 'x'; showUI();
};
$('fitBtn').onclick = () => {
  fIdx = (fIdx + 1) % fits.length; video.style.objectFit = fits[fIdx][0];
  $('fitBtn').textContent = fits[fIdx][1]; showUI();
};
$('pipBtn').onclick = async () => {
  try {
    if (document.pictureInPictureElement) await document.exitPictureInPicture();
    else if (document.pictureInPictureEnabled) await video.requestPictureInPicture();
    else toast('এই ডিভাইসে PiP সাপোর্ট নেই');
  } catch { toast('এই ডিভাইসে PiP সাপোর্ট নেই'); }
};
$('fsBtn').onclick = async () => {
  try {
    if (document.fullscreenElement) {
      await document.exitFullscreen(); screen.orientation?.unlock?.();
    } else {
      await player.requestFullscreen();
      screen.orientation?.lock?.('landscape').catch(() => {});
    }
  } catch { toast('প্লেয়ার ইতিমধ্যে পুরো স্ক্রিনে চলছে'); }
  showUI();
};

/* ---------- নেটিভ স্ক্যান (VLC/MX Player-এর মতো) ---------- */
let scanning = false, thumbBusy = false;
async function scanDevice(manual) {
  if (!NATIVE || scanning) return;
  scanning = true; $('refreshBtn').textContent = '⟳ স্ক্যান হচ্ছে…';
  try {
    const { videos } = await Lib.scan();
    const old = new Map(items.filter(i => i.src === 'native').map(i => [i.id, i]));
    const seen = new Set();
    for (const v of videos) {
      const id = 'n' + v.id; seen.add(id);
      let m = old.get(id);
      if (!m) { m = { id, src: 'native', thumb: '', lastPlayed: 0, fav: false, position: 0 }; items.push(m); }
      Object.assign(m, { name: (v.name || '').replace(/\.[^.]+$/, ''), path: v.path, size: v.size, w: v.w, h: v.h,
                         duration: v.duration / 1000, added: v.added * 1000, folder: v.folder });
      await putMeta(m);
    }
    for (const id of old.keys()) if (!seen.has(id)) { await delMeta(id); items = items.filter(i => i.id !== id); }
    render(); await syncState();
    if (manual) toast(`${videos.length}টি ভিডিও পাওয়া গেছে`);
    genThumbs();
  } catch (e) {
    toast('ভিডিও স্ক্যান করা যায়নি — ভিডিও পারমিশন দিন', 4000);
  }
  scanning = false; $('refreshBtn').textContent = '⟳ রিফ্রেশ';
}
async function genThumbs() {
  if (!NATIVE || thumbBusy) return; thumbBusy = true;
  for (const m of items.filter(i => i.src === 'native' && !i.thumb)) {
    try {
      const r = await Lib.thumbnail({ id: m.id.slice(1), path: m.path });
      if (!r.data) continue;
      m.thumb = r.data; await putMeta(m);
      const box = grid.querySelector(`[data-id="${m.id}"] .thumb`);
      if (box && !box.querySelector('img')) box.insertAdjacentHTML('afterbegin', `<img alt="" src="${m.thumb}">`);
    } catch {}
  }
  thumbBusy = false;
}

/* নেটিভ প্লেয়ারের সেভ করা অবস্থান লাইব্রেরিতে আনা */
async function syncState() {
  if (!Lib) return;
  try {
    const { states } = await Lib.getState();
    const map = new Map(states.map(x => ['n' + x.id, x]));
    let changed = false;
    for (const m of items) {
      const x = map.get(m.id);
      if (!x || (x.played === m.lastPlayed && x.position === m.position)) continue;
      m.position = x.position; m.lastPlayed = x.played; changed = true; await putMeta(m);
    }
    if (changed) render();
  } catch {}
}
window.addEventListener('focus', syncState);

/* ---------- Init ---------- */
(async function init() {
  db = await openDB();
  items = await getAllMeta();
  render();
  $('ver').textContent = VERSION + ' • ' + (NATIVE ? (Lib ? 'নেটিভ স্ক্যান চালু' : 'নেটিভ প্লাগইন পাওয়া যায়নি') : 'ওয়েব মোড');
  if (NATIVE && !Lib) toast('নেটিভ প্লাগইন লোড হয়নি — native ফোল্ডার ও workflow আপলোড হয়েছে কিনা দেখুন', 6000);
  if (NATIVE && Lib) {
    syncState();
    $('addLabel').hidden = true; $('refreshBtn').hidden = false;
    $('refreshBtn').onclick = () => scanDevice(true);
    empty.querySelector('.sub').textContent = 'ভিডিও পারমিশন দিন, তারপর রিফ্রেশ চাপুন।';
    scanDevice(false);
  }
  if (navigator.storage?.persist) navigator.storage.persist();
  if (NATIVE && 'serviceWorker' in navigator) {
    navigator.serviceWorker.getRegistrations().then(rs => rs.forEach(r => r.unregister()));
    caches.keys().then(ks => ks.forEach(k => caches.delete(k)));
  } else if ('serviceWorker' in navigator && /^https?:$/.test(location.protocol)) {
    navigator.serviceWorker.register('sw.js').catch(() => {});
  }
})();
})();
