\# UDP integration tests (issue 27)



From the repository root, run:



```powershell

mvn -f .\\cenrs\\pom.xml "-Dtest=UdpLifecycleE2ETest" test

```



One terminal is enough. Each test starts its own server on available local ports, uses a temporary state file and shuts the server down afterwards.



| Scenario | What to look for |

| --- | --- |

| Incident lifecycle | The exact and wildcard subscribers receive the same alert, update and all-clear. The server records a safety report and accepts the publisher name again after deregistration. |

| Denied operations and closure | The server denies a publisher's subscription and a subscriber's attempt to close the incident. Both the former subscriber and the subscriber who joined later receive `ALL\_CLEAR`. |

| Critical alert under packet loss | The server sends the same alert three times. An observer registers while delivery is pending. The client suppresses the duplicate, and the test checks the saved delivery record for `UNCONFIRMED` with three attempts. |



A successful run ends with `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.
