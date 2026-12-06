package fr.seb.pixeb;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Mode diagnostic : Pixeb se fait passer pour Android Auto sur le port 5277
 * pour enregistrer, en clair, ce qu'une autre appli (TaaDa) annonce comme écran de voiture.
 * Le résultat est écrit dans le journal de Pixeb et dans « adb logcat » (étiquette PIXEB_CAPTURE).
 */
final class CaptureServer implements Runnable {

    static volatile boolean running = false;
    private static ServerSocket server;

    private final Context ctx;
    private DataInputStream in;
    private OutputStream out;
    private SSLEngine ssl;
    private final ByteArrayOutputStream[] frag = new ByteArrayOutputStream[256];

    CaptureServer(Context c) { ctx = c.getApplicationContext(); }

    static void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) { }
    }

    private static void log(String s) {
        AaLink.log("[capture] " + s);
        Log.i("PIXEB_CAPTURE", s);
    }

    /** Journal complet dans logcat, découpé en morceaux. */
    private static void dump(String title, byte[] d) {
        StringBuilder b = new StringBuilder();
        for (byte x : d) b.append(String.format("%02x", x & 0xff));
        String h = b.toString();
        Log.i("PIXEB_CAPTURE", title + " (" + d.length + " octets)");
        for (int i = 0; i < h.length(); i += 1000)
            Log.i("PIXEB_CAPTURE", "HEX " + title + " " + (i / 1000) + " : " + h.substring(i, Math.min(h.length(), i + 1000)));
        AaLink.log("[capture] " + title + " : " + d.length + " octets (voir logcat PIXEB_CAPTURE)");
    }

    @Override
    public void run() {
        running = true;
        try {
            server = new ServerSocket(5277, 1, InetAddress.getByName("127.0.0.1"));
            log("En attente de TaaDa sur le port 5277… Lance TaaDa maintenant.");
            Socket s = server.accept();
            s.setSoTimeout(15000);
            in = new DataInputStream(s.getInputStream());
            out = s.getOutputStream();
            log("TaaDa connecté");

            Msg v = read(false);
            log("demande de version : type " + v.type + " " + hex(v.data));
            sendRaw(0, 3, msg(2, new byte[]{0, 1, 0, 7, 0, 0}));

            ssl = engine();
            handshake();
            log("TLS OK, certificat de TaaDa : " + peer());

            Msg a = read(false);
            log("après TLS : type " + a.type + " " + hex(a.data));

            // Demande de description de l'écran (comme le téléphone)
            sendEnc(0, 0x0B, msg(5, new byte[]{0x22, 0x05, 'P', 'i', 'x', 'e', 'l'}));

            long end = System.currentTimeMillis() + 12000;
            while (System.currentTimeMillis() < end && running) {
                Msg m;
                try { m = read(true); } catch (java.net.SocketTimeoutException t) { break; }
                String title = "canal " + m.ch + " type 0x" + Integer.toHexString(m.type);
                dump(title, m.data);
                if (m.ch == 0 && m.type == 6) {
                    log("DESCRIPTION DE L'ÉCRAN TaaDa CAPTURÉE");
                    // Ouvre chaque canal annoncé pour voir la suite (configuration, focus…)
                }
                if (m.ch == 0 && m.type == 11) sendEnc(0, 0x0B, msg(12, m.data)); // ping
            }
            s.close();
            log("Capture terminée.");
        } catch (Exception e) {
            log("Capture : " + e.getClass().getSimpleName() + " " + e.getMessage());
        } finally {
            running = false;
            try { if (server != null) server.close(); } catch (Exception ignored) { }
        }
    }

    // ------------------------------------------------------------------ trames

    private static final class Msg { int ch, flags, type; byte[] data; }

    private static byte[] msg(int type, byte[] d) {
        byte[] p = new byte[d.length + 2];
        p[0] = (byte) (type >> 8);
        p[1] = (byte) type;
        System.arraycopy(d, 0, p, 2, d.length);
        return p;
    }

    private void sendRaw(int ch, int fl, byte[] p) throws Exception {
        out.write(new byte[]{(byte) ch, (byte) fl, (byte) (p.length >> 8), (byte) p.length});
        out.write(p);
        out.flush();
    }

    private void sendEnc(int ch, int fl, byte[] p) throws Exception {
        ByteBuffer o = ByteBuffer.allocate(ssl.getSession().getPacketBufferSize() + p.length);
        ssl.wrap(ByteBuffer.wrap(p), o);
        o.flip();
        byte[] b = new byte[o.remaining()];
        o.get(b);
        sendRaw(ch, fl, b);
    }

    private Msg read(boolean decrypt) throws Exception {
        while (true) {
            int ch = in.readUnsignedByte(), fl = in.readUnsignedByte(), len = in.readUnsignedShort();
            boolean first = (fl & 1) != 0, last = (fl & 2) != 0;
            if (first && !last) in.readInt();
            byte[] p = new byte[len];
            in.readFully(p);
            if (decrypt && (fl & 8) != 0) p = decrypt(p);
            byte[] whole;
            if (first && last) whole = p;
            else {
                if (first || frag[ch] == null) frag[ch] = new ByteArrayOutputStream();
                frag[ch].write(p);
                if (!last) continue;
                whole = frag[ch].toByteArray();
                frag[ch] = null;
            }
            Msg m = new Msg();
            m.ch = ch;
            m.flags = fl;
            m.type = whole.length >= 2 ? ((whole[0] & 0xff) << 8) | (whole[1] & 0xff) : -1;
            m.data = new byte[Math.max(0, whole.length - 2)];
            if (whole.length > 2) System.arraycopy(whole, 2, m.data, 0, m.data.length);
            return m;
        }
    }

    private byte[] decrypt(byte[] p) throws Exception {
        ByteBuffer src = ByteBuffer.wrap(p);
        ByteBuffer dst = ByteBuffer.allocate(Math.max(ssl.getSession().getApplicationBufferSize(), p.length * 2));
        while (src.hasRemaining()) {
            SSLEngineResult r = ssl.unwrap(src, dst);
            if (r.getStatus() != SSLEngineResult.Status.OK) break;
            if (r.bytesConsumed() == 0) break;
        }
        dst.flip();
        byte[] b = new byte[dst.remaining()];
        dst.get(b);
        return b;
    }

    private SSLEngine engine() throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert;
        try (InputStream is = ctx.getAssets().open("hu_cert.der")) { cert = (X509Certificate) cf.generateCertificate(is); }
        PrivateKey key;
        try (InputStream is = ctx.getAssets().open("hu_key.der")) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = is.read(b)) > 0) bo.write(b, 0, n);
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(bo.toByteArray()));
        }
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("p", key, "p".toCharArray(), new Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "p".toCharArray());
        TrustManager[] all = {new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) { }
            public void checkServerTrusted(X509Certificate[] c, String a) { }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext sc = SSLContext.getInstance("TLSv1.2");
        sc.init(kmf.getKeyManagers(), all, null);
        SSLEngine e = sc.createSSLEngine();
        e.setUseClientMode(false);
        e.setWantClientAuth(true);
        return e;
    }

    private void handshake() throws Exception {
        ssl.beginHandshake();
        ByteBuffer pending = ByteBuffer.allocate(0);
        int app = ssl.getSession().getApplicationBufferSize();
        while (true) {
            SSLEngineResult.HandshakeStatus hs = ssl.getHandshakeStatus();
            if (hs == SSLEngineResult.HandshakeStatus.NEED_UNWRAP || hs.name().equals("NEED_UNWRAP_AGAIN")) {
                if (!pending.hasRemaining() && !hs.name().equals("NEED_UNWRAP_AGAIN")) {
                    Msg m = read(false);
                    pending = ByteBuffer.wrap(m.data);
                }
                SSLEngineResult r = ssl.unwrap(pending, ByteBuffer.allocate(app));
                if (r.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    Msg m = read(false);
                    ByteBuffer nb = ByteBuffer.allocate(pending.remaining() + m.data.length);
                    nb.put(pending).put(m.data).flip();
                    pending = nb;
                }
            } else if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                ByteArrayOutputStream fl = new ByteArrayOutputStream();
                while (ssl.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                    ByteBuffer o = ByteBuffer.allocate(ssl.getSession().getPacketBufferSize());
                    ssl.wrap(ByteBuffer.allocate(0), o);
                    o.flip();
                    byte[] b = new byte[o.remaining()];
                    o.get(b);
                    fl.write(b);
                    Runnable t;
                    while ((t = ssl.getDelegatedTask()) != null) t.run();
                }
                sendRaw(0, 3, msg(3, fl.toByteArray()));
            } else if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                Runnable t;
                while ((t = ssl.getDelegatedTask()) != null) t.run();
            } else {
                break;
            }
        }
    }

    private String peer() {
        try {
            return ((X509Certificate) ssl.getSession().getPeerCertificates()[0]).getSubjectX500Principal().getName();
        } catch (Exception e) {
            return "aucun";
        }
    }

    private static String hex(byte[] d) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(d.length, 32); i++) b.append(String.format("%02x ", d[i] & 0xff));
        return b.toString().trim();
    }
}
