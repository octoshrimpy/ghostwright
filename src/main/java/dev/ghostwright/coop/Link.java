package dev.ghostwright.coop;

import dev.ghostwright.GhostBook;
import dev.ghostwright.GhostLayer;
import dev.ghostwright.Ghostwright;
import dev.ghostwright.config.Config;
import dev.ghostwright.coop.HolePunch;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
public final class Link {
    private static final Pattern CHAT_PAYLOAD = Pattern.compile("gw2[.-]([A-Za-z0-9_-]{40,})"); // accepts both "." and "-" after gw2
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final LinkedHashSet<String> recentPayloads = new LinkedHashSet<>(); // payloads already handled
    private static final Map<String, Pattern> nameInChatPatterns = new ConcurrentHashMap<>();

    private static final int MAX_REMEMBERED_PAYLOADS = 64;
    private static final int MAX_ACCOUNT_NAME_LENGTH = 16;
    private static final long INVITE_LIFETIME_MILLIS = 60_000;
    private static final long ACCEPT_REPLY_TIMEOUT_SECONDS = 30;
    private static final int PUBLIC_KEY_SIZE = 32;
    private static final int GCM_IV_SIZE = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int SEALED_PLAINTEXT_SIZE = 4 + 4 + 2 + 16 + 2; // token, ip4, port, ip6, port
    private static final int SEALED_SIZE = GCM_IV_SIZE + SEALED_PLAINTEXT_SIZE + GCM_TAG_BITS / 8;
    private static final byte[] X25519_X509_PREFIX = HexFormat.of().parseHex("302a300506032b656e032100");

    /** The chat message kinds, each with its first byte and its exact length before the sender's account name. */
    private enum MessageType {
        INVITE('I', 1 + PUBLIC_KEY_SIZE),
        ACCEPT('A', 1 + PUBLIC_KEY_SIZE + SEALED_SIZE),
        CONFIRM('C', 1 + SEALED_SIZE);

        final char code;
        final int length;

        MessageType(char code, int length) {
            this.code = code;
            this.length = length;
        }

        static MessageType fromCode(byte code) {
            for (MessageType type : values()) if (type.code == code) return type;
            return null;
        }
    }

    private record PendingInvite(KeyPair keys, long expires) {}
    private record Offer(String peer, byte[] publicKey, long expires) {}
    private record Waiting(DatagramSocket socket, SecretKey key, int token, String peer) {}
    /** addr6: null when that side has no global IPv6 address. */
    record Sealed(int token, InetSocketAddress addr, InetSocketAddress addr6) {
        List<InetSocketAddress> candidates() { return addr6 == null ? List.of(addr) : List.of(addr6, addr); }
    }

    private static final Map<String, PendingInvite> outgoing = new HashMap<>(); // lowercase invitee -> our invite
    private static final Map<String, Offer> offers = new HashMap<>();           // random local id -> invite we could accept
    private static final Map<String, Waiting> waiting = new HashMap<>();        // lowercase inviter -> accepted, awaiting C

    public static void register(CommandDispatcher<FabricClientCommandSource> dispatcher) {
        dispatcher.register(ClientCommands.literal("ghostwright")
            .then(ClientCommands.literal("invite").then(ClientCommands.argument("player", StringArgumentType.word())
                .executes(context -> { invite(StringArgumentType.getString(context, "player")); return 1; })))
            .then(ClientCommands.literal("accept").then(ClientCommands.argument("id", StringArgumentType.word())
                .executes(context -> { accept(StringArgumentType.getString(context, "id")); return 1; })))
            .then(ClientCommands.literal("leave").executes(context -> { Session.closeAll(); return 1; }))
            .then(ClientCommands.literal("nat").executes(context -> { checkNat(); return 1; }))
            .then(book("export", GhostBook::export))
            .then(book("import", GhostBook::importBook)));
    }

    /** {@code /ghostwright <name> [slot]} for the book commands; the slot defaults to the active one. */
    private static LiteralArgumentBuilder<FabricClientCommandSource> book(String name, BiFunction<Minecraft, Integer, Component> run) {
        return ClientCommands.literal(name)
            .executes(context -> { say(run.apply(Minecraft.getInstance(), GhostLayer.slot())); return 1; })
            .then(ClientCommands.argument("slot", IntegerArgumentType.integer(1, GhostLayer.MAX_SLOT))
                .executes(context -> { say(run.apply(Minecraft.getInstance(), IntegerArgumentType.getInteger(context, "slot"))); return 1; }));
    }

    /** Disconnect: invites name players on the server we just left. */
    public static void reset() {
        outgoing.clear();
        offers.clear();
        waiting.values().forEach(waitingLink -> waitingLink.socket.close());
        waiting.clear();
        HolePunch.closeAll(); // the world key doesn't name the server, so no link may outlive it
    }

