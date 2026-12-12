window.OfflineQR = (function() {
  const GF_EXP = new Uint8Array(512), GF_LOG = new Uint8Array(256);
  (function() {
    let x = 1;
    for (let i = 0; i < 255; i++) { GF_EXP[i] = x; GF_LOG[x] = i; x <<= 1; if (x & 0x100) x ^= 0x11d; }
    for (let i = 255; i < 512; i++) GF_EXP[i] = GF_EXP[i - 255];
  })();
  const gfMul = (a, b) => (a === 0 || b === 0) ? 0 : GF_EXP[GF_LOG[a] + GF_LOG[b]];
  function rsGen(deg) {
    let poly = [1];
    for (let i = 0; i < deg; i++) {
      const next = new Array(poly.length + 1).fill(0), f = GF_EXP[i];
      for (let j = 0; j < poly.length; j++) { next[j] ^= poly[j]; next[j + 1] ^= gfMul(poly[j], f); }
      poly = next;
    }
    return poly;
  }
  function rsCompute(data, ecCount) {
    const gen = rsGen(ecCount), res = new Uint8Array(ecCount);
    for (let i = 0; i < data.length; i++) {
      const f = data[i] ^ res[0]; res.copyWithin(0, 1); res[ecCount - 1] = 0;
      for (let j = 0; j < ecCount; j++) res[j] ^= gfMul(gen[j + 1], f);
    }
    return res;
  }
  const SPECS = [[1,21,19,7,1,[]],[2,25,34,10,1,[6,18]],[3,29,55,15,1,[6,22]],[4,33,80,20,1,[6,26]],[5,37,108,26,1,[6,30]],[6,41,136,18,2,[6,34]]];
  function toSVG(text, px = 180) {
    const bytes = new TextEncoder().encode(text);
    const spec = SPECS.find(s => s[2] >= bytes.length + 2) || SPECS[SPECS.length - 1];
    const [, size, dataCap, ecPerBlock, blocks, align] = spec;
    const bits = [], push = (v, l) => { for (let i = l - 1; i >= 0; i--) bits.push((v >>> i) & 1); };
    push(4, 4); push(bytes.length, 8);
    for (const b of bytes) push(b, 8);
    for (let i = 0; i < Math.min(4, dataCap * 8 - bits.length); i++) bits.push(0);
    while (bits.length % 8 !== 0) bits.push(0);
    const dataBytes = [];
    for (let i = 0; i < bits.length; i += 8) { let b = 0; for (let j = 0; j < 8; j++) b = (b << 1) | bits[i + j]; dataBytes.push(b); }
    let pad = 0; while (dataBytes.length < dataCap) { dataBytes.push(pad ? 0x11 : 0xEC); pad ^= 1; }
    const bSize = dataCap / blocks, dB = [], eB = [];
    for (let b = 0; b < blocks; b++) { const sl = dataBytes.slice(b * bSize, (b + 1) * bSize); dB.push(sl); eB.push(rsCompute(sl, ecPerBlock)); }
    const fin = [];
    for (let i = 0; i < bSize; i++) for (let b = 0; b < blocks; b++) fin.push(dB[b][i]);
    for (let i = 0; i < ecPerBlock; i++) for (let b = 0; b < blocks; b++) fin.push(eB[b][i]);
    const mat = Array.from({length: size}, () => Array(size).fill(0));
    const fn = Array.from({length: size}, () => Array(size).fill(false));
    const setM = (r, c, v) => { if (r >= 0 && r < size && c >= 0 && c < size) { mat[r][c] = v ? 1 : 0; fn[r][c] = true; } };
    const finder = (row, col) => {
      for (let r = -1; r <= 7; r++) for (let c = -1; c <= 7; c++) {
        const dark = (r >= 0 && r <= 6 && (c === 0 || c === 6)) || (c >= 0 && c <= 6 && (r === 0 || r === 6)) || (r >= 2 && r <= 4 && c >= 2 && c <= 4);
        setM(row + r, col + c, dark);
      }
    };
    finder(0, 0); finder(0, size - 7); finder(size - 7, 0);
    if (align.length >= 2) { const p = align[1]; for (let r = -2; r <= 2; r++) for (let c = -2; c <= 2; c++) setM(p + r, p + c, Math.max(Math.abs(r), Math.abs(c)) !== 1); }
    for (let i = 8; i < size - 8; i++) { setM(6, i, i % 2 === 0); setM(i, 6, i % 2 === 0); }
    setM(size - 8, 8, true);
    for (let i = 0; i < 9; i++) { fn[8][i] = true; fn[i][8] = true; }
    for (let i = 0; i < 8; i++) { fn[8][size - 1 - i] = true; fn[size - 1 - i][8] = true; }
    const allB = []; for (const b of fin) for (let i = 7; i >= 0; i--) allB.push((b >>> i) & 1);
    let idx = 0, up = true;
    for (let col = size - 1; col >= 1; col -= 2) {
      if (col === 6) col--;
      for (let i = 0; i < size; i++) {
        const r = up ? size - 1 - i : i;
        for (let dx = 0; dx < 2; dx++) {
          const c = col - dx;
          if (!fn[r][c]) { const bit = idx < allB.length ? allB[idx++] : 0; mat[r][c] = bit ^ (((r + c) % 2 === 0) ? 1 : 0); }
        }
      }
      up = !up;
    }
    const fmt = 0b111011111000100;
    const c1 = [[8,0],[8,1],[8,2],[8,3],[8,4],[8,5],[8,7],[8,8],[7,8],[5,8],[4,8],[3,8],[2,8],[1,8],[0,8]];
    const c2 = [[size-1,8],[size-2,8],[size-3,8],[size-4,8],[size-5,8],[size-6,8],[size-7,8],[8,size-8],[8,size-7],[8,size-6],[8,size-5],[8,size-4],[8,size-3],[8,size-2],[8,size-1]];
    for (let i = 0; i < 15; i++) { const b = (fmt >>> (14 - i)) & 1; mat[c1[i][0]][c1[i][1]] = b; mat[c2[i][0]][c2[i][1]] = b; }
    const q = 3, tot = size + q * 2;
    let rects = '';
    for (let r = 0; r < size; r++) for (let c = 0; c < size; c++) if (mat[r][c]) rects += `<rect x="${c + q}" y="${r + q}" width="1" height="1"/>`;
    return `<svg xmlns="http://www.w3.org/2000/svg" width="${px}" height="${px}" viewBox="0 0 ${tot} ${tot}" shape-rendering="crispEdges"><rect width="${tot}" height="${tot}" fill="#ffffff"/><g fill="#0b1220">${rects}</g></svg>`;
  }
  return { toSVG };
})();
