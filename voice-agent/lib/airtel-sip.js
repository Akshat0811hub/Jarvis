import OpenAI from 'openai';
import { waitUntil } from '@vercel/functions';
import WebSocket from 'ws';
import { issue, phone } from './input.js';
import { createCallTools, instructions } from './realtime.js';

const sessionPattern = /^live_[\w-]{1,180}$/;
const terminal = new Set(['completed', 'failed', 'busy', 'no_answer', 'canceled', 'voice_disconnected']);

function numberFromHeader(headers, name) {
  if (!Array.isArray(headers)) return '';
  const header = headers.find(item => item?.name?.toLowerCase() === name);
  const user = String(header?.value || '').match(/\b(?:sips?|tel):([+\d]+)(?:[@;>\s]|$)/i)?.[1] || '';
  return phone(/^\d{10}$/.test(user) ? '+91' + user : user);
}

export function createAirtelSip(cfg, db, providers, { client: supplied, connect } = {}) {
  const client = supplied || ((cfg.phoneIn || cfg.phoneOut) ? new OpenAI({
    apiKey: cfg.ai.key, webhookSecret: cfg.airtel.webhook, maxRetries: 0, timeout: 10000,
  }) : null);

  function sessionConfig(call, handler) {
    return {
      type: 'live', model: cfg.airtel.model, store: false,
      audio: { output: { voice: cfg.ai.voice } },
      input: [{
        type: 'message', role: 'developer',
        content: [{ type: 'input_text', text: 'Start speaking once the call is connected. Say you are the AI assistant for ' + cfg.owner + ', then give the caller time to respond.' }],
      }],
      instructions: 'Identify yourself as an AI assistant. Use the caller’s English, Hindi or Hinglish, keeping replies brief. Delegate requests for actions, do-not-call requests, and call notes to the backend. Only claim a tool action succeeded after it returns success.',
      delegation: {
        type: 'responses',
        responses: {
          model: cfg.airtel.delegationModel, instructions: instructions(cfg, call),
          tools: handler.tools, tool_choice: 'auto', parallel_tool_calls: false, store: false,
        },
      },
    };
  }

  function monitor(call, sessionId, handler) {
    const url = 'wss://api.openai.com/v1/live/sessions/' + encodeURIComponent(sessionId) + '/attach';
    const options = { headers: { Authorization: 'Bearer ' + cfg.ai.key }, handshakeTimeout: 7000, maxPayload: 1024 * 1024 };
    const socket = connect ? connect(url, options) : new WebSocket(url, options);
    const responseTools = new Map();
    const responseByDelegation = new Map();
    const seenCalls = new Set();
    let finished = false;
    let answered = false;
    let tail = Promise.resolve();
    const send = event => {
      if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(event));
    };
    const setStatus = status => db.updateIf('calls', call.id, row => !terminal.has(row.status), { status });

    return new Promise(resolve => {
      const deadline = setTimeout(() => finish(answered ? 'completed' : 'no_answer', true), Math.min(cfg.timeout, 240) * 1000);
      deadline.unref();
      function finish(status, hangup = false) {
        if (finished) return;
        finished = true;
        clearTimeout(deadline);
        const stop = hangup ? client.live.sessions.hangup(sessionId).catch(() => null) : Promise.resolve();
        tail.catch(() => {}).then(async () => {
          await Promise.all([setStatus(status), stop]);
        }).catch(() => console.error('Unable to persist the Airtel call status.')).finally(() => {
          if (socket.readyState < WebSocket.CLOSING) socket.close();
          resolve();
        });
      }

      async function handle(event) {
        if (event.type === 'transport.ringing' && !answered) await setStatus('ringing');
        if (event.type === 'transport.answered') {
          answered = true;
          await setStatus('in_progress');
        }
        if (event.type !== 'response.event') return;
        const item = event.event;
        if (item?.type === 'response.created' && item.response?.id) {
          responseByDelegation.set(event.delegation_id, item.response.id);
        }
        const responseId = item?.response_id || responseByDelegation.get(event.delegation_id);
        if (item?.type === 'response.output_item.done' && item.item?.type === 'function_call' &&
            responseId && item.item.call_id && !seenCalls.has(item.item.call_id)) {
          seenCalls.add(item.item.call_id);
          const pending = responseTools.get(responseId) || [];
          pending.push(item.item);
          responseTools.set(responseId, pending);
        }
        if (item?.type === 'response.completed' && item.response?.id) {
          const pending = responseTools.get(item.response.id);
          responseTools.delete(item.response.id);
          if (!pending?.length) return;
          for (const tool of pending) {
            let result;
            try {
              result = await handler.run(tool.name, JSON.parse(tool.arguments));
            } catch (error) {
              result = { error: error.status ? error.message : 'The requested action could not be completed.' };
            }
            send({ type: 'response.item.create', item: {
              type: 'function_call_output', call_id: tool.call_id, output: JSON.stringify(result),
            } });
          }
          send({ type: 'response.create' });
        }
      }

      socket.on('message', message => {
        if (finished) return;
        let event;
        try { event = JSON.parse(message.toString()); } catch { return; }
        if (event.type === 'transport.failed') return finish('failed');
        if (event.type === 'session.closed') return finish(answered ? 'completed' : 'no_answer');
        tail = tail.then(() => handle(event)).catch(() => finish('voice_disconnected', true));
      });
      socket.on('error', () => finish('voice_disconnected', true));
      socket.on('close', () => finish('voice_disconnected', true));
    });
  }

  function attach(call, sessionId, handler) {
    const work = Promise.resolve().then(() => monitor(call, sessionId, handler)).catch(async () => {
      await client.live.sessions.hangup(sessionId).catch(() => {});
      await db.updateIf('calls', call.id, row => !terminal.has(row.status), { status: 'voice_disconnected' });
    }).catch(() => console.error('Unable to attach to the Airtel voice session.'));
    if (cfg.vercel) waitUntil(work);
  }

  return {
    async incoming(raw, headers) {
      if (!cfg.phoneIn || !client || !raw) throw issue('Airtel inbound SIP is disabled.', 403);
      let event;
      try {
        event = await client.webhooks.unwrap(raw.toString('utf8'), headers, cfg.airtel.webhook);
      } catch {
        throw issue('Invalid OpenAI webhook signature.', 403);
      }
      if (event.type !== 'live.transport.incoming' || event.data?.type !== 'sip') return;
      const { session_id: sessionId, sip_headers: sipHeaders } = event.data;
      if (!sessionPattern.test(sessionId || '')) throw issue('Invalid SIP session.');
      if (numberFromHeader(sipHeaders, 'to') !== cfg.airtel.number) {
        await client.live.sessions.reject(sessionId, { status_code: 404 }).catch(() => {});
        return;
      }
      const call = await db.insert('calls', 'airtel-' + sessionId, {
        channel: 'phone', direction: 'inbound', number: numberFromHeader(sipHeaders, 'from'),
        providerId: sessionId, status: 'queued',
      });
      if (!call) return;
      try {
        const handler = await createCallTools({ cfg, db, providers, call });
        await client.live.sessions.accept(sessionId, { session: sessionConfig(call, handler) });
        attach(call, sessionId, handler);
      } catch {
        await db.updateIf('calls', call.id, row => row.status === 'queued', { status: 'provider_unconfirmed' });
        throw issue('The Airtel SIP call could not be accepted. Check OpenAI call activity.', 502);
      }
    },
    async outbound(call) {
      if (!cfg.phoneOut || !client) throw issue('Airtel has not provisioned outbound SIP for your number.', 409);
      let handler;
      let created;
      try {
        handler = await createCallTools({ cfg, db, providers, call });
        created = await client.live.create({
          session: sessionConfig(call, handler),
          transport: {
            type: 'sip', destination: call.number,
            trunk: {
              provider_url: cfg.airtel.host, caller_number: cfg.airtel.number,
              auth: { type: 'digest', username: cfg.airtel.username, password: cfg.airtel.password },
            },
          },
        });
      } catch {
        throw issue('Could not start the Airtel call. Check OpenAI call activity before retrying.', 502);
      }
      const sessionId = created.session?.id;
      if (!sessionPattern.test(sessionId || '')) throw issue('No Airtel SIP session was returned.', 502);
      attach(call, sessionId, handler);
      return sessionId;
    },
  };
}
