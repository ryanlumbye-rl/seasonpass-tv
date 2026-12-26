package dk.seasonpass.tvhome;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Feed version 2 (Sync til fjernsyn, 25-10-2026): telefonen sender hver aktiv serie med dens usete,
 * udkomne afsnit (ready) og de kommende (upcoming) med udgivelsestid. Her regnes rækkerne ud efter
 * uret, så et afsnit rykker fra "Kommer snart" til "Næste afsnit", når det udkommer, også uden at
 * telefonen er åben. Resultatet har samme form som version 1, så skærmen ikke skal kende forskel.
 */
final class Feed {

    private Feed() { }

    /** Tjeneste (SeasonPass' ServiceKey) → appen på fjernsynet, der viser den. */
    static final Map<String, String> APP = new HashMap<>();
    static {
        APP.put("tv2", "dk.tv2.tv2playtv");
        APP.put("netflix", "com.netflix.ninja");
        APP.put("apple", "com.apple.atve.androidtv.appletv");
        APP.put("prime", "com.amazon.amazonvideo.livingroom");
        APP.put("disney", "com.disney.disneyplus");
        APP.put("hbo", "com.wbd.stream");
        APP.put("viaplay", "com.viaplay.android");
        APP.put("drtv", "dk.dr.tvplayer");
    }

    /**
     * Billed-rettelser, kun på fjernsynet (25-10-2026). Telefonen sender seriens tekstfri
     * baggrundsbillede; for danske serier er det ofte et gammelt billede, mens appen viser årets
     * danske plakat. Her står den liggende udgave af den plakat. Nøglen er seriens id fra feeden.
     */
    static final Map<String, String> IMAGE = new HashMap<>();
    static {
        // Robinson Ekspeditionen: årets plakat (værten i solnedgang), ikke gruppebilledet fra en gammel sæson.
        IMAGE.put("tvmaze:24921", "https://image.tmdb.org/t/p/w1280/vLBXHFQNVZZK4gyikZsCmMDGJSD.jpg");
    }

    static final TimeZone CPH = TimeZone.getTimeZone("Europe/Copenhagen");
    static final Locale DA = new Locale("da", "DK");
    private static final long DAY = 86400000L;

    /**
     * Som derive(v2, now), men afsnit, der er sat som set på fjernsynet og venter på telefonen (kø-handlingen "episodeSeen"), er
     * allerede væk: svaret på "Så du hele ...?" skal virke med det samme, ikke først når telefonen har sendt en ny feed.
     */
    static JSONObject derive(android.content.Context c, JSONObject v2, long now) throws Exception {
        java.util.Set<String> seen = new java.util.HashSet<>();
        JSONArray queue = Actions.all(c);
        for (int i = 0; i < queue.length(); i++) {
            JSONObject a = queue.optJSONObject(i);
            if (a != null && "episodeSeen".equals(a.optString("kind"))) seen.add(a.optString("show") + "|" + a.optInt("s") + "|" + a.optInt("n"));
        }
        return derive(v2, now, seen);
    }

    static JSONObject derive(JSONObject v2, long now) throws Exception {
        return derive(v2, now, java.util.Collections.<String>emptySet());
    }

