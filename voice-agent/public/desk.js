import { browserVoice } from './browser-voice.js';

const $ = id => document.getElementById(id);
let state;
let noticeTimeout;
let lastRefresh = 0;
let token = sessionStorage.getItem('jarvis-operator') || '';
const sections = { overview: 'Overview', calls: 'Calls', inbox: 'Inbox', contacts: 'Contacts', settings: 'Connections' };
const labels = { phone: 'Phone', whatsapp: 'WhatsApp', email: 'Email', inbound: 'Incoming', outbound: 'Outgoing' };
const states = {
  completed: 'Completed', failed: 'Failed', busy: 'Busy', no_answer: 'No answer', canceled: 'Canceled',
  in_progress: 'In progress', submitted: 'Submitted', queued: 'Queued', ringing: 'Ringing',
  simulated: 'Simulated', provider_unconfirmed: 'Check provider', unconfirmed: 'Check provider',
  handoff_requested: 'Transfer requested', voice_unavailable: 'Voice unavailable',
  voice_disconnected: 'Voice disconnected', stream_disconnected: 'Stream disconnected',
};

function tag(name, className, value) {
  const node = document.createElement(name);
  if (className) node.className = className;
  if (value !== undefined) node.textContent = value;
  return node;
}

async function api(path, method = 'GET', body) {
  const headers = { 'X-Jarvis-Client': 'desk' };
  if (token) headers.Authorization = 'Bearer ' + token;
  if (body) headers['Content-Type'] = 'application/json';
  const response = await fetch('/api/' + path, { method, headers, body: body ? JSON.stringify(body) : undefined });
  const result = await response.json();
  if (response.status === 401 && !$('login').open) $('login').showModal();
  if (!response.ok) throw new Error(result.error);
  return result;
}

function notice(text, error = false) {
  const box = $('notice');
  box.classList.toggle('error', error);
  box.textContent = text;
  box.hidden = false;
  clearTimeout(noticeTimeout);
  noticeTimeout = setTimeout(() => { box.hidden = true; }, error ? 11000 : 5500);
}

function route() {
  const key = location.hash.slice(1);
  const active = Object.hasOwn(sections, key) ? key : 'overview';
  for (const id of Object.keys(sections)) $(id).hidden = id !== active;
  document.querySelectorAll('nav a').forEach(link => {
    if (link.hash === '#' + active) link.setAttribute('aria-current', 'page');
    else link.removeAttribute('aria-current');
  });
  $('section-label').textContent = sections[active];
}

function clock(date) {
  return new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(date));
}

function statusTag(value) {
  const color = ['completed', 'simulated', 'Ready'].includes(value) ? 'good' :
    ['no_answer', 'failed', 'provider_unconfirmed', 'unconfirmed'].includes(value) ? 'problem' :
      ['in_progress', 'ringing', 'handoff_requested', 'queued'].includes(value) ? 'pending' : '';
  return tag('span', 'status ' + color, states[value] || value?.replaceAll('_', ' ') || 'Recorded');
}

function icon(channel) {
  const glyph = { phone: '☎', whatsapp: '◉', email: '✉', person: '◎', calendar: '▦' }[channel] || '◴';
  return tag('span', 'row-icon ' + channel, glyph);
}

function row({ subject, info, channel, status, date, action }) {
  const line = tag(action ? 'button' : 'div', 'row');
  if (action) {
    line.type = 'button';
    line.addEventListener('click', action);
  }
  const content = tag('div', 'row-main');
  content.append(tag('strong', null, subject), tag('small', null, info));
  line.append(icon(channel), content);
  if (status || date) {
    const meta = tag('div', 'row-meta');
    if (status) meta.append(statusTag(status));
    if (date) {
      const time = tag('time', null, clock(date));
      time.dateTime = date;
      meta.append(time);
    }
    line.append(meta);
  }
  return line;
}

function showList(id, items, render, empty) {
  $(id).replaceChildren(...(items.length ? items.map(render) : [tag('p', 'empty', empty)]));
}

function contactBy(value) {
  return state.contacts.find(c => c.number === value || c.email === value);
}

function callDetail(call) {
  const detail = tag('dl');
  for (const [name, value] of Object.entries({
    Contact: call.caller || contactBy(call.number)?.name || call.number || 'Unknown caller',
    Channel: labels[call.channel], Direction: labels[call.direction], Status: states[call.status] || call.status,
    Time: clock(call.created), Objective: call.objective, Summary: call.summary, 'Next step': call.nextStep,
    Appointment: call.appointment && clock(call.appointment),
  })) {
    if (value) detail.append(tag('dt', null, name), tag('dd', null, value));
  }
  $('detail-body').replaceChildren(detail);
  $('call-detail').showModal();
}

