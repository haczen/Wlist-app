package com.wlist.mobile;

import android.Manifest;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.media.AudioAttributes;
import android.media.ExifInterface;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Browses the folders WList already exposes to this account, previews common formats and saves files to the phone. */
public final class FileBrowserActivity extends AppCompatActivity {
    /** Folder to open first; falls back to the folder browsed last. */
    public static final String EXTRA_FOLDER_ID = "com.wlist.mobile.extra.FOLDER_ID";
    /** Result flag: the site rejected the saved session, so the caller should ask for a new login. */
    public static final String EXTRA_RELOGIN = "com.wlist.mobile.extra.RELOGIN";

    private static final int INK = Color.rgb(22, 78, 99);
    private static final int MUTED = Color.rgb(88, 111, 124);
    private static final int TEAL = Color.rgb(8, 126, 139);
    private static final int WARN = Color.rgb(181, 71, 53);
    private static final int BACKGROUND = Color.rgb(245, 248, 250);
    private static final int BORDER = Color.rgb(223, 232, 236);
    private static final int WHITE = Color.WHITE;
    private static final int WRITE_PERMISSION = 4101;
    private static final long IMAGE_LIMIT = 40L * 1024 * 1024;
    private static final long PDF_LIMIT = 80L * 1024 * 1024;
    /** Text previews only ever load this much; the dialog says so when a file is longer. */
    private static final long TEXT_BYTES = 1024 * 1024;
    private static final int TEXT_CHARS = 120_000;
    private static final int PDF_PAGES = 6;

    private final Handler main = new Handler(Looper.getMainLooper());
    /** Listing requests keep the page responsive while a file transfer occupies {@link #transfers}. */
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService transfers = Executors.newSingleThreadExecutor();
    private final List<FolderInfo> folders = new ArrayList<>();
    private final List<WlistApi.FileEntry> entries = new ArrayList<>();
    /** Paths left behind while descending into folders, oldest first. */
    private final List<String> trail = new ArrayList<>();

    private WlistApi api;
    private AppPrefs prefs;
    private FolderInfo currentFolder;
    /** Path inside the bucket: the folder's own storagePath, extended while descending. */
    private String currentPath = "";
    private boolean truncated;
    private volatile boolean sessionStale;
    private int generation;
    private int wantedFolderId = -1;
    private String wantedPath;
    private ArrayList<String> wantedTrail;

    private LinearLayout listBox;
    private TextView breadcrumb, folderMeta, loadingText, noticeText;
    private Button loadingCancel;
    private View loadingBox, noticeBox;
    private boolean listingInFlight;
    private String listingMessage = "";
    private String transferMessage = "";
    private AlertDialog progressDialog;
    private ProgressBar progressProgressBar;
    private TextView progressLabel;
    private long progressPaintedAt;
    private WlistApi.CancelSignal activeTransfer;
    private MediaPlayer activePlayer;
    private VideoView activeVideo;
    private WlistApi.FileEntry pendingDownload;
    private boolean pendingOpenAfter;

