package social.topc.ramu.bridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.Network;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.util.Collections;

/**
 * Phone bridge: lets the owner's computer read the phone's files over Tailscale. Listens only on the
 * phone's Tailscale address, never the LAN. Off by default, off after a reboot and after 4 hours.
 * The host app starts it with {@link #start} and shows {@link #status}.
 */
public class BridgeService extends Service {
    public static final int PORT = 8799;
    static final String STOP = "stop";
    private static final String TOKEN = "token";
    private static final long AUTO_OFF_MS = 4 * 60 * 60_000L;

    /** What the phone screen shows; the service writes it. */
    public static volatile String status = "Phone bridge: off";
    public static volatile boolean on;

    /** Starts the bridge; the host app needs all-files access and the notifications permission first. */
    public static void start(Context ctx, String token) {
        ctx.startForegroundService(new Intent(ctx, BridgeService.class).putExtra(TOKEN, token));
    }

    public static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, BridgeService.class).setAction(STOP));
    }

    private ServerSocket socket;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (on) return START_NOT_STICKY;
        // Android kills a foreground service that does not post its notification at once
        startForeground(1, notification("Starting…"), Build.VERSION.SDK_INT >= 34
                ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : 0);
        InetAddress ip = tailscaleAddress();
        String token = intent == null ? null : intent.getStringExtra(TOKEN);
        if (token == null || token.isEmpty()) {
            fail("no bridge token given");
        } else if (!Environment.isExternalStorageManager()) {
            fail("allow all-files access first");
        } else if (ip == null) {
            fail("Tailscale is off");
        } else {
            try {
                socket = new ServerSocket();
                socket.bind(new InetSocketAddress(ip, PORT)); // the Tailscale address only, never 0.0.0.0
                BridgeServer server = new BridgeServer(Environment.getExternalStorageDirectory(), "DCIM/Camera", token);
                new Thread(() -> server.serve(socket), "bridge").start();
                on = true;
                status = "Phone bridge: on at " + ip.getHostAddress() + ":" + PORT;
                getSystemService(NotificationManager.class).notify(1, notification("Serving files on " + ip.getHostAddress()));
                main.postDelayed(this::stopSelf, AUTO_OFF_MS);
            } catch (IOException e) {
                Log.w("Ramu", "bridge not started: " + e.getMessage());
                fail("could not listen: " + e.getMessage());
            }
        }
        return START_NOT_STICKY;
    }

    private void fail(String why) {
        status = "Phone bridge: off (" + why + ")";
        stopSelf();
    }

    private Notification notification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("bridge", "Phone bridge", NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 0, new Intent(this, BridgeService.class).setAction(STOP),
                PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, "bridge")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle("Phone bridge is on")
                .setContentText(text)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Turn off", stop).build())
                .build();
    }

    /** The phone's own Tailscale address (100.64.0.0/10). */
    private InetAddress tailscaleAddress() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            if (cm.getLinkProperties(n) == null) continue;
            for (LinkAddress a : cm.getLinkProperties(n).getLinkAddresses()) if (isTailscale(a.getAddress())) return a.getAddress();
        }
        try { // some builds hide the VPN network from apps
            for (NetworkInterface i : Collections.list(NetworkInterface.getNetworkInterfaces()))
                for (InetAddress a : Collections.list(i.getInetAddresses())) if (isTailscale(a)) return a;
        } catch (IOException ignored) {
        }
        return null;
    }

    private static boolean isTailscale(InetAddress a) {
        byte[] b = a.getAddress();
        return a instanceof Inet4Address && (b[0] & 0xFF) == 100 && (b[1] & 0xC0) == 64;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacksAndMessages(null);
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
        on = false;
        if (!status.contains("(")) status = "Phone bridge: off";
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent i) { return null; }
}
