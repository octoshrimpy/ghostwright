package dev.ghostwright;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Collections;
import java.net.NetworkInterface;
import java.net.Inet6Address;
import java.net.Inet4Address;
import java.nio.charset.StandardCharsets;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;

/**
 * Co-op link setup: an X25519 exchange over private chat messages, STUN for our public UDP address, then a
 * hole-punched ping/pong that hands the socket to a {@link Session}. Chat only ever carries public keys and ciphertext:
 * <pre>
 * inviter -> invitee  I, pubA                   no address; invitee does nothing until they click [Accept]
 * invitee -> inviter  A, pubB, seal(token, addrB)
 * inviter -> invitee  C, seal(token, addrA)     only after A decrypted and came from the invited player
 * </pre>
 * An address is only ever whispered to the player named on the [Accept] line, sealed to the key from that invite.
 * All maps are main-thread only.
 */
final class Link {
    private static final Pattern MSG = Pattern.compile("gw2[.-]([A-Za-z0-9_-]{40,})"); // "." from <= 0.5.1
    private static final SecureRandom RNG = new SecureRandom();
    private static final java.util.LinkedHashSet<String> recent = new java.util.LinkedHashSet<>(); // payloads already handled
    private static final long INVITE_MS = 60_000;
    private static final int KEY = 32, SEALED = 12 + 28 + 16; // iv + (token, ip4, port, ip6, port) + GCM tag
    private static final byte[] X25519_X509 = HexFormat.of().parseHex("302a300506032b656e032100");

    private record Out(KeyPair keys, long expires) {}
    private record Offer(String peer, byte[] pub, long expires) {}
    private record Waiting(DatagramSocket sock, SecretKey key, int token, String peer) {}
    /** addr6: null when that side has no global IPv6 address. */
    record Sealed(int token, InetSocketAddress addr, InetSocketAddress addr6) {
        List<InetSocketAddress> candidates() { return addr6 == null ? List.of(addr) : List.of(addr6, addr); }
    }

    private static final Map<String, Out> outgoing = new HashMap<>();    // lowercase invitee -> our invite
    private static final Map<String, Offer> offers = new HashMap<>();    // random local id -> invite we could accept
    private static final Map<String, Waiting> waiting = new HashMap<>(); // lowercase inviter -> accepted, awaiting C
    private static final Set<DatagramSocket> links = ConcurrentHashMap.newKeySet(); // punching or live; any thread

    static void register(CommandDispatcher<FabricClientCommandSource> d) {
        d.register(ClientCommands.literal("ghostwright")
            .then(ClientCommands.literal("invite").then(ClientCommands.argument("player", StringArgumentType.word())
                .executes(c -> { invite(StringArgumentType.getString(c, "player")); return 1; })))
            .then(ClientCommands.literal("accept").then(ClientCommands.argument("id", StringArgumentType.word())
                .executes(c -> { accept(StringArgumentType.getString(c, "id")); return 1; })))
            .then(ClientCommands.literal("leave").executes(c -> { Session.closeAll(); return 1; }))
            .then(ClientCommands.literal("nat").executes(c -> { nat(); return 1; }))
            .then(book("export", GhostBook::export))
            .then(book("import", GhostBook::importBook)));

    }

