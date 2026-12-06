# Centralized JDBC Configuration with OCI Object Storage

**Subtitle:** Start with the existing JDBC sample, move connection settings to an OCI Object Storage JSON object, and understand what extra work an event-driven UCP refresh requires.

**Featured image:** `src/main/resources/static/images/jdbc-central-config-flow.svg`

**Alt text:** Oracle JDBC reads a centralized JSON configuration from OCI Object Storage, resolves secrets from OCI Vault, and connects to an Oracle Database; a separate optional path sends object changes through OCI Events and Notifications to an application listener.

## Key Takeaways

- The original `jdbc-centralized-config` sample already demonstrates the core OCI Object Storage configuration-provider pattern. For a JDBC app, the main changes are the provider dependency, configuration object, and JDBC URL.
- The OCI provider reads connection properties from the object and supports Vault references; your SQL and normal JDBC calls need not change.
- A notification webhook and immediate cache invalidation are a separate feature. The public OCI provider README and inspected public artifacts do not document the `EVENT_LISTENER_PORT` / `EVENT_LISTENER_PATH` servlet described in the supplied design note.
- Evicting or refreshing configuration does not by itself drain existing UCP connections. Verify the behavior against the exact JDBC and UCP releases you deploy.

If an application already connects with Oracle JDBC, centralized configuration can move its connection details into an OCI Object Storage JSON object without rewriting its SQL or connection-use code. The original [JDBC centralized configuration sample](https://github.com/oracle-samples/oracle-db-examples/tree/main/java/jdbc-centralized-config) already demonstrates this idea, including an OCI Object Storage URL and an example payload. The [OCI provider README](https://github.com/oracle/ojdbc-extensions/tree/main/ojdbc-provider-oci#oci-object-storage-config-provider) documents the provider URL and JSON shape.

This article first walks through that supported config-only path. It then describes the extra architecture required to react to object updates using OCI Events, Notifications, and a webhook. Treat the webhook steps as conditional: first confirm that the exact provider artifact you plan to use contains a supported listener, or implement and operate your own callback endpoint. The public references linked here do not document the listener switches from the supplied Confluence design note.

![Diagram: JDBC config-only flow from the application through the OCI provider to Object Storage, Vault, and the database. A dashed optional path shows object events routed through Events and Notifications to an application-owned or confirmed provider listener.](src/main/resources/static/images/jdbc-central-config-flow.svg)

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
| React quickly to object updates | Events rule, Notifications topic/subscription, and a supported or custom HTTPS receiver | Add a listener to the public provider if that artifact does not contain one |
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

## Optional: react to Object Storage changes

OCI Object Storage can emit events for object changes. OCI Events can match those events and publish them to an OCI Notifications topic. Notifications supports HTTPS custom URL subscriptions, including a subscription confirmation step. That gives you event delivery infrastructure, but your application still needs a real, reachable HTTPS handler that implements the Notifications protocol and knows how to refresh the relevant configuration and pool.

![Diagram: optional event refresh sequence—Object Storage change, Events rule, Notifications topic, HTTPS receiver, cache refresh, then a new physical UCP connection; existing sessions are shown as a separate lifecycle.](src/main/resources/static/images/optional-ucp-refresh-flow.svg)

### The steps to configure UCP Webhooks (first we’d need to choose the container, eg Spring Boot).

These steps describe the integration work to plan. They are not a claim that every published `ojdbc-provider-oci` version supplies a built-in webhook servlet.

1. **Choose the container and receiver.** For example, choose Spring Boot with its embedded servlet container. Then decide whether the selected, version-pinned OCI provider has a documented listener or whether the app will implement a dedicated HTTPS endpoint. Confirm this from that artifact's documentation/source before configuring OCI to call it.
2. **Decide what the callback does.** Define which Object Storage object/resource IDs are accepted, how the Notifications confirmation request is handled, how authentic notifications are validated, and how duplicates/retries are made safe. Do not assume the callback's existence implies a UCP pool refresh API.
3. **Connect the handler to the configuration lifecycle.** If the selected provider supports an explicit cache-eviction hook, use the documented API and identify the correct configuration key. If it does not, use a supported TTL/reload strategy or implement the needed refresh integration. Separately define how UCP retires old physical connections and handles in-flight work.
4. **Expose HTTPS for OCI Notifications.** The endpoint must be publicly accessible, accept HTTPS POSTs, and use a valid CA-issued certificate; OCI Notifications does not accept self-signed certificates. The service supports Basic Authentication, but the username/password are part of the URL and query parameters are not allowed. Also account for the documented five-second connection/read timeouts.
5. **Create the Notifications topic and HTTPS subscription.** Add the HTTPS custom URL subscription to the topic, implement the confirmation flow, and confirm the endpoint is active. OCI sends a confirmation URL that expires after three days. If the endpoint requires authentication, it must respond with `401 Unauthorized` and a `WWW-Authenticate: Basic` header for unauthenticated requests. Keep the callback responsive and reachable for delivery retries.
6. **Enable and route Object Storage events.** Enable object events on the bucket, create an OCI Events rule for the needed object update/delete event types, filter to the target bucket/object where possible, and set Notifications as the rule action.
7. **Test the full lifecycle.** Change a test object, inspect Events and Notifications delivery, confirm the handler acts once or safely handles retries, and verify a *new physical connection* uses the updated descriptor. Independently confirm what happens to borrowed and idle UCP connections.

The original sample plus centralized configuration does not need these webhook steps. Add them only if near-immediate, event-triggered reaction is a requirement and you have a supported receiver plus a verified pool lifecycle plan.

## Clarifying the sample in this repository

The companion demo adds a Spring Boot web application, UCP datasource wiring, a read-only database identity endpoint, and this explanatory blog page. Those pieces make a runnable web demo and explain how a container could host an endpoint. They do not, by themselves, establish that the public OCI provider implements the listener options in the Confluence design note. The deployment's ordinary database connectivity should be described separately from an end-to-end Object Storage event webhook unless the deployed build has been verified to receive and process those callbacks.

## References and further viewing

- [Original JDBC centralized configuration sample](https://github.com/oracle-samples/oracle-db-examples/tree/main/java/jdbc-centralized-config)
- [OCI Object Storage configuration provider README](https://github.com/oracle/ojdbc-extensions/tree/main/ojdbc-provider-oci#oci-object-storage-config-provider)
- [JDBC Configuration via App Config Providers and Vaults (Oracle Developers)](https://blogs.oracle.com/developers/jdbc-config-providers)
- [JDBC Service Provider Extensions (Oracle Database 26ai documentation)](https://docs.oracle.com/en/database/oracle/oracle-database/26/jjdbc/JDBC-service-provider-extensions.html#GUID-59E1B696-F47D-46FD-A700-706990C97E9E)
- [Episode 13: Oracle Database 23ai — JDBC Service Provider Extension: Centralized Config](https://www.youtube.com/watch?v=09SWI_y6Xz0)
- [Getting Started with OCI Events](https://docs.oracle.com/en-us/iaas/Content/Events/Concepts/eventsgetstarted.htm)
- [Creating an HTTPS (Custom URL) Notifications Subscription](https://docs.oracle.com/en-us/iaas/Content/Notification/Tasks/create-subscription-https.htm)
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

The public README and the public artifacts I checked do not document or contain the listener described by `EVENT_LISTENER_PORT` and `EVENT_LISTENER_PATH`. Treat that part as a separate, version-dependent integration until Oracle's release documentation for the exact artifact confirms it.
