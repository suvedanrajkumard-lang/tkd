window.TKDPulse = (function() {
  let audioCtx = null;
  function getAudio() {
    if (!audioCtx) {
      const Ctx = window.AudioContext || window.webkitAudioContext;
      if (Ctx) audioCtx = new Ctx();
    }
    if (audioCtx && audioCtx.state === 'suspended') audioCtx.resume();
    return audioCtx;
  }
  function playSound(type) {
    try {
      const ctx = getAudio(); if (!ctx) return;
      const now = ctx.currentTime;
      const tone = (f, d, dl = 0, w = 'sine', gVal = 0.25) => {
        const o = ctx.createOscillator(), g = ctx.createGain();
        o.type = w; o.frequency.setValueAtTime(f, now + dl);
        g.gain.setValueAtTime(gVal, now + dl);
        g.gain.exponentialRampToValueAtTime(0.001, now + dl + d);
        o.connect(g); g.connect(ctx.destination);
        o.start(now + dl); o.stop(now + dl + d);
      };
      if (type === 'point') { tone(880, 0.12, 0, 'triangle', 0.28); tone(1320, 0.16, 0.08, 'triangle', 0.24); }
      else if (type === 'penalty') { tone(240, 0.22, 0, 'sawtooth', 0.22); tone(190, 0.26, 0.18, 'sawtooth', 0.22); }
      else if (type === 'start') { tone(660, 0.18, 0, 'sine', 0.25); tone(990, 0.25, 0.14, 'sine', 0.25); }
      else if (type === 'tick') { tone(750, 0.06, 0, 'sine', 0.15); }
      else if (type === 'round_end' || type === 'buzzer') { tone(440, 0.78, 0, 'sawtooth', 0.30); }
      else if (type === 'match_end') { tone(523, 0.18, 0, 'triangle', 0.26); tone(659, 0.18, 0.15, 'triangle', 0.26); tone(784, 0.42, 0.3, 'triangle', 0.30); }
    } catch (e) {}
  }
  function formatClock(sec) {
    const s = Math.max(0, Math.floor(sec || 0));
    return `${Math.floor(s / 60)}:${(s % 60).toString().padStart(2, '0')}`;
  }
  function calcPoomsae(judgeScores) {
    const vals = Object.values(judgeScores || {});
    if (!vals.length) return { avgAcc: 0, avgPres: 0, total: 0, count: 0 };
    const accs = vals.map(v => Math.round(v.accuracy * 10)).sort((a, b) => a - b);
    const press = vals.map(v => Math.round(v.presentation * 10)).sort((a, b) => a - b);
    const useA = accs.length >= 5 ? accs.slice(1, -1) : accs;
    const useP = press.length >= 5 ? press.slice(1, -1) : press;
    const avgAcc = (useA.reduce((a, b) => a + b, 0) / useA.length) / 10;
    const avgPres = (useP.reduce((a, b) => a + b, 0) / useP.length) / 10;
    return { avgAcc, avgPres, total: avgAcc + avgPres, count: vals.length };
  }
  function connect({ role, matId = 'mat1', judgeId = null, onState, onStatus }) {
    let ws = null, timer = null, lat = 8;
    function open() {
      const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
      ws = new WebSocket(`${proto}//${location.host}`);
      ws.onopen = () => {
        if (onStatus) onStatus('connected', lat);
        send({ action: 'register', role, matId, judgeId });
        if (timer) clearInterval(timer);
        timer = setInterval(() => send({ action: 'ping', ts: Date.now(), latencyMs: lat }), 3000);
      };
      ws.onmessage = e => {
        try {
          const d = JSON.parse(e.data);
          if (d.type === 'pong' && d.ts) { lat = Math.max(1, Date.now() - d.ts); if (onStatus) onStatus('connected', lat); }
          else if (d.type === 'state' && onState) onState(d);
        } catch (err) {}
      };
      ws.onclose = () => { if (timer) clearInterval(timer); if (onStatus) onStatus('offline', 0); setTimeout(open, 1200); };
      ws.onerror = () => { try { ws.close(); } catch (err) {} };
    }
    function send(payload) { if (ws && ws.readyState === 1) ws.send(JSON.stringify({ matId, ...payload })); }
    function switchMat(m, j = judgeId) { matId = m; judgeId = j; send({ action: 'register', role, matId, judgeId }); }
    open();
    return { send, switchMat };
  }
  return { playSound, formatClock, calcPoomsae, connect };
})();
