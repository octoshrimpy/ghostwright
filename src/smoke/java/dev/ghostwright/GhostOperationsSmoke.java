package dev.ghostwright;

import dev.ghostwright.render.SectionedCells;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.loader.impl.FabricLoaderImpl;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraft.server.Bootstrap;

/** Standalone regression check for the radius discard snapshot query. */
public final class GhostOperationsSmoke {
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("ghostwright-operations-check-");
        var setGameDir = FabricLoaderImpl.class.getDeclaredMethod("setGameDir", Path.class);
        setGameDir.setAccessible(true);
        setGameDir.invoke(FabricLoaderImpl.INSTANCE, directory);
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();

        Field field = GhostLayer.class.getDeclaredField("bySection");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var sections = (SectionedCells) field.get(null);
        var original = new SectionedCells();
        original.putAll(sections);
        try {
            sections.clear();
            BlockPos placed = new BlockPos(1, 64, 0);
            BlockPos deleted = new BlockPos(0, 64, 0);
            BlockPos corner = new BlockPos(1, 64, 1);
            BlockPos negative = new BlockPos(-16, 64, -16);
            BlockPos edge64 = new BlockPos(64, 64, 0);
            BlockPos far = new BlockPos(100, 64, 0);
            put(sections, placed, Blocks.STONE.defaultBlockState());
            put(sections, deleted, Blocks.AIR.defaultBlockState());
            put(sections, corner, Blocks.DIRT.defaultBlockState());
            put(sections, negative, Blocks.GOLD_BLOCK.defaultBlockState());
            put(sections, edge64, Blocks.IRON_BLOCK.defaultBlockState());
            put(sections, far, Blocks.DIAMOND_BLOCK.defaultBlockState());

            Vec3 center = new Vec3(.5, 64.5, .5);
            var radiusOne = GhostLayer.nearbyChanges(center, 1);
            require(radiusOne.containsKey(placed.asLong()), "placed block missing");
            require(radiusOne.containsKey(deleted.asLong()), "air deletion missing");
            require(!radiusOne.containsKey(corner.asLong()), "cube corner incorrectly selected");
            require(!radiusOne.containsKey(negative.asLong()), "negative distant block selected");
            require(!radiusOne.containsKey(far.asLong()), "far section selected");
            require(radiusOne.size() == 2, "radius-one result contains unexpected cells");

            sections.get(SectionPos.blockToSection(placed.asLong())).put(placed.asLong(), Blocks.DIAMOND_BLOCK.defaultBlockState());
            require(radiusOne.get(placed.asLong()).equals(Blocks.STONE.defaultBlockState()), "query was not a snapshot");

            var negativeResult = GhostLayer.nearbyChanges(new Vec3(-15.5, 64.5, -15.5), 1);
            require(negativeResult.containsKey(negative.asLong()), "negative section-edge block missing");
            require(GhostLayer.nearbyChanges(center, 64).containsKey(edge64.asLong()), "inclusive radius-64 boundary missing");
            require(!GhostLayer.nearbyChanges(center, 63).containsKey(edge64.asLong()), "radius-63 boundary incorrectly selected");
            for (int invalid : new int[]{-1, 0, 65}) {
                try {
                    GhostLayer.nearbyChanges(center, invalid);
                    throw new AssertionError("invalid radius accepted: " + invalid);
                } catch (IllegalArgumentException expected) {
                    // expected
                }
            }
            Field stampField = GhostLayer.class.getDeclaredField("stamps");
            stampField.setAccessible(true);
            var stamps = (Long2LongOpenHashMap) stampField.get(null);
            stamps.clear();
            stamps.put(placed.asLong(), 10_000L);
            stamps.put(deleted.asLong(), 1_000L);
            var recentCells = GhostLayer.changedSince(5_000L);
            require(recentCells.size() == 1 && recentCells.containsKey(placed.asLong()), "recent-edit filter wrong");
            var target = new SectionedCells();
            put(target, placed, Blocks.COBBLESTONE.defaultBlockState());
            target.mergeCells(recentCells);
            require(target.get(SectionPos.blockToSection(placed.asLong())).get(placed.asLong()) == sections.get(SectionPos.blockToSection(placed.asLong())).get(placed.asLong()), "merge did not overwrite");
            var pages = GhostBook.encode(sections);
            require(pages.getFirst().startsWith(GhostBook.HEADER), "book header missing");
            var decoded = GhostBook.decode(pages);
            require(decoded.size() == sections.size(), "book round trip lost sections");
            for (var section : sections.long2ObjectEntrySet())
                require(decoded.get(section.getLongKey()).equals(section.getValue()), "book round trip changed cells");
            var big = new SectionedCells();
            for (int index = 0; index < 20000; index++) put(big, new BlockPos(index % 100, 64 + index / 10000, index / 100 % 100), index % 7 == 0 ? Blocks.STONE.defaultBlockState() : Blocks.OAK_PLANKS.defaultBlockState());
            var bigPages = GhostBook.encode(big);
            require(bigPages.stream().allMatch(page -> page.length() <= GhostBook.MAX_PAGE_LENGTH), "page too long");
            require(GhostBook.decode(bigPages).size() == big.size(), "big book round trip failed");
            System.out.println("book: 20000 dense cells -> " + bigPages.size() + " pages");
            var huge = new SectionedCells();
            for (int index = 0; index < 400_000; index++) put(huge, new BlockPos(index % 200, 64 + index / 40_000, index / 200 % 200), Blocks.STONE.defaultBlockState());
            boolean refused = false;
            try { GhostBook.encode(huge); } catch (java.io.IOException expected) { refused = true; }
            require(refused, "book over the import limit was written anyway");
            var layerBytes = new java.io.ByteArrayOutputStream();
            LayerStorage.write(layerBytes, big);
            byte[] cut = java.util.Arrays.copyOf(layerBytes.toByteArray(), layerBytes.size() / 2);
            var partial = new SectionedCells();
            try { LayerStorage.read(new java.io.ByteArrayInputStream(cut), partial, "cut"); } catch (java.io.IOException expected) {}
            require(partial.isEmpty(), "truncated layer was partly loaded");
            System.out.println("PASS: book size limit and all-or-nothing layer read");
            // A save that fails while unloading is kept in memory and written on the next retry.
            Field loadedKeyField = GhostLayer.class.getDeclaredField("loadedKey");
            loadedKeyField.setAccessible(true);
            Field unsavedField = GhostLayer.class.getDeclaredField("unsaved");
            unsavedField.setAccessible(true);
            Field pendingField = GhostLayer.class.getDeclaredField("pendingSaves");
            pendingField.setAccessible(true);
            var pendingSaves = (java.util.Map<?, ?>) pendingField.get(null);
            Path layerDirectory = LayerStorage.DIR;
            Files.createDirectories(layerDirectory.getParent());
            Files.deleteIfExists(layerDirectory);
            Files.writeString(layerDirectory, "blocks the save"); // a file where the folder should be
            loadedKeyField.set(null, "smoke_pending");
            unsavedField.set(null, true);
            put(sections, placed, Blocks.STONE.defaultBlockState());
            GhostLayer.unload();
            require(pendingSaves.size() == 1 && !(boolean) unsavedField.get(null), "failed unload save was not kept pending");
            Files.delete(layerDirectory);
            var retry = GhostLayer.class.getDeclaredMethod("retryPendingSaves");
            retry.setAccessible(true);
            retry.invoke(null);
            Path pendingFile = LayerStorage.slotFile("smoke_pending", 1);
            require(pendingSaves.isEmpty() && Files.exists(pendingFile), "pending save was not retried");
            var reread = new SectionedCells();
            LayerStorage.read(pendingFile, reread);
            require(reread.cellAt(placed.asLong()) == Blocks.STONE.defaultBlockState(), "pending save wrote the wrong cells");
            System.out.println("PASS: failed unload save kept and retried");
            stamps.clear();
            System.out.println("PASS: recent-edit filter and slot merge");
            System.out.println("PASS: radius selects placed/deleted cells with spherical inclusive bounds");
        } finally {
            sections.clear();
            sections.putAll(original);
            try (var files = Files.walk(directory)) {
                for (Path path : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static void put(SectionedCells sections, BlockPos pos, BlockState state) {
        sections.putCell(pos.asLong(), state);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
