package com.cenrs.client.runtime;

import com.cenrs.client.control.ClientCommandController;
import com.cenrs.client.control.ClientControlState;
import com.cenrs.client.files.download.AttachmentDownloader;
import com.cenrs.client.files.download.AttachmentInfo;
import com.cenrs.client.files.server.LocalFileCatalog;
import com.cenrs.client.files.server.PublisherAttachmentServer;
import com.cenrs.client.notification.ClientNotificationService;
import com.cenrs.client.sync.ClientIncidentState;
import com.cenrs.contract.ClientProfile;
import com.cenrs.contract.ClientRole;
import com.cenrs.network.UdpTransport;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.ProtocolException;
import com.cenrs.protocol.UdpMessageCodec;
import com.cenrs.client.files.AttachmentFiles;
import com.cenrs.contract.AlertCategory;
import com.cenrs.contract.CampusLocation;
import com.cenrs.contract.Severity;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.nio.file.Files;

public final class ClientRuntime implements AutoCloseable {
    private final ClientControlState state = new ClientControlState();
    private final UdpMessageCodec codec = new UdpMessageCodec();
    private final DatagramSocket socket;
    private final UdpTransport transport;
    private final ClientCommandController commands;
    private final Thread receiver;

    private final int localTcpPort;

    //changed for issue 25 bcuz the next registration needs its own attachment catalog
    //private final LocalFileCatalog publishedFiles = new LocalFileCatalog();
    private LocalFileCatalog publishedFiles = new LocalFileCatalog();
    private PublisherAttachmentServer publisherServer;

    //file transfers run separately so the receiver can keep handling alerts
    private final ExecutorService downloads = Executors.newVirtualThreadPerTaskExecutor();

    //only the receiver thread uses these fields
    private ClientProfile notificationProfile;
    private ClientNotificationService notifications;

    public ClientRuntime(InetSocketAddress server, int localUdpPort,
                         int localTcpPort, String advertisedIp) throws SocketException {
        this.localTcpPort = localTcpPort;
        socket = new DatagramSocket(localUdpPort);

        try {
            //commands and acknowledgements share the same UDP socket
            transport = new UdpTransport(socket);
            commands = new ClientCommandController(
                    server, advertisedIp, socket.getLocalPort(), localTcpPort,
                    transport, codec, state, Duration.ofSeconds(3)
            );

            receiver = Thread.ofVirtual().name("cenrs-client-receiver").start(
                    () -> ClientMessageRouter.receiveLoop(
                            socket, server, codec, commands, this::notificationHandler
                    )
            );
        } catch (RuntimeException | Error failure) {
            socket.close();
            downloads.close();
            throw failure;
        }
    }

    //changed for issue 25 bcuz deregister must finish releasing the listener before register starts
    //public ControlMessage register(String name, ClientRole role)
    public synchronized ControlMessage register(String name, ClientRole role)
            throws IOException, ProtocolException, InterruptedException, ExecutionException {
        if (state.profile().isPresent()) {
            ClientProfile current = state.profile().get();

            //added for the demo: same name and role = register again after a server restart
            //(the server answers REGISTER_DENIED if this name is still active)
            if (current.name().equals(name) && current.role() == role) {
                return commands.registerAgain().get();
            }

            throw new IllegalStateException("Client is already registered as "
                    + current.name() + "; deregister first");
        }

        if (!role.canPublish()) {
            return commands.register(name, role).get();
        }

        //start listening before advertising the publisher's TCP port
        var listener = new PublisherAttachmentServer(name, localTcpPort, publishedFiles);

        try {
            listener.start();
            ControlMessage reply = commands.register(name, role).get();

            if (reply.type() == MessageType.REGISTERED) {
                publisherServer = listener;
            }

            return reply;
        } finally {
            //release the port if registration failed or was denied
            if (publisherServer != listener) {
                listener.close();
            }
        }
    }

    //added for issue 25 so the client can deregister and register again from the same prompt
    public synchronized ControlMessage deregister() throws IOException, ProtocolException {
        //send first bcuz a failed send leaves the current registration in place
        ControlMessage request = commands.deregister();

        if (publisherServer != null) {
            publisherServer.close();
            publisherServer = null;
        }

        //the next registration starts with an empty catalog even if it uses the same name
        publishedFiles = new LocalFileCatalog();
        return request;
    }

