# Alert routing and closure delivery

## Purpose

Issue 13 completes the incident notification lifecycle. Subscribers now receive the initial incident, later updates, and final closure without needing to manually synchronize their incident list.

## Notification lifecycle

The server sends three notification types:

1. `ALERT` when an incident is published.
2. `ALERT_UPDATE` when its severity, title, or description changes.
3. `ALL_CLEAR` when the incident closes.

Every notification includes the incident ID and version. The client accepts only newer versions, preventing duplicate or delayed UDP messages from moving its state backwards.

## Recipient selection

Initial alerts and updates are sent to active subscribers whose subscriptions match the incident category and campus location.

When an incident closes, `ALL_CLEAR` is sent to both:

- subscribers who currently match the incident;
- subscribers who previously received the incident.

Recipients are combined by client name so nobody receives the same closure twice.

Historical recipients must still be registered, active, and permitted to subscribe.

## Reliable delivery

Warning updates use regular UDP delivery. Critical updates use the acknowledgement and retry system.

Every `ALL_CLEAR` uses reliable delivery regardless of severity. This reduces the possibility of a subscriber continuing to display an incident that has already closed.

Notifications are scheduled only after the incident transaction commits, ensuring clients are not notified about state that failed to persist.

## Client state

The client stores every lifecycle notification:

- `ALERT` creates a local incident.
- `ALERT_UPDATE` replaces mutable details when its version is newer.
- `ALL_CLEAR` marks the incident as closed.

Category, location, and attachment information are preserved during an update because `ALERT_UPDATE` contains only mutable incident details.

The existing version rules remain:

- higher version: apply the update;
- equal version: ignore it as a duplicate;
- lower version: ignore it as stale.

## Testing

`IncidentNotificationRouterTest` verifies:

- initial alerts reach matching subscribers;
- every recipient receives a unique request number;
- updates reach current matching subscribers;
- update recipients are recorded for later closure;
- critical updates use reliable delivery;
- closures reach current and historical recipients;
- duplicate recipients are removed;
- every closure uses reliable delivery.

`ClientIncidentStateTest` verifies that live updates change local incident information and that `ALL_CLEAR` closes the incident and removes it from the active list.