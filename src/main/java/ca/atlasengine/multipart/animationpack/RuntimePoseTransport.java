package ca.atlasengine.multipart.animationpack;

import net.minestom.server.entity.Player;
import net.minestom.server.instance.Instance;
import net.minestom.server.network.packet.server.CachedPacket;
import net.minestom.server.network.packet.server.play.MapDataPacket;

import java.util.*;

/**
 * Viewer-owned transport for the runtime-pose resource-pack protocol. All channel operations
 * belong to the instance thread. Playback, fit validation and visibility switching belong to
 * the render driver; this class does not advance animations or synchronize client clocks.
 *
 * <p>Bindings must be compiled into the resource pack and their map IDs reserved by the host
 * application. Multiple non-overlapping horizontal bands may share one map ID so fewer distinct
 * map textures and upload item frames are needed on the client.
 */
@org.jetbrains.annotations.ApiStatus.Experimental
public final class RuntimePoseTransport implements AutoCloseable {
    /** For {@code ModelEngine.spectate}: GPU models need the player's map frames in front of the camera. */
    @org.jetbrains.annotations.ApiStatus.Internal
    public static void watchThrough(Player player, net.minestom.server.entity.@org.jetbrains.annotations.Nullable Entity camera) {
        MapUploadViewer.watchThrough(player, camera);
    }

    public static final int SLOT_BYTES = 2048, MAP_BYTES = 128 * 128;
    static final int EXTENDED_APPEARANCE_OFFSET = 16128, EXTENDED_APPEARANCE_BYTES = 19;
    /** Map color IDs for (127, 178, 56) and (255, 0, 0) that hide map-upload frames in text.vsh. */
    private static final byte MAGIC_0 = 6, MAGIC_1 = 18;

    static int appearanceBytes(int bones) {
        if (bones < 1 || bones > RuntimePoseWindow.MAX_NATIVE_BONES) throw new IllegalArgumentException("Native appearance capacity");
        return bones <= 18 ? 6 : bones <= 64 ? EXTENDED_APPEARANCE_BYTES : (bones * 2 + 6) / 7;
    }

    static int appearanceOffset(int bones) {
        return appearanceOffset(bones, MAP_BYTES);
    }

    static int appearanceOffset(int bones, int bandBytes) {
        if (bones <= 18) return bandBytes;
        if (bandBytes == MAP_BYTES) {
            return appearanceBytes(bones) == EXTENDED_APPEARANCE_BYTES ? EXTENDED_APPEARANCE_OFFSET : tailOffset(appearanceBytes(bones), MAP_BYTES);
        }
        return tailOffset((bones * 2 + 6) / 7, bandBytes);
    }

    /** Start of the whole map rows that hold a payload at the end of a band. */
    private static int tailOffset(int bytes, int limit) { return limit - ((bytes + 127) / 128) * 128; }

    /**
     * @param detailLevels reduced carriers the pack provides besides the full one, named
     *                     {@code itemModel + "_l1"}, {@code "_l2"}, ... with fewer cubes each
     * @param glowCarrier  the pack also provides {@code itemModel + "_g"}, the carrier to draw
     *                     while the model glows (the full carrier packs faces, which the outline
     *                     pass cannot draw)
     * @param bandOffset   pixel offset of this channel's horizontal band within the 128x128 map
     * @param bandBytes    pixel capacity of this channel's band (multiple of 128, at most 16384)
     * @param itemSlot     which of an item model shared by several channels is this one's, or -1
     * @param extraMapIds  maps with further static geometry, which mirror the band
     */
    public record Binding(int mapId, String itemModel, int detailLevels, boolean glowCarrier, int bandOffset, int bandBytes, int itemSlot, List<Integer> extraMapIds) {
        public Binding(int mapId, String itemModel) { this(mapId, itemModel, 0, false, 0, MAP_BYTES); }
        public Binding(int mapId, String itemModel, int detailLevels, boolean glowCarrier, int bandOffset, int bandBytes) {
            this(mapId, itemModel, detailLevels, glowCarrier, bandOffset, bandBytes, -1, List.of());
        }
        String uniqueItemKey() { return itemSlot >= 0 ? itemModel + "#" + itemSlot : itemModel; }
        public Binding {
            if (detailLevels < 0 || detailLevels > 8) throw new IllegalArgumentException("Invalid detail levels");
            if (mapId < 0) throw new IllegalArgumentException("Map ID must be nonnegative");
            if (itemSlot < -1) throw new IllegalArgumentException("Invalid item slot");
            if (bandBytes <= 0 || bandBytes > MAP_BYTES || bandBytes % 128 != 0)
                throw new IllegalArgumentException("Invalid band size");
            if (bandOffset < 0 || bandOffset % 128 != 0 || bandOffset + bandBytes > MAP_BYTES)
                throw new IllegalArgumentException("Invalid band offset");
            extraMapIds = List.copyOf(extraMapIds);
            for (int extra : extraMapIds)
                if (extra < 0 || extra == mapId) throw new IllegalArgumentException("Invalid extra map ID: " + extra);
            Objects.requireNonNull(itemModel);
            if (!itemModel.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
                throw new IllegalArgumentException("Invalid compiled item-model identifier");
        }
    }

