package dev.ghostwright;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.client.multiplayer.PlayerInfo;

/**
 * Co-op link setup: rendezvous over a private chat message, STUN for our public UDP address, then a
 * hole-punched ping/pong that hands the socket to a {@link Session}. Chat payload: "gw1." + base64url(type, token, ip, port).
 */
final class Link {
    private static final Pattern MSG = Pattern.compile("gw1\\.([A-Za-z0-9_-]{12,})");
    // ponytail: hardcoded public STUN; make it config if Google ever drops it
    private static final InetSocketAddress STUN = new InetSocketAddress("stun.l.google.com", 19302);
    private static final SecureRandom RNG = new SecureRandom();

    private record Out(String peer, DatagramSocket sock) {}
    private record Offer(String peer, int token, InetSocketAddress addr) {}

    private static final Map<Integer, Out> outgoing = new HashMap<>(); // token -> our open socket
    private static volatile Offer offer;                               // latest invite we could accept

    static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(ClientCommands.literal("ghostwright")
            .then(ClientCommands.literal("invite").then(ClientCommands.argument("player", StringArgumentType.word())
                .executes(c -> { invite(StringArgumentType.getString(c, "player")); return 1; })))
            .then(ClientCommands.literal("accept").executes(c -> { accept(); return 1; }))
            .then(ClientCommands.literal("leave").executes(c -> { Session.closeAll(); return 1; })));
    }

    // ---- chat rendezvous ----

    /** Returns true to hide the message (it was one of ours). */
    static boolean onChat(Component text) {
        Matcher m = MSG.matcher(text.getString());
        if (!m.find()) return false;
        Minecraft mc = Minecraft.getInstance();
        try {
            ByteBuffer b = ByteBuffer.wrap(Base64.getUrlDecoder().decode(m.group(1)));
            char type = (char) b.get();
            int token = b.getInt();
            byte[] ip = new byte[4];
            b.get(ip);
            InetSocketAddress addr = new InetSocketAddress(InetAddress.getByAddress(ip), b.getShort() & 0xFFFF);
            String from = sender(mc, text.getString());
            if (type == 'I') {
                offer = new Offer(from, token, addr);
                say(Component.literal("Ghost co-op invite from " + from + " ")
                    .append(Component.literal("[Accept]").withStyle(s -> s.withColor(ChatFormatting.GREEN).withBold(true)
                        .withClickEvent(new ClickEvent.RunCommand("/ghostwright accept")))));
            } else if (type == 'A') {
                Out o;
                synchronized (outgoing) { o = outgoing.remove(token); }
                if (o != null) punch(o.sock, token, addr, o.peer);
            }
        } catch (RuntimeException | IOException e) {
            Ghostwright.LOG.debug("Bad link message", e);
        }
        return true;
    }

    /** Whoever online is named in the message (not us). Works for vanilla whispers and plugin-formatted ones. */
    private static String sender(Minecraft mc, String text) {
        if (mc.getConnection() == null) return "?";
        for (PlayerInfo p : mc.getConnection().getOnlinePlayers()) {
            String n = p.getProfile().name();
            if (!n.equals(mc.getUser().getName()) && text.contains(n)) return n;
        }
        return "?";
    }

    private static void invite(String peer) {
        int token = RNG.nextInt();
        DatagramSocket s = open();
        InetSocketAddress mine = s == null ? null : stun(s);
        if (mine == null) { if (s != null) s.close(); return; }
        synchronized (outgoing) { outgoing.put(token, new Out(peer, s)); }
        whisper(peer, 'I', token, mine);
        say(Component.literal("Invite sent to " + peer + " (" + mine + "). Waiting for them to accept..."));
        // ponytail: sockets of unanswered invites leak until exit; add expiry with the real session
    }

    private static void accept() {
        Offer o = offer;
        if (o == null) { say(Component.literal("No pending invite.")); return; }
        offer = null;
        DatagramSocket s = open();
        InetSocketAddress mine = s == null ? null : stun(s);
        if (mine == null) { if (s != null) s.close(); return; }
        whisper(o.peer, 'A', o.token, mine);
        punch(s, o.token, o.addr, o.peer);
    }

    private static void whisper(String peer, char type, int token, InetSocketAddress a) {
        ByteBuffer b = ByteBuffer.allocate(11).put((byte) type).putInt(token).put(a.getAddress().getAddress()).putShort((short) a.getPort());
        String payload = "gw1." + Base64.getUrlEncoder().withoutPadding().encodeToString(b.array());
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) mc.player.connection.sendCommand(Config.INSTANCE.whisperCommand.formatted(peer, payload));
    }

    // ---- UDP: STUN + punch ----

    private static DatagramSocket open() {
        try { return new DatagramSocket(); } catch (IOException e) { say(Component.literal("Can't open UDP socket: " + e.getMessage())); return null; }
    }

    /** One STUN binding request on this socket; the reply is our public ip:port as the NAT maps this socket. */
    private static InetSocketAddress stun(DatagramSocket s) {
        try {
            ByteBuffer req = ByteBuffer.allocate(20).putShort((short) 1).putShort((short) 0).putInt(0x2112A442);
            byte[] tx = new byte[12];
            RNG.nextBytes(tx);
            req.put(tx);
            s.setSoTimeout(2000);
            s.send(new DatagramPacket(req.array(), 20, STUN));
            byte[] buf = new byte[256];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            s.receive(p);
            ByteBuffer r = ByteBuffer.wrap(buf, 20, p.getLength() - 20);
            while (r.remaining() >= 4) {
                int t = r.getShort() & 0xFFFF, len = r.getShort() & 0xFFFF, at = r.position();
                if ((t == 0x0020 || t == 0x0001) && len >= 8 && r.get(at + 1) == 1) {
                    int port = r.getShort(at + 2) & 0xFFFF;
                    byte[] ip = new byte[4];
                    for (int i = 0; i < 4; i++) ip[i] = r.get(at + 4 + i);
                    if (t == 0x0020) {
                        port ^= 0x2112;
                        ip[0] ^= 0x21; ip[1] ^= 0x12; ip[2] ^= (byte) 0xA4; ip[3] ^= 0x42;
                    }
                    return new InetSocketAddress(InetAddress.getByAddress(ip), port);
                }
                r.position(at + ((len + 3) & ~3));
            }
        } catch (IOException e) {
            say(Component.literal("STUN failed: " + e.getMessage()));
        }
        say(Component.literal("STUN gave no IPv4 address."));
        return null;
    }

    /** Both sides call this at about the same time: ping the peer, answer theirs; the first pong becomes a Session. */
    private static void punch(DatagramSocket s, int token, InetSocketAddress peer, String name) {
        Thread t = new Thread(() -> {
            try {
                long end = System.nanoTime() + 15_000_000_000L;
                s.setSoTimeout(250);
                byte[] buf = new byte[32];
                while (System.nanoTime() < end) {
                    send(s, peer, 'P', token, System.nanoTime());
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        ByteBuffer b = ByteBuffer.wrap(buf, 0, p.getLength());
                        if (p.getLength() < 17 || b.getInt() != Session.MAGIC || b.getInt() != token) continue;
                        char type = (char) b.get();
                        long sent = b.getLong();
                        if (type == 'P') send(s, (InetSocketAddress) p.getSocketAddress(), 'R', token, sent);
                        else {
                            say(Component.literal("Direct link to " + name + " is up (" + (System.nanoTime() - sent) / 1_000_000 + " ms). Syncing ghost blocks."));
                            new Session(s, peer, token, name).run(); // keeps the socket until the link closes
                            return;
                        }
                    } catch (SocketTimeoutException ignored) {}
                }
                s.close();
                say(Component.literal("No direct link to " + name + " (NAT blocked it, or they didn't accept)."));
            } catch (IOException e) {
                s.close();
                say(Component.literal("Link error: " + e.getMessage()));
            }
        }, "ghostwright-link");
        t.setDaemon(true);
        t.start();
    }

    private static void send(DatagramSocket s, InetSocketAddress to, char type, int token, long time) throws IOException {
        byte[] d = ByteBuffer.allocate(17).putInt(Session.MAGIC).putInt(token).put((byte) type).putLong(time).array();
        s.send(new DatagramPacket(d, d.length, to));
    }

    static void say(Component c) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> { if (mc.player != null) mc.player.sendSystemMessage(c); });
    }
}
