package dev.ghostwright.coop;

import dev.ghostwright.GhostLayer;
import dev.ghostwright.GhostMode;
import dev.ghostwright.Ghostwright;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * One live link to a peer, born from a successful hole-punch. Ghost-layer edits go out over a tiny reliable,
 * in-order stream (go-back-N with cumulative acks) on top of UDP. Mesh topology: every pair links separately.
 * Packets: magic, token, type, then P/R: long time | D: int seq, int worldKey, short count, count*(long pos, int blockId; -1 = clear) | K: int next-expected seq
 * | S (every tick, unreliable): int worldKey, 3 double pos, 3 float yRot/xRot/yHead, byte pose, byte flags (1 ghost, 2 shift), 2 int item id main/off.
 */
public final class Session {
    public static final List<Session> ALL = new CopyOnWriteArrayList<>();
    static final int MAGIC = 0x47575031; // "GWP1"
    static final int HEADER_SIZE = 4 + 4 + 1; // magic, token, type
    static final char TYPE_PING = 'P';
    static final char TYPE_PONG = 'R';
    private static final char TYPE_EDITS = 'D';
    private static final char TYPE_ACK = 'K';
    private static final char TYPE_STATE = 'S';

    private static final int MAX_EDITS_PER_PACKET = 90;
    private static final int SEND_WINDOW_PACKETS = 32;
    private static final long RESEND_AFTER_NANOS = 300_000_000L;
    private static final long TIMEOUT_NANOS = 10_000_000_000L;
    private static final long PING_INTERVAL_NANOS = 1_000_000_000L;
    private static final long DUE_IMMEDIATELY_OFFSET_NANOS = 1_000_000_000L; // any value above RESEND_AFTER_NANOS
    private static final int SOCKET_POLL_MILLIS = 50;
    private static final int RECEIVE_BUFFER_SIZE = 1500;
    private static final int EDITS_BODY_FIXED_SIZE = 4 + 4 + 2; // sequence, world key, count
    private static final int EDIT_SIZE = 8 + 4; // packed position, block state id
    private static final int ACK_BODY_SIZE = 4;
    private static final int STATE_BODY_SIZE = 4 + 3 * 8 + 3 * 4 + 1 + 1 + 2 * 4; // see the class comment
    private static final int FLAG_GHOST_MODE = 1;
    private static final int FLAG_SHIFT_KEY = 2;
    private static final double MAX_HORIZONTAL_COORDINATE = 3e7;
    private static final double MAX_VERTICAL_COORDINATE = 1e5;

    private static final class InflightPacket {
        final byte[] data;
        long sentAtNanos;

        InflightPacket(byte[] data, long sentAtNanos) {
            this.data = data;
            this.sentAtNanos = sentAtNanos;
        }
    }

    private final DatagramSocket socket;
    private final InetSocketAddress peer;
    private final int token;
    private final String name;
    private final boolean inviter;
    private volatile boolean open = true;

    private final LongArrayList queuedPositions = new LongArrayList();
    private final IntArrayList queuedIds = new IntArrayList();
    private final IntArrayList queuedWorldKeys = new IntArrayList(); // per edit, so a dimension change can't relabel queued edits
    private int queueHead, nextSequence, expectedSequence;
    private PeerGhost ghost; // main thread only
    private final TreeMap<Integer, InflightPacket> inflight = new TreeMap<>();

    Session(DatagramSocket socket, InetSocketAddress peer, int token, String name, boolean inviter) {
        this.socket = socket;
        this.peer = peer;
        this.token = token;
        this.name = name;
        this.inviter = inviter;
    }

    // ---- main thread ----

    /** A local ghost edit (null = back to the real block) goes to every peer. */
    public static void broadcast(long packedPosition, BlockState state) {
        if (ALL.isEmpty()) return;
        int id = state == null ? -1 : Block.getId(state);
        for (Session session : ALL) session.enqueue(packedPosition, id);
    }

    String name() { return name; }

    /** Our ghost's position, facing, pose and hands go to every peer each tick; outside ghost mode only "hidden". */
    public static void sendState(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (ALL.isEmpty() || player == null) return;
        boolean ghostMode = GhostMode.active();
        for (Session session : ALL) {
            ByteBuffer buffer = session.header(TYPE_STATE, STATE_BODY_SIZE).putInt(GhostLayer.keyHash())
                .putDouble(player.getX()).putDouble(player.getY()).putDouble(player.getZ())
                .putFloat(player.getYRot()).putFloat(player.getXRot()).putFloat(player.getYHeadRot())
                .put((byte) player.getPose().ordinal()).put((byte) ((ghostMode ? FLAG_GHOST_MODE : 0) | (player.isShiftKeyDown() ? FLAG_SHIFT_KEY : 0)))
                .putInt(BuiltInRegistries.ITEM.getId(player.getMainHandItem().getItem()))
                .putInt(BuiltInRegistries.ITEM.getId(player.getOffhandItem().getItem()));
            try {
                session.socket.send(new DatagramPacket(buffer.array(), buffer.capacity(), session.peer));
            } catch (IOException exception) {
                Ghostwright.LOG.debug("State send failed", exception); // the session thread notices a dead socket
            }
        }
    }

