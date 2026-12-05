package com.sendsnippet.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class TransferService extends Service {
    static final String PAUSE = "com.sendsnippet.app.PAUSE_TRANSFER";
    static final String STOP = "com.sendsnippet.app.STOP_TRANSFER";
    static final String RECEIVE = "com.sendsnippet.app.RECEIVE_TRANSFER";
    static final String CREDENTIAL = "credential";
    private static final String CHANNEL = "uploads";
    private static final int NOTIFICATION = 20;

    static final class State {
        final String text;
        final boolean running, paused, receiving;
        final int percent;
        final String stage;

        State(String text, boolean running, boolean paused, boolean receiving, int percent, String stage) {
            this.text = text;
            this.running = running;
            this.paused = paused;
            this.receiving = receiving;
            this.percent = percent;
            this.stage = stage;
        }
    }

    static volatile State status = new State("", false, false, false, 0, "idle");
    static volatile JSONObject incoming;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile DirectTransfer active;
    private volatile Thread task;
    private volatile boolean cancelled, paused;
    private volatile long lastNotification;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Transfer progress", NotificationManager.IMPORTANCE_LOW));
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? "" : intent.getAction();
        if (STOP.equals(action) || PAUSE.equals(action)) {
            if (STOP.equals(action)) cancel();
            else if (status.running && !status.receiving && "streaming".equals(status.stage)) {
                paused = !paused;
                update(paused ? "Transfer paused" : "Resuming transfer…", status.percent, "streaming", true);
            }
            if (!status.running) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (status.running) return START_NOT_STICKY;
        boolean receiver = RECEIVE.equals(action);
        String credential = receiver ? intent.getStringExtra(CREDENTIAL) : null;
        cancelled = false;
        paused = false;
        if (receiver) incoming = null;
        status = new State(receiver ? "Connecting to sender…" : "Preparing transfer…",
                true, false, receiver, 0, "connecting");
        startForeground(NOTIFICATION, notification(status));
        worker.execute(() -> transfer(receiver, credential));
        return START_NOT_STICKY;
    }

    private void transfer(boolean receiver, String credential) {
        task = Thread.currentThread();
        DirectTransfer direct = new DirectTransfer(this, new DirectTransfer.Events() {
            @Override public void pairing(JSONObject room) {
                try { room.put("direct", true); }
                catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
                update("Waiting for receiver", 0, "waiting", true);
                TransferData.prefs(TransferService.this).edit().putString(TransferData.READY_PREF, room.toString()).apply();
            }

            @Override public void progress(long bytes, long total, String name) {
                int percent = total == 0 ? 100 : (int) (bytes * 100 / total);
                String label = bytes == 0 ? name : TransferData.size(bytes) + " of " + TransferData.size(total);
                if (!paused) update(label, percent, "streaming", false);
            }

            @Override public void receiving(JSONObject item) {
                incoming = item;
                if (!"streaming".equals(status.stage)) update("Receiving directly…", 0, "streaming", true);
            }

            @Override public boolean paused() { return paused; }
        });
        active = direct;
        String message;
        String stage = "complete";
        try {
            if (cancelled) throw new InterruptedException();
            if (receiver) {
                JSONObject result = direct.receive(new JSONObject(credential));
                incoming = result;
                TransferData.remember(this, result, null);
                message = "Transfer received";
            } else {
                JSONObject draft = new JSONObject(TransferData.prefs(this).getString("draft", "{}"));
                List<TransferData.FileItem> files = TransferData.files(draft.getJSONArray("localFiles"));
                String owner = TransferData.randomKey(32);
                draft.put("owner", owner);
                draft.put("id", TransferData.idFor(owner));
                JSONObject result = direct.send(draft, files);
                result.put("sent", true);
                TransferData.remember(this, result, owner);
                for (TransferData.FileItem file : files) {
                    try {
                        getContentResolver().releasePersistableUriPermission(file.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException ignored) {}
                }
                TransferData.prefs(this).edit().remove("draft")
                        .putString(TransferData.READY_PREF, result.toString()).apply();
                message = "Transfer sent";
            }
        } catch (Exception error) {
            if (!receiver) TransferData.prefs(this).edit().remove(TransferData.READY_PREF).apply();
            stage = "failed";
            if (cancelled) message = "Transfer stopped";
            else if (error instanceof SecurityException) message = "File access was lost. Select the file again.";
            else if (error instanceof java.io.IOException && error.getMessage() != null) message = error.getMessage();
            else message = "The direct transfer ended. Try a new code.";
            android.util.Log.w("SendSnippet", "Direct transfer ended: " + error.getClass().getSimpleName());
        } finally {
            active = null;
            task = null;
            Thread.interrupted();
        }
        status = new State(message, false, false, receiver, "complete".equals(stage) ? 100 : 0, stage);
        stopForeground(STOP_FOREGROUND_REMOVE);
        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(status));
        stopSelf();
    }

    private void cancel() {
        cancelled = true;
        DirectTransfer session = active;
        if (session != null) session.stop();
        Thread thread = task;
        if (thread != null) thread.interrupt();
    }

    private void update(String message, int percent, String stage, boolean force) {
        status = new State(message, true, paused, status.receiving, percent, stage);
        long now = android.os.SystemClock.elapsedRealtime();
        if (force || now - lastNotification >= 750) {
            lastNotification = now;
            getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(status));
        }
    }

    @Override public void onTimeout(int startId, int serviceType) {
        cancel();
        stopSelf(startId);
    }

    private Notification notification(State state) {
        Intent open = new Intent(this, MainActivity.class).setAction(state.receiving ? MainActivity.RECEIVE : MainActivity.SEND)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPending = PendingIntent.getActivity(this, 10, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder build = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_tile).setContentTitle("SendSnippet")
                .setContentText(state.text).setStyle(new Notification.BigTextStyle().bigText(state.text))
                .setContentIntent(openPending).setOngoing(state.running).setAutoCancel(!state.running).setOnlyAlertOnce(true);
        if (state.running) {
            PendingIntent stop = PendingIntent.getService(this, 11, new Intent(this, TransferService.class).setAction(STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            build.setProgress(100, state.percent, state.percent == 0)
                    .addAction(new Notification.Action.Builder(null, "Stop", stop).build());
        }
        return build.build();
    }

    @Override public void onDestroy() {
        if (status.running) cancel();
        worker.shutdown();
        super.onDestroy();
    }
}
