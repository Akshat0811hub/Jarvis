class VoiceMic extends AudioWorkletProcessor {
  constructor() {
    super();
    this.frame = new Int16Array(960);
    this.offset = 0;
  }

  process(inputs) {
    const channel = inputs[0]?.[0];
    if (!channel) return true;
    for (const sample of channel) {
      const clipped = Math.max(-1, Math.min(1, sample));
      this.frame[this.offset++] = clipped < 0 ? clipped * 32768 : clipped * 32767;
      if (this.offset === this.frame.length) {
        this.port.postMessage(this.frame.buffer, [this.frame.buffer]);
        this.frame = new Int16Array(960);
        this.offset = 0;
      }
    }
    return true;
  }
}

registerProcessor('voice-mic', VoiceMic);