    private record MapKey(Instance instance, int mapId) {}

    private static final class SharedViewer {
        final MapUploadViewer upload;
        int refs;
        SharedViewer(MapUploadViewer upload) { this.upload = upload; }
    }

    /** Backing 128x128 map shared by all non-overlapping bands with the same (instance, mapId). */
    private static final class SharedMap {
        final int mapId;
        final Instance instance;
        final byte[] pixels = new byte[MAP_BYTES];
        final Map<Player, SharedViewer> viewers = new LinkedHashMap<>();
        final List<RuntimePoseTransport> activeBands = new ArrayList<>(4);
        int leases;

        SharedMap(Instance instance, int mapId, boolean banded) {
            this.instance = instance;
            this.mapId = mapId;
            if (banded) {
                pixels[0] = MAGIC_0;
                pixels[1] = MAGIC_1;
            }
        }

        synchronized void attachViewer(Player player, RuntimePoseTransport band) {
            var existing = viewers.get(player);
            if (existing == null) {
                byte[] full = pixels.clone();
                for (var active : activeBands) active.applyGlowOverride(player.getUuid(), full, 0, 0, 128, 128);
                player.sendPacket(new MapDataPacket(mapId, (byte) 0, true, false, List.of(),
                        new MapDataPacket.ColorContent((byte) 128, (byte) 128, (byte) 0, (byte) 0, full)));
                var sv = new SharedViewer(MapUploadViewer.attach(player, instance, mapId));
                sv.refs = 1;
                viewers.put(player, sv);
            } else {
                existing.refs++;
                int len = Math.max(band.bandBytes, band.staticTailEnd);
                byte[] slice = Arrays.copyOfRange(pixels, band.bandOffset, band.bandOffset + len);
                band.sendMap(player, band.bandPacket(0, len / 128, slice));
            }
        }

        synchronized void detachViewer(Player player) {
            var existing = viewers.get(player);
            if (existing == null) return;
            if (--existing.refs <= 0) {
                viewers.remove(player);
                existing.upload.close();
            }
        }

        synchronized void syncPosition(Player player) {
            var existing = viewers.get(player);
            if (existing != null) existing.upload.syncPosition();
        }
    }

    /**
     * Cross-model pool sharing 128x128 maps in 4,096-byte (32-row) quarters. Allocations prefer
     * the most recently opened partially-filled map for the same instance so models spawned
     * consecutively share a map texture and hit Minecraft's {@code lastRenderType} fast path.
     */
    public static final class SharedPool {
        static final int QUARTER_BYTES = 4096;
        private static final class Slot {
            final int mapId;
            final Instance instance;
            SharedMap map;
            int usedMask; // bits 0..3 = quarters 0..3
            Slot(Instance instance, int mapId) { this.instance = instance; this.mapId = mapId; }
        }

        /**
         * The leases of one world. A viewer is in one world at a time and maps are sent per
         * world, so every world has the full range of map ids to itself.
         */
        private static final class World {
            final List<Slot> slots;
            final ArrayDeque<Slot> open = new ArrayDeque<>();
            World(Instance instance, List<Integer> mapIds) {
                slots = mapIds.stream().map(id -> new Slot(instance, id)).toList();
            }
        }

        private final List<Integer> mapIds;
        private final Map<Instance, World> worlds = new HashMap<>();

        public SharedPool(List<Integer> mapIds) {
            if (mapIds.isEmpty()) throw new IllegalArgumentException("No shared runtime map IDs");
            var unique = new HashSet<Integer>();
            for (int id : mapIds)
                if (id < 0 || !unique.add(id)) throw new IllegalArgumentException("Duplicate or negative shared map ID: " + id);
            this.mapIds = List.copyOf(mapIds);
        }

