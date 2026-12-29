package fr.citizen.discord;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import net.neoforged.fml.loading.FMLPaths;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Fichier config/citizendiscord/config.json (modifiable par FTP, puis /cdiscord reload). */
public class DiscordConfig {

    /** Une liste écrite à la main comme simple texte ("123" ou "123, 456") est acceptée comme liste. */
    private static final java.lang.reflect.Type STRING_LIST = new com.google.gson.reflect.TypeToken<List<String>>() { }.getType();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping()
            .registerTypeAdapter(STRING_LIST, (com.google.gson.JsonDeserializer<List<String>>) (json, type, ctx) -> {
                List<String> out = new ArrayList<>();
                if (json == null || json.isJsonNull()) return out;
                if (json.isJsonArray()) {
                    for (com.google.gson.JsonElement e : json.getAsJsonArray()) {
                        if (e != null && !e.isJsonNull()) out.add(e.getAsString());
                    }
                    return out;
                }
                for (String part : json.getAsString().split(",")) {
                    if (!part.isBlank()) out.add(part.trim());
                }
                return out;
            })
            .create();
    private static DiscordConfig instance = new DiscordConfig();

    @SerializedName("whitelist_active")
    public boolean whitelistActive = true;

    @SerializedName("token_bot")
    public String tokenBot = "COLLE_ICI_LE_TOKEN_DU_BOT";

    @SerializedName("id_serveur_discord")
    public String idServeurDiscord = "";

    @SerializedName("nom_role")
    public String nomRole = "Aventurier";

    @SerializedName("id_role")
    public String idRole = "";

    /** Rôle donné automatiquement à chaque nouvel arrivant sur le Discord. */
    @SerializedName("role_nouveaux_actif")
    public boolean roleNouveauxActif = true;

    @SerializedName("nom_role_nouveaux")
    public String nomRoleNouveaux = "Nouveau";

    @SerializedName("id_role_nouveaux")
    public String idRoleNouveaux = "";

    @SerializedName("lien_discord")
    public String lienDiscord = "https://discord.gg/TON_INVITATION";

    /** Salon vers lequel pointent les liens de parrainage (/lien). Vide = salon d'accueil du Discord. */
    @SerializedName("id_salon_invitation")
    public String idSalonInvitation = "";

    @SerializedName("id_salon_logs")
    public String idSalonLogs = "";

    /** Intégration Twitch : rôle autorisé à s'inscrire et salon des annonces. */
    @SerializedName("id_role_streameur")
    public String idRoleStreameur = "1574470919462592644";

    @SerializedName("id_salon_annonces_live")
    public String idSalonAnnoncesLive = "1443225866220863601";

    /** Identifiants d'application Twitch (jamais affichés dans les logs ni envoyés à Discord). */
    @SerializedName("twitch_client_id")
    public String twitchClientId = "";

    @SerializedName("twitch_client_secret")
    public String twitchClientSecret = "";

    @SerializedName("twitch_intervalle_verification_secondes")
    public int twitchIntervalleVerificationSecondes = 60;

    /** false : seul /pseudo compte (le surnom Discord n'est souvent pas le pseudo Minecraft). */
    @SerializedName("deviner_pseudo_depuis_surnom")
    public boolean pseudoDepuisSurnom = false;

    /**
     * Rôles Discord (noms ou identifiants) considérés comme staff, en plus des membres
     * qui ont la permission « Gérer les rôles » ou « Administrateur ».
     * Le staff peut utiliser /pseudo pour un autre membre, même après validation.
     */
    @SerializedName("roles_staff")
    public List<String> rolesStaff = new ArrayList<>();

    /**
     * Roles Discord de metier, donnes automatiquement d'apres les entreprises du joueur dans Citizen Economy.
     * DESACTIVE par defaut. Le bot ne cree JAMAIS de role et ne touche qu'aux roles listes ci-dessous (nom ou identifiant) :
     * il faut donc les avoir crees a la main, et placer le role du bot AU-DESSUS d'eux.
     */
    @SerializedName("roles_metiers_actif")
    public boolean rolesMetiersActif = false;

    @SerializedName("roles_metiers")
    public Map<String, String> rolesMetiers = defaultJobRoles();

