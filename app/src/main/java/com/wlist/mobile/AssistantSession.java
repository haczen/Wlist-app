package com.wlist.mobile;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import androidx.lifecycle.AndroidViewModel;
import androidx.lifecycle.MutableLiveData;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Retains in-flight chat across rotation; each request captures its account and model. */
public final class AssistantSession extends AndroidViewModel {
    public final MutableLiveData<Integer> changes = new MutableLiveData<>(0);
    public final AssistantStore store;
    public final AssistantApi.Site site;
    public final List<AssistantStore.Message> messages = new ArrayList<>();
    public final List<AssistantStore.Profile> profiles = new ArrayList<>();
    public final List<String> siteModels = new ArrayList<>();
    public AssistantApi.Status status = new AssistantApi.Status();
    public String profileId;
    public String model;
    public String error = "";
    public String siteNotice = "正在读取网站助手…";
    public boolean busy;
    public boolean loadingStatus;
    public String draft = "";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private AssistantApi request;
    private AssistantStore.Message speechMessage;
    private int generation;
    private int revision;
    private boolean cleared;

    public AssistantSession(Application application) {
        super(application);
        store = new AssistantStore(application);
        site = new AssistantApi.Site(new AppPrefs(application));
        profileId = store.selectedProfile(site.scope);
        model = store.selectedModel(site.scope, profileId);
        try { profiles.addAll(store.profiles()); }
        catch (Exception problem) { error = "模型配置读取失败，加密数据仍保留。" + readable(problem); }
        try { messages.addAll(store.history(site.scope)); }
        catch (Exception problem) { error = "聊天记录读取失败：" + readable(problem); }
        if (!"site".equals(profileId) && selectedProfile() == null) { profileId = "site"; model = ""; }
        AssistantContext.refreshAsync(application, false);
        refreshSite();
    }

    public AssistantStore.Profile selectedProfile() {
        for (AssistantStore.Profile profile : profiles) if (profile.id.equals(profileId)) return profile;
        return null;
    }

    public String modelLabel() {
        if ("site".equals(profileId)) return "网站 · " + (model.isEmpty() ?
                (status.model.isEmpty() ? "当前模型" : status.model) : model);
        AssistantStore.Profile profile = selectedProfile();
        return (profile == null ? "自定义接口" : profile.name) + " · " + model;
    }

    public void select(String id, String selectedModel) {
        if (busy) return;
        profileId = id; model = selectedModel;
        store.select(site.scope, id, model);
        error = ""; publish();
    }

    public void reloadProfiles() {
        try {
            profiles.clear(); profiles.addAll(store.profiles());
            if (!"site".equals(profileId) && selectedProfile() == null) select("site", "");
        } catch (Exception problem) { error = "模型配置读取失败：" + readable(problem); }
        publish();
    }

    public void refreshSite() {
        if (busy || loadingStatus) return;
        if (site.baseUrl.isEmpty()) {
            siteNotice = "回上传页连接 WList 可沿用网站模型；也可在此添加自己的接口。";
            publish(); return;
        }
        loadingStatus = true;
        io.execute(() -> {
            try {
                AssistantApi api = new AssistantApi();
                AssistantApi.Status next = api.status(site);
                main.post(() -> {
                    if (cleared) return;
                    status = next;
                    siteNotice = site.cookie.isEmpty() ? "网站形象已同步 · 登录 WList 后可使用网站聊天" :
                            "own".equals(next.mode) ? "沿用网页已接入的个人模型 · App 独立接口可在模型设置中添加" :
                            !next.configured ? "网站未配置模型，可添加自己的接口" :
                            next.remaining < 0 ? "网站模型已连接" : "网站剩余聊天次数：" + next.remaining;
                    loadingStatus = false; publish();
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (cleared) return;
                    loadingStatus = false; siteNotice = "网站助手：" + readable(problem); publish();
                });
            }
        });
    }

