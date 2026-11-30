package com.cenrs.integration;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.cenrs.client.files.AttachmentMessageIO;
import com.cenrs.client.files.Sha256;
import com.cenrs.client.files.download.AttachmentDownloader;
import com.cenrs.client.files.download.AttachmentInfo;
import com.cenrs.client.files.server.LocalFileCatalog;
import com.cenrs.client.files.server.PublisherAttachmentServer;
import com.cenrs.client.runtime.ClientRuntime;
import com.cenrs.client.sync.ActiveAlertSyncClient;
import com.cenrs.client.sync.ClientIncidentState;
import com.cenrs.client.sync.KnownIncident;
import com.cenrs.contract.AlertCategory;
import com.cenrs.contract.CampusLocation;
import com.cenrs.contract.ClientRole;
import com.cenrs.contract.IncidentStatus;
import com.cenrs.contract.Severity;
import com.cenrs.contract.port.FileCatalogPort;
import com.cenrs.harness.TcpAttachmentFixture;
import com.cenrs.protocol.ControlMessage;
import com.cenrs.protocol.MessageType;
import com.cenrs.protocol.UdpMessageCodec;
import com.cenrs.server.runtime.CenrsServer;

import java.io.IOException;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Issue 28: real discovery, publisher transfers, client downloads and TCP sync. */
public class TcpServicesE2ETest
{
    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static final String HOST = "127.0.0.1";
    private static final String FILE = "floor plan.pdf";
    private static final int WAIT_SECONDS = 8;
    private final List<AutoCloseable> resources = new ArrayList<>();
    private final AtomicLong numbers = new AtomicLong(1);
    private final UdpMessageCodec codec = new UdpMessageCodec();
    private CenrsServer server;
    private Path stateFile;

    @Before
    public void setUp() throws Exception
    {
        stateFile = folder.newFolder("server-data").toPath().resolve("state.txt");
        server = new CenrsServer(0, 0, stateFile);
        CompletableFuture<Void> stopped = new CompletableFuture<>();
        Thread runner = Thread.ofVirtual().start(() ->
        {
            try
            {
                server.run();
                stopped.complete(null);
            }
            catch (Throwable failure)
            {
                stopped.completeExceptionally(failure);
            }
        });
        resources.add(() ->
        {
            server.close();
            runner.join(3_000);
            assertFalse("Server runner must stop", runner.isAlive());
            stopped.get(3, TimeUnit.SECONDS);
        });
    }

    @After
    public void tearDown() throws Exception
    {
        // Close every resource even if another resource fails to shut down.
        Exception failure = null;
        for (int index = resources.size() - 1; index >= 0; index--)
        {
            try
            {
                resources.get(index).close();
            }
            catch (Exception problem)
            {
                if (failure == null)
                {
                    failure = problem;
                }
                else
                {
                    failure.addSuppressed(problem);
                }
            }
        }
        if (failure != null)
        {
            throw failure;
        }
    }

