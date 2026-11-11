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
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * One live link to a peer, born from a successful hole-punch. Ghost-layer edits go out over a tiny reliable,
 * in-order stream (go-back-N with cumulative acks) on top of UDP. Mesh topology: every pair links separately.
 * Packets: magic, token, type, then P/R: long time | D: int seq, int worldKey, short n, n*(long pos, int blockId; -1 = clear) | K: int next-expected seq.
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
    private volatile boolean open = true;
    private volatile int key; // world key hash of the latest local edit (main thread writes)

    private final LongArrayList qPos = new LongArrayList();
    private final IntArrayList qId = new IntArrayList();
    private int qHead, nextSeq, expect;
    private final TreeMap<Integer, Msg> inflight = new TreeMap<>();

    Session(DatagramSocket sock, InetSocketAddress peer, int token, String name) {
        this.sock = sock; this.peer = peer; this.token = token; this.name = name;
    }

    // ---- main thread ----

    /** A local ghost edit (null = back to the real block) goes to every peer. */
    static void broadcast(long pos, BlockState state) {
        if (ALL.isEmpty()) return;
        int id = state == null ? -1 : Block.getId(state);
        for (Session s : ALL) s.enqueue(pos, id);
    }

    String name() { return name; }

    static void closeAll() { for (Session s : ALL) s.open = false; }

    /** Send our whole layer so both sides start from the union of their edits. */
    void snapshot() {
        GhostLayer.ensureLoaded(Minecraft.getInstance());
        for (var cells : GhostLayer.bySection.values())
            for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
                var e = it.next();
                enqueue(e.getLongKey(), Block.getId(e.getValue()));
            }
    }

    private synchronized void enqueue(long pos, int id) {
        key = GhostLayer.keyHash();
        qPos.add(pos); qId.add(id);
    }

    // ---- session thread ----

    void run() {
        ALL.add(this);
        Minecraft.getInstance().execute(this::snapshot);
        long lastRx = System.nanoTime(), lastPing = 0;
        byte[] buf = new byte[1500];
        try (sock) {
            sock.setSoTimeout(50);
            while (open && System.nanoTime() - lastRx < TIMEOUT_MS * 1_000_000L) {
                long now = System.nanoTime();
                if (now - lastPing > 1_000_000_000L) { lastPing = now; sendPing('P', now); }
                pump(now);
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    sock.receive(p);
                    if (!peer.equals(p.getSocketAddress())) continue;
                    ByteBuffer b = ByteBuffer.wrap(buf, 0, p.getLength());
                    if (p.getLength() < 9 || b.getInt() != MAGIC || b.getInt() != token) continue;
                    lastRx = now;
                    handle((char) b.get(), b);
                } catch (SocketTimeoutException ignored) {
                } catch (RuntimeException bad) { // short/garbled packet
                    Ghostwright.LOG.debug("Bad session packet", bad);
                }
            }
        } catch (IOException e) {
            Ghostwright.LOG.debug("Session error", e);
        } finally {
            ALL.remove(this);
            Link.say(Component.literal("Ghost co-op link to " + name + " closed."));
        }
    }

    private void handle(char type, ByteBuffer b) throws IOException {
        switch (type) {
            case 'P' -> sendPing('R', b.getLong());
            case 'K' -> {
                int next = b.getInt();
                synchronized (this) { inflight.headMap(next).clear(); }
            }
            case 'D' -> {
                int seq = b.getInt(), worldKey = b.getInt(), n = b.getShort();
                if (seq == expect && n >= 0 && n <= PER_MSG) {
                    expect++;
                    long[] pos = new long[n]; int[] id = new int[n];
                    for (int i = 0; i < n; i++) { pos[i] = b.getLong(); id[i] = b.getInt(); }
                    Minecraft.getInstance().execute(() -> apply(worldKey, pos, id));
                }
                ByteBuffer ack = header('K', 4).putInt(expect);
                sock.send(new DatagramPacket(ack.array(), ack.capacity(), peer));
            }
            default -> {}
        }
    }

    private static void apply(int worldKey, long[] pos, int[] id) {
        // ponytail: edits for another dimension are dropped (and acked); re-link to resync
        if (worldKey != GhostLayer.keyHash()) return;
        BlockState[] states = new BlockState[pos.length];
        for (int i = 0; i < pos.length; i++) states[i] = id[i] < 0 ? null : Block.BLOCK_STATE_REGISTRY.byId(id[i]);
        GhostLayer.remote(pos, states);
    }

    /** Fill the send window from the queue and resend anything unacked for too long. */
    private synchronized void pump(long now) throws IOException {
        while (inflight.size() < WINDOW && qHead < qPos.size()) {
            int n = Math.min(PER_MSG, qPos.size() - qHead);
            ByteBuffer b = header('D', 10 + n * 12).putInt(nextSeq).putInt(key).putShort((short) n);
            for (int i = 0; i < n; i++) { b.putLong(qPos.getLong(qHead + i)); b.putInt(qId.getInt(qHead + i)); }
            qHead += n;
            Msg m = new Msg();
            m.data = b.array();
            m.sentAt = System.nanoTime() - 1_000_000_000L; // due now
            inflight.put(nextSeq++, m);
        }
        if (qHead == qPos.size()) { qPos.clear(); qId.clear(); qHead = 0; }
        for (Msg m : inflight.values())
            if (now - m.sentAt > RESEND_MS * 1_000_000L) {
                m.sentAt = now;
                sock.send(new DatagramPacket(m.data, m.data.length, peer));
            }
    }

    private ByteBuffer header(char type, int body) {
        return ByteBuffer.allocate(9 + body).putInt(MAGIC).putInt(token).put((byte) type);
    }

    private void sendPing(char type, long time) throws IOException {
        ByteBuffer b = header(type, 8).putLong(time);
        sock.send(new DatagramPacket(b.array(), b.capacity(), peer));
    }
}
