package com.wlist.mobile;

import android.content.Context;
import android.net.Uri;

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
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Client for the existing WList session, folder, file and aggregate-disk APIs. */
public final class WlistApi {
    public interface ProgressListener { void onProgress(long transferredBytes); }

    public static final class ApiException extends IOException {
        public final int status;
        ApiException(int status, String message) { super(message); this.status = status; }
    }

    /** Stops an in-flight transfer: the copy loop polls the flag and the open socket gets closed. */
    public static final class CancelSignal {
        private volatile boolean cancelled;
        private volatile HttpURLConnection connection;

        public void cancel() {
            cancelled = true;
            HttpURLConnection current = connection;
            if (current != null) current.disconnect();
        }

        public boolean isCancelled() { return cancelled; }
    }

    public static final class FileEntry {
        public final int storageId;
        public final String name;
        /** Path of a bucket file relative to its storage; directory keys end with "/". Empty for pooled files. */
        public final String key;
        public final long size;
        public final String lastModified;
        public final boolean directory;
        /** Manifest id of an aggregate-disk file; empty for files kept in one bucket. */
        public final String poolFileId;
        /** Extra line shown under the name (chunk spread, uploader); may be empty. */
        public final String note;

        FileEntry(int storageId, String name, String key, long size, String lastModified,
                  boolean directory, String poolFileId, String note) {
            this.storageId = storageId;
            this.name = name;
            this.key = key;
            this.size = size;
            this.lastModified = lastModified == null ? "" : lastModified;
            this.directory = directory;
            this.poolFileId = poolFileId == null ? "" : poolFileId;
            this.note = note == null ? "" : note;
        }

        public boolean pooled() { return !poolFileId.isEmpty(); }
    }

    public static final class Listing {
        public final List<FileEntry> entries;
        /** WList stops a listing at 10,000 items; true means the folder holds more. */
        public final boolean truncated;

        Listing(List<FileEntry> entries, boolean truncated) {
            this.entries = entries;
            this.truncated = truncated;
        }
    }

    /** One place a media player can read a file from. */
    public static final class MediaSource {
        public final String url;
        public final Map<String, String> headers;
        MediaSource(String url, Map<String, String> headers) {
            this.url = url;
            this.headers = headers;
        }
    }

    private static final int API_TIMEOUT_MS = 15_000;
    /** File bodies may pause while WList fetches the next pooled chunk from slow storage. */
    private static final int TRANSFER_TIMEOUT_MS = 60_000;
    /** A storage endpoint that is not answering is skipped quickly; WList's own route still serves the file. */
    private static final int DIRECT_CONNECT_TIMEOUT_MS = 8_000;
    private static final int MAX_REDIRECTS = 3;
    private static final int BUFFER_SIZE = 256 * 1024;
    private static final long MULTIPART_PART_SIZE = 16L * 1024 * 1024;
    private static final long NORMAL_SIMPLE_UPLOAD_LIMIT = 40L * 1024 * 1024;
    private final AppPrefs prefs;
    /** Storages whose presigned links cannot be minted or already broke a transfer; these only go through WList. */
    private final Set<Integer> directLinkFailures = new HashSet<>();

    public WlistApi(Context context) { prefs = new AppPrefs(context); }

    public void login(String server, String username, String password) throws Exception {
        String base = normalizeServer(server);
        if (!"https".equalsIgnoreCase(new URL(base).getProtocol())) {
            throw new IOException("为保护账号密码，请使用 HTTPS 的 WList 地址登录。HTTP 地址只支持公开访客上传。");
        }
        prefs.setServer(base);
        JSONObject body = new JSONObject().put("action", "login")
                .put("username", username).put("password", password);
        HttpResult result = request("POST", base + "/api/storages", body, null);
        JSONObject json = result.json();
        if (result.code < 200 || result.code >= 300) {
            if (result.connection != null) result.connection.disconnect();
            throw new ApiException(result.code, errorMessage(json, "登录失败"));
        }
        String setCookie = result.connection == null ? null : result.connection.getHeaderField("Set-Cookie");
        if (setCookie == null || !setCookie.startsWith("session=")) {
            if (result.connection != null) result.connection.disconnect();
            throw new IOException("WList 登录响应没有返回有效会话。");
        }
        String cookie = setCookie.split(";", 2)[0];
        prefs.saveSessionCookie(cookie);
        prefs.setUsername(username);
    }