    // ---- chat rendezvous ----

    /** Returns true to hide the message (it was one of ours). {@code verified}: the sender the server attested, if any. */
    public static boolean onChat(Component text, String verified) {
        String chatText = text.getString();
        Matcher matcher = CHAT_PAYLOAD.matcher(chatText);
        if (!matcher.find()) return false;
        // Social spy and similar plugins deliver a second copy; a repeated invite would void the first [Accept].
        if (!recentPayloads.add(matcher.group(1))) return true;
        if (recentPayloads.size() > MAX_REMEMBERED_PAYLOADS) recentPayloads.removeFirst();
        byte[] message;
        try {
            message = Base64.getUrlDecoder().decode(matcher.group(1));
        } catch (IllegalArgumentException exception) {
            return false;
        }
        MessageType type = MessageType.fromCode(message[0]);
        if (type == null || message.length < type.length || message.length > type.length + MAX_ACCOUNT_NAME_LENGTH) return false;

        Minecraft minecraft = Minecraft.getInstance();
        String ownName = minecraft.getUser().getName();
        List<String> online = onlineOthers(minecraft);
        String claimedName = new String(message, type.length, message.length - type.length, StandardCharsets.US_ASCII);
        if (claimedName.equalsIgnoreCase(ownName)) return true; // the server echoing our own whisper
        String from = resolve(verified != null ? verified : sender(chatText.substring(0, matcher.start()), online), claimedName, online);
        message = Arrays.copyOf(message, type.length);
        if (from == null) {
            say(Component.literal("Got a co-op message but couldn't tell who sent it."));
            return true;
        }
        if (from.equals(ownName)) return true;
        long now = System.currentTimeMillis();
        outgoing.values().removeIf(entry -> entry.expires < now);
        offers.values().removeIf(entry -> entry.expires < now);
        try {
            switch (type) {
                case INVITE -> onInvite(from, Arrays.copyOfRange(message, 1, message.length), now);
                case ACCEPT -> onAccepted(from, message);
                case CONFIRM -> onConfirmed(from, message);
            }
        } catch (GeneralSecurityException | RuntimeException exception) {
            Ghostwright.LOG.debug("Bad link message", exception);
        }
        return true;
    }

    private static List<String> onlineOthers(Minecraft minecraft) {
        List<String> names = new ArrayList<>();
        if (minecraft.getConnection() == null) return names;
        for (PlayerInfo onlinePlayer : minecraft.getConnection().getOnlinePlayers()) {
            String name = onlinePlayer.getProfile().name();
            if (!name.equals(minecraft.getUser().getName())) names.add(name);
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
        for (String name : online) if (name.equalsIgnoreCase(claim)) return name;
        return null;
    }

    /**
     * Sender of a plugin-formatted whisper: the first online name before the payload. The server's prefix comes before
     * anything a player can type. A wrong guess can't leak: replies go only to this name, sealed to the invite's key.
     */
    static String sender(String before, Iterable<String> names) {
        String best = null;
        int earliestStart = Integer.MAX_VALUE;
        for (String name : names) {
            Pattern wholeName = nameInChatPatterns.computeIfAbsent(name,
                key -> Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(key) + "(?![A-Za-z0-9_])"));
            Matcher matcher = wholeName.matcher(before);
            if (matcher.find() && matcher.start() < earliestStart) {
                earliestStart = matcher.start();
                best = name;
            }
        }
        return best;
    }

    /** Records the invite and shows it. No reply, socket or STUN: nothing leaves this client until [Accept] is clicked. */
    private static void onInvite(String from, byte[] publicKey, long now) {
        PendingInvite mine = outgoing.get(lower(from));
        if (mine != null && Arrays.equals(raw(mine.keys), publicKey)) return; // server echoing our own whisper back
        offers.values().removeIf(offer -> offer.peer.equals(from)); // newest invite per sender wins
        // Random per invite, so [Accept] can't be retargeted by a newer invite or a crafted click event.
        String id = HexFormat.of().toHexDigits(RANDOM.nextLong());
        offers.put(id, new Offer(from, publicKey, now + INVITE_LIFETIME_MILLIS));
        say(Component.literal("Ghost co-op invite from " + from + ". Accepting shares your IP address with them. ")
            .append(Component.literal("[Accept]").withStyle(style -> style.withColor(ChatFormatting.GREEN).withBold(true)
                .withClickEvent(new ClickEvent.RunCommand("/ghostwright accept " + id)))));
    }