    @Test(timeout = 30_000)
    public void concurrentSubscribersReceiveIdenticalFilesWhileUdpRemainsResponsive() throws Exception
    {
        byte[] expected = "E2E_TCP_PRIVATE_ATTACHMENT_BYTES_".repeat(8192)
                .getBytes(StandardCharsets.UTF_8);
        Path source = folder.newFile(FILE).toPath();
        Files.write(source, expected);
        GatedCatalog catalog = new GatedCatalog();
        PublisherAttachmentServer publisher = publisher(catalog);
        Peer owner = peer("Security", "PUBLISHER", publisher.localPort());
        String incidentId = publish(owner, "HALL", "FIRE", FILE);
        catalog.add("Security", incidentId, FILE, source);
        ClientRuntime alice = subscriber("Alice", CampusLocation.HALL, AlertCategory.FIRE);
        ClientRuntime bob = subscriber("Bob", CampusLocation.ALL, AlertCategory.FIRE);
        synchronize(alice);
        synchronize(bob);
        Path aliceDirectory = folder.newFolder("alice-downloads").toPath();
        Path bobDirectory = folder.newFolder("bob-downloads").toPath();

        CompletableFuture<Path> aliceDownload = alice.downloadAttachment(incidentId, FILE, aliceDirectory);
        CompletableFuture<Path> bobDownload = bob.downloadAttachment(incidentId, FILE, bobDirectory);
        try
        {
            // Both real publisher workers must enter before either is released.
            assertTrue("Publisher must handle both subscribers concurrently",
                    catalog.entered.await(WAIT_SECONDS, TimeUnit.SECONDS));
            assertFalse("Alice must still be waiting for her file", aliceDownload.isDone());
            assertFalse("Bob must still be waiting for his file", bobDownload.isDone());

            // A complete registration must succeed while both transfers are pending.
            Peer probe = peer("Probe", "SUBSCRIBER", 6001);
            assertNotNull("UDP registration must remain responsive", probe);
        }
        finally
        {
            catalog.release.countDown();
        }

        Path first = aliceDownload.get(WAIT_SECONDS, TimeUnit.SECONDS);
        Path second = bobDownload.get(WAIT_SECONDS, TimeUnit.SECONDS);
        // Verify both subscribers received the publisher's exact bytes and checksum.
        assertArrayEquals(expected, Files.readAllBytes(first));
        assertArrayEquals(expected, Files.readAllBytes(second));
        assertEquals(Sha256.checksum(source), Sha256.checksum(first));
        assertEquals(Sha256.checksum(source), Sha256.checksum(second));
        assertClean(aliceDirectory);
        assertClean(bobDirectory);

        // The server snapshot contains attachment metadata, not the private file body.
        String snapshot = Files.readString(stateFile);
        assertTrue("Snapshot must retain the attachment name", snapshot.contains(FILE));
        assertFalse("Attachment contents must not enter the snapshot",
                snapshot.contains("E2E_TCP_PRIVATE_ATTACHMENT_BYTES_"));
        try (var files = Files.list(stateFile.getParent()))
        {
            assertEquals("Server storage must contain only its state snapshot", List.of(stateFile), files.toList());
        }
        evidence("concurrent downloads: identical bytes, UDP responsive, metadata-only snapshot");
    }

    @Test(timeout = 25_000)
    public void discoveredAttachmentDownloadsWithoutEmergencyServer() throws Exception
    {
        LocalFileCatalog catalog = new LocalFileCatalog();
        PublisherAttachmentServer publisher = publisher(catalog);
        Peer owner = peer("Security", "PUBLISHER", publisher.localPort());
        String incidentId = publish(owner, "HALL", "FIRE", FILE);
        Path source = folder.newFile(FILE).toPath();
        byte[] expected = new byte[] {0, 1, 2, 10, 13, 124, (byte) 255};
        Files.write(source, expected);
        catalog.add("Security", incidentId, FILE, source);
        ClientRuntime alice = subscriber("Alice", CampusLocation.HALL, AlertCategory.FIRE);
        synchronize(alice);
        ControlMessage reply = alice.commands().discoverAttachment(incidentId, FILE)
                .get(WAIT_SECONDS, TimeUnit.SECONDS);
        AttachmentInfo info = attachmentInfo(reply);

        // Verify discovery points to the actual publisher TCP port, not the server.
        assertEquals(publisher.localPort(), info.tcpPort());
        assertTrue("Publisher and sync listeners must be distinct", info.tcpPort() != server.tcpPort());
        server.close();
        Path destination = folder.newFolder("direct-download").toPath();
        Path downloaded = new AttachmentDownloader("Alice", destination).download(info);

        // Once discovery is complete, the emergency server is not in the data path.
        assertArrayEquals(expected, Files.readAllBytes(downloaded));
        assertClean(destination);
        evidence("direct publisher transfer succeeds after emergency server shutdown");
    }

