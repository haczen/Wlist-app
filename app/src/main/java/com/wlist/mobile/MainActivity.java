package com.wlist.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import com.google.android.material.bottomsheet.BottomSheetDialog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.DecimalFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** WList Android companion: native import, receive-share and upload queue. */
public final class MainActivity extends AppCompatActivity {
    private static final int PICK_FILES = 1101;
    private static final int PICK_PHOTOS = 1102;
    private static final int PICK_VIDEOS = 1103;
    private static final int CAMERA_PHOTO = 1104;
    private static final int CAMERA_VIDEO = 1105;
    private static final int BROWSE_FILES = 1106;

    private static final int INK = Color.rgb(22, 78, 99);
    private static final int MUTED = Color.rgb(88, 111, 124);
    private static final int TEAL = Color.rgb(8, 126, 139);
    private static final int GREEN = Color.rgb(32, 168, 121);
    private static final int BACKGROUND = Color.rgb(245, 248, 250);
    private static final int BORDER = Color.rgb(223, 232, 236);
    private static final int WHITE = Color.WHITE;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<FolderChoice> folders = new ArrayList<>();
    private AppPrefs prefs;
    private UploadStore store;
    private EditText serverInput, usernameInput, passwordInput;
    private LinearLayout tasksBox;
    private ScrollView mainScroll;
    private TextView connectionLabel, taskSummary, pendingSummary;
    private Button uploadButton, addFilesButton;
    private String accountLabel = "";
    private String connectionNotice = "";
    private boolean connected;
    private boolean authenticated;
    private boolean connecting;
    private File cameraOutput;

    private final Runnable taskRefresh = new Runnable() {
        @Override public void run() {
            if (tasksBox != null) renderTasks();
            handler.postDelayed(this, 1100);
        }
    };

