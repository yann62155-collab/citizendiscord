package fr.citizen.discord;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Pont vocal : une équipe de bots Discord (« Citizen Voix 1, 2… ») rejoint automatiquement les salons
 * de proximité occupés et y fait entendre les joueurs PC (micro de Citizen Voix) qui sont proches en jeu.
 * La partie Discord tourne dans un petit programme Node.js lancé par le mod (chiffrement vocal Discord).
 */
public final class VoiceRelay {

    /** Position d'un joueur en jeu, avec son identifiant Minecraft. */
    public record Player(UUID uuid, String name, String dimension, double x, double y, double z) {
    }

    private final DiscordConfig cfg;
    private final ProximityVoice proximity;
    private final List<String> tokens;
    private volatile boolean running = true;
    private ServerSocket server;
    private Process process;
    private volatile DataOutputStream out;

    /** Bot n° i -> identifiant Discord du bot (une fois connecté). */
    private final Map<Integer, String> botIds = new ConcurrentHashMap<>();
    /** Bot n° i -> salon où il est (ou en train d'entrer). */
    private final Map<Integer, String> assigned = new ConcurrentHashMap<>();
    /** Voix des joueurs PC en attente : joueur -> trames de 20 ms (16 kHz). */
    private final Map<UUID, ConcurrentLinkedQueue<short[]>> mic = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> whisper = new ConcurrentHashMap<>();
    private volatile Map<UUID, Player> players = Map.of();
    private volatile Map<String, Player> byName = Map.of();

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "CitizenDiscord-PontVocal");
        t.setDaemon(true);
        return t;
    });

    VoiceRelay(DiscordConfig cfg, ProximityVoice proximity, List<String> tokens) {
        this.cfg = cfg;
        this.proximity = proximity;
        this.tokens = tokens;
    }

    public Set<String> botUserIds() {
        return new HashSet<>(botIds.values());
    }

    // ------------------------------------------------------------------ démarrage

    void start() {
        Thread t = new Thread(this::run, "CitizenDiscord-PontVocal-Demarrage");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        try {
            Path node = NodeRuntime.ensureNode();
            Path dir = NodeRuntime.ensureBridge(node);
            // 127.0.0.1 en dur : sur certains hébergeurs Java prend ::1 (IPv6) et Node ne le trouve pas
            server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            ProcessBuilder pb = new ProcessBuilder(node.toString(), "bot.js").directory(dir.toFile()).redirectErrorStream(true);
            pb.environment().put("CITIZEN_TOKENS", new com.google.gson.Gson().toJson(tokens));
            pb.environment().put("CITIZEN_GUILD", cfg.idServeurDiscord);
            pb.environment().put("CITIZEN_PORT", String.valueOf(server.getLocalPort()));
            process = pb.start();
            pipeOutput(process.getInputStream());
            // attend que le pont Node se connecte ; s'il s'arrête avant, on dit pourquoi
            server.setSoTimeout(1000);
            Socket socket = null;
            long deadline = System.currentTimeMillis() + 90_000;
            while (socket == null) {
                try {
                    socket = server.accept();
                } catch (java.net.SocketTimeoutException timeout) {
                    if (!process.isAlive()) {
                        Thread.sleep(300);
                        throw new IOException("Node.js s'est arrêté (code " + process.exitValue() + ")" + lastLines());
                    }
                    if (System.currentTimeMillis() > deadline) throw new IOException("Node.js ne répond pas" + lastLines());
                }
            }
            socket.setTcpNoDelay(true);
            out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream(), 65536));
            hookCitizenVoix();
            timer.scheduleAtFixedRate(this::mixTick, 20, 20, TimeUnit.MILLISECONDS);
            timer.scheduleWithFixedDelay(this::assignTick, 2, 1, TimeUnit.SECONDS);
            CitizenDiscord.LOGGER.info("[CitizenDiscord] Pont vocal démarré ({} bots).", tokens.size());
            read(new DataInputStream(socket.getInputStream()));
        } catch (Exception e) {
            if (running) {
                CitizenDiscord.LOGGER.warn("[CitizenDiscord] Pont vocal indisponible : {}", e.getMessage());
                DiscordBot b = CitizenDiscord.bot();
                if (b != null) b.log("⚠️ Pont vocal (bots Citizen Voix) indisponible : " + e.getMessage());
            }
        }
    }

    private final java.util.ArrayDeque<String> output = new java.util.ArrayDeque<>();

    private String lastLines() {
        synchronized (output) {
            if (output.isEmpty()) return "";
            StringBuilder sb = new StringBuilder(" — derniers messages :");
            for (String l : output) {
                String t = l.strip();
                if (!t.isEmpty()) sb.append("\n    ").append(t.length() > 220 ? t.substring(0, 220) + "…" : t);
            }
            return sb.toString();
        }
    }

    private void pipeOutput(InputStream in) {
        Thread t = new Thread(() -> {
            try (var r = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    for (String tk : tokens) if (tk != null && tk.length() > 8) line = line.replace(tk, "***");
                    synchronized (output) {
                        output.addLast(line);
                        while (output.size() > 12) output.removeFirst();
                    }
                    CitizenDiscord.LOGGER.info("[PontVocal] {}", line);
                }
            } catch (IOException ignored) {
            }
        }, "CitizenDiscord-PontVocal-Journal");
        t.setDaemon(true);
        t.start();
    }

    /** Citizen Voix nous transmet le micro des joueurs PC (sans dépendance : simple appel par réflexion). */
    private void hookCitizenVoix() {
        try {
            Class<?> api = Class.forName("fr.citizen.voice.api.VoiceBridge");
            Consumer<Object[]> tap = args -> {
                UUID speaker = (UUID) args[0];
                short[] pcm = (short[]) args[1];
                ConcurrentLinkedQueue<short[]> q = mic.computeIfAbsent(speaker, k -> new ConcurrentLinkedQueue<>());
                if (q.size() < 15) q.add(pcm);
                whisper.put(speaker, args.length > 2 && Boolean.TRUE.equals(args[2]));
            };
            api.getMethod("setTap", Consumer.class).invoke(null, tap);
        } catch (ReflectiveOperationException | LinkageError e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Pont vocal : Citizen Voix 2.1+ introuvable, les joueurs PC ne seront pas entendus sur Discord.");
        }
    }

    private void read(DataInputStream in) throws IOException {
        while (running) {
            int type = in.readUnsignedByte();
            int len = in.readInt();
            byte[] body = in.readNBytes(len);
            if (type != 1) continue;
            JsonObject msg = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            String t = DiscordBot.str(msg, "type");
            int bot = msg.has("bot") ? msg.get("bot").getAsInt() : -1;
            switch (t == null ? "" : t) {
                case "ready" -> {
                    botIds.put(bot, DiscordBot.str(msg, "id"));
                    CitizenDiscord.LOGGER.info("[CitizenDiscord] Bot vocal {} prêt : {}", bot + 1, DiscordBot.str(msg, "name"));
                }
                case "left" -> assigned.remove(bot);
                case "log" -> CitizenDiscord.LOGGER.info("[PontVocal] {}", DiscordBot.str(msg, "text"));
                default -> {
                }
            }
        }
    }

    // ------------------------------------------------------------------ répartition des bots

    /** Chaque seconde : un bot libre dans chaque salon occupé, les bots des salons vides repartent. */
    private void assignTick() {
        try {
            Map<String, List<String>> occupied = proximity.humansByPrivateChannel(botUserIds());
            for (Map.Entry<Integer, String> e : new ArrayList<>(assigned.entrySet())) {
                if (!occupied.containsKey(e.getValue())) {
                    assigned.remove(e.getKey());
                    command("leave", e.getKey(), null);
                }
            }
            Set<String> covered = new HashSet<>(assigned.values());
            List<Integer> free = new ArrayList<>();
            for (Integer bot : new TreeSet<>(botIds.keySet())) if (!assigned.containsKey(bot)) free.add(bot);
            // en priorité les salons où un joueur PC est proche
            List<String> wanted = new ArrayList<>(occupied.keySet());
            wanted.removeAll(covered);
            wanted.sort(Comparator.comparing((String ch) -> !hasPcNear(occupied.get(ch))));
            for (String channel : wanted) {
                if (free.isEmpty()) break;
                int bot = free.remove(0);
                assigned.put(bot, channel);
                proximity.allowBot(channel, botIds.get(bot));
                command("join", bot, channel);
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Pont vocal : {}", e.getMessage());
        }
    }

    private boolean hasPcNear(List<String> members) {
        List<Player> listeners = positions(members);
        for (Player p : players.values()) {
            if (isDiscordSpeaker(p)) continue;
            for (Player l : listeners) if (distance(p, l) <= cfg.vocalDistance) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ son

    /** Positions des joueurs, mises à jour par le serveur toutes les demi-secondes. */
    public void updatePlayers(List<Player> list) {
        Map<UUID, Player> a = new HashMap<>();
        Map<String, Player> b = new HashMap<>();
        for (Player p : list) {
            a.put(p.uuid(), p);
            b.put(WhitelistStore.normalize(p.name()), p);
        }
        players = a;
        byName = b;
    }

    /** Toutes les 20 ms : pour chaque bot dans un salon, le mélange des joueurs PC proches des membres. */
    private void mixTick() {
        try {
            Map<UUID, short[]> frames = new HashMap<>();
            for (Map.Entry<UUID, ConcurrentLinkedQueue<short[]>> e : mic.entrySet()) {
                short[] f = e.getValue().poll();
                if (f != null) frames.put(e.getKey(), f);
            }
            if (frames.isEmpty() || assigned.isEmpty()) return;
            Map<String, List<String>> occupied = proximity.humansByPrivateChannel(botUserIds());
            for (Map.Entry<Integer, String> a : assigned.entrySet()) {
                List<Player> listeners = positions(occupied.getOrDefault(a.getValue(), List.of()));
                if (listeners.isEmpty()) continue;
                int[] mix = null;
                for (Map.Entry<UUID, short[]> f : frames.entrySet()) {
                    Player speaker = players.get(f.getKey());
                    if (speaker == null || isDiscordSpeaker(speaker)) continue; // déjà entendu sur Discord
                    double max = Boolean.TRUE.equals(whisper.get(f.getKey())) ? 3 : cfg.vocalDistance;
                    double best = Double.MAX_VALUE;
                    for (Player l : listeners) best = Math.min(best, distance(speaker, l));
                    if (best >= max) continue;
                    float gain = (float) Math.max(0, 1.0 - best / max);
                    short[] pcm = f.getValue();
                    if (mix == null) mix = new int[pcm.length];
                    for (int i = 0; i < pcm.length && i < mix.length; i++) mix[i] += Math.round(pcm[i] * gain);
                }
                if (mix != null) sendAudio(a.getKey(), mix);
            }
        } catch (Exception e) {
            CitizenDiscord.LOGGER.debug("[CitizenDiscord] Pont vocal : {}", e.toString());
        }
    }

    /** Joueur déjà dans un salon de proximité Discord : sa voix y passe déjà, on ne la double pas. */
    private boolean isDiscordSpeaker(Player p) {
        String owner = WhitelistStore.ownerOf(p.name());
        return owner != null && proximity.inProximityVoice(owner);
    }

    private List<Player> positions(List<String> discordIds) {
        List<Player> out = new ArrayList<>();
        for (String id : discordIds) {
            for (String pseudo : namesOf(id)) {
                Player p = byName.get(WhitelistStore.normalize(pseudo));
                if (p != null) {
                    out.add(p);
                    break;
                }
            }
        }
        return out;
    }

    private static List<String> namesOf(String discordId) {
        List<String> names = new ArrayList<>(WhitelistStore.pseudosOf(discordId));
        WhitelistStore.Link l = WhitelistStore.link(discordId);
        if (l != null) {
            if (l.java != null) names.add(l.java);
            if (l.console != null) names.add(l.console);
        }
        return names;
    }

    private static double distance(Player a, Player b) {
        if (!a.dimension().equals(b.dimension())) return Double.MAX_VALUE;
        double dx = a.x() - b.x(), dy = a.y() - b.y(), dz = a.z() - b.z();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** 16 kHz mono -> 48 kHz stéréo 16 bits (ce qu'attend Discord). */
    private void sendAudio(int bot, int[] mix16k) {
        byte[] pcm = new byte[mix16k.length * 3 * 4];
        int o = 0;
        for (int i = 0; i < mix16k.length; i++) {
            int a = clamp(mix16k[i]);
            int b = i + 1 < mix16k.length ? clamp(mix16k[i + 1]) : a;
            for (int k = 0; k < 3; k++) {
                int v = a + (b - a) * k / 3;
                pcm[o++] = (byte) v;
                pcm[o++] = (byte) (v >> 8);
                pcm[o++] = (byte) v;
                pcm[o++] = (byte) (v >> 8);
            }
        }
        DataOutputStream d = out;
        if (d == null) return;
        try {
            synchronized (this) {
                d.writeByte(2);
                d.writeInt(pcm.length + 1);
                d.writeByte(bot);
                d.write(pcm);
                d.flush();
            }
        } catch (IOException ignored) {
        }
    }

    private static int clamp(int v) {
        return Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, v));
    }

    private void command(String type, int bot, String channel) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("bot", bot);
        if (channel != null) o.addProperty("channel", channel);
        byte[] body = o.toString().getBytes(StandardCharsets.UTF_8);
        DataOutputStream d = out;
        if (d == null) return;
        try {
            synchronized (this) {
                d.writeByte(1);
                d.writeInt(body.length);
                d.write(body);
                d.flush();
            }
        } catch (IOException ignored) {
        }
    }

    void stop() {
        running = false;
        timer.shutdownNow();
        try {
            Class.forName("fr.citizen.voice.api.VoiceBridge").getMethod("setTap", Consumer.class).invoke(null, (Object) null);
        } catch (ReflectiveOperationException | LinkageError ignored) {
        }
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
        if (process != null) process.destroy();
    }
}
