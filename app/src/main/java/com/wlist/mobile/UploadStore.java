package com.wlist.mobile;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Durable local queue. Imported files stay in app-private storage until upload succeeds or is removed. */
public final class UploadStore extends SQLiteOpenHelper {
    private static final String DB_NAME = "wlist_uploads.db";
    private static final int DB_VERSION = 1;

    public static final class Task {
        public String id, name, path, mime, status, error, fileId, planJson;
        public long size, uploaded, createdAt;
        public int folderId, storageId, nextChunk;
        public String folderPath, folderMode;
    }

    public UploadStore(Context context) { super(context.getApplicationContext(), DB_NAME, null, DB_VERSION); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE tasks (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, path TEXT NOT NULL, mime TEXT NOT NULL, " +
                "size INTEGER NOT NULL, uploaded INTEGER NOT NULL DEFAULT 0, folder_id INTEGER NOT NULL DEFAULT -1, " +
                "storage_id INTEGER NOT NULL DEFAULT -1, folder_path TEXT NOT NULL DEFAULT '', folder_mode TEXT NOT NULL DEFAULT 'pool', " +
                "status TEXT NOT NULL, error TEXT, file_id TEXT, plan_json TEXT, next_chunk INTEGER NOT NULL DEFAULT 0, " +
                "created_at INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX tasks_status_created ON tasks(status, created_at)");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) { }

    public synchronized Task addStaged(File file, String name, String mime) {
        Task task = new Task();
        task.id = UUID.randomUUID().toString();
        task.name = safeName(name);
        task.path = file.getAbsolutePath();
        task.mime = mime == null || mime.isEmpty() ? "application/octet-stream" : mime;
        task.size = file.length();
        task.uploaded = 0;
        task.folderId = -1;
        task.storageId = -1;
        task.folderPath = "";
        task.folderMode = "pool";
        task.status = "staged";
        task.createdAt = System.currentTimeMillis();
        ContentValues values = values(task);
        getWritableDatabase().insertOrThrow("tasks", null, values);
        return task;
    }

    public synchronized List<Task> all() {
        ArrayList<Task> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("tasks", null, null, null, null, null, "created_at DESC")) {
            while (cursor.moveToNext()) result.add(read(cursor));
        }
        return result;
    }

    public synchronized List<Task> staged() {
        ArrayList<Task> result = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query("tasks", null, "status='staged'", null, null, null, "created_at ASC")) {
            while (cursor.moveToNext()) result.add(read(cursor));
        }
        return result;
    }

    public synchronized Task nextQueued() {
        try (Cursor cursor = getReadableDatabase().query("tasks", null, "status='queued'", null, null, null, "created_at ASC", "1")) {
            return cursor.moveToFirst() ? read(cursor) : null;
        }
    }

    public synchronized void queueStaged(int folderId, int storageId, String folderPath, String folderMode) {
        ContentValues values = new ContentValues();
        values.put("status", "queued");
        values.put("folder_id", folderId);
        values.put("storage_id", storageId);
        values.put("folder_path", folderPath);
        values.put("folder_mode", folderMode);
        values.putNull("error");
        getWritableDatabase().update("tasks", values, "status='staged'", null);
    }

    public synchronized void retry(String id) {
        ContentValues values = new ContentValues();
        values.put("status", "queued");
        values.putNull("error");
        getWritableDatabase().update("tasks", values, "id=? AND status='error'", new String[]{id});
    }

    public synchronized void markUploading(String id) { update(id, "uploading", null, null); }
    public synchronized void markDone(String id) { update(id, "done", null, null); }
    public synchronized void markError(String id, String error) { update(id, "error", error, null); }

    public synchronized void updateProgress(String id, long uploaded) {
        ContentValues values = new ContentValues();
        values.put("uploaded", uploaded);
        getWritableDatabase().update("tasks", values, "id=?", new String[]{id});
    }

    public synchronized void savePlan(String id, String fileId, String planJson) {
        ContentValues values = new ContentValues();
        values.put("file_id", fileId);
        values.put("plan_json", planJson);
        values.put("next_chunk", 0);
        values.put("uploaded", 0);
        getWritableDatabase().update("tasks", values, "id=?", new String[]{id});
    }

    public synchronized void advanceChunk(String id, int nextChunk, long uploaded) {
        ContentValues values = new ContentValues();
        values.put("next_chunk", nextChunk);
        values.put("uploaded", uploaded);
        getWritableDatabase().update("tasks", values, "id=?", new String[]{id});
    }

    public synchronized void resetPlan(String id) {
        ContentValues values = new ContentValues();
        values.putNull("file_id");
        values.putNull("plan_json");
        values.put("next_chunk", 0);
        values.put("uploaded", 0);
        getWritableDatabase().update("tasks", values, "id=?", new String[]{id});
    }

    public synchronized void requeueInterrupted() {
        ContentValues values = new ContentValues();
        values.put("status", "queued");
        getWritableDatabase().update("tasks", values, "status='uploading'", null);
    }

    public synchronized void remove(String id) {
        getWritableDatabase().delete("tasks", "id=? AND status!='uploading'", new String[]{id});
    }

    public synchronized void removeDone() {
        getWritableDatabase().delete("tasks", "status='done'", null);
    }

    private void update(String id, String status, String error, String ignored) {
        ContentValues values = new ContentValues();
        values.put("status", status);
        if (error == null) values.putNull("error"); else values.put("error", error);
        getWritableDatabase().update("tasks", values, "id=?", new String[]{id});
    }

    private ContentValues values(Task t) {
        ContentValues v = new ContentValues();
        v.put("id", t.id); v.put("name", t.name); v.put("path", t.path); v.put("mime", t.mime);
        v.put("size", t.size); v.put("uploaded", t.uploaded); v.put("folder_id", t.folderId);
        v.put("storage_id", t.storageId); v.put("folder_path", t.folderPath); v.put("folder_mode", t.folderMode);
        v.put("status", t.status); v.put("created_at", t.createdAt);
        return v;
    }

    private Task read(Cursor c) {
        Task t = new Task();
        t.id = c.getString(c.getColumnIndexOrThrow("id"));
        t.name = c.getString(c.getColumnIndexOrThrow("name"));
        t.path = c.getString(c.getColumnIndexOrThrow("path"));
        t.mime = c.getString(c.getColumnIndexOrThrow("mime"));
        t.size = c.getLong(c.getColumnIndexOrThrow("size"));
        t.uploaded = c.getLong(c.getColumnIndexOrThrow("uploaded"));
        t.folderId = c.getInt(c.getColumnIndexOrThrow("folder_id"));
        t.storageId = c.getInt(c.getColumnIndexOrThrow("storage_id"));
        t.folderPath = c.getString(c.getColumnIndexOrThrow("folder_path"));
        t.folderMode = c.getString(c.getColumnIndexOrThrow("folder_mode"));
        t.status = c.getString(c.getColumnIndexOrThrow("status"));
        t.error = c.getString(c.getColumnIndexOrThrow("error"));
        t.fileId = c.getString(c.getColumnIndexOrThrow("file_id"));
        t.planJson = c.getString(c.getColumnIndexOrThrow("plan_json"));
        t.nextChunk = c.getInt(c.getColumnIndexOrThrow("next_chunk"));
        t.createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"));
        return t;
    }

    private String safeName(String name) {
        if (name == null || name.trim().isEmpty()) return "upload.bin";
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        return cleaned.isEmpty() ? "upload.bin" : cleaned;
    }
}
