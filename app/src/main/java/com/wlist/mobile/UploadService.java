package com.wlist.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** User-initiated foreground service keeps queued uploads alive while WList is in the background. */
public final class UploadService extends Service {
    public static final String ACTION_RUN = "com.wlist.mobile.action.RUN_UPLOADS";
    private static final String CHANNEL_ID = "wlist_upload_progress";
    private static final int NOTIFICATION_ID = 8127;

    private final Object lock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private UploadStore store;
    private boolean running;
    private long lastNotificationAt;
    private String currentName = "";
    private int currentProgress;

    public static void start(android.content.Context context) {
        Intent intent = new Intent(context, UploadService.class).setAction(ACTION_RUN);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent);
        else context.startService(intent);
    }

    @Override public void onCreate() {
        super.onCreate();
        store = new UploadStore(this);
        store.requeueInterrupted();
        createNotificationChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        startAsForeground("正在准备上传队列");
        kick(startId);
        return START_STICKY;
    }

    private void kick(int startId) {
        synchronized (lock) {
            if (running) return;
            running = true;
            executor.execute(() -> processQueue(startId));
        }
    }

    private void processQueue(int startId) {
        for (;;) {
            UploadStore.Task task = store.nextQueued();
            if (task == null) break;
            store.markUploading(task.id);
            currentName = task.name;
            currentProgress = task.size <= 0 ? 0 : (int) Math.min(99, task.uploaded * 100 / task.size);
            updateNotification("正在上传 " + task.name, currentProgress);
            try {
                WlistApi api = new WlistApi(this);
                final long[] lastStoreAt = {0};
                api.uploadTask(task, store, bytes -> {
                    currentName = task.name;
                    currentProgress = task.size <= 0 ? 0 : (int) Math.min(99, bytes * 100 / task.size);
                    long now = System.currentTimeMillis();
                    if (now - lastStoreAt[0] > 1000 || bytes >= task.size) {
                        lastStoreAt[0] = now;
                        store.updateProgress(task.id, bytes);
                    }
                    if (now - lastNotificationAt > 600) {
                        lastNotificationAt = now;
                        updateNotification("正在上传 " + task.name, currentProgress);
                    }
                });
                store.markDone(task.id);
                new File(task.path).delete();
                updateNotification("已完成 " + task.name, 100);
            } catch (Exception error) {
                String message = error.getMessage() == null ? "上传失败，请检查网络后重试。" : error.getMessage();
                if (message.length() > 240) message = message.substring(0, 240);
                store.markError(task.id, message);
                updateNotification("上传失败：" + task.name, currentProgress);
            }
        }

        synchronized (lock) {
            running = false;
            if (store.nextQueued() != null) {
                running = true;
                executor.execute(() -> processQueue(startId));
                return;
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf(startId);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "WList 上传", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("显示 WList 文件上传进度");
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }

    private void startAsForeground(String message) {
        Notification notification = buildNotification(message, 0);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void updateNotification(String message, int progress) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        try { NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(message, progress)); }
        catch (SecurityException ignored) { /* Notification permission can be revoked during upload. */ }
    }

    private Notification buildNotification(String message, int progress) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pending = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("WList 移动上传")
                .setContentText(message)
                .setContentIntent(pending)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_LOW);
        if (progress > 0 && progress < 100) builder.setProgress(100, progress, false);
        else if (progress == 0) builder.setProgress(0, 0, true);
        else builder.setProgress(0, 0, false);
        return builder.build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        executor.shutdownNow();
        if (store != null) store.close();
        super.onDestroy();
    }
}
