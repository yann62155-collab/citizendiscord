package fr.citizen.discord;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** /lien en jeu : le lien de parrainage Discord du joueur et ses invitations. */
public final class LienCommand {
    private LienCommand() {}

    public static void register(CommandDispatcher<CommandSourceStack> d) {
        d.register(Commands.literal("lien").executes(ctx -> {
            ServerPlayer player = ctx.getSource().getPlayerOrException();
            DiscordBot bot = CitizenDiscord.bot();
            if (bot == null || !bot.isConnected()) {
                player.sendSystemMessage(Component.literal("Le bot Discord n'est pas disponible, réessaie plus tard.").withStyle(ChatFormatting.RED));
                return 0;
            }
            String discordId = WhitelistStore.ownerOf(player.getGameProfile().getName());
            if (discordId == null) {
                player.sendSystemMessage(Component.literal("Ton compte n'est lié à aucun compte Discord. Sur Discord, tape /lien pour avoir ton lien de parrainage.")
                        .withStyle(ChatFormatting.YELLOW));
                return 0;
            }
            UUID uuid = player.getUUID();
            MinecraftServer server = ctx.getSource().getServer();
            CompletableFuture.supplyAsync(() -> {
                try { return bot.referral(discordId, null); } catch (Exception e) { return null; }
            }).thenAccept(r -> server.execute(() -> {
                ServerPlayer p = server.getPlayerList().getPlayer(uuid);
                if (p == null) return;
                if (r == null) {
                    p.sendSystemMessage(Component.literal("Impossible de créer ton lien pour le moment.").withStyle(ChatFormatting.RED));
                    return;
                }
                String url = (String) r[0];
                int total = (int) r[1], here = (int) r[2];
                p.sendSystemMessage(Component.literal("⚜ Ton lien de parrainage Discord : ").withStyle(ChatFormatting.GOLD)
                        .append(Component.literal(url).withStyle(Style.EMPTY.withColor(ChatFormatting.AQUA).withUnderlined(true)
                                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Ouvrir le lien"))))));
                p.sendSystemMessage(Component.literal("Personnes invitées : ").withStyle(ChatFormatting.GRAY)
                        .append(Component.literal(String.valueOf(total)).withStyle(ChatFormatting.WHITE))
                        .append(Component.literal(total != here ? " (" + here + " encore sur le Discord)" : "").withStyle(ChatFormatting.GRAY)));
            }));
            return 1;
        }));
    }
}