    public JSONObject currentUser() throws Exception {
        return requestJson("GET", "/api/me", null, true);
    }

    public JSONArray folders() throws Exception {
        return requestJson("GET", "/api/folders", null, true).optJSONArray("folders");
    }

    public void logout() {
        try {
            requestJson("POST", "/api/storages", new JSONObject().put("action", "logout"), true);
        } catch (Exception ignored) { }
        prefs.clearSession();
    }

    public void uploadTask(UploadStore.Task original, UploadStore store, ProgressListener listener) throws Exception {
        File file = new File(original.path);
        if (!file.isFile()) throw new IOException("手机里的待上传文件已不存在，请重新选择。");
        if (file.length() != original.size) throw new IOException("待上传文件大小已变化，请重新选择。");

        if ("normal".equals(original.folderMode)) {
            uploadNormal(original, file, listener);
            return;
        }

        UploadStore.Task task = original;
        if (task.fileId == null || task.planJson == null || task.planJson.isEmpty()) {
            JSONObject init = new JSONObject().put("folderId", task.folderId)
                    .put("name", task.name).put("size", task.size).put("contentType", task.mime)
                    .put("includeTelegram", false);
            JSONObject result = requestJson("POST", "/api/pool?action=init", init, true);
            JSONObject remote = result.getJSONObject("file");
            String fileId = remote.getString("id");
            JSONArray chunks = remote.getJSONArray("chunks");
            store.savePlan(task.id, fileId, chunks.toString());
            task.fileId = fileId;
            task.planJson = chunks.toString();
            task.nextChunk = 0;
            task.uploaded = 0;
        }

        JSONArray chunks = new JSONArray(task.planJson);
        long completeBytes = task.uploaded;
        for (int index = task.nextChunk; index < chunks.length(); index++) {
            JSONObject chunk = chunks.getJSONObject(index);
            int storageId = chunk.getInt("storageId");
            String key = chunk.getString("key");
            long size = chunk.getLong("size");
            long start = chunk.getLong("start");
            String apiPath = storagePath(storageId, key);

            JSONObject signed = requestJson("POST", "/api/pool?action=chunk-url",
                    new JSONObject().put("fileId", task.fileId).put("index", chunk.getInt("i")), true);
            String signedUrl = signed.optString("url", "");

            boolean uploaded = false;
            if (!signedUrl.isEmpty()) {
                try {
                    putRange(signedUrl, file, start, size, task.mime, null,
                            completeBytes, listener);
                    uploaded = true;
                } catch (Exception directError) {
                    // A native client has no browser CORS restrictions. Still fall back to WList's
                    // multipart proxy if a signed storage URL itself rejects or loses the request.
                }
            }
            if (!uploaded) {
                if (size == 0) {
                    putRange(serverUrl(apiPath), file, start, size, task.mime, prefs.getSessionCookie(),
                            completeBytes, listener);
                } else {
                    uploadViaMultipart(apiPath, file, start, size, task.mime, completeBytes, listener);
                }
            }

            completeBytes += size;
            store.advanceChunk(task.id, index + 1, completeBytes);
            task.nextChunk = index + 1;
            task.uploaded = completeBytes;
            if (listener != null) listener.onProgress(completeBytes);
        }

        requestJson("POST", "/api/pool?action=complete",
                new JSONObject().put("fileId", task.fileId), true);
    }

