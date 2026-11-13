package dev.ghostwright;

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
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * One live link to a peer, born from a successful hole-punch. Ghost-layer edits go out over a tiny reliable,
 * in-order stream (go-back-N with cumulative acks) on top of UDP. Mesh topology: every pair links separately.
 * Packets: magic, token, type, then P/R: long time | D: int seq, int worldKey, short count, count*(long pos, int blockId; -1 = clear) | K: int next-expected seq
 * | S (every tick, unreliable): int worldKey, 3 double pos, 3 float yRot/xRot/yHead, byte pose, byte flags (1 ghost, 2 shift), 2 int item id main/off.
 */
final class Session {
    static final List<Session> ALL = new CopyOnWriteArrayList<>();
    static final int MAGIC = 0x47575031; // "GWP1"
    private static final int PER_MSG = 90, WINDOW = 32, RESEND_MS = 300, TIMEOUT_MS = 10_000;

    private static final class Msg { byte[] data; long sentAt; }

    private final DatagramSocket sock;
    private final InetSocketAddress peer;
    private final int token;
    private final String name;
    private final boolean inviter;
    private volatile boolean open = true;

    private final LongArrayList queuedPositions = new LongArrayList();
    private final IntArrayList queuedIds = new IntArrayList();
    private final IntArrayList queuedWorldKeys = new IntArrayList(); // per edit, so a dimension change can't relabel queued edits
    private int qHead, nextSeq, expect;
    private PeerGhost ghost; // main thread only
    private final TreeMap<Integer, Msg> inflight = new TreeMap<>();

    Session(DatagramSocket sock, InetSocketAddress peer, int token, String name, boolean inviter) {
        this.sock = sock; this.peer = peer; this.token = token; this.name = name; this.inviter = inviter;
    }

    // ---- main thread ----

    /** A local ghost edit (null = back to the real block) goes to every peer. */
    static void broadcast(long pos, BlockState state) {
        if (ALL.isEmpty()) return;
        int id = state == null ? -1 : Block.getId(state);
        for (Session session : ALL) session.enqueue(pos, id);
    }

    String name() { return name; }

    /** Our ghost's position, facing, pose and hands go to every peer each tick; outside ghost mode only "hidden". */
    static void sendState(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (ALL.isEmpty() || player == null) return;
        boolean ghostMode = GhostMode.active();
        for (Session session : ALL) {
            ByteBuffer buffer = session.header('S', 50).putInt(GhostLayer.keyHash())
                .putDouble(player.getX()).putDouble(player.getY()).putDouble(player.getZ())
                .putFloat(player.getYRot()).putFloat(player.getXRot()).putFloat(player.getYHeadRot())
                .put((byte) player.getPose().ordinal()).put((byte) ((ghostMode ? 1 : 0) | (player.isShiftKeyDown() ? 2 : 0)))
                .putInt(BuiltInRegistries.ITEM.getId(player.getMainHandItem().getItem()))
                .putInt(BuiltInRegistries.ITEM.getId(player.getOffhandItem().getItem()));
            try {
                session.sock.send(new DatagramPacket(buffer.array(), buffer.capacity(), session.peer));
            } catch (IOException exception) {
                Ghostwright.LOG.debug("State send failed", exception); // the session thread notices a dead socket
            }
        }
    }

    static void closeAll() { for (Session session : ALL) session.open = false; }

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

    private synchronized void enqueue(long pos, int id) {
        queuedPositions.add(pos); queuedIds.add(id); queuedWorldKeys.add(GhostLayer.keyHash());
    }

    // ---- session thread ----

