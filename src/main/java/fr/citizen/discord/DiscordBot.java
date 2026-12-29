package fr.citizen.discord;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bot Discord minimal, sans aucune librairie externe (HttpClient + WebSocket de Java 21, Gson de Minecraft).
 * - écoute les changements de rôles (GUILD_MEMBER_UPDATE) → rôle Aventurier = whitelist
 * - commande Discord /pseudo pour lier son pseudo PC ou son gamertag console
 * - synchronisation complète à chaque connexion du bot
 */
public class DiscordBot {

    private static final String API = "https://discord.com/api/v10";
    private static final String GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";
    private static final int INTENTS = 1 | 2 | 128 | 4096; // GUILDS | GUILD_MEMBERS | GUILD_VOICE_STATES | DIRECT_MESSAGES
    private static final int INTENT_PRESENCES = 256;   // statut « En live » des membres
    /** Retiré tout seul si Discord refuse la permission « Presence » du bot. */
    private volatile boolean presenceIntent = true;
    private static final Pattern MC_NAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final Pattern IN_BRACKETS = Pattern.compile("[\\[(]\\s*([A-Za-z0-9_]{3,16})\\s*[\\])]");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_]{3,16}");
    /** Pseudo Java ou gamertag console (espaces autorisés). */
    private static final Pattern ANY_NAME = Pattern.compile("^[A-Za-z0-9_ ]{3,20}$");

    private final DiscordConfig cfg;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "CitizenDiscord-Bot");
        t.setDaemon(true);
        return t;
    });

    /** Commandes Discord traitées à part : jamais bloquées par une synchro ou des messages privés. */
    private final ExecutorService interactions = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "CitizenDiscord-Commandes");
        t.setDaemon(true);
        return t;
    });

    /** Vérifications Twitch isolées du thread Gateway afin de ne jamais bloquer les heartbeats Discord. */
    private final ScheduledExecutorService twitchExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "CitizenDiscord-Twitch");
        t.setDaemon(true);
        return t;
    });
    private final TwitchService twitch;
    /** Cache de validation des identifiants pour ne pas interroger /users à chaque cycle. */
    private final Set<String> validatedTwitchLogins = ConcurrentHashMap.newKeySet();
    private final Set<String> invalidTwitchLogins = ConcurrentHashMap.newKeySet();
    /** Configuration Twitch en cours par MP, réservée au staff. */
    private final Map<String, Integer> twitchSetupSteps = new ConcurrentHashMap<>();
    /** Membres dont le rôle STREAMEUR vient d'être attribué par une commande staff. */
    private final Set<String> staffGrantedStreamers = ConcurrentHashMap.newKeySet();

    private final java.util.concurrent.atomic.AtomicInteger generation = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger scheduledGen = new java.util.concurrent.atomic.AtomicInteger(-1);
    private volatile String lastError = "aucune";
    private volatile boolean running;
    private volatile boolean connected;
    private volatile WebSocket ws;
    private volatile Integer seq;
    private volatile String roleId;
    private volatile String newRoleId;
    private volatile String appId;
    private volatile String botName = "?";
    private ScheduledFuture<?> heartbeat;
    /** Chat de proximité Discord (null si désactivé). */
    private volatile ProximityVoice proximity;

    public ProximityVoice proximity() { return proximity; }

    /** Pont vocal (bots Citizen Voix), null si aucun bot n'est configuré. */
    private volatile VoiceRelay relay;

    public VoiceRelay relay() { return relay; }
    /** Discord a répondu au dernier battement de cœur ? Sinon la connexion est morte : on se reconnecte. */
    private volatile boolean acked = true;
    private volatile long lastAttempt;
    private volatile long nextAttemptAt;
    private volatile boolean slashOk;
    private volatile Set<String> staffRoleIds = Set.of();
    private static final long PERM_ADMIN = 1L << 3;
    private static final long PERM_MANAGE_ROLES = 1L << 28;
    private CompletableFuture<?> sendChain = CompletableFuture.completedFuture(null);

    public DiscordBot(DiscordConfig cfg) {
        this.cfg = cfg;
        this.twitch = new TwitchService(cfg.twitchClientId, cfg.twitchClientSecret);
    }

    public boolean isConnected() { return connected; }
    public String roleId() { return roleId; }
    public String newRoleId() { return newRoleId; }
    public String botName() { return botName; }
    public String lastError() { return lastError; }
    public boolean slashOk() { return slashOk; }

    private void error(String msg) {
        lastError = msg;
        CitizenDiscord.LOGGER.warn("[CitizenDiscord] {}", msg);
    }

    // ------------------------------------------------------------------ cycle de vie

    public void start() {
        running = true;
        exec.execute(this::connect);
        // chien de garde : si le bot n'est pas connecté depuis trop longtemps et qu'aucun essai n'est prévu, on relance
        exec.scheduleWithFixedDelay(this::watchdog, 60, 60, TimeUnit.SECONDS);
        // resynchronisation régulière (rattrape les changements de rôles manqués pendant une coupure)
        exec.scheduleWithFixedDelay(() -> { if (connected) fullSync(); }, 30, 30, TimeUnit.MINUTES);
        int interval = Math.max(30, Math.min(300, cfg.twitchIntervalleVerificationSecondes));
        twitchExec.scheduleWithFixedDelay(this::pollTwitchSafely, 20, interval, TimeUnit.SECONDS);
    }

    public void stop() {
        running = false;
        connected = false;
        if (heartbeat != null) heartbeat.cancel(true);
        WebSocket w = ws;
        if (w != null) {
            try { w.sendClose(1000, "arret").orTimeout(3, TimeUnit.SECONDS).join(); } catch (Exception ignored) {}
        }
        exec.shutdownNow();
        interactions.shutdownNow();
        twitchExec.shutdownNow();
        if (relay != null) relay.stop();
        if (proximity != null) proximity.stop();
    }

    private void watchdog() {
        if (!running || connected) return;
        long now = System.currentTimeMillis();
        if (now - lastAttempt > 120_000 && now > nextAttemptAt + 60_000) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Bot toujours déconnecté : nouvelle tentative de connexion");
            connect();
        }
    }

    private void connect() {
        if (!running) return;
        lastAttempt = System.currentTimeMillis();
        nextAttemptAt = 0;
        int gen = generation.incrementAndGet();
        WebSocket old = ws;
        ws = null;
        if (old != null) old.abort(); // une seule connexion à la fois
        if (heartbeat != null) heartbeat.cancel(false);
        seq = null;
        try {
            if (roleId == null) {
                try { resolveRole(); }
                catch (Exception e) { error("Rôle non résolu (" + e.getMessage() + "), nouvel essai à la connexion"); }
            }
            // vérifie que Discord autorise encore des connexions aujourd'hui (limite de 1000 / 24 h)
            JsonElement gw = rest("GET", "/gateway/bot", null);
            if (gw != null && gw.isJsonObject() && gw.getAsJsonObject().has("session_start_limit")) {
                JsonObject lim = gw.getAsJsonObject().getAsJsonObject("session_start_limit");
                if (lim.get("remaining").getAsInt() <= 0) {
                    long waitMs = lim.get("reset_after").getAsLong();
                    error("Limite de connexions Discord atteinte : nouvel essai dans " + (waitMs / 60000 + 1) + " min");
                    scheduleReconnect(gen, (int) Math.min(Integer.MAX_VALUE, waitMs / 1000 + 5));
                    return;
                }
            }
            synchronized (this) { sendChain = CompletableFuture.completedFuture(null); }
            WebSocket w = http.newWebSocketBuilder().buildAsync(URI.create(GATEWAY), new Conn(gen)).get(20, TimeUnit.SECONDS);
            if (gen == generation.get()) ws = w; else w.abort();
            // sécurité : si Discord n'a pas validé la connexion (READY) en 45 s, on recommence proprement
            exec.schedule(() -> {
                if (running && gen == generation.get() && !connected) {
                    error("Discord n'a pas validé la connexion du bot, nouvel essai…");
                    WebSocket cur = ws;
                    if (cur != null) cur.abort();
                    scheduleReconnect(gen, 5);
                }
            }, 45, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            error("Connexion à Discord impossible (" + c + "), nouvel essai dans 30 s");
            scheduleReconnect(gen, 30);
        }
    }

    /** Programme UNE seule reconnexion par connexion perdue (évite les connexions en double). */
    private void scheduleReconnect(int gen, int seconds) {
        if (gen != generation.get()) return;            // vieille connexion : on ignore
        if (scheduledGen.getAndSet(gen) == gen) return; // déjà programmée
        connected = false;
        if (heartbeat != null) heartbeat.cancel(false);
        nextAttemptAt = System.currentTimeMillis() + seconds * 1000L;
        if (running && !exec.isShutdown()) exec.schedule(this::connect, seconds, TimeUnit.SECONDS);
    }

    private void resolveRole() throws Exception {
        JsonArray roles = null;
        if (cfg.idRole != null && !cfg.idRole.isBlank()) {
            roleId = cfg.idRole.trim();
        } else {
            roles = fetchRoles();
            roleId = findRole(roles, cfg.nomRole);
            if (roleId == null) throw new IllegalStateException("rôle « " + cfg.nomRole + " » introuvable sur le serveur Discord");
            CitizenDiscord.LOGGER.info("[CitizenDiscord] Rôle « {} » trouvé (id {})", cfg.nomRole, roleId);
        }
        if (cfg.roleNouveauxActif) {
            if (cfg.idRoleNouveaux != null && !cfg.idRoleNouveaux.isBlank()) {
                newRoleId = cfg.idRoleNouveaux.trim();
            } else {
                if (roles == null) roles = fetchRoles();
                newRoleId = findRole(roles, cfg.nomRoleNouveaux);
                if (newRoleId == null) CitizenDiscord.LOGGER.warn("[CitizenDiscord] Rôle des nouveaux « {} » introuvable : vérifie nom_role_nouveaux", cfg.nomRoleNouveaux);
                else CitizenDiscord.LOGGER.info("[CitizenDiscord] Rôle des nouveaux « {} » trouvé (id {})", cfg.nomRoleNouveaux, newRoleId);
            }
        }
    }

    private JsonArray fetchRoles() throws Exception {
        JsonElement e = rest("GET", "/guilds/" + cfg.idServeurDiscord + "/roles", null);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }

    // ------------------------------------------------------------------ roles de metier (Citizen Economy)

    private final Set<String> warnedRoles = ConcurrentHashMap.newKeySet();

    /**
     * Met les roles de metier des membres Discord en accord avec ce que Citizen Economy envoie.
     * Jamais de creation de role, jamais de role hors de la liste roles_metiers. @return le nombre de roles ajoutes ou retires
     */
    public int syncJobRoles(Map<String, Set<String>> jobsByDiscordId) {
        if (!running || !cfg.rolesMetiersActif || cfg.rolesMetiers == null || cfg.rolesMetiers.isEmpty()) return 0;
        Map<String, String> roleOfJob = new LinkedHashMap<>(); // metier -> id du role
        try {
            JsonArray roles = null;
            for (Map.Entry<String, String> e : cfg.rolesMetiers.entrySet()) {
                String v = e.getValue() == null ? "" : e.getValue().trim();
                if (v.matches("\\d{15,25}")) { roleOfJob.put(e.getKey(), v); continue; }
                if (roles == null) roles = fetchRoles();
                String id = findRole(roles, v);
                if (id == null) {
                    if (warnedRoles.add(v)) CitizenDiscord.LOGGER.warn("[CitizenDiscord] Rôle de métier « {} » introuvable sur le Discord : crée-le à la main (le bot n'en crée jamais)", v);
                } else roleOfJob.put(e.getKey(), id);
            }
        } catch (Exception e) {
            error("Rôles de métier : lecture des rôles impossible (" + e.getMessage() + ")");
            return 0;
        }
        if (roleOfJob.isEmpty()) return 0;
        int changes = 0;
        for (Map.Entry<String, Set<String>> m : jobsByDiscordId.entrySet()) {
            if (!running) break;
            String discordId = m.getKey();
            if (discordId == null || !discordId.matches("\\d{15,25}")) continue;
            JsonObject member = fetchMember(discordId);
            if (member == null || !member.has("roles")) continue; // plus sur le Discord
            Set<String> has = new HashSet<>();
            for (JsonElement r : member.getAsJsonArray("roles")) has.add(r.getAsString());
            for (Map.Entry<String, String> job : roleOfJob.entrySet()) {
                boolean should = m.getValue().contains(job.getKey());
                boolean is = has.contains(job.getValue());
                if (should == is) continue;
                try {
                    rest(should ? "PUT" : "DELETE", "/guilds/" + cfg.idServeurDiscord + "/members/" + discordId + "/roles/" + job.getValue(), null);
                    changes++;
                    Thread.sleep(150); // reste loin des limites de Discord
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return changes;
                } catch (Exception e) {
                    String err = e.getMessage() == null ? "" : e.getMessage();
                    if (err.contains("HTTP 403")) error("Rôle de métier non modifié : donne au bot « Gérer les rôles » et place son rôle AU-DESSUS des rôles de métier");
                    else CitizenDiscord.LOGGER.warn("[CitizenDiscord] Rôle de métier non modifié pour {} : {}", discordId, err);
                }
            }
        }
        if (changes > 0) log("🛠️ Rôles de métier mis à jour d'après les entreprises : **" + changes + "** changement(s).");
        return changes;
    }

    private static String findRole(JsonArray roles, String name) {
        if (name == null || name.isBlank()) return null;
        for (JsonElement r : roles) {
            JsonObject o = r.getAsJsonObject();
            if (o.get("name").getAsString().equalsIgnoreCase(name.trim())) return o.get("id").getAsString();
        }
        return null;
    }

    /** Donne le rôle des nouveaux à un membre qui vient d'arriver sur le Discord. */
    private void giveNewcomerRole(JsonObject member) {
        JsonObject user = member.getAsJsonObject("user");
        if (user == null || (user.has("bot") && user.get("bot").getAsBoolean())) return;
        if (!cfg.roleNouveauxActif || newRoleId == null) return;
        String id = user.get("id").getAsString();
        try {
            rest("PUT", "/guilds/" + cfg.idServeurDiscord + "/members/" + id + "/roles/" + newRoleId, null);
            log("👋 <@" + id + "> est arrivé sur le Discord : rôle **" + cfg.nomRoleNouveaux + "** donné.");
        } catch (Exception e) {
            String err = e.getMessage() == null ? "" : e.getMessage();
            if (err.contains("HTTP 403")) {
                log("⚠️ Impossible de donner le rôle **" + cfg.nomRoleNouveaux + "** à <@" + id + "> : donne au bot la permission "
                        + "« Gérer les rôles » et place son rôle AU-DESSUS de « " + cfg.nomRoleNouveaux + " » (Paramètres du serveur → Rôles).");
            } else {
                CitizenDiscord.LOGGER.warn("[CitizenDiscord] Rôle des nouveaux non donné : {}", err);
            }
        }
    }

    // ------------------------------------------------------------------ WebSocket

    /** Écouteur propre à UNE connexion : les messages d'une ancienne connexion sont ignorés. */
    private final class Conn implements WebSocket.Listener {
        private final int gen;
        private final StringBuilder buffer = new StringBuilder();

        Conn(int gen) { this.gen = gen; }

        private boolean current() { return gen == generation.get() && running; }

        @Override
        public void onOpen(WebSocket webSocket) {
            // on enregistre la connexion AVANT de lire le premier message (sinon l'identification part dans le vide)
            if (current()) ws = webSocket;
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String msg = buffer.toString();
                buffer.setLength(0);
                if (current()) {
                    try { handle(gen, JsonParser.parseString(msg).getAsJsonObject()); }
                    catch (Exception e) { CitizenDiscord.LOGGER.warn("[CitizenDiscord] Message Discord illisible", e); }
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int code, String reason) {
            if (!current()) return null;
            connected = false;
            if ((code == 4014 || code == 4013) && presenceIntent) {
                // la permission « Presence » n'est pas cochée : le reste du bot fonctionne sans
                presenceIntent = false;
                error("Lives Twitch : coche « PRESENCE INTENT » (portail développeur Discord → Bot) pour détecter les lives");
                log("⚠️ Pour annoncer les lives automatiquement, coche **PRESENCE INTENT** sur le portail développeur Discord (Bot → Privileged Gateway Intents), puis `/cdiscord reload` en jeu.");
                scheduleReconnect(gen, 1);
                return null;
            }
            String fatal = switch (code) {
                case 4004 -> "Token du bot refusé par Discord : vérifie token_bot puis /cdiscord reload";
                case 4013, 4014 -> "Intent refusé : active « SERVER MEMBERS INTENT » (portail développeur → Bot → Save) puis /cdiscord reload";
                case 4010, 4011, 4012 -> "Connexion refusée par Discord (code " + code + ")";
                default -> null;
            };
            if (fatal != null) {
                error(fatal + " (nouvel essai automatique dans 5 min)");
                scheduleReconnect(gen, 300);
                return null;
            }
            error("Connexion Discord fermée (code " + code + (reason == null || reason.isBlank() ? "" : " : " + reason) + "), reconnexion…");
            scheduleReconnect(gen, 5);
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable err) {
            if (!current()) return;
            error("Erreur de connexion Discord : " + err);
            scheduleReconnect(gen, 10);
        }
    }

    private synchronized void send(JsonObject payload) {
        WebSocket w = ws;
        if (w == null) return;
        String text = payload.toString();
        sendChain = sendChain.handle((a, b) -> null).thenCompose(v -> w.sendText(text, true));
    }

    private void handle(int gen, JsonObject msg) {
        int op = msg.get("op").getAsInt();
        if (msg.has("s") && !msg.get("s").isJsonNull()) seq = msg.get("s").getAsInt();
        switch (op) {
            case 10 -> { // HELLO
                long interval = msg.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                if (heartbeat != null) heartbeat.cancel(false);
                acked = true;
                heartbeat = exec.scheduleAtFixedRate(() -> heartbeatTick(gen), (long) (interval * Math.random()), interval, TimeUnit.MILLISECONDS);
                identify();
            }
            case 1 -> sendHeartbeat();
            case 11 -> acked = true; // HEARTBEAT ACK
            case 7, 9 -> { // RECONNECT / INVALID SESSION
                if (op == 9) error("Session Discord invalidée, reconnexion…");
                else CitizenDiscord.LOGGER.info("[CitizenDiscord] Discord demande une reconnexion (normal), reconnexion…");
                scheduleReconnect(gen, op == 9 ? 5 : 1);
            }
            case 0 -> dispatch(msg.get("t").getAsString(), msg.get("d"));
            default -> { }
        }
    }

    private void heartbeatTick(int gen) {
        if (gen != generation.get()) return;
        if (!acked) { // pas de réponse de Discord : connexion fantôme
            error("Discord ne répond plus, reconnexion…");
            WebSocket w = ws;
            if (w != null) w.abort();
            scheduleReconnect(gen, 1);
            return;
        }
        acked = false;
        sendHeartbeat();
    }

    private void sendHeartbeat() {
        JsonObject o = new JsonObject();
        o.addProperty("op", 1);
        if (seq == null) o.add("d", com.google.gson.JsonNull.INSTANCE); else o.addProperty("d", seq);
        send(o);
    }

    private void identify() {
        JsonObject props = new JsonObject();
        props.addProperty("os", "linux");
        props.addProperty("browser", "citizendiscord");
        props.addProperty("device", "citizendiscord");
        JsonObject d = new JsonObject();
        d.addProperty("token", cfg.tokenBot.trim());
        d.addProperty("intents", INTENTS | (presenceIntent ? INTENT_PRESENCES : 0));
        d.add("properties", props);
        JsonObject o = new JsonObject();
        o.addProperty("op", 2);
        o.add("d", d);
        send(o);
    }

    private void dispatch(String type, JsonElement d) {
        switch (type) {
            case "READY" -> {
                JsonObject o = d.getAsJsonObject();
                appId = o.getAsJsonObject("application").get("id").getAsString();
                botName = o.getAsJsonObject("user").get("username").getAsString();
                String botId = o.getAsJsonObject("user").get("id").getAsString();
                if (cfg.vocalActif && proximity == null) proximity = new ProximityVoice(this, cfg);
                if (proximity != null) proximity.setup(botId);
                if (proximity != null && relay == null && cfg.vocalBots != null) {
                    List<String> tokens = cfg.vocalBots.stream().map(String::trim).filter(x -> x.length() > 20).toList();
                    if (!tokens.isEmpty()) {
                        relay = new VoiceRelay(cfg, proximity, tokens);
                        proximity.relay = relay;
                        relay.start();
                    }
                }
                connected = true;
                lastError = "aucune";
                CitizenDiscord.LOGGER.info("[CitizenDiscord] Bot Discord connecté : {}", botName);
                exec.execute(() -> {
                    if (roleId == null) {
                        try { resolveRole(); } catch (Exception e) { error("Rôle introuvable : " + e.getMessage()); }
                    }
                    resolveStaffRoles();
                    refreshInvites();
                    scheduleGiveaways();
                    registerSlashCommandsWithRetry(generation.get(), 0);
                    fullSync();
                });
            }
            case "GUILD_MEMBER_UPDATE" -> {
                JsonObject o = d.getAsJsonObject();
                if (cfg.idServeurDiscord.equals(str(o, "guild_id"))) {
                    if (o.has("user")) checkedNonStreamers.remove(o.getAsJsonObject("user").get("id").getAsString());
                    exec.execute(() -> applyMember(o, true));
                }
            }
            case "GUILD_MEMBER_ADD" -> {
                JsonObject o = d.getAsJsonObject();
                if (cfg.idServeurDiscord.equals(str(o, "guild_id"))) exec.execute(() -> {
                    creditReferral(o);
                    giveNewcomerRole(o);
                    handleStreamerMember(o);
                });
            }
            case "GUILD_MEMBER_REMOVE" -> {
                JsonObject o = d.getAsJsonObject();
                if (cfg.idServeurDiscord.equals(str(o, "guild_id"))) {
                    String id = o.getAsJsonObject("user").get("id").getAsString();
                    exec.execute(() -> {
                        if (cfg.retirerSiQuitte) removeMember(id, "a quitté le Discord");
                        StreamerStore.remove(id);
                        StreamerStore.unmarkWelcomeSent(id);
                        ReferralStore.markLeft(id);
                    });
                }
            }
            case "PRESENCE_UPDATE" -> {
                JsonObject o = d.getAsJsonObject();
                if (cfg.idServeurDiscord.equals(str(o, "guild_id"))) exec.execute(() -> onPresence(o));
            }
            case "GUILD_CREATE" -> {
                JsonObject o = d.getAsJsonObject();
                if (cfg.idServeurDiscord.equals(str(o, "id")) && o.has("voice_states") && proximity != null) {
                    proximity.initialVoiceStates(o.getAsJsonArray("voice_states"));
                }
                if (cfg.idServeurDiscord.equals(str(o, "id")) && o.has("presences")) {
                    for (JsonElement e : o.getAsJsonArray("presences")) {
                        JsonObject pr = e.getAsJsonObject();
                        exec.execute(() -> onPresence(pr));
                    }
                }
            }
            case "VOICE_STATE_UPDATE" -> {
                JsonObject o = d.getAsJsonObject();
                if (cfg.idServeurDiscord.equals(str(o, "guild_id")) && proximity != null) proximity.onVoiceState(o);
            }
            case "INTERACTION_CREATE" -> {
                JsonObject o = d.getAsJsonObject();
                interactions.execute(() -> handleInteraction(o));
            }
            case "MESSAGE_CREATE" -> {
                JsonObject o = d.getAsJsonObject();
                if (!o.has("guild_id") || o.get("guild_id").isJsonNull()) interactions.execute(() -> handleStreamerPrivateMessage(o));
            }
            default -> { }
        }
    }

    // ------------------------------------------------------------------ logique whitelist

    /** Relit tous les membres du Discord (au démarrage / reconnexion / /cdiscord sync). */
    public void fullSync() {
        if (!isConnected()) return;
        if (roleId == null) { error("Synchronisation annulée : rôle « " + cfg.nomRole + " » introuvable"); return; }
        exec.execute(() -> {
            try {
                Set<String> withRole = new HashSet<>();
                String after = "0";
                while (true) {
                    JsonElement page = rest("GET", "/guilds/" + cfg.idServeurDiscord + "/members?limit=1000&after=" + after, null);
                    if (page == null || !page.isJsonArray() || page.getAsJsonArray().isEmpty()) break;
                    JsonArray arr = page.getAsJsonArray();
                    for (JsonElement m : arr) {
                        JsonObject mo = m.getAsJsonObject();
                        if (hasRole(mo)) withRole.add(mo.getAsJsonObject("user").get("id").getAsString());
                        applyMember(mo, false);
                        after = mo.getAsJsonObject("user").get("id").getAsString();
                    }
                    if (arr.size() < 1000) break;
                }
                if (cfg.retirerSiRoleRetire) {
                    for (String id : WhitelistStore.discordIds()) if (!withRole.contains(id)) removeMember(id, "n'a plus le rôle " + cfg.nomRole);
                }
                CitizenDiscord.LOGGER.info("[CitizenDiscord] Synchronisation terminée : {} membre(s) avec le rôle {}", withRole.size(), cfg.nomRole);
            } catch (Exception e) {
                CitizenDiscord.LOGGER.warn("[CitizenDiscord] Synchronisation impossible : {}", e.getMessage());
            }
        });
    }

    private boolean hasRole(JsonObject member) {
        if (roleId == null || !member.has("roles")) return false;
        for (JsonElement r : member.getAsJsonArray("roles")) if (roleId.equals(r.getAsString())) return true;
        return false;
    }

    private void applyMember(JsonObject member, boolean live) {
        JsonObject user = member.getAsJsonObject("user");
        if (user == null || (user.has("bot") && user.get("bot").getAsBoolean())) return;
        String id = user.get("id").getAsString();
        handleStreamerMember(member);
        if (roleId == null) return;

        if (!hasRole(member)) {
            WhitelistStore.unmarkWarned(id); // s'il récupère le rôle plus tard, il sera de nouveau prévenu
            if (live && cfg.retirerSiRoleRetire) removeMember(id, "n'a plus le rôle " + cfg.nomRole);
            return;
        }

        List<String> wanted = new ArrayList<>();
        WhitelistStore.Link link = WhitelistStore.link(id);
        if (link != null) {
            if (link.java != null) wanted.add(link.java);
            if (link.console != null) wanted.add(link.console);
        }
        if (wanted.isEmpty() && cfg.pseudoDepuisSurnom) {
            String guess = guessPseudo(str(member, "nick"));
            if (guess == null) guess = guessPseudo(str(user, "global_name"));
            if (guess != null) {
                String owner = WhitelistStore.ownerOf(guess);
                if (owner == null || owner.equals(id)) wanted.add(guess);
            }
        }
        if (wanted.isEmpty()) {
            // pseudo inconnu : on retire un éventuel pseudo deviné avant, et on prévient le joueur en privé (une seule fois)
            List<List<String>> res = WhitelistStore.syncDiscordMember(id, List.of());
            for (String r : res.get(1)) log("➖ **" + r + "** retiré de la whitelist (<@" + id + "> doit indiquer son pseudo avec /pseudo)");
            if (WhitelistStore.markWarned(id)) {
                boolean dm = sendPrivate(id, cfg.messagePriveRole);
                log("📜 <@" + id + "> a le rôle **" + cfg.nomRole + "** : en attente de son pseudo (/pseudo)"
                        + (dm ? ", message privé envoyé." : " — ses messages privés sont fermés, préviens-le sur le Discord."));
            }
            return;
        }
        List<List<String>> res = WhitelistStore.syncDiscordMember(id, wanted);
        for (String a : res.get(0)) log("✅ **" + a + "** ajouté à la whitelist (<@" + id + ">)");
        for (String r : res.get(1)) log("➖ **" + r + "** retiré de la whitelist (<@" + id + ">, pseudo changé)");
        CitizenDiscord.kickOnline(res.get(1));
    }

    private void removeMember(String discordId, String why) {
        List<List<String>> res = WhitelistStore.syncDiscordMember(discordId, List.of());
        for (String r : res.get(1)) log("❌ **" + r + "** retiré de la whitelist (<@" + discordId + "> " + why + ")");
        CitizenDiscord.kickOnline(res.get(1));
    }

    /** Devine le pseudo Minecraft depuis le surnom Discord : « Ishawakiii », « Jean (Ishawakiii) », « Ishawakiii | Roi »… */
    static String guessPseudo(String s) {
        if (s == null) return null;
        s = s.trim();
        if (MC_NAME.matcher(s).matches()) return s;
        Matcher b = IN_BRACKETS.matcher(s);
        if (b.find()) return b.group(1);
        Matcher t = TOKEN.matcher(s);
        return t.find() ? t.group() : null;
    }

    // ------------------------------------------------------------------ commande Discord /pseudo

    /** Crée les commandes Discord ; en cas d'échec, réessaie toutes les minutes tant que le bot est connecté. */
    private void registerSlashCommandsWithRetry(int gen, int attempt) {
        if (!running || gen != generation.get()) return;
        slashOk = registerSlashCommands();
        if (slashOk) {
            CitizenDiscord.LOGGER.info("[CitizenDiscord] Commandes Discord à jour (/pseudo, /pseudo-voir, /pseudo-retirer, /streameur, /twitch-ajouter, /concours, /points, /concours-fin)");
            return;
        }
        if (attempt == 2) log("⚠️ Impossible de créer les commandes Discord (/pseudo…). Réinvite le bot avec la permission **applications.commands**. Nouvel essai chaque minute.");
        exec.schedule(() -> registerSlashCommandsWithRetry(gen, attempt + 1), 60, TimeUnit.SECONDS);
    }

    private boolean registerSlashCommands() {
        if (appId == null) return false;
        try {
            JsonArray all = new JsonArray();

            // /pseudo : joueurs (tant que leur compte n'est pas validé) + staff (pour n'importe quel membre)
            JsonArray pseudoOpts = new JsonArray();
            pseudoOpts.add(option(3, "pseudo", "Ton pseudo Minecraft PC, ou ton gamertag Xbox / PlayStation / Switch / téléphone", true, 3, 20));
            pseudoOpts.add(platformOption());
            pseudoOpts.add(option(6, "membre", "Staff uniquement : le membre Discord à lier", false, 0, 0));
            all.add(command("pseudo", "Lier ton pseudo Minecraft à la whitelist du serveur Citizen", pseudoOpts, false));

            // /pseudo-voir : staff
            JsonArray voirOpts = new JsonArray();
            voirOpts.add(option(6, "membre", "Le membre Discord", true, 0, 0));
            all.add(command("pseudo-voir", "Staff : voir les pseudos Minecraft liés à un membre", voirOpts, true));

            // /pseudo-retirer : staff
            JsonArray retOpts = new JsonArray();
            retOpts.add(option(6, "membre", "Le membre Discord", true, 0, 0));
            JsonObject quoi = platformOption();
            quoi.addProperty("description", "Quel pseudo retirer (les deux par défaut)");
            retOpts.add(quoi);
            all.add(command("pseudo-retirer", "Staff : délier le pseudo Minecraft d'un membre (le retire de la whitelist)", retOpts, true));

            // /streameur : le staff sélectionne simplement le membre ; le bot attribue le rôle et lance l'inscription en MP.
            JsonArray streamerOpts = new JsonArray();
            streamerOpts.add(option(6, "membre", "Le membre à activer comme streameur", true, 0, 0));
            all.add(command("streameur", "Staff : attribuer le rôle STREAMEUR et démarrer l'inscription Twitch", streamerOpts, false));

            // /twitch-ajouter : suivi manuel sans contacter le propriétaire.
            JsonArray twitchAddOpts = new JsonArray();
            twitchAddOpts.add(option(3, "chaine", "Pseudo Twitch ou URL twitch.tv de la chaîne", true, 1, 100));
            all.add(command("twitch-ajouter", "Staff : ajouter une chaîne Twitch sans envoyer de MP", twitchAddOpts, true));

            // concours : staff
            JsonArray concoursOpts = new JsonArray();
            concoursOpts.add(option(3, "titre", "Nom du concours", true, 1, 100));
            JsonObject objectif = option(4, "objectif", "Points à atteindre (facultatif : sinon les barres suivent le premier)", false, 0, 0);
            objectif.addProperty("min_value", 1);
            concoursOpts.add(objectif);
            all.add(command("concours", "Staff : lancer un concours avec un tableau des points dans ce salon", concoursOpts, true));

            JsonArray pointsOpts = new JsonArray();
            pointsOpts.add(option(6, "membre", "Le joueur qui gagne (ou perd) des points", true, 0, 0));
            JsonObject pts = option(4, "points", "Nombre de points à ajouter (négatif pour en retirer)", true, 0, 0);
            pts.addProperty("min_value", -100000);
            pts.addProperty("max_value", 100000);
            pointsOpts.add(pts);
            all.add(command("points", "Staff : donner des points à un joueur dans le concours en cours", pointsOpts, true));

            if (cfg.vocalActif) all.add(command("vocal", "Créer ton chat vocal de proximité (les joueurs proches en jeu te rejoignent)", new JsonArray(), false));

            all.add(command("concours-fin", "Staff : terminer le concours en cours et annoncer le vainqueur", new JsonArray(), true));

            JsonArray gaOpts = new JsonArray();
            gaOpts.add(option(3, "lot", "Ce qu'on gagne", true, 1, 200));
            gaOpts.add(option(3, "temps", "Durée : 30m, 2h, 1j, 1h30…", true, 1, 20));
            JsonObject nb = option(4, "gagnants", "Nombre de gagnants (1 par défaut)", false, 0, 0);
            nb.addProperty("min_value", 1);
            nb.addProperty("max_value", 20);
            gaOpts.add(nb);
            all.add(command("giveaway", "Staff : lancer un giveaway dans ce salon (une réaction 🎉 = une participation)", gaOpts, true));

            all.add(command("lien", "Ton lien de parrainage Discord et le nombre de personnes invitées", new JsonArray(), false));

            rest("PUT", "/applications/" + appId + "/guilds/" + cfg.idServeurDiscord + "/commands", all);
            return true;
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Impossible de créer les commandes Discord (le bot a-t-il été invité avec applications.commands ?) : {}", e.getMessage());
            return false;
        }
    }

    private static JsonObject option(int type, String name, String desc, boolean required, int min, int max) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("name", name);
        o.addProperty("description", desc);
        o.addProperty("required", required);
        if (min > 0) o.addProperty("min_length", min);
        if (max > 0) o.addProperty("max_length", max);
        return o;
    }

    private static JsonObject platformOption() {
        JsonObject plateforme = option(3, "plateforme", "Sur quoi tu joues (PC par défaut)", false, 0, 0);
        JsonArray choices = new JsonArray();
        choices.add(choice("PC (Java)", "java"));
        choices.add(choice("Console / téléphone (Bedrock)", "console"));
        plateforme.add("choices", choices);
        return plateforme;
    }

    private static JsonObject command(String name, String desc, JsonArray options, boolean staffOnly) {
        JsonObject cmd = new JsonObject();
        cmd.addProperty("name", name);
        cmd.addProperty("type", 1);
        cmd.addProperty("description", desc);
        cmd.add("options", options);
        // visible seulement pour « Gérer les rôles » (modifiable dans Paramètres du serveur → Intégrations)
        if (staffOnly) cmd.addProperty("default_member_permissions", String.valueOf(PERM_MANAGE_ROLES));
        return cmd;
    }

    private static JsonObject choice(String name, String value) {
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("value", value);
        return o;
    }

    /** Transforme les noms / identifiants de roles_staff en identifiants. */
    private void resolveStaffRoles() {
        if (cfg.rolesStaff == null || cfg.rolesStaff.isEmpty()) { staffRoleIds = Set.of(); return; }
        try {
            JsonArray roles = fetchRoles();
            Set<String> ids = new HashSet<>();
            for (String r : cfg.rolesStaff) {
                if (r == null || r.isBlank()) continue;
                if (r.trim().matches("\\d{15,25}")) { ids.add(r.trim()); continue; }
                String id = findRole(roles, r);
                if (id != null) ids.add(id);
                else CitizenDiscord.LOGGER.warn("[CitizenDiscord] Rôle staff « {} » introuvable (roles_staff)", r);
            }
            staffRoleIds = ids;
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Rôles staff non lus : {}", e.getMessage());
        }
    }

    /** Staff = Administrateur, « Gérer les rôles », ou un des rôles de roles_staff. */
    private boolean isStaff(JsonObject member) {
        try {
            String p = str(member, "permissions");
            if (p != null) {
                long perms = Long.parseLong(p);
                if ((perms & PERM_ADMIN) != 0 || (perms & PERM_MANAGE_ROLES) != 0) return true;
            }
        } catch (NumberFormatException ignored) {}
        if (member.has("roles")) {
            for (JsonElement r : member.getAsJsonArray("roles")) if (staffRoleIds.contains(r.getAsString())) return true;
        }
        return false;
    }

    /** Le compte est validé dès qu'au moins un de ses pseudos est dans la whitelist. */
    private static boolean isValidated(String discordId) {
        return !WhitelistStore.pseudosOf(discordId).isEmpty();
    }

    private JsonObject fetchMember(String userId) {
        try {
            JsonElement e = rest("GET", "/guilds/" + cfg.idServeurDiscord + "/members/" + userId, null);
            return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
        } catch (Exception e) {
            return null; // pas (ou plus) sur le Discord
        }
    }

    private static Map<String, String> options(JsonObject data) {
        Map<String, String> out = new HashMap<>();
        if (data.has("options")) {
            for (JsonElement e : data.getAsJsonArray("options")) {
                JsonObject opt = e.getAsJsonObject();
                out.put(str(opt, "name"), opt.get("value").getAsString().trim());
            }
        }
        return out;
    }

    private void handleInteraction(JsonObject i) {
        try {
            int itype = i.get("type").getAsInt();
            JsonObject data = i.getAsJsonObject("data");
            JsonObject clicker = i.getAsJsonObject("member");
            String clickerId = clicker != null && clicker.has("user") ? clicker.getAsJsonObject("user").get("id").getAsString() : null;
            // bouton « Créer un chat vocal » et commande /vocal
            if (proximity != null && clickerId != null && ((itype == 3 && ProximityVoice.BUTTON_ID.equals(str(data, "custom_id")))
                    || (itype == 2 && "vocal".equals(str(data, "name"))))) {
                proximity.onButton(i, clickerId);
                return;
            }
            if (itype != 2) return;
            String name = str(data, "name");
            if (!List.of("pseudo", "pseudo-voir", "pseudo-retirer", "streameur", "twitch-ajouter", "concours", "points", "concours-fin", "giveaway", "lien").contains(name)) return;
            defer(i); // répond tout de suite à Discord (« Citizen réfléchit… »), le vrai message arrive juste après
            JsonObject member = i.getAsJsonObject("member");
            if (member == null) { reply(i, "Utilise cette commande sur le serveur Discord Citizen."); return; }
            String authorId = member.getAsJsonObject("user").get("id").getAsString();
            boolean staff = isStaff(member);
            Map<String, String> opts = options(data);

            switch (name) {
                case "pseudo" -> cmdPseudo(i, member, authorId, staff, opts);
                case "pseudo-voir" -> {
                    if (!staff) { reply(i, "❌ Commande réservée au staff."); return; }
                    cmdVoir(i, opts.get("membre"));
                }
                case "giveaway" -> {
                    if (!staff) { reply(i, "❌ Commande réservée au staff."); return; }
                    cmdGiveaway(i, authorId, str(i, "channel_id"), opts);
                }
                case "lien" -> cmdLien(i, authorId);
                case "concours", "points", "concours-fin" -> {
                    if (!staff) { reply(i, "❌ Commande réservée au staff."); return; }
                    if ("concours".equals(name)) cmdConcours(i, authorId, str(i, "channel_id"), opts);
                    else if ("points".equals(name)) cmdPoints(i, authorId, opts);
                    else cmdConcoursFin(i, authorId);
                }
                case "pseudo-retirer" -> {
                    if (!staff) { reply(i, "❌ Commande réservée au staff."); return; }
                    cmdRetirer(i, authorId, opts.get("membre"), opts.get("plateforme"));
                }
                case "streameur" -> {
                    if (!staff) { reply(i, "❌ Commande réservée au staff."); return; }
                    cmdGrantStreamer(i, authorId, opts.get("membre"));
                }
                case "twitch-ajouter" -> {
                    if (!staff) { reply(i, "❌ Commande réservée au staff."); return; }
                    cmdAddTwitchChannel(i, authorId, opts.get("chaine"));
                }
                default -> { }
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Erreur commande Discord", e);
            try { reply(i, "❌ Une erreur est survenue, réessaie dans un instant."); } catch (Exception ignored) {}
        }
    }

    /** Ajoute une chaîne Twitch suivie manuellement, sans rôle ni message privé au propriétaire. */
    private void cmdAddTwitchChannel(JsonObject interaction, String staffId, String rawChannel) throws Exception {
        if (rawChannel == null || rawChannel.isBlank()) {
            reply(interaction, "❌ Indique un pseudo Twitch ou un lien twitch.tv.");
            return;
        }
        String login = rawChannel.trim()
                .replaceFirst("(?i)^https?://(www\\.)?twitch\\.tv/", "")
                .replaceFirst("^@", "").replaceAll("/+$", "").trim();
        if (login.contains("/") || !login.matches("[A-Za-z0-9_]{1,25}")) {
            reply(interaction, "❌ Chaîne invalide. Indique un pseudo comme **Drazer** ou un lien https://twitch.tv/Drazer.");
            return;
        }
        if (!twitch.isConfigured()) {
            reply(interaction, "❌ Sans clés Twitch, le bot ne peut suivre que les chaînes de membres du Discord. "
                    + "Utilise plutôt `/streameur membre:@…` : le live sera détecté dès que le membre a relié Twitch à son compte Discord.");
            return;
        }
        JsonObject profile = twitch.userProfile(login);
        if (profile == null) {
            reply(interaction, "❌ Cette chaîne Twitch est introuvable. Vérifie le pseudo ou le lien.");
            return;
        }
        String manualId = "manual:" + login.toLowerCase(Locale.ROOT);
        StreamerStore.Streamer existing = StreamerStore.findByLogin(login);
        if (existing != null && !manualId.equals(existing.discordId)) {
            reply(interaction, "ℹ️ **" + login + "** est déjà enregistrée dans Citizen.");
            return;
        }
        StreamerStore.register(manualId, login);
        String key = login.toLowerCase(Locale.ROOT);
        validatedTwitchLogins.add(key);
        invalidTwitchLogins.remove(key);
        reply(interaction, "✅ La chaîne **" + login + "** est maintenant suivie par Citizen.\n"
                + "Aucun rôle Discord attribué et aucun message privé envoyé au streameur.\n"
                + "Les annonces de début et de fin de live fonctionneront automatiquement.");
        log("🎥 <@" + staffId + "> a ajouté manuellement la chaîne Twitch **" + login + "** (sans contacter le streameur).");
    }

    /** Attribue le rôle STREAMEUR au membre ciblé et déclenche son parcours Twitch en MP. */
    private void cmdGrantStreamer(JsonObject interaction, String staffId, String targetId) throws Exception {
        if (targetId == null || !targetId.matches("\\d{15,25}")) {
            reply(interaction, "❌ Sélectionne un membre Discord valide.");
            return;
        }
        if (cfg.idRoleStreameur == null || !cfg.idRoleStreameur.matches("\\d{15,25}")) {
            reply(interaction, "❌ L'ID du rôle STREAMEUR n'est pas configuré dans config/citizendiscord/config.json.");
            return;
        }
        JsonObject target = fetchMember(targetId);
        if (target == null) {
            reply(interaction, "❌ Ce membre n'est pas présent sur le serveur Citizen.");
            return;
        }
        JsonObject user = target.getAsJsonObject("user");
        if (user != null && user.has("bot") && user.get("bot").getAsBoolean()) {
            reply(interaction, "❌ Impossible d'attribuer le rôle STREAMEUR à un bot.");
            return;
        }

        boolean alreadyHadRole = hasStreamerRole(target);
        // Marque l'origine staff avant l'appel Discord : GUILD_MEMBER_UPDATE peut arriver immédiatement.
        staffGrantedStreamers.add(targetId);
        StreamerStore.unmarkWelcomeSent(targetId);
        if (!alreadyHadRole) {
            try {
                rest("PUT", "/guilds/" + cfg.idServeurDiscord + "/members/" + targetId + "/roles/" + cfg.idRoleStreameur, null);
            } catch (Exception e) {
                String detail = e.getMessage() == null ? "" : e.getMessage();
                if (detail.contains("HTTP 403")) {
                    reply(interaction, "❌ Je ne peux pas attribuer le rôle. Vérifie que le bot possède **Gérer les rôles** et que son rôle est placé au-dessus de **STREAMEUR**.");
                } else {
                    reply(interaction, "❌ Impossible d'attribuer le rôle STREAMEUR : " + detail);
                }
                return;
            }
        }

        JsonObject updated = fetchMember(targetId);
        if (updated == null || !hasStreamerRole(updated)) {
            reply(interaction, "⚠️ La demande a été envoyée, mais Discord ne confirme pas encore le rôle STREAMEUR. Vérifie les permissions et réessaie.");
            return;
        }

        // Déclenche le parcours MP ; l'événement Discord éventuel ne peut pas créer de doublon.
        handleStreamerMember(updated);

        reply(interaction, "✅ Le rôle **STREAMEUR** a été attribué à <@" + targetId + ">." 
                + " Ses lives seront annoncés automatiquement (sa chaîne Twitch doit être reliée à son compte Discord).");
        log("🎥 <@" + staffId + "> a activé le statut **STREAMEUR** de <@" + targetId + ">.");
    }

    private boolean hasStreamerRole(JsonObject member) {
        String wanted = cfg.idRoleStreameur == null ? "" : cfg.idRoleStreameur.trim();
        if (wanted.isBlank() || member == null || !member.has("roles")) return false;
        for (JsonElement r : member.getAsJsonArray("roles")) if (wanted.equals(r.getAsString())) return true;
        return false;
    }

    /** Envoie une seule fois les instructions Twitch lorsqu'un membre reçoit le rôle Streameur. */
    private void handleStreamerMember(JsonObject member) {
        JsonObject user = member.getAsJsonObject("user");
        if (user == null || (user.has("bot") && user.get("bot").getAsBoolean())) return;
        String id = str(user, "id");
        if (id == null) return;
        if (!hasStreamerRole(member)) {
            StreamerStore.unmarkWelcomeSent(id);
            StreamerStore.remove(id);
            staffGrantedStreamers.remove(id);
            return;
        }
        if (StreamerStore.markWelcomeSent(id)) {
            boolean staffGranted = staffGrantedStreamers.contains(id);
            String message = (staffGranted
                    ? "🎥 **Le staff de Citizen t'a attribué le rôle STREAMEUR !**\n\n"
                    : "🎥 Tu as reçu le rôle **STREAMEUR** de Citizen !\n\n")
                    + "Tes lives Twitch seront annoncés automatiquement dans le salon Citizen dédié : tu n'as rien à envoyer.\n\n"
                    + "Une seule condition : ta chaîne Twitch doit être reliée à ton compte Discord "
                    + "(**Paramètres utilisateur → Connexions → Twitch**). C'est grâce à elle que Discord affiche « En live » "
                    + "sur ton profil, et que le bot trouve ta chaîne.";
            if (!sendPrivate(id, message)) StreamerStore.unmarkWelcomeSent(id);
            else staffGrantedStreamers.remove(id);
        }
    }

    /** Traite les réponses privées des streameurs ; aucune commande slash ni configuration individuelle. */
    private void handleStreamerPrivateMessage(JsonObject message) {
        try {
            JsonObject author = message.getAsJsonObject("author");
            if (author == null || (author.has("bot") && author.get("bot").getAsBoolean())) return;
            String discordId = str(author, "id");
            String content = str(message, "content");
            if (discordId == null || content == null || content.isBlank()) return;

            JsonObject member = fetchMember(discordId);
            if (member == null) {
                sendPrivate(discordId, "🔒 Je ne peux pas vérifier ton appartenance au Discord Citizen.");
                return;
            }

            String answer = content.trim();
            String lower = answer.toLowerCase(Locale.ROOT);

            // Assistant de configuration : seuls les membres du staff peuvent transmettre les identifiants Twitch.
            if (isStaff(member)) {
                Integer step = twitchSetupSteps.get(discordId);
                if (step != null) {
                    if (lower.equals("annuler")) {
                        twitchSetupSteps.remove(discordId);
                        sendPrivate(discordId, "❎ Configuration Twitch annulée. Aucun changement effectué.");
                        return;
                    }
                    if (step == 1) {
                        if (answer.length() < 8 || answer.length() > 128 || answer.contains(" ")) {
                            sendPrivate(discordId, "❌ Client ID invalide. Envoie le Client ID Twitch ou écris **annuler**.");
                            return;
                        }
                        cfg.twitchClientId = answer;
                        twitchSetupSteps.put(discordId, 2);
                        sendPrivate(discordId, "🔐 Client ID reçu. Envoie maintenant le **Client Secret Twitch**. Il ne sera pas affiché dans les réponses du bot. Écris **annuler** pour arrêter.");
                        return;
                    }
                    if (step == 2) {
                        if (answer.length() < 8 || answer.length() > 256 || answer.contains(" ")) {
                            sendPrivate(discordId, "❌ Client Secret invalide. Envoie le secret Twitch ou écris **annuler**.");
                            return;
                        }
                        cfg.twitchClientSecret = answer;
                        try {
                            TwitchService candidate = new TwitchService(cfg.twitchClientId, cfg.twitchClientSecret);
                            if (!candidate.validLogin("twitch")) {
                                // La chaîne de test n'a pas à exister : une réponse false signifie que l'API a répondu correctement.
                            }
                            DiscordConfig.save();
                            twitch.configure(cfg.twitchClientId, cfg.twitchClientSecret);
                            validatedTwitchLogins.clear();
                            invalidTwitchLogins.clear();
                            twitchSetupSteps.remove(discordId);
                            sendPrivate(discordId, "✅ **Configuration Twitch enregistrée !** L'API est maintenant activée. Les chaînes déjà inscrites seront vérifiées automatiquement.");
                            log("🔐 Configuration de l'API Twitch mise à jour par <@" + discordId + ">.");
                        } catch (Exception ex) {
                            cfg.twitchClientSecret = "";
                            twitchSetupSteps.remove(discordId);
                            sendPrivate(discordId, "❌ Twitch a refusé les identifiants. Vérifie le Client ID et le Client Secret dans le portail développeur Twitch, puis recommence avec **configurer twitch**. Aucun secret invalide n'a été conservé.");
                        }
                        return;
                    }
                }
                if (lower.equals("configurer twitch") || lower.equals("twitch config") || lower.equals("setup twitch")) {
                    twitchSetupSteps.put(discordId, 1);
                    sendPrivate(discordId, "⚙️ **Configuration Twitch — Citizen**\n\nÉtape 1/2 : envoie le **Client ID** de ton application Twitch.\n\nTu peux récupérer les deux identifiants sur https://dev.twitch.tv/console/apps\nÉcris **annuler** à tout moment pour arrêter. Attention : utilise une conversation privée de confiance, car les identifiants transitent par Discord.");
                    return;
                }
            }

            if (!hasStreamerRole(member)) {
                sendPrivate(discordId, "🔒 Pour inscrire une chaîne Twitch, tu dois posséder le rôle **STREAMEUR** de Citizen.");
                return;
            }
            if (lower.equals("aide") || lower.equals("help")) {
                sendPrivate(discordId, "🎥 **Gestion de ta chaîne Twitch**\n• Envoie ton pseudo Twitch pour t'inscrire ou le modifier.\n• Écris **supprimer** pour te désinscrire.\n• Écris **aide** pour revoir ces instructions.");
                return;
            }
            if (lower.equals("supprimer") || lower.equals("retirer") || lower.equals("désinscrire") || lower.equals("desinscrire")) {
                boolean removed = StreamerStore.remove(discordId);
                sendPrivate(discordId, removed ? "✅ Ton inscription Twitch a été supprimée. Tu ne seras plus annoncé." : "ℹ️ Tu n'avais aucune chaîne Twitch enregistrée.");
                return;
            }
            if (lower.equals("modifier") || lower.equals("changer")) {
                sendPrivate(discordId, "✏️ Envoie maintenant ton nouveau pseudo Twitch, sans @ ni URL.");
                return;
            }

            String login = answer.replaceFirst("(?i)^https?://(www\\.)?twitch\\.tv/", "")
                    .replaceFirst("^@", "").replaceAll("/+$", "").trim();
            if (!login.matches("[A-Za-z0-9_]{1,25}")) {
                sendPrivate(discordId, "❌ Identifiant Twitch invalide. Envoie uniquement ton pseudo, par exemple **Yann8r800**, ou écris **aide**.");
                return;
            }
            JsonObject profile = null;
            if (twitch.isConfigured()) {
                profile = twitch.userProfile(login);
                if (profile == null) {
                    sendPrivate(discordId, "❌ Cette chaîne Twitch est introuvable. Vérifie le pseudo et renvoie-le.");
                    return;
                }
            }
            String key = login.toLowerCase(Locale.ROOT);
            if (twitch.isConfigured()) {
                validatedTwitchLogins.add(key);
                invalidTwitchLogins.remove(key);
            }
            StreamerStore.Streamer registered = StreamerStore.register(discordId, login);
            if (registered == null) {
                StreamerStore.Streamer owner = StreamerStore.findByLogin(login);
                sendPrivate(discordId, "❌ Cette chaîne Twitch est déjà enregistrée par un autre membre de Citizen (<@" + (owner == null ? "inconnu" : owner.discordId) + ">). Chaque chaîne ne peut être associée qu'à un seul compte.");
                return;
            }
            String channelUrl = "https://www.twitch.tv/" + login;
            if (profile != null) {
                String displayName = str(profile, "display_name");
                String description = str(profile, "description");
                String broadcasterType = str(profile, "broadcaster_type");
                String createdAt = str(profile, "created_at");
                String imageUrl = str(profile, "profile_image_url");
                String views = profile.has("view_count") ? profile.get("view_count").getAsString() : null;
                if (description != null && description.length() > 350) description = description.substring(0, 347) + "...";
                StringBuilder recap = new StringBuilder("✅ **Ta chaîne Twitch est enregistrée !**\n\n");
                recap.append("🎥 **").append(displayName == null ? login : displayName).append("**\n");
                recap.append("🔗 ").append(channelUrl).append("\n");
                if (description != null && !description.isBlank()) recap.append("📝 ").append(description).append("\n");
                if (broadcasterType != null && !broadcasterType.isBlank()) recap.append("🏷️ Statut : ").append(broadcasterType).append("\n");
                if (views != null) recap.append("👁️ Vues de la chaîne : ").append(views).append("\n");
                if (createdAt != null) recap.append("📅 Création : ").append(createdAt.substring(0, Math.min(10, createdAt.length()))).append("\n");
                if (imageUrl != null && !imageUrl.isBlank()) recap.append("🖼️ Photo de profil : ").append(imageUrl).append("\n");
                recap.append("\nCitizen annoncera automatiquement tes débuts et fins de live. Tu n'as rien d'autre à transmettre.");
                sendPrivate(discordId, recap.toString());
            } else {
                sendPrivate(discordId, "✅ Ta chaîne Twitch est bien enregistrée : " + channelUrl
                        + "\n\nPour que Citizen annonce tes lives tout seul, relie ta chaîne Twitch à ton compte Discord : "
                        + "**Paramètres utilisateur → Connexions → Twitch**. Quand tu lances un live, Discord affiche « En live » sur ton profil et le bot l'annonce.");
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Traitement du message privé streameur impossible", e);
        }
    }

    private void pollTwitchSafely() {
        if (!running || !connected || !twitch.isConfigured()) return;
        for (StreamerStore.Streamer streamer : StreamerStore.all()) {
            if (!running) return;
            try {
                String loginKey = streamer.login.toLowerCase(Locale.ROOT);
                if (!validatedTwitchLogins.contains(loginKey)) {
                    if (invalidTwitchLogins.contains(loginKey)) continue;
                    if (!twitch.validLogin(streamer.login)) {
                        invalidTwitchLogins.add(loginKey);
                        CitizenDiscord.LOGGER.warn("[CitizenDiscord] Chaîne Twitch introuvable pour le membre Discord {} : {}", streamer.discordId, streamer.login);
                        continue;
                    }
                    validatedTwitchLogins.add(loginKey);
                }
                JsonObject stream = twitch.liveStream(streamer.login);
                boolean live = stream != null;
                Boolean previous = StreamerStore.updateLive(streamer.discordId, live);
                // Un premier relevé positif annonce aussi un streameur déjà en live lors de son inscription.
                // Les états déjà enregistrés restent inchangés au redémarrage : pas de fausse annonce globale.
                if ((previous == null && live) || (previous != null && previous != live)) {
                    announceTwitchState(streamer, live, stream);
                }
            } catch (Exception e) {
                CitizenDiscord.LOGGER.warn("[CitizenDiscord] Vérification Twitch impossible pour {} (identifiants ou API à vérifier)", streamer.login);
            }
        }
    }

    // ------------------------------------------------------------------ lives détectés via Discord (statut « En live »)

    private static final Pattern TWITCH_URL = Pattern.compile("twitch\\.tv/([A-Za-z0-9_]{1,25})", Pattern.CASE_INSENSITIVE);
    private final Map<String, ScheduledFuture<?>> pendingLiveEnd = new ConcurrentHashMap<>();
    private final Set<String> checkedNonStreamers = ConcurrentHashMap.newKeySet();

    public boolean presenceActive() { return presenceIntent; }

    /**
     * Discord affiche « En live » sur le profil d'un membre qui a relié Twitch à son compte.
     * Le bot lit ce statut : aucune clé Twitch n'est nécessaire.
     */
    private void onPresence(JsonObject p) {
        try {
            JsonObject user = p.getAsJsonObject("user");
            if (user == null || !user.has("id")) return;
            String userId = user.get("id").getAsString();

            JsonObject activity = null;
            String login = null;
            if (p.has("activities") && p.get("activities").isJsonArray()) {
                for (JsonElement e : p.getAsJsonArray("activities")) {
                    JsonObject a = e.getAsJsonObject();
                    if (!a.has("type") || a.get("type").getAsInt() != 1) continue;
                    Matcher m = TWITCH_URL.matcher(String.valueOf(str(a, "url")));
                    if (m.find()) { activity = a; login = m.group(1); break; }
                }
            }

            StreamerStore.Streamer s = StreamerStore.findByDiscord(userId);
            if (activity == null) {
                // fin de live : on attend 5 min pour ne pas annoncer une fin si Discord se reconnecte juste
                if (s == null || !Boolean.TRUE.equals(s.live) || twitch.isConfigured()) return;
                pendingLiveEnd.computeIfAbsent(userId, id -> exec.schedule(() -> {
                    pendingLiveEnd.remove(id);
                    StreamerStore.Streamer cur = StreamerStore.findByDiscord(id);
                    if (cur == null || !Boolean.TRUE.equals(cur.live)) return;
                    StreamerStore.updateLive(id, false);
                    announceTwitchState(cur, false, null);
                }, 5, TimeUnit.MINUTES));
                return;
            }

            ScheduledFuture<?> end = pendingLiveEnd.remove(userId);
            if (end != null) end.cancel(false);

            if (s == null) {
                // membre pas encore inscrit : on l'inscrit seul s'il a le rôle STREAMEUR
                if (checkedNonStreamers.contains(userId) || !hasStreamerRole(userId)) {
                    checkedNonStreamers.add(userId);
                    return;
                }
                s = StreamerStore.register(userId, login);
                if (s == null) return; // chaîne déjà liée à un autre membre
            } else if (!login.equalsIgnoreCase(s.login)) {
                StreamerStore.Streamer other = StreamerStore.findByLogin(login);
                if (other != null && !other.discordId.equals(userId)) return;
                s = StreamerStore.register(userId, login);
                if (s == null) return;
            }

            Boolean previous = s.live;
            if (Boolean.TRUE.equals(previous)) return;
            StreamerStore.updateLive(userId, true);
            announceTwitchState(s, true, streamFromActivity(login, activity));
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Statut de live illisible : {}", e.getMessage());
        }
    }

    private boolean hasStreamerRole(String userId) {
        if (cfg.idRoleStreameur == null || cfg.idRoleStreameur.isBlank()) return false;
        JsonObject member = fetchMember(userId);
        if (member == null || !member.has("roles")) return false;
        for (JsonElement r : member.getAsJsonArray("roles")) if (cfg.idRoleStreameur.equals(r.getAsString())) return true;
        return false;
    }

    /** Met les infos du statut Discord sous la même forme que l'API Twitch. */
    private static JsonObject streamFromActivity(String login, JsonObject a) {
        JsonObject stream = new JsonObject();
        stream.addProperty("user_name", login);
        String title = str(a, "details");
        if (title != null) stream.addProperty("title", title);
        String game = str(a, "state");
        if (game != null) stream.addProperty("game_name", game);
        stream.addProperty("thumbnail_url", "https://static-cdn.jtvnw.net/previews-ttv/live_user_"
                + login.toLowerCase(Locale.ROOT) + "-{width}x{height}.jpg");
        long started = a.has("created_at") ? a.get("created_at").getAsLong() : System.currentTimeMillis();
        stream.addProperty("started_at", java.time.Instant.ofEpochMilli(started).toString());
        return stream;
    }

    private void announceTwitchState(StreamerStore.Streamer streamer, boolean live, JsonObject stream) {
        if (cfg.idSalonAnnoncesLive == null || !cfg.idSalonAnnoncesLive.matches("\\d{15,25}")) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] id_salon_annonces_live est invalide : annonces Twitch ignorées.");
            return;
        }
        String url = "https://www.twitch.tv/" + streamer.login;
        // chaîne ajoutée à la main par le staff (/twitch-ajouter) : pas de membre Discord à citer
        String who = streamer.discordId != null && streamer.discordId.matches("\\d{15,25}")
                ? "<@" + streamer.discordId + ">" : "**" + streamer.login + "**";
        JsonObject body = new JsonObject();
        JsonObject embed = new JsonObject();
        if (live) {
            String name = str(stream, "user_name");
            if (name == null || name.isBlank()) name = streamer.login;
            String title = str(stream, "title");
            String game = str(stream, "game_name");
            String viewers = stream.has("viewer_count") ? stream.get("viewer_count").getAsString() : null;

            body.addProperty("content", "🔴 " + who + " est en live sur Twitch !");
            embed.addProperty("title", title == null || title.isBlank() ? name + " est en live !" : title);
            embed.addProperty("url", url);
            embed.addProperty("color", 0x9146FF);
            JsonObject author = new JsonObject();
            author.addProperty("name", name + " est en LIVE");
            author.addProperty("url", url);
            embed.add("author", author);
            JsonArray fields = new JsonArray();
            if (game != null && !game.isBlank()) fields.add(field("🎮 Jeu", game));
            if (viewers != null) fields.add(field("👥 Spectateurs", viewers));
            if (!fields.isEmpty()) embed.add("fields", fields);
            String thumb = str(stream, "thumbnail_url");
            if (thumb != null && !thumb.isBlank()) {
                JsonObject image = new JsonObject();
                // le paramètre évite que Discord réutilise un ancien aperçu en cache
                image.addProperty("url", thumb.replace("{width}", "1280").replace("{height}", "720") + "?t=" + System.currentTimeMillis() / 1000);
                embed.add("image", image);
            }
            String started = str(stream, "started_at");
            if (started != null) embed.addProperty("timestamp", started);
            JsonObject footer = new JsonObject();
            footer.addProperty("text", "Twitch · Citizen");
            embed.add("footer", footer);

            // bouton « Regarder le live »
            JsonObject button = new JsonObject();
            button.addProperty("type", 2);
            button.addProperty("style", 5);
            button.addProperty("label", "Regarder le live");
            button.addProperty("url", url);
            JsonArray buttons = new JsonArray();
            buttons.add(button);
            JsonObject row = new JsonObject();
            row.addProperty("type", 1);
            row.add("components", buttons);
            JsonArray components = new JsonArray();
            components.add(row);
            body.add("components", components);
        } else {
            embed.addProperty("description", "⚫ " + who + " a terminé son live.\nMerci à ceux qui étaient présents !");
            embed.addProperty("color", 0x4B4B4B);
        }
        JsonArray embeds = new JsonArray();
        embeds.add(embed);
        body.add("embeds", embeds);
        try {
            JsonObject mentions = new JsonObject();
            mentions.add("parse", new JsonArray());
            body.add("allowed_mentions", mentions);
            rest("POST", "/channels/" + cfg.idSalonAnnoncesLive + "/messages", body);
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Publication Twitch impossible dans le salon configuré (vérifie les permissions du bot).");
        }
    }

    private static JsonObject field(String name, String value) {
        JsonObject f = new JsonObject();
        f.addProperty("name", name);
        f.addProperty("value", value);
        f.addProperty("inline", true);
        return f;
    }

    private void cmdPseudo(JsonObject i, JsonObject author, String authorId, boolean staff, Map<String, String> opts) throws Exception {
        String pseudo = opts.get("pseudo");
        boolean console = "console".equals(opts.get("plateforme"));
        String targetId = opts.getOrDefault("membre", authorId);
        boolean forOther = !targetId.equals(authorId);

        if (forOther && !staff) { reply(i, "❌ Seul le staff peut lier le pseudo d'un autre membre."); return; }
        if (!staff && isValidated(authorId)) {
            reply(i, "🔒 Ton compte est déjà validé (" + String.join(", ", WhitelistStore.pseudosOf(authorId))
                    + "). Pour changer ou ajouter un pseudo, contacte le **staff**.");
            return;
        }
        if (pseudo == null || !ANY_NAME.matcher(pseudo).matches() || (!console && !MC_NAME.matcher(pseudo).matches())) {
            reply(i, console
                    ? "❌ Gamertag invalide (3 à 20 caractères : lettres, chiffres, espaces, _)."
                    : "❌ Pseudo invalide (3 à 16 caractères : lettres, chiffres, _). Console ? Ajoute `plateforme: Console`.");
            return;
        }
        JsonObject target = forOther ? fetchMember(targetId) : author;
        if (target == null) { reply(i, "❌ Ce membre n'est pas sur le serveur Discord."); return; }
        JsonObject tu = target.getAsJsonObject("user");
        if (tu != null && tu.has("bot") && tu.get("bot").getAsBoolean()) { reply(i, "❌ Impossible de lier un bot."); return; }

        String owner = WhitelistStore.ownerOf(pseudo);
        if (owner != null && !owner.equals(targetId)) {
            reply(i, staff
                    ? "❌ **" + pseudo + "** est déjà lié à <@" + owner + ">. Fais d'abord `/pseudo-retirer` sur ce membre."
                    : "❌ Le pseudo **" + pseudo + "** est déjà lié à un autre membre. Contacte le staff si c'est bien le tien.");
            return;
        }

        WhitelistStore.Link old = WhitelistStore.link(targetId);
        String previous = old == null ? null : (console ? old.console : old.java);
        WhitelistStore.setLink(targetId, pseudo, console);
        String plat = console ? "console" : "PC";
        boolean whitelisted = hasRole(target);
        if (whitelisted) applyMember(target, true);

        String who = forOther ? "<@" + targetId + ">" : "Tu";
        String replaced = previous != null && !previous.equalsIgnoreCase(pseudo) ? " (remplace **" + previous + "**)" : "";
        if (whitelisted) {
            reply(i, "✅ **" + pseudo + "** (" + plat + ")" + replaced + " est dans la whitelist"
                    + (forOther ? " pour <@" + targetId + ">." : " ! Tu peux te connecter au serveur Citizen.")
                    + (forOther ? "" : "\n🔒 Ton compte est maintenant validé : pour le modifier, il faudra passer par le staff."));
        } else {
            reply(i, "📜 Pseudo **" + pseudo + "** (" + plat + ")" + replaced + " enregistré. "
                    + (forOther ? who + " sera" : "Tu seras") + " whitelisté dès réception du rôle **" + cfg.nomRole + "**.");
        }
        // joueur console : marche à suivre du chat vocal de proximité, en message privé
        if (console && cfg.vocalActif && cfg.vocalMessageConsole != null && !cfg.vocalMessageConsole.isBlank()) {
            ProximityVoice pv = proximity;
            String lobby = pv != null && pv.lobbyLink() != null ? pv.lobbyLink() : "le salon **" + cfg.vocalSalonAccueil + "**";
            sendPrivate(targetId, cfg.vocalMessageConsole.replace("%pseudo%", pseudo).replace("%salon%", lobby)
                    .replace("%salon_texte%", cfg.vocalSalonTexte).replace("%accueil%", cfg.vocalSalonAccueil));
        }
        if (staff && forOther) {
            log("🔗 <@" + authorId + "> a lié **" + pseudo + "** (" + plat + ")" + replaced + " à <@" + targetId + ">");
            if (cfg.messagePriveLien != null && !cfg.messagePriveLien.isBlank())
                sendPrivate(targetId, cfg.messagePriveLien.replace("%pseudo%", pseudo).replace("%plateforme%", plat));
        }
    }

    private void cmdVoir(JsonObject i, String targetId) throws Exception {
        if (targetId == null) { reply(i, "❌ Indique un membre."); return; }
        WhitelistStore.Link l = WhitelistStore.link(targetId);
        List<String> wl = WhitelistStore.pseudosOf(targetId);
        reply(i, "📜 <@" + targetId + ">\n"
                + "• PC : " + (l != null && l.java != null ? "**" + l.java + "**" : "—") + "\n"
                + "• Console : " + (l != null && l.console != null ? "**" + l.console + "**" : "—") + "\n"
                + "• Whitelist : " + (wl.isEmpty() ? "non validé" : "✅ " + String.join(", ", wl)));
    }

    private void cmdRetirer(JsonObject i, String authorId, String targetId, String plateforme) throws Exception {
        if (targetId == null) { reply(i, "❌ Indique un membre."); return; }
        boolean java = plateforme == null || "java".equals(plateforme);
        boolean console = plateforme == null || "console".equals(plateforme);
        List<String> unlinked = WhitelistStore.clearLink(targetId, java, console);

        // la whitelist suit les pseudos restants (si le membre a toujours le rôle)
        JsonObject target = fetchMember(targetId);
        List<String> keep = target != null && hasRole(target) ? WhitelistStore.linkedPseudos(targetId) : List.of();
        List<List<String>> res = WhitelistStore.syncDiscordMember(targetId, keep);
        CitizenDiscord.kickOnline(res.get(1));

        if (unlinked.isEmpty() && res.get(1).isEmpty()) { reply(i, "ℹ️ Aucun pseudo lié à <@" + targetId + ">."); return; }
        List<String> all = new ArrayList<>(unlinked);
        for (String r : res.get(1)) if (all.stream().noneMatch(r::equalsIgnoreCase)) all.add(r);
        reply(i, "❌ " + String.join(", ", all) + " délié(s) de <@" + targetId + "> et retiré(s) de la whitelist."
                + " Le membre peut de nouveau utiliser /pseudo.");
        log("➖ <@" + authorId + "> a délié **" + String.join(", ", all) + "** de <@" + targetId + ">");
    }

    // ------------------------------------------------------------------ concours (/concours, /points, /concours-fin)

    private static final int BAR = 12;
    private static final int COLOR_RUNNING = 0xC9A227;
    private static final int COLOR_ENDED = 0x8B1A1A;

    private void cmdConcours(JsonObject i, String authorId, String channelId, Map<String, String> opts) throws Exception {
        ContestStore.Contest running = ContestStore.current();
        if (running != null) {
            reply(i, "❌ Un concours est déjà en cours : **" + running.titre + "**. Termine-le d'abord avec `/concours-fin`.");
            return;
        }
        String titre = opts.getOrDefault("titre", "Concours").trim();
        if (titre.isEmpty()) titre = "Concours";
        int objectif = parseInt(opts.get("objectif"), 0);
        if (channelId == null) { reply(i, "❌ Salon introuvable."); return; }
        ContestStore.Contest c = ContestStore.start(titre, objectif, channelId, authorId);
        if (!showBoard(c, false)) {
            ContestStore.end();
            reply(i, "❌ Je n'arrive pas à écrire dans ce salon : donne au bot « Envoyer des messages » et « Intégrer des liens ».");
            return;
        }
        reply(i, "✅ Concours **" + titre + "** lancé ! Ajoute des points avec `/points membre:@joueur points:10`.");
        log("🏆 <@" + authorId + "> a lancé le concours **" + titre + "** dans <#" + channelId + ">");
    }

    private void cmdPoints(JsonObject i, String authorId, Map<String, String> opts) throws Exception {
        ContestStore.Contest c = ContestStore.current();
        if (c == null) { reply(i, "❌ Aucun concours en cours. Lance-en un avec `/concours`."); return; }
        String memberId = opts.get("membre");
        int points = parseInt(opts.get("points"), 0);
        if (memberId == null || points == 0) { reply(i, "❌ Indique un membre et un nombre de points (négatif pour en retirer)."); return; }
        int total = ContestStore.addPoints(memberId, points);
        showBoard(ContestStore.current(), false);
        String sign = points > 0 ? "+" + points : String.valueOf(points);
        reply(i, "✅ " + sign + " point(s) pour <@" + memberId + "> → **" + total + "** au total.");
        log("🏆 <@" + authorId + "> : " + sign + " point(s) pour <@" + memberId + "> (concours **" + c.titre + "**, total " + total + ")");
    }

    private void cmdConcoursFin(JsonObject i, String authorId) throws Exception {
        ContestStore.Contest c = ContestStore.end();
        if (c == null) { reply(i, "❌ Aucun concours en cours."); return; }
        showBoard(c, true);
        List<Map.Entry<String, Integer>> rank = c.ranking();
        String text;
        JsonArray ping = new JsonArray();
        if (rank.isEmpty() || rank.get(0).getValue() == 0) {
            text = "🏁 Le concours **" + c.titre + "** est terminé, sans vainqueur.";
        } else {
            int best = rank.get(0).getValue();
            List<String> winners = new ArrayList<>();
            for (Map.Entry<String, Integer> e : rank) {
                if (e.getValue() != best) break;
                winners.add("<@" + e.getKey() + ">");
                ping.add(e.getKey());
            }
            text = "🏆 Le concours **" + c.titre + "** est terminé ! "
                    + (winners.size() > 1 ? "Vainqueurs à égalité : " : "Vainqueur : ")
                    + String.join(", ", winners) + " avec **" + best + "** point(s). Bravo !";
        }
        try {
            JsonObject body = new JsonObject();
            body.addProperty("content", text);
            JsonObject mentions = new JsonObject();
            mentions.add("parse", new JsonArray());
            mentions.add("users", ping);
            body.add("allowed_mentions", mentions);
            rest("POST", "/channels/" + c.channelId + "/messages", body);
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Annonce de fin de concours impossible : {}", e.getMessage());
        }
        reply(i, "✅ Concours **" + c.titre + "** terminé.");
        log("🏁 <@" + authorId + "> a terminé le concours **" + c.titre + "**");
    }

    /** Affiche le tableau du concours : modifie le message existant, ou en publie un nouveau s'il a été supprimé. */
    private boolean showBoard(ContestStore.Contest c, boolean ended) {
        if (c == null) return false;
        JsonObject body = new JsonObject();
        JsonArray embeds = new JsonArray();
        embeds.add(boardEmbed(c, ended));
        body.add("embeds", embeds);
        JsonObject mentions = new JsonObject();
        mentions.add("parse", new JsonArray());
        body.add("allowed_mentions", mentions);
        if (c.messageId != null) {
            try {
                rest("PATCH", "/channels/" + c.channelId + "/messages/" + c.messageId, body);
                return true;
            } catch (Exception e) {
                CitizenDiscord.LOGGER.info("[CitizenDiscord] Tableau du concours introuvable, nouveau message");
            }
        }
        try {
            JsonElement res = rest("POST", "/channels/" + c.channelId + "/messages", body);
            if (!ended && res != null && res.isJsonObject()) ContestStore.setMessage(res.getAsJsonObject().get("id").getAsString());
            return true;
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Tableau du concours impossible à publier : {}", e.getMessage());
            return false;
        }
    }

    private static JsonObject boardEmbed(ContestStore.Contest c, boolean ended) {
        List<Map.Entry<String, Integer>> rank = c.ranking();
        int leader = rank.isEmpty() ? 0 : rank.get(0).getValue();
        int ref = c.objectif > 0 ? c.objectif : Math.max(1, leader);

        StringBuilder d = new StringBuilder();
        if (c.objectif > 0) d.append("🎯 Objectif : **").append(c.objectif).append("** points\n\n");
        if (rank.isEmpty()) {
            d.append("*Aucun point pour l'instant.*");
        } else {
            String[] medals = {"🥇", "🥈", "🥉"};
            int shown = Math.min(rank.size(), 25);
            for (int n = 0; n < shown; n++) {
                Map.Entry<String, Integer> e = rank.get(n);
                int score = e.getValue();
                int filled = (int) Math.round(Math.min(1.0, score / (double) ref) * BAR);
                d.append(n < 3 ? medals[n] : "**" + (n + 1) + ".**").append(' ')
                        .append("<@").append(e.getKey()).append(">\n")
                        .append('`').append("█".repeat(filled)).append("░".repeat(BAR - filled)).append('`')
                        .append(" **").append(score).append("** pt").append(score > 1 ? "s" : "");
                if (c.objectif > 0) d.append(" · ").append(Math.min(100, score * 100 / c.objectif)).append(" %");
                d.append("\n\n");
            }
            if (rank.size() > shown) d.append("*+ ").append(rank.size() - shown).append(" autre(s) participant(s)*");
        }

        JsonObject embed = new JsonObject();
        embed.addProperty("title", "🏆 " + c.titre + (ended ? " — terminé" : ""));
        embed.addProperty("description", d.toString().trim());
        embed.addProperty("color", ended ? COLOR_ENDED : COLOR_RUNNING);
        JsonObject footer = new JsonObject();
        footer.addProperty("text", (ended ? "Concours terminé · " : "Concours en cours · ") + rank.size()
                + " participant(s) · lancé le " + c.date);
        embed.add("footer", footer);
        return embed;
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return def; }
    }

    // ------------------------------------------------------------------ giveaways (/giveaway)

    private static final String GIFT = "🎉";
    private static final String GIFT_URL = "%F0%9F%8E%89";
    private static final Pattern DURATION = Pattern.compile("(\\d+)\\s*(sem|semaines?|w|j|jours?|d|h|heures?|min|minutes?|m|s|sec|secondes?)", Pattern.CASE_INSENSITIVE);
    private final Set<String> scheduledGiveaways = ConcurrentHashMap.newKeySet();

    /** « 30m », « 2h », « 1j », « 1h30 », « 2 jours »… → millisecondes (0 si illisible). */
    static long parseDuration(String s) {
        if (s == null) return 0;
        String t = s.trim().toLowerCase(Locale.ROOT).replace(" ", "");
        if (t.matches("\\d+")) return Long.parseLong(t) * 60_000L; // nombre seul = minutes
        Matcher m = DURATION.matcher(t);
        long total = 0;
        int end = 0;
        while (m.find()) {
            long n = Long.parseLong(m.group(1));
            String u = m.group(2);
            long unit = u.startsWith("sem") || u.equals("w") ? 604_800_000L
                    : u.startsWith("j") || u.equals("d") ? 86_400_000L
                    : u.startsWith("h") ? 3_600_000L
                    : u.startsWith("min") || u.equals("m") ? 60_000L
                    : 1_000L;
            total += n * unit;
            end = m.end();
        }
        // « 1h30 » : les minutes après les heures
        if (end > 0 && end < t.length() && t.substring(end).matches("\\d+")) total += Long.parseLong(t.substring(end)) * 60_000L;
        return total;
    }

    private void cmdGiveaway(JsonObject i, String authorId, String channelId, Map<String, String> opts) throws Exception {
        String lot = opts.getOrDefault("lot", "").trim();
        long duration = parseDuration(opts.get("temps"));
        int winners = Math.max(1, Math.min(20, parseInt(opts.get("gagnants"), 1)));
        if (lot.isEmpty()) { reply(i, "❌ Indique le lot à gagner."); return; }
        if (duration < 10_000 || duration > 60L * 86_400_000L) {
            reply(i, "❌ Durée invalide. Exemples : `30m`, `2h`, `1j`, `1h30` (entre 10 secondes et 60 jours).");
            return;
        }
        if (channelId == null) { reply(i, "❌ Salon introuvable."); return; }

        GiveawayStore.Giveaway g = new GiveawayStore.Giveaway();
        g.lot = lot;
        g.winners = winners;
        g.endAt = System.currentTimeMillis() + duration;
        g.channelId = channelId;
        g.startedBy = authorId;

        JsonObject body = new JsonObject();
        body.add("embeds", one(giveawayEmbed(g, null)));
        body.add("allowed_mentions", noMentions());
        JsonElement res;
        try {
            res = rest("POST", "/channels/" + channelId + "/messages", body);
        } catch (Exception e) {
            reply(i, "❌ Je n'arrive pas à écrire dans ce salon : donne au bot « Envoyer des messages », « Intégrer des liens » et « Ajouter des réactions ».");
            return;
        }
        g.messageId = res.getAsJsonObject().get("id").getAsString();
        try { rest("PUT", "/channels/" + channelId + "/messages/" + g.messageId + "/reactions/" + GIFT_URL + "/@me", null); }
        catch (Exception e) { CitizenDiscord.LOGGER.warn("[CitizenDiscord] Réaction du giveaway impossible : {}", e.getMessage()); }
        GiveawayStore.add(g);
        scheduleGiveaway(g);
        reply(i, "✅ Giveaway lancé : **" + lot + "** (fin <t:" + g.endAt / 1000 + ":R>). Chaque réaction " + GIFT + " = une participation.");
        log("🎉 <@" + authorId + "> a lancé un giveaway : **" + lot + "** dans <#" + channelId + ">");
    }

    /** Programme la fin de chaque giveaway en cours (au démarrage et à chaque reconnexion). */
    private void scheduleGiveaways() {
        for (GiveawayStore.Giveaway g : GiveawayStore.all()) scheduleGiveaway(g);
    }

    private void scheduleGiveaway(GiveawayStore.Giveaway g) {
        if (!scheduledGiveaways.add(g.messageId)) return;
        long delay = Math.max(0, g.endAt - System.currentTimeMillis());
        exec.schedule(() -> endGiveaway(g.messageId), delay, TimeUnit.MILLISECONDS);
    }

    private void endGiveaway(String messageId) {
        if (!connected) { // on réessaie dès que le bot est revenu
            exec.schedule(() -> endGiveaway(messageId), 30, TimeUnit.SECONDS);
            return;
        }
        GiveawayStore.Giveaway g = GiveawayStore.remove(messageId);
        scheduledGiveaways.remove(messageId);
        if (g == null) return;
        try {
            List<String> participants = new ArrayList<>();
            String after = "0";
            while (true) {
                JsonElement page = rest("GET", "/channels/" + g.channelId + "/messages/" + g.messageId
                        + "/reactions/" + GIFT_URL + "?limit=100&after=" + after, null);
                if (page == null || !page.isJsonArray() || page.getAsJsonArray().isEmpty()) break;
                for (JsonElement e : page.getAsJsonArray()) {
                    JsonObject u = e.getAsJsonObject();
                    after = u.get("id").getAsString();
                    if (u.has("bot") && u.get("bot").getAsBoolean()) continue;
                    participants.add(after);
                }
                if (page.getAsJsonArray().size() < 100) break;
            }
            Collections.shuffle(participants, new java.security.SecureRandom());
            List<String> won = participants.subList(0, Math.min(g.winners, participants.size()));

            JsonObject edit = new JsonObject();
            edit.add("embeds", one(giveawayEmbed(g, won)));
            edit.add("allowed_mentions", noMentions());
            try { rest("PATCH", "/channels/" + g.channelId + "/messages/" + g.messageId, edit); } catch (Exception ignored) {}

            JsonObject msg = new JsonObject();
            JsonArray ping = new JsonArray();
            if (won.isEmpty()) {
                msg.addProperty("content", "😕 Giveaway **" + g.lot + "** terminé : personne n'a participé.");
            } else {
                List<String> mentions = new ArrayList<>();
                for (String id : won) { mentions.add("<@" + id + ">"); ping.add(id); }
                msg.addProperty("content", "🎉 Félicitations " + String.join(", ", mentions) + " ! Tu remportes **" + g.lot
                        + "** (" + participants.size() + " participant" + (participants.size() > 1 ? "s" : "") + "). Contacte le staff pour récupérer ton lot.");
            }
            JsonObject mentions = new JsonObject();
            mentions.add("parse", new JsonArray());
            mentions.add("users", ping);
            msg.add("allowed_mentions", mentions);
            JsonObject ref = new JsonObject();
            ref.addProperty("message_id", g.messageId);
            ref.addProperty("fail_if_not_exists", false);
            msg.add("message_reference", ref);
            rest("POST", "/channels/" + g.channelId + "/messages", msg);
            log("🎉 Giveaway **" + g.lot + "** terminé : " + (won.isEmpty() ? "aucun participant" : String.join(", ", won.stream().map(id -> "<@" + id + ">").toList())));
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Fin du giveaway impossible : {}", e.getMessage());
            log("⚠️ Le giveaway **" + g.lot + "** n'a pas pu être tiré au sort (message supprimé ?).");
        }
    }

    private static JsonObject giveawayEmbed(GiveawayStore.Giveaway g, List<String> winners) {
        JsonObject embed = new JsonObject();
        embed.addProperty("title", "🎉 GIVEAWAY — " + g.lot);
        StringBuilder d = new StringBuilder();
        if (winners == null) {
            d.append("Réagis avec ").append(GIFT).append(" pour participer !\n\n")
                    .append("⏳ Fin <t:").append(g.endAt / 1000).append(":R> (<t:").append(g.endAt / 1000).append(":f>)\n")
                    .append("🏆 ").append(g.winners).append(" gagnant").append(g.winners > 1 ? "s" : "");
            embed.addProperty("color", 0xC9A227);
        } else {
            d.append("Giveaway terminé.\n\n🏆 ")
                    .append(winners.isEmpty() ? "Aucun participant" : "Gagnant" + (winners.size() > 1 ? "s" : "") + " : "
                            + String.join(", ", winners.stream().map(id -> "<@" + id + ">").toList()));
            embed.addProperty("color", 0x8B1A1A);
        }
        d.append("\n\nLancé par <@").append(g.startedBy).append(">");
        embed.addProperty("description", d.toString());
        JsonObject footer = new JsonObject();
        footer.addProperty("text", winners == null ? "Une réaction = une participation" : "Giveaway terminé");
        embed.add("footer", footer);
        return embed;
    }

    private static JsonArray one(JsonObject o) { JsonArray a = new JsonArray(); a.add(o); return a; }

    private static JsonObject noMentions() { JsonObject m = new JsonObject(); m.add("parse", new JsonArray()); return m; }

    // ------------------------------------------------------------------ parrainage (/lien)

    /** Nombre d'utilisations de chaque invitation, pour savoir par laquelle un nouveau membre est arrivé. */
    private final Map<String, Integer> inviteUses = new ConcurrentHashMap<>();

    private Map<String, Integer> fetchInviteUses() throws Exception {
        Map<String, Integer> out = new HashMap<>();
        JsonElement res = rest("GET", "/guilds/" + cfg.idServeurDiscord + "/invites", null);
        if (res != null && res.isJsonArray()) {
            for (JsonElement e : res.getAsJsonArray()) {
                JsonObject inv = e.getAsJsonObject();
                out.put(inv.get("code").getAsString(), inv.has("uses") ? inv.get("uses").getAsInt() : 0);
            }
        }
        return out;
    }

    private void refreshInvites() {
        try {
            Map<String, Integer> now = fetchInviteUses();
            inviteUses.clear();
            inviteUses.putAll(now);
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Invitations illisibles (le bot doit avoir « Gérer le serveur ») : {}", e.getMessage());
        }
    }

    /** Nouveau membre : quelle invitation de parrainage a servi ? */
    private void creditReferral(JsonObject member) {
        try {
            JsonObject user = member.getAsJsonObject("user");
            if (user == null || (user.has("bot") && user.get("bot").getAsBoolean())) return;
            String newId = user.get("id").getAsString();
            Map<String, Integer> now = fetchInviteUses();
            String sponsor = null;
            for (Map.Entry<String, Integer> e : now.entrySet()) {
                int before = inviteUses.getOrDefault(e.getKey(), 0);
                if (e.getValue() > before) {
                    String owner = ReferralStore.ownerOf(e.getKey());
                    if (owner != null) { sponsor = owner; break; }
                }
            }
            inviteUses.clear();
            inviteUses.putAll(now);
            if (sponsor != null && ReferralStore.credit(sponsor, newId)) {
                int[] c = ReferralStore.counts(sponsor);
                log("🤝 <@" + newId + "> a rejoint le Discord grâce à <@" + sponsor + "> (" + c[0] + " invitation" + (c[0] > 1 ? "s" : "") + ")");
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Parrainage non comptabilisé : {}", e.getMessage());
        }
    }

    /**
     * Lien de parrainage d'un membre (créé à la première demande).
     * @return { lien, total, encore présents } ou null si Discord refuse
     */
    public Object[] referral(String memberId, String fallbackChannel) throws Exception {
        String code = ReferralStore.codeOf(memberId);
        if (code != null && !inviteUses.isEmpty() && !inviteUses.containsKey(code)) code = null; // invitation supprimée
        if (code == null) {
            String channel = cfg.idSalonInvitation != null && !cfg.idSalonInvitation.isBlank() ? cfg.idSalonInvitation : null;
            if (channel == null) {
                JsonElement guild = rest("GET", "/guilds/" + cfg.idServeurDiscord, null);
                JsonObject go = guild != null && guild.isJsonObject() ? guild.getAsJsonObject() : null;
                channel = str(go, "system_channel_id");
                if (channel == null) channel = str(go, "rules_channel_id");
            }
            if (channel == null) channel = fallbackChannel;
            if (channel == null) return null;
            JsonObject body = new JsonObject();
            body.addProperty("max_age", 0);
            body.addProperty("max_uses", 0);
            body.addProperty("unique", true);
            JsonElement inv = rest("POST", "/channels/" + channel + "/invites", body);
            code = inv.getAsJsonObject().get("code").getAsString();
            ReferralStore.setCode(memberId, code);
            inviteUses.put(code, 0);
        }
        int[] c = ReferralStore.counts(memberId);
        return new Object[]{"https://discord.gg/" + code, c[0], c[1]};
    }

    private void cmdLien(JsonObject i, String authorId) throws Exception {
        Object[] r;
        try {
            r = referral(authorId, str(i, "channel_id"));
        } catch (Exception e) {
            reply(i, "❌ Impossible de créer ton lien : le bot doit avoir la permission « Créer une invitation ».");
            return;
        }
        if (r == null) { reply(i, "❌ Impossible de créer ton lien pour le moment."); return; }
        int total = (int) r[1], here = (int) r[2];
        reply(i, "🤝 **Ton lien de parrainage Citizen :**\n" + r[0] + "\n\n"
                + "👥 Personnes invitées : **" + total + "**" + (total != here ? " (" + here + " encore sur le Discord)" : "") + "\n"
                + "Partage ce lien : chaque personne qui rejoint le Discord avec est comptée pour toi.");
    }

    /** Envoie un message privé au membre. @return false si ses MP sont fermés */
    boolean sendPrivatePublic(String userId, String content) { return sendPrivate(userId, content); }

    private boolean sendPrivate(String userId, String content) {
        try {
            JsonObject open = new JsonObject();
            open.addProperty("recipient_id", userId);
            JsonElement ch = rest("POST", "/users/@me/channels", open);
            JsonObject msg = new JsonObject();
            msg.addProperty("content", content);
            rest("POST", "/channels/" + ch.getAsJsonObject().get("id").getAsString() + "/messages", msg);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void defer(JsonObject interaction) throws Exception {
        JsonObject data = new JsonObject();
        data.addProperty("flags", 64);
        JsonObject body = new JsonObject();
        body.addProperty("type", 5);
        body.add("data", data);
        rest("POST", "/interactions/" + str(interaction, "id") + "/" + str(interaction, "token") + "/callback", body);
    }

    /** Remplace le message « réfléchit… » par la réponse finale. */
    private void reply(JsonObject interaction, String content) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("content", content);
        String app = appId != null ? appId : str(interaction, "application_id");
        rest("PATCH", "/webhooks/" + app + "/" + str(interaction, "token") + "/messages/@original", body);
    }

    // ------------------------------------------------------------------ outils

    public void log(String text) {
        CitizenDiscord.LOGGER.info("[CitizenDiscord] {}", text.replace("**", ""));
        if (cfg.idSalonLogs == null || cfg.idSalonLogs.isBlank()) return;
        try {
            JsonObject body = new JsonObject();
            body.addProperty("content", text);
            JsonObject mentions = new JsonObject();
            mentions.add("parse", new JsonArray()); // ne ping personne
            body.add("allowed_mentions", mentions);
            rest("POST", "/channels/" + cfg.idSalonLogs + "/messages", body);
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Salon de logs inaccessible : {}", e.getMessage());
        }
    }

    JsonElement rest(String method, String path, JsonElement body) throws Exception {
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bot " + cfg.tokenBot.trim())
                    .header("User-Agent", "DiscordBot (https://github.com/yann62155-collab, 1.0) CitizenDiscord")
                    .header("Content-Type", "application/json");
            b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body.toString()));
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() == 429) {
                double wait = 1;
                try { wait = JsonParser.parseString(res.body()).getAsJsonObject().get("retry_after").getAsDouble(); } catch (Exception ignored) {}
                Thread.sleep((long) (wait * 1000) + 100);
                continue;
            }
            if (res.statusCode() >= 400) throw new IllegalStateException("HTTP " + res.statusCode() + " " + res.body());
            return res.body() == null || res.body().isBlank() ? null : JsonParser.parseString(res.body());
        }
        throw new IllegalStateException("trop de requêtes (rate limit Discord)");
    }

    static String str(JsonObject o, String key) {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }
}