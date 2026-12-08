const STATES = {
  lan: {
    phoneBadge: ['LOCKED • LIVE', 'badge-teal'],
    laptopBadge: ['ONLINE', 'badge-teal'],
    linkLabel: 'AES-256-GCM • LAN (192.168.x.x)',
    active: true,
    phoneDetail: 'Connected via LAN. Locked-screen battery checks and phone-to-watch alerts reply in <150ms.',
    laptopDetail: 'Kestrel :8443 bound to active session. Ready for remote commands & signed OTA.'
  },
  tailscale: {
    phoneBadge: ['LOCKED • VPN', 'badge-teal'],
    laptopBadge: ['ONLINE', 'badge-teal'],
    linkLabel: 'AES-256-GCM • TAILSCALE (100.64.x.x)',
    active: true,
    phoneDetail: 'Mobile data detected — MeshClient prioritized Tailscale route automatically.',
    laptopDetail: 'Private CGNAT mesh verified. Public internet IPs remain strictly blocked.'
  },
  reconnecting: {
    phoneBadge: ['RECONNECTING', 'badge-amber'],
    laptopBadge: ['WAITING', 'badge-amber'],
    linkLabel: 'BOUNDED BACKOFF (2s → 30s)',
    active: false,
    phoneDetail: 'Single service-owned reconnect loop waiting for Wi-Fi / Tailscale route recovery.',
    laptopDetail: 'Non-sensitive notifications queued (15 min expiry, stable alertId deduplication).'
  },
  paused: {
    phoneBadge: ['PAUSED', 'badge-amber'],
    laptopBadge: ['LOCAL ONLY', 'badge-amber'],
    linkLabel: 'PAUSED BY OWNER',
    active: false,
    phoneDetail: 'Auto-reconnect respects manual Pause until owner resumes.',
    laptopDetail: 'Local Ollama AI and desktop commands remain available.'
  },
  lockdown: {
    phoneBadge: ['LOCKDOWN', 'badge-red'],
    laptopBadge: ['LOCKDOWN', 'badge-red'],
    linkLabel: 'SESSIONS REVOKED • OWNER AUTH REQUIRED',
    active: false,
    phoneDetail: 'Persisted Emergency Lockdown blocks reconnect, pairing, and OTA until Android Keyguard verification.',
    laptopDetail: 'Persisted DPAPI Lockdown blocks all remote sessions until Windows Hello / PIN verification.'
  }
};

const SUGGESTIONS = [
  'Jarvis, laptop ki battery kitni hai?',
  'Jarvis, mere laptop par VS Code kholo.',
  'Jarvis, start coding routine chalao.',
  'Jarvis, next slide karo.',
  'Jarvis, mera phone kahan hai?',
  'Jarvis, lockdown.'
];

const ROUTINES = {
  start_coding: [
    '1. [app.open] Open VS Code on Windows Laptop',
    '2. [app.open] Open GitHub in browser',
    '3. [system.status] Report laptop battery & free disk'
  ],
  morning_brief: [
    '1. [system.battery] Check laptop battery % & charging state',
    '2. [system.storage] Check free space on C:',
    '3. [system.network] Verify LAN & Tailscale endpoints'
  ],
  wrap_up: [
    '1. [system.battery] End-of-day battery report',
    '2. [system.storage] Storage summary',
    '3. [device.lock] Lock Windows — [PAUSED: Explicit Approval Required]'
  ]
};

document.querySelectorAll('.state-pill').forEach(btn => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.state-pill').forEach(b => b.classList.remove('active'));
    btn.classList.add('active');
    const cfg = STATES[btn.dataset.state];
    const pb = document.getElementById('phone-badge');
    const lb = document.getElementById('laptop-badge');
    pb.textContent = cfg.phoneBadge[0];
    pb.className = `badge ${cfg.phoneBadge[1]}`;
    lb.textContent = cfg.laptopBadge[0];
    lb.className = `badge ${cfg.laptopBadge[1]}`;
    document.getElementById('link-label').textContent = cfg.linkLabel;
    document.getElementById('link-track').className = cfg.active ? 'link-track active' : 'link-track';
    document.getElementById('phone-detail').textContent = cfg.phoneDetail;
    document.getElementById('laptop-detail').textContent = cfg.laptopDetail;
  });
});

