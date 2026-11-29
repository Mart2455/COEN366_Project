package com.cenrs.client.runtime;

import com.cenrs.client.control.ClientCommandController;
import com.cenrs.client.notification.ClientNotificationService;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.ProtocolException;
import com.cenrs.protocol.UdpMessageCodec;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.util.Arrays;
import java.util.function.Supplier;
import java.io.IOException;
import java.net.InetSocketAddress;

final class ClientMessageRouter {
    private ClientMessageRouter() {
    }

    static void receiveLoop(DatagramSocket socket, InetSocketAddress server,
                            UdpMessageCodec codec, ClientCommandController commands,
                            Supplier<ClientNotificationService> notifications) {
        //one extra byte lets the codec detect oversized packets
        byte[] buffer = new byte[UdpMessageCodec.MAX_DATAGRAM_BYTES + 1];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

        while (!socket.isClosed()) {
            try {
                //restore the full capacity before reading the next packet
                packet.setLength(buffer.length);
                socket.receive(packet);

                if (!server.equals(packet.getSocketAddress())) {
                    continue;
                }

                byte[] data = Arrays.copyOf(buffer, packet.getLength());
                ControlMessage message = codec.decode(data);
                System.out.println("[UDP RECEIVED] " + server + " "
                        + message.type().wireName() + " " + message.fields());

                //use the notification handler for the current registration
                route(message, server, commands, notifications.get());
            } catch (SocketException exception) {
                if (!socket.isClosed()) {
                    System.err.println("[CLIENT ERROR] " + exception.getMessage());
                }
                return;
            } catch (IOException | ProtocolException | RuntimeException exception) {
                System.err.println("[CLIENT ERROR] " + exception.getMessage());
            }
        }
    }

    static void route(ControlMessage message, InetSocketAddress server,
                      ClientCommandController commands,
                      ClientNotificationService notifications)
            throws IOException, ProtocolException {
        switch (message.type()) {
            //notifications can arrive while a command is waiting
            case ALERT, ALERT_UPDATE, ALL_CLEAR -> {
                //registration sets up the notification handler
                if (notifications == null) {
                    System.err.println("Received " + message.type()
                            + " before client registration");
                    return;
                }

                //the handler sends any required ACK and filters repeat alerts
                notifications.handleNotification(message, server);
            }
            default -> {
                //match the reply to its pending command
                if (!commands.acceptResponse(message)) {
                    System.err.println("No pending command for " + message.type()
                            + " with request number " + message.field(0));
                }
            }
        }
    }
}