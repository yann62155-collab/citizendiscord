package fr.citizen.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Liens de parrainage Discord (config/citizendiscord/parrainage.json). */
public final class ReferralStore {

    public static class Data {
        /** membre → code de son invitation personnelle */
        @SerializedName("liens") public Map<String, String> links = new LinkedHashMap<>();
        /** membre invité → parrain */
        @SerializedName("invites") public Map<String, String> invited = new LinkedHashMap<>();
        /** membres invités qui ont quitté le Discord */
        @SerializedName("partis") public Map<String, Boolean> left = new LinkedHashMap<>();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static Data data = new Data();

    private ReferralStore() {}

    private static Path file() { return DiscordConfig.dir().resolve("parrainage.json"); }

    public static synchronized void load() {
        data = new Data();
        try {
            if (Files.exists(file())) {
                try (Reader r = Files.newBufferedReader(file(), StandardCharsets.UTF_8)) {
                    Data d = GSON.fromJson(r, Data.class);
                    if (d != null) {
                        if (d.links == null) d.links = new LinkedHashMap<>();
                        if (d.invited == null) d.invited = new LinkedHashMap<>();
                        if (d.left == null) d.left = new LinkedHashMap<>();
                        data = d;
                    }
                }
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible de lire parrainage.json", e);
        }
    }

    private static void save() {
        try {
            Files.createDirectories(DiscordConfig.dir());
            try (Writer w = Files.newBufferedWriter(file(), StandardCharsets.UTF_8)) { GSON.toJson(data, w); }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible d'écrire parrainage.json", e);
        }
    }

    public static synchronized String codeOf(String memberId) { return data.links.get(memberId); }

    public static synchronized void setCode(String memberId, String code) {
        data.links.put(memberId, code);
        save();
    }

    /** Propriétaire d'un code d'invitation, ou null. */
    public static synchronized String ownerOf(String code) {
        for (Map.Entry<String, String> e : data.links.entrySet()) if (e.getValue().equals(code)) return e.getKey();
        return null;
    }

    public static synchronized Map<String, String> allCodes() { return new LinkedHashMap<>(data.links); }

    /** Un membre n'est compté qu'une fois, pour le premier parrain. @return false s'il était déjà compté */
    public static synchronized boolean credit(String sponsorId, String newMemberId) {
        if (sponsorId.equals(newMemberId)) return false;
        if (data.invited.containsKey(newMemberId)) {
            if (data.left.remove(newMemberId) != null) save(); // revenu sur le Discord
            return false;
        }
        data.invited.put(newMemberId, sponsorId);
        save();
        return true;
    }

    public static synchronized void markLeft(String memberId) {
        if (data.invited.containsKey(memberId) && data.left.put(memberId, true) == null) save();
    }

    /** {total, encore présents} */
    public static synchronized int[] counts(String sponsorId) {
        int total = 0, here = 0;
        for (Map.Entry<String, String> e : data.invited.entrySet()) {
            if (!e.getValue().equals(sponsorId)) continue;
            total++;
            if (!data.left.containsKey(e.getKey())) here++;
        }
        return new int[]{total, here};
    }
}
