// Keystone automático — roda no celular.
//
// Espaços de coordenadas (todos com y para baixo):
//   conteúdo : o que o app desenha (1920x1080) — a grade de pontos é definida aqui
//   painel   : pixels reais do DLP (1920x1080); o keystone do firmware leva conteúdo → quadrilátero no painel
//   câmera   : imagem da câmera reamostrada (CAP_W px de largura), girada para o "nível" do acelerômetro
//
// Ideia: medimos conteúdo→câmera (15 pontos); descontando o keystone atual (conteúdo→painel),
// obtemos painel→câmera, que só depende da posição física do projetor e da parede. Aí escolhemos o
// maior retângulo 16:9 nivelado que cabe na área projetável vista pela câmera e o levamos de volta ao painel.

const KS = (() => {
  const CAP_W = 640;
  const PW = 1920, PH = 1080, PMAX_X = 1917, PMAX_Y = 1077;

  // ------------------------------------------------------------ álgebra 3x3 / homografia
  function solve(A, b) {                      // eliminação de Gauss com pivotamento parcial
    const n = b.length, M = A.map((r, i) => [...r, b[i]]);
    for (let c = 0; c < n; c++) {
      let p = c;
      for (let r = c + 1; r < n; r++) if (Math.abs(M[r][c]) > Math.abs(M[p][c])) p = r;
      if (Math.abs(M[p][c]) < 1e-12) throw new Error('sistema singular');
      [M[c], M[p]] = [M[p], M[c]];
      for (let r = 0; r < n; r++) if (r !== c) {
        const f = M[r][c] / M[c][c];
        for (let k = c; k <= n; k++) M[r][k] -= f * M[c][k];
      }
    }
    return M.map((r, i) => r[n] / r[i]);
  }
  function normT(pts) {                       // normalização de Hartley
    const n = pts.length, mx = pts.reduce((s, p) => s + p[0], 0) / n, my = pts.reduce((s, p) => s + p[1], 0) / n;
    const d = pts.reduce((s, p) => s + Math.hypot(p[0] - mx, p[1] - my), 0) / n || 1, k = Math.SQRT2 / d;
    return [[k, 0, -k * mx], [0, k, -k * my], [0, 0, 1]];
  }
  const mul = (A, B) => A.map((r, i) => B[0].map((_, j) => r.reduce((s, _, k) => s + A[i][k] * B[k][j], 0)));
  function inv(m) {
    const [a, b, c] = m[0], [d, e, f] = m[1], [g, h, i] = m[2];
    const A = e * i - f * h, B = -(d * i - f * g), C = d * h - e * g, det = a * A + b * B + c * C;
    if (Math.abs(det) < 1e-15) throw new Error('matriz não inversível');
    return [[A / det, -(b * i - c * h) / det, (b * f - c * e) / det],
            [B / det, (a * i - c * g) / det, -(a * f - c * d) / det],
            [C / det, -(a * h - b * g) / det, (a * e - b * d) / det]];
  }
  function apply(H, p) {
    const w = H[2][0] * p[0] + H[2][1] * p[1] + H[2][2];
    return [(H[0][0] * p[0] + H[0][1] * p[1] + H[0][2]) / w, (H[1][0] * p[0] + H[1][1] * p[1] + H[1][2]) / w];
  }
  /** Homografia src→dst por mínimos quadrados (≥4 pares), com normalização. */
  function homography(src, dst) {
    const Ts = normT(src), Td = normT(dst);
    const s = src.map(p => apply(Ts, p)), d = dst.map(p => apply(Td, p));
    const AtA = Array.from({ length: 8 }, () => new Array(8).fill(0)), Atb = new Array(8).fill(0);
    const add = (row, v) => { for (let i = 0; i < 8; i++) { Atb[i] += row[i] * v; for (let j = 0; j < 8; j++) AtA[i][j] += row[i] * row[j]; } };
    for (let k = 0; k < s.length; k++) {
      const [x, y] = s[k], [u, v] = d[k];
      add([x, y, 1, 0, 0, 0, -u * x, -u * y], u);
      add([0, 0, 0, x, y, 1, -v * x, -v * y], v);
    }
    const h = solve(AtA, Atb);
    const Hn = [[h[0], h[1], h[2]], [h[3], h[4], h[5]], [h[6], h[7], 1]];
    const H = mul(inv(Td), mul(Hn, Ts));
    return H.map(r => r.map(v => v / H[2][2]));
  }

  // ------------------------------------------------------------ nível (acelerômetro)
  let grav = null;
  let lastShake = 0, hasGyro = false;
  function onMotion(e) {
    const g = e.accelerationIncludingGravity;
    if (g && g.x !== null) grav = { x: g.x, y: g.y, z: g.z };
    const r = e.rotationRate;
    if (r && r.alpha !== null) {
      hasGyro = true;
      if (Math.hypot(r.alpha || 0, r.beta || 0, r.gamma || 0) > 8) lastShake = performance.now();   // °/s
    }
  }
  /** true quando o celular está parado há pelo menos 250 ms (ou se não há giroscópio). */
  const steady = () => !hasGyro || performance.now() - lastShake > 250;
  async function enableMotion() {
    try {
      if (typeof DeviceMotionEvent !== 'undefined' && typeof DeviceMotionEvent.requestPermission === 'function') {
        const r = await DeviceMotionEvent.requestPermission();   // iOS exige toque do usuário
        if (r !== 'granted') return false;
      }
      window.addEventListener('devicemotion', onMotion);
      return true;
    } catch (e) { return false; }
  }
  /** Vetores unitários "direita" e "baixo" nivelados, em coordenadas da imagem (y para baixo). */
  function levelFrame() {
    if (!grav) return { ex: [1, 0], ey: [0, 1], roll: null };
    const a = ((screen.orientation && screen.orientation.angle) || window.orientation || 0) * Math.PI / 180;
    // accelerationIncludingGravity aponta "para cima" (reação à gravidade) no referencial do aparelho.
    // Aparelho → tela (y para cima): girar por a. Com a=90° (topo do aparelho à esquerda), cima da tela = +x do aparelho.
    const xs = grav.x * Math.cos(a) - grav.y * Math.sin(a);
    const ys = grav.x * Math.sin(a) + grav.y * Math.cos(a);
    const upImg = [xs, -ys];                                      // imagem tem y para baixo
    const n = Math.hypot(upImg[0], upImg[1]);
    if (n < 2) return { ex: [1, 0], ey: [0, 1], roll: null };   // celular quase deitado na horizontal
    // iPhone e Android reportam a gravidade com sinais opostos. A tela mostra a câmera em pé, então "baixo"
    // sempre aponta para +y da imagem: isso resolve o sinal sem depender do aparelho.
    let ey = [-upImg[0] / n, -upImg[1] / n];                    // "baixo"
    if (ey[1] < 0) ey = [-ey[0], -ey[1]];
    const ex = [ey[1], -ey[0]];                                  // "direita": rotação de ey, nunca espelhamento
    return { ex, ey, roll: Math.atan2(ex[1], ex[0]) * 180 / Math.PI };
  }
  const toLevel = (F, p) => [p[0] * F.ex[0] + p[1] * F.ex[1], p[0] * F.ey[0] + p[1] * F.ey[1]];
  const fromLevel = (F, q) => [q[0] * F.ex[0] + q[1] * F.ey[0], q[0] * F.ex[1] + q[1] * F.ey[1]];

  // ------------------------------------------------------------ captura e detecção
  const cvs = document.createElement('canvas'), cctx = cvs.getContext('2d', { willReadFrequently: true });
  function grab(video) {
    const W = CAP_W, H = Math.round(CAP_W * video.videoHeight / video.videoWidth);
    cvs.width = W; cvs.height = H;
    cctx.drawImage(video, 0, 0, W, H);
    const d = cctx.getImageData(0, 0, W, H).data, g = new Float32Array(W * H);
    for (let i = 0, j = 0; i < g.length; i++, j += 4) g[i] = 0.299 * d[j] + 0.587 * d[j + 1] + 0.114 * d[j + 2];
    return { g, W, H };
  }
  /** Mínimo ou máximo em janela móvel (van Herk), linha por linha ou coluna por coluna. */
  function slide(src, dst, W, H, r, horizontal, useMax) {
    const lines = horizontal ? H : W, n = horizontal ? W : H, step = horizontal ? 1 : W, jump = horizontal ? W : 1, s = 2 * r + 1;
    const a = new Float32Array(n), b = new Float32Array(n);
    for (let l = 0; l < lines; l++) {
      const base = l * jump;
      for (let i = 0; i < n; i++) {
        const v = src[base + i * step];
        a[i] = i % s === 0 ? v : useMax ? (a[i - 1] > v ? a[i - 1] : v) : (a[i - 1] < v ? a[i - 1] : v);
      }
      for (let i = n - 1; i >= 0; i--) {
        const v = src[base + i * step];
        b[i] = (i + 1) % s === 0 || i === n - 1 ? v : useMax ? (b[i + 1] > v ? b[i + 1] : v) : (b[i + 1] < v ? b[i + 1] : v);
      }
      for (let i = 0; i < n; i++) {
        const p = b[i - r < 0 ? 0 : i - r], q = a[i + r >= n ? n - 1 : i + r];
        dst[base + i * step] = useMax ? (p > q ? p : q) : (p < q ? p : q);
      }
    }
  }
  /** Só o que é mais claro que a vizinhança e menor que 2r+1: some a parede, somem as bordas de móveis. */
  function topHat(g, W, H, r) {
    const n = W * H, t1 = new Float32Array(n), t2 = new Float32Array(n), out = new Float32Array(n);
    slide(g, t1, W, H, r, true, false); slide(t1, t2, W, H, r, false, false);     // erosão
    slide(t2, t1, W, H, r, true, true); slide(t1, t2, W, H, r, false, true);      // dilatação
    for (let i = 0; i < n; i++) out[i] = g[i] - t2[i];
    return out;
  }
  /** Manchas claras e redondas numa única foto, pelo contraste local: funciona com a sala clara ou escura. */
  function blobs(on) {
    const { W, H } = on, n = W * H, diff = topHat(on.g, W, H, Math.round(W * 0.02));
    let mx = 0;
    for (let i = 0; i < n; i++) if (diff[i] > mx) mx = diff[i];
    const thr = 18, lab = new Int32Array(n), out = [], stack = [];
    for (let i = 0; i < n; i++) {
      if (lab[i] || diff[i] < thr) continue;
      let sw = 0, sx = 0, sy = 0, area = 0, peak = 0, x0 = W, x1 = 0, y0 = H, y1 = 0;
      lab[i] = 1; stack.push(i);
      while (stack.length) {
        const k = stack.pop(), x = k % W, y = (k / W) | 0, w = diff[k];
        sw += w; sx += w * x; sy += w * y; area++;
        if (w > peak) peak = w;
        x0 = Math.min(x0, x); x1 = Math.max(x1, x); y0 = Math.min(y0, y); y1 = Math.max(y1, y);
        if (x > 0 && !lab[k - 1] && diff[k - 1] >= thr) { lab[k - 1] = 1; stack.push(k - 1); }
        if (x < W - 1 && !lab[k + 1] && diff[k + 1] >= thr) { lab[k + 1] = 1; stack.push(k + 1); }
        if (y > 0 && !lab[k - W] && diff[k - W] >= thr) { lab[k - W] = 1; stack.push(k - W); }
        if (y < H - 1 && !lab[k + W] && diff[k + W] >= thr) { lab[k + W] = 1; stack.push(k + W); }
      }
      // só formas redondas: letras, barras e reflexos não são pontos da grade
      const bw = x1 - x0 + 1, bh = y1 - y0 + 1, round = Math.max(bw, bh) / Math.min(bw, bh) <= 2.5 && area / (bw * bh) >= 0.5;
      if (area >= 4 && area < n * 0.02 && round) out.push({ x: sx / sw, y: sy / sw, area, peak });
    }
    out.sort((a, b) => b.peak - a.peak);
    return { pts: out.slice(0, 60), max: mx, thr };
  }
  /**
   * Acha a grade 5x3 entre as manchas pela geometria: sobra de coisa clara no quarto não forma uma grade.
   * Testa trincas (canto, vizinho à direita, vizinho abaixo), fica com a que mais acerta e refina por homografia.
   */
  function assignGrid(pts, F, cols, rows) {
    const need = cols.length * rows.length;
    if (pts.length < need) throw new Error('achei ' + pts.length + ' de ' + need + ' pontos — aponte para a projeção inteira');
    const P = pts.map(b => toLevel(F, [b.x, b.y])), used = new Int32Array(P.length);
    let stamp = 0;
    const nearest = (qx, qy, tol) => {
      let bi = -1, bd = tol * tol;
      for (let i = 0; i < P.length; i++) {
        if (used[i] === stamp) continue;
        const dx = P[i][0] - qx, dy = P[i][1] - qy, d = dx * dx + dy * dy;
        if (d < bd) { bd = d; bi = i; }
      }
      return bi;
    };
    /** Reajusta por homografia: a perspectiva afasta a grade do reticulado inicial. */
    const refine = seed => {
      let cur = seed;
      for (let round = 0; round < 3 && cur.length >= 4; round++) {
        const Hg = homography(cur.map(q => q.content), cur.map(q => P[q.i]));
        const p = apply(Hg, [cols[0], rows[0]]), q = apply(Hg, [cols[1], rows[1]]), tol = 0.3 * Math.min(Math.abs(q[0] - p[0]), Math.abs(q[1] - p[1]));
        const found = [];
        stamp++;
        for (const y of rows) for (const x of cols) {
          const e = apply(Hg, [x, y]), i = nearest(e[0], e[1], tol);
          if (i >= 0) { used[i] = stamp; found.push({ content: [x, y], i }); }
        }
        cur = found;
      }
      return cur;
    };
    /** Grade completa cujos pontos caem todos onde a homografia manda. */
    const consistent = g => {
      const Hg = homography(g.map(q => q.content), g.map(q => P[q.i]));
      const a = P[g[0].i], z = P[g[g.length - 1].i], span = Math.hypot(z[0] - a[0], z[1] - a[1]);
      return !badFit(Math.max(...g.map(q => { const e = apply(Hg, q.content), t = P[q.i]; return Math.hypot(e[0] - t[0], e[1] - t[1]); })), span);
    };
    let best = [], refined = 0;
    search:
    for (let a = 0; a < P.length; a++) for (let b = 0; b < P.length; b++) {
      const ux = P[b][0] - P[a][0], uy = P[b][1] - P[a][1];
      if (ux < 8 || Math.abs(uy) > 0.6 * ux) continue;
      for (let c = 0; c < P.length; c++) {
        const vx = P[c][0] - P[a][0], vy = P[c][1] - P[a][1];
        if (vy < 8 || Math.abs(vx) > 0.6 * vy) continue;
        const lu = Math.hypot(ux, uy), lv = Math.hypot(vx, vy), ratio = lu / lv;
        if (ratio < 0.5 || ratio > 2) continue;
        const tol = 0.22 * Math.min(lu, lv), found = [];
        stamp++;
        for (let r = 0; r < rows.length; r++) for (let k = 0; k < cols.length; k++) {
          const i = nearest(P[a][0] + k * ux + r * vx, P[a][1] + k * uy + r * vy, tol);
          if (i >= 0) { used[i] = stamp; found.push({ content: [cols[k], rows[r]], i }); }
        }
        if (found.length < 8) continue;
        // com perspectiva, uma grade deslocada acerta mais no chute inicial que a verdadeira: só o refinamento separa as duas
        const full = refine(found);
        if (full.length === need && consistent(full)) { best = full; break search; }
        if (full.length < need && full.length > best.length) best = full;
        if (++refined >= 400) break search;
      }
    }
    if (best.length < 8) throw new Error('não reconheci a grade de pontos — aponte para a projeção inteira');
    if (best.length < need) throw new Error('achei ' + best.length + ' de ' + need + ' pontos — aponte para a projeção inteira');
    return best.map(q => ({ content: q.content, lv: P[q.i] }));
  }

  // ------------------------------------------------------------ maior retângulo 16:9 dentro do quadrilátero
  function maxRect(quad, aspect) {
    let ar = 0;
    for (let i = 0; i < 4; i++) { const a = quad[i], b = quad[(i + 1) % 4]; ar += a[0] * b[1] - b[0] * a[1]; }
    const s = Math.sign(ar);
    const dirs = [[-1, -1], [1, -1], [1, 1], [-1, 1]].map(([x, y]) => [x, y / aspect]);
    function halfW(c) {
      let best = Infinity;
      for (let i = 0; i < 4; i++) {
        const a = quad[i], b = quad[(i + 1) % 4], e = [b[0] - a[0], b[1] - a[1]];
        const base = s * (e[0] * (c[1] - a[1]) - e[1] * (c[0] - a[0]));
        if (base <= 0) return 0;
        for (const d of dirs) {
          const k = s * (e[0] * d[1] - e[1] * d[0]);
          if (k < 0) best = Math.min(best, base / -k);
        }
      }
      return best;
    }
    const xs = quad.map(p => p[0]), ys = quad.map(p => p[1]);
    let x0 = Math.min(...xs), x1 = Math.max(...xs), y0 = Math.min(...ys), y1 = Math.max(...ys);
    let best = { c: [(x0 + x1) / 2, (y0 + y1) / 2], a: 0 };
    for (let round = 0; round < 4; round++) {
      const N = 24;
      for (let i = 0; i <= N; i++) for (let j = 0; j <= N; j++) {
        const c = [x0 + (x1 - x0) * i / N, y0 + (y1 - y0) * j / N], a = halfW(c);
        if (a > best.a) best = { c, a };
      }
      const rx = (x1 - x0) / 6, ry = (y1 - y0) / 6;
      x0 = best.c[0] - rx; x1 = best.c[0] + rx; y0 = best.c[1] - ry; y1 = best.c[1] + ry;
    }
    const { c, a } = best, b = a / aspect;
    return [[c[0] - a, c[1] - b], [c[0] + a, c[1] - b], [c[0] + a, c[1] + b], [c[0] - a, c[1] + b]];
  }

  // ------------------------------------------------------------ métricas
  function rectError(q) {                     // q: TL,TR,BR,BL nivelados
    let maxAng = 0;
    for (let i = 0; i < 4; i++) {
      const p = q[(i + 3) % 4], c = q[i], n = q[(i + 1) % 4];
      const u = [p[0] - c[0], p[1] - c[1]], v = [n[0] - c[0], n[1] - c[1]];
      const ang = Math.acos((u[0] * v[0] + u[1] * v[1]) / (Math.hypot(...u) * Math.hypot(...v))) * 180 / Math.PI;
      maxAng = Math.max(maxAng, Math.abs(ang - 90));
    }
    const top = Math.hypot(q[1][0] - q[0][0], q[1][1] - q[0][1]), bot = Math.hypot(q[2][0] - q[3][0], q[2][1] - q[3][1]);
    const lef = Math.hypot(q[3][0] - q[0][0], q[3][1] - q[0][1]), rig = Math.hypot(q[2][0] - q[1][0], q[2][1] - q[1][1]);
    const tilt = Math.atan2(q[1][1] - q[0][1], q[1][0] - q[0][0]) * 180 / Math.PI;
    return { maxAng, aspect: ((top + bot) / 2) / ((lef + rig) / 2), tilt };
  }

  /**
   * Os pontos não formam uma grade plana? O limite é proporcional à grade: o desvio cresce junto com a
   * imagem na foto (zoom, distância). 2% ainda separa com folga uma grade trocada, que erra perto de 25%.
   */
  const badFit = (res, span) => res / span > 0.02;

  /** true se o resultado ficou pior que o ponto de partida (0,5° de folga para o ruído da medição). */
  const worsened = (before, after) => after.maxAng > before.maxAng + 0.5 || Math.abs(after.tilt) > Math.abs(before.tilt) + 0.5;

  // ------------------------------------------------------------ medição
  /** Modelo a partir de UMA foto (a grade de pontos já precisa estar projetada). */
  function modelFromFrame(frame, ks, F) {
    const det = blobs(frame);
    if (det.max < 18) throw new Error('não vejo a projeção');
    const grid = assignGrid(det.pts, F, ks.dots.x, ks.dots.y);
    const Hobs = homography(grid.map(g => g.content), grid.map(g => g.lv));   // conteúdo → câmera nivelada
    const res = Math.max(...grid.map(g => { const q = apply(Hobs, g.content); return Math.hypot(q[0] - g.lv[0], q[1] - g.lv[1]); }));
    const c = ks.corners;                                                      // TL,TR,BR,BL no painel
    const Wk = homography([[0, 0], [PW, 0], [PW, PH], [0, PH]], [[c[0], c[1]], [c[2], c[3]], [c[4], c[5]], [c[6], c[7]]]);
    const Hpc = mul(Hobs, inv(Wk));                                           // painel → câmera nivelada
    const contentQuad = [[0, 0], [PW, 0], [PW, PH], [0, PH]].map(q => apply(Hobs, q));
    const a = grid[0].lv, b = grid[grid.length - 1].lv, span = Math.hypot(b[0] - a[0], b[1] - a[1]);   // diagonal da grade
    return { F, ks, det, grid, Hobs, Hpc, res, span, contentQuad, err: rectError(contentQuad) };
  }

  const median = a => { const b = a.slice().sort((x, y) => x - y); return b[Math.floor(b.length / 2)]; };

  /**
   * Projeta a grade e junta `want` fotos boas tiradas com o celular firme.
   * Cada foto gera seu próprio modelo/solução; o resultado é a mediana (o tremor da mão se cancela).
   */
  async function capture(ctx, want = 6, onProgress = () => {}) {
    const ks = await ctx.api('/api/keystone');
    await ctx.api('/api/mode?m=DOTS', {});
    await ctx.sleep(350);
    await ctx.waitFrames(3);
    const good = [], t0 = performance.now(), fits = [];
    let lastErr = 'nenhuma foto válida', tries = 0, last = null;
    while (good.length < want && performance.now() - t0 < 12000) {
      ctx.checkAbort && ctx.checkAbort();
      await ctx.waitFrames(1);
      if (!steady()) { onProgress(good.length, want, false); continue; }
      tries++;
      try {
        const m = modelFromFrame(grab(ctx.video), ks, levelFrame());
        fits.push(m.res / m.span); last = m;
        if (badFit(m.res, m.span)) throw new Error('pontos desalinhados (' + (100 * m.res / m.span).toFixed(1) + '% da grade)');
        m.sol = solveCorners(m);
        good.push(m);
        onProgress(good.length, want, true);
      } catch (e) { lastErr = e.message; }
    }
    if (good.length < 3 && ctx.sendFrame) ctx.sendFrame(cvs);
    const sorted = fits.slice().sort((x, y) => x - y), pct = v => v === undefined ? null : +(100 * v).toFixed(2);
    ctx.report && ctx.report({ tag: 'keystone', fotos: good.length, tentativas: tries, comGrade: fits.length, ajusteMin: pct(sorted[0]),
      ajusteMed: pct(sorted[sorted.length >> 1]), ajusteMax: pct(sorted[sorted.length - 1]), resPx: last && +last.res.toFixed(1), gradePx: last && Math.round(last.span),
      blobs: last && last.det.pts.length, ultimoErro: lastErr, giroscopio: hasGyro });
    if (good.length < 3) throw new Error(lastErr + ' (' + good.length + '/' + want + ' fotos boas). Mire na projeção inteira e segure firme');
    const corners = [0, 1, 2, 3, 4, 5, 6, 7].map(i => Math.round(median(good.map(m => m.sol.corners[i]))));
    const err = { maxAng: median(good.map(m => m.err.maxAng)), tilt: median(good.map(m => m.err.tilt)), aspect: median(good.map(m => m.err.aspect)) };
    const spread = Math.max(...[0, 1, 2, 3, 4, 5, 6, 7].map(i => { const v = good.map(m => m.sol.corners[i]); return Math.max(...v) - Math.min(...v); }));
    return { last: good[good.length - 1], n: good.length, tries, corners, err, spread, hasGyro };
  }

  /** Calcula os novos cantos do painel para um retângulo 16:9 nivelado máximo. */
  function solveCorners(m) {
    const panelQuad = [[0, 0], [PMAX_X, 0], [PMAX_X, PMAX_Y], [0, PMAX_Y]].map(p => apply(m.Hpc, p));
    let rect = maxRect(panelQuad, 16 / 9);
    const cx = rect.reduce((s, p) => s + p[0], 0) / 4, cy = rect.reduce((s, p) => s + p[1], 0) / 4;
    rect = rect.map(p => [cx + (p[0] - cx) * 0.985, cy + (p[1] - cy) * 0.985]);   // margem de 1,5%
    const Hcp = inv(m.Hpc);
    const corners = rect.map(p => apply(Hcp, p))
      .map(([x, y]) => [Math.min(PMAX_X, Math.max(0, Math.round(x))), Math.min(PMAX_Y, Math.max(0, Math.round(y)))]);
    return { panelQuad, rect, corners: corners.flat() };
  }

  /** Desenho esquemático: área projetável (cinza), imagem atual (azul), alvo (verde). */
  function draw(canvas, m, sol) {
    const dpr = window.devicePixelRatio || 1, W = canvas.clientWidth, H = canvas.clientHeight, g = canvas.getContext('2d');
    canvas.width = W * dpr; canvas.height = H * dpr; g.setTransform(dpr, 0, 0, dpr, 0, 0); g.clearRect(0, 0, W, H);
    const all = [...(sol ? sol.panelQuad : []), ...m.contentQuad];
    const xs = all.map(p => p[0]), ys = all.map(p => p[1]);
    const x0 = Math.min(...xs), x1 = Math.max(...xs), y0 = Math.min(...ys), y1 = Math.max(...ys);
    const k = Math.min((W - 16) / (x1 - x0), (H - 16) / (y1 - y0)), ox = (W - k * (x1 - x0)) / 2, oy = (H - k * (y1 - y0)) / 2;
    const T = p => [ox + (p[0] - x0) * k, oy + (p[1] - y0) * k];
    const poly = (q, color, fill) => { g.beginPath(); q.forEach((p, i) => { const t = T(p); i ? g.lineTo(...t) : g.moveTo(...t); }); g.closePath(); if (fill) { g.fillStyle = fill; g.fill(); } g.strokeStyle = color; g.lineWidth = 2; g.stroke(); };
    if (sol) poly(sol.panelQuad, '#5f5f5f', 'rgba(255,255,255,.05)');
    poly(m.contentQuad, '#ededed');
    if (sol) poly(sol.rect, '#4ade80');
    g.fillStyle = '#fbbf24'; m.grid.forEach(q => { const t = T(q.lv); g.beginPath(); g.arc(t[0], t[1], 2.5, 0, 7); g.fill(); });
  }

  return { enableMotion, levelFrame, capture, solveCorners, rectError, worsened, badFit, draw, steady };

})();
