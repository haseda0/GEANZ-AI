(() => {
  const qs = (s) => document.querySelector(s);
  const qsa = (s) => Array.from(document.querySelectorAll(s));
  const bridge = window.GeanzAndroid;

  const state = {
    mode: 'auto',
    phase: 'idle',
    audioLevel: 0,
    voiceReply: true,
    wakeMode: false,
    pendingImageBase64: '',
    pendingImageMime: 'image/jpeg',
    sending: false,
    hdRecording: false,
    pendingHdBubble: null,
    streamBubble: null,
    streamBody: null,
    streamMeta: null,
    squish: 0,
    lookX: 0,
    lookY: 0,
    blinkTimer: 0,
    heroCompact: false,
    theme: 'classic',
    lastProTheme: 'obsidian',
    accent1: '',
    accent2: '',
    warmth: 0,
    lang: (() => {
      try {
        const qp = new URLSearchParams(window.location.search || '').get('lang');
        if (qp === 'en' || qp === 'id') return qp;
        const saved = localStorage.getItem('geanz_lang');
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
    try { localStorage.setItem('geanz_lang', state.lang); } catch (_) {}
    document.documentElement.lang = state.lang;
    if (els.btnLangToggle) els.btnLangToggle.textContent = state.lang.toUpperCase();

    const textPairs = [
      ['.tab-btn[data-tab="cockpit"] span', 'Asisten', 'Assistant'],
      ['.tab-btn[data-tab="memory"] span', 'Memori', 'Memory'],
      ['.tab-btn[data-tab="settings"] span', 'Setelan', 'Settings'],
      ['.tele-chip:nth-child(1) .tele-k', 'Baterai', 'Battery'],
      ['.mode-chip[data-mode="auto"]', 'Pintar HP', 'Smart Phone'],
      ['.mode-chip[data-mode="super"]', 'Otak Super', 'Super Brain'],
      ['.mode-chip[data-mode="research"]', 'Riset Live', 'Live Search'],
      ['.mode-chip[data-mode="remote"]', 'Kendali PC', 'Control PC'],
      ['.quick-chip[data-cmd="apa yang sudah kamu pelajari"] span', 'Ilmu AI', 'AI Skills'],
      ['.quick-chip[data-cmd="aktifkan mode dewa"] span', 'Mode Dewa', 'Godmode'],
      ['.quick-chip[data-cmd="aktifkan mode gaming"] span', 'Boost Game', 'Game Boost'],
      ['.quick-chip[data-cmd="bersihkan total hp"] span', 'Bersih Total', 'Deep Clean'],
      ['.quick-chip[data-cmd="briefing pintar sekarang"] span', 'Briefing AI', 'AI Briefing'],
      ['.quick-chip[data-cmd="lihat layarku ada apa"] span', 'Analisa Layar', 'Screen Scan'],
      ['.quick-chip[data-cmd="cek notifikasi masuk"] span', 'Notif Masuk', 'Inbox'],
      ['.quick-chip[data-cmd="bersihkan cache hp"] span', 'Bersih Cache', 'Trim Cache'],
      ['.quick-chip[data-cmd="rangkum berita terbaru di Indonesia hari ini"] span', 'Berita Live', 'Live News'],
      ['.quick-chip[data-cmd="cek pemakaian aplikasi"] span', 'Pemakaian HP', 'App Usage'],
      ['.quick-chip[data-cmd="cek baterai dan RAM HP"] span', 'Status HP', 'Phone Status'],
      ['#tab-memory .clay-panel:nth-child(1) h2', 'Simpan Catatan Pintar', 'Save Smart Note'],
      ['#btn-add-mem', 'Simpan', 'Save'],
      ['#tab-memory .clay-panel:nth-child(2) h2', 'Memori Tersimpan', 'Saved Memories'],
      ['.theme-studio-panel h2', 'Studio Tema & Tampilan', 'Theme & Display Studio'],
      ['#tab-settings .clay-panel:nth-child(2) h2', 'Akses Penuh Perangkat (Full Control Hub)', 'Full Device Access (Control Hub)'],
      ['#tab-settings .clay-panel:nth-child(3) h2', 'Identitas & Suara Neural', 'Identity & Neural Voice'],
      ['#tab-settings .clay-panel:nth-child(4) h2', 'Jembatan Remote Laptop (Wi-Fi / Hotspot)', 'Laptop Remote Bridge (Wi-Fi / Hotspot)'],
      ['#tab-settings .clay-panel:nth-child(5) h2', 'Otak AI & Vision (Mandiri di HP)', 'AI & Vision Brain (On-Device)'],
      ['#btn-discover-pc', 'Cari IP Laptop', 'Find Laptop IP'],
      ['#btn-test-pc', 'Tes Koneksi', 'Test Bridge'],
      ['#btn-default-assist', 'Jadikan Asisten Default HP (Tombol Power)', 'Set as Default Assistant (Power Key)'],
      ['#btn-save-cfg', 'Simpan Semua Setelan', 'Save All Settings'],
      ['#btn-clear-chat', 'Bersihkan Riwayat Chat', 'Clear Chat History'],
    ];
    textPairs.forEach(([sel, idTxt, enTxt]) => {
      const node = qs(sel);
      if (node) node.textContent = tr(idTxt, enTxt);
    });
    if (els.input) {
      els.input.placeholder = tr('Tanya apa saja atau rekam HD...', 'Ask anything or tap HD voice...');
    }
    if (els.memInput) {
      els.memInput.placeholder = tr('Contoh: PIN WiFi tamu geanz99', 'Example: Favorite server port 8787');
    }
    if (els.sub && els.sub.textContent) {
      if (state.lang === 'en' && els.sub.textContent.includes('Gemini Neural')) {
        els.sub.textContent = 'Gemini Neural · Shizuku + Rust Core';
      } else if (state.lang === 'id' && els.sub.textContent.includes('Shizuku + Rust Core')) {
        els.sub.textContent = 'Gemini Neural · Suara Gadis & Shizuku';
      }
    }
    setWakeUi(state.wakeMode);
    setPhase(state.phase);
  }

  const THEME_ORDER = ['classic', 'obsidian', 'gold', 'emerald', 'champagne'];
  const THEME_PRESETS = {
    classic:  { name: 'Mode 1 · Klasik',         bg: '#EEF3FF', isLight: true,  isMode1: true,  a1: '#FF6E93', a2: '#65C2FF' },
    obsidian: { name: 'Mode 2 · Obsidian Pro',   bg: '#0A0F1A', isLight: false, isMode1: false, a1: '#38BDF8', a2: '#60A5FA' },
    gold:     { name: 'Mode 2 · Titanium Gold',  bg: '#0E1015', isLight: false, isMode1: false, a1: '#D4A853', a2: '#8AA4FF' },
    emerald:  { name: 'Mode 2 · Emerald Noir',   bg: '#081412', isLight: false, isMode1: false, a1: '#2DD4BF', a2: '#D4A853' },
    champagne:{ name: 'Mode 2 · Silk Ivory',     bg: '#F5F1E9', isLight: true,  isMode1: false, a1: '#2563EB', a2: '#0F766E' },
  };

  const els = {
    edge: qs('#ambient-edge'),
    toast: qs('#toast-pill'),
    title: qs('#brand-title'),
    sub: qs('#engine-sub'),
    heroCard: qs('#hero-card'),
    btnCollapse: qs('#btn-collapse-hero'),
    phaseBadge: qs('#phase-badge'),
    btnWake: qs('#btn-wake'),
    wakeLabel: qs('#wake-label'),
    btnLangToggle: qs('#btn-lang-toggle'),
    btnThemeCycle: qs('#btn-theme-cycle'),
    btnVoice: qs('#btn-voice-toggle'),
    icoVolOn: qs('#ico-vol-on'),
    icoVolOff: qs('#ico-vol-off'),
    canvas: qs('#mascot-canvas'),
    caption: qs('#reactor-caption'),
    bat: qs('#stat-bat'),
    ram: qs('#stat-ram'),
    disk: qs('#stat-disk'),
    net: qs('#stat-net'),
    feed: qs('#chat-feed'),
    stepBar: qs('#agent-step-bar'),
    stepText: qs('#agent-step-text'),
    btnStopAgent: qs('#btn-stop-agent'),
    proactiveCard: qs('#proactive-card'),
    proactiveTitle: qs('#proactive-title'),
    proactiveReason: qs('#proactive-reason'),
    btnProPrimary: qs('#btn-proactive-primary'),
    btnProSecondary: qs('#btn-proactive-secondary'),
    btnProDismiss: qs('#btn-proactive-dismiss'),
    form: qs('#cmd-form'),
    input: qs('#cmd-input'),
    btnMic: qs('#btn-mic'),
    btnHdMic: qs('#btn-hd-mic'),
    btnCamera: qs('#btn-camera'),
    btnVision: qs('#btn-vision'),
    visionBar: qs('#vision-preview-bar'),
    visionThumb: qs('#vision-thumb'),
    btnClearVision: qs('#btn-clear-vision'),
    interimBar: qs('#interim-bar'),
    interimText: qs('#interim-text'),
    memInput: qs('#mem-input'),
    btnAddMem: qs('#btn-add-mem'),
    memList: qs('#mem-list'),
    memCount: qs('#mem-count'),
    cfgName: qs('#cfg-name'),
    cfgTtsVoice: qs('#cfg-tts-voice'),
    btnTestVoice: qs('#btn-test-voice'),
    cfgVoice: qs('#cfg-voice-reply'),
    shizukuText: qs('#shizuku-status-text'),
    btnShizuku: qs('#btn-shizuku'),
    liveAgentText: qs('#live-agent-status-text'),
    btnLiveToggle: qs('#btn-live-toggle'),
    btnLiveOverlay: qs('#btn-live-overlay'),
    btnLiveAutoGrant: qs('#btn-live-autogrant'),
    turboVisionText: qs('#turbo-vision-status-text'),
    btnTurboVision: qs('#btn-turbo-vision'),
    permA11yText: qs('#perm-a11y-text'),
    btnPermA11y: qs('#btn-perm-a11y'),
    permNotifText: qs('#perm-notif-text'),
    btnPermNotif: qs('#btn-perm-notif'),
    permSysText: qs('#perm-sys-text'),
    btnPermWrite: qs('#btn-perm-write'),
    btnPermUsage: qs('#btn-perm-usage'),
    btnPermFiles: qs('#btn-perm-files'),
    btnDefaultAssist: qs('#btn-default-assist'),
    cfgGemini: qs('#cfg-gemini'),
    cfgOpenaiKey: qs('#cfg-openai-key'),
    cfgOpenaiBase: qs('#cfg-openai-base'),
    cfgOpenaiModel: qs('#cfg-openai-model'),
    cfgMaxSteps: qs('#cfg-max-steps'),
    cfgRemoteEn: qs('#cfg-remote-en'),
    cfgRemoteUrl: qs('#cfg-remote-url'),
    cfgRemoteTlsPin: qs('#cfg-remote-tls-pin'),
    cfgRemotePin: qs('#cfg-remote-pin'),
    btnDiscoverPc: qs('#btn-discover-pc'),
    btnTestPc: qs('#btn-test-pc'),
    pcStatus: qs('#pc-status-text'),
    btnSaveCfg: qs('#btn-save-cfg'),
    btnClearChat: qs('#btn-clear-chat'),
    btnMode1Classic: qs('#btn-mode1-classic'),
    btnMode2Pro: qs('#btn-mode2-pro'),
    themeActiveBadge: qs('#theme-active-badge'),
    themePresetGrid: qs('#theme-preset-grid'),
    swatchStrip: qs('#swatch-strip'),
    cfgAccent1: qs('#cfg-accent-1'),
    cfgAccent2: qs('#cfg-accent-2'),
    btnResetTheme: qs('#btn-reset-theme'),
    cfgWarmth: qs('#cfg-warmth'),
    cfgWarmthVal: qs('#cfg-warmth-val'),
  };

  function applySafeInsets(topDp, bottomDp) {
    const t = Math.max(0, Number(topDp) || 0);
    const b = Math.max(0, Number(bottomDp) || 0);
    document.documentElement.style.setProperty('--safe-top', `${t}px`);
    document.documentElement.style.setProperty('--safe-bottom', `${b}px`);
  }

  function sanitizeHex(raw) {
    const s = String(raw || '').trim();
    return /^#[0-9a-fA-F]{6}$/.test(s) ? s.toUpperCase() : '';
  }

  function hexToRgb(hex) {
    const clean = sanitizeHex(hex) || '#38BDF8';
    return [
      parseInt(clean.slice(1, 3), 16),
      parseInt(clean.slice(3, 5), 16),
      parseInt(clean.slice(5, 7), 16),
    ];
  }

  function mixHex(hexA, hexB, weightB) {
    const [r1, g1, b1] = hexToRgb(hexA);
    const [r2, g2, b2] = hexToRgb(hexB);
    const w = Math.max(0, Math.min(1, Number(weightB) || 0));
    const lerp = (a, b) => Math.round(a + (b - a) * w);
    const toH = (n) => n.toString(16).padStart(2, '0');
    return `#${toH(lerp(r1, r2))}${toH(lerp(g1, g2))}${toH(lerp(b1, b2))}`.toUpperCase();
  }

  function contrastInk(hex) {
    const [r, g, b] = hexToRgb(hex);
    const luma = 0.299 * r + 0.587 * g + 0.114 * b;
    return luma > 158 ? '#0B1220' : '#FAFBFD';
  }

  function normalizeThemeKey(raw) {
    if (!raw || raw === 'mode1') return 'classic';
    if (raw === 'dark') return 'obsidian';
    if (raw === 'sapphire') return 'gold';
    if (raw === 'rose') return 'obsidian';
    if (raw === 'ivory' || raw === 'light') return 'champagne';
    return THEME_PRESETS[raw] ? raw : 'classic';
  }

  function applyAppearance(themeId, accent1, accent2, warmth, syncBars = true) {
    const id = normalizeThemeKey(themeId);
    const preset = THEME_PRESETS[id];
    const a1 = sanitizeHex(accent1);
    const a2 = sanitizeHex(accent2);
    const w = Math.max(0, Math.min(60, Number.isFinite(Number(warmth)) ? Number(warmth) : 0));

    state.theme = id;
    if (!preset.isMode1) state.lastProTheme = id;
    state.accent1 = a1;
    state.accent2 = a2;
    state.warmth = w;

    const eff1 = a1 || preset.a1;
    const eff2 = a2 || preset.a2;
    const eff1Deep = mixHex(eff1, '#090E1A', 0.24);
    const [r1, g1, b1] = hexToRgb(eff1);
    const [r2, g2, b2] = hexToRgb(eff2);

    const root = document.documentElement;
    root.setAttribute('data-theme', id);
    root.style.setProperty('--accent-1', eff1);
    root.style.setProperty('--accent-1-deep', eff1Deep);
    root.style.setProperty('--accent-2', eff2);
    root.style.setProperty('--accent-on', contrastInk(eff1));
    root.style.setProperty('--accent-soft', `rgba(${r1}, ${g1}, ${b1}, ${preset.isLight ? 0.13 : 0.15})`);
    root.style.setProperty('--accent-soft-2', `rgba(${r2}, ${g2}, ${b2}, ${preset.isLight ? 0.14 : 0.15})`);
    root.style.setProperty('--border-glow', `rgba(${r1}, ${g1}, ${b1}, 0.38)`);
    root.style.setProperty('--shadow-cta', `0 6px 16px rgba(${r1}, ${g1}, ${b1}, 0.24)`);
    root.style.setProperty('--eye-warmth-opacity', ((w / 100) * 0.45).toFixed(3));

    if (els.btnMode1Classic) els.btnMode1Classic.classList.toggle('active', !!preset.isMode1);
    if (els.btnMode2Pro) els.btnMode2Pro.classList.toggle('active', !preset.isMode1);
    if (els.themeActiveBadge) els.themeActiveBadge.textContent = preset.name;
    qsa('.theme-preset-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.themeId === id);
    });
    qsa('.swatch-dot').forEach((sw) => {
      const match = sanitizeHex(sw.dataset.a1) === eff1 && sanitizeHex(sw.dataset.a2) === eff2;
      sw.classList.toggle('active', match);
    });
    if (els.cfgAccent1) els.cfgAccent1.value = eff1;
    if (els.cfgAccent2) els.cfgAccent2.value = eff2;
    if (els.cfgWarmth) els.cfgWarmth.value = String(w);
    if (els.cfgWarmthVal) els.cfgWarmthVal.textContent = `${w}%`;

    if (syncBars && bridge && bridge.setSystemBarStyle) {
      bridge.setSystemBarStyle(!!preset.isLight, preset.bg);
    }
  }

  let themeSaveTimer = null;
  function schedulePersistAppearance(immediate = false) {
    if (!bridge || !bridge.saveConfigJson) return;
    clearTimeout(themeSaveTimer);
    const commit = () => {
      try {
        bridge.saveConfigJson(JSON.stringify({
          ui_theme: state.theme,
          ui_accent: state.accent1,
          ui_accent2: state.accent2,
          ui_warmth: state.warmth,
        }));
      } catch (_) {}
    };
    if (immediate) commit();
    else themeSaveTimer = setTimeout(commit, 180);
  }

  function showToast(msg) {
    els.toast.textContent = msg;
    els.toast.classList.remove('hidden');
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => els.toast.classList.add('hidden'), 2800);
  }

  function setVoiceIcon(on) {
    els.icoVolOn.classList.toggle('hidden', !on);
    els.icoVolOff.classList.toggle('hidden', on);
  }

  function setWakeUi(enabled) {
    state.wakeMode = !!enabled;
    els.btnWake.classList.toggle('active', state.wakeMode);
    els.wakeLabel.textContent = state.wakeMode
      ? tr('Hai Geanz ON', 'Hey Geanz ON')
      : tr('Hai Geanz', 'Hey Geanz');
    if (state.phase === 'idle') {
      els.caption.textContent = state.wakeMode
        ? tr('Menunggu ucapan "Hai Geanz..."', 'Listening for "Hey Geanz..."')
        : tr('Ketuk aku atau nyalakan Hai Geanz', 'Tap orb or enable Hey Geanz');
    }
  }

  function setPhase(phase) {
    state.phase = phase || 'idle';
    const labels = state.lang === 'en' ? {
      idle: ['Ready', state.wakeMode ? 'Listening for "Hey Geanz..."' : 'Tap orb or enable Hey Geanz'],
      listening: [state.wakeMode ? 'Standby' : 'Listening', state.wakeMode ? 'Say "Hey Geanz, ..."' : 'Listening to your voice...'],
      thinking: ['Thinking', 'Planning next action...'],
      executing: ['Working', 'Executing action step...'],
      speaking: ['Speaking', 'Reading response...'],
    } : {
      idle: ['Siap', state.wakeMode ? 'Menunggu ucapan "Hai Geanz..."' : 'Ketuk aku atau nyalakan Hai Geanz'],
      listening: [state.wakeMode ? 'Standby' : 'Dengar', state.wakeMode ? 'Ucapkan "Hai Geanz, ..."' : 'Mendengarkan suaramu...'],
      thinking: ['Berpikir', 'Sedang menyusun jawaban...'],
      executing: ['Bekerja', 'Menjalankan langkah aksi...'],
      speaking: ['Bicara', 'Membacakan jawaban...'],
    };
    const [badge, cap] = labels[state.phase] || (state.lang === 'en' ? ['Ready', 'Ready to help'] : ['Siap', 'Siap membantu']);
    els.phaseBadge.textContent = badge;
    els.phaseBadge.setAttribute('data-phase', state.phase);
    els.caption.textContent = cap;
    els.edge.className = 'ambient-edge ' + (state.phase !== 'idle' ? state.phase : '');
    els.btnMic.classList.toggle('active', state.phase === 'listening');
    if (state.phase === 'idle') {
      els.stepBar.classList.add('hidden');
    }
  }

  // XSS-Safe Rich Markdown Renderer into pure DOM nodes
  function renderRichText(container, rawText) {
    const text = String(rawText || '').replace(/\r\n/g, '\n');
    const lines = text.split('\n');
    let i = 0;
    let ul = null;

    const flushList = () => {
      if (ul) {
        container.appendChild(ul);
        ul = null;
      }
    };

    const appendInline = (parent, line) => {
      const tokenRe = /(\*\*[^*]+\*\*|`[^`]+`|https?:\/\/[^\s)]+)/g;
      let last = 0;
      let m;
      while ((m = tokenRe.exec(line)) !== null) {
        if (m.index > last) {
          parent.appendChild(document.createTextNode(line.slice(last, m.index)));
        }
        const tok = m[0];
        if (tok.startsWith('**') && tok.endsWith('**')) {
          const strong = document.createElement('strong');
          strong.textContent = tok.slice(2, -2);
          parent.appendChild(strong);
        } else if (tok.startsWith('`') && tok.endsWith('`')) {
          const code = document.createElement('code');
          code.className = 'md-inline-code';
          code.textContent = tok.slice(1, -1);
          parent.appendChild(code);
        } else if (tok.startsWith('http://') || tok.startsWith('https://')) {
          const a = document.createElement('a');
          a.className = 'md-link';
          a.href = '#';
          a.textContent = tok;
          a.addEventListener('click', (ev) => {
            ev.preventDefault();
            if (bridge && bridge.openExternalUrl) bridge.openExternalUrl(tok);
          });
          parent.appendChild(a);
        }
        last = tokenRe.lastIndex;
      }
      if (last < line.length) {
        parent.appendChild(document.createTextNode(line.slice(last)));
      }
    };

    while (i < lines.length) {
      const line = lines[i];
      if (line.trim().startsWith('```')) {
        flushList();
        const lang = line.trim().slice(3).trim() || 'kode';
        const codeLines = [];
        i++;
        while (i < lines.length && !lines[i].trim().startsWith('```')) {
          codeLines.push(lines[i]);
          i++;
        }
        const codeStr = codeLines.join('\n');
        const card = document.createElement('div');
        card.className = 'code-card';
        const head = document.createElement('div');
        head.className = 'code-head';
        const lbl = document.createElement('span');
        lbl.textContent = lang;
        const copyBtn = document.createElement('button');
        copyBtn.type = 'button';
        copyBtn.className = 'code-copy-btn';
        copyBtn.textContent = 'Salin';
        copyBtn.addEventListener('click', () => {
          if (bridge && bridge.copyText) bridge.copyText(codeStr);
          copyBtn.textContent = 'Tersalin!';
          setTimeout(() => { copyBtn.textContent = 'Salin'; }, 1400);
        });
        head.appendChild(lbl);
        head.appendChild(copyBtn);
        const pre = document.createElement('pre');
        pre.textContent = codeStr;
        card.appendChild(head);
        card.appendChild(pre);
        container.appendChild(card);
        i++;
        continue;
      }

      if (/^#{1,3}\s+/.test(line.trim())) {
        flushList();
        const h = document.createElement('h3');
        appendInline(h, line.trim().replace(/^#{1,3}\s+/, ''));
        container.appendChild(h);
        i++;
        continue;
      }

      if (/^(?:[-*•]|\d+\.)\s+/.test(line.trim())) {
        if (!ul) ul = document.createElement('ul');
        const li = document.createElement('li');
        appendInline(li, line.trim().replace(/^(?:[-*•]|\d+\.)\s+/, ''));
        ul.appendChild(li);
        i++;
        continue;
      }

      flushList();
      if (line.trim()) {
        const p = document.createElement('p');
        appendInline(p, line);
        container.appendChild(p);
      }
      i++;
    }
    flushList();
  }

  function buildAssistantActions(content, headRow) {
    let actions = headRow.querySelector('.msg-mini-actions');
    if (actions) actions.remove();
    actions = document.createElement('div');
    actions.className = 'msg-mini-actions';

    const speakBtn = document.createElement('button');
    speakBtn.type = 'button';
    speakBtn.className = 'mini-pill-btn';
    speakBtn.textContent = tr('Dengar', 'Listen');
    speakBtn.addEventListener('click', () => {
      if (bridge && bridge.replaySpeech) bridge.replaySpeech(content || '');
    });

    const copyBtn = document.createElement('button');
    copyBtn.type = 'button';
    copyBtn.className = 'mini-pill-btn';
    copyBtn.textContent = tr('Salin', 'Copy');
    copyBtn.addEventListener('click', () => {
      if (bridge && bridge.copyText) bridge.copyText(content || '');
      copyBtn.textContent = tr('Disalin', 'Copied');
      setTimeout(() => { copyBtn.textContent = tr('Salin', 'Copy'); }, 1200);
    });

    actions.appendChild(speakBtn);
    actions.appendChild(copyBtn);
    headRow.appendChild(actions);
  }

  function appendSuggestionsRow(containerDiv, suggestions) {
    if (!containerDiv) return;
    const prevRow = containerDiv.querySelector('.msg-suggestions');
    if (prevRow) prevRow.remove();
    if (!Array.isArray(suggestions) || !suggestions.length) return;
    const row = document.createElement('div');
    row.className = 'msg-suggestions';
    suggestions.forEach((s) => {
      if (!s || !s.label || !s.command) return;
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'suggest-pill';
      btn.textContent = s.label;
      btn.addEventListener('click', () => submitCommand(s.command));
      row.appendChild(btn);
    });
    if (row.childNodes.length) containerDiv.appendChild(row);
  }

  function appendMessage(role, content, metaText, suggestions) {
    const div = document.createElement('div');
    div.className = 'msg ' + (role === 'user' ? 'user' : 'assistant');
    const head = document.createElement('div');
    head.className = 'msg-head';
    if (metaText) {
      const m = document.createElement('div');
      m.className = 'msg-meta';
      m.textContent = metaText;
      head.appendChild(m);
    }
    if (role !== 'user') {
      buildAssistantActions(content, head);
    }
    if (head.childNodes.length) div.appendChild(head);

    const body = document.createElement('div');
    body.className = 'md-body';
    if (role === 'user') {
      body.textContent = content || '';
    } else {
      renderRichText(body, content || '');
    }
    div.appendChild(body);
    if (role !== 'user' && Array.isArray(suggestions) && suggestions.length) {
      appendSuggestionsRow(div, suggestions);
    }
    els.feed.appendChild(div);
    els.feed.scrollTop = els.feed.scrollHeight;
    return { div, head, body };
  }

  function clearStreamBubble() {
    if (state.streamBubble && state.streamBubble.parentNode) {
      state.streamBubble.parentNode.removeChild(state.streamBubble);
    }
    state.streamBubble = null;
    state.streamHead = null;
    state.streamBody = null;
    state.streamMeta = null;
  }

  function renderShizukuState(code, label, ready) {
    if (!els.shizukuText) return;
    els.shizukuText.className = 'pc-status ' + (ready ? 'ok' : (code === 'not_installed' ? 'err' : ''));
    els.shizukuText.textContent = label || 'Status Shizuku tidak diketahui';
    if (els.btnShizuku) {
      els.btnShizuku.textContent = ready ? 'Aktif' : (code === 'stopped' ? 'Buka Shizuku' : 'Izinkan');
    }
  }

  function renderFullControlStatus(c) {
    if (!c) return;
    if (els.permA11yText) {
      els.permA11yText.className = 'pc-status ' + (c.accessibility ? 'ok' : '');
      els.permA11yText.textContent = c.accessibility ? 'Aktif Penuh (Baca & Ketuk UI)' : 'Belum Aktif — Tap Atur';
      if (els.btnPermA11y) els.btnPermA11y.textContent = c.accessibility ? 'Aktif' : 'Aktifkan';
    }
    if (els.permNotifText) {
      els.permNotifText.className = 'pc-status ' + (c.notifications ? 'ok' : '');
      els.permNotifText.textContent = c.notifications ? 'Aktif Penuh (Baca & Balas)' : 'Belum Aktif — Tap Atur';
      if (els.btnPermNotif) els.btnPermNotif.textContent = c.notifications ? 'Aktif' : 'Aktifkan';
    }
    if (els.permSysText) {
      const allOk = !!c.writeSettings && !!c.usageStats && !!c.allFiles;
      els.permSysText.className = 'pc-status ' + (allOk ? 'ok' : '');
      els.permSysText.textContent = `Terang: ${c.writeSettings ? 'OK' : 'Belum'} · Stat: ${c.usageStats ? 'OK' : 'Belum'} · File: ${c.allFiles ? 'OK' : 'Belum'}`;
    }
    if (els.liveAgentText) {
      const active = !!c.liveAgentActive;
      const overlayOk = !!c.overlayGranted;
      els.liveAgentText.className = 'pc-status ' + (active && overlayOk ? 'ok' : '');
      els.liveAgentText.textContent = active
        ? (overlayOk ? 'Aktif Penuh (Orb + Notif + Wake)' : 'Aktif di Notif (Aktifkan Izin Orb Mengambang)')
        : 'Nonaktif — Aktifkan agar jalan di layar app lain';
      if (els.btnLiveToggle) els.btnLiveToggle.textContent = active ? 'Matikan Live' : 'Nyalakan Live';
      if (els.btnLiveOverlay) els.btnLiveOverlay.textContent = overlayOk ? 'Orb Aktif' : 'Izin Orb';
    }
    if (els.turboVisionText) {
      const projOn = !!c.projectionActive;
      els.turboVisionText.className = 'pc-status ' + (projOn ? 'ok' : '');
      els.turboVisionText.textContent = projOn
        ? 'Aktif 30fps GPU (~1MB RAM · Siap MLBB)'
        : 'Nonaktif — Aktifkan untuk main game super cepat';
      if (els.btnTurboVision) els.btnTurboVision.textContent = projOn ? 'Matikan' : 'Aktifkan';
    }
    renderShizukuState(c.shizukuCode, c.shizukuLabel, !!c.shizukuReady);
  }

  function renderProactiveBanner(p) {
    if (!els.proactiveCard || !p || !p.hasSuggestion || state.proactiveDismissed) {
      if (els.proactiveCard) els.proactiveCard.classList.add('hidden');
      return;
    }
    els.proactiveTitle.textContent = p.title || 'Inisiatif GEANZ';
    els.proactiveReason.textContent = p.reason || '';
    els.btnProPrimary.textContent = p.primaryLabel || 'Jalankan';
    els.btnProSecondary.textContent = p.secondaryLabel || 'Briefing AI';
    state.proPrimaryCmd = p.primaryCommand || '';
    state.proSecondaryCmd = p.secondaryCommand || '';
    els.proactiveCard.classList.remove('hidden');
  }

  function renderTelemetry(t) {
    if (!t) return;
    els.bat.textContent = `${t.batteryPct ?? '--'}%`;
    els.ram.textContent = `${t.ramAvailMb ?? '--'}M`;
    els.disk.textContent = `${t.storageAvailGb ?? '--'}G`;
    els.net.textContent = t.network || '--';
  }

  function renderMemories(list) {
    const items = Array.isArray(list) ? list : [];
    els.memCount.textContent = String(items.length);
    els.memList.innerHTML = '';
    if (!items.length) {
      const empty = document.createElement('div');
      empty.className = 'mem-time';
      empty.textContent = 'Belum ada catatan tersimpan.';
      els.memList.appendChild(empty);
      return;
    }
    items.forEach((m) => {
      const card = document.createElement('div');
      card.className = 'mem-item';
      const left = document.createElement('div');
      const txt = document.createElement('div');
      txt.className = 'mem-body';
      txt.textContent = m.content || '';
      const tm = document.createElement('div');
      tm.className = 'mem-time';
      tm.textContent = m.created_at || '';
      if (m.tags) {
        const badge = document.createElement('span');
        badge.className = 'mem-tag-badge';
        badge.textContent = m.tags;
        tm.appendChild(badge);
      }
      left.appendChild(txt);
      left.appendChild(tm);

      const del = document.createElement('button');
      del.className = 'mem-del';
      del.type = 'button';
      del.textContent = '✕';
      del.addEventListener('click', () => {
        if (!bridge) return;
        const updated = JSON.parse(bridge.deleteMemory(m.id));
        renderMemories(updated);
      });
      card.appendChild(left);
      card.appendChild(del);
      els.memList.appendChild(card);
    });
  }

  function applyConfig(cfg) {
    if (!cfg) return;
    const nm = cfg.assistant_name || 'GEANZ';
    els.title.textContent = `${nm} Assistant`;
    state.voiceReply = cfg.voice_reply !== false;
    setVoiceIcon(state.voiceReply);
    setWakeUi(!!cfg.wake_mode);
    els.cfgName.value = nm;
    if (els.cfgTtsVoice && cfg.tts_voice) els.cfgTtsVoice.value = cfg.tts_voice;
    els.cfgVoice.checked = state.voiceReply;
    els.cfgGemini.value = cfg.gemini_key || '';
    els.cfgOpenaiKey.value = cfg.openai_key || '';
    els.cfgOpenaiBase.value = cfg.openai_base || 'https://openrouter.ai/api/v1';
    els.cfgOpenaiModel.value = cfg.openai_model || 'nvidia/nemotron-3.5-super-vl:free';
    if (els.cfgMaxSteps) els.cfgMaxSteps.value = String(cfg.agent_max_steps || 100);
    els.cfgRemoteEn.checked = !!cfg.remote_enabled;
    els.cfgRemoteUrl.value = cfg.remote_url || '';
    if (els.cfgRemoteTlsPin) els.cfgRemoteTlsPin.value = cfg.remote_tls_pin || '';
    els.cfgRemotePin.value = cfg.remote_pin || '';

    applyAppearance(
      cfg.ui_theme || 'classic',
      cfg.ui_accent || '',
      cfg.ui_accent2 || '',
      cfg.ui_warmth !== undefined ? cfg.ui_warmth : 0,
      true
    );

    const engineReady = !!(cfg.gemini_key || cfg.openai_key);
    const hasGemini = !!cfg.gemini_key;
    els.sub.textContent = hasGemini
      ? tr('Gemini Neural · Suara Gadis & Shizuku', 'Gemini Neural · Shizuku + Rust Core')
      : (engineReady
          ? tr('OpenRouter AI · Suara Neural Siap', 'OpenRouter AI · Neural Voice Ready')
          : tr('Isi API Key di Tab Setelan', 'Add API Key in Settings'));
  }

  function loadOverview() {
    if (!bridge) return;
    try {
      const ov = JSON.parse(bridge.getOverviewJson());
      if (ov.safeTopDp !== undefined) applySafeInsets(ov.safeTopDp, ov.safeBottomDp);
      applyConfig(ov.config);
      renderTelemetry(ov.telemetry);
      renderMemories(ov.memories);
      renderShizukuState(ov.shizukuCode, ov.shizukuLabel, ov.shizukuCode === 'ready' || ov.shizukuCode === 'authorized');
      if (ov.controls) renderFullControlStatus(ov.controls);
      if (ov.proactive) renderProactiveBanner(ov.proactive);
      const appVer = ov.versionName ? `v${ov.versionName}` : 'v6.9.7';
      els.feed.innerHTML = '';
      const logs = Array.isArray(ov.logs) ? ov.logs : [];
      if (!logs.length) {
        appendMessage('assistant',
          `Halo! Aku **GEANZ ${appVer}** — sekarang dengan **Otak Super Proaktif**, **Cache Cleaner Otomatis**, & **Agen Otonom 100 Langkah**:\n- **Otak Super & Briefing AI** (analisa prinsip dasar, radar kondisi HP & memori Mem0)\n- **Agen Kontrol HP 100 Langkah** (\`ShizukuUiTree\` + \`StorageStats\` + koordinat spasial \`rx/ry\`)\n- **Koneksi PC HTTPS Pinning** (\`Cari IP Laptop\` otomatis LAN/Hotspot/USB), **Suara Neural Gadis/Ardi**, & **Riset Web Live**`,
          `GEANZ ${appVer}`);
      } else {
        logs.forEach((l) => appendMessage(l.role, l.content, l.role === 'assistant' ? (l.tool || 'GEANZ') : 'Kamu'));
      }
    } catch (e) {
      showToast('Gagal memuat data awal');
    }
  }

  function submitCommand(rawText) {
    const text = (rawText || '').trim();
    if (!text && !state.pendingImageBase64) return;
    if (!bridge || state.sending) return;

    state.sending = true;
    state.squish = 1;
    const disp = state.pendingImageBase64
      ? (text ? `${text} [+${tr('Foto', 'Image')}]` : tr('[Analisa Foto]', '[Image Analysis]'))
      : text;
    appendMessage('user', disp, tr('Kamu', 'You'));
    els.input.value = '';

    const b64 = state.pendingImageBase64;
    const mime = state.pendingImageMime;
    clearPendingVision();
    bridge.sendCommand(text, state.voiceReply, state.mode, b64, mime);
  }

  function clearPendingVision() {
    state.pendingImageBase64 = '';
    els.visionThumb.src = '';
    els.visionBar.classList.add('hidden');
  }

  qsa('.tab-btn').forEach((btn) => {
    btn.addEventListener('click', () => {
      const target = btn.dataset.tab;
      qsa('.tab-btn').forEach((b) => b.classList.toggle('active', b === btn));
      qsa('.tab-panel').forEach((p) => p.classList.toggle('active', p.id === `tab-${target}`));
    });
  });

  qsa('.mode-chip').forEach((btn) => {
    btn.addEventListener('click', () => {
      state.mode = btn.dataset.mode;
      qsa('.mode-chip').forEach((b) => b.classList.toggle('active', b === btn));
      const names = {
        auto: 'Mode Pintar HP aktif',
        super: 'Otak Super aktif (First-Principles & Proaktif)',
        research: 'Mode Riset Web Live aktif',
        remote: 'Mode Kendali PC aktif',
        godmode: 'Godmode Council aktif (Tier Frontier + Verification Gate)',
      };
      showToast(names[state.mode] || 'Mode diubah');
    });
  });

  if (els.btnProPrimary) {
    els.btnProPrimary.addEventListener('click', () => {
      if (state.proPrimaryCmd) submitCommand(state.proPrimaryCmd);
    });
  }
  if (els.btnProSecondary) {
    els.btnProSecondary.addEventListener('click', () => {
      if (state.proSecondaryCmd) submitCommand(state.proSecondaryCmd);
    });
  }
  if (els.btnProDismiss) {
    els.btnProDismiss.addEventListener('click', () => {
      state.proactiveDismissed = true;
      els.proactiveCard.classList.add('hidden');
    });
  }

  qsa('.quick-chip').forEach((btn) => {
    btn.addEventListener('click', () => submitCommand(btn.dataset.cmd));
  });

  els.btnCollapse.addEventListener('click', () => {
    state.heroCompact = !state.heroCompact;
    els.heroCard.classList.toggle('compact', state.heroCompact);
  });

  els.form.addEventListener('submit', (e) => {
    e.preventDefault();
    submitCommand(els.input.value);
  });

  function toggleMic() {
    state.squish = 1.2;
    if (!bridge) return;
    if (state.hdRecording && bridge.toggleHdRecording) {
      if (!state.sending) {
        state.sending = true;
        const created = appendMessage('user', '[Perintah Suara HD]', 'Kamu');
        state.pendingHdBubble = created.div;
      }
      bridge.toggleHdRecording(state.voiceReply, state.mode);
      return;
    }
    if (state.phase === 'listening') bridge.stopListening();
    else if (state.phase === 'speaking') bridge.stopSpeaking();
    else bridge.startListening();
  }
  els.btnMic.addEventListener('click', toggleMic);
  if (els.btnHdMic) {
    els.btnHdMic.addEventListener('click', () => {
      state.squish = 1.2;
      if (!bridge || state.sending) return;
      if (state.hdRecording) {
        state.sending = true;
        const created = appendMessage('user', '[Perintah Suara HD]', 'Kamu');
        state.pendingHdBubble = created.div;
      }
      bridge.toggleHdRecording(state.voiceReply, state.mode);
    });
  }
  if (els.btnStopAgent) {
    els.btnStopAgent.addEventListener('click', () => {
      state.sending = false;
      state.pendingHdBubble = null;
      els.stepBar.classList.add('hidden');
      setPhase('idle');
      if (state.streamBody) {
        const cur = state.streamBody.querySelector('.stream-cursor');
        if (cur) cur.remove();
        state.streamBubble = null;
        state.streamHead = null;
        state.streamBody = null;
      }
      if (bridge && bridge.stopAgent) bridge.stopAgent();
    });
  }
  if (els.btnPermA11y) els.btnPermA11y.addEventListener('click', () => bridge && bridge.openPermission('accessibility'));
  if (els.btnPermNotif) els.btnPermNotif.addEventListener('click', () => bridge && bridge.openPermission('notifications'));
  if (els.btnPermWrite) els.btnPermWrite.addEventListener('click', () => bridge && bridge.openPermission('write_settings'));
  if (els.btnPermUsage) els.btnPermUsage.addEventListener('click', () => bridge && bridge.openPermission('usage'));
  if (els.btnPermFiles) els.btnPermFiles.addEventListener('click', () => bridge && bridge.openPermission('files'));
  if (els.btnTestVoice) {
    els.btnTestVoice.addEventListener('click', () => {
      if (!bridge || !els.cfgTtsVoice) return;
      showToast('Memutar contoh suara neural...');
      bridge.previewVoice(els.cfgTtsVoice.value);
    });
  }
  if (els.btnShizuku) {
    els.btnShizuku.addEventListener('click', () => bridge && bridge.requestShizukuPermission());
  }
  if (els.btnLiveToggle) {
    els.btnLiveToggle.addEventListener('click', () => {
      if (!bridge || !bridge.toggleLiveAgent) return;
      bridge.toggleLiveAgent();
    });
  }
  if (els.btnLiveOverlay) {
    els.btnLiveOverlay.addEventListener('click', () => bridge && bridge.openPermission('overlay'));
  }
  if (els.btnLiveAutoGrant) {
    els.btnLiveAutoGrant.addEventListener('click', () => {
      if (!bridge || !bridge.autoGrantLiveControl) return;
      showToast('Mengaktifkan izin live & aksesibilitas via Shizuku...');
      bridge.autoGrantLiveControl(true);
    });
  }
  if (els.btnTurboVision) {
    els.btnTurboVision.addEventListener('click', () => {
      if (!bridge || !bridge.toggleTurboVision) return;
      bridge.toggleTurboVision();
    });
  }
  els.canvas.addEventListener('click', (ev) => {
    const rect = els.canvas.getBoundingClientRect();
    state.lookX = ((ev.clientX - rect.left) / rect.width - 0.5) * 2;
    state.lookY = ((ev.clientY - rect.top) / rect.height - 0.5) * 2;
    toggleMic();
  });

  els.btnWake.addEventListener('click', () => bridge && bridge.setWakeMode(!state.wakeMode));

  if (els.btnThemeCycle) {
    els.btnThemeCycle.addEventListener('click', () => {
      const idx = THEME_ORDER.indexOf(state.theme);
      const nextId = THEME_ORDER[(idx + 1) % THEME_ORDER.length];
      applyAppearance(nextId, '', '', state.warmth, true);
      schedulePersistAppearance(true);
      const preset = THEME_PRESETS[nextId];
      showToast(`Tema: ${preset ? preset.name : nextId}`);
    });
  }

  if (els.btnMode1Classic) {
    els.btnMode1Classic.addEventListener('click', () => {
      applyAppearance('classic', '', '', state.warmth, true);
      schedulePersistAppearance(true);
      showToast('Mode 1 · Klasik aktif');
    });
  }

  if (els.btnMode2Pro) {
    els.btnMode2Pro.addEventListener('click', () => {
      const targetPro = state.lastProTheme && state.lastProTheme !== 'classic' ? state.lastProTheme : 'obsidian';
      applyAppearance(targetPro, '', '', state.warmth, true);
      schedulePersistAppearance(true);
      const p = THEME_PRESETS[targetPro];
      showToast(`${p ? p.name : 'Mode 2 · Pro'} aktif`);
    });
  }

  if (els.themePresetGrid) {
    qsa('.theme-preset-btn').forEach((btn) => {
      btn.addEventListener('click', () => {
        const nextId = btn.dataset.themeId || 'classic';
        applyAppearance(nextId, '', '', state.warmth, true);
        schedulePersistAppearance(true);
      });
    });
  }

  if (els.swatchStrip) {
    qsa('.swatch-dot').forEach((sw) => {
      sw.addEventListener('click', () => {
        applyAppearance(state.theme, sw.dataset.a1, sw.dataset.a2, state.warmth, true);
        schedulePersistAppearance(true);
      });
    });
  }

  if (els.cfgAccent1) {
    els.cfgAccent1.addEventListener('input', () => {
      applyAppearance(state.theme, els.cfgAccent1.value, state.accent2 || els.cfgAccent2.value, state.warmth, false);
      schedulePersistAppearance(false);
    });
  }

  if (els.cfgAccent2) {
    els.cfgAccent2.addEventListener('input', () => {
      applyAppearance(state.theme, state.accent1 || els.cfgAccent1.value, els.cfgAccent2.value, state.warmth, false);
      schedulePersistAppearance(false);
    });
  }

  if (els.btnResetTheme) {
    els.btnResetTheme.addEventListener('click', () => {
      applyAppearance(state.theme, '', '', 0, true);
      schedulePersistAppearance(true);
      showToast('Warna tema dikembalikan ke setelan bawaan');
    });
  }

  if (els.cfgWarmth) {
    els.cfgWarmth.addEventListener('input', () => {
      applyAppearance(state.theme, state.accent1, state.accent2, els.cfgWarmth.value, false);
      schedulePersistAppearance(false);
    });
  }

  els.btnVoice.addEventListener('click', () => {
    state.voiceReply = !state.voiceReply;
    setVoiceIcon(state.voiceReply);
    els.cfgVoice.checked = state.voiceReply;
    if (!state.voiceReply && bridge) bridge.stopSpeaking();
    if (bridge) bridge.saveConfigJson(JSON.stringify({ voice_reply: state.voiceReply }));
  });

  els.btnCamera.addEventListener('click', () => bridge && bridge.captureCamera());
  els.btnVision.addEventListener('click', () => bridge && bridge.pickImage());
  els.btnClearVision.addEventListener('click', clearPendingVision);
  els.btnDefaultAssist.addEventListener('click', () => bridge && bridge.openDefaultAssistantSettings());

  els.btnDiscoverPc.addEventListener('click', () => {
    if (!bridge) return;
    els.pcStatus.className = 'pc-status';
    els.pcStatus.textContent = 'Memindai jaringan Wi-Fi/Hotspot port 8795...';
    bridge.autoDiscoverPc();
  });

  els.btnTestPc.addEventListener('click', () => {
    if (!bridge) return;
    els.pcStatus.className = 'pc-status';
    els.pcStatus.textContent = 'Menguji koneksi TLS ke laptop...';
    const url = els.cfgRemoteUrl.value.trim();
    const pin = els.cfgRemoteTlsPin ? els.cfgRemoteTlsPin.value.trim() : '';
    if (typeof bridge.testPcConnectionWithPin === 'function') {
      bridge.testPcConnectionWithPin(url, pin);
    } else {
      bridge.testPcConnection(url);
    }
  });

  els.btnAddMem.addEventListener('click', () => {
    const val = els.memInput.value.trim();
    if (!val || !bridge) return;
    const updated = JSON.parse(bridge.addMemory(val, 'manual'));
    els.memInput.value = '';
    renderMemories(updated);
    showToast('Catatan disimpan');
  });

  els.btnSaveCfg.addEventListener('click', () => {
    if (!bridge) return;
    const patch = {
      assistant_name: els.cfgName.value.trim(),
      tts_voice: els.cfgTtsVoice ? els.cfgTtsVoice.value : 'id-ID-GadisNeural',
      voice_reply: els.cfgVoice.checked,
      gemini_key: els.cfgGemini.value.trim(),
      openai_key: els.cfgOpenaiKey.value.trim(),
      openai_base: els.cfgOpenaiBase.value.trim(),
      openai_model: els.cfgOpenaiModel.value.trim(),
      agent_max_steps: Math.max(10, Math.min(200, parseInt(els.cfgMaxSteps ? els.cfgMaxSteps.value : '100', 10) || 100)),
      remote_enabled: els.cfgRemoteEn.checked,
      remote_url: els.cfgRemoteUrl.value.trim(),
      remote_tls_pin: els.cfgRemoteTlsPin ? els.cfgRemoteTlsPin.value.trim() : '',
      remote_pin: els.cfgRemotePin.value.trim(),
      ui_theme: state.theme,
      ui_accent: state.accent1,
      ui_accent2: state.accent2,
      ui_warmth: state.warmth,
    };
    const res = JSON.parse(bridge.saveConfigJson(JSON.stringify(patch)));
    applyConfig(res.config);
    showToast('Semua setelan tersimpan');
  });

  els.btnClearChat.addEventListener('click', () => {
    if (!bridge) return;
    bridge.clearChatHistory();
    if (els.btnLangToggle) {
    els.btnLangToggle.addEventListener('click', () => {
      applyLanguage(state.lang === 'id' ? 'en' : 'id');
      showToast(state.lang === 'en' ? 'Language: English' : 'Bahasa: Indonesia');
    });
  }

  applyLanguage(state.lang);
  loadOverview();
    showToast('Riwayat chat dibersihkan');
  });

  window.GeanzApp = {
    onInsets(topDp, bottomDp) {
      applySafeInsets(topDp, bottomDp);
    },
    onAudioLevel(lvl) {
      state.audioLevel = Math.max(0, Math.min(1, Number(lvl) || 0));
    },
    onNativeEvent(name, payload) {
      if (name === 'phase') {
        setPhase(payload.phase);
      } else if (name === 'agentStep') {
        els.stepBar.classList.remove('hidden');
        els.stepText.textContent = payload.text || 'Bekerja...';
      } else if (name === 'wakeState') {
        setWakeUi(!!payload.enabled);
        showToast(payload.enabled ? 'Hai Geanz aktif!' : 'Hai Geanz dimatikan');
      } else if (name === 'interim') {
        const t = (payload.text || '').trim();
        els.interimBar.classList.toggle('hidden', !t);
        if (t) els.interimText.textContent = t;
      } else if (name === 'hdRecordingState') {
        state.hdRecording = !!payload.recording;
        if (els.btnHdMic) els.btnHdMic.classList.toggle('recording', state.hdRecording);
      } else if (name === 'hdRecordingAborted') {
        state.sending = false;
        state.hdRecording = false;
        if (els.btnHdMic) els.btnHdMic.classList.remove('recording');
        if (state.pendingHdBubble && state.pendingHdBubble.parentNode) {
          state.pendingHdBubble.parentNode.removeChild(state.pendingHdBubble);
        }
        state.pendingHdBubble = null;
      } else if (name === 'shizukuState') {
        renderShizukuState(payload.code, payload.label, !!payload.ready);
      } else if (name === 'controlStatus') {
        renderFullControlStatus(payload);
      } else if (name === 'proactiveBanner') {
        renderProactiveBanner(payload);
      } else if (name === 'memoriesUpdated') {
        if (payload.memories) renderMemories(payload.memories);
      } else if (name === 'refreshOverview') {
        if (!state.sending) loadOverview();
      } else if (name === 'streamStart') {
        els.stepBar.classList.add('hidden');
        clearStreamBubble();
        const created = appendMessage('assistant', payload.text || '', payload.engine || 'Gemini');
        state.streamBubble = created.div;
        state.streamHead = created.head;
        state.streamBody = created.body;
        const cur = document.createElement('span');
        cur.className = 'stream-cursor';
        state.streamBody.appendChild(cur);
        els.feed.scrollTop = els.feed.scrollHeight;
      } else if (name === 'streamChunk') {
        if (state.streamBody) {
          state.streamBody.innerHTML = '';
          renderRichText(state.streamBody, payload.text || '');
          const cur = document.createElement('span');
          cur.className = 'stream-cursor';
          state.streamBody.appendChild(cur);
          els.feed.scrollTop = els.feed.scrollHeight;
        }
      } else if (name === 'voiceTranscript') {
        const t = (payload.text || '').trim();
        els.interimBar.classList.add('hidden');
        if (t) submitCommand(t);
      } else if (name === 'commandResult') {
        state.sending = false;
        state.pendingHdBubble = null;
        els.stepBar.classList.add('hidden');
        if (payload.cancelled) {
          if (state.streamBody) {
            const cur = state.streamBody.querySelector('.stream-cursor');
            if (cur) cur.remove();
          }
          state.streamBubble = null;
          state.streamHead = null;
          state.streamBody = null;
          return;
        }
        const replyText = payload.reply || '';
        const baseEng = payload.engine || 'GEANZ';
        const engText = payload.skillLabel && payload.skillName && payload.skillName !== 'CASUAL_BANTER'
          ? `${baseEng} · Skill: ${payload.skillLabel}`
          : baseEng;
        const suggs = Array.isArray(payload.suggestions) ? payload.suggestions : [];
        if (payload.streamed && state.streamBubble && state.streamBody) {
          state.streamBody.innerHTML = '';
          renderRichText(state.streamBody, replyText);
          if (state.streamHead) {
            const meta = state.streamHead.querySelector('.msg-meta');
            if (meta) meta.textContent = engText;
            buildAssistantActions(replyText, state.streamHead);
          }
          appendSuggestionsRow(state.streamBubble, suggs);
          state.streamBubble = null;
          state.streamHead = null;
          state.streamBody = null;
          els.feed.scrollTop = els.feed.scrollHeight;
        } else {
          clearStreamBubble();
          appendMessage('assistant', replyText, engText, suggs);
        }
        if (payload.memories) renderMemories(payload.memories);
      } else if (name === 'visionReady') {
        state.pendingImageBase64 = payload.base64 || '';
        state.pendingImageMime = payload.mime || 'image/jpeg';
        els.visionThumb.src = payload.preview || '';
        els.visionBar.classList.remove('hidden');
        showToast('Foto siap! Tulis pertanyaan lalu kirim');
      } else if (name === 'pcStatus') {
        if (payload.ok && payload.url && els.cfgRemoteUrl) {
          els.cfgRemoteUrl.value = payload.url;
        }
        els.pcStatus.className = 'pc-status ' + (payload.ok ? 'ok' : 'err');
        els.pcStatus.textContent = payload.ok
          ? `Terhubung TLS Terpin ke Laptop (${payload.url})!`
          : `Gagal (${payload.url || 'URL kosong'}): ${payload.error || 'Pastikan GEANZ LAN Bridge HTTPS aktif & PIN TLS cocok.'}`;
      } else if (name === 'pcDiscovered') {
        if (payload.ok && payload.url) {
          els.cfgRemoteUrl.value = payload.url;
          els.pcStatus.className = 'pc-status ok';
          els.pcStatus.textContent = `Ditemukan otomatis (HTTPS terverifikasi): ${payload.url}`;
          showToast('IP Laptop ditemukan');
        } else {
          els.pcStatus.className = 'pc-status err';
          els.pcStatus.textContent = payload.error || 'Laptop belum ditemukan atau SHA-256 TLS Pin belum diisi.';
        }
      } else if (name === 'toast') {
        showToast(payload.msg || '');
      }
    },
  };

  // Flagship GEANZ Kinetic Precision Core (60fps-capable Holographic Gyroscope & G Emblem — NO doll)
  const ctx = els.canvas.getContext('2d');
  let tick = 0;
  let coreTimer = null;

  function scheduleNextCoreFrame() {
    if (document.hidden || coreTimer !== null) return;
    const activeAnim = state.phase !== 'idle' || state.squish > 0.02 || state.audioLevel > 0.03;
    const delay = activeAnim ? 30 : 65;
    coreTimer = setTimeout(() => {
      coreTimer = null;
      if (!document.hidden) requestAnimationFrame(drawNeuralCore);
    }, delay);
  }

  function drawGeometricG(c, accent1, accent2) {
    c.save();
    const s = 0.62;
    c.scale(s, s);
    c.translate(-53.5, -54);

    const gTop = c.createLinearGradient(28, 28, 76, 66);
    gTop.addColorStop(0, '#FFFFFF');
    gTop.addColorStop(0.55, '#E0F2FE');
    gTop.addColorStop(1, accent1);
    c.fillStyle = gTop;
    c.beginPath();
    c.moveTo(73.4, 37.8);
    c.bezierCurveTo(69.0, 31.2, 61.7, 27.5, 53.5, 27.5);
    c.bezierCurveTo(37.8, 27.5, 27.5, 38.0, 27.5, 54.0);
    c.bezierCurveTo(27.5, 58.2, 28.2, 62.0, 29.5, 65.4);
    c.lineTo(39.7, 59.7);
    c.bezierCurveTo(38.7, 57.9, 38.2, 56.0, 38.2, 54.0);
    c.bezierCurveTo(38.2, 44.2, 44.0, 37.7, 53.5, 37.7);
    c.bezierCurveTo(58.6, 37.7, 62.6, 39.7, 65.2, 43.2);
    c.closePath();
    c.fill();

    const gBot = c.createLinearGradient(32, 48, 80, 82);
    gBot.addColorStop(0, accent1);
    gBot.addColorStop(1, accent2);
    c.fillStyle = gBot;
    c.beginPath();
    c.moveTo(31.6, 69.8);
    c.bezierCurveTo(35.8, 76.6, 43.4, 80.5, 53.5, 80.5);
    c.bezierCurveTo(65.8, 80.5, 75.2, 74.2, 78.6, 62.4);
    c.lineTo(79.4, 51.4);
    c.lineTo(54.8, 51.4);
    c.lineTo(50.8, 60.6);
    c.lineTo(68.3, 60.6);
    c.bezierCurveTo(66.0, 67.2, 60.4, 70.3, 53.5, 70.3);
    c.bezierCurveTo(47.4, 70.3, 43.0, 67.8, 40.8, 64.1);
    c.closePath();
    c.fill();
    c.restore();
  }

  function drawNeuralCore() {
    if (document.hidden) return;
    const preset = THEME_PRESETS[state.theme] || THEME_PRESETS.classic;
    const baseA1 = state.accent1 || preset.a1;
    const baseA2 = state.accent2 || preset.a2;

    let coreCol = baseA1;
    let ringCol = baseA2;
    if (state.phase === 'listening') { coreCol = '#10B981'; ringCol = '#38BDF8'; }
    else if (state.phase === 'thinking') { coreCol = '#818CF8'; ringCol = baseA1; }
    else if (state.phase === 'executing') { coreCol = '#F59E0B'; ringCol = baseA1; }
    else if (state.phase === 'speaking') { coreCol = baseA1; ringCol = '#10B981'; }

    const [r1, g1, b1] = hexToRgb(coreCol);
    const [r2, g2, b2] = hexToRgb(ringCol);
    const col1 = (a) => `rgba(${r1}, ${g1}, ${b1}, ${a})`;
    const col2 = (a) => `rgba(${r2}, ${g2}, ${b2}, ${a})`;

    const activeAnim = state.phase !== 'idle' || state.squish > 0.02 || state.audioLevel > 0.03;
    const step = activeAnim ? 0.065 : 0.028;
    tick += step;
    const pulse = state.audioLevel * 12 + state.squish * 8;
    state.squish *= 0.84;
    state.lookX *= 0.94;
    state.lookY *= 0.94;
    state.audioLevel *= 0.86;

    const w = els.canvas.width;
    const h = els.canvas.height;
    const cx = w / 2;
    const cy = h / 2;
    ctx.clearRect(0, 0, w, h);

    // Subtle atmospheric telemetry halo
    const halo = ctx.createRadialGradient(cx, cy, 8, cx, cy, 88 + pulse);
    halo.addColorStop(0, col1(preset.isLight ? 0.20 : 0.28));
    halo.addColorStop(0.6, col2(0.08));
    halo.addColorStop(1, col1(0));
    ctx.fillStyle = halo;
    ctx.beginPath();
    ctx.arc(cx, cy, 92, 0, Math.PI * 2);
    ctx.fill();

    // 36 Perimeter chronometer precision ticks
    ctx.lineCap = 'round';
    for (let i = 0; i < 36; i++) {
      const ang = (i / 36) * Math.PI * 2 + tick * 0.08;
      const major = i % 3 === 0;
      const rIn = major ? 69 : 73;
      const wave = activeAnim ? Math.max(0, Math.sin(tick * 3 + i * 0.5)) * (4 + pulse * 0.45) : 0;
      const rOut = 77 + wave;
      ctx.strokeStyle = major ? col1(0.65) : col2(0.28);
      ctx.lineWidth = major ? 2.2 : 1.3;
      ctx.beginPath();
      ctx.moveTo(cx + Math.cos(ang) * rIn, cy + Math.sin(ang) * rIn);
      ctx.lineTo(cx + Math.cos(ang) * rOut, cy + Math.sin(ang) * rOut);
      ctx.stroke();
    }

    // Counter-rotating dual gyroscope arcs
    ctx.save();
    ctx.translate(cx, cy);
    ctx.strokeStyle = col1(0.85);
    ctx.lineWidth = 2.6;
    ctx.beginPath();
    ctx.arc(0, 0, 56 + pulse * 0.35, tick, tick + Math.PI * 1.25);
    ctx.stroke();

    ctx.strokeStyle = col2(0.55);
    ctx.lineWidth = 1.8;
    ctx.beginPath();
    ctx.arc(0, 0, 48 + pulse * 0.22, -tick * 1.35, -tick * 1.35 + Math.PI * 1.1);
    ctx.stroke();

    // Inner anodized obsidian precision medallion + kinetic G mark
    const lens = ctx.createRadialGradient(-8, -10, 4, 0, 0, 38);
    lens.addColorStop(0, '#162442');
    lens.addColorStop(1, '#070C17');
    ctx.fillStyle = lens;
    ctx.beginPath();
    ctx.arc(0, 0, 36 + pulse * 0.14, 0, Math.PI * 2);
    ctx.fill();

    ctx.strokeStyle = col1(0.55);
    ctx.lineWidth = 1.6;
    ctx.stroke();

    drawGeometricG(ctx, coreCol, ringCol);
    ctx.restore();
    scheduleNextCoreFrame();
  }

  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) requestAnimationFrame(drawNeuralCore);
  });

  if (els.btnLangToggle) {
    els.btnLangToggle.addEventListener('click', () => {
      applyLanguage(state.lang === 'id' ? 'en' : 'id');
      showToast(state.lang === 'en' ? 'Language: English' : 'Bahasa: Indonesia');
    });
  }

  applyLanguage(state.lang);
  loadOverview();
  setInterval(() => {
    if (!document.hidden && bridge) {
      try { renderTelemetry(JSON.parse(bridge.getTelemetryJson())); } catch (_) {}
    }
  }, 12000);
  requestAnimationFrame(drawNeuralCore);
})();