    static Map<String, String> defaultJobRoles() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("forgeron", "Forgeron");
        m.put("menuisier", "Menuisier");
        m.put("restaurant", "Restaurateur");
        m.put("taverne", "Tavernier");
        m.put("potionniste", "Potionniste");
        m.put("poissonnier", "Poissonnier");
        return m;
    }

    /**
     * Chat vocal de proximité par Discord (PC et console) : chaque joueur a son salon vocal privé,
     * les joueurs proches en jeu sont réunis automatiquement dans le même salon.
     * Le bot a besoin des permissions « Gérer les salons » et « Déplacer des membres ».
     */
    @SerializedName("vocal_proximite_actif")
    public boolean vocalActif = true;
    @SerializedName("vocal_distance")
    public double vocalDistance = 20;
    /** Distance à laquelle un groupe se sépare (un peu plus grande, pour éviter les va-et-vient). */
    @SerializedName("vocal_distance_separation")
    public double vocalDistanceSeparation = 26;
    @SerializedName("vocal_nom_categorie")
    public String vocalCategorie = "🔊 Chat de proximité";
    @SerializedName("vocal_nom_salon_accueil")
    public String vocalSalonAccueil = "🎙️ Rejoindre la proximité";
    @SerializedName("vocal_nom_salon_texte")
    public String vocalSalonTexte = "🎙️・chat-vocal";
    @SerializedName("vocal_message_bouton")
    public String vocalMessageBouton = "## 🎙️ Chat vocal de proximité\n"
            + "Clique sur **Créer un chat vocal** (ou rejoins le salon **🎙️ Rejoindre la proximité**) : tu reçois ton salon vocal privé.\n"
            + "En jeu, les joueurs proches de toi te rejoignent automatiquement dans ton salon, et repartent quand vous vous éloignez.\n"
            + "Sur **Xbox / PlayStation** : rejoins simplement le salon **🎙️ Rejoindre la proximité** (depuis Discord sur la console, ou depuis ton téléphone puis « Rejoindre sur Xbox / PlayStation »), le bot t'emmène dans ton salon.\n"
            + "Fonctionne aussi sur **PC** et **téléphone**. Ton pseudo doit être lié avec `/pseudo`.";
    /**
     * Codes (tokens) des bots vocaux « Citizen Voix 1, 2… » : ils rejoignent automatiquement les salons
     * de proximité et y font entendre les joueurs PC proches (micro de Citizen Voix). Un bot par salon occupé.
     */
    @SerializedName("vocal_bots_tokens")
    public List<String> vocalBots = new ArrayList<>();

    /** Message privé envoyé à un joueur qui enregistre un gamertag console (Bedrock) avec /pseudo. */
    @SerializedName("vocal_message_console")
    public String vocalMessageConsole = "## 🎙️ Chat vocal de proximité — joueurs console\n"
            + "Bienvenue **%pseudo%** ! Sur Citizen, le chat vocal des joueurs console passe par **Discord**.\n\n"
            + "**1.** Ouvre Discord (téléphone, Xbox, PlayStation ou PC) sur le serveur **Citizen**.\n"
            + "**2.** Rejoins le salon vocal **%accueil%** : %salon%\n"
            + "   *(ou clique sur « Créer un chat vocal » dans **%salon_texte%**)*\n"
            + "**3.** Le bot te met dans **ton salon vocal privé**.\n"
            + "**4.** Lance Minecraft et rejoins le serveur : les joueurs proches de toi en jeu te rejoignent automatiquement dans ton salon, "
            + "et repartent quand vous vous éloignez. Les joueurs PC proches sont aussi entendus grâce aux bots Citizen Voix.\n\n"
            + "🎮 **Xbox / PlayStation** : depuis Discord sur ton téléphone, rejoins le salon puis choisis « Rejoindre sur Xbox / PlayStation ».\n"
            + "💡 Garde le jeu et Discord ouverts en même temps. Ton micro Discord est ta voix en jeu.";

    @SerializedName("vocal_suppression_salon_vide_secondes")
    public int vocalSuppressionSecondes = 120;

    @SerializedName("message_prive_lien")
    public String messagePriveLien = "⚜️ Le staff de **Citizen** a lié ton compte Minecraft **%pseudo%** (%plateforme%) à ton Discord.";

    @SerializedName("message_prive_role")
    public String messagePriveRole = "⚜️ Bienvenue chez **Citizen** ! Tu as reçu le rôle **Aventurier**.\n"
            + "Pour être ajouté à la whitelist, tape sur le serveur Discord :\n"
            + "• `/pseudo pseudo:TonPseudoMinecraft` si tu joues sur **PC**\n"
            + "• `/pseudo pseudo:TonGamertag plateforme:Console` si tu joues sur **Xbox / PlayStation / Switch / téléphone**\n"
            + "Sur Bedrock avec Geyser, ajoute le préfixe `.` devant ton gamertag (ex. `.Yann`).\n"
            + "Ensuite, connecte-toi au serveur !";

    @SerializedName("retirer_si_role_retire")
    public boolean retirerSiRoleRetire = true;

    @SerializedName("retirer_si_quitte_le_discord")
    public boolean retirerSiQuitte = true;

    @SerializedName("exclure_si_retire")
    public boolean exclureSiRetire = true;

    @SerializedName("ops_toujours_autorises")
    public boolean opsAutorises = true;

    /** Préfixes ajoutés aux pseudos console par Geyser / Floodgate / ViaProxy. */
    @SerializedName("prefixes_console")
    public List<String> prefixesConsole = new ArrayList<>(List.of(".", "*", "BE_"));

    @SerializedName("message_kick")
    public List<String> messageKick = new ArrayList<>(List.of(
            "§6§l⚜ CITIZEN ⚜",
            "",
            "§cTu n'es pas encore dans la whitelist !",
            "",
            "§fPour jouer, passe la whitelist sur notre Discord :",
            "%lien%",
            "",
            "§7Ton pseudo : §e%pseudo%",
            "§7Sur Discord, tape §e/pseudo§7 avec ce pseudo, puis attends le rôle §6Aventurier§7.",
            "§7Ensuite, reconnecte-toi !"
    ));

    @SerializedName("message_retire")
    public String messageRetire = "§cTu as perdu le rôle Aventurier sur Discord : tu n'es plus dans la whitelist.";

    public static DiscordConfig get() { return instance; }

    public static Path dir() { return FMLPaths.CONFIGDIR.get().resolve("citizendiscord"); }

    public static synchronized void load() {
        Path file = dir().resolve("config.json");
        try {
            Files.createDirectories(dir());
            if (Files.exists(file)) {
                try (Reader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    DiscordConfig c = GSON.fromJson(r, DiscordConfig.class);
                    if (c != null) {
                        if (c.rolesStaff == null) c.rolesStaff = new ArrayList<>();
                        if (c.rolesMetiers == null) c.rolesMetiers = defaultJobRoles();
                        instance = c;
                    }
                }
            }
        } catch (Exception e) {
            // ne JAMAIS réécrire par-dessus un fichier illisible : on perdrait le token du bot et les réglages
            CitizenDiscord.LOGGER.error("[CitizenDiscord] config.json illisible ({}) : fichier laissé tel quel, corrigez-le puis /cdiscord reload", e.getMessage());
            return;
        }
        save(); // réécrit le fichier pour ajouter les nouvelles options éventuelles
    }

    /** Restreint les fichiers de configuration aux droits du propriétaire sur les systèmes POSIX. */
    public static void restrictFile(Path file) {
        try {
            Files.setPosixFilePermissions(file, EnumSet.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException ignored) {
            // Windows applique ses ACL NTFS ; les droits doivent être limités au compte du serveur.
        } catch (Exception e) {
            CitizenDiscord.LOGGER.warn("[CitizenDiscord] Impossible de restreindre les permissions de {}", file.getFileName());
        }
    }

    public static synchronized void save() {
        try {
            Files.createDirectories(dir());
            try (Writer w = Files.newBufferedWriter(dir().resolve("config.json"), StandardCharsets.UTF_8)) {
                GSON.toJson(instance, w);
            }
            restrictFile(dir().resolve("config.json"));
        } catch (Exception e) {
            CitizenDiscord.LOGGER.error("[CitizenDiscord] Impossible d'écrire config.json", e);
        }
    }

    public boolean tokenOk() {
        return tokenBot != null && tokenBot.length() > 30 && !tokenBot.startsWith("COLLE_ICI");
    }
}
