# Refresh Oracle UCP connections after an OCI configuration change

**Subtitle:** Combine JDBC centralized configuration, OCI Object Storage events, Notifications, and the provider's HTTPS webhook listener to respond to PDB relocation.

**Featured image / cover:** [Placeholder: Oracle AI Database branded technical diagram showing an OCI Object Storage configuration object flowing through OCI Events and Notifications to the OCI JDBC provider webhook embedded in a Spring Boot app, which refreshes configuration used by UCP.]

**Alt text:** Diagram of an OCI Object Storage configuration update triggering an OCI Events rule and Notifications HTTPS subscription, then reaching the OCI JDBC provider webhook listener in a Spring Boot application that refreshes configuration used by UCP for a relocated PDB.

**Production note:** Create a clean technical diagram using the approved Oracle blog cover template, Oracle-compatible colors, and sparse service icons. Do not use a purely AI-generated image.

## Key Takeaways

- JDBC centralized configuration can keep an application's connection descriptor in OCI Object Storage.
- OCI Events can detect configuration object updates and route matching events through Notifications.
- The OCI JDBC provider includes a webhook listener that can evict cached configuration after an Object Storage event.
- Secure delivery, idempotency, and version-specific refresh behavior must be validated before production use.

When a PDB relocation changes a database service address, applications can avoid a fleet-wide manual edit by reading their JDBC connection details from centralized configuration. OCI Object Storage can emit object events, while OCI Events and Notifications can deliver a change signal to an application's HTTPS endpoint. The application then coordinates refresh behavior for the JDBC configuration cache and UCP pool.

The design has an important boundary: changing a JSON object, refreshing a driver's cached configuration, and retiring existing pooled connections are distinct steps. Confirm that the Oracle JDBC and UCP versions used by the application support the required refresh path, and test the complete sequence in a non-production environment.

## How the event flow works

The application uses an Oracle JDBC centralized configuration URL that points to a JSON object in OCI Object Storage. That document contains a connect descriptor and may refer to OCI Vault for secrets. OCI Object Storage emits an event when the object changes. An OCI Events rule matches the object event and routes it to an OCI Notifications topic. The Oracle JDBC OCI configuration provider includes a servlet that accepts Notifications HTTPS callbacks and evicts the matching cached configuration. The servlet runs with the Spring Boot web application when the provider listener options are configured.

The endpoint validates and filters the event, then invokes the application's configured refresh procedure. UCP retires or refreshes affected connections according to the tested pool lifecycle behavior; future physical connections use the current centralized configuration.

```text
OCI Object Storage object update
          │
          ▼
      OCI Events rule ──► OCI Notifications topic ──► Provider webhook servlet
                                                         │
                                                         ▼
                                        JDBC config cache eviction
                                                         │
                                                         ▼
                                  Next physical connection reads new URL
                                                         │
                                                         ▼
                                                  Relocated PDB
```

OCI Events rules match service events and route them to supported actions. For an HTTPS callback, use a Notifications topic with an HTTPS subscription. The JDBC OCI provider starts its embedded servlet when `EVENT_LISTENER_PORT` is set in the provider URL; `EVENT_LISTENER_PATH` controls the path and defaults to `/`. Configure the HTTPS subscription to reach that listener through the application's trusted TLS ingress. See [OCI Events getting started](https://docs.oracle.com/en-us/iaas/Content/Events/Concepts/eventsgetstarted.htm) and [OCI Notifications](https://docs.oracle.com/en-us/iaas/Content/Notification/Concepts/notificationoverview.htm).

## Prepare centralized JDBC configuration

Use the existing [JDBC centralized configuration sample](../jdbc-centralized-config) for the provider dependency and JDBC URL pattern. Store the connection descriptor in the JSON object. Keep database passwords and wallet material in OCI Vault, granting the application identity access only to the required object and secrets.

The connection URL identifies the OCI Object Storage provider and the configuration object's HTTPS URL. Confirm the current provider release and authentication options in the [Oracle JDBC documentation for service provider extensions](https://docs.oracle.com/en/database/oracle/oracle-database/26/jjdbc/JDBC-service-provider-extensions.html) and the [OCI centralized configuration naming parameters](https://docs.oracle.com/en/database/oracle/oracle-database/26/netrf/centralized-configuration-provider-naming-parameters.html).

## Configure OCI event delivery