    /** Version 2 → version 1-formen (hero, next, soon), regnet ud for tidspunktet `now`. */
    private static JSONObject derive(JSONObject v2, long now, java.util.Set<String> seen) throws Exception {
        Strings tx = new Strings(v2);   // telefonens sprog (dansk, hvis den ikke sender et)
        JSONArray shows = v2.optJSONArray("shows");
        List<JSONObject[]> ready = new ArrayList<>();   // {show, første klare afsnit}
        List<Long> readyKey = new ArrayList<>();
        List<Object[]> soon = new ArrayList<>();        // {show, afsnit, ms}
        Map<String, JSONObject> heroInfo = new HashMap<>();
        for (int i = 0; shows != null && i < shows.length(); i++) {
            JSONObject s = shows.getJSONObject(i);
            List<JSONObject> have = new ArrayList<>();
            JSONArray r = s.optJSONArray("ready");
            for (int k = 0; r != null && k < r.length(); k++) if (!isSeen(seen, s, r.getJSONObject(k))) have.add(r.getJSONObject(k));
            JSONObject nextUp = null;
            JSONArray u = s.optJSONArray("upcoming");
            for (int k = 0; u != null && k < u.length(); k++) {
                JSONObject e = u.getJSONObject(k);
                if (isSeen(seen, s, e)) continue;
                if (e.optLong("ms") <= now) have.add(e);        // udkommet siden telefonen sendte
                else if (nextUp == null) nextUp = e;
            }
            if (!have.isEmpty()) {
                JSONObject card = card(s);
                JSONObject first = have.get(0);
                card.put("episode", ep(first));
                link(card, first);
                card.put("episodeName", first.optString("name", ""));
                card.put("count", have.size());
                ready.add(new JSONObject[]{card, first});
                readyKey.add(first.optLong("ms"));
                JSONObject h = card(s);
                h.put("season", tx.t("progress.season", "s", first.optInt("s")));
                h.put("line", tx.t("tvhome.ready", "ep", ep(first)));
                link(h, first);
                h.put("overview", s.optString("overview", ""));
                heroInfo.put(s.optString("id"), h);
            }
            if (nextUp != null) {
                JSONObject card = card(s);
                card.put("episode", ep(nextUp));
                card.put("when", whenText(tx, nextUp.optLong("ms"), nextUp.optBoolean("timeKnown"), now));
                soon.add(new Object[]{card, nextUp, nextUp.optLong("ms")});
                if (!heroInfo.containsKey(s.optString("id"))) {
                    JSONObject h = card(s);
                    h.put("season", tx.t("progress.season", "s", nextUp.optInt("s")));
                    h.put("line", whenText(tx, nextUp.optLong("ms"), nextUp.optBoolean("timeKnown"), now));
                    h.put("overview", s.optString("overview", ""));
                    heroInfo.put(s.optString("id"), h);
                }
            }
        }
        // Samme rækkefølge som telefonens forside (src/app/(tabs)/index.tsx): Næste afsnit efter det første
        // usete afsnits udgivelse, nyeste først; Kommer snart efter næste afsnit, tidligste først. Sorteringen
        // er stabil, så serier med samme tidspunkt står i telefonens rækkefølge, som de også gør der.
        Integer[] order = new Integer[ready.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> Long.compare(readyKey.get(b), readyKey.get(a)));
        JSONArray next = new JSONArray();
        JSONArray hero = new JSONArray();
        for (Integer i : order) {
            JSONObject c = ready.get(i)[0];
            next.put(c);
            if (hero.length() < 5) hero.put(heroInfo.get(c.optString("id")));
        }
        soon.sort((a, b) -> Long.compare((Long) a[2], (Long) b[2]));
        JSONArray soonArr = new JSONArray();
        for (Object[] o : soon) {
            soonArr.put(o[0]);
            if (hero.length() < 5 && ready.isEmpty()) hero.put(heroInfo.get(((JSONObject) o[0]).optString("id")));
        }
        JSONObject out = new JSONObject();
        out.put("version", 1);
        out.put("hero", hero);
        out.put("next", next);
        out.put("soon", soonArr);
        // Serier på pause (feed version 2 med "paused"): telefonen sender dem i sin egen rækkefølge.
        JSONArray pausedArr = new JSONArray();
        JSONArray p = v2.optJSONArray("paused");
        for (int i = 0; p != null && i < p.length(); i++) {
            JSONObject s = p.getJSONObject(i);
            JSONObject c = card(s);
            JSONArray r = s.optJSONArray("ready");
            c.put("count", r == null ? 0 : r.length());
            if (r != null && r.length() > 0) link(c, r.getJSONObject(0));
            pausedArr.put(c);
        }
        out.put("paused", pausedArr);
        // Opdag serier (valgfri): telefonen sender færdige forslag; tv'et viser dem, som de er.
        JSONArray discoverArr = new JSONArray();
        JSONArray d = v2.optJSONArray("discover");
        for (int i = 0; d != null && i < d.length(); i++) {
            JSONObject s = d.getJSONObject(i);
            JSONObject c = card(s);
            // Androids optString giver teksten "null" for JSON null; telefonen sender null uden beskrivelse.
            c.put("discover", true);
            c.put("overview", s.isNull("overview") ? "" : s.optString("overview", ""));
            c.put("because", s.isNull("because") ? "" : s.optString("because", ""));
            discoverArr.put(c);
        }
        out.put("discover", discoverArr);
        if (v2.optJSONArray("top") != null) out.put("top", v2.optJSONArray("top"));
        if (v2.optJSONArray("wanted") != null) out.put("wanted", v2.optJSONArray("wanted"));
        return out;
    }