    @Test(timeout = 25_000)
    public void checksumFailuresExhaustThreeAttemptsAndLeaveNoFile() throws Exception
    {
        verifyFaults(List.of("corrupt", "corrupt", "corrupt"), "Checksum mismatch", false);
    }

    @Test(timeout = 25_000)
    public void truncatedTransfersExhaustThreeAttemptsAndLeaveNoFile() throws Exception
    {
        verifyFaults(List.of("truncated", "truncated", "truncated"), "File_Size", false);
    }

    @Test(timeout = 25_000)
    public void retryStartsFreshConnectionsAndSucceedsOnThirdAttempt() throws Exception
    {
        verifyFaults(List.of("truncated", "corrupt", "valid"), null, true);
    }

    @Test(timeout = 25_000)
    public void unavailableDiscoveredPublisherFailsWithoutPublishingAFile() throws Exception
    {
        // Reserve a TCP endpoint without listening, avoiding reuse of a released port.
        Socket unavailable = new Socket();
        unavailable.bind(new InetSocketAddress(HOST, 0));
        resources.add(unavailable);
        Peer owner = peer("Security", "PUBLISHER", unavailable.getLocalPort());
        String incidentId = publish(owner, "HALL", "FIRE", FILE);
        ClientRuntime alice = subscriber("Alice", CampusLocation.HALL, AlertCategory.FIRE);
        synchronize(alice);
        Path downloads = folder.newFolder("unavailable-download").toPath();

        AttachmentInfo info = attachmentInfo(alice.commands().discoverAttachment(incidentId, FILE)
                .get(WAIT_SECONDS, TimeUnit.SECONDS));
        IOException failure;
        try
        {
            // Keep the default attempt count but bound OS-dependent connection waits.
            new AttachmentDownloader("Alice", downloads, 200, 500,
                    AttachmentDownloader.DEFAULT_MAX_ATTEMPTS).download(info);
            throw new AssertionError("Unavailable publisher must not produce a file");
        }
        catch (IOException expected)
        {
            failure = expected;
        }

        // Verify the discovered but unavailable endpoint follows the three-attempt policy.
        assertTrue(failureText(failure), failureText(failure).contains("after 3 attempts"));
        assertTrue("Failure must be a connection refusal or connect timeout",
                hasCause(failure, ConnectException.class) || hasCause(failure, SocketTimeoutException.class));
        assertNoFile(downloads);
        evidence("unavailable discovered publisher: refusal/timeout, three-attempt failure, no output");
    }

    @Test(timeout = 25_000)
    public void wrongDiscoveryNameAndMissingPublisherFileAreRejected() throws Exception
    {
        // Publish metadata without placing the file in the publisher's catalog.
        PublisherAttachmentServer publisher = publisher(new LocalFileCatalog());
        Peer owner = peer("Security", "PUBLISHER", publisher.localPort());
        String incidentId = publish(owner, "HALL", "FIRE", FILE);
        Peer requester = peer("Requester", "SUBSCRIBER", 6001);
        ControlMessage denied = requester.request(message(
                MessageType.ATTACH_REQ, incidentId, "wrong.pdf"));

        // Verify the server refuses a filename unrelated to this incident.
        assertEquals(MessageType.ATTACH_DENIED, denied.type());
        assertEquals(incidentId, denied.field(1));
        ClientRuntime alice = subscriber("Alice", CampusLocation.HALL, AlertCategory.FIRE);
        synchronize(alice);
        Path downloads = folder.newFolder("missing-download").toPath();
        Throwable failure = downloadFailure(alice.downloadAttachment(incidentId, FILE, downloads));

        // The real publisher rejects its absent file; the subscriber must not accept it.
        assertTrue(failureText(failure), failureText(failure).contains("Attachment unavailable"));
        assertTrue(failureText(failure), failureText(failure).contains("after 3 attempts"));
        assertNoFile(downloads);
        evidence("wrong discovery filename denied; absent publisher file rejected with no output");
    }

