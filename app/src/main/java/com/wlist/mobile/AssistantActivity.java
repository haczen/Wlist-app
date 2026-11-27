package com.wlist.mobile;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.ViewModelProvider;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native companion chat, model profiles and automatic Chinese speech. */
public final class AssistantActivity extends AppCompatActivity {
    private static final int VOICE_INPUT = 2101;
    private static final int MIC_PERMISSION = 2102;
    private static final int PICK_REFERENCE_AUDIO = 2103;
    private static final int LOCATION_PERMISSION = 2104;
    private static final int INK = 0xFF164E63, TEAL = 0xFF087E8B, MUTED = 0xFF586F7C;
    private static final int BACKGROUND = 0xFFF5F8FA, BORDER = 0xFFDFE8EC;
    private AssistantSession session;
    private AssistantSpeech speech;
    private AssistantAvatar avatar;
    private LinearLayout messagesBox, avatarCard;
    private ScrollView messagesScroll;
    private TextView siteNotice, speechNotice, errorLabel;
    private EditText input;
    private Button chooseModel, send, retry, menu;
    private SwitchCompat sound;
    private boolean resumed;
    private boolean forceScroll;
    private String renderedMessages = "";
    private final ExecutorService settingsIo = Executors.newSingleThreadExecutor();
    private AssistantApi settingsRequest;
    private boolean settingsBusy;
    private AssistantVoiceInput localVoiceInput;
    private boolean waitingForMicPermission;
    private boolean dictationActive;
    private Uri pendingReferenceAudio;
    private AssistantNeuralSpeech neuralSpeech;
    private boolean neuralUiBusy;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        session = new ViewModelProvider(this).get(AssistantSession.class);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        int systemUi = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (android.os.Build.VERSION.SDK_INT >= 26) systemUi |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        getWindow().getDecorView().setSystemUiVisibility(systemUi);
        buildPage();
        speech = new AssistantSpeech(this, session.store, (description, speaking) -> {
            if (speechNotice != null) speechNotice.setText(description);
            if (avatar != null) avatar.setSpeaking(speaking);
        });
        speechNotice.setText(assistantVoiceStatus());
        if (neuralSpeech != null) neuralSpeech.setListener(neuralListener());
        session.changes.observe(this, revision -> update());
        if (state != null) input.setText(state.getString("draft", session.draft));
        else input.setText(session.draft);
        requestLocationOnce();
        warmNeural();
    }

    private AssistantNeuralSpeech.Listener neuralListener() {
        return new AssistantNeuralSpeech.Listener() {
            @Override public void onState(String description, boolean speaking) {
                if (speechNotice != null) speechNotice.setText(description);
                if (avatar != null) avatar.setSpeaking(speaking);
            }
            @Override public void onFallback(String markdown) {
                speech.speak(markdown);
            }
        };
    }

    /** Loads the neural engine while the user is still typing, so the reply's first words start sooner. */
    private void warmNeural() {
        if (!session.store.soundEnabled() || !session.store.neuralVoiceEnabled()) return;
        if (neuralSpeech == null) {
            neuralSpeech = new AssistantNeuralSpeech(this, session.store, neuralListener());
        }
        // warmUp is idempotent: it reloads only if the engine was released under memory pressure.
        neuralSpeech.warmUp();
    }

    /** Weather context needs the coarse location; ask once and never nag again. */
    private void requestLocationOnce() {
        if (AssistantContext.hasLocationPermission(this) || session.store.locationPromptDone()) return;
        session.store.markLocationPrompt();
        ActivityCompat.requestPermissions(this,
                new String[]{Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_PERMISSION);
    }

    private void buildPage() {
        LinearLayout page = column();
        page.setBackgroundColor(BACKGROUND);
        page.setPadding(dp(16), dp(8), dp(16), dp(12));

        LinearLayout header = row();
        Button back = action("返回");
        back.setContentDescription("返回文件上传页");
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(62), dp(48)));
        TextView title = label("守盘助手", 20, INK, true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        sound = new SwitchCompat(this);
        sound.setText("朗读"); sound.setTextSize(14); sound.setTextColor(INK);
        sound.setChecked(session.store.soundEnabled());
        sound.setContentDescription("自动朗读助手的新回复，关闭会立即停止声音");
        sound.setMinHeight(dp(48));
        sound.setOnCheckedChangeListener((button, enabled) -> { if (speech != null) speech.setEnabled(enabled); });
        header.addView(sound);
        page.addView(header);

        LinearLayout selector = row();
        chooseModel = action("选择聊天模型");
        chooseModel.setMaxLines(2); chooseModel.setEllipsize(TextUtils.TruncateAt.END);
        chooseModel.setOnClickListener(v -> showModelPicker());
        selector.addView(chooseModel, new LinearLayout.LayoutParams(0, dp(54), 1));
        menu = action("设置"); menu.setContentDescription("模型、形象、声音和聊天记录设置");
        menu.setOnClickListener(v -> showSettings());
        LinearLayout.LayoutParams menuLp = new LinearLayout.LayoutParams(dp(68), dp(54));
        menuLp.leftMargin = dp(8); selector.addView(menu, menuLp);
        page.addView(selector, top(6));

        avatarCard = row();
        avatarCard.setBackground(round(0xFFE7F4F5, 18));
        avatarCard.setPadding(dp(8), dp(4), dp(12), dp(4));
        avatar = new AssistantAvatar(this);
        avatarCard.addView(avatar, new LinearLayout.LayoutParams(dp(112), dp(136)));
        LinearLayout introduction = column();
        introduction.addView(label("文件在上传，我也在这里", 16, INK, true));
        TextView hint = label("想聊什么就告诉我。开启朗读后，我会把新回复念给你听。", 13, MUTED, false);
        introduction.addView(hint, top(6));
        Button appearance = action("换个形象"); appearance.setOnClickListener(v -> showAppearance());
        introduction.addView(appearance, new LinearLayout.LayoutParams(-1, dp(44)));
        avatarCard.addView(introduction, new LinearLayout.LayoutParams(0, -2, 1));
        page.addView(avatarCard, top(8));

        siteNotice = label("", 12, MUTED, false);
        siteNotice.setMaxLines(2); siteNotice.setEllipsize(TextUtils.TruncateAt.END);
        page.addView(siteNotice, top(7));

        messagesScroll = new ScrollView(this);
        messagesScroll.setFillViewport(true);
        messagesBox = column(); messagesBox.setPadding(0, dp(8), 0, dp(12));
        messagesScroll.addView(messagesBox, new ScrollView.LayoutParams(-1, -2));
        page.addView(messagesScroll, new LinearLayout.LayoutParams(-1, 0, 1));

        errorLabel = label("", 13, 0xFFB54735, false);
        page.addView(errorLabel, top(4));
        retry = action("使用当前模型重试上一条");
        retry.setOnClickListener(v -> { forceScroll = true; session.retry(); });
        page.addView(retry, new LinearLayout.LayoutParams(-1, dp(44)));

        LinearLayout composer = row();
        input = field("和守盘助手聊聊…", false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMaxLines(4); input.setMinLines(1); input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((view, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND) { sendMessage(); return true; }
            return false;
        });
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { session.draft = s.toString(); }
            @Override public void afterTextChanged(android.text.Editable editable) { }
        });
        composer.addView(input, new LinearLayout.LayoutParams(0, -2, 1));
        send = primary("发送"); send.setOnClickListener(v -> {
            if (dictationActive) stopLocalDictation();
            else if (session.busy) session.cancel();
            else sendMessage();
        });
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(74), dp(52));
        sendLp.leftMargin = dp(8); composer.addView(send, sendLp);
        page.addView(composer, top(8));

        LinearLayout voiceRow = row();
        Button dictate = action("语音输入"); dictate.setOnClickListener(v -> voiceInput());
        voiceRow.addView(dictate, new LinearLayout.LayoutParams(dp(94), dp(44)));
        speechNotice = label("", 12, MUTED, false); speechNotice.setMaxLines(2);
        voiceRow.addView(speechNotice, new LinearLayout.LayoutParams(0, -2, 1));
        Button stopSpeech = action("停读"); stopSpeech.setOnClickListener(v -> {
            if (speech != null) speech.stop("已停止本次朗读 · 下次新回复仍会自动朗读");
            if (neuralSpeech != null) neuralSpeech.stop();
        });
        voiceRow.addView(stopSpeech, new LinearLayout.LayoutParams(dp(60), dp(44)));
        page.addView(voiceRow, top(2));
        setContentView(page);
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(page, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars());
            androidx.core.graphics.Insets ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
            page.setPadding(dp(16) + bars.left, dp(8) + bars.top, dp(16) + bars.right, dp(12) + Math.max(bars.bottom, ime.bottom));
            boolean imeVisible = insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime());
            avatarCard.setVisibility(imeVisible ? View.GONE : View.VISIBLE);
            if (imeVisible) messagesScroll.post(() -> messagesScroll.fullScroll(View.FOCUS_DOWN));
            return insets;
        });
    }

    private void sendMessage() {
        String text = input.getText().toString();
        if (text.trim().isEmpty() || session.busy) return;
        speech.stop(speech.status());
        forceScroll = true;
        session.send(text);
        if (session.busy) input.setText("");
    }

    private void update() {
        chooseModel.setText(session.modelLabel() + "  ·  切换");
        chooseModel.setEnabled(!session.busy);
        menu.setEnabled(!session.busy);
        send.setText(session.busy ? "停止" : "发送");
        siteNotice.setText("site".equals(session.profileId) ? session.siteNotice : "使用本机保存的接口配置 · 对话会发送至你选择的模型服务");
        errorLabel.setText(session.error);
        errorLabel.setVisibility(session.error.isEmpty() ? View.GONE : View.VISIBLE);
        AssistantStore.Message last = session.messages.isEmpty() ? null : session.messages.get(session.messages.size() - 1);
        retry.setVisibility(!session.busy && last != null && "failed".equals(last.state) ? View.VISIBLE : View.GONE);
        String appearance = session.store.appearance();
        avatar.setModel("site".equals(appearance) ? session.status.appearance : appearance);
        StringBuilder signature = new StringBuilder().append(session.busy);
        for (AssistantStore.Message message : session.messages) signature.append(message.id).append(message.state);
        if (!signature.toString().equals(renderedMessages)) {
            renderedMessages = signature.toString(); renderMessages();
        }
        speakPending();
    }

    private void renderMessages() {
        View child = messagesScroll.getChildAt(0);
        boolean atBottom = child == null || child.getHeight() - messagesScroll.getScrollY() - messagesScroll.getHeight() < dp(90);
        messagesBox.removeAllViews();
        if (session.messages.isEmpty()) {
            TextView welcome = label("我在这里陪你守盘。\n\n先选一个模型，再告诉我今天想聊什么吧。", 16, MUTED, false);
            welcome.setPadding(dp(18), dp(30), dp(18), dp(18));
            messagesBox.addView(welcome);
        }
        for (AssistantStore.Message message : session.messages) {
            boolean own = "user".equals(message.role);
            LinearLayout outer = column();
            outer.setGravity(own ? Gravity.END : Gravity.START);
            TextView name = label(own ? "我" : "守盘助手 · " + message.model, 11, MUTED, false);
            name.setMaxLines(2); outer.addView(name, top(3));
            TextView bubble = label(message.content, 16, INK, false);
            bubble.setTextIsSelectable(true);
            bubble.setPadding(dp(14), dp(10), dp(14), dp(10));
            bubble.setBackground(round(own ? 0xFFDCEFF0 : Color.WHITE, 16));
            bubble.setLineSpacing(dp(3), 1f);
            bubble.setMaxWidth(getResources().getDisplayMetrics().widthPixels - dp(50));
            outer.addView(bubble, top(5));
            if (!own) {
                LinearLayout controls = row();
                Button read = action("朗读");
                read.setOnClickListener(v -> {
                    if (!session.store.soundEnabled()) toast("先打开右上角的朗读开关，再点这条回复朗读。");
                    else speakMessage(message.content);
                });
                controls.addView(read, new LinearLayout.LayoutParams(dp(66), dp(44)));
                Button copy = action("复制");
                copy.setOnClickListener(v -> {
                    ClipboardManager manager = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (manager != null) manager.setPrimaryClip(ClipData.newPlainText("守盘助手回复", message.content));
                    toast("已复制回复");
                });
                controls.addView(copy, new LinearLayout.LayoutParams(dp(66), dp(44)));
                outer.addView(controls);
            } else if ("failed".equals(message.state)) outer.addView(label("未收到回复 · 可重试", 12, 0xFFB54735, false), top(4));
            messagesBox.addView(outer, top(12));
        }
        if (session.busy) {
            LinearLayout waiting = row();
            ProgressBar progress = new ProgressBar(this); waiting.addView(progress, new LinearLayout.LayoutParams(dp(22), dp(22)));
            TextView hint = label("正在等「" + session.modelLabel() + "」回复…", 13, MUTED, false);
            hint.setPadding(dp(8), 0, 0, 0); waiting.addView(hint, new LinearLayout.LayoutParams(0, -2, 1));
            messagesBox.addView(waiting, top(14));
        }
        if (atBottom || forceScroll) messagesScroll.post(() -> messagesScroll.fullScroll(View.FOCUS_DOWN));
        forceScroll = false;
    }

    private void speakPending() {
        if (!resumed || speech == null) return;
        AssistantStore.Message message = session.consumeSpeech();
        if (message != null) speakMessage(message.content);
    }

    private void showSettings() {
        new AlertDialog.Builder(this).setTitle("助手设置")
                .setItems(new String[]{"对话上下文（日期·天气）", "模型接口设置", "助手形象", "声音和语音包", "清空当前对话", "刷新网站状态"}, (dialog, which) -> {
                    if (which == 0) showContextInfo();
                    if (which == 1) showProfiles();
                    if (which == 2) showAppearance();
                    if (which == 3) showSoundSettings();
                    if (which == 4) new AlertDialog.Builder(this).setTitle("清空当前对话？")
                            .setMessage("只清空当前网站和账号在这台手机上的对话。模型配置会保留。")
                            .setNegativeButton("取消", null).setPositiveButton("清空", (d, w) -> {
                                speech.stop(speech.status()); session.clearHistory();
                            }).show();
                    if (which == 5) session.refreshSite();
                }).setNegativeButton("返回", null).show();
    }

    /** Shows exactly what the assistant is told about the world, and lets the user refresh or grant location. */
    private void showContextInfo() {
        String problem = AssistantContext.lastProblem();
        String body = "发送消息时会附带这一行给当前模型：\n\n" + AssistantContext.line() + "\n\n"
                + (AssistantContext.weatherReady() ? "天气已就绪，45 分钟内不会重复请求。"
                : problem.isEmpty() ? (AssistantContext.hasLocationPermission(this)
                    ? "正在尝试获取位置和天气；网络不通时只有日期。" : "尚未授权大致位置，目前只有日期。")
                : "上次获取没有成功：" + problem);
        new AlertDialog.Builder(this).setTitle("对话上下文")
                .setMessage(body)
                .setPositiveButton("刷新", (dialog, which) -> {
                    if (AssistantContext.hasLocationPermission(this)) {
                        AssistantContext.refreshAsync(this, true);
                        toast("正在后台重新获取位置和天气，稍后再打开可看到更新。");
                    } else {
                        requestLocationOnce();
                        toast("已请求位置权限，授权后会自动获取天气。");
                    }
                })
                .setNegativeButton("返回", null)
                .show();
    }

    private void showModelPicker() {
        if (session.busy) return;
        LinearLayout box = dialogBox();
        List<String> names = new ArrayList<>(); names.add("网站当前配置");
        for (AssistantStore.Profile profile : session.profiles) names.add(profile.name);
        Spinner providers = spinner(names);
        box.addView(label("选择接口", 13, MUTED, true)); box.addView(providers);
        AutoCompleteTextView model = new AutoCompleteTextView(this);
        styleField(model, "选择或填写模型 ID"); model.setSingleLine(); model.setThreshold(0);
        box.addView(label("聊天模型", 13, MUTED, true), top(12)); box.addView(model);
        TextView notice = label("", 12, MUTED, false); box.addView(notice, top(8));
        final int[] selected = {0};
        for (int i = 0; i < session.profiles.size(); i++) if (session.profiles.get(i).id.equals(session.profileId)) selected[0] = i + 1;
        Runnable populate = () -> {
            int index = providers.getSelectedItemPosition();
            List<String> models = new ArrayList<>();
            if (index == 0) {
                if (!session.status.model.isEmpty()) models.add(session.status.model);
                if (!"own".equals(session.status.mode)) for (String id : session.siteModels) if (!models.contains(id)) models.add(id);
                model.setHint("留空：跟随网页当前模型");
                model.setEnabled(!"own".equals(session.status.mode));
                model.setText("site".equals(session.profileId) ? session.model : session.store.selectedModel(session.site.scope, "site"), false);
                if ("own".equals(session.status.mode)) model.setText("", false);
                notice.setText("own".equals(session.status.mode) ? "网页当前使用个人接口：" + session.status.model + "。可沿用它，或在本机添加其他接口。" :
                        "留空会跟随网页配置；可获取站内清单后选择。网站账号权限和额度仍然有效。");
            } else {
                AssistantStore.Profile profile = session.profiles.get(index - 1);
                models.addAll(profile.models);
                String saved = profile.id.equals(session.profileId) ? session.model : session.store.selectedModel(session.site.scope, profile.id);
                if (saved.isEmpty() && !models.isEmpty()) saved = models.get(0);
                model.setEnabled(true); model.setHint("选择或填写模型 ID"); model.setText(saved, false);
                notice.setText("已保存 " + models.size() + " 个模型 · " + profile.baseUrl + "\n切换模型会继续当前上下文，想重新聊可在设置中清空对话。");
            }
            model.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, models));
            model.setOnClickListener(v -> model.showDropDown());
        };
        providers.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { populate.run(); }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        providers.setSelection(selected[0]);
        Button fetch = action("获取这个接口的模型列表"); box.addView(fetch, top(10));
        Button add = action("新增 / 编辑接口"); box.addView(add, top(6));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("切换聊天模型").setView(box)
                .setNegativeButton("取消", null).setPositiveButton("使用此模型", null).create();
        dialog.setOnShowListener(ignored -> {
            populate.run();
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                int index = providers.getSelectedItemPosition();
                String id = model.getText().toString().trim();
                if (index == 0) session.select("site", id);
                else {
                    if (id.isEmpty()) { model.setError("请选择或填写一个模型 ID"); return; }
                    AssistantStore.Profile profile = session.profiles.get(index - 1);
                    try {
                        if (!profile.models.contains(id)) { profile.models.add(id); session.store.saveProfiles(session.profiles); }
                        session.select(profile.id, id);
                    } catch (Exception error) { notice.setText(AssistantSession.readable(error)); return; }
                }
                dialog.dismiss();
            });
        });
        add.setOnClickListener(v -> { dialog.dismiss(); showProfiles(); });
        fetch.setOnClickListener(v -> {
            int index = providers.getSelectedItemPosition();
            if (index == 0 && "own".equals(session.status.mode)) { notice.setText("网页个人接口请沿用当前模型，或新增本机接口后选择更多模型。"); return; }
            runSettings(fetch, notice, api -> index == 0 ? api.siteModels(session.site, false) : api.models(session.profiles.get(index - 1)), ids -> {
                if (!dialog.isShowing()) return;
                if (index == 0) { session.siteModels.clear(); session.siteModels.addAll(ids); }
                else {
                    AssistantStore.Profile profile = session.profiles.get(index - 1);
                    LinkedHashSet<String> merged = new LinkedHashSet<>(profile.models); merged.addAll(ids);
                    profile.models.clear(); profile.models.addAll(merged); session.store.saveProfiles(session.profiles);
                }
                populate.run(); notice.setText("已获取 " + ids.size() + " 个模型。点模型输入框即可选，也可手动填写。" );
                model.showDropDown();
            });
        });
        dialog.show();
    }

    private void showProfiles() {
        List<String> items = new ArrayList<>(); items.add("＋ 新增模型接口");
        for (AssistantStore.Profile profile : session.profiles) items.add(profile.name + " · " + profile.models.size() + " 个模型");
        new AlertDialog.Builder(this).setTitle("多个接口分别保存，随时切换")
                .setItems(items.toArray(new String[0]), (dialog, which) -> editProfile(which == 0 ? null : session.profiles.get(which - 1)))
                .setNegativeButton("返回", null).show();
    }

    private void editProfile(AssistantStore.Profile original) {
        LinearLayout box = dialogBox();
        EditText name = labeledField(box, "配置名称", "例如：日常聊天 / 备用接口", false);
        EditText base = labeledField(box, "API 地址", "https://你的接口域名/v1", false);
        base.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText key = labeledField(box, "API Key", original == null ? "输入此接口的密钥" : "已加密保存；留空沿用原密钥", true);
        box.addView(label("接口协议", 13, MUTED, true), top(12));
        Spinner protocol = spinner(java.util.Arrays.asList("自动：Chat Completions / Responses", "Chat Completions", "Responses"));
        box.addView(protocol);
        EditText models = labeledField(box, "模型 ID（每行一个，可添加多个）", "填写服务商提供的模型 ID，也可用下方按钮获取", false);
        models.setSingleLine(false); models.setMaxLines(5); models.setMinLines(2);
        models.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        TextView notice = label("兼容上述协议的服务可接入。密钥在本机加密保存；对话会发送到该接口。", 12, MUTED, false);
        box.addView(notice, top(10));
        Button fetch = action("测试地址并获取模型列表"); box.addView(fetch, top(8));
        if (original != null) {
            name.setText(original.name); base.setText(original.baseUrl); models.setText(TextUtils.join("\n", original.models));
            protocol.setSelection("responses".equals(original.protocol) ? 2 : "chat".equals(original.protocol) ? 1 : 0);
        }
        ScrollView scroll = new ScrollView(this); scroll.addView(box);
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(original == null ? "新增模型接口" : "编辑模型接口")
                .setView(scroll).setNegativeButton("取消", null).setPositiveButton("保存", null);
        if (original != null) builder.setNeutralButton("删除此配置", null);
        AlertDialog dialog = builder.create();
        fetch.setOnClickListener(v -> {
            try {
                AssistantStore.Profile pending = profileFromFields(original, name, base, key, models, protocol, false);
                runSettings(fetch, notice, api -> api.models(pending), ids -> {
                    if (!dialog.isShowing()) return;
                    LinkedHashSet<String> merged = parseModels(models.getText().toString()); merged.addAll(ids);
                    models.setText(TextUtils.join("\n", merged));
                    notice.setText("地址与密钥已通过模型列表验证，共 " + ids.size() + " 个模型。实际聊天以所选模型的回复为准。" );
                });
            } catch (Exception error) { notice.setText(AssistantSession.readable(error)); }
        });
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    AssistantStore.Profile profile = profileFromFields(original, name, base, key, models, protocol, true);
                    List<AssistantStore.Profile> saved = new ArrayList<>(session.profiles);
                    int index = original == null ? -1 : saved.indexOf(original);
                    if (index >= 0) saved.set(index, profile); else saved.add(profile);
                    session.store.saveProfiles(saved); session.reloadProfiles();
                    String selected = profile.models.contains(session.model) ? session.model : profile.models.get(0);
                    session.select(profile.id, selected); dialog.dismiss(); toast("模型接口已加密保存，可在聊天页切换模型");
                } catch (Exception error) { notice.setText(AssistantSession.readable(error)); }
            });
            if (original != null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v ->
                    new AlertDialog.Builder(this).setTitle("删除「" + original.name + "」？")
                            .setMessage("从本机删除这个接口的密钥与模型列表。")
                            .setNegativeButton("取消", null).setPositiveButton("删除", (d, w) -> {
                                try {
                                    List<AssistantStore.Profile> saved = new ArrayList<>(session.profiles); saved.remove(original);
                                    session.store.saveProfiles(saved); session.reloadProfiles(); dialog.dismiss();
                                } catch (Exception error) { notice.setText(AssistantSession.readable(error)); }
                            }).show());
        });
        dialog.show();
    }

    private AssistantStore.Profile profileFromFields(AssistantStore.Profile original, EditText name, EditText base, EditText key,
                                                     EditText models, Spinner protocol, boolean saving) throws Exception {
        AssistantStore.Profile profile = new AssistantStore.Profile();
        if (original != null) profile.id = original.id;
        profile.name = name.getText().toString().trim();
        profile.baseUrl = AssistantApi.normalizeBaseUrl(base.getText().toString());
        profile.apiKey = key.getText().toString().trim();
        if (profile.apiKey.isEmpty() && original != null) profile.apiKey = original.apiKey;
        if (profile.apiKey.isEmpty()) throw new java.io.IOException("请填写 API Key。");
        if (profile.apiKey.matches("(?s).*\\s.*")) throw new java.io.IOException("API Key 不能包含空格或换行，请检查复制的内容。");
        profile.protocol = protocol.getSelectedItemPosition() == 2 ? "responses" : protocol.getSelectedItemPosition() == 1 ? "chat" : "auto";
        profile.models.addAll(parseModels(models.getText().toString()));
        if (saving && profile.name.isEmpty()) throw new java.io.IOException("给这个接口起个名称，方便以后切换。");
        if (saving && profile.models.isEmpty()) throw new java.io.IOException("请至少填写一个模型 ID，或先获取模型列表。");
        return profile;
    }

    private LinkedHashSet<String> parseModels(String text) {
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (String line : text.split("[\r\n,，]+")) if (!line.trim().isEmpty()) ids.add(line.trim());
        return ids;
    }

    private interface ModelRequest { List<String> run(AssistantApi api) throws Exception; }
    private interface ModelResult { void accept(List<String> models) throws Exception; }
    private void runSettings(Button button, TextView notice, ModelRequest request, ModelResult result) {
        if (settingsBusy) { notice.setText("已有接口请求正在进行，请稍候。"); return; }
        settingsBusy = true; button.setEnabled(false); notice.setText("正在连接，请稍候…");
        AssistantApi api = new AssistantApi(); settingsRequest = api;
        settingsIo.execute(() -> {
            try {
                List<String> models = request.run(api);
                runOnUiThread(() -> {
                    settingsBusy = false; settingsRequest = null;
                    if (isDestroyed()) return;
                    button.setEnabled(true);
                    try { result.accept(models); }
                    catch (Exception error) { notice.setText(AssistantSession.readable(error)); }
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    settingsBusy = false; settingsRequest = null;
                    if (isDestroyed()) return;
                    button.setEnabled(true); notice.setText(AssistantSession.readable(error) + "\n模型列表不可用时，可手动填写 ID。");
                });
            }
        });
    }

    private void showAppearance() {
        String[] keys = {"site", "shizuku", "tororo", "hijiki", "rice", "hiyori"};
        String[] names = {"跟随网站管理员的形象", "小雫 · Shizuku", "白猫 · Tororo", "黑猫 · Hijiki", "饭团 · Rice", "日和 · Hiyori"};
        int selected = 0;
        for (int i = 0; i < keys.length; i++) if (keys[i].equals(session.store.appearance())) selected = i;
        new AlertDialog.Builder(this).setTitle("守盘助手形象")
                .setSingleChoiceItems(names, selected, (dialog, which) -> {
                    session.store.setAppearance(keys[which]); update(); dialog.dismiss();
                }).setNegativeButton("返回", null).show();
    }

    private void showSoundSettings() {
        LinearLayout box = dialogBox();
        box.addView(label("开启右上角朗读后，每条新回复都会自动念出。关闭会立即停止，并记住你的选择。", 14, INK, false));

        AssistantVoicePack.Pack pack = AssistantVoicePack.find(session.store.voicePack());
        box.addView(label("语音包", 13, MUTED, true), top(14));
        Button packChoice = action(pack.buttonText());
        packChoice.setBackground(round(0xFFEFF7F8, 14));
        box.addView(packChoice);
        TextView packDetail = label(pack.description + String.format(Locale.CHINA,
                "\n基础音调 %.2f · 基础语速 %.2f；可再用下方滑杆微调", pack.pitch, pack.rate), 12, MUTED, false);
        box.addView(packDetail, top(4));
        TextView status = label("", 12, MUTED, false);
        packChoice.setOnClickListener(v -> showVoicePacks(packChoice, packDetail, status));

        box.addView(label("语速倍数", 13, MUTED, true), top(14));
        TextView rateLabel = label(String.format(Locale.CHINA, "%.2f 倍", session.store.speechRate()), 14, INK, false);
        box.addView(rateLabel);
        SeekBar rate = new SeekBar(this); rate.setMax(100);
        rate.setProgress(Math.round((session.store.speechRate() - .5f) * 100));
        box.addView(rate, new LinearLayout.LayoutParams(-1, dp(48)));
        rate.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                rateLabel.setText(String.format(Locale.CHINA, "%.2f 倍", .5f + value / 100f));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                session.store.setSpeechRate(.5f + bar.getProgress() / 100f); speech.applyVoice();
            }
        });

        box.addView(label("音调微调", 13, MUTED, true), top(8));
        TextView pitchLabel = label(String.format(Locale.CHINA, "%.2f 倍", session.store.speechPitch()), 14, INK, false);
        box.addView(pitchLabel);
        SeekBar pitch = new SeekBar(this); pitch.setMax(100);
        pitch.setProgress(Math.round((session.store.speechPitch() - .6f) * 100));
        box.addView(pitch, new LinearLayout.LayoutParams(-1, dp(48)));
        pitch.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                pitchLabel.setText(String.format(Locale.CHINA, "%.2f 倍", .6f + value / 100f));
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                session.store.setSpeechPitch(.6f + bar.getProgress() / 100f); speech.applyVoice();
            }
        });

        box.addView(label("语音引擎", 13, MUTED, true), top(12));
        List<TextToSpeech.EngineInfo> engines = speech.engines();
        List<String> engineNames = new ArrayList<>(); engineNames.add("系统默认引擎");
        int selectedEngine = 0;
        String currentEngine = session.store.ttsEngine();
        for (int i = 0; i < engines.size(); i++) {
            TextToSpeech.EngineInfo info = engines.get(i);
            String label = (info.label == null || info.label.isEmpty() ? info.name : info.label);
            engineNames.add(label);
            if (info.name != null && info.name.equals(currentEngine)) selectedEngine = i + 1;
        }
        Spinner engineSpinner = spinner(engineNames); engineSpinner.setSelection(selectedEngine);
        box.addView(engineSpinner);
        final boolean[] engineReady = {false};
        engineSpinner.post(() -> engineReady[0] = true);
        engineSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!engineReady[0] || position < 1 || position > engines.size()) return;
                String next = engines.get(position - 1).name;
                if (next == null || next.equals(session.store.ttsEngine())) return;
                session.store.setVoice("");
                speech.switchEngine(next);
                toast("已切换语音引擎，音色列表稍后刷新。");
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        box.addView(label("系统音色（可选）", 13, MUTED, true), top(12));
        List<Voice> voices = speech.voices();
        List<String> names = new ArrayList<>(); names.add("跟随语音包自动匹配");
        String currentVoice = speech.currentVoiceName();
        int selectedVoice = 0;
        for (int i = 0; i < voices.size(); i++) {
            Voice voice = voices.get(i);
            names.add(voice.getLocale().toLanguageTag() + (voice.isNetworkConnectionRequired() ? " · 需网络 · " : " · 离线 · ") + voice.getName());
            if (voice.getName().equals(currentVoice) || voice.getName().equals(session.store.voice())) selectedVoice = i + 1;
        }
        Spinner voice = spinner(names); voice.setSelection(selectedVoice);
        box.addView(voice);
        final boolean[] voiceReady = {false};
        voice.post(() -> voiceReady[0] = true);
        voice.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!voiceReady[0]) return;
                session.store.setVoice(position == 0 ? "" : voices.get(position - 1).getName());
                speech.applyVoice();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });

        Button preview = action("试听当前语音包");
        preview.setTextColor(Color.WHITE); preview.setBackground(round(TEAL, 14));
        box.addView(preview, top(12));
        preview.setOnClickListener(v -> {
            if (!session.store.soundEnabled()) { toast("先打开右上角的朗读开关，即可试听。"); return; }
            if (session.store.neuralVoiceEnabled()) previewNeuralVoice(null);
            else speech.speak(AssistantVoicePack.find(session.store.voicePack()).sample);
        });

        status.setText(speech.status() +
                "\n语音包会叠加音调、语速和系统音色匹配；不同手机的可用音色由已安装语音引擎决定。部分高质量音色需要联网或在系统设置中下载。");
        box.addView(status, top(10));

        box.addView(label("高质量神经语音（参考音色）", 13, MUTED, true), top(18));
        final TextView neuralNotice = label(neuralStatusText(), 12, MUTED, false);
        SwitchCompat neural = new SwitchCompat(this);
        neural.setText("用参考音色朗读"); neural.setTextSize(14); neural.setTextColor(INK);
        neural.setMinHeight(dp(48)); neural.setChecked(session.store.neuralVoiceEnabled());
        neural.setOnCheckedChangeListener((button, enabled) -> {
            session.store.setNeuralVoiceEnabled(enabled);
            neuralNotice.setText(neuralStatusText());
            if (enabled) {
                warmNeural();
                toast("已开启参考音色；正在后台预载本机神经模型。");
            }
        });
        box.addView(neural);
        Button reference = action(session.store.neuralReferenceAudio().isEmpty() ? "导入参考音频" : "更换参考音频");
        reference.setBackground(round(0xFFEFF7F8, 14));
        reference.setOnClickListener(v -> pickReferenceAudio());
        box.addView(reference);
        LinearLayout referenceRow = row();
        Button referenceText = action("识别参考文本"); referenceText.setBackground(round(Color.WHITE, 12));
        referenceRow.addView(referenceText, new LinearLayout.LayoutParams(0, dp(44), 1));
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(0, dp(44), 1);
        previewLp.leftMargin = dp(8); referenceRow.addView(action("试听神经音色"), previewLp);
        Button neuralPreview = (Button) referenceRow.getChildAt(1);
        referenceText.setOnClickListener(v -> transcribeReferenceAudio(neuralNotice));
        neuralPreview.setOnClickListener(v -> previewNeuralVoice(neuralNotice));
        box.addView(referenceRow, top(8));
        box.addView(neuralNotice, top(4));

        LinearLayout manage = row();
        Button install = action("系统语音设置"); install.setBackground(round(Color.WHITE, 12));
        install.setOnClickListener(v -> openTtsSettings());
        manage.addView(install, new LinearLayout.LayoutParams(0, dp(44), 1));
        Button more = action("更多语音包"); more.setBackground(round(Color.WHITE, 12));
        LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(0, dp(44), 1);
        moreLp.leftMargin = dp(8); manage.addView(more, moreLp);
        more.setOnClickListener(v -> showMoreVoices());
        box.addView(manage, top(8));

        ScrollView scroll = new ScrollView(this); scroll.addView(box);
        new AlertDialog.Builder(this).setTitle("声音和语音包").setView(scroll)
                .setPositiveButton("完成", null).show();
    }

    private void showVoicePacks(Button choice, TextView detail, TextView statusView) {
        List<AssistantVoicePack.Pack> packs = AssistantVoicePack.all();
        String[] rows = new String[packs.size()];
        for (int i = 0; i < packs.size(); i++) {
            AssistantVoicePack.Pack pack = packs.get(i);
            rows[i] = pack.buttonText() + "\n" + pack.description;
        }
        new AlertDialog.Builder(this).setTitle("选择语音包")
                .setSingleChoiceItems(rows, AssistantVoicePack.indexOf(session.store.voicePack()), (dialog, which) -> {
                    AssistantVoicePack.Pack pack = packs.get(which);
                    session.store.setVoicePack(pack.key);
                    session.store.setVoice("");
                    speech.applyVoice();
                    choice.setText(pack.buttonText());
                    detail.setText(pack.description + String.format(Locale.CHINA,
                            "\n基础音调 %.2f · 基础语速 %.2f；可再用滑杆微调", pack.pitch, pack.rate));
                    dialog.dismiss();
                    if (!session.store.soundEnabled()) {
                        toast("已选择“" + pack.name + "”，打开朗读后可试听。");
                        statusView.setText("已选择“" + pack.name + "” · 当前声音保持关闭");
                    } else {
                        speech.speak(pack.sample);
                        statusView.setText("已选择“" + pack.name + "” · 正在试听\n不同手机的可用音色由已安装语音引擎决定。");
                    }
                })
                .setNegativeButton("返回", null).show();
    }

    private void showMoreVoices() {
        new AlertDialog.Builder(this).setTitle("获取更多语音")
                .setItems(new String[]{
                        "系统语音设置（推荐）",
                        "安装当前引擎语音数据",
                        "应用商店搜索语音引擎"
                }, (dialog, which) -> {
                    if (which == 0) openTtsSettings();
                    else if (which == 1) {
                        try { startActivity(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)); }
                        catch (Exception error) { openTtsSettings(); }
                    } else openVoiceMarket();
                })
                .setNegativeButton("返回", null).show();
    }

    private void openTtsSettings() {
        try { startActivity(new Intent("com.android.settings.TTS_SETTINGS")); }
        catch (Exception noSettings) {
            try { startActivity(new Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)); }
            catch (Exception noEngine) { toast("请在系统设置中搜索“文字转语音”或“TTS”。"); }
        }
    }

    private void openVoiceMarket() {
        String query = "文字转语音 语音引擎 中文语音包";
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("market://search?q=" + Uri.encode(query))));
        } catch (Exception error) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://www.baidu.com/s?wd=" + Uri.encode(query))));
            } catch (Exception ignored) {
                toast("没有找到应用商店或浏览器，可在系统设置里安装语音引擎。");
            }
        }
    }

    private String assistantVoiceStatus() {
        if (!session.store.soundEnabled()) return "声音已关闭 · 回复只显示文字";
        if (!session.store.neuralVoiceEnabled()) return speech.status();
        String reference = session.store.neuralReferenceAudio().isEmpty() ? "默认参考女声" : "已导入参考音色";
        String referenceText = session.store.neuralReferenceText().isEmpty() ? "" : " · 参考文本已就绪";
        return "自动朗读已开启 · 神经参考音色 · " + reference + referenceText;
    }

    private void speakMessage(String content) {
        if (session.store.neuralVoiceEnabled()) {
            if (neuralSpeech == null) neuralSpeech = new AssistantNeuralSpeech(this, session.store, neuralListener());
            neuralSpeech.speak(content);
            return;
        }
        speech.speak(content);
    }

    private void previewNeuralVoice(TextView statusView) {
        if (!session.store.soundEnabled()) { toast("先打开右上角的朗读开关，即可试听。"); return; }
        if (neuralUiBusy) { toast("神经语音正在处理，请稍候。"); return; }
        neuralUiBusy = true;
        if (statusView != null) statusView.setText(AssistantNeuralSpeech.engineWarm()
                ? "正在合成神经语音…" : "正在加载本机模型（首次约 10 秒），请稍候…");
        warmNeural();
        speakMessage("你好，我是你的 WList 守盘助手。这是参考音色的试听。");
        neuralUiBusy = false;
    }

    private String neuralStatusText() {
        if (!session.store.neuralVoiceEnabled()) return "神经语音未开启：当前仍使用系统 TTS。";
        String reference = session.store.neuralReferenceAudio();
        String text = session.store.neuralReferenceText();
        String state = reference.isEmpty() ? "未导入参考音频，将先用内置新闻女声" : "已导入参考音频";
        String textState = text.isEmpty() ? "，参考文本未生成" : "，参考文本已生成";
        return state + textState + "。模型和参考音频都只在本机处理，不会上传或打进 APK。";
    }

    private void transcribeReferenceAudio(TextView statusView) {
        String path = session.store.neuralReferenceAudio();
        if (path.isEmpty()) { toast("先导入一段 3 到 12 秒的清晰人声参考音频。"); return; }
        if (neuralUiBusy) { toast("正在处理参考音频，请稍候。"); return; }
        neuralUiBusy = true;
        if (statusView != null) statusView.setText("正在用本机离线识别提取参考文本…");
        settingsIo.execute(() -> {
            try {
                String text = AssistantNeuralSpeech.transcribeReference(this, path);
                session.store.setNeuralReferenceText(text);
                runOnUiThread(() -> {
                    neuralUiBusy = false;
                    if (statusView != null) statusView.setText("参考文本：" + text);
                    toast("参考文本已生成");
                });
            } catch (final Exception error) {
                runOnUiThread(() -> {
                    neuralUiBusy = false;
                    if (statusView != null) statusView.setText("参考文本生成失败：" + safeError(error));
                });
            }
        });
    }

    private String safeError(Exception error) { return error.getMessage() == null ? "未知错误" : error.getMessage(); }

    private void voiceInput() {
        speech.stop(speech.status());
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startLocalDictation();
        else {
            waitingForMicPermission = true;
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, MIC_PERMISSION);
        }
    }

    private void startLocalDictation() {
        if (localVoiceInput != null) { localVoiceInput.destroy(); localVoiceInput = null; }
        dictationActive = true;
        input.setHint("正在听你说，请说完后按“完成识别”");
        send.setText("完成");
        localVoiceInput = new AssistantVoiceInput(this, new AssistantVoiceInput.Listener() {
            @Override public void onState(String text) {
                speechNotice.setText(text);
            }
            @Override public void onResult(String text) {
                if (text != null && !text.trim().isEmpty() && !"说话时间太短，请再试一次".equals(text)) {
                    input.setText(text); input.setSelection(input.length());
                    toast("识别完成，可修改后再发送");
                } else if (text != null) toast(text);
                finishDictation();
            }
        });
        localVoiceInput.start();
    }

    private void stopLocalDictation() {
        if (localVoiceInput != null) {
            speechNotice.setText("正在识别刚才说的话…");
            localVoiceInput.stop();
        } else finishDictation();
    }

    private void finishDictation() {
        dictationActive = false;
        input.setHint("和守盘助手聊聊…");
        send.setText(session.busy ? "停止" : "发送");
        speechNotice.setText(assistantVoiceStatus());
        if (localVoiceInput != null) { localVoiceInput.destroy(); localVoiceInput = null; }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == LOCATION_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                AssistantContext.refreshAsync(this, false);
            } else toast("没有位置权限，助手仍知道日期，但说不了你所在地的天气。");
            return;
        }
        if (requestCode != MIC_PERMISSION) return;
        waitingForMicPermission = false;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) startLocalDictation();
        else toast("已拒绝麦克风权限，语音输入无法工作。可在系统设置中重新开启。");
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == VOICE_INPUT) {
            if (resultCode == RESULT_OK && data != null) {
                ArrayList<String> results = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (results != null && !results.isEmpty()) { input.setText(results.get(0)); input.setSelection(input.length()); }
            } else if (resultCode != RESULT_CANCELED) {
                toast("语音识别失败，错误码：" + resultCode + "。请检查系统语音服务、网络或麦克风权限。");
            }
            return;
        }
        if (requestCode == PICK_REFERENCE_AUDIO) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                pendingReferenceAudio = data.getData();
                importReferenceAudio(pendingReferenceAudio);
            }
        }
    }

    private void pickReferenceAudio() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        try { startActivityForResult(intent, PICK_REFERENCE_AUDIO); }
        catch (Exception unavailable) { toast("手机没有可用的音频文件选择器。"); }
    }

    private void importReferenceAudio(Uri uri) {
        settingsIo.execute(() -> {
            File target = new File(getFilesDir(), "assistant_voice_reference.wav");
            try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(target)) {
                if (in == null) throw new IllegalStateException("无法读取所选音频");
                byte[] buffer = new byte[8192];
                for (int n; (n = in.read(buffer)) > 0; ) out.write(buffer, 0, n);
                session.store.setNeuralReferenceAudio(target.getAbsolutePath());
                runOnUiThread(() -> toast("参考音色已导入。点“识别参考文本”后，打开上方开关即可用这个音色朗读新文字。"));
            } catch (Exception error) {
                runOnUiThread(() -> toast("导入参考音频失败：" + (error.getMessage() == null ? "未知错误" : error.getMessage())));
            }
        });
    }

    @Override protected void onResume() {
        super.onResume();
        if (!session.site.scope.equals(AssistantStore.scope(new AppPrefs(this)))) {
            toast("网站或账号已变化，请重新打开助手。"); finish(); return;
        }
        resumed = true;
        if (avatar != null) avatar.resume();
        AssistantContext.refreshAsync(this, false);
        warmNeural();
        speakPending();
    }
    @Override protected void onPause() {
        resumed = false;
        if (speech != null) speech.stop(speech.status());
        if (neuralSpeech != null) neuralSpeech.stop();
        if (avatar != null) avatar.pause();
        super.onPause();
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("draft", input.getText().toString());
        super.onSaveInstanceState(out);
    }
    @Override protected void onDestroy() {
        if (settingsRequest != null) settingsRequest.cancel();
        settingsIo.shutdownNow();
        if (localVoiceInput != null) { localVoiceInput.destroy(); localVoiceInput = null; }
        if (neuralSpeech != null) { neuralSpeech.destroy(); neuralSpeech = null; }
        if (avatar != null) avatar.destroy();
        super.onDestroy();
    }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LinearLayout column() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.VERTICAL); return view; }
    private LinearLayout row() { LinearLayout view = new LinearLayout(this); view.setOrientation(LinearLayout.HORIZONTAL); view.setGravity(Gravity.CENTER_VERTICAL); return view; }
    private LinearLayout dialogBox() { LinearLayout view = column(); view.setPadding(dp(20), dp(12), dp(20), dp(12)); return view; }
    private LinearLayout.LayoutParams top(int margin) { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2); lp.topMargin = dp(margin); return lp; }
    private GradientDrawable round(int color, int radius) { GradientDrawable shape = new GradientDrawable(); shape.setColor(color); shape.setCornerRadius(dp(radius)); shape.setStroke(dp(1), BORDER); return shape; }
    private TextView label(String text, int size, int color, boolean bold) {
        TextView view = new TextView(this); view.setText(text); view.setTextSize(size); view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD); return view;
    }
    private Button action(String title) {
        Button button = new Button(this); button.setText(title); button.setTextSize(13); button.setAllCaps(false);
        button.setTextColor(TEAL); button.setMinHeight(dp(44)); button.setMinimumWidth(0); button.setMinWidth(0);
        button.setPadding(dp(8), dp(4), dp(8), dp(4)); return button;
    }
    private Button primary(String title) { Button button = action(title); button.setTextColor(Color.WHITE); button.setBackground(round(TEAL, 14)); return button; }
    private void styleField(EditText view, String hint) {
        view.setHint(hint); view.setTextSize(15); view.setTextColor(INK); view.setHintTextColor(MUTED);
        view.setPadding(dp(12), dp(10), dp(12), dp(10)); view.setMinHeight(dp(50));
        view.setBackground(round(Color.WHITE, 12));
    }
    private EditText field(String hint, boolean password) {
        EditText view = new EditText(this); styleField(view, hint);
        view.setInputType(InputType.TYPE_CLASS_TEXT | (password ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_FLAG_CAP_SENTENCES));
        if (password) {
            if (android.os.Build.VERSION.SDK_INT >= 26) view.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            view.setSingleLine();
        }
        return view;
    }
    private EditText labeledField(LinearLayout box, String title, String hint, boolean password) {
        TextView label = label(title, 13, MUTED, true); box.addView(label, top(12));
        EditText field = field(hint, password); field.setId(View.generateViewId()); label.setLabelFor(field.getId());
        box.addView(field, top(5)); return field;
    }
    private Spinner spinner(List<String> labels) {
        Spinner spinner = new Spinner(this); spinner.setMinimumHeight(dp(50));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item); spinner.setAdapter(adapter); return spinner;
    }
    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
}
