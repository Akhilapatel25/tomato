# Step 5 Spec: Build, Verification, Deployment & Submission

## Scope
Containerize the Spring Boot service, verify all endpoints & tests against real Postgres + Redis, document the project in `README.md`, and deploy publicly before the deadline.

---

## 1. Build & Containerization
- **`Dockerfile`** (multi-stage):
  - Stage 1: `maven:3.9-eclipse-temurin-17` → `mvn clean package -DskipTests`
  - Stage 2: `eclipse-temurin:17-jre-alpine` → runs `java -jar app.jar` (exposes `$PORT`, default `8080`).
- **Maven Wrapper (`mvnw`)**:
  - Generate `./mvnw` via Dockerized Maven so anyone can build/test without a global Maven install.

---

## 2. README.md Documentation
Must include:
1. **Architecture Overview**: Diagram + explanation of async dispatch queue, Redis GEO + 60s TTL, and PostgreSQL row-locking.
2. **Walkthrough Answers**:
   - *How double assignment is prevented*: `FOR UPDATE` row locks on `dispatch_offers`, `orders`, and `riders` + partial unique index `uq_dispatch_offers_pending_order`.
   - *What happens on accept after timeout*: Rejected with `409 Conflict` (`OFFER_EXPIRED`); reaper re-queues order for next rider.
   - *How location writes scale*: O(log N) Redis `GEOADD` + `SET EX 60` in memory without heavy DB writes per ping.
3. **API & SSE Tracking Contract**: Endpoint list, `/docs` OpenAPI link, and SSE event schema (`snapshot`, `status_update`, `location_update`).
4. **Local Run & Simulator Commands**: `docker-compose up`, `./mvnw test`, and `python3 scripts/simulate.py`.

---

## 3. Live Deployment & Environment Variables
Deploy to Railway / Render / Fly.io (with managed PostgreSQL + Redis):
- `PORT=8080`
- `DATABASE_URL=jdbc:postgresql://...`
- `DATABASE_USERNAME=...`
- `DATABASE_PASSWORD=...`
- `REDIS_HOST=...`
- `REDIS_PORT=...`
- `REDIS_PASSWORD=...`
- `JWT_SECRET=<strong-random-32+-byte-secret>`
- `WEBHOOK_SECRET=whsec_aiopen_r2_test`
- `ENABLE_EVAL_HOOKS=true`
- `LLM_API_KEY=<optional>`

---

## 4. Pre-Submission Smoke Checklist
- [ ] `GET /health` returns `200` with `postgres: up`, `redis: up`.
- [ ] `GET /docs` loads Swagger UI with all endpoints documented.
- [ ] `POST /api/eval/actors` creates actors and returns valid JWTs.
- [ ] `POST /api/orders` + `Idempotency-Key` creates order and replays idempotently.
- [ ] `POST /api/payments/webhook` rejects forged/stale signatures (`401`) and accepts valid `whsec_aiopen_r2_test` signatures (`200`), moving order `PLACED → ACCEPTED`.
- [ ] `POST /api/orders/:id/status` (`READY`) triggers async dispatch; `GET /api/riders/:id/offers` lists offer; `POST /api/riders/:id/offers/:offerId/accept` assigns rider with zero double-assignment.
- [ ] `GET /api/orders/:id/track` streams live SSE events + ETA.
- [ ] `POST /api/support/ask` returns grounded answer + `delay_classification`.
- [ ] Public GitHub repo pushed + live URL stays up until **31 Jan**.