    private ClientNotificationService notificationHandler() {
        ClientProfile current = state.profile().orElse(null);

        if (current == notificationProfile) {
            return notifications;
        }

        notificationProfile = current;
        notifications = null;

        if (current != null && current.role().canSubscribe()) {
            //use the same incident history that attachment discovery reads
            ClientIncidentState incidents = state.receivedIncidents();
            notifications = new ClientNotificationService(
                    current.name(), transport, codec,
                    alert -> handleNotification(alert, incidents)
            );
        }

        return notifications;
    }

    private void handleNotification(
        ControlMessage notification,
        ClientIncidentState incidents) {
    try {
        incidents.applyNotification(notification);
    } catch (ProtocolException failure) {
        System.err.println(
                "Could not store notification: "
                        + failure.getMessage()
        );
    }

    System.out.println("[ALERT] " + notification.fields());
}


    //changed for issue 25 so publish takes the profile and catalog from the same registration
    //public CompletableFuture<ControlMessage> publish(
    public synchronized CompletableFuture<ControlMessage> publish(
            AlertCategory category,
            CampusLocation location,
            Severity severity,
            String title,
            String description,
            Path attachment
    ) throws IOException, ProtocolException {
        ClientProfile publisher = state.profile().orElseThrow(
                () -> new IllegalStateException("Client is not registered")
        );

        if (!publisher.role().canPublish()) {
            throw new IllegalStateException("Current role cannot publish");
        }

        if (attachment == null) {
            return commands.publish(category, location, severity, title, description, "NONE");
        }

        Path source = attachment.toAbsolutePath().normalize();
        if (!Files.isRegularFile(source) || !Files.isReadable(source)) {
            throw new IOException("Cannot read attachment: " + source);
        }

        //send only the filename and keep the full path on the publisher's machine
        String fileName = AttachmentFiles.requireSafeFileName(source.getFileName().toString());
        if ("NONE".equals(fileName)) {
            throw new IllegalArgumentException("NONE is reserved for alerts without an attachment");
        }

        //added for issue 25 bcuz the publish reply can arrive after deregistration
        LocalFileCatalog registrationFiles = publishedFiles;

        return commands.publish(category, location, severity, title, description, fileName)
                .thenApply(reply -> {
                    if (reply.type() == MessageType.ALERT_ACCEPTED) {
                        //the server assigns the incident id when it accepts the alert
                        String incidentId = reply.field(1);

                        //changed for issue 25 bcuz a late reply belongs to the original catalog
                        //publishedFiles.add(publisher.name(), incidentId, fileName, source);
                        registrationFiles.add(publisher.name(), incidentId, fileName, source);
                    }
                    return reply;
                });
    }

    public CompletableFuture<Path> downloadAttachment(
            String incidentId,
            String fileName,
            Path downloadDirectory
    ) throws IOException, ProtocolException {
        ClientProfile subscriber = state.profile().orElseThrow(
                () -> new IllegalStateException("Client is not registered")
        );

        return commands.discoverAttachment(incidentId, fileName)
                .thenApplyAsync(reply -> {
                    if (reply.type() == MessageType.ATTACH_DENIED) {
                        throw new IllegalStateException(
                                "Attachment request denied: " + reply.field(2)
                        );
                    }

                    //each download uses the endpoint from its own reply
                    AttachmentInfo info = new AttachmentInfo(
                            reply.field(0),
                            reply.field(1),
                            reply.field(2),
                            reply.field(3),
                            Integer.parseInt(reply.field(4)),
                            reply.field(5)
                    );

                    AttachmentDownloader downloader = new AttachmentDownloader(
                            subscriber.name(), downloadDirectory
                    );

                    try {
                        return downloader.download(info);
                    } catch (IOException failure) {
                        throw new CompletionException(failure);
                    }
                }, downloads);
    }

    public ClientCommandController commands() {
        return commands;
    }

    public ClientControlState state() {
        return state;
    }

    public int localUdpPort() {
        return socket.getLocalPort();
    }

    @Override
    //changed for issue 25 so shutdown waits for any registration change before closing the listener
    //public void close() {
    public synchronized void close() {
        //closing the socket wakes the receiver so it can exit
        socket.close();

        try {
            receiver.join();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }

        if (publisherServer != null) {
            publisherServer.close();
        }

        downloads.close();
    }
}