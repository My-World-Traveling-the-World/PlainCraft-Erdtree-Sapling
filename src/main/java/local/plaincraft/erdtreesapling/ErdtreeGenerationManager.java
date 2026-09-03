package local.plaincraft.erdtreesapling;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Unit;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class ErdtreeGenerationManager {
    private static final String INDEX_ENTRY = "erdtree_chunked_v1.idx";
    private static final String TASK_FILE = "plaincraft_erdtree_generation.json";
    private static final String LAZY_TASK_FILE = "plaincraft_erdtree_lazy_generation.json";
    private static final byte[] MAGIC = new byte[]{'P', 'C', 'E', 'R', 'D', 'I', 'D', 'X'};
    private static final int INDEX_VERSION = 1;
    private static final int MAX_BLOCKS_PER_TICK = 25_000;
    private static final int MAX_REGIONS_PER_TICK = 1;
    private static final long MAX_NANOS_PER_TICK = TimeUnit.MILLISECONDS.toNanos(30);
    private static final int SAVE_EVERY_CHUNKS = 8;
    private static final int LAZY_MAX_REGIONS_PER_TICK = 16;
    private static final TicketType<Unit> CHUNKY_COMPAT_TICKET = TicketType.create(
        "plaincraft_erdtree_chunky", (left, right) -> 0
    );
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<Integer, BlockState> BLOCKS = createBlockMap();

    private static GenerationTask activeTask;
    private static volatile LazyGenerationTask lazyTask;

    private ErdtreeGenerationManager() {
    }

    public static void initialize() {
        ServerTickEvents.END_SERVER_TICK.register(ErdtreeGenerationManager::tick);
        ServerChunkEvents.CHUNK_LOAD.register((level, chunk) -> queueLazyChunk(level, chunk.getPos()));
        ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> unloadLazyChunk(level, chunk.getPos()));
        ServerLifecycleEvents.SERVER_STARTED.register(ErdtreeGenerationManager::resume);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            saveTask(server);
            saveLazyTask(server);
            closeTask();
            closeLazyTask();
        });
    }

    public static StartResult start(ServerLevel level, BlockPos origin, UUID owner) {
        if (activeTask != null) {
            return StartResult.ALREADY_RUNNING;
        }
        try {
            PreparedIndex prepared = prepareIndex();
            ChunkIndex index = ChunkIndex.open(prepared.path());
            int requiredTop = origin.getY() + index.maxY;
            if (requiredTop >= level.getMaxBuildHeight()) {
                index.close();
                return StartResult.HEIGHT_TOO_LOW;
            }
            activeTask = new GenerationTask(
                    level.dimension().location().toString(),
                    origin.getX(),
                    origin.getY(),
                    origin.getZ(),
                    owner,
                    index,
                    prepared.cacheFileName(),
                    prepared.packName(),
                    0,
                    0,
                    0
            );
            saveTask(level.getServer());
            announce(level.getServer(), owner, "黄金树分区生成已启动：已选择 " + prepared.packName() + "，地表以上 " + index.maxY + " 格，共 " + index.entries.size() + " 个区域、" + index.totalBlocks + " 个方块。可以退出世界，任务会自动续传。");
            return StartResult.STARTED;
        } catch (MultiplePacksException exception) {
            GoldenErdtreeSaplingMod.LOGGER.warn(exception.getMessage());
            return StartResult.MULTIPLE_PACKS;
        } catch (Exception exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Failed to start staged Golden Erdtree generation", exception);
            closeTask();
            return StartResult.INDEX_ERROR;
        }
    }

    public static boolean isRunning() {
        return activeTask != null;
    }

    public static CompletableFuture<Boolean> onChunkyChunkAvailable(ServerLevel level, int chunkX, int chunkZ) {
        if (Thread.currentThread() != level.getServer().getRunningThread()) {
            CompletableFuture<Boolean> scheduled = new CompletableFuture<>();
            level.getServer().execute(() -> onChunkyChunkAvailable(level, chunkX, chunkZ)
                .whenComplete((matched, throwable) -> completeFrom(scheduled, matched, throwable)));
            return scheduled;
        }

        LazyGenerationTask task = lazyTask;
        if (task == null || !task.dimension.equals(level.dimension().location().toString())) {
            return CompletableFuture.completedFuture(false);
        }

        task.chunkyNotifications++;
        Integer entryIndex = task.entriesByWorldChunk.get(ChunkPos.asLong(chunkX, chunkZ));
        if (entryIndex == null) {
            task.chunkyMisses++;
            return CompletableFuture.completedFuture(false);
        }
        task.chunkyMatches++;
        if (task.completed.get(entryIndex)) {
            task.chunkyAlreadyCompleted++;
            return CompletableFuture.completedFuture(true);
        }

        CompletableFuture<Boolean> existing = task.chunkyCompletions.get(entryIndex);
        if (existing != null) {
            return existing;
        }

        CompletableFuture<Boolean> completion = new CompletableFuture<>();
        task.chunkyCompletions.put(entryIndex, completion);
        ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
        task.chunkyTickets.put(entryIndex, chunkPos);
        try {
            level.getChunkSource().addRegionTicket(CHUNKY_COMPAT_TICKET, chunkPos, 0, Unit.INSTANCE);
            if (!level.hasChunk(chunkX, chunkZ)) {
                task.chunkyForcedLoads++;
                level.getChunk(chunkX, chunkZ);
            }
            queueLazyEntry(task, entryIndex);
        } catch (Throwable throwable) {
            task.chunkyFailures++;
            task.chunkyCompletions.remove(entryIndex);
            task.chunkyTickets.remove(entryIndex);
            level.getChunkSource().removeRegionTicket(CHUNKY_COMPAT_TICKET, chunkPos, 0, Unit.INSTANCE);
            completion.completeExceptionally(throwable);
        }
        return completion;
    }

    public static boolean isChunkyTreeChunk(ServerLevel level, int chunkX, int chunkZ) {
        LazyGenerationTask task = lazyTask;
        return task != null
            && task.dimension.equals(level.dimension().location().toString())
            && task.entriesByWorldChunk.containsKey(ChunkPos.asLong(chunkX, chunkZ));
    }

    public static PrebakeBounds prebakeBounds(ServerLevel level) {
        LazyGenerationTask task = lazyTask;
        if (task == null || !task.dimension.equals(level.dimension().location().toString())) {
            return null;
        }
        int originChunkX = Math.floorDiv(task.originX, 16);
        int originChunkZ = Math.floorDiv(task.originZ, 16);
        int minChunkX = Integer.MAX_VALUE;
        int maxChunkX = Integer.MIN_VALUE;
        int minChunkZ = Integer.MAX_VALUE;
        int maxChunkZ = Integer.MIN_VALUE;
        for (ChunkEntry entry : task.index.entries) {
            minChunkX = Math.min(minChunkX, originChunkX + entry.chunkX());
            maxChunkX = Math.max(maxChunkX, originChunkX + entry.chunkX());
            minChunkZ = Math.min(minChunkZ, originChunkZ + entry.chunkZ());
            maxChunkZ = Math.max(maxChunkZ, originChunkZ + entry.chunkZ());
        }
        if (minChunkX == Integer.MAX_VALUE) {
            return null;
        }
        return new PrebakeBounds(
            minChunkX, maxChunkX, minChunkZ, maxChunkZ,
            task.index.entries.size(), task.index.totalBlocks,
            task.completed.cardinality()
        );
    }

    public static LazyProgress lazyProgress(ServerLevel level) {
        LazyGenerationTask task = lazyTask;
        if (task == null || !task.dimension.equals(level.dimension().location().toString())) {
            return new LazyProgress(0, 0, 0L, true);
        }
        int completed = task.completed.cardinality();
        int total = task.index.entries.size();
        return new LazyProgress(completed, total, task.processedBlocks, completed >= total);
    }

    public static boolean finishLazyIfComplete(ServerLevel level) {
        LazyGenerationTask task = lazyTask;
        if (task == null || !task.dimension.equals(level.dimension().location().toString())) {
            return true;
        }
        if (task.completed.cardinality() < task.index.entries.size()
                || !task.chunkyCompletions.isEmpty()) {
            return false;
        }
        UUID owner = task.owner;
        int chunks = task.index.entries.size();
        long blocks = task.processedBlocks;
        deleteLazyTaskFile(level.getServer());
        closeLazyTask();
        announce(level.getServer(), owner,
            "黄金树区块预烘焙完成：" + chunks + " 个树区块、" + blocks + " 个方块记录已写入存档。");
        return true;
    }

    public static LazyStartResult activateLazy(ServerLevel level, BlockPos origin, UUID owner) {
        if ((origin.getX() & 15) != 0 || (origin.getZ() & 15) != 0) {
            return LazyStartResult.ORIGIN_NOT_CHUNK_ALIGNED;
        }
        if (lazyTask != null) {
            return LazyStartResult.ALREADY_ACTIVE;
        }
        try {
            SavedLazyTask saved = loadLazyTask(level.getServer());
            String dimension = level.dimension().location().toString();
            boolean canResume = saved != null
                && dimension.equals(saved.dimension)
                && origin.getX() == saved.originX
                && origin.getY() == saved.originY
                && origin.getZ() == saved.originZ
                && saved.indexCacheFile != null
                && !saved.indexCacheFile.isBlank();

            PreparedIndex prepared;
            if (canResume) {
                Path cache = cacheDir().resolve(saved.indexCacheFile);
                if (Files.isRegularFile(cache)) {
                    prepared = new PreparedIndex(cache, saved.indexCacheFile,
                        saved.packName == null ? "黄金树包" : saved.packName);
                } else {
                    canResume = false;
                    prepared = prepareIndex();
                }
            } else {
                prepared = prepareIndex();
            }

            ChunkIndex index = ChunkIndex.open(prepared.path());
            int requiredTop = origin.getY() + index.maxY;
            if (requiredTop >= level.getMaxBuildHeight()) {
                index.close();
                return LazyStartResult.HEIGHT_TOO_LOW;
            }

            BitSet completed = canResume && saved.completedRegions != null && !saved.completedRegions.isBlank()
                ? BitSet.valueOf(Base64.getDecoder().decode(saved.completedRegions))
                : new BitSet(index.entries.size());
            if (completed.length() > index.entries.size()) {
                completed.clear(index.entries.size(), completed.length());
            }
            Map<Integer, Integer> partialOffsets = canResume && saved.partialOffsets != null
                ? new HashMap<>(saved.partialOffsets)
                : new HashMap<>();
            partialOffsets.keySet().removeIf(entryIndex -> entryIndex < 0 || entryIndex >= index.entries.size()
                || completed.get(entryIndex));

            Map<Long, Integer> entriesByWorldChunk = new HashMap<>(index.entries.size() * 2);
            int originChunkX = Math.floorDiv(origin.getX(), 16);
            int originChunkZ = Math.floorDiv(origin.getZ(), 16);
            for (int entryIndex = 0; entryIndex < index.entries.size(); entryIndex++) {
                ChunkEntry entry = index.entries.get(entryIndex);
                long key = ChunkPos.asLong(originChunkX + entry.chunkX(), originChunkZ + entry.chunkZ());
                if (entriesByWorldChunk.put(key, entryIndex) != null) {
                    index.close();
                    throw new IOException("Duplicate Golden Erdtree lazy chunk entry");
                }
            }

            lazyTask = new LazyGenerationTask(
                dimension, origin.getX(), origin.getY(), origin.getZ(), owner, index,
                prepared.cacheFileName(), prepared.packName(), entriesByWorldChunk, completed,
                partialOffsets, canResume ? saved.processedBlocks : 0L
            );
            saveLazyTask(level.getServer());
            announce(level.getServer(), owner,
                "黄金树已启用按玩家区块加载生成：未加载区块不会提前生成，共 "
                    + index.entries.size() + " 个树区块。已完成 " + completed.cardinality() + " 个。");
            return canResume ? LazyStartResult.RESUMED : LazyStartResult.STARTED;
        } catch (MultiplePacksException exception) {
            GoldenErdtreeSaplingMod.LOGGER.warn(exception.getMessage());
            closeLazyTask();
            return LazyStartResult.MULTIPLE_PACKS;
        } catch (Exception exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Failed to activate lazy Golden Erdtree chunk generation", exception);
            closeLazyTask();
            return LazyStartResult.INDEX_ERROR;
        }
    }

    private static void tick(MinecraftServer server) {
        tickStaged(server);
        tickLazy(server);
    }

    private static void tickStaged(MinecraftServer server) {
        GenerationTask task = activeTask;
        if (task == null) {
            return;
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(task.dimension)));
        if (level == null) {
            return;
        }
        long started = System.nanoTime();
        int handled = 0;
        int completedRegions = 0;
        try {
            while (task.chunkIndex < task.index.entries.size()
                    && handled < MAX_BLOCKS_PER_TICK
                    && completedRegions < MAX_REGIONS_PER_TICK
                    && System.nanoTime() - started < MAX_NANOS_PER_TICK) {
                ChunkEntry entry = task.index.entries.get(task.chunkIndex);
                if (task.chunkData == null) {
                    preloadTargetChunks(level, task, entry);
                    task.chunkData = task.index.read(entry);
                    task.byteOffset = Math.min(task.byteOffset, task.chunkData.length);
                }
                while (task.byteOffset + 6 <= task.chunkData.length
                        && handled < MAX_BLOCKS_PER_TICK
                        && System.nanoTime() - started < MAX_NANOS_PER_TICK) {
                    int localX = task.chunkData[task.byteOffset] & 0xFF;
                    int localZ = task.chunkData[task.byteOffset + 1] & 0xFF;
                    int relativeY = (short) (((task.chunkData[task.byteOffset + 2] & 0xFF) << 8) | (task.chunkData[task.byteOffset + 3] & 0xFF));
                    int type = ((task.chunkData[task.byteOffset + 4] & 0xFF) << 8) | (task.chunkData[task.byteOffset + 5] & 0xFF);
                    task.byteOffset += 6;
                    task.processedBlocks++;
                    handled++;

                    int worldY = task.originY + relativeY;
                    if (worldY < level.getMinBuildHeight() || worldY >= level.getMaxBuildHeight()) {
                        continue;
                    }
                    BlockState state = BLOCKS.get(type);
                    if (state == null) {
                        continue;
                    }
                    int worldX = task.originX + entry.chunkX() * 16 + localX;
                    int worldZ = task.originZ + entry.chunkZ() * 16 + localZ;
                    BlockPos target = new BlockPos(worldX, worldY, worldZ);
                    if (isKeep(type) && !level.getBlockState(target).isAir()) {
                        continue;
                    }
                    level.setBlock(target, state, 18);
                }
                if (task.byteOffset >= task.chunkData.length) {
                    task.chunkIndex++;
                    completedRegions++;
                    task.byteOffset = 0;
                    task.chunkData = null;
                    if (task.chunkIndex % SAVE_EVERY_CHUNKS == 0) {
                        saveTask(server);
                    }
                    reportProgress(server, task);
                }
            }
            if (task.chunkIndex >= task.index.entries.size()) {
                UUID owner = task.owner;
                long blocks = task.processedBlocks;
                closeTask();
                deleteTaskFile(server);
                announce(server, owner, "黄金树生成完成，共处理 " + blocks + " 个方块记录。建议退出并重新进入世界，让光照与远景缓存完整刷新。");
            }
        } catch (Exception exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Golden Erdtree staged generation paused after an error", exception);
            saveTask(server);
            announce(server, task.owner, "黄金树生成遇到错误并已暂停，进度已经保存。请保留日志，重启后会尝试继续。");
            closeTask();
        }
    }

    private static void queueLazyChunk(ServerLevel level, ChunkPos chunkPos) {
        LazyGenerationTask task = lazyTask;
        if (task == null || !task.dimension.equals(level.dimension().location().toString())) {
            return;
        }
        Integer entryIndex = task.entriesByWorldChunk.get(chunkPos.toLong());
        if (entryIndex == null || task.completed.get(entryIndex)) {
            return;
        }
        queueLazyEntry(task, entryIndex);
    }

    private static void queueLazyEntry(LazyGenerationTask task, int entryIndex) {
        if (task.currentEntryIndex != entryIndex && task.queued.add(entryIndex)) {
            task.queue.addLast(entryIndex);
        }
    }

    private static void unloadLazyChunk(ServerLevel level, ChunkPos chunkPos) {
        LazyGenerationTask task = lazyTask;
        if (task == null || !task.dimension.equals(level.dimension().location().toString())) {
            return;
        }
        Integer entryIndex = task.entriesByWorldChunk.get(chunkPos.toLong());
        if (entryIndex == null) {
            return;
        }
        if (task.chunkyCompletions.containsKey(entryIndex)) {
            queueLazyEntry(task, entryIndex);
            return;
        }
        task.queue.remove(entryIndex);
        task.queued.remove(entryIndex);
        if (task.currentEntryIndex == entryIndex) {
            task.partialOffsets.put(entryIndex, task.currentByteOffset);
            task.currentEntryIndex = -1;
            task.currentByteOffset = 0;
            task.currentData = null;
        }
    }

    private static void queueLoadedLazyChunks(ServerLevel level, LazyGenerationTask task) {
        int viewDistance = level.getServer().getPlayerList().getViewDistance() + 1;
        for (ServerPlayer player : level.players()) {
            ChunkPos playerChunk = player.chunkPosition();
            for (int offsetX = -viewDistance; offsetX <= viewDistance; offsetX++) {
                for (int offsetZ = -viewDistance; offsetZ <= viewDistance; offsetZ++) {
                    int chunkX = playerChunk.x + offsetX;
                    int chunkZ = playerChunk.z + offsetZ;
                    long key = ChunkPos.asLong(chunkX, chunkZ);
                    Integer entryIndex = task.entriesByWorldChunk.get(key);
                    if (entryIndex == null || task.completed.get(entryIndex) || task.queued.contains(entryIndex)) {
                        continue;
                    }
                    if (level.hasChunk(chunkX, chunkZ)) {
                        task.queued.add(entryIndex);
                        task.queue.addLast(entryIndex);
                    }
                }
            }
        }
    }

    private static void tickLazy(MinecraftServer server) {
        LazyGenerationTask task = lazyTask;
        if (task == null) {
            return;
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(task.dimension)));
        if (level == null) {
            return;
        }
        if (level.getGameTime() % 20 == 0) {
            queueLoadedLazyChunks(level, task);
        }

        long started = System.nanoTime();
        int handled = 0;
        int completedRegions = 0;
        try {
            while (handled < MAX_BLOCKS_PER_TICK
                    && completedRegions < LAZY_MAX_REGIONS_PER_TICK
                    && System.nanoTime() - started < MAX_NANOS_PER_TICK) {
                if (task.currentEntryIndex < 0) {
                    Integer entryIndex = task.queue.pollFirst();
                    if (entryIndex == null) {
                        break;
                    }
                    task.queued.remove(entryIndex);
                    if (task.completed.get(entryIndex)) {
                        continue;
                    }
                    ChunkEntry entry = task.index.entries.get(entryIndex);
                    int worldChunkX = Math.floorDiv(task.originX, 16) + entry.chunkX();
                    int worldChunkZ = Math.floorDiv(task.originZ, 16) + entry.chunkZ();
                    if (!level.hasChunk(worldChunkX, worldChunkZ)) {
                        if (task.chunkyCompletions.containsKey(entryIndex)) {
                            queueLazyEntry(task, entryIndex);
                            break;
                        }
                        continue;
                    }
                    task.currentEntryIndex = entryIndex;
                    task.currentData = task.index.read(entry);
                    task.currentByteOffset = Math.min(
                        task.partialOffsets.getOrDefault(entryIndex, 0), task.currentData.length
                    );
                }

                int entryIndex = task.currentEntryIndex;
                ChunkEntry entry = task.index.entries.get(entryIndex);
                int worldChunkX = Math.floorDiv(task.originX, 16) + entry.chunkX();
                int worldChunkZ = Math.floorDiv(task.originZ, 16) + entry.chunkZ();
                if (!level.hasChunk(worldChunkX, worldChunkZ)) {
                    task.partialOffsets.put(entryIndex, task.currentByteOffset);
                    task.currentEntryIndex = -1;
                    task.currentByteOffset = 0;
                    task.currentData = null;
                    if (task.chunkyCompletions.containsKey(entryIndex)) {
                        queueLazyEntry(task, entryIndex);
                        break;
                    }
                    continue;
                }

                while (task.currentByteOffset + 6 <= task.currentData.length
                        && handled < MAX_BLOCKS_PER_TICK
                        && System.nanoTime() - started < MAX_NANOS_PER_TICK) {
                    int localX = task.currentData[task.currentByteOffset] & 0xFF;
                    int localZ = task.currentData[task.currentByteOffset + 1] & 0xFF;
                    int relativeY = (short) (((task.currentData[task.currentByteOffset + 2] & 0xFF) << 8)
                        | (task.currentData[task.currentByteOffset + 3] & 0xFF));
                    int type = ((task.currentData[task.currentByteOffset + 4] & 0xFF) << 8)
                        | (task.currentData[task.currentByteOffset + 5] & 0xFF);
                    task.currentByteOffset += 6;
                    task.processedBlocks++;
                    handled++;

                    int worldY = task.originY + relativeY;
                    if (worldY < level.getMinBuildHeight() || worldY >= level.getMaxBuildHeight()) {
                        continue;
                    }
                    BlockState state = BLOCKS.get(type);
                    if (state == null) {
                        continue;
                    }
                    int worldX = task.originX + entry.chunkX() * 16 + localX;
                    int worldZ = task.originZ + entry.chunkZ() * 16 + localZ;
                    BlockPos target = new BlockPos(worldX, worldY, worldZ);
                    if (isKeep(type) && !level.getBlockState(target).isAir()) {
                        continue;
                    }
                    level.setBlock(target, state, 18);
                }

                if (task.currentByteOffset >= task.currentData.length) {
                    task.completed.set(entryIndex);
                    task.partialOffsets.remove(entryIndex);
                    task.currentEntryIndex = -1;
                    task.currentByteOffset = 0;
                    task.currentData = null;
                    task.completedSinceSave++;
                    completedRegions++;
                    completeChunkyEntry(level, task, entryIndex);
                    if (task.completedSinceSave >= SAVE_EVERY_CHUNKS) {
                        saveLazyTask(server);
                        task.completedSinceSave = 0;
                    }
                    int completedCount = task.completed.cardinality();
                    if (completedCount % 256 == 0 || completedCount == task.index.entries.size()) {
                        GoldenErdtreeSaplingMod.LOGGER.info(
                            "Golden Erdtree lazy generation: {}/{} loaded tree chunks completed",
                            completedCount, task.index.entries.size()
                        );
                    }
                } else {
                    task.partialOffsets.put(entryIndex, task.currentByteOffset);
                }
            }
        } catch (Exception exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Golden Erdtree lazy chunk generation paused after an error", exception);
            failChunkyEntries(level, task, exception);
            saveLazyTask(server);
            closeLazyTask();
        }
    }

    private static void completeChunkyEntry(ServerLevel level, LazyGenerationTask task, int entryIndex) {
        CompletableFuture<Boolean> completion = task.chunkyCompletions.remove(entryIndex);
        ChunkPos ticketPos = task.chunkyTickets.remove(entryIndex);
        if (ticketPos != null) {
            level.getChunkSource().removeRegionTicket(CHUNKY_COMPAT_TICKET, ticketPos, 0, Unit.INSTANCE);
        }
        if (completion != null) {
            task.chunkyCompleted++;
            completion.complete(true);
            if (task.chunkyCompleted % 128 == 0) {
                logChunkyCompatibility(task);
            }
        }
    }

    private static void failChunkyEntries(ServerLevel level, LazyGenerationTask task, Throwable throwable) {
        task.chunkyFailures += task.chunkyCompletions.size();
        for (ChunkPos chunkPos : task.chunkyTickets.values()) {
            level.getChunkSource().removeRegionTicket(CHUNKY_COMPAT_TICKET, chunkPos, 0, Unit.INSTANCE);
        }
        task.chunkyTickets.clear();
        for (CompletableFuture<Boolean> completion : task.chunkyCompletions.values()) {
            completion.completeExceptionally(throwable);
        }
        task.chunkyCompletions.clear();
        logChunkyCompatibility(task);
    }

    private static void completeFrom(CompletableFuture<Boolean> target, Boolean value, Throwable throwable) {
        if (throwable == null) {
            target.complete(Boolean.TRUE.equals(value));
        } else {
            target.completeExceptionally(throwable);
        }
    }

    private static void logChunkyCompatibility(LazyGenerationTask task) {
        GoldenErdtreeSaplingMod.LOGGER.info(
            "Golden Erdtree Chunky compatibility: notifications={}, matches={}, completed={}, alreadyCompleted={}, misses={}, forcedLoads={}, pending={}, failures={}",
            task.chunkyNotifications, task.chunkyMatches, task.chunkyCompleted,
            task.chunkyAlreadyCompleted, task.chunkyMisses, task.chunkyForcedLoads,
            task.chunkyCompletions.size(), task.chunkyFailures
        );
    }

    private static void preloadTargetChunks(ServerLevel level, GenerationTask task, ChunkEntry entry) {
        int minChunkX = Math.floorDiv(task.originX + entry.chunkX() * 16, 16);
        int maxChunkX = Math.floorDiv(task.originX + entry.chunkX() * 16 + 15, 16);
        int minChunkZ = Math.floorDiv(task.originZ + entry.chunkZ() * 16, 16);
        int maxChunkZ = Math.floorDiv(task.originZ + entry.chunkZ() * 16 + 15, 16);
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                level.getChunk(chunkX, chunkZ);
            }
        }
    }

    private static void reportProgress(MinecraftServer server, GenerationTask task) {
        int percent = (int) Math.min(100, task.processedBlocks * 100L / Math.max(1L, task.index.totalBlocks));
        if (percent > task.lastReportedPercent && (percent % 1 == 0)) {
            task.lastReportedPercent = percent;
            announce(server, task.owner, "黄金树生成进度：" + percent + "%（区域 " + task.chunkIndex + "/" + task.index.entries.size() + "）");
        }
    }

    private static void resume(MinecraftServer server) {
        Path taskPath = taskPath(server);
        if (!Files.isRegularFile(taskPath)) {
            return;
        }
        try {
            SavedTask saved = GSON.fromJson(Files.readString(taskPath), SavedTask.class);
            PreparedIndex prepared;
            if (saved.indexCacheFile != null && !saved.indexCacheFile.isBlank()) {
                Path cache = cacheDir().resolve(saved.indexCacheFile);
                if (!Files.isRegularFile(cache)) {
                    throw new IOException("Saved Golden Erdtree index cache is missing: " + saved.indexCacheFile);
                }
                prepared = new PreparedIndex(cache, saved.indexCacheFile, saved.packName == null ? "旧版黄金树包" : saved.packName);
            } else {
                prepared = prepareIndex();
            }
            ChunkIndex index = ChunkIndex.open(prepared.path());
            activeTask = new GenerationTask(
                    saved.dimension,
                    saved.originX,
                    saved.originY,
                    saved.originZ,
                    saved.owner == null || saved.owner.isBlank() ? null : UUID.fromString(saved.owner),
                    index,
                    prepared.cacheFileName(),
                    prepared.packName(),
                    saved.chunkIndex,
                    saved.byteOffset,
                    saved.processedBlocks
            );
            announce(server, activeTask.owner, "检测到未完成的黄金树任务（" + activeTask.packName + "），已从 " + activeTask.lastReportedPercent + "% 附近继续生成。");
        } catch (Exception exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Failed to resume Golden Erdtree generation", exception);
            closeTask();
        }
    }

    private static void saveTask(MinecraftServer server) {
        GenerationTask task = activeTask;
        if (task == null) {
            return;
        }
        SavedTask saved = new SavedTask();
        saved.dimension = task.dimension;
        saved.originX = task.originX;
        saved.originY = task.originY;
        saved.originZ = task.originZ;
        saved.owner = task.owner == null ? null : task.owner.toString();
        saved.chunkIndex = task.chunkIndex;
        saved.byteOffset = task.byteOffset;
        saved.processedBlocks = task.processedBlocks;
        saved.indexCacheFile = task.indexCacheFile;
        saved.packName = task.packName;
        try {
            Files.writeString(taskPath(server), GSON.toJson(saved));
        } catch (IOException exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Failed to save Golden Erdtree generation progress", exception);
        }
    }

    private static SavedLazyTask loadLazyTask(MinecraftServer server) {
        Path path = lazyTaskPath(server);
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            return GSON.fromJson(Files.readString(path), SavedLazyTask.class);
        } catch (Exception exception) {
            GoldenErdtreeSaplingMod.LOGGER.warn("Failed to read Golden Erdtree lazy generation state; starting fresh", exception);
            return null;
        }
    }

    private static void saveLazyTask(MinecraftServer server) {
        LazyGenerationTask task = lazyTask;
        if (task == null) {
            return;
        }
        if (task.currentEntryIndex >= 0) {
            task.partialOffsets.put(task.currentEntryIndex, task.currentByteOffset);
        }
        SavedLazyTask saved = new SavedLazyTask();
        saved.dimension = task.dimension;
        saved.originX = task.originX;
        saved.originY = task.originY;
        saved.originZ = task.originZ;
        saved.owner = task.owner == null ? null : task.owner.toString();
        saved.indexCacheFile = task.indexCacheFile;
        saved.packName = task.packName;
        saved.completedRegions = Base64.getEncoder().encodeToString(task.completed.toByteArray());
        saved.partialOffsets = new HashMap<>(task.partialOffsets);
        saved.processedBlocks = task.processedBlocks;
        try {
            Files.writeString(lazyTaskPath(server), GSON.toJson(saved));
        } catch (IOException exception) {
            GoldenErdtreeSaplingMod.LOGGER.error("Failed to save Golden Erdtree lazy generation state", exception);
        }
    }

    private static void deleteTaskFile(MinecraftServer server) {
        try {
            Files.deleteIfExists(taskPath(server));
        } catch (IOException exception) {
            GoldenErdtreeSaplingMod.LOGGER.warn("Failed to delete completed Golden Erdtree task file", exception);
        }
    }

    private static Path taskPath(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(TASK_FILE);
    }

    private static void deleteLazyTaskFile(MinecraftServer server) {
        try {
            Files.deleteIfExists(lazyTaskPath(server));
        } catch (IOException exception) {
            GoldenErdtreeSaplingMod.LOGGER.warn("Failed to delete completed Golden Erdtree lazy task file", exception);
        }
    }

    private static Path lazyTaskPath(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve(LAZY_TASK_FILE);
    }

    private static PreparedIndex prepareIndex() throws IOException {
        Path customPacks = FabricLoader.getInstance().getConfigDir().resolve("tanshugetrees").resolve("custom_packs");
        if (!Files.isDirectory(customPacks)) {
            throw new IOException("Tan's Huge Trees custom_packs directory does not exist");
        }
        List<PackIndexSource> candidates = new ArrayList<>();
        try (var paths = Files.list(customPacks)) {
            for (Path pack : paths.filter(path -> path.getFileName().toString().endsWith(".zip"))
                    .filter(path -> path.getFileName().toString().contains("Golden-Erdtree"))
                    .sorted()
                    .toList()) {
                try (ZipFile zip = new ZipFile(pack.toFile())) {
                    ZipEntry entry = zip.getEntry(INDEX_ENTRY);
                    if (entry != null) {
                        candidates.add(new PackIndexSource(pack, entry.getSize(), entry.getCrc()));
                    }
                }
            }
        }
        if (candidates.isEmpty()) {
            throw new IOException("No Golden Erdtree pack containing " + INDEX_ENTRY + " was found");
        }
        if (candidates.size() > 1) {
            throw new MultiplePacksException(candidates);
        }
        PackIndexSource source = candidates.getFirst();
        Files.createDirectories(cacheDir());
        String cacheFileName = String.format("erdtree_chunked_v1-%08x-%d.idx", source.crc(), source.size());
        Path cache = cacheDir().resolve(cacheFileName);
        if (!Files.isRegularFile(cache) || Files.size(cache) != source.size()) {
            Path temporary = cache.resolveSibling(cache.getFileName() + ".tmp");
            try (ZipFile zip = new ZipFile(source.path().toFile()); InputStream input = zip.getInputStream(zip.getEntry(INDEX_ENTRY))) {
                Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            }
            replaceFile(temporary, cache);
        }
        return new PreparedIndex(cache, cacheFileName, source.path().getFileName().toString());
    }

    private static Path cacheDir() {
        return FabricLoader.getInstance().getConfigDir().resolve("plaincraft_erdtree_sapling");
    }

    private static void replaceFile(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
    private static void announce(MinecraftServer server, UUID owner, String message) {
        if (owner != null) {
            ServerPlayer player = server.getPlayerList().getPlayer(owner);
            if (player != null) {
                player.sendSystemMessage(Component.literal(message));
            }
        }
        GoldenErdtreeSaplingMod.LOGGER.info(message);
    }

    private static void closeTask() {
        if (activeTask != null) {
            activeTask.index.close();
            activeTask = null;
        }
    }

    private static void closeLazyTask() {
        if (lazyTask != null) {
            if (!lazyTask.chunkyCompletions.isEmpty()) {
                IllegalStateException stopped = new IllegalStateException("Golden Erdtree lazy generation stopped");
                for (CompletableFuture<Boolean> completion : lazyTask.chunkyCompletions.values()) {
                    completion.completeExceptionally(stopped);
                }
                logChunkyCompatibility(lazyTask);
            }
            lazyTask.index.close();
            lazyTask = null;
        }
    }

    private static boolean isKeep(int type) {
        return type == 1193 || type == 1201 || type == 1202;
    }

    private static Map<Integer, BlockState> createBlockMap() {
        Map<Integer, BlockState> blocks = new HashMap<>();
        blocks.put(1101, Blocks.CALCITE.defaultBlockState());
        blocks.put(1102, Blocks.SMOOTH_SANDSTONE.defaultBlockState());
        blocks.put(1103, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1111, Blocks.CALCITE.defaultBlockState());
        blocks.put(1112, axisY(Blocks.STRIPPED_BIRCH_WOOD.defaultBlockState()));
        blocks.put(1113, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1121, axisY(Blocks.STRIPPED_BIRCH_WOOD.defaultBlockState()));
        blocks.put(1122, Blocks.SMOOTH_SANDSTONE.defaultBlockState());
        blocks.put(1123, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1131, axisY(Blocks.STRIPPED_BIRCH_WOOD.defaultBlockState()));
        blocks.put(1132, Blocks.CALCITE.defaultBlockState());
        blocks.put(1133, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1141, Blocks.SMOOTH_QUARTZ.defaultBlockState());
        blocks.put(1142, Blocks.CALCITE.defaultBlockState());
        blocks.put(1143, axisY(Blocks.PEARLESCENT_FROGLIGHT.defaultBlockState()));
        blocks.put(1151, Blocks.SMOOTH_QUARTZ.defaultBlockState());
        blocks.put(1152, Blocks.CALCITE.defaultBlockState());
        blocks.put(1153, axisY(Blocks.PEARLESCENT_FROGLIGHT.defaultBlockState()));
        blocks.put(1161, Blocks.SMOOTH_SANDSTONE.defaultBlockState());
        blocks.put(1162, Blocks.CALCITE.defaultBlockState());
        blocks.put(1163, axisY(Blocks.PEARLESCENT_FROGLIGHT.defaultBlockState()));
        blocks.put(1171, axisY(Blocks.STRIPPED_BIRCH_WOOD.defaultBlockState()));
        blocks.put(1172, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1173, Blocks.GOLD_BLOCK.defaultBlockState());
        blocks.put(1181, Blocks.GOLD_BLOCK.defaultBlockState());
        blocks.put(1182, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1183, Blocks.YELLOW_STAINED_GLASS.defaultBlockState());
        blocks.put(1191, axisY(Blocks.OCHRE_FROGLIGHT.defaultBlockState()));
        blocks.put(1192, Blocks.GOLD_BLOCK.defaultBlockState());
        blocks.put(1193, axisY(Blocks.PEARLESCENT_FROGLIGHT.defaultBlockState()));
        blocks.put(1201, Blocks.HONEYCOMB_BLOCK.defaultBlockState());
        blocks.put(1202, Blocks.ORANGE_STAINED_GLASS.defaultBlockState());
        return Map.copyOf(blocks);
    }

    private static BlockState axisY(BlockState state) {
        if (state.hasProperty(RotatedPillarBlock.AXIS)) {
            return state.setValue(RotatedPillarBlock.AXIS, Direction.Axis.Y);
        }
        return state;
    }

    public enum StartResult {
        STARTED,
        ALREADY_RUNNING,
        HEIGHT_TOO_LOW,
        MULTIPLE_PACKS,
        INDEX_ERROR
    }

    public enum LazyStartResult {
        STARTED,
        RESUMED,
        ALREADY_ACTIVE,
        ORIGIN_NOT_CHUNK_ALIGNED,
        HEIGHT_TOO_LOW,
        MULTIPLE_PACKS,
        INDEX_ERROR
    }

    private static final class GenerationTask {
        private final String dimension;
        private final int originX;
        private final int originY;
        private final int originZ;
        private final UUID owner;
        private final ChunkIndex index;
        private final String indexCacheFile;
        private final String packName;
        private int chunkIndex;
        private int byteOffset;
        private long processedBlocks;
        private int lastReportedPercent;
        private byte[] chunkData;

        private GenerationTask(String dimension, int originX, int originY, int originZ, UUID owner, ChunkIndex index, String indexCacheFile, String packName, int chunkIndex, int byteOffset, long processedBlocks) {
            this.dimension = dimension;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.owner = owner;
            this.index = index;
            this.indexCacheFile = indexCacheFile;
            this.packName = packName;
            this.chunkIndex = chunkIndex;
            this.byteOffset = byteOffset;
            this.processedBlocks = processedBlocks;
            this.lastReportedPercent = (int) Math.min(100, processedBlocks * 100L / Math.max(1L, index.totalBlocks));
        }
    }

    private static final class LazyGenerationTask {
        private final String dimension;
        private final int originX;
        private final int originY;
        private final int originZ;
        private final UUID owner;
        private final ChunkIndex index;
        private final String indexCacheFile;
        private final String packName;
        private final Map<Long, Integer> entriesByWorldChunk;
        private final BitSet completed;
        private final Map<Integer, Integer> partialOffsets;
        private final ArrayDeque<Integer> queue = new ArrayDeque<>();
        private final Set<Integer> queued = new HashSet<>();
        private final Map<Integer, CompletableFuture<Boolean>> chunkyCompletions = new HashMap<>();
        private final Map<Integer, ChunkPos> chunkyTickets = new HashMap<>();
        private long processedBlocks;
        private int currentEntryIndex = -1;
        private int currentByteOffset;
        private byte[] currentData;
        private int completedSinceSave;
        private long chunkyNotifications;
        private long chunkyMatches;
        private long chunkyCompleted;
        private long chunkyAlreadyCompleted;
        private long chunkyMisses;
        private long chunkyForcedLoads;
        private long chunkyFailures;

        private LazyGenerationTask(String dimension, int originX, int originY, int originZ, UUID owner,
                                   ChunkIndex index, String indexCacheFile, String packName,
                                   Map<Long, Integer> entriesByWorldChunk, BitSet completed,
                                   Map<Integer, Integer> partialOffsets, long processedBlocks) {
            this.dimension = dimension;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
            this.owner = owner;
            this.index = index;
            this.indexCacheFile = indexCacheFile;
            this.packName = packName;
            this.entriesByWorldChunk = entriesByWorldChunk;
            this.completed = completed;
            this.partialOffsets = partialOffsets;
            this.processedBlocks = processedBlocks;
        }
    }

    private static final class SavedTask {
        private String dimension;
        private int originX;
        private int originY;
        private int originZ;
        private String owner;
        private int chunkIndex;
        private int byteOffset;
        private long processedBlocks;
        private String indexCacheFile;
        private String packName;
    }

    private static final class SavedLazyTask {
        private String dimension;
        private int originX;
        private int originY;
        private int originZ;
        private String owner;
        private String indexCacheFile;
        private String packName;
        private String completedRegions;
        private Map<Integer, Integer> partialOffsets;
        private long processedBlocks;
    }

    private static final class ChunkIndex {
        private final RandomAccessFile file;
        private final int minY;
        private final int maxY;
        private final long totalBlocks;
        private final List<ChunkEntry> entries;

        private ChunkIndex(RandomAccessFile file, int minY, int maxY, long totalBlocks, List<ChunkEntry> entries) {
            this.file = file;
            this.minY = minY;
            this.maxY = maxY;
            this.totalBlocks = totalBlocks;
            this.entries = entries;
        }

        private static ChunkIndex open(Path path) throws IOException {
            RandomAccessFile file = new RandomAccessFile(path.toFile(), "r");
            byte[] magic = new byte[MAGIC.length];
            file.readFully(magic);
            for (int index = 0; index < MAGIC.length; index++) {
                if (magic[index] != MAGIC[index]) {
                    file.close();
                    throw new IOException("Invalid Golden Erdtree chunk index magic");
                }
            }
            int version = file.readInt();
            if (version != INDEX_VERSION) {
                file.close();
                throw new IOException("Unsupported Golden Erdtree chunk index version " + version);
            }
            file.readInt();
            file.readInt();
            int minY = file.readInt();
            int maxY = file.readInt();
            file.readInt();
            file.readInt();
            long totalBlocks = file.readLong();
            int count = file.readInt();
            List<ChunkEntry> entries = new ArrayList<>(count);
            for (int index = 0; index < count; index++) {
                entries.add(new ChunkEntry(
                        file.readShort(),
                        file.readShort(),
                        file.readInt(),
                        file.readLong(),
                        file.readInt(),
                        file.readInt()
                ));
            }
            return new ChunkIndex(file, minY, maxY, totalBlocks, List.copyOf(entries));
        }

        private byte[] read(ChunkEntry entry) throws IOException {
            byte[] compressed = new byte[entry.compressedLength()];
            file.seek(entry.offset());
            file.readFully(compressed);
            try (InflaterInputStream inflater = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
                byte[] raw = inflater.readAllBytes();
                if (raw.length != entry.rawLength()) {
                    throw new EOFException("Golden Erdtree chunk data length mismatch");
                }
                return raw;
            }
        }

        private void close() {
            try {
                file.close();
            } catch (IOException ignored) {
            }
        }
    }


    private record PreparedIndex(Path path, String cacheFileName, String packName) {
    }

    public record PrebakeBounds(
            int minChunkX,
            int maxChunkX,
            int minChunkZ,
            int maxChunkZ,
            int treeChunks,
            long totalBlocks,
            int completedTreeChunks) {
    }

    public record LazyProgress(int completedChunks, int totalChunks, long processedBlocks, boolean complete) {
    }

    private record PackIndexSource(Path path, long size, long crc) {
    }

    private static final class MultiplePacksException extends IOException {
        private MultiplePacksException(List<PackIndexSource> candidates) {
            super("Multiple Golden Erdtree packs are installed: " + candidates.stream()
                    .map(source -> source.path().getFileName().toString())
                    .toList());
        }
    }

    private record ChunkEntry(short chunkX, short chunkZ, int recordCount, long offset, int compressedLength, int rawLength) {
    }
}
