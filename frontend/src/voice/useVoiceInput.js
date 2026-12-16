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
  let prepared
  let current
  let heldTrigger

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
    const session = current ?? prepared
    prepared = null
    current = null
    heldTrigger = undefined
    state.value = 'idle'
    preview.value = ''
    message.value = notice
    if (!session) return
    clearTimeout(session.timeout)
    clearTimeout(session.recordingLimit)
    closeCapture(session)
    session.socket?.close()
  }

  function prepareRetry(notice) {
    cancel(notice)
    if (!document.hidden) prepare(notice)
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
        if (text) {
          cancel()
          onTranscript(text)
        } else {
          prepareRetry('没有识别到语音，请再试一次。')
        }
        break
      }
      case 'error':
        prepareRetry(SERVICE_UNAVAILABLE)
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
        prepareRetry('语音连接不稳定，请重新录音。')
        return
      }
      session.socket.send(frame)
    } else {
      // 保存连接就绪前录到的开头。连接超时会释放这一段缓冲。
      session.frames.push(frame)
    }
  }

  function finish(session) {
    if (state.value !== 'recording') return
    state.value = 'finishing'
    clearTimeout(session.timeout)
    clearTimeout(session.recordingLimit)
    session.timeout = setTimeout(() => prepareRetry('等待语音定稿超时，请重新录音。'), FINAL_TIMEOUT)
    // 先要求处理器发出未满一帧的尾音，收到 flushed 后再向服务器发 stop。
    session.processor.port.postMessage('flush')
    stopTracks(session.stream)
    session.stream = null
  }

  async function prepare(notice = '') {
    if (prepared || current) return
    if (!window.isSecureContext) {
      cancel('请通过 HTTPS 或 localhost 使用语音输入。')
      return
    }
    if (!navigator.mediaDevices?.getUserMedia || !window.AudioContext || !window.AudioWorkletNode) {
      cancel('当前浏览器不支持语音录制，可以继续输入文字。')
      return
    }

    const capture = {}
    prepared = capture
    message.value = notice
    state.value = 'preparing'
    try {
      // 利用切换语音模式的手势启动音频上下文，按住前只准备设备和处理器。
      const context = new AudioContext({ sampleRate: SPEECH_SAMPLE_RATE })
      capture.context = context
      const microphone = navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1 } }).then((stream) => {
        if (prepared === capture) capture.stream = stream
        else stopTracks(stream)
      })
      await Promise.all([context.resume(), context.audioWorklet.addModule(pcmProcessorUrl), microphone])
      if (prepared !== capture) return

      const track = capture.stream.getAudioTracks()[0]
      if (track?.readyState !== 'live') {
        cancel('未找到可用麦克风，请检查设备连接。')
        return
      }
      track.addEventListener('ended', () => {
        if (prepared === capture || current === capture) cancel('麦克风已断开，请检查设备后再试。')
      }, { once: true })
      capture.source = context.createMediaStreamSource(capture.stream)
      capture.processor = new AudioWorkletNode(context, 'routepilot-speech-pcm')
      state.value = 'ready'
      if (heldTrigger !== undefined) startRecording()
    } catch (error) {
      if (prepared === capture) cancel(microphoneError(error))
    }
  }

  function startRecording() {
    const session = prepared
    session.frames = []
    session.transcript = ''
    prepared = null
    current = session
    message.value = ''
    try {
      session.processor.port.onmessage = ({ data }) => handleAudioFrame(session, data)
      session.socket = openSpeechSocket(
        (event) => handleSpeechEvent(session, event),
        () => { if (current === session) prepareRetry(SERVICE_UNAVAILABLE) },
      )
      session.source.connect(session.processor)
      // 处理器只把 PCM 发给主线程，输出端保持静音。
      session.processor.connect(session.context.destination)
      state.value = 'recording'
      session.timeout = setTimeout(() => prepareRetry(SERVICE_UNAVAILABLE), CONNECT_TIMEOUT)
      session.recordingLimit = setTimeout(() => finish(session), RECORDING_LIMIT)
    } catch {
      prepareRetry(SERVICE_UNAVAILABLE)
    }
  }

  function press(event) {
    if (current || heldTrigger !== undefined || event.repeat) return
    if (event.type === 'pointerdown' && (!event.isPrimary || event.button !== 0)) return
    if (event.type === 'pointerdown') event.currentTarget.setPointerCapture(event.pointerId)
    if (state.value === 'ready' && prepared.context.state !== 'running') cancel()

    heldTrigger = event.pointerId ?? event.key
    if (state.value === 'ready') startRecording()
    else if (state.value === 'preparing') prepared.context?.resume().catch(() => {})
    else prepare()
  }

  function release(event) {
    if (heldTrigger !== (event.pointerId ?? event.key)) return
    heldTrigger = undefined
    if (current) finish(current)
  }

  function cancelHold(trigger) {
    if (heldTrigger !== trigger) return
    heldTrigger = undefined
    if (state.value === 'recording') cancel()
  }

  function cancelKeyboardHold() {
    if (typeof heldTrigger === 'string') cancelHold(heldTrigger)
  }

  function cancelInterruptedRecording() {
    heldTrigger = undefined
    if (state.value !== 'preparing' && (prepared || current)) cancel()
  }

  function handleVisibilityChange() {
    if (document.hidden && (prepared || current)) cancel()
  }

  onMounted(() => {
    window.addEventListener('blur', cancelInterruptedRecording)
    document.addEventListener('visibilitychange', handleVisibilityChange)
  })

  onBeforeUnmount(() => {
    window.removeEventListener('blur', cancelInterruptedRecording)
    document.removeEventListener('visibilitychange', handleVisibilityChange)
    cancel()
  })

  return { state, preview, message, prepare, press, release, cancel, cancelHold, cancelKeyboardHold }
}
