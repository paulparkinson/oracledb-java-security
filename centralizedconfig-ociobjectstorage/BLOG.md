# Centralized JDBC Configuration with OCI Object Storage

**Subtitle:** Start with the existing JDBC sample, move connection settings to an OCI Object Storage JSON object, and understand what extra work an event-driven UCP refresh requires.

**Featured image:** `src/main/resources/static/images/jdbc-central-config-flow.svg`

**Alt text:** Oracle JDBC reads a centralized JSON configuration from OCI Object Storage, resolves secrets from OCI Vault, and connects to an Oracle Database; an optional path routes object change notifications through OCI Events and Notifications to an application-owned HTTPS receiver.

## Key Takeaways

- The original `jdbc-centralized-config` sample already demonstrates the core OCI Object Storage configuration-provider pattern. For a JDBC app, the main changes are the provider dependency, configuration object, and JDBC URL.
- The OCI provider reads connection properties from the object and supports Vault references; your SQL and normal JDBC calls need not change.
- An application-owned webhook can receive OCI Notifications, while configuration cache refresh and UCP connection retirement remain separate application lifecycle steps.
- Evicting or refreshing configuration does not by itself drain existing UCP connections. Verify the behavior against the exact JDBC and UCP releases you deploy.

If an application already connects with Oracle JDBC, centralized configuration can move its connection details into an OCI Object Storage JSON object without rewriting its SQL or connection-use code. The original [JDBC centralized configuration sample](https://github.com/oracle-samples/oracle-db-examples/tree/main/java/jdbc-centralized-config) already demonstrates this idea, including an OCI Object Storage URL and an example payload. The [OCI provider README](https://github.com/oracle/ojdbc-extensions/tree/main/ojdbc-provider-oci#oci-object-storage-config-provider) documents the provider URL and JSON shape.

This article first walks through that supported config-only path. It then shows how to receive OCI Notifications in a Spring Boot application when an Object Storage event occurs, and explains the separate work needed to apply a configuration change to a running UCP pool.

![Diagram: JDBC config-only flow from the application through the OCI provider to Object Storage, Vault, and the database. A dashed optional path routes object change notifications through OCI Events and Notifications to an application-owned HTTPS receiver.](src/main/resources/static/images/jdbc-central-config-flow.svg)

## What the original sample already provides

The original repository sample is the right starting point. It includes the OCI provider dependency, example centralized configuration URL patterns, a JSON example, a direct `OracleDataSource` connection, and a `DatabasePoolConfig` UCP helper. Its `Main` class demonstrates a direct datasource and selects the built-in file provider by default; the UCP helper exists but is not the main path run by `Main`.

For OCI Object Storage, the extension documents a URL beginning with `jdbc:oracle:thin:@config-ociobject://` followed by the Object Storage URL path. The JSON payload can hold `connect_descriptor`, `user`, `password`, `wallet_location`, and JDBC properties. A password or wallet can reference an OCI Vault secret. This pattern is the part that supports the statement “only config changes are required”: add the provider to the runtime classpath, point the datasource URL at the centralized object, provide OCI authentication/IAM, and put the connection properties in the expected format. Ordinary JDBC code can continue to call `getConnection()` and execute SQL as before.

### Config-only setup: step by step

1. **Choose how the app authenticates to OCI.** For an OCI compute workload, instance principals are one documented option. Grant that principal least-privilege access to read the specific Object Storage object and any Vault secrets referenced by it. For local development, use an approved OCI SDK configuration profile.
2. **Add compatible libraries.** Keep the Oracle JDBC driver and `ojdbc-provider-oci` on the runtime classpath. Check the provider README and release notes for the supported driver version before selecting versions.
3. **Create the JSON object.** Store the connection descriptor and username there. Prefer Vault references for passwords and wallet material. Keep the object private and version it so changes can be reviewed and rolled back.
4. **Set the JDBC URL.** Use the `config-ociobject` prefix and the object's URL path. For example:

   ```text
   jdbc:oracle:thin:@config-ociobject://objectstorage.<region>.oraclecloud.com/n/<namespace>/b/<bucket>/o/<object>?AUTHENTICATION=OCI_INSTANCE_PRINCIPAL
   ```

   Substitute your region, namespace, bucket, and object name. The provider README lists supported URL forms and authentication options; do not put secret values in the URL.
5. **Point the existing datasource at that URL.** In a Spring Boot app, select the `centralized` profile and set one environment variable:

   ```properties
   spring.datasource.url=${CENTRAL_CONFIG_JDBC_URL}
   ```

   The companion app command is (replace the placeholder with the Object Storage URL path):

   ```sh
   SPRING_PROFILES_ACTIVE=centralized CENTRAL_CONFIG_JDBC_URL='jdbc:oracle:thin:@config-ociobject://<object-url-path>?AUTHENTICATION=OCI_INSTANCE_PRINCIPAL' mvn spring-boot:run
   ```

   In the original sample, `ORACLE_URL` now overrides the file-provider default without editing Java source. The same value works with its direct datasource or UCP helper.
6. **Run the connection check.** Confirm the app can read the object and any Vault secrets, then make a connection and run a harmless query. The JDBC call sites do not need to know where properties came from.

   ```sh
   ORACLE_URL='jdbc:oracle:thin:@config-ociobject://<object-url-path>?AUTHENTICATION=OCI_INSTANCE_PRINCIPAL' mvn -q compile exec:java
   ```

An abbreviated payload looks like this; use real values only in OCI, never commit credentials:

```json
{
  "connect_descriptor": "<database connect descriptor>",
  "user": "<database user>",
  "password": {
    "type": "ocivault",
    "value": "<vault-secret-ocid>",
    "authentication": { "method": "OCI_INSTANCE_PRINCIPAL" }
  },
  "config_time_to_live": 60,
  "jdbc": {
    "oracle.jdbc.ReadTimeout": 30000
  }
}
```

For wallet-based connections, the provider documents a separate `wallet_location` field and its accepted wallet formats. Follow the provider README's encoding and Vault secret-template guidance exactly.

## What configuration changes do and do not do

| Goal | What you configure | What it does not automatically do |
| --- | --- | --- |
| Read connection properties centrally | Provider JAR, OCI access, JSON object, provider JDBC URL | Rewrite SQL or JDBC connection calls |
| Use the centralized URL with UCP | Configure UCP's JDBC URL to the provider URL | Close active connections just because the object changed |
| React to object updates | Events rule, Notifications topic/subscription, and an application HTTPS receiver | Automatically refresh or drain a UCP pool |
| Retire connections using changed settings | An explicit pool lifecycle/refresh strategy supported by your chosen UCP version | Guarantee that configuration cache eviction drains the pool |

The public OCI provider README documents a configuration cache with a default 24-hour time-to-live, background refresh after soft expiration, and up to 30 additional minutes of stale use when refresh fails. `config_time_to_live` is measured in seconds. Setting it to `60` is a simple way to check for changes more often without building an event receiver. It is not a guarantee that every active session will change within exactly 60 seconds, and existing UCP connections have a separate lifecycle. Consider the additional remote reads for your workload.

The public provider README does not describe `EVENT_LISTENER_PORT`, `EVENT_LISTENER_PATH`, or a webhook servlet. The public artifacts available locally that I checked did not contain a listener servlet. Verify the exact release before relying on a webhook feature.

## Low-friction refresh: start with TTL

For many apps, the simple change loop is: update the JSON object, let the provider refresh its cached config, then let UCP create new physical connections with the new properties. Add a top-level TTL when a shorter check interval is appropriate:

```json
{
  "connect_descriptor": "<database connect descriptor>",
  "user": "<database user>",
  "password": { "type": "ocivault", "value": "<vault-secret-ocid>" },
  "config_time_to_live": 60
}
```

This avoids an Events rule, Notifications subscription, public callback, and callback certificate. It does not force-close sessions already in the pool. Use event delivery only when the extra speed justifies operating a receiver and the target JDBC/UCP versions have a verified refresh lifecycle.

## Optional: react to Object Storage change notifications

OCI Object Storage can emit events for object changes. OCI Events can match those events and publish them to an OCI Notifications topic. Notifications supports HTTPS custom URL subscriptions, including a subscription confirmation step. The Spring Boot application hosts the HTTPS handler; a separate refresh coordinator applies accepted events to configuration and UCP.

![Diagram: optional event refresh sequence—Object Storage change, Events rule, Notifications topic, HTTPS receiver, cache refresh, then a new physical UCP connection; existing sessions are shown as a separate lifecycle.](src/main/resources/static/images/optional-ucp-refresh-flow.svg)

### The steps to configure UCP Webhooks (we are using Spring Boot in this case).

Here, “webhook” means an HTTPS endpoint in the application that accepts OCI Notifications POSTs. OCI Events and Notifications deliver the event; the endpoint is your Spring Boot code. Receiving an event does not by itself evict the provider's cached configuration or recycle physical connections in UCP. Keep those as separate, version-specific application steps.

#### 1. Add a dedicated Spring Boot route

Use a small controller at a stable path such as `/notifications/oci`. Read the original request body so the verifier can validate the delivered bytes and signature metadata. The verification component below is an explicit application integration point: implement it from current OCI Notifications signature-validation guidance before allowing a notification to trigger work. Check the message ID for duplicates because OCI retries unacknowledged deliveries.

```java
@RestController
@RequestMapping("/notifications/oci")
final class OciNotificationController {
  private final OciNotificationVerifier verifier;
  private final NotificationDispatcher dispatcher;

  OciNotificationController(OciNotificationVerifier verifier,
                            NotificationDispatcher dispatcher) {
    this.verifier = verifier;
    this.dispatcher = dispatcher;
  }

  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
  ResponseEntity<Void> receive(
      @RequestHeader HttpHeaders headers,
      @RequestBody byte[] body) {
    verifier.verify(headers, body); // Reject invalid signature/metadata.
    dispatcher.acceptOnce(headers, body); // Persist/dedupe, then enqueue quickly.
    return ResponseEntity.accepted().build();
  }
}
```

`NotificationDispatcher` branches on `X-OCI-NS-MessageType`. For `SubscriptionConfirmation`, validate the confirmation URL against the expected OCI HTTPS host/region and complete confirmation using the URL in the header or JSON body. Do not fetch arbitrary URLs from an unauthenticated request. For `Notification`, parse the event and accept only the expected topic, bucket, object, and event types. Return a 2xx only after the message is durably accepted; slow database or pool work inline risks OCI's short callback timeout. Store message IDs for idempotency and send accepted work to a bounded queue.

#### 2. Require HTTPS and configure subscription authentication

Deploy behind a public DNS name and a certificate issued by a certificate authority trusted by OCI Notifications. A self-signed certificate is rejected for a custom HTTPS subscription. Notifications custom URL subscriptions support Basic Authentication: configure a dedicated random credential from a secret store, keep it out of source control and logs, and put the percent-encoded username and password in the subscription URL. Do not add query parameters. OCI expects unauthenticated requests to receive `401 Unauthorized` with `WWW-Authenticate: Basic`.

Example URL shape (replace the sample values and percent-encode reserved characters):

```text
https://<user>:<percent-encoded-password>@<public-host>/notifications/oci
```

Configure Spring Security or the reverse proxy to enforce the same Basic credential and answer unauthenticated requests with the required challenge. For a standalone receiver, Spring Boot can read credentials from environment variables instead of source control:

```yaml
spring:
  security:
    user:
      name: ${OCI_NS_USER}
      password: ${OCI_NS_PASSWORD}
```

Scope authentication to the receiver route in a larger app. Restrict request size, allow only `POST` on this path, redact the Authorization header, and monitor TLS termination and certificate renewal. OCI specifies short connection/read deadlines (five seconds), so acknowledge promptly after durable acceptance.

#### 3. Create and confirm the OCI Notifications subscription

In the OCI Console, open **Developer Services → Application Integration → Notifications → Topics**, create a topic, then add an **HTTPS (Custom URL)** subscription using the URL above. The first delivery is a subscription confirmation. Handle `X-OCI-NS-ConfirmationURL` (or `ConfirmationURL` in the JSON body), complete it promptly, and check the subscription state becomes **Active**; the confirmation URL expires after three days. If the endpoint requires Basic Auth, verify the unauthenticated response has status 401 and the Basic challenge before creating the subscription.

Requests include `X-OCI-NS-MessageId`, `X-OCI-NS-TopicOcid`, `X-OCI-NS-TopicName`, and `X-OCI-NS-MessageType`. Signature metadata includes `X-OCI-NS-Signature`, `X-OCI-NS-Timestamp`, `X-OCI-NS-SignatureVersion`, and `X-OCI-NS-SigningCertURL`. Validate signatures using OCI's documented process and trusted certificate handling; do not trust a signing-certificate URL supplied by a request without validating it.

#### 4. Enable Object Storage events and route them to the topic

On the bucket that holds the centralized configuration, enable emitting object events. In the OCI Console, open **Observability & Management → Events Service → Rules**, create a rule in the bucket's compartment, and choose the Object Storage event types you need (for example object update and object delete). Add conditions for the bucket and object name where the event fields allow it. Set the action to **Notifications** and select the topic. Save the rule and check its enabled state. The exact event names and JSON fields are listed in the OCI Events producer and event-envelope references below.

#### 5. Connect accepted events to a safe refresh policy

Have the queued worker compare the event resource to the one configuration object, fetch or re-resolve updated settings through the supported provider path, then apply a documented UCP lifecycle strategy. Verify the exact JDBC provider and UCP versions for cache refresh and pool retirement APIs before wiring them in. Define how in-flight requests finish and how idle connections are replaced; avoid abruptly closing borrowed connections. If there is no supported immediate refresh hook, use `config_time_to_live` and normal pool lifecycle instead of inventing one.

#### 6. Test delivery, retries, and connection behavior

First send an authorized sample POST and an unauthorized request; confirm the latter receives `401` plus `WWW-Authenticate: Basic`. Create the subscription and confirm it reaches **Active**. Update a test object, inspect event and notification delivery metrics/logs, and confirm a duplicate message ID is processed once. Finally, verify that a newly created physical database connection uses the changed descriptor and separately observe borrowed and idle connections. Notifications retries failed deliveries, so alert on sustained failures and make processing idempotent.

#### Other Java containers

- **Micronaut:** expose the same POST route with `@Controller` and `@Post`, and use Micronaut Security for the Basic challenge.
- **Helidon:** implement the route with the Helidon WebServer/Jersey or Nima routing API used by the application, with matching authentication and request limits.
- **Quarkus:** expose it with JAX-RS `@Path`/`@POST` (or Quarkus REST) and configure the same Basic authentication and TLS at the app or ingress.

All three use the same OCI confirmation, signature validation, idempotency, fast acknowledgement, and UCP lifecycle requirements. The original JDBC sample plus centralized configuration does not require a webhook; add this path only when event-triggered reaction is needed.

## Clarifying the sample in this repository

The companion demo adds a Spring Boot web application, UCP datasource wiring, a read-only database identity endpoint, and this explanatory blog page. The Spring Boot receiver example above shows where a custom callback can live; it is separate from the JDBC provider URL and does not imply that the provider itself exposes a webhook servlet. Describe ordinary database connectivity separately from end-to-end event processing unless the deployed build has been verified to receive and process those callbacks.

## References and further viewing

- [Original JDBC centralized configuration sample](https://github.com/oracle-samples/oracle-db-examples/tree/main/java/jdbc-centralized-config)
- [OCI Object Storage configuration provider README](https://github.com/oracle/ojdbc-extensions/tree/main/ojdbc-provider-oci#oci-object-storage-config-provider)
- [JDBC Configuration via App Config Providers and Vaults (Oracle Developers)](https://blogs.oracle.com/developers/jdbc-config-providers)
- [JDBC Service Provider Extensions (Oracle Database 26ai documentation)](https://docs.oracle.com/en/database/oracle/oracle-database/26/jjdbc/JDBC-service-provider-extensions.html#GUID-59E1B696-F47D-46FD-A700-706990C97E9E)
- [Episode 13: Oracle Database 23ai — JDBC Service Provider Extension: Centralized Config](https://www.youtube.com/watch?v=09SWI_y6Xz0)
- [Getting Started with OCI Events](https://docs.oracle.com/en-us/iaas/Content/Events/Concepts/eventsgetstarted.htm)
- [Creating an HTTPS (Custom URL) Notifications Subscription](https://docs.oracle.com/en-us/iaas/Content/Notification/Tasks/create-subscription-https.htm)
- [Confirming a Notifications Subscription](https://docs.oracle.com/en-us/iaas/Content/Notification/Tasks/confirm-subscription.htm)
- [Notifications overview and message signature headers](https://docs.oracle.com/en-us/iaas/Content/Notification/Concepts/notificationoverview.htm)
- [Creating an OCI Events rule](https://docs.oracle.com/en-us/iaas/Content/Events/Task/create-events-rule.htm)
- [Object Storage event producers](https://docs.oracle.com/en-us/iaas/Content/Events/Reference/eventsproducers.htm)
- [OCI event envelope reference](https://docs.oracle.com/en-us/iaas/Content/Events/Reference/eventenvelopereference.htm)
- [OCI provider configuration caching](https://github.com/oracle/ojdbc-extensions/blob/main/ojdbc-provider-oci/README.md#caching-configuration)

## Frequently asked questions

### Is this demo's source based on the two repositories you linked?

Yes. The centralized configuration portion follows Oracle's `jdbc-centralized-config` sample and the OCI Object Storage provider documented in `ojdbc-extensions`. The original demo already has the essential provider URL and payload pattern.

### Can I just use the original demo and describe the configuration to add?

Yes, if your goal is to load connection settings from OCI Object Storage. Add the provider dependency, create the JSON object, grant OCI access, and point the datasource or UCP URL at the object. Keep the application's JDBC calls as they are.

### Does updating the object replace existing pooled sessions?

No. A configuration lookup and an already-open physical database connection have separate lifecycles. Test the pool's supported refresh and retirement behavior for your driver/UCP versions.

### Can I check for config changes more often without a webhook?

Yes. Set `config_time_to_live` in seconds in the configuration object. A shorter TTL prompts more frequent refresh attempts, but adds remote reads and does not replace existing pooled sessions.

### Is the provider webhook already part of the public OCI provider sample?

The receiver can be implemented in the application as shown above. Check the exact provider release documentation before relying on provider-specific listener options; an application receiver and the provider configuration cache have separate lifecycles.
