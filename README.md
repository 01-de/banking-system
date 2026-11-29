# Banking System

A microservices-based banking backend: account management, money transfers with fraud detection
and OTP verification, Stripe-backed deposits, and email notifications — built with Spring Boot,
Kafka (Redpanda), PostgreSQL, and Redis, deployed on Kubernetes.

## Contents

- [Services](#services)
- [Frontend](#frontend)
- [Tech stack](#tech-stack)
- [Running locally](#running-locally)
- [API overview](#api-overview)
- [Architecture](#architecture)
  - [Request journey](#request-journey-synchronous-path)
  - [Authentication model](#authentication-model)
  - [Saga pattern: choreography, not orchestration](#saga-pattern-choreography-not-orchestration)
  - [Event delivery and failure handling](#event-delivery-and-failure-handling)
  - [Email notifications](#email-notifications)
  - [CI/CD](#cicd)

## Services

| Service | Port | Owns | Talks to |
|---|---|---|---|
| `api-gateway` | 8080 | Routing, JWT validation, rate limiting | All backend services (HTTP) |
| `auth-service` | 8086 | Users, JWT issuance, internal service tokens | `bank_auth_db`, Redis |
| `account-service` | 8081 | Accounts, balances | `bank_account_db`, Kafka |
| `transaction-service` | 8082 | Transfers, deposits, saga orchestration-by-choreography | `bank_transaction_db`, `account-service`, `auth-service`, Kafka, Redis |
| `fraud-detection-service` | 8084 | Fraud/velocity checks | `account-service`, `auth-service`, Kafka, Redis |
| `payment-service` | 8083 | Stripe deposits | `bank_payment_db`, Stripe, `account-service`, `auth-service`, Kafka, Redis |
| `notification-service` | 8085 | Email alerts | Kafka, SMTP (Gmail) |

Each service is its own Spring Boot app, its own Docker image, its own Kubernetes Deployment +
Service, in the `banking-system` namespace. Shared code (JWT utilities, security converters) lives
in `auth-common`, built as a local Maven dependency the other services install before their own
build.

## Frontend

The client for this backend lives in a separate repo:
[`01-de/banking-system-frontend`](https://github.com/01-de/banking-system-frontend) (TypeScript),
deployed at [banking-system-frontend-gamma.vercel.app](https://banking-system-frontend-gamma.vercel.app)
and hosted on Vercel. It talks to this backend exclusively through `api-gateway`
(`https://44.215.226.222.nip.io`) — its Vercel origin is one of the two allowed origins in the
gateway's CORS config (`api-gateway/src/main/resources/application.yaml`), alongside
`http://localhost:5173` for local frontend development.

## Tech stack

- **Language / framework**: Java 17, Spring Boot, Spring Cloud Gateway, Spring Cloud OpenFeign
- **Messaging**: Apache Kafka (Redpanda in production, `confluentinc/cp-kafka` locally)
- **Data**: PostgreSQL (one database per service), Redis (rate limiting, OTP storage, fraud
  counters, service-token caching)
- **Auth**: RSA-signed JWTs (RS256) — user login tokens and short-lived internal service tokens
- **Payments**: Stripe
- **Email**: Gmail SMTP
- **Infra**: Docker, Kubernetes, nginx Ingress + cert-manager (Let's Encrypt), GitHub Actions CI/CD

## Running locally

Requires Docker and Docker Compose.

1. Copy `.env` and fill in the required values (see below), or export them in your shell.
2. From the repo root:
   ```bash
   docker compose up --build
   ```
   This starts Postgres, Redis, Kafka + Zookeeper, and all seven services, wired together on a
   shared Docker network. Each service also has local defaults (`localhost:5432`,
   `localhost:9092`, etc.) if you'd rather run an individual service outside Compose via
   `./mvnw spring-boot:run` from its own directory.

### Environment variables

`docker-compose.yml` sets most per-service config directly (DB URLs, internal service URLs,
Kafka/Redis hosts). The values it pulls from your shell/`.env` are the secrets:

| Variable | Used by | Purpose |
|---|---|---|
| `JWT_PRIVATE_KEY` | auth-service | Signs issued JWTs (RSA private key, PEM) |
| `JWT_PUBLIC_KEY` | every service | Verifies JWTs (RSA public key, PEM) |
| `TRANSACTION_SERVICE_SECRET` | auth-service, transaction-service | Internal service-token credential |
| `FRAUD_DETECTION_SERVICE_SECRET` | auth-service, fraud-detection-service | Internal service-token credential |
| `PAYMENT_SERVICE_SECRET` | auth-service, payment-service | Internal service-token credential |
| `STRIPE_SECRET_KEY` | payment-service | Stripe API key |
| `STRIPE_WEBHOOK_SECRET` | payment-service | Verifies incoming Stripe webhook signatures |
| `MAIL_USERNAME` / `MAIL_PASSWORD` | notification-service | Gmail SMTP sender account + app password |

> `docker-compose.yml` currently doesn't wire `PAYMENT_SERVICE_SECRET` or the Redis/account-service
> URLs into `payment-service`, since those were added after the compose file — add them there if
> you need the deposit-email flow to work locally end-to-end.

Generate an RSA key pair for the JWT variables with:
```bash
openssl genrsa -out private.pem 2048
openssl rsa -in private.pem -pubout -out public.pem
```

## API overview

All routes below are served through `api-gateway` (`http://localhost:8080` locally). Public routes
need no `Authorization` header; everything else needs `Authorization: Bearer <access-token>` from
`/api/v1/auth/login`.

**auth-service** — `/api/v1/auth` *(public)*
- `POST /register`, `POST /login`, `POST /refresh`, `POST /logout`
- `POST /service-token` — internal use only (service-to-service auth)

**account-service** — `/api/v1/accounts`
- `POST /` — create account
- `GET /`, `GET /{accountNumber}`, `GET /{accountNumber}/balance`
- `PUT /{accountNumber}/block`, `PUT /{accountNumber}/unblock` — admin only
- `PUT /{accountNumber}/deduct`, `PUT /{accountNumber}/credit` — internal service calls only

**transaction-service** — `/api/v1/transactions`
- `POST /transfer` — initiate a transfer
- `GET /{transactionId}`, `GET /history/{accountNumber}`
- `POST /{transactionId}/verify` — submit OTP for a flagged transfer

**payment-service** — `/api/v1/payments`
- `POST /create-order` — start a Stripe deposit
- `GET /{paymentId}`
- `POST /webhook` *(public — verified via Stripe signature, not JWT)*

## Architecture

![Architecture diagram](docs/Architecture_Diagram_Overview.png)

### Request journey (synchronous path)

```
Client
  │ HTTPS
  ▼
Ingress (nginx controller, TLS via cert-manager + Let's Encrypt)
  │  host: 44.215.226.222.nip.io → Service api-gateway:8080
  ▼
api-gateway
  │  CORS → JWT auth (RSA public key) → Redis-backed rate limit → path routing
  ├─ /api/v1/auth/**         → auth-service:8086         (public, no JWT required)
  ├─ /api/v1/accounts/**     → account-service:8081
  ├─ /api/v1/transactions/** → transaction-service:8082
  └─ /api/v1/payments/**     → payment-service:8083       (webhook path is public)
```

TLS terminates at the ingress. Everything from `api-gateway` inward travels as plain HTTP over the
cluster's internal network (Kubernetes Service DNS: `http://<service-name>:<port>`).

#### Kubernetes mechanics per pod

- Config comes from two sources: the `infra-config` ConfigMap (non-secret: Kafka brokers, Redis
  host, internal service URLs) and the `app-secrets` Secret (credentials: DB, JWT keys, Stripe
  keys, Kafka creds, internal service-to-service secrets, mail credentials).
- `startupProbe` / `readinessProbe` / `livenessProbe` all hit `/actuator/health` — a pod only
  receives traffic once its Spring Boot app reports healthy.
- Every Deployment currently runs `replicas: 1` with `strategy: Recreate` — there is no redundancy;
  a pod restart or a deploy causes a brief full outage for that service while the old pod
  terminates and the new one boots.
- The whole cluster is a single node — a node-level failure takes down everything, not just one
  service.

### Authentication model

Two separate trust chains, both RSA-signed JWTs verified with the same public key
(`JWT_PUBLIC_KEY`), issued by `auth-service` (holds the private key):

1. **User tokens** — issued at login (`/api/v1/auth/login`), carry the user's identity/roles,
   used by the frontend calling through `api-gateway`.
2. **Service tokens** — issued via `/api/v1/auth/service-token`, authenticated by a
   `serviceId`/`serviceSecret` pair registered in `auth-service`'s
   `internal.service-credentials` map (currently: `transaction-service`, `fraud-detection-service`,
   `payment-service`). Used for service-to-service Feign calls (e.g. `transaction-service` →
   `account-service`). Each caller caches its token in Redis under
   `service-token:<service-name>` until just before expiry (`ServiceTokenProvider`).

`account-service` and other internal endpoints don't distinguish user vs. service tokens by role —
they just require `anyRequest().authenticated()` at the filter-chain level. Per-endpoint
authorization narrows this further with method security, e.g. `AccountController`'s
`deductBalance`/`creditBalance` require `hasRole('SERVICE')`. This proves the caller is *some*
pre-registered internal service holding a validly-signed token — it does not verify *which*
specific service by name; there's no per-caller allowlist on individual endpoints.

### Saga pattern: choreography, not orchestration

![Saga pattern for distributed transactions](docs/Saga_Pattern_for_Distributed_Transactions.svg)

There is no central saga coordinator. Every service reacts to Kafka events it's subscribed to and
publishes its own next event — no service issues explicit "do X" commands to another. (Log lines
say "SAGA START" / "SAGA STEP 2" / "SAGA COMPENSATION" in `TransactionService.java`, but that's
naming, not an orchestrator class.)

#### Transfer saga (with fraud/OTP branch)

```
transaction-service                fraud-detection-service          notification / account-service
        │
        │  POST /transactions/transfer
        │  deductBalance(sender) [sync, Feign]
        │  save Transaction(PROCESSING)
        │
        │──publish "transaction.initiated"──▶│
        │                                    │  checkTransaction()
        │                                    │  - velocity check (Redis)
        │                                    │  - suspicious-amount check (Redis)
        │                                    │  - getAccountBalance (Feign → account-service)
        │
        │             ┌──── clean ───────────┤
        │◀── "fraud.check.clean" ────────────┘
        │   processCleanResult() → completeTransaction()
        │
        │             ┌──── suspicious ──────┤
        │◀── "verification.required" ────────┘
        │   set status PENDING_VERIFICATION
        │   generate OTP, store in Redis (5 min TTL)
        │   fetch email (Feign → account-service)
        │──publish "transaction.otp.generated"────────────────────▶ notification-service
        │                                                            emails the OTP
        │
        │   (user calls POST /transactions/{id}/verify-otp)
        │   OTP correct  → completeTransaction()
        │   OTP wrong    → blockAccountAndCompensate()
        │                    - publish "fraud.detected" ───────────▶ account-service blocks account
        │                    - creditBalance(sender) [sync, compensate]
        │                    - publish "transaction.refunded" ─────▶ notification-service alerts
        │   OTP expired  → compensateTransaction() (same refund path, different reason)
        │
        │  completeTransaction():
        │   - status = COMPLETED
        │   - fetch sender + receiver email (Feign → account-service)
        │──publish "transaction.completed" ──────────────────────────▶ account-service credits receiver
        │                                                            notification-service sends debit/credit alerts
        │
        │             ┌──── check errored ───┤
        │◀── "fraud.check.failed" ───────────┘  (exception during checkTransaction)
        │   processFraudCheckFailure() → compensateTransaction()
```

Every step is safe to run twice, because events are delivered at least once (see
[Event delivery](#event-delivery-and-failure-handling)):

- `account-service` de-duplicates `transaction.completed` with a `CreditedTransaction` marker
  inserted in the same DB transaction as the credit, so a redelivery can't double-credit and a
  failed credit can be retried.
- Refunds credit with `referenceId = "refund:<txId>"` (`PUT /accounts/{n}/credit?referenceId=…`),
  which `account-service` applies at most once.
- If `verification.required` arrives twice concurrently, the status flip to `PENDING_VERIFICATION`
  is saved with optimistic locking (`@Version` on `Transaction`) and the loser is dropped. A
  redelivery after a partial failure resumes: the OTP is stored with `setIfAbsent`, so the same
  code is re-sent rather than replaced.

#### Deposit saga (Stripe)

```
Stripe                     payment-service                 transaction-service        notification-service
  │  webhook: payment_intent.succeeded
  │──────────────────────▶│  verify signature (webhook secret)
  │                       │  Payment → COMPLETED
  │                       │  fetch email (Feign → account-service)
  │                       │──publish "payment.completed"──▶│  processDeposit()
  │                       │                                 │   - creditBalance(account) [sync]
  │                       │                                 │   - save Transaction(DEPOSIT, COMPLETED)
  │                       │                                 │     idempotencyKey = "payment:" + paymentId
  │                       │──────────────────────────────────────────────────────────▶│ emails "PAYMENT COMPLETED"
  │
  │  webhook: payment_intent.payment_failed
  │──────────────────────▶│  Payment → FAILED
  │                       │──publish "payment.failed"──────────────────────────────▶│ emails "PAYMENT FAILED"
```

`processDeposit` checks for an existing transaction with the same `payment:<paymentId>`
idempotency key first, and credits with that key as its `referenceId`, so a duplicate delivery
never credits twice.

The webhook answers `200` only once the status change and its event are recorded. It answers
`400` for an invalid signature and `500` for a processing failure, which Stripe retries for up to
3 days. Both handlers skip a payment already in the target status.

#### Kafka topic map

| Topic | Producer | Consumer(s) |
|---|---|---|
| `transaction.initiated` | transaction-service | fraud-detection-service |
| `verification.required` | fraud-detection-service | transaction-service |
| `transaction.otp.generated` | transaction-service | notification-service |
| `fraud.check.clean` | fraud-detection-service | transaction-service |
| `fraud.check.failed` | fraud-detection-service | transaction-service |
| `transaction.completed` | transaction-service | account-service, notification-service |
| `fraud.detected` | transaction-service | account-service, notification-service |
| `transaction.refunded` | transaction-service | notification-service |
| `payment.completed` | payment-service | transaction-service, notification-service |
| `payment.failed` | payment-service | notification-service |

All Kafka producers use `acks=all`, `enable.idempotence=true`, `retries=3`. All consumers run at
Spring Boot's default concurrency (1 thread per listener, per pod).

### Event delivery and failure handling

**Publishing — transactional outbox.** `transaction-service` and `payment-service` never send a
state-change event straight to Kafka. They write it to an `outbox_event` table **in the same DB
transaction** as the state change (`OutboxService.enqueue`, `Propagation.MANDATORY`), so the two
commit or roll back together. `OutboxPublisher` polls every 500 ms, locks a batch with
`FOR UPDATE SKIP LOCKED`, sends each record and waits for the broker's ack, then marks it
published. On a failure it stops the batch, which preserves order, and retries on the next poll.
Rows still unsent after 10 attempts are logged as warnings. Published rows are deleted after 7
days.

| Event | How it's published |
|---|---|
| `transaction.initiated`, `transaction.completed`, `transaction.refunded`, `fraud.detected` | Outbox (transaction-service) |
| `payment.completed`, `payment.failed` | Outbox (payment-service) |
| `transaction.otp.generated` | Direct send, awaited. Kept out of the DB so OTPs are never stored; a failed send throws, and the resumable handler re-sends the same OTP on retry |
| `verification.required`, `fraud.check.clean`, `fraud.check.failed` | Direct send, awaited (fraud-detection-service has no DB). A failed result falls back to `fraud.check.failed`, which refunds the transfer |

**Consuming — retries and dead-letter topics.** Listeners in `account-service` and
`transaction-service` don't swallow exceptions. A failing record is retried 3 times, 1 s apart
(`KafkaConsumerConfig`), then published to `<topic>.DLT`. A malformed payload or an unknown
transaction (`IllegalArgumentException`) goes straight to the DLT. The DLT topics are created on
startup: `transaction.completed.DLT`, `fraud.detected.DLT`, `verification.required.DLT`,
`fraud.check.clean.DLT`, `fraud.check.failed.DLT` and `payment.completed.DLT`. This needs
topic-create permission on the broker; otherwise create them by hand. Nothing replays DLT records
automatically. Inspect them with e.g. `rpk topic consume transaction.completed.DLT`.

**Guarantee: at-least-once.** A crash after the broker acks but before the outbox row is marked
published re-sends the event, and a retried listener may re-run. Every consumer is idempotent
(see the saga notes above), so duplicates are harmless, except that `notification-service` may
occasionally send a duplicate email.

### Email notifications

`notification-service` is a pure Kafka consumer with no database. It sends real emails via Gmail
SMTP (`spring-boot-starter-mail`, `JavaMailSender`). Since none of the event producers originally
carried a customer's email address, `transaction-service` and `payment-service` each resolve the
relevant account's email via a Feign call to `account-service` (`GET /api/v1/accounts/{accountNumber}`)
at the moment they publish an event, and embed it directly in the Kafka payload (`email` field, or
`senderEmail`/`receiverEmail` for the two-party `transaction.completed` event). This keeps
`notification-service` itself simple — it just reads whatever email is on the payload and sends.

### CI/CD

- **CI** (`.github/workflows/ci.yml`, every push/PR): builds `auth-common`, then per service —
  spins up ephemeral Postgres + Redis containers, creates the per-service test databases, runs
  `mvn test` with dummy secrets/keys injected as env vars.
- **CD** (`.github/workflows/cd.yml`, push to `main` only): builds & pushes all 7 Docker images to
  GHCR (`ghcr.io/01-de/banking-system-<service>`, tagged `:latest` and `:sha-<commit>`), applies
  `namespace.yaml` / `configmap-infra.yaml` / `cluster-issuer.yaml`, recreates the `app-secrets`
  Secret from GitHub Actions secrets, applies every service's `deployment.yaml` + `service.yaml` +
  `ingress.yaml`, then `kubectl set image` + `kubectl rollout status` per service.
- There is no staging environment or approval gate — every merge to `main` deploys straight to the
  live cluster.

