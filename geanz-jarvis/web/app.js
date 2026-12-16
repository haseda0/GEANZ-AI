(() => {
  const qs = (sel) => document.querySelector(sel);
  const qsa = (sel) => Array.from(document.querySelectorAll(sel));
  const lsGet = (k, defVal = '') => { try { return localStorage.getItem(k) ?? defVal; } catch (_) { return defVal; } };
  const lsSet = (k, v) => { try { localStorage.setItem(k, v); } catch (_) {} };
  const ssGet = (k, defVal = '') => { try { return sessionStorage.getItem(k) ?? defVal; } catch (_) { return defVal; } };
  const ssSet = (k, v) => { try { sessionStorage.setItem(k, v); } catch (_) {} };
  const isLoopbackHost = () => ['127.0.0.1', 'localhost', '::1', ''].includes((location.hostname || '').toLowerCase());
  const withPinUrl = (url) => {
    const pin = ssGet('geanz_pin', '').trim();
    if (!pin || isLoopbackHost()) return url;
    const sep = url.includes('?') ? '&' : '?';
    return `${url}${sep}pin=${encodeURIComponent(pin)}`;
  };

  const state = {
    mode: 'auto',
    phase: 'idle',
    micLevel: 0,
    listening: false,
    wakeActive: false,
    sfxEnabled: true,
    voiceEnabled: true,
    activeUfoJobId: null,
    selectedDeviceId: lsGet('geanz_mic_id', ''),
    recognition: null,
    mediaRecorder: null,
    mediaStream: null,
    audioCtx: null,
    analyser: null,
    mediaSrc: null,
    freqBins: new Uint8Array(64),
    cfgLoaded: false,
    cfgDirty: false,
    livePollInFlight: false,
    pendingLivePoll: false,
    micSessionId: 0,
    manualStopRequested: false,
    earlyVoiceReady: null,
    lastRestoreFocusEl: null,
    lastAssistantDiv: null,
    es: null,
    hasUserMessage: false,
    lang: (() => {
      try {
        const qp = new URLSearchParams(window.location.search || '').get('lang');
        if (qp === 'en' || qp === 'id') return qp;
        const saved = lsGet('geanz_lang', '');
        if (saved === 'en' || saved === 'id') return saved;
        return (navigator.language || 'id').toLowerCase().startsWith('id') ? 'id' : 'en';
      } catch (_) {
        return 'id';
      }
    })(),
  };

  function tr(idText, enText) {
    return state.lang === 'en' ? enText : idText;
  }

  function applyLanguage(lang) {
    state.lang = lang === 'en' ? 'en' : 'id';
    lsSet('geanz_lang', state.lang);
    document.documentElement.lang = state.lang;
    if (els.langToggle) els.langToggle.textContent = state.lang.toUpperCase();

    const pairs = [
      ['.mode-btn[data-mode="jarvis"]', 'Cepat', 'Fast'],
      ['.tele-cell:nth-child(3) .tele-k', 'Daya', 'Power'],
      ['#vision-label', 'Layar Desktop', 'Desktop Screen'],
      ['#btn-shot', 'Tangkap', 'Capture'],
      ['#btn-analyze-screen', 'Analisa', 'Analyze'],
      ['.ctrl-row > span', 'Mikrofon Aktif', 'Active Mic'],
      ['.toggle-pair label:nth-child(2) span', 'Efek Suara', 'SFX'],
      ['.toggle-pair label:nth-child(3) span', 'Suara Balasan', 'Voice Reply'],
      ['#btn-clear-chat', 'Bersihkan', 'Clear'],
      ['#btn-open-drawer', 'Memori, Skill & Setelan', 'Memory, Skills & Settings'],
      ['#hero-greeting', 'Siap kerja bareng hari ini, Haseda?', 'Ready to build today?'],
      ['.hero-desc', 'Ngobrol santai tetap ringan tanpa bertele-tele; saat butuh debug kode, strategi, riset web, atau kendali layar, Auto-Skill langsung aktif otomatis.', 'Chat stays fast and direct; when you need code debugging, strategy, live web research, or desktop control, Auto-Skills activate automatically.'],
      ['.skill-card:nth-child(1) strong', 'Obrolan Santai', 'Quick Chat'],
      ['.skill-card:nth-child(1) small', 'Cek kabar & pantau laptop', 'Health check & laptop pulse'],
      ['.skill-card:nth-child(2) strong', 'Otak Strategi', 'Strategy Brain'],
      ['.skill-card:nth-child(2) small', 'First-principles & rekomendasi', 'First-principles & planning'],
      ['.skill-card:nth-child(3) strong', 'Debug & Kode', 'Debug & Code'],
      ['.skill-card:nth-child(3) small', 'Akar masalah, Python & Unity', 'Root cause, Rust & Python'],
      ['.skill-card:nth-child(4) strong', 'Brainstorm Ide', 'Brainstorm Ideas'],
      ['.skill-card:nth-child(4) small', 'Tradeoff konsep & inovasi', 'Architecture tradeoffs'],
      ['.skill-card:nth-child(5) strong', 'Riset Web Live', 'Live Web Search'],
      ['.skill-card:nth-child(5) small', 'Ringkasan berita & fakta baru', 'Fresh news & tech facts'],
      ['.skill-card:nth-child(6) strong', 'UFO³ Visual', 'UFO³ Visual'],
      ['.skill-card:nth-child(6) small', 'Kendali layar Windows otomatis', 'Autonomous desktop GUI'],
      ['.quick-chips .q-chip:nth-child(1)', 'Status Laptop', 'PC Status'],
      ['.quick-chips .q-chip:nth-child(2)', 'Analisa Layar', 'Analyze Screen'],
      ['.quick-chips .q-chip:nth-child(3)', 'Putar Musik', 'Play Music'],
      ['.quick-chips .q-chip:nth-child(4)', 'Bersihkan RAM', 'Free RAM'],
      ['.quick-chips .q-chip:nth-child(5)', 'Rapikan Downloads', 'Sort Downloads'],
      ['#mic-label', 'Bicara', 'Speak'],
      ['.upload-btn span', 'Foto', 'Image'],
      ['.send-btn', 'Kirim', 'Send'],
      ['.drawer-head h2', 'Panel Kontrol GEANZ', 'GEANZ Control Panel'],
      ['#btn-close-drawer', 'Tutup', 'Close'],
      ['.dtab[data-tab="tab-mem"]', 'Memori & Makro', 'Memory & Macros'],
      ['.dtab[data-tab="tab-learn"]', 'Skill & Belajar', 'Skills & Learning'],
      ['.dtab[data-tab="tab-docs"]', 'Dokumen & WA', 'Docs & Bridge'],
      ['.dtab[data-tab="tab-cfg"]', 'API Keys & Sistem', 'API Keys & System'],
    ];
    pairs.forEach(([sel, idTxt, enTxt]) => {
      const node = qs(sel);
      if (node) node.textContent = tr(idTxt, enTxt);
    });
    if (els.input) {
      els.input.placeholder = tr('Ketik perintah, tanya kode, atau ngobrol santai... (tekan /)', 'Type a command, ask about code, or chat... (press /)');
    }
    if (!state.listening) {
      setPhase(state.phase, state.phase === 'idle' ? tr('Klik core atau tekan Ctrl+Alt+Space', 'Click orb or press Ctrl+Alt+Space') : '');
    }
  }

  const els = {
    edge: qs('#ambient-edge'),
    canvas: qs('#reactor-canvas'),
    reactorCard: qs('#reactor-card'),
    phaseBadge: qs('#phase-badge'),
    caption: qs('#reactor-caption'),
    subtitle: qs('#engine-subtitle'),
    sseDot: qs('#sse-dot'),
    cpu: qs('#stat-cpu'),
    ram: qs('#stat-ram'),
    bat: qs('#stat-bat'),
    net: qs('#stat-net'),
    barCpu: qs('#bar-cpu'),
    barRam: qs('#bar-ram'),
    barBat: qs('#bar-bat'),
    barNet: qs('#bar-net'),
    shotImg: qs('#screen-preview'),
    visionEmpty: qs('#vision-empty'),
    visionLabel: qs('#vision-label'),
    visionFrame: qs('#vision-frame'),
    activeWin: qs('#active-win-bar'),
    micSelect: qs('#mic-select'),
    chkWake: qs('#chk-wake'),
    chkSfx: qs('#chk-sfx'),
    chkVoice: qs('#chk-voice'),
    ufoPill: qs('#ufo-pill'),
    waPill: qs('#wa-pill'),
    skillPill: qs('#skill-pill'),
    stopUfo: qs('#btn-stop-ufo'),
    langToggle: qs('#btn-lang-toggle'),
    clearChat: qs('#btn-clear-chat'),
    themeBtn: qs('#btn-theme-toggle'),
    themeStudioBtn: qs('#btn-theme-studio'),
    themePopover: qs('#theme-popover'),
    pcThemeBadge: qs('#pc-theme-badge'),
    pcThemePresets: qs('#pc-theme-presets'),
    pcSwatchRow: qs('#pc-swatch-row'),
    pcAccent1: qs('#pc-accent-1'),
    pcAccent2: qs('#pc-accent-2'),
    pcResetTheme: qs('#pc-reset-theme'),
    pcWarmth: qs('#pc-warmth'),
    pcWarmthVal: qs('#pc-warmth-val'),
    icoSun: qs('#ico-sun'),
    icoMoon: qs('#ico-moon'),
    welcomeHero: qs('#welcome-hero'),
    heroGreeting: qs('#hero-greeting'),
    tracker: qs('#ufo-tracker'),
    trackTitle: qs('#ufo-track-title'),
    trackTime: qs('#ufo-track-time'),
    trackStep: qs('#ufo-track-step'),
    trackList: qs('#ufo-steps-list'),
    feed: qs('#chat-feed'),
    thinkingBar: qs('#thinking-bar'),
    thinkingLabel: qs('#thinking-label'),
    interimBar: qs('#interim-bar'),
    interimTxt: qs('#interim-text'),
    form: qs('#cmd-form'),
    input: qs('#cmd-input'),
    micBtn: qs('#btn-mic'),
    micLbl: qs('#mic-label'),
    visionFile: qs('#vision-file'),
    audio: qs('#tts-audio'),
    lightbox: qs('#vision-lightbox'),
    lightboxImg: qs('#lightbox-img'),
    drawerBackdrop: qs('#drawer-backdrop'),
    drawerPanel: qs('#drawer-panel'),
  };

  // --- Multi-Theme Luxury Studio & Dynamic Eye Comfort ---
  const PHASE_RGB = {
    idle: [56, 189, 248],
    listening: [52, 211, 153],
    transcribing: [129, 140, 248],
    thinking: [167, 139, 250],
    executing: [16, 185, 129],
    ufo_running: [245, 158, 11],
    speaking: [16, 185, 129],
    error: [248, 113, 113],
  };

  const PC_THEME_PRESETS = {
    obsidian: { name: 'Obsidian Pro',   isLight: false, a1: '#38BDF8', a2: '#60A5FA' },
    sapphire: { name: 'Titanium Gold',  isLight: false, a1: '#D4A853', a2: '#8AA4FF' },
    emerald:  { name: 'Emerald Noir',   isLight: false, a1: '#2DD4BF', a2: '#D4A853' },
    champagne:{ name: 'Silk Ivory',     isLight: true,  a1: '#2563EB', a2: '#0F766E' },
    classic:  { name: 'Mode 1 Klasik',  isLight: true,  a1: '#FF6E93', a2: '#65C2FF' },
  };

  function normalizePcTheme(raw) {
    if (raw === 'dark' || raw === 'rose') return 'obsidian';
    if (raw === 'light' || raw === 'ivory') return 'champagne';
    if (raw === 'gold') return 'sapphire';
    return PC_THEME_PRESETS[raw] ? raw : 'obsidian';
  }

  function sanitizeHexColor(raw) {
    const s = String(raw || '').trim();
    return /^#[0-9a-fA-F]{6}$/.test(s) ? s.toUpperCase() : '';
  }

  function hexToRgbTuple(hex) {
    const clean = sanitizeHexColor(hex) || '#38BDF8';
    return [
      parseInt(clean.slice(1, 3), 16),
      parseInt(clean.slice(3, 5), 16),
      parseInt(clean.slice(5, 7), 16),
    ];
  }

  function contrastFgForHex(hex) {
    const [r, g, b] = hexToRgbTuple(hex);
    return (0.299 * r + 0.587 * g + 0.114 * b) > 158 ? '#0B1220' : '#FAFBFD';
  }

  function shadeHexDarker(hex, weight) {
    const [r, g, b] = hexToRgbTuple(hex);
    const w = Math.max(0, Math.min(1, Number(weight) || 0.24));
    const nr = Math.round(r * (1 - w));
    const ng = Math.round(g * (1 - w));
    const nb = Math.round(b * (1 - w));
    return `#${nr.toString(16).padStart(2, '0')}${ng.toString(16).padStart(2, '0')}${nb.toString(16).padStart(2, '0')}`.toUpperCase();
  }

  function applyTheme(theme, customA1, customA2, warmthVal) {
    const t = normalizePcTheme(theme);
    const preset = PC_THEME_PRESETS[t];
    const hasCustom1 = customA1 !== undefined ? sanitizeHexColor(customA1) : sanitizeHexColor(lsGet('geanz_accent1', ''));
    const hasCustom2 = customA2 !== undefined ? sanitizeHexColor(customA2) : sanitizeHexColor(lsGet('geanz_accent2', ''));
    const savedWarmth = warmthVal !== undefined ? warmthVal : lsGet('geanz_warmth', '0');
    const warmth = Math.max(0, Math.min(60, Number.isFinite(Number(savedWarmth)) ? Number(savedWarmth) : 0));

    const eff1 = hasCustom1 || preset.a1;
    const eff2 = hasCustom2 || preset.a2;
    const eff1Deep = shadeHexDarker(eff1, 0.24);
    const rgb1 = hexToRgbTuple(eff1);
    const rgb2 = hexToRgbTuple(eff2);

    const root = document.documentElement;
    root.setAttribute('data-theme', t);
    root.style.setProperty('--accent-core', eff1);
    root.style.setProperty('--accent-deep', eff2);
    root.style.setProperty('--accent-btn-bg', `linear-gradient(180deg, ${eff1} 0%, ${eff1Deep} 100%)`);
    root.style.setProperty('--accent-rgb', `${rgb1[0]}, ${rgb1[1]}, ${rgb1[2]}`);
    root.style.setProperty('--accent-deep-rgb', `${rgb2[0]}, ${rgb2[1]}, ${rgb2[2]}`);
    root.style.setProperty('--accent-on', contrastFgForHex(eff1));
    root.style.setProperty('--accent-soft', `rgba(${rgb1[0]}, ${rgb1[1]}, ${rgb1[2]}, 0.14)`);
    root.style.setProperty('--border-highlight', `rgba(${rgb1[0]}, ${rgb1[1]}, ${rgb1[2]}, 0.40)`);
    root.style.setProperty('--eye-warmth-opacity', ((warmth / 100) * 0.45).toFixed(3));
    PHASE_RGB.idle = rgb1;

    lsSet('geanz_theme', t);
    lsSet('geanz_accent1', hasCustom1);
    lsSet('geanz_accent2', hasCustom2);
    lsSet('geanz_warmth', String(warmth));
    if (!preset.isLight) lsSet('geanz_last_dark', t);

    if (els.icoSun && els.icoMoon) {
      els.icoSun.classList.toggle('hidden', preset.isLight);
      els.icoMoon.classList.toggle('hidden', !preset.isLight);
    }
    if (els.pcThemeBadge) els.pcThemeBadge.textContent = preset.name;
    document.querySelectorAll('.pc-preset-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.themeId === t);
    });
    document.querySelectorAll('.pc-swatch').forEach((sw) => {
      sw.classList.toggle('active', sanitizeHexColor(sw.dataset.a1) === eff1 && sanitizeHexColor(sw.dataset.a2) === eff2);
    });
    if (els.pcAccent1) els.pcAccent1.value = eff1;
    if (els.pcAccent2) els.pcAccent2.value = eff2;
    if (els.pcWarmth) els.pcWarmth.value = String(warmth);
    if (els.pcWarmthVal) els.pcWarmthVal.textContent = `${warmth}%`;
  }
  applyTheme(lsGet('geanz_theme', 'obsidian') || 'obsidian');

  function updateTimeGreeting() {
    if (!els.heroGreeting) return;
    const h = new Date().getHours();
    let windowTxt = 'Malam';
    if (h >= 0 && h < 5) windowTxt = 'Dini Hari';
    else if (h < 11) windowTxt = 'Pagi';
    else if (h < 15) windowTxt = 'Siang';
    else if (h < 19) windowTxt = 'Sore';
    els.heroGreeting.textContent = `Selamat ${windowTxt}, Haseda — GEANZ siap gas.`;
  }
  updateTimeGreeting();

  // --- Synthesized Web Audio UI Sound Effects ---
  function ensureAudioCtx() {
    if (!state.audioCtx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC) state.audioCtx = new AC();
    }
    if (state.audioCtx && state.audioCtx.state === 'suspended') {
      state.audioCtx.resume().catch(() => {});
    }
    return state.audioCtx;
  }

  function playTone(kind) {
    if (!state.sfxEnabled) return;
    const ctx = ensureAudioCtx();
    if (!ctx) return;
    const presets = {
      on: [587.33, 880],
      ok: [523.25, 659.25, 783.99],
      ufo: [440, 554.37, 659.25],
      err: [311.13, 233.08],
    };
    const notes = presets[kind] || presets.ok;
    const now = ctx.currentTime;
    notes.forEach((freq, idx) => {
      const osc = ctx.createOscillator();
      const gain = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(freq, now + idx * 0.065);
      gain.gain.setValueAtTime(0.001, now + idx * 0.065);
      gain.gain.exponentialRampToValueAtTime(0.08, now + idx * 0.065 + 0.015);
      gain.gain.exponentialRampToValueAtTime(0.001, now + idx * 0.065 + 0.18);
      osc.connect(gain);
      gain.connect(ctx.destination);
      osc.start(now + idx * 0.065);
      osc.stop(now + idx * 0.065 + 0.2);
    });
  }

  // --- 60fps Holographic Gyroscope & Spectrum Reactor ---
  let animTick = 0;
  const particles = Array.from({ length: 32 }, (_, i) => ({
    a: (i / 32) * Math.PI * 2,
    r: 68 + (i % 4) * 9,
    spd: (i % 2 === 0 ? 1 : -1) * (0.0045 + (i % 5) * 0.0014),
    sz: 1.3 + (i % 3) * 0.65,
  }));

  const reduceMotionQuery = window.matchMedia ? window.matchMedia('(prefers-reduced-motion: reduce)') : null;
  function drawReactor() {
    const c = els.canvas;
    if (!c) return;
    const ctx = c.getContext('2d');
    if (!ctx) return;
    const w = c.width;
    const h = c.height;
    const cx = w / 2;
    const cy = h / 2;
    ctx.clearRect(0, 0, w, h);

    let level = 0;
    if (state.analyser && state.listening) {
      state.analyser.getByteFrequencyData(state.freqBins);
      let sum = 0;
      for (let i = 0; i < 24; i++) sum += state.freqBins[i];
      level = Math.min(1, sum / (24 * 128));
    } else if (state.phase === 'speaking') {
      level = 0.28 + 0.22 * Math.abs(Math.sin(animTick * 4.5));
    } else if (state.phase !== 'idle') {
      level = 0.18 + 0.12 * Math.sin(animTick * 3.2);
    }
    state.micLevel = state.micLevel * 0.68 + level * 0.32;
    animTick += state.phase === 'idle' ? 0.022 : 0.055;

    const [r, g, b] = PHASE_RGB[state.phase] || PHASE_RGB.idle;
    const col = (alpha) => `rgba(${r}, ${g}, ${b}, ${alpha})`;

    // Radial halo
    const rad = ctx.createRadialGradient(cx, cy, 6, cx, cy, 108 + state.micLevel * 20);
    rad.addColorStop(0, col(0.32 + state.micLevel * 0.24));
    rad.addColorStop(0.55, col(0.08));
    rad.addColorStop(1, col(0));
    ctx.fillStyle = rad;
    ctx.beginPath();
    ctx.arc(cx, cy, 114, 0, Math.PI * 2);
    ctx.fill();

    // 48-tick radial equalizer ring
    const tickCount = 48;
    const innerEq = 66 + state.micLevel * 8;
    ctx.lineCap = 'round';
    for (let i = 0; i < tickCount; i++) {
      const ang = (i / tickCount) * Math.PI * 2 + animTick * 0.12;
      const binVal = state.analyser && state.listening
        ? (state.freqBins[i % 24] / 255)
        : (0.18 + 0.18 * Math.sin(animTick * 3 + i * 0.6)) * (state.phase === 'idle' ? 0.45 : 1.0);
      const len = 3 + binVal * (8 + state.micLevel * 18);
      ctx.strokeStyle = col(0.24 + binVal * 0.52);
      ctx.lineWidth = 1.8;
      ctx.beginPath();
      ctx.moveTo(cx + Math.cos(ang) * innerEq, cy + Math.sin(ang) * innerEq);
      ctx.lineTo(cx + Math.cos(ang) * (innerEq + len), cy + Math.sin(ang) * (innerEq + len));
      ctx.stroke();
    }

    // Harmonic outer waveform
    const baseR = 49 + state.micLevel * 10;
    ctx.beginPath();
    const steps = 64;
    for (let i = 0; i <= steps; i++) {
      const ang = (i / steps) * Math.PI * 2;
      const freqMod = state.analyser && state.listening ? (state.freqBins[i % 24] / 255) * 12 : 0;
      const wave = Math.sin(ang * 5 + animTick * 3.4) * (2.2 + state.micLevel * 8.5) + freqMod;
      const rr = baseR + wave;
      const x = cx + Math.cos(ang) * rr;
      const y = cy + Math.sin(ang) * rr;
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    }
    ctx.closePath();
    ctx.strokeStyle = col(0.92);
    ctx.lineWidth = 2.1;
    ctx.stroke();

    // Dual counter-rotating gyroscope arcs
    ctx.beginPath();
    ctx.arc(cx, cy, 34 + state.micLevel * 5, animTick, animTick + Math.PI * 1.35);
    ctx.strokeStyle = col(0.65);
    ctx.lineWidth = 1.8;
    ctx.stroke();

    ctx.beginPath();
    ctx.arc(cx, cy, 24 + state.micLevel * 4, -animTick * 1.4, -animTick * 1.4 + Math.PI * 1.1);
    ctx.strokeStyle = col(0.45);
    ctx.lineWidth = 1.4;
    ctx.stroke();

    // Orbiting particles
    for (const p of particles) {
      p.a += p.spd * (1 + state.micLevel * 2.0);
      const pr = p.r + state.micLevel * 14 + Math.sin(animTick * 2 + p.a) * 2.5;
      const px = cx + Math.cos(p.a) * pr;
      const py = cy + Math.sin(p.a) * pr;
      ctx.fillStyle = col(0.62);
      ctx.beginPath();
      ctx.arc(px, py, p.sz, 0, Math.PI * 2);
      ctx.fill();
    }

    // Core pulse nucleus
    ctx.beginPath();
    ctx.arc(cx, cy, 9 + state.micLevel * 7, 0, Math.PI * 2);
    ctx.fillStyle = col(0.95);
    ctx.fill();

    if (!reduceMotionQuery || !reduceMotionQuery.matches) {
      requestAnimationFrame(drawReactor);
    }
  }
  requestAnimationFrame(drawReactor);

  function setPhase(phase, caption) {
    state.phase = phase || 'idle';
    const labels = state.lang === 'en' ? {
      idle: 'Ready',
      listening: 'Listening',
      transcribing: 'Transcribing',
      thinking: 'Thinking',
      executing: 'Executing',
      ufo_running: 'UFO³ Active',
      speaking: 'Speaking',
      error: 'Issue',
    } : {
      idle: 'Siap',
      listening: 'Mendengarkan',
      transcribing: 'Transkripsi',
      thinking: 'Memproses',
      executing: 'Eksekusi',
      ufo_running: 'UFO³ Aktif',
      speaking: 'Berbicara',
      error: 'Kendala',
    };
    els.phaseBadge.dataset.phase = state.phase;
    els.phaseBadge.textContent = labels[state.phase] || state.phase;
    if (caption) els.caption.textContent = caption;

    if (els.thinkingBar && els.thinkingLabel) {
      const busy = ['transcribing', 'thinking', 'executing'].includes(state.phase);
      els.thinkingBar.classList.toggle('hidden', !busy);
      if (busy && caption) els.thinkingLabel.textContent = caption;
    }

    els.edge.className = 'ambient-edge ' + (state.phase === 'idle' ? '' : state.phase);
    els.stopUfo.classList.toggle('hidden', state.phase !== 'ufo_running');
  }

  async function fetchJson(url, opts = {}, retryOnPin = true) {
    const headers = new Headers(opts.headers || {});
    const savedPin = ssGet('geanz_pin', '').trim();
    if (savedPin && !headers.has('X-Geanz-Pin')) {
      headers.set('X-Geanz-Pin', savedPin);
    }
    const r = await fetch(url, { ...opts, headers });
    let data = {};
    try { data = await r.json(); } catch (_) {}
    if (r.status === 403 && retryOnPin && /pin/i.test(String(data.detail || data.error || ''))) {
      const entered = window.prompt('Masukkan PIN keamanan GEANZ:');
      if (entered && entered.trim()) {
        ssSet('geanz_pin', entered.trim());
        headers.set('X-Geanz-Pin', entered.trim());
        if (state.es) connectEvents();
        return fetchJson(url, { ...opts, headers }, false);
      }
    }
    if (!r.ok) {
      throw new Error(data.detail || data.error || `HTTP ${r.status}`);
    }
    return data;
  }

  function copyTextSafe(text, btn, origLabel) {
    const okUi = () => {
      if (!btn) return;
      btn.textContent = 'Tersalin';
      setTimeout(() => { btn.textContent = origLabel; }, 1400);
    };
    if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text).then(okUi).catch(() => fallbackCopy());
      return;
    }
    fallbackCopy();
    function fallbackCopy() {
      try {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.setAttribute('readonly', '');
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        document.body.removeChild(ta);
        okUi();
      } catch (_) {}
    }
  }

  // --- XSS-Safe Rich Markdown & Syntax Code Card Renderer ---
  function appendInlineRich(parent, line) {
    const re = /(\*\*[^*]+\*\*|`[^`]+`|\[[^\]]+\]\(https?:\/\/[^)\s]+\)|https?:\/\/[^\s]+)/g;
    let last = 0;
    let m;
    while ((m = re.exec(line)) !== null) {
      if (m.index > last) parent.appendChild(document.createTextNode(line.slice(last, m.index)));
      const tok = m[0];
      if (tok.startsWith('**') && tok.endsWith('**') && tok.length > 4) {
        const strong = document.createElement('strong');
        strong.textContent = tok.slice(2, -2);
        parent.appendChild(strong);
      } else if (tok.startsWith('`') && tok.endsWith('`') && tok.length > 2) {
        const code = document.createElement('code');
        code.className = 'md-inline-code';
        code.textContent = tok.slice(1, -1);
        parent.appendChild(code);
      } else if (tok.startsWith('[')) {
        const mdLink = /^\[([^\]]+)\]\((https?:\/\/[^)\s]+)\)$/.exec(tok);
        if (mdLink) {
          const a = document.createElement('a');
          a.href = mdLink[2];
          a.target = '_blank';
          a.rel = 'noopener noreferrer';
          a.textContent = mdLink[1];
          parent.appendChild(a);
        } else {
          parent.appendChild(document.createTextNode(tok));
        }
      } else if (/^https?:\/\//.test(tok)) {
        const cleanUrl = tok.replace(/[.,!?;:]+$/, '');
        const trail = tok.slice(cleanUrl.length);
        const a = document.createElement('a');
        a.href = cleanUrl;
        a.target = '_blank';
        a.rel = 'noopener noreferrer';
        a.textContent = cleanUrl;
        parent.appendChild(a);
        if (trail) parent.appendChild(document.createTextNode(trail));
      } else {
        parent.appendChild(document.createTextNode(tok));
      }
      last = re.lastIndex;
    }
    if (last < line.length) parent.appendChild(document.createTextNode(line.slice(last)));
  }

  function renderRichMarkdown(container, rawText) {
    const lines = String(rawText || '').replace(/\r\n/g, '\n').split('\n');
    let listEl = null;
    let listTag = '';
    const flushList = () => {
      if (listEl) {
        container.appendChild(listEl);
        listEl = null;
        listTag = '';
      }
    };

    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      if (line.trim().startsWith('```')) {
        flushList();
        const afterFence = line.trim().slice(3);
        const inlineClose = afterFence.indexOf('```');
        let lang = 'kode';
        let codeTxt = '';
        if (inlineClose !== -1) {
          const inner = afterFence.slice(0, inlineClose).trim();
          const sp = inner.indexOf(' ');
          if (sp > 0) {
            lang = inner.slice(0, sp).trim() || 'kode';
            codeTxt = inner.slice(sp + 1);
          } else {
            codeTxt = inner;
          }
        } else {
          lang = afterFence.trim() || 'kode';
          const codeLines = [];
          i++;
          while (i < lines.length && !lines[i].trim().startsWith('```')) {
            codeLines.push(lines[i]);
            i++;
          }
          codeTxt = codeLines.join('\n');
        }
        const card = document.createElement('div');
        card.className = 'code-card';
        const head = document.createElement('div');
        head.className = 'code-card-head';
        const lbl = document.createElement('span');
        lbl.textContent = lang;
        const copyBtn = document.createElement('button');
        copyBtn.type = 'button';
        copyBtn.className = 'code-copy-btn';
        copyBtn.textContent = 'Salin kode';
        copyBtn.addEventListener('click', () => copyTextSafe(codeTxt, copyBtn, 'Salin kode'));
        head.append(lbl, copyBtn);
        const pre = document.createElement('pre');
        const code = document.createElement('code');
        code.textContent = codeTxt;
        pre.appendChild(code);
        card.append(head, pre);
        container.appendChild(card);
        continue;
      }

      const trimmed = line.trim();
      if (!trimmed) {
        flushList();
        continue;
      }

      const hMatch = /^(#{1,3})\s+(.+)$/.exec(trimmed);
      if (hMatch) {
        flushList();
        const h = document.createElement(hMatch[1].length <= 2 ? 'h3' : 'h4');
        appendInlineRich(h, hMatch[2]);
        container.appendChild(h);
        continue;
      }

      const ulMatch = /^[-*•]\s+(.+)$/.exec(trimmed);
      if (ulMatch) {
        if (listTag !== 'ul') {
          flushList();
          listEl = document.createElement('ul');
          listTag = 'ul';
        }
        const li = document.createElement('li');
        appendInlineRich(li, ulMatch[1]);
        listEl.appendChild(li);
        continue;
      }

      const olMatch = /^\d+[.)]\s+(.+)$/.exec(trimmed);
      if (olMatch) {
        if (listTag !== 'ol') {
          flushList();
          listEl = document.createElement('ol');
          listTag = 'ol';
        }
        const li = document.createElement('li');
        appendInlineRich(li, olMatch[1]);
        listEl.appendChild(li);
        continue;
      }

      flushList();
      const p = document.createElement('p');
      appendInlineRich(p, line);
      container.appendChild(p);
    }
    flushList();
  }

  function _attachReplayBtn(div, voiceFile) {
    if (!div || div.querySelector('.replay-btn')) return;
    const actionsRow = div.querySelector('.msg-actions') || (() => {
      const r = document.createElement('div');
      r.className = 'msg-actions';
      div.appendChild(r);
      return r;
    })();
    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'replay-btn';
    btn.textContent = 'Putar Suara';
    btn.addEventListener('click', () => playReplyAudio(voiceFile || ''));
    actionsRow.prepend(btn);
  }

  function hideWelcomeHero() {
    if (!state.hasUserMessage) {
      state.hasUserMessage = true;
      if (els.welcomeHero) els.welcomeHero.classList.add('hidden');
    }
  }

  function appendMsg(role, text, meta = {}) {
    if (role === 'user' || role === 'assistant') hideWelcomeHero();
    const div = document.createElement('div');
    div.className = `msg ${role}`;
    const timeStr = new Date().toLocaleTimeString('id-ID', { hour: '2-digit', minute: '2-digit' });
    const who = role === 'user' ? tr('Anda', 'You') : role === 'assistant' ? (meta.source || 'GEANZ') : tr('Sistem', 'System');

    const head = document.createElement('div');
    head.className = 'msg-head';
    const badges = document.createElement('div');
    badges.className = 'msg-badges';

    const whoEl = document.createElement('span');
    whoEl.className = 'who-badge';
    whoEl.textContent = who;
    badges.appendChild(whoEl);

    if (role === 'assistant' && meta.skill_label && meta.skill_active) {
      const sk = document.createElement('span');
      sk.className = 'skill-badge';
      sk.textContent = `Skill: ${meta.skill_label}`;
      badges.appendChild(sk);
    }

    const timeEl = document.createElement('span');
    timeEl.className = 'time-badge';
    timeEl.textContent = timeStr;
    head.append(badges, timeEl);
    div.appendChild(head);

    const body = document.createElement('div');
    body.className = 'msg-body';
    if (role === 'assistant') {
      renderRichMarkdown(body, text);
    } else {
      body.textContent = text;
    }
    div.appendChild(body);

    if (Array.isArray(meta.plan) && meta.plan.length) {
      const tags = document.createElement('div');
      tags.className = 'plan-tags';
      meta.plan.forEach((s) => {
        const span = document.createElement('span');
        span.className = 'plan-tag';
        span.textContent = `${s.tool}${s.arg ? ': ' + s.arg.slice(0, 32) : ''}`;
        tags.appendChild(span);
      });
      div.appendChild(tags);
    }

    if (role === 'assistant') {
      const actionsRow = document.createElement('div');
      actionsRow.className = 'msg-actions';
      const copyBtn = document.createElement('button');
      copyBtn.type = 'button';
      copyBtn.className = 'msg-action-btn';
      const copyLbl = tr('Salin', 'Copy');
      copyBtn.textContent = copyLbl;
      copyBtn.addEventListener('click', () => copyTextSafe(text || '', copyBtn, copyLbl));
      actionsRow.appendChild(copyBtn);
      div.appendChild(actionsRow);
      if (meta.has_voice) {
        _attachReplayBtn(div, meta.voice_file || '');
      }
    }

    els.feed.appendChild(div);
    while (els.feed.children.length > 150) {
      els.feed.removeChild(els.feed.firstChild);
    }
    if (role === 'assistant') state.lastAssistantDiv = div;
    els.feed.scrollTop = els.feed.scrollHeight;
  }

  function playReplyAudio(voiceFile = '') {
    if (!state.voiceEnabled) {
      if (!state.listening) setPhase('idle', tr('Klik core atau tekan Ctrl+Alt+Space', 'Click orb or press Ctrl+Alt+Space'));
      return;
    }
    setPhase('speaking', 'Berbicara...');
    const vf = typeof voiceFile === 'string' ? voiceFile : '';
    const q = vf ? `file=${encodeURIComponent(vf)}&` : '';
    els.audio.src = withPinUrl(`/api/media/voice?${q}ts=${Date.now()}`);
    els.audio.play().catch(() => setPhase('idle', 'Klik core atau tekan Ctrl+Alt+Space'));
  }

  function _resumeWakeAfterSpeech() {
    if (!state.listening) setPhase('idle', 'Klik core atau tekan Ctrl+Alt+Space');
    if (state.wakeActive && !state.listening) {
      setTimeout(() => {
        if (state.wakeActive && !state.listening && els.audio.paused) toggleMic();
      }, 450);
    }
  }

  els.audio.addEventListener('ended', _resumeWakeAfterSpeech);
  els.audio.addEventListener('error', _resumeWakeAfterSpeech);

  // --- Physical Mic Enumeration ---
  function scoreMicLabel(label) {
    const low = (label || '').toLowerCase();
    let s = 0;
    if (/array|realtek|intel|usb|headset|blue|hyperx/.test(low)) s += 60;
    if (/ivcam|voice changer|virtual|stereo mix|vb-audio|cable/.test(low)) s -= 90;
    return s;
  }

  async function refreshMics() {
    if (!navigator.mediaDevices?.enumerateDevices) return;
    try {
      const devices = await navigator.mediaDevices.enumerateDevices();
      const inputs = devices.filter((d) => d.kind === 'audioinput');
      els.micSelect.innerHTML = '';
      if (!inputs.length) {
        els.micSelect.innerHTML = '<option value="">Mic default browser</option>';
        return;
      }
      inputs.sort((a, b) => scoreMicLabel(b.label) - scoreMicLabel(a.label));
      for (const d of inputs) {
        const opt = document.createElement('option');
        opt.value = d.deviceId;
        opt.textContent = d.label || `Mikrofon (${d.deviceId.slice(0, 8)})`;
        els.micSelect.appendChild(opt);
      }
      if (state.selectedDeviceId && inputs.some((d) => d.deviceId === state.selectedDeviceId)) {
        els.micSelect.value = state.selectedDeviceId;
      } else {
        state.selectedDeviceId = inputs[0].deviceId;
        els.micSelect.value = state.selectedDeviceId;
      }
    } catch (_) {}
  }

  els.micSelect.addEventListener('change', () => {
    state.selectedDeviceId = els.micSelect.value;
    lsSet('geanz_mic_id', state.selectedDeviceId);
  });

  async function attachMicAnalyser() {
    if (!navigator.mediaDevices?.getUserMedia) return null;
    releaseMicStream();
    try {
      const constraints = {
        audio: state.selectedDeviceId ? { deviceId: { exact: state.selectedDeviceId } } : true,
      };
      const stream = await navigator.mediaDevices.getUserMedia(constraints);
      state.mediaStream = stream;
      const ctx = ensureAudioCtx();
      if (ctx) {
        const src = ctx.createMediaStreamSource(stream);
        const an = ctx.createAnalyser();
        an.fftSize = 128;
        src.connect(an);
        state.mediaSrc = src;
        state.analyser = an;
      }
      await refreshMics();
      return stream;
    } catch (_) {
      return null;
    }
  }

  function releaseMicStream() {
    if (state.mediaSrc) {
      try { state.mediaSrc.disconnect(); } catch (_) {}
      state.mediaSrc = null;
    }
    state.analyser = null;
    if (state.mediaStream) {
      state.mediaStream.getTracks().forEach((t) => t.stop());
      state.mediaStream = null;
    }
  }

  async function sendAudioBlob(blob) {
    setPhase('transcribing', 'Gemini + Whisper menyimak suara...');
    const fd = new FormData();
    const btype = (blob.type || '').toLowerCase();
    const extName = btype.includes('ogg') ? 'voice.ogg' : (btype.includes('mp4') ? 'voice.mp4' : 'voice.webm');
    fd.append('file', blob, extName);
    fd.append('mode', state.mode);
    fd.append('with_voice', state.voiceEnabled ? 'true' : 'false');
    fd.append('defer_voice', 'true');
    try {
      const data = await fetchJson('/api/voice/audio', { method: 'POST', body: fd });
      if (!data.ok) {
        playTone('err');
        appendMsg('system', data.error || 'Suara tidak terdengar jelas.');
        setPhase('idle', 'Siap menerima perintah');
        return;
      }
      appendMsg('user', data.transcript || '(Perintah suara)', { source: 'Suara' });
      handleCommandResult(data);
    } catch (e) {
      playTone('err');
      appendMsg('system', 'Gagal mengirim audio: ' + e.message);
      setPhase('idle', 'Siap menerima perintah');
    }
  }

  function startGeminiAudioFallback(stream) {
    if (!window.MediaRecorder || !stream) return false;
    const chunks = [];
    const mr = new MediaRecorder(stream);
    state.mediaRecorder = mr;
    let vadTimer = null;
    const startedAt = performance.now();
    let lastVoiceAt = startedAt;
    let heardSpeech = false;
    const hadAnalyser = Boolean(state.analyser);

    if (state.analyser) {
      const bins = new Uint8Array(32);
      vadTimer = setInterval(() => {
        if (mr.state !== 'recording') { clearInterval(vadTimer); return; }
        state.analyser.getByteFrequencyData(bins);
        let avg = 0;
        for (let i = 0; i < 16; i++) avg += bins[i];
        avg /= 16;
        const now = performance.now();
        if (avg > 18) { heardSpeech = true; lastVoiceAt = now; }
        if (now - startedAt > 15000) mr.stop();
        else if (heardSpeech && now - lastVoiceAt > 1100 && now - startedAt > 1000) mr.stop();
      }, 90);
    }

    mr.ondataavailable = (ev) => {
      if (ev.data && ev.data.size > 0) chunks.push(ev.data);
    };
    mr.onerror = () => {
      if (vadTimer) clearInterval(vadTimer);
      if (state.mediaRecorder === mr) state.mediaRecorder = null;
      state.listening = false;
      releaseMicStream();
      setPhase('idle', 'Siap menerima perintah');
    };
    mr.onstop = () => {
      if (vadTimer) clearInterval(vadTimer);
      if (state.mediaRecorder === mr) state.mediaRecorder = null;
      state.listening = false;
      els.micBtn.classList.remove('active');
      els.micLbl.textContent = 'Bicara';
      els.interimBar.classList.add('hidden');
      releaseMicStream();
      const shouldSend = chunks.length > 0 && (heardSpeech || !hadAnalyser || state.manualStopRequested);
      state.manualStopRequested = false;
      if (shouldSend) {
        const blob = new Blob(chunks, { type: mr.mimeType || 'audio/webm' });
        sendAudioBlob(blob).finally(() => {
          if (state.wakeActive && !state.listening && els.audio.paused) {
            setTimeout(() => { if (state.wakeActive && !state.listening && els.audio.paused) toggleMic(); }, 900);
          }
        });
      } else {
        setPhase('idle', 'Siap menerima perintah');
        if (state.wakeActive && !state.listening && els.audio.paused) {
          setTimeout(() => { if (state.wakeActive && !state.listening && els.audio.paused) toggleMic(); }, 600);
        }
      }
    };
    mr.start();
    els.interimBar.classList.remove('hidden');
    els.interimTxt.textContent = 'Mendengarkan (Gemini HD Voice, otomatis berhenti saat hening)...';
    return true;
  }

  async function toggleMic() {
    if (state.listening) {
      stopListening(false, true);
      return;
    }
    const mySession = ++state.micSessionId;
    state.manualStopRequested = false;
    if (!els.audio.paused) els.audio.pause();
    playTone('on');
    state.listening = true;
    els.micBtn.classList.add('active');
    els.micLbl.textContent = 'Stop';
    setPhase('listening', 'Mendengarkan suaramu...');

    const stream = await attachMicAnalyser();
    if (mySession !== state.micSessionId || !state.listening) {
      if (stream) releaseMicStream();
      return;
    }
    const SpeechRec = window.SpeechRecognition || window.webkitSpeechRecognition;
    const selectedLabel = (els.micSelect.selectedOptions[0]?.textContent || '').toLowerCase();
    const forceGeminiRecorder = Boolean(selectedLabel && stream && /array|realtek|usb|headset/.test(selectedLabel));

    if (SpeechRec && !forceGeminiRecorder) {
      const rec = new SpeechRec();
      state.recognition = rec;
      rec.lang = 'id-ID';
      rec.interimResults = true;
      rec.continuous = false;
      let finalTxt = '';
      let fallbackStarted = false;

      rec.onresult = (ev) => {
        let interim = '';
        for (let i = ev.resultIndex; i < ev.results.length; i++) {
          const t = ev.results[i][0].transcript;
          if (ev.results[i].isFinal) finalTxt += t + ' ';
          else interim += t;
        }
        els.interimBar.classList.remove('hidden');
        els.interimTxt.textContent = (finalTxt + interim).trim() || 'Mendengarkan...';
      };

      rec.onerror = (ev) => {
        if (!fallbackStarted && stream && (ev.error === 'network' || ev.error === 'service-not-allowed' || ev.error === 'no-speech')) {
          fallbackStarted = startGeminiAudioFallback(stream);
          if (fallbackStarted) return;
        }
        stopListening(true);
      };

      rec.onend = () => {
        if (fallbackStarted) return;
        const clean = finalTxt.trim();
        stopListening(true);
        if (clean) {
          const cmd = clean.replace(/^(?:(?:hai|halo|hey|oke)\s+)?(?:jarvis|geanz)\b[,:\s]*/i, '').trim() || clean;
          runCommand(cmd, 'Suara');
        } else if (state.wakeActive && els.audio.paused) {
          setTimeout(() => { if (state.wakeActive && !state.listening && els.audio.paused) toggleMic(); }, 500);
        }
      };

      try {
        rec.start();
        els.interimBar.classList.remove('hidden');
        els.interimTxt.textContent = 'Mendengarkan suara Indonesia...';
        return;
      } catch (_) {}
    }

    if (stream) {
      startGeminiAudioFallback(stream);
    } else {
      playTone('err');
      stopListening(true);
      appendMsg('system', 'Mikrofon tidak dapat diakses browser. Gunakan tombol Orb Desktop HUD (Ctrl+Alt+Space) untuk mic langsung.');
    }
  }

  function stopListening(silent = false, fromUserClick = false) {
    state.micSessionId++;
    state.listening = false;
    state.manualStopRequested = fromUserClick;
    els.micBtn.classList.remove('active');
    els.micLbl.textContent = 'Bicara';
    els.interimBar.classList.add('hidden');
    if (state.recognition) {
      try { state.recognition.stop(); } catch (_) {}
      state.recognition = null;
    }
    if (state.mediaRecorder && state.mediaRecorder.state === 'recording') {
      state.mediaRecorder.stop();
      return;
    }
    releaseMicStream();
    if (silent && state.phase === 'listening') setPhase('idle', 'Klik core atau tekan Ctrl+Alt+Space');
  }

  // --- Commands & Live Execution ---
  async function runCommand(text, source = 'web') {
    const cmd = (text || '').trim();
    if (!cmd) return;
    appendMsg('user', cmd, { source });
    const isUfo = state.mode === 'ufo' || /^(ufo[:\s]|pakai ufo |suruh ufo )/i.test(cmd);
    setPhase(isUfo ? 'ufo_running' : 'thinking', isUfo ? 'UFO³ menjalankan tugas layar...' : 'GEANZ memproses...');

    try {
      const data = await fetchJson('/api/command', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          command: cmd,
          source,
          with_voice: state.voiceEnabled,
          mode: state.mode,
          defer_voice: true,
        }),
      });
      handleCommandResult(data);
    } catch (e) {
      playTone('err');
      setPhase('error', 'Koneksi terganggu');
      appendMsg('system', 'Gagal menjalankan perintah: ' + e.message);
    }
  }

  function updateSkillPill(data) {
    if (!els.skillPill) return;
    if (data && data.skill_active && data.skill_label) {
      els.skillPill.textContent = `Skill: ${data.skill_label}`;
      els.skillPill.className = 'chip-pill skill-pill active';
    } else {
      els.skillPill.textContent = 'Mode: Santai';
      els.skillPill.className = 'chip-pill skill-pill';
    }
  }

  function handleCommandResult(data) {
    const tools = (data.plan || []).map((s) => s.tool).join(',');
    playTone(tools.includes('ufo3') ? 'ufo' : 'ok');
    updateSkillPill(data);
    appendMsg('assistant', data.reply || 'Selesai.', {
      plan: data.plan || [],
      has_voice: data.has_voice,
      voice_file: data.voice_file || '',
      skill_label: data.skill_label || '',
      skill_active: Boolean(data.skill_active),
      source: 'GEANZ',
    });
    if (data.attachments?.some((a) => /screenshot|camera/i.test(a))) {
      refreshScreenPreview();
    }
    const early = state.earlyVoiceReady;
    if (early && (Date.now() - early.ts) < 12000 && data.voice_pending) {
      state.earlyVoiceReady = null;
      _attachReplayBtn(state.lastAssistantDiv, early.voice_file || '');
      if (state.voiceEnabled) {
        playReplyAudio(early.voice_file || '');
      } else {
        setPhase('idle', tr('Klik core atau tekan Ctrl+Alt+Space', 'Click orb or press Ctrl+Alt+Space'));
      }
      return;
    }
    if (data.has_voice && state.voiceEnabled) {
      playReplyAudio(data.voice_file || '');
    } else if (!data.voice_pending || !state.voiceEnabled) {
      setPhase('idle', tr('Klik core atau tekan Ctrl+Alt+Space', 'Click orb or press Ctrl+Alt+Space'));
    }
  }

  function refreshScreenPreview(ufoJobId = null) {
    const rawSrc = ufoJobId ? `/api/ufo3/screenshot/${ufoJobId}?ts=${Date.now()}` : `/api/media/screenshot?ts=${Date.now()}`;
    const src = withPinUrl(rawSrc);
    els.shotImg.onload = () => {
      els.shotImg.style.display = 'block';
      els.visionEmpty.style.display = 'none';
    };
    els.shotImg.onerror = () => {};
    els.shotImg.src = src;
    els.visionLabel.textContent = ufoJobId ? tr('Visi UFO³ (Live)', 'UFO³ Vision (Live)') : tr('Layar Desktop', 'Desktop Screen');
  }

  function updateUfoTracker(job) {
    if (!job || job.status !== 'running') {
      if (state.activeUfoJobId) {
        state.activeUfoJobId = null;
        refreshScreenPreview();
      }
      els.tracker.classList.add('hidden');
      return;
    }
    state.activeUfoJobId = job.job_id;
    els.tracker.classList.remove('hidden');
    els.trackTitle.textContent = `UFO³: ${job.request.slice(0, 64)}`;
    els.trackTime.textContent = `${job.elapsed_sec || 0}s`;
    els.trackStep.textContent = job.current_step || 'Mengamati layar...';
    els.trackList.innerHTML = '';
    (job.steps || []).slice(-5).forEach((s) => {
      const line = document.createElement('div');
      line.textContent = `#${s.step} [${s.agent}] ${s.summary}`;
      els.trackList.appendChild(line);
    });
    if (job.screenshot_name) {
      refreshScreenPreview(job.job_id);
    }
  }

  function applyTelemetry(t) {
    if (!t) return;
    if (t.cpu_pct != null) {
      const cpu = Math.round(t.cpu_pct);
      els.cpu.textContent = `${cpu}%`;
      if (els.barCpu) {
        els.barCpu.style.width = `${Math.min(100, cpu)}%`;
        els.barCpu.classList.toggle('high', cpu >= 82);
      }
    }
    if (t.ram_pct != null) {
      const ram = Math.round(t.ram_pct);
      els.ram.textContent = `${ram}%`;
      if (els.barRam) {
        els.barRam.style.width = `${Math.min(100, ram)}%`;
        els.barRam.classList.toggle('high', ram >= 82);
      }
    }
    if (t.battery_pct != null) {
      const bat = Math.round(t.battery_pct);
      els.bat.textContent = `${bat}%`;
      if (els.barBat) {
        els.barBat.style.width = `${Math.min(100, bat)}%`;
        els.barBat.classList.toggle('high', bat <= 20);
      }
    } else {
      els.bat.textContent = 'AC';
      if (els.barBat) els.barBat.style.width = '100%';
    }
    const online = navigator.onLine;
    els.net.textContent = online ? 'Online' : 'Offline';
    if (els.barNet) {
      els.barNet.style.width = online ? '100%' : '15%';
      els.barNet.classList.toggle('high', !online);
    }
  }

  // --- Live SSE & Overview Sync ---
  async function loadOverview() {
    try {
      const d = await fetchJson('/api/overview');
      applyTelemetry(d.telemetry || {});

      const ufoOk = Boolean(d.ufo3?.installed);
      els.subtitle.textContent = ufoOk ? 'Gemini 3.5 + Auto-Skills + UFO³' : 'Gemini 3.5 + Auto-Skills';
      els.ufoPill.textContent = ufoOk ? tr('UFO³: Siap', 'UFO³: Ready') : tr('UFO³: Nonaktif', 'UFO³: Off');
      els.ufoPill.className = 'chip-pill ' + (ufoOk ? 'ok' : '');

      const ws = d.wa_status || {};
      const waOn = Boolean(ws.listener_active || ws.paired);
      els.waPill.textContent = ws.listener_active ? tr('WA: Aktif', 'Bridge: Active') : (ws.paired ? tr('WA: Paired', 'Bridge: Paired') : tr('WA: Offline', 'Bridge: Offline'));
      els.waPill.className = 'chip-pill ' + (waOn ? 'ok' : '');
      const waTxt = qs('#wa-state-text');
      if (waTxt) {
        waTxt.textContent = `Status WA: ${ws.listener_status || (ws.paired ? 'paired' : 'nonaktif')}`;
      }

      if (d.has_screenshot) refreshScreenPreview();
      if (d.config && (!state.cfgLoaded || !state.cfgDirty)) populateConfig(d.config);
      if (Array.isArray(d.memories)) renderMemories(d.memories);
      if (Array.isArray(d.macros)) renderMacros(d.macros);
      if (d.learning) renderLearning(d.learning);
      if (d.super_engines) renderSuperEngines(d.super_engines);
    } catch (_) {}
  }

  async function pollLiveState() {
    if (document.hidden) return;
    if (state.livePollInFlight) {
      state.pendingLivePoll = true;
      return;
    }
    state.livePollInFlight = true;
    try {
      const d = await fetchJson('/api/live/state', {}, false);
      applyTelemetry(d.telemetry || {});
      els.activeWin.textContent = d.active_window
        ? `${tr('Jendela aktif:', 'Active window:')} ${d.active_window}`
        : tr('Jendela aktif: —', 'Active window: —');
      updateUfoTracker(d.active_job);
    } catch (_) {
    } finally {
      state.livePollInFlight = false;
      if (state.pendingLivePoll) {
        state.pendingLivePoll = false;
        pollLiveState();
      }
    }
  }

  function connectEvents() {
    if (state.es) {
      try { state.es.close(); } catch (_) {}
    }
    const es = new EventSource(withPinUrl('/api/events'));
    state.es = es;
    es.onopen = () => els.sseDot.classList.remove('offline');
    es.onerror = () => {
      els.sseDot.classList.add('offline');
      if (es.readyState === EventSource.CLOSED) {
        setTimeout(() => { if (state.es === es) connectEvents(); }, 3000);
      }
    };
    es.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (msg.mode) {
          state.mode = msg.mode;
          qsa('.mode-btn').forEach((b) => b.classList.toggle('active', b.dataset.mode === state.mode));
        }
        if (msg.phase && !state.listening) {
          if (msg.phase === 'speaking' && !state.voiceEnabled) {
            if (msg.kind === 'voice_ready' || msg.kind === 'snapshot') setPhase('idle', tr('Klik core atau tekan Ctrl+Alt+Space', 'Click orb or press Ctrl+Alt+Space'));
          } else {
            setPhase(msg.phase, msg.detail || msg.title || '');
          }
        }
        if (msg.kind === 'proactive_alert' && (msg.last_reply || msg.detail)) {
          appendMsg('assistant', msg.last_reply || msg.detail, { source: msg.title || 'Sentinel' });
        }
        if (msg.kind === 'voice_ready') {
          if (msg.has_voice) {
            if (state.lastAssistantDiv && state.phase !== 'thinking' && state.phase !== 'executing') {
              _attachReplayBtn(state.lastAssistantDiv, msg.voice_file || '');
            } else {
              state.earlyVoiceReady = { voice_file: msg.voice_file || '', ts: Date.now() };
            }
            if (state.voiceEnabled && !state.listening) playReplyAudio(msg.voice_file || '');
            else if (!state.voiceEnabled && !state.listening) setPhase('idle', 'Klik core atau tekan Ctrl+Alt+Space');
          } else if (!state.listening) {
            setPhase('idle', 'Klik core atau tekan Ctrl+Alt+Space');
          }
        }
        if (msg.kind === 'ufo_step' || msg.kind === 'ufo' || msg.kind === 'ufo_done') {
          pollLiveState();
        }
        if (msg.kind === 'snapshot' && msg.active_job) {
          updateUfoTracker(msg.active_job);
        }
      } catch (_) {}
    };
  }

  // --- Drawer & Management Tabs ---
  function _getFocusable(root) {
    return Array.from(root.querySelectorAll('button:not([disabled]), input:not([disabled]), textarea:not([disabled]), select:not([disabled]), [tabindex]:not([tabindex="-1"])'))
      .filter((el) => el.offsetParent !== null);
  }

  function setDrawer(open) {
    els.drawerBackdrop.classList.toggle('hidden', !open);
    els.drawerPanel.classList.toggle('hidden', !open);
    if (open) {
      state.lastRestoreFocusEl = document.activeElement;
      loadOverview();
      setTimeout(() => {
        const first = _getFocusable(els.drawerPanel)[0];
        if (first) first.focus();
      }, 30);
    } else if (state.lastRestoreFocusEl && typeof state.lastRestoreFocusEl.focus === 'function') {
      state.lastRestoreFocusEl.focus();
      state.lastRestoreFocusEl = null;
    }
  }

  function closeLightbox() {
    if (els.lightbox && !els.lightbox.classList.contains('hidden')) {
      els.lightbox.classList.add('hidden');
      if (state.lastRestoreFocusEl && typeof state.lastRestoreFocusEl.focus === 'function') {
        state.lastRestoreFocusEl.focus();
        state.lastRestoreFocusEl = null;
      }
    }
  }

  function renderMemories(list) {
    const wrap = qs('#mem-list');
    wrap.innerHTML = '';
    list.slice(0, 15).forEach((m) => {
      const row = document.createElement('div');
      row.className = 'item-row';
      const txt = document.createElement('span');
      txt.textContent = m.content + (m.remind_at ? ` (${m.remind_at})` : '');
      const del = document.createElement('button');
      del.type = 'button';
      del.className = 'ghost-xs';
      del.textContent = 'Hapus';
      del.onclick = async () => {
        try {
          const d = await fetchJson(`/api/memories/${m.id}`, { method: 'DELETE' });
          renderMemories(d.memories || []);
        } catch (e) { appendMsg('system', 'Gagal menghapus memori: ' + e.message); }
      };
      row.append(txt, del);
      wrap.appendChild(row);
    });
  }

  function renderMacros(list) {
    const wrap = qs('#macro-list');
    wrap.innerHTML = '';
    list.forEach((m) => {
      const row = document.createElement('div');
      row.className = 'item-row';
      const txt = document.createElement('span');
      txt.textContent = `${m.name} ["${m.trigger_phrase}"] → ${(m.steps || []).join(' ; ')}`;
      const del = document.createElement('button');
      del.type = 'button';
      del.className = 'ghost-xs';
      del.textContent = 'Hapus';
      del.onclick = async () => {
        try {
          const d = await fetchJson(`/api/macros/${m.id}`, { method: 'DELETE' });
          renderMacros(d.macros || []);
        } catch (e) { appendMsg('system', 'Gagal menghapus makro: ' + e.message); }
      };
      row.append(txt, del);
      wrap.appendChild(row);
    });
  }

  function renderLearning(learning) {
    const skWrap = qs('#learn-skills-list');
    const pfWrap = qs('#learn-profile-list');
    const lsWrap = qs('#learn-lessons-list');
    if (!skWrap || !pfWrap || !lsWrap) return;

    const skills = learning.skills || [];
    skWrap.innerHTML = '';
    if (!skills.length) {
      const empty = document.createElement('div');
      empty.className = 'item-row';
      empty.textContent = 'Belum ada skill kebiasaan. Ucapkan: "Pelajari kalau aku bilang kerja maka buka VS Code".';
      skWrap.appendChild(empty);
    }
    skills.forEach((s) => {
      const row = document.createElement('div');
      row.className = 'item-row';
      const txt = document.createElement('span');
      const tools = (s.steps || []).map((st) => st.tool).join(' → ');
      txt.textContent = `[${s.category}] "${s.trigger_phrase}" → ${tools} (${s.success_count}x)`;
      const del = document.createElement('button');
      del.type = 'button';
      del.className = 'ghost-xs';
      del.textContent = 'Hapus';
      del.onclick = async () => {
        try {
          const d = await fetchJson(`/api/learning/${s.id}`, { method: 'DELETE' });
          renderLearning(d);
        } catch (e) { appendMsg('system', 'Gagal menghapus skill: ' + e.message); }
      };
      row.append(txt, del);
      skWrap.appendChild(row);
    });

    const prof = learning.profile || [];
    pfWrap.innerHTML = '';
    if (!prof.length) {
      const empty = document.createElement('div');
      empty.className = 'item-row';
      empty.textContent = 'Profil adaptif akan terisi otomatis dari kebiasaanmu.';
      pfWrap.appendChild(empty);
    }
    prof.forEach((p) => {
      const row = document.createElement('div');
      row.className = 'item-row';
      row.textContent = `${p.key}: ${p.value} (${p.source})`;
      pfWrap.appendChild(row);
    });

    const lessons = learning.lessons || [];
    lsWrap.innerHTML = '';
    if (!lessons.length) {
      const empty = document.createElement('div');
      empty.className = 'item-row';
      empty.textContent = 'Belum ada catatan koreksi atau error untuk dihindari.';
      lsWrap.appendChild(empty);
    }
    lessons.forEach((l) => {
      const row = document.createElement('div');
      row.className = 'item-row';
      row.textContent = `[${l.tool_name} · ${l.hits}x] ${l.avoidance_hint}`;
      lsWrap.appendChild(row);
    });
  }

  function renderSuperEngines(se) {
    const wrap = qs('#learn-engines-list');
    if (!wrap || !se) return;
    wrap.innerHTML = '';
    const engines = se.engines || [];
    const sem = se.semantic || {};
    const head = document.createElement('div');
    head.className = 'item-row';
    head.textContent = `Paket Aktif: ${se.ready_count || 0}/${se.total || 0} modul · Memori Semantik: ${sem.indexed_items || 0} item (${sem.dim || 384}-dim)`;
    wrap.appendChild(head);
    engines.forEach((e) => {
      const row = document.createElement('div');
      row.className = 'item-row';
      const txt = document.createElement('span');
      txt.textContent = `${e.name} (${e.repo}) — ${e.role}`;
      const badge = document.createElement('span');
      badge.className = 'engine-badge ' + (e.ready ? 'ready' : 'miss');
      badge.textContent = e.ready ? 'Siap' : 'Cek';
      row.append(txt, badge);
      wrap.appendChild(row);
    });
  }

  function populateConfig(c) {
    qs('#cfg-gemini').value = c.gemini_api_key || '';
    const bkInfo = qs('#cfg-backup-info');
    const bks = Array.isArray(c.gemini_backup_keys) ? c.gemini_backup_keys : [];
    if (bkInfo) {
      bkInfo.textContent = bks.length
        ? `Rotasi otomatis siap: ${bks.length} backup key aktif (${bks.join(', ')})`
        : 'Belum ada Gemini backup key.';
    }
    if (qs('#cfg-gemini-backups')) qs('#cfg-gemini-backups').value = bks.join('\n');
    qs('#cfg-openai-key').value = c.openai_compat_key || '';
    qs('#cfg-openai-url').value = c.openai_compat_base_url || '';
    qs('#cfg-openai-model').value = c.openai_compat_model || '';
    qs('#cfg-ufo').value = c.ufo3_dir || '';
    qs('#cfg-phone').value = c.whatsapp_phone || '';
    qs('#cfg-voice').value = c.voice_name || 'id-ID-GadisNeural';
    const voiceOn = c.voice_reply_enabled !== false;
    state.voiceEnabled = voiceOn;
    if (els.chkVoice) els.chkVoice.checked = voiceOn;
    qs('#cfg-sentinel').checked = Boolean(c.sentinel_enabled);
    qs('#cfg-away').checked = Boolean(c.away_guard_enabled);
    if (qs('#cfg-wa-listener')) qs('#cfg-wa-listener').checked = Boolean(c.wa_listener_enabled);
    qs('#cfg-wa-voice').checked = Boolean(c.wa_voice_reply);
    if (qs('#cfg-require-pin')) qs('#cfg-require-pin').checked = Boolean(c.require_pin_sensitive);
    if (qs('#cfg-pin')) qs('#cfg-pin').value = '';
    if (qs('#cfg-pin-verify')) qs('#cfg-pin-verify').value = '';
    state.cfgLoaded = true;
    state.cfgDirty = false;
  }

  // --- Wire UI Events ---
  qsa('.mode-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.mode = btn.dataset.mode;
      qsa('.mode-btn').forEach((b) => b.classList.toggle('active', b === btn));
      playTone(state.mode === 'ufo' ? 'ufo' : 'ok');
      fetch('/api/live/phase', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ mode: state.mode }),
      }).catch(() => {});
    });
  });

  qsa('.q-chip, .skill-card').forEach((chip) => {
    chip.addEventListener('click', () => runCommand(chip.dataset.cmd, 'quick'));
  });

  els.form.addEventListener('submit', (e) => {
    e.preventDefault();
    const val = els.input.value.trim();
    if (!val) return;
    els.input.value = '';
    runCommand(val, 'web');
  });

  if (els.reactorCard) {
    els.reactorCard.addEventListener('click', toggleMic);
    els.reactorCard.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); toggleMic(); }
    });
  }
  els.micBtn.addEventListener('click', toggleMic);
  els.chkSfx.addEventListener('change', () => { state.sfxEnabled = els.chkSfx.checked; });
  els.chkVoice.addEventListener('change', () => {
    state.voiceEnabled = els.chkVoice.checked;
    fetchJson('/api/config', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ voice_reply_enabled: state.voiceEnabled }),
    }, false).catch(() => {});
  });
  els.chkWake.addEventListener('change', () => {
    state.wakeActive = els.chkWake.checked;
    if (state.wakeActive && !state.listening) toggleMic();
  });

  if (els.themeBtn) {
    els.themeBtn.addEventListener('click', () => {
      const cur = normalizePcTheme(document.documentElement.getAttribute('data-theme') || 'obsidian');
      const next = PC_THEME_PRESETS[cur].isLight ? normalizePcTheme(lsGet('geanz_last_dark', 'obsidian')) : 'champagne';
      applyTheme(next, '', '', lsGet('geanz_warmth', '14'));
    });
  }

  if (els.themeStudioBtn && els.themePopover) {
    els.themeStudioBtn.addEventListener('click', (e) => {
      e.stopPropagation();
      els.themePopover.classList.toggle('hidden');
    });
    document.addEventListener('click', (e) => {
      if (!els.themePopover.classList.contains('hidden')
          && !els.themePopover.contains(e.target)
          && !els.themeStudioBtn.contains(e.target)) {
        els.themePopover.classList.add('hidden');
      }
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !els.themePopover.classList.contains('hidden')) {
        els.themePopover.classList.add('hidden');
      }
    });
  }

  if (els.pcThemePresets) {
    document.querySelectorAll('.pc-preset-btn').forEach((btn) => {
      btn.addEventListener('click', () => {
        applyTheme(btn.dataset.themeId || 'obsidian', '', '', lsGet('geanz_warmth', '14'));
      });
    });
  }

  if (els.pcSwatchRow) {
    document.querySelectorAll('.pc-swatch').forEach((sw) => {
      sw.addEventListener('click', () => {
        const cur = normalizePcTheme(document.documentElement.getAttribute('data-theme') || 'obsidian');
        applyTheme(cur, sw.dataset.a1, sw.dataset.a2, lsGet('geanz_warmth', '14'));
      });
    });
  }

  if (els.pcAccent1) {
    els.pcAccent1.addEventListener('input', () => {
      const cur = normalizePcTheme(document.documentElement.getAttribute('data-theme') || 'obsidian');
      applyTheme(cur, els.pcAccent1.value, els.pcAccent2 ? els.pcAccent2.value : '', lsGet('geanz_warmth', '14'));
    });
  }

  if (els.pcAccent2) {
    els.pcAccent2.addEventListener('input', () => {
      const cur = normalizePcTheme(document.documentElement.getAttribute('data-theme') || 'obsidian');
      applyTheme(cur, els.pcAccent1 ? els.pcAccent1.value : '', els.pcAccent2.value, lsGet('geanz_warmth', '14'));
    });
  }

  if (els.pcWarmth) {
    els.pcWarmth.addEventListener('input', () => {
      const cur = normalizePcTheme(document.documentElement.getAttribute('data-theme') || 'obsidian');
      applyTheme(cur, undefined, undefined, els.pcWarmth.value);
    });
  }

  if (els.pcResetTheme) {
    els.pcResetTheme.addEventListener('click', () => {
      const cur = normalizePcTheme(document.documentElement.getAttribute('data-theme') || 'obsidian');
      applyTheme(cur, '', '', '0');
    });
  }

  if (els.clearChat) {
    els.clearChat.addEventListener('click', () => {
      els.feed.innerHTML = '';
      state.hasUserMessage = false;
      state.lastAssistantDiv = null;
      if (els.welcomeHero) els.welcomeHero.classList.remove('hidden');
      updateTimeGreeting();
    });
  }

  if (els.visionFrame) {
    const _openVisionLightbox = () => {
      if (els.shotImg && els.shotImg.style.display === 'block' && els.shotImg.src && els.lightbox && els.lightboxImg) {
        state.lastRestoreFocusEl = document.activeElement;
        els.lightboxImg.src = els.shotImg.src;
        els.lightbox.classList.remove('hidden');
        setTimeout(() => qs('#btn-close-lightbox')?.focus(), 20);
      }
    };
    els.visionFrame.addEventListener('click', _openVisionLightbox);
    els.visionFrame.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); _openVisionLightbox(); }
    });
  }
  if (qs('#btn-close-lightbox')) qs('#btn-close-lightbox').addEventListener('click', closeLightbox);
  if (els.lightbox) {
    els.lightbox.addEventListener('click', (e) => {
      if (e.target === els.lightbox) closeLightbox();
    });
  }

  document.addEventListener('keydown', (e) => {
    const modalOpen = !els.drawerPanel.classList.contains('hidden') || (els.lightbox && !els.lightbox.classList.contains('hidden'));
    if (e.key === 'Escape') {
      closeLightbox();
      setDrawer(false);
    } else if (e.key === 'Tab' && !els.drawerPanel.classList.contains('hidden')) {
      const f = _getFocusable(els.drawerPanel);
      if (f.length) {
        const first = f[0];
        const last = f[f.length - 1];
        if (e.shiftKey && document.activeElement === first) { e.preventDefault(); last.focus(); }
        else if (!e.shiftKey && document.activeElement === last) { e.preventDefault(); first.focus(); }
      }
    } else if (e.key === '/' && !modalOpen && !['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement?.tagName) && !document.activeElement?.isContentEditable) {
      e.preventDefault();
      els.input.focus();
    }
  });

  els.visionFile.addEventListener('change', async () => {
    const file = els.visionFile.files?.[0];
    if (!file) return;
    const question = els.input.value.trim() || 'Jelaskan isi gambar ini dengan ringkas dan jelas.';
    els.input.value = '';
    const fd = new FormData();
    fd.append('file', file);
    fd.append('question', question);
    appendMsg('user', `[Gambar: ${file.name}] ${question}`, { source: 'Vision' });
    setPhase('thinking', 'Menganalisa gambar...');
    try {
      const d = await fetchJson('/api/vision/upload', { method: 'POST', body: fd });
      handleCommandResult(d);
    } catch (e) {
      playTone('err');
      setPhase('error', 'Analisa gambar gagal');
      appendMsg('system', 'Gagal analisa gambar: ' + e.message);
    } finally {
      els.visionFile.value = '';
    }
  });
  const uploadLbl = qs('.upload-btn');
  if (uploadLbl) {
    uploadLbl.addEventListener('keydown', (ev) => {
      if (ev.key === 'Enter' || ev.key === ' ') { ev.preventDefault(); els.visionFile.click(); }
    });
  }

  qs('#btn-shot').addEventListener('click', async () => {
    try {
      await fetchJson('/api/screenshot/now', { method: 'POST' });
      refreshScreenPreview();
      playTone('ok');
    } catch (e) {
      playTone('err');
      appendMsg('system', 'Gagal mengambil screenshot: ' + e.message);
    }
  });
  qs('#btn-analyze-screen').addEventListener('click', () => runCommand('jelaskan layar ini', 'vision'));
  els.stopUfo.addEventListener('click', async () => {
    try {
      const d = await fetchJson('/api/ufo3/cancel', { method: 'POST' });
      appendMsg('system', d.detail || 'UFO³ dihentikan.');
      setPhase('idle', 'Klik core atau tekan Ctrl+Alt+Space');
      pollLiveState();
    } catch (e) {
      appendMsg('system', 'Gagal menghentikan UFO³: ' + e.message);
    }
  });

  qs('#btn-open-drawer').addEventListener('click', () => setDrawer(true));
  qs('#btn-close-drawer').addEventListener('click', () => setDrawer(false));
  els.drawerBackdrop.addEventListener('click', () => setDrawer(false));
  qsa('.dtab').forEach((tab) => {
    tab.addEventListener('click', () => {
      qsa('.dtab').forEach((t) => t.classList.toggle('active', t === tab));
      qsa('.tab-pane').forEach((p) => p.classList.toggle('active', p.id === tab.dataset.tab));
    });
  });

  qs('#mem-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const content = qs('#mem-text').value.trim();
    if (!content) return;
    try {
      const d = await fetchJson('/api/memories', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ content, tags: 'web' }),
      });
      renderMemories(d.memories || []);
      qs('#mem-text').value = '';
    } catch (err) {
      appendMsg('system', 'Gagal menyimpan memori: ' + err.message);
    }
  });

  qs('#macro-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const name = qs('#macro-name').value.trim();
    const trigger_phrase = qs('#macro-trig').value.trim();
    const steps = qs('#macro-steps').value.split(';').map((s) => s.trim()).filter(Boolean);
    if (!name || !trigger_phrase || !steps.length) {
      appendMsg('system', 'Isi nama makro, frasa pemicu, dan minimal satu langkah perintah.');
      return;
    }
    try {
      const d = await fetchJson('/api/macros', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name,
          trigger_phrase,
          steps,
        }),
      });
      renderMacros(d.macros || []);
      e.target.reset();
    } catch (err) {
      appendMsg('system', 'Gagal menambah makro: ' + err.message);
    }
  });

  qs('#doc-form').addEventListener('submit', async (e) => {
    e.preventDefault();
    const box = qs('#doc-ans');
    box.classList.remove('hidden');
    box.textContent = 'Mencari di dokumen lokal...';
    try {
      const d = await fetchJson('/api/docs/ask', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ question: qs('#doc-q').value.trim() }),
      });
      box.textContent = d.answer || 'Tidak ada jawaban.';
    } catch (err) {
      box.textContent = 'Gagal mencari dokumen: ' + err.message;
    }
  });

  qs('#btn-wa-connect').addEventListener('click', async () => {
    qs('#wa-state-text').textContent = 'Membuka jendela WhatsApp Web untuk scan QR...';
    try {
      const d = await fetchJson('/api/whatsapp/connect', { method: 'POST' });
      qs('#wa-state-text').textContent = d.detail || 'Selesai.';
      loadOverview();
    } catch (err) {
      qs('#wa-state-text').textContent = 'Gagal menghubungkan WA: ' + err.message;
    }
  });

  qs('#btn-wa-test').addEventListener('click', async () => {
    try {
      const d = await fetchJson('/api/whatsapp/test', { method: 'POST' });
      qs('#wa-state-text').textContent = d.detail || JSON.stringify(d);
    } catch (err) {
      qs('#wa-state-text').textContent = 'Gagal kirim tes WA: ' + err.message;
    }
  });

  const cfgForm = qs('#cfg-form');
  cfgForm.addEventListener('input', () => { state.cfgDirty = true; });
  cfgForm.addEventListener('submit', async (e) => {
    e.preventDefault();
    if (!state.cfgLoaded && !state.cfgDirty) {
      await loadOverview();
    }
    if (!state.cfgLoaded && !qs('#cfg-ufo').value.trim()) {
      playTone('err');
      appendMsg('system', 'Konfigurasi awal belum termuat dari server. Muat ulang panel dulu sebelum menyimpan.');
      return;
    }
    const payload = {
      gemini_api_key: qs('#cfg-gemini').value.trim(),
      openai_compat_key: qs('#cfg-openai-key').value.trim(),
      openai_compat_base_url: qs('#cfg-openai-url').value.trim(),
      openai_compat_model: qs('#cfg-openai-model').value.trim(),
      ufo3_dir: qs('#cfg-ufo').value.trim(),
      whatsapp_phone: qs('#cfg-phone').value.trim(),
      voice_name: qs('#cfg-voice').value,
      voice_reply_enabled: Boolean(state.voiceEnabled),
      sentinel_enabled: qs('#cfg-sentinel').checked,
      away_guard_enabled: qs('#cfg-away').checked,
      wa_listener_enabled: qs('#cfg-wa-listener') ? qs('#cfg-wa-listener').checked : false,
      wa_voice_reply: qs('#cfg-wa-voice').checked,
      require_pin_sensitive: qs('#cfg-require-pin') ? qs('#cfg-require-pin').checked : false,
    };
    if (qs('#cfg-gemini-backups')) {
      payload.gemini_backup_keys = qs('#cfg-gemini-backups').value
        .split(/[\r\n,;]+/)
        .map((x) => x.trim())
        .filter(Boolean);
    }
    const newPin = qs('#cfg-pin') ? qs('#cfg-pin').value.trim() : '';
    if (newPin) payload.pin_code = newPin;
    const pinVerify = qs('#cfg-pin-verify') ? qs('#cfg-pin-verify').value.trim() : '';
    if (pinVerify) {
      payload.pin_verify = pinVerify;
      ssSet('geanz_pin', pinVerify);
    }
    try {
      const savedRes = await fetchJson('/api/config', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      if (savedRes?.config) populateConfig(savedRes.config);
      if (newPin) ssSet('geanz_pin', newPin);
      state.cfgDirty = false;
      playTone('ok');
      appendMsg('system', 'Konfigurasi tersimpan dan otomatis disinkronkan ke UFO³.');
      setDrawer(false);
    } catch (err) {
      playTone('err');
      appendMsg('system', 'Gagal menyimpan konfigurasi: ' + err.message);
    }
  });

  qs('#btn-sync-ufo').addEventListener('click', async () => {
    try {
      const d = await fetchJson('/api/ufo3/sync-keys', { method: 'POST' });
      appendMsg('system', d.ok ? `Key UFO³ tersinkron (${d.detail}).` : `Gagal sinkron: ${d.detail}`);
    } catch (err) {
      appendMsg('system', 'Gagal sinkronisasi key UFO³: ' + err.message);
    }
  });

  if (els.langToggle) {
    els.langToggle.addEventListener('click', () => {
      applyLanguage(state.lang === 'id' ? 'en' : 'id');
    });
  }

  // Boot
  applyLanguage(state.lang);
  refreshMics();
  loadOverview();
  pollLiveState();
  connectEvents();
  setInterval(pollLiveState, 3500);
})();
