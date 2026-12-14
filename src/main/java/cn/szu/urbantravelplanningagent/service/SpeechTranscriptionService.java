package cn.szu.urbantravelplanningagent.service;

import java.nio.ByteBuffer;

/** 流式转写适配层。由 WebSocket 入口在校验登录和音频参数后开启会话。 */
public interface SpeechTranscriptionService {

    AudioFormat PCM_16K_MONO = new AudioFormat("pcm_s16le", 16000, 1);

    Session open(AudioFormat format, Listener listener);

    record AudioFormat(String encoding, int sampleRate, int channels) {
    }

    interface Session extends AutoCloseable {

        void acceptAudio(ByteBuffer pcm);

        /** 通知识别端音频已结束，继续等待最终结果。 */
        void finish();

        /** 取消录音、断开连接或识别结束时释放会话。 */
        @Override
        void close();
    }

    interface Listener {

        /** 识别端已开启任务，现在可以发送音频。 */
        void onReady();

        /** 当前分句的完整临时文本，可覆盖之前的临时文本。 */
        void onPartial(String text);

        /** 一个新定稿的分句。 */
        void onFinal(String text);

        /** 所有定稿均已发出。 */
        void onDone();

        void onError(Throwable error);
    }
}