    @Override protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new AppPrefs(this);
        store = new UploadStore(this);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(BACKGROUND);
        int systemUi = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) systemUi |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        getWindow().getDecorView().setSystemUiVisibility(systemUi);
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        render();
        if (savedInstanceState == null) handleIncomingIntent(getIntent());
        connectSavedSession();
        requestNotificationPermissionIfNeeded();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.removeCallbacks(taskRefresh);
        handler.post(taskRefresh);
    }

    @Override protected void onPause() {
        handler.removeCallbacks(taskRefresh);
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(taskRefresh);
        if (store != null) store.close();
        io.shutdownNow();
        super.onDestroy();
    }

    private void render() {
        int keepScroll = mainScroll == null ? 0 : mainScroll.getScrollY();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(WHITE);
        topBar.setElevation(dp(2));
        topBar.setPadding(dp(16), dp(10), dp(16), dp(10));

        ImageView dog = new ImageView(this);
        dog.setImageResource(R.drawable.wlist_dog);
        dog.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        dog.setContentDescription("WList 云上听歌小狗");
        topBar.addView(dog, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setPadding(dp(10), 0, dp(4), 0);
        titleBox.addView(text("WList", 20, INK, true));
        String state = connected
                ? (authenticated && !accountLabel.isEmpty() ? "已连接 · " + accountLabel : "已连接 · 公开目录")
                : "移动上传";
        TextView stateText = text(state, 11, MUTED);
        stateText.setSingleLine(true);
        stateText.setEllipsize(TextUtils.TruncateAt.END);
        titleBox.addView(stateText);
        topBar.addView(titleBox, new LinearLayout.LayoutParams(0, -2, 1));

        Button browse = smallButton("浏览", false);
        browse.setContentDescription("浏览目录里的文件，预览或保存到手机");
        boolean canBrowse = connected && !folders.isEmpty();
        browse.setEnabled(canBrowse);
        browse.setAlpha(canBrowse ? 1f : 0.5f);
        browse.setOnClickListener(v -> openBrowser());
        LinearLayout.LayoutParams browseLp = new LinearLayout.LayoutParams(-2, dp(38));
        browseLp.leftMargin = dp(8);
        topBar.addView(browse, browseLp);

        Button assistant = smallButton("守盘助手", false);
        assistant.setContentDescription("打开守盘助手，可切换模型和自动朗读回复");
        assistant.setOnClickListener(v -> startActivity(new Intent(this, AssistantActivity.class)));
        LinearLayout.LayoutParams assistantLp = new LinearLayout.LayoutParams(-2, dp(38));
        assistantLp.leftMargin = dp(8);
        topBar.addView(assistant, assistantLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        FrameLayout contentFrame = new FrameLayout(this);
        contentFrame.setPadding(dp(16), dp(12), dp(16), 0);
        int screenWidth = getResources().getDisplayMetrics().widthPixels;
        int contentWidth = Math.min(screenWidth - dp(32), dp(720));
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        contentFrame.addView(page, new FrameLayout.LayoutParams(contentWidth, -2, Gravity.CENTER_HORIZONTAL));
        scroll.addView(contentFrame, new ScrollView.LayoutParams(-1, -2));

        buildConnectionCard(page);
        buildSourceCard(page);
        buildDestinationCard(page);
        buildTaskCard(page);

        TextView footer = text("文件暂存在本机私有队列；上传成功后自动清理本地副本。", 12, MUTED);
        footer.setGravity(Gravity.CENTER);
        footer.setLineSpacing(dp(2), 1f);
        page.addView(footer, marginTop(2));

        root.addView(topBar, new LinearLayout.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.systemBars());
            androidx.core.graphics.Insets ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime());
            topBar.setPadding(dp(16) + bars.left, dp(10) + bars.top, dp(16) + bars.right, dp(10));
            scroll.setPadding(0, 0, 0, Math.max(bars.bottom, ime.bottom));
            return insets;
        });
        setContentView(root);
        mainScroll = scroll;
        androidx.core.view.ViewCompat.requestApplyInsets(root);
        if (keepScroll > 0) scroll.post(() -> scroll.scrollTo(0, keepScroll));
        // Only allow scrolling when the content actually overflows the viewport. When it fits, the
        // ScrollView otherwise feels like it can be dragged a few pixels for no reason.
        scroll.setOnTouchListener((view, event) -> {
            ScrollView scroller = (ScrollView) view;
            boolean overflows = scroller.getChildCount() > 0
                    && scroller.getChildAt(0).getHeight() > scroller.getHeight();
            return overflows ? scroller.onTouchEvent(event) : true;
        });
        renderTasks();
    }

    private void buildConnectionCard(LinearLayout page) {
        LinearLayout card = card();
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int dotColor = connected ? GREEN : connecting ? 0xFFF0A202 : 0xFFB7C3C9;
        View dot = new View(this);
        dot.setBackground(round(dotColor, 20));
        row.addView(dot, new LinearLayout.LayoutParams(dp(10), dp(10)));
        String title = connecting ? "正在连接 WList"
                : connected ? (authenticated ? "已连接 · " + accountLabel : "已连接 · 公开目录")
                : "连接你的 WList";
        connectionLabel = text(title, 16, INK, true);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(0, -2, 1);
        labelLp.leftMargin = dp(9);
        row.addView(connectionLabel, labelLp);
        if (connected && !connecting) {
            Button change = smallButton("切换", false);
            change.setOnClickListener(v -> logout());
            row.addView(change);
        }
        card.addView(row);

        if (connected) {
            TextView host = text(prefs.getServer(), 12, MUTED);
            host.setSingleLine(true);
            host.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            card.addView(host, marginTop(5));
            if (!connectionNotice.isEmpty()) card.addView(text(connectionNotice, 13, TEAL), marginTop(6));
        } else {
            serverInput = edit("WList 网站地址 https://…", false);
            serverInput.setText(prefs.getServer());
            card.addView(serverInput, marginTop(11));
            usernameInput = edit("用户名", false);
            usernameInput.setText(prefs.getUsername());
            card.addView(usernameInput, marginTop(8));
            passwordInput = edit("密码", true);
            card.addView(passwordInput, marginTop(8));
            LinearLayout actions = new LinearLayout(this);
            Button login = button(connecting ? "登录中…" : "登录并连接", true);
            login.setEnabled(!connecting);
            login.setAlpha(connecting ? 0.6f : 1f);
            login.setOnClickListener(v -> connect(true));
            Button guest = button("公开目录", false);
            guest.setEnabled(!connecting);
            guest.setAlpha(connecting ? 0.6f : 1f);
            guest.setOnClickListener(v -> connect(false));
            actions.addView(login, new LinearLayout.LayoutParams(0, dp(50), 1));
            LinearLayout.LayoutParams guestLp = new LinearLayout.LayoutParams(0, dp(50), 1);
            guestLp.leftMargin = dp(8);
            actions.addView(guest, guestLp);
            card.addView(actions, marginTop(10));
            TextView security = text("HTTPS 登录；密码不保存，会话凭证加密保存。", 12, MUTED);
            card.addView(security, marginTop(7));
            if (!connectionNotice.isEmpty()) card.addView(text(connectionNotice, 13, 0xFFB54735), marginTop(7));
        }
        page.addView(card, marginBottom(11));
    }

    private void buildSourceCard(LinearLayout page) {
        LinearLayout card = card();
        card.addView(text("第一步 · 选择文件", 16, INK, true));
        addFilesButton = button("＋ 上传文件", true);
        addFilesButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        addFilesButton.setMinimumHeight(dp(56));
        addFilesButton.setOnClickListener(v -> showSourceSheet());
        card.addView(addFilesButton, marginTop(10));
        pendingSummary = text("还没有待上传文件", 13, MUTED);
        card.addView(pendingSummary, marginTop(7));
        TextView sources = text("本机 / 下载 / 相册 / 视频 / 相机 / 直链；微信、QQ、浏览器、网盘、邮件可用系统分享或文件提供器", 12, MUTED);
        sources.setLineSpacing(dp(2), 1f);
        card.addView(sources, marginTop(5));
        page.addView(card, marginBottom(11));
    }

    private void showSourceSheet() {
        BottomSheetDialog sheet = new BottomSheetDialog(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(16), dp(18), dp(20));
        box.setBackgroundColor(WHITE);
        scroll.addView(box, new ScrollView.LayoutParams(-1, -2));

        box.addView(text("选择上传来源", 18, INK, true));
        TextView hint = text("下面会打开对应的系统选择器。也可以在微信、QQ、浏览器、网盘、邮件里点“分享 → WList”。", 12, MUTED);
        hint.setLineSpacing(dp(2), 1f);
        box.addView(hint, marginTop(5));

        sourceRow(sheet, box, "📁", "文件 / 下载 / 网盘 / 邮件", "打开系统文件选择器，可多选文档、压缩包、附件等。", TEAL, this::openFilePicker);
        sourceRow(sheet, box, "💬", "微信 / QQ / 其他应用", "调用系统“从其他应用选择”；能看到的入口由各应用权限决定。", 0xFF6C7BD6, this::openExternalFilePicker);
        sourceRow(sheet, box, "🖼️", "相册照片", "系统相册选择器，可一次选择多张图片。", GREEN, () -> openPhotoPicker("image/*", PICK_PHOTOS));
        sourceRow(sheet, box, "🎬", "视频", "选择手机里的一个或多个视频。", 0xFFB25E94, () -> openPhotoPicker("video/*", PICK_VIDEOS));
        sourceRow(sheet, box, "📷", "拍照", "立即调用相机拍摄照片。", 0xFFC47336, () -> capture(false));
        sourceRow(sheet, box, "🎥", "录制视频", "立即调用相机录制视频。", 0xFF8D6E63, () -> capture(true));
        sourceRow(sheet, box, "🔗", "直链 / 文字", "粘贴公开直链尝试下载，或把文字保存为 .txt。", 0xFF4B7CBF, this::pasteClipboard);
        sourceRow(sheet, box, "🚀", "去微信分享", "打开微信：进入聊天 → 文件/图片 → 分享 → WList。", GREEN, () -> openChatApp("com.tencent.mm", "微信"));
        sourceRow(sheet, box, "🐧", "去 QQ 分享", "打开 QQ：进入聊天 → 文件/图片 → 分享 → WList。", 0xFF12A7EB, () -> openChatApp("com.tencent.mobileqq", "QQ"));

        TextView privacy = text("Android 不允许普通应用直接读取微信/QQ聊天记录或私有文件夹；WList 只接收你主动分享或系统选择器提供的文件。", 12, MUTED);
        privacy.setLineSpacing(dp(2), 1f);
        box.addView(privacy, marginTop(10));
        sheet.setContentView(scroll);
        sheet.show();
    }

    private void sourceRow(BottomSheetDialog sheet, LinearLayout parent, String icon,
                           String title, String desc, int accent, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(11), dp(10), dp(11), dp(10));
        row.setBackground(round(0xFFF2F7F9, 14));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            sheet.dismiss();
            action.run();
        });

        TextView badge = text(icon, 17, WHITE);
        badge.setGravity(Gravity.CENTER);
        badge.setBackground(round(accent, 13));
        row.addView(badge, new LinearLayout.LayoutParams(dp(38), dp(38)));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(11), 0, 0, 0);
        labels.addView(text(title, 15, INK, true));
        TextView detail = text(desc, 12, MUTED);
        detail.setLineSpacing(dp(2), 1f);
        labels.addView(detail, marginTop(1));
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        parent.addView(row, marginTop(8));
    }

    private void buildDestinationCard(LinearLayout page) {
        LinearLayout card = card();
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(text("第二步 · 目录并上传", 16, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        if (!folders.isEmpty()) {
            Button change = smallButton("更换目录", false);
            change.setOnClickListener(v -> showUploadFolderPicker(0));
            heading.addView(change);
        }
        card.addView(heading);

        FolderChoice selected = selectedUploadFolder();
        Button destination = button(selected == null ? "选择上传目录" : selected.toString(), false);
        destination.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        destination.setContentDescription(selected == null ? "选择上传目录" : "上传目录：" + selected.path);
        destination.setEnabled(connected && !folders.isEmpty());
        destination.setOnClickListener(v -> showUploadFolderPicker(0));
        card.addView(destination, marginTop(9));
        Button browseFiles = button("浏览此目录的文件 · 预览 / 保存到手机", false);
        boolean hasFolder = connected && !folders.isEmpty();
        browseFiles.setEnabled(hasFolder);
        browseFiles.setAlpha(hasFolder ? 1f : .5f);
        browseFiles.setOnClickListener(v -> openBrowser());
        card.addView(browseFiles, marginTop(8));
        if (connected && folders.isEmpty()) {
            TextView empty = text(authenticated ? "没有可见目录，请检查 WList 目录权限。" : "没有公开访客目录；可登录有上传权限的账号。", 13, MUTED);
            empty.setLineSpacing(dp(2), 1f);
            card.addView(empty, marginTop(7));
        }
        uploadButton = button("开始上传", true);
        uploadButton.setOnClickListener(v -> enqueueStaged());
        card.addView(uploadButton, marginTop(9));
        page.addView(card, marginBottom(11));
    }

    private FolderChoice folderById(int id) {
        for (FolderChoice folder : folders) if (folder.id == id) return folder;
        return null;
    }

    @Nullable
    private FolderChoice selectedUploadFolder() {
        FolderChoice folder = folderById(prefs.getUploadFolderId());
        return folder != null && folder.canUpload ? folder : null;
    }

    private void selectUploadFolder(FolderChoice folder) {
        if (!connected || !folder.canUpload || folderById(folder.id) != folder) return;
        prefs.setUploadFolderId(folder.id);
        render();
    }

    private void showUploadFolderPicker(int parentId) {
        if (!connected || folders.isEmpty() || isFinishing() || isDestroyed()) return;
        FolderChoice parent = folderById(parentId);
        List<FolderChoice> children = new ArrayList<>();
        for (FolderChoice folder : folders) {
            if (folder.parentId == (parent == null ? 0 : parent.id)) children.add(folder);
        }
        boolean chooseParent = parent != null && parent.canUpload;
        int offset = chooseParent ? 1 : 0;
        String[] names = new String[children.size() + offset];
        if (chooseParent) names[0] = "使用此目录";
        for (int i = 0; i < children.size(); i++) {
            FolderChoice child = children.get(i);
            boolean nested = false;
            for (FolderChoice folder : folders) if (folder.parentId == child.id) { nested = true; break; }
            names[i + offset] = child.name + (nested ? " · 进入子目录" : "");
        }
        // A message replaces AlertDialog's list; put the current path in its title instead.
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(parent == null ? "选择上传目录" : "上传到：" + parent.path)
                .setItems(names, (dialog, which) -> {
                    if (chooseParent && which == 0) { selectUploadFolder(parent); return; }
                    FolderChoice child = children.get(which - offset);
                    boolean nested = false;
                    for (FolderChoice folder : folders) if (folder.parentId == child.id) { nested = true; break; }
                    if (nested) showUploadFolderPicker(child.id);
                    else selectUploadFolder(child);
                })
                .setNegativeButton("取消", null);
        if (parent != null) builder.setNeutralButton("上一级", (dialog, which) -> showUploadFolderPicker(parent.parentId));
        builder.show();
    }

    /** Opens the file browser on the folder chosen for uploading. */
    private void openBrowser() {
        if (!connected) { showMessage("请先连接 WList 网站。"); return; }
        if (folders.isEmpty()) { showMessage("当前没有可浏览的目录。"); return; }
        FolderChoice selected = selectedUploadFolder();
        Intent intent = new Intent(this, FileBrowserActivity.class);
        if (selected != null) intent.putExtra(FileBrowserActivity.EXTRA_FOLDER_ID, selected.id);
        startActivityForResult(intent, BROWSE_FILES);
    }

    /** The saved session was rejected by the site: drop it and bring the login form back. */
    private void requireRelogin() {
        prefs.clearSession();
        connecting = false;
        connected = false;
        authenticated = false;
        accountLabel = "";
        folders.clear();
        connectionNotice = "登录已过期，请重新登录。";
        render();
    }

    private void pasteClipboard() {
        android.content.ClipboardManager clipboard =
                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip() || clipboard.getPrimaryClip() == null ||
                clipboard.getPrimaryClip().getItemCount() == 0) {
            showMessage("剪贴板目前没有可读取的文字或链接。");
            return;
        }
        CharSequence text = clipboard.getPrimaryClip().getItemAt(0).coerceToText(this);
        if (text == null || text.toString().trim().isEmpty()) {
            showMessage("剪贴板里没有可读取的文字或链接。");
            return;
        }
        String value = text.toString().trim();
        Matcher matcher = Pattern.compile("https?://[^\\s<>\\\"']+", Pattern.CASE_INSENSITIVE).matcher(value);
        if (matcher.find()) confirmLinkDownload(matcher.group().replaceAll("[),.;!?，。；！？]+$", ""));
        else confirmTextImport(value);
    }

    private void buildTaskCard(LinearLayout page) {
        LinearLayout card = card();
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(text("上传任务", 16, INK, true), new LinearLayout.LayoutParams(0, -2, 1));
        Button clear = smallButton("清除完成", false);
        clear.setOnClickListener(v -> {
            for (UploadStore.Task task : store.all()) if ("done".equals(task.status)) new File(task.path).delete();
            store.removeDone();
            renderTasks();
        });
        heading.addView(clear);
        card.addView(heading);
        taskSummary = text("暂无任务", 13, MUTED);
        card.addView(taskSummary, marginTop(4));
        tasksBox = new LinearLayout(this);
        tasksBox.setOrientation(LinearLayout.VERTICAL);
        card.addView(tasksBox, marginTop(7));
        page.addView(card, marginBottom(10));
    }

    private void connect(boolean withLogin) {
        if (connecting) { showMessage("正在连接，请稍候…"); return; }
        String server = serverInput == null ? prefs.getServer() : serverInput.getText().toString().trim();
        String username = usernameInput == null ? "" : usernameInput.getText().toString().trim();
        String password = passwordInput == null ? "" : passwordInput.getText().toString();
        if (withLogin && (username.isEmpty() || password.isEmpty())) {
            showMessage("登录需要填写用户名和密码。");
            return;
        }
        final String hostValue = server;
        final String userValue = username;
        final String passValue = password;
        connecting = true;
        connectionNotice = withLogin ? "正在登录…" : "正在连接…";
        render();
        io.execute(() -> {
            try {
                WlistApi api = new WlistApi(this);
                String normalized = WlistApi.normalizeServer(hostValue);
                prefs.setServer(normalized);
                if (!withLogin) prefs.clearSession();
                if (withLogin) {
                    api.login(normalized, userValue, passValue);
                    onUi(() -> {
                        connectionNotice = "登录成功，正在读取目录…";
                        render();
                    });
                }
                JSONArray list = api.folders();
                onUi(() -> {
                    connecting = false;
                    connected = true;
                    authenticated = withLogin;
                    accountLabel = withLogin ? userValue : "";
                    readFolders(list);
                    connectionNotice = folders.isEmpty() ? "已连接，但暂时没有可选目录。" : "目录已更新。";
                    render();
                });
            } catch (Exception error) {
                onUi(() -> {
                    connecting = false;
                    connected = false;
                    authenticated = false;
                    connectionNotice = readableError(error);
                    render();
                });
            }
        });
    }

    private void connectSavedSession() {
        String host = prefs.getServer();
        if (host.isEmpty() || connecting) return;
        final boolean hasSession = !prefs.getSessionCookie().isEmpty();
        connecting = true;
        connectionNotice = hasSession ? "正在恢复会话…" : "正在读取公开目录…";
        render();
        if (!hasSession) {
            io.execute(this::fetchAsGuest);
            return;
        }
        io.execute(() -> {
            try {
                WlistApi api = new WlistApi(this);
                // The folder tree cannot tell a lapsed login from a visitor (both only see public folders),
                // so the session is checked first and a rejected one goes straight back to the login form.
                try {
                    api.currentUser();
                } catch (WlistApi.ApiException rejected) {
                    if (rejected.status != 401) throw rejected;
                    onUi(this::requireRelogin);
                    return;
                }
                JSONArray list = api.folders();
                String savedName = prefs.getUsername();
                onUi(() -> {
                    connecting = false;
                    connected = true;
                    authenticated = true;
                    accountLabel = savedName == null || savedName.isEmpty() ? "WList 用户" : savedName;
                    connectionNotice = "目录已更新。";
                    readFolders(list);
                    render();
                });
            } catch (Exception error) {
                onUi(() -> {
                    connecting = false;
                    connected = false;
                    connectionNotice = "无法连接：" + readableError(error);
                    render();
                });
            }
        });
    }

    private void fetchAsGuest() {
        try {
            WlistApi api = new WlistApi(this);
            JSONArray list = api.folders();
            onUi(() -> {
                connecting = false;
                connected = true;
                authenticated = false;
                accountLabel = "";
                connectionNotice = "已连接公开目录。";
                readFolders(list);
                render();
            });
        } catch (Exception error) {
            onUi(() -> {
                connecting = false;
                connected = false;
                connectionNotice = readableError(error);
                render();
            });
        }
    }

    private void readFolders(JSONArray list) {
        folders.clear();
        if (list != null) collectFolders(list, "", 0, false);
        if (selectedUploadFolder() == null) {
            for (FolderChoice folder : folders) {
                if (folder.canUpload) { prefs.setUploadFolderId(folder.id); break; }
            }
        } else {
            // Migrate the old shared browser/upload preference just once.
            prefs.setUploadFolderId(selectedUploadFolder().id);
        }
    }

    private void collectFolders(JSONArray nodes, String parent, int parentId, boolean inheritedGuestUpload) {
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.optJSONObject(i);
            if (node == null) continue;
            String name = node.optString("name", "目录");
            String path = parent.isEmpty() ? name : parent + " / " + name;
            boolean visibleForGuest = node.optBoolean("isPublic")
                    ? node.optBoolean("guestUpload") : inheritedGuestUpload;
            String mode = node.optString("mode", "normal");
            int id = node.optInt("id", -1);
            int storageId = node.optInt("storageId", -1);
            boolean canUpload = id > 0 && storageId > 0 && ("pool".equals(mode) || "normal".equals(mode))
                    && (authenticated || visibleForGuest);
            int start = folders.size();
            if (id > 0) folders.add(new FolderChoice(id, parentId, name, path, storageId,
                    node.optString("storagePath", ""), mode, canUpload));
            JSONArray children = node.optJSONArray("children");
            if (children != null) collectFolders(children, path, id > 0 ? id : parentId, visibleForGuest);
            // Keep a non-uploadable parent only when it leads to an uploadable descendant.
            if (id > 0 && !canUpload && folders.size() == start + 1) folders.remove(start);
        }
    }

    private void logout() {
        if (connecting) return;
        connected = false;
        authenticated = false;
        accountLabel = "";
        folders.clear();
        connectionNotice = "已退出。仍可连接公开上传目录。";
        render();
        io.execute(() -> {
            new WlistApi(this).logout();
            onUi(() -> {
                connectionNotice = "已退出。";
                render();
            });
        });
    }

    private void enqueueStaged() {
        if (!connected) { showMessage("请先连接 WList 网站。"); return; }
        FolderChoice folder = selectedUploadFolder();
        if (folder == null) { showMessage("当前没有可选的上传目录。"); return; }
        List<UploadStore.Task> staged = store.staged();
        if (staged.isEmpty()) { showMessage("请先添加文件。"); return; }
        prefs.setUploadFolderId(folder.id);
        store.queueStaged(folder.id, folder.storageId, folder.storagePath, folder.mode);
        UploadService.start(this);
        connectionNotice = "已加入上传队列 · " + folder.path;
        render();
    }

    private void renderTasks() {
        if (tasksBox == null || store == null) return;
        tasksBox.removeAllViews();
        List<UploadStore.Task> items = store.all();
        int staged = 0, queued = 0, uploading = 0, done = 0, failed = 0;
        for (UploadStore.Task task : items) {
            if ("staged".equals(task.status)) staged++;
            else if ("queued".equals(task.status)) queued++;
            else if ("uploading".equals(task.status)) uploading++;
            else if ("done".equals(task.status)) done++;
            else if ("error".equals(task.status)) failed++;
        }
        ArrayList<String> counts = new ArrayList<>();
        if (staged > 0) counts.add("待上传 " + staged);
        if (queued > 0) counts.add("排队 " + queued);
        if (uploading > 0) counts.add("上传中 " + uploading);
        if (failed > 0) counts.add("失败 " + failed);
        if (done > 0) counts.add("完成 " + done);
        if (taskSummary != null) {
            taskSummary.setText(counts.isEmpty() ? "暂无任务" : TextUtils.join(" · ", counts));
        }
        if (items.isEmpty()) {
            TextView empty = text("点“上传文件”选择来源，或在其他应用里分享给 WList。", 13, MUTED);
            empty.setLineSpacing(dp(2), 1f);
            tasksBox.addView(empty, marginTop(2));
            updateUploadAction();
            return;
        }
        int shown = 0;
        for (UploadStore.Task task : items) {
            if (shown++ >= 24) break;
            addTaskRow(task);
        }
        updateUploadAction();
    }

    private void addTaskRow(UploadStore.Task task) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(11), 0, dp(11));
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = text(task.name, 14, INK, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        header.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
        TextView state = text(statusLabel(task.status), 12,
                "error".equals(task.status) ? 0xFFB54735 : "done".equals(task.status) ? GREEN : TEAL, true);
        header.addView(state, marginStart(8));
        row.addView(header);
        if ("staged".equals(task.status)) {
            row.addView(text(formatBytes(task.size) + " · 已准备好，点“开始上传”", 12, MUTED), marginTop(4));
        } else if ("uploading".equals(task.status) || "queued".equals(task.status)) {
            ProgressBar progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(100);
            progress.setProgress(task.size <= 0 ? 0 : (int) Math.min(100, task.uploaded * 100 / task.size));
            row.addView(progress, marginTop(8));
            row.addView(text(formatBytes(task.uploaded) + " / " + formatBytes(task.size) + " · " +
                    (task.folderPath == null || task.folderPath.isEmpty() ? "等待开始" : task.folderPath), 12, MUTED), marginTop(3));
        } else if ("error".equals(task.status)) {
            TextView detail = text(task.error == null ? "上传失败" : task.error, 12, 0xFFB54735);
            detail.setMaxLines(3);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(detail, marginTop(4));
        } else if ("done".equals(task.status)) {
            row.addView(text(formatBytes(task.size) + " · 上传完成", 12, MUTED), marginTop(4));
        }

        LinearLayout actions = new LinearLayout(this);
        if ("error".equals(task.status)) {
            Button retry = smallButton("重试", true);
            retry.setOnClickListener(v -> {
                store.retry(task.id);
                UploadService.start(this);
                renderTasks();
            });
            actions.addView(retry);
        }
        if (!"uploading".equals(task.status)) {
            Button remove = smallButton("移除", false);
            remove.setOnClickListener(v -> {
                new File(task.path).delete();
                store.remove(task.id);
                renderTasks();
            });
            LinearLayout.LayoutParams removeLp = new LinearLayout.LayoutParams(-2, dp(38));
            removeLp.leftMargin = dp(7);
            actions.addView(remove, removeLp);
        }
        if (actions.getChildCount() > 0) row.addView(actions, marginTop(7));
        if (tasksBox.getChildCount() > 0) {
            View divider = new View(this);
            divider.setBackgroundColor(BORDER);
            tasksBox.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        }
        tasksBox.addView(row);
    }

    private String folderPath(int id) {
        for (FolderChoice folder : folders) if (folder.id == id) return folder.path;
        return "已选目录";
    }

    private void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startPicker(intent, PICK_FILES);
    }

    private void openExternalFilePicker() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        Intent chooser = Intent.createChooser(intent, "从应用或文件提供器选择");
        startPicker(chooser, PICK_FILES);
    }

    private void openChatApp(String packageName, String label) {
        try {
            Intent intent = getPackageManager().getLaunchIntentForPackage(packageName);
            if (intent == null) {
                showMessage("手机上没有找到" + label + "。可在聊天里长按文件后直接分享给 WList。");
                return;
            }
            startActivity(intent);
            showMessage("已打开" + label + "：选择文件 → 分享 → WList。");
        } catch (Exception error) {
            showMessage("无法打开" + label + "，请直接使用分享到 WList。");
        }
    }

    private void openPhotoPicker(String mime, int requestCode) {
        Intent intent;
        if (Build.VERSION.SDK_INT >= 33) {
            intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
            intent.setType(mime);
            intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 100);
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        } else {
            intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType(mime);
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startPicker(intent, requestCode);
    }

    private void startPicker(Intent intent, int requestCode) {
        try { startActivityForResult(intent, requestCode); }
        catch (Exception error) {
            showMessage("此设备没有可用的文件选择器。");
        }
    }

    private void capture(boolean video) {
        File inbox = new File(getFilesDir(), "inbox");
        if (!inbox.exists()) inbox.mkdirs();
        cameraOutput = new File(inbox, "capture_" + System.currentTimeMillis() + (video ? ".mp4" : ".jpg"));
        try {
            Uri output = FileProvider.getUriForFile(this, "com.wlist.mobile.fileprovider", cameraOutput);
            Intent intent = new Intent(video ? MediaStore.ACTION_VIDEO_CAPTURE : MediaStore.ACTION_IMAGE_CAPTURE);
            intent.putExtra(MediaStore.EXTRA_OUTPUT, output);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if (video) intent.putExtra(MediaStore.EXTRA_VIDEO_QUALITY, 1);
            startActivityForResult(intent, video ? CAMERA_VIDEO : CAMERA_PHOTO);
        } catch (Exception error) {
            cameraOutput.delete();
            cameraOutput = null;
            showMessage(video ? "没有可用的视频拍摄应用。" : "没有可用的相机应用。");
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CAMERA_PHOTO || requestCode == CAMERA_VIDEO) {
            File capture = cameraOutput;
            cameraOutput = null;
            if (resultCode != Activity.RESULT_OK) {
                if (capture != null) capture.delete();
                return;
            }
            if (capture != null && capture.isFile() && capture.length() > 0) {
                stageExistingFile(capture, capture.getName(), requestCode == CAMERA_VIDEO ? "video/mp4" : "image/jpeg");
            } else if (data != null && data.getData() != null) {
                if (capture != null) capture.delete();
                stageUris(singleton(data.getData()));
            } else showMessage("相机没有返回文件，请重试。");
            return;
        }
        if (requestCode == BROWSE_FILES) {
            if (resultCode == Activity.RESULT_OK && data != null
                    && data.getBooleanExtra(FileBrowserActivity.EXTRA_RELOGIN, false)) {
                requireRelogin();
            }
            return;
        }
        if (resultCode != Activity.RESULT_OK || data == null) return;
        List<Uri> uris = collectUris(data);
        if (!uris.isEmpty()) stageUris(uris);
    }

    private List<Uri> singleton(Uri uri) {
        ArrayList<Uri> list = new ArrayList<>();
        list.add(uri);
        return list;
    }

    private List<Uri> collectUris(Intent intent) {
        LinkedHashMap<String, Uri> unique = new LinkedHashMap<>();
        if (intent.getData() != null) unique.put(intent.getData().toString(), intent.getData());
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) unique.put(uri.toString(), uri);
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                Uri one = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
                if (one != null) unique.put(one.toString(), one);
                ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
                if (many != null) for (Uri uri : many) if (uri != null) unique.put(uri.toString(), uri);
            } else {
                Object extra = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (extra instanceof Uri) unique.put(extra.toString(), (Uri) extra);
                ArrayList<Uri> many = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (many != null) for (Uri uri : many) if (uri != null) unique.put(uri.toString(), uri);
            }
        } catch (Exception ignored) { }
        return new ArrayList<>(unique.values());
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action) &&
                !Intent.ACTION_PROCESS_TEXT.equals(action)) return;
        List<Uri> uris = collectUris(intent);
        if (!uris.isEmpty()) {
            stageUris(uris);
            return;
        }
        CharSequence shared = null;
        if (Intent.ACTION_PROCESS_TEXT.equals(action)) shared = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
        if (shared == null) shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (shared == null || shared.length() == 0) return;
        String textValue = shared.toString().trim();
        Matcher matcher = Pattern.compile("https?://[^\\s<>\\\"']+", Pattern.CASE_INSENSITIVE).matcher(textValue);
        if (matcher.find()) {
            String link = matcher.group().replaceAll("[),.;!?，。；！？]+$", "");
            confirmLinkDownload(link);
        } else {
            confirmTextImport(textValue);
        }
    }

    private void confirmTextImport(String value) {
        String excerpt = value.length() > 240 ? value.substring(0, 240) + "…" : value;
        new AlertDialog.Builder(this)
                .setTitle("收到分享文字")
                .setMessage("要将这段文字保存为 .txt 并加入待上传队列吗？\n\n" + excerpt)
                .setNegativeButton("取消", (dialog, which) -> { })
                .setPositiveButton("保存为文本", (dialog, which) -> stageText(value))
                .show();
    }

    private void confirmLinkDownload(String link) {
        new AlertDialog.Builder(this)
                .setTitle("收到一个链接")
                .setMessage("WList 会尝试从这个公开直链下载文件并加入待上传队列。需要登录的网站、网盘分享页或普通网页可能无法直接下载。\n\n" + link)
                .setNegativeButton("取消", (dialog, which) -> { })
                .setNeutralButton("在浏览器打开", (dialog, which) -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link))); }
                    catch (Exception ignored) { }
                })
                .setPositiveButton("尝试下载", (dialog, which) -> downloadSharedLink(link))
                .show();
    }

    private void stageUris(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        showMessage("正在导入 " + uris.size() + " 个文件…");
        io.execute(() -> {
            int added = 0;
            ArrayList<String> errors = new ArrayList<>();
            for (Uri uri : uris) {
                try {
                    String originalName = queryDisplayName(getContentResolver(), uri);
                    File file = copyUri(uri);
                    String mime = getContentResolver().getType(uri);
                    store.addStaged(file, originalName, mime);
                    added++;
                } catch (Exception error) {
                    if (errors.size() < 3) errors.add(readableError(error));
                }
            }
            final int count = added;
            final String detail = errors.isEmpty() ? "" : "\n" + TextUtils.join("\n", errors);
            onUi(() -> {
                renderTasks();
                showMessage(count > 0 ? "已添加 " + count + " 个文件。" + detail : "文件导入失败。" + detail);
            });
        });
    }

    private File copyUri(Uri uri) throws Exception {
        ContentResolver resolver = getContentResolver();
        String name = queryDisplayName(resolver, uri);
        String mime = resolver.getType(uri);
        File inbox = new File(getFilesDir(), "inbox");
        if (!inbox.exists() && !inbox.mkdirs()) throw new java.io.IOException("无法建立本地上传缓存目录。");
        long expectedSize = querySize(resolver, uri);
        long available = new StatFs(inbox.getAbsolutePath()).getAvailableBytes();
        if (expectedSize > 0 && expectedSize + 16L * 1024 * 1024 > available) {
            throw new java.io.IOException("手机可用空间不足，无法安全暂存这个文件。请清理空间后重试。");
        }
        File target = new File(inbox, UUID.randomUUID() + "_" + safeFilename(name));
        File partial = new File(inbox, target.getName() + ".part");
        try (InputStream in = resolver.openInputStream(uri); OutputStream out = new FileOutputStream(partial)) {
            if (in == null) throw new java.io.IOException("来源应用没有提供可读取的文件数据。");
            byte[] buffer = new byte[128 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            out.flush();
        } catch (Exception error) {
            partial.delete();
            throw error;
        }
        if (!partial.renameTo(target)) {
            partial.delete();
            throw new java.io.IOException("无法保存本地文件副本。");
        }
        return target;
    }

    private String queryDisplayName(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (col >= 0) return cursor.getString(col);
            }
        } catch (Exception ignored) { }
        String last = uri.getLastPathSegment();
        return last == null || last.isEmpty() ? "shared-file.bin" : last;
    }

    private long querySize(ContentResolver resolver, Uri uri) {
        try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int col = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (col >= 0 && !cursor.isNull(col)) return cursor.getLong(col);
            }
        } catch (Exception ignored) { }
        return -1;
    }

    private void stageText(String content) {
        io.execute(() -> {
            try {
                File inbox = new File(getFilesDir(), "inbox");
                if (!inbox.exists()) inbox.mkdirs();
                File file = new File(inbox, "shared_text_" + System.currentTimeMillis() + ".txt");
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(content.getBytes(StandardCharsets.UTF_8));
                }
                store.addStaged(file, file.getName(), "text/plain; charset=utf-8");
                onUi(() -> { renderTasks(); showMessage("文字已保存为 .txt 并加入待上传列表。"); });
            } catch (Exception error) {
                onUi(() -> showMessage("无法保存分享文字：" + readableError(error)));
            }
        });
    }

    private void stageExistingFile(File file, String name, String mime) {
        try {
            store.addStaged(file, name, mime);
            renderTasks();
            showMessage("已加入待上传列表。");
        } catch (Exception error) { showMessage("无法加入拍摄文件：" + readableError(error)); }
    }

    private void downloadSharedLink(String link) {
        showMessage("正在尝试下载直链…");
        io.execute(() -> {
            File target = null;
            try {
                URL current = new URL(link);
                if (!"http".equalsIgnoreCase(current.getProtocol()) && !"https".equalsIgnoreCase(current.getProtocol())) {
                    throw new java.io.IOException("只支持 HTTP 或 HTTPS 下载链接。");
                }
                HttpURLConnection connection = null;
                for (int redirects = 0; redirects <= 5; redirects++) {
                    connection = (HttpURLConnection) current.openConnection();
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(20_000);
                    connection.setReadTimeout(60_000);
                    connection.setRequestProperty("User-Agent", "WListMobile/1.0 Android");
                    int code = connection.getResponseCode();
                    if (code >= 300 && code < 400) {
                        String location = connection.getHeaderField("Location");
                        connection.disconnect();
                        if (location == null || redirects == 5) throw new java.io.IOException("下载链接跳转过多。");
                        current = new URL(current, location);
                        if (!"http".equalsIgnoreCase(current.getProtocol()) && !"https".equalsIgnoreCase(current.getProtocol())) {
                            throw new java.io.IOException("下载链接跳转到了不支持的地址。");
                        }
                        continue;
                    }
                    if (code < 200 || code >= 300) throw new java.io.IOException("下载链接返回 HTTP " + code + "。");
                    String mime = connection.getContentType();
                    if (mime != null && mime.toLowerCase(Locale.ROOT).startsWith("text/html")) {
                        throw new java.io.IOException("这是网页链接，不是直接文件地址。请先在浏览器中下载文件，再分享到 WList。");
                    }
                    long contentLength = connection.getContentLengthLong();
                    File inbox = new File(getFilesDir(), "inbox");
                    if (!inbox.exists()) inbox.mkdirs();
                    long available = new StatFs(inbox.getAbsolutePath()).getAvailableBytes();
                    if (contentLength > 0 && contentLength + 16L * 1024 * 1024 > available) {
                        throw new java.io.IOException("手机可用空间不足，无法下载这个文件。");
                    }
                    String name = filenameFromResponse(connection.getHeaderField("Content-Disposition"), current);
                    target = new File(inbox, UUID.randomUUID() + "_" + safeFilename(name));
                    try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(target)) {
                        byte[] buffer = new byte[128 * 1024];
                        int read;
                        while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                    }
                    connection.disconnect();
                    String finalMime = mime == null ? "application/octet-stream" : mime.split(";", 2)[0];
                    store.addStaged(target, name, finalMime);
                    File completed = target;
                    onUi(() -> { renderTasks(); showMessage("直链文件已下载并加入待上传队列。"); });
                    return;
                }
            } catch (Exception error) {
                if (target != null) target.delete();
                onUi(() -> showMessage("无法下载：" + readableError(error)));
            }
        });
    }

    private String filenameFromResponse(String disposition, URL url) {
        if (disposition != null) {
            Matcher encoded = Pattern.compile("filename\\*=UTF-8''([^;]+)", Pattern.CASE_INSENSITIVE).matcher(disposition);
            if (encoded.find()) {
                try { return safeFilename(URLDecoder.decode(encoded.group(1), "UTF-8")); }
                catch (Exception ignored) { }
            }
            Matcher plain = Pattern.compile("filename=\\\"?([^;\\\"]+)\\\"?", Pattern.CASE_INSENSITIVE).matcher(disposition);
            if (plain.find()) return safeFilename(plain.group(1).trim());
        }
        String path = url.getPath();
        String name = path == null ? "download.bin" : path.substring(path.lastIndexOf('/') + 1);
        try { name = URLDecoder.decode(name, "UTF-8"); } catch (Exception ignored) { }
        return name.isEmpty() ? "download.bin" : safeFilename(name);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2201);
        }
    }

    private void onUi(Runnable action) { handler.post(action); }

    private String readableError(Exception error) {
        String value = error.getMessage();
        if (value == null || value.trim().isEmpty()) return "网络或服务器请求失败，请检查地址后重试。";
        return value;
    }

    private void showMessage(String value) { Toast.makeText(this, value, Toast.LENGTH_LONG).show(); }

    private String safeFilename(String value) {
        if (value == null || value.trim().isEmpty()) return "shared-file.bin";
        String cleaned = value.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) return "shared-file.bin";
        return cleaned.length() > 180 ? cleaned.substring(cleaned.length() - 180) : cleaned;
    }

    private void updateUploadAction() {
        if (store == null) return;
        List<UploadStore.Task> staged = store.staged();
        long bytes = 0;
        for (UploadStore.Task task : staged) bytes += Math.max(0, task.size);
        int count = staged.size();
        if (pendingSummary != null) {
            pendingSummary.setText(count == 0 ? "还没有待上传文件" : "已准备 " + count + " 个文件 · " + formatBytes(bytes));
        }
        if (addFilesButton != null) {
            addFilesButton.setText(count == 0 ? "＋ 上传文件" : "＋ 继续添加（已选 " + count + "）");
        }
        if (uploadButton != null) {
            boolean enabled = connected && selectedUploadFolder() != null && count > 0;
            String label;
            if (!connected) label = "连接后可上传";
            else if (selectedUploadFolder() == null) label = "暂无可用目录";
            else if (count == 0) label = "先选择文件";
            else label = "上传 " + count + " 个文件 · " + formatBytes(bytes);
            uploadButton.setText(label);
            uploadButton.setEnabled(enabled);
            uploadButton.setAlpha(enabled ? 1f : 0.58f);
        }
    }

    private String statusLabel(String status) {
        if ("staged".equals(status)) return "待上传";
        if ("queued".equals(status)) return "排队中";
        if ("uploading".equals(status)) return "上传中";
        if ("done".equals(status)) return "已完成";
        return "失败";
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes;
        int unit = -1;
        do { value /= 1024.0; unit++; } while (value >= 1024 && unit < units.length - 1);
        return new DecimalFormat("0.##").format(value) + " " + units[unit];
    }

    private LinearLayout card() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(15), dp(16), dp(15));
        box.setBackground(round(WHITE, 20, BORDER, 1));
        box.setElevation(dp(1));
        return box;
    }

    private TextView text(String value, int sp, int color) { return text(value, sp, color, false); }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private EditText edit(String hint, boolean password) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        field.setHint(hint);
        field.setPadding(dp(13), 0, dp(13), 0);
        field.setBackground(round(0xFFF9FBFC, 12, BORDER, 1));
        if (password) field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        else if (hint.startsWith("WList")) field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
        else field.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        return field;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        b.setTextColor(primary ? WHITE : INK);
        if (primary) {
            GradientDrawable gradient = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR, new int[]{TEAL, 0xFF1B9A8A});
            gradient.setCornerRadius(dp(14));
            b.setBackground(gradient);
        } else {
            b.setBackground(round(0xFFE8F0F3, 13));
        }
        b.setMinHeight(dp(50));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setStateListAnimator(null);
        return b;
    }

    private Button smallButton(String label, boolean primary) {
        Button b = button(label, primary);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setMinHeight(dp(38));
        b.setPadding(dp(11), 0, dp(11), 0);
        return b;
    }

    private GradientDrawable round(int color, int radiusDp) { return round(color, radiusDp, color, 0); }

    private GradientDrawable round(int color, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) drawable.setStroke(dp(strokeDp), strokeColor);
        return drawable;
    }

    private LinearLayout.LayoutParams marginBottom(int dp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.bottomMargin = dp(dp);
        return p;
    }

    private LinearLayout.LayoutParams marginTop(int dp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(dp);
        return p;
    }

    private LinearLayout.LayoutParams marginStart(int dp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.leftMargin = dp(dp);
        return p;
    }

    private int dp(float value) { return (int) (value * getResources().getDisplayMetrics().density + 0.5f); }

    private static final class FolderChoice {
        final int id, parentId;
        final String name, path, storagePath, mode;
        final int storageId;
        final boolean canUpload;
        FolderChoice(int id, int parentId, String name, String path, int storageId,
                     String storagePath, String mode, boolean canUpload) {
            this.id = id; this.parentId = parentId; this.name = name;
            this.path = path; this.storageId = storageId;
            this.storagePath = storagePath; this.mode = mode; this.canUpload = canUpload;
        }
        @Override public String toString() { return path + ("pool".equals(mode) ? " · 聚合盘" : " · 普通目录"); }
    }
}