    @Test(timeout = 20_000)
    public void lateJoinSyncReturnsZeroAndOnlyMatchingActiveIncidents() throws Exception
    {
        Peer owner = peer("Security", "PUBLISHER", 6001);
        String first = publish(owner, "HALL", "FIRE", FILE);
        String second = publish(owner, "EV", "FIRE", "NONE");
        publish(owner, "HALL", "WEATHER", "NONE");
        String closed = publish(owner, "HALL", "FIRE", "NONE");
        assertEquals(MessageType.ALERT_CLOSED, owner.request(message(
                MessageType.CLOSE_ALERT, closed, "Resolved")).type());
        assertEquals(MessageType.ALERT_UPDATED, owner.request(message(
                MessageType.UPDATE_ALERT, first, "WARNING", "Fire controlled", "Remain outside")).type());

        // Both clients join after publication, so state must come from TCP sync.
        ClientRuntime empty = subscriber("Empty", CampusLocation.JMSB, AlertCategory.POWER);
        ClientRuntime late = subscriber("Late", CampusLocation.ALL, AlertCategory.FIRE);
        assertTrue("Late client must not already have received historical UDP alerts",
                late.state().receivedIncidents().activeIncidents().isEmpty());
        assertTrue("No matching subscriptions must produce a zero-record response",
                synchronize(empty).isEmpty());
        List<KnownIncident> active = synchronize(late);

        // Verify exact count and IDs exclude the unrelated category and closed incident.
        assertEquals(2, active.size());
        assertEquals(Set.of(first, second), ids(active));
        KnownIncident recovered = late.state().receivedIncidents().find(first).orElseThrow();
        // Verify the TCP record reconstructs all required current incident fields.
        assertEquals(2L, recovered.version());
        assertEquals(AlertCategory.FIRE, recovered.category());
        assertEquals(CampusLocation.HALL, recovered.location());
        assertEquals(Severity.WARNING, recovered.severity());
        assertEquals(IncidentStatus.ACTIVE, recovered.status());
        assertEquals("Fire controlled", recovered.title());
        assertEquals("Remain outside", recovered.description());
        assertEquals(FILE, recovered.attachment());
        evidence("late-join sync: zero and two matching records, updated fields, closed/unmatched excluded");
    }

    @Test(timeout = 20_000)
    public void tcpResynchronizationRecoversChangesMissedWhileUdpWasNotRead() throws Exception
    {
        Peer owner = peer("Security", "PUBLISHER", 6001);
        Peer offline = peer("Offline", "SUBSCRIBER", 6001);
        assertEquals(MessageType.SUBSCRIBED, offline.request(message(
                MessageType.SUBSCRIBE, "ALL", "FIRE")).type());
        String first = publish(owner, "HALL", "FIRE", FILE);
        String closed = publish(owner, "EV", "FIRE", "NONE");
        ClientIncidentState local = new ClientIncidentState();
        ActiveAlertSyncClient sync = syncClient();
        local.reconcile(sync.fetchActive("Offline"));

        // Leave this client's UDP packets unread to simulate missed notifications.
        assertEquals(MessageType.ALERT_UPDATED, owner.request(message(
                MessageType.UPDATE_ALERT, first, "WARNING", "Updated while away", "Use other exit")).type());
        assertEquals(MessageType.ALERT_CLOSED, owner.request(message(
                MessageType.CLOSE_ALERT, closed, "Resolved while away")).type());
        String added = publish(owner, "LOYOLA", "FIRE", "NONE");
        // Verify the client still has stale local data before synchronizing again.
        assertEquals(1L, local.find(first).orElseThrow().version());
        assertEquals(2, local.activeIncidents().size());

        local.reconcile(sync.fetchActive("Offline"));

        // Each fetch opens a fresh TCP connection and restores the matching active set.
        assertEquals(Set.of(first, added), ids(local.activeIncidents()));
        assertEquals(2L, local.find(first).orElseThrow().version());
        assertEquals("Updated while away", local.find(first).orElseThrow().title());
        assertTrue("Closed incident must leave the active state", local.find(closed).isEmpty());
        evidence("resync: missed UDP update, closure and new incident recovered on a fresh TCP connection");
    }

