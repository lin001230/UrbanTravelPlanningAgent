import { onBeforeUnmount, onMounted, ref } from 'vue'
import { openSpeechSocket, SPEECH_SAMPLE_RATE } from '../api/speech'
import pcmProcessorUrl from './pcm-processor.js?url&no-inline'

const CONNECT_TIMEOUT = 8000
const FINAL_TIMEOUT = 8000
const RECORDING_LIMIT = 60000
const AUDIO_BUFFER_LIMIT = SPEECH_SAMPLE_RATE * 2 * 8
const SERVICE_UNAVAILABLE = '语音识别服务暂不可用，请稍后重试。'

function stopTracks(stream) {
  stream?.getTracks().forEach((track) => track.stop())
}

function microphoneError(error) {
  if (error.name === 'NotAllowedError') return '麦克风权限未开启，请在浏览器中允许后重试。'
  if (error.name === 'NotFoundError') return '未找到麦克风，请检查设备连接。'
  return '无法开始录音，请检查麦克风或换一个浏览器重试。'
}

export function useVoiceInput(onTranscript) {
  const state = ref('idle')
  const preview = ref('')
  const message = ref('')
  let permission
  let microphoneGranted = false
  let current

  function closeCapture(session) {
    stopTracks(session.stream)
    session.stream = null
    if (session.processor) {
      session.processor.port.onmessage = null
      session.processor.port.close()
      session.processor = null
    }
    if (session.context) {
      session.context.close().catch(() => {})
      session.context = null
    }
  }

  function cancel(notice = '') {
    const session = current
    current = null
    state.value = 'idle'
    preview.value = ''
    message.value = notice
    if (!session) return
    clearTimeout(session.timeout)
    clearTimeout(session.recordingLimit)
    closeCapture(session)
    session.socket?.close()
  }

  function sendStop(session) {
    if (session.ready && session.flushed) session.socket.send(JSON.stringify({ type: 'stop' }))
  }

  function handleSpeechEvent(session, event) {
    if (current !== session) return
    switch (event?.type) {
      case 'ready':
        if (session.ready) return
        session.ready = true
        if (state.value !== 'finishing') clearTimeout(session.timeout)
        for (const frame of session.frames) session.socket.send(frame)
        session.frames = []
        sendStop(session)
        break
      case 'partial':
        if (typeof event.text === 'string') preview.value = session.transcript + event.text
        break
      case 'final':
        if (typeof event.text === 'string') {
          session.transcript += event.text
          preview.value = session.transcript
        }
        break
      case 'done': {
        if (state.value !== 'finishing' || !session.ready || !session.flushed) break
        const text = session.transcript.trim()
        cancel(text ? '' : '没有识别到语音，请再试一次。')
        if (text) onTranscript(text)
        break
      }
      case 'error':
        cancel(SERVICE_UNAVAILABLE)
        break
    }
  }

  function handleAudioFrame(session, frame) {
    if (current !== session) return
    if (frame === 'flushed') {
      session.flushed = true
      closeCapture(session)
      sendStop(session)
      return
    }
    if (session.ready) {
      if (session.socket.readyState !== WebSocket.OPEN || session.socket.bufferedAmount + frame.byteLength > AUDIO_BUFFER_LIMIT) {
        cancel('语音连接不稳定，请重新录音。')
        return
      }
      session.socket.send(frame)
    } else {
      // 保存连接就绪前录到的开头。连接超时会释放这一段缓冲。
      session.frames.push(frame)
    }
  }

  function finish(session) {
    if (state.value === 'preparing') {
      cancel('按住按钮，等录音开始后再说话。')
      return
    }
    if (state.value !== 'recording') return
    state.value = 'finishing'
    clearTimeout(session.timeout)
    clearTimeout(session.recordingLimit)
    session.timeout = setTimeout(() => cancel('等待语音定稿超时，请重新录音。'), FINAL_TIMEOUT)
    // 先要求处理器发出未满一帧的尾音，收到 flushed 后再向服务器发 stop。
    session.processor.port.postMessage('flush')
    stopTracks(session.stream)
    session.stream = null
  }

  async function authorize(session) {
    state.value = 'authorizing'
    try {
      const stream = await navigator.mediaDevices.getUserMedia({ audio: true })
      stopTracks(stream)
      microphoneGranted = true
      if (current === session) cancel('麦克风已授权，请按住说话。')
    } catch (error) {
      if (current === session) cancel(microphoneError(error))
    }
  }

  async function record(session) {
    state.value = 'preparing'
    try {
      // 在按压事件中启动音频上下文，满足浏览器的手势要求。
      const context = new AudioContext({ sampleRate: SPEECH_SAMPLE_RATE })
      session.context = context
      const setup = Promise.all([context.resume(), context.audioWorklet.addModule(pcmProcessorUrl)])
      const capture = navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1 } }).then((stream) => {
        if (current === session) session.stream = stream
        else stopTracks(stream)
      })
      await Promise.all([setup, capture])
      if (current !== session) return

      const source = context.createMediaStreamSource(session.stream)
      const processor = new AudioWorkletNode(context, 'routepilot-speech-pcm')
      session.processor = processor
      processor.port.onmessage = ({ data }) => handleAudioFrame(session, data)
      session.socket = openSpeechSocket(
        (event) => handleSpeechEvent(session, event),
        () => { if (current === session) cancel(SERVICE_UNAVAILABLE) },
      )
      source.connect(processor)
      // 处理器只把 PCM 发给主线程，输出端保持静音。
      processor.connect(context.destination)
      state.value = 'recording'
      session.recordingLimit = setTimeout(() => finish(session), RECORDING_LIMIT)
    } catch (error) {
      if (current !== session) return
      if (error.name === 'NotAllowedError') microphoneGranted = false
      cancel(microphoneError(error))
    }
  }

  function press(event) {
    if (current || event.repeat) return
    if (event.type === 'pointerdown' && (!event.isPrimary || event.button !== 0)) return
    if (!window.isSecureContext) {
      message.value = '请通过 HTTPS 或 localhost 使用语音输入。'
      return
    }
    if (!navigator.mediaDevices?.getUserMedia || !window.AudioContext || !window.AudioWorkletNode) {
      message.value = '当前浏览器不支持语音录制，可以继续输入文字。'
      return
    }
    if (event.type === 'pointerdown') event.currentTarget.setPointerCapture(event.pointerId)
    message.value = ''
    const session = { trigger: event.pointerId ?? event.key, frames: [], transcript: '' }
    current = session
    if (!microphoneGranted && permission?.state !== 'granted') {
      authorize(session)
    } else {
      session.timeout = setTimeout(() => cancel(SERVICE_UNAVAILABLE), CONNECT_TIMEOUT)
      record(session)
    }
  }

  function release(event) {
    if (current && current.trigger === (event.pointerId ?? event.key)) finish(current)
  }

  function cancelHold(event) {
    if (current?.trigger === event.pointerId && ['preparing', 'recording'].includes(state.value)) cancel()
  }

  function cancelKeyboardHold() {
    if (typeof current?.trigger === 'string' && ['preparing', 'recording'].includes(state.value)) cancel()
  }

  function cancelInterruptedRecording() {
    if (['preparing', 'recording', 'finishing'].includes(state.value)) cancel()
  }

  function handleVisibilityChange() {
    if (document.hidden) cancelInterruptedRecording()
  }

  onMounted(() => {
    navigator.permissions?.query({ name: 'microphone' }).then((value) => { permission = value }).catch(() => {})
    window.addEventListener('blur', cancelInterruptedRecording)
    document.addEventListener('visibilitychange', handleVisibilityChange)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('blur', cancelInterruptedRecording)
    document.removeEventListener('visibilitychange', handleVisibilityChange)
    cancel()
  })

  return { state, preview, message, press, release, cancel, cancelHold, cancelKeyboardHold }
}
