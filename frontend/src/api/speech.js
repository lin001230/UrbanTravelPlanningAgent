import { http, readStoredToken } from './http'

export const SPEECH_SAMPLE_RATE = 16000

// 单次录音使用一条连接。服务端校验 start 后返回 ready，再接收 PCM 二进制帧。
// partial 是完整的当前分句草稿，final 是新的定稿分句。客户端发出 stop 后，
// 服务端先返回剩余的 final，再返回 done。异常可返回 error。
export function openSpeechSocket(onEvent, onDisconnect) {
  const token = readStoredToken()
  if (!token) throw new Error('请先登录，再使用语音输入。')

  const url = new URL(http.getUri({ url: '/speech/stream' }), window.location.href)
  url.protocol = url.protocol === 'https:' ? 'wss:' : 'ws:'
  const socket = new WebSocket(url)
  socket.addEventListener('open', () => {
    socket.send(JSON.stringify({ type: 'start', token, encoding: 'pcm_s16le', sampleRate: SPEECH_SAMPLE_RATE, channels: 1 }))
  })
  socket.addEventListener('message', ({ data }) => {
    let event
    try {
      event = JSON.parse(data)
    } catch {
      onDisconnect()
      return
    }
    onEvent(event)
  })
  socket.addEventListener('error', onDisconnect)
  socket.addEventListener('close', onDisconnect)
  return socket
}