    private void verifyFaults(List<String> modes, String expectedReason, boolean succeeds) throws Exception
    {
        byte[] expected = "binary attachment\nwith | delimiters and spaces".getBytes(StandardCharsets.UTF_8);
        FaultPeer publisher = new FaultPeer(modes, expected);
        resources.add(publisher);
        Peer owner = peer("Security", "PUBLISHER", publisher.listener.getLocalPort());
        String incidentId = publish(owner, "HALL", "FIRE", FILE);
        ClientRuntime alice = subscriber("Alice", CampusLocation.HALL, AlertCategory.FIRE);
        synchronize(alice);
        Path downloads = folder.newFolder("fault-downloads").toPath();
        CompletableFuture<Path> download = alice.downloadAttachment(incidentId, FILE, downloads);
        if (succeeds)
        {
            Path file = download.get(WAIT_SECONDS, TimeUnit.SECONDS);
            // Verify a successful retry publishes only the complete verified file.
            assertArrayEquals(expected, Files.readAllBytes(file));
            assertClean(downloads);
        }
        else
        {
            Throwable failure = downloadFailure(download);
            // Verify the final error retains both the retry limit and underlying cause.
            assertTrue(failureText(failure), failureText(failure).contains("after 3 attempts"));
            assertTrue(failureText(failure), failureText(failure).contains(expectedReason));
            assertNoFile(downloads);
        }
        publisher.finished.get(WAIT_SECONDS, TimeUnit.SECONDS);
        // Verify exactly three new TCP connections reuse the discovery request identity.
        assertEquals(AttachmentDownloader.DEFAULT_MAX_ATTEMPTS, publisher.requests.size());
        ControlMessage first = publisher.requests.get(0);
        assertEquals(MessageType.GET_ATTACHMENT, first.type());
        assertEquals("Alice", first.field(1));
        assertEquals(incidentId, first.field(2));
        assertEquals(FILE, first.field(3));
        for (ControlMessage request : publisher.requests)
        {
            assertEquals(first, request);
        }
        // Verify the receiver reports each failure, then ATTACH_OK only for valid data.
        assertEquals(3, publisher.results.size());
        for (int index = 0; index < modes.size(); index++)
        {
            ControlMessage result = publisher.results.get(index);
            assertEquals(modes.get(index).equals("valid") ? MessageType.ATTACH_OK : MessageType.ATTACH_ERROR,
                    result.type());
            assertEquals(first.field(0), result.field(0));
            assertEquals(incidentId, result.field(1));
            assertEquals(FILE, result.field(2));
        }
        evidence("fault sequence " + modes + ": exactly three connections, correlated results, clean files");
    }

    private PublisherAttachmentServer publisher(FileCatalogPort catalog) throws Exception
    {
        PublisherAttachmentServer publisher = new PublisherAttachmentServer("Security", 0, catalog, 4, 5_000);
        resources.add(publisher);
        publisher.start();
        return publisher;
    }

    private ClientRuntime subscriber(String name, CampusLocation location, AlertCategory category) throws Exception
    {
        ClientRuntime client = new ClientRuntime(new InetSocketAddress(HOST, server.udpPort()), 0, 6001, HOST);
        resources.add(client);
        assertEquals(MessageType.REGISTERED, client.register(name, ClientRole.SUBSCRIBER).type());
        assertEquals(MessageType.SUBSCRIBED,
                client.commands().subscribe(location, category).get(WAIT_SECONDS, TimeUnit.SECONDS).type());
        return client;
    }

