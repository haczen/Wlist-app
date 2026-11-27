package com.wlist.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;

/** Device-only profiles and per-website/account conversations. API keys never enter WebView. */
public final class AssistantStore {
    private static final String PROFILES_KEY = "assistant_profiles_enc_v1";
    private final AppPrefs secrets;
    private final SharedPreferences prefs;
    private final File directory;

    public AssistantStore(Context context) {
        Context app = context.getApplicationContext();
        secrets = new AppPrefs(app);
        prefs = app.getSharedPreferences("wlist_assistant", Context.MODE_PRIVATE);
        directory = new File(app.getFilesDir(), "assistant");
    }

    public static final class Profile {
        public String id = UUID.randomUUID().toString();
        public String name = "";
        public String baseUrl = "";
        public String apiKey = "";
        public String protocol = "auto";
        public final List<String> models = new ArrayList<>();

        public JSONObject toJson() throws Exception {
            return new JSONObject().put("id", id).put("name", name).put("baseUrl", baseUrl)
                    .put("apiKey", apiKey).put("protocol", protocol).put("models", new JSONArray(models));
        }

        public static Profile fromJson(JSONObject json) {
            Profile p = new Profile();
            p.id = json.optString("id", p.id);
            p.name = json.optString("name");
            p.baseUrl = json.optString("baseUrl");
            p.apiKey = json.optString("apiKey");
            p.protocol = json.optString("protocol", "auto");
            JSONArray models = json.optJSONArray("models");
            LinkedHashSet<String> unique = new LinkedHashSet<>();
            if (models != null) for (int i = 0; i < models.length(); i++) {
                String id = models.optString(i).trim();
                if (!id.isEmpty()) unique.add(id);
            }
            p.models.addAll(unique);
            return p;
        }

        @Override public String toString() { return name; }
    }

    public static final class Message {
        public String id = UUID.randomUUID().toString();
        public String role;
        public String content;
        public String model;
        public String state;
        public long time = System.currentTimeMillis();

        public Message(String role, String content, String model, String state) {
            this.role = role; this.content = content; this.model = model; this.state = state;
        }

        public JSONObject toJson() throws Exception {
            return new JSONObject().put("id", id).put("role", role).put("content", content)
                    .put("model", model).put("state", state).put("time", time);
        }
    }

    public synchronized List<Profile> profiles() throws Exception {
        List<Profile> result = new ArrayList<>();
        String raw = secrets.readEncrypted(PROFILES_KEY);
        if (raw.isEmpty()) return result;
        JSONArray data = new JSONArray(raw);
        for (int i = 0; i < data.length(); i++) result.add(Profile.fromJson(data.getJSONObject(i)));
        return result;
    }

    public synchronized void saveProfiles(List<Profile> profiles) throws Exception {
        JSONArray data = new JSONArray();
        for (Profile profile : profiles) data.put(profile.toJson());
        secrets.saveEncrypted(PROFILES_KEY, data.toString());
    }

    public static String scope(AppPrefs prefs) {
        // A guest and a signed-in account must never share conversation history.
        String user = prefs.getSessionCookie().isEmpty() ? "guest" : "user:" + prefs.getUsername();
        return prefs.getServer().replaceAll("/+$", "") + "\n" + user;
    }

    private static String hash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder out = new StringBuilder();
            for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
            return out.toString();
        } catch (Exception impossible) { throw new IllegalStateException(impossible); }
    }

    private AtomicFile historyFile(String scope) { return new AtomicFile(new File(directory, hash(scope) + ".json")); }

    public List<Message> history(String scope) throws Exception {
        List<Message> result = new ArrayList<>();
        AtomicFile file = historyFile(scope);
        if (!file.getBaseFile().exists()) return result;
        JSONArray data = new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
        for (int i = Math.max(0, data.length() - 120); i < data.length(); i++) {
            JSONObject json = data.getJSONObject(i);
            String role = json.optString("role");
            if (!"user".equals(role) && !"assistant".equals(role)) continue;
            Message message = new Message(role, json.optString("content"), json.optString("model"), json.optString("state", "sent"));
            message.id = json.optString("id", message.id);
            message.time = json.optLong("time", message.time);
            if ("sending".equals(message.state)) message.state = "failed";
            result.add(message);
        }
        return result;
    }

    public synchronized void saveHistory(String scope, List<Message> history) throws Exception {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new java.io.IOException("无法创建聊天记录目录。");
        JSONArray data = new JSONArray();
        for (int i = Math.max(0, history.size() - 120); i < history.size(); i++) data.put(history.get(i).toJson());
        AtomicFile file = historyFile(scope);
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            out.write(data.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (Exception error) {
            if (out != null) file.failWrite(out);
            throw error;
        }
    }

    public String selectedProfile(String scope) { return prefs.getString("profile_" + hash(scope), "site"); }
    public String selectedModel(String scope, String profileId) { return prefs.getString("model_" + hash(scope + profileId), ""); }
    public void select(String scope, String profileId, String model) {
        prefs.edit().putString("profile_" + hash(scope), profileId)
                .putString("model_" + hash(scope + profileId), model).apply();
    }
    public boolean soundEnabled() { return prefs.getBoolean("sound_enabled", true); }
    public void setSoundEnabled(boolean enabled) { prefs.edit().putBoolean("sound_enabled", enabled).apply(); }
    public float speechRate() { return prefs.getFloat("speech_rate", 1f); }
    public void setSpeechRate(float rate) { prefs.edit().putFloat("speech_rate", rate).apply(); }
    public float speechPitch() { return prefs.getFloat("speech_pitch", 1f); }
    public void setSpeechPitch(float pitch) { prefs.edit().putFloat("speech_pitch", pitch).apply(); }
    public String voice() { return prefs.getString("voice", ""); }
    public void setVoice(String voice) { prefs.edit().putString("voice", voice).apply(); }
    public String voicePack() { return prefs.getString("voice_pack", "natural"); }
    public void setVoicePack(String key) { prefs.edit().putString("voice_pack", key).apply(); }
    public String ttsEngine() { return prefs.getString("tts_engine", ""); }
    public void setTtsEngine(String packageName) { prefs.edit().putString("tts_engine", packageName).apply(); }
    public String appearance() { return prefs.getString("appearance", "site"); }
    public void setAppearance(String key) { prefs.edit().putString("appearance", key).apply(); }
    public String neuralReferenceAudio() { return prefs.getString("neural_reference_audio", ""); }
    public void setNeuralReferenceAudio(String value) { prefs.edit().putString("neural_reference_audio", value == null ? "" : value).apply(); }
    public String neuralReferenceText() { return prefs.getString("neural_reference_text", ""); }
    public void setNeuralReferenceText(String value) { prefs.edit().putString("neural_reference_text", value == null ? "" : value).apply(); }
    public boolean neuralVoiceEnabled() { return prefs.getBoolean("neural_voice_enabled", false); }
    public void setNeuralVoiceEnabled(boolean value) { prefs.edit().putBoolean("neural_voice_enabled", value).apply(); }
    public boolean locationPromptDone() { return prefs.getBoolean("location_prompt_done", false); }
    public void markLocationPrompt() { prefs.edit().putBoolean("location_prompt_done", true).apply(); }
}
