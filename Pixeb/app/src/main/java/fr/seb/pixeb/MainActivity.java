package fr.seb.pixeb;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int BG = Color.parseColor("#111417");
    private static final int INK = Color.parseColor("#F2F4F6");
    private static final int MUTE = Color.parseColor("#9AA4AD");
    private static final int RED = Color.parseColor("#E82127");
    private static final int BLUE = Color.parseColor("#3E8BFF");

    private TextView status, address, gps, logView;
    private Button toggle;
    private LinearLayout perms;
    private Button carBtn;
    private static final String AA_PKG = "com.google.android.projection.gearhead";
    private final Handler h = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(24), dp(40), dp(24), dp(24));
        col.setBackgroundColor(BG);

        TextView title = text("Pixeb", 40, INK, true);
        col.addView(title);
        col.addView(text("Android Auto dans le navigateur de ta Tesla", 16, MUTE, false));

        status = text("", 18, INK, true);
        status.setPadding(0, dp(28), 0, dp(6));
        col.addView(status);

        col.addView(text("Dans le navigateur de la Tesla, ouvre :", 15, MUTE, false));
        address = text("", 30, BLUE, true);
        address.setPadding(0, dp(6), 0, dp(6));
        address.setTextIsSelectable(true);
        col.addView(address);

        gps = text("", 15, MUTE, false);
        col.addView(gps);

        toggle = new Button(this);
        toggle.setTextSize(18);
        toggle.setTextColor(Color.WHITE);
        toggle.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(64));
        lp.topMargin = dp(24);
        toggle.setLayoutParams(lp);
        toggle.setOnClickListener(v -> {
            if (PixebService.running) stopService(new Intent(this, PixebService.class));
            else start();
            h.postDelayed(this::refresh, 300);
        });
        col.addView(toggle);

        Button hotspot = new Button(this);
        hotspot.setText("Ouvrir le partage de connexion");
        hotspot.setAllCaps(false);
        hotspot.setTextColor(INK);
        hotspot.setBackground(round(Color.parseColor("#22282E")));
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(-1, dp(56));
        lp2.topMargin = dp(12);
        hotspot.setLayoutParams(lp2);
        hotspot.setOnClickListener(v -> {
            try {
                Intent i = new Intent(Intent.ACTION_MAIN);
                i.setClassName("com.android.settings", "com.android.settings.TetherSettings");
                startActivity(i);
            } catch (Exception e) {
                startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS));
            }
        });
        col.addView(hotspot);

        Button aaBtn = new Button(this);
        aaBtn.setText("Ouvrir les réglages d'Android Auto");
        aaBtn.setAllCaps(false);
        aaBtn.setTextColor(INK);
        aaBtn.setBackground(round(Color.parseColor("#22282E")));
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(-1, dp(56));
        lp3.topMargin = dp(12);
        aaBtn.setLayoutParams(lp3);
        aaBtn.setOnClickListener(v -> openAndroidAuto());
        col.addView(aaBtn);

        TextView permTitle = text("Autorisations", 18, INK, true);
        permTitle.setPadding(0, dp(28), 0, dp(4));
        col.addView(permTitle);
        perms = new LinearLayout(this);
        perms.setOrientation(LinearLayout.VERTICAL);
        col.addView(perms);
        carBtn = smallButton("", v -> chooseCar());
        col.addView(carBtn);
        updatePerms();

        TextView steps = text(
                "Première fois : dans les réglages d'Android Auto, touche 10 fois « Version » pour activer le mode développeur.\n\n" +
                "À chaque trajet :\n" +
                "1. Android Auto → menu ⋮ → « Démarrer le serveur de l'unité principale » (à refaire après chaque redémarrage du téléphone).\n" +
                "2. Pixeb démarre tout seul à la connexion Bluetooth de la voiture choisie (sinon appuie sur « Démarrer »).\n" +
                "3. Si la notification le demande, active le partage de connexion ; la Tesla s'y connecte.\n" +
                "4. Dans le navigateur de la Tesla, ouvre l'adresse carxdrive affichée (mets-la en favori).\n\n" +
                "Le son passe par le Bluetooth de la Tesla. Dans Waze, active « Volume Media ». " +
                "Mets Pixeb et Android Auto en batterie « Sans restriction ».",
                15, MUTE, false);
        steps.setPadding(0, dp(24), 0, 0);
        steps.setLineSpacing(0, 1.3f);
        col.addView(steps);

        TextView logTitle = text("Journal Android Auto (pour le diagnostic)", 15, INK, true);
        logTitle.setPadding(0, dp(24), 0, dp(6));
        col.addView(logTitle);
        logView = text("", 12, MUTE, false);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextIsSelectable(true);
        col.addView(logView);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.addView(col);
        setContentView(sv); Updater.attach(this, col);

        askPermissions();
        handleAuto(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handleAuto(i);
    }

    /** Ouverture automatique (Bluetooth de la voiture) : démarre Pixeb puis repasse en arrière-plan. */
    private void handleAuto(Intent i) {
        if (i == null || !i.getBooleanExtra("auto", false)) return;
        i.removeExtra("auto");
        start();
        h.postDelayed(() -> moveTaskToBack(true), 1500);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 7 && res == RESULT_OK && PixebService.running) PixebVpn.start(this);
        updatePerms();
    }

    private void askPermissions() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.POST_NOTIFICATIONS);
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.BLUETOOTH_CONNECT);
        if (!p.isEmpty()) requestPermissions(p.toArray(new String[0]), 1);
    }

    private void openAndroidAuto() {
        String pkg = "com.google.android.projection.gearhead";
        Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
        if (i == null) {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + pkg));
        }
        try { startActivity(i); } catch (Exception ignored) { }
    }

    private void start() {
        startForegroundService(new Intent(this, PixebService.class));
    }

    @Override
    protected void onResume() {
        super.onResume();
        updatePerms();
        tick();
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacksAndMessages(null);
    }

    private void tick() {
        refresh();
        h.postDelayed(this::tick, 2000);
    }

    private boolean batteryFree() {
        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private boolean granted(String perm) {
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private void askOrOpen(String perm) {
        if (!granted(perm)) requestPermissions(new String[]{perm}, 2);
    }

    private void openAppSettings(String pkg) {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + pkg)));
        } catch (Exception ignored) { }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        super.onRequestPermissionsResult(req, p, r);
        // Refus définitif : Android n'affiche plus la demande, on ouvre la fiche de l'appli.
        if (req == 2 && p.length > 0 && r.length > 0 && r[0] != PackageManager.PERMISSION_GRANTED
                && !shouldShowRequestPermissionRationale(p[0])) openAppSettings(getPackageName());
        updatePerms();
    }

    private Button smallButton(String label, android.view.View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(INK);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setBackground(round(Color.parseColor("#22282E")));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(52));
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private void permRow(boolean ok, String label, android.view.View.OnClickListener l) {
        Button b = smallButton((ok ? "✅  " : "⚠️  ") + label + (ok ? "" : "  — appuyer pour autoriser"), l);
        perms.addView(b);
    }

    /** Liste des autorisations, comme dans TaaDa. */
    private void updatePerms() {
        if (perms == null) return;
        perms.removeAllViews();
        permRow(granted(Manifest.permission.RECORD_AUDIO), "Microphone (Gemini, Assistant)",
                v -> askOrOpen(Manifest.permission.RECORD_AUDIO));
        permRow(Settings.canDrawOverlays(this), "Affichage par-dessus les apps",
                v -> { try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + getPackageName())));
                } catch (Exception e) { openAppSettings(getPackageName()); } });
        permRow(PixebVpn.allowed(this), "Service VPN (adresse fixe pour la Tesla)", v -> {
            Intent i = android.net.VpnService.prepare(this);
            if (i != null) startActivityForResult(i, 7);
            else if (PixebService.running) PixebVpn.start(this);
        });
        permRow(Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS), "Notifications",
                v -> askOrOpen(Manifest.permission.POST_NOTIFICATIONS));
        perms.addView(smallButton("🔔  Notifications d'Android Auto — vérifier", v -> {
            try {
                startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, AA_PKG));
            } catch (Exception e) { openAppSettings(AA_PKG); }
        }));
        permRow(batteryFree(), "Optimisation batterie désactivée", v -> askBattery());
        permRow(Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT), "Connexion Bluetooth",
                v -> askOrOpen(Manifest.permission.BLUETOOTH_CONNECT));
        if (carBtn != null) {
            String name = getSharedPreferences("pixeb", MODE_PRIVATE).getString("car_name", "");
            carBtn.setText(name.isEmpty()
                    ? "🚗  Lancement automatique : choisir la voiture (Bluetooth)"
                    : "🚗  Lancement auto avec « " + name + " » — changer");
        }
    }

    /** Choix de la voiture parmi les appareils Bluetooth associés. */
    private void chooseCar() {
        if (Build.VERSION.SDK_INT >= 31 && !granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            askOrOpen(Manifest.permission.BLUETOOTH_CONNECT);
            return;
        }
        List<String> names = new ArrayList<>(), macs = new ArrayList<>();
        try {
            android.bluetooth.BluetoothManager bm = getSystemService(android.bluetooth.BluetoothManager.class);
            for (android.bluetooth.BluetoothDevice d : bm.getAdapter().getBondedDevices()) {
                String n = d.getName();
                names.add(n == null ? d.getAddress() : n);
                macs.add(d.getAddress());
            }
        } catch (Exception e) {
            AaLink.log("Bluetooth : " + e.getMessage());
        }
        names.add("Aucune (désactiver le lancement automatique)");
        macs.add("");
        new android.app.AlertDialog.Builder(this)
                .setTitle("Voiture qui lance Pixeb")
                .setItems(names.toArray(new String[0]), (dlg, w) -> {
                    getSharedPreferences("pixeb", MODE_PRIVATE).edit()
                            .putString("car_mac", macs.get(w))
                            .putString("car_name", macs.get(w).isEmpty() ? "" : names.get(w))
                            .apply();
                    updatePerms();
                })
                .show();
    }

    private void askBattery() {
        try {
            if (!batteryFree()) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            }
        } catch (Exception ignored) { }
        try {
            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        }
    }

    private void refresh() {
        boolean on = PixebService.running;
        status.setText(on ? "● Actif" : "○ Arrêté");
        status.setTextColor(on ? Color.parseColor("#2FBF71") : MUTE);
        toggle.setText(on ? "Arrêter" : "Démarrer");
        toggle.setBackground(round(on ? RED : BLUE));

        List<String> ips = localIps();
        if (ips.isEmpty() && !PixebVpn.up) address.setText("Aucun réseau Wi-Fi / partage");
        else {
            StringBuilder sb = new StringBuilder();
            if (PixebVpn.up) {
                sb.append("http://").append(PixebVpn.NAME).append(':').append(PixebService.PORT)
                  .append("\nou http://").append(PixebVpn.VIP).append(':').append(PixebService.PORT);
            }
            for (String ip : ips) {
                if (sb.length() > 0) sb.append('\n');
                sb.append("http://").append(ip).append(':').append(PixebService.PORT);
            }
            address.setText(sb);
        }

        if (!on) gps.setText("");
        else gps.setText((PixebService.aaConnected ? "✔ " : "") + PixebService.aaStatus
                + (PixebService.clients > 0 ? "\nTesla connectée" : "\nTesla : page non ouverte"));
        if (logView != null) logView.setText(AaLink.logText());
        gps.setTextColor(on && PixebService.aaConnected ? Color.parseColor("#2FBF71") : MUTE);
    }

    /** Adresses IPv4 locales (partage de connexion en premier). */
    private List<String> localIps() {
        List<String> hot = new ArrayList<>(), other = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String n = ni.getName().toLowerCase(Locale.ROOT);
                if (n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("dummy")) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()) continue;
                    String ip = a.getHostAddress();
                    if (n.startsWith("ap") || n.startsWith("swlan") || n.contains("softap") || n.startsWith("wlan1")) hot.add(ip);
                    else if (a.isSiteLocalAddress()) other.add(ip);
                }
            }
        } catch (Exception ignored) { }
        hot.addAll(other);
        return hot;
    }

    private TextView text(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setGravity(Gravity.START);
        return t;
    }

    private GradientDrawable round(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(14));
        return g;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
