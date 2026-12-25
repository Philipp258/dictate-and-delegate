// The microphone (input 0) and what the Mac plays (input 1), kept apart: 20 ms frames of 16 kHz
// 16-bit samples, first the microphone's 320, then the Mac's 320. A source that isn't there is
// silence. The context runs at 16 kHz.
const FRAME = 320;

class PairFrames extends AudioWorkletProcessor {
  constructor() {
    super();
    this.frame = new Int16Array(FRAME * 2);
    this.filled = 0;
  }

  process(inputs) {
    const mic = inputs[0] && inputs[0][0], sys = inputs[1] && inputs[1][0];
    const n = (mic || sys || { length: 128 }).length;
    const to16 = (x) => {
      const s = Math.max(-1, Math.min(1, x || 0));
      return s < 0 ? s * 0x8000 : s * 0x7fff;
    };
    for (let i = 0; i < n; i++) {
      this.frame[this.filled] = mic ? to16(mic[i]) : 0;
      this.frame[FRAME + this.filled] = sys ? to16(sys[i]) : 0;
      if (++this.filled === FRAME) {
        this.port.postMessage(this.frame.buffer, [this.frame.buffer]);
        this.frame = new Int16Array(FRAME * 2);
        this.filled = 0;
      }
    }
    return true;
  }
}

registerProcessor('pair-frames', PairFrames);
