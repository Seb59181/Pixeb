package fr.seb.pixeb;

import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;

import java.io.FileInputStream;

/**
 * VPN local de Pixeb (comme TaaDa) : il ne fait passer aucun trafic d'internet.
 * Il sert uniquement à donner au téléphone une adresse fixe qui n'a pas l'air locale
 * ({@link #VIP}). La Tesla, connectée au partage de connexion, envoie ses requêtes
 * pour cette adresse au téléphone (sa passerelle), qui les garde pour lui :
 * la page Pixeb répond donc toujours sur la même adresse, quel que soit le hotspot,
 * et le navigateur de la Tesla ne la voit pas comme une adresse locale.
 */
public class PixebVpn extends VpnService {

    /** Adresse fixe de Pixeb (plage réservée à la documentation, jamais utilisée sur internet). */
    public static final String VIP = "198.51.100.77";
    /** Nom avec « carxdrive » : le service public nip.io renvoie l'adresse écrite dans le nom. */
    public static final String NAME = "carxdrive." + VIP + ".nip.io";

    public static volatile boolean up = false;
    private ParcelFileDescriptor tun;

    static boolean allowed(Context c) {
        try { return VpnService.prepare(c) == null; } catch (Exception e) { return false; }
    }

    static void start(Context c) {
        if (!allowed(c)) { AaLink.log("VPN : autorisation non accordée"); return; }
        try { c.startService(new Intent(c, PixebVpn.class)); } catch (Exception e) { AaLink.log("VPN : " + e.getMessage()); }
    }

    static void stop(Context c) {
        try { c.startService(new Intent(c, PixebVpn.class).setAction("stop")); } catch (Exception ignored) { }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            close();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (tun != null) return START_STICKY;
        try {
            Builder b = new Builder()
                    .setSession("Pixeb")
                    .addAddress(VIP, 32)
                    .addRoute(VIP, 32)
                    .setBlocking(true);
            try { b.addDisallowedApplication(getPackageName()); } catch (Exception ignored) { }
            if (android.os.Build.VERSION.SDK_INT >= 29) b.setMetered(false);
            tun = b.establish();
            if (tun == null) { AaLink.log("VPN : refusé par Android"); stopSelf(); return START_NOT_STICKY; }
            up = true;
            AaLink.log("VPN actif : adresse fixe " + VIP);
            final ParcelFileDescriptor mine = tun;
            Thread drain = new Thread(() -> {
                // Rien ne doit transiter par le tunnel : on vide simplement ce qui y arrive.
                byte[] buf = new byte[32767];
                try (FileInputStream in = new FileInputStream(mine.getFileDescriptor())) {
                    while (tun == mine && in.read(buf) >= 0) { /* ignoré */ }
                } catch (Exception ignored) { }
            }, "pixeb-vpn");
            drain.setDaemon(true);
            drain.start();
        } catch (Exception e) {
            AaLink.log("VPN : " + e.getClass().getSimpleName() + " " + e.getMessage());
            close();
        }
        return START_STICKY;
    }

    private void close() {
        up = false;
        ParcelFileDescriptor t = tun;
        tun = null;
        if (t != null) try { t.close(); } catch (Exception ignored) { }
    }

    @Override
    public void onRevoke() {
        AaLink.log("VPN coupé par Android");
        close();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        close();
        super.onDestroy();
    }
}
