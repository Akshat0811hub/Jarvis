import { createServer } from 'node:http';
import { createHmac, randomBytes, randomUUID } from 'node:crypto';
import { fileURLToPath, pathToFileURL } from 'node:url';
import express from 'express';
import twilioSdk from 'twilio';
import { WebSocketServer } from 'ws';
import { config } from './lib/config.js';
import { openStore } from './lib/store.js';
import { phone, email, str, issue, same } from './lib/input.js';
import { providers, storeWhatsAppInbound, inWhatsAppWindow } from './lib/providers.js';
import { bridgeAudio } from './lib/realtime.js';

const publicDir = fileURLToPath(new URL('./public/', import.meta.url));
const uuidPattern = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const terminal = new Set(['completed', 'failed', 'busy', 'no_answer', 'canceled', 'handoff_requested']);
const emptyTwiML = '<Response/>';
const duration = 7 * 86400000;

function updateStatus(db, id, status) {
  if (!status) return;
  const current = db.get('calls', id);
  if (!current || terminal.has(current.status)) return;
  if (['queued', 'ringing', 'submitted'].includes(status) && current.audioStarted) return;
  db.update('calls', id, { status });
}

function mapStatus(value) {
  const status = String(value || '').toLowerCase().replace(/-/g, '_');
  return ({ answered: 'in_progress', in_progress: 'in_progress', initiated: 'queued',
    cancelled: 'canceled', noanswer: 'no_answer' })[status] ||
    (terminal.has(status) || ['queued', 'ringing'].includes(status) ? status : '');
}

function seedDemo(db) {
  if (!db.insert('settings', 'seeded', {})) return;
  const sample = [
    { name: 'Riya Sharma', number: '+919000000101', email: 'riya@example.com' },
    { name: 'Aman Verma', number: '+919000000102', email: 'aman@example.com' },
    { name: 'Neha Kapoor', number: '+919000000103', email: 'neha@example.com' },
  ];
  const stamp = minutes => new Date(Date.now() - minutes * 60000).toISOString();
  sample.forEach((item, i) => {
    db.put('contacts', item.number, { ...item, phoneConsent: true, whatsappConsent: true, created: stamp(150 - i) });
  });
  db.put('calls', randomUUID(), {
    channel: 'phone', direction: 'inbound', number: sample[0].number, caller: sample[0].name, status: 'completed',
    summary: 'Asked about a new recruitment website and requested a short discovery call.',
    nextStep: 'Send available slots by WhatsApp.', created: stamp(28),
  });
  db.put('calls', randomUUID(), {
    channel: 'whatsapp', direction: 'inbound', number: sample[1].number, caller: sample[1].name, status: 'completed',
    summary: 'Confirmed he received the proposal. He will share feedback by Friday.', created: stamp(74),
  });
  db.put('calls', randomUUID(), {
    channel: 'phone', direction: 'outbound', number: sample[2].number, caller: sample[2].name, status: 'no_answer',
    objective: 'Check availability for tomorrow’s interview.', created: stamp(125),
  });
  storeWhatsAppInbound(db, { id: 'demo-00001', from: sample[0].number, body: 'Hi, can you send a few times for a discovery call?', date: Date.now() - 18 * 60000 });
  db.put('messages', 'demo-email', {
    channel: 'email', direction: 'inbound', recipient: sample[1].email, subject: 'Re: Website proposal',
    body: 'Thanks, Akshat. I’ve received the proposal and will review it this week.', created: stamp(49),
  });
}

