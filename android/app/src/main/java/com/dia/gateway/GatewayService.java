package com.dia.gateway;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** 前台服务：跑本地网关，防止被系统杀掉。 */
public class GatewayService extends Service {

    public static final String ACTION_START = "com.dia.gateway.START";
    public static final String ACTION_STOP = "com.dia.gateway.STOP";
    private static final String CH_ID = "dia-gateway";
    private static final int NOTIF_ID = 190;

    private static Gateway gateway;
    private static Store store;
    private static String lastError = "";

    public static boolean isRunning() { return gateway != null; }
    public static Gateway gateway() { return gateway; }
    public static Store store() { return store; }
    public static String lastError() { return lastError; }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIF_ID, notification("正在启动…"));

        if (gateway == null) {
            new Thread(() -> {
                try {
                    Brake.init(this);
                    store = new Store(this);
                    String proxy = Prefs.proxy(this);
                    String apiKey = Prefs.apiKey(this);
                    int port = Prefs.port(this);
                    DiaClient client = new DiaClient(store, proxy);
                    Gateway g = new Gateway(client, store, port, apiKey);
                    g.start();
                    gateway = g;
                    lastError = "";
                    update("监听 " + port + (proxy.isEmpty() ? " · 直连" : " · 代理 " + proxy));
                } catch (Exception e) {
                    lastError = String.valueOf(e);
                    Lg.w("启动失败: " + e);
                    update("启动失败: " + e);
                }
            }, "dia-gateway-boot").start();
        } else {
            update("监听 " + gateway.port());
        }
        return START_STICKY;
    }

    private void shutdown() {
        if (gateway != null) {
            gateway.stop();
            gateway = null;
            Lg.i("网关已停止");
        }
        stopForeground(true);
    }

    @Override
    public void onDestroy() {
        shutdown();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------------- 通知 ----------------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CH_ID, "Dia 网关", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("本地 OpenAI / Anthropic 兼容网关");
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CH_ID)
                : new Notification.Builder(this);
        b.setContentTitle("Dia 网关")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(pi)
                .setOngoing(true);
        return b.build();
    }

    private void update(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, notification(text));
    }
}
