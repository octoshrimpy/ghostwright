package dev.ghostwright.coop;

import dev.ghostwright.Ghostwright;
import dev.ghostwright.coop.Link;

import dev.ghostwright.coop.Session;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.network.chat.Component;

/** Both sides call {@link #start} at about the same time: ping the peer, answer theirs; the first pong becomes a Session. */
public final class HolePunch {
    private static final long PUNCH_DURATION_NANOS = 15_000_000_000L;
    private static final int RECEIVE_TIMEOUT_MILLIS = 250;
    private static final int RECEIVE_BUFFER_SIZE = 32;
    private static final int PING_PACKET_SIZE = Session.HEADER_SIZE + Long.BYTES;

    private static final Set<DatagramSocket> activeSockets = ConcurrentHashMap.newKeySet(); // punching or live; any thread

    private final DatagramSocket socket;
    private final int token;
    private final List<InetSocketAddress> peerAddresses;
    private final String peerName;
    private final boolean inviter;

    private HolePunch(DatagramSocket socket, int token, List<InetSocketAddress> candidates, String peerName, boolean inviter) {
        this.socket = socket;
        this.token = token;
        this.peerAddresses = new ArrayList<>(candidates); // punch thread only
        this.peerName = peerName;
        this.inviter = inviter;
    }

    static void start(DatagramSocket socket, int token, List<InetSocketAddress> candidates, String peerName, boolean inviter) {
        activeSockets.add(socket);
        HolePunch punch = new HolePunch(socket, token, candidates, peerName, inviter);
        Link.startDaemon("ghostwright-link", punch::run);
    }

    static void closeAll() {
        activeSockets.forEach(DatagramSocket::close);
    }

    private void run() {
        try {
            long endNanos = System.nanoTime() + PUNCH_DURATION_NANOS;
            socket.setSoTimeout(RECEIVE_TIMEOUT_MILLIS);
            byte[] receiveBuffer = new byte[RECEIVE_BUFFER_SIZE];
            while (System.nanoTime() < endNanos) {
                pingAllCandidates();
                try {
                    DatagramPacket received = new DatagramPacket(receiveBuffer, receiveBuffer.length);
                    socket.receive(received);
                    if (handleDatagram(received, receiveBuffer)) return;
                } catch (SocketTimeoutException ignored) {
                    // nothing arrived this round; ping again
                }
            }
            socket.close();
            Link.say(Component.literal("No direct link to " + peerName + " (NAT blocked it, or they didn't accept)."));
        } catch (IOException exception) {
            socket.close();
            Link.sayError(exception);
        } finally {
            activeSockets.remove(socket);
        }
    }

    private void pingAllCandidates() {
        for (InetSocketAddress peerAddress : peerAddresses) {
            try {
                sendPacket(peerAddress, Session.TYPE_PING, System.nanoTime());
            } catch (IOException exception) {
                Ghostwright.LOG.debug("Ping to {} failed; another candidate may still work", peerAddress, exception); // no IPv6 route, for example
            }
        }
    }

    /** Returns true once the link is up and the session has run its course. */
    private boolean handleDatagram(DatagramPacket received, byte[] receiveBuffer) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(receiveBuffer, 0, received.getLength());
        if (received.getLength() < PING_PACKET_SIZE || buffer.getInt() != Session.MAGIC || buffer.getInt() != token) return false;
        char type = (char) buffer.get();
        long sentNanos = buffer.getLong();
        InetSocketAddress sender = (InetSocketAddress) received.getSocketAddress();
        if (type == Session.TYPE_PING) {
            // A symmetric NAT's ping comes from a port STUN never saw: ping that address from now on too.
            if (!peerAddresses.contains(sender)) peerAddresses.add(sender);
            sendPacket(sender, Session.TYPE_PONG, sentNanos);
            return false;
        }
        if (type == Session.TYPE_PONG) {
            long roundTripMillis = (System.nanoTime() - sentNanos) / 1_000_000;
            Link.say(Component.literal("Direct link to " + peerName + " is up (" + roundTripMillis + " ms). Syncing ghost blocks."));
            new Session(socket, sender, token, peerName, inviter).run(); // keeps the socket until the link closes
            return true;
        }
        return false;
    }

    private void sendPacket(InetSocketAddress to, char type, long timeNanos) throws IOException {
        byte[] datagram = ByteBuffer.allocate(PING_PACKET_SIZE).putInt(Session.MAGIC).putInt(token).put((byte) type).putLong(timeNanos).array();
        socket.send(new DatagramPacket(datagram, datagram.length, to));
    }
}