    /** {@code /ghostwright <name> [slot]} for the book commands; the slot defaults to the active one. */
    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<FabricClientCommandSource> book(String name, java.util.function.BiFunction<Minecraft, Integer, Component> run) {
        return ClientCommands.literal(name)
            .executes(c -> { say(run.apply(Minecraft.getInstance(), GhostLayer.slot())); return 1; })
            .then(ClientCommands.argument("slot", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, GhostLayer.MAX_SLOT))
                .executes(c -> { say(run.apply(Minecraft.getInstance(), com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(c, "slot"))); return 1; }));
    }

    /** Disconnect: invites name players on the server we just left. */
    static void reset() {
        outgoing.clear();
        offers.clear();
        waiting.values().forEach(w -> w.sock.close());
        waiting.clear();
        links.forEach(DatagramSocket::close); // the world key doesn't name the server, so no link may outlive it
    }

    // ---- chat rendezvous ----

    /** Returns true to hide the message (it was one of ours). {@code verified}: the sender the server attested, if any. */
    static boolean onChat(Component text, String verified) {
        String s = text.getString();
        Matcher m = MSG.matcher(s);
        if (!m.find()) return false;
        // Social spy and similar plugins deliver a second copy; a repeated invite would void the first [Accept].
        if (!recent.add(m.group(1))) return true;
        if (recent.size() > 64) recent.removeFirst();
        byte[] msg;
        try {
            msg = Base64.getUrlDecoder().decode(m.group(1));
        } catch (IllegalArgumentException e) {
            return false;
        }
        int want = msg[0] == 'I' ? 1 + KEY : msg[0] == 'A' ? 1 + KEY + SEALED : msg[0] == 'C' ? 1 + SEALED : -1;
        if (want < 0 || msg.length < want || msg.length > want + 16) return false;

        Minecraft mc = Minecraft.getInstance();
        List<String> online = others(mc);
        String claim = new String(msg, want, msg.length - want, StandardCharsets.US_ASCII);
        if (claim.equalsIgnoreCase(mc.getUser().getName())) return true; // the server echoing our own whisper
        String from = resolve(verified != null ? verified : sender(s.substring(0, m.start()), online), claim, online);
        msg = Arrays.copyOf(msg, want);
        if (from == null) {
            say(Component.literal("Got a co-op message but couldn't tell who sent it."));
            return true;
        }
        if (from.equals(mc.getUser().getName())) return true;
        long now = System.currentTimeMillis();
        outgoing.values().removeIf(o -> o.expires < now);
        offers.values().removeIf(o -> o.expires < now);
        try {
            switch (msg[0]) {
                case 'I' -> onInvite(from, Arrays.copyOfRange(msg, 1, msg.length), now);
                case 'A' -> onAccepted(from, msg);
                default -> onConfirmed(from, msg);
            }
        } catch (GeneralSecurityException | RuntimeException e) {
            Ghostwright.LOG.debug("Bad link message", e);
        }
        return true;
    }

    private static List<String> others(Minecraft mc) {
        List<String> names = new ArrayList<>();
        if (mc.getConnection() == null) return names;
        for (PlayerInfo p : mc.getConnection().getOnlinePlayers()) {
            String n = p.getProfile().name();
            if (!n.equals(mc.getUser().getName())) names.add(n);
        }
        return names;
    }

    /**
     * The sender: the name the server shows, else the account name the message carries (nicknames hide the real name
     * from chat). A carried name that differs from a shown account is dropped. Only invites can be spoofed this way,
     * and the reply to a spoofed invite goes to the named player, sealed to a key they don't hold.
     */
    static String resolve(String seen, String claim, List<String> online) {
        if (seen != null) return claim.isEmpty() || seen.equalsIgnoreCase(claim) ? seen : null;
        for (String n : online) if (n.equalsIgnoreCase(claim)) return n;
        return null;
    }

    /**
     * Sender of a plugin-formatted whisper: the first online name before the payload. The server's prefix comes before
     * anything a player can type. A wrong guess can't leak: replies go only to this name, sealed to the invite's key.
     */
    static String sender(String before, Iterable<String> names) {
        String best = null;
        int at = Integer.MAX_VALUE;
        for (String n : names) {
            Matcher m = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(n) + "(?![A-Za-z0-9_])").matcher(before);
            if (m.find() && m.start() < at) { at = m.start(); best = n; }
        }
        return best;
    }

    /** Records the invite and shows it. No reply, socket or STUN: nothing leaves this client until [Accept] is clicked. */
    private static void onInvite(String from, byte[] pub, long now) {
        Out mine = outgoing.get(lower(from));
        if (mine != null && Arrays.equals(raw(mine.keys), pub)) return; // server echoing our own whisper back
        offers.values().removeIf(o -> o.peer.equals(from)); // newest invite per sender wins
        // Random per invite, so [Accept] can't be retargeted by a newer invite or a crafted click event.
        String id = HexFormat.of().toHexDigits(RNG.nextLong());
        offers.put(id, new Offer(from, pub, now + INVITE_MS));
        say(Component.literal("Ghost co-op invite from " + from + ". Accepting shares your IP address with them. ")
            .append(Component.literal("[Accept]").withStyle(s -> s.withColor(ChatFormatting.GREEN).withBold(true)
                .withClickEvent(new ClickEvent.RunCommand("/ghostwright accept " + id)))));
    }

    /** Inviter: the invited player accepted, so now send them our address and start punching. */
    private static void onAccepted(String from, byte[] msg) throws GeneralSecurityException {
        Out o = outgoing.get(lower(from));
        if (o == null) return;
        byte[] pub = Arrays.copyOfRange(msg, 1, 1 + KEY);
        SecretKey key = agree(o.keys, pub, raw(o.keys), pub);
        Sealed in = unseal(key, 'A', msg, 1 + KEY); // throws before anything is consumed if forged
        outgoing.remove(lower(from));
        withAddress((s, mine) -> {
            try {
                whisper(from, concat(new byte[] {'C'}, seal(key, 'C', in.token, mine, ipv6(s))));
                punch(s, in.token, in.candidates(), from, true);
            } catch (GeneralSecurityException e) {
                s.close();
                say(Component.literal("Link error: " + e.getMessage()));
            }
        });
    }

    /** Invitee: the inviter's address arrived. */
    private static void onConfirmed(String from, byte[] msg) throws GeneralSecurityException {
        Waiting w = waiting.get(lower(from));
        if (w == null) return;
        Sealed in = unseal(w.key, 'C', msg, 1);
        if (in.token != w.token) return;
        waiting.remove(lower(from));
        punch(w.sock, w.token, in.candidates(), w.peer, false);
    }

    static void invite(String peer) {
        long now = System.currentTimeMillis();
        outgoing.values().removeIf(o -> o.expires < now);
        if (outgoing.containsKey(lower(peer))) { say(Component.literal("Invite to " + peer + " is still pending.")); return; }
        try {
            KeyPair keys = keys();
            outgoing.put(lower(peer), new Out(keys, now + INVITE_MS));
            whisper(peer, concat(new byte[] {'I'}, raw(keys)));
            say(Component.literal("Invite sent to " + peer + ". Waiting for them to accept..."));
        } catch (GeneralSecurityException e) {
            say(Component.literal("Link error: " + e.getMessage()));
        }
    }

    private static void accept(String id) {
        Offer o = offers.remove(id);
        if (o == null || o.expires < System.currentTimeMillis()) { say(Component.literal("That invite has expired.")); return; }
        withAddress((s, mine) -> {
            try {
                KeyPair keys = keys();
                byte[] pub = raw(keys);
                SecretKey key = agree(keys, o.pub, o.pub, pub);
                Waiting w = new Waiting(s, key, RNG.nextInt(), o.peer);
                Waiting old = waiting.put(lower(o.peer), w);
                if (old != null) old.sock.close();
                whisper(o.peer, concat(new byte[] {'A'}, pub, seal(key, 'A', w.token, mine, ipv6(s))));
                CompletableFuture.delayedExecutor(30, TimeUnit.SECONDS).execute(() -> Minecraft.getInstance().execute(() -> {
                    if (waiting.remove(lower(o.peer), w)) {
                        s.close();
                        say(Component.literal("No reply from " + o.peer + "."));
                    }
                }));
            } catch (GeneralSecurityException e) {
                s.close();
                say(Component.literal("Link error: " + e.getMessage()));
            }
        });
    }

    private static void whisper(String peer, byte[] body) {
        // No dot: server link filters take "gw2.xyz" for a domain and replace it with [LINK].
        // Our account name rides along: chat may show a nickname instead.
        Minecraft mc = Minecraft.getInstance();
        body = concat(body, mc.getUser().getName().getBytes(StandardCharsets.US_ASCII));
        String payload = "gw2-" + Base64.getUrlEncoder().withoutPadding().encodeToString(body);
        if (mc.player != null) mc.player.connection.sendCommand(Config.INSTANCE.whisperCommand.formatted(peer, payload));
    }

    private static String lower(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    // ---- crypto ----

    static KeyPair keys() throws GeneralSecurityException {
        return KeyPairGenerator.getInstance("X25519").generateKeyPair();
    }

    /** Raw 32-byte public key: the tail of the fixed-prefix X.509 encoding. */
    static byte[] raw(KeyPair keys) {
        byte[] enc = keys.getPublic().getEncoded();
        return Arrays.copyOfRange(enc, enc.length - KEY, enc.length);
    }

    /** Shared AES key, bound to both public keys. */
    static SecretKey agree(KeyPair mine, byte[] theirs, byte[] inviter, byte[] accepter) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance("X25519");
        ka.init(mine.getPrivate());
        ka.doPhase(KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(concat(X25519_X509, theirs))), true);
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        d.update(ka.generateSecret());
        d.update(inviter);
        return new SecretKeySpec(d.digest(accepter), "AES");
    }

    static byte[] seal(SecretKey key, char type, int token, InetSocketAddress a, InetSocketAddress a6) throws GeneralSecurityException {
        byte[] iv = new byte[12];
        RNG.nextBytes(iv);
        ByteBuffer b = ByteBuffer.allocate(28).putInt(token).put(a.getAddress().getAddress()).putShort((short) a.getPort());
        if (a6 != null) b.put(a6.getAddress().getAddress()).putShort((short) a6.getPort());
        byte[] plain = b.array(); // no IPv6: zeros
        return concat(iv, gcm(Cipher.ENCRYPT_MODE, key, type, iv).doFinal(plain));
    }

    static Sealed unseal(SecretKey key, char type, byte[] msg, int at) throws GeneralSecurityException {
        Cipher c = gcm(Cipher.DECRYPT_MODE, key, type, Arrays.copyOfRange(msg, at, at + 12));
        ByteBuffer b = ByteBuffer.wrap(c.doFinal(msg, at + 12, msg.length - at - 12));
        int token = b.getInt();
        byte[] ip = new byte[4], ip6 = new byte[16];
        b.get(ip);
        int port = b.getShort() & 0xFFFF;
        b.get(ip6);
        int port6 = b.getShort() & 0xFFFF;
        try {
            return new Sealed(token, new InetSocketAddress(InetAddress.getByAddress(ip), port),
                port6 == 0 ? null : new InetSocketAddress(InetAddress.getByAddress(ip6), port6));
        } catch (UnknownHostException e) {
            throw new GeneralSecurityException(e);
        }
    }

    private static Cipher gcm(int mode, SecretKey key, char type, byte[] iv) throws GeneralSecurityException {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(128, iv));
        c.updateAAD(new byte[] {(byte) type}); // an A can't be replayed as a C
        return c;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) out.writeBytes(p);
        return out.toByteArray();
    }

    // ---- UDP: STUN + punch ----

    private static DatagramSocket open() {
        int port = Config.INSTANCE.linkPort;
        try { return new DatagramSocket(port > 0 && port < 65536 ? port : 0); }
        catch (IOException e) { say(Component.literal("Can't open UDP port " + port + " (one link at a time on a fixed port): " + e.getMessage())); return null; }
    }

    /** Opens a socket and runs STUN off the main thread, then resumes on it. */
    private static void withAddress(BiConsumer<DatagramSocket, InetSocketAddress> then) {
        Thread t = new Thread(() -> {
            DatagramSocket s = open();
            InetSocketAddress mine = s == null ? null : stun(s);
            if (mine == null) { if (s != null) s.close(); return; }
            Minecraft.getInstance().execute(() -> then.accept(s, mine));
        }, "ghostwright-stun");
        t.setDaemon(true);
        t.start();
    }

    private static InetSocketAddress stun(DatagramSocket s) { return stun(s, "stun.l.google.com", 19302); }

    /**
     * IPv6 usually has no NAT, only a stateful firewall that both sides' pings open. Our global address with this
     * socket's port; null without one, or when the socket is IPv4-only.
     */
    // ponytail: first global address found; may pick a stable one over a temporary privacy address
    static InetSocketAddress ipv6(DatagramSocket s) {
        if (s.getLocalAddress() instanceof Inet4Address && !s.getLocalAddress().isAnyLocalAddress()) return null;
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isVirtual()) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet6Address && globalV6(a.getAddress()))
                        return new InetSocketAddress(InetAddress.getByAddress(a.getAddress()), s.getLocalPort());
            }
        } catch (IOException e) {
            Ghostwright.LOG.debug("No IPv6", e);
        }
        return null;
    }

    /** Global unicast 2000::/3 only: not link-local, unique-local, multicast or mapped. */
    static boolean globalV6(byte[] a) { return a.length == 16 && (a[0] & 0xE0) == 0x20; }

    /** Two STUN servers from one socket: a different public port per destination means IPv4 punching can't work. */
    private static void nat() {
        Thread t = new Thread(() -> {
            DatagramSocket s = open();
            if (s == null) return;
            try {
                InetSocketAddress a = stun(s), b = a == null ? null : stun(s, "stun.cloudflare.com", 3478);
                if (b != null) say(Component.literal(a.getPort() == b.getPort()
                    ? "IPv4: your NAT keeps the same port. Direct links should work if the other side's does too."
                    : "IPv4: your NAT changes the port per destination (symmetric NAT). Direct IPv4 links can't work from here."));
                say(Component.literal(ipv6(s) != null
                    ? "IPv6: available. Links try it first when both sides have it."
                    : "IPv6: not available here."));
            } finally {
                s.close();
            }
        }, "ghostwright-nat");
        t.setDaemon(true);
        t.start();
    }

    /** One STUN binding request on this socket; the reply is our public ip:port as the NAT maps this socket. */
    private static InetSocketAddress stun(DatagramSocket s, String host, int stunPort) {
        try {
            ByteBuffer req = ByteBuffer.allocate(20).putShort((short) 1).putShort((short) 0).putInt(0x2112A442);
            byte[] tx = new byte[12];
            RNG.nextBytes(tx);
            req.put(tx);
            // ponytail: hardcoded public STUN; make it config if Google ever drops it
            s.send(new DatagramPacket(req.array(), 20, new InetSocketAddress(host, stunPort)));
            byte[] buf = new byte[1500];
            long deadline = System.nanoTime() + 2_000_000_000L;
            // A fixed port can still be getting a just-closed peer's packets: skip anything that isn't our reply.
            while (true) {
                int left = (int) ((deadline - System.nanoTime()) / 1_000_000);
                if (left <= 0) throw new java.net.SocketTimeoutException("no reply from " + host);
                s.setSoTimeout(left);
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                s.receive(p);
                if (!stunReply(buf, p.getLength(), tx)) continue;
                InetSocketAddress a = stunAddress(buf, p.getLength());
                if (a != null) return a;
                break;
            }
        } catch (IOException | RuntimeException e) { // RuntimeException: garbled reply
            say(Component.literal("STUN failed: " + e.getMessage()));
            return null;
        }
        say(Component.literal("STUN gave no IPv4 address."));
        return null;
    }

    /** A binding success response carrying our transaction id. */
    static boolean stunReply(byte[] b, int n, byte[] tx) {
        if (n < 20 || b[0] != 0x01 || b[1] != 0x01) return false;
        ByteBuffer r = ByteBuffer.wrap(b);
        if (r.getInt(4) != 0x2112A442) return false;
        return Arrays.equals(b, 8, 20, tx, 0, 12);
    }

    /** The (XOR-)MAPPED-ADDRESS IPv4 in a STUN reply, or null. */
    static InetSocketAddress stunAddress(byte[] b, int n) throws IOException {
        ByteBuffer r = ByteBuffer.wrap(b, 0, n).position(20);
        while (r.remaining() >= 4) {
            int t = r.getShort() & 0xFFFF, len = r.getShort() & 0xFFFF, at = r.position();
            if (len > r.remaining()) return null;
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
            r.position(Math.min(n, at + ((len + 3) & ~3)));
        }
        return null;
    }

    /** Both sides call this at about the same time: ping the peer, answer theirs; the first pong becomes a Session. */
    private static void punch(DatagramSocket s, int token, List<InetSocketAddress> candidates, String name, boolean inviter) {
        links.add(s);
        ArrayList<InetSocketAddress> peers = new ArrayList<>(candidates); // punch thread only
        Thread t = new Thread(() -> {
            try {
                long end = System.nanoTime() + 15_000_000_000L;
                s.setSoTimeout(250);
                byte[] buf = new byte[32];
                while (System.nanoTime() < end) {
                    for (InetSocketAddress peer : peers) {
                        try { send(s, peer, 'P', token, System.nanoTime()); }
                        catch (IOException e) { /* e.g. no IPv6 route: the other candidate may still work */ }
                    }
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        s.receive(p);
                        ByteBuffer b = ByteBuffer.wrap(buf, 0, p.getLength());
                        if (p.getLength() < 17 || b.getInt() != Session.MAGIC || b.getInt() != token) continue;
                        char type = (char) b.get();
                        long sent = b.getLong();
                        if (type == 'P') {
                            // A symmetric NAT's ping comes from a port STUN never saw: ping that address from now on too.
                            InetSocketAddress from = (InetSocketAddress) p.getSocketAddress();
                            if (!peers.contains(from)) peers.add(from);
                            send(s, from, 'R', token, sent);
                        }
                        else {
                            say(Component.literal("Direct link to " + name + " is up (" + (System.nanoTime() - sent) / 1_000_000 + " ms). Syncing ghost blocks."));
                            new Session(s, (InetSocketAddress) p.getSocketAddress(), token, name, inviter).run(); // keeps the socket until the link closes
                            return;
                        }
                    } catch (SocketTimeoutException ignored) {}
                }
                s.close();
                say(Component.literal("No direct link to " + name + " (NAT blocked it, or they didn't accept)."));
            } catch (IOException e) {
                s.close();
                say(Component.literal("Link error: " + e.getMessage()));
            } finally {
                links.remove(s);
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
