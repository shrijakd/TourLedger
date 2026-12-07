#!/usr/bin/env bash
# Creates the platform's credentials as Kubernetes Secrets with random passwords. Nothing secret is stored in Git.
# Idempotent: an existing Secret is left alone (rotating a password = delete the Secret, re-run, restart the pods).
#
#   NAMESPACE=tourledger ./create-secrets.sh
#   GHCR_USER=<github user> GHCR_TOKEN=<token with write:packages> ./create-secrets.sh   # also the Connect image push
set -euo pipefail
NS="${NAMESPACE:-tourledger}"

kubectl get namespace "$NS" >/dev/null 2>&1 || kubectl create namespace "$NS"

for role in booking supplier payment ledger notification debezium keycloak; do
  name="${role}-db"
  if kubectl -n "$NS" get secret "$name" >/dev/null 2>&1; then
    echo "= $name exists"
    continue
  fi
  password="$(head -c 24 /dev/urandom | base64 | tr -d '/+=' | head -c 32)"
  # basic-auth type with username/password keys: the format CloudNativePG managed roles and Keycloak read.
  kubectl -n "$NS" create secret generic "$name" --type=kubernetes.io/basic-auth \
    --from-literal=username="$role" --from-literal=password="$password"
  kubectl -n "$NS" label secret "$name" cnpg.io/reload=true app.kubernetes.io/part-of=tourledger >/dev/null
  echo "+ $name"
done

if [[ -n "${GHCR_USER:-}" && -n "${GHCR_TOKEN:-}" ]] && ! kubectl -n "$NS" get secret ghcr-push >/dev/null 2>&1; then
  kubectl -n "$NS" create secret docker-registry ghcr-push \
    --docker-server=ghcr.io --docker-username="$GHCR_USER" --docker-password="$GHCR_TOKEN"
  echo "+ ghcr-push"
fi
