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
    private Button battBtn;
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

        battBtn = new Button(this);
        battBtn.setAllCaps(false);
        battBtn.setTextColor(INK);
        battBtn.setBackground(round(Color.parseColor("#22282E")));
        LinearLayout.LayoutParams lp4 = new LinearLayout.LayoutParams(-1, dp(56));
        lp4.topMargin = dp(12);
        battBtn.setLayoutParams(lp4);
        battBtn.setOnClickListener(v -> askBattery());
        col.addView(battBtn);
        updateBattery();

        TextView steps = text(
                "Première fois : dans les réglages d'Android Auto, touche 10 fois « Version » pour activer le mode développeur.\n\n" +
                "À chaque trajet :\n" +
                "1. Android Auto → menu ⋮ → « Démarrer le serveur de l'unité principale » (à refaire après chaque redémarrage du téléphone).\n" +
                "2. Active le partage de connexion Wi-Fi et connecte la Tesla dessus.\n" +
                "3. Appuie sur « Démarrer » ci-dessus, puis sur « Continuer » si Android Auto le demande.\n" +
                "4. Dans le navigateur de la Tesla, ouvre l'adresse affichée (mets-la en favori).\n\n" +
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
    }

    private void askPermissions() {
        List<String> p = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.POST_NOTIFICATIONS);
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
        updateBattery();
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

    private void updateBattery() {
        if (battBtn == null) return;
        battBtn.setText(batteryFree()
                ? "Batterie : Pixeb non restreint ✓"
                : "Autoriser Pixeb à fonctionner sans restriction de batterie");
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
        if (ips.isEmpty()) address.setText("Aucun réseau Wi-Fi / partage");
        else {
            StringBuilder sb = new StringBuilder();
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
