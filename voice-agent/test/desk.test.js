import assert from 'node:assert/strict';
import { EventEmitter, once } from 'node:events';
import { createHmac, randomUUID } from 'node:crypto';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import WebSocket from 'ws';
import twilio from 'twilio';
import { createDesk } from '../server.js';
import { config } from '../lib/config.js';
import { providers } from '../lib/providers.js';

const operator = 'o'.repeat(40);
const stream = 'e'.repeat(40);
const number = '+919000000701';
const publicOrigin = 'https://voice.example.com';
const twilioToken = 'test-twilio-token';
const waNumber = '+919000000208';

async function desk(t, env, overrides) {
  const directory = await mkdtemp(join(tmpdir(), 'jarvis-voice-'));
  const cfg = config({ DATA_DIR: directory, ...env });
  const instance = createDesk(cfg, overrides);
  instance.server.listen(0, '127.0.0.1');
  await once(instance.server, 'listening');
  const base = 'http://127.0.0.1:' + instance.server.address().port;
  t.after(async () => {
    for (const ws of instance.wss.clients) ws.terminate();
    await new Promise(resolve => instance.server.close(resolve));
    await new Promise(resolve => instance.wss.close(resolve));
    instance.db.close();
    await rm(directory, { recursive: true, force: true });
  });
  return { ...instance, base, cfg, async api(path, method = 'GET', data, auth = cfg.live) {
    return fetch(base + '/api/' + path, { method,
      headers: { 'X-Jarvis-Client': 'desk', 'Content-Type': 'application/json',
        ...(auth ? { Authorization: 'Bearer ' + operator } : {}) },
      body: data ? JSON.stringify(data) : undefined,
    });
  } };
}

function live(overrides = {}) {
  return { APP_MODE: 'live', OPERATOR_TOKEN: operator, PUBLIC_ORIGIN: publicOrigin, ...overrides };
}

function client() {
  const sock = new EventEmitter();
  sock.readyState = WebSocket.OPEN;
  sock.sent = [];
  sock.send = raw => sock.sent.push(JSON.parse(raw));
  sock.receive = event => sock.emit('message', Buffer.from(JSON.stringify(event)));
  sock.close = () => { sock.readyState = WebSocket.CLOSED; sock.emit('close'); };
  setImmediate(() => sock.emit('open'));
  return sock;
}

async function until(check) {
  for (let i = 0; i < 100; i++) {
    const value = check();
    if (value) return value;
    await new Promise(resolve => setTimeout(resolve, 10));
  }
  throw new Error('Expected event did not arrive.');
}

test('demo calls, consent, messages, request deduplication, and dashboard', async t => {
  const d = await desk(t);
  const data = await (await d.api('state')).json();
  assert.equal(data.mode, 'demo');
  assert.equal(data.calls.length, 3);
  assert.match(await (await fetch(d.base)).text(), /Jarvis Voice Desk/);
  const call = { number, channel: 'phone', objective: 'Confirm interview time.', requestId: randomUUID() };
  assert.equal((await d.api('calls', 'POST', call)).status, 409);
  assert.equal((await d.api('contacts', 'PUT', { number, name: 'Casey', phoneConsent: true, whatsappConsent: true })).status, 200);
  const [first, second] = await Promise.all([d.api('calls', 'POST', call), d.api('calls', 'POST', call)]);
  assert.deepEqual([first.status, second.status].sort(), [200, 201]);
  assert.equal(d.db.get('calls', call.requestId).status, 'completed');
  const message = { channel: 'whatsapp', to: number, body: 'Please confirm.', requestId: randomUUID() };
  assert.equal((await d.api('messages', 'POST', message)).status, 409);
  assert.equal((await d.api('messages', 'POST', { ...message, template: 'appointment_confirmation' })).status, 201);
  assert.equal((await d.api('demo/inbound', 'POST', { caller: 'Morgan' })).status, 201);
});

test('live operator access and signed Meta event deduplication', async t => {
  const d = await desk(t, live({
    META_WHATSAPP_PHONE_ID: '251', META_ACCESS_TOKEN: 'test', META_APP_SECRET: 'demo-app-test',
    META_VERIFY_TOKEN: 'demo-verify',
  }));
  assert.equal((await d.api('state', 'GET', undefined, false)).status, 401);
  assert.equal((await d.api('state')).status, 200);
  assert.equal((await d.api('demo/inbound', 'POST', {})).status, 404);
  const hook = d.base + '/hooks/meta';
  const verified = await fetch(hook + '?hub.mode=subscribe&hub.verify_token=demo-verify&hub.challenge=123');
  assert.equal(await verified.text(), '123');
  const payload = JSON.stringify({ entry: [{ changes: [{ value: {
    metadata: { phone_number_id: '251' }, messages: [{ id: 'wamid.123', from: number.slice(1), text: { body: 'Hello Jarvis.' } }],
  } }] }] });
  const signature = 'sha256=' + createHmac('sha256', d.cfg.meta.secret).update(payload).digest('hex');
  const post = signature => fetch(hook, { method: 'POST', body: payload,
    headers: { 'Content-Type': 'application/json', 'X-Hub-Signature-256': signature } });
  assert.equal((await post('sha256=invalid')).status, 403);
  assert.equal((await post(signature)).status, 200);
  assert.equal((await post(signature)).status, 200);
  assert.equal(d.db.list('messages').length, 1);
  assert.equal(d.db.get('messages', 'wa-wamid.123').body, 'Hello Jarvis.');
});