    static void closeAll() {
        for (Session session : ALL) session.open = false;
    }

    /**
     * Inviter wins: the inviter sends its whole layer, the invitee backs its own up and drops it first. A union can't
     * work: a broken ghost block leaves no record, so the other side's copy would always bring it back.
     */
    void snapshot() {
        GhostLayer.ensureLoaded(Minecraft.getInstance());
        for (var cells : GhostLayer.bySection.values())
            for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext();) {
                var entry = iterator.next();
                enqueue(entry.getLongKey(), Block.getId(entry.getValue()));
            }
    }

    private synchronized void enqueue(long packedPosition, int blockStateId) {
        queuedPositions.add(packedPosition);
        queuedIds.add(blockStateId);
        queuedWorldKeys.add(GhostLayer.keyHash());
    }

    // ---- session thread ----

    void run() {
        ALL.add(this);
        Minecraft.getInstance().execute(inviter ? this::snapshot : () -> GhostLayer.adoptPeer(Minecraft.getInstance(), name)); // queued before any peer edit
        long lastReceiveNanos = System.nanoTime(), lastPingNanos = 0;
        byte[] receiveBuffer = new byte[RECEIVE_BUFFER_SIZE];
        try (socket) {
            socket.setSoTimeout(SOCKET_POLL_MILLIS);
            while (open && System.nanoTime() - lastReceiveNanos < TIMEOUT_NANOS) {
                long now = System.nanoTime();
                if (now - lastPingNanos > PING_INTERVAL_NANOS) {
                    lastPingNanos = now;
                    sendPing(TYPE_PING, now);
                }
                pump(now);
                try {
                    DatagramPacket datagram = new DatagramPacket(receiveBuffer, receiveBuffer.length);
                    socket.receive(datagram);
                    if (!peer.equals(datagram.getSocketAddress())) continue;
                    ByteBuffer buffer = ByteBuffer.wrap(receiveBuffer, 0, datagram.getLength());
                    if (datagram.getLength() < HEADER_SIZE || buffer.getInt() != MAGIC || buffer.getInt() != token) continue;
                    lastReceiveNanos = now;
                    handle((char) buffer.get(), buffer);
                } catch (SocketTimeoutException ignored) {
                    // no packet this poll; loop to pump and ping
                } catch (RuntimeException bad) { // short/garbled packet
                    Ghostwright.LOG.debug("Bad session packet", bad);
                }
            }
        } catch (IOException exception) {
            Ghostwright.LOG.debug("Session error", exception);
        } finally {
            ALL.remove(this);
            Link.say(Component.literal("Ghost co-op link to " + name + " closed."));
            Minecraft.getInstance().execute(() -> ghost = PeerGhost.remove(ghost));
        }
    }

    private void handle(char type, ByteBuffer buffer) throws IOException {
        switch (type) {
            case TYPE_PING -> sendPing(TYPE_PONG, buffer.getLong());
            case TYPE_ACK -> {
                int nextExpectedByPeer = buffer.getInt();
                synchronized (this) { inflight.headMap(nextExpectedByPeer).clear(); }
            }
            case TYPE_EDITS -> {
                int sequence = buffer.getInt(), worldKey = buffer.getInt(), count = buffer.getShort();
                if (sequence == expectedSequence && count >= 0 && count <= MAX_EDITS_PER_PACKET) {
                    long[] packedPositions = new long[count];
                    int[] blockStateIds = new int[count];
                    for (int index = 0; index < count; index++) {
                        packedPositions[index] = buffer.getLong();
                        blockStateIds[index] = buffer.getInt();
                    }
                    expectedSequence++; // only once the whole packet decoded: a short one throws above and is re-sent
                    Minecraft.getInstance().execute(() -> apply(worldKey, packedPositions, blockStateIds));
                }
                ByteBuffer ack = header(TYPE_ACK, ACK_BODY_SIZE).putInt(expectedSequence);
                socket.send(new DatagramPacket(ack.array(), ack.capacity(), peer));
            }
            case TYPE_STATE -> state(buffer);
            default -> {}
        }
    }

    static boolean sane(double peerX, double peerY, double peerZ, float yRot, float xRot, float yHead, int pose,
                        int mainHandItemId, int offHandItemId, int itemRegistrySize) {
        return Math.abs(peerX) < MAX_HORIZONTAL_COORDINATE && Math.abs(peerZ) < MAX_HORIZONTAL_COORDINATE
            && Math.abs(peerY) < MAX_VERTICAL_COORDINATE // false for NaN
            && Float.isFinite(yRot) && Float.isFinite(xRot) && Float.isFinite(yHead)
            && pose >= 0 && pose < Pose.values().length
            && mainHandItemId >= 0 && mainHandItemId < itemRegistrySize && offHandItemId >= 0 && offHandItemId < itemRegistrySize;
    }

    /** Peer input: anything non-finite, off-world or out of registry range drops the packet. */
    // ponytail: no sequence number, a reordered packet is one stale frame that the next tick overwrites
    private void state(ByteBuffer buffer) {
        int worldKey = buffer.getInt();
        double peerX = buffer.getDouble(), peerY = buffer.getDouble(), peerZ = buffer.getDouble();
        float yRot = buffer.getFloat(), xRot = buffer.getFloat(), yHead = buffer.getFloat();
        int pose = buffer.get(), flags = buffer.get(), mainHandItemId = buffer.getInt(), offHandItemId = buffer.getInt();
        Pose[] poses = Pose.values();
        if (!sane(peerX, peerY, peerZ, yRot, xRot, yHead, pose, mainHandItemId, offHandItemId, BuiltInRegistries.ITEM.size())) return;
        Vec3 peerPosition = new Vec3(peerX, peerY, peerZ);
        Minecraft.getInstance().execute(() -> ghost = (flags & FLAG_GHOST_MODE) != 0 && worldKey == GhostLayer.keyHash()
            ? PeerGhost.update(ghost, name, peerPosition, yRot, Math.clamp(xRot, -90f, 90f), yHead, poses[pose], (flags & FLAG_SHIFT_KEY) != 0,
                new ItemStack(BuiltInRegistries.ITEM.byId(mainHandItemId)), new ItemStack(BuiltInRegistries.ITEM.byId(offHandItemId)))
            : PeerGhost.remove(ghost));
    }

    private static void apply(int worldKey, long[] packedPositions, int[] blockStateIds) {
        // ponytail: edits for another dimension are dropped (and acked); re-link to resync
        if (worldKey != GhostLayer.keyHash()) return;
        BlockState[] states = new BlockState[packedPositions.length];
        for (int index = 0; index < packedPositions.length; index++)
            states[index] = blockStateIds[index] < 0 ? null : Block.BLOCK_STATE_REGISTRY.byId(blockStateIds[index]);
        GhostLayer.remote(packedPositions, states);
    }

    /** Fill the send window from the queue and resend anything unacked for too long. */
    private synchronized void pump(long now) throws IOException {
        while (inflight.size() < SEND_WINDOW_PACKETS && queueHead < queuedPositions.size()) {
            int worldKey = queuedWorldKeys.getInt(queueHead);
            int count = 1;
            while (count < MAX_EDITS_PER_PACKET && queueHead + count < queuedPositions.size()
                && queuedWorldKeys.getInt(queueHead + count) == worldKey) count++;
            ByteBuffer buffer = header(TYPE_EDITS, EDITS_BODY_FIXED_SIZE + count * EDIT_SIZE)
                .putInt(nextSequence).putInt(worldKey).putShort((short) count);
            for (int index = 0; index < count; index++) {
                buffer.putLong(queuedPositions.getLong(queueHead + index));
                buffer.putInt(queuedIds.getInt(queueHead + index));
            }
            queueHead += count;
            inflight.put(nextSequence++, new InflightPacket(buffer.array(), System.nanoTime() - DUE_IMMEDIATELY_OFFSET_NANOS));
        }
        if (queueHead == queuedPositions.size()) {
            queuedPositions.clear();
            queuedIds.clear();
            queuedWorldKeys.clear();
            queueHead = 0;
        }
        for (InflightPacket packet : inflight.values())
            if (now - packet.sentAtNanos > RESEND_AFTER_NANOS) {
                packet.sentAtNanos = now;
                socket.send(new DatagramPacket(packet.data, packet.data.length, peer));
            }
    }

    private ByteBuffer header(char type, int body) {
        return ByteBuffer.allocate(HEADER_SIZE + body).putInt(MAGIC).putInt(token).put((byte) type);
    }

    private void sendPing(char type, long timeNanos) throws IOException {
        ByteBuffer buffer = header(type, Long.BYTES).putLong(timeNanos);
        socket.send(new DatagramPacket(buffer.array(), buffer.capacity(), peer));
    }
}
