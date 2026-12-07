# Deploying TourLedger to Kubernetes

Design and trade-offs: [ADR-0021](../docs/adr/0021-kubernetes-deployment-and-ci-cd.md). These manifests are
validated in CI (helm lint/template and kubeconform strict against the Kubernetes 1.33 and operator CRD schemas);
they have not yet been installed on a live cluster.

```
deploy/
├── k8s/platform/            kustomize: CloudNativePG cluster + databases, Strimzi Kafka (KRaft) + topics,
│                            Debezium (Kafka Connect + 3 connectors), Schema Registry, Redis, Keycloak
└── helm/
    ├── tourledger-service/  generic chart for one service: Deployment, Service, HPA, PDB, NetworkPolicy,
    │                        ServiceMonitor, Ingress
    └── tourledger/          umbrella: the six services as aliases of tourledger-service + the PrometheusRule
```

## Requirements

- Kubernetes ≥ 1.30 (the `preStop` sleep action), a default StorageClass, nodes in ≥ 2 zones for spreading.
- Operators, each installed from its own project:
  [CloudNativePG](https://cloudnative-pg.io) (PostgreSQL 17 failover slots need a recent release),
  [Strimzi](https://strimzi.io) (the `kafka.strimzi.io/v1` API),
  [Keycloak operator](https://www.keycloak.org/operator/installation),
  [kube-prometheus-stack](https://github.com/prometheus-community/helm-charts) (release label `kube-prometheus-stack`,
  namespace `monitoring`), [ingress-nginx](https://kubernetes.github.io/ingress-nginx/) (namespace `ingress-nginx`).
- An OpenTelemetry Collector at `otel-collector.monitoring:4318`, or set `global.tracesExportEnabled=false`.
- The images: CI publishes `ghcr.io/<owner>/tourledger-<service>:<commit sha>` on every push to main.

## Install

```bash
# 1. Secrets (random passwords, never in Git). GHCR_* lets Strimzi push the Debezium Connect image it builds.
GHCR_USER=<github user> GHCR_TOKEN=<token with write:packages> ./deploy/k8s/platform/create-secrets.sh

# 2. Platform. Replace ghcr.io/your-github-user in debezium.yaml and the hostnames in keycloak.yaml first.
kubectl apply -k deploy/k8s/platform
kubectl -n tourledger wait cluster/tourledger-pg --for=condition=Ready --timeout=10m
kubectl -n tourledger wait kafka/tourledger --for=condition=Ready --timeout=15m

# 3. Services. The debezium role must exist before their first start (the outbox migrations grant it SELECT).
helm dependency build deploy/helm/tourledger
helm upgrade --install tourledger deploy/helm/tourledger -n tourledger \
  --set global.imageRegistry=ghcr.io/<owner> --set global.imageTag=<commit sha> \
  --set global.keycloak.issuer=https://auth.example.com/realms/tourledger \
  --set api-gateway.ingress.host=api.example.com

# 4. The connectors start once the services' migrations have created the outbox tables and publications.
kubectl -n tourledger get kafkaconnector     # READY True for booking-, payment- and ledger-outbox
```

The Keycloak realm is not imported automatically: `infra/keycloak/tourledger-realm.json` is the development realm
with test users. Create the `tourledger` realm, the `tourledger-api` audience and the roles for your environment
(admin console, Terraform, or a reviewed `KeycloakRealmImport`).

## Upgrades

- A new image: `helm upgrade ... --set global.imageTag=<sha>`. Rollouts never drop below the current replica count
  (`maxUnavailable: 0`), and each pod drains: readiness goes down, then `preStop` waits 10 s, then Spring finishes
  in-flight requests and the saga workers release their leases.
- Schema changes are Flyway migrations that run on startup. They must be backward compatible with the previous
  release, because both versions run during a rollout.
- Avro changes are checked FULL_TRANSITIVE by the Schema Registry, so producers and consumers can roll out in any
  order (ADR-0003).

## What is deliberately not here

| Gap | Why / next step |
|---|---|
| Kafka TLS + per-service ACLs | Next hardening step: a TLS listener and one `KafkaUser` per service with ACLs for its own topics. |
| Default-deny egress | Would repeat every platform address in each policy. Ingress allow-lists close the trust gap that matters (ADR-0016). |
| Postgres backups | Configure `spec.backup` (barman object store) on the Cluster for your object storage, plus a `ScheduledBackup`. |
| GitOps | An environment repository with Argo CD or Flux pins the chart version and image SHA. |
