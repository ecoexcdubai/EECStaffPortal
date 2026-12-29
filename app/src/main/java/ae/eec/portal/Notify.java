package ae.eec.portal;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * "Stay signed in" session kept by the app + the background check for approvals.
 * The portal page hands over the web-app link and the sign-in (setSession); every ~15 minutes – also when the
 * app is closed and after the phone restarts – the app asks the portal what is waiting for this person's approval
 * and shows a phone notification for anything new.
 */
final class Notify {
    private Notify() { }
    static final String PREFS = "eec_session";
    static final String CHANNEL = "approvals";
    static final int JOB_ID = 7701;
    static final int NOTE_ID = 1001;
    /** true while the portal is on the screen – the page shows its own alert then */
    static volatile boolean visible = false;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static void saveSession(Context c, String url, String token, String id, String name) {
        SharedPreferences p = prefs(c);
        boolean changed = !token.equals(p.getString("token", ""));
        SharedPreferences.Editor e = p.edit().putString("url", url).putString("token", token).putString("id", id).putString("name", name);
        if (changed && !id.equals(p.getString("id", ""))) e.remove("seen");               // another person signed in on this phone
        e.apply();
        schedule(c);
    }

    static void clearSession(Context c) {
        prefs(c).edit().clear().apply();
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.cancel(JOB_ID);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTE_ID);
    }

    static void markSeen(Context c, String keys) {
        Set<String> s = new LinkedHashSet<>(Arrays.asList(prefs(c).getString("seen", "").split("\n")));
        s.addAll(Arrays.asList(keys.split("\n")));
        s.remove("");
        prefs(c).edit().putString("seen", trim(s)).apply();
    }

    static void schedule(Context c) {
        JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB_ID) return;           // already planned
        JobInfo.Builder b = new JobInfo.Builder(JOB_ID, new ComponentName(c, NotifyJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)                                                          // keeps running after a restart
                .setPeriodic(15 * 60 * 1000L);                                               // Android's shortest repeat
        try { js.schedule(b.build()); } catch (Exception ignored) { }
    }

    static void channel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Waiting for my approval", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("Staff requests, comp off claims, closing, duty rosters and checklists waiting for your approval");
        ch.enableVibration(true);
        nm.createNotificationChannel(ch);
    }

    /** one check: ask the portal, notify about new items. Returns false when the sign-in has ended. */
    static boolean check(Context c) {
        SharedPreferences p = prefs(c);
        String url = p.getString("url", ""), token = p.getString("token", "");
        if (url.isEmpty() || token.isEmpty()) return false;
        JSONObject res;
        try { res = new JSONObject(post(url, "{\"mod\":\"portal\",\"action\":\"notifyCheck\",\"token\":\"" + token.replace("\"", "") + "\"}")); }
        catch (Exception e) { return true; }                                                 // no internet – try again next time
        if (!res.optBoolean("ok")) {
            String err = res.optString("error", "");
            if (err.toLowerCase().contains("session")) { clearSession(c); return false; }    // signed out / password changed
            return true;
        }
        JSONObject d = res.optJSONObject("data");
        if (d == null) return true;
        JSONArray items = d.optJSONArray("items");
        if (items == null) items = new JSONArray();
        Set<String> seen = new LinkedHashSet<>(Arrays.asList(p.getString("seen", "").split("\n")));
        List<String> freshTitles = new ArrayList<>(), freshSubs = new ArrayList<>();
        String open = "appr";
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            String k = it.optString("key");
            if (k.isEmpty() || seen.contains(k)) continue;
            freshTitles.add(it.optString("title"));
            freshSubs.add(it.optString("sub"));
            if (freshTitles.size() == 1) open = it.optString("open", "appr");
            seen.add(k);
        }
        seen.remove("");
        p.edit().putString("seen", trim(seen)).apply();
        if (!freshTitles.isEmpty() && !visible) show(c, freshTitles, freshSubs, d.optInt("count", items.length()), open);
        return true;
    }

    private static void show(Context c, List<String> titles, List<String> subs, int total, String open) {
        channel(c);
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0) return;
        Intent i = new Intent(c, MainActivity.class).putExtra("open", titles.size() == 1 ? open : "appr")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String title = titles.size() == 1 ? "New for your approval" : titles.size() + " new for your approval";
        String text = titles.get(0) + (titles.size() > 1 ? " and " + (titles.size() - 1) + " more" : "");
        Notification.InboxStyle box = new Notification.InboxStyle().setBigContentTitle(title);
        for (int k = 0; k < Math.min(6, titles.size()); k++) box.addLine(titles.get(k));
        if (total > titles.size()) box.setSummaryText(total + " waiting in total");
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL) : new Notification.Builder(c);
        b.setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text).setStyle(box)
                .setContentIntent(pi).setAutoCancel(true).setColor(0xFF151B3D).setNumber(total)
                .setCategory(Notification.CATEGORY_REMINDER);
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH).setDefaults(Notification.DEFAULT_ALL);
        nm.notify(NOTE_ID, b.build());
    }

    private static String trim(Set<String> s) {
        List<String> l = new ArrayList<>(s);
        if (l.size() > 400) l = l.subList(l.size() - 400, l.size());
        return String.join("\n", l);
    }

    /** POST to the Apps Script web app; it answers with a redirect that is read with GET */
    /** GET (follows the Apps Script redirect) – used for the live portal update */
    static String get(String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setInstanceFollowRedirects(false);
        h.setConnectTimeout(20000); h.setReadTimeout(60000);
        int code = h.getResponseCode();
        for (int hop = 0; hop < 5 && code >= 300 && code < 400; hop++) {
            String loc = h.getHeaderField("Location");
            h.disconnect();
            if (loc == null) break;
            h = (HttpURLConnection) new URL(loc).openConnection();
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(20000); h.setReadTimeout(60000);
            code = h.getResponseCode();
        }
        if (code >= 400) { h.disconnect(); throw new Exception("HTTP " + code); }
        try (InputStream in = h.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } finally { h.disconnect(); }
    }

    static String post(String url, String body) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        h.setInstanceFollowRedirects(false);
        h.setConnectTimeout(20000); h.setReadTimeout(30000);
        h.setRequestMethod("POST"); h.setDoOutput(true);
        h.setRequestProperty("Content-Type", "text/plain;charset=utf-8");
        try (OutputStream o = h.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
        int code = h.getResponseCode();
        for (int hop = 0; hop < 5 && code >= 300 && code < 400; hop++) {
            String loc = h.getHeaderField("Location");
            h.disconnect();
            if (loc == null) break;
            h = (HttpURLConnection) new URL(loc).openConnection();
            h.setInstanceFollowRedirects(false);
            h.setConnectTimeout(20000); h.setReadTimeout(30000);
            code = h.getResponseCode();
        }
        try (InputStream in = code >= 400 ? h.getErrorStream() : h.getInputStream()) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while (in != null && (n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        } finally { h.disconnect(); }
    }
}
