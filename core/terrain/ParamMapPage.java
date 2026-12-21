package core.terrain;

/**
 * The page ParamMap writes: one HTML file, its data inline (__DATA__, a JSON
 * object; __TITLE__, the world's name). Plain HTML, CSS and JavaScript, no
 * libraries, nothing fetched: it works opened straight from disk.
 *
 * Layers arrive as greyscale PNGs (one byte per pixel, scaled between the
 * layer's min and max); the page reads their pixels back on a canvas (data:
 * URLs do not taint it), colours the chosen one with a lookup table, and
 * looks every layer up under the pointer. Map units are relief pixels;
 * screen = (map - view.x) * view.s.
 */
final class ParamMapPage {
    private ParamMapPage() {}

    static final String PAGE = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>__TITLE__ - Resonic map</title>
<style>
:root{--bg:#f3f2ee;--panel:#ffffff;--ink:#1d1d1b;--muted:#6f6d67;--line:#e1dfd8;--accent:#2f6fd6;--chip:#efeee9}
@media (prefers-color-scheme:dark){:root{--bg:#121211;--panel:#1c1c1a;--ink:#ecebe6;--muted:#9d9b94;--line:#31302d;--accent:#7ea9ff;--chip:#272724}}
*{box-sizing:border-box}
html,body{margin:0;height:100%;background:var(--bg);color:var(--ink);font:13px/1.45 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif}
#app{display:grid;grid-template-columns:340px 1fr;height:100vh}
aside{background:var(--panel);border-right:1px solid var(--line);overflow:auto;padding:16px 18px 22px}
h1{font-size:17px;line-height:1.25;margin:0 0 3px;font-weight:650}
.sub{color:var(--muted);margin:0 0 10px}
.ctl{display:flex;align-items:center;gap:10px;margin:8px 0}
.ctl input[type=range]{flex:1;accent-color:var(--accent)}
.ctl input[type=checkbox]{accent-color:var(--accent)}
#opv{width:38px;text-align:right;color:var(--muted);font-variant-numeric:tabular-nums}
.group{margin:14px 0 3px;font-size:11px;letter-spacing:.06em;text-transform:uppercase;color:var(--muted)}
.layer{display:flex;align-items:center;gap:8px;padding:3px 7px;border-radius:6px;cursor:pointer}
.layer:hover{background:var(--chip)}
.layer input{margin:0;accent-color:var(--accent)}
.layer.on{background:var(--chip);font-weight:600}
#legend{margin-top:14px;padding-top:12px;border-top:1px solid var(--line)}
#lname{font-weight:650;margin-bottom:6px}
#bar{width:100%;height:16px;border-radius:3px;display:block}
.ends{display:flex;justify-content:space-between;color:var(--muted);font-variant-numeric:tabular-nums;margin-top:3px}
#desc{margin:8px 0 0}
#bands{margin:6px 0 0;color:var(--muted);font-size:12px}
#swatches{display:grid;grid-template-columns:1fr 1fr;gap:3px 10px;margin-top:8px;font-size:12px}
.sw{display:flex;align-items:center;gap:6px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.sw i{width:11px;height:11px;border-radius:2px;flex:none;border:1px solid rgba(0,0,0,.15)}
.foot{color:var(--muted);font-size:12px;margin:16px 0 0}
main{position:relative;overflow:hidden}
#map{position:absolute;inset:0;width:100%;height:100%;cursor:grab;touch-action:none}
#map.drag{cursor:grabbing}
#readout{position:absolute;top:12px;right:12px;width:300px;max-height:calc(100% - 24px);overflow:auto;background:var(--panel);border:1px solid var(--line);border-radius:10px;padding:10px 12px;box-shadow:0 6px 22px rgba(0,0,0,.14);font-variant-numeric:tabular-nums}
#xy{font-weight:650;margin-bottom:4px}
#vals{width:100%;border-collapse:collapse}
#vals td{padding:1px 0;vertical-align:top}
#vals td.v{text-align:right;padding-left:8px;white-space:nowrap}
#vals tr.g td{padding-top:7px;color:var(--muted);font-size:11px;text-transform:uppercase;letter-spacing:.05em}
#vals tr.on td{color:var(--accent);font-weight:650}
#tools{position:absolute;left:12px;bottom:12px;display:flex;gap:6px}
button{font:inherit;background:var(--panel);color:var(--ink);border:1px solid var(--line);border-radius:7px;padding:5px 11px;cursor:pointer}
button:hover{border-color:var(--accent)}
#scale{position:absolute;right:12px;bottom:12px;background:var(--panel);border:1px solid var(--line);border-radius:7px;padding:5px 9px;color:var(--muted);display:flex;align-items:center;gap:8px}
#scale b{display:block;height:6px;border:2px solid var(--ink);border-top:0}
#loading{position:absolute;inset:0;display:flex;align-items:center;justify-content:center;color:var(--muted)}
@media (max-width:780px){#app{grid-template-columns:1fr;grid-template-rows:auto 62vh}aside{border-right:0;border-bottom:1px solid var(--line);max-height:38vh}#readout{width:210px;font-size:12px;padding:8px}}
</style>
</head>
<body>
<div id="app">
<aside>
<h1>__TITLE__</h1>
<p class="sub" id="sub"></p>
<div class="ctl"><label for="opacity">Overlay</label><input type="range" id="opacity" min="0" max="100" value="70"><span id="opv">70%</span></div>
<div class="ctl"><label><input type="checkbox" id="water" checked> Rivers and lakes</label></div>
<div class="ctl"><label><input type="checkbox" id="regions"> Region borders</label></div>
<div id="layers"></div>
<div id="legend"><div id="lname"></div><canvas id="bar" width="608" height="32"></canvas><div class="ends"><span id="lo"></span><span id="hi"></span></div><p id="desc"></p><p id="bands"></p><div id="swatches"></div></div>
<p class="foot" id="foot"></p>
</aside>
<main>
<canvas id="map" aria-label="Map"></canvas>
<div id="loading">Loading map...</div>
<div id="readout"><div id="xy">Point at the map; click to copy a /tp command</div><table id="vals"></table></div>
<div id="tools"><button id="home" title="Centre on where you stood">Centre on you</button><button id="zin" title="Zoom in">+</button><button id="zout" title="Zoom out">&minus;</button><button id="all" title="Show the whole map">Whole map</button><button id="png" title="Save what is shown as a PNG, black edges cropped">Save PNG</button></div>
<div id="scale"><b id="sbar"></b><span id="stext"></span></div>
</main>
</div>
<script>
const D = __DATA__;
const $ = id => document.getElementById(id);
const W = D.w, PW = D.pw, P = D.p, N = PW * PW;
const CM = {
  seq: ['#440154', '#46327e', '#365c8d', '#277f8e', '#1fa187', '#4ac16d', '#a0da39', '#fde725'],
  div: ['#2c6fb0', '#7fb3d8', '#d5e8f2', '#f7f6f2', '#fbd5b5', '#ef8a55', '#c4322c'],
  wet: ['#8c510a', '#c79a52', '#ecdcb0', '#f3f1e8', '#aadbd2', '#4ca79a', '#0b6a60'],
  elev: ['#1b3a66', '#5b93cf', '#d9cfa2', '#86b062', '#55913f', '#a0926a', '#9a9a9a', '#ffffff']
};
const BIOME = {plains: '#8db360', sunflower_plains: '#b5db88', forest: '#2f7d32', flower_forest: '#5aa05e', birch_forest: '#7fa86b', old_growth_birch_forest: '#93b882',
  dark_forest: '#3d5a1c', pale_garden: '#9aa19a', taiga: '#2f6e5f', old_growth_pine_taiga: '#5a7a5c', old_growth_spruce_taiga: '#476b52', snowy_plains: '#eef3f4',
  snowy_taiga: '#7d9c94', ice_spikes: '#bfe3e6', desert: '#f2b45a', badlands: '#d9643a', wooded_badlands: '#b5844f', eroded_badlands: '#ef7d4e', savanna: '#c9bb68',
  savanna_plateau: '#b0a76b', windswept_savanna: '#ddd189', jungle: '#4f8a12', sparse_jungle: '#77a33a', bamboo_jungle: '#88a81f', swamp: '#5d7d4a',
  mangrove_swamp: '#3b7d5c', meadow: '#a6cf7f', cherry_grove: '#f2a9cd', grove: '#b9d2c0', snowy_slopes: '#dfe8ee', frozen_peaks: '#b8c6f2', jagged_peaks: '#cfd3da',
  stony_peaks: '#9a9a96', windswept_hills: '#7f8c7c', windswept_gravelly_hills: '#8c968f', windswept_forest: '#5e7b5f', river: '#3f74e0', frozen_river: '#a8bcf2',
  beach: '#efdc8a', snowy_beach: '#f1ecd2', stony_shore: '#a9a78e', ocean: '#2b4f9c', deep_ocean: '#1c3672', warm_ocean: '#3a72d4', lukewarm_ocean: '#3264bf',
  deep_lukewarm_ocean: '#24489a', cold_ocean: '#355890', deep_cold_ocean: '#243e6e', frozen_ocean: '#8597d6', deep_frozen_ocean: '#6879b8', mushroom_fields: '#c77dc7'};
const hex = c => [parseInt(c.slice(1, 3), 16), parseInt(c.slice(3, 5), 16), parseInt(c.slice(5, 7), 16)];
function ramp(stops, t) {
  t = Math.max(0, Math.min(1, t));
  const s = stops.length - 1, i = Math.min(s - 1, Math.floor(t * s)), f = t * s - i, a = hex(stops[i]), b = hex(stops[i + 1]);
  return [a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f, a[2] + (b[2] - a[2]) * f];
}
function biomeColor(name) {
  const k = name.replace('minecraft:', '');
  if (BIOME[k]) return hex(BIOME[k]);
  let h = 0;
  for (let i = 0; i < k.length; i++) h = (h * 31 + k.charCodeAt(i)) % 360;
  const c = document.createElement('canvas').getContext('2d');
  c.fillStyle = 'hsl(' + h + ',45%,55%)';
  return hex(c.fillStyle);
}
const value = (L, b) => L.min + b / 255 * (L.max - L.min);
function tOf(L, v) {
  if (L.mid === undefined) return (v - L.min) / (L.max - L.min);
  return v < L.mid ? 0.5 * (v - L.min) / (L.mid - L.min) : 0.5 + 0.5 * (v - L.mid) / (L.max - L.mid);
}
// Ground height colours at fixed heights, the same as the relief (ParamMap.reliefColor):
// blue only below the sea, white only at the world's highest peaks. Until 0.1.3
// the 'elev' stops were spread evenly over the map's own min..max, so a map with
// no sea painted its lowlands blue (the user: "lowlands turn blue which looks weird").
function mixc(a, b, t) {
  t = Math.max(0, Math.min(1, t)); a = hex(a); b = hex(b);
  return [a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, a[2] + (b[2] - a[2]) * t];
}
function elevColor(y) {
  const b = (y - D.seaTop) / D.ys;
  if (b < 0) return mixc('#5b93cf', '#1b3a66', -b / 45);
  if (b < 3) return mixc('#d9cfa2', '#86b062', (b - 1) / 2);
  if (b < 35) return mixc('#86b062', '#55913f', (b - 3) / 32);
  if (b < 90) return mixc('#55913f', '#a0926a', (b - 35) / 55);
  if (b < 130) return mixc('#a0926a', '#7c7a76', (b - 90) / 40);
  const t = (b - 130) / Math.max(60, D.top - 130);
  if (t < 0.5) return mixc('#7c7a76', '#b4b4b4', t / 0.5);
  if (t < 0.85) return mixc('#b4b4b4', '#e4e4e4', (t - 0.5) / 0.35);
  return mixc('#e4e4e4', '#ffffff', (t - 0.85) / 0.15);
}
function lut(L) {
  const out = [];
  for (let b = 0; b < 256; b++) out.push(L.cats ? (L.catColors[b] ? hex(L.catColors[b]) : [0, 0, 0])
    : L.cmap === 'cat' ? (D.biomes[b] ? biomeColor(D.biomes[b]) : [0, 0, 0])
    : L.cmap === 'elev' ? elevColor(value(L, b))
    : ramp(CM[L.cmap] || CM.seq, tOf(L, value(L, b))));
  return out;
}
const pretty = s => s.replace('minecraft:', '').split('_').join(' ');

const cv = $('map'), ctx = cv.getContext('2d');
const over = document.createElement('canvas');
over.width = PW; over.height = PW;
const octx = over.getContext('2d');
const vals = {}, byKey = {};
let relief, water, sea, layer = null, opacity = 0.7, showWater = true, showRegions = false, hover = null, dpr = 1;
const view = {s: 1, x: 0, y: 0};

function load(src) { return new Promise((ok, no) => { const im = new Image(); im.onload = () => ok(im); im.onerror = no; im.src = src; }); }
async function decode(src) {
  const im = await load(src), c = document.createElement('canvas');
  c.width = PW; c.height = PW;
  const g = c.getContext('2d', {willReadFrequently: true});
  g.drawImage(im, 0, 0);
  const d = g.getImageData(0, 0, PW, PW).data, out = new Uint8Array(N);
  for (let i = 0; i < N; i++) out[i] = d[4 * i];
  return out;
}

function fmt(L, b, k) {
  if ((L.landOnly && sea[k]) || (L.hideZero && b === 0)) return '&ndash;';
  if (L.cats) return L.cats[b] || '?';
  if (L.cmap === 'cat') return pretty(D.biomes[b] || '?');
  const v = value(L, b);
  if (L.key === 'elev') return 'y ' + Math.round(v) + (sea[k] ? ' (sea floor)' : '');
  if (L.key === 'vage') return v.toFixed(2) + (v < 0.1 ? (vals.volc && vals.volc[k] === 8 ? ' (young)' : ' (active)') : v < 0.5 ? ' (dormant)' : ' (extinct)');
  return v.toFixed(L.decimals) + (L.unit && L.unit !== 'log10' ? ' ' + L.unit : '');
}

function buildList() {
  const box = $('layers');
  let html = '<label class="layer on" data-k=""><input type="radio" name="layer" value="" checked> None: relief only</label>', g = '';
  for (const L of D.layers) {
    if (L.tableOnly) continue;                                    // shown in the table on the right only
    if (L.group !== g) { g = L.group; html += '<div class="group">' + g + '</div>'; }
    html += '<label class="layer" data-k="' + L.key + '"><input type="radio" name="layer" value="' + L.key + '"> ' + L.name + '</label>';
  }
  box.innerHTML = html;
  box.addEventListener('change', e => select(e.target.value));
}

function select(key) {
  layer = key ? byKey[key] : null;
  for (const el of document.querySelectorAll('.layer')) el.classList.toggle('on', el.dataset.k === (key || ''));
  if (layer) {
    const table = lut(layer), img = octx.createImageData(PW, PW), px = img.data, v = vals[layer.key];
    for (let k = 0; k < N; k++) {
      const c = table[v[k]];
      px[4 * k] = c[0]; px[4 * k + 1] = c[1]; px[4 * k + 2] = c[2];
      px[4 * k + 3] = (layer.landOnly && sea[k]) || ((layer.cats || layer.hideZero) && v[k] === 0) ? 0 : 255;
    }
    octx.putImageData(img, 0, 0);
  }
  legend();
  readout();
  draw();
}

function legend() {
  const bar = $('bar'), g = bar.getContext('2d');
  g.clearRect(0, 0, bar.width, bar.height);
  $('swatches').innerHTML = '';
  $('bands').textContent = '';
  if (!layer) {
    $('lname').textContent = 'Relief';
    $('desc').textContent = 'Natural ground, shaded as if lit from the north-west: sand by the sea, greens in the lowlands, browns and greys up high, white on the highest peaks. Rivers and lakes on top. Pick an overlay to colour the map by one parameter; the panel on the right lists all of them under the pointer.';
    bar.style.display = 'none'; $('lo').textContent = ''; $('hi').textContent = '';
    return;
  }
  $('lname').textContent = layer.name + (layer.group === 'Biome table' ? ' (biome table)' : '');
  $('desc').textContent = layer.desc;
  if (layer.cats) {
    bar.style.display = 'none'; $('lo').textContent = ''; $('hi').textContent = '';
    const count = new Array(layer.cats.length).fill(0), v = vals[layer.key];
    for (let k = 0; k < N; k++) count[v[k]]++;
    $('swatches').innerHTML = layer.cats.map((n, i) => i).filter(i => i > 0 && count[i] > 0).map(i =>
      '<div class="sw" title="' + (100 * count[i] / N).toFixed(1) + ' % of the map"><i style="background:' + layer.catColors[i] + '"></i>' + layer.cats[i].split('|').join(', ') + '</div>').join('');
    return;
  }
  if (layer.cmap === 'cat') {
    bar.style.display = 'none'; $('lo').textContent = ''; $('hi').textContent = '';
    const count = new Array(D.biomes.length).fill(0), v = vals[layer.key];
    for (let k = 0; k < N; k++) count[v[k]]++;
    const order = D.biomes.map((n, i) => i).filter(i => count[i] > 0).sort((a, b) => count[b] - count[a]);
    $('swatches').innerHTML = order.map(i => { const c = biomeColor(D.biomes[i]);
      return '<div class="sw" title="' + (100 * count[i] / N).toFixed(1) + ' %"><i style="background:rgb(' + c.join(',') + ')"></i>' + pretty(D.biomes[i]) + '</div>'; }).join('');
    return;
  }
  bar.style.display = 'block';
  const table = lut(layer);
  for (let x = 0; x < bar.width; x++) {
    const c = table[Math.round(x / (bar.width - 1) * 255)];
    g.fillStyle = 'rgb(' + c.join(',') + ')';
    g.fillRect(x, 0, 1, bar.height);
  }
  const dark = getComputedStyle(document.body).color;
  g.fillStyle = dark;
  const bands = [];
  layer.ticks.forEach((t, i) => {
    const x = Math.round((t - layer.min) / (layer.max - layer.min) * (bar.width - 1));
    g.fillRect(x - 1, 0, 3, bar.height);
    bands.push(t.toFixed(2) + ' ' + layer.tickNames[i]);
  });
  if (bands.length) $('bands').textContent = 'Marks: ' + bands.join(' · ');
  const u = layer.unit && layer.unit !== 'log10' ? ' ' + layer.unit : '';
  $('lo').textContent = layer.min.toFixed(layer.decimals) + u;
  $('hi').textContent = layer.max.toFixed(layer.decimals) + u;
}

function readout() {
  if (!hover) return;
  const k = hover.k;
  let html = '', g = '';
  for (const L of D.layers) {
    if (L.group !== g) { g = L.group; html += '<tr class="g"><td colspan="2">' + g + '</td></tr>'; }
    // A category may carry several parts ("|"): one row each (river basins:
    // the river, its water, its creek starts; one line was too wide).
    const parts = String(fmt(L, vals[L.key][k], k)).split('|');
    parts.forEach((p, i) => {
      html += '<tr' + (layer === L ? ' class="on"' : '') + '><td>' + (i === 0 ? L.name : '') + '</td><td class="v">' + p + '</td></tr>';
    });
  }
  $('xy').textContent = 'x ' + hover.x + ', z ' + hover.z;
  $('vals').innerHTML = html;
}

function resize() {
  const r = cv.getBoundingClientRect();
  dpr = window.devicePixelRatio || 1;
  cv.width = Math.max(1, Math.round(r.width * dpr));
  cv.height = Math.max(1, Math.round(r.height * dpr));
  draw();
}
function fitAll() {
  const r = cv.getBoundingClientRect();
  view.s = Math.min(r.width, r.height) / W;
  view.x = W / 2 - r.width / 2 / view.s;
  view.y = W / 2 - r.height / 2 / view.s;
  draw();
}
function centre() {
  const r = cv.getBoundingClientRect();
  view.s = Math.max(view.s, 2 * Math.min(r.width, r.height) / W);
  view.x = (D.cx - D.x0) / D.bpp - r.width / 2 / view.s;
  view.y = (D.cz - D.z0) / D.bpp - r.height / 2 / view.s;
  draw();
}
function zoomAt(mx, my, f) {
  const s2 = Math.max(0.15, Math.min(48, view.s * f)), ax = view.x + mx / view.s, ay = view.y + my / view.s;
  view.s = s2; view.x = ax - mx / s2; view.y = ay - my / s2;
  draw();
}

function draw() {
  if (!relief) return;
  const k = view.s * dpr;
  ctx.setTransform(1, 0, 0, 1, 0, 0);
  ctx.clearRect(0, 0, cv.width, cv.height);
  ctx.setTransform(k, 0, 0, k, -view.x * k, -view.y * k);
  ctx.imageSmoothingEnabled = view.s < 1.5;
  ctx.drawImage(relief, 0, 0);
  if (layer) {
    ctx.globalAlpha = opacity;
    ctx.imageSmoothingEnabled = layer.cmap !== 'cat' && view.s < 3;
    ctx.drawImage(over, 0, 0, PW, PW, 0, 0, PW * P, PW * P);
    ctx.globalAlpha = 1;
  }
  if (showWater) { ctx.imageSmoothingEnabled = view.s < 1.5; ctx.drawImage(water, 0, 0); }
  ctx.setTransform(1, 0, 0, 1, 0, 0);
  if (showRegions && D.rsize) regionGrid(k);
  if (hover && !hover.gone) {
    const x = ((hover.mx) - view.x) * k, y = ((hover.my) - view.y) * k, r = Math.max(4 * dpr, P * k / 2);
    ctx.strokeStyle = 'rgba(0,0,0,.75)'; ctx.lineWidth = 3 * dpr; ctx.strokeRect(x - r, y - r, 2 * r, 2 * r);
    ctx.strokeStyle = '#fff'; ctx.lineWidth = 1.2 * dpr; ctx.strokeRect(x - r, y - r, 2 * r, 2 * r);
  }
  const px = ((D.cx - D.x0) / D.bpp - view.x) * k, py = ((D.cz - D.z0) / D.bpp - view.y) * k;
  ctx.beginPath(); ctx.arc(px, py, 8 * dpr, 0, 2 * Math.PI); ctx.fillStyle = 'rgba(0,0,0,.35)'; ctx.fill();
  ctx.beginPath(); ctx.arc(px, py, 6 * dpr, 0, 2 * Math.PI); ctx.fillStyle = '#e8463a'; ctx.fill();
  ctx.lineWidth = 2 * dpr; ctx.strokeStyle = '#fff'; ctx.stroke();
  scaleBar();
}
// Region borders (debug): lines where regions meet, each region labelled with
// its index (rx, rz) in its top-left corner.
function regionGrid(k) {
  const toX = wx => ((wx - D.x0) / D.bpp - view.x) * k, toY = wz => ((wz - D.z0) / D.bpp - view.y) * k;
  const r = cv.getBoundingClientRect();
  const wx0 = D.x0 + view.x * D.bpp, wx1 = wx0 + r.width / view.s * D.bpp;
  const wz0 = D.z0 + view.y * D.bpp, wz1 = wz0 + r.height / view.s * D.bpp;
  const i0 = Math.floor((wx0 - D.rx0) / D.rsize), i1 = Math.ceil((wx1 - D.rx0) / D.rsize);
  const j0 = Math.floor((wz0 - D.rz0) / D.rsize), j1 = Math.ceil((wz1 - D.rz0) / D.rsize);
  if (i1 - i0 > 200 || j1 - j0 > 200) return;
  ctx.beginPath();
  for (let i = i0; i <= i1; i++) { const x = Math.round(toX(D.rx0 + i * D.rsize)) + 0.5; ctx.moveTo(x, 0); ctx.lineTo(x, cv.height); }
  for (let j = j0; j <= j1; j++) { const y = Math.round(toY(D.rz0 + j * D.rsize)) + 0.5; ctx.moveTo(0, y); ctx.lineTo(cv.width, y); }
  ctx.setLineDash([]); ctx.strokeStyle = 'rgba(0,0,0,.6)'; ctx.lineWidth = 3 * dpr; ctx.stroke();
  ctx.setLineDash([8 * dpr, 5 * dpr]); ctx.strokeStyle = '#ffeb3b'; ctx.lineWidth = 1.5 * dpr; ctx.stroke();
  ctx.setLineDash([]);
  ctx.font = (12 * dpr) + 'px system-ui, sans-serif'; ctx.textBaseline = 'top';
  for (let i = i0; i < i1; i++) for (let j = j0; j < j1; j++) {
    const t = 'region ' + i + ', ' + j, x = Math.max(toX(D.rx0 + i * D.rsize), 0) + 5 * dpr, y = Math.max(toY(D.rz0 + j * D.rsize), 0) + 5 * dpr;
    if (x > toX(D.rx0 + (i + 1) * D.rsize) - 40 * dpr || y > toY(D.rz0 + (j + 1) * D.rsize) - 20 * dpr) continue;
    ctx.lineWidth = 3 * dpr; ctx.strokeStyle = 'rgba(0,0,0,.7)'; ctx.strokeText(t, x, y);
    ctx.fillStyle = '#ffeb3b'; ctx.fillText(t, x, y);
  }
}
function scaleBar() {
  const bpx = D.bpp / view.s;
  let best = 1;
  for (const v of [1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000]) if (v / bpx <= 140) best = v;
  $('sbar').style.width = Math.round(best / bpx) + 'px';
  $('stext').textContent = best + (best === 1 ? ' block' : ' blocks');
}

cv.addEventListener('wheel', e => { e.preventDefault(); const r = cv.getBoundingClientRect(); zoomAt(e.clientX - r.left, e.clientY - r.top, Math.exp(-e.deltaY * 0.0015)); }, {passive: false});
let drag = null;
// A click (pressed and released without dragging) copies a teleport command
// to the point to the clipboard: x and z of the block, y two above the
// ground there (the elev layer), so the player lands on top.
let press = null;
cv.addEventListener('pointerdown', e => { drag = {x: e.clientX, y: e.clientY}; press = {x: e.clientX, y: e.clientY}; cv.setPointerCapture(e.pointerId); cv.classList.add('drag'); });
cv.addEventListener('pointerup', e => {
  drag = null; cv.classList.remove('drag');
  if (press && Math.hypot(e.clientX - press.x, e.clientY - press.y) < 5 && hover && !hover.gone) copyTp();
  press = null;
});
function copyTp() {
  // The elevation layer holds bytes (0..255 over its range): back to blocks
  // (it took the byte itself, about 50, so every teleport went underground).
  // Two blocks over the top (the byte's rounding is up to 1.5 blocks).
  const L = byKey.elev, b = vals.elev ? vals.elev[hover.k] : undefined;
  const y = L && b !== undefined ? Math.ceil(value(L, b)) + 3 : '~';
  const cmd = '/tp @s ' + hover.x + ' ' + y + ' ' + hover.z;
  const done = () => { $('xy').textContent = 'Copied: ' + cmd; };
  if (navigator.clipboard && window.isSecureContext) navigator.clipboard.writeText(cmd).then(done, () => fallbackCopy(cmd, done));
  else fallbackCopy(cmd, done);
}
function fallbackCopy(text, done) {
  const t = document.createElement('textarea');
  t.value = text; t.style.position = 'fixed'; t.style.opacity = '0';
  document.body.appendChild(t); t.select();
  try { document.execCommand('copy'); done(); } catch (err) { $('xy').textContent = text; }
  document.body.removeChild(t);
}
cv.addEventListener('pointermove', e => {
  const r = cv.getBoundingClientRect(), sx = e.clientX - r.left, sy = e.clientY - r.top;
  if (drag) { view.x -= (e.clientX - drag.x) / view.s; view.y -= (e.clientY - drag.y) / view.s; drag = {x: e.clientX, y: e.clientY}; }
  const mx = view.x + sx / view.s, my = view.y + sy / view.s;
  if (mx >= 0 && my >= 0 && mx < PW * P && my < PW * P) {
    const pi = Math.floor(mx / P), pj = Math.floor(my / P);
    hover = {k: pj * PW + pi, mx: (pi + 0.5) * P, my: (pj + 0.5) * P, x: Math.floor(D.x0 + mx * D.bpp), z: Math.floor(D.z0 + my * D.bpp)};
    readout();
  } else hover = null;
  draw();
});
cv.addEventListener('pointerleave', () => { if (!drag && hover) { hover.gone = true; draw(); } });
$('opacity').addEventListener('input', e => { opacity = e.target.value / 100; $('opv').textContent = e.target.value + '%'; draw(); });
$('water').addEventListener('change', e => { showWater = e.target.checked; draw(); });
$('regions').addEventListener('change', e => { showRegions = e.target.checked; draw(); });
$('home').addEventListener('click', centre);
$('all').addEventListener('click', fitAll);
$('zin').addEventListener('click', () => { const r = cv.getBoundingClientRect(); zoomAt(r.width / 2, r.height / 2, 1.5); });
$('zout').addEventListener('click', () => { const r = cv.getBoundingClientRect(); zoomAt(r.width / 2, r.height / 2, 1 / 1.5); });
$('png').addEventListener('click', savePng);
new ResizeObserver(resize).observe(cv);

// Save PNG (the user, 2026-12-04: "save a png of what is being shown in resonic
// map, cropping out all the black"): the map as drawn now, without the pointer's
// box, cut to the part of the map in view, then trimmed of rows and columns at
// the edges that are only black or empty (outside the map, uncharted ground).
function savePng() {
  if (!relief) return;
  const keep = hover;
  hover = null; draw();
  const k = view.s * dpr;
  let x0 = Math.max(0, Math.floor(-view.x * k)), y0 = Math.max(0, Math.floor(-view.y * k));
  let x1 = Math.min(cv.width, Math.ceil((W - view.x) * k)), y1 = Math.min(cv.height, Math.ceil((W - view.y) * k));
  const fail = () => { hover = keep; draw(); $('xy').textContent = 'Nothing to save: no map in view'; };
  if (x1 <= x0 || y1 <= y0) return fail();
  const d = ctx.getImageData(x0, y0, x1 - x0, y1 - y0), w = d.width, h = d.height, px = d.data;
  hover = keep; draw();
  const dark = (x, y) => { const i = 4 * (y * w + x); return px[i + 3] < 16 || px[i] + px[i + 1] + px[i + 2] < 30; };
  const rowDark = y => { for (let x = 0; x < w; x++) if (!dark(x, y)) return false; return true; };
  const colDark = (x, a, b) => { for (let y = a; y < b; y++) if (!dark(x, y)) return false; return true; };
  let t = 0, b = h, l = 0, r = w;
  while (t < b && rowDark(t)) t++;
  while (b > t && rowDark(b - 1)) b--;
  while (l < r && colDark(l, t, b)) l++;
  while (r > l && colDark(r - 1, t, b)) r--;
  if (r <= l || b <= t) return fail();
  const out = document.createElement('canvas');
  out.width = r - l; out.height = b - t;
  out.getContext('2d').putImageData(d, -l, -t, l, t, r - l, b - t);
  const cx = Math.round(D.x0 + (view.x + (x0 + (l + r) / 2) / k) * D.bpp), cz = Math.round(D.z0 + (view.y + (y0 + (t + b) / 2) / k) * D.bpp);
  const name = 'resonic-map ' + D.seed + ' ' + cx + ' ' + cz + (layer ? ' ' + layer.key : '') + '.png';
  out.toBlob(blob => {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob); a.download = name;
    document.body.appendChild(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 5000);
    $('xy').textContent = 'Saved ' + name + ' (' + out.width + ' x ' + out.height + ')';
  }, 'image/png');
}

(async function boot() {
  $('sub').textContent = 'Seed ' + D.seed + ' · ' + D.settings;
  $('foot').textContent = 'Centred on x ' + D.cx + ', z ' + D.cz + ' (the red dot: where you stood), ' + (2 * D.radius) + ' blocks across, ' + D.bpp + ' blocks per pixel; parameters every ' + D.bpp * P + ' blocks. Ground is the natural ground before river valleys are cut.' + (D.hollows ? '' : ' Small lakes in hollows are left out at this size.') + ' Made in ' + D.made + '.';
  [relief, water] = await Promise.all([load(D.relief), load(D.water)]);
  for (const L of D.layers) { byKey[L.key] = L; vals[L.key] = await decode(L.png); }
  const e = byKey.elev;
  sea = new Uint8Array(N);
  for (let k = 0; k < N; k++) sea[k] = value(e, vals.elev[k]) < D.seaTop ? 1 : 0;
  $('loading').remove();
  buildList();
  resize();
  fitAll();
  select('');
})();
</script>
</body>
</html>
""";
}
