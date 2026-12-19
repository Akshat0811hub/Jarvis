import { gateway } from '@ai-sdk/gateway';
import WebSocket from 'ws';

const audioFormat = { type: 'audio/pcm', rate: 24000 };
const maximumFrame = 4800;
const defaultModel = 'openai/gpt-realtime-mini';

export async function connectBrowserVoice() {
  const model = gateway.experimental_realtime(process.env.BROWSER_VOICE_MODEL || defaultModel);
  const config = await model.getServerWebSocketConfig({ intent: 'conversation' });
  return new WebSocket(config.url, { headers: config.headers, handshakeTimeout: 8000, maxPayload: 262144 });
}

export function bridgeBrowserVoice(socket, cfg, connect = connectBrowserVoice) {
  let agent;
  let ready = false;
  let closed = false;
  let startedAt = 0;
  let totalAudioBytes = 0;
  let latestAudioItem;
  let lastPlayed = 0;
  let discarded;
  const sendClient = (value, binary = false) => {
    if (socket.readyState === WebSocket.OPEN) socket.send(binary ? value : JSON.stringify(value));
  };
  const sendAgent = event => {
    if (agent?.readyState === WebSocket.OPEN) agent.send(JSON.stringify(event));
  };

  const finish = (message, error = false) => {
    if (closed) return;
    closed = true;
    clearTimeout(deadline);
    clearTimeout(startup);
    if (message) sendClient({ type: error ? 'error' : 'ended', message });
    socket.close(1000);
    if (agent && agent.readyState < WebSocket.CLOSING) agent.close();
  };
  const startup = setTimeout(() => finish('Voice could not connect. Try again in a moment.', true), 12000);
  const deadline = setTimeout(() => finish('Voice session ended. Start a new session to continue.'), cfg.timeout * 1000);
  startup.unref();
  deadline.unref();

  socket.on('close', () => finish());
  socket.on('error', () => finish());
  socket.on('message', (data, binary) => {
    if (!ready || closed) return;
    if (binary) {
      if (data.length < 2 || data.length % 2 || data.length > maximumFrame) return;
      totalAudioBytes += data.length;
      // PCM16 mono at 24 kHz, with allowance for a burst after network jitter.
      if (totalAudioBytes > (Date.now() - startedAt) * 50 + 96000 || agent.bufferedAmount > 128000) {
        return finish('The microphone stream could not keep up. Reconnect and try again.', true);
      }
      sendAgent({ type: 'input-audio-append', audio: data.toString('base64') });
      return;
    }
    try {
      const event = JSON.parse(data.toString());
      if (event.type === 'played' && event.item === latestAudioItem &&
          Number.isInteger(event.ms) && event.ms >= lastPlayed && event.ms < 120000) lastPlayed = event.ms;
    } catch { /* Ignore malformed control messages. */ }
  });

  void Promise.resolve().then(connect).then(connection => {
    agent = connection;
    if (closed) {
      if (agent.readyState < WebSocket.CLOSING) agent.close();
      return;
    }
    agent.on('error', () => finish('The voice service could not connect.', true));
    agent.on('close', () => finish('Voice connection ended.'));
    agent.on('unexpected-response', (_, response) => {
      response.resume();
      const message = response.statusCode === 403
        ? 'Vercel AI Gateway needs account verification or access to this voice model.'
        : response.statusCode === 402 || response.statusCode === 429
          ? 'The voice service is out of credits or temporarily rate limited.'
          : 'The voice service did not accept the connection.';
      finish(message, true);
    });
    const configure = () => sendAgent({
      type: 'session-update',
      config: {
        voice: 'alloy',
        inputAudioFormat: audioFormat,
        outputAudioFormat: audioFormat,
        outputModalities: ['audio'],
        turnDetection: { type: 'server-vad' },
        instructions: 'You are Jarvis, ' + cfg.owner + '’s voice assistant. Reply naturally in the same Hindi, English, or Hinglish language the user speaks. Keep replies short and conversational. This is a private browser conversation. You have no access to the phone, contacts, mail or WhatsApp in this session. Never claim you sent a message or placed a call.',
      },
    });
    if (agent.readyState === WebSocket.OPEN) configure();
    else agent.once('open', configure);

    agent.on('message', data => {
      if (closed) return;
      let event;
      try { event = JSON.parse(data.toString()); } catch { return; }
      if (event.type === 'session-updated' && !ready) {
        ready = true;
        startedAt = Date.now();
        clearTimeout(startup);
        sendClient({ type: 'ready' });
      }
      if (event.type === 'audio-delta' && event.itemId && event.itemId !== discarded) {
        if (socket.bufferedAmount > 128000) return finish('Audio playback fell behind. Reconnect and try again.', true);
        if (latestAudioItem !== event.itemId) {
          latestAudioItem = event.itemId;
          lastPlayed = 0;
          sendClient({ type: 'item', item: latestAudioItem });
        }
        sendClient(Buffer.from(event.delta, 'base64'), true);
      }
      if (event.type === 'speech-started' && latestAudioItem && discarded !== latestAudioItem) {
        sendClient({ type: 'clear' });
        discarded = latestAudioItem;
        sendAgent({ type: 'conversation-item-truncate', itemId: latestAudioItem, contentIndex: 0, audioEndMs: lastPlayed });
      }
      if (event.type === 'error' && !ready) finish('The voice service could not start this session.', true);
    });
  }).catch(() => finish('The voice service is unavailable. Check AI Gateway access.', true));
}
