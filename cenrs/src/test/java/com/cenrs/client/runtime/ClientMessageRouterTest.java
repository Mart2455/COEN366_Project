package com.cenrs.client.runtime;

import com.cenrs.client.control.ClientCommandController;
import com.cenrs.client.control.ClientControlState;
import com.cenrs.client.notification.ClientNotificationService;
import com.cenrs.contract.AlertCategory;
import com.cenrs.contract.CampusLocation;
import com.cenrs.contract.ClientProfile;
import com.cenrs.contract.ClientRole;
import com.cenrs.contract.fake.FakePorts;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.UdpMessageCodec;
import org.junit.Test;
import com.cenrs.network.UdpTransport;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

public class ClientMessageRouterTest {

    @Test
    public void alertWithSameNumberLeavesSubscriptionPending() throws Exception {
        InetSocketAddress server = new InetSocketAddress("127.0.0.1", 5000);
        FakePorts.Transport transport = new FakePorts.Transport();
        UdpMessageCodec codec = new UdpMessageCodec();

        //start with Alice already registered
        ClientControlState state = new ClientControlState();
        ClientProfile alice = new ClientProfile(
                "Alice", ClientRole.SUBSCRIBER, "127.0.0.1", 5001, 6001
        );
        state.recordRegistration(alice, List.of(CampusLocation.HALL), List.of(AlertCategory.FIRE));

        ClientCommandController commands = new ClientCommandController(
                server, "127.0.0.1", 5001, 6001, transport, codec, state, Duration.ofSeconds(5)
        );
        List<ControlMessage> displayed = new ArrayList<>();
        ClientNotificationService notifications =
                new ClientNotificationService("Alice", transport, codec, displayed::add);

        //send a subscription and route an alert with the same request number
        CompletableFuture<ControlMessage> pending =
                commands.subscribe(CampusLocation.HALL, AlertCategory.FIRE);
        ControlMessage alert = ControlMessage.of(
                MessageType.ALERT, "1", "INC102", "1", "FIRE", "HALL",
                "CRITICAL", "Fire alarm", "Leave now", "NONE"
        );
        ClientMessageRouter.route(alert, server, commands, notifications);

        assertEquals(List.of(alert), displayed);
        assertFalse(pending.isDone());

        //only the subscription reply should complete the command
        ControlMessage reply = ControlMessage.of(MessageType.SUBSCRIBED, "1");
        ClientMessageRouter.route(reply, server, commands, notifications);
        assertEquals(reply, pending.get(1, TimeUnit.SECONDS));
    }

    @Test
    public void receivesRegistrationReplyAndStopsWhenSocketCloses() throws Exception {
        InetAddress local = InetAddress.getLoopbackAddress();
        UdpMessageCodec codec = new UdpMessageCodec();
        ClientControlState state = new ClientControlState();

        //use a separate local socket for each side
        try (DatagramSocket server = new DatagramSocket(0, local);
             DatagramSocket client = new DatagramSocket(0, local)) {
            server.setSoTimeout(2000);
            InetSocketAddress serverAddress = new InetSocketAddress(local, server.getLocalPort());
            ClientCommandController commands = new ClientCommandController(
                    serverAddress, local.getHostAddress(), client.getLocalPort(), 6001,
                    new UdpTransport(client), codec, state, Duration.ofSeconds(5)
            );

            Thread receiver = Thread.startVirtualThread(() ->
                    ClientMessageRouter.receiveLoop(client, serverAddress, codec, commands, () -> null)
            );

            try {
                CompletableFuture<ControlMessage> pending =
                        commands.register("Alice", ClientRole.SUBSCRIBER);

                //reply to the address and request number from the registration packet
                byte[] buffer = new byte[UdpMessageCodec.MAX_DATAGRAM_BYTES];
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                server.receive(packet);

                ControlMessage request = codec.decode(
                        java.util.Arrays.copyOf(buffer, packet.getLength())
                );
                assertEquals(MessageType.REGISTER, request.type());

                ControlMessage reply = ControlMessage.of(
                        MessageType.REGISTERED, request.field(0), "HALL", "FIRE"
                );
                new UdpTransport(server).send(
                        (InetSocketAddress) packet.getSocketAddress(), codec.encode(reply)
                );

                assertEquals(reply, pending.get(2, TimeUnit.SECONDS));
                assertEquals("Alice", state.profile().orElseThrow().name());
            } finally {
                //closing the socket wakes the receiver so it can exit
                client.close();
                receiver.join(2000);
            }

            assertFalse("Receiver is still running", receiver.isAlive());
        }
    }
}