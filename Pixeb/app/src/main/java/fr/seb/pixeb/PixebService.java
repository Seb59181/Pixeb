package fr.seb.pixeb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Service de premier plan :
 *  - lit le GPS du téléphone chaque seconde ;
 *  - sert la page Pixeb et la position (/gps) sur le port 8080,
 *    pour le navigateur de la Tesla connectée au partage de connexion.
 */
public class PixebService extends Service implements LocationListener {

    public static final int PORT = 8080;
    public static volatile boolean running = false;
    public static volatile Location last = null;

    private ServerSocket server;
    private Thread serverThread;
    private PowerManager.WakeLock wake;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_STICKY;
        running = true;
        startForegroundNotif();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pixeb:gps");
        wake.acquire(12 * 60 * 60 * 1000L);

        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0, this, Looper.getMainLooper());
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000, 0, this, Looper.getMainLooper());
        } catch (SecurityException ignored) { }

        serverThread = new Thread(this::serve, "pixeb-http");
        serverThread.start();
        return START_STICKY;
    }

    private void startForegroundNotif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("pixeb", "Pixeb", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "pixeb")
                .setContentTitle("Pixeb actif")
                .setContentText("Page Tesla servie sur le port " + PORT)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        else
            startForeground(1, n);
    }

    // ---------- Mini serveur HTTP ----------
    private void serve() {
        try {
            server = new ServerSocket(PORT, 50, InetAddress.getByName("0.0.0.0"));
            server.setReuseAddress(true);
            while (running) {
                Socket s = server.accept();
                new Thread(() -> handle(s)).start();
            }
        } catch (Exception ignored) { }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(5000);
            InputStream in = sock.getInputStream();
            StringBuilder line = new StringBuilder();
            int c;
            while ((c = in.read()) != -1 && c != '\n') line.append((char) c); int nl = 0; while (nl < 2 && (c = in.read()) != -1) { if (c == 10) nl++; else if (c != 13) nl = 0; }
            String[] parts = line.toString().trim().split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            OutputStream out = sock.getOutputStream();
            if (path.equals("/gps")) {
                send(out, 200, "application/json", gpsJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/") || path.equals("/index.html")) {
                send(out, 200, "text/html; charset=utf-8", asset("index.html"));
            } else {
                send(out, 404, "text/plain", "Introuvable".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) { }
    }

    private String gpsJson() {
        Location l = last;
        if (l == null) return "{\"lat\":null}";
        return String.format(Locale.US,
                "{\"lat\":%.7f,\"lon\":%.7f,\"speed\":%s,\"bearing\":%s,\"acc\":%.1f,\"t\":%d}",
                l.getLatitude(), l.getLongitude(),
                l.hasSpeed() ? String.format(Locale.US, "%.2f", l.getSpeed()) : "null",
                l.hasBearing() ? String.format(Locale.US, "%.1f", l.getBearing()) : "null",
                l.getAccuracy(), l.getTime());
    }

    private byte[] asset(String name) throws Exception {
        try (InputStream is = getAssets().open(name)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = is.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }

    private void send(OutputStream out, int code, String type, byte[] body) throws Exception {
        String head = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Not Found") + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    // ---------- GPS ----------
    @Override
    public void onLocationChanged(Location loc) {
        Location prev = last;
        // Garde le GPS s'il est récent et plus précis que la position réseau
        if (prev != null && LocationManager.NETWORK_PROVIDER.equals(loc.getProvider())
                && LocationManager.GPS_PROVIDER.equals(prev.getProvider())
                && loc.getTime() - prev.getTime() < 10000) return;
        last = loc;
    }

    @SuppressWarnings("deprecation")
    @Override public void onStatusChanged(String p, int s, android.os.Bundle e) { }
    @Override public void onProviderEnabled(String p) { }
    @Override public void onProviderDisabled(String p) { }

    @Override
    public void onDestroy() {
        running = false;
        try { ((LocationManager) getSystemService(LOCATION_SERVICE)).removeUpdates(this); } catch (Exception ignored) { }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
