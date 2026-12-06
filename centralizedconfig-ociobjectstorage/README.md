# Refreshing UCP after an OCI centralized configuration change

This Spring Boot sample demonstrates a UCP application alongside Oracle JDBC centralized configuration. It explains an optional OCI Object Storage event flow for the PDB relocation case, but does not implement a webhook receiver.

## Architecture

1. Store the JDBC connection configuration JSON in an OCI Object Storage bucket. Keep database passwords and wallets in OCI Vault and reference them from the JSON.
2. Add the OCI configuration provider and point the datasource or UCP JDBC URL at the configuration object. This is the configuration-only path; ordinary JDBC calls need not change.
3. If event-triggered reaction is required, configure Object Storage events, an OCI Events rule, and an OCI Notifications topic/subscription.
4. Provide a real HTTPS receiver that implements OCI Notifications' protocol and connects to a documented configuration refresh mechanism. This sample does not contain that receiver.
5. Treat configuration reload and UCP connection retirement as separate lifecycle operations. Verify the chosen driver and UCP behavior before relying on relocation automation.

OCI Events and Notifications provide at-least-once delivery. The receiving endpoint must tolerate duplicate events and retry safely. Do not treat an event as proof that the new database endpoint is healthy; validate new connections and retain an operational rollback path.

## Run against an Oracle Database

The app defaults to the `direct` profile so the existing demo deployment keeps working. For a direct wallet connection, set `TNS_ADMIN`, `DATABASE_URL`, `DB_USER`, and `DB_PASSWORD`. Do not copy private environment files into this directory or commit credentials.

```sh
export TNS_ADMIN=/secure/path/to/wallet
export DATABASE_URL='jdbc:oracle:thin:@your_service?TNS_ADMIN=/secure/path/to/wallet'
export DB_USER='your database user'
export DB_PASSWORD='your database password'
mvn spring-boot:run
```

Open `http://localhost:8080/` and select **Check database connection**, or call `GET /api/db/identity`. The endpoint runs a read-only query against `DUAL`. The blog draft is also available at `http://localhost:8080/blog.html`.

## Use OCI centralized configuration

For this path you need only the provider URL and OCI permissions for the app identity. The Object Storage JSON supplies the connection properties, so don't set `DB_USER` or `DB_PASSWORD` for the `centralized` profile.

```sh
SPRING_PROFILES_ACTIVE=centralized CENTRAL_CONFIG_JDBC_URL='jdbc:oracle:thin:@config-ociobject://<object-url-path>?AUTHENTICATION=OCI_INSTANCE_PRINCIPAL' mvn spring-boot:run
```

The sample's `/api/db/identity` endpoint is a read-only connection check, not an OCI Notifications webhook. The home page shows the two connection modes and links to the [config walkthrough](http://localhost:8080/blog.html#quickstart).

The original JDBC example also accepts the provider URL directly. In a clone of `oracle-samples/oracle-db-examples`, run:

```sh
cd java/jdbc-centralized-config
ORACLE_URL='jdbc:oracle:thin:@config-ociobject://<object-url-path>?AUTHENTICATION=OCI_INSTANCE_PRINCIPAL' mvn -q compile exec:java
```

## Sample scope

Oracle's [JDBC centralized configuration sample](https://github.com/oracle-samples/oracle-db-examples/tree/main/java/jdbc-centralized-config) demonstrates provider dependencies, provider URLs, a JSON example, a direct datasource, and a UCP helper. Use it for the smallest configuration-only setup. This directory adds a Spring Boot web shell, UCP datasource wiring, a read-only endpoint, and explanatory material; it does not contain credentials, tenancy identifiers, OCIDs, or a deployed OCI configuration.

The public OCI provider README does not document the `EVENT_LISTENER_PORT` / `EVENT_LISTENER_PATH` servlet described in the supplied design note. Confirm a supported listener in the exact provider release before using those options; otherwise build and operate a separate receiver. For many use cases, add `config_time_to_live` in seconds to the configuration object and avoid an event receiver. See [BLOG.md](BLOG.md) for the TTL tradeoff and webhook requirements.

## Configuration and security checklist

- Scope the Events rule to the configuration bucket/object and the event types needed (`Object - Update` and `Object - Delete`). A delete event should trigger an alert or fail-safe path, not silently continue with stale configuration indefinitely.
- Put the Events rule, topic, subscription, bucket, and application in the intended compartments. Grant only the IAM permissions required to manage those resources.
- Enable Object Storage object events on the bucket.
- For a custom HTTPS subscription, use a public endpoint with a trusted CA-issued certificate, implement confirmation and Basic Authentication behavior as documented by OCI Notifications, and meet the service delivery timeout. Reject unrelated event types and object resource IDs.
- Make event processing idempotent. Log event IDs and outcomes, but never log passwords, wallet contents, or complete secret-bearing configuration payloads.
- Keep JDBC remote-configuration filtering enabled. Store database passwords and wallet material in OCI Vault; grant the workload identity read access only to the required secrets and objects.
- Allow outbound access from the application to Object Storage and Vault, and inbound HTTPS from OCI Notifications to the webhook. Keep the database and application in the same VCN where appropriate; that assumption does not remove the need to secure the callback path.
- Confirm the exact UCP/JDBC release and supported refresh API in the target environment before production use. A configuration object update, a driver configuration-cache refresh, and retiring existing pooled connections are separate operations. The refresh behavior must be validated for the selected driver/UCP versions.

## OCI setup outline

1. Create or select the Object Storage bucket and enable **Emit Object Events** in its bucket details.
2. Upload the configuration JSON and verify that it contains the new PDB connect descriptor. Keep sensitive values in Vault references.
3. If you have implemented or verified a compatible receiver, create a Notifications topic and HTTPS custom URL subscription for that receiver. It must handle the OCI confirmation callback.
4. In OCI Events, create a rule in the compartment containing the bucket. Match Object Storage `Object - Update` and `Object - Delete` events and filter to the bucket (and object, if the current console/API exposes that filter).
5. Route the rule to the Notifications topic. Use least-privilege IAM policies for rule, topic, subscription, object, and Vault administration.
6. Deploy the receiver behind a trusted HTTPS endpoint. Verify subscription confirmation, event filtering, duplicate handling, and refresh behavior before relying on relocation automation. This sample's Spring Boot app does not currently implement that receiver.
7. Test with a non-production configuration object and confirm that newly borrowed connections reach the new service. Monitor pool health and event delivery before promoting the change.

OCI console labels and menus change over time. Consult the current OCI documentation linked in [BLOG.md](BLOG.md) and verify the event type names in the target tenancy.

## Local development

Use the existing `java/jdbc-centralized-config` project for a local provider smoke test. Never commit `.env` files, OCI API keys, wallet files, passwords, OCIDs from customer environments, or real Object Storage URLs. Use dedicated development resources and synthetic configuration values.
