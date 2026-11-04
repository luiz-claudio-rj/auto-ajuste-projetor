// Roda: node tests/keystone.test.js
// Usa a geometria real medida numa foto do projetor. iPhone e Android reportam a gravidade com sinais opostos.
const fs = require('fs'), path = require('path');
let listener = null;
global.window = { addEventListener: (_, f) => { listener = f; }, devicePixelRatio: 1 };
global.screen = { orientation: { angle: 0 } };
global.document = { createElement: () => ({ getContext: () => ({}) }) };
global.DeviceMotionEvent = undefined;
const src = fs.readFileSync(path.join(__dirname, '../assets/keystone.js'), 'utf8')
  .replace(/return \{ enableMotion[^}]*\};/, 'return { blobsOf: blobs, enableMotion, levelFrame, assignGrid, toLevel, homography, apply, inv, mul, rectError, solveCorners, worsened, badFit };') + '\nreturn KS;';
const KS = new Function(src)();
const { homography, apply, inv, mul, rectError, solveCorners, assignGrid, toLevel, levelFrame, blobsOf } = KS;
KS.enableMotion();

const PW = 1920, PH = 1080, box = [[0, 0], [PW, 0], [PW, PH], [0, PH]];
const W = c => homography(box, [[c[0], c[1]], [c[2], c[3]], [c[4], c[5]], [c[6], c[7]]]);
const now = [379, 9, 1819, 255, 1905, 1070, 346, 948], start = [28, 17, 1840, 205, 1904, 1077, 0, 1077];
const P = mul(homography(box, [[575.4, 149.7], [1376.8, 207.3], [1391.8, 660], [574.4, 614]]), inv(W(now)));
const cols = [192, 576, 960, 1344, 1728], rows = [130, 540, 950];

function feedGravity(rollDeg, angleDeg, sign) {
  const t = rollDeg * Math.PI / 180, a = angleDeg * Math.PI / 180;
  const xs = 9.8 * Math.sin(t), ys = 9.8 * Math.cos(t);                 // "cima" na tela (y para cima)
  const gx = xs * Math.cos(a) + ys * Math.sin(a), gy = -xs * Math.sin(a) + ys * Math.cos(a);
  screen.orientation.angle = angleDeg;
  listener({ accelerationIncludingGravity: { x: sign * gx, y: sign * gy, z: 0 }, rotationRate: null });
}
function step(c, rollDeg) {
  const t = rollDeg * Math.PI / 180, F = levelFrame();
  const Htrue = mul(P, W(c));
  const pts = [];
  for (const y of rows) for (const x of cols) {
    const s = apply(Htrue, [x, y]);
    pts.push({ x: s[0] * Math.cos(t) - s[1] * Math.sin(t), y: s[0] * Math.sin(t) + s[1] * Math.cos(t), area: 100 });
  }
  const grid = assignGrid(pts, F, cols, rows);
  const Hobs = homography(grid.map(g => g.content), grid.map(g => g.lv));
  return solveCorners({ Hpc: mul(Hobs, inv(W(c))) }).corners;
}
const quality = c => rectError(box.map(p => apply(mul(P, W(c)), p)));

let fails = 0;
for (const [nome, sign] of [['Android', 1], ['iPhone', -1]]) for (const angle of [90, 270]) {
  feedGravity(0, angle, sign);
  const F = levelFrame(), det = F.ex[0] * F.ey[1] - F.ex[1] * F.ey[0], ok = det > 0.99 && F.ex[0] > 0.99 && Math.abs(F.roll) < 0.01;
  if (!ok) fails++;
  console.log(`${ok ? 'ok  ' : 'FALHA'} ${nome.padEnd(7)} ângulo ${angle}: quadro sem espelhar (det ${det.toFixed(2)}, nível ${F.roll.toFixed(1)}°)`);
}
for (const [nome, sign] of [['Android', 1], ['iPhone', -1]])
  for (const angle of [90, 270]) for (const roll of [-6, 0, 6]) {
    feedGravity(roll, angle, sign);
    let c = start;
    for (let i = 0; i < 3; i++) c = step(c, roll);
    const e = quality(c), ok = e.maxAng < 0.6 && Math.abs(e.tilt) < 0.6;
    if (!ok) fails++;
    console.log(`${ok ? 'ok  ' : 'FALHA'} ${nome.padEnd(7)} ângulo ${angle} roll ${String(roll).padStart(2)}: esquadro ${e.maxAng.toFixed(1)}°, inclinação ${e.tilt.toFixed(1)}°`);
  }
