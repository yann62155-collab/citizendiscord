package fr.citizen.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Concours Discord en cours (config/citizendiscord/concours.json). */
public class ContestStore {

    public static class Contest {
        @SerializedName("titre") public String titre;
        @SerializedName("objectif") public int objectif;
        @SerializedName("salon") public String channelId;
        @SerializedName("message") public String messageId;
        @SerializedName("lance_par") public String startedBy;
        @SerializedName("lance_le") public String date;
        @SerializedName("scores") public Map<String, Integer> scores = new LinkedHashMap<>();

        /** Classement du plus haut au plus bas (à égalité, le premier arrivé reste devant). */
        public List<Map.Entry<String, Integer>> ranking() {
            List<Map.Entry<String, Integer>> list = new ArrayList<>(scores.entrySet());
            list.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            return list;
        }
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static Contest current;

    private static Path file() { return DiscordConfig.dir().resolve("concours.json"); }

    public static synchronized void load() {
        current = null;
        try {
            if (Files.exists(file())) {
                try (Reader r = Files.newBufferedReader(file(), StandardCharsets.UTF_8)) {
                    Contest c = GSON.fromJson(r, Contest.class);
                    if (c != null && c.titre != null) {
                        if (c.scores == null) c.scores = new LinkedHashMap<>();
                        current = c;
                    }
                }
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible de lire concours.json", e);
        }
    }

    public static synchronized void save() {
        try {
            Files.createDirectories(DiscordConfig.dir());
            if (current == null) {
                Files.deleteIfExists(file());
                return;
            }
            try (Writer w = Files.newBufferedWriter(file(), StandardCharsets.UTF_8)) {
                GSON.toJson(current, w);
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible d'écrire concours.json", e);
        }
    }

    public static synchronized Contest current() { return current; }

    public static synchronized Contest start(String titre, int objectif, String channelId, String startedBy) {
        Contest c = new Contest();
        c.titre = titre;
        c.objectif = Math.max(0, objectif);
        c.channelId = channelId;
        c.startedBy = startedBy;
        c.date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"));
        current = c;
        save();
        return c;
    }

    /** @return le nouveau total du membre */
    public static synchronized int addPoints(String memberId, int points) {
        if (current == null) return 0;
        int total = Math.max(0, current.scores.getOrDefault(memberId, 0) + points);
        current.scores.put(memberId, total);
        save();
        return total;
    }

    public static synchronized void setMessage(String messageId) {
        if (current == null) return;
        current.messageId = messageId;
        save();
    }

    /** Termine le concours et le renvoie (null s'il n'y en avait pas). */
    public static synchronized Contest end() {
        Contest c = current;
        current = null;
        save();
        return c;
    }
}
