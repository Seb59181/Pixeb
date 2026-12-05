package fr.seb.pixeb;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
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

    private TextView status, address, gps;
    private Button toggle;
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
        col.addView(text("Navigation pour le navigateur de ta Tesla", 16, MUTE, false));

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

        TextView steps = text(
                "1. Active le partage de connexion Wi-Fi du téléphone.\n" +
                "2. Dans la Tesla : Wi-Fi → connecte-toi au point d'accès du téléphone.\n" +
                "3. Appuie sur « Démarrer » ci-dessus.\n" +
                "4. Ouvre le navigateur de la Tesla et tape l'adresse affichée. Ajoute-la en favori.\n\n" +
                "La page utilise le GPS du téléphone et sa connexion 4G/5G pour la carte.",
                15, MUTE, false);
        steps.setPadding(0, dp(24), 0, 0);
        steps.setLineSpacing(0, 1.3f);
        col.addView(steps);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.addView(col);
        setContentView(sv); Updater.attach(this, col);

        askPermissions();
    }

    private void askPermissions() {
        List<String> p = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!p.isEmpty()) requestPermissions(p.toArray(new String[0]), 1);
    }

    private void start() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            askPermissions();
            return;
        }
        startForegroundService(new Intent(this, PixebService.class));
    }

    @Override
    protected void onResume() {
        super.onResume();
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

        Location l = PixebService.last;
        if (!on) gps.setText("");
        else if (l == null) gps.setText("Recherche du signal GPS…");
        else gps.setText(String.format(Locale.FRANCE, "GPS ±%.0f m · %.0f km/h",
                l.getAccuracy(), l.hasSpeed() ? l.getSpeed() * 3.6 : 0));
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