    /** Inviter: the invited player accepted, so now send them our address and start punching. */
    private static void onAccepted(String from, byte[] message) throws GeneralSecurityException {
        PendingInvite sentInvite = outgoing.get(lower(from));
        if (sentInvite == null) return;
        byte[] inviteePublicKey = Arrays.copyOfRange(message, 1, 1 + PUBLIC_KEY_SIZE);
        SecretKey key = agree(sentInvite.keys, inviteePublicKey, raw(sentInvite.keys), inviteePublicKey);
        Sealed inviteeAddress = unseal(key, MessageType.ACCEPT.code, message, 1 + PUBLIC_KEY_SIZE); // throws before anything is consumed if forged
        outgoing.remove(lower(from));
        withAddress((socket, ourAddress) -> {
            try {
                byte[] sealedAddress = seal(key, MessageType.CONFIRM.code, inviteeAddress.token, ourAddress, StunClient.globalIpv6Address(socket));
                whisper(from, concat(new byte[] {(byte) MessageType.CONFIRM.code}, sealedAddress));
                HolePunch.start(socket, inviteeAddress.token, inviteeAddress.candidates(), from, true);
            } catch (GeneralSecurityException exception) {
                socket.close();
                sayError(exception);
            }
        });
    }

    /** Invitee: the inviter's address arrived. */
    private static void onConfirmed(String from, byte[] message) throws GeneralSecurityException {
        Waiting waiter = waiting.get(lower(from));
        if (waiter == null) return;
        Sealed inviterAddress = unseal(waiter.key, MessageType.CONFIRM.code, message, 1);
        if (inviterAddress.token != waiter.token) return;
        waiting.remove(lower(from));
        HolePunch.start(waiter.socket, waiter.token, inviterAddress.candidates(), waiter.peer, false);
    }

    static void invite(String peer) {
        long now = System.currentTimeMillis();
        outgoing.values().removeIf(entry -> entry.expires < now);
        if (outgoing.containsKey(lower(peer))) {
            say(Component.literal("Invite to " + peer + " is still pending."));
            return;
        }
        try {
            KeyPair keys = keys();
            outgoing.put(lower(peer), new PendingInvite(keys, now + INVITE_LIFETIME_MILLIS));
            whisper(peer, concat(new byte[] {(byte) MessageType.INVITE.code}, raw(keys)));
            say(Component.literal("Invite sent to " + peer + ". Waiting for them to accept..."));
        } catch (GeneralSecurityException exception) {
            sayError(exception);
        }
    }

    private static void accept(String id) {
        Offer offer = offers.remove(id);
        if (offer == null || offer.expires < System.currentTimeMillis()) {
            say(Component.literal("That invite has expired."));
            return;
        }
        withAddress((socket, ourAddress) -> {
            try {
                KeyPair keys = keys();
                byte[] ourPublicKey = raw(keys);
                SecretKey key = agree(keys, offer.publicKey, offer.publicKey, ourPublicKey);
                Waiting waiter = new Waiting(socket, key, RANDOM.nextInt(), offer.peer);
                Waiting replaced = waiting.put(lower(offer.peer), waiter);
                if (replaced != null) replaced.socket.close();
                byte[] sealedAddress = seal(key, MessageType.ACCEPT.code, waiter.token, ourAddress, StunClient.globalIpv6Address(socket));
                whisper(offer.peer, concat(new byte[] {(byte) MessageType.ACCEPT.code}, ourPublicKey, sealedAddress));
                CompletableFuture.delayedExecutor(ACCEPT_REPLY_TIMEOUT_SECONDS, TimeUnit.SECONDS).execute(() -> Minecraft.getInstance().execute(() -> {
                    if (waiting.remove(lower(offer.peer), waiter)) {
                        socket.close();
                        say(Component.literal("No reply from " + offer.peer + "."));
                    }
                }));
            } catch (GeneralSecurityException exception) {
                socket.close();
                sayError(exception);
            }
        });
    }

    private static void whisper(String peer, byte[] body) {
        // No dot: server link filters take "gw2.xyz" for a domain and replace it with [LINK].
        // Our account name rides along: chat may show a nickname instead.
        Minecraft minecraft = Minecraft.getInstance();
        byte[] bodyWithName = concat(body, minecraft.getUser().getName().getBytes(StandardCharsets.US_ASCII));
        String payload = "gw2-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bodyWithName);
        if (minecraft.player != null) minecraft.player.connection.sendCommand(Config.INSTANCE.whisperCommand.formatted(peer, payload));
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
        byte[] encoded = keys.getPublic().getEncoded();
        return Arrays.copyOfRange(encoded, encoded.length - PUBLIC_KEY_SIZE, encoded.length);
    }