    private void uploadNormal(UploadStore.Task task, File file, ProgressListener listener) throws Exception {
        if (task.storageId <= 0) throw new IOException("目录的存储信息不完整，请重新选择目录。");
        String parent = task.folderPath == null ? "" : task.folderPath.replaceAll("^/+|/+$", "");
        String key = parent.isEmpty() ? task.name : parent + "/" + task.name;
        String path = storagePath(task.storageId, key);
        if (task.size <= NORMAL_SIMPLE_UPLOAD_LIMIT) {
            HttpResult result = putRange(serverUrl(path), file, 0, task.size, task.mime,
                    prefs.getSessionCookie(), 0, listener);
            if (result.connection != null) result.connection.disconnect();
        } else {
            try {
                uploadViaMultipart(path, file, 0, task.size, task.mime, 0, listener);
            } catch (Exception error) {
                throw new IOException("此目录的存储后端无法完成大文件分片上传。请改选聚合盘，或确认该存储支持 multipart 上传。\n" + error.getMessage(), error);
            }
        }
    }

    private void uploadViaMultipart(String apiPath, File file, long fileOffset, long size,
                                    String mime, long totalBefore, ProgressListener listener) throws Exception {
        JSONObject init = requestJson("POST", apiPath + "?action=multipart-init",
                new JSONObject().put("contentType", mime).put("size", size)
                        .put("chunkSize", MULTIPART_PART_SIZE), true);
        String uploadId = init.getString("uploadId");
        try {
            int count = (int) Math.ceil((double) size / MULTIPART_PART_SIZE);

            JSONObject urlResponse = requestJson("POST", apiPath + "?action=multipart-urls",
                    new JSONObject().put("uploadId", uploadId)
                            .put("partNumbers", numbers(count)), true);
            JSONObject urls = urlResponse.optJSONObject("urls");
            JSONArray parts = new JSONArray();
            long completedInChunk = 0;

            for (int part = 1; part <= count; part++) {
                long length = Math.min(MULTIPART_PART_SIZE, size - completedInChunk);
                String partUrl = urls == null ? "" : urls.optString(String.valueOf(part), "");
                String etag = "";
                if (!partUrl.isEmpty()) {
                    try {
                        HttpResult uploaded = putRange(partUrl, file, fileOffset + completedInChunk,
                                length, mime, null, totalBefore + completedInChunk, listener);
                        etag = uploaded.etag;
                    } catch (Exception ignored) { }
                }
                if (etag.isEmpty()) {
                    String proxyPath = apiPath + "?action=multipart-upload&uploadId=" +
                            Uri.encode(uploadId) + "&partNumber=" + part;
                    HttpResult uploaded = putRange(serverUrl(proxyPath), file,
                            fileOffset + completedInChunk, length, mime, prefs.getSessionCookie(),
                            totalBefore + completedInChunk, listener);
                    JSONObject body = uploaded.json();
                    etag = body.optString("etag", uploaded.etag);
                }
                if (etag.isEmpty()) throw new IOException("存储端没有返回分片校验标记。");
                parts.put(new JSONObject().put("partNumber", part).put("etag", etag));
                completedInChunk += length;
            }

            requestJson("POST", apiPath + "?action=multipart-complete",
                    new JSONObject().put("uploadId", uploadId).put("parts", parts), true);
        } catch (Exception error) {
            try {
                requestJson("POST", apiPath + "?action=multipart-abort",
                        new JSONObject().put("uploadId", uploadId), true);
            } catch (Exception ignored) { }
            throw error;
        }
    }

    private JSONArray numbers(int count) throws Exception {
        JSONArray array = new JSONArray();
        for (int i = 1; i <= count; i++) array.put(i);
        return array;
    }

