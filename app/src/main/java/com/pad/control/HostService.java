package com.pad.control;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Runs on the Redmi Note 7. Launches the root Agent (Agent.java) as uid 0
 * via app_process, using THIS apk as the classpath. The Agent then serves
 * the control HTTP server and injects input as root (bypassing MIUI).
 */
public class HostService extends Service {

    static final String CH = "padhost";
    static final int NID = 1;
    private Process proc;
    private volatile boolean running = false;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NID, buildNotif("Starting host agent..."));
        if (!running) {
            running = true;
            new Thread(new Runnable() { public void run() { runAgent(); } }).start();
        }
        return START_STICKY;
    }

    private void runAgent() {
        try {
            String apk = getPackageCodePath();
            // Launch Agent as root. app_process needs a writable tmp dir for its cache.
            String cmd = "export CLASSPATH=" + apk + "; "
                    + "app_process /system/bin com.pad.control.Agent";
            proc = Runtime.getRuntime().exec(new String[]{"su", "-c", cmd});

            // read agent output; it prints its listening IP/port
            BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()));
            BufferedReader e = new BufferedReader(new InputStreamReader(proc.getErrorStream()));
            new Thread(new Runnable() { public void run() {
                try { String l; while ((l = e.readLine()) != null) { /* swallow stderr */ } } catch (Exception ex) {}
            }}).start();

            String line;
            while ((line = r.readLine()) != null) {
                if (line.contains("listening") || line.contains("http")) {
                    update(line);
                }
            }
        } catch (Exception ex) {
            update("Agent error: " + ex.getMessage());
        }
    }

    private void update(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.notify(NID, buildNotif(text));
    }

    private Notification buildNotif(String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CH) == null) {
                nm.createNotificationChannel(new NotificationChannel(CH, "PadControl Host", NotificationManager.IMPORTANCE_LOW));
            }
            return new Notification.Builder(this, CH)
                    .setContentTitle("PadControl Host")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setSmallIcon(android.R.drawable.ic_menu_share)
                    .setOngoing(true)
                    .build();
        } else {
            return new Notification.Builder(this)
                    .setContentTitle("PadControl Host")
                    .setContentText(text)
                    .setSmallIcon(android.R.drawable.ic_menu_share)
                    .setOngoing(true)
                    .build();
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        try { if (proc != null) proc.destroy(); } catch (Exception ex) {}
        // also kill any stray agent
        try { Runtime.getRuntime().exec(new String[]{"su", "-c", "pkill -f com.pad.control.Agent"}); } catch (Exception ex) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
