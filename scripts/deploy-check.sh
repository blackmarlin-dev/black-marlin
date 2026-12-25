#!/usr/bin/env bash
# Deploys a generated app to a throwaway Kubernetes cluster the way its pipeline would (ADR 0068),
# and checks it answers: `marlin new --db postgres`, `g res`, `add deployment`, the image pushed to
# a local registry, then k8s/deploy.sh to dev (its own Postgres, the example's settings) and to
# staging (prod-shaped, settings given like a CI secret), and a staging deploy that can't start,
# which must be rolled back while the version before keeps answering.
#
# It needs Docker, kubectl and kind (https://kind.sigs.k8s.io). The cluster and the registry are its
# own, under names nothing else uses, and are deleted at the end; the cluster's kubeconfig is a file
# in the work directory, so ~/.kube/config is never read or changed. CI runs this.
#
#   scripts/deploy-check.sh
#   scripts/deploy-check.sh /tmp/deploy   # a work directory you choose (must not exist)
#   KEEP=1 scripts/deploy-check.sh        # leave the cluster up to look around; delete it with
#                                         # kind delete cluster --name marlin-deploy-check
set -euo pipefail

repo="$(cd "$(dirname "$0")/.." && pwd)"
work="${1:-$(mktemp -d)/marlin-deploy}"
cluster=marlin-deploy-check
registry=marlin-deploy-registry
registry_port="${DEPLOY_CHECK_REGISTRY_PORT:-5001}"
local_port="${DEPLOY_CHECK_PORT:-8095}"

step() { printf '\n==> %s\n' "$*"; }
fail() { echo "error: $*" >&2; exit 1; }

for tool in docker kubectl kind; do
  command -v "$tool" >/dev/null || fail "$tool wasn't found. Install it; kind is at https://kind.sigs.k8s.io/docs/user/quick-start/#installation."
done
[[ -e "$work" ]] && fail "$work already exists. Pass a path that doesn't exist yet."
if kind get clusters 2>/dev/null | grep -qx "$cluster"; then
  fail "a kind cluster named $cluster is already there, maybe from a run kept with KEEP=1. Delete it with kind delete cluster --name $cluster."
fi
if docker inspect "$registry" >/dev/null 2>&1; then
  fail "a container named $registry is already there. Remove it with docker rm -f $registry."
fi
mkdir -p "$work"
export KUBECONFIG="$work/kubeconfig"

forward=""
# Stops the port-forward, and waits for it so the shell doesn't report it as killed.
stop_forward() {
  if [ -n "$forward" ]; then
    kill "$forward" 2>/dev/null || true
    wait "$forward" 2>/dev/null || true
    forward=""
  fi
}
cleanup() {
  stop_forward
  if [ -z "${KEEP:-}" ]; then
    kind delete cluster --name "$cluster" >/dev/null 2>&1 || true
    docker rm -f "$registry" >/dev/null 2>&1 || true
  else
    echo "Kept the cluster: KUBECONFIG=$KUBECONFIG kubectl get pods -A"
  fi
}
trap cleanup EXIT

step "Publishing the framework to Maven Local and building the CLI"
(cd "$repo" && ./gradlew --quiet publishToMavenLocal)
(cd "$repo/cli" && cargo build --quiet --release)
marlin="$repo/cli/target/release/marlin"
export MARLIN_MAVEN_LOCAL=1
export MARLIN_CONFIG_HOME="$work/.marlin-config"
unset MARLIN_PACKAGE_PREFIX
if ! git config user.email >/dev/null; then
  export GIT_AUTHOR_NAME="Marlin E2E" GIT_AUTHOR_EMAIL="e2e@localhost"
  export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
fi

step "An app with Postgres and its deployment: marlin new, g res, add deployment"
(cd "$work" && "$marlin" new shop --db postgres >/dev/null)
app="$work/shop"
cd "$app"
"$marlin" g res product >/dev/null
git add -A && git commit -qm "products"
"$marlin" add deployment > "$work/deployment.txt"
[ -f k8s/deploy.sh ] && grep -q "deploy-dev:" .github/workflows/ci.yml \
  || { cat "$work/deployment.txt"; fail "marlin add deployment didn't write k8s/deploy.sh and the deploy jobs"; }
# In the pipeline there's no secrets.env (it's git-ignored): dev uses its example's values.
rm -f k8s/overlays/dev/secrets.env k8s/overlays/staging/secrets.env

step "The image, in a local registry the cluster pulls from"
"$marlin" build >/dev/null
docker run -d --quiet --name "$registry" -p "127.0.0.1:$registry_port:5000" registry:2 >/dev/null
image="localhost:$registry_port/shop"
docker build --quiet -t "$image:ci" . >/dev/null
docker push --quiet "$image:ci" >/dev/null

step "A throwaway kind cluster"
cat > "$work/kind.yaml" <<YAML
kind: Cluster
apiVersion: kind.x-k8s.io/v1alpha4
containerdConfigPatches:
  - |-
    [plugins."io.containerd.grpc.v1.cri".registry]
      config_path = "/etc/containerd/certs.d"
YAML
# Three tries: pulling the node image from Docker Hub sometimes times out.
for try in 1 2 3; do
  kind create cluster --name "$cluster" --config "$work/kind.yaml" --kubeconfig "$KUBECONFIG" --wait 120s > "$work/kind.log" 2>&1 && break
  kind delete cluster --name "$cluster" >/dev/null 2>&1 || true
  [ "$try" = 3 ] && { cat "$work/kind.log" >&2; fail "kind couldn't create the cluster (above)"; }
  echo "kind couldn't create the cluster; trying again in 20s"
  sleep 20
