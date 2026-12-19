export function browserVoice(button, status, createTicket, onActivity) {
  let active;

  function stop(session, message) {
    if (active !== session) return;
    active = undefined;
    session.socket?.close();
    session.stream?.getTracks().forEach(track => track.stop());
    session.capture?.disconnect();
    session.input?.disconnect();
    if (session.context && session.context.state !== 'closed') void session.context.close();
    button.textContent = 'Talk to Jarvis';
    button.setAttribute('aria-pressed', 'false');
    status.textContent = message || 'Microphone off.';
    onActivity(false);
  }

  function clearAudio(session) {
    for (const source of session.playback) {
      source.onended = null;
      source.stop();
      source.disconnect();
    }
    session.playback.clear();
    session.next = 0;
  }

  function play(session, data) {
    if (!session.item || data.byteLength % 2) return;
    const input = new DataView(data);
    const buffer = session.context.createBuffer(1, data.byteLength / 2, 24000);
    const samples = buffer.getChannelData(0);
    for (let i = 0; i < samples.length; i++) samples[i] = input.getInt16(i * 2, true) / 32768;
    const source = session.context.createBufferSource();
    source.buffer = buffer;
    source.connect(session.context.destination);
    const at = Math.max(session.next, session.context.currentTime + 0.015);
    session.next = at + buffer.duration;
    session.playback.add(source);
    const item = session.item;
    const elapsed = (session.audioMs += buffer.duration * 1000);
    source.onended = () => {
      session.playback.delete(source);
      source.disconnect();
      if (session.socket.readyState === WebSocket.OPEN && item === session.item) {
        session.socket.send(JSON.stringify({ type: 'played', item, ms: Math.round(elapsed) }));
      }
    };
    source.start(at);
  }

  async function start() {
    if (!navigator.mediaDevices?.getUserMedia || !window.AudioContext || !window.AudioWorkletNode) {
      status.textContent = 'Use a recent version of Chrome with microphone access.';
      return;
    }
    const session = { playback: new Set(), next: 0, audioMs: 0, ready: false };
    active = session;
    button.textContent = 'End voice session';
    button.setAttribute('aria-pressed', 'true');
    status.textContent = 'Allow microphone access to connect.';
    try {
      const context = session.context = new AudioContext({ sampleRate: 24000, latencyHint: 'interactive' });
      await context.resume();
      const stream = await navigator.mediaDevices.getUserMedia({ audio: {
        channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true,
      } });
      if (active !== session) {
        stream.getTracks().forEach(track => track.stop());
        return;
      }
      session.stream = stream;
      if (context.sampleRate !== 24000) throw Error('This browser did not provide the required audio sample rate.');
      await context.audioWorklet.addModule('/voice-mic.js');
      if (active !== session) return;
      const { path, ticket } = await createTicket();
      if (active !== session) return;
      const origin = location.origin.replace(/^http/, 'ws');
      const socket = session.socket = new WebSocket(origin + path, 'jarvis.' + ticket);
      socket.binaryType = 'arraybuffer';
      status.textContent = 'Connecting to voice.';
      const input = session.input = context.createMediaStreamSource(stream);
      const capture = session.capture = new AudioWorkletNode(context, 'voice-mic');
      const mute = context.createGain();
      mute.gain.value = 0;
      input.connect(capture).connect(mute).connect(context.destination);
      capture.port.onmessage = event => {
        if (session.ready && socket.readyState === WebSocket.OPEN && socket.bufferedAmount < 64000) socket.send(event.data);
      };
      socket.onmessage = event => {
        if (active !== session) return;
        if (typeof event.data !== 'string') return play(session, event.data);
        const packet = JSON.parse(event.data);
        if (packet.type === 'ready') {
          session.ready = true;
          status.textContent = 'Listening. Speak in Hindi, English or Hinglish.';
          onActivity(true);
        }
        if (packet.type === 'item') {
          session.item = packet.item;
          session.audioMs = 0;
        }
        if (packet.type === 'clear') clearAudio(session);
        if (packet.type === 'error' || packet.type === 'ended') stop(session, packet.message);
      };
      socket.onerror = () => stop(session, 'Voice connection failed. Try again.');
      socket.onclose = () => stop(session, 'Voice connection ended.');
    } catch (error) {
      stop(session, error.name === 'NotAllowedError' ? 'Microphone permission was denied.' : error.message);
    }
  }

  button.addEventListener('click', () => {
    if (active) stop(active);
    else void start();
  });
  window.addEventListener('pagehide', () => { if (active) stop(active); });
}
