# TCP integration verification - issue #28

## Run the tests

From `cenrs`:

```sh
mvn -Dtest=TcpServicesE2ETest test
```

For the whole project:

```sh
mvn test
```

The test class is `src/test/java/com/cenrs/integration/TcpServicesE2ETest.java`.
No production source files or build settings are changed. Run names and assertions
explain the expected behavior; each completed scenario prints an `[E2E-TCP]` line.
Maven also writes XML, captured output, and results under `target/surefire-reports/`.

## Setup and coverage

Each scenario starts a real `CenrsServer` with OS-assigned UDP/TCP ports and its
own temporary state directory. Subscribers use `ClientRuntime`, its UDP command
controller, discovery, and `AttachmentDownloader`. Successful publisher transfers
use `PublisherAttachmentServer` and `LocalFileCatalog`. Publisher control requests
are sent by a small test UDP peer; this suite does not drive an interactive CLI.
`ActiveAlertSyncClient` and `ClientIncidentState` perform sync and reconciliation.
Resources are closed after each test and `TemporaryFolder` removes test data.

| Scenario | Checks |
| --- | --- |
| Concurrent subscribers | Two real publisher workers enter a gated catalog lookup before either is released; a separate UDP registration completes while both downloads are pending. Released downloads match original bytes and SHA-256, including a filename with spaces. |
| Direct data path | Discovery returns the actual publisher port. Binary attachment download still succeeds after the Emergency Server is stopped. |
| Metadata-only server | Snapshot contains the attachment filename but not a distinctive payload marker; server storage contains only its snapshot. |
| Corrupt file | Issue #26 fixture changes a byte while retaining the original checksum. All three attempts fail, send correlated ATTACH_ERROR, and leave no final or temporary file. |
| Truncated transfer | Issue #26 fixture omits a byte while retaining the original size. The peer half-closes output to signal EOF but can receive ATTACH_ERROR. Three failed attempts leave no file. |
| Retry recovery | First connection is truncated, second is corrupt, third is valid. All requests preserve correlation; only the valid transfer receives ATTACH_OK and becomes a completed file. |
| Unavailable publisher | Real UDP discovery returns a reserved, non-listening endpoint. The production downloader fails after three attempts with connection refusal or connect timeout, leaving no file. |
| Wrong or absent file | Real server denies a different filename. An advertised file missing from the real publisher catalog is rejected, and the client produces no output file. |
| Late join | Clients register and subscribe after incidents already exist. TCP sync returns zero for no matches, or exactly two matching active records; unrelated and closed incidents are excluded. Full current fields and version are asserted. |
| Missed notifications | A registered test peer leaves UDP notifications unread while an incident is updated, another closes, and a new one is published. A fresh TCP fetch and reconciliation recover the exact matching active set. |

`GatedCatalog` is a test-only wrapper around the real local catalog, not a
replacement transfer implementation. It proves concurrent pending publisher
requests deterministically; it is not a throughput benchmark. Fault peers reuse
`TcpAttachmentFixture` and exchange actual TCP headers, bytes, and result frames.
They count three connections and check that no fourth arrives during a bounded
post-transfer observation window.

## Recorded execution - November 29, 2026

Repository starting revision: `a400a22`.
Environment: macOS arm64; Maven 3.10.1. `mvn -version` selected Homebrew Java
27.0.1.1; the POM compiles with release 25. The shell's standalone `java` reports
25-loom, so check Maven's JVM separately when reproducing results.

The dedicated suite completed with **9 tests, 0 failures, 0 errors, 0 skipped**.
The following lines were captured from its successful execution:

```text
[E2E-TCP] fault sequence [corrupt, corrupt, corrupt]: exactly three connections, correlated results, clean files
[E2E-TCP] direct publisher transfer succeeds after emergency server shutdown
[E2E-TCP] resync: missed UDP update, closure and new incident recovered on a fresh TCP connection
[E2E-TCP] unavailable discovered publisher: refusal/timeout, three-attempt failure, no output
[E2E-TCP] wrong discovery filename denied; absent publisher file rejected with no output
[E2E-TCP] late-join sync: zero and two matching records, updated fields, closed/unmatched excluded
[E2E-TCP] concurrent downloads: identical bytes, UDP responsive, metadata-only snapshot
[E2E-TCP] fault sequence [truncated, corrupt, valid]: exactly three connections, correlated results, clean files
[E2E-TCP] fault sequence [truncated, truncated, truncated]: exactly three connections, correlated results, clean files
```

The full run completed **198 tests: 197 passed and 1 error**. All nine new tests
passed in that run as well. The sole error is in the unchanged harness test:

```text
TcpAttachmentPeerTest.refusesConnectionWhenPublisherIsUnavailable
java.net.SocketTimeoutException: Connect timed out
```

It also fails when run alone:

```sh
mvn '-Dtest=TcpAttachmentPeerTest#refusesConnectionWhenPublisherIsUnavailable' test
```

### Existing harness portability defect

The existing test binds a socket without listening and catches only
`ConnectException`. On this Mac the connection instead reaches its configured
two-second deadline and throws `SocketTimeoutException`. This is reproduced
independently of the new integration suite. The harness file is unchanged.
A follow-up harness fix should accept both valid unavailable-endpoint outcomes,
or provide a deterministic refusal fixture. No production defect is demonstrated
by this failure; the new unavailable-peer scenario explicitly covers either
outcome. No GitHub defect issue has been created automatically.

## Limits

- Loopback integration tests do not measure multi-host throughput or packet loss.
- Reconnection coverage uses missed UDP processing and fresh TCP connections;
  it does not kill and restart a client process or the server. Crash recovery and
  load are owned by issue #29.
- The unavailable-peer case keeps the default three attempts but configures
  200 ms connect and 500 ms read timeouts to keep OS-dependent failures bounded.
  Other runtime download scenarios use default production downloader settings.
- Metadata checks and successful transfer with the server stopped establish the
  tested data path; this suite does not capture network packets or instrument
  every server read.
- The full suite currently has the existing harness error described above;
  it must not be reported as entirely passing.