    public void send(String input) {
        if (busy) return;
        String text = input.trim();
        if (text.isEmpty()) return;
        if (text.length() > 6000) { error = "单条消息最多 6000 字，请分段发送。"; publish(); return; }
        if ("site".equals(profileId) && site.cookie.isEmpty()) {
            error = "请回上传页登录 WList，或在“模型设置”中添加自己的接口。"; publish(); return;
        }
        AssistantStore.Profile profile = selectedProfile();
        if (!"site".equals(profileId) && (profile == null || model.isEmpty())) {
            error = "请先添加接口并选择模型。"; publish(); return;
        }
        AssistantStore.Message user = new AssistantStore.Message("user", text, modelLabel(), "sending");
        messages.add(user);
        while (messages.size() > 120) messages.remove(0);
        draft = "";
        start(user, profile);
    }

    public void retry() {
        if (busy || messages.isEmpty()) return;
        AssistantStore.Message last = messages.get(messages.size() - 1);
        if (!"user".equals(last.role) || !"failed".equals(last.state)) return;
        if ("site".equals(profileId) && site.cookie.isEmpty()) { error = "请先登录网站或选择自己的接口。"; publish(); return; }
        AssistantStore.Profile profile = selectedProfile();
        if (!"site".equals(profileId) && (profile == null || model.isEmpty())) { error = "请先选择可用的模型。"; publish(); return; }
        last.model = modelLabel(); last.state = "sending";
        start(last, profile);
    }

    private void start(AssistantStore.Message user, AssistantStore.Profile source) {
        final AssistantStore.Profile profile;
        try { profile = source == null ? null : AssistantStore.Profile.fromJson(source.toJson()); }
        catch (Exception problem) { user.state = "failed"; error = readable(problem); persist(); publish(); return; }
        final String selectedModel = model;
        final String label = modelLabel();
        final int run = ++generation;
        final AssistantApi api = new AssistantApi();
        request = api;
        List<AssistantStore.Message> history = new ArrayList<>();
        for (AssistantStore.Message message : messages) history.add(new AssistantStore.Message(message.role, message.content, message.model, message.state));
        error = ""; busy = true; persist(); publish();
        AssistantContext.refreshAsync(getApplication(), false);
        io.execute(() -> {
            try {
                String context = AssistantContext.line();
                AssistantApi.Reply reply = profile == null ? api.siteChat(site, selectedModel, history, context) :
                        api.chat(profile, selectedModel, history, context);
                main.post(() -> {
                    if (cleared || run != generation) return;
                    busy = false; request = null; user.state = "sent";
                    AssistantStore.Message answer = new AssistantStore.Message("assistant", reply.text, label, "sent");
                    messages.add(answer);
                    if (profile == null) {
                        status.remaining = reply.remaining;
                        if (!selectedModel.isEmpty()) status.model = selectedModel;
                        siteNotice = reply.remaining < 0 ? "网站模型已连接" : "网站剩余聊天次数：" + reply.remaining;
                    }
                    speechMessage = answer;
                    persist(); publish();
                });
            } catch (Exception problem) {
                main.post(() -> {
                    if (cleared || run != generation) return;
                    busy = false; request = null; user.state = "failed";
                    error = readable(problem); persist(); publish();
                });
            }
        });
    }

    public void cancel() {
        if (!busy) return;
        generation++;
        if (request != null) request.cancel();
        request = null; busy = false;
        for (AssistantStore.Message message : messages) if ("sending".equals(message.state)) message.state = "failed";
        error = "已停止等待回复，可使用当前选择的模型重试。";
        persist(); publish();
    }

    public void clearHistory() {
        if (busy) return;
        messages.clear(); speechMessage = null; error = ""; persist(); publish();
    }

    public AssistantStore.Message consumeSpeech() {
        AssistantStore.Message message = speechMessage;
        speechMessage = null;
        return message;
    }

    private void persist() {
        try { store.saveHistory(site.scope, messages); }
        catch (Exception problem) { error = "聊天记录未能保存：" + readable(problem); }
    }
    private void publish() { if (!cleared) changes.setValue(++revision); }

    public static String readable(Exception problem) {
        if (problem instanceof CancellationException) return "已停止生成";
        if (problem instanceof java.net.SocketTimeoutException) return "连接超时，请检查网络或稍后重试。";
        if (problem instanceof java.net.UnknownHostException) return "无法连接该域名，请检查地址和网络。";
        String message = problem.getMessage();
        return message == null || message.isEmpty() ? "暂时无法完成请求，请稍后重试。" : message;
    }

    @Override protected void onCleared() {
        cancel(); cleared = true;
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
    }
}
