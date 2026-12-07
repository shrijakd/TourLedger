# ADR-0021: Kubernetes deployment with one Helm chart per service, operators for the platform, and a CI that ships what it tested

- **Status:** Accepted
- **Date:** 2026-12-07

## Context
Phases 1–7 run TourLedger with docker compose. Phase 8 has to answer three questions.
1. **How does it run on Kubernetes** without giving up what the earlier phases guarantee? Those are database
   isolation (ADR-0004), RF 3 / min ISR 2 (ADR-0006), the outbox relay (ADR-0002), the gateway as the only entry
   (ADR-0016) and the same metrics and alerts (ADR-0019).
2. **What does CI prove** on every change, and what does it publish?
3. **Where do the full-size load numbers come from**, since the development laptop cannot run the platform
   ([report](../performance-and-chaos.md#environment))?

Constraint: nothing here may be deployed from the development machine. Validation has to be static: lint, render
and schema checks. The first real install is on a cluster.

## Decision
1. **Services: one generic Helm chart, used six times** (`deploy/helm/tourledger-service`, instantiated by the
   umbrella chart `deploy/helm/tourledger` through dependency aliases).
   - The six services differ only in data: name, port, environment, which apps may call them, and autoscaling.
     One template set means one place to get the hard parts right:
     - startup, liveness and readiness probes on Spring's probe groups;
     - a `preStop` pause before SIGTERM, then Spring's graceful shutdown inside `terminationGracePeriodSeconds`;
     - `maxUnavailable: 0` rollouts, a PodDisruptionBudget, and zone/host spreading;
     - a restricted security context: non-root numeric UID, read-only root filesystem, no capabilities, no
       service-account token.
   - **NetworkPolicy per service = the service map as an allow-list.**
     - Only the gateway may call booking and ledger. Only booking may call supplier. Only the gateway and ledger may
       call payment. Nothing may call notification.
     - Prometheus may scrape all of them; the gateway accepts traffic only from the ingress controller.
     - This makes ADR-0016's identity headers trustworthy in a cluster: no other pod can reach a service and
       claim to be a user.
   - **ServiceMonitor with `jobLabel`** yields `job="tourledger"` and a `service` label, the same series as compose.
     The PrometheusRule is built from a copy of `infra/observability/prometheus/alerts.yml`, and CI fails if the
     copy differs. The alerts and the dashboard need no Kubernetes variant.
   - **HPA on CPU** for booking, payment and the gateway, with a slow scale-in. Every scale event rebalances Kafka
     partitions; the saga workers need no coordination to scale (`SKIP LOCKED`, ADR-0011).
   - **No CPU limits** (memory limits only). Throttling a JVM causes latency spikes and missed probes; requests
     already reserve the CPU.
2. **Platform: operators, not hand-written StatefulSets** (`deploy/k8s/platform`, kustomize).
   - **CloudNativePG:** 3 instances with automatic failover. One `Database` and one managed role per service.
     `pg_hba` rules let each role open only its own database, which replaces compose's `REVOKE CONNECT`.
     `wal_level=logical` for Debezium.
   - **Strimzi:** KRaft with 3 dedicated controllers and 3 brokers (ADR-0006). RF 3, min ISR 2, no auto-created
     topics; the topics are `KafkaTopic` resources. Strimzi builds the Kafka Connect image with the Debezium plugin,
     and the three outbox connectors are `KafkaConnector` resources. The Debezium password is read from its Secret
     at runtime by Strimzi's config provider, so it never appears in a connector config.
   - **Schema Registry and Redis** are plain Deployments: both are stateless. Schemas live in Kafka; rate-limit
     counters are disposable, and the limiter fails open.
   - **Keycloak** runs through its operator, on the same Postgres cluster. The development realm file is *not*
     imported: it contains test users with known passwords.
   - **No secret is in Git.** `create-secrets.sh` generates random passwords into `basic-auth` Secrets, which is the
     format both CloudNativePG and the charts read.
3. **CI** (`.github/workflows/ci.yml`):
   - **Every push and PR:**
     - `mvnw verify`: unit tests, ArchUnit, and Testcontainers ITs against real Postgres, Kafka and Schema Registry.
     - Manifest validation: alert-copy diff; `helm lint` + `helm template`; **kubeconform in strict mode** against
       the Kubernetes 1.33 schemas and the operators' CRD schemas; actionlint; `bash -n` on every script.
   - **On main only:**
     - one image per service, **built from the jars that job tested**: no second build, and no Maven inside
       Docker;
     - pushed to GHCR, tagged with the commit SHA;
     - an SBOM and max-mode provenance attestation for each image;
     - a Trivy scan reported to code scanning.
   - Dependabot proposes weekly grouped updates for Maven, Actions and base images. The tests are the gate.
4. **Load and chaos on demand** (`.github/workflows/load-test.yml`).
   - The Phase 7 suite runs unchanged on a runner with enough memory, at full-size heaps (`ENV_FILE=` turns off the
     laptop sizing).
   - Results are uploaded as an artifact, and the pass/fail lines go to the run summary.
   - It is manual: a run takes about an hour and produces a report, not a merge gate.

## Alternatives considered
| Option | Why not |
|---|---|
| Six separate charts | Six copies of probes, security context and shutdown handling drift apart. Aliases of one chart give the same per-service release without the copies. |
| Plain manifests / kustomize for the services | Fine for the platform, which is mostly operator CRs. The services need loops (env, allow-lists) and conditionals (HPA, ingress), which is what Helm templates are for. |
| Bitnami charts for Postgres and Kafka | They install the software but do not operate it. Failover, rolling upgrades, managed roles, topic and connector reconciliation are what CloudNativePG and Strimzi add. |
| A Postgres cluster per service (ADR-0004's "own instance") | Five 3-node clusters is 15 Postgres pods for a demo-sized load. One cluster with a database, a role and `pg_hba` rules per service keeps the isolation that matters (no cross-database access, separate credentials, separate schemas and migrations). A service moves to its own cluster by changing one URL in its values. The cost is a shared failure and performance domain, accepted for now. |
| Argo CD / Flux in this repository | GitOps belongs to the environment repository that pins chart and image versions. This repository publishes the chart and the images. |
| Deploying to a kind cluster in CI | The platform needs about 12 GB and three operators. A kind run would test the operators more than TourLedger. Strict schema validation catches the common mistakes (typos, wrong API versions, wrong field types) in seconds. |
| Blocking merges on Trivy findings | A new CVE in the base image would stop every merge until upstream ships a fix. The scan reports, and Dependabot's base-image bumps fix. |

## Consequences
- ➕ `helm install` of one chart deploys six services with production defaults. Per-environment differences
  (registry, tag, hosts, issuer) are a short values file.
- ➕ The network policies turn the trust assumption of ADR-0016 into an enforced rule.
- ➕ The image that is deployed is byte-for-byte the jar that passed the tests, with an SBOM and provenance.
- ➕ The pending full-size numbers of Phase 7 are one button press away.
- ➖ **Not deployed to a cluster yet**: validated statically only. The first install will find what schemas cannot,
  such as operator version quirks or an image that needs a writable path.
- ➖ The Debezium slot is created as a PostgreSQL 17 failover slot that CloudNativePG keeps on the standbys. **Until
  a failover drill proves it**, treat a Postgres failover as a moment to check the connectors.
  - A slot recreated with `snapshot.mode=no_data` would skip outbox rows written in between.
  - The invariant checker would report that as lost events.
- ➖ Kafka listeners are plaintext inside the cluster, with no per-service ACLs. The next hardening step is a TLS
  listener plus one `KafkaUser` per service, each with ACLs for its own topics only.
- ➖ Egress is not restricted. A default-deny egress policy would have to list every platform address.

## How to defend it
- *"Why is there only one chart for six services?"* They are the same kind of workload. Probes, shutdown, security
  context and disruption budgets must be identical, and only the data differs. Aliases give six releases'
  worth of objects from one template set, so a fix lands everywhere at once.
- *"How do you know the manifests work if you never deployed them?"* kubeconform in strict mode rejects unknown
  fields and wrong types against the real API and CRD schemas, and `helm template` proves every values path
  renders. That covers most YAML mistakes. What it cannot cover (operator behaviour, runtime permissions) is listed
  above as the first-install risk.
- *"Why no CPU limits?"* CFS quotas throttle a JVM in 100 ms windows: GC and JIT threads burn the quota, then
  request threads stall. Requests reserve CPU for scheduling, and memory limits are the hard bound that matters.
- *"Why does CI not rebuild inside Docker?"* Two builds are two chances to differ. The image job downloads the jars
  that the test job produced, so what was tested is what ships.