done
# The nodes reach the registry by its container name on kind's network.
for node in $(kind get nodes --name "$cluster"); do
  docker exec "$node" mkdir -p "/etc/containerd/certs.d/localhost:$registry_port"
  printf '[host."http://%s:5000"]\n' "$registry" | docker exec -i "$node" cp /dev/stdin "/etc/containerd/certs.d/localhost:$registry_port/hosts.toml"
done
docker network connect kind "$registry" 2>/dev/null || true
kubectl create namespace dev >/dev/null
kubectl create namespace staging >/dev/null

# expect <namespace> <status> <method> <path> [body] [pattern]: a request through a port-forward.
expect() {
  local ns="$1" status="$2" method="$3" path="$4" body="${5:-}" pattern="${6:-}" got
  if [ -n "$body" ]; then
    got=$(curl -s -o "$work/body" -w '%{http_code}' -X "$method" -H 'Content-Type: application/json' --data "$body" "http://127.0.0.1:$local_port$path")
  else
    got=$(curl -s -o "$work/body" -w '%{http_code}' -X "$method" "http://127.0.0.1:$local_port$path")
  fi
  [ "$got" = "$status" ] || fail "$method $path in $ns answered $got, not $status: $(head -c 300 "$work/body")"
  if [ -n "$pattern" ]; then
    grep -q -- "$pattern" "$work/body" || fail "$method $path in $ns didn't return $pattern: $(head -c 300 "$work/body")"
  fi
}

# serve <namespace>: forwards a local port to the app's service there.
serve() {
  stop_forward
  kubectl port-forward -n "$1" svc/shop "$local_port:80" > "$work/forward.log" 2>&1 &
  forward=$!
  for _ in $(seq 1 50); do
    curl -s -o /dev/null "http://127.0.0.1:$local_port/health/live" && return 0
    sleep 0.2
  done
  cat "$work/forward.log" >&2
  fail "couldn't reach the app in $1 through kubectl port-forward"
}

# show <namespace>: what the cluster says when a deployment fails.
show() {
  kubectl get pods -n "$1" >&2 || true
  kubectl logs -n "$1" deployment/shop --tail=30 >&2 || true
}

step "dev: the app and its own Postgres, with the dev overlay's example settings"
CI=true KUBE_CONFIG="$KUBECONFIG" KUBE_NAMESPACE=dev sh k8s/deploy.sh . shop dev "$image:ci" > "$work/dev.txt" 2>&1 \
  || { cat "$work/dev.txt"; show dev; fail "deploy.sh to dev failed"; }
grep -q "secrets.env.example's dev values" "$work/dev.txt" || { cat "$work/dev.txt"; fail "dev should have used the example's values"; }
kubectl get deployment shop -n dev -o jsonpath='{.spec.template.spec.containers[0].image}' | grep -q "^$image@sha256:" \
  || fail "dev should run the image by its digest"
serve dev
expect dev 200 GET /health/ready
expect dev 201 POST /product '{"name":"Lamp"}' '"name":"Lamp"'
id=$(sed -E 's/.*"id":"([^"]+)".*/\1/' "$work/body")
expect dev 200 GET "/product/$id" "" '"name":"Lamp"'
expect dev 400 POST /product '{"name":""}' "must not be blank"

step "staging: prod-shaped, its settings given like the pipeline's secret"
# Staging's services are your managed ones; here, the Postgres dev runs stands in for them.
settings=$(grep -v '^#' k8s/overlays/dev/secrets.env.example | sed 's#//postgres:#//postgres.dev.svc.cluster.local:#')
for key in $(grep -v '^#' k8s/overlays/staging/secrets.env.example | sed -n 's/=.*//p'); do
  printf '%s\n' "$settings" | grep -q "^$key=" || settings="$settings
$key=staging-value-$key"
done
CI=true KUBE_CONFIG="$KUBECONFIG" KUBE_NAMESPACE=staging APP_SECRETS="$settings" sh k8s/deploy.sh . shop staging "$image:ci" > "$work/staging.txt" 2>&1 \
  || { cat "$work/staging.txt"; show staging; fail "deploy.sh to staging failed"; }
grep -q "Deployed shop to staging" "$work/staging.txt" || { cat "$work/staging.txt"; fail "deploy.sh didn't say it deployed staging"; }
serve staging
expect staging 200 GET /health/ready
expect staging 200 GET "/product/$id" "" '"name":"Lamp"'
expect staging 404 GET /openapi.json
before=$(kubectl get deployment shop -n staging -o jsonpath='{.metadata.generation}')

step "staging, broken: an app that can't reach its database is rolled back"
broken=$(printf '%s\n' "$settings" | sed 's/^DB_PASSWORD=.*/DB_PASSWORD=wrong/')
if CI=true KUBE_CONFIG="$KUBECONFIG" KUBE_NAMESPACE=staging APP_SECRETS="$broken" ROLLOUT_TIMEOUT=90s \
  sh k8s/deploy.sh . shop staging "$image:ci" > "$work/broken.txt" 2>&1; then
  cat "$work/broken.txt"; fail "deploy.sh succeeded with a wrong database password"
fi
grep -q "rolled back to the version before" "$work/broken.txt" || { cat "$work/broken.txt"; fail "deploy.sh didn't say it rolled back"; }
kubectl rollout status deployment/shop -n staging --timeout=120s >/dev/null || { show staging; fail "staging didn't settle after the rollback"; }
[ "$(kubectl get deployment shop -n staging -o jsonpath='{.metadata.generation}')" -gt "$before" ] \
  || fail "the broken deploy should have changed the deployment before it was rolled back"
serve staging
expect staging 200 GET "/product/$id" "" '"name":"Lamp"'

printf '\n==> OK: a generated app deploys to dev and staging, and a failed rollout is rolled back (%s)\n' "$work"
