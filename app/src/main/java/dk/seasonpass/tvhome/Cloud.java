package dk.seasonpass.tvhome;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * "Tv via nettet" (13-12-2026): fjernsynet henter telefonens feed fra en postkasse i Supabase i stedet for kun over Wi-Fi.
 * Fjernsynet har intet login, kun sin egen hemmelige nøgle (tv_register). Den parres med en kode, telefonen skriver, og
 * hver parring er en profil som de fra Wi-Fi: samme feed-fil, samme skærm. En parring kan knyttes til en eksisterende
 * profil (fx ens Wi-Fi-profil), så den nyeste feed fra Wi-Fi eller nettet vinder.
 *
 * Tryk på fjernsynet lægges i skyens kø (tv_action), og fjernsynet husker dem som udførte, til telefonen har hentet
 * dem og lagt et nyere feed (se sync).
 */
final class Cloud {

    private Cloud() { }

    static final String URL = "https://mrebyrrlratzqvuopakt.supabase.co";
    /** Offentlig (publishable) nøgle, samme som i SeasonPass-appen. */
    static final String KEY = "sb_publishable_7K9SDyLZWZ5Wgl3Cylovmw_Zzv7G_UQ";

    private static final long POLL_MS = 45 * 1000L;
    private static final long POLL_PAIRING_MS = 5 * 1000L;