const callRow = call => row({
  subject: call.caller || contactBy(call.number)?.name || call.number || 'Unknown caller',
  info: labels[call.direction] + ' · ' + labels[call.channel] + (call.summary ? ' · ' + call.summary : ''),
  channel: call.channel, status: call.status, date: call.created, action: () => callDetail(call),
});

function render() {
  $('owner').textContent = state.owner;
  $('initial').textContent = state.owner.slice(0, 1).toUpperCase();
  const live = state.mode === 'live';
  $('mode').replaceChildren(tag('i'), document.createTextNode(live ? 'Live workspace' : 'Demo workspace'));
  $('mode').classList.toggle('live', live);
  $('simulate').hidden = live;
  $('talk-voice').hidden = !state.browserVoice;
  $('metric-calls').textContent = state.calls.length;
  $('metric-inbound').textContent = state.calls.filter(call => call.direction === 'inbound').length;
  $('metric-msg').textContent = state.messages.length;
  showList('recent-calls', state.calls.slice(0, 5), callRow, 'No calls yet.');
  showList('all-calls', state.calls, callRow, 'No calls yet.');
  const { connections: c } = state;
  const connections = [
    ['Airtel phone', (c.airtelNumber || 'Same-number SIP') + ' · ' + (c.phoneIn ? 'Incoming configured' : 'Incoming off') + ' · ' + (c.phoneOut ? 'Outgoing configured' : 'Outgoing off'), 'phone', c.phoneIn || c.phoneOut],
    ['WhatsApp messaging', c.whatsappProvider === 'twilio' ? 'Twilio Messaging' : 'Meta Cloud API', 'whatsapp', c.whatsapp],
    ['WhatsApp calls', 'Twilio Business Calling', 'whatsapp', c.whatsappCalls],
    ['Gmail and Calendar', 'Google Workspace', 'email', c.google],
  ];
  for (const id of ['quick-connections', 'all-connections']) {
    showList(id, connections, ([subject, info, channel, connected]) => row({
      subject, info, channel, status: live ? connected ? 'Ready' : 'Setup needed' : 'Demo',
    }));
  }
  $('google').disabled = !c.googleSetup;
  $('google').textContent = c.google ? 'Reconnect Google' : 'Connect Google';
  $('gmail-refresh').disabled = !c.google;
  showList('message-list', state.messages, item => row({
    subject: item.subject || contactBy(item.recipient)?.name || item.recipient,
    info: labels[item.direction] + ' · ' + item.recipient + ' · ' + item.body,
    channel: item.channel, status: item.status, date: item.created,
  }), 'No messages yet.');
  showList('contact-list', state.contacts, contact => row({
    subject: contact.name || contact.number, channel: 'person',
    info: [contact.number, contact.email, contact.phoneConsent ? 'Callback allowed' : 'Callbacks off',
      contact.whatsappWindow ? 'WhatsApp reply window open' : '', contact.whatsappCalling ? 'WhatsApp calls allowed' : ''].filter(Boolean).join(' · '),
    action: () => {
      const fields = $('contact-form').elements;
      for (const key of ['name', 'email', 'number']) fields.namedItem(key).value = contact[key] || '';
      for (const key of ['phoneConsent', 'whatsappConsent']) fields.namedItem(key).checked = Boolean(contact[key]);
      fields.namedItem('name').focus();
    },
  }), 'Add a contact to place a callback.');

  const select = $('call-contact');
  const chosen = select.value;
  const options = state.contacts.filter(c => c.phoneConsent && !c.doNotCall)
    .map(c => new Option((c.name || c.number) + ' · ' + c.number, c.number));
  select.replaceChildren(new Option('Select a contact', ''), ...options);
  select.value = options.some(option => option.value === chosen) ? chosen : '';
}

async function refresh() {
  state = await api('state');
  lastRefresh = Date.now();
  render();
}

function bindForm(id, save, success, clear) {
  const form = $(id);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    const button = form.querySelector('[type=submit]');
    if (button.disabled) return;
    button.disabled = true;
    try {
      await save(Object.fromEntries(new FormData(form)));
      if (clear) form.reset();
      await refresh();
      notice(success());
    } catch (error) { notice(error.message, true); }
    finally { button.disabled = false; }
  });
}

bindForm('call-form', fields => api('calls', 'POST', { ...fields, requestId: crypto.randomUUID() }),
  () => state.mode === 'demo' ? 'Demo call completed.' : 'Call submitted. Watch the call history for updates.', true);