        synchronized Optional<RuntimePoseTransport> acquire(Instance instance, Map<Long, Binding> bindingByMapQuarter, int quarters) {
            Objects.requireNonNull(instance);
            if (quarters < 1 || quarters > 4) throw new IllegalArgumentException("Invalid quarter count: " + quarters);
            int baseMask = (1 << quarters) - 1;
            var world = worlds.computeIfAbsent(instance, ignored -> new World(instance, mapIds));
            var open = world.open;
            // Prefer the most recently touched partially-filled map for spawn-order locality.
            for (Slot slot : open) {
                if (slot.usedMask == 0xF) continue;
                int startQ = findContiguous(slot.mapId, slot.usedMask, quarters, baseMask, bindingByMapQuarter);
                if (startQ >= 0) {
                    return Optional.of(claim(slot, startQ, quarters, bindingByMapQuarter.get(key(slot.mapId, startQ)), open));
                }
            }
            for (Slot slot : world.slots) {
                if (slot.usedMask == 0) {
                    int startQ = findContiguous(slot.mapId, 0, quarters, baseMask, bindingByMapQuarter);
                    if (startQ < 0) continue;
                    slot.map = new SharedMap(instance, slot.mapId, quarters < 4);
                    return Optional.of(claim(slot, startQ, quarters, bindingByMapQuarter.get(key(slot.mapId, startQ)), open));
                }
            }
            return Optional.empty();
        }

        static long key(int mapId, int quarter) { return ((long) mapId << 2) | (quarter & 3L); }

        private static int findContiguous(int mapId, int usedMask, int quarters, int baseMask, Map<Long, Binding> allowed) {
            for (int q = 0; q <= 4 - quarters; q++) {
                if ((usedMask & (baseMask << q)) == 0 && allowed.containsKey(key(mapId, q))) return q;
            }
            return -1;
        }

        private RuntimePoseTransport claim(Slot slot, int startQuarter, int quarters, Binding binding, ArrayDeque<Slot> open) {
            if (binding == null) throw new IllegalStateException("Missing binding for shared map " + slot.mapId + " q=" + startQuarter);
            int mask = ((1 << quarters) - 1) << startQuarter;
            slot.usedMask |= mask;
            slot.map.leases++;
            open.remove(slot);
            if (slot.usedMask != 0xF) open.addFirst(slot);
            var channel = new RuntimePoseTransport(null, this, slot, mask, binding, slot.instance, List.of(slot.map));
            synchronized (slot.map) {
                slot.map.activeBands.add(channel);
            }
            return channel;
        }

        synchronized void release(RuntimePoseTransport channel, Slot slot, int mask) {
            synchronized (slot.map) {
                slot.map.activeBands.remove(channel);
            }
            slot.usedMask &= ~mask;
            var world = worlds.get(slot.instance);
            world.open.remove(slot);
            if (--slot.map.leases > 0) {
                world.open.addFirst(slot);
                return;
            }
            slot.map = null;
            if (world.slots.stream().allMatch(other -> other.usedMask == 0)) worlds.remove(slot.instance);
        }

        synchronized int availableQuarters(Instance instance) {
            var world = worlds.get(instance);
            if (world == null) return 4 * mapIds.size();
            int free = 0;
            for (Slot s : world.slots) free += 4 - Integer.bitCount(s.usedMask);
            return free;
        }
    }

    /** One shared pool per reserved pack range. A live lease cannot be reused by another model. */
    public static final class Pool {
        private final List<Binding> bindings;
        /** Per world, like the maps: see {@link SharedPool.World}. */
        private final Map<Instance, Set<Binding>> leased = new HashMap<>();
        private final Map<MapKey, SharedMap> maps = new HashMap<>();
        private final SharedPool sharedPool;
        private final Map<Long, Binding> sharedBindings;
        private final int sharedQuarters;

        public Pool(List<Binding> bindings) {
            this.bindings = List.copyOf(bindings);
            this.sharedPool = null;
            this.sharedBindings = null;
            this.sharedQuarters = 0;
            if (bindings.isEmpty()) throw new IllegalArgumentException("No runtime map bindings");
            if (bindings.stream().map(Binding::uniqueItemKey).distinct().count() != bindings.size())
                throw new IllegalArgumentException("Each map channel needs a unique item model");
            var perMap = new HashMap<Integer, List<Binding>>();
            for (Binding b : bindings) {
                var list = perMap.computeIfAbsent(b.mapId(), ignored -> new ArrayList<>());
                for (Binding other : list) {
                    if (b.bandOffset() < other.bandOffset() + other.bandBytes()
                            && other.bandOffset() < b.bandOffset() + b.bandBytes()) {
                        throw new IllegalArgumentException("Each map channel needs a unique map ID or non-overlapping band");
                    }
                }
                list.add(b);
            }
        }

