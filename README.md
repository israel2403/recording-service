# Recording service

The recording API stores a contributor's draft and up to three distinct mono PCM16
WAV takes. Endpoints under `/api/v1` require a JWT with the `CONTRIBUTOR` role.
The service checks ES384 signatures using the identity JWKS and requires
`nahuatl-corpus` as issuer and audience.

- `GET /api/v1/catalog/categories` and `GET /api/v1/catalog/variants` list active
  catalog entries. Use their ETags with `If-None-Match`. The seed lists are provisional.
- `POST /api/v1/contributions` accepts a client UUID and metadata. A retry with the
  same UUID returns `RESOURCE_ALREADY_EXISTS` with `meta.sameContent`.
- `GET /api/v1/contributions/{id}?include=takes` returns the draft and its takes.
  Read `data.meta.version` after uploads, then send that version with a
  `status: SUBMITTED` PATCH. A repeat submission returns the existing result.
- `PUT /api/v1/contributions/{id}/takes/{n}/audio` accepts `audio/wav` with
  `Content-Digest: sha-256=:<base64>:`. A retry with the existing digest returns the
  stored take. `GET` on the same path streams the original and supports single byte
  ranges. Cleaned audio is unavailable in this phase.
- `DELETE /api/v1/contributions/{id}` discards a draft in `RECEIVING`.

Metadata requests and error responses use JSON:API. PostgreSQL stores ownership,
versions, take digests, and contribution events. Originals are immutable files
under `recording.storage-root` (default `/var/lib/recordings`). The volume needs
POSIX permissions and hard links so the service can publish files atomically
without overwriting an existing digest. Abandoned drafts can leave unreferenced
originals because the same content may be referenced by another draft.

Use `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`,
`SPRING_DATASOURCE_PASSWORD`, and `IDENTITY_JWKS_URI` to configure dependencies.
`recording.max-take-bytes` and `recording.max-duration-ms` can lower the shared caps.

Run `./gradlew test` for unit, Testcontainers, WireMock, and Cucumber checks.
The JSON:API test snapshots under `src/test/resources/contracts` come from the
`nahuatl-shared` 0.2.0 fixtures.

## Structured logs

Console logs use ECS JSON. Set `LOG_ENVIRONMENT` to the deployment environment
and use `LOG_FORMAT=` (an empty value) for plain text locally. Requests echo a
validated or generated `X-Request-Id`. Search for the same value in the
`request.id` log field. Request-completion messages include only the response
status; API error identifiers and documents retain their existing format.

When phase 3 event producers and consumers are wired for correlation, the
producer will carry the originating ID in the Kafka record header
`request-id`. The consumer will validate it, set `request.id` while processing
and clear it afterward. This phase changes HTTP correlation only.

Recording events are consumed from Kafka via `recording.contributions`. The transactional outbox and relay retain sequence ordering and publication acknowledgments. The retired internal HTTP events endpoint is denied by the standard security policy.
