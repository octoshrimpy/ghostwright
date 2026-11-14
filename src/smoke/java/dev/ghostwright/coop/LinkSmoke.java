package dev.ghostwright.coop;


import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.List;
import javax.crypto.SecretKey;

/** Standalone check of the co-op handshake crypto and whisper sender detection. */
public final class LinkSmoke {
    public static void main(String[] args) throws Exception {
        KeyPair inviterKeys = Link.keys(), inviteeKeys = Link.keys(), eve = Link.keys();
        byte[] pubA = Link.raw(inviterKeys), pubB = Link.raw(inviteeKeys);
        SecretKey inviter = Link.agree(inviterKeys, pubB, pubA, pubB), invitee = Link.agree(inviteeKeys, pubA, pubA, pubB);
        InetSocketAddress addr = new InetSocketAddress(InetAddress.getByAddress(new byte[] {(byte) 203, 0, 113, 7}), 54321);

        InetSocketAddress addr6 = new InetSocketAddress(InetAddress.getByName("2001:db8::7"), 54322);
        byte[] sealed = Link.seal(invitee, 'A', 42, addr, addr6);
        Link.Sealed in = Link.unseal(inviter, 'A', sealed, 0);
        check(in.token() == 42 && in.addr().equals(addr) && in.addr6().equals(addr6), "round trip");
        check(in.candidates().equals(List.of(addr6, addr)), "IPv6 tried first");
        check(Link.unseal(inviter, 'A', Link.seal(invitee, 'A', 42, addr, null), 0).addr6() == null, "no IPv6");
        check(sealed.length == 12 + 28 + 16, "sealed size");
        check(StunClient.isGlobalIpv6(addr6.getAddress().getAddress()) && !StunClient.isGlobalIpv6(InetAddress.getByName("fe80::1").getAddress())
            && !StunClient.isGlobalIpv6(InetAddress.getByName("fd00::1").getAddress()), "global IPv6 only");
        for (int offset = 0; offset + 4 <= sealed.length; offset++)
            check(!(sealed[offset] == (byte) 203 && sealed[offset + 1] == 0 && sealed[offset + 2] == 113 && sealed[offset + 3] == 7), "plain IP in payload");

        rejects(() -> Link.unseal(inviter, 'C', sealed, 0), "A replayed as C");
        rejects(() -> Link.unseal(Link.agree(eve, pubA, pubA, Link.raw(eve)), 'A', sealed, 0), "third party key");
        byte[] tampered = sealed.clone();
        tampered[20] ^= 1;
        rejects(() -> Link.unseal(inviter, 'A', tampered, 0), "tampered ciphertext");

        List<String> online = List.of("Alice", "Mallory", "Al");
        check("Mallory".equals(Link.sender("<Mallory> Alice ", online)), "first name wins over a name typed in the message");
        check("Alice".equals(Link.sender("[Alice -> me] ", online)), "plugin format");
        check(Link.sender("<Malice> ", online) == null, "name inside a longer word");
        check(Link.sender("[Server] ", online) == null, "no sender");
        check("Alice".equals(Link.resolve(null, "alice", online)), "nickname: carried name used");
        check(Link.resolve(null, "Nobody", online) == null, "carried name must be online");
        check(Link.resolve("Mallory", "Alice", online) == null, "carried name contradicts chat");
        check("Mallory".equals(Link.resolve("Mallory", "", online)), "old format");
        check(Session.sane(1, 64, -1, 90, 0, 90, 0, 1, 0, 10), "peer state ok");
        check(!Session.sane(Double.NaN, 64, 0, 0, 0, 0, 0, 0, 0, 10) && !Session.sane(0, 64, 0, Float.NaN, 0, 0, 0, 0, 0, 10)
            && !Session.sane(4e7, 64, 0, 0, 0, 0, 0, 0, 0, 10) && !Session.sane(0, 64, 0, 0, 0, 0, 99, 0, 0, 10)
            && !Session.sane(0, 64, 0, 0, 0, 0, 0, 10, 0, 10) && !Session.sane(0, 64, 0, 0, 0, 0, 0, 0, -1, 10), "peer state rejected");
        byte[] tx = new byte[12]; tx[0] = 7;
        ByteBuffer stunReply = ByteBuffer.allocate(32).putShort((short) 0x0101).putShort((short) 12).putInt(0x2112A442).put(tx)
            .putShort((short) 0x0020).putShort((short) 8).put((byte) 0).put((byte) 1).putShort((short) (24455 ^ 0x2112))
            .put((byte) (1 ^ 0x21)).put((byte) (2 ^ 0x12)).put((byte) (3 ^ 0xA4)).put((byte) (4 ^ 0x42));
        byte[] reply = stunReply.array();
        check(StunClient.isReplyTo(reply, 32, tx), "stun reply ok");
        check(new InetSocketAddress("1.2.3.4", 24455).equals(StunClient.mappedAddress(reply, 32)), "stun xor address");
        byte[] stray = ByteBuffer.allocate(59).putInt(Session.MAGIC).putInt(1).put((byte) 'S').array();
        check(!StunClient.isReplyTo(stray, 59, tx) && !StunClient.isReplyTo(reply, 32, new byte[12]), "stray packet skipped");
        check(StunClient.mappedAddress(Arrays.copyOf(reply, 26), 26) == null, "truncated attribute");
        System.out.println("LinkSmoke OK");
    }

    private interface Attempt { void run() throws Exception; }

    private static void rejects(Attempt attempt, String what) throws Exception {
        try {
            attempt.run();
        } catch (GeneralSecurityException expected) {
            return;
        }
        throw new AssertionError("accepted: " + what);
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
    }
}
