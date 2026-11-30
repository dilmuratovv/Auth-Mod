package uz.abdu.authmod;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundSetSubtitleTextPacket;
import net.minecraft.network.protocol.game.ClientboundSetTitleTextPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.CommandEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.ServerChatEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.living.LivingIncomingDamageEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Mod(AuthMod.MODID)
public class AuthMod {
    public static final String MODID = "authmod";

    private static final int LOGIN_TIMEOUT_SECONDS = 60;
    private static final int MAX_LOGIN_ATTEMPTS = 5;
    private static final long LOCKOUT_MILLIS = 5 * 60_000L;
    private static final int MIN_PASSWORD_LENGTH = 6;
    private static final int MAX_PASSWORD_LENGTH = 32;

    private static class PendingState {
        final ResourceKey<Level> dimension;
        final double x, y, z;
        final float yRot, xRot;
        final GameType gameMode;
        final NonNullList<ItemStack> savedItems;
        final long joinedAtMillis;
        long lastReminderMillis;

        PendingState(ServerPlayer player) {
            this.dimension = player.serverLevel().dimension();
            this.x = player.getX();
            this.y = player.getY();
            this.z = player.getZ();
            this.yRot = player.getYRot();
            this.xRot = player.getXRot();
            this.gameMode = player.gameMode.getGameModeForPlayer() == GameType.SPECTATOR
                    ? GameType.SURVIVAL
                    : player.gameMode.getGameModeForPlayer();

            Inventory inv = player.getInventory();
            this.savedItems = NonNullList.withSize(inv.getContainerSize(), ItemStack.EMPTY);
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack stack = inv.getItem(i);
                if (!stack.isEmpty()) {
                    this.savedItems.set(i, stack.copy());
                }
            }
            inv.clearContent();
            player.inventoryMenu.broadcastChanges();