        Pool(SharedPool sharedPool, List<Binding> bindings, int quarters) {
            this.sharedPool = Objects.requireNonNull(sharedPool);
            this.bindings = List.copyOf(bindings);
            this.sharedQuarters = quarters;
            var byKey = new HashMap<Long, Binding>(bindings.size() * 2);
            for (Binding b : bindings) {
                if (b.bandOffset() % SharedPool.QUARTER_BYTES != 0 || b.bandBytes() != quarters * SharedPool.QUARTER_BYTES)
                    throw new IllegalArgumentException("Shared binding must align to quarter boundaries");
                int q = b.bandOffset() / SharedPool.QUARTER_BYTES;
                if (byKey.putIfAbsent(SharedPool.key(b.mapId(), q), b) != null)
                    throw new IllegalArgumentException("Duplicate shared binding for map " + b.mapId() + " quarter " + q);
            }
            this.sharedBindings = Map.copyOf(byKey);
        }

        public synchronized Optional<RuntimePoseTransport> acquire(Instance instance) {
            Objects.requireNonNull(instance);
            if (sharedPool != null) {
                return sharedPool.acquire(instance, sharedBindings, sharedQuarters);
            }
            var used = leased.computeIfAbsent(instance, ignored -> new HashSet<>());
            for (Binding binding : bindings) {
                if (used.add(binding)) {
                    var ids = new ArrayList<Integer>();
                    ids.add(binding.mapId());
                    ids.addAll(binding.extraMapIds());
                    var own = ids.stream().map(id -> maps.computeIfAbsent(new MapKey(instance, id),
                            ignored -> new SharedMap(instance, id, binding.bandBytes() < MAP_BYTES))).toList();
                    var channel = new RuntimePoseTransport(this, null, null, 0, binding, instance, own);
                    for (var map : own) {
                        map.leases++;
                        synchronized (map) {
                            map.activeBands.add(channel);
                        }
                    }
                    return Optional.of(channel);
                }
            }
            return Optional.empty();
        }

        private synchronized void release(RuntimePoseTransport channel) {
            var used = leased.get(channel.instance);
            used.remove(channel.binding);
            if (used.isEmpty()) leased.remove(channel.instance);
            for (var map : channel.maps) {
                synchronized (map) {
                    map.activeBands.remove(channel);
                }
                if (--map.leases <= 0) maps.remove(new MapKey(channel.instance, map.mapId));
            }
        }

        /** Channels free in this world. */
        public synchronized int available(Instance instance) {
            if (sharedPool != null) return sharedPool.availableQuarters(instance) / sharedQuarters;
            return bindings.size() - leased.getOrDefault(instance, Set.of()).size();
        }
    }

    private final Pool pool;
    private final SharedPool sharedPool;
    private final SharedPool.Slot sharedSlot;
    private final int sharedMask;
    private final Binding binding;
    private final Instance instance;
    /** The channel's map, then those with further static geometry. Their bands are the same. */
    private final List<SharedMap> maps;
    private final SharedMap map;
    private final int bandOffset, bandBytes, bandRow, bandRows;
    private final Set<Player> viewers = new LinkedHashSet<>();
    private boolean closed;
    private int batchDepth;
    private final int[] dirtyMinCol, dirtyMaxCol;
    private int dirtyFirstRow = Integer.MAX_VALUE, dirtyLastRow = -1;

    /** Coalesce subsequent writes in this channel into minimal contiguous MapDataPackets. */
    void beginBatch() {
        requireOpen();
        batchDepth++;
    }

    void endBatch() {
        if (batchDepth <= 0) return;
        if (--batchDepth > 0) return;
        if (dirtyLastRow < 0) {
            pruneViewers();
            return;
        }
        flushDirty();
    }

    /** Stores data in every map of this channel. */
    private void store(int offset, byte[] data) {
        for (var each : maps) {
            synchronized (each) {
                System.arraycopy(data, 0, each.pixels, bandOffset + offset, data.length);
            }
        }
    }

    private byte[] stored(int offset, int length) {
        synchronized (map) {
            return Arrays.copyOfRange(map.pixels, bandOffset + offset, bandOffset + offset + length);
        }
    }

    /** Stores data and sends the bounding rectangle of what changed; false when nothing did. */
    private boolean patch(int offset, byte[] data) {
        int firstRow = Integer.MAX_VALUE, lastRow = -1, firstColumn = 127, lastColumn = 0;
        synchronized (map) {
            for (int i = 0; i < data.length; i++) if (map.pixels[bandOffset + offset + i] != data[i]) {
                firstRow = Math.min(firstRow, i / 128); lastRow = i / 128;
                firstColumn = Math.min(firstColumn, i % 128); lastColumn = Math.max(lastColumn, i % 128);
            }
        }
        if (lastRow < 0) return false;
        store(offset, data);
        send(offset / 128 + firstRow, lastRow - firstRow + 1, firstColumn, lastColumn);
        return true;
    }

