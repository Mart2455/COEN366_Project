package com.cenrs.client.cli;

import com.cenrs.client.files.server.PublisherAttachmentServer;
import com.cenrs.client.runtime.ClientRuntime;
import com.cenrs.client.sync.ActiveAlertSyncClient;
import com.cenrs.contract.AlertCategory;
import com.cenrs.contract.CampusLocation;
import com.cenrs.contract.ClientRole;
//added for issue 25 so the report command uses the project's safety statuses
import com.cenrs.contract.SafetyStatus;
import com.cenrs.contract.Severity;
import com.cenrs.protocol.ControlMessage;
// This is to allow the client to have access to different messages
import com.cenrs.protocol.MessageType;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Scanner;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;

public final class ClientCli {
    private static final String COMMANDS =
            //disabled for issue 25 bcuz this list did not show update or close
            //"Commands: register, subscribe, unsubscribe, publish, download, sync, status, help, quit (or exit)";
            //disabled for issue 25 bcuz this list did not show report
            //"Commands: register, subscribe, unsubscribe, publish, update, close, download, sync, status, help, quit (or exit)";
            //disabled for issue 25 bcuz the old list did not show deregister
            //"Commands: register, subscribe, unsubscribe, publish, update, close, report, download, sync, status, help, quit (or exit)";
            //"Commands: register, deregister, subscribe, unsubscribe, publish, update, close, report, download, sync, status, help, quit (or exit)";
            // Added for issue 25 so user can ask where to find attachement
            //"Commands: register, deregister, subscribe, unsubscribe, publish, update, close, report,where, download, sync, status, help, quit (or exit)";
            //added raw so the demo can show the server's own denials
            "Commands: register, deregister, subscribe, unsubscribe, publish, update, close, report, where, download, sync, status, raw, fault, help, quit (or exit)";
    private ClientCli() {
    }

