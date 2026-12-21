package dev.ghostwright.coop;

import dev.ghostwright.Ghostwright;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import net.minecraft.network.chat.Component;

/** Finds our public UDP address: IPv4 through a STUN binding request, IPv6 from the local interfaces. */
public final class StunClient {
    record Server(String host, int port) {}

    // ponytail: hardcoded public STUN; make it config if Google ever drops it
    static final Server PRIMARY_SERVER = new Server("stun.l.google.com", 19302);
    static final Server SECONDARY_SERVER = new Server("stun.cloudflare.com", 3478);

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAGIC_COOKIE = 0x2112A442;
    private static final int HEADER_SIZE = 20;
    private static final int TRANSACTION_ID_SIZE = 12;
    private static final int MAX_DATAGRAM_SIZE = 1500;
    private static final long REPLY_TIMEOUT_NANOS = 2_000_000_000L;
    private static final short BINDING_REQUEST = 1;
    private static final int ATTRIBUTE_MAPPED_ADDRESS = 0x0001;
    private static final int ATTRIBUTE_XOR_MAPPED_ADDRESS = 0x0020;
    private static final int IPV4_FAMILY = 1;
    private static final int MIN_ADDRESS_ATTRIBUTE_SIZE = 8;

    private StunClient() {}

    /** One STUN binding request on this socket; the reply is our public ip:port as the NAT maps this socket. */
    static InetSocketAddress queryAddress(DatagramSocket socket, Server server) {
        try {
            ByteBuffer request = ByteBuffer.allocate(HEADER_SIZE).putShort(BINDING_REQUEST).putShort((short) 0).putInt(MAGIC_COOKIE);
            byte[] transactionId = new byte[TRANSACTION_ID_SIZE];
            RANDOM.nextBytes(transactionId);
            request.put(transactionId);
            socket.send(new DatagramPacket(request.array(), HEADER_SIZE, new InetSocketAddress(server.host(), server.port())));
            byte[] receiveBuffer = new byte[MAX_DATAGRAM_SIZE];
            long deadline = System.nanoTime() + REPLY_TIMEOUT_NANOS;
            // A fixed port can still be getting a just-closed peer's packets: skip anything that isn't our reply.
            while (true) {
                int millisLeft = (int) ((deadline - System.nanoTime()) / 1_000_000);
                if (millisLeft <= 0) throw new SocketTimeoutException("no reply from " + server.host());
                socket.setSoTimeout(millisLeft);
                DatagramPacket reply = new DatagramPacket(receiveBuffer, receiveBuffer.length);
                socket.receive(reply);
                if (!isReplyTo(receiveBuffer, reply.getLength(), transactionId)) continue;
                InetSocketAddress address = mappedAddress(receiveBuffer, reply.getLength());
                if (address != null) return address;
                break;
            }
        } catch (IOException | RuntimeException exception) { // RuntimeException: garbled reply
            Link.say(Component.literal("Couldn't look up your public address: " + exception.getMessage()));
            return null;
        }
        Link.say(Component.literal("Couldn't find your public IPv4 address."));
        return null;
    }

    /** A binding success response carrying our transaction id. */
    static boolean isReplyTo(byte[] packet, int length, byte[] transactionId) {
        if (length < HEADER_SIZE || packet[0] != 0x01 || packet[1] != 0x01) return false;
        if (ByteBuffer.wrap(packet).getInt(4) != MAGIC_COOKIE) return false;
        return Arrays.equals(packet, 8, HEADER_SIZE, transactionId, 0, TRANSACTION_ID_SIZE);
    }

    /** The (XOR-)MAPPED-ADDRESS IPv4 in a STUN reply, or null. */
    static InetSocketAddress mappedAddress(byte[] packet, int length) throws IOException {
        ByteBuffer reader = ByteBuffer.wrap(packet, 0, length).position(HEADER_SIZE);
        while (reader.remaining() >= 4) {
            int attributeType = reader.getShort() & 0xFFFF;
            int attributeLength = reader.getShort() & 0xFFFF;
            int valueStart = reader.position();
            if (attributeLength > reader.remaining()) return null;
            boolean isAddress = attributeType == ATTRIBUTE_XOR_MAPPED_ADDRESS || attributeType == ATTRIBUTE_MAPPED_ADDRESS;
            if (isAddress && attributeLength >= MIN_ADDRESS_ATTRIBUTE_SIZE && reader.get(valueStart + 1) == IPV4_FAMILY) {
                int port = reader.getShort(valueStart + 2) & 0xFFFF;
                byte[] ip = new byte[4];
                for (int offset = 0; offset < 4; offset++) ip[offset] = reader.get(valueStart + 4 + offset);
                if (attributeType == ATTRIBUTE_XOR_MAPPED_ADDRESS) {
                    port ^= MAGIC_COOKIE >>> 16;
                    for (int offset = 0; offset < 4; offset++) ip[offset] ^= (byte) (MAGIC_COOKIE >>> (24 - 8 * offset));
                }
                return new InetSocketAddress(InetAddress.getByAddress(ip), port);
            }
            reader.position(Math.min(length, valueStart + ((attributeLength + 3) & ~3))); // values pad to 4 bytes
        }
        return null;
    }

    /**
     * IPv6 usually has no NAT, only a stateful firewall that both sides' pings open. Our global address with this
     * socket's port; null without one, or when the socket is IPv4-only.
     */
    // ponytail: first global address found; may pick a stable one over a temporary privacy address
    static InetSocketAddress globalIpv6Address(DatagramSocket socket) {
        if (socket.getLocalAddress() instanceof Inet4Address && !socket.getLocalAddress().isAnyLocalAddress()) return null;
        try {
            for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp() || networkInterface.isLoopback() || networkInterface.isVirtual()) continue;
                for (InetAddress address : Collections.list(networkInterface.getInetAddresses()))
                    if (address instanceof Inet6Address && isGlobalIpv6(address.getAddress()))
                        return new InetSocketAddress(InetAddress.getByAddress(address.getAddress()), socket.getLocalPort());
            }
        } catch (IOException exception) {
            Ghostwright.LOG.debug("No IPv6", exception);
        }
        return null;
    }

    /** Global unicast 2000::/3 only: not link-local, unique-local, multicast or mapped. */
    static boolean isGlobalIpv6(byte[] address) {
        return address.length == 16 && (address[0] & 0xE0) == 0x20;
    }
}