const w = KS.worsened;
const guard = [w({ maxAng: 2, tilt: 0.2 }, { maxAng: 7.7, tilt: 4 }) === true, w({ maxAng: 8, tilt: 3 }, { maxAng: 0.5, tilt: 0.2 }) === false, w({ maxAng: 0.4, tilt: 0.1 }, { maxAng: 0.6, tilt: 0.2 }) === false];
console.log(guard.every(Boolean) ? 'ok   trava contra piora' : 'FALHA trava contra piora'); if (!guard.every(Boolean)) fails++;
const fit = [!KS.badFit(4.9, 500), !KS.badFit(1.7, 330), KS.badFit(100, 500)];
console.log(fit.every(Boolean) ? 'ok   limite proporcional à grade' : 'FALHA limite proporcional à grade'); if (!fit.every(Boolean)) fails++;
// foto simulada: 15 pontos com perspectiva, 24 letras e a barra de progresso
{
  const W = 640, H = 360, g = new Float32Array(W * H);
  const fill = (x0, y0, x1, y1) => { for (let y = y0; y < y1; y++) for (let x = x0; x < x1; x++) g[y * W + x] = 255; };
  const disc = (cx, cy, r) => { for (let y = -r; y <= r; y++) for (let x = -r; x <= r; x++) if (x * x + y * y <= r * r) g[Math.round(cy + y) * W + Math.round(cx + x)] = 255; };
  cols.forEach((x, c) => rows.forEach((y, r) => disc(100 + c * 110, 60 + r * 100, 3 + c)));         // raios de 3 a 7: tamanhos bem diferentes
  for (let i = 0; i < 24; i++) { fill(60 + i * 18, 320, 62 + i * 18, 328); fill(60 + i * 18, 320, 67 + i * 18, 322); }  // letras finas, em L
  fill(40, 345, 600, 348);
  const d = blobsOf({ g, W, H }), G = assignGrid(d.pts, { ex: [1, 0], ey: [0, 1] }, cols, rows);
  const Hg = homography(G.map(q => q.content), G.map(q => q.lv));
  const res = Math.max(...G.map(q => { const p = apply(Hg, q.content); return Math.hypot(p[0] - q.lv[0], p[1] - q.lv[1]); }));
  const ok = d.pts.length === 15 && res < 3;
  console.log(`${ok ? 'ok  ' : 'FALHA'} letras e barra ignoradas: ${d.pts.length} blobs, desvio ${res.toFixed(1)} px`); if (!ok) fails++;
}
// fotos reais de falhas: sala clara (parede quase branca) e sala escura com perspectiva forte
for (const [foto, ini, fim] of [['sala-clara', [183, 89], [456, 238]], ['sala-escura', [185, 91], [477, 241]]]) {
  // as fotos mostram um quarto de verdade e ficam fora do repositório
  if (!fs.existsSync(path.join(__dirname, `fixtures/${foto}.jpg`))) { console.log(`pulado ${foto}: foto não disponível`); continue; }
  const { execFileSync } = require('child_process'), os = require('os');
  const bmp = path.join(os.tmpdir(), `autoajuste-${foto}.bmp`);
  execFileSync('sips', ['-s', 'format', 'bmp', path.join(__dirname, `fixtures/${foto}.jpg`), '--out', bmp], { stdio: 'ignore' });
  const b = fs.readFileSync(bmp), off = b.readUInt32LE(10), W = b.readInt32LE(18), hRaw = b.readInt32LE(22), H = Math.abs(hRaw), bpp = b.readUInt16LE(28) / 8, stride = Math.ceil(W * bpp / 4) * 4;
  const g = new Float32Array(W * H);
  for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) { const o = off + (hRaw > 0 ? H - 1 - y : y) * stride + x * bpp; g[y * W + x] = 0.114 * b[o] + 0.587 * b[o + 1] + 0.299 * b[o + 2]; }
  let msg, ok = false;
  try {
    const t0 = Date.now(), d = blobsOf({ g, W, H }), G = assignGrid(d.pts, { ex: [1, 0], ey: [0, 1] }, cols, rows), ms = Date.now() - t0;
    const Hg = homography(G.map(q => q.content), G.map(q => q.lv));
    const res = Math.max(...G.map(q => { const p = apply(Hg, q.content); return Math.hypot(p[0] - q.lv[0], p[1] - q.lv[1]); }));
    const a = G[0].lv, z = G[14].lv, span = Math.hypot(z[0] - a[0], z[1] - a[1]);
    ok = !KS.badFit(res, span) && Math.hypot(a[0] - ini[0], a[1] - ini[1]) < 6 && Math.hypot(z[0] - fim[0], z[1] - fim[1]) < 6;
    msg = `${d.pts.length} candidatos, desvio ${res.toFixed(1)} px, canto (${a.map(Math.round)}) a (${z.map(Math.round)}), ${ms} ms`;
  } catch (e) { msg = e.message; }
  console.log(`${ok ? 'ok  ' : 'FALHA'} ${foto}, foto real: ${msg}`); if (!ok) fails++;
}
process.exit(fails ? 1 : 0);