    private HttpResult putRange(String target, File file, long offset, long length, String mime,
                                String cookie, long totalBefore, ProgressListener listener) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(target).openConnection();
        connection.setRequestMethod("PUT");
        connection.setDoOutput(true);
        connection.setConnectTimeout(30_000);
        connection.setReadTimeout(0);
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Content-Type", mime == null ? "application/octet-stream" : mime);
        if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
        connection.setFixedLengthStreamingMode(length);
        long sent = 0;
        try (FileInputStream input = new FileInputStream(file);
             OutputStream output = connection.getOutputStream()) {
            skipFully(input, offset);
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while (sent < length && (read = input.read(buffer, 0,
                    (int) Math.min(buffer.length, length - sent))) != -1) {
                output.write(buffer, 0, read);
                sent += read;
                if (listener != null) listener.onProgress(totalBefore + sent);
            }
            if (sent != length) throw new IOException("本地文件读取不完整。");
            output.flush();
        } catch (Exception error) {
            connection.disconnect();
            throw error;
        }
        int code = connection.getResponseCode();
        String text = responseText(connection, code);
        String etag = connection.getHeaderField("ETag");
        connection.disconnect();
        if (code < 200 || code >= 300) throw new ApiException(code, text.isEmpty() ? "上传失败 (HTTP " + code + ")" : text);
        return new HttpResult(code, null, text, etag == null ? "" : etag.replace("\"", ""));
    }

    private void skipFully(InputStream input, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped <= 0) {
                if (input.read() == -1) throw new IOException("无法定位到文件分片位置。");
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    /** Lists one directory through WList's file route. Folders come first, then files, both by name. */
    public Listing listFiles(int storageId, String folderPath) throws Exception {
        String clean = folderPath == null ? "" : folderPath.replaceAll("^/+|/+$", "");
        StringBuilder url = new StringBuilder("/api/files/").append(storageId).append('/');
        if (!clean.isEmpty()) url.append(encodePath(clean));
        JSONObject json = requestJson("GET", url + "?action=list", null, true);
        LinkedHashMap<String, FileEntry> unique = new LinkedHashMap<>();
        JSONArray prefixes = json.optJSONArray("prefixes");
        if (prefixes != null) {
            for (int i = 0; i < prefixes.length(); i++) {
                String key = prefixes.optString(i, "");
                if (key.isEmpty()) continue;
                unique.put(key, new FileEntry(storageId, displayName(key), key, 0, "", true, "", ""));
            }
        }
        JSONArray objects = json.optJSONArray("objects");
        if (objects != null) {
            for (int i = 0; i < objects.length(); i++) {
                JSONObject object = objects.optJSONObject(i);
                if (object == null) continue;
                String key = object.optString("key", "");
                if (key.isEmpty()) continue;
                boolean directory = object.optBoolean("isDirectory", key.endsWith("/"));
                String name = object.optString("name", "");
                if (name.isEmpty()) name = displayName(key);
                unique.put(key, new FileEntry(storageId, name, key, object.optLong("size", 0),
                        object.optString("lastModified", ""), directory, "", ""));
            }
        }
        List<FileEntry> result = new ArrayList<>(unique.values());
        result.sort((a, b) -> {
            if (a.directory != b.directory) return a.directory ? -1 : 1;
            return a.name.compareToIgnoreCase(b.name);
        });
        return new Listing(result, json.optBoolean("isTruncated", false));
    }

    /** Lists the aggregate-disk files of a folder from WList's manifest, newest first as the site shows them. */
    public List<FileEntry> listPoolFiles(int folderId) throws Exception {
        JSONObject json = requestJson("GET", "/api/pool?folderId=" + folderId, null, true);
        JSONArray files = json.optJSONArray("files");
        List<FileEntry> result = new ArrayList<>();
        if (files == null) return result;
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.optJSONObject(i);
            if (file == null) continue;
            String name = file.optString("name", "");
            String id = file.optString("id", "");
            if (name.isEmpty() || id.isEmpty()) continue;
            int chunks = file.optInt("chunks", 0);
            StringBuilder note = new StringBuilder();
            if (chunks > 1) note.append(chunks).append(" 片");
            JSONArray buckets = file.optJSONArray("buckets");
            StringBuilder spread = new StringBuilder();
            if (buckets != null) {
                for (int b = 0; b < buckets.length(); b++) {
                    JSONObject bucket = buckets.optJSONObject(b);
                    if (bucket == null) continue;
                    if (spread.length() > 0) spread.append("、");
                    spread.append(bucket.optString("name", "存储")).append(" ×").append(bucket.optInt("count", 0));
                }
            }
            if (spread.length() > 0) {
                if (note.length() > 0) note.append(" · ");
                note.append(spread);
            }
            String uploader = file.optString("uploader", "");
            if (!uploader.isEmpty() && !"null".equals(uploader)) {
                if (note.length() > 0) note.append(" · ");
                note.append("上传者 ").append(uploader);
            }
            result.add(new FileEntry(0, name, "", file.optLong("size", 0), file.optString("createdAt", ""),
                    false, id, note.toString()));
        }
        return result;
    }

    /** The stream WList itself relays for an entry; the only source for pooled files. */
    public MediaSource proxiedMedia(FileEntry entry) throws IOException {
        String path = entry.pooled()
                ? "/api/pool/" + Uri.encode(entry.poolFileId) + "?inline=1"
                : storagePath(entry.storageId, entry.key) + "?action=download&inline=1";
        Map<String, String> headers = new HashMap<>();
        String cookie = prefs.getSessionCookie();
        if (!cookie.isEmpty()) headers.put("Cookie", cookie);
        return new MediaSource(serverUrl(path), headers);
    }

    /**
     * Presigned storage link for direct playback, or null when the storage cannot mint one or the
     * link does not answer. Left to itself, the platform player retries a dead link for half a
     * minute before reporting an error, so one byte is fetched up front instead.
     */
    public MediaSource directMedia(FileEntry entry) {
        if (entry.pooled()) return null;
        String url = signedUrl(entry, "inline");
        if (url.isEmpty()) return null;
        HttpURLConnection probe = null;
        try {
            probe = (HttpURLConnection) new URL(url).openConnection();
            probe.setRequestMethod("GET");
            probe.setConnectTimeout(DIRECT_CONNECT_TIMEOUT_MS);
            probe.setReadTimeout(DIRECT_CONNECT_TIMEOUT_MS);
            probe.setUseCaches(false);
            probe.setRequestProperty("Range", "bytes=0-0");
            int code = probe.getResponseCode();
            if (code == 200 || code == 206) return new MediaSource(url, new HashMap<String, String>());
        } catch (Exception ignored) {
            // Unreachable, rejected or expired.
        } finally {
            if (probe != null) probe.disconnect();
        }
        directLinkFailures.add(entry.storageId);
        return null;
    }

    /** Opens the inline stream WList relays for an entry. */
    public HttpURLConnection openPreview(FileEntry entry, CancelSignal cancel) throws Exception {
        MediaSource source = proxiedMedia(entry);
        return openFileConnection(source.url, source.headers.get("Cookie"), API_TIMEOUT_MS, cancel, 0);
    }

    /**
     * Copies a file into {@code target}, reporting progress. Bucket files go over the presigned
     * direct link first, like the site does; pooled files only exist as WList's own stream.
     */
    public void downloadFile(FileEntry entry, File target, CancelSignal cancel, ProgressListener listener) throws Exception {
        Opened opened = openStream(entry, cancel);
        try (InputStream in = opened.connection.getInputStream(); OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            long copied = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                copied += read;
                if (listener != null) listener.onProgress(copied);
                if (cancel != null && cancel.isCancelled()) throw new InterruptedIOException("已取消");
            }
            if (entry.size > 0 && copied != entry.size) {
                throw new IOException("文件没有传完（收到 " + copied + " / " + entry.size + " 字节），请重试。");
            }
        } catch (IOException error) {
            boolean aborted = cancel != null && cancel.isCancelled();
            if (opened.direct && !aborted) directLinkFailures.add(entry.storageId);
            throw error;
        } finally {
            opened.connection.disconnect();
        }
    }

    private static final class Opened {
        final HttpURLConnection connection;
        final boolean direct;
        Opened(HttpURLConnection connection, boolean direct) {
            this.connection = connection;
            this.direct = direct;
        }
    }

    private Opened openStream(FileEntry entry, CancelSignal cancel) throws Exception {
        String cookie = prefs.getSessionCookie();
        if (!entry.pooled() && !directLinkFailures.contains(entry.storageId)) {
            String direct = signedUrl(entry, "attachment");
            if (!direct.isEmpty()) {
                try {
                    return new Opened(openFileConnection(direct, null, DIRECT_CONNECT_TIMEOUT_MS, cancel, 0), true);
                } catch (Exception ignored) {
                    // Unreachable, rejected or expired: from here on this storage is read through WList only.
                    if (cancel != null && cancel.isCancelled()) throw new InterruptedIOException("已取消");
                    directLinkFailures.add(entry.storageId);
                }
            }
        }
        String path = entry.pooled()
                ? "/api/pool/" + Uri.encode(entry.poolFileId) + "?download=1"
                : storagePath(entry.storageId, entry.key) + "?action=download";
        return new Opened(openFileConnection(serverUrl(path), cookie, API_TIMEOUT_MS, cancel, 0), false);
    }

    /** WList's presigned storage link for a bucket file; empty when the storage cannot mint one. */
    private String signedUrl(FileEntry entry, String disposition) {
        try {
            JSONObject json = requestJson("GET", storagePath(entry.storageId, entry.key)
                    + "?action=signed-url&disposition=" + disposition, null, true);
            String url = json.optString("url", "");
            if (!url.isEmpty() && transportAllowed(url)) return url;
        } catch (Exception ignored) {
            // No direct link for this kind of storage.
        }
        directLinkFailures.add(entry.storageId);
        return "";
    }

    /**
     * Opens a GET on a file route. Redirects are followed by hand so the session cookie only ever
     * travels to the WList origin it was issued for.
     */
    private HttpURLConnection openFileConnection(String url, String cookie, int connectTimeout,
                                                 CancelSignal cancel, int hops) throws Exception {
        if (cancel != null && cancel.isCancelled()) throw new InterruptedIOException("已取消");
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        if (cancel != null) cancel.connection = connection;
        try {
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(connectTimeout);
            connection.setReadTimeout(TRANSFER_TIMEOUT_MS);
            connection.setUseCaches(false);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept", "*/*");
            if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = connection.getHeaderField("Location");
                String next = location == null || location.isEmpty()
                        ? null : new URL(new URL(url), location).toString();
                boolean sameOrigin = next != null && sameOrigin(url, next);
                connection.disconnect();
                if (next == null || hops >= MAX_REDIRECTS || !(sameOrigin || transportAllowed(next))) {
                    throw new IOException("文件地址跳转到了无法确认的位置，已停止。");
                }
                return openFileConnection(next, sameOrigin ? cookie : null, connectTimeout, cancel, hops + 1);
            }
            if (code < 200 || code >= 300) {
                String body = responseText(connection, code);
                connection.disconnect();
                throw fileError(code, body);
            }
            return connection;
        } catch (Exception error) {
            connection.disconnect();
            throw error;
        }
    }

    private static ApiException fileError(int code, String body) {
        String detail = "";
        try { detail = new JSONObject(body).optString("error", ""); } catch (Exception ignored) { }
        if (detail.isEmpty() && body != null) detail = body.trim();
        if (detail.length() > 160) detail = detail.substring(0, 160) + "…";
        if (detail.isEmpty()) {
            detail = code == 404 ? "文件不存在，可能已经被删除或超过保留期。"
                    : code == 403 ? "没有权限，或者登录已经过期。"
                    : "WList 文件请求失败 (HTTP " + code + ")";
        }
        return new ApiException(code, detail);
    }

    /** File links travel over TLS; plain HTTP is tolerated only when the site itself runs on it (guest mode). */
    private boolean transportAllowed(String url) {
        if (url.startsWith("https://")) return true;
        return url.startsWith("http://") && prefs.getServer().startsWith("http://");
    }

    private static boolean sameOrigin(String a, String b) throws Exception {
        URL left = new URL(a), right = new URL(b);
        return left.getProtocol().equalsIgnoreCase(right.getProtocol())
                && left.getHost().equalsIgnoreCase(right.getHost())
                && effectivePort(left) == effectivePort(right);
    }

    private static int effectivePort(URL url) {
        return url.getPort() < 0 ? url.getDefaultPort() : url.getPort();
    }

    private static String displayName(String key) {
        String value = key == null ? "" : key;
        while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
        int slash = value.lastIndexOf('/');
        return slash >= 0 ? value.substring(slash + 1) : value;
    }

    private String encodePath(String value) {
        String[] segments = value.split("/", -1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) out.append('/');
            out.append(Uri.encode(segments[i], "-_.!~*'()"));
        }
        return out.toString();
    }

    private JSONObject requestJson(String method, String path, JSONObject body, boolean authenticated) throws Exception {
        String cookie = authenticated ? prefs.getSessionCookie() : null;
        HttpResult result = request(method, serverUrl(path), body, cookie);
        JSONObject json = result.json();
        if (result.code < 200 || result.code >= 300) {
            if (result.connection != null) result.connection.disconnect();
            throw new ApiException(result.code, errorMessage(json, "WList 请求失败 (HTTP " + result.code + ")"));
        }
        return json;
    }

    private HttpResult request(String method, String target, JSONObject body, String cookie) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(target).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(API_TIMEOUT_MS);
        connection.setReadTimeout(API_TIMEOUT_MS);
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("Accept", "application/json");
        if (cookie != null && !cookie.isEmpty()) connection.setRequestProperty("Cookie", cookie);
        if (body != null) {
            byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
        }
        int code = connection.getResponseCode();
        String text = responseText(connection, code);
        return new HttpResult(code, connection, text, "");
    }

    private String responseText(HttpURLConnection connection, int code) throws IOException {
        InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (input == null) return "";
        try (InputStream in = input; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return out.toString("UTF-8");
        }
    }

    private String errorMessage(JSONObject json, String fallback) {
        String message = json.optString("error", "");
        return message.isEmpty() ? fallback : message;
    }

    private String serverUrl(String path) throws IOException {
        return normalizeServer(prefs.getServer()) + (path.startsWith("/") ? path : "/" + path);
    }

    public static String normalizeServer(String value) throws IOException {
        if (value == null || value.trim().isEmpty()) throw new IOException("请先填写 WList 网站地址。");
        String server = value.trim().replaceAll("/+$", "");
        try {
            URL url = new URL(server);
            if (!(url.getProtocol().equals("https") || url.getProtocol().equals("http")) || url.getHost().isEmpty()) {
                throw new IOException("地址需使用 http:// 或 https:// 开头。");
            }
            if (url.getQuery() != null || url.getRef() != null) throw new IOException("地址中不能包含查询参数或锚点。");
        } catch (java.net.MalformedURLException error) {
            throw new IOException("WList 地址格式不正确。");
        }
        return server;
    }

    private String storagePath(int storageId, String key) {
        StringBuilder path = new StringBuilder("/api/files/").append(storageId).append('/');
        String[] segments = key.split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) path.append('/');
            path.append(Uri.encode(segments[i], "-_.!~*'()"));
        }
        return path.toString();
    }

    private static final class HttpResult {
        final int code;
        final HttpURLConnection connection;
        final String text;
        final String etag;
        HttpResult(int code, HttpURLConnection connection, String text, String etag) {
            this.code = code; this.connection = connection; this.text = text; this.etag = etag;
        }
        JSONObject json() {
            try { return text == null || text.trim().isEmpty() ? new JSONObject() : new JSONObject(text); }
            catch (Exception ignored) {
                JSONObject fallback = new JSONObject();
                try { fallback.put("error", text == null ? "" : text); } catch (Exception ignoredAgain) { }
                return fallback;
            }
        }
    }
}
