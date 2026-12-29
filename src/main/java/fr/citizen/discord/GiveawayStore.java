package fr.citizen.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Giveaways Discord en cours (config/citizendiscord/giveaways.json). */
public final class GiveawayStore {

    public static class Giveaway {
        @SerializedName("message") public String messageId;
        @SerializedName("salon") public String channelId;
        @SerializedName("lot") public String lot;
        @SerializedName("gagnants") public int winners = 1;
        @SerializedName("fin") public long endAt;
        @SerializedName("lance_par") public String startedBy;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static List<Giveaway> list = new ArrayList<>();

    private GiveawayStore() {}

    private static Path file() { return DiscordConfig.dir().resolve("giveaways.json"); }

    public static synchronized void load() {
        list = new ArrayList<>();
        try {
            if (Files.exists(file())) {
                try (Reader r = Files.newBufferedReader(file(), StandardCharsets.UTF_8)) {
                    List<Giveaway> l = GSON.fromJson(r, new TypeToken<List<Giveaway>>() {}.getType());
                    if (l != null) list = new ArrayList<>(l);
                }
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible de lire giveaways.json", e);
        }
    }

    private static void save() {
        try {
            Files.createDirectories(DiscordConfig.dir());
            try (Writer w = Files.newBufferedWriter(file(), StandardCharsets.UTF_8)) { GSON.toJson(list, w); }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible d'écrire giveaways.json", e);
        }
    }

    public static synchronized List<Giveaway> all() { return new ArrayList<>(list); }

    public static synchronized void add(Giveaway g) { list.add(g); save(); }

    /** Retire le giveaway et le renvoie (null s'il était déjà terminé). */
    public static synchronized Giveaway remove(String messageId) {
        for (Giveaway g : list) {
            if (g.messageId.equals(messageId)) { list.remove(g); save(); return g; }
        }
        return null;
    }
}
