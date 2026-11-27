package com.wlist.mobile;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;

/**
 * Local microphone dictation with the Vosk streaming recognizer. Vosk accepts audio while it
 * is still recording, so there is no second native pass and no offline-stream reuse.
 */
public final class AssistantVoiceInput {
    public interface Listener {
        void onState(String text);
        void onResult(String text);
    }

    private static final int SAMPLE_RATE = 16000;
    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private Model model;
    private Recognizer recognizer;
    private AudioRecord recorder;
    private Thread thread;
    private volatile boolean recording;
    private volatile boolean stopped;
    private long spokenFrames;

    public AssistantVoiceInput(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (recording) return;
        releaseAll();
        notify("正在启动本机 Vosk 语音输入…");
        try {
            File modelDir = modelDirectory();
            model = new Model(modelDir.getAbsolutePath());
            recognizer = new Recognizer(model, SAMPLE_RATE);
            recognizer.setWords(false);
            recorder = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize());
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("麦克风初始化失败");
            recorder.startRecording();
            recording = true; stopped = false; spokenFrames = 0;
            thread = new Thread(this::record, "assistant-voice-input");
            thread.start();
        } catch (Throwable error) {
            releaseAll();
            notify("本机 Vosk 语音输入启动失败：" + safeMessage(error));
        }
    }

    private File modelDirectory() {
        File direct = new File(context.getFilesDir(), "models/vosk");
        if (direct.isDirectory()) return direct;
        throw new IllegalStateException("Vosk 中文模型未安装");
    }

    private void record() {
        int chunk = 1600; // 100 ms at 16 kHz.
        byte[] buffer = new byte[chunk * 2];
        try {
            while (recording) {
                int count = recorder.read(buffer, 0, buffer.length);
                if (count <= 0) {
                    if (!recording) break;
                    continue;
                }
                int frames = count / 2;
                spokenFrames += frames;
                // Feeding during recording is Vosk's normal streaming path.
                if (recognizer.acceptWaveForm(buffer, count)) showPartial(recognizer.getResult());
                else showPartial(recognizer.getPartialResult());
            }
            recorder.stop();
            notifyResult(finalText());
        } catch (Throwable error) {
            notify("识别失败：" + safeMessage(error));
        } finally {
            releaseRecorder();
        }
    }

    private String finalText() {
        try {
            String json = recognizer.getFinalResult();
            String text = textFromJson(json);
            return text == null || text.trim().isEmpty() ? "" : text.trim();
        } catch (Throwable error) {
            return "";
        }
    }

    private void showPartial(String json) {
        String text = textFromJson(json);
        if (text == null || text.trim().isEmpty()) return;
        notify("我听到了：" + text.trim());
    }

    private String textFromJson(String json) {
        try {
            JSONObject data = new JSONObject(json);
            String text = data.optString("text");
            if (!text.isEmpty()) return text;
            JSONObject partial = data.optJSONObject("partial");
            return partial == null ? "" : partial.optString("text");
        } catch (Throwable error) {
            return "";
        }
    }

    public void stop() {
        recording = false;
        if (thread != null) thread.interrupt();
        try { if (thread != null) thread.join(3000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        thread = null;
    }

    private int bufferSize() {
        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        return Math.max(min, SAMPLE_RATE * 2);
    }

    private void releaseRecorder() {
        try { if (recorder != null) recorder.release(); } catch (Exception ignored) { }
        recorder = null;
    }

    private void releaseRecognizer() {
        try { if (recognizer != null) recognizer.close(); } catch (Throwable ignored) { }
        recognizer = null;
    }

    private void releaseModel() {
        try { if (model != null) model.close(); } catch (Throwable ignored) { }
        model = null;
    }

    private void releaseAll() {
        releaseRecorder(); releaseRecognizer(); releaseModel();
    }

    private void notify(String text) { main.post(() -> listener.onState(text)); }
    private void notifyResult(String text) {
        final String result = spokenFrames < SAMPLE_RATE / 2 ? "说话时间太短，请再试一次" : text;
        main.post(() -> listener.onResult(result));
    }
    private String safeMessage(Throwable error) { return error.getMessage() == null ? "未知错误" : error.getMessage(); }

    public void destroy() {
        recording = false;
        if (thread != null) thread.interrupt();
        try { if (thread != null) thread.join(2000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        releaseAll();
    }
}
