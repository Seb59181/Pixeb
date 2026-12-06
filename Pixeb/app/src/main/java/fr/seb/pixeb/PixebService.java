package fr.seb.pixeb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Service de premier plan :
 *  - se connecte à Android Auto (serveur d'unité principale, port 5277) ;
 *  - sert la page Pixeb sur le port 8080 et diffuse la vidéo d'Android Auto
 *    au navigateur de la Tesla par WebSocket (/ws) ;
 *  - renvoie les touchers et les raccourcis de la Tesla vers Android Auto.
 */
public class PixebService extends Service implements AaLink.Listener {

    public static final int PORT = 8080;
    public static volatile boolean running = false;
    public static volatile String aaStatus = "";
    public static volatile boolean aaConnected = false;
    public static volatile int clients = 0;

    private ServerSocket server;
    private PowerManager.WakeLock wake;
    private AaLink aa;

    // Vidéo : SPS/PPS + images depuis la dernière image clé, pour les nouveaux écrans
    private final Object vlock = new Object();
    private byte[] config;
    private final List<byte[]> gop = new ArrayList<>();
    private int gopBytes = 0;
    private final CopyOnWriteArrayList<Client> wsClients = new CopyOnWriteArrayList<>();

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_STICKY;
        running = true;
        startForegroundNotif();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pixeb:aa");
        wake.acquire(12 * 60 * 60 * 1000L);

        AaLink.margin = getSharedPreferences("pixeb", MODE_PRIVATE).getInt("margin", 206);
        new Thread(this::serve, "pixeb-http").start();
        PixebVpn.start(this);
        new Thread(this::watchHotspot, "pixeb-hotspot").start();
        aa = new AaLink(this, this);
        new Thread(aa, "pixeb-aa").start();
        return START_STICKY;
    }

    private void startForegroundNotif() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("pixeb", "Pixeb", NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "pixeb")
                .setContentTitle("Pixeb actif")
                .setContentText("Android Auto pour la Tesla — port " + PORT)
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            boolean mic = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == android.content.pm.PackageManager.PERMISSION_GRANTED;
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    | (mic ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0);
            try {
                startForeground(1, n, type);
            } catch (Exception e) {
                // Démarré en arrière-plan : Android refuse le micro, on démarre sans.
                AaLink.log("micro indisponible (démarrage en arrière-plan)");
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            }
        } else if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(1, n);
        }
    }

    // ------------------------------------------------------- partage de connexion

    /** Vrai si le partage de connexion Wi-Fi du téléphone est allumé. */
    static boolean hotspotOn() {
        try {
            for (java.net.NetworkInterface ni : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp()) continue;
                String n = ni.getName().toLowerCase(Locale.ROOT);
                if (!(n.startsWith("ap") || n.startsWith("swlan") || n.contains("softap") || n.startsWith("wlan1"))) continue;
                for (InetAddress a : java.util.Collections.list(ni.getInetAddresses()))
                    if (a instanceof java.net.Inet4Address) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** Tant que le partage de connexion est éteint, une notification propose de l'allumer. */
    private void watchHotspot() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("pixeb_hotspot", "Partage de connexion",
                NotificationManager.IMPORTANCE_HIGH));
        boolean shown = false;
        while (running) {
            boolean on = hotspotOn();
            if (!on && !shown) {
                Intent tether = new Intent(Intent.ACTION_MAIN)
                        .setClassName("com.android.settings", "com.android.settings.TetherSettings")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (tether.resolveActivity(getPackageManager()) == null)
                    tether = new Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                PendingIntent pi = PendingIntent.getActivity(this, 2, tether, PendingIntent.FLAG_IMMUTABLE);
                Notification n = new Notification.Builder(this, "pixeb_hotspot")
                        .setContentTitle("Activer le partage de connexion")
                        .setContentText("Appuie ici pour allumer le hotspot et connecter la Tesla")
                        .setSmallIcon(android.R.drawable.stat_sys_warning)
                        .setContentIntent(pi)
                        .addAction(new Notification.Action.Builder(null, "Activer le hotspot", pi).build())
                        .setAutoCancel(true)
                        .build();
                nm.notify(2, n);
                shown = true;
            } else if (on && shown) {
                nm.cancel(2);
                shown = false;
            }
            try { Thread.sleep(3000); } catch (InterruptedException e) { break; }
        }
        nm.cancel(2);
    }

    // ------------------------------------------------------- Android Auto

    @Override
    public void onStatus(String status, boolean connected) {
        aaStatus = status;
        aaConnected = connected;
        if (!connected) synchronized (vlock) { config = null; gop.clear(); gopBytes = 0; }
        broadcastText(statusJson());
    }

    @Override
    public void onVideo(byte[] data, boolean isConfig) {
        boolean key = isConfig || hasKeyFrame(data);
        synchronized (vlock) {
            if (isConfig) {
                config = data;
            } else {
                if (key || gopBytes > 6_000_000) { gop.clear(); gopBytes = 0; }
                gop.add(data);
                gopBytes += data.length;
            }
        }
        for (Client c : wsClients) c.video(data);
    }

    /** Vrai si le flux H.264 (Annex B) contient une image IDR ou un SPS. */
    private static boolean hasKeyFrame(byte[] d) {
        for (int i = 0; i + 3 < d.length; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && (d[i + 2] == 1 || (d[i + 2] == 0 && d[i + 3] == 1))) {
                int p = d[i + 2] == 1 ? i + 3 : i + 4;
                if (p < d.length) {
                    int t = d[p] & 0x1f;
                    if (t == 5 || t == 7) return true;
                }
                i = p;
            }
        }
        return false;
    }

    private String statusJson() {
        int batt = -1;
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            batt = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        } catch (Exception ignored) { }
        return String.format(Locale.US, "{\"s\":%s,\"c\":%b,\"b\":%d,\"m\":%d}",
                quote(aaStatus), aaConnected, batt, AaLink.margin);
    }

    private static String quote(String s) {
        return "\"" + String.valueOf(s).replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void broadcastText(String t) {
        for (Client c : wsClients) c.text(t);
    }

    // ------------------------------------------------------- HTTP + WebSocket

    private void serve() {
        try {
            server = new ServerSocket(PORT, 50, InetAddress.getByName("0.0.0.0"));
            server.setReuseAddress(true);
            while (running) {
                Socket s = server.accept();
                new Thread(() -> handle(s), "pixeb-req").start();
            }
        } catch (Exception ignored) { }
    }

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(5000);
            InputStream in = sock.getInputStream();
            String first = readLine(in);
            Map<String, String> hdr = new HashMap<>();
            String l;
            while (!(l = readLine(in)).isEmpty()) {
                int c = l.indexOf(':');
                if (c > 0) hdr.put(l.substring(0, c).trim().toLowerCase(Locale.ROOT), l.substring(c + 1).trim());
            }
            String[] parts = first.trim().split(" ");
            String path = parts.length > 1 ? parts[1] : "/";
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);

            OutputStream out = sock.getOutputStream();
            if (path.equals("/ws") && hdr.containsKey("sec-websocket-key")) {
                sock.setSoTimeout(0);
                sock.setTcpNoDelay(true);
                String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(
                        (hdr.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                                .getBytes(StandardCharsets.UTF_8)));
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
                new Client(sock, in, out).run();
                return;
            }
            if (path.equals("/") || path.equals("/index.html")) {
                send(out, 200, "text/html; charset=utf-8", asset("index.html"));
            } else if (path.equals("/jmuxer.min.js")) {
                send(out, 200, "application/javascript", asset("jmuxer.min.js"));
            } else if (path.equals("/status")) {
                send(out, 200, "application/json", statusJson().getBytes(StandardCharsets.UTF_8));
            } else {
                send(out, 404, "text/plain", "Introuvable".getBytes(StandardCharsets.UTF_8));
            }
            sock.close();
        } catch (Exception e) {
            try { sock.close(); } catch (Exception ignored) { }
        }
    }

    private static String readLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') if (c != '\r') sb.append((char) c);
        return sb.toString();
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
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    /** Un écran (navigateur Tesla) connecté en WebSocket. */
    private final class Client {
        final Socket sock;
        final InputStream in;
        final OutputStream out;
        final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<>();
        volatile boolean open = true;
        volatile int queued = 0;

        Client(Socket s, InputStream in, OutputStream out) {
            sock = s;
            this.in = in;
            this.out = out;
        }

        void run() {
            wsClients.add(this);
            clients = wsClients.size();
            text(statusJson());
            synchronized (vlock) {
                if (config != null) video(config);
                for (byte[] f : gop) video(f);
            }
            Thread w = new Thread(this::writer, "pixeb-ws-w");
            w.start();
            try {
                reader();
            } catch (Exception ignored) {
            } finally {
                open = false;
                queue.offer(new byte[0]);
                wsClients.remove(this);
                clients = wsClients.size();
                try { sock.close(); } catch (Exception ignored) { }
            }
        }

        void video(byte[] d) { enqueue(frame(2, d)); }
        void text(String t) { enqueue(frame(1, t.getBytes(StandardCharsets.UTF_8))); }

        private void enqueue(byte[] f) {
            if (!open) return;
            // Écran trop lent : on vide et on repart de la dernière image clé
            if (queued > 8_000_000) {
                queue.clear();
                queued = 0;
                synchronized (vlock) {
                    if (config != null) push(frame(2, config));
                    for (byte[] g : gop) push(frame(2, g));
                }
                return;
            }
            push(f);
        }

        private void push(byte[] f) {
            queued += f.length;
            queue.offer(f);
        }

        private void writer() {
            try {
                while (open) {
                    byte[] f = queue.take();
                    if (f.length == 0) break;
                    queued -= f.length;
                    out.write(f);
                    if (queue.isEmpty()) out.flush();
                }
            } catch (Exception ignored) {
                open = false;
                try { sock.close(); } catch (Exception e) { }
            }
        }

        private void reader() throws Exception {
            while (open) {
                int b0 = in.read();
                int b1 = in.read();
                if (b0 < 0 || b1 < 0) return;
                int op = b0 & 0x0f;
                long len = b1 & 0x7f;
                if (len == 126) len = (in.read() << 8) | in.read();
                else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
                byte[] mask = new byte[4];
                if ((b1 & 0x80) != 0) readFully(mask);
                byte[] p = new byte[(int) len];
                readFully(p);
                if ((b1 & 0x80) != 0) for (int i = 0; i < p.length; i++) p[i] ^= mask[i & 3];
                if (op == 8) return;
                if (op == 9) { enqueue(frame(10, p)); continue; }
                if (op == 1) command(new String(p, StandardCharsets.UTF_8));
            }
        }

        private void readFully(byte[] b) throws Exception {
            int o = 0;
            while (o < b.length) {
                int n = in.read(b, o, b.length - o);
                if (n < 0) throw new java.io.EOFException();
                o += n;
            }
        }
    }

    /** Commandes de la page : "t,action,x,y" (toucher) ou "k,code" (touche). */
    private void command(String s) {
        AaLink link = aa;
        if (link == null) return;
        try {
            String[] p = s.split(",");
            if (p[0].equals("t") && p.length >= 4)
                link.touch(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
            else if (p[0].equals("k") && p.length >= 2)
                link.key(Integer.parseInt(p[1]));
            else if (p[0].equals("s"))
                broadcastText(statusJson());
            else if (p[0].equals("a") && p.length >= 3)
                screen(Double.parseDouble(p[1]), Double.parseDouble(p[2]));
        } catch (Exception ignored) { }
    }

    /** Adapte la largeur utile d'Android Auto aux proportions de l'écran de la Tesla. */
    private synchronized void screen(double w, double h) {
        if (w < 100 || h < 100) return;
        int m = (int) Math.round(1280 - 720 * w / h);
        m = Math.max(0, Math.min(560, m)) & ~1;
        if (Math.abs(m - AaLink.margin) < 8) return;
        AaLink.log("écran " + (int) w + "×" + (int) h + " : nouvelle marge " + m + " px, reconnexion");
        AaLink.margin = m;
        getSharedPreferences("pixeb", MODE_PRIVATE).edit().putInt("margin", m).apply();
        AaLink old = aa;
        aa = new AaLink(this, this);
        if (old != null) old.stop();
        final AaLink next = aa;
        new Thread(() -> {
            try { Thread.sleep(1500); } catch (InterruptedException ignored) { }
            next.run();
        }, "pixeb-aa").start();
        broadcastText(statusJson());
    }

    private static byte[] frame(int op, byte[] p) {
        int n = p.length;
        byte[] h;
        if (n < 126) h = new byte[]{(byte) (0x80 | op), (byte) n};
        else if (n < 65536) h = new byte[]{(byte) (0x80 | op), 126, (byte) (n >> 8), (byte) n};
        else {
            h = new byte[10];
            h[0] = (byte) (0x80 | op);
            h[1] = 127;
            for (int i = 0; i < 8; i++) h[9 - i] = (byte) ((long) n >> (8 * i));
        }
        byte[] f = new byte[h.length + n];
        System.arraycopy(h, 0, f, 0, h.length);
        System.arraycopy(p, 0, f, h.length, n);
        return f;
    }

    @Override
    public void onDestroy() {
        running = false;
        PixebVpn.stop(this);
        aaConnected = false;
        if (aa != null) aa.stop();
        for (Client c : wsClients) { c.open = false; try { c.sock.close(); } catch (Exception ignored) { } }
        try { if (server != null) server.close(); } catch (Exception ignored) { }
        if (wake != null && wake.isHeld()) wake.release();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent i) { return null; }
}