    void run() {
        ALL.add(this);
        Minecraft.getInstance().execute(inviter ? this::snapshot : () -> GhostLayer.adoptPeer(Minecraft.getInstance(), name)); // queued before any peer edit
        long lastRx = System.nanoTime(), lastPing = 0;
        byte[] receiveBuffer = new byte[1500];
        try (sock) {
            sock.setSoTimeout(50);
            while (open && System.nanoTime() - lastRx < TIMEOUT_MS * 1_000_000L) {
                long now = System.nanoTime();
                if (now - lastPing > 1_000_000_000L) { lastPing = now; sendPing('P', now); }
                pump(now);
                try {
                    DatagramPacket datagram = new DatagramPacket(receiveBuffer, receiveBuffer.length);
                    sock.receive(datagram);
                    if (!peer.equals(datagram.getSocketAddress())) continue;
                    ByteBuffer buffer = ByteBuffer.wrap(receiveBuffer, 0, datagram.getLength());
                    if (datagram.getLength() < 9 || buffer.getInt() != MAGIC || buffer.getInt() != token) continue;
                    lastRx = now;
                    handle((char) buffer.get(), buffer);
                } catch (SocketTimeoutException ignored) {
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
            case 'P' -> sendPing('R', buffer.getLong());
            case 'K' -> {
                int next = buffer.getInt();
                synchronized (this) { inflight.headMap(next).clear(); }
            }
            case 'D' -> {
                int seq = buffer.getInt(), worldKey = buffer.getInt(), count = buffer.getShort();
                if (seq == expect && count >= 0 && count <= PER_MSG) {
                    expect++;
                    long[] pos = new long[count]; int[] id = new int[count];
                    for (int index = 0; index < count; index++) { pos[index] = buffer.getLong(); id[index] = buffer.getInt(); }
                    Minecraft.getInstance().execute(() -> apply(worldKey, pos, id));
                }
                ByteBuffer ack = header('K', 4).putInt(expect);
                sock.send(new DatagramPacket(ack.array(), ack.capacity(), peer));
            }
            case 'S' -> state(buffer);
            default -> {}
        }
    }

    static boolean sane(double peerX, double peerY, double peerZ, float yRot, float xRot, float yHead, int pose, int main, int off, int items) {
        return Math.abs(peerX) < 3e7 && Math.abs(peerZ) < 3e7 && Math.abs(peerY) < 1e5 // false for NaN
            && Float.isFinite(yRot) && Float.isFinite(xRot) && Float.isFinite(yHead)
            && pose >= 0 && pose < Pose.values().length && main >= 0 && main < items && off >= 0 && off < items;
    }

    /** Peer input: anything non-finite, off-world or out of registry range drops the packet. */
    // ponytail: no sequence number, a reordered packet is one stale frame that the next tick overwrites
    private void state(ByteBuffer buffer) {
        int worldKey = buffer.getInt();
        double peerX = buffer.getDouble(), peerY = buffer.getDouble(), peerZ = buffer.getDouble();
        float yRot = buffer.getFloat(), xRot = buffer.getFloat(), yHead = buffer.getFloat();
        int pose = buffer.get(), flags = buffer.get(), main = buffer.getInt(), off = buffer.getInt();
        Pose[] poses = Pose.values();
        if (!sane(peerX, peerY, peerZ, yRot, xRot, yHead, pose, main, off, BuiltInRegistries.ITEM.size())) return;
        Vec3 at = new Vec3(peerX, peerY, peerZ);
        Minecraft.getInstance().execute(() -> ghost = (flags & 1) != 0 && worldKey == GhostLayer.keyHash()
            ? PeerGhost.update(ghost, name, at, yRot, Math.clamp(xRot, -90f, 90f), yHead, poses[pose], (flags & 2) != 0,
                new ItemStack(BuiltInRegistries.ITEM.byId(main)), new ItemStack(BuiltInRegistries.ITEM.byId(off)))
            : PeerGhost.remove(ghost));
    }

    private static void apply(int worldKey, long[] pos, int[] id) {
        // ponytail: edits for another dimension are dropped (and acked); re-link to resync
        if (worldKey != GhostLayer.keyHash()) return;
        BlockState[] states = new BlockState[pos.length];
        for (int index = 0; index < pos.length; index++) states[index] = id[index] < 0 ? null : Block.BLOCK_STATE_REGISTRY.byId(id[index]);
        GhostLayer.remote(pos, states);
    }

    /** Fill the send window from the queue and resend anything unacked for too long. */
    private synchronized void pump(long now) throws IOException {
        while (inflight.size() < WINDOW && qHead < queuedPositions.size()) {
            int worldKey = queuedWorldKeys.getInt(qHead);
            int count = 1;
            while (count < PER_MSG && qHead + count < queuedPositions.size() && queuedWorldKeys.getInt(qHead + count) == worldKey) count++;
            ByteBuffer buffer = header('D', 10 + count * 12).putInt(nextSeq).putInt(worldKey).putShort((short) count);
            for (int index = 0; index < count; index++) { buffer.putLong(queuedPositions.getLong(qHead + index)); buffer.putInt(queuedIds.getInt(qHead + index)); }
            qHead += count;
            Msg message = new Msg();
            message.data = buffer.array();
            message.sentAt = System.nanoTime() - 1_000_000_000L; // due now
            inflight.put(nextSeq++, message);
        }
        if (qHead == queuedPositions.size()) { queuedPositions.clear(); queuedIds.clear(); queuedWorldKeys.clear(); qHead = 0; }
        for (Msg message : inflight.values())
            if (now - message.sentAt > RESEND_MS * 1_000_000L) {
                message.sentAt = now;
                sock.send(new DatagramPacket(message.data, message.data.length, peer));
            }
    }

    private ByteBuffer header(char type, int body) {
        return ByteBuffer.allocate(9 + body).putInt(MAGIC).putInt(token).put((byte) type);
    }

    private void sendPing(char type, long time) throws IOException {
        ByteBuffer buffer = header(type, 8).putLong(time);
        sock.send(new DatagramPacket(buffer.array(), buffer.capacity(), peer));
    }
}