    private static boolean isSeen(java.util.Set<String> seen, JSONObject show, JSONObject e) {
        return !seen.isEmpty() && !e.isNull("n") && seen.contains(show.optString("id") + "|" + e.optInt("s") + "|" + e.optInt("n"));
    }

    /** Afsnittets link (telefonens felt "link"), hvis det er en gyldig adresse på en kendt tjeneste (Links.ok); ellers intet. */
    private static void link(JSONObject card, JSONObject episode) throws Exception {
        String l = episode.isNull("link") ? "" : episode.optString("link", "");
        if (Links.ok(l)) card.put("link", l);
    }

    private static JSONObject card(JSONObject s) throws Exception {
        JSONObject c = new JSONObject();
        c.put("id", s.optString("id"));
        c.put("title", s.optString("title"));
        c.put("service", s.optString("service"));
        String app = APP.get(s.optString("host"));
        c.put("app", app == null ? JSONObject.NULL : app);
        c.put("image", image(s));
        return c;
    }

    /** Seriens billede: en rettelse fra IMAGE, ellers det, telefonen sendte. */
    static String image(JSONObject s) {
        String fix = IMAGE.get(s.optString("id"));
        return fix != null ? fix : s.optString("image", "");
    }

    private static String ep(JSONObject e) {
        return "S" + e.optInt("s") + " E" + (e.has("n") && !e.isNull("n") ? e.optInt("n") : "?");
    }

    /** Samme tekster som SeasonPass' whenText (src/time.ts), på telefonens sprog og i dens tidszone. */
    static String whenText(Strings tx, long ms, boolean timeKnown, long now) {
        int d = dayDiff(tx.tz, now, ms);
        String clock = timeKnown ? tx.date("Hm", ms, tx.tz).replace('.', ':') : null;
        if (ms <= now && timeKnown) return tx.t("time.readyNow");
        String day;
        if (d == 0) day = tx.t("time.today");
        else if (d == 1) day = tx.t("time.tomorrow");
        else if (d > 1 && d < 7) {
            String w = tx.date("EEEE", ms, tx.tz);
            day = w.isEmpty() ? w : w.substring(0, w.offsetByCodePoints(0, 1)).toUpperCase(tx.locale) + w.substring(w.offsetByCodePoints(0, 1));
        } else day = tx.date("dMMM", ms, tx.tz);
        return clock == null ? day : tx.t("time.withTime", "day", day, "time", clock);
    }

    private static int dayDiff(TimeZone tz, long from, long to) {
        return Math.round((startOfDay(tz, to) - startOfDay(tz, from)) / (float) DAY);
    }

    private static long startOfDay(TimeZone tz, long ms) {
        Calendar c = Calendar.getInstance(tz);
        c.setTimeInMillis(ms);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }
}