1. Create or select the Object Storage bucket. Enable **Emit Object Events** in the bucket settings and upload the JSON configuration object.
2. Create an OCI Notifications topic in the intended compartment.
3. Add an HTTPS subscription using the application's externally reachable TLS endpoint. Complete the subscription confirmation flow.
4. Create an OCI Events rule in the bucket's compartment. Match Object Storage `Object - Update` and `Object - Delete` events, and narrow the rule to the intended bucket and configuration object where supported.
5. Set the rule action to publish to the Notifications topic.
6. Verify the full delivery path with a test object update and inspect Events and Notifications delivery status.

Console placement and wording may change. The current [OCI Events setup guide](https://docs.oracle.com/en-us/iaas/Content/Events/Concepts/eventsgetstarted.htm) describes the current console flow. Event producers and event types are listed in [OCI Events service event producers](https://docs.oracle.com/en-us/iaas/Content/Events/Reference/eventsproducers.htm).

## Configure the UCP Webhook in Spring Boot

Choose the container first. This sample uses Spring Boot with its embedded servlet container. Add the Oracle JDBC OCI configuration provider to the application, declare UCP as the datasource type, and configure the provider URL with the Object Storage object URL plus `EVENT_LISTENER_PORT` and `EVENT_LISTENER_PATH`. The provider starts its webhook servlet in the application container. Route that path through the HTTPS ingress to the listening port.

Keep the endpoint-specific provider URL in an environment variable rather than source control:

```properties
spring.datasource.type=oracle.ucp.jdbc.PoolDataSource
spring.datasource.url=${CENTRAL_CONFIG_JDBC_URL}
```

Set `CENTRAL_CONFIG_JDBC_URL` to the `config-ociobject` provider URL for the Object Storage JSON object, with listener options supported by the provider release. Use a dedicated port/path for this object and map the HTTPS subscription to that listener. For local connection verification, set `DATABASE_URL` to the appropriate wallet alias; an OCI event deployment uses the centralized provider URL.

1. Create a Notifications topic and an HTTPS subscription whose URL maps to the provider listener.
2. Accept the subscription confirmation using the `ConfirmationURL` callback sent by OCI Notifications. The built-in provider servlet handles this flow.
3. Create an Events rule for Object Storage `Object - Update` and `Object - Delete`; select Notifications as its action and choose the topic.
4. Update the object and confirm that a later physical connection resolves the new descriptor.
5. Review UCP lifecycle behavior for active connections and verify the complete refresh sequence for your driver/UCP versions.

The configuration-provider design describes a public cache `remove(location)` operation used by the webhook. Cache eviction means the next lookup fetches updated configuration; it does not necessarily close existing pooled sessions. In the supplied design note, `config_refresh_drain_pool` is not supported by JDBC/UCP for the referenced release. Validate active-connection behavior in the target release rather than assuming an object update drains the pool. See the [UCP documentation](https://docs.oracle.com/en/database/oracle/oracle-database/26/jjucp/introduction.html) for pool administration behavior.

## Secure the callback and credentials

Use TLS with a certificate trusted by OCI Notifications. Limit network ingress to the intended callback path where possible, and place the app behind an approved gateway or load balancer if it runs on a private subnet. Validate the request according to OCI Notifications' current HTTPS subscription protocol and reject unrelated event types or resource IDs.

Use workload identity or a dedicated OCI principal with least-privilege access to the configuration object and Vault secrets. Keep remote configuration filtering enabled. Do not put database passwords, wallet contents, private keys, or bearer tokens in the event payload or application logs. Protect the configuration object with narrowly scoped IAM policies and retain a reviewed rollback version.

## Test before using PDB relocation automation

Use a non-production bucket, configuration object, database service, and application deployment. Update the object to a known test descriptor, verify event delivery and duplicate handling, and then confirm that new connections use the intended descriptor. Also test a deleted object, a malformed event, a notification outage, a Vault permission failure, and a database connection failure. Monitor pool health and provide an operator-visible alert and rollback procedure.

OCI Events and Notifications are at-least-once event delivery systems, so the receiver must be idempotent and observable. See [OCI Events overview](https://docs.oracle.com/en-us/iaas/Content/Events/Concepts/eventsoverview.htm).

## Frequently asked questions

### Does an OCI Events rule post directly to any webhook?

No. Route the event to a Notifications topic and configure an HTTPS subscription, or use another supported OCI action such as a Function.

### Does updating the object immediately replace active database sessions?

No. The configuration cache and existing UCP connections have separate lifecycles. Confirm the supported refresh and connection-retirement behavior for the exact JDBC and UCP versions in use.

### Should the database password be in the JSON object?

Keep secrets in OCI Vault and reference them from the centralized configuration. Grant the application only the access it needs.

### What should happen if the webhook receives an event twice?

The endpoint should safely deduplicate or repeat the refresh operation. OCI event delivery can retry, so the handler must be idempotent.