    public static void main(String[] args) {
        if (args.length != 5) {
            System.out.println("Usage: ClientCli <server-host> <server-udp-port> "
                    + "<local-udp-port> <local-tcp-port> <advertised-ip>");
            return;
        }

        try {
            //resolve the server address before starting the receiver
            InetSocketAddress server = new InetSocketAddress(
                    InetAddress.getByName(args[0]),
                    Integer.parseInt(args[1])
            );
            int localUdpPort = Integer.parseInt(args[2]);
            int localTcpPort = Integer.parseInt(args[3]);

            try (ClientRuntime runtime = new ClientRuntime(
                         server, localUdpPort, localTcpPort, args[4]);
                 Scanner input = new Scanner(System.in)) {

                System.out.println("Client started on UDP port " + runtime.localUdpPort());
                System.out.println(COMMANDS);

                //keep the sync request numbers across commands
                AtomicLong syncRequestNumbers = new AtomicLong(1);

                while (true) {
                    System.out.print("cenrs> ");
                    System.out.flush();

                    if (!input.hasNextLine()) {
                        return;
                    }

                    String line = input.nextLine().trim();
                    if (line.isEmpty()) {
                        continue;
                    }

                    //only normalize the command here so the name keeps its original case
                    String[] words = line.split("\\s+");
                    switch (words[0].toLowerCase(Locale.ROOT)) {
                        case "register" -> {
                            if (words.length != 3) {
                                System.out.println("Usage: register <name> <SUBSCRIBER|PUBLISHER|BOTH>");
                                continue;
                            }

                            try {
                                ClientRole role = ClientRole.valueOf(
                                        words[2].toUpperCase(Locale.ROOT)
                                );

                                //disabled bcuz publishers need to start listening on TCP before registering
                                //ControlMessage reply = runtime.commands()
                                //        .register(words[1], role)
                                //        .get();

                                //the runtime starts the listener when needed and waits for the reply
                                ControlMessage reply = runtime.register(words[1], role);
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                System.err.println("Registration failed: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Registration failed: " + failure.getMessage());
                            }
                        }

                        //added for issue 25 so the user can deregister and keep using the same prompt
                        case "deregister" -> {
                            if (words.length != 1) {
                                System.out.println("Usage: deregister");
                                continue;
                            }

                            try {
                                //the runtime releases the publisher's TCP port after sending the request
                                runtime.deregister();

                                //say sent bcuz the server does not send a deregistration reply
                                System.out.println("Deregistration request sent.");
                            } catch (Exception failure) {
                                System.err.println("Deregistration failed: " + failure.getMessage());
                            }
                        }

                        case "subscribe" -> {
                            if (words.length != 3) {
                                System.out.println("Usage: subscribe <location> <category>");
                                continue;
                            }

                            try {
                                CampusLocation location = CampusLocation.valueOf(
                                        words[1].toUpperCase(Locale.ROOT)
                                );
                                AlertCategory category = AlertCategory.valueOf(
                                        words[2].toUpperCase(Locale.ROOT)
                                );

                                ControlMessage reply = runtime.commands()
                                        .subscribe(location, category)
                                        .get();
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                System.err.println("Subscription failed: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Subscription failed: " + failure.getMessage());
                            }
                        }

                        case "unsubscribe" -> {
                            if (words.length != 3) {
                                System.out.println("Usage: unsubscribe <location> <category>");
                                continue;
                            }

                            try {
                                CampusLocation location = CampusLocation.valueOf(
                                        words[1].toUpperCase(Locale.ROOT)
                                );
                                AlertCategory category = AlertCategory.valueOf(
                                        words[2].toUpperCase(Locale.ROOT)
                                );

                                //unsubscribe updates the local list after sending the request
                                runtime.commands().unsubscribe(location, category);
                                System.out.println("Unsubscribe request sent for "
                                        + location + " " + category);
                            } catch (Exception failure) {
                                System.err.println("Unsubscribe failed: " + failure.getMessage());
                            }
                        }

                        case "publish" -> {
                            //split on pipes so the title and file path can contain spaces
                            String[] fields = line.split("\\|", -1);
                            String[] header = fields[0].trim().split("\\s+");

                            if (header.length != 4 || fields.length != 4) {
                                System.out.println("Usage: publish <category> <location> <severity>"
                                        + " | <title> | <description> | <file path or NONE>");
                                continue;
                            }

                            try {
                                AlertCategory category = AlertCategory.valueOf(
                                        header[1].toUpperCase(Locale.ROOT)
                                );
                                CampusLocation location = CampusLocation.valueOf(
                                        header[2].toUpperCase(Locale.ROOT)
                                );
                                Severity severity = Severity.valueOf(
                                        header[3].toUpperCase(Locale.ROOT)
                                );

                                String title = fields[1].trim();
                                String description = fields[2].trim();
                                String file = fields[3].trim();

                                if (title.isEmpty() || description.isEmpty() || file.isEmpty()) {
                                    System.out.println("Enter a title, a description, and a file path or NONE.");
                                    continue;
                                }

                                //the runtime uses null for an alert without an attachment
                                Path attachment = "NONE".equals(file) ? null : Path.of(file);

                                ControlMessage reply = runtime.publish(
                                        category, location, severity, title, description, attachment
                                ).get();
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                System.err.println("Publish failed: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Publish failed: " + failure.getMessage());
                            }
                        }

                        //added for issue 25 so a publisher can update an active incident from the CLI
                        case "update" -> {
                            //split on pipes bcuz the new title and description can both contain spaces
                            String[] fields = line.split("\\|", -1);
                            String[] header = fields[0].trim().split("\\s+");

                            if (header.length != 3 || fields.length != 3) {
                                System.out.println("Usage: update <incidentId> <severity>"
                                        + " | <title> | <description>");
                                continue;
                            }

                            String incidentId = header[1];
                            String title = fields[1].trim();
                            String description = fields[2].trim();

                            if (title.isEmpty() || description.isEmpty()) {
                                System.out.println("Enter both a title and a description.");
                                continue;
                            }

                            try {
                                Severity severity = Severity.valueOf(
                                        header[2].toUpperCase(Locale.ROOT)
                                );

                                ControlMessage reply = runtime.commands()
                                        .update(incidentId, severity, title, description)
                                        .get();
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                System.err.println("Update failed: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Update failed: " + failure.getMessage());
                            }
                        }

                        //added for issue 25 so a publisher can close an incident and give a reason
                        case "close" -> {
                            //the third part keeps everything after the incident id as the reason
                            String[] parts = line.split("\\s+", 3);
                            if (parts.length != 3) {
                                System.out.println("Usage: close <incidentId> <reason>");
                                continue;
                            }

                            try {
                                ControlMessage reply = runtime.commands()
                                        .close(parts[1], parts[2])
                                        .get();
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                System.err.println("Close failed: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Close failed: " + failure.getMessage());
                            }
                        }

                        //added for issue 25 so a subscriber can report their safety for an incident
                        case "report" -> {
                            if (words.length != 3) {
                                System.out.println("Usage: report <incidentId> <SAFE|NEED_HELP|LEFT_AREA>");
                                continue;
                            }

                            SafetyStatus safetyStatus;
                            try {
                                safetyStatus = SafetyStatus.valueOf(
                                        words[2].toUpperCase(Locale.ROOT)
                                );
                            } catch (IllegalArgumentException invalidStatus) {
                                System.err.println("Unknown safety status. Use SAFE, NEED_HELP, or LEFT_AREA.");
                                continue;
                            }

                            try {
                                //wait for the reply bcuz the server can record or reject the report
                                ControlMessage reply = runtime.commands()
                                        .reportStatus(words[1], safetyStatus)
                                        .get();
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                System.err.println("Safety report failed: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Safety report failed: " + failure.getMessage());
                            }
                        }
                        case "where" ->{
                            //Keep the entire filname, with spaces.
                            String[] parts = line.split("\\s+",3);
                            if(parts.length != 3){
                                System.out.println("Usage: where <incidentId> <filename>");
                                continue;
                            }
                            String incidentId = parts[1];
                            String fileName = parts[2];

                            
                            try{
                            ControlMessage reply = runtime.commands().discoverAttachment(incidentId,fileName).get();
                            if(reply.type() == MessageType.ATTACH_INFO ){
                                System.out.println("Attachment is available at: publisher=" + reply.field(2)
                             +", address=" + reply.field(3) +":" +reply.field(4)+
                             ",filename =" + reply.field(5));
                            }
                            // what if the attachment is not available? ATTACH_DENIED
                            else if(reply.type() == MessageType.ATTACH_DENIED){
                                System.out.println("Attachment is not available: " + reply.field(2));     //3 fields  0,1,2 (request number, incident ID,reason)
                            }
                            else{
                                System.out.println("Unexpected reply: " + reply.type().wireName());
                            }}catch(InterruptedException interrupted){
                                Thread.currentThread().interrupt();
                                return;
                            }catch(Exception failure){
                                System.err.println("Attachement lookup failed:"+failure.getMessage());
                            }

                        }
                        case "download" -> {
                            //keep the full filename when it contains spaces
                            String[] parts = line.split("\\s+", 3);
                            if (parts.length != 3) {
                                System.out.println("Usage: download <incidentId> <filename>");
                                continue;
                            }

                            String incidentId = parts[1];
                            String fileName = parts[2];

                            try {
                                var download = runtime.downloadAttachment(
                                        incidentId, fileName, Path.of("downloads")
                                );

                                System.out.println("Requested download: " + fileName);

                                //print the result when the transfer finishes so the prompt stays available
                                download.whenComplete((savedPath, failure) -> {
                                    if (failure != null) {
                                        System.err.println("Download failed for " + fileName
                                                + ": " + failure.getMessage());
                                    } else {
                                        System.out.println("Downloaded to " + savedPath.toAbsolutePath());
                                    }
                                });
                            } catch (Exception failure) {
                                System.err.println("Download failed for " + fileName
                                        + ": " + failure.getMessage());
                            }
                        }

                        case "sync" -> {
                            if (words.length != 2) {
                                System.out.println("Usage: sync <server-tcp-port>");
                                continue;
                            }

                            try {
                                var profile = runtime.state().profile().orElseThrow(
                                        () -> new IllegalStateException("Client is not registered")
                                );

                                //use the server host from startup with its TCP sync port
                                int tcpPort = Integer.parseInt(words[1]);
                                var syncServer = new InetSocketAddress(server.getAddress(), tcpPort);
                                var syncClient = new ActiveAlertSyncClient(
                                        syncServer, syncRequestNumbers::getAndIncrement
                                );

                                var active = syncClient.fetchActive(profile.name());

                                //save synced alerts so later commands can find them
                                var report = runtime.state().receivedIncidents().reconcile(active);
                                System.out.println("Sync result: " + report);
                                System.out.println("Active alerts: " + active.size());

                                for (var incident : active) {
                                    System.out.println(incident.incidentId() + " "
                                            + incident.location() + " " + incident.category()
                                            + " | " + incident.title());
                                }
                            } catch (Exception failure) {
                                System.err.println("Sync failed: " + failure.getMessage());
                            }
                        }

                        case "status" -> {
                            String profile = runtime.state().profile()
                                    .map(Object::toString)
                                    .orElse("not registered");

                            System.out.println("Profile: " + profile);
                            System.out.println("Subscriptions: " + runtime.state().subscriptions());
                        }

                        //added for the demo: send a message exactly as typed, without the client's checks,
                        //e.g. raw PUBLISH_ALERT|FIRE|HALL|CRITICAL|Fake|Not allowed|NONE
                        //the client adds the RQ# after the message type
                        case "raw" -> {
                            String[] parts = line.split("\\s+", 2);
                            if (parts.length != 2) {
                                System.out.println("Usage: raw <TYPE|field|field...> (no RQ#, it is added for you)");
                                continue;
                            }

                            try {
                                ControlMessage reply = runtime.commands().sendRaw(parts[1]).get();
                                printReply(reply);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                return;
                            } catch (ExecutionException failure) {
                                //some messages (DE_REGISTER, UNSUBSCRIBE, malformed ones) get no reply
                                System.out.println("No reply from the server: " + failure.getCause());
                            } catch (Exception failure) {
                                System.err.println("Raw send failed: " + failure.getMessage());
                            }
                        }

                        //added for the demo: make this publisher send a damaged attachment
                        //fault corrupt | fault truncate | fault off
                        case "fault" -> {
                            if (words.length != 2) {
                                System.out.println("Usage: fault <corrupt|truncate|off> (now: "
                                        + PublisherAttachmentServer.demoFault() + ")");
                                continue;
                            }

                            try {
                                PublisherAttachmentServer.setDemoFault(words[1].toLowerCase(Locale.ROOT));
                                System.out.println("Attachment fault mode: " + PublisherAttachmentServer.demoFault());
                            } catch (IllegalArgumentException failure) {
                                System.err.println(failure.getMessage());
                            }
                        }

                        case "help" -> System.out.println(COMMANDS);

                        case "quit", "exit" -> {
                            return;
                        }

                        default -> System.err.println("Unknown command. Enter help.");
                    }
                }
            }
        } catch (Exception failure) {
            System.err.println("Client error: " + failure.getMessage());
        }
    }

    private static void printReply(ControlMessage reply) {
        System.out.println("Server response: " + reply.type().wireName() + " " + reply.fields());
    }
}