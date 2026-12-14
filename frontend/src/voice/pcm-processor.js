class SpeechPcmProcessor extends AudioWorkletProcessor {
  constructor() {
    super()
    this.frame = new DataView(new ArrayBuffer(Math.round(sampleRate / 10) * 2))
    this.offset = 0
    this.stopped = false
    this.port.onmessage = ({ data }) => {
      if (data !== 'flush') return
      this.stopped = true
      this.sendFrame()
      this.port.postMessage('flushed')
    }
  }

  sendFrame() {
    if (!this.offset) return
    const buffer = this.frame.buffer.slice(0, this.offset)
    this.port.postMessage(buffer, [buffer])
    this.offset = 0
  }

  process(inputs) {
    if (this.stopped) return false
    const samples = inputs[0]?.[0]
    if (!samples) return true
    for (const sample of samples) {
      const value = Math.max(-1, Math.min(1, sample))
      this.frame.setInt16(this.offset, Math.round(value * (value < 0 ? 32768 : 32767)), true)
      this.offset += 2
      if (this.offset === this.frame.byteLength) this.sendFrame()
    }
    return true
  }
}

registerProcessor('routepilot-speech-pcm', SpeechPcmProcessor)
