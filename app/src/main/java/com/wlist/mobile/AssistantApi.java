package com.wlist.mobile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CancellationException;

/** WList's existing pet protocol and device-side OpenAI-compatible provider profiles. */
public final class AssistantApi {
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final String SYSTEM_PROMPT = "你是 WList 的守盘助手，温柔、亲切、尽职。请用中文自然聊天，回答清楚，适合朗读。"
            + "你可以解释文件上传和网盘用法，但不能查看、删除文件或修改权限；不要声称已经执行了这些操作。";
    private volatile HttpURLConnection active;
    private volatile boolean cancelled;

    public static final class Site {
        public String baseUrl;
        public String cookie;
        public String scope;
        public Site(AppPrefs prefs) {
            baseUrl = prefs.getServer(); cookie = prefs.getSessionCookie(); scope = AssistantStore.scope(prefs);
        }
    }

    public static final class Status {
        public boolean configured;
        public int remaining;
        public String mode = "";
        public String model = "";
        public String appearance = "rice";
        public static Status from(JSONObject data) {
            Status s = new Status();
            s.configured = data.optBoolean("configured");
            s.remaining = data.optInt("remaining", 0);
            s.mode = data.isNull("myMode") ? "" : data.optString("myMode");
            s.model = data.isNull("myModel") ? "" : data.optString("myModel");
            s.appearance = data.optString("petModel", "rice");
            return s;
        }
    }

    public static final class Reply {
        public final String text;
        public final int remaining;
        public Reply(String text, int remaining) { this.text = text; this.remaining = remaining; }
    }

    public static final class ApiError extends IOException {
        public final int status;
        private final String raw;
        ApiError(int status, String message, String raw) { super(message); this.status = status; this.raw = raw; }
    }

    public void cancel() {
        cancelled = true;
        HttpURLConnection connection = active;
        if (connection != null) connection.disconnect();
    }

    private void checkCancelled() {
        if (cancelled || Thread.currentThread().isInterrupted()) throw new CancellationException("已停止生成");
    }

