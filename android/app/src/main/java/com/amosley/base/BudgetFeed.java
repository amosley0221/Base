package com.amosley.base;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Budget alerts from the Budget sheet in Claude. A scheduled Claude check reads the sheet,
 * encrypts a short summary and a list of timed alerts to this phone's key, and pushes it to
 * the "budget-feed" branch of the BASE repo. The floating Rojo downloads it, decrypts it and
 * shows each alert once, when its time comes. The private key never leaves this phone.
 */
final class BudgetFeed {
    static final String URL_FEED = "https://raw.githubusercontent.com/amosley0221/Base/budget-feed/feed.json";
    static final String CHANNEL = "budget";
    static final long FETCH_EVERY_MS = 30 * 60 * 1000L;
    static final long STALE_MS = 36 * 3600 * 1000L;   // an alert missed by this much is dropped, not shown late

    private BudgetFeed() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("base_budget_feed", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return prefs(c).getBoolean("enabled", false);
    }

    /** This phone's public key (made on first use), base64 X.509. */
    static synchronized String publicKey(Context c) throws Exception {
        SharedPreferences p = prefs(c);
        String pub = p.getString("pub", "");
        if (!pub.isEmpty() && !p.getString("priv", "").isEmpty()) return pub;
        byte[][] kp = FeedCrypto.newKeyPair();
        pub = Base64.encodeToString(kp[0], Base64.NO_WRAP);
        p.edit().putString("pub", pub).putString("priv", Base64.encodeToString(kp[1], Base64.NO_WRAP))
            .putString("kid", FeedCrypto.kid(kp[0])).apply();
        return pub;
    }

    /** Download and decrypt now if it's been a while (or forced). Never on the main thread. */
    static synchronized void fetch(Context c, boolean force) {
        SharedPreferences p = prefs(c);
        long now = System.currentTimeMillis();
        if (!force && now - p.getLong("lastTry", 0) < FETCH_EVERY_MS) return;
        p.edit().putLong("lastTry", now).apply();
        try {
            HttpURLConnection h = (HttpURLConnection) new URL(URL_FEED + "?t=" + (now / 60000)).openConnection();
            h.setConnectTimeout(15000);
            h.setReadTimeout(15000);
            h.setUseCaches(false);
            h.setRequestProperty("Cache-Control", "no-cache");
            int code = h.getResponseCode();
            if (code == 404) { p.edit().putString("error", "No budget check has run yet.").apply(); return; }
            if (code != 200) throw new Exception("HTTP " + code);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = h.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            JSONObject outer = new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            if (outer.optBoolean("waiting")) {
                p.edit().putString("error", "The budget check is waiting for this phone's key.").putLong("lastOk", now).apply();
                return;
            }
            String kid = outer.optString("kid", "");
            publicKey(c);
            if (!kid.equals(p.getString("kid", ""))) {
                p.edit().putString("error", "The budget check uses a different key. Send Claude this phone's key again.").apply();
                return;
            }
            byte[] plain = FeedCrypto.decrypt(
                Base64.decode(p.getString("priv", ""), Base64.NO_WRAP),
                Base64.decode(outer.getString("epk"), Base64.NO_WRAP),
                Base64.decode(outer.getString("iv"), Base64.NO_WRAP),
                Base64.decode(outer.getString("ct"), Base64.NO_WRAP));
            JSONObject feed = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            p.edit().putString("feed", feed.toString()).putLong("lastOk", now).putString("error", "").apply();
        } catch (Exception e) {
            p.edit().putString("error", "Couldn't get the latest budget update. It tries again in a bit.").apply();
        }
    }

    static JSONObject feed(Context c) {
        try {
            String s = prefs(c).getString("feed", "");
            return s.isEmpty() ? null : new JSONObject(s);
        } catch (Exception e) {
            return null;
        }
    }

    /** Alerts whose time has come and that haven't been shown; marks them shown. */
    static synchronized List<JSONObject> takeDue(Context c) {
        List<JSONObject> due = new ArrayList<>();
        JSONObject f = feed(c);
        if (f == null) return due;
        SharedPreferences p = prefs(c);
        String shown = p.getString("shown", "");
        StringBuilder add = new StringBuilder();
        long now = System.currentTimeMillis();
        JSONArray a = f.optJSONArray("alerts");
        for (int i = 0; a != null && i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x == null) continue;
            String id = x.optString("id", "");
            if (id.isEmpty() || ("\n" + shown + "\n").contains("\n" + id + "\n")) continue;
            long at = parseTime(x.optString("at", ""));
            if (at <= 0 || at > now) continue;
            add.append(id).append('\n');
            if (now - at <= STALE_MS) due.add(x);
        }
        if (add.length() > 0) {
            String all = add + shown;
            if (all.length() > 6000) all = all.substring(0, Math.max(0, all.lastIndexOf('\n', 6000)));
            p.edit().putString("shown", all.trim()).apply();
        }
        return due;
    }

    static long parseTime(String iso) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date d = f.parse(iso.length() >= 19 ? iso.substring(0, 19) : iso);   // the feed's times are UTC ("...Z")
            return d == null ? 0 : d.getTime();
        } catch (Exception e) {
            return 0;
        }
    }

    /** What Rojo is asked when you tap the alert. */
    static String askFor(JSONObject alert) {
        String ask = alert.optString("ask", "");
        if (!ask.isEmpty()) return ask;
        return "About this budget alert: \"" + alert.optString("text", "") + "\" Tell me a bit more from my Budget sheet, briefly.";
    }

    static void notify(Context c, JSONObject alert, int n) {
        if (Build.VERSION.SDK_INT >= 33
            && c.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Budget alerts", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("Bills, spending and savings alerts from your Budget sheet");
            nm.createNotificationChannel(ch);
        }
        Intent i = new Intent(c, AgentActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        i.putExtra("reason", "offer");
        i.putExtra("ask", askFor(alert));
        int id = 7000 + (alert.optString("id").hashCode() & 0xfff);
        PendingIntent pi = PendingIntent.getActivity(c, id, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_stat_rojo)
            .setContentTitle(alert.optString("title", "Budget"))
            .setContentText(alert.optString("text", ""))
            .setStyle(new Notification.BigTextStyle().bigText(alert.optString("text", "")))
            .setColor(AgentMascotView.ROJO_RED)
            .setAutoCancel(true)
            .setContentIntent(pi);
        try { nm.notify(id, b.build()); } catch (Exception ignored) {}
    }

    static JSONObject status(Context c) throws Exception {
        SharedPreferences p = prefs(c);
        JSONObject r = new JSONObject();
        r.put("enabled", enabled(c));
        r.put("key", publicKey(c));
        r.put("kid", p.getString("kid", ""));
        r.put("lastOk", p.getLong("lastOk", 0));
        r.put("error", p.getString("error", ""));
        JSONObject f = feed(c);
        if (f != null) {
            r.put("at", f.optString("at", ""));
            r.put("summary", f.optString("summary", ""));
            r.put("numbers", f.optJSONObject("numbers"));
            r.put("nextBill", f.optString("nextBill", ""));
            r.put("nextDue", f.optString("nextDue", ""));
        }
        return r;
    }
}
