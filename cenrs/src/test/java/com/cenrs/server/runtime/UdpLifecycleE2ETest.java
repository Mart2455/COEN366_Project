package com.cenrs.server.runtime;

import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.UdpMessageCodec;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

public class UdpLifecycleE2ETest {
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final UdpMessageCodec codec = new UdpMessageCodec();

    @Test
    public void exactAndWildcardSubscribersFollowTheSameIncident() throws Exception {
        Path stateFile = folder.getRoot().toPath().resolve("state.txt");

        //port 0 lets the operating system choose free ports for this test
        try (ExecutorService runner = Executors.newSingleThreadExecutor();
             CenrsServer server = new CenrsServer(0, 0, stateFile);
             DatagramSocket publisher = client(server.udpPort());
             DatagramSocket exact = client(server.udpPort());
             DatagramSocket wildcard = client(server.udpPort())) {

            Future<?> serverTask = runner.submit(() -> {
                server.run();
                return null;
            });

            try {
                register(publisher, "Publisher", "PUBLISHER");
                register(exact, "Exact", "SUBSCRIBER");
                register(wildcard, "Wildcard", "BOTH");

                assertEquals(ControlMessage.of(MessageType.SUBSCRIBED, "2"),
                        request(exact, "SUBSCRIBE|2|HALL|FIRE"));
                assertEquals(ControlMessage.of(MessageType.SUBSCRIBED, "2"),
                        request(wildcard, "SUBSCRIBE|2|ALL|ALL"));

                //use the id assigned by the server for the rest of the test
                ControlMessage accepted = request(publisher,
                        "PUBLISH_ALERT|2|FIRE|HALL|WARNING|Hall inspection|Check the hall|NONE");
                assertEquals(MessageType.ALERT_ACCEPTED, accepted.type());
                assertEquals("2", accepted.field(0));
                String incidentId = accepted.field(1);

                expectNotification(exact, MessageType.ALERT, incidentId, "1");
                expectNotification(wildcard, MessageType.ALERT, incidentId, "1");

                assertEquals(ControlMessage.of(MessageType.STATUS_RECORDED, "3"),
                        request(exact, "STATUS_REPORT|3|" + incidentId + "|Exact|SAFE"));

                assertEquals(ControlMessage.of(MessageType.ALERT_UPDATED, "3", incidentId, "2"),
                        request(publisher, "UPDATE_ALERT|3|" + incidentId
                                + "|WARNING|Hall update|Inspection almost complete"));

                expectNotification(exact, MessageType.ALERT_UPDATE, incidentId, "2");
                expectNotification(wildcard, MessageType.ALERT_UPDATE, incidentId, "2");

                assertEquals(ControlMessage.of(MessageType.ALERT_CLOSED, "4", incidentId),
                        request(publisher, "CLOSE_ALERT|4|" + incidentId + "|Inspection complete"));

                //each subscriber acknowledges its own all-clear notification
                acknowledgeClosure(exact, "Exact", incidentId);
                acknowledgeClosure(wildcard, "Wildcard", incidentId);

                //the publisher name is already taken while this registration is active
                int port = publisher.getLocalPort();
                String profile = "|Publisher|PUBLISHER|127.0.0.1|" + port + "|" + port;
                ControlMessage duplicate = request(publisher, "REGISTER|5" + profile);
                assertEquals(ControlMessage.of(MessageType.REGISTER_DENIED, "5", "Name already exists"),
                        duplicate);

                //deregister has no reply, so check when the server accepts the name again
                send(publisher, "DE-REGISTER|6|Publisher");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                int rq = 7;
                while (true) {
                    String number = Integer.toString(rq++);
                    ControlMessage reply = request(publisher, "REGISTER|" + number + profile);
                    assertEquals(number, reply.field(0));
                    if (reply.type() == MessageType.REGISTERED) {
                        break;
                    }

                    //a worker can process this request before it processes deregistration
                    assertEquals(ControlMessage.of(MessageType.REGISTER_DENIED, number, "Name already exists"),
                            reply);
                    if (System.nanoTime() >= deadline) {
                        throw new AssertionError("Publisher name was still taken after deregistration");
                    }
                    Thread.sleep(20);
                }
            } finally {
                //closing the server wakes its receive loop before we wait for it
                server.close();
                serverTask.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    public void closureReachesFormerAndCurrentSubscribers() throws Exception {
        Path stateFile = folder.getRoot().toPath().resolve("recipients.txt");

        try (ExecutorService runner = Executors.newSingleThreadExecutor();
             CenrsServer server = new CenrsServer(0, 0, stateFile);
             DatagramSocket publisher = client(server.udpPort());
             DatagramSocket former = client(server.udpPort());
             DatagramSocket current = client(server.udpPort())) {

            Future<?> serverTask = runner.submit(() -> {
                server.run();
                return null;
            });

            try {
                register(publisher, "Owner", "PUBLISHER");
                register(former, "Former", "SUBSCRIBER");
                register(current, "Current", "SUBSCRIBER");

                //a publisher without the subscriber role cannot subscribe
                ControlMessage denied = request(publisher, "SUBSCRIBE|2|HALL|FIRE");
                assertEquals(MessageType.SUBSCRIPTION_DENIED, denied.type());
                assertEquals("2", denied.field(0));

                assertEquals(ControlMessage.of(MessageType.SUBSCRIBED, "2"),
                        request(former, "SUBSCRIBE|2|HALL|FIRE"));

                ControlMessage accepted = request(publisher,
                        "PUBLISH_ALERT|3|FIRE|HALL|WARNING|Inspection|Check the hall|NONE");
                assertEquals(MessageType.ALERT_ACCEPTED, accepted.type());
                String incidentId = accepted.field(1);
                expectNotification(former, MessageType.ALERT, incidentId, "1");

                //a subscriber cannot close the publisher's incident
                ControlMessage deniedClose = request(former,
                        "CLOSE_ALERT|3|" + incidentId + "|Not the owner");
                assertEquals(MessageType.ALERT_DENIED, deniedClose.type());
                assertEquals("3", deniedClose.field(0));

                //unsubscribe has no reply, so confirm the saved subscription actually disappears
                String subscription = "SUBSCRIPTION|Former|HALL|FIRE";
                org.junit.Assert.assertTrue(
                        java.nio.file.Files.readAllLines(stateFile).contains(subscription));
                send(former, "UNSUBSCRIBE|4|HALL|FIRE");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (java.nio.file.Files.readAllLines(stateFile).contains(subscription)) {
                    if (System.nanoTime() >= deadline) {
                        throw new AssertionError("Former was still subscribed before closure");
                    }
                    Thread.sleep(20);
                }

                //current joins after publication and never received the original alert
                assertEquals(ControlMessage.of(MessageType.SUBSCRIBED, "2"),
                        request(current, "SUBSCRIBE|2|HALL|FIRE"));

                assertEquals(ControlMessage.of(MessageType.ALERT_CLOSED, "4", incidentId),
                        request(publisher, "CLOSE_ALERT|4|" + incidentId + "|Inspection complete"));

                //there was no update in this scenario, so closing creates version 2
                for (DatagramSocket recipient : new DatagramSocket[]{former, current}) {
                    ControlMessage clear = expectNotification(
                            recipient, MessageType.ALL_CLEAR, incidentId, "2");
                    assertEquals("Inspection complete", clear.field(3));
                    String name = recipient == former ? "Former" : "Current";
                    send(recipient, "ALERT_ACK|" + clear.field(0) + "|" + incidentId + "|2|" + name);
                }
            } finally {
                server.close();
                serverTask.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    public void criticalDeliveryExhaustsThreeAttempts() throws Exception {
        Path stateFile = folder.getRoot().toPath().resolve("delivery.txt");
        java.time.Duration ackTimeout = java.time.Duration.ofSeconds(1);

        try (ExecutorService runner = Executors.newSingleThreadExecutor();
             CenrsServer server = new CenrsServer(0, 0, stateFile,
                     new LoggingIncidentEventSink(), ackTimeout);
             DatagramSocket publisher = client(server.udpPort());
             DatagramSocket subscriber = client(server.udpPort());
             DatagramSocket observer = client(server.udpPort())) {

            Future<?> serverTask = runner.submit(() -> {
                server.run();
                return null;
            });

            try {
                register(publisher, "Owner", "PUBLISHER");
                register(subscriber, "Receiver", "SUBSCRIBER");
                assertEquals(ControlMessage.of(MessageType.SUBSCRIBED, "2"),
                        request(subscriber, "SUBSCRIBE|2|HALL|FIRE"));

                ControlMessage accepted = request(publisher,
                        "PUBLISH_ALERT|2|FIRE|HALL|CRITICAL|Fire alarm|Evacuate|NONE");
                assertEquals(MessageType.ALERT_ACCEPTED, accepted.type());
                String id = accepted.field(1);

                //the socket sees every transmission so the test can count even the dropped one
                ControlMessage first = expectNotification(subscriber, MessageType.ALERT, id, "1");
                assertEquals("CRITICAL", first.field(5));
                String wire = new String(codec.encode(first), StandardCharsets.UTF_8);
                var dropFirst = new com.cenrs.harness.DropFirstFrame(wire);
                org.junit.Assert.assertTrue("first alert should be dropped", dropFirst.shouldDrop(wire));

                //register a separate client while the original delivery is waiting for an ack
                register(observer, "Observer", "SUBSCRIBER");
                String delivery = "DELIVERY|" + first.field(0) + "|" + id + "|1|Receiver|";
                org.junit.Assert.assertTrue("delivery should still be pending after registration",
                        java.nio.file.Files.readAllLines(stateFile).stream()
                                .anyMatch(line -> line.startsWith(delivery + "PENDING|")));

                var displayed = new java.util.ArrayList<ControlMessage>();
                var droppedAcks = new java.util.ArrayList<ControlMessage>();
                var notifications = new com.cenrs.client.notification.ClientNotificationService(
                        "Receiver",
                        (destination, bytes) -> {
                            //capture every outgoing ack here to simulate loss on the return path
                            try {
                                droppedAcks.add(codec.decode(bytes));
                            } catch (com.cenrs.protocol.ProtocolException invalidAck) {
                                throw new java.io.IOException("Invalid ACK from subscriber", invalidAck);
                            }
                        },
                        codec, displayed::add
                );
                InetSocketAddress address = new InetSocketAddress("127.0.0.1", server.udpPort());

                for (int attempt = 2; attempt <= 3; attempt++) {
                    ControlMessage retry = receive(subscriber);
                    assertEquals("retry must repeat the original alert", first, retry);
                    String retryWire = new String(codec.encode(retry), StandardCharsets.UTF_8);
                    org.junit.Assert.assertFalse("only the first alert should be dropped",
                            dropFirst.shouldDrop(retryWire));
                    notifications.handleNotification(retry, address);
                }

                ControlMessage expectedAck = ControlMessage.of(
                        MessageType.ALERT_ACK, first.field(0), id, "1", "Receiver");
                assertEquals(java.util.List.of(expectedAck, expectedAck), droppedAcks);
                assertEquals(java.util.List.of(first), displayed);

                //wait for the server's periodic snapshot to record the final delivery outcome
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                String exhausted = delivery + "UNCONFIRMED|3|";
                while (java.nio.file.Files.readAllLines(stateFile).stream()
                        .noneMatch(line -> line.startsWith(exhausted))) {
                    if (System.nanoTime() >= deadline) {
                        throw new AssertionError("Missing delivery record: " + exhausted);
                    }
                    Thread.sleep(50);
                }

                //a fourth transmission would already be queued or arrive within another retry interval
                subscriber.setSoTimeout((int) ackTimeout.toMillis() + 250);
                try {
                    ControlMessage extra = receive(subscriber);
                    org.junit.Assert.fail("Unexpected fourth transmission: " + extra);
                } catch (java.net.SocketTimeoutException expected) {
                    //the sender stopped after the third transmission
                }
            } finally {
                server.close();
                serverTask.get(5, TimeUnit.SECONDS);
            }
        }
    }

    private DatagramSocket client(int serverPort) throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        DatagramSocket socket = new DatagramSocket(0, loopback);
        socket.connect(new InetSocketAddress(loopback, serverPort));
        socket.setSoTimeout(5_000);
        return socket;
    }

    private void register(DatagramSocket socket, String name, String role) throws Exception {
        //this UDP test never opens a peer TCP connection
        int port = socket.getLocalPort();
        ControlMessage reply = request(socket,
                "REGISTER|1|" + name + "|" + role + "|127.0.0.1|" + port + "|" + port);
        assertEquals(MessageType.REGISTERED, reply.type());
        assertEquals("1", reply.field(0));
    }

    private ControlMessage expectNotification(
            DatagramSocket socket, MessageType type, String incidentId, String version
    ) throws Exception {
        ControlMessage notification = receive(socket);
        assertEquals(type, notification.type());
        assertEquals(incidentId, notification.field(1));
        assertEquals(version, notification.field(2));
        return notification;
    }

    private void acknowledgeClosure(
            DatagramSocket socket, String name, String incidentId
    ) throws Exception {
        ControlMessage closure = expectNotification(socket, MessageType.ALL_CLEAR, incidentId, "3");
        send(socket, "ALERT_ACK|" + closure.field(0) + "|" + incidentId + "|3|" + name);
    }

    private ControlMessage request(DatagramSocket socket, String frame) throws Exception {
        send(socket, frame);
        return receive(socket);
    }

    private void send(DatagramSocket socket, String frame) throws Exception {
        byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
        socket.send(new DatagramPacket(bytes, bytes.length));
    }

    private ControlMessage receive(DatagramSocket socket) throws Exception {
        DatagramPacket packet = new DatagramPacket(new byte[4097], 4097);
        socket.receive(packet);
        return codec.decode(Arrays.copyOf(packet.getData(), packet.getLength()));
    }
}