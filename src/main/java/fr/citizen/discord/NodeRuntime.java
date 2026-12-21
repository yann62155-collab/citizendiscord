package fr.citizen.discord;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.zip.GZIPInputStream;

/**
 * Node.js pour le pont vocal : téléchargé une seule fois depuis nodejs.org dans config/citizendiscord/node,
 * puis les modules du pont installés avec npm. Rien à installer à la main sur l'hébergeur.
 */
final class NodeRuntime {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build();

    private NodeRuntime() {
    }

    static Path root() {
        return DiscordConfig.dir().resolve("node");
    }

    /** Chemin de l'exécutable node, téléchargé si besoin. */
    static Path ensureNode() throws Exception {
        Path marker = root().resolve("version.txt");
        if (Files.exists(marker)) {
            Path bin = root().resolve(Files.readString(marker).trim()).resolve("bin/node");
            if (Files.isExecutable(bin)) return bin;
        }
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) throw new IOException("pont vocal disponible seulement sur un serveur Linux");
        String arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        String a = arch.contains("aarch64") || arch.contains("arm64") ? "arm64" : "x64";

        String version = null;
        JsonArray index = JsonParser.parseString(get("https://nodejs.org/dist/index.json")).getAsJsonArray();
        for (JsonElement e : index) {
            String v = e.getAsJsonObject().get("version").getAsString();
            boolean lts = !e.getAsJsonObject().get("lts").isJsonPrimitive() || !"false".equals(e.getAsJsonObject().get("lts").getAsString());
            if (v.startsWith("v22.") && lts) {
                version = v;
                break;
            }
        }
        if (version == null) throw new IOException("version de Node.js introuvable");
        String name = "node-" + version + "-linux-" + a;
        CitizenDiscord.LOGGER.info("[CitizenDiscord] Pont vocal : téléchargement de Node.js {} (une seule fois)...", version);
        HttpResponse<InputStream> res = HTTP.send(HttpRequest.newBuilder(URI.create("https://nodejs.org/dist/" + version + "/" + name + ".tar.gz"))
                .timeout(Duration.ofMinutes(10)).build(), HttpResponse.BodyHandlers.ofInputStream());
        if (res.statusCode() != 200) throw new IOException("téléchargement de Node.js : HTTP " + res.statusCode());
        Files.createDirectories(root());
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(res.body()))) {
            untar(in, root());
        }
        Path bin = root().resolve(name).resolve("bin/node");
        if (!Files.exists(bin)) throw new IOException("Node.js incomplet");
        bin.toFile().setExecutable(true, false);
        Files.writeString(marker, name);
        return bin;
    }

    /** Lecteur tar minimal (fichiers et dossiers ; les liens symboliques sont ignorés). */
    private static void untar(InputStream in, Path dest) throws IOException {
        byte[] header = new byte[512];
        String longName = null;
        Path base = dest.toAbsolutePath().normalize();
        while (true) {
            if (in.readNBytes(header, 0, 512) < 512) return;
            boolean empty = true;
            for (byte b : header) if (b != 0) { empty = false; break; }
            if (empty) return;
            String name = cstr(header, 0, 100);
            String prefix = cstr(header, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            long size = Long.parseLong(cstr(header, 124, 12).trim().isEmpty() ? "0" : cstr(header, 124, 12).trim(), 8);
            int mode = cstr(header, 100, 8).trim().isEmpty() ? 0644 : Integer.parseInt(cstr(header, 100, 8).trim(), 8);
            char type = (char) header[156];
            if (longName != null) {
                name = longName;
                longName = null;
            }
            long padded = (size + 511) / 512 * 512;
            if (type == 'L') {
                longName = new String(in.readNBytes((int) size), StandardCharsets.UTF_8).replace("\0", "");
                in.skipNBytes(padded - size);
                continue;
            }
            if (type == 'x') { // en-tête pax : nom long du fichier suivant
                String pax = new String(in.readNBytes((int) size), StandardCharsets.UTF_8);
                in.skipNBytes(padded - size);
                for (String rec : pax.split("\n")) {
                    int eq = rec.indexOf(" path=");
                    if (eq >= 0) longName = rec.substring(eq + 6);
                }
                continue;
            }
            Path target = base.resolve(name).normalize();
            if (!target.startsWith(base)) throw new IOException("archive invalide");
            if (type == '5') {
                Files.createDirectories(target);
            } else if (type == '0' || type == '\0') {
                Files.createDirectories(target.getParent());
                try (OutputStream out = Files.newOutputStream(target)) {
                    long left = size;
                    byte[] buf = new byte[65536];
                    while (left > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                        if (n < 0) throw new IOException("archive tronquée");
                        out.write(buf, 0, n);
                        left -= n;
                    }
                }
                if ((mode & 0100) != 0) target.toFile().setExecutable(true, false);
                in.skipNBytes(padded - size);
                continue;
            }
            in.skipNBytes(padded);
        }
    }

    private static String cstr(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && b[end] != 0) end++;
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    /** Copie les fichiers du pont et installe ses modules (seulement quand ils changent). */
    static Path ensureBridge(Path node) throws Exception {
        Path dir = DiscordConfig.dir().resolve("voicebridge");
        Files.createDirectories(dir);
        boolean changed = false;
        for (String f : new String[]{"bot.js", "package.json", "package-lock.json"}) {
            try (InputStream in = NodeRuntime.class.getResourceAsStream("/voicebridge/" + f)) {
                if (in == null) throw new IOException("fichier du pont manquant : " + f);
                byte[] data = in.readAllBytes();
                Path target = dir.resolve(f);
                if (!Files.exists(target) || !java.util.Arrays.equals(Files.readAllBytes(target), data)) {
                    Files.write(target, data);
                    if (!f.equals("bot.js")) changed = true;
                }
            }
        }
        if (changed || !Files.isDirectory(dir.resolve("node_modules/@discordjs/voice"))) {
            Path npm = node.getParent().getParent().resolve("lib/node_modules/npm/bin/npm-cli.js");
            CitizenDiscord.LOGGER.info("[CitizenDiscord] Pont vocal : installation des modules (une seule fois)...");
            ProcessBuilder pb = new ProcessBuilder(node.toString(), npm.toString(), "ci", "--omit=dev", "--no-audit", "--no-fund", "--loglevel=error")
                    .directory(dir.toFile()).redirectErrorStream(true);
            pb.environment().put("PATH", node.getParent() + java.io.File.pathSeparator + pb.environment().getOrDefault("PATH", ""));
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) throw new IOException("npm a échoué : " + out.lines().reduce("", (x, y) -> y));
        }
        return dir;
    }

    private static String get(String url) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) throw new IOException("HTTP " + r.statusCode() + " sur " + url);
        return r.body();
    }
}