const autoRow = document.getElementById('autocomplete-row');
const cmdInput = document.getElementById('cmd-input');
const out = document.getElementById('console-out');
const targetSelect = document.getElementById('target-select');

function renderSuggestions(filter = '') {
  autoRow.innerHTML = '';
  const q = filter.trim().toLowerCase();
  SUGGESTIONS.filter(s => !q || s.toLowerCase().includes(q)).slice(0, 5).forEach(s => {
    const b = document.createElement('button');
    b.className = 'chip-btn';
    b.textContent = s;
    b.addEventListener('click', () => {
      cmdInput.value = s;
      runPreview();
    });
    autoRow.appendChild(b);
  });
}

function runPreview() {
  const text = cmdInput.value.trim();
  if (!text) return;
  const low = text.toLowerCase();
  const target = targetSelect.value;
  let action = 'ai.chat';
  let category = 'CategoryA_Basic';
  if (low.includes('lockdown')) { action = 'security.lockdown'; category = 'CategoryD_SensitiveActions'; }
  else if (low.includes('battery')) { action = 'system.battery'; }
  else if (low.includes('vscode') || low.includes('vs code') || low.includes('chrome')) { action = 'app.open'; category = 'CategoryB_DeviceOperations'; }
  else if (low.includes('slide')) { action = 'presentation.control'; category = 'CategoryB_DeviceOperations'; }
  else if (low.includes('kahan') || low.includes('locate')) { action = 'location.get'; category = 'CategoryC_PersonalInformation'; }
  else if (low.includes('start coding')) { action = 'routine.start_coding'; category = 'CategoryB_DeviceOperations'; }

  out.textContent =
    `> "${text}"\n` +
    `ROUTED TARGET : ${target}\n` +
    `TYPED ACTION  : ${action}\n` +
    `PERMISSION    : ${category}\n` +
    `TRANSPORT     : ECDH + AES-256-GCM + ECDSA Signed Envelope`;
}

document.getElementById('run-cmd-btn').addEventListener('click', runPreview);
cmdInput.addEventListener('input', () => renderSuggestions(cmdInput.value));
cmdInput.addEventListener('keydown', e => { if (e.key === 'Enter') runPreview(); });

document.querySelectorAll('[data-routine]').forEach(btn => {
  btn.addEventListener('click', () => {
    const id = btn.dataset.routine;
    out.textContent = `[DRY-RUN PREVIEW] Routine: ${id}\n` + ROUTINES[id].join('\n');
  });
});

renderSuggestions();

// Compact mobile navigation toggle (320px / 390px viewports)
const navToggle = document.getElementById('nav-toggle');
const primaryNav = document.getElementById('primary-nav');
if (navToggle && primaryNav) {
  navToggle.addEventListener('click', () => {
    const open = primaryNav.classList.toggle('open');
    navToggle.setAttribute('aria-expanded', String(open));
  });
  primaryNav.querySelectorAll('a').forEach(link => {
    link.addEventListener('click', () => {
      primaryNav.classList.remove('open');
      navToggle.setAttribute('aria-expanded', 'false');
    });
  });
}

// Pull displayed version dynamically from release metadata
fetch('release.json')
  .then(r => (r.ok ? r.json() : null))
  .then(meta => {
    const el = document.getElementById('release-version-label');
    if (meta && meta.versionName && el) {
      el.textContent = `PRIVATE DEVICE CONSOLE • v${meta.versionName} • INTERACTIVE DEMO`;
    }
  })
  .catch(() => {});
