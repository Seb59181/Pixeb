package fr.seb.pixeb;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Calendar;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Pixeb se présente comme un écran de voiture (« head unit ») auprès
 * d'Android Auto, via le « serveur d'unité principale » du mode développeur
 * (port 5277 du téléphone), comme TaaDa.
 * Il reçoit la vidéo H.264 d'Android Auto et renvoie les touchers / touches.
 */
final class AaLink implements Runnable {

    interface Listener {
        void onVideo(byte[] annexB, boolean config);
        void onStatus(String status, boolean connected);
    }

    static final int W = 1280, H = 720;
    /** Numérotation classique des canaux (comme TaaDa) : tactile 1, capteurs 2, vidéo 3. */
    private static final int CH_CTRL = 0, CH_INPUT = 1, CH_SENSOR = 2, CH_VIDEO = 3;
    /** Audio : seuls les sons système passent par Pixeb (le reste reste en Bluetooth). */
    private static final int CH_MIC = 4, CH_SYSAUDIO = 6, CH_PLAYBACK = 9;
    private static final int CH_MEDIA = 104, CH_SPEECH = 105; // non déclarés (son en Bluetooth)
    private final java.util.Map<Integer, Integer> audioSessions = new java.util.HashMap<>();
    private final java.util.Map<Integer, android.media.AudioTrack> tracks = new java.util.HashMap<>();
    /** Touches déclarées : accueil, retour, appel, raccrocher, assistant, médias, flèches. */
    private static final int[] KEYS = {3, 4, 5, 6, 84, 85, 87, 88, 126, 127, 19, 20, 21, 22, 23};

    private final Context ctx;
    private final Listener listener;
    private volatile boolean alive = true;
    private volatile boolean ready = false;
    private Socket sock;
    private DataInputStream in;
    private OutputStream out;
    private SSLEngine ssl;
    private final Object wlock = new Object();
    private int videoSession = 0, audioSession = 0;
    private final ByteArrayOutputStream[] frag = new ByteArrayOutputStream[256];

    /** Journal des dernières étapes, affiché dans l'appli pour le diagnostic. */
    static final java.util.LinkedList<String> LOG = new java.util.LinkedList<>();
    private String stage = "";