test('Twilio WhatsApp permission webhook and single-use stream path', async t => {
  let voice;
  const calls = [];
  const fake = {
    connected: () => false,
    whatsappCall: async call => { calls.push(call); return 'CA-outbound'; },
  };
  const d = await desk(t, live({
    OPENAI_API_KEY: 'test-ai', TWILIO_ENABLE_CALLING: 'true',
    TWILIO_ACCOUNT_SID: 'AC-account', TWILIO_AUTH_TOKEN: twilioToken, TWILIO_WHATSAPP_NUMBER: waNumber,
  }), { providers: fake, connect: () => voice = client() });
  await d.api('contacts', 'PUT', { number, name: 'Caller', phoneConsent: true });
  const params = { From: 'whatsapp:' + number, To: 'whatsapp:' + waNumber, Body: 'VOICE_CALL_REQUEST',
    MessageSid: 'SM-001', ButtonPayload: 'ACCEPTED', CallPermissionIsPermanent: 'false' };
  const hook = (path, fields, valid = true) => fetch(d.base + path, {
    method: 'POST',
    body: new URLSearchParams(fields),
    headers: { 'X-Twilio-Signature': valid ? twilio.getExpectedTwilioSignature(twilioToken, publicOrigin + path, fields) : 'invalid' },
  });
  const outbound = { number, channel: 'whatsapp', objective: 'Follow up.', requestId: randomUUID() };
  assert.equal((await d.api('calls', 'POST', outbound)).status, 409);
  assert.equal((await hook('/hooks/twilio/messages', params, false)).status, 403);
  assert.equal((await hook('/hooks/twilio/messages', params)).status, 200);
  assert.equal((await d.api('calls', 'POST', outbound)).status, 201);
  assert.equal(calls.length, 1);

  const response = await hook('/hooks/twilio/voice', { From: params.From, To: params.To, CallSid: 'CA-inbound' });
  assert.equal(response.status, 200);
  const xml = await response.text();
  const path = xml.match(/wss:\/\/voice\.example\.com(\/media\/twilio\/\w+)/)[1];
  const wsRoot = d.base.replace('http:', 'ws:');
  const ws = new WebSocket(wsRoot + path);
  await once(ws, 'open');
  const replay = new WebSocket(wsRoot + path);
  await once(replay, 'error');
  ws.send(JSON.stringify({ event: 'start', streamSid: 'MZ1',
    start: { callSid: 'CA-inbound', mediaFormat: { encoding: 'audio/x-mulaw', sampleRate: 8000, channels: 1 } },
  }));
  await until(() => voice?.sent.length);
  assert.equal(voice.sent[0].session.audio.input.format.type, 'audio/pcmu');
  assert.equal(d.db.get('calls', 'twilio-CA-inbound').direction, 'inbound');
  ws.close();
  await once(ws, 'close');
  await until(() => d.db.get('calls', 'twilio-CA-inbound').audioEnded);
});

test('Exotel PCM bridge registers note, clears playback on interruption and closes the call', async t => {
  let voice;
  const d = await desk(t, live({ EXOTEL_STREAM_TOKEN: stream, OPENAI_API_KEY: 'test-ai' }), { connect: () => voice = client() });
  const ws = new WebSocket(d.base.replace('http:', 'ws:') + '/media/exotel/' + stream + '?sample-rate=24000');
  const output = [];
  ws.on('message', msg => output.push(JSON.parse(msg)));
  await once(ws, 'open');
  const send = fields => ws.send(JSON.stringify(fields));
  send({ event: 'start', stream_sid: 'MZ1', start: {
    call_sid: 'CA-test', from: number, media_format: { sample_rate: '24000' },
  } });
  await until(() => voice?.sent.length);
  assert.equal(voice.sent[0].session.audio.output.format.rate, 24000);
  voice.receive({ type: 'session.updated' });
  send({ event: 'media', media: { payload: 'AAA=' } });
  await until(() => voice.sent.some(event => event.type === 'input_audio_buffer.append'));
  voice.receive({ type: 'response.output_audio.delta', item_id: 'item-1', content_index: 0,
    delta: Buffer.alloc(4800).toString('base64') });
  const mark = await until(() => output.find(event => event.event === 'mark'));
  send({ event: 'mark', mark: mark.mark });
  voice.receive({ type: 'response.output_audio.delta', item_id: 'item-1', content_index: 0,
    delta: Buffer.alloc(4800).toString('base64') });
  await until(() => output.filter(event => event.event === 'mark').length === 2);
  voice.receive({ type: 'input_audio_buffer.speech_started' });
  await until(() => output.some(event => event.event === 'clear'));
  assert.equal(voice.sent.find(event => event.type === 'conversation.item.truncate').audio_end_ms, 100);
  const tool = { type: 'function_call', name: 'save_call_note', call_id: 'tool-1',
    arguments: JSON.stringify({ name: 'Test caller', summary: 'Requested a demo.', next_step: 'Arrange a callback.' }),
  };
  voice.receive({ type: 'response.done', response: { status: 'cancelled', output: [tool] } });
  assert.equal(d.db.get('calls', 'exotel-CA-test').summary, undefined);
  voice.receive({ type: 'response.done', response: { status: 'completed', output: [tool] } });
  await until(() => voice.sent.some(event => event.item?.call_id === 'tool-1'));
  assert.equal(d.db.get('calls', 'exotel-CA-test').summary, 'Requested a demo.');
  send({ event: 'stop' });
  await once(ws, 'close');
  assert.equal(d.db.get('calls', 'exotel-CA-test').status, 'completed');
});

