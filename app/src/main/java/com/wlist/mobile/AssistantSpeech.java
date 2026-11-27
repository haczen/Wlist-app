package com.wlist.mobile;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** Foreground automatic reading, with a persistent opt-out and no cloud speech key. */
public final class AssistantSpeech {
    public interface Listener { void onState(String description, boolean speaking); }
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context applicationContext;
    private final AssistantStore prefs;
    private final AudioManager audio;
    private final Listener listener;
    private final AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(Build.VERSION.SDK_INT >= 26 ? AudioAttributes.USAGE_ASSISTANT : AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
    private final AudioManager.OnAudioFocusChangeListener focusListener = focus -> {
        if (focus < 0) main.post(() -> stop("朗读已暂停，可点回复重新朗读"));
    };
    private AudioFocusRequest focusRequest;
    private TextToSpeech tts;
    private boolean ready;
    private boolean destroyed;
    private String pending = "";
    private String activeToken = "";
    private String finalUtterance = "";
    private String engineStatus = "正在准备系统语音…";

    public AssistantSpeech(Context context, AssistantStore prefs, Listener listener) {
        applicationContext = context.getApplicationContext();
        this.prefs = prefs; this.listener = listener;
        audio = (AudioManager) applicationContext.getSystemService(Context.AUDIO_SERVICE);
        createEngine();
    }

    private void createEngine() {
        String engine = prefs.ttsEngine();
        tts = engine == null || engine.isEmpty()
                ? new TextToSpeech(applicationContext, status -> main.post(() -> initialize(status)))
                : new TextToSpeech(applicationContext, status -> main.post(() -> initialize(status)), engine);
    }

    public void switchEngine(String packageName) {
        prefs.setTtsEngine(packageName == null ? "" : packageName);
        pending = ""; activeToken = ""; finalUtterance = "";
        if (tts != null) { tts.stop(); tts.shutdown(); }
        ready = false;
        engineStatus = packageName == null || packageName.isEmpty()
                ? "正在准备系统默认语音引擎…" : "正在准备语音引擎…";
        abandonFocus();
        notifyState(engineStatus, false);
        createEngine();
    }

    private void initialize(int status) {
        if (destroyed) return;
        if (status != TextToSpeech.SUCCESS) {
            engineStatus = "系统语音不可用，请在声音设置中安装语音引擎";
            pending = ""; notifyState(engineStatus, false); return;
        }
        tts.setAudioAttributes(attributes);
        int language = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
        if (language < TextToSpeech.LANG_AVAILABLE) {
            engineStatus = "系统缺少中文语音，请安装中文语音数据";
            pending = ""; notifyState(engineStatus, false); return;
        }
        ready = true;
        applyVoice();
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String utteranceId) {
                main.post(() -> { if (current(utteranceId)) notifyState("正在朗读回复…", true); });
            }
            @Override public void onDone(String utteranceId) {
                main.post(() -> {
                    if (current(utteranceId) && utteranceId.equals(finalUtterance)) {
                        activeToken = ""; abandonFocus(); notifyState(idleStatus(), false);
                    }
                });
            }
            @Override public void onError(String utteranceId) { speechError(utteranceId); }
            @Override public void onError(String utteranceId, int errorCode) { speechError(utteranceId); }
            @Override public void onStop(String utteranceId, boolean interrupted) {
                main.post(() -> { if (current(utteranceId)) stop(idleStatus()); });
            }
        });
        String queued = pending;
        pending = "";
        notifyState(idleStatus(), false);
        if (!queued.isEmpty()) speak(queued);
    }

    private boolean current(String id) { return !destroyed && id != null && !activeToken.isEmpty() && id.startsWith(activeToken); }
    private void speechError(String id) {
        main.post(() -> { if (current(id)) stop("朗读失败，请检查语音引擎、中文语音数据及媒体音量"); });
    }
    private String idleStatus() { return prefs.soundEnabled() ? engineStatus : "声音已关闭 · 回复只显示文字"; }
    public String status() { return idleStatus(); }
    private void notifyState(String status, boolean speaking) { if (!destroyed) listener.onState(status, speaking); }

    public void setEnabled(boolean enabled) {
        prefs.setSoundEnabled(enabled);
        if (!enabled) stop("声音已关闭 · 回复只显示文字");
        else notifyState(idleStatus(), false);
    }

    public List<Voice> voices() {
        List<Voice> result = new ArrayList<>();
        if (!ready || tts.getVoices() == null) return result;
        for (Voice voice : tts.getVoices()) if ("zh".equals(voice.getLocale().getLanguage())) result.add(voice);
        result.sort(Comparator.comparing(Voice::isNetworkConnectionRequired).thenComparing(Voice::getName));
        return result;
    }

    public List<TextToSpeech.EngineInfo> engines() {
        if (tts == null) return new ArrayList<>();
        try {
            List<TextToSpeech.EngineInfo> result = tts.getEngines();
            return result == null ? new ArrayList<>() : result;
        } catch (Exception error) {
            return new ArrayList<>();
        }
    }

    public String currentVoiceName() {
        Voice voice = resolveVoice(AssistantVoicePack.find(prefs.voicePack()));
        return voice == null ? "" : voice.getName();
    }

    private Voice resolveVoice(AssistantVoicePack.Pack pack) {
        if (!ready) return null;
        List<Voice> available = voices();
        if (available.isEmpty()) return null;

        String selected = prefs.voice();
        if (selected != null && !selected.isEmpty()) {
            for (Voice voice : available) if (selected.equals(voice.getName())) return voice;
        }

        Voice fallback = available.get(Math.floorMod(pack.voiceSlot, available.size()));
        int bestScore = score(fallback, pack) + 1;
        Voice best = fallback;
        for (Voice voice : available) {
            int score = score(voice, pack);
            if (score > bestScore) { bestScore = score; best = voice; }
        }
        return best;
    }

    private int score(Voice voice, AssistantVoicePack.Pack pack) {
        String details = voice.getName() == null ? "" : voice.getName().toLowerCase(Locale.ROOT);
        try { details += " " + String.join(" ", voice.getFeatures()); }
        catch (Exception ignored) { }
        details = details.toLowerCase(Locale.ROOT);

        int score = voice.isNetworkConnectionRequired() ? 0 : 3;
        String country = voice.getLocale() == null ? "" : voice.getLocale().getCountry();
        if ("CN".equalsIgnoreCase(country)) score += 8;
        else if ("TW".equalsIgnoreCase(country) || "HK".equalsIgnoreCase(country) || "MO".equalsIgnoreCase(country)) score += 1;
        boolean female = containsAny(details, "female", "woman", "女", "xiaoxiao", "xiaoyi",
                "yunxia", "yezi", "luna", "tingting", "huihui", "yating", "sumire", "ayumi");
        boolean male = containsAny(details, "male", "man", "男", "yunxi", "yunjian",
                "yunyang", "kangkang", "danny", "daniel", "alex", "liang");
        if (pack.preferredGender > 0) score += female ? 12 : male ? -12 : 0;
        if (pack.preferredGender < 0) score += male ? 12 : female ? -12 : 0;
        return score;
    }

    private boolean containsAny(String value, String... words) {
        for (String word : words) {
            if (word == null || word.isEmpty()) continue;
            if ("male".equals(word)) {
                // "female" must not be mistaken for "male".
                if (Pattern.compile("(?i)(?:^|[^a-z])male(?:$|[^a-z])").matcher(value).find()) return true;
                continue;
            }
            if (value.contains(word)) return true;
        }
        return false;
    }

    public void applyVoice() {
        if (!ready) return;
        AssistantVoicePack.Pack pack = AssistantVoicePack.find(prefs.voicePack());
        Voice voice = resolveVoice(pack);
        if (voice != null) tts.setVoice(voice);
        else tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
        tts.setPitch(clamp(pack.pitch * prefs.speechPitch(), 0.45f, 2.0f));
        tts.setSpeechRate(clamp(pack.rate * prefs.speechRate(), 0.5f, 2.0f));
        String voiceDescription = voice == null ? "系统默认中文音色" : compactVoiceName(voice);
        engineStatus = "自动朗读已开启 · " + pack.name + " · " + voiceDescription;
    }

    private float clamp(float value, float min, float max) { return Math.max(min, Math.min(max, value)); }

    private String compactVoiceName(Voice voice) {
        String name = voice.getName() == null ? "" : voice.getName();
        if (name.isEmpty()) return "系统音色";
        return name.length() > 24 ? name.substring(0, 21) + "…" : name;
    }

    public void speak(String markdown) {
        if (destroyed || !prefs.soundEnabled()) return;
        String text = AssistantText.spokenText(markdown);
        if (text.isEmpty()) return;
        if (!ready) {
            if (engineStatus.startsWith("正在")) pending = text;
            else notifyState(engineStatus, false);
            return;
        }
        stop(idleStatus());
        if (!requestFocus()) { notifyState("暂时无法播放语音，可稍后点回复重新朗读", false); return; }
        applyVoice();
        activeToken = java.util.UUID.randomUUID() + ":";
        List<String> chunks = AssistantText.speechChunks(text, Math.min(3000, TextToSpeech.getMaxSpeechInputLength()));
        finalUtterance = activeToken + (chunks.size() - 1);
        for (int i = 0; i < chunks.size(); i++) {
            Bundle options = new Bundle();
            int result = tts.speak(chunks.get(i), i == 0 ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD,
                    options, activeToken + i);
            if (result == TextToSpeech.ERROR) { stop("系统语音播放失败，请检查声音设置"); break; }
        }
    }

    public void stop(String description) {
        pending = ""; activeToken = ""; finalUtterance = "";
        if (tts != null) tts.stop();
        abandonFocus();
        notifyState(description, false);
    }

    private boolean requestFocus() {
        if (audio == null) return true;
        if (Build.VERSION.SDK_INT >= 26) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attributes).setOnAudioFocusChangeListener(focusListener, main).build();
            return audio.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }
        return audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    private void abandonFocus() {
        if (audio == null) return;
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) audio.abandonAudioFocusRequest(focusRequest);
        else audio.abandonAudioFocus(focusListener);
        focusRequest = null;
    }

    public void destroy() {
        destroyed = true;
        pending = ""; activeToken = "";
        abandonFocus();
        if (tts != null) { tts.stop(); tts.shutdown(); }
        main.removeCallbacksAndMessages(null);
    }
}