    private List<KnownIncident> synchronize(ClientRuntime client) throws Exception
    {
        List<KnownIncident> active = syncClient().fetchActive(client.state().profile().orElseThrow().name());
        client.state().receivedIncidents().reconcile(active);
        return active;
    }

    private ActiveAlertSyncClient syncClient()
    {
        return new ActiveAlertSyncClient(new InetSocketAddress(HOST, server.tcpPort()),
                numbers::getAndIncrement, 2_000, 3_000);
    }

    private Peer peer(String name, String role, int tcpPort) throws Exception
    {
        Peer peer = new Peer();
        resources.add(peer);
        assertEquals("Registration must succeed for " + name, MessageType.REGISTERED,
                peer.request(message(MessageType.REGISTER, name, role, HOST,
                        Integer.toString(peer.socket.getLocalPort()), Integer.toString(tcpPort))).type());
        return peer;
    }

    private String publish(Peer owner, String location, String category, String attachment) throws Exception
    {
        ControlMessage response = owner.request(message(MessageType.PUBLISH_ALERT,
                category, location, "INFO", "Campus incident", "Follow campus instructions", attachment));
        assertEquals(MessageType.ALERT_ACCEPTED, response.type());
        return response.field(1);
    }

    private ControlMessage message(MessageType type, String... fields)
    {
        List<String> values = new ArrayList<>();
        values.add(Long.toString(numbers.getAndIncrement()));
        values.addAll(List.of(fields));
        return new ControlMessage(type, values);
    }

    private AttachmentInfo attachmentInfo(ControlMessage reply)
    {
        assertEquals(MessageType.ATTACH_INFO, reply.type());
        return new AttachmentInfo(reply.field(0), reply.field(1), reply.field(2), reply.field(3),
                Integer.parseInt(reply.field(4)), reply.field(5));
    }

    private Set<String> ids(List<KnownIncident> incidents)
    {
        Set<String> ids = new HashSet<>();
        for (KnownIncident incident : incidents)
        {
            ids.add(incident.incidentId());
        }
        return ids;
    }

    private Throwable downloadFailure(CompletableFuture<Path> download) throws Exception
    {
        try
        {
            download.get(WAIT_SECONDS, TimeUnit.SECONDS);
            fail("Invalid or unavailable attachment must not be accepted");
            return null;
        }
        catch (ExecutionException expected)
        {
            return expected;
        }
    }

    private String failureText(Throwable failure)
    {
        StringBuilder text = new StringBuilder();
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
        {
            text.append(cause.getMessage()).append('\n');
        }
        return text.toString();
    }

    private boolean hasCause(Throwable failure, Class<? extends Throwable> type)
    {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
        {
            if (type.isInstance(cause))
            {
                return true;
            }
        }
        return false;
    }

