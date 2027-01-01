package mrnavastar.invsync.sync;

import mrnavastar.invsync.InvSync;
import mrnavastar.sqlib.DataContainer;
import mrnavastar.sqlib.Table;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import org.apache.logging.log4j.Level;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

public class SyncManager {

    private static final long POLL_INTERVAL_MS = 100L;
    private static final Object DB_LOCK = new Object();
    private static final Map<String, Table> registeredMods = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<UUID, PendingLoad> pendingLoads = new ConcurrentHashMap<>();
    private static final ScheduledExecutorService LOAD_POLL_EXECUTOR = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "InvSync-Load-Poller");
        thread.setDaemon(true);
        return thread;
    });

    private static final class PendingLoad {
        final ServerPlayerEntity player;
        final MinecraftServer server;
        final DataContainer baseData;
        volatile boolean cancelled;
        volatile ScheduledFuture<?> future;

        PendingLoad(ServerPlayerEntity player, MinecraftServer server, DataContainer baseData) {
            this.player = player;
            this.server = server;
            this.baseData = baseData;
        }

        void cancel() {
            this.cancelled = true;
            ScheduledFuture<?> currentFuture = this.future;
            if (currentFuture != null) {
                currentFuture.cancel(false);
            }
        }
    }

    public static void init() {
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> cancelAllPendingLoads());

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            Table baseTable = registeredMods.get("base");
            if (baseTable == null) return;

            ServerPlayerEntity player = handler.getPlayer();
            UUID uuid = player.getUuid();

            DataContainer baseData;
            synchronized (DB_LOCK) {
                baseData = baseTable.get(uuid);
            }
            if (baseData == null) return;

            PendingLoad pending = new PendingLoad(player, server, baseData);
            PendingLoad previous = pendingLoads.put(uuid, pending);
            if (previous != null) {
                previous.cancel();
            }

            scheduleLoadPoll(pending, 0L);
        });

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            Table baseTable = registeredMods.get("base");
            ServerPlayerEntity player = handler.getPlayer();
            UUID uuid = player.getUuid();

            PendingLoad pending = pendingLoads.get(uuid);
            if (pending != null && pending.player == player) {
                pendingLoads.remove(uuid, pending);
                pending.cancel();
                return;
            }

            synchronized (DB_LOCK) {
                try {
                    invokeSaveLocked(player);
                } finally {
                    if (baseTable != null) {
                        DataContainer baseData = baseTable.get(uuid);
                        if (baseData != null) {
                            baseData.put("dataInUse", false);
                        }
                    }
                }
            }
        });
    }

    public static void registerMod(String modId, Table table) {
        registeredMods.put(modId, table);
    }

    public static void invokeLoad(ServerPlayerEntity player) {
        MinecraftServer server = player.server;
        if (server != null && !server.isOnThread()) {
            if (server.isRunning() && !server.isStopped()) {
                server.execute(() -> {
                    if (!player.isDisconnected()) {
                        synchronized (DB_LOCK) {
                            invokeLoadLocked(player);
                        }
                    }
                });
            }
            return;
        }

        synchronized (DB_LOCK) {
            invokeLoadLocked(player);
        }
    }

    public static void invokeSave(ServerPlayerEntity player) {
        PendingLoad pending = pendingLoads.get(player.getUuid());
        if (pending != null && pending.player == player) {
            return;
        }

        MinecraftServer server = player.server;
        if (server != null && !server.isOnThread()) {
            if (server.isRunning() && !server.isStopped()) {
                server.execute(() -> {
                    PendingLoad currentPending = pendingLoads.get(player.getUuid());
                    if (currentPending != null && currentPending.player == player) {
                        return;
                    }
                    synchronized (DB_LOCK) {
                        invokeSaveLocked(player);
                    }
                });
            }
            return;
        }

        synchronized (DB_LOCK) {
            invokeSaveLocked(player);
        }
    }

    private static void scheduleLoadPoll(PendingLoad pending, long delayMs) {
        UUID uuid = pending.player.getUuid();
        if (isAborted(pending)) {
            pendingLoads.remove(uuid, pending);
            return;
        }

        pending.future = LOAD_POLL_EXECUTOR.schedule(() -> pollDataAvailability(pending), delayMs, TimeUnit.MILLISECONDS);
        if (pending.cancelled) {
            pending.cancel();
        }
    }

    private static void pollDataAvailability(PendingLoad pending) {
        UUID uuid = pending.player.getUuid();
        if (isAborted(pending)) {
            pendingLoads.remove(uuid, pending);
            return;
        }

        boolean inUse;
        try {
            synchronized (DB_LOCK) {
                inUse = isDataInUse(pending.baseData);
            }
        } catch (Exception e) {
            InvSync.log(Level.ERROR, "Failed to check dataInUse for player " + uuid + ": " + e.getMessage());
            pendingLoads.remove(uuid, pending);
            return;
        }

        if (inUse) {
            scheduleLoadPoll(pending, POLL_INTERVAL_MS);
            return;
        }

        if (isAborted(pending)) {
            pendingLoads.remove(uuid, pending);
            return;
        }

        pending.server.execute(() -> completePendingLoad(pending));
    }

    private static void completePendingLoad(PendingLoad pending) {
        ServerPlayerEntity player = pending.player;
        UUID uuid = player.getUuid();

        if (isAborted(pending)) {
            pendingLoads.remove(uuid, pending);
            return;
        }

        if (pendingLoads.get(uuid) != pending) {
            return;
        }

        synchronized (DB_LOCK) {
            if (isDataInUse(pending.baseData)) {
                scheduleLoadPoll(pending, POLL_INTERVAL_MS);
                return;
            }

            pending.baseData.put("dataInUse", true);
            pendingLoads.remove(uuid, pending);
            invokeLoadLocked(player);
        }
    }

    private static boolean isAborted(PendingLoad pending) {
        return pending.cancelled
                || pending.player.isDisconnected()
                || !pending.server.isRunning()
                || pending.server.isStopped();
    }

    private static boolean isDataInUse(DataContainer baseData) {
        try {
            return baseData.getBool("dataInUse");
        } catch (NullPointerException e) {
            return false;
        }
    }

    private static void cancelAllPendingLoads() {
        for (PendingLoad pending : pendingLoads.values()) {
            pending.cancel();
        }
        pendingLoads.clear();
    }

    private static void invokeLoadLocked(ServerPlayerEntity player) {
        registeredMods.forEach((modId, table) -> {
            DataContainer data = table.get(player.getUuid());
            if (data == null) return;

            boolean startedTransaction = !table.isInTransaction();
            if (startedTransaction) {
                table.beginTransaction();
            }
            try {
                SyncEvents.LOAD_PLAYER_DATA.getInvoker(modId).forEach(modHandler -> modHandler.handle(player, data));
            } finally {
                if (startedTransaction && table.isInTransaction()) {
                    table.endTransaction();
                }
            }
        });
    }

    private static void invokeSaveLocked(ServerPlayerEntity player) {
        registeredMods.forEach((modId, table) -> {
            DataContainer data = Objects.requireNonNullElse(table.get(player.getUuid()), table.createDataContainer(player.getUuid()));
            boolean startedTransaction = !table.isInTransaction();
            if (startedTransaction) {
                table.beginTransaction();
            }
            try {
                SyncEvents.SAVE_PLAYER_DATA.getInvoker(modId).forEach(modHandler -> modHandler.handle(player, data));
            } finally {
                if (startedTransaction && table.isInTransaction()) {
                    table.endTransaction();
                }
            }
        });
    }
}