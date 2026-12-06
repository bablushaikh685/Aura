package com.antigravity.ide;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Foreground Service keeping AURA Agent alive when screen is off or in background,
 * and cleanly stopping all background work when the user fully closes (swipes away) the app.
 */
public class AgentForegroundService extends Service implements AgentHarness.EventSink {
    public static final String CHANNEL_ID = "antigravity_bg_247";
    public static final int NOTIF_ID = 1042;

    public static final String ACTION_START = "com.antigravity.ide.ACTION_START_247";
    public static final String ACTION_STOP_SERVICE = "com.antigravity.ide.ACTION_STOP_247";
    public static final String ACTION_DIRECT_REPLY = "com.antigravity.ide.ACTION_DIRECT_REPLY";
    public static final String ACTION_STOP_AGENT = "com.antigravity.ide.ACTION_STOP_AGENT";
    public static final String KEY_TEXT_REPLY = "key_antigravity_reply";

    private AgentRuntime runtime;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private String currentStatus = "Ready · Tap 'Send Message' to prompt from notification";

    public static void startService(Context context) {
        Intent i = new Intent(context.getApplicationContext(), AgentForegroundService.class);
        i.setAction(ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.getApplicationContext().startForegroundService(i);
        } else {
            context.getApplicationContext().startService(i);
        }
    }

    public static void stopService(Context context) {
        Intent i = new Intent(context.getApplicationContext(), AgentForegroundService.class);
        i.setAction(ACTION_STOP_SERVICE);
        try {
            context.getApplicationContext().startService(i);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        runtime = AgentRuntime.getInstance(this);
        runtime.addListener(this);
        createChannel();
        acquireLocks();
        startForeground(NOTIF_ID, buildNotification("AURA Agent", currentStatus));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_STOP_SERVICE.equals(action)) {
                if (runtime != null) runtime.agentHarness.stop();
                stopForeground(true);
                stopSelf();
                return START_NOT_STICKY;
            } else if (ACTION_STOP_AGENT.equals(action)) {
                runtime.agentHarness.stop();
                updateNotification("AURA Agent", "Stopped · Ready for next message");
            } else if (ACTION_DIRECT_REPLY.equals(action)) {
                Bundle remoteInput = RemoteInput.getResultsFromIntent(intent);
                if (remoteInput != null) {
                    CharSequence msg = remoteInput.getCharSequence(KEY_TEXT_REPLY);
                    if (msg != null && msg.toString().trim().length() > 0) {
                        String prompt = msg.toString().trim();
                        try {
                            runtime.emit("external_user_prompt", new JSONObject().put("text", prompt));
                        } catch (JSONException ignored) {
                        }
                        updateNotification("Working in background…", "You: " + prompt);
                        runtime.agentHarness.submitUserPrompt(prompt, "", null);
                    }
                }
            }
        }
        return START_NOT_STICKY;
    }

    /**
     * When the user fully closes / swipes away the app from Recents, stop all background work cleanly.
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (runtime != null) {
            runtime.flushInProgressReply();
            runtime.agentHarness.stop();
        }
        releaseLocks();
        stopForeground(true);
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void emit(String type, JSONObject data) {
        if ("assistant_turn_start".equals(type)) {
            updateNotification("AURA · Working", "Thinking & executing…");
        } else if ("tool_call_start".equals(type) && data != null) {
            updateNotification("AURA · Working", "Running " + data.optString("name", "tool") + "…");
        } else if ("swarm_stage".equals(type) && data != null) {
            updateNotification("Swarm 4× · " + data.optString("stage", ""), data.optString("detail", "Working…"));
        } else if ("agent_error".equals(type) && data != null) {
            updateNotification("AURA · Error", data.optString("message", "Error occurred"));
        } else if ("agent_done".equals(type)) {
            String reply = runtime.getLastAssistantReply();
            if (reply.isEmpty()) reply = "Task completed · Ready";
            else if (reply.length() > 280) reply = reply.substring(0, 280) + "…";
            updateNotification("AURA · Reply Ready", reply);
        }
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AURA::BgWakeLock");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception ignored) {
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "AURA::BgWifiLock");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "AURA Background Agent", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private void updateNotification(String title, String body) {
        currentStatus = body;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, body));
    }

    private Notification buildNotification(String title, String body) {
        int immFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        int mutFlags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent openPi = PendingIntent.getActivity(this, 1, openIntent, immFlags);

        RemoteInput remoteInput = new RemoteInput.Builder(KEY_TEXT_REPLY).setLabel("Message AURA…").build();
        Intent replyIntent = new Intent(this, AgentForegroundService.class);
        replyIntent.setAction(ACTION_DIRECT_REPLY);
        PendingIntent replyPi = PendingIntent.getService(this, 2, replyIntent, mutFlags);
        Notification.Action replyAction = new Notification.Action.Builder(
                android.R.drawable.ic_menu_send, "Send Message", replyPi).addRemoteInput(remoteInput).build();

        Intent stopIntent = new Intent(this, AgentForegroundService.class);
        stopIntent.setAction(ACTION_STOP_AGENT);
        PendingIntent stopPi = PendingIntent.getService(this, 3, stopIntent, immFlags);
        Notification.Action stopAction = new Notification.Action.Builder(
                android.R.drawable.ic_media_pause, "Stop", stopPi).build();

        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID) : new Notification.Builder(this);

        return b.setContentTitle(title)
                .setContentText(body)
                .setStyle(new Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(replyAction)
                .addAction(stopAction)
                .build();
    }

    @Override
    public void onDestroy() {
        if (runtime != null) runtime.removeListener(this);
        releaseLocks();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