    private static final Object LOCK = new Object();
    private static Thread thread;
    private static final Handler main = new Handler(Looper.getMainLooper());

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences("cloud", Context.MODE_PRIVATE);
    }

    private static Set<String> tokens(Context c) {
        return new HashSet<>(sp(c).getStringSet("tokens", java.util.Collections.<String>emptySet()));
    }

    /** Profilen en nøgle hører til: den, den er knyttet til, ellers sit eget id. */
    private static String profileOf(Context c, String token) {
        String h = Profiles.id(token);
        return sp(c).getString("link_" + h, h);
    }

    /** Profil-id'er med en parring over nettet. */
    static Set<String> profiles(Context c) {
        Set<String> out = new HashSet<>();
        for (String t : tokens(c)) out.add(profileOf(c, t));
        return out;
    }

    /** Hvornår skyens feed sidst blev lagt af telefonen (nyeste af parringerne); 0, hvis ingen endnu. */
    static long lastUpdate(Context c) {
        long best = 0;
        for (String t : tokens(c)) best = Math.max(best, sp(c).getLong("last_" + Profiles.id(t), 0));
        return best;
    }

    static int count(Context c) { return tokens(c).size(); }

    /** Koden, en parring venter på, eller tom. */
    static String pendingCode(Context c) {
        SharedPreferences p = sp(c);
        for (String t : tokens(c)) {
            String h = Profiles.id(t);
            String code = p.getString("code_" + h, "");
            if (!code.isEmpty() && p.getLong("until_" + h, 0) > System.currentTimeMillis()) return code;
        }
        return "";
    }

    private static boolean hasPending(Context c) {
        SharedPreferences p = sp(c);
        for (String t : tokens(c)) if (p.contains("code_" + Profiles.id(t))) return true;
        return false;
    }

    // ----- Parring ----------------------------------------------------------------------------------------------

    /** Laver en postkasse og får en kode (kører i baggrunden; svarer true på hovedtråden, når den er klar). */
    static void pair(Context c, String link, Consumer<Boolean> done) {
        Context app = c.getApplicationContext();
        new Thread(() -> {
            boolean ok = false;
            try {
                synchronized (Cloud.class) { register(app, link); }
                ok = true;
                kick(app);
            } catch (Exception ignored) { }
            boolean result = ok;
            main.post(() -> done.accept(result));
        }, "seasonpass-cloud-pair").start();
    }

    /** tv_register: gemmer nøglen og koden og knytter dem til profilen `link` (tom: egen profil). */
    private static JSONObject register(Context app, String link) throws Exception {
        JSONObject r = new JSONObject(rpc(app, "tv_register", new JSONObject()));
        String token = r.getString("token"), h = Profiles.id(token);
        Set<String> all = tokens(app);
        all.add(token);
        SharedPreferences.Editor e = sp(app).edit().putStringSet("tokens", all)
                .putString("code_" + h, r.getString("code")).putLong("until_" + h, time(r.optString("expires")));
        if (link != null && !link.isEmpty()) e.putString("link_" + h, link);
        e.apply();
        return new JSONObject().put("paired", false).put("code", r.getString("code")).put("expires", r.optString("expires"));
    }

    /**
     * Til telefonen, som allerede er parret over Wi-Fi (POST /cloud/code): fjernsynets kode til postkassen for netop den
     * profil, så telefonen selv kan parre uden, at nogen skriver noget. {"paired":true}, hvis profilen allerede er tilsluttet.
     */
    static synchronized JSONObject codeFor(Context c, String profile) throws Exception {
        Context app = c.getApplicationContext();
        SharedPreferences p = sp(app);
        for (String t : tokens(app)) {
            if (!profileOf(app, t).equals(profile)) continue;
            String h = Profiles.id(t);
            if (!p.contains("code_" + h)) return new JSONObject().put("paired", true);   // allerede parret
            long until = p.getLong("until_" + h, 0);
            if (until > System.currentTimeMillis()) {
                return new JSONObject().put("paired", false).put("code", p.getString("code_" + h, ""))
                        .put("expires", java.time.Instant.ofEpochMilli(until).toString());
            }
            String txt = rpc(app, "tv_new_code", new JSONObject().put("p_token", t)).trim();
            if (!txt.equals("null") && !txt.isEmpty()) {
                JSONObject n = new JSONObject(txt);
                p.edit().putString("code_" + h, n.getString("code")).putLong("until_" + h, time(n.optString("expires"))).apply();
                kick(app);
                return new JSONObject().put("paired", false).put("code", n.getString("code")).put("expires", n.optString("expires"));
            }
            dropToken(app, t);   // postkassen findes ikke mere: lav en ny nedenfor
        }
        JSONObject out = register(app, profile);
        kick(app);
        return out;
    }

    /** Profilen er fjernet på fjernsynet: dens nøgler glemmes (postkassen ryddes, når telefonen fjerner fjernsynet). */
    static void forget(Context c, String profile) {
        for (String t : tokens(c)) if (profileOf(c, t).equals(profile)) dropToken(c, t);
    }

    private static void dropToken(Context c, String token) {
        String h = Profiles.id(token);
        Set<String> all = tokens(c);
        all.remove(token);
        sp(c).edit().putStringSet("tokens", all).remove("link_" + h).remove("code_" + h).remove("until_" + h)
                .remove("last_" + h).remove("sent_" + h).remove("announced_" + h).apply();
    }

    // ----- Henter -----------------------------------------------------------------------------------------------

    static synchronized void start(Context c) {
        if (thread != null) return;
        Context app = c.getApplicationContext();
        thread = new Thread(() -> loop(app), "seasonpass-cloud");
        thread.setDaemon(true);
        thread.start();
    }

    /** Hent med det samme (appen kommer frem, et tryk er lagt i køen, en parring er lavet). */
    static void kick(Context c) {
        start(c);
        synchronized (LOCK) { LOCK.notifyAll(); }
    }

    private static void loop(Context app) {
        while (true) {
            try {
                if (!Prefs.standalone(app)) pollAll(app);
            } catch (Throwable ignored) { }
            synchronized (LOCK) {
                try { LOCK.wait(hasPending(app) ? POLL_PAIRING_MS : POLL_MS); } catch (InterruptedException e) { return; }
            }
        }
    }

    private static void pollAll(Context c) {
        for (String token : tokens(c)) {
            try { poll(c, token); } catch (Exception ignored) { }   // intet net: prøv igen næste gang
        }
    }

    private static void poll(Context c, String token) throws Exception {
        String txt = rpc(c, "tv_get", new JSONObject().put("p_token", token)).trim();
        String h = Profiles.id(token), profile = profileOf(c, token);
        if (txt.isEmpty() || txt.equals("null")) {   // fjernet fra telefonen
            dropToken(c, token);
            if (!Profiles.hasOtherSource(c, profile)) Profiles.remove(c, profile);
            SyncServer.changed(c, true);
            return;
        }
        JSONObject r = new JSONObject(txt);
        SharedPreferences p = sp(c);
        if (!r.optBoolean("paired")) {
            String code = r.isNull("code") ? "" : r.optString("code");
            long until = time(r.optString("expires"));
            if (code.isEmpty() || until <= System.currentTimeMillis()) {
                JSONObject n = new JSONObject(rpc(c, "tv_new_code", new JSONObject().put("p_token", token)));
                code = n.optString("code");
                until = time(n.optString("expires"));
            }
            if (!code.isEmpty()) p.edit().putString("code_" + h, code).putLong("until_" + h, until).apply();
            return;
        }
        if (p.contains("code_" + h)) p.edit().remove("code_" + h).remove("until_" + h).apply();

        JSONObject feed = r.optJSONObject("feed");
        long at = r.isNull("at") ? 0 : time(r.optString("at"));
        if (at > 0) p.edit().putLong("last_" + h, at).apply();
        if (feed != null && feed.optInt("version") == 2 && at > Profiles.fedAt(c, profile)) {
            boolean active = SyncServer.write(c, feed, profile, at);
            SyncServer.changed(c, active);
        }
        if (!p.getBoolean("announced_" + h, false)) {
            p.edit().putBoolean("announced_" + h, true).apply();
            SyncServer.paired();
        }
        syncActions(c, token, profile, r, at);
    }

    /**
     * Lægger fjernsynets nye tryk i skyens kø og kvitterer de gamle. Et tryk er udført, når det ikke længere står i
     * `queued`, og telefonens feed er nyere end sidste kvittering (så feedet har trykket med).
     */
    private static void syncActions(Context c, String token, String profile, JSONObject r, long feedAt) throws Exception {
        String h = Profiles.id(token);
        JSONArray local = Actions.all(c, profile);
        Set<String> sent = new HashSet<>(), queued = new HashSet<>();
        JSONArray s = new JSONArray(sp(c).getString("sent_" + h, "[]"));
        for (int i = 0; i < s.length(); i++) sent.add(s.optString(i));
        JSONArray q = r.optJSONArray("queued");
        for (int i = 0; q != null && i < q.length(); i++) queued.add(q.optString(i));
        long acked = r.isNull("ackedAt") ? 0 : time(r.optString("ackedAt"));

        Set<String> ids = new HashSet<>(), done = new HashSet<>();
        for (int i = 0; i < local.length(); i++) {
            JSONObject a = local.getJSONObject(i);
            String id = a.optString("id");
            ids.add(id);
            if (!sent.contains(id)) {
                String ok = rpc(c, "tv_action", new JSONObject().put("p_token", token).put("p_action", a)).trim();
                if (!ok.equals("true")) break;
                sent.add(id);
                queued.add(id);
            }
            if (!queued.contains(id) && feedAt > acked) done.add(id);
        }
        if (!done.isEmpty()) Actions.ack(c, profile, done);
        sent.retainAll(ids);
        sent.removeAll(done);
        sp(c).edit().putString("sent_" + h, new JSONArray(sent).toString()).apply();
    }

    // ----- Net --------------------------------------------------------------------------------------------------

    private static String rpc(Context c, String fn, JSONObject body) throws Exception {
        String base = sp(c).getString("url", URL);   // kan pege på en prøveserver (adb)
        HttpURLConnection h = (HttpURLConnection) new URL(base + "/rest/v1/rpc/" + fn).openConnection();
        try {
            h.setConnectTimeout(10000);
            h.setReadTimeout(15000);
            h.setRequestMethod("POST");
            h.setDoOutput(true);
            h.setRequestProperty("apikey", KEY);
            h.setRequestProperty("Authorization", "Bearer " + KEY);
            h.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = h.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            int code = h.getResponseCode();
            if (code / 100 != 2) throw new java.io.IOException("HTTP " + code);
            try (InputStream in = h.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                for (int n = in.read(buf); n >= 0; n = in.read(buf)) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } finally {
            h.disconnect();
        }
    }

    /** "2026-12-13T10:20:30.123456+00:00" → millisekunder; 0, hvis det ikke kan læses. */
    static long time(String s) {
        try { return java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli(); } catch (Exception e) { return 0; }
    }
}