    static void log(String s) {
        String t = new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.FRANCE).format(new java.util.Date());
        synchronized (LOG) {
            LOG.addLast(t + "  " + s);
            while (LOG.size() > 40) LOG.removeFirst();
        }
    }

    static String logText() {
        synchronized (LOG) {
            StringBuilder b = new StringBuilder();
            for (int i = LOG.size() - 1; i >= 0; i--) b.append(LOG.get(i)).append('\n');
            return b.toString();
        }
    }

    private void step(String s) { stage = s; log(s); }

    private static String hex(byte[] d, int max) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(d.length, max); i++) b.append(String.format("%02x ", d[i] & 0xff));
        return b.toString().trim();
    }

    AaLink(Context ctx, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.listener = l;
    }

    void stop() {
        alive = false;
        stopMic();
        close();
    }

    boolean isReady() { return ready; }

    @Override
    public void run() {
        while (alive) {
            try {
                session();
            } catch (Exception e) {
                log("ERREUR à l'étape « " + stage + " » : " + e.getClass().getSimpleName() + " " + e.getMessage());
                if (alive) listener.onStatus(explain(e) + "\n(étape : " + stage + ")", false);
            }
            ready = false;
            close();
            for (int i = 0; i < 30 && alive; i++) sleep(100);
        }
    }

    private String explain(Exception e) {
        String m = String.valueOf(e.getMessage());
        if (e instanceof java.net.ConnectException || m.contains("ECONNREFUSED"))
            return "Android Auto ne répond pas. Active « Démarrer le serveur de l'unité principale » dans Android Auto (mode développeur).";
        if (e instanceof java.io.EOFException || m.contains("reset") || m.contains("closed"))
            return "Android Auto s'est déconnecté. Nouvelle tentative…";
        return "Android Auto : " + e.getClass().getSimpleName() + " " + m;
    }

    // ------------------------------------------------------------------ session

    private void session() throws Exception {
        listener.onStatus("Connexion à Android Auto…", false);
        step("connexion au port 5277");
        sock = new Socket();
        sock.connect(new InetSocketAddress("127.0.0.1", 5277), 3000);
        sock.setTcpNoDelay(true);
        sock.setSoTimeout(8000); // pas de blocage pendant la mise en route
        in = new DataInputStream(sock.getInputStream());
        out = sock.getOutputStream();

        // 1. Version
        step("demande de version");
        send(CH_CTRL, true, 1, new byte[]{0, 1, 0, 6}, false);
        Msg v = read();
        log("réponse version : type " + v.type + " [" + hex(v.data, 16) + "]");
        if (v.type != 2) throw new IllegalStateException("version inattendue " + v.type);

        // 2. Chiffrement (Pixeb = client TLS avec le certificat d'écran de voiture)
        step("chargement du certificat");
        ssl = newEngine();
        step("chiffrement TLS");
        handshake();
        log("TLS OK : " + ssl.getSession().getProtocol() + " " + ssl.getSession().getCipherSuite());

        // 3. Authentification terminée
        step("authentification");
        send(CH_CTRL, true, 4, new byte[]{8, 0}, false);
        step("attente d'Android Auto");
        sock.setSoTimeout(0);

        // Maintien de connexion : ping toutes les secondes (exigé sur une connexion réseau)
        final Socket mine = sock;
        Thread ping = new Thread(() -> {
            while (alive && sock == mine && !mine.isClosed()) {
                try {
                    send(CH_CTRL, true, 11, new Pb().varint(1, System.nanoTime() / 1000).bytes(), true);
                } catch (Exception e) {
                    break;
                }
                sleep(1000);
            }
        }, "pixeb-aa-ping");
        ping.setDaemon(true);
        ping.start();
        listener.onStatus("Accepte Android Auto sur le téléphone (bouton « Continuer »)…", false);

        // 4. Boucle de messages
        while (alive) handle(read());
    }

    private void handle(Msg m) throws Exception {
        byte[] d = m.data;
        if (!((m.ch == CH_VIDEO || m.ch == CH_SPEECH || m.ch == CH_SYSAUDIO || m.ch == CH_MEDIA) && m.type < 2) && !(m.ch == CH_CTRL && m.type == 12))
            step("reçu canal " + m.ch + " message 0x" + Integer.toHexString(m.type) + " [" + hex(d, 12) + "]");
        boolean control = m.ch == CH_CTRL || (m.flags & 4) != 0;
        if (control) {
            switch (m.type) {
                case 5:  // demande de description de l'écran
                    send(CH_CTRL, true, 6, discovery(), true);
                    break;
                case 7:  // ouverture d'un canal
                    send(m.ch, true, 8, new byte[]{8, 0}, true);
                    break;
                case 11: // ping
                    send(CH_CTRL, true, 12, d, true);
                    break;
                case 13: // focus navigation
                    send(CH_CTRL, true, 14, new byte[]{8, 2}, true);
                    break;
                case 15: // arrêt
                    send(CH_CTRL, true, 16, new byte[0], true);
                    throw new java.io.EOFException("closed");
                case 18: { // focus audio : le son reste sur le téléphone → Bluetooth Tesla
                    int req = (int) field(d, 1);
                    int state = req == 4 ? 3 : (req == 1 ? 1 : 2);
                    send(CH_CTRL, true, 19, new byte[]{8, (byte) state, 0x10, 0}, true);
                    break;
                }
                default:
                    break;
            }
            return;
        }
        if (m.ch == CH_VIDEO) {
            switch (m.type) {
                case 0x8000: // configuration vidéo
                    send(CH_VIDEO, false, 0x8003, new byte[]{8, 2, 0x10, 1, 0x18, 0}, true);
                    send(CH_VIDEO, false, 0x8008, new byte[]{8, 1, 0x10, 0}, true);
                    break;
                case 0x8001: // démarrage
                    videoSession = (int) field(d, 1);
                    ready = true;
                    listener.onStatus("Android Auto connecté", true);
                    break;
                case 0x8007: // demande de focus vidéo
                    send(CH_VIDEO, false, 0x8008, new byte[]{8, 1, 0x10, 0}, true);
                    break;
                case 0x0000: { // image avec horodatage
                    byte[] f = new byte[Math.max(0, d.length - 8)];
                    System.arraycopy(d, Math.min(8, d.length), f, 0, f.length);
                    listener.onVideo(f, false);
                    ack();
                    break;
                }
                case 0x0001: // SPS/PPS
                    listener.onVideo(d, true);
                    ack();
                    break;
                default:
                    break;
            }
        } else if (m.ch == CH_SPEECH || m.ch == CH_SYSAUDIO || m.ch == CH_MEDIA) {
            switch (m.type) {
                case 0x8000: // configuration
                    send(m.ch, false, 0x8003, new byte[]{8, 2, 0x10, 1, 0x18, 0}, true);
                    break;
                case 0x8001: // démarrage
                    audioSessions.put(m.ch, (int) field(d, 1));
                    break;
                case 0x8002: // arrêt
                    stopTrack(m.ch);
                    break;
                case 0x0000:
                case 0x0001: {
                    int off = m.type == 0 ? 8 : 0;
                    play(m.ch, d, off);
                    Integer sess = audioSessions.get(m.ch);
                    send(m.ch, false, 0x8004, new Pb().varint(1, sess == null ? 0 : sess).varint(2, 1).bytes(), true);
                    break;
                }
                default:
                    break;
            }
        } else if (m.ch == CH_MIC) {
            if (m.type == 0x8000) send(CH_MIC, false, 0x8003, new byte[]{8, 2, 0x10, 1, 0x18, 0}, true);
            else if (m.type == 0x8005) {
                boolean open = field(d, 1) == 1;
                send(CH_MIC, false, 0x8006, new byte[]{8, 0, 0x10, 0}, true);
                if (open) startMic(); else stopMic();
            }
        } else if (m.ch == CH_PLAYBACK) {
            // état de lecture envoyé par le téléphone : rien à répondre
        } else if (m.ch == CH_INPUT) {
            if (m.type == 0x8002) send(CH_INPUT, false, 0x8003, new byte[]{8, 0}, true);
        } else if (m.ch == CH_SENSOR) {
            if (m.type == 0x8001) {
                send(CH_SENSOR, false, 0x8002, new byte[]{8, 0}, true);
                // conduite sans restriction
                send(CH_SENSOR, false, 0x8003, new byte[]{0x6a, 2, 8, 0}, true);
                // mode nuit selon l'heure
                int hr = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
                boolean night = hr < 7 || hr >= 19;
                send(CH_SENSOR, false, 0x8003, new byte[]{0x52, 2, 8, (byte) (night ? 1 : 0)}, true);
            }
        }
    }

    /** Joue le son reçu sur le téléphone (qui le renvoie au Bluetooth de la Tesla). */
    private void play(int ch, byte[] d, int off) {
        if (d.length <= off) return;
        try {
            android.media.AudioTrack t = tracks.get(ch);
            if (t == null) {
                boolean media = ch == CH_MEDIA;
                int rate = media ? 48000 : 16000;
                int chans = media ? android.media.AudioFormat.CHANNEL_OUT_STEREO : android.media.AudioFormat.CHANNEL_OUT_MONO;
                int usage = media ? android.media.AudioAttributes.USAGE_MEDIA
                        : (ch == CH_SPEECH ? android.media.AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                        : android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION);
                int min = android.media.AudioTrack.getMinBufferSize(rate, chans, android.media.AudioFormat.ENCODING_PCM_16BIT);
                t = new android.media.AudioTrack.Builder()
                        .setAudioAttributes(new android.media.AudioAttributes.Builder().setUsage(usage).build())
                        .setAudioFormat(new android.media.AudioFormat.Builder()
                                .setSampleRate(rate).setChannelMask(chans)
                                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(Math.max(min * 4, 16384))
                        .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                        .build();
                t.play();
                tracks.put(ch, t);
            }
            t.write(d, off, d.length - off, android.media.AudioTrack.WRITE_NON_BLOCKING);
        } catch (Exception e) {
            log("audio canal " + ch + " : " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ micro (Gemini, Assistant)

    private volatile Thread micThread;

    /** Enregistre le micro du téléphone (16 kHz mono) et l'envoie à Android Auto sur le canal micro. */
    private synchronized void startMic() {
        if (micThread != null) return;
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            log("micro : autorisation « Micro » non accordée à Pixeb");
            return;
        }
        final Socket mine = sock;
        Thread t = new Thread(() -> {
            android.media.AudioRecord rec = null;
            try {
                int rate = 16000;
                int min = android.media.AudioRecord.getMinBufferSize(rate,
                        android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT);
                rec = new android.media.AudioRecord(android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        rate, android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT, Math.max(min * 2, 8192));
                rec.startRecording();
                log("micro ouvert");
                byte[] buf = new byte[2048]; // 64 ms
                while (alive && micThread == Thread.currentThread() && sock == mine) {
                    int n = rec.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    byte[] p = new byte[8 + n];
                    long ts = System.nanoTime() / 1000;
                    for (int i = 0; i < 8; i++) p[i] = (byte) (ts >> (56 - 8 * i));
                    System.arraycopy(buf, 0, p, 8, n);
                    send(CH_MIC, false, 0x0000, p, true);
                }
            } catch (Exception e) {
                log("micro : " + e.getClass().getSimpleName() + " " + e.getMessage());
            } finally {
                if (rec != null) try { rec.stop(); rec.release(); } catch (Exception ignored) { }
                log("micro fermé");
            }
        }, "pixeb-mic");
        micThread = t;
        t.setDaemon(true);
        t.start();
    }

    private synchronized void stopMic() {
        micThread = null;
    }

    private void stopTrack(int ch) {
        android.media.AudioTrack t = tracks.remove(ch);
        if (t != null) try { t.stop(); t.release(); } catch (Exception ignored) { }
    }

    private void ack() throws Exception {
        Pb p = new Pb().varint(1, videoSession).varint(2, 1);
        send(CH_VIDEO, false, 0x8004, p.bytes(), true);
    }

    /** Marge horizontale annoncée (px) : règle la largeur utile pour remplir l'écran de la Tesla. */
    static volatile int margin = 206;

    /**
     * Description de l'écran, reprise de celle de TaaDa (capturée avec le mode diagnostic) :
     * tactile canal 1, capteurs canal 2, vidéo canal 3 (1280×720, 30 i/s, 120 dpi, marge réglable),
     * micro canal 4, sons système canal 6, lecture média canal 9, identité « Desktop Head Unit ».
     * Avec une marge de 206, les octets sont identiques à ceux de TaaDa.
     */
    static byte[] sdp(int marginWidth) {
        byte[] keys = {1, 2, 3, 4, 5, 6, 0x13, 0x14, 0x15, 0x16, 0x17, 0x54, 0x55, 0x57, 0x58};
        Pb input = new Pb().varint(1, CH_INPUT).msg(4, new Pb().blob(1, keys)
                .msg(2, new Pb().varint(1, W).varint(2, H).varint(3, 1)));
        Pb sensor = new Pb().varint(1, CH_SENSOR).msg(2, new Pb()
                .msg(1, new Pb().varint(1, 13)).msg(1, new Pb().varint(1, 10))
                .msg(1, new Pb().varint(1, 1)).msg(1, new Pb().varint(1, 7)));
        Pb video = new Pb().varint(1, CH_VIDEO).msg(3, new Pb().varint(1, 3)
                .msg(4, new Pb().varint(1, 2).varint(2, 2).varint(3, marginWidth).varint(4, 0).varint(5, 120))
                .varint(7, 0));
        Pb sys = new Pb().varint(1, CH_SYSAUDIO).msg(3, new Pb().varint(1, 1).varint(2, 2)
                .msg(3, new Pb().varint(1, 16000).varint(2, 16).varint(3, 1)));
        Pb mic = new Pb().varint(1, CH_MIC).msg(5, new Pb().varint(1, 1)
                .msg(2, new Pb().varint(1, 16000).varint(2, 16).varint(3, 1)));
        Pb play = new Pb().varint(1, CH_PLAYBACK).blob(9, new byte[0]);
        Pb info = new Pb().str(1, "Google").str(2, "Desktop Head Unit - dd8b0")
                .str(5, "Google").str(6, "Desktop Head Unit - dd8b0").str(7, "HUR").str(8, "1.1");
        return new Pb().msg(1, input).msg(1, sensor).msg(1, video).msg(1, sys).msg(1, mic).msg(1, play)
                .varint(6, 0).msg(17, info).bytes();
    }

    private byte[] discovery() {
        log("description de l'écran avec une marge de " + margin + " px");
        return sdp(margin);
    }

    // ------------------------------------------------------------ commandes

    /** action : 0 appui, 1 relâché, 2 glissé. Coordonnées en 1280×720. */
    void touch(int action, int x, int y) {
        if (!ready) return;
        try {
            Pb loc = new Pb().varint(1, clamp(x, W)).varint(2, clamp(y, H)).varint(3, 0);
            Pb te = new Pb().msg(1, loc).varint(2, 0).varint(3, action);
            Pb ev = new Pb().varint(1, System.nanoTime() / 1000).msg(3, te);
            send(CH_INPUT, false, 0x8001, ev.bytes(), true);
        } catch (Exception ignored) { }
    }

    void key(int code) {
        if (!ready) return;
        try {
            for (int down = 1; down >= 0; down--) {
                Pb b = new Pb().varint(1, code).bool(2, down == 1).varint(3, 0).bool(4, false);
                Pb ev = new Pb().varint(1, System.nanoTime() / 1000).msg(4, new Pb().msg(1, b));
                send(CH_INPUT, false, 0x8001, ev.bytes(), true);
            }
        } catch (Exception ignored) { }
    }

    private static int clamp(int v, int max) { return Math.max(0, Math.min(max - 1, v)); }

    // --------------------------------------------------------------- trames

    private static final class Msg {
        int ch, flags, type;
        byte[] data;
    }

    private Msg read() throws Exception {
        while (true) {
            int ch = in.readUnsignedByte();
            int fl = in.readUnsignedByte();
            int len = in.readUnsignedShort();
            boolean first = (fl & 1) != 0, last = (fl & 2) != 0;
            if (first && !last) in.readInt(); // taille totale
            byte[] p = new byte[len];
            in.readFully(p);
            if ((fl & 8) != 0) p = decrypt(p);
            byte[] whole;
            if (first && last) {
                whole = p;
            } else {
                if (first || frag[ch] == null) frag[ch] = new ByteArrayOutputStream();
                frag[ch].write(p);
                if (!last) continue;
                whole = frag[ch].toByteArray();
                frag[ch] = null;
            }
            if (whole.length < 2) continue;
            Msg m = new Msg();
            m.ch = ch;
            m.flags = fl;
            m.type = ((whole[0] & 0xff) << 8) | (whole[1] & 0xff);
            m.data = new byte[whole.length - 2];
            System.arraycopy(whole, 2, m.data, 0, m.data.length);
            return m;
        }
    }

    private void send(int ch, boolean control, int type, byte[] data, boolean enc) throws Exception {
        byte[] p = new byte[data.length + 2];
        p[0] = (byte) (type >> 8);
        p[1] = (byte) type;
        System.arraycopy(data, 0, p, 2, data.length);
        synchronized (wlock) {
            if (enc) p = encrypt(p);
            int fl = 3 | (enc ? 8 : 0) | (control && ch != CH_CTRL ? 4 : 0);
            byte[] h = {(byte) ch, (byte) fl, (byte) (p.length >> 8), (byte) p.length};
            out.write(h);
            out.write(p);
            out.flush();
        }
    }

    // ------------------------------------------------------------------ TLS

    private SSLEngine newEngine() throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert;
        try (InputStream is = ctx.getAssets().open("hu_cert.der")) {
            cert = (X509Certificate) cf.generateCertificate(is);
        }
        PrivateKey key;
        try (InputStream is = ctx.getAssets().open("hu_key.der")) {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(readAll(is)));
        }
        KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
        ks.load(null, null);
        ks.setKeyEntry("hu", key, "pixeb".toCharArray(), new Certificate[]{cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "pixeb".toCharArray());

        TrustManager[] trustAll = {new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) { }
            public void checkServerTrusted(X509Certificate[] c, String a) { }
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }};
        SSLContext sc = SSLContext.getInstance("TLSv1.2");
        sc.init(kmf.getKeyManagers(), trustAll, null);
        SSLEngine e = sc.createSSLEngine();
        e.setUseClientMode(true);
        e.setEnabledProtocols(new String[]{"TLSv1.2"});
        return e;
    }

    private void handshake() throws Exception {
        ssl.beginHandshake();
        ByteBuffer pending = ByteBuffer.allocate(0);
        ByteArrayOutputStream flight = new ByteArrayOutputStream();
        int pkt = ssl.getSession().getPacketBufferSize();
        int app = ssl.getSession().getApplicationBufferSize();
        SSLEngineResult.HandshakeStatus hs = ssl.getHandshakeStatus();

        while (hs != SSLEngineResult.HandshakeStatus.FINISHED
                && hs != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
            if (hs == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                ByteBuffer o = ByteBuffer.allocate(pkt);
                SSLEngineResult r = ssl.wrap(ByteBuffer.allocate(0), o);
                o.flip();
                byte[] b = new byte[o.remaining()];
                o.get(b);
                flight.write(b);
                hs = r.getHandshakeStatus();
                if (hs != SSLEngineResult.HandshakeStatus.NEED_WRAP
                        && hs != SSLEngineResult.HandshakeStatus.NEED_TASK && flight.size() > 0) {
                    log("TLS : envoi " + flight.size() + " octets");
                    send(CH_CTRL, true, 3, flight.toByteArray(), false);
                    flight.reset();
                }
            } else if (hs == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                Runnable t;
                while ((t = ssl.getDelegatedTask()) != null) t.run();
                hs = ssl.getHandshakeStatus();
            } else { // NEED_UNWRAP (ou NEED_UNWRAP_AGAIN)
                if (flight.size() > 0) {
                    send(CH_CTRL, true, 3, flight.toByteArray(), false);
                    flight.reset();
                }
                boolean again = hs.name().equals("NEED_UNWRAP_AGAIN");
                if (!pending.hasRemaining() && !again) pending = ByteBuffer.wrap(readHandshake());
                ByteBuffer a = ByteBuffer.allocate(app);
                SSLEngineResult r = ssl.unwrap(pending, a);
                if (r.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) {
                    byte[] more = readHandshake();
                    ByteBuffer nb = ByteBuffer.allocate(pending.remaining() + more.length);
                    nb.put(pending).put(more).flip();
                    pending = nb;
                }
                hs = r.getHandshakeStatus();
            }
        }
        if (flight.size() > 0) send(CH_CTRL, true, 3, flight.toByteArray(), false);
    }

    private byte[] readHandshake() throws Exception {
        Msg m = read();
        log("TLS : reçu type " + m.type + ", " + m.data.length + " octets");
        if (m.type != 3) throw new IllegalStateException("poignée de main TLS : message " + m.type);
        return m.data;
    }

    private byte[] encrypt(byte[] p) throws Exception {
        ByteBuffer src = ByteBuffer.wrap(p);
        ByteArrayOutputStream res = new ByteArrayOutputStream();
        ByteBuffer dst = ByteBuffer.allocate(ssl.getSession().getPacketBufferSize() + p.length);
        while (src.hasRemaining()) {
            dst.clear();
            SSLEngineResult r = ssl.wrap(src, dst);
            if (r.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                dst = ByteBuffer.allocate(dst.capacity() * 2);
                continue;
            }
            if (r.getStatus() == SSLEngineResult.Status.CLOSED) throw new java.io.EOFException("closed");
            dst.flip();
            res.write(dst.array(), 0, dst.limit());
        }
        return res.toByteArray();
    }

    private byte[] decrypt(byte[] p) throws Exception {
        ByteBuffer src = ByteBuffer.wrap(p);
        ByteBuffer dst = ByteBuffer.allocate(Math.max(ssl.getSession().getApplicationBufferSize(), p.length * 2));
        while (src.hasRemaining()) {
            SSLEngineResult r = ssl.unwrap(src, dst);
            if (r.getStatus() == SSLEngineResult.Status.BUFFER_OVERFLOW) {
                ByteBuffer nb = ByteBuffer.allocate(dst.capacity() * 2);
                dst.flip();
                nb.put(dst);
                dst = nb;
                continue;
            }
            if (r.getStatus() == SSLEngineResult.Status.CLOSED) throw new java.io.EOFException("closed");
            if (r.getStatus() == SSLEngineResult.Status.BUFFER_UNDERFLOW) break;
            if (r.bytesConsumed() == 0 && r.bytesProduced() == 0) break;
        }
        dst.flip();
        byte[] b = new byte[dst.remaining()];
        dst.get(b);
        return b;
    }

    // ---------------------------------------------------------------- outils

    /** Lit la valeur varint du champ protobuf demandé (0 si absent). */
    private static long field(byte[] d, int wanted) {
        int i = 0;
        while (i < d.length) {
            long tag = 0;
            int s = 0;
            while (i < d.length) { int b = d[i++] & 0xff; tag |= (long) (b & 0x7f) << s; s += 7; if (b < 0x80) break; }
            int f = (int) (tag >> 3), wt = (int) (tag & 7);
            if (wt == 0) {
                long v = 0;
                s = 0;
                while (i < d.length) { int b = d[i++] & 0xff; v |= (long) (b & 0x7f) << s; s += 7; if (b < 0x80) break; }
                if (f == wanted) return v;
            } else if (wt == 2) {
                long l = 0;
                s = 0;
                while (i < d.length) { int b = d[i++] & 0xff; l |= (long) (b & 0x7f) << s; s += 7; if (b < 0x80) break; }
                i += (int) l;
            } else if (wt == 1) i += 8;
            else if (wt == 5) i += 4;
            else break;
        }
        return 0;
    }

    private static byte[] readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = is.read(b)) > 0) bo.write(b, 0, n);
        return bo.toByteArray();
    }

    private void close() {
        stopMic();
        for (Integer ch : new java.util.ArrayList<>(tracks.keySet())) stopTrack(ch);
        try { if (sock != null) sock.close(); } catch (Exception ignored) { }
        sock = null;
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    /** Petit encodeur protobuf. */
    static final class Pb {
        private final ByteArrayOutputStream o = new ByteArrayOutputStream();

        private void raw(long v) {
            while ((v & ~0x7fL) != 0) { o.write((int) ((v & 0x7f) | 0x80)); v >>>= 7; }
            o.write((int) v);
        }

        Pb varint(int f, long v) { raw((long) f << 3); raw(v); return this; }
        Pb bool(int f, boolean v) { return varint(f, v ? 1 : 0); }

        Pb blob(int f, byte[] b) {
            raw(((long) f << 3) | 2);
            raw(b.length);
            o.write(b, 0, b.length);
            return this;
        }

        Pb str(int f, String s) { return blob(f, s.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
        Pb msg(int f, Pb m) { return blob(f, m.bytes()); }
        byte[] bytes() { return o.toByteArray(); }
    }
}
