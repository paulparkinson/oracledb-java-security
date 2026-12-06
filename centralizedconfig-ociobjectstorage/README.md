# Refreshing UCP after an OCI centralized configuration change

This Spring Boot sample uses UCP and documents the OCI Object Storage configuration webhook flow. It is designed for the PDB relocation case, where an updated configuration object can contain a new connect descriptor.

## Architecture

1. Store the JDBC connection configuration JSON in an OCI Object Storage bucket. Keep database passwords and wallets in OCI Vault and reference them from the JSON.
2. Configure Object Storage to emit object events.
3. Create an OCI Events rule for updates and deletes of the specific configuration object, then route matching events to an OCI Notifications topic.
4. Subscribe the OCI JDBC configuration provider's HTTPS webhook endpoint to that topic.
5. On a matching event, the provider evicts the affected cached configuration. On the next physical connection, JDBC reloads the current descriptor; verify how the chosen UCP version treats existing connections.

OCI Events and Notifications provide at-least-once delivery. The receiving endpoint must tolerate duplicate events and retry safely. Do not treat an event as proof that the new database endpoint is healthy; validate new connections and retain an operational rollback path.

## Run against an Oracle Database

The application reads its JDBC URL, wallet location, username, and password from environment variables. Set `TNS_ADMIN` to the wallet directory for a wallet-based connection. Do not copy private environment files into this directory or commit credentials.

```sh
export TNS_ADMIN=/secure/path/to/wallet
export DATABASE_URL='jdbc:oracle:thin:@your_service?TNS_ADMIN=/secure/path/to/wallet'
export DB_USER='your database user'
export DB_PASSWORD='your database password'
mvn spring-boot:run
```

Open `http://localhost:8080/` and select **Check database connection**, or call `GET /api/db/identity`. The endpoint runs a read-only query against `DUAL`. The blog draft is also available at `http://localhost:8080/blog.html`.

For OCI event delivery, set `CENTRAL_CONFIG_JDBC_URL` to the provider URL for your Object Storage configuration object, including the `EVENT_LISTENER_PORT` and `EVENT_LISTENER_PATH` options. A provider URL is intentionally not committed because it identifies a tenancy resource. The provider's built-in HTTPS listener must be exposed at the path and port configured in that URL, normally through TLS termination at the application ingress. The sample's `/api/db/identity` endpoint is a read-only connectivity check.

## Sample scope

The repository already contains [jdbc-centralized-config](../jdbc-centralized-config), which demonstrates JDBC configuration-provider dependencies and provider URLs. Use that example for the JDBC URL and provider setup. This directory focuses on the OCI event-to-UCP workflow and its deployment requirements; it does not contain credentials, tenancy identifiers, OCIDs, or a deployed OCI configuration.

The OCI provider supplies a webhook servlet. Configure its listener with `EVENT_LISTENER_PORT` and `EVENT_LISTENER_PATH` in the provider URL. Subscribe that HTTPS endpoint to an OCI Notifications topic. The endpoint must be reachable over HTTPS with a certificate trusted by OCI Notifications. If the application is private, expose it through an approved ingress/API Gateway path or use an alternative supported OCI action that can reach the private application.

## Configuration and security checklist

- Scope the Events rule to the configuration bucket/object and the event types needed (`Object - Update` and `Object - Delete`). A delete event should trigger an alert or fail-safe path, not silently continue with stale configuration indefinitely.
- Put the Events rule, topic, subscription, bucket, and application in the intended compartments. Grant only the IAM permissions required to manage those resources.
- Enable Object Storage object events on the bucket.
- Use TLS for the subscription endpoint. Authenticate requests at the application edge, validate the OCI Notifications subscription handshake, and reject unrelated event types and object resource IDs.
- Make event processing idempotent. Log event IDs and outcomes, but never log passwords, wallet contents, or complete secret-bearing configuration payloads.
- Keep JDBC remote-configuration filtering enabled. Store database passwords and wallet material in OCI Vault; grant the workload identity read access only to the required secrets and objects.
- Allow outbound access from the application to Object Storage and Vault, and inbound HTTPS from OCI Notifications to the webhook. Keep the database and application in the same VCN where appropriate; that assumption does not remove the need to secure the callback path.
- Confirm the exact UCP/JDBC release and supported refresh API in the target environment before production use. A configuration object update, a driver configuration-cache refresh, and retiring existing pooled connections are separate operations. The refresh behavior must be validated for the selected driver/UCP versions.

## OCI setup outline

1. Create or select the Object Storage bucket and enable **Emit Object Events** in its bucket details.
2. Upload the configuration JSON and verify that it contains the new PDB connect descriptor. Keep sensitive values in Vault references.
3. In OCI Notifications, create a topic in the intended compartment and add an HTTPS subscription for the provider webhook URL. The provider handles the OCI confirmation callback.
4. In OCI Events, create a rule in the compartment containing the bucket. Match Object Storage `Object - Update` and `Object - Delete` events and filter to the bucket (and object, if the current console/API exposes that filter).
5. Route the rule to the Notifications topic. Use least-privilege IAM policies for rule, topic, subscription, object, and Vault administration.
6. Deploy the Spring Boot application behind a trusted HTTPS endpoint that routes the configured webhook path and port to the provider's listener. Verify subscription confirmation, event filtering, duplicate handling, and refresh behavior before relying on relocation automation.
7. Test with a non-production configuration object and confirm that newly borrowed connections reach the new service. Monitor pool health and event delivery before promoting the change.

OCI console labels and menus change over time. Consult the current OCI documentation linked in [BLOG.md](BLOG.md) and verify the event type names in the target tenancy.

## Local development

Use the existing `java/jdbc-centralized-config` project for a local provider smoke test. Never commit `.env` files, OCI API keys, wallet files, passwords, OCIDs from customer environments, or real Object Storage URLs. Use dedicated development resources and synthetic configuration values.