    @Override protected void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        api = new WlistApi(this);
        prefs = new AppPrefs(this);
        wantedFolderId = getIntent().getIntExtra(EXTRA_FOLDER_ID, -1);
        if (state != null) {
            wantedFolderId = state.getInt("folderId", wantedFolderId);
            wantedPath = state.getString("path", "");
            wantedTrail = state.getStringArrayList("trail");
        }
        cleanCache();
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(BACKGROUND);
        int systemUi = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        if (Build.VERSION.SDK_INT >= 26) systemUi |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        getWindow().getDecorView().setSystemUiVisibility(systemUi);
        buildPage();
        loadFolders();
    }

    /** Drops previews and partial downloads left behind by an earlier crash. */
    private void cleanCache() {
        for (String name : new String[]{"preview", "downloads"}) {
            File[] left = new File(getCacheDir(), name).listFiles();
            if (left == null) continue;
            for (File file : left) file.delete();
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        boolean ready = currentFolder != null;
        outState.putInt("folderId", ready ? currentFolder.id : wantedFolderId);
        outState.putString("path", ready ? currentPath : wantedPath);
        outState.putStringArrayList("trail", ready ? new ArrayList<>(trail) : wantedTrail);
    }

    private void buildPage() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BACKGROUND);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(WHITE);
        topBar.setElevation(dp(2));

        Button back = small("返回");
        back.setOnClickListener(v -> onBackPressed());
        topBar.addView(back, new LinearLayout.LayoutParams(dp(58), dp(38)));

        TextView title = text("文件浏览", 18, INK, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, -2, 1);
        titleLp.leftMargin = dp(10);
        topBar.addView(title, titleLp);

        Button refresh = small("刷新");
        refresh.setOnClickListener(v -> {
            if (currentFolder != null) loadEntries();
            else loadFolders();
        });
        topBar.addView(refresh, new LinearLayout.LayoutParams(dp(58), dp(38)));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(16), dp(12), dp(16), dp(10));

        breadcrumb = text("", 14, INK, true);
        breadcrumb.setMaxLines(2);
        breadcrumb.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        breadcrumb.setOnClickListener(v -> showFolderPicker());
        header.addView(breadcrumb);

        folderMeta = text("", 12, MUTED);
        header.addView(folderMeta, top(3));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button up = small("上一级");
        up.setOnClickListener(v -> goUp());
        actions.addView(up, new LinearLayout.LayoutParams(0, dp(38), 1));
        Button choose = small("切换目录");
        LinearLayout.LayoutParams chooseLp = new LinearLayout.LayoutParams(0, dp(38), 1);
        chooseLp.leftMargin = dp(8);
        choose.setOnClickListener(v -> showFolderPicker());
        actions.addView(choose, chooseLp);
        header.addView(actions, top(8));

        LinearLayout notice = new LinearLayout(this);
        notice.setOrientation(LinearLayout.HORIZONTAL);
        notice.setGravity(Gravity.CENTER_VERTICAL);
        notice.setPadding(dp(14), dp(10), dp(10), dp(10));
        notice.setBackgroundColor(0xFFFDF1EE);
        noticeText = text("登录已过期，现在只能看到公开目录。", 13, WARN);
        notice.addView(noticeText, new LinearLayout.LayoutParams(0, -2, 1));
        Button relogin = pill("重新登录", WHITE, WARN);
        relogin.setOnClickListener(v -> relogin());
        notice.addView(relogin, new LinearLayout.LayoutParams(dp(78), dp(34)));
        noticeBox = notice;
        noticeBox.setVisibility(View.GONE);

        LinearLayout loading = new LinearLayout(this);
        loading.setOrientation(LinearLayout.HORIZONTAL);
        loading.setGravity(Gravity.CENTER_VERTICAL);
        loading.setPadding(dp(16), dp(6), dp(10), dp(6));
        ProgressBar bar = new ProgressBar(this);
        loading.addView(bar, new LinearLayout.LayoutParams(dp(18), dp(18)));
        loadingText = text("", 12, MUTED);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(0, -2, 1);
        textLp.leftMargin = dp(8);
        loading.addView(loadingText, textLp);
        loadingCancel = pill("取消", INK, 0xFFF2F7F9);
        loadingCancel.setOnClickListener(v -> {
            if (activeTransfer != null) activeTransfer.cancel();
        });
        loading.addView(loadingCancel, new LinearLayout.LayoutParams(dp(54), dp(32)));
        loadingBox = loading;
        loadingBox.setVisibility(View.GONE);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setClipToPadding(false);
        scroll.setVerticalScrollBarEnabled(false);
        FrameLayout contentFrame = new FrameLayout(this);
        contentFrame.setPadding(dp(16), dp(6), dp(16), dp(24));
        int contentWidth = Math.min(getResources().getDisplayMetrics().widthPixels - dp(32), dp(720));
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        contentFrame.addView(listBox, new FrameLayout.LayoutParams(contentWidth, -2, Gravity.CENTER_HORIZONTAL));
        scroll.addView(contentFrame, new ScrollView.LayoutParams(-1, -2));

        root.addView(topBar, new LinearLayout.LayoutParams(-1, -2));
        root.addView(header, new LinearLayout.LayoutParams(-1, -2));
        root.addView(noticeBox, new LinearLayout.LayoutParams(-1, -2));
        root.addView(loadingBox, new LinearLayout.LayoutParams(-1, -2));
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        ViewCompat.setOnApplyWindowInsetsListener(root, (view, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            topBar.setPadding(dp(12) + bars.left, dp(8) + bars.top, dp(12) + bars.right, dp(8));
            scroll.setPadding(0, 0, 0, Math.max(bars.bottom, ime.bottom));
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    // ---------- listing ----------

    private void loadFolders() {
        listing(true, "正在读取目录…");
        final int token = ++generation;
        io.execute(() -> {
            try {
                // WList treats a rejected session as a plain visitor, so private folders would simply be
                // missing from the tree; /api/me is the one call that says outright that the login has lapsed.
                if (!prefs.getSessionCookie().isEmpty()) {
                    try {
                        api.currentUser();
                    } catch (WlistApi.ApiException error) {
                        if (error.status == 401) sessionStale = true;
                    } catch (Exception ignored) {
                        // Leave the question open; the folder tree still loads.
                    }
                }
                JSONArray tree = api.folders();
                List<FolderInfo> collected = new ArrayList<>();
                collectFolders(tree, "", 0, collected);
                main.post(() -> {
                    if (token != generation || !alive()) return;
                    folders.clear();
                    folders.addAll(collected);
                    listing(false, null);
                    noticeBox.setVisibility(sessionStale ? View.VISIBLE : View.GONE);
                    if (folders.isEmpty()) {
                        breadcrumb.setText("文件浏览");
                        folderMeta.setText("");
                        renderMessage(sessionStale
                                ? "登录已过期，而且没有公开目录。请重新登录。"
                                : "没有可浏览的目录。请确认 WList 已给当前账号开放浏览权限。");
                        return;
                    }
                    FolderInfo chosen = null;
                    int saved = prefs.getFolderId();
                    for (FolderInfo folder : folders) {
                        if (folder.id == wantedFolderId || (wantedFolderId <= 0 && folder.id == saved)) {
                            chosen = folder;
                            break;
                        }
                    }
                    if (chosen == null) chosen = folders.get(0);
                    String path = wantedPath;
                    ArrayList<String> history = wantedTrail;
                    wantedFolderId = -1;
                    wantedPath = null;
                    wantedTrail = null;
                    openFolder(chosen, path, history);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (token != generation || !alive()) return;
                    listing(false, null);
                    renderMessage("读取目录失败：" + readable(error) + "\n\n点右上角“刷新”可以重试。");
                });
            }
        });
    }

    private void collectFolders(JSONArray nodes, String parent, int inheritedRoot, List<FolderInfo> out) {
        if (nodes == null) return;
        for (int i = 0; i < nodes.length(); i++) {
            JSONObject node = nodes.optJSONObject(i);
            if (node == null) continue;
            String name = node.optString("name", "目录");
            String path = parent.isEmpty() ? name : parent + " / " + name;
            int id = node.optInt("id", -1);
            int storageId = node.optInt("storageId", -1);
            int parentId = node.optInt("parentId", -1);
            int rootId = parentId > 0 && inheritedRoot > 0 ? inheritedRoot : id;
            boolean pool = "pool".equals(node.optString("mode", "normal"));
            if (id > 0 && storageId > 0) {
                out.add(new FolderInfo(id, storageId, node.optString("storagePath", ""), path, pool,
                        pool && node.optBoolean("isPublic") && node.optBoolean("guestUpload"),
                        parentId, rootId));
            }
            JSONArray children = node.optJSONArray("children");
            if (children != null) collectFolders(children, path, rootId, out);
        }
    }

    private void openFolder(FolderInfo folder, String path, List<String> history) {
        currentFolder = folder;
        String wanted = path == null ? "" : path.replaceAll("^/+|/+$", "");
        // A pooled folder is a flat manifest: there is nothing to descend into.
        currentPath = !folder.pool && within(folder.root, wanted) ? wanted : folder.root;
        trail.clear();
        if (!folder.pool && history != null) {
            for (String step : history) if (within(folder.root, step)) trail.add(step);
        }
        prefs.setFolderId(folder.id);
        updateHeader();
        loadEntries();
    }

    private void openDirectory(WlistApi.FileEntry entry) {
        String next = entry.key.replaceAll("^/+|/+$", "");
        if (next.equals(currentPath)) {
            loadEntries();
            return;
        }
        trail.add(currentPath);
        currentPath = next;
        updateHeader();
        loadEntries();
    }

    private void goUp() {
        if (currentFolder == null) return;
        if (trail.isEmpty()) {
            showFolderPicker();
            return;
        }
        currentPath = trail.remove(trail.size() - 1);
        updateHeader();
        loadEntries();
    }

    private void updateHeader() {
        if (currentFolder == null) return;
        breadcrumb.setText(currentFolder.displayPath + innerPath());
        folderMeta.setText((currentFolder.pool ? "聚合盘" : "存储 #" + currentFolder.storageId)
                + (innerPath().isEmpty() ? "" : " · 子目录"));
    }

    /** The part of the current path below the folder root, as a breadcrumb tail; empty at the root. */
    private String innerPath() {
        String root = currentFolder.root;
        if (currentPath.equals(root)) return "";
        boolean nested = !root.isEmpty() && currentPath.startsWith(root + "/");
        String inner = nested ? currentPath.substring(root.length() + 1) : currentPath;
        return inner.isEmpty() ? "" : " › " + inner.replace("/", " › ");
    }

    private void loadEntries() {
        if (currentFolder == null) return;
        final int token = ++generation;
        final FolderInfo folder = currentFolder;
        final String path = currentPath;
        listing(true, "正在读取文件列表…");
        io.execute(() -> {
            try {
                final List<WlistApi.FileEntry> result;
                final boolean cut;
                if (folder.pool) {
                    result = api.listPoolFiles(folder.id);
                    cut = false;
                } else {
                    WlistApi.Listing listing = api.listFiles(folder.storageId, path);
                    result = listing.entries;
                    cut = listing.truncated;
                }
                main.post(() -> {
                    if (token != generation || !alive()) return;
                    entries.clear();
                    entries.addAll(result);
                    truncated = cut;
                    listing(false, null);
                    renderEntries();
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (token != generation || !alive()) return;
                    listing(false, null);
                    if (error instanceof WlistApi.ApiException && ((WlistApi.ApiException) error).status == 403) probeSession();
                    renderMessage("读取文件失败：" + readable(error) + "\n\n点右上角“刷新”可以重试。");
                });
            }
        });
    }

    private void renderEntries() {
        listBox.removeAllViews();
        if (currentFolder != null && currentFolder.transferDisk) {
            listBox.addView(hint("这是传输盘：文件保留 7 天，到期后 WList 会自动清理。"), marginBottom(8));
        }
        if (truncated) listBox.addView(hint("这个目录的条目超过 1 万个，只列出了前 1 万个。"), marginBottom(8));
        if (entries.isEmpty()) {
            renderMessage(currentFolder != null && currentFolder.pool ? "这个聚合盘还没有文件。" : "这个目录是空的。");
            return;
        }
        long total = 0;
        for (WlistApi.FileEntry entry : entries) {
            total += entry.size;
            listBox.addView(fileRow(entry), marginBottom(8));
        }
        folderMeta.setText((currentFolder.pool ? "聚合盘 · " : "")
                + entries.size() + " 项 · " + formatBytes(total)
                + (innerPath().isEmpty() ? "" : " · 子目录"));
    }

    /** Replaces the list with one centred, muted paragraph. */
    private void renderMessage(String message) {
        listBox.removeAllViews();
        TextView empty = text(message, 13, MUTED);
        empty.setGravity(Gravity.CENTER);
        empty.setLineSpacing(dp(2), 1f);
        empty.setPadding(dp(20), dp(28), dp(20), dp(28));
        listBox.addView(empty);
    }

    private View fileRow(WlistApi.FileEntry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(11), dp(10), dp(11));
        row.setBackground(round(WHITE, 14, BORDER, 1));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            if (entry.directory) openDirectory(entry);
            else openEntry(entry);
        });

        TextView icon = text(iconFor(entry), 18, INK);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(round(0xFFEFF7F8, 12));
        row.addView(icon, new LinearLayout.LayoutParams(dp(40), dp(40)));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setPadding(dp(11), 0, 0, 0);

        TextView name = text(entry.name, 14, INK, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        labels.addView(name);

        TextView meta = text(entry.directory ? "文件夹" : formatBytes(entry.size)
                + (entry.lastModified.isEmpty() ? "" : " · " + shortDate(entry.lastModified)), 12, MUTED);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(meta, top(2));

        if (!entry.note.isEmpty()) {
            TextView note = text(entry.note, 11, MUTED);
            note.setMaxLines(2);
            note.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(note, top(1));
        }
        row.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));

        if (entry.directory) {
            TextView chevron = text("›", 22, MUTED);
            chevron.setGravity(Gravity.CENTER);
            row.addView(chevron, new LinearLayout.LayoutParams(dp(26), dp(36)));
        } else {
            Button save = pill("下载", TEAL, 0xFFE3F3F5);
            save.setContentDescription("下载 " + entry.name);
            save.setOnClickListener(v -> download(entry, false));
            LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(dp(54), dp(34));
            saveLp.leftMargin = dp(8);
            row.addView(save, saveLp);
        }
        return row;
    }

    private void showFolderPicker() {
        if (folders.isEmpty()) {
            toast("还没有可浏览的目录。");
            return;
        }
        // Only the top-level folders are offered; the ones below are reached by walking into them,
        // so the list does not repeat every child next to its parent. (No message line here: in an
        // AlertDialog a message replaces the list.)
        List<FolderInfo> roots = new ArrayList<>();
        for (FolderInfo folder : folders) {
            if (folder.parentId <= 0) roots.add(folder);
        }
        if (roots.isEmpty()) roots.addAll(folders);
        String[] names = new String[roots.size()];
        int selected = -1;
        for (int i = 0; i < roots.size(); i++) {
            FolderInfo folder = roots.get(i);
            names[i] = folder.displayPath + (folder.pool ? " · 聚合盘" : "");
            if (currentFolder != null && folder.id == currentFolder.rootId) selected = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择目录")
                .setSingleChoiceItems(names, selected, (dialog, which) -> {
                    openFolder(roots.get(which), null, null);
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** A 403 on a listing may just mean the login lapsed; /api/me is the call that tells for sure. */
    private void probeSession() {
        if (sessionStale || prefs.getSessionCookie().isEmpty()) return;
        io.execute(() -> {
            try {
                api.currentUser();
            } catch (Exception error) {
                if (!(error instanceof WlistApi.ApiException) || ((WlistApi.ApiException) error).status != 401) return;
                sessionStale = true;
                main.post(() -> { if (alive()) noticeBox.setVisibility(View.VISIBLE); });
            }
        });
    }

    private void relogin() {
        prefs.clearSession();
        setResult(RESULT_OK, new Intent().putExtra(EXTRA_RELOGIN, true));
        finish();
    }

    // ---------- progress ----------

    private boolean alive() {
        return !isFinishing() && !isDestroyed();
    }

    private void listing(boolean inFlight, String message) {
        listingInFlight = inFlight;
        listingMessage = message == null ? "" : message;
        refreshLoading();
    }

    /** Cancels whatever transfer is running and hands out the signal for the next one. */
    private WlistApi.CancelSignal beginTransfer(String message) {
        if (activeTransfer != null) activeTransfer.cancel();
        WlistApi.CancelSignal cancel = new WlistApi.CancelSignal();
        activeTransfer = cancel;
        transferMessage = message == null ? "" : message;
        refreshLoading();
        return cancel;
    }

    private void endTransfer(WlistApi.CancelSignal cancel) {
        if (activeTransfer != cancel) return;
        activeTransfer = null;
        dismissProgress();
        refreshLoading();
    }

    private void refreshLoading() {
        boolean transfer = activeTransfer != null && progressDialog == null;
        loadingBox.setVisibility(listingInFlight || transfer ? View.VISIBLE : View.GONE);
        loadingText.setText(listingInFlight ? listingMessage : transfer ? transferMessage : "");
        loadingCancel.setVisibility(transfer ? View.VISIBLE : View.GONE);
    }

    private void reportTransfer(WlistApi.CancelSignal cancel, String message) {
        main.post(() -> {
            if (activeTransfer != cancel) return;
            transferMessage = message;
            refreshLoading();
        });
    }

    /** Ends a preview transfer quietly when the user cancelled it, otherwise explains what went wrong. */
    private void failPreview(WlistApi.CancelSignal cancel, Exception error) {
        if (activeTransfer != cancel) return;
        endTransfer(cancel);
        if (!cancel.isCancelled()) toast("预览失败：" + readable(error));
    }

    // ---------- preview ----------

    private void openEntry(WlistApi.FileEntry entry) {
        String ext = extension(entry.name);
        if (isImage(ext)) previewImage(entry);
        else if ("pdf".equals(ext)) previewPdf(entry);
        else if (isVideo(ext)) previewMedia(entry, true);
        else if (isAudio(ext)) previewMedia(entry, false);
        else previewText(entry);
    }

    private void previewImage(WlistApi.FileEntry entry) {
        if (entry.size > IMAGE_LIMIT) {
            unsupported(entry, "图片超过 40 MB。");
            return;
        }
        WlistApi.CancelSignal cancel = beginTransfer("正在加载图片…");
        transfers.execute(() -> {
            HttpURLConnection connection = null;
            try {
                connection = api.openPreview(entry, cancel);
                Bitmap bitmap = decodeImage(connection.getInputStream(), extension(entry.name), cancel, entry.size);
                if (bitmap == null) {
                    main.post(() -> {
                        if (activeTransfer != cancel) return;
                        endTransfer(cancel);
                        if (alive()) unsupported(entry, "手机没有办法解码这张图片。");
                    });
                    return;
                }
                main.post(() -> {
                    if (activeTransfer != cancel) {
                        bitmap.recycle();
                        return;
                    }
                    endTransfer(cancel);
                    if (alive()) showImage(entry, bitmap);
                });
            } catch (Exception error) {
                main.post(() -> failPreview(cancel, error));
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    private void showImage(WlistApi.FileEntry entry, Bitmap bitmap) {
        ImageView image = new ImageView(this);
        image.setImageBitmap(bitmap);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        frame.addView(image, new FrameLayout.LayoutParams(-1, -1));
        new AlertDialog.Builder(this)
                .setTitle(entry.name + " · " + formatBytes(entry.size))
                .setView(frame)
                .setPositiveButton("保存", (dialog, which) -> download(entry, false))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** Text files, and anything unrecognised: the content decides whether it reads as text or offers a download. */
    private void previewText(WlistApi.FileEntry entry) {
        WlistApi.CancelSignal cancel = beginTransfer("正在读取…");
        transfers.execute(() -> {
            HttpURLConnection connection = null;
            try {
                connection = api.openPreview(entry, cancel);
                byte[] bytes = readFully(connection.getInputStream(), entry.size, TEXT_BYTES, cancel);
                if (looksBinary(bytes)) {
                    main.post(() -> {
                        if (activeTransfer != cancel) return;
                        endTransfer(cancel);
                        if (alive()) unsupported(entry, isText(extension(entry.name))
                                ? "这个文件的内容不是纯文本。"
                                : "这个格式暂时不支持在应用内预览。");
                    });
                    return;
                }
                String content = decodeText(bytes);
                int keep = TEXT_CHARS;
                if (content.length() > keep && Character.isHighSurrogate(content.charAt(keep - 1))) keep--;
                final boolean cut = content.length() > TEXT_CHARS;
                if (cut) content = content.substring(0, keep);
                final String shown = content;
                main.post(() -> {
                    if (activeTransfer != cancel) return;
                    endTransfer(cancel);
                    if (alive()) showText(entry, shown, cut);
                });
            } catch (Exception error) {
                main.post(() -> failPreview(cancel, error));
            } finally {
                if (connection != null) connection.disconnect();
            }
        });
    }

    private void showText(WlistApi.FileEntry entry, String content, boolean cut) {
        TextView textView = new TextView(this);
        textView.setText(content.isEmpty() ? "（空文件）" : content
                + (cut ? "\n\n……（文件较大，只显示开头部分，完整内容请下载）" : ""));
        textView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        textView.setTypeface(Typeface.MONOSPACE);
        textView.setTextIsSelectable(true);
        textView.setLineSpacing(dp(2), 1f);
        textView.setPadding(dp(14), dp(10), dp(14), dp(10));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(textView);
        // The tail notice sits after a wall of text, so the title says it too.
        new AlertDialog.Builder(this)
                .setTitle(entry.name + (cut ? "（仅显示开头部分）" : ""))
                .setView(scroll)
                .setPositiveButton("保存", (dialog, which) -> download(entry, false))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void previewPdf(WlistApi.FileEntry entry) {
        if (entry.size > PDF_LIMIT) {
            unsupported(entry, "PDF 超过 80 MB。");
            return;
        }
        WlistApi.CancelSignal cancel = beginTransfer("正在读取 PDF…");
        transfers.execute(() -> {
            File file = cacheFile("pdf");
            try {
                api.downloadFile(entry, file, cancel,
                        bytes -> reportTransfer(cancel, "正在读取 PDF…" + percent(bytes, entry.size)));
                List<Bitmap> pages;
                try {
                    pages = renderPdf(file, PDF_PAGES);
                } catch (Exception error) {
                    main.post(() -> {
                        if (activeTransfer != cancel) return;
                        endTransfer(cancel);
                        if (alive()) unsupported(entry, "这个 PDF 没有办法在应用内显示。");
                    });
                    return;
                }
                main.post(() -> {
                    if (activeTransfer != cancel) {
                        for (Bitmap page : pages) page.recycle();
                        return;
                    }
                    endTransfer(cancel);
                    if (alive()) showPdf(entry, pages);
                });
            } catch (Exception error) {
                main.post(() -> failPreview(cancel, error));
            } finally {
                file.delete();
            }
        });
    }

    private void showPdf(WlistApi.FileEntry entry, List<Bitmap> pages) {
        LinearLayout pagesBox = new LinearLayout(this);
        pagesBox.setOrientation(LinearLayout.VERTICAL);
        pagesBox.setPadding(dp(12), dp(8), dp(12), dp(8));
        for (Bitmap page : pages) {
            ImageView image = new ImageView(this);
            image.setImageBitmap(page);
            image.setAdjustViewBounds(true);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            pagesBox.addView(image, marginBottom(10));
        }
        ScrollView scroll = new ScrollView(this);
        scroll.addView(pagesBox);
        new AlertDialog.Builder(this)
                .setTitle(entry.name + "（显示前 " + pages.size() + " 页）")
                .setView(scroll)
                .setPositiveButton("保存", (dialog, which) -> download(entry, false))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** Video and audio play straight off the network, so a film does not have to land on the phone first. */
    private void previewMedia(WlistApi.FileEntry entry, boolean video) {
        WlistApi.CancelSignal cancel = beginTransfer(video ? "正在连接视频…" : "正在连接音频…");
        transfers.execute(() -> {
            try {
                // As on the site: the presigned storage link first, WList's own stream as the fallback.
                WlistApi.MediaSource direct = api.directMedia(entry);
                WlistApi.MediaSource proxied = api.proxiedMedia(entry);
                main.post(() -> {
                    if (activeTransfer != cancel) return;
                    endTransfer(cancel);
                    if (!alive()) return;
                    if (video) showVideo(entry, direct, proxied, 0, 0);
                    else showAudio(entry, direct, proxied);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (activeTransfer != cancel) return;
                    endTransfer(cancel);
                    if (alive()) unsupported(entry, "没有连上文件，请检查网络后重试。");
                });
            }
        });
    }

    private void showVideo(WlistApi.FileEntry entry, WlistApi.MediaSource direct, WlistApi.MediaSource proxied,
                           int attempt, int resumeAt) {
        VideoView view = new VideoView(this);
        activeVideo = view;
        view.setKeepScreenOn(true);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.BLACK);
        frame.addView(view, new FrameLayout.LayoutParams(-1, dp(240)));
        TextView status = text(attempt == 0 ? "正在缓冲…" : "正在切换线路…", 12, WHITE);
        status.setGravity(Gravity.CENTER);
        status.setPadding(dp(14), dp(6), dp(14), dp(6));
        status.setBackgroundColor(0x99000000);
        frame.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setView(frame)
                .setPositiveButton("下载", (d, which) -> download(entry, false))
                .setNegativeButton("关闭", null)
                .show();
        view.setOnPreparedListener(player -> {
            status.setVisibility(View.GONE);
            if (resumeAt > 0) view.seekTo(resumeAt);
            view.start();
        });
        view.setOnInfoListener((player, what, extra) -> {
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) status.setVisibility(View.VISIBLE);
            else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) status.setVisibility(View.GONE);
            return false;
        });
        view.setOnErrorListener((player, what, extra) -> {
            // The presigned link dropped: pick up where it stopped on WList's own stream.
            int at = view.getCurrentPosition();
            dialog.setOnDismissListener(null);
            dialog.dismiss();
            view.stopPlayback();
            if (activeVideo == view) activeVideo = null;
            if (attempt == 0 && direct != null) showVideo(entry, null, proxied, 1, at);
            else cannotPlay(entry, "这个视频没办法在线播放");
            return true;
        });
        dialog.setOnDismissListener(d -> {
            view.stopPlayback();
            if (activeVideo == view) activeVideo = null;
        });
        // Back leaves the player; touching outside the dialog must not stop the film.
        dialog.setCanceledOnTouchOutside(false);
        MediaController controller = new MediaController(this);
        controller.setAnchorView(view);
        view.setMediaController(controller);
        WlistApi.MediaSource source = attempt == 0 && direct != null ? direct : proxied;
        view.setVideoURI(Uri.parse(source.url), source.headers);
    }

    private void showAudio(WlistApi.FileEntry entry, WlistApi.MediaSource direct, WlistApi.MediaSource proxied) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(6), dp(20), dp(4));
        TextView status = text("正在连接…", 13, MUTED);
        box.addView(status);
        Button toggle = button("准备中…", false);
        toggle.setEnabled(false);
        LinearLayout.LayoutParams toggleLp = new LinearLayout.LayoutParams(-1, dp(46));
        toggleLp.topMargin = dp(10);
        box.addView(toggle, toggleLp);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setView(box)
                .setPositiveButton("保存", (d, which) -> download(entry, false))
                .setNegativeButton("关闭", null)
                .show();
        dialog.setOnDismissListener(d -> releasePlayer());
        toggle.setOnClickListener(v -> {
            MediaPlayer player = activePlayer;
            if (player == null) return;
            if (player.isPlaying()) {
                player.pause();
                toggle.setText("继续播放");
                status.setText("已暂停");
            } else {
                player.start();
                toggle.setText("暂停");
                status.setText("正在播放…");
            }
        });
        playAudio(entry, direct, proxied, 0, 0, status, toggle);
    }

    private void playAudio(WlistApi.FileEntry entry, WlistApi.MediaSource direct, WlistApi.MediaSource proxied,
                           int attempt, int resumeAt, TextView status, Button toggle) {
        releasePlayer();
        WlistApi.MediaSource source = attempt == 0 && direct != null ? direct : proxied;
        MediaPlayer player = new MediaPlayer();
        activePlayer = player;
        try {
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build());
            player.setDataSource(this, Uri.parse(source.url), source.headers);
            player.setOnPreparedListener(ready -> {
                if (resumeAt > 0) ready.seekTo(resumeAt);
                ready.start();
                toggle.setEnabled(true);
                toggle.setText("暂停");
                status.setText("正在播放… · " + formatBytes(entry.size));
            });
            player.setOnCompletionListener(done -> {
                done.seekTo(0);
                toggle.setText("重新播放");
                status.setText("播放完毕");
            });
            player.setOnErrorListener((broken, what, extra) -> {
                int at = broken.getCurrentPosition();
                releasePlayer();
                if (attempt == 0 && direct != null) {
                    status.setText("正在切换线路…");
                    playAudio(entry, null, proxied, 1, at, status, toggle);
                } else {
                    toggle.setText("无法播放");
                    status.setText("这个音频没办法在线播放，可以保存后用其他播放器打开。");
                }
                return true;
            });
            player.prepareAsync();
        } catch (Exception error) {
            releasePlayer();
            if (attempt == 0 && direct != null) {
                status.setText("正在切换线路…");
                playAudio(entry, null, proxied, 1, 0, status, toggle);
            } else {
                toggle.setText("无法播放");
                status.setText("播放失败：" + readable(error));
            }
        }
    }

    private void releasePlayer() {
        MediaPlayer player = activePlayer;
        activePlayer = null;
        if (player != null) {
            try { player.release(); } catch (Exception ignored) { }
        }
    }

    private void cannotPlay(WlistApi.FileEntry entry, String reason) {
        unsupported(entry, reason + "，可能是不支持的编码或者网络不通。");
    }

    private void unsupported(WlistApi.FileEntry entry, String reason) {
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setMessage(reason + "\n\n可以保存到手机后，用其他应用打开。")
                .setPositiveButton("保存到手机", (dialog, which) -> download(entry, true))
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- download ----------

    private void download(WlistApi.FileEntry entry, boolean openAfter) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            pendingDownload = entry;
            pendingOpenAfter = openAfter;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, WRITE_PERMISSION);
            return;
        }
        WlistApi.CancelSignal cancel = beginTransfer("正在准备下载…");
        progressDialog = buildProgressDialog(entry);
        refreshLoading();
        transfers.execute(() -> {
            File temp = new File(getCacheDir(), "downloads/" + UUID.randomUUID() + ".part");
            try {
                File parent = temp.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建下载缓存目录。");
                }
                api.downloadFile(entry, temp, cancel,
                        bytes -> main.post(() -> { if (activeTransfer == cancel) updateProgress(bytes, entry.size); }));
                if (cancel.isCancelled()) return;
                String mime = mimeFor(entry.name);
                Uri uri = saveToDownloads(temp, safeName(entry.name), mime);
                main.post(() -> {
                    if (activeTransfer != cancel) return;
                    endTransfer(cancel);
                    if (!alive()) return;
                    if (openAfter) openUri(uri, mime);
                    else showDownloaded(uri, entry, mime);
                });
            } catch (Exception error) {
                main.post(() -> {
                    if (activeTransfer != cancel) return;
                    endTransfer(cancel);
                    if (alive()) toast(cancel.isCancelled() ? "已取消下载" : "下载失败：" + readable(error));
                });
            } finally {
                temp.delete();
            }
        });
    }

    private AlertDialog buildProgressDialog(WlistApi.FileEntry entry) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(14), dp(20), dp(4));
        TextView name = text(entry.name, 14, INK, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        box.addView(name);
        progressLabel = text("0 B / " + formatBytes(entry.size), 12, MUTED);
        box.addView(progressLabel, top(5));
        progressProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressProgressBar.setMax(100);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(16));
        barLp.topMargin = dp(8);
        box.addView(progressProgressBar, barLp);
        AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle("正在下载")
                .setView(box)
                .setNegativeButton("取消", (dialog, which) -> {
                    if (activeTransfer != null) activeTransfer.cancel();
                })
                .setOnCancelListener(dialog -> {
                    if (activeTransfer != null) activeTransfer.cancel();
                })
                .show();
        // Back cancels like the button does; a stray tap on the dimmed area must not throw the download away.
        progress.setCanceledOnTouchOutside(false);
        return progress;
    }

    /** Progress is repainted at most five times a second; big files arrive in thousands of chunks. */
    private void updateProgress(long bytes, long total) {
        if (progressLabel == null || progressProgressBar == null) return;
        long now = SystemClock.elapsedRealtime();
        if (bytes < total && now - progressPaintedAt < 200) return;
        progressPaintedAt = now;
        int percent = total > 0 ? (int) Math.min(100, bytes * 100 / total) : 0;
        progressLabel.setText(formatBytes(bytes) + " / " + formatBytes(total) + " · " + percent + "%");
        progressProgressBar.setProgress(percent);
    }

    private void dismissProgress() {
        if (progressDialog != null) {
            try { progressDialog.dismiss(); } catch (Exception ignored) { }
            progressDialog = null;
        }
        progressLabel = null;
        progressProgressBar = null;
        progressPaintedAt = 0;
    }

    private Uri saveToDownloads(File source, String name, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/WList");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("无法在“下载”目录创建文件");
            boolean success = false;
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IOException("无法写入“下载”目录");
                byte[] buffer = new byte[256 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                success = true;
            } finally {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                if (!success) getContentResolver().delete(uri, null, null);
            }
            return readableUri(uri, name);
        }

        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "WList");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建“下载/WList”目录");
        File target = uniqueFile(dir, name);
        try (InputStream in = new FileInputStream(source);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[256 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
        return FileProvider.getUriForFile(this, "com.wlist.mobile.fileprovider", target);
    }

    /** The file just registered under Downloads: our own FileProvider link is what every other app can open. */
    private Uri readableUri(Uri mediaUri, String requestedName) {
        try (Cursor cursor = getContentResolver().query(mediaUri,
                new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null)) {
            String actual = cursor != null && cursor.moveToFirst() ? cursor.getString(0) : null;
            File file = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "WList/" + (actual == null || actual.isEmpty() ? requestedName : actual));
            if (file.isFile()) return FileProvider.getUriForFile(this, "com.wlist.mobile.fileprovider", file);
        } catch (Exception ignored) {
            // Fall back to the MediaStore link.
        }
        return mediaUri;
    }

    private void showDownloaded(Uri uri, WlistApi.FileEntry entry, String mime) {
        new AlertDialog.Builder(this)
                .setTitle("已保存到手机")
                .setMessage("位置：下载/WList/" + entry.name)
                .setPositiveButton("打开", (dialog, which) -> openUri(uri, mime))
                .setNeutralButton("分享", (dialog, which) -> shareUri(uri, mime))
                .setNegativeButton("完成", null)
                .show();
    }

    private void openUri(Uri uri, String mime) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, mime);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "打开文件"));
        } catch (Exception error) {
            toast("手机上没有能打开这个格式的应用，文件已保存到 下载/WList。");
        }
    }

    private void shareUri(Uri uri, String mime) {
        try {
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType(mime);
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "分享文件"));
        } catch (Exception error) {
            toast("没有可以用来分享的应用。");
        }
    }

    @Override public void onBackPressed() {
        if (!trail.isEmpty()) {
            goUp();
            return;
        }
        super.onBackPressed();
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != WRITE_PERMISSION) return;
        WlistApi.FileEntry entry = pendingDownload;
        boolean open = pendingOpenAfter;
        pendingDownload = null;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED && entry != null) {
            download(entry, open);
        } else {
            toast("没有存储权限，没办法保存到下载目录。");
        }
    }

    @Override protected void onDestroy() {
        if (activeTransfer != null) activeTransfer.cancel();
        releasePlayer();
        if (activeVideo != null) activeVideo.stopPlayback();
        io.shutdownNow();
        transfers.shutdownNow();
        super.onDestroy();
    }

    // ---------- decoding ----------

    /** Decodes a preview-sized bitmap and turns JPEG phone photos the right way up. */
    private Bitmap decodeImage(InputStream in, String ext, WlistApi.CancelSignal cancel, long expected) throws IOException {
        byte[] bytes = readFully(in, expected, Long.MAX_VALUE, cancel);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / sample > 1600 || bounds.outHeight / sample > 1600) sample *= 2;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (bitmap == null) return null;
        int degrees = ext.equals("jpg") || ext.equals("jpeg") ? jpegRotation(bytes) : 0;
        if (degrees == 0) return bitmap;
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    private int jpegRotation(byte[] bytes) {
        File file = cacheFile("jpg");
        try {
            try (OutputStream out = new FileOutputStream(file)) { out.write(bytes); }
            int orientation = new ExifInterface(file.getAbsolutePath())
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (orientation == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (orientation == ExifInterface.ORIENTATION_ROTATE_270) return 270;
            return 0;
        } catch (Exception ignored) {
            return 0;
        } finally {
            file.delete();
        }
    }

    private List<Bitmap> renderPdf(File file, int maxPages) throws IOException {
        List<Bitmap> pages = new ArrayList<>();
        ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
            PdfRenderer renderer = new PdfRenderer(descriptor);
            try {
                int count = Math.min(renderer.getPageCount(), maxPages);
                for (int i = 0; i < count; i++) {
                    PdfRenderer.Page page = renderer.openPage(i);
                    try {
                        int width = page.getWidth();
                        int height = page.getHeight();
                        float scale = width <= 0 ? 1f : 1080f / width;
                        Bitmap bitmap = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
                                Math.max(1, Math.round(height * scale)), Bitmap.Config.ARGB_8888);
                        bitmap.eraseColor(Color.WHITE);
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                        pages.add(bitmap);
                    } finally {
                        page.close();
                    }
                }
            } finally {
                renderer.close();
            }
        } finally {
            descriptor.close();
        }
        return pages;
    }

    /** Reads at most {@code limit} bytes, reporting progress roughly every half megabyte. */
    private byte[] readFully(InputStream in, long expected, long limit, WlistApi.CancelSignal cancel) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int sinceReport = 0;
        int read;
        while (total < limit && (read = in.read(buffer, 0, (int) Math.min(buffer.length, limit - total))) != -1) {
            out.write(buffer, 0, read);
            total += read;
            sinceReport += read;
            if (sinceReport >= 512 * 1024) {
                sinceReport = 0;
                final long done = total;
                reportTransfer(cancel, "已接收 " + formatBytes(done) + percent(done, expected));
            }
            if (cancel != null && cancel.isCancelled()) throw new InterruptedIOException("已取消");
        }
        return out.toByteArray();
    }

    private static boolean hasUtf16Bom(byte[] bytes) {
        if (bytes.length < 2) return false;
        int first = bytes[0] & 0xFF, second = bytes[1] & 0xFF;
        return (first == 0xFF && second == 0xFE) || (first == 0xFE && second == 0xFF);
    }

    private static boolean looksBinary(byte[] bytes) {
        if (hasUtf16Bom(bytes)) return false;
        int limit = Math.min(bytes.length, 8192);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) return true;
        }
        return false;
    }

    private static String decodeText(byte[] bytes) {
        if (hasUtf16Bom(bytes)) {
            boolean little = (bytes[0] & 0xFF) == 0xFF;
            return new String(bytes, 2, bytes.length - 2, little ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (Exception ignored) {
            try {
                return Charset.forName("GBK").newDecoder()
                        .onMalformedInput(CodingErrorAction.REPLACE)
                        .onUnmappableCharacter(CodingErrorAction.REPLACE)
                        .decode(ByteBuffer.wrap(bytes)).toString();
            } catch (Exception error) {
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
    }

    // ---------- helpers ----------

    /** True when {@code path} is the folder root or lies below it. */
    private static boolean within(String root, String path) {
        return path.equals(root) || (root.isEmpty() ? !path.isEmpty() : path.startsWith(root + "/"));
    }

    private static String extension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isImage(String ext) {
        return ext.equals("jpg") || ext.equals("jpeg") || ext.equals("png") || ext.equals("gif")
                || ext.equals("webp") || ext.equals("bmp") || ext.equals("heic") || ext.equals("heif")
                || ext.equals("avif");
    }

    private static boolean isVideo(String ext) {
        return ext.equals("mp4") || ext.equals("mkv") || ext.equals("mov") || ext.equals("webm")
                || ext.equals("avi") || ext.equals("3gp") || ext.equals("m4v") || ext.equals("ts");
    }

    private static boolean isAudio(String ext) {
        return ext.equals("mp3") || ext.equals("wav") || ext.equals("flac") || ext.equals("m4a")
                || ext.equals("aac") || ext.equals("ogg") || ext.equals("opus") || ext.equals("wma");
    }

    private static boolean isText(String ext) {
        return ext.equals("txt") || ext.equals("md") || ext.equals("json") || ext.equals("xml")
                || ext.equals("csv") || ext.equals("log") || ext.equals("srt") || ext.equals("ass")
                || ext.equals("html") || ext.equals("htm") || ext.equals("css") || ext.equals("js")
                || ext.equals("java") || ext.equals("kt") || ext.equals("py") || ext.equals("sh")
                || ext.equals("yaml") || ext.equals("yml") || ext.equals("ini") || ext.equals("conf")
                || ext.equals("sql");
    }

    private static String iconFor(WlistApi.FileEntry entry) {
        if (entry.directory) return "📁";
        String ext = extension(entry.name);
        if (isImage(ext)) return "🖼️";
        if (isVideo(ext)) return "🎬";
        if (isAudio(ext)) return "🎵";
        if (ext.equals("pdf")) return "📕";
        if (isText(ext)) return "📄";
        return "📦";
    }

    private static String mimeFor(String name) {
        String ext = extension(name);
        String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        if (mime != null) return mime;
        switch (ext) {
            case "md": case "txt": case "log": return "text/plain";
            case "json": return "application/json";
            case "yaml": case "yml": return "text/yaml";
            case "mp4": return "video/mp4";
            case "mkv": return "video/x-matroska";
            case "mp3": return "audio/mpeg";
            case "flac": return "audio/flac";
            default: return "application/octet-stream";
        }
    }

    private static String shortDate(String value) {
        if (value == null || value.isEmpty()) return "";
        String normalized = value.replace('T', ' ');
        return normalized.length() > 16 ? normalized.substring(0, 16) : normalized;
    }

    private static String percent(long bytes, long total) {
        return total > 0 ? " " + Math.min(100, bytes * 100 / total) + "%" : "";
    }

    private static String formatBytes(long size) {
        if (size < 1024) return size + " B";
        double value = size;
        String[] units = {"KB", "MB", "GB", "TB"};
        int index = -1;
        while (value >= 1024 && index < units.length - 1) {
            value /= 1024;
            index++;
        }
        return new java.text.DecimalFormat(index <= 0 ? "0.#" : "0.##").format(value) + " " + units[index];
    }

    private static String safeName(String name) {
        String value = name == null || name.trim().isEmpty() ? "download" : name.trim();
        return value.replace('/', '_').replace('\\', '_').replace('\0', '_');
    }

    private static File uniqueFile(File dir, String name) {
        File file = new File(dir, name);
        if (!file.exists()) return file;
        String base = name;
        String extension = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            extension = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            File candidate = new File(dir, base + " (" + i + ")" + extension);
            if (!candidate.exists()) return candidate;
        }
        return new File(dir, System.currentTimeMillis() + "-" + name);
    }

    private static String readable(Exception error) {
        if (error == null) return "未知错误";
        if (error instanceof SocketTimeoutException) return "连接超时，请检查网络后重试";
        if (error instanceof UnknownHostException) return "找不到服务器，请检查网络或网站地址";
        if (error instanceof javax.net.ssl.SSLException) return "安全连接失败，请检查网络或代理";
        String message = error.getMessage();
        return message == null || message.trim().isEmpty() ? error.getClass().getSimpleName() : message;
    }

    private File cacheFile(String extension) {
        File dir = new File(getCacheDir(), "preview");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("无法创建预览缓存目录");
        return new File(dir, UUID.randomUUID().toString() + "." + extension);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout.LayoutParams top(int value) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-2, -2);
        params.topMargin = dp(value);
        return params;
    }

    private LinearLayout.LayoutParams marginBottom(int value) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(value);
        return params;
    }

    private TextView text(String value, int sp, int color) {
        return text(value, sp, color, false);
    }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value == null ? "" : value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        view.setTypeface(Typeface.DEFAULT, bold ? Typeface.BOLD : Typeface.NORMAL);
        return view;
    }

    private TextView hint(String message) {
        TextView view = text(message, 12, MUTED);
        view.setLineSpacing(dp(2), 1f);
        view.setPadding(dp(12), dp(9), dp(12), dp(9));
        view.setBackground(round(0xFFF3F8F9, 12));
        return view;
    }

    private Button small(String label) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(INK);
        button.setMinHeight(dp(38));
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setBackground(round(0xFFF2F7F9, 12));
        return button;
    }

    private Button pill(String label, int foreground, int background) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(foreground);
        button.setMinWidth(0);
        button.setMinHeight(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        button.setBackground(round(background, 11));
        return button;
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        button.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        button.setTextColor(primary ? WHITE : INK);
        button.setBackground(round(primary ? TEAL : WHITE, 14, primary ? TEAL : BORDER, primary ? 0 : 1));
        return button;
    }

    private GradientDrawable round(int color, int radiusDp) {
        return round(color, radiusDp, color, 0);
    }

    private GradientDrawable round(int color, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) drawable.setStroke(dp(strokeDp), strokeColor);
        return drawable;
    }

    private static final class FolderInfo {
        final int id;
        final int storageId;
        /** The folder's path inside its bucket, without edge slashes. */
        final String root;
        final String displayPath;
        final boolean pool;
        /** Public pooled folder that takes guest uploads: WList purges its files after a week. */
        final boolean transferDisk;
        /** WList's parent folder id, or -1 for a top-level folder. */
        final int parentId;
        /** The top of this folder's chain; the folder itself when it is top-level. */
        final int rootId;

        FolderInfo(int id, int storageId, String storagePath, String displayPath, boolean pool, boolean transferDisk,
                   int parentId, int rootId) {
            this.id = id;
            this.storageId = storageId;
            this.root = storagePath == null ? "" : storagePath.replaceAll("^/+|/+$", "");
            this.displayPath = displayPath;
            this.pool = pool;
            this.transferDisk = transferDisk;
            this.parentId = parentId;
            this.rootId = rootId;
        }
    }
}