    public static String normalizeBaseUrl(String value) throws IOException {
        String base = value.trim().replaceAll("/+$", "");
        base = base.replaceFirst("/(chat/completions|responses|models)$", "");
        URL url;
        try { url = new URL(base); }
        catch (Exception error) { throw new IOException("接口地址格式不正确。"); }
        if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getHost().isEmpty()) {
            throw new IOException("模型接口须使用 HTTPS，例如 https://你的接口域名/v1。");
        }
        if (url.getUserInfo() != null || url.getQuery() != null || url.getRef() != null) {
            throw new IOException("接口地址不能包含账号、查询参数或锚点，请把密钥填在 API Key 中。");
        }
        return base;
    }

    private String siteUrl(Site site, String path) throws Exception {
        String base = WlistApi.normalizeServer(site.baseUrl);
        URL parsed = new URL(base);
        if (parsed.getUserInfo() != null) throw new IOException("网站地址不能包含账号密码。");
        if (!site.cookie.isEmpty() && !"https".equalsIgnoreCase(parsed.getProtocol())) {
            throw new IOException("登录后的助手需要 HTTPS 网站地址。");
        }
        return base + path;
    }

    public Status status(Site site) throws Exception {
        return Status.from(json("GET", siteUrl(site, "/api/pet"), null, "", site.cookie));
    }

    public List<String> siteModels(Site site, boolean own) throws Exception {
        JSONObject data = json("GET", siteUrl(site, "/api/pet?models=1" + (own ? "&own=1" : "")), null, "", site.cookie);
        return stringModels(data.optJSONArray("models"));
    }

    public List<String> models(AssistantStore.Profile profile) throws Exception {
        String base = normalizeBaseUrl(profile.baseUrl);
        JSONObject data = compatible("GET", base, "/models", null, profile.apiKey);
        JSONArray rows = data.optJSONArray("data");
        if (rows == null) throw new IOException("接口没有返回兼容的模型列表。可手动填写模型名后保存。");
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) {
                String id = row.optString("id").trim();
                if (!id.isEmpty()) ids.add(id);
            }
        }
        if (ids.isEmpty()) throw new IOException("接口返回的模型列表为空。可手动填写模型名。");
        return new ArrayList<>(ids);
    }

    private static List<String> stringModels(JSONArray data) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        if (data != null) for (int i = 0; i < data.length(); i++) {
            String id = data.optString(i).trim();
            if (!id.isEmpty()) ids.add(id);
        }
        return new ArrayList<>(ids);
    }

    public Reply siteChat(Site site, String model, List<AssistantStore.Message> history, String context) throws Exception {
        if (site.cookie.isEmpty()) throw new IOException("请先回到上传页登录 WList，再使用网站助手；也可添加自己的模型接口。");
        Status status = status(site);
        // When the website uses a saved personal provider, its key/base URL are intentionally hidden.
        // Keep that configuration intact. A separate device profile can select any other provider.
        if (!model.isEmpty() && !model.equals(status.model)) {
            if ("own".equals(status.mode)) throw new IOException("网页正在使用已保存的个人接口。请选“跟随网站当前模型”，或在 App 新增独立接口配置。");
            json("PUT", siteUrl(site, "/api/pet"), new JSONObject().put("mySiteModel", model), "", site.cookie);
        }
        JSONArray messages = historyJson(history, 10);
        attachContext(messages, context);
        JSONObject data = json("POST", siteUrl(site, "/api/pet"),
                new JSONObject().put("messages", messages), "", site.cookie);
        String reply = data.optString("reply").trim();
        if (reply.isEmpty()) throw new IOException("网站助手没有返回文字。");
        return new Reply(reply, data.optInt("remaining", status.remaining));
    }

    public Reply chat(AssistantStore.Profile profile, String model, List<AssistantStore.Message> history, String context) throws Exception {
        String base = normalizeBaseUrl(profile.baseUrl);
        if (profile.apiKey.trim().isEmpty()) throw new IOException("请在模型配置里填写 API Key。");
        if (model.trim().isEmpty()) throw new IOException("请先选择模型。");
        String system = systemPrompt(context);
        JSONObject data;
        if ("responses".equals(profile.protocol)) {
            data = responses(base, profile.apiKey, model, history, system);
        } else {
            JSONArray messages = new JSONArray().put(new JSONObject().put("role", "system").put("content", system));
            JSONArray recent = historyJson(history, 20);
            for (int i = 0; i < recent.length(); i++) messages.put(recent.get(i));
            JSONObject body = new JSONObject().put("model", model).put("messages", messages)
                    .put("stream", false).put("max_tokens", 2048);
            try { data = compatible("POST", base, "/chat/completions", body, profile.apiKey); }
            catch (ApiError error) {
                boolean unsupported = error.status == 404 || error.status == 405 || error.status == 501 ||
                        (error.status == 400 && error.raw.matches("(?is).*(chat_completions_disabled|use.{0,60}/responses|/responses.{0,60}(only|required)).*"));
                if (!"auto".equals(profile.protocol) || !unsupported) throw error;
                data = responses(base, profile.apiKey, model, history, system);
            }
        }
        String text = replyText(data);
        if (text.isEmpty()) throw new IOException("接口未返回可显示的文字。请检查模型和所选协议。");
        return new Reply(text, -1);
    }

    /** The assistant's fixed persona, plus whatever the device currently knows about time and weather. */
    static String systemPrompt(String context) {
        if (context == null || context.trim().isEmpty()) return SYSTEM_PROMPT;
        return SYSTEM_PROMPT + "\n" + context + "。回答日期、时间、天气时请依据这些信息，不要编造。";
    }

    /**
     * The site keeps its own persona prompt, so the only channel to hand it the current time and
     * weather is a short note appended to the newest user turn. The app's own chat view never shows it.
     */
    static void attachContext(JSONArray messages, String context) throws Exception {
        if (context == null || context.trim().isEmpty() || messages.length() == 0) return;
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null || !"user".equals(message.optString("role"))) continue;
            message.put("content", message.optString("content")
                    + "\n\n（系统信息：" + context + "。回答日期、时间、天气时请依据这些信息，不要编造。）");
            return;
        }
    }

    private JSONObject responses(String base, String key, String model, List<AssistantStore.Message> history, String system) throws Exception {
        JSONObject body = new JSONObject().put("model", model).put("instructions", system)
                .put("input", historyJson(history, 20)).put("stream", false).put("max_output_tokens", 2048)
                .put("store", false);
        return compatible("POST", base, "/responses", body, key);
    }

    static JSONArray historyJson(List<AssistantStore.Message> history, int count) throws Exception {
        JSONArray data = new JSONArray();
        List<AssistantStore.Message> eligible = new ArrayList<>();
        for (AssistantStore.Message message : history) {
            if (!"failed".equals(message.state)) eligible.add(message);
        }
        for (int i = Math.max(0, eligible.size() - count); i < eligible.size(); i++) {
            AssistantStore.Message message = eligible.get(i);
            data.put(new JSONObject().put("role", message.role).put("content", message.content));
        }
        return data;
    }

    static String replyText(JSONObject data) {
        JSONArray choices = data.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject choice = choices.optJSONObject(0);
            JSONObject message = choice == null ? null : choice.optJSONObject("message");
            if (message != null) {
                String value = contentText(message.opt("content"));
                if (!value.isEmpty()) return value;
                String refusal = message.optString("refusal", "");
                if (!refusal.isEmpty()) return refusal;
            }
        }
        String direct = data.optString("output_text", "");
        if (!direct.isEmpty()) return direct.trim();
        StringBuilder text = new StringBuilder();
        JSONArray output = data.optJSONArray("output");
        if (output != null) for (int i = 0; i < output.length(); i++) {
            JSONObject item = output.optJSONObject(i);
            if (item == null || !"message".equals(item.optString("type"))) continue;
            String value = contentText(item.opt("content"));
            if (!value.isEmpty()) { if (text.length() > 0) text.append('\n'); text.append(value); }
        }
        return text.toString().trim();
    }

    private static String contentText(Object content) {
        if (content instanceof String) return ((String) content).trim();
        if (!(content instanceof JSONArray)) return "";
        StringBuilder text = new StringBuilder();
        JSONArray parts = (JSONArray) content;
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part == null) continue;
            String type = part.optString("type");
            if ("text".equals(type) || "output_text".equals(type) || "refusal".equals(type)) {
                text.append("refusal".equals(type) ? part.optString("refusal") : part.optString("text"));
            }
        }
        return text.toString().trim();
    }

    private JSONObject compatible(String method, String base, String path, JSONObject body, String key) throws Exception {
        try { return json(method, base + path, body, key, ""); }
        catch (ApiError error) {
            if (error.status != 404 || base.matches(".*/v[0-9]+$")) throw error;
            return json(method, base + "/v1" + path, body, key, "");
        }
    }

    JSONObject json(String method, String address, JSONObject body, String bearer, String cookie) throws Exception {
        checkCancelled();
        HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
        active = connection;
        try {
            connection.setInstanceFollowRedirects(false); // Never send credentials to a redirect target.
            connection.setRequestMethod(method);
            connection.setConnectTimeout(20_000);
            connection.setReadTimeout(90_000);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("User-Agent", "WListMobile/1.1");
            if (!bearer.isEmpty()) connection.setRequestProperty("Authorization", "Bearer " + bearer);
            if (!cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            if (body != null) {
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            }
            checkCancelled();
            int status = connection.getResponseCode();
            String text = read(connection, status);
            checkCancelled();
            JSONObject data = null;
            try { data = new JSONObject(text); } catch (Exception ignored) { }
            if (status < 200 || status >= 300) {
                String message = errorMessage(data, status);
                // Some upstream error responses echo the Authorization header. Never surface the key.
                if (!bearer.isEmpty()) message = message.replace(bearer, "[密钥已隐藏]");
                if (!cookie.isEmpty()) message = message.replace(cookie, "[会话已隐藏]");
                throw new ApiError(status, message, text);
            }
            if (data == null) throw new IOException("接口返回了非 JSON 内容，请检查是否误填了网页地址。");
            return data;
        } finally {
            if (active == connection) active = null;
            connection.disconnect();
        }
    }

    private String read(HttpURLConnection connection, int status) throws Exception {
        InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (stream == null) return "";
        try (InputStream input = stream; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int size;
            while ((size = input.read(buffer)) != -1) {
                checkCancelled();
                if (out.size() + size > MAX_RESPONSE_BYTES) throw new IOException("接口响应过大，请缩短对话或检查地址。");
                out.write(buffer, 0, size);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String errorMessage(JSONObject data, int status) {
        String hint = status == 401 ? "身份已过期或 API Key 无效" :
                status == 403 ? "没有访问权限" : status == 429 ? "请求过于频繁或额度不足" :
                status >= 300 && status < 400 ? "接口发生重定向，请填写最终 HTTPS 地址" : "接口请求失败";
        String detail = "";
        if (data != null) {
            Object error = data.opt("error");
            if (error instanceof JSONObject) detail = ((JSONObject) error).optString("message");
            else if (error instanceof String) detail = (String) error;
        }
        if (detail.length() > 400) detail = detail.substring(0, 400);
        return "HTTP " + status + " · " + (detail.isEmpty() ? hint : detail);
    }
}