    /** Sends part of the stored band to every viewer, at once or with the current batch. */
    private void send(int localRow, int rows, int firstColumn, int lastColumn) {
        markDirtyRect(localRow, rows, firstColumn, lastColumn);
        if (batchDepth == 0) flushDirty();
    }

    private void markDirtyRect(int localRow, int rows, int firstCol, int lastCol) {
        int endRow = localRow + rows - 1;
        dirtyFirstRow = Math.min(dirtyFirstRow, localRow);
        dirtyLastRow = Math.max(dirtyLastRow, endRow);
        for (int r = localRow; r <= endRow; r++) {
            if (dirtyMaxCol[r] < 0) {
                dirtyMinCol[r] = firstCol;
                dirtyMaxCol[r] = lastCol;
            } else {
                if (firstCol < dirtyMinCol[r]) dirtyMinCol[r] = firstCol;
                if (lastCol > dirtyMaxCol[r]) dirtyMaxCol[r] = lastCol;
            }
        }
    }

    private void flushDirty() {
        pruneViewers();
        if (closed) { clearDirty(); return; }
        int r = dirtyFirstRow;
        int limit = dirtyLastRow;
        while (r <= limit) {
            while (r <= limit && dirtyMaxCol[r] < 0) r++;
            if (r > limit) break;
            int runStart = r;
            int runEnd = r;
            int minCol = dirtyMinCol[r];
            int maxCol = dirtyMaxCol[r];
            int scan = r + 1;
            // Merge dirty runs separated by <= 2 clean rows (avoids extra packet header/dispatch).
            while (scan <= limit && scan - runEnd <= 3) {
                if (dirtyMaxCol[scan] >= 0) {
                    runEnd = scan;
                    if (dirtyMinCol[scan] < minCol) minCol = dirtyMinCol[scan];
                    if (dirtyMaxCol[scan] > maxCol) maxCol = dirtyMaxCol[scan];
                }
                scan++;
            }
            int columns = maxCol - minCol + 1;
            int rows = runEnd - runStart + 1;
            byte[] snapshot = new byte[columns * rows];
            synchronized (map) {
                for (int row = 0; row < rows; row++) {
                    System.arraycopy(map.pixels, bandOffset + (runStart + row) * 128 + minCol, snapshot, row * columns, columns);
                }
            }
            broadcast(new MapDataPacket(binding.mapId(), (byte) 0, true, false, List.of(),
                    new MapDataPacket.ColorContent((byte) columns, (byte) rows, (byte) minCol, (byte) (bandRow + runStart), snapshot)));
            r = runEnd + 1;
        }
        clearDirty();
    }

    private void clearDirty() {
        if (dirtyLastRow >= 0) {
            Arrays.fill(dirtyMaxCol, dirtyFirstRow, dirtyLastRow + 1, -1);
            dirtyFirstRow = Integer.MAX_VALUE;
            dirtyLastRow = -1;
        }
    }
    private NativeBoneGlow nativeGlow;
    private int glowOffset;

    void setNativeGlow(NativeBoneGlow glow, int offset, Runnable beforePublish) {
        requireOpen();
        byte[] common = glow.common();
        if (offset < SLOT_BYTES || offset % 128 != 0 || offset > bandBytes - common.length)
            throw new IllegalArgumentException("Native glow dimensions");

        var previous = nativeGlow;
        boolean moved = offset != glowOffset;
        if (!moved && previous != null && Arrays.equals(previous.common(), common)
                && sameGlowOverrides(previous.viewers(), glow.viewers())) return;

        beforePublish.run();
        nativeGlow = glow;
        glowOffset = offset;
        int rows = (common.length + 127) / 128;
        store(offset, common);
        byte[] patchBytes = stored(offset, rows * 128);
        pruneViewers();
        var patch = bandPacket(offset / 128, rows, patchBytes);
        for (Player viewer : viewers) {
            UUID id = viewer.getUuid();
            if (moved || previous == null || !Arrays.equals(previous.forViewer(id), glow.forViewer(id)))
                sendMapAll(viewer, patch);
        }
    }

    private static boolean sameGlowOverrides(Map<UUID, byte[]> a, Map<UUID, byte[]> b) {
        return a.keySet().equals(b.keySet()) && a.entrySet().stream().allMatch(e -> Arrays.equals(e.getValue(), b.get(e.getKey())));
    }