            this.joinedAtMillis = System.currentTimeMillis();
            this.lastReminderMillis = 0L;
        }
    }

    private final AuthStorage storage = new AuthStorage();
    private final Map<UUID, PendingState> pendingPlayers = new ConcurrentHashMap<>();
    private final Map<String, UUID> authenticatedNames = new ConcurrentHashMap<>();

    public AuthMod() {
        storage.load();
        NeoForge.EVENT_BUS.register(this);
    }

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent event) {
        storage.load();
        pendingPlayers.clear();
        authenticatedNames.clear();
    }

    @SubscribeEvent(priority = EventPriority.LOW)
    public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        // If DeathBan already disconnected this player, do not touch their state.
        if (player.hasDisconnected()) {
            return;
        }
        MinecraftServer server = player.getServer();
        if (server == null) {
            return;
        }

        String name = player.getGameProfile().getName();
        String normalized = AuthStorage.normalize(name);

        // Prevent duplicate login with the same username (case-insensitive)
        UUID existing = authenticatedNames.get(normalized);
        if (existing != null && !existing.equals(player.getUUID())) {
            ServerPlayer onlineExisting = server.getPlayerList().getPlayer(existing);
            if (onlineExisting != null && !onlineExisting.hasDisconnected()) {
                player.connection.disconnect(Component.literal(
                        "§cBu nick bilan o'yinchi allaqachon serverda o'ynamoqda!"
                ));
                return;
            }
        }

        long lockout = storage.getLockoutRemainingMillis(name);
        if (lockout > 0L) {
            long sec = (lockout + 999L) / 1000L;
            player.connection.disconnect(Component.literal(
                    "§cJuda ko'p noto'g'ri parol kiritildi!\n§e" + sec + " soniyadan keyin urinib ko'ring."
            ));
            return;
        }

        // If player died before (e.g. DeathBan expired), perform vanilla respawn NOW
        // so bed / respawn anchor state is checked after the ban, not before.
        ServerPlayer activePlayer = player;
        if (player.isDeadOrDying()) {
            activePlayer = server.getPlayerList().respawn(player, false, Entity.RemovalReason.CHANGED_DIMENSION);
        }

        PendingState state = new PendingState(activePlayer);
        pendingPlayers.put(activePlayer.getUUID(), state);

        activePlayer.setGameMode(GameType.SPECTATOR);
        teleportToAuthSpawn(server, activePlayer);
        sendAuthPrompt(activePlayer, storage.isRegistered(name), LOGIN_TIMEOUT_SECONDS);
    }

    @SubscribeEvent
    public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        String normalized = AuthStorage.normalize(player.getGameProfile().getName());
        UUID authedUuid = authenticatedNames.get(normalized);
        if (player.getUUID().equals(authedUuid)) {
            authenticatedNames.remove(normalized);
        }

        PendingState state = pendingPlayers.remove(player.getUUID());
        if (state != null) {
            restorePlayerState(player, state);
        }
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post event) {
        if (pendingPlayers.isEmpty()) {
            return;
        }
        MinecraftServer server = event.getServer();
        long now = System.currentTimeMillis();

        for (Map.Entry<UUID, PendingState> entry : pendingPlayers.entrySet()) {
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null || player.hasDisconnected()) {
                pendingPlayers.remove(entry.getKey());
                continue;
            }

            PendingState state = entry.getValue();
            long elapsedSec = (now - state.joinedAtMillis) / 1000L;
            long remainingSec = LOGIN_TIMEOUT_SECONDS - elapsedSec;

            if (remainingSec <= 0) {
                restorePlayerState(player, state);
                pendingPlayers.remove(entry.getKey());
                player.connection.disconnect(Component.literal(
                        "§cVaqt tugadi! " + LOGIN_TIMEOUT_SECONDS + " soniya ichida login qilmadingiz."
                ));
                continue;
            }

            // Keep player locked at world spawn in Spectator mode
            if (player.gameMode.getGameModeForPlayer() != GameType.SPECTATOR) {
                player.setGameMode(GameType.SPECTATOR);
            }
            BlockPos spawn = server.overworld().getSharedSpawnPos();
            if (player.serverLevel() != server.overworld()
                    || player.distanceToSqr(spawn.getX() + 0.5, spawn.getY() + 1.0, spawn.getZ() + 0.5) > 2.25) {
                teleportToAuthSpawn(server, player);
            }

            // Actionbar every second, title + chat every 10 seconds
            boolean registered = storage.isRegistered(player.getGameProfile().getName());
            String actionText = registered
                    ? "§eLogin qiling: §f/login <parol> §7(" + remainingSec + "s)"
                    : "§eRo'yxatdan o'ting: §f/register <parol> <parol> §7(" + remainingSec + "s)";
            player.displayClientMessage(Component.literal(actionText), true);

            if (now - state.lastReminderMillis >= 10_000L) {
                state.lastReminderMillis = now;
                sendAuthPrompt(player, registered, remainingSec);
            }
        }
    }

    @SubscribeEvent
    public void onServerChat(ServerChatEvent event) {
        if (pendingPlayers.containsKey(event.getPlayer().getUUID())) {
            event.setCanceled(true);
            event.getPlayer().sendSystemMessage(Component.literal(
                    "§cChatda yozish uchun avval tizimga kiring!"
            ));
        }
    }

    @SubscribeEvent
    public void onCommand(CommandEvent event) {
        if (!(event.getParseResults().getContext().getSource().getEntity() instanceof ServerPlayer player)) {
            return;
        }
        if (!pendingPlayers.containsKey(player.getUUID())) {
            return;
        }
        String raw = event.getParseResults().getReader().getString().trim().toLowerCase(Locale.ROOT);
        if (raw.startsWith("/")) {
            raw = raw.substring(1);
        }
        if (raw.equals("login") || raw.startsWith("login ")
                || raw.equals("register") || raw.startsWith("register ")) {
            return;
        }
        event.setCanceled(true);
        player.sendSystemMessage(Component.literal(
                "§cAvval §e/login <parol> §cyoki §e/register <parol> <parol> §cbuyrug'ini bajaring!"
        ));
    }

    @SubscribeEvent
    public void onBlockBreak(BlockEvent.BreakEvent event) {
        if (event.getPlayer() instanceof ServerPlayer player && pendingPlayers.containsKey(player.getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onBlockPlace(BlockEvent.EntityPlaceEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && pendingPlayers.containsKey(player.getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onRightClickBlock(PlayerInteractEvent.RightClickBlock event) {
        if (pendingPlayers.containsKey(event.getEntity().getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onRightClickItem(PlayerInteractEvent.RightClickItem event) {
        if (pendingPlayers.containsKey(event.getEntity().getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onEntityInteract(PlayerInteractEvent.EntityInteract event) {
        if (pendingPlayers.containsKey(event.getEntity().getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
        if (pendingPlayers.containsKey(event.getEntity().getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onItemToss(ItemTossEvent event) {
        if (pendingPlayers.containsKey(event.getPlayer().getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onIncomingDamage(LivingIncomingDamageEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && pendingPlayers.containsKey(player.getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onAttackEntity(AttackEntityEvent event) {
        if (pendingPlayers.containsKey(event.getEntity().getUUID())) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(
                Commands.literal("register")
                        .then(Commands.argument("password", StringArgumentType.word())
                                .then(Commands.argument("confirm", StringArgumentType.word())
                                        .executes(ctx -> handleRegister(
                                                ctx,
                                                StringArgumentType.getString(ctx, "password"),
                                                StringArgumentType.getString(ctx, "confirm")
                                        ))))
        );

        event.getDispatcher().register(
                Commands.literal("login")
                        .then(Commands.argument("password", StringArgumentType.word())
                                .executes(ctx -> handleLogin(
                                        ctx,
                                        StringArgumentType.getString(ctx, "password")
                                )))
        );

        event.getDispatcher().register(
                Commands.literal("changepassword")
                        .then(Commands.argument("old", StringArgumentType.word())
                                .then(Commands.argument("newpass", StringArgumentType.word())
                                        .then(Commands.argument("confirm", StringArgumentType.word())
                                                .executes(ctx -> handleChangePassword(
                                                        ctx,
                                                        StringArgumentType.getString(ctx, "old"),
                                                        StringArgumentType.getString(ctx, "newpass"),
                                                        StringArgumentType.getString(ctx, "confirm")
                                                )))))
        );

        event.getDispatcher().register(
                Commands.literal("auth")
                        .requires(src -> src.hasPermission(2))
                        .then(Commands.literal("unregister")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .executes(ctx -> handleAdminUnregister(ctx, StringArgumentType.getString(ctx, "player")))))
                        .then(Commands.literal("resetpassword")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .then(Commands.argument("newpass", StringArgumentType.word())
                                                .executes(ctx -> handleAdminResetPassword(
                                                        ctx,
                                                        StringArgumentType.getString(ctx, "player"),
                                                        StringArgumentType.getString(ctx, "newpass")
                                                )))))
                        .then(Commands.literal("info")
                                .then(Commands.argument("player", StringArgumentType.word())
                                        .executes(ctx -> handleAdminInfo(ctx, StringArgumentType.getString(ctx, "player")))))
        );
    }

    private int handleRegister(CommandContext<CommandSourceStack> ctx, String password, String confirm) {
        if (!(ctx.getSource().getEntity() instanceof ServerPlayer player)) {
            ctx.getSource().sendFailure(Component.literal("Faqat o'yinchilar ishlata oladi."));
            return 0;
        }
        String name = player.getGameProfile().getName();
        if (storage.isRegistered(name)) {
            player.sendSystemMessage(Component.literal("§cSiz allaqachon ro'yxatdan o'tgansiz! §e/login <parol> §cishlating."));
            return 0;
        }
        if (!password.equals(confirm)) {
            player.sendSystemMessage(Component.literal("§cParollar bir xil emas!"));
            return 0;
        }
        if (password.length() < MIN_PASSWORD_LENGTH || password.length() > MAX_PASSWORD_LENGTH) {
            player.sendSystemMessage(Component.literal(
                    "§cParol uzunligi " + MIN_PASSWORD_LENGTH + " dan " + MAX_PASSWORD_LENGTH + " belgigacha bo'lishi kerak!"
            ));
            return 0;
        }

        storage.register(name, password, player.getIpAddress());
        completeAuth(player, "§aRo'yxatdan o'tish muvaffaqiyatli! Xush kelibsiz!");
        return 1;
    }

    private int handleLogin(CommandContext<CommandSourceStack> ctx, String password) {
        if (!(ctx.getSource().getEntity() instanceof ServerPlayer player)) {
            ctx.getSource().sendFailure(Component.literal("Faqat o'yinchilar ishlata oladi."));
            return 0;
        }
        if (!pendingPlayers.containsKey(player.getUUID())) {
            player.sendSystemMessage(Component.literal("§eSiz allaqachon tizimga kirgansiz!"));
            return 0;
        }
        String name = player.getGameProfile().getName();
        if (!storage.isRegistered(name)) {
            player.sendSystemMessage(Component.literal("§cSiz ro'yxatdan o'tmagansiz! §e/register <parol> <parol> §cishlating."));
            return 0;
        }
        if (!storage.verifyPassword(name, password)) {
            int attempts = storage.recordFailedAttempt(name, MAX_LOGIN_ATTEMPTS, LOCKOUT_MILLIS);
            if (attempts >= MAX_LOGIN_ATTEMPTS) {
                PendingState state = pendingPlayers.remove(player.getUUID());
                if (state != null) {
                    restorePlayerState(player, state);
                }
                player.connection.disconnect(Component.literal(
                        "§cJuda ko'p noto'g'ri parol! 5 daqiqaga bloklandingiz."
                ));
                return 0;
            }
            int remaining = MAX_LOGIN_ATTEMPTS - attempts;
            player.sendSystemMessage(Component.literal("§cParol noto'g'ri! Qolgan urinishlar: §f" + remaining));
            return 0;
        }

        storage.updateLoginMeta(name, player.getIpAddress());
        completeAuth(player, "§aXush kelibsiz! Tizimga muvaffaqiyatli kirdingiz.");
        return 1;
    }

    private int handleChangePassword(CommandContext<CommandSourceStack> ctx, String oldPass, String newPass, String confirm) {
        if (!(ctx.getSource().getEntity() instanceof ServerPlayer player)) {
            ctx.getSource().sendFailure(Component.literal("Faqat o'yinchilar ishlata oladi."));
            return 0;
        }
        if (pendingPlayers.containsKey(player.getUUID())) {
            player.sendSystemMessage(Component.literal("§cAvval /login qiling!"));
            return 0;
        }
        String name = player.getGameProfile().getName();
        if (!storage.verifyPassword(name, oldPass)) {
            player.sendSystemMessage(Component.literal("§cEski parol noto'g'ri!"));
            return 0;
        }
        if (!newPass.equals(confirm)) {
            player.sendSystemMessage(Component.literal("§cYangi parollar bir xil emas!"));
            return 0;
        }
        if (newPass.length() < MIN_PASSWORD_LENGTH || newPass.length() > MAX_PASSWORD_LENGTH) {
            player.sendSystemMessage(Component.literal(
                    "§cParol uzunligi " + MIN_PASSWORD_LENGTH + " dan " + MAX_PASSWORD_LENGTH + " belgigacha bo'lishi kerak!"
            ));
            return 0;
        }
        storage.setPassword(name, newPass);
        player.sendSystemMessage(Component.literal("§aParolingiz muvaffaqiyatli yangilandi!"));
        return 1;
    }

    private int handleAdminUnregister(CommandContext<CommandSourceStack> ctx, String targetName) {
        if (!storage.unregister(targetName)) {
            ctx.getSource().sendFailure(Component.literal("Akkaunt topilmadi: " + targetName));
            return 0;
        }
        ServerPlayer online = findOnlineByName(ctx.getSource().getServer(), targetName);
        if (online != null && !online.hasDisconnected()) {
            authenticatedNames.remove(AuthStorage.normalize(online.getGameProfile().getName()));
            online.connection.disconnect(Component.literal("§cAkkauntingiz admin tomonidan o'chirildi."));
        }
        ctx.getSource().sendSuccess(() -> Component.literal("§a" + targetName + " ro'yxatdan o'chirildi."), true);
        return 1;
    }

    private int handleAdminResetPassword(CommandContext<CommandSourceStack> ctx, String targetName, String newPass) {
        if (!storage.isRegistered(targetName)) {
            ctx.getSource().sendFailure(Component.literal("Akkaunt topilmadi: " + targetName));
            return 0;
        }
        if (newPass.length() < MIN_PASSWORD_LENGTH || newPass.length() > MAX_PASSWORD_LENGTH) {
            ctx.getSource().sendFailure(Component.literal("Parol uzunligi " + MIN_PASSWORD_LENGTH + "-" + MAX_PASSWORD_LENGTH + " bo'lishi kerak."));
            return 0;
        }
        storage.setPassword(targetName, newPass);
        ctx.getSource().sendSuccess(() -> Component.literal("§a" + targetName + " paroli yangilandi."), true);
        return 1;
    }

    private int handleAdminInfo(CommandContext<CommandSourceStack> ctx, String targetName) {
        AuthStorage.AccountRecord rec = storage.getAccount(targetName);
        if (rec == null) {
            ctx.getSource().sendFailure(Component.literal("Akkaunt topilmadi: " + targetName));
            return 0;
        }
        String lastLogin = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                .format(new Date(rec.lastLoginAt));
        boolean online = authenticatedNames.containsKey(AuthStorage.normalize(targetName));
        ctx.getSource().sendSuccess(() -> Component.literal(
                "§e--- " + rec.username + " ---\n" +
                "§7Online: " + (online ? "§aHa" : "§cYo'q") + "\n" +
                "§7Oxirgi IP: §f" + (rec.lastIp != null ? rec.lastIp : "Noma'lum") + "\n" +
                "§7Oxirgi kirish: §f" + lastLogin
        ), false);
        return 1;
    }

    private void completeAuth(ServerPlayer player, String message) {
        PendingState state = pendingPlayers.remove(player.getUUID());
        authenticatedNames.put(AuthStorage.normalize(player.getGameProfile().getName()), player.getUUID());
        if (state != null) {
            restorePlayerState(player, state);
        }
        player.sendSystemMessage(Component.literal(message));
        player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("§a§lXush kelibsiz!")));
        player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§fO'yinni davom ettirishingiz mumkin")));
    }

    private void restorePlayerState(ServerPlayer player, PendingState state) {
        MinecraftServer server = player.getServer();
        if (server != null) {
            ServerLevel targetLevel = server.getLevel(state.dimension);
            if (targetLevel == null) {
                targetLevel = server.overworld();
            }
            player.teleportTo(targetLevel, state.x, state.y, state.z, state.yRot, state.xRot);
        }
        player.setGameMode(state.gameMode);

        Inventory inv = player.getInventory();
        inv.clearContent();
        for (int i = 0; i < state.savedItems.size() && i < inv.getContainerSize(); i++) {
            ItemStack stack = state.savedItems.get(i);
            if (!stack.isEmpty()) {
                inv.setItem(i, stack);
            }
        }
        player.inventoryMenu.broadcastChanges();
    }

    private static void teleportToAuthSpawn(MinecraftServer server, ServerPlayer player) {
        ServerLevel overworld = server.overworld();
        BlockPos spawn = overworld.getSharedSpawnPos();
        player.teleportTo(overworld, spawn.getX() + 0.5, spawn.getY() + 1.0, spawn.getZ() + 0.5, 0.0F, 0.0F);
    }

    private static void sendAuthPrompt(ServerPlayer player, boolean registered, long remainingSec) {
        if (registered) {
            player.sendSystemMessage(Component.literal("§6Xush kelibsiz! Kirish uchun: §e/login <parol> §7(" + remainingSec + "s)"));
            player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("§e§lLogin Talab Qilinadi")));
            player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§f/login <parol>")));
        } else {
            player.sendSystemMessage(Component.literal("§6Ro'yxatdan o'tish uchun: §e/register <parol> <parol> §7(" + remainingSec + "s)"));
            player.connection.send(new ClientboundSetTitleTextPacket(Component.literal("§e§lRo'yxatdan O'ting")));
            player.connection.send(new ClientboundSetSubtitleTextPacket(Component.literal("§f/register <parol> <parol>")));
        }
    }

    private static ServerPlayer findOnlineByName(MinecraftServer server, String name) {
        String target = AuthStorage.normalize(name);
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (AuthStorage.normalize(p.getGameProfile().getName()).equals(target)) {
                return p;
            }
        }
        return null;
    }
}