bindForm('contact-form', fields => api('contacts', 'PUT', {
  ...fields, phoneConsent: fields.phoneConsent === 'on', whatsappConsent: fields.whatsappConsent === 'on',
}), () => 'Contact saved.', false);
bindForm('message-form', async fields => {
  await api('messages', 'POST', { ...fields, requestId: crypto.randomUUID() });
  queueMicrotask(() => setTimeout(messageFields, 0));
}, () => state.mode === 'demo' ? 'Demo message saved.' : 'Message submitted to the provider.', true);

function messageFields() {
  const form = $('message-form');
  const email = $('message-channel').value === 'email';
  $('subject-label').hidden = !email;
  $('template-label').hidden = email;
  $('language-label').hidden = email || state?.connections.whatsappProvider === 'twilio';
  form.elements.subject.required = email;
  form.elements.body.required = email || !form.elements.template.value.trim();
  form.elements.to.placeholder = email ? 'name@example.com' : '+91…';
}
$('message-channel').addEventListener('change', messageFields);
$('message-form').elements.template.addEventListener('input', messageFields);
$('quick-call').addEventListener('click', () => {
  location.hash = 'calls';
  route();
  $('call-contact').focus();
});
$('close-detail').addEventListener('click', () => $('call-detail').close());
$('login-form').addEventListener('submit', async event => {
  event.preventDefault();
  token = new FormData(event.currentTarget).get('token').trim();
  try {
    await refresh();
    sessionStorage.setItem('jarvis-operator', token);
    $('login-error').textContent = '';
    $('login').close();
    $('login-form').reset();
  } catch (error) { $('login-error').textContent = error.message; }
});
$('login').addEventListener('cancel', event => event.preventDefault());

function bindAction(id, action, success) {
  const button = $(id);
  button.addEventListener('click', async () => {
    button.disabled = true;
    try {
      await action();
      if (success) { await refresh(); notice(success); }
    } catch (error) { notice(error.message, true); }
    finally { button.disabled = false; }
  });
}
bindAction('simulate', () => api('demo/inbound', 'POST', {}), 'Incoming demo call recorded.');
bindAction('gmail-refresh', () => api('inbox/refresh', 'POST', {}), 'Gmail inbox refreshed.');
bindAction('google', async () => { location.assign((await api('google/start', 'POST', {})).url); });

function drawWave() {
  const sizes = [12, 16, 21, 12, 28, 37, 25, 47, 27, 57, 84, 62, 106, 116, 79, 148, 126, 83, 60, 104,
    136, 107, 163, 117, 75, 97, 48, 92, 65, 39, 50, 26, 35, 20, 30, 14, 20, 11, 17, 9, 12, 8];
  for (const [i, height] of sizes.entries()) {
    const bar = tag('i');
    bar.style.height = height + 'px';
    bar.style.setProperty('--phase', i % 11);
    $('wave').append(bar);
  }
}
$('preview-voice').addEventListener('click', () => {
  if (!window.speechSynthesis || !window.SpeechSynthesisUtterance) {
    notice('Speech playback is unavailable in this browser.', true);
    return;
  }
  const engine = window.speechSynthesis;
  if (engine.speaking) {
    engine.cancel();
    $('wave').classList.remove('playing');
    return;
  }
  const speech = new SpeechSynthesisUtterance('Hello, I’m ' + (state?.owner || 'your') + '’s AI assistant. How may I help you today?');
  speech.lang = 'en-IN';
  speech.rate = 0.96;
  speech.onstart = () => $('wave').classList.add('playing');
  speech.onend = () => $('wave').classList.remove('playing');
  speech.onerror = () => $('wave').classList.remove('playing');
  engine.speak(speech);
});

browserVoice($('talk-voice'), $('voice-status'), () => api('browser-voice', 'POST', {}),
  active => $('wave').classList.toggle('playing', active));
drawWave();
route();
messageFields();
window.addEventListener('hashchange', route);
refresh().then(messageFields).catch(error => { if (!$('login').open) notice(error.message, true); });
if (new URLSearchParams(location.search).get('google') === 'connected') {
  notice('Google Workspace connected.');
  history.replaceState(null, '', '/#settings');
  route();
}
setInterval(() => {
  if (!state || $('login').open || document.hidden) return;
  const active = state.calls.some(call => ['queued', 'submitted', 'ringing', 'in_progress'].includes(call.status) &&
    Date.now() - Date.parse(call.created) < 5 * 60000);
  if (active || Date.now() - lastRefresh >= 60000) void refresh().catch(() => {});
}, 10000);