    /** Seeds immutable map-resident static geometry and texture beyond the dynamic band. Call before the first viewer. */
    void setNativeStaticGeometry(int offset, byte[] data, List<byte[]> extraData) {
        requireOpen();
        if (!viewers.isEmpty()) throw new IllegalStateException("Static geometry after the first viewer");
        if (offset < bandBytes || offset % 128 != 0) throw new IllegalArgumentException("Native static geometry dimensions");
        var all = new ArrayList<byte[]>();
        all.add(data);
        all.addAll(extraData);
        if (all.size() != maps.size())
            throw new IllegalArgumentException("Expected " + (maps.size() - 1) + " extra static geometries, got " + extraData.size());
        for (byte[] each : all)
            if (each.length == 0 || each.length % 128 != 0 || bandOffset + offset + each.length > MAP_BYTES)
                throw new IllegalArgumentException("Native static geometry dimensions");
        staticTailEnd = offset + data.length;
        for (int i = 0; i < all.size(); i++) {
            synchronized (maps.get(i)) {
                System.arraycopy(all.get(i), 0, maps.get(i).pixels, bandOffset + offset, all.get(i).length);
            }
        }
    }

    private int staticTailEnd;
    private int rootTrackOffset = -1;

    /** Writes the root-track rows; only the bounding rectangle of changed pixels is sent. */
    void setNativeRootTrack(int offset, byte[] track) {
        requireOpen();
        if (offset % 128 != 0 || track.length % 128 != 0 || offset < SLOT_BYTES || offset + track.length > glowOffset)
            throw new IllegalArgumentException("Native root track dimensions");
        rootTrackOffset = offset;
        patch(offset, track);
    }

    private void applyGlowOverride(UUID viewerId, byte[] data, int x, int z, int columns, int rows) {
        if (nativeGlow == null || !nativeGlow.viewers().containsKey(viewerId)) return;
        byte[] override = nativeGlow.forViewer(viewerId);
        int absGlow = bandOffset + glowOffset;
        if (z * 128 >= absGlow + override.length || (z + rows) * 128 <= absGlow) return;
        for (int row = 0; row < rows; row++) for (int col = 0; col < columns; col++) {
            int index = (z + row) * 128 + x + col - absGlow;
            if (index >= 0 && index < override.length) data[row * columns + col] = override[index];
        }
    }

    private void sendMapAll(Player viewer, MapDataPacket packet) {
        beforeSending.accept(viewer);
        for (var each : maps) sendMap(viewer, forMap(each, packet));
    }

    private MapDataPacket forMap(SharedMap target, MapDataPacket packet) {
        return target == map ? packet
                : new MapDataPacket(target.mapId, packet.scale(), packet.locked(), packet.trackingPosition(), packet.icons(), packet.colorContent());
    }

    private void sendMap(Player viewer, MapDataPacket packet) {
        var colors = packet.colorContent();
        if (nativeGlow == null || !nativeGlow.viewers().containsKey(viewer.getUuid()) || colors == null) { viewer.sendPacket(packet); return; }
        int x = Byte.toUnsignedInt(colors.x()), z = Byte.toUnsignedInt(colors.z()), columns = Byte.toUnsignedInt(colors.columns()), rows = Byte.toUnsignedInt(colors.rows());
        byte[] override = nativeGlow.forViewer(viewer.getUuid());
        int absGlow = bandOffset + glowOffset;
        if (z * 128 >= absGlow + override.length || (z + rows) * 128 <= absGlow) { viewer.sendPacket(packet); return; }
        byte[] copy = colors.data().clone();
        applyGlowOverride(viewer.getUuid(), copy, x, z, columns, rows);
        viewer.sendPacket(new MapDataPacket(packet.mapId(), (byte) 0, true, false, List.of(), new MapDataPacket.ColorContent(colors.columns(), colors.rows(), colors.x(), colors.z(), copy)));
    }

    private byte[] nativeAppearance;
    private byte nativeAppearanceMarker;
    private boolean extendedAppearance;
    private int appearanceTailOffset;

    /** Independent API controls in the first slot header, preserved when its history wraps. */
    void setNativeAppearance(List<RuntimePoseWindow.Bone> bones, ca.atlasengine.multipart.GenericModelImpl model,
                             byte[] palette, Runnable beforePublish) {
        if (bones.size() > 18) {
            if (bones.size() > RuntimePoseWindow.MAX_NATIVE_BONES) throw new IllegalArgumentException("Native appearance capacity");
            int count = bandBytes < MAP_BYTES ? (bones.size() * 2 + 6) / 7 : appearanceBytes(bones.size());
            byte[] digits = new byte[count];
            for (int i = 0; i < bones.size(); i++) {
                int value = appearanceCode(model, bones.get(i).name());
                int bit = i * 2, word = bit / 7, shift = bit % 7;
                digits[word] |= (byte) ((value << shift) & 127);
                if (shift == 6) digits[word + 1] |= (byte) (value >>> 1);
            }
            for (int i = 0; i < digits.length; i++) digits[i] = palette[digits[i]];
            setNativeAppearanceBytes(digits, palette, true, beforePublish); return;
        }
        long flags = 0;
        for (int i = 0; i < bones.size(); i++) flags |= (long) appearanceCode(model, bones.get(i).name()) << (i * 2);
        setNativeAppearance(flags, palette, beforePublish);
    }