export function createDesk(cfg = config(), options = {}) {
  const db = options.db || openStore(cfg.data);
  const integr = options.providers || providers(cfg, db);
  if (!cfg.live) seedDemo(db);
  const app = express();
  const server = createServer(app);
  const wss = new WebSocketServer({ noServer: true, maxPayload: 65536 });
  const tickets = new Map();
  const active = new Set();

  app.disable('x-powered-by');
  app.use((req, res, next) => {
    if (!cfg.live && !['127.0.0.1', 'localhost', '[::1]'].includes(req.hostname)) {
      return next(issue('Use a local address for the demo.', 403));
    }
    res.set({
      'Content-Security-Policy': "default-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
      'X-Content-Type-Options': 'nosniff', 'Referrer-Policy': 'no-referrer', 'Cache-Control': 'no-store',
    });
    next();
  });
  app.use(express.json({ limit: '256kb', verify: (req, res, raw) => { req.rawBody = raw; } }));
  app.use(express.urlencoded({ extended: false, limit: '128kb' }));
  app.get('/health', (req, res) => res.json({ ok: true, mode: cfg.live ? 'live' : 'demo' }));
  app.use('/api', (req, res, next) => {
    if (req.get('x-jarvis-client') !== 'desk') return next(issue('Operator dashboard required.', 403));
    if (cfg.live && !same(req.get('authorization'), 'Bearer ' + cfg.operatorToken)) return next(issue('Enter your operator token.', 401));
    next();
  });

  app.get('/api/state', (req, res) => {
    const contacts = db.list('contacts', 250).map(contact => {
      const permission = db.get('wa-call-permissions', contact.number);
      return { ...contact, whatsappWindow: inWhatsAppWindow(db, contact.number),
        whatsappCalling: Boolean(permission?.expires > Date.now()) };
    });
    res.json({
      mode: cfg.live ? 'live' : 'demo', owner: cfg.owner, business: cfg.business,
      calls: db.list('calls'), messages: db.list('messages'), contacts, appointments: db.list('appointments', 20),
      connections: { phoneIn: cfg.phoneIn, phoneOut: cfg.phoneOut, whatsapp: cfg.whatsapp, whatsappCalls: cfg.whatsappCalls,
        google: integr.connected(), googleSetup: cfg.googleSetup, whatsappProvider: cfg.messaging },
    });
  });

  app.put('/api/contacts', (req, res) => {
    const number = phone(req.body.number);
    const name = str(req.body.name, 100);
    const address = req.body.email ? email(req.body.email) : '';
    if (!number || !name || (req.body.email && !address)) throw issue('Enter a name, an international phone number and a valid optional email.');
    const old = db.get('contacts', number);
    const enabled = req.body.phoneConsent === true;
    res.json(db.put('contacts', number, {
      ...old, number, name, email: address, phoneConsent: enabled, whatsappConsent: req.body.whatsappConsent === true,
      doNotCall: old?.doNotCall && !enabled,
    }));
  });

  app.post('/api/calls', async (req, res) => {
    const { channel, requestId } = req.body;
    const number = phone(req.body.number), objective = str(req.body.objective, 600);
    if (!number || !objective || !['phone', 'whatsapp'].includes(channel) || !uuidPattern.test(requestId || '')) {
      throw issue('Choose a contact, channel and objective.');
    }
    const previous = db.get('calls', requestId);
    if (previous) return res.json(previous);
    const contact = db.get('contacts', number);
    if (!contact || contact.doNotCall || !contact.phoneConsent) throw issue('This contact has no saved permission for automated callbacks.', 409);
    if (cfg.live && channel === 'phone' && !cfg.phoneOut) throw issue('Outbound Exotel calling is disabled or incomplete.', 409);
    if (cfg.live && channel === 'whatsapp') {
      if (!cfg.whatsappCalls) throw issue('WhatsApp Business Calling is not configured.', 409);
      const grant = db.get('wa-call-permissions', number);
      if (!(grant?.expires > Date.now())) throw issue('A valid WhatsApp call permission from this contact is required.', 409);
    }
    const call = db.insert('calls', requestId, {
      channel, direction: 'outbound', number, objective, caller: contact.name, status: 'queued',
    });
    if (!call) return res.json(db.get('calls', requestId));
    if (!cfg.live) {
      return res.status(201).json(db.update('calls', call.id, {
        status: 'completed', summary: 'Simulated call for ' + contact.name + '. Goal: ' + objective,
        nextStep: 'Review before placing a live call.',
      }));
    }
    try {
      const sid = channel === 'phone' ? await integr.phoneCall(call) : await integr.whatsappCall(call);
      db.update('calls', call.id, { providerId: sid });
      updateStatus(db, call.id, 'submitted');
      res.status(201).json(db.get('calls', call.id));
    } catch (error) {
      if (db.get('calls', call.id)?.status === 'queued') updateStatus(db, call.id, 'provider_unconfirmed');
      throw error;
    }
  });

  app.post('/api/demo/inbound', (req, res) => {
    if (cfg.live) throw issue('This endpoint is available in demo mode.', 404);
    const channel = req.body.channel === 'whatsapp' ? 'whatsapp' : 'phone';
    const caller = str(req.body.caller, 100) || 'Demo caller';
    const summary = str(req.body.summary, 500) || 'Requested a callback to discuss a website project.';
    res.status(201).json(db.insert('calls', randomUUID(), {
      channel, direction: 'inbound', number: '+919000000104', caller,
      status: 'completed', summary, nextStep: 'Check availability for a callback.',
    }));
  });

  app.post('/api/messages', async (req, res) => {
    const { channel, requestId } = req.body;
    const text = str(req.body.body, channel === 'email' ? 8000 : 4096);
    const subject = str(req.body.subject, 180);
    const template = str(req.body.template, 100);
    const recipient = channel === 'email' ? email(req.body.to) : phone(req.body.to);
    if (!recipient || !uuidPattern.test(requestId || '') ||
        !(channel === 'email' ? text && subject : channel === 'whatsapp' && (text || template))) {
      throw issue('Enter a valid recipient and the message details.');
    }
    const previous = db.get('messages', requestId);
    if (previous) return res.json(previous);
    const contact = db.get('contacts', recipient);
    if (channel === 'whatsapp' && !contact?.whatsappConsent) throw issue('This contact has no saved WhatsApp opt-in.', 409);
    if (channel === 'whatsapp' && !template && !inWhatsAppWindow(db, recipient)) {
      throw issue('An approved template is needed outside the 24-hour reply window.', 409);
    }
    const message = db.insert('messages', requestId, {
      channel, recipient, subject, body: channel === 'whatsapp' && template ? 'Template · ' + template : text,
      direction: 'outbound', status: 'sending',
    });
    if (!message) return res.json(db.get('messages', requestId));
    try {
      const result = channel === 'email' ?
        await integr.sendEmail({ to: recipient, subject, body: text }) :
        await integr.sendWhatsApp(contact, req.body, inWhatsAppWindow(db, recipient));
      if (!result) throw issue('Provider did not return a message ID. Check provider activity.', 502);
      res.status(201).json(db.update('messages', requestId, { providerId: result, status: cfg.live ? 'submitted' : 'simulated' }));
    } catch (error) {
      db.update('messages', requestId, { status: 'unconfirmed' });
      throw error;
    }
  });

  app.post('/api/inbox/refresh', async (req, res) => {
    const messages = await integr.getInbox();
    for (const message of messages) db.insert('messages', message.id, message);
    res.json({ count: messages.length });
  });
  app.post('/api/google/start', (req, res) => res.json({ url: integr.startOAuth() }));
  app.get('/oauth/google/callback', async (req, res) => {
    await integr.finishOAuth(str(req.query.code, 2048), str(req.query.state, 128));
    res.redirect('/?google=connected');
  });

  app.get('/hooks/meta', (req, res) => {
    if (!cfg.whatsapp || cfg.messaging !== 'meta' || req.query['hub.mode'] !== 'subscribe' ||
        !same(req.query['hub.verify_token'], cfg.meta.verify)) throw issue('Verification failed.', 403);
    res.type('text/plain').send(str(req.query['hub.challenge'], 200));
  });

  app.post('/hooks/meta', (req, res) => {
    if (!cfg.whatsapp || cfg.messaging !== 'meta' || !req.rawBody) throw issue('Webhook unavailable.', 403);
    const signature = 'sha256=' + createHmac('sha256', cfg.meta.secret).update(req.rawBody).digest('hex');
    if (!same(req.get('x-hub-signature-256'), signature)) throw issue('Invalid webhook signature.', 403);
    for (const entry of req.body.entry || []) {
      for (const change of entry.changes || []) {
        if (String(change.value?.metadata?.phone_number_id) !== cfg.meta.phone) continue;
        for (const message of change.value?.messages || []) {
          storeWhatsAppInbound(db, {
            id: message.id, from: '+' + message.from, body: message.text?.body || '[' + str(message.type, 30) + ' message]',
            date: message.timestamp ? Number(message.timestamp) * 1000 : Date.now(),
          });
        }
      }
    }
    res.sendStatus(200);
  });

  function validateTwilio(req, res, next) {
    const signature = req.get('x-twilio-signature');
    if (!cfg.live || !cfg.twilio.token || !cfg.twilio.number || !signature ||
        !twilioSdk.validateRequest(cfg.twilio.token, signature, cfg.origin + req.originalUrl, req.body || {})) {
      return next(issue('Invalid Twilio signature.', 403));
    }
    next();
  }

  app.post('/hooks/twilio/messages', validateTwilio, (req, res) => {
    if (phone(req.body.To) !== cfg.twilio.number) throw issue('Invalid WhatsApp sender.', 403);
    const { Body, ButtonPayload, MessageSid, From, CallPermissionIsPermanent } = req.body;
    const number = phone(From);
    if (cfg.whatsappCalls && Body === 'VOICE_CALL_REQUEST' && number && MessageSid) {
      if (['ACCEPTED', 'REJECTED', 'REVOKED'].includes(ButtonPayload) && db.insert('twilio-events', MessageSid, {})) {
        db.put('wa-call-permissions', number, { expires: ButtonPayload === 'ACCEPTED' ?
          (CallPermissionIsPermanent === 'true' ? Number.MAX_SAFE_INTEGER : Date.now() + duration) : 0 });
      }
    } else if (cfg.whatsapp && cfg.messaging === 'twilio') {
      storeWhatsAppInbound(db, { id: MessageSid, from: From, body: str(Body, 4096) || '[media message]' });
    }
    res.type('text/xml').send(emptyTwiML);
  });

  function twiml(req, res) {
    if (!cfg.whatsappCalls) throw issue('WhatsApp Calling is disabled.', 403);
    const outbound = req.params.id ? db.get('calls', req.params.id) : null;
    if (req.params.id && (!outbound || outbound.channel !== 'whatsapp' || outbound.direction !== 'outbound' ||
        phone(req.body.To) !== outbound.number || phone(req.body.From) !== cfg.twilio.number)) {
      throw issue('Call was not found.', 404);
    }
    if (!outbound && phone(req.body.To) !== cfg.twilio.number) throw issue('Invalid WhatsApp sender.', 403);
    const sid = str(req.body.CallSid, 100);
    if (!sid) throw issue('Missing Twilio call identifier.');
    const now = Date.now();
    for (const [token, ticket] of tickets) if (ticket.expires < now) tickets.delete(token);
    const token = randomBytes(24).toString('hex');
    tickets.set(token, {
      id: outbound?.id || 'twilio-' + sid, sid, number: outbound?.number || phone(req.body.From),
      direction: outbound ? 'outbound' : 'inbound', expires: now + 60000,
    });
    const xml = new twilioSdk.twiml.VoiceResponse();
    xml.connect().stream({ url: cfg.origin.replace(/^https:/, 'wss:') + '/media/twilio/' + token });
    xml.say('Thank you for calling.');
    res.type('text/xml').send(xml.toString());
  }

  app.post('/hooks/twilio/voice', validateTwilio, twiml);
  app.post('/hooks/twilio/voice/:id', validateTwilio, twiml);
  app.post('/hooks/twilio/status/:id', validateTwilio, (req, res) => {
    updateStatus(db, req.params.id, mapStatus(req.body.CallStatus));
    res.sendStatus(204);
  });

  app.post('/hooks/exotel/:token/:id', (req, res) => {
    if (!cfg.phoneOut || !same(req.params.token, cfg.exotel.streamToken)) throw issue('Invalid Exotel callback.', 403);
    updateStatus(db, req.params.id, mapStatus(req.body.Status || req.body.CallStatus || req.body.EventType));
    res.sendStatus(204);
  });

  app.use(express.static(publicDir, { index: 'index.html' }));
  app.use((req, res) => res.status(404).json({ error: 'Route not found.' }));
  app.use((error, req, res, next) => {
    if (res.headersSent) return next(error);
    if (!error.status) console.error('Jarvis request failed', error.name, req.method);
    res.status(error.status || 500).json({
      error: error.status && !('type' in error) ? error.message : 'The request could not be completed.',
    });
  });

  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const [, base, provider, token, id, ...rest] = url.pathname.split('/');
    if (base !== 'media' || rest.length || !token) return socket.destroy();
    const ticket = provider === 'twilio' && cfg.whatsappCalls && tickets.get(token);
    const exotel = provider === 'exotel' && cfg.phoneIn && same(token, cfg.exotel.streamToken) &&
      (!id || (cfg.phoneOut && uuidPattern.test(id) && db.get('calls', id)?.channel === 'phone'));
    if (!exotel && (!ticket || ticket.expires < Date.now() || id)) return socket.destroy();
    if (ticket) tickets.delete(token);

    wss.handleUpgrade(req, socket, head, ws => {
      bridgeAudio({ socket: ws, cfg, db, providers: integr, provider, connect: options.connect,
        identify(start) {
          const sid = str(ticket ? start.callSid : start.call_sid, 100);
          if (!sid || (ticket && sid !== ticket.sid)) return null;
          const key = ticket?.id || id || 'exotel-' + sid;
          if (active.has(key)) return null;
          let call = db.get('calls', key);
          if (call?.audioStarted || (call && terminal.has(call.status))) return null;
          if (!call) {
            call = db.insert('calls', key, {
              channel: ticket ? 'whatsapp' : 'phone', direction: 'inbound',
              number: ticket?.number || phone(start.from), status: 'in_progress',
            });
          }
          active.add(key);
          return db.update('calls', key, { status: 'in_progress', audioStarted: new Date().toISOString(), providerId: sid });
        },
        onClose: id => active.delete(id),
      });
    });
  });

  return { server, db, wss };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const cfg = config();
  const { server } = createDesk(cfg);
  server.listen(cfg.port, cfg.host, () => {
    console.log('Jarvis Voice Desk (' + (cfg.live ? 'live' : 'demo') + ') at http://' + cfg.host + ':' + cfg.port);
  });
}
