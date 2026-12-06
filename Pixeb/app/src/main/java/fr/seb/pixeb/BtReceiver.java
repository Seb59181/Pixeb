package fr.seb.pixeb;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.provider.Settings;

/**
 * Lancement automatique : quand le téléphone se connecte au Bluetooth de la voiture choisie,
 * Pixeb démarre ; quand il s'en déconnecte, Pixeb s'arrête.
 */
public class BtReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context c, Intent i) {
        SharedPreferences sp = c.getSharedPreferences("pixeb", Context.MODE_PRIVATE);
        String car = sp.getString("car_mac", "");
        if (car.isEmpty()) return;
        BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (d == null || !car.equalsIgnoreCase(d.getAddress())) return;
        String a = i.getAction();
        if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(a)) {
            AaLink.log("Voiture détectée (Bluetooth) : démarrage automatique");
            autoStart(c);
        } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(a)) {
            AaLink.log("Voiture déconnectée (Bluetooth) : arrêt");
            c.stopService(new Intent(c, PixebService.class));
        }
    }

    static void autoStart(Context c) {
        if (PixebService.running) return;
        // Avec « affichage par-dessus les apps », Pixeb peut s'ouvrir au premier plan :
        // le micro est alors autorisé pour Gemini. Sinon, démarrage du service seul.
        if (Settings.canDrawOverlays(c)) {
            try {
                c.startActivity(new Intent(c, MainActivity.class)
                        .putExtra("auto", true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                return;
            } catch (Exception e) {
                AaLink.log("ouverture auto : " + e.getMessage());
            }
        }
        try {
            c.startForegroundService(new Intent(c, PixebService.class).putExtra("auto", true));
        } catch (Exception e) {
            AaLink.log("démarrage auto refusé : " + e.getMessage());
        }
    }
}