    private void assertClean(Path downloads) throws Exception
    {
        try (var files = Files.list(downloads))
        {
            assertFalse("Temporary downloads must be removed",
                    files.anyMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private void assertNoFile(Path downloads) throws Exception
    {
        // Failed transfers must expose neither a completed file nor temporary remnants.
        assertFalse("Invalid attachment must not be published", Files.exists(downloads.resolve(FILE)));
        try (var files = Files.list(downloads))
        {
            assertEquals("Failed transfer directory must be empty", 0L, files.count());
        }
    }

    private void evidence(String result)
    {
        System.out.println("[E2E-TCP] " + result);
    }

    private final class Peer implements AutoCloseable
    {
        private final DatagramSocket socket = new DatagramSocket(0, InetAddress.getByName(HOST));

        private Peer() throws Exception
        {
            socket.setSoTimeout(3_000);
        }

        private ControlMessage request(ControlMessage request) throws Exception
        {
            byte[] bytes = codec.encode(request);
            socket.send(new DatagramPacket(bytes, bytes.length, new InetSocketAddress(HOST, server.udpPort())));
            DatagramPacket received = new DatagramPacket(new byte[4097], 4097);
            socket.receive(received);
            assertEquals("Reply must originate at the emergency server", server.udpPort(), received.getPort());
            ControlMessage reply = codec.decode(Arrays.copyOf(received.getData(), received.getLength()));
            assertEquals("Reply must correlate with its request", request.field(0), reply.field(0));
            return reply;
        }

        @Override
        public void close()
        {
            socket.close();
        }
    }

    /** Test-only gate proves two production publisher workers are active together. */
    private static final class GatedCatalog implements FileCatalogPort
    {
        private final LocalFileCatalog delegate = new LocalFileCatalog();
        private final CountDownLatch entered = new CountDownLatch(2);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void add(String publisher, String incident, String file, Path path)
        {
            delegate.add(publisher, incident, file, path);
        }

        @Override
        public Optional<Path> find(String publisher, String incident, String file)
        {
            entered.countDown();
            try
            {
                if (!release.await(WAIT_SECONDS, TimeUnit.SECONDS))
                {
                    throw new AssertionError("Test did not release publisher transfers");
                }
            }
            catch (InterruptedException interrupted)
            {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return delegate.find(publisher, incident, file);
        }

        @Override
        public void removeIncident(String incident)
        {
            delegate.removeIncident(incident);
        }
    }

    /** Uses issue 26 fixtures to corrupt/truncate real TCP transfers. */
    private static final class FaultPeer implements AutoCloseable
    {
        private final ServerSocket listener = new ServerSocket(0, 8, InetAddress.getByName(HOST));
        private final List<ControlMessage> requests = new CopyOnWriteArrayList<>();
        private final List<ControlMessage> results = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Void> finished = new CompletableFuture<>();
        private volatile Socket active;
        private final Thread runner;

        private FaultPeer(List<String> modes, byte[] file) throws Exception
        {
            listener.setSoTimeout(5_000);
            runner = Thread.ofVirtual().start(() ->
            {
                try
                {
                    AttachmentMessageIO io = new AttachmentMessageIO();
                    for (String mode : modes)
                    {
                        try (Socket connection = listener.accept())
                        {
                            active = connection;
                            connection.setSoTimeout(3_000);
                            ControlMessage request = io.read(connection.getInputStream());
                            requests.add(request);
                            if (mode.equals("truncated"))
                            {
                                TcpAttachmentFixture.writeTruncated(connection.getOutputStream(),
                                        request.field(0), request.field(2), request.field(3), file);
                                // Signal EOF while preserving the reverse path for ATTACH_ERROR.
                                connection.shutdownOutput();
                            }
                            else if (mode.equals("corrupt"))
                            {
                                TcpAttachmentFixture.writeCorrupted(connection.getOutputStream(),
                                        request.field(0), request.field(2), request.field(3), file);
                            }
                            else
                            {
                                String checksum = HexFormat.of().formatHex(
                                        java.security.MessageDigest.getInstance("SHA-256").digest(file));
                                io.write(connection.getOutputStream(), ControlMessage.of(MessageType.ATTACH_DATA,
                                        request.field(0), request.field(2), request.field(3),
                                        Integer.toString(file.length), checksum));
                                connection.getOutputStream().write(file);
                                connection.getOutputStream().flush();
                            }
                            results.add(io.read(connection.getInputStream()));
                        }
                    }
                    // There must not be a fourth connection after the default retry limit.
                    listener.setSoTimeout(300);
                    try (Socket unexpected = listener.accept())
                    {
                        throw new AssertionError("Downloader exceeded three connections");
                    }
                    catch (SocketTimeoutException expected)
                    {
                        finished.complete(null);
                    }
                }
                catch (Throwable failure)
                {
                    finished.completeExceptionally(failure);
                }
            });
        }

        @Override
        public void close() throws Exception
        {
            listener.close();
            Socket connection = active;
            if (connection != null)
            {
                connection.close();
            }
            runner.join(2_000);
            assertFalse("Fault peer must stop", runner.isAlive());
        }
    }
}