test('Google refresh, Gmail compose and booking use provider responses', async t => {
  const d = await desk(t, live({
    GOOGLE_CLIENT_ID: 'test-client', GOOGLE_CLIENT_SECRET: 'test-secret', GOOGLE_REFRESH_TOKEN: 'test-refresh',
  }));
  const google = providers(d.cfg, d.db);
  let free = true;
  const requests = [];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    requests.push({ url, ...options });
    const outputs = {
      'https://oauth2.googleapis.com/token': { access_token: 'test-access', expires_in: 3600 },
      'https://gmail.googleapis.com/gmail/v1/users/me/messages/send': { id: 'gmail-out' },
      'https://www.googleapis.com/calendar/v3/freeBusy': {
        calendars: { primary: { busy: free ? [] : [{ start: '2030-01-01', end: '2030-01-02' }] } },
      },
      'https://www.googleapis.com/calendar/v3/calendars/primary/events': { id: 'event-saved' },
    };
    assert.ok(Object.hasOwn(outputs, url), 'unexpected Google URL ' + url);
    return Response.json(outputs[url]);
  });
  assert.equal(await google.sendEmail({ to: 'guest@example.com', subject: 'Confirm meeting', body: 'Hello!' }), 'gmail-out');
  const mail = JSON.parse(requests[1].body);
  assert.match(Buffer.from(mail.raw, 'base64url').toString(), /^To: guest@example\.com\r\nSubject:/);
  assert.equal(requests[1].headers.Authorization, 'Bearer test-access');
  const first = await google.book('2030-01-01T15:00:00.000Z', '2030-01-01T15:30:00.000Z', 'Discovery call', 'booking1');
  assert.equal(first.providerId, 'event-saved');
  const repeated = await google.book(first.start, first.end, 'Discovery call', 'booking1');
  assert.deepEqual(first, repeated);
  free = false;
  await assert.rejects(google.book(first.start, first.end, 'Busy', 'booking2'), /already busy/);
  assert.equal(requests.filter(request => request.url.endsWith('/events')).length, 1);
  assert.equal(requests.filter(request => request.url.endsWith('/token')).length, 1);
});
test('browser voice authenticates, accepts one ticket, and relays microphone audio', async t => {
  let model;
  const d = await desk(t, live({ AI_GATEWAY_API_KEY: 'mock' }), {
    browserConnect: () => {
      model = client();
      model.bufferedAmount = 0;
      return model;
    },
  });
  const route = d.base + '/api/browser-voice';
  function issueTicket(origin, auth) {
    return fetch(route, { method: 'POST', headers: {
      Origin: origin, 'X-Jarvis-Client': 'desk', ...(auth ? { Authorization: 'Bearer ' + operator } : {}),
    } });
  }
  assert.equal((await issueTicket(publicOrigin, false)).status, 401);
  assert.equal((await issueTicket('https://other.example', true)).status, 403);
  const pack = await (await issueTicket(publicOrigin, true)).json();
  const url = d.base.replace('http:', 'ws:') + pack.path;
  const ws = new WebSocket(url, 'jarvis.' + pack.ticket, { origin: publicOrigin });
  const outputs = [];
  ws.on('message', (data, binary) => outputs.push(binary ? data : JSON.parse(data.toString())));
  await once(ws, 'open');
  await until(() => model?.sent.length);
  assert.equal(model.sent[0].type, 'session-update');
  model.receive({ type: 'session-updated' });
  await until(() => outputs.find(item => item.type === 'ready'));
  ws.send(Buffer.alloc(1920));
  await until(() => model.sent.find(event => event.type === 'input-audio-append'));
  model.receive({ type: 'audio-delta', itemId: 'voice-1', delta: Buffer.alloc(1920).toString('base64') });
  await until(() => outputs.find(item => Buffer.isBuffer(item)));
  model.receive({ type: 'speech-started' });
  await until(() => outputs.find(item => item.type === 'clear'));
  const replay = new WebSocket(url, 'jarvis.' + pack.ticket, { origin: publicOrigin });
  await once(replay, 'error');
  ws.close();
  await once(ws, 'close');
  assert.equal(d.db.list('calls').length, 0);
});