    /** Two bits per bone: 1 hidden, 2 hit color. */
    private static int appearanceCode(ca.atlasengine.multipart.GenericModelImpl model, String name) {
        return model.getPart(name) instanceof ca.atlasengine.multipart.model_bones.display_entity.ModelBonePartDisplay part
                ? ((!part.isVisible() || part.getRenderState().equals("invisible") ? 1 : 0) | (part.getRenderState().equals("hit") ? 2 : 0)) : 0;
    }

    void setNativeAppearance(long flags, byte[] palette, Runnable beforePublish) {
        requireOpen();
        if (flags < 0 || flags >= (1L << 36) || palette.length != 128) throw new IllegalArgumentException("Invalid native appearance");
        byte[] encoded = new byte[6]; for (int i = 0; i < 6; i++) encoded[i] = palette[(int) (flags >>> (i * 7)) & 127];
        setNativeAppearanceBytes(encoded, palette, false, beforePublish);
    }

    void setNativeAppearanceBytes(byte[] encoded, byte[] palette, boolean extended, Runnable beforePublish) {
        requireOpen();
        int minExtended = bandBytes < MAP_BYTES ? 1 : EXTENDED_APPEARANCE_BYTES;
        if ((extended ? (encoded.length < minExtended || encoded.length > appearanceBytes(RuntimePoseWindow.MAX_NATIVE_BONES)) : encoded.length != 6) || palette.length != 128)
            throw new IllegalArgumentException("Native appearance dimensions");
        if (Arrays.equals(nativeAppearance, encoded) && extendedAppearance == extended) return;
        boolean changedLayout = nativeAppearance == null || extendedAppearance != extended || nativeAppearance.length != encoded.length;
        beforePublish.run();
        nativeAppearance = encoded.clone();
        extendedAppearance = extended;
        boolean useBundleOffset = bandBytes < MAP_BYTES || encoded.length != EXTENDED_APPEARANCE_BYTES;
        nativeAppearanceMarker = palette[extended ? (useBundleOffset ? 3 : 2) : 1];
        appearanceTailOffset = useBundleOffset ? tailOffset(encoded.length, bandBytes) : EXTENDED_APPEARANCE_OFFSET;
        int offset = extended ? appearanceTailOffset : 23;
        store(offset, encoded);
        store(30, new byte[] {nativeAppearanceMarker});
        // First use publishes both the header marker and distant flags atomically.
        // Normal updates touch only appearance rows. Late viewers get the full image.
        if (!extended) send(0, 1, 23, 30);
        else if (changedLayout) send(0, bandRows, 0, 127);
        else if (encoded.length > 128) send(offset / 128, bandRows - offset / 128, 0, 127);
        else send(offset / 128, 1, 0, encoded.length - 1);
    }

    private RuntimePoseTransport(Pool pool, SharedPool sharedPool, SharedPool.Slot sharedSlot, int sharedMask,
                                 Binding binding, Instance instance, List<SharedMap> maps) {
        this.pool = pool;
        this.sharedPool = sharedPool;
        this.sharedSlot = sharedSlot;
        this.sharedMask = sharedMask;
        this.binding = binding;
        this.instance = instance;
        this.maps = maps;
        this.map = maps.getFirst();
        this.bandOffset = binding.bandOffset();
        this.bandBytes = binding.bandBytes();
        this.bandRow = bandOffset / 128;
        this.bandRows = bandBytes / 128;
        this.dirtyMinCol = new int[bandRows];
        this.dirtyMaxCol = new int[bandRows];
        Arrays.fill(this.dirtyMaxCol, -1);
        this.glowOffset = bandBytes;
        this.appearanceTailOffset = bandBytes == MAP_BYTES ? EXTENDED_APPEARANCE_OFFSET : bandBytes - 128;
    }

    public Binding binding() { return binding; }

    /** Send the complete current image before spawning this viewer's upload helpers. */
    public void addViewer(Player player) {
        requireOpen();
        if (player.isRemoved() || player.getInstance() != instance)
            throw new IllegalArgumentException("Viewer must be present in the channel's instance");
        if (!viewers.add(player)) return;
        for (var each : maps) each.attachViewer(player, this);
    }

    public void removeViewer(Player player) {
        if (viewers.remove(player)) {
            for (var each : maps) each.detachViewer(player);
        }
    }

    /** Also call on idle frames: disconnected/world-changing viewers must not retain helpers. */
    public void pruneViewers() {
        for (Player player : List.copyOf(viewers)) {
            if (player.isRemoved() || player.getInstance() != instance) {
                removeViewer(player);
                if (closed) return;
                continue;
            }
            for (var each : maps) each.syncPosition(player);
        }
    }