    /** Shared AES key, bound to both public keys. */
    static SecretKey agree(KeyPair mine, byte[] theirs, byte[] inviter, byte[] accepter) throws GeneralSecurityException {
        KeyAgreement agreement = KeyAgreement.getInstance("X25519");
        agreement.init(mine.getPrivate());
        agreement.doPhase(KeyFactory.getInstance("X25519").generatePublic(new X509EncodedKeySpec(concat(X25519_X509_PREFIX, theirs))), true);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(agreement.generateSecret());
        digest.update(inviter);
        return new SecretKeySpec(digest.digest(accepter), "AES");
    }

    static byte[] seal(SecretKey key, char type, int token, InetSocketAddress address, InetSocketAddress address6) throws GeneralSecurityException {
        byte[] iv = new byte[GCM_IV_SIZE];
        RANDOM.nextBytes(iv);
        ByteBuffer buffer = ByteBuffer.allocate(SEALED_PLAINTEXT_SIZE).putInt(token).put(address.getAddress().getAddress()).putShort((short) address.getPort());
        if (address6 != null) buffer.put(address6.getAddress().getAddress()).putShort((short) address6.getPort());
        byte[] plaintext = buffer.array(); // no IPv6: zeros
        return concat(iv, gcm(Cipher.ENCRYPT_MODE, key, type, iv).doFinal(plaintext));
    }

    static Sealed unseal(SecretKey key, char type, byte[] message, int offset) throws GeneralSecurityException {
        Cipher cipher = gcm(Cipher.DECRYPT_MODE, key, type, Arrays.copyOfRange(message, offset, offset + GCM_IV_SIZE));
        ByteBuffer buffer = ByteBuffer.wrap(cipher.doFinal(message, offset + GCM_IV_SIZE, message.length - offset - GCM_IV_SIZE));
        int token = buffer.getInt();
        byte[] ip = new byte[4], ip6 = new byte[16];
        buffer.get(ip);
        int port = buffer.getShort() & 0xFFFF;
        buffer.get(ip6);
        int port6 = buffer.getShort() & 0xFFFF;
        try {
            return new Sealed(token, new InetSocketAddress(InetAddress.getByAddress(ip), port),
                port6 == 0 ? null : new InetSocketAddress(InetAddress.getByAddress(ip6), port6));
        } catch (UnknownHostException exception) {
            throw new GeneralSecurityException(exception);
        }
    }

    private static Cipher gcm(int mode, SecretKey key, char type, byte[] iv) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
        cipher.updateAAD(new byte[] {(byte) type}); // an A can't be replayed as a C
        return cipher;
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (byte[] part : parts) joined.writeBytes(part);
        return joined.toByteArray();
    }

    // ---- UDP ----

    private static DatagramSocket openSocket() {
        int port = Config.INSTANCE.linkPort;
        try {
            return new DatagramSocket(port > 0 && port < 65536 ? port : 0);
        } catch (IOException exception) {
            say(Component.literal("Can't open UDP port " + port + " (one link at a time on a fixed port): " + exception.getMessage()));
            return null;
        }
    }

    /** Opens a socket and runs STUN off the main thread, then resumes on it. */
    private static void withAddress(BiConsumer<DatagramSocket, InetSocketAddress> then) {
        startDaemon("ghostwright-stun", () -> {
            DatagramSocket socket = openSocket();
            InetSocketAddress publicAddress = socket == null ? null : StunClient.queryAddress(socket, StunClient.PRIMARY_SERVER);
            if (publicAddress == null) {
                if (socket != null) socket.close();
                return;
            }
            Minecraft.getInstance().execute(() -> then.accept(socket, publicAddress));
        });
    }

    /** Two STUN servers from one socket: a different public port per destination means IPv4 punching can't work. */
    private static void checkNat() {
        startDaemon("ghostwright-nat", () -> {
            DatagramSocket socket = openSocket();
            if (socket == null) return;
            try {
                InetSocketAddress first = StunClient.queryAddress(socket, StunClient.PRIMARY_SERVER);
                InetSocketAddress second = first == null ? null : StunClient.queryAddress(socket, StunClient.SECONDARY_SERVER);
                if (second != null) say(Component.literal(first.getPort() == second.getPort()
                    ? "IPv4: your NAT keeps the same port. Direct links should work if the other side's does too."
                    : "IPv4: your NAT changes the port per destination (symmetric NAT). Direct IPv4 links can't work from here."));
                say(Component.literal(StunClient.globalIpv6Address(socket) != null
                    ? "IPv6: available. Links try it first when both sides have it."
                    : "IPv6: not available here."));
            } finally {
                socket.close();
            }
        });
    }

    static void startDaemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
    }

    static void sayError(Exception exception) {
        say(Component.literal("Link error: " + exception.getMessage()));
    }

    public static void say(Component message) {
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> { if (mc.player != null) mc.player.sendSystemMessage(message); });
    }
}
