package fr.citizen.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Chat vocal de proximité par Discord (joueurs PC et console).
 * <p>
 * Chaque joueur a son salon vocal privé dans la catégorie « Chat de proximité ».
 * Quand des joueurs se rapprochent en jeu, le bot les réunit dans le même salon ;
 * quand ils s'éloignent, chacun retourne dans le sien. La voix passe entièrement par Discord.
 * <p>
 * Pour entrer : rejoindre le salon d'accueil, ou cliquer sur « Créer un chat vocal ».
 */
public final class ProximityVoice {

    private static final long VIEW = 1L << 10, SEND = 1L << 11, CONNECT = 1L << 20, SPEAK = 1L << 21,
            MOVE = 1L << 24, MANAGE = 1L << 4, VAD = 1L << 25;
    public static final String BUTTON_ID = "citizen_vocal_creer";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    /** Position d'un joueur en jeu (prise sur le fil du serveur). */
    public record Pos(String pseudo, String dimension, double x, double y, double z) {
    }

    private static final class State {
        String categorie, accueil, salonTexte, message;
        Map<String, String> salons = new LinkedHashMap<>(); // membre Discord -> son salon privé
    }

    private final DiscordBot bot;
    private final DiscordConfig cfg;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "CitizenDiscord-Vocal");
        t.setDaemon(true);
        return t;
    });
    private State state = new State();
    /** Membre -> salon vocal où il se trouve (tout le Discord). */
    private final Map<String, String> voice = new ConcurrentHashMap<>();
    /** Salon privé -> membres invités en plus du propriétaire. */
    private final Map<String, Set<String>> invited = new HashMap<>();
    private final Map<String, Long> emptySince = new HashMap<>();
    private final Set<String> warnedUnlinked = new HashSet<>();
    private volatile boolean ready;
    /** Pont vocal (bots Citizen Voix), s'il est configuré : ses bots ne sont pas des joueurs. */
    volatile VoiceRelay relay;
    private volatile String botUserId;

    ProximityVoice(DiscordBot bot, DiscordConfig cfg) {
        this.bot = bot;
        this.cfg = cfg;
    }

    public boolean ready() {
        return ready;
    }

    private Path file() {
        return DiscordConfig.dir().resolve("vocal.json");
    }

    // ------------------------------------------------------------------ installation

    /** Au démarrage du bot : retrouve ou crée la catégorie, le salon d'accueil et le bouton. */
    void setup(String botId) {
        this.botUserId = botId;
        exec.execute(() -> {
            try {
                load();
                String g = cfg.idServeurDiscord;
                JsonArray channels = bot.rest("GET", "/guilds/" + g + "/channels", null).getAsJsonArray();
                Map<String, JsonObject> byId = new HashMap<>();
                for (JsonElement e : channels) byId.put(e.getAsJsonObject().get("id").getAsString(), e.getAsJsonObject());

                if (state.categorie == null || !byId.containsKey(state.categorie)) {
                    state.categorie = findByName(channels, 4, cfg.vocalCategorie, null);
                    if (state.categorie == null) state.categorie = create(4, cfg.vocalCategorie, null, new JsonArray());
                }
                if (state.accueil == null || !byId.containsKey(state.accueil)) {
                    state.accueil = findByName(channels, 2, cfg.vocalSalonAccueil, state.categorie);
                    if (state.accueil == null) {
                        JsonArray ow = new JsonArray();
                        ow.add(overwrite(g, 0, VIEW | CONNECT, SPEAK)); // on y passe sans parler : le bot t'emmène dans ton salon
                        ow.add(overwrite(botId, 1, VIEW | CONNECT | MOVE | MANAGE, 0));
                        state.accueil = create(2, cfg.vocalSalonAccueil, state.categorie, ow);
                    }
                }
                if (state.salonTexte == null || !byId.containsKey(state.salonTexte)) {
                    state.salonTexte = findByName(channels, 0, cfg.vocalSalonTexte, state.categorie);
                    if (state.salonTexte == null) {
                        JsonArray ow = new JsonArray();
                        ow.add(overwrite(g, 0, VIEW, SEND));
                        ow.add(overwrite(botId, 1, VIEW | SEND, 0));
                        state.salonTexte = create(0, cfg.vocalSalonTexte, state.categorie, ow);
                    }
                    state.message = null;
                }
                if (state.message == null) state.message = postButton();

                // salons privés oubliés (redémarrage) : retrouvés par leur nom, vides supprimés plus tard
                state.salons.values().removeIf(id -> !byId.containsKey(id));
                save();
                ready = true;
                CitizenDiscord.LOGGER.info("[CitizenDiscord] Chat de proximité Discord prêt ({} salons privés).", state.salons.size());
            } catch (Exception e) {
                ready = false;
                bot.log("⚠️ Chat de proximité : installation impossible (le bot a-t-il les permissions **Gérer les salons** et **Déplacer des membres** ?) — " + e.getMessage());
            }
        });
    }

    private String postButton() throws Exception {
        JsonObject button = new JsonObject();
        button.addProperty("type", 2);
        button.addProperty("style", 3);
        button.addProperty("label", "Créer un chat vocal");
        JsonObject emoji = new JsonObject();
        emoji.addProperty("name", "🎙️");
        button.add("emoji", emoji);
        button.addProperty("custom_id", BUTTON_ID);
        JsonObject row = new JsonObject();
        row.addProperty("type", 1);
        JsonArray comps = new JsonArray();
        comps.add(button);
        row.add("components", comps);
        JsonArray rows = new JsonArray();
        rows.add(row);
        JsonObject body = new JsonObject();
        body.addProperty("content", cfg.vocalMessageBouton);
        body.add("components", rows);
        return bot.rest("POST", "/channels/" + state.salonTexte + "/messages", body).getAsJsonObject().get("id").getAsString();
    }

    // ------------------------------------------------------------------ événements Discord

    /** Salons vocaux déjà occupés au démarrage (GUILD_CREATE). */
    void initialVoiceStates(JsonArray states) {
        for (JsonElement e : states) {
            JsonObject s = e.getAsJsonObject();
            String user = DiscordBot.str(s, "user_id");
            String ch = DiscordBot.str(s, "channel_id");
            if (user != null && ch != null) voice.put(user, ch);
        }
    }

    void onVoiceState(JsonObject s) {
        String user = DiscordBot.str(s, "user_id");
        if (user == null || user.equals(botUserId)) return;
        VoiceRelay r = relay;
        if (r != null && r.botUserIds().contains(user)) return;
        String ch = DiscordBot.str(s, "channel_id");
        if (ch == null) voice.remove(user);
        else voice.put(user, ch);
        if (ready && ch != null && ch.equals(state.accueil)) exec.execute(() -> enter(user, null));
    }

    /** Bouton « Créer un chat vocal » cliqué. */
    void onButton(JsonObject interaction, String user) {
        exec.execute(() -> enter(user, interaction));
    }

    /** Donne au membre son salon privé et l'y emmène s'il est déjà en vocal. */
    private void enter(String user, JsonObject interaction) {
        try {
            if (!ready) {
                answer(interaction, "⏳ Le chat de proximité démarre, réessaie dans un instant.");
                return;
            }
            if (WhitelistStore.pseudosOf(user).isEmpty() && WhitelistStore.link(user) == null) {
                String msg = "❌ Ton compte Discord n'est lié à aucun pseudo Minecraft. Tape `/pseudo` d'abord, puis reviens ici.";
                if (interaction != null) answer(interaction, msg);
                else if (warnedUnlinked.add(user)) bot.sendPrivatePublic(user, msg);
                return;
            }
            String channel = ownChannel(user);
            if (voice.containsKey(user)) {
                move(user, channel);
                answer(interaction, "✅ Tu es dans ton chat vocal <#" + channel + ">. Les joueurs proches de toi en jeu te rejoindront automatiquement.");
            } else {
                answer(interaction, "✅ Ton chat vocal privé est prêt : <#" + channel + ">. Clique dessus pour le rejoindre, puis lance le jeu : "
                        + "les joueurs proches de toi te rejoindront automatiquement.");
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Chat vocal : {}", e.getMessage());
            answer(interaction, "❌ Impossible de créer ton chat vocal, réessaie dans un instant.");
        }
    }

    private void answer(JsonObject interaction, String text) {
        if (interaction == null) return;
        try {
            JsonObject data = new JsonObject();
            data.addProperty("content", text);
            data.addProperty("flags", 64);
            JsonObject body = new JsonObject();
            body.addProperty("type", 4);
            body.add("data", data);
            bot.rest("POST", "/interactions/" + DiscordBot.str(interaction, "id") + "/" + DiscordBot.str(interaction, "token") + "/callback", body);
        } catch (Exception ignored) {
        }
    }

    // ------------------------------------------------------------------ proximité

    /** Toutes les 2 secondes, avec la position des joueurs en jeu. */
    public void update(List<Pos> players) {
        if (!ready) return;
        exec.execute(() -> {
            try {
                tick(players);
            } catch (Exception e) {
                CitizenDiscord.LOGGER.warn("[CitizenDiscord] Chat de proximité : {}", e.getMessage());
            }
        });
    }

    private void tick(List<Pos> players) throws Exception {
        Set<String> privateChannels = new HashSet<>(state.salons.values());
        // membres présents dans un salon privé de proximité
        List<String> participants = new ArrayList<>();
        for (Map.Entry<String, String> v : voice.entrySet()) {
            if (privateChannels.contains(v.getValue())) participants.add(v.getKey());
        }
        Map<String, Pos> pos = new HashMap<>();
        for (Pos p : players) {
            String owner = WhitelistStore.ownerOf(p.pseudo());
            if (owner != null) pos.put(owner, p);
        }

        // groupes : ensemble à moins de « distance », séparés au-delà de « distance_separation »
        double join = cfg.vocalDistance, split = Math.max(cfg.vocalDistance, cfg.vocalDistanceSeparation);
        Map<String, String> parent = new HashMap<>();
        for (String u : participants) parent.put(u, u);
        for (int i = 0; i < participants.size(); i++) {
            for (int j = i + 1; j < participants.size(); j++) {
                String a = participants.get(i), b = participants.get(j);
                Pos pa = pos.get(a), pb = pos.get(b);
                if (pa == null || pb == null || !pa.dimension().equals(pb.dimension())) continue;
                double d = Math.sqrt(Math.pow(pa.x() - pb.x(), 2) + Math.pow(pa.y() - pb.y(), 2) + Math.pow(pa.z() - pb.z(), 2));
                boolean together = Objects.equals(voice.get(a), voice.get(b));
                if (d <= join || (together && d <= split)) union(parent, a, b);
            }
        }
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String u : participants) groups.computeIfAbsent(find(parent, u), k -> new ArrayList<>()).add(u);

        Map<String, String> owners = new HashMap<>();
        state.salons.forEach((u, ch) -> owners.put(ch, u));
        for (List<String> group : groups.values()) {
            String target;
            if (group.size() == 1) {
                target = ownChannel(group.get(0));
            } else {
                // le salon d'un membre du groupe qui contient déjà le plus de monde
                Map<String, Integer> count = new HashMap<>();
                for (String u : group) {
                    String ch = voice.get(u);
                    if (ch != null && group.contains(owners.get(ch))) count.merge(ch, 1, Integer::sum);
                }
                target = count.entrySet().stream().max(Map.Entry.<String, Integer>comparingByValue()
                        .thenComparing(Map.Entry::getKey, Comparator.reverseOrder())).map(Map.Entry::getKey).orElse(null);
                if (target == null) target = ownChannel(group.get(0));
            }
            for (String u : group) {
                if (!target.equals(voice.get(u))) move(u, target);
            }
        }

        // invitations devenues inutiles retirées, salons privés vides depuis longtemps supprimés
        Map<String, Set<String>> present = new HashMap<>();
        voice.forEach((u, ch) -> present.computeIfAbsent(ch, k -> new HashSet<>()).add(u));
        for (Map.Entry<String, Set<String>> inv : invited.entrySet()) {
            Set<String> here = present.getOrDefault(inv.getKey(), Set.of());
            for (String u : new ArrayList<>(inv.getValue())) {
                if (!here.contains(u)) {
                    try {
                        bot.rest("DELETE", "/channels/" + inv.getKey() + "/permissions/" + u, null);
                    } catch (Exception ignored) {
                    }
                    inv.getValue().remove(u);
                }
            }
        }
        long now = System.currentTimeMillis();
        boolean changed = false;
        for (Iterator<Map.Entry<String, String>> it = state.salons.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, String> e = it.next();
            if (present.containsKey(e.getValue())) {
                emptySince.remove(e.getValue());
                continue;
            }
            long since = emptySince.computeIfAbsent(e.getValue(), k -> now);
            if (now - since > cfg.vocalSuppressionSecondes * 1000L) {
                try {
                    bot.rest("DELETE", "/channels/" + e.getValue(), null);
                } catch (Exception ignored) {
                }
                emptySince.remove(e.getValue());
                invited.remove(e.getValue());
                it.remove();
                changed = true;
            }
        }
        if (changed) save();
    }

    /** Salon privé du membre (créé si besoin). */
    private String ownChannel(String user) throws Exception {
        String existing = state.salons.get(user);
        if (existing != null) return existing;
        String g = cfg.idServeurDiscord;
        JsonArray ow = new JsonArray();
        ow.add(overwrite(g, 0, 0, VIEW | CONNECT));
        ow.add(overwrite(user, 1, VIEW | CONNECT | SPEAK | VAD, 0));
        ow.add(overwrite(botUserId, 1, VIEW | CONNECT | MOVE | MANAGE, 0));
        String name = "🔊 " + displayName(user);
        String id = create(2, name, state.categorie, ow);
        state.salons.put(user, id);
        save();
        return id;
    }

    private String displayName(String user) {
        List<String> pseudos = WhitelistStore.pseudosOf(user);
        if (!pseudos.isEmpty()) return pseudos.get(0);
        WhitelistStore.Link l = WhitelistStore.link(user);
        if (l != null) return l.java != null ? l.java : l.console != null ? l.console : "joueur";
        return "joueur";
    }

    /** Emmène un membre (déjà en vocal) dans un salon, en lui donnant le droit d'y entrer. */
    private void move(String user, String channel) throws Exception {
        if (!user.equals(ownerOf(channel))) {
            JsonObject body = new JsonObject();
            body.addProperty("type", 1);
            body.addProperty("allow", String.valueOf(VIEW | CONNECT | SPEAK | VAD));
            body.addProperty("deny", "0");
            bot.rest("PUT", "/channels/" + channel + "/permissions/" + user, body);
            invited.computeIfAbsent(channel, k -> new HashSet<>()).add(user);
        }
        JsonObject body = new JsonObject();
        body.addProperty("channel_id", channel);
        bot.rest("PATCH", "/guilds/" + cfg.idServeurDiscord + "/members/" + user, body);
        voice.put(user, channel);
    }

    private String ownerOf(String channel) {
        for (Map.Entry<String, String> e : state.salons.entrySet()) if (e.getValue().equals(channel)) return e.getKey();
        return null;
    }

    // ------------------------------------------------------------------ outils

    private String create(int type, String name, String parent, JsonArray overwrites) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("name", name);
        body.addProperty("type", type);
        if (parent != null) body.addProperty("parent_id", parent);
        if (!overwrites.isEmpty()) body.add("permission_overwrites", overwrites);
        return bot.rest("POST", "/guilds/" + cfg.idServeurDiscord + "/channels", body).getAsJsonObject().get("id").getAsString();
    }

    private static JsonObject overwrite(String id, int type, long allow, long deny) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("type", type);
        o.addProperty("allow", String.valueOf(allow));
        o.addProperty("deny", String.valueOf(deny));
        return o;
    }

    private static String findByName(JsonArray channels, int type, String name, String parent) {
        for (JsonElement e : channels) {
            JsonObject c = e.getAsJsonObject();
            if (c.get("type").getAsInt() == type && name.equalsIgnoreCase(DiscordBot.str(c, "name"))
                    && (parent == null || parent.equals(DiscordBot.str(c, "parent_id")))) {
                return c.get("id").getAsString();
            }
        }
        return null;
    }

    private static String find(Map<String, String> parent, String x) {
        while (!parent.get(x).equals(x)) {
            parent.put(x, parent.get(parent.get(x)));
            x = parent.get(x);
        }
        return x;
    }

    private static void union(Map<String, String> parent, String a, String b) {
        parent.put(find(parent, a), find(parent, b));
    }

    /** Salons privés occupés -> membres (humains) présents. */
    public Map<String, List<String>> humansByPrivateChannel(Set<String> exclude) {
        Set<String> privateChannels = new HashSet<>(state.salons.values());
        Map<String, List<String>> out = new HashMap<>();
        for (Map.Entry<String, String> v : voice.entrySet()) {
            if (privateChannels.contains(v.getValue()) && !exclude.contains(v.getKey())) {
                out.computeIfAbsent(v.getValue(), k -> new ArrayList<>()).add(v.getKey());
            }
        }
        return out;
    }

    /** Le membre est-il dans un salon de proximité (accueil compris) ? */
    public boolean inProximityVoice(String discordId) {
        String ch = voice.get(discordId);
        return ch != null && (state.salons.containsValue(ch) || ch.equals(state.accueil));
    }

    /** Autorise un bot vocal à entrer dans un salon privé. */
    void allowBot(String channel, String botId) {
        if (botId == null) return;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("type", 1);
            body.addProperty("allow", String.valueOf(VIEW | CONNECT | SPEAK));
            body.addProperty("deny", "0");
            bot.rest("PUT", "/channels/" + channel + "/permissions/" + botId, body);
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Pont vocal : accès au salon refusé ({})", e.getMessage());
        }
    }

    /** Lien vers le salon d'accueil (affiché en jeu). */
    public String lobbyLink() {
        return state.accueil == null ? null : "https://discord.com/channels/" + cfg.idServeurDiscord + "/" + state.accueil;
    }

    public boolean inVoice(String pseudo) {
        String owner = WhitelistStore.ownerOf(pseudo);
        if (owner == null) return false;
        String ch = voice.get(owner);
        return ch != null && (state.salons.containsValue(ch) || ch.equals(state.accueil));
    }

    private void load() {
        try {
            if (Files.exists(file())) {
                State s = GSON.fromJson(Files.readString(file(), StandardCharsets.UTF_8), State.class);
                if (s != null) {
                    if (s.salons == null) s.salons = new LinkedHashMap<>();
                    state = s;
                }
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] vocal.json illisible : {}", e.getMessage());
        }
    }

    private void save() {
        try {
            Files.createDirectories(DiscordConfig.dir());
            Files.writeString(file(), GSON.toJson(state), StandardCharsets.UTF_8);
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] vocal.json : {}", e.getMessage());
        }
    }

    void stop() {
        ready = false;
        exec.shutdownNow();
    }
}