    /** Publish an immutable slot snapshot; suppress byte-identical retransmissions. */
    public boolean writeSlot(int slot, byte[] window) {
        requireOpen();
        if (slot < 0 || slot >= requireHistory(window.length, slot + 1)) throw new IllegalArgumentException("Invalid runtime pose slot");
        if (slot == 0) window = withAppearance(window.clone());
        return patch(slot * window.length, window);
    }

    /** Where the root track, else the glow or appearance, starts. */
    private int historyEnd() {
        return rootTrackOffset >= 0 ? rootTrackOffset : Math.min(glowOffset, extendedAppearance ? appearanceTailOffset : bandBytes);
    }

    /** The slots of this size a band can hold; at least {@code count} have to fit. */
    private int requireHistory(int stride, int count) {
        if (stride != SLOT_BYTES && !NativePoseStream.DENSE_SLOT_SIZES.contains(stride)) throw new IllegalArgumentException("Invalid native slot size");
        if (count * stride > historyEnd()) throw new IllegalArgumentException("Native history reaches the rows after it");
        return Math.min(stride == SLOT_BYTES ? NativePoseStream.SLOT_COUNT : NativePoseStream.DENSE_SLOT_COUNT, bandBytes / stride);
    }

    /** The first slot's header carries the appearance of small rigs, and where that of others is. */
    private byte[] withAppearance(byte[] band) {
        if (nativeAppearance == null) return band;
        if (!extendedAppearance) System.arraycopy(nativeAppearance, 0, band, 23, nativeAppearance.length);
        band[30] = nativeAppearanceMarker;
        return band;
    }

    /**
     * Replace the ring in one map patch when playback changes. Unused slots are cleared in
     * that same packet, so an obsolete future window cannot become selected later. The rows
     * after the slots (root track, glow, appearance) keep their current content.
     */
    boolean replaceNativeWindows(List<byte[]> windows) {
        requireOpen();
        if (windows.isEmpty()) throw new IllegalArgumentException("Native history required");
        int stride = windows.getFirst().length;
        if (windows.size() > requireHistory(stride, windows.size())) throw new IllegalArgumentException("Invalid window count");
        byte[] current = stored(0, bandBytes), replacement = current.clone();
        Arrays.fill(replacement, 0, historyEnd(), (byte) 0);
        for (int i = 0; i < windows.size(); i++) {
            if (windows.get(i).length != stride) throw new IllegalArgumentException("Invalid window length");
            System.arraycopy(windows.get(i), 0, replacement, i * stride, stride);
        }
        withAppearance(replacement);
        if (Arrays.equals(current, replacement)) return false;
        store(0, replacement);
        send(0, bandRows, 0, 127);
        return true;
    }

    private java.util.function.Consumer<Player> beforeSending = player -> {};
    /** Runs before every map update to a viewer. */
    void beforeSending(java.util.function.Consumer<Player> action) { beforeSending = action; }

    /** Frozen viewers keep their last image until their private handoff releases them. */
    private void broadcast(MapDataPacket packet) {
        // Encoded once for everyone who gets the same bytes; only a viewer with their own glow does not.
        List<CachedPacket> shared = null;
        for (Player player : viewers) {
            if (viewers.size() == 1 || nativeGlow != null && nativeGlow.viewers().containsKey(player.getUuid())) {
                sendMapAll(player, packet);
                continue;
            }
            if (shared == null) {
                shared = maps.stream().map(each -> new CachedPacket(forMap(each, packet))).toList();
            }
            beforeSending.accept(player);
            for (var each : shared) player.sendPacket(each);
        }
    }

    private MapDataPacket bandPacket(int localRow, int rows, byte[] data) {
        return new MapDataPacket(binding.mapId(), (byte) 0, true, false, List.of(),
                new MapDataPacket.ColorContent((byte) 128, (byte) rows, (byte) 0, (byte) (bandRow + localRow), data));
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Runtime pose channel is closed");
    }

    @Override public void close() {
        if (closed) return;
        if (bandBytes < MAP_BYTES) {
            synchronized (map) {
                Arrays.fill(map.pixels, bandOffset, bandOffset + bandBytes, (byte) 0);
                if (bandOffset == 0) {
                    map.pixels[0] = MAGIC_0;
                    map.pixels[1] = MAGIC_1;
                }
            }
        }
        for (Player player : List.copyOf(viewers)) removeViewer(player);
        closed = true;
        if (sharedPool != null) sharedPool.release(this, sharedSlot, sharedMask);
        else pool.release(this);
    }
}
