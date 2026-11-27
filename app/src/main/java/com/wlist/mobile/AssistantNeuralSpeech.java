package com.wlist.mobile;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.GenerationConfig;
import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineCtcFstDecoderConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig;
import com.k2fsa.sherpa.onnx.WaveData;
import com.k2fsa.sherpa.onnx.WaveReader;

import kotlin.jvm.functions.Function1;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Local ZipVoice zero-shot speech: reads new text with a reference voice, entirely on-device.
 *
 * <p>The engine (~180 MB) is loaded once per process and shared across chat-page instances, so
 * reopening the page never reloads it. The reference voice is decoded once per (path,text) key and
 * cached statically too, so a second instance does not re-decode the WAV. Audio starts as soon as
 * the first sentence is synthesised: the engine reports each sentence through a callback that
 * writes straight into a streaming AudioTrack.
 *
 * <p>Crash safety: the AudioTrack is guarded by a monitor. The native synthesis callback runs on a
 * sherpa worker thread and may fire after stop()/destroy() on the UI side, so every callback and
 * every write checks the {@link #alive} flag and never touches a track that is being released.
 */
public final class AssistantNeuralSpeech {
    public interface Listener {
        void onState(String description, boolean speaking);
        /** The neural voice failed on this text; the caller may still read it with the system voice. */
        default void onFallback(String spokenText) { }
    }

    private static final String MODEL_DIR = "tts";
    private static final String VOCODER = "tts/vocos_24khz.onnx";
    private static final String DEFAULT_REFERENCE = "tts/news-female.wav";
    private static final String DEFAULT_REFERENCE_TEXT = "各位村民，大家新年好。";

    /** Loaded once per process; reopening the chat page must not reload ~180 MB of models. */
    private static volatile OfflineTts sharedEngine;
    private static volatile boolean engineBusy;
    /** Decoded once per (path|text) key and reused by every instance — decoding a WAV each speak() was slow. */
    private static volatile ReferenceVoice sharedReference;
    private static String sharedReferenceKey;

    private final Object trackLock = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final AssistantStore prefs;
    private final AudioManager audio;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(Build.VERSION.SDK_INT >= 26 ? AudioAttributes.USAGE_ASSISTANT : AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private final AtomicReference<Listener> listener = new AtomicReference<>();
    /** Guarded by {@link #trackLock}. Null when nothing is playing. */
    private AudioTrack track;
    private int trackRate;
    private long writtenFrames;
    private boolean announcedSpeaking;
    /** Frames buffered before playback starts, so the first underrun gap is covered. */
    private long primedFrames;
    private static final long PRIME_FRAMES_TARGET = 24000;  // ~1 s of 24 kHz audio
    private boolean destroyed;
    /** Set by stop()/destroy(); read by the native callback to bail out before writing. */
    private volatile boolean stopRequested;
    /** A generation counter so a stale callback from a previous speak cannot write into a new track. */
    private volatile long generation;
    private volatile AudioFocusRequest focusRequest;
    private final AudioManager.OnAudioFocusChangeListener focusListener = focus -> {
        if (focus < 0) main.post(this::stop);
    };

    public AssistantNeuralSpeech(Context context, AssistantStore prefs, Listener listener) {
        this.context = context.getApplicationContext();
        this.prefs = prefs;
        this.listener.set(listener);
        audio = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
    }

    public void setListener(Listener value) { listener.set(value); }

    /** True once the models are in memory, so a reply can start speaking almost immediately. */
    public static boolean engineWarm() { return sharedEngine != null; }

    /** The engine's output sample rate, captured once it is loaded so callbacks can use it. */
    private int engineSampleRate() {
        OfflineTts engine = sharedEngine;
        try { return engine != null ? engine.sampleRate() : 24000; }
        catch (Throwable ignored) { return 24000; }
    }

    /** Loads the engine and the reference voice now, so the next reply does not wait for them. */
    public void warmUp() {
        if (destroyed) return;
        if (sharedEngine != null && sharedReference != null) return;  // already warm, nothing to do
        try {
            worker.execute(() -> {
                try {
                    if (sharedEngine == null) notifyState("神经参考音色 · 正在加载本机模型（约 180 MB，首次约 10 秒）…", false);
                    engine();
                    reference();
                    if (!destroyed) notifyState("神经参考音色 · 模型已就绪，朗读会很快开始", false);
                } catch (Throwable problem) {
                    if (!destroyed) notifyState("神经参考音色 · 模型加载失败：" + safeMessage(problem) + "，将改用系统语音", false);
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private static String safeMessage(Throwable error) {
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    public void speak(String markdown) {
        if (destroyed || !prefs.soundEnabled()) return;
        final String text = AssistantText.spokenText(markdown);
        if (text.trim().isEmpty()) return;
        // Abort a synthesis still running for the previous reply: mark it stale and stop the track.
        stopRequested = true;
        generation++;
        stopPlayback();
        notifyState(engineWarm() ? "神经参考音色 · 正在合成新语音…" : "神经参考音色 · 正在加载本机模型（首次约 10 秒）…", false);
        final long myGeneration = generation;
        try {
            worker.execute(() -> {
                stopRequested = false;
                boolean spoke = false;
                try {
                    if (destroyed) return;
                    OfflineTts engine = engine();
                    GenerationConfig generation = new GenerationConfig();
                    ReferenceVoice reference = reference();
                    generation.setReferenceAudio(reference.samples);
                    generation.setReferenceSampleRate(reference.sampleRate);
                    generation.setReferenceText(reference.text);
                    generation.setNumSteps(4);
                    generation.setSpeed(1.0f);
                    requestFocus();
                    // Streaming: every finished sentence arrives through the callback and is written
                    // straight into a streaming AudioTrack, so the first words are heard before the
                    // rest of the reply has even been synthesised.
                    engineBusy = true;
                    try {
                        // A Java lambda desugars to a class whose only method is invoke([F)Integer;
                        // sherpa's JNI looks up invoke(Ljava/lang/Object;)Ljava/lang/Object; (Kotlin
                        // Function1's true signature) and throws NoSuchMethodError, which aborts the
                        // process. A named class implementing Function1 gets the right bridge method.
                        final long myGen = myGeneration;
                        GeneratedAudio generated = engine.generateWithConfigAndCallback(text, generation,
                                new SentenceCallback(this, myGen));
                        if (generated != null && generated.getSamples() != null
                                && generated.getSamples().length > 0 && writtenFrames == 0
                                && !stopRequested && !destroyed
                                && myGeneration == AssistantNeuralSpeech.this.generation) {
                            writeSamples(generated.getSampleRate() > 0 ? generated.getSampleRate() : engine.sampleRate(),
                                    generated.getSamples());
                        }
                    } finally {
                        engineBusy = false;
                    }
                    // If synthesis finished but the priming threshold was never reached (very short
                    // text), make sure whatever was written actually plays.
                    forcePlay();
                    spoke = writtenFrames > 0;
                    if (spoke && !stopRequested && !destroyed) awaitDrained(myGeneration);
                } catch (Throwable error) {
                    if (destroyed) return;
                    String message = error.getMessage() == null ? "未知错误" : error.getMessage();
                    notifyState("神经语音失败：" + message + "，改用系统语音", false);
                } finally {
                    stopPlayback();
                    abandonFocus();
                    notifyState(stopRequested ? "神经语音已停止" : spoke ? "神经参考音色 · 播放完成" : "神经语音未生成音频", false);
                    if (!spoke && !stopRequested && !destroyed) fallback(markdown);
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private synchronized OfflineTts engine() throws IOException {
        if (destroyed) throw new InterruptedIOException("已销毁");
        return sharedEngine();
    }

    private static synchronized OfflineTts sharedEngine() throws IOException {
        if (sharedEngine != null) return sharedEngine;
        ensureModels();
        OfflineTtsZipVoiceModelConfig zip = new OfflineTtsZipVoiceModelConfig();
        zip.setTokens(path("tokens.txt"));
        zip.setEncoder(path("encoder.int8.onnx"));
        zip.setDecoder(path("decoder.int8.onnx"));
        zip.setVocoder(path("vocos_24khz.onnx"));
        zip.setLexicon(path("lexicon.txt"));
        OfflineTtsModelConfig model = new OfflineTtsModelConfig();
        model.setZipvoice(zip);
        // More threads speed up each sentence so synthesis outruns playback (avoids underrun pauses).
        model.setNumThreads(Math.max(2, Math.min(6, Runtime.getRuntime().availableProcessors())));
        model.setProvider("cpu");
        OfflineTtsConfig config = new OfflineTtsConfig();
        config.setModel(model);
        // Synthesise several sentences ahead so the callback feeds a continuous stream into the track,
        // instead of one sentence at a time that underruns between bursts.
        config.setMaxNumSentences(4);
        sharedEngine = new OfflineTts(null, config);
        return sharedEngine;
    }

    /** Gives the models back when the system is short of memory; the next speak reloads them. */
    public static synchronized void releaseSharedEngine() {
        if (engineBusy || sharedEngine == null) return;
        try { sharedEngine.release(); } catch (Throwable ignored) { }
        sharedEngine = null;
    }

    private ReferenceVoice reference() throws IOException {
        String saved = prefs.neuralReferenceAudio();
        String text = prefs.neuralReferenceText();
        String key = (saved == null ? "" : saved) + "|" + (text == null ? "" : text);
        // The decoded reference is static: a new chat-page instance reuses it instead of re-decoding.
        synchronized (AssistantNeuralSpeech.class) {
            if (sharedReference != null && key.equals(sharedReferenceKey)) return sharedReference;
        }
        WaveData data;
        if (saved == null || saved.isEmpty()) {
            data = WaveReader.Companion.readWave(context.getAssets(), DEFAULT_REFERENCE);
            text = DEFAULT_REFERENCE_TEXT;
        } else {
            File copied = ensureFile(new File(saved), "reference.wav");
            data = WaveReader.Companion.readWave(copied.getAbsolutePath());
        }
        // Reading aloud must never trigger the 228 MB SenseVoice transcription (that path is for the
        // explicit "识别参考文本" button only). A custom reference without recognised text falls back
        // to the default reference text so the voice still loads instantly.
        if (text == null || text.trim().isEmpty()) {
            text = DEFAULT_REFERENCE_TEXT;
            notifyState("神经参考音色 · 参考文本未就绪，先用默认文本", false);
        }
        ReferenceVoice result = new ReferenceVoice();
        result.samples = data.getSamples();
        result.sampleRate = data.getSampleRate();
        result.text = text;
        synchronized (AssistantNeuralSpeech.class) {
            sharedReference = result;
            sharedReferenceKey = key + "|" + text;
        }
        return result;
    }

    public static String transcribeReference(Context context, String referencePath) throws IOException {
        File source = new File(referencePath == null || referencePath.isEmpty()
                ? defaultReferenceFile(context).getAbsolutePath() : referencePath);
        if (!source.isFile() || source.length() == 0) throw new IOException("参考音频不存在或为空");
        File file = ensureFile(source, "transcribe-reference.wav");
        FeatureConfig feature = new FeatureConfig();
        feature.setSampleRate(16000); feature.setFeatureDim(80); feature.setDither(0f);
        OfflineSenseVoiceModelConfig sense = new OfflineSenseVoiceModelConfig();
        sense.setModel("asr/model.int8.onnx");
        sense.setLanguage("zh"); sense.setUseInverseTextNormalization(true);
        OfflineModelConfig model = new OfflineModelConfig();
        model.setSenseVoice(sense); model.setTokens("asr/tokens.txt");
        model.setNumThreads(2); model.setProvider("cpu");
        OfflineRecognizerConfig config = new OfflineRecognizerConfig();
        config.setFeatConfig(feature); config.setModelConfig(model);
        config.setDecodingMethod("greedy_search");
        config.setCtcFstDecoderConfig(new OfflineCtcFstDecoderConfig());
        OfflineRecognizer recognizer = null;
        OfflineStream stream = null;
        try {
            recognizer = new OfflineRecognizer(context.getAssets(), config);
            WaveData wave = WaveReader.Companion.readWave(file.getAbsolutePath());
            if (wave.getSamples().length < 8000) throw new IOException("参考音频不足半秒，请换 3 到 12 秒的人声");
            stream = recognizer.createStream();
            stream.acceptWaveform(wave.getSamples(), wave.getSampleRate());
            recognizer.decode(stream);
            String text = recognizer.getResult(stream).getText().trim();
            if (text.isEmpty()) throw new IOException("参考音频没有识别到文字");
            return text;
        } finally {
            if (stream != null) try { stream.release(); } catch (Throwable ignored) { }
            if (recognizer != null) try { recognizer.release(); } catch (Throwable ignored) { }
        }
    }

    private static void ensureModels() throws IOException {
        File root = modelRoot();
        if (!root.isDirectory() || !new File(root, "decoder.int8.onnx").isFile()
                || !new File(root, "encoder.int8.onnx").isFile()
                || !new File(root, "vocos_24khz.onnx").isFile()) {
            throw new IOException("本机 ZipVoice 模型未安装，请先把 third_party 的 tts 模型推送到应用私有目录");
        }
    }

    private static File modelRoot() { return new File(contextFilesRoot(), "models/tts"); }
    private static File contextFilesRoot() { return AssistantApplication.filesRoot; }
    private static File defaultReferenceFile(Context context) { return new File(context.getFilesDir(), "assistant_voice_reference.wav"); }
    private static String path(String name) { return new File(modelRoot(), name).getAbsolutePath(); }

    private static File ensureFile(File source, String targetName) throws IOException {
        File root = contextFilesRoot();
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("无法创建应用私有目录");
        File target = new File(root, targetName);
        if (source.getAbsolutePath().equals(target.getAbsolutePath())) return target;
        if (target.isFile() && target.length() == source.length()) return target;
        // Files.copy with Paths needs API 26; this has to run on API 24 phones too.
        try (InputStream in = new FileInputStream(source); OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
        return target;
    }

    private void writeSamples(int sampleRate, float[] samples) {
        if (samples == null || samples.length == 0 || destroyed || stopRequested) return;
        AudioTrack current;
        boolean startNow = false;
        synchronized (trackLock) {
            current = track;
            if (current == null || trackRate != sampleRate) {
                // stopPlayback() may have just nulled the track; build a fresh one under the lock.
                current = startTrackLocked(sampleRate);
                if (current == null) return;
            }
            primedFrames += samples.length;
            // Hold off play() until about a second is buffered, so the track does not underrun
            // between the first and second sentence while synthesis is still warming up.
            // primedFrames < 0 means playback already started; keep writing without re-priming.
            if (primedFrames >= PRIME_FRAMES_TARGET) {
                primedFrames = -1;
                startNow = true;
            }
        }
        try {
            int written = current.write(samples, 0, samples.length, AudioTrack.WRITE_BLOCKING);
            if (written > 0) {
                synchronized (trackLock) { writtenFrames += written; }
            }
        } catch (Throwable ignored) {
            // The track was released by stop() mid-write; the run ends as stopped.
        }
        if (startNow) {
            try { current.play(); } catch (Throwable ignored) { }
        }
        boolean announce;
        synchronized (trackLock) {
            if (!announcedSpeaking && writtenFrames > 0) {
                announcedSpeaking = true;
                announce = true;
            } else announce = false;
        }
        if (announce) notifyState("神经参考音色 · 正在朗读回复…", true);
    }

    /** Must be called holding {@link #trackLock}. Does NOT call play() — writeSamples primes first. */
    private AudioTrack startTrackLocked(int sampleRate) {
        // A large buffer absorbs the gap between sentences: ZipVoice synthesises a sentence in well
        // under its playback time, but the per-sentence callback arrives in bursts. With only half a
        // second buffered the track underruns between sentences and the voice cuts out, then resumes.
        // Two seconds of float mono (sampleRate * 2s * 4 bytes) keeps a comfortable runway.
        int minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
        int bufferBytes = Math.max(minimum * 4, sampleRate * 2 * 4);
        try {
            AudioTrack fresh = new AudioTrack.Builder()
                    .setAudioAttributes(attributes)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferBytes).build();
            trackRate = sampleRate;
            writtenFrames = 0;
            announcedSpeaking = false;
            primedFrames = 0;
            track = fresh;
            // play() is deferred until enough audio is buffered (see writeSamples).
            return fresh;
        } catch (Throwable error) {
            track = null;
            return null;
        }
    }

    /** Starts playback if it was deferred for priming and the threshold was not reached. */
    private void forcePlay() {
        AudioTrack current;
        synchronized (trackLock) {
            current = track;
            if (current == null || primedFrames < 0) return;  // already playing or released
            primedFrames = -1;  // mark as started so we don't call play() twice
        }
        try { current.play(); } catch (Throwable ignored) { }
    }

    /** Waits until everything written has actually been heard, then the caller stops the track. */
    private void awaitDrained(long myGeneration) {
        long deadline = SystemClock.elapsedRealtime() + writtenFrames * 1000L / Math.max(1, trackRate) + 30_000;
        while (!stopRequested && !destroyed && myGeneration == generation) {
            AudioTrack current;
            long frames;
            synchronized (trackLock) {
                current = track;
                frames = writtenFrames;
            }
            if (current == null) return;
            if (current.getPlaybackHeadPosition() >= frames) return;
            if (SystemClock.elapsedRealtime() > deadline) return;
            sleepQuietly(60);
        }
    }

    private static void sleepQuietly(long millis) {
        try { Thread.sleep(millis); } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void stopPlayback() {
        AudioTrack current;
        synchronized (trackLock) {
            current = track;
            track = null;
        }
        // Release outside the lock so a native callback never blocks on us mid-release.
        if (current != null) {
            try { current.stop(); } catch (Throwable ignored) { }
            try { current.release(); } catch (Throwable ignored) { }
        }
    }

    public void stop() {
        stopRequested = true;
        generation++;
        stopPlayback();
        abandonFocus();
        notifyState("神经语音已停止", false);
    }

    private void requestFocus() {
        if (audio == null) return;
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes).setOnAudioFocusChangeListener(focusListener, main).build();
            audio.requestAudioFocus(focusRequest);
        } else audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
    }

    private void abandonFocus() {
        if (audio == null) return;
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) audio.abandonAudioFocusRequest(focusRequest);
        else audio.abandonAudioFocus(focusListener);
        focusRequest = null;
    }

    private void notifyState(final String description, final boolean speaking) {
        if (destroyed) return;
        Listener current = listener.get();
        if (current != null) main.post(() -> { if (!destroyed) current.onState(description, speaking); });
    }

    private void fallback(final String markdown) {
        if (destroyed) return;
        Listener current = listener.get();
        if (current == null) return;
        main.post(() -> { if (!destroyed) current.onFallback(markdown); });
    }

    public void destroy() {
        destroyed = true;
        stopRequested = true;
        generation++;
        stopPlayback();
        abandonFocus();
        worker.shutdownNow();
        // The shared engine stays loaded: the next chat page reuses it without a reload.
    }

    private static final class ReferenceVoice {
        float[] samples;
        int sampleRate;
        String text;
    }

    /**
     * A named Function1 implementation. Kotlin's Function1 declares {@code invoke(Object)}, and the
     * compiler synthesises a bridge {@code invoke(float[])} that calls it; sherpa's JNI resolves the
     * Object signature. A Java lambda only has {@code invoke(float[])Integer} and no Object bridge,
     * so the JNI lookup throws NoSuchMethodError and aborts the process.
     */
    private static final class SentenceCallback implements Function1<float[], Integer> {
        private final AssistantNeuralSpeech owner;
        private final long generation;

        SentenceCallback(AssistantNeuralSpeech owner, long generation) {
            this.owner = owner;
            this.generation = generation;
        }

        @Override
        public Integer invoke(float[] samples) {
            if (owner.stopRequested || owner.destroyed || generation != owner.generation) return 0;
            owner.writeSamples(owner.engineSampleRate(), samples);
            return (owner.stopRequested || owner.destroyed) ? 0 : 1;
        }
    }
}
