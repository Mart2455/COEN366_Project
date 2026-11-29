# COEN366 Project

## Requirements

- Java 25
- Maven 3.9 or newer

## Build and test

From the repository root:

```bash
cd cenrs
mvn clean test
```
## Run the Emergency Server

From `cenrs/`, after `mvn clean package`:

```bash
java -cp target/classes com.cenrs.EmergencyServer [UDP_Port] [TCP_Port] [State_File]
```

Defaults: UDP port `5000`, TCP port `6000` (active-incident synchronization), state file `data/cenrs-state.txt`.

Press Ctrl+C to stop the server. It saves a final snapshot first. When it starts again, it restores the snapshot (see `docs/persistence.md`).


## Run the interactive client

Start the emergency server first. Open a separate terminal for each client and run the client from `cenrs/` after building the project.

```text
java -cp target/classes com.cenrs.App <server-host> <server-udp-port> <local-udp-port> <local-tcp-port> <advertised-ip>
```

| Argument | Meaning |
| --- | --- |
| `server-host` | Hostname or IP address of the emergency server. |
| `server-udp-port` | Server port for registration, subscriptions, publishing, and other control commands. The default is `5000`. |
| `local-udp-port` | Client port for replies and incoming alerts. Use `0` to let the operating system choose an available port. |
| `local-tcp-port` | Port advertised by this client for attachment downloads. A client registered as `PUBLISHER` or `BOTH` listens on this port. |
| `advertised-ip` | Client IP address that peers can reach. Use `127.0.0.1` when all processes run on one machine. On separate hosts, use the client's reachable network address. |

### Try a publisher and subscriber on one machine

Run the following steps with the server listening on UDP `5000` and TCP `6000`. Start each client from `cenrs/`. Enter client commands at the `cenrs>` prompt.

1. In the first client terminal, start a subscriber:

   ```bash
   java -cp target/classes com.cenrs.App 127.0.0.1 5000 0 6011 127.0.0.1
   ```

   ```text
   register DemoSubscriber SUBSCRIBER
   subscribe HALL FIRE
   ```

2. In the second client terminal, start a publisher on a different local TCP port:

   ```bash
   java -cp target/classes com.cenrs.App 127.0.0.1 5000 0 6012 127.0.0.1
   ```

   ```text
   register DemoPublisher PUBLISHER
   publish FIRE HALL WARNING | Hall inspection | Download the project file | pom.xml
   ```

   The server returns `ALERT_ACCEPTED` with the assigned incident ID. The subscriber displays the matching alert. Keep the publisher running while the subscriber downloads the attachment.

3. In the subscriber terminal, replace `<incidentId>` with the ID from that alert:

   ```text
   download <incidentId> pom.xml
   report <incidentId> SAFE
   ```

   The download runs in the background and prints the saved path when it finishes. Files are saved under `downloads/` in the subscriber's working directory. A successful safety report prints `STATUS_RECORDED`.

4. In the publisher terminal, update and then close the same incident:

   ```text
   update <incidentId> WARNING | Hall inspection update | Inspection almost complete
   close <incidentId> Inspection complete
   ```

   The publisher receives `ALERT_UPDATED` and `ALERT_CLOSED`. In the subscriber terminal, enter `sync 6000` to refresh the active list. A previously known incident that has since closed appears under `noLongerActive`.

To use both roles in one client, start another client with an available local TCP port and enter `register DemoBoth BOTH`. It can subscribe and publish from the same prompt.

### Client commands

| Command | What it does |
| --- | --- |
| `register <name> <role>` | Registers as `SUBSCRIBER`, `PUBLISHER`, or `BOTH`. |
| `deregister` | Sends the deregistration request, clears the local profile, and releases the publisher's TCP listener. The prompt stays open for another registration. |
| `subscribe <location> <category>` | Subscribes to matching alerts. Example: `subscribe HALL FIRE`. |
| `unsubscribe <location> <category>` | Sends the unsubscribe request and removes the subscription locally. |
| `publish <category> <location> <severity> \| <title> \| <description> \| <file path or NONE>` | Publishes an incident. Use a readable local file path or `NONE` for no attachment. |
| `update <incidentId> <severity> \| <title> \| <description>` | Updates an active incident owned by the current publisher. |
| `close <incidentId> <reason>` | Closes an active incident owned by the current publisher. The reason can contain spaces. |
| `report <incidentId> <safety-status>` | Reports `SAFE`, `NEED_HELP`, or `LEFT_AREA` for an active incident known to the subscriber. |
| `download <incidentId> <filename>` | Discovers the publisher and downloads the attachment over TCP. Filenames can contain spaces. |
| `sync <server-tcp-port>` | Fetches matching active incidents from the server and reconciles them with local history. The default server TCP port is `6000`. |
| `status` | Displays the local profile and subscriptions. |
| `help` | Lists the available commands. |
| `quit` or `exit` | Closes the client. To remove the registration from the server before exiting, enter `deregister` first. |