#!/usr/bin/env bash
# End-to-end check of what a new user does: publish the framework locally, create apps with the
# CLI, generate a resource and run the generated tests. CI runs this; run it locally the same way:
#
#   scripts/e2e-generated-app.sh            # uses a fresh temporary directory
#   scripts/e2e-generated-app.sh /tmp/e2e   # or a directory you choose (must not exist)
set -euo pipefail

# Like grep -q at the end of a pipe, but reads all of its input. grep -q stops at the first match and
# closes the pipe; with pipefail, a command still printing then fails a check that matched.
has() { grep "$@" > /dev/null; }

repo="$(cd "$(dirname "$0")/.." && pwd)"
work="${1:-$(mktemp -d)/marlin-e2e}"
if [[ -e "$work" ]]; then
  echo "error: $work already exists. Pass a path that doesn't exist yet." >&2
  exit 1
fi
mkdir -p "$work"

step() { printf '\n==> %s\n' "$*"; }

step "Publishing the framework to Maven Local"
(cd "$repo" && ./gradlew --quiet publishToMavenLocal)
# New apps then read the framework from Maven Local before Maven Central.
export MARLIN_MAVEN_LOCAL=1
# agent-api has marlin add ai, and its AiModule needs a key and a model name to start. The e2e
# never calls the model, so placeholders do, and a real key in this shell is never used.
export ANTHROPIC_API_KEY=e2e-placeholder-not-a-key ANTHROPIC_MODEL=e2e-placeholder-model
# The checks below expect com.example: keep this machine's `marlin defaults` out of it.
export MARLIN_CONFIG_HOME="$work/.marlin-config"
unset MARLIN_PACKAGE_PREFIX

step "Building the CLI"
(cd "$repo/cli" && cargo build --quiet --release)
marlin="$repo/cli/target/release/marlin"

# marlin new commits the scaffold; CI runners have no git identity, so give them one.
if ! git config user.email >/dev/null; then
  export GIT_AUTHOR_NAME="Marlin E2E" GIT_AUTHOR_EMAIL="e2e@localhost"
  export GIT_COMMITTER_NAME="$GIT_AUTHOR_NAME" GIT_COMMITTER_EMAIL="$GIT_AUTHOR_EMAIL"
fi

# One app per architecture (marlin new --arch); each gets a resource plus single generators, so
# every layout's folders, imports and module registration compile and pass their tests. The
# modular app runs on the JDK engine, the others on Helidon (the default).
for arch in layer feature hexagonal modular; do
  server=helidon
  [ "$arch" = modular ] && server=jdk
  step "marlin new shop-$arch --arch $arch --server $server, then marlin g res payments, s refunds --log, enum payment-status, client github (and marlin package for hexagonal)"
  cd "$work"
  "$marlin" new "shop-$arch" --arch "$arch" --server "$server" >/dev/null
  cd "shop-$arch"
  # Whatever init.defaultBranch says (CI's git starts on master): deployments send main to prod.
  [ "$(git branch --show-current)" = main ] \
    || { echo "error: marlin new started on $(git branch --show-current), not main" >&2; exit 1; }
  "$marlin" g res payments
  "$marlin" g s refunds -p payments --force --log
  grep -rq "private static final Logger log = LoggerFactory.getLogger(RefundsService.class);" src/main/java \
    || { echo "error: marlin g s --log didn't give shop-$arch's RefundsService a logger" >&2; exit 1; }
  "$marlin" g enum payment-status -p payments --force
  # Adds marlin-client to the build, marlin.clients.github to application.yml and a StubServer test.
  "$marlin" g client github -p payments --force
  grep -q "dev.blackmarlin:marlin-client" build.gradle.kts \
    || { echo "error: marlin g client didn't add marlin-client to shop-$arch's build" >&2; exit 1; }
  grep -q 'url: ${GITHUB_URL:http://localhost:6276}' src/main/resources/application.yml \
    || { echo "error: marlin g client didn't add marlin.clients.github to shop-$arch's application.yml" >&2; exit 1; }
  # A guard and an interceptor are providers of the payments module in every layout.
  "$marlin" g gu api-key -p payments --force >/dev/null
  "$marlin" g itc timing -p payments --force | has "@UseInterceptors(TimingInterceptor.class)" \
    || { echo "error: marlin g itc in shop-$arch didn't say how to apply the interceptor" >&2; exit 1; }
  grep -rq "public class TimingInterceptor implements Interceptor" src/main/java \
    || { echo "error: marlin g itc in shop-$arch didn't write an Interceptor" >&2; exit 1; }
  if [ "$arch" = layer ]; then
    # Applied to the controller, it runs around every payments route the generated tests call.
    interceptor_pkg="$(sed -n 's/^package \(.*\);/\1/p' "$(find src/main/java -name TimingInterceptor.java)")"
    python3 - "$(find src/main/java -name PaymentsController.java)" "$interceptor_pkg" <<'PY'
import sys
path, pkg = sys.argv[1], sys.argv[2]
source = open(path).read()
assert "\n@Controller(" in source, path
open(path, "w").write(source.replace("\n@Controller(", "\n@dev.blackmarlin.annotations.UseInterceptors(" + pkg + ".TimingInterceptor.class)\n@Controller(", 1))
PY
  fi
  "$marlin" doctor
  # Tests for the resource from the compiled metadata, added to the test classes marlin g wrote;
  # a second run finds nothing missing.
  "$marlin" g test res PaymentsModule
  "$marlin" g test res PaymentsModule | has "PaymentsControllerTest.java already has every test" \
    || { echo "error: a second marlin g test in shop-$arch added tests again" >&2; exit 1; }

  if [ "$arch" = hexagonal ]; then
    step "marlin package: shop-hexagonal moves from com.example.shophexagonal to dev.acme.shop"
    git add -A && git commit --quiet -m "Generated code"
    "$marlin" package dev.acme.shop --no-build
    [ -f src/main/java/dev/acme/shop/Main.java ] && [ ! -e src/main/java/com/example ] && [ ! -e src/test/java/com/example ] \
      || { echo "error: marlin package didn't move shop-hexagonal's folders" >&2; exit 1; }
    grep -q "^base-package: dev.acme.shop$" marlin.yml && grep -q '"dev.acme.shop.Main"' build.gradle.kts \
      || { echo "error: marlin package didn't update marlin.yml or build.gradle.kts" >&2; exit 1; }
    ! grep -rq "com.example.shophexagonal" src marlin.yml build.gradle.kts \
      || { echo "error: marlin package left com.example.shophexagonal behind" >&2; exit 1; }
  fi

  if [ "$arch" = layer ]; then
    step "marlin g builder Refund --with: @Builder, @With and implements RefundWith on a record, used by a test"
    service="$(find src/main/java -name RefundsService.java)"
    pkg="$(sed -n 's/^package \(.*\);/\1/p' "$service")"
    cat > "$(dirname "$service")/Refund.java" <<JAVA
package $pkg;

import java.util.List;

public record Refund(String id, long cents, List<String> reasons) {
}
JAVA
    "$marlin" g builder Refund --with --force | tee builder.txt
    grep -q "Added @Builder and @With on Refund" builder.txt \
      || { echo "error: marlin g builder --with didn't report adding both annotations" >&2; exit 1; }
    grep -q "public record Refund(String id, long cents, List<String> reasons) implements RefundWith {" "$(dirname "$service")/Refund.java" \
      || { echo "error: marlin g builder --with didn't add implements RefundWith" >&2; exit 1; }
    "$marlin" g with Refund --force | has "Refund already has @With" \
      || { echo "error: a second marlin g with changed Refund again" >&2; exit 1; }
    "$marlin" remove with Refund --dry-run | has "Would remove @With on Refund" \
      || { echo "error: marlin remove with --dry-run didn't find @With on Refund" >&2; exit 1; }
    test_dir="src/test/java/${pkg//.//}"
    mkdir -p "$test_dir"
    cat > "$test_dir/RefundBuilderTest.java" <<JAVA
package $pkg;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class RefundBuilderTest {
    @Test
    void buildsAndCopies() {
        Refund refund = RefundBuilder.builder().id("r1").cents(500).build();
        assertEquals(List.of(), refund.reasons());
        Refund more = refund.withCents(700).toBuilder().reasons(List.of("late")).build();
        assertEquals(new Refund("r1", 700, List.of("late")), more);
    }
}
JAVA
  fi

  step "Building and testing shop-$arch"
  ./gradlew --quiet build
  if [ "$arch" = layer ]; then
    grep -q 'failures="0" errors="0"' build/test-results/test/*RefundBuilderTest.xml \
      || { echo "error: shop-layer's RefundBuilderTest failed or didn't run" >&2; exit 1; }
    grep -rq "TimingInterceptor" build/generated/sources/annotationProcessor/java/main \
      || { echo "error: shop-layer's wiring doesn't run TimingInterceptor around the payments routes" >&2; exit 1; }
  fi
  grep -q 'testcase name="createRejectsAnEmptyName(TestClient)"' build/test-results/test/*PaymentsControllerTest.xml \
    || { echo "error: the tests marlin g test wrote for shop-$arch didn't run" >&2; exit 1; }
  grep -q 'failures="0" errors="0"' build/test-results/test/*PaymentsControllerTest.xml \
    || { echo "error: the tests marlin g test wrote for shop-$arch failed" >&2; exit 1; }
  "$marlin" routes | tee routes.txt
  for route in "GET /payments" "POST /payments" "DELETE /payments/{id}"; do
    read -r method path <<<"$route"
    grep -qE "^${method} +${path//\{/\\{}( |\$)" routes.txt \
      || { echo "error: route '$route' missing from marlin routes in shop-$arch" >&2; exit 1; }
  done
  # Without security, new controllers are @Public: routes are denied by default and must say so.
  grep -qE "^GET +/payments +PUBLIC " routes.txt \
    || { echo "error: marlin routes doesn't show /payments as PUBLIC in shop-$arch" >&2; exit 1; }
  grep -q "$server engine on virtual threads" build/test-results/test/*.xml \
    || { echo "error: shop-$arch's tests didn't run on the $server engine" >&2; exit 1; }
  ls build/test-results/test/*GithubClientTest.xml >/dev/null 2>&1 \
    || { echo "error: shop-$arch's generated GithubClientTest didn't run" >&2; exit 1; }
  grep -q 'failures="0" errors="0"' build/test-results/test/*GithubClientTest.xml \
    || { echo "error: shop-$arch's GithubClientTest failed" >&2; exit 1; }
  if [ "$arch" = feature ]; then
    step "@Config record: injected, read at startup, and checked by marlin config check and the app's tests"
    service="$(find src/main/java -name RefundsService.java)"
    service_test="$(find src/test/java -name RefundsServiceTest.java)"
    pkg="$(sed -n 's/^package \(.*\);/\1/p' "$service")"
    cat > "$(dirname "$service")/RefundsConfig.java" <<JAVA
package $pkg;

import dev.blackmarlin.annotations.Config;
import dev.blackmarlin.annotations.Default;
import dev.blackmarlin.core.config.Live;
import dev.blackmarlin.validation.Min;
import java.util.List;

/**
 * Refund rules, from the refunds.* keys.
 *
 * @param windowDays how many days after a payment it can be refunded; a reload changes it
 * @param currencies the currencies refunds are paid in
 */
@Config("refunds")
public record RefundsConfig(@Default("30") @Min(1) Live<Integer> windowDays, List<String> currencies) {
}
JAVA
    cat > "$service" <<JAVA
package $pkg;

import dev.blackmarlin.annotations.Injectable;

@Injectable
public class RefundsService {

    private final RefundsConfig config;

    public RefundsService(RefundsConfig config) {
        this.config = config;
    }

    public boolean allowed(int daysSincePayment, String currency) {
        return daysSincePayment <= config.windowDays().get() && config.currencies().contains(currency);
    }
}
JAVA
    cat > "$service_test" <<JAVA
package $pkg;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.TestApp;
import org.junit.jupiter.api.Test;

class RefundsServiceTest {

    @Test
    void readsItsRulesFromConfig() {
        try (TestApp app = TestApp.start($(sed -n 's/^package \(.*\);/\1/p' "$(find src/main/java -name AppModule.java)").AppModule.class)) {
            RefundsService refunds = app.get(RefundsService.class);
            assertTrue(refunds.allowed(14, "EUR"));
            assertFalse(refunds.allowed(15, "EUR"));
            assertFalse(refunds.allowed(1, "GBP"));
        }
    }
}
JAVA
    printf '\nrefunds:\n  window-days: 14\n  currencies: [EUR, USD]\n' >> src/main/resources/application.yml
    ./gradlew --quiet test --tests '*RefundsServiceTest'
    "$marlin" config | tee config.txt
    grep -qE "refunds.window-days +int +14 +\(src/main/resources/application.yml, live\)" config.txt \
      || { echo "error: marlin config doesn't show refunds.window-days from application.yml" >&2; exit 1; }
    "$marlin" config check | has "Checked 1 @Config record(s), 2 keys" \
      || { echo "error: marlin config check didn't check RefundsConfig" >&2; exit 1; }
    cp src/main/resources/application.yml application.yml.orig
    sed -i.bak 's/  window-days: 14/  window-day: 14/' src/main/resources/application.yml && rm -f src/main/resources/application.yml.bak
    if "$marlin" config check > check.txt 2>&1; then
      echo "error: marlin config check passed with refunds.window-day, a key RefundsConfig doesn't have" >&2; exit 1
    fi
    grep -q "refunds.window-day isn't a key of RefundsConfig (from src/main/resources/application.yml). Did you mean refunds.window-days?" check.txt \
      || { cat check.txt; echo "error: marlin config check didn't name the typo and the fix" >&2; exit 1; }
    if ./gradlew --quiet test --tests '*RefundsServiceTest' > test.txt 2>&1; then
      echo "error: the app's tests passed with a typo under refunds.*" >&2; exit 1
    fi
    grep -q "Did you mean refunds.window-days?" build/test-results/test/*RefundsServiceTest.xml \
      || { echo "error: the failing test didn't report the typo and the fix" >&2; exit 1; }
    mv application.yml.orig src/main/resources/application.yml
    rm -f config.txt check.txt test.txt

    step "marlin secrets: a value the CLI encrypts is decrypted by marlin-secrets in the app's tests, and never shown"
    "$marlin" add secrets >/dev/null
    "$marlin" secrets init --profile test > init.txt
    grep -q "Created src/main/resources/secrets-test.yml for the test profile" init.txt \
      || { cat init.txt; echo "error: marlin secrets init didn't create the test profile's file" >&2; exit 1; }
    grep -qx "/.marlin/keys/" .gitignore || { echo "error: .gitignore doesn't keep .marlin/keys out of git" >&2; exit 1; }
    printf 'rk_test_51\n' | "$marlin" secrets set refunds.api-key --profile test >/dev/null
    if grep -q "rk_test_51" src/main/resources/secrets-test.yml; then
      echo "error: secrets-test.yml holds the value in plain text" >&2; exit 1
    fi
    config_file="$(find src/main/java -name RefundsConfig.java)"
    perl -pi -e 's/^import dev\.blackmarlin\.core\.config\.Live;/import dev.blackmarlin.core.config.Live;\nimport dev.blackmarlin.core.config.Secret;\nimport java.util.Optional;/;
      s/List<String> currencies\)/List<String> currencies, Optional<Secret> apiKey)/' "$config_file"
    perl -pi -e 's/^(\s+)assertFalse\(refunds\.allowed\(1, "GBP"\)\);/$1assertFalse(refunds.allowed(1, "GBP"));\n$1RefundsConfig config = app.get(RefundsConfig.class);\n$1org.junit.jupiter.api.Assertions.assertEquals("rk_test_51", config.apiKey().orElseThrow().reveal());\n$1assertTrue(config.toString().contains("apiKey=Optional[******]"), config.toString());/' "$service_test"
    ./gradlew --quiet test --tests '*RefundsServiceTest'
    "$marlin" config test > config.txt
    grep -qE "refunds.api-key +Secret +\*\*\*\*\*\* +\(secrets-test.yml, encrypted\)" config.txt \
      || { cat config.txt; echo "error: marlin config doesn't show refunds.api-key as an encrypted, masked secret" >&2; exit 1; }
    if grep -q "rk_test_51" config.txt; then
      echo "error: marlin config showed a secret's value" >&2; exit 1
    fi
    rm -f init.txt config.txt

    step "marlin config check --strict: the app starts in check-only mode, reads its secrets, and stops before the port"
    "$marlin" config check --profile test --strict > check.txt 2>&1 \
      || { cat check.txt; echo "error: marlin config check --strict failed on a working config" >&2; exit 1; }
    grep -q "Config check passed for profile test." check.txt && grep -q "1 key from secrets-test.yml" check.txt \
      && grep -q "Nothing was started: no migrations, no onStart, no port." check.txt \
      || { cat check.txt; echo "error: the check-only start didn't report the encrypted secret" >&2; exit 1; }
    if grep -q "rk_test_51" check.txt; then
      echo "error: marlin config check --strict showed a secret's value" >&2; exit 1
    fi
    # A store only the running app reads: the deployment's variables point at a Vault that isn't there.
    printf 'MARLIN_SECRETS_VAULT_ADDRESS=http://127.0.0.1:1\nMARLIN_SECRETS_VAULT_PATHS=refunds\nVAULT_TOKEN=not-a-token\n' > deploy.env
    if "$marlin" config check --profile test --strict --env-file deploy.env > check.txt 2>&1; then
      echo "error: marlin config check --strict passed with an unreachable Vault" >&2; exit 1
    fi
    grep -q "Config check failed: startup would stop with:" check.txt && grep -q "Cannot reach 127.0.0.1 to read secrets" check.txt \
      || { cat check.txt; echo "error: the check-only start didn't name the unreachable Vault" >&2; exit 1; }
    rm -f check.txt deploy.env

    # The formatter calls javac internals, so a JDK upgrade can break it on every file.
    step "marlin add format, then marlin format: generated code formats and passes the check on this JDK"
    "$marlin" add format >/dev/null
    "$marlin" format
    ./gradlew --quiet spotlessCheck
  fi
done

step "marlin contract check: shop-feature calls shop-layer's payments routes"
cd "$work/shop-feature"
# The client marlin g client writes calls example /items routes, which payments doesn't serve.
"$marlin" g client payments -p payments --force >/dev/null
printf 'services:\n  payments:\n    contract: ../shop-layer\n' >> marlin.yml
set +e
"$marlin" contract check > contract.txt 2>&1
code=$?
set -e
cat contract.txt
[ "$code" = 1 ] && grep -q "it calls GET /items/{id}, which payments doesn't serve. Closest: GET /payments/{id}." contract.txt \
  || { echo "error: marlin contract check didn't fail on routes payments doesn't serve (exit $code)" >&2; exit 1; }
client="$(find src/main/java -name PaymentsClient.java)"
sed -i.bak 's|"/items|"/payments|; s|List<Item> list(@Query int limit);|List<Item> list();|' "$client" && rm -f "$client.bak"
sed -i.bak 's|"/items|"/payments|g' "$client" && rm -f "$client.bak"
"$marlin" contract check | tee contract.txt
grep -q "0 errors" contract.txt || { echo "error: marlin contract check failed on matching calls" >&2; exit 1; }

step "marlin services: the four shops in one folder, and who calls whom"
cd "$work"
# shop-feature's payments client names shop-layer's service, which marlin dev here would wire up.
sed -i.bak 's|      url: ${PAYMENTS_URL:http://localhost:6276}|      service: shop-layer|' shop-feature/src/main/resources/application.yml \
  && rm -f shop-feature/src/main/resources/application.yml.bak
"$marlin" services | tee services.txt
grep -q "^4 services in " services.txt && grep -q "^  shop-feature .*shop-layer (client payments)" services.txt \
  || { echo "error: marlin services didn't list the shops and shop-feature's call" >&2; exit 1; }
"$marlin" services --graph --project shop-layer | has "shop_feature -->|payments| shop_layer" \
  || { echo "error: marlin services --graph didn't draw shop-feature calling shop-layer" >&2; exit 1; }

step "marlin ts-client: a TypeScript client, type-checked and run against the app"
cd "$work"
"$marlin" new tsshop >/dev/null
cd tsshop
"$marlin" g res orders >/dev/null
# A socket too (ADR 0069), so the client's typed sockets run against the app.
"$marlin" add websockets >/dev/null
cp "$repo/scripts/e2e/ts-client/PaymentsController.java" "$repo/scripts/e2e/ts-client/StockController.java" \
  "$repo/scripts/e2e/ts-client/LobbySocket.java" src/main/java/com/example/tsshop/orders/controller/
module=src/main/java/com/example/tsshop/orders/OrdersModule.java
sed -i.bak 's/    controllers = OrdersController.class,/    controllers = {OrdersController.class, PaymentsController.class, StockController.class, LobbySocket.class},/; s/^import com.example.tsshop.orders.controller.OrdersController;/import com.example.tsshop.orders.controller.LobbySocket;\
import com.example.tsshop.orders.controller.OrdersController;\
import com.example.tsshop.orders.controller.PaymentsController;\
import com.example.tsshop.orders.controller.StockController;/' "$module" && rm -f "$module.bak"
set +e
"$marlin" ts-client --check > ts-check.txt 2>&1
code=$?
set -e
[ "$code" = 1 ] || { cat ts-check.txt; echo "error: marlin ts-client --check passed before the client was written" >&2; exit 1; }
"$marlin" ts-client --out ../web/api --react --vue --svelte --angular
grep -q "^  out: ../web/api$" marlin.yml || { echo "error: marlin ts-client didn't save ts-client.out" >&2; exit 1; }
for binding in react vue svelte angular; do
  grep -q "^  $binding: true$" marlin.yml || { echo "error: marlin ts-client --$binding didn't save ts-client.$binding" >&2; exit 1; }
done
"$marlin" ts-client --check
mkdir -p ../ts-tools && (cd ../ts-tools && npm init -y >/dev/null && npm install --silent --no-audit --no-fund typescript@7 \
  react@19 react-dom@19 @types/react@19 @types/react-dom@19 vue@3 svelte@5 @angular/core@22 @angular/compiler@22 \
  @angular/common@22 @angular/platform-browser@22 rxjs@7 jsdom @types/jsdom fake-indexeddb@6 >/dev/null)
cp "$repo/scripts/e2e/ts-client/check.ts" ../web/check.ts
../ts-tools/node_modules/.bin/tsc --strict --noUnusedLocals --noUnusedParameters --target es2022 --lib es2022,dom \
  --module commonjs --outDir ../web/dist ../web/check.ts
# The query cache and the framework bindings (ADR 0043), with the frameworks and jsdom from ts-tools.
ln -s ../ts-tools/node_modules ../web/node_modules
cp "$repo/scripts/e2e/ts-client/cache-check.ts" "$repo/scripts/e2e/ts-client/react-check.ts" \
  "$repo/scripts/e2e/ts-client/frameworks-check.ts" ../web/
../ts-tools/node_modules/.bin/tsc --strict --noUnusedLocals --noUnusedParameters --target es2022 --lib es2022,dom \
  --module commonjs --esModuleInterop --skipLibCheck --outDir ../web/dist ../web/cache-check.ts ../web/react-check.ts \
  ../web/frameworks-check.ts
./gradlew --quiet installDist
port="$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
# The client contract is on, with a token, so the frontend side can read it like staging; live
# changes are on for the cache's check.
build/install/tsshop/bin/tsshop --marlin.server.port="$port" --marlin.client.contract.enabled=true \
  --marlin.client.contract.token=e2e-contract --marlin.client.changes.enabled=true > app.log 2>&1 &
app_pid=$!
trap 'kill "$app_pid" 2>/dev/null || true' EXIT
for _ in $(seq 1 60); do
  curl -fsS "http://127.0.0.1:$port/health/ready" >/dev/null 2>&1 && break
  sleep 1
done
node ../web/dist/check.js "http://127.0.0.1:$port" > ts-run.txt 2>&1 || true
cat ts-run.txt
node ../web/dist/cache-check.js "http://127.0.0.1:$port" > ts-cache.txt 2>&1 || true
cat ts-cache.txt
node ../web/dist/react-check.js "http://127.0.0.1:$port" > ts-react.txt 2>&1 || true
cat ts-react.txt
# Svelte's mount is in its browser build.
node --conditions=browser ../web/dist/frameworks-check.js "http://127.0.0.1:$port" > ts-frameworks.txt 2>&1 || true
cat ts-frameworks.txt
# One file, read from the running app as a frontend developer would, without the backend.
mkdir -p ../web-one
(cd ../web-one && CONTRACT_TOKEN=e2e-contract "$marlin" ts-client --from "http://127.0.0.1:$port" \
  --token-env CONTRACT_TOKEN --out api.ts > ../tsshop/ts-one.txt 2>&1) || { cat ts-one.txt; echo "error: marlin ts-client --from the running app failed" >&2; exit 1; }
(cd ../web-one && CONTRACT_TOKEN=e2e-contract "$marlin" ts-client --from "http://127.0.0.1:$port" \
  --token-env CONTRACT_TOKEN --out api.ts --check >/dev/null) || { echo "error: the client written --from the app isn't current" >&2; exit 1; }
set +e
(cd ../web-one && "$marlin" ts-client --from "http://127.0.0.1:$port" --out api.ts > ../tsshop/ts-denied.txt 2>&1)
code=$?
set -e
[ "$code" != 0 ] && grep -q "needs the contract token" ts-denied.txt \
  || { cat ts-denied.txt; echo "error: the contract was read without its token" >&2; exit 1; }
sed 's#"./api/runtime"#"./api"#' "$repo/scripts/e2e/ts-client/check.ts" > ../web-one/check.ts
../ts-tools/node_modules/.bin/tsc --strict --noUnusedLocals --noUnusedParameters --target es2022 --lib es2022,dom \
  --module commonjs --outDir ../web-one/dist ../web-one/check.ts
node ../web-one/dist/check.js "http://127.0.0.1:$port" > ts-one-run.txt 2>&1 || true
cat ts-one-run.txt
# An npm package, as backend CI publishes it: packed, installed in another frontend, type-checked
# against its declarations and run as JavaScript.
"$marlin" ts-client --package @acme/tsshop-api --out build/client > ts-package.txt 2>&1 \
  || { cat ts-package.txt; echo "error: marlin ts-client --package failed" >&2; exit 1; }
gradle_version="$(sed -n 's/^version = "\(.*\)"$/\1/p' build.gradle.kts)"
grep -q "\"version\": \"$gradle_version\"" build/client/package.json \
  || { cat build/client/package.json; echo "error: the package didn't take the app's version $gradle_version" >&2; exit 1; }
"$marlin" ts-client --package @acme/tsshop-api --out build/client --check >/dev/null \
  || { echo "error: the package isn't current right after writing it" >&2; exit 1; }
mkdir -p ../web-pkg
(cd build/client && npm pack --silent --pack-destination ../../../web-pkg >/dev/null)
(cd ../web-pkg && printf '{ "name": "web-pkg", "private": true, "type": "module" }\n' > package.json \
  && npm install --silent --no-audit --no-fund ./acme-tsshop-api-*.tgz >/dev/null)
sed 's#"./api/runtime"#"@acme/tsshop-api"#; s#"./api"#"@acme/tsshop-api"#' "$repo/scripts/e2e/ts-client/check.ts" > ../web-pkg/check.ts
../ts-tools/node_modules/.bin/tsc --strict --noUnusedLocals --noUnusedParameters --target es2022 --lib es2022,dom \
  --module nodenext --moduleResolution nodenext --outDir ../web-pkg/dist ../web-pkg/check.ts
node ../web-pkg/dist/check.js "http://127.0.0.1:$port" > ts-pkg-run.txt 2>&1 || true
cat ts-pkg-run.txt
kill "$app_pid"; wait "$app_pid" 2>/dev/null || true
trap - EXIT
grep -q "^ts-client OK" ts-run.txt || { cat app.log; echo "error: the TypeScript client's calls failed" >&2; exit 1; }
grep -q "^cache OK" ts-cache.txt || { cat app.log; echo "error: the TypeScript client's query cache failed" >&2; exit 1; }
grep -q "^react OK" ts-react.txt || { cat app.log; echo "error: the generated React hooks failed" >&2; exit 1; }
grep -q "^frameworks OK" ts-frameworks.txt || { cat app.log; echo "error: the generated Vue, Svelte or Angular bindings failed" >&2; exit 1; }
grep -q "^ts-client OK" ts-one-run.txt || { cat app.log; echo "error: the one-file TypeScript client's calls failed" >&2; exit 1; }
grep -q "^ts-client OK" ts-pkg-run.txt || { cat app.log; echo "error: the packaged client's calls failed" >&2; exit 1; }
# The package's runtime, cache and binding files are compiled from the .ts files and checked in.
"$repo/cli/templates/ts-client/compile.sh" "$PWD/../ts-tools/node_modules/.bin/tsc" "$PWD/../web-pkg" >/dev/null
for name in runtime cache react vue svelte angular; do
  for f in "$name.js" "$name.d.ts"; do
    cmp -s "../web-pkg/$f" "$repo/cli/templates/ts-client/$f" || {
      diff "../web-pkg/$f" "$repo/cli/templates/ts-client/$f" | head -20
      echo "error: cli/templates/ts-client/$f doesn't match its .ts file. Run cli/templates/ts-client/compile.sh <path to tsc> and commit the results." >&2
      exit 1
    }
  done
done

step "marlin new with postgres, security and ai features, and JSON logs"
cd "$work"
"$marlin" new agent-api --db postgres --features security,ai --log-format json >/dev/null
grep -q "format: json" agent-api/src/main/resources/application.yml \
  || { echo "error: --log-format json wasn't written to application.yml" >&2; exit 1; }
# Its tests start Postgres in Docker (marlin-testcontainers) and Flyway runs the resource's
# migration there, so this needs Docker.
# marlin g test adds signed-in success, 400 and 401 tests that run against the migrated table.
(cd agent-api && "$marlin" g res orders >/dev/null && "$marlin" g test c OrdersController >/dev/null && ./gradlew --quiet build)
grep -q 'testcase name="createAnswers401WithoutCredentials(TestClient)"' agent-api/build/test-results/test/*OrdersControllerTest.xml \
  && grep -q 'failures="0" errors="0"' agent-api/build/test-results/test/*OrdersControllerTest.xml \
  || { echo "error: the tests marlin g test wrote for the secured app didn't run or failed" >&2; exit 1; }
# With security, AuthModule provides a JwtAuthenticator, the generated controller is
# @Authenticated and its test signs in with @WithUser.
[ -f agent-api/src/main/java/com/example/agentapi/auth/AuthModule.java ] \
  || { echo "error: marlin add security didn't write auth/AuthModule.java" >&2; exit 1; }
# With ai, AiModule provides the ChatModel; the build above compiled it and the tests started it.
grep -q "AiModule.class" agent-api/src/main/java/com/example/agentapi/AppModule.java \
  && grep -q "AnthropicChatModel.builder()" agent-api/src/main/java/com/example/agentapi/ai/AiModule.java \
  || { echo "error: marlin add ai didn't write ai/AiModule.java and import it in AppModule" >&2; exit 1; }
(cd agent-api && "$marlin" routes) | has -E "^GET +/orders +signed in " \
  || { echo "error: the secured app's generated /orders routes aren't @Authenticated" >&2; exit 1; }
# The generated AccessTest calls every protected route as a stranger.
grep -q "GET /orders answers 401 without credentials" agent-api/build/test-results/test/*AccessTest*.xml \
  || { echo "error: the generated AccessTest didn't check the /orders routes" >&2; exit 1; }
grep -q "Started Postgres for tests" agent-api/build/test-results/test/*.xml \
  || { echo "error: the postgres app's tests didn't start Postgres" >&2; exit 1; }
grep -q "Applied 1 migration" agent-api/build/test-results/test/*.xml \
  || { echo "error: Flyway didn't migrate the test database" >&2; exit 1; }
# With Postgres the resource's repository is a @Repository interface; the processor writes
# OrdersRepository_Impl and the controller test runs it against the migrated table.
grep -q "public interface OrdersRepository extends CrudRepository<Order, UUID>" \
  "$(find agent-api/src/main/java -name OrdersRepository.java)" \
  || { echo "error: marlin g res didn't write a @Repository interface in the postgres app" >&2; exit 1; }
find agent-api/build/generated -name OrdersRepository_Impl.java | has . \
  || { echo "error: the processor didn't generate OrdersRepository_Impl" >&2; exit 1; }
# marlin g en and g repo on their own write the same kinds: a @Table record, and a @Repository
# interface on it whose module imports the DatabaseModule.
(cd agent-api && "$marlin" g mo invoices --force >/dev/null && "$marlin" g en invoice -p invoices --force >/dev/null \
  && "$marlin" g repo invoices -p invoices --force >/dev/null && ./gradlew --quiet compileJava)
grep -q 'public interface InvoicesRepository extends CrudRepository<Invoice, UUID>' \
  "$(find agent-api/src/main/java -name InvoicesRepository.java)" \
  && grep -q 'imports = DatabaseModule.class' "$(find agent-api/src/main/java -name InvoicesModule.java)" \
  && find agent-api/build/generated -name InvoicesRepository_Impl.java | has . \
  || { echo "error: marlin g en and g repo didn't write a @Table record and a generated repository" >&2; exit 1; }
# The invoices table doesn't exist, so the module goes again before db sync checks the entities.
(cd agent-api && "$marlin" remove m invoices --force --yes --no-check >/dev/null && ./gradlew --quiet classes)
[ -z "$(find agent-api/src/main/java -path '*invoices*' -name '*.java')" ] \
  || { echo "error: marlin remove m invoices left files behind" >&2; exit 1; }
# The Dev UI's Data section reads marlin-data.json: the entity and its repository's SQL.
grep -q '"name": "Order", "type": "com.example.agentapi.orders.entity.Order", "table": "orders"' \
  agent-api/build/classes/java/main/META-INF/marlin/marlin-data.json \
  && grep -q '"name": "OrdersRepository"' agent-api/build/classes/java/main/META-INF/marlin/marlin-data.json \
  || { echo "error: the processor didn't describe Order and OrdersRepository in marlin-data.json" >&2; exit 1; }
# marlin new writes the Dev UI's and Swagger's switches into the dev profile, so they can be turned off.
python3 - agent-api/src/main/resources/application-dev.yml <<'PY' || { echo "error: application-dev.yml lacks the Dev UI and Swagger switches" >&2; exit 1; }
import sys
text = open(sys.argv[1]).read()
for line in ("  dev:\n    # The Dev UI at /_marlin.", "    enabled: true\n    data:\n", "    console:\n", "      writes: false\n", "  openapi:\n"):
    assert line in text, line
PY

step "marlin g with fields (ADR 0070): a resource, an entity with its migration and repository, a dto, a config and an enum; db sync checks the tables"
cd "$work"
"$marlin" new fields-api --db postgres >/dev/null
# Fields with ?, () or <> are quoted: zsh and bash read them as patterns or redirects.
(cd fields-api \
  && "$marlin" g res transaction amount:decimal 'type:enum(DEPOSIT,WITHDRAWAL)' 'note:text?' 'reference:string(40):unique' email:email >/dev/null \
  && "$marlin" g entity wallet balance:decimal 'currency:enum(NGN,USD)' 'tags:list<string>?' createdAt:instant version:long \
       --migration --repo --builder --with --force >/dev/null \
  && "$marlin" g dto create-wallet balance:decimal:required note:text:optional --force >/dev/null \
  && "$marlin" g config payments gatewayUrl:url=https://pay.example.com timeout:duration=10s retries:int=3 --force >/dev/null \
  && "$marlin" g enum currency-code ngn usd --force >/dev/null \
  && ./gradlew --quiet build)
grep -q 'tests="2" skipped="0" failures="0" errors="0"' fields-api/build/test-results/test/*TransactionsControllerTest.xml \
  || { echo "error: the tests marlin g res wrote from the fields didn't pass" >&2; exit 1; }
grep -q '@NotBlank @Size(max = 40) String reference' "$(find fields-api/src/main/java -name CreateTransactionRequest.java)" \
  && grep -q 'implements WalletWith' "$(find fields-api/src/main/java -name Wallet.java)" \
  && grep -q '@Default("10s") Duration timeout' "$(find fields-api/src/main/java -name PaymentsConfig.java)" \
  && grep -q 'NGN,' "$(find fields-api/src/main/java -name CurrencyCode.java)" \
  || { echo "error: marlin g didn't write the records from their fields" >&2; exit 1; }

step "marlin g mapper (ADR 0091): a @Mapper for an entity and its request, both ways, built, wired and tested"
(cd fields-api \
  && "$marlin" g mapper transaction --from Transaction --to CreateTransactionRequest --force >/dev/null \
  && ./gradlew --quiet build)
grep -q 'tests="1" skipped="0" failures="0" errors="0"' fields-api/build/test-results/test/*TransactionMapperTest.xml \
  || { echo "error: the mapper marlin g mapper wrote didn't build and pass its test" >&2; exit 1; }
grep -rq 'new [a-z.]*TransactionMapper_Impl()' fields-api/build/generated \
  || { echo "error: the module doesn't wire TransactionMapper_Impl" >&2; exit 1; }
# The build compares each @Table record with the tables the migrations make.
(cd fields-api && "$marlin" db sync >/dev/null && ./gradlew --quiet compileJava) \
  || { echo "error: the migrations marlin g wrote from the fields don't match the records" >&2; exit 1; }
# g field and remove field change the record and draft ALTER TABLE migrations to match.
(cd fields-api && "$marlin" g field Wallet 'nickname:string(40):unique' --force >/dev/null \
  && "$marlin" remove field Wallet tags --force >/dev/null \
  && "$marlin" db sync >/dev/null && ./gradlew --quiet compileJava) \
  || { echo "error: marlin g field and remove field didn't leave the record matching its table" >&2; exit 1; }
ls fields-api/src/main/resources/db/migration | has 'add_nickname_to_wallets' \
  && ls fields-api/src/main/resources/db/migration | has 'drop_tags_from_wallets' \
  || { echo "error: marlin g field and remove field didn't draft their migrations" >&2; exit 1; }

step "marlin security lock, then diff fails when a route becomes more open"
(
  cd agent-api
  "$marlin" security lock
  "$marlin" security diff
  git add access.lock.json && git commit -q -m "Lock access"
  controller=$(find src/main/java -name OrdersController.java)
  cp "$controller" "$controller.orig"
  sed -i.bak 's/^@Authenticated$/@Public/; s/^import dev.blackmarlin.annotations.Authenticated;$/import dev.blackmarlin.annotations.Public;/' "$controller"
  rm -f "$controller.bak"
  grep -q "^@Public$" "$controller" || { echo "error: couldn't make $controller @Public" >&2; exit 1; }
  ./gradlew --quiet classes
  if "$marlin" security diff --against HEAD | tee diff.txt; then
    echo "error: marlin security diff passed although /orders became public" >&2; exit 1
  fi
  grep -qE "MORE OPEN +GET /orders +was signed in, now PUBLIC" diff.txt \
    || { echo "error: marlin security diff didn't report GET /orders as more open" >&2; exit 1; }
  mv "$controller.orig" "$controller" && rm diff.txt
)

step "marlin new --auth-default: signed in by default, g co follows it, and the diff catches a route falling back"
(
  "$marlin" new secure-api --features security --auth-default >/dev/null
  cd secure-api
  grep -q "^@Authenticated$" src/main/java/com/example/secureapi/AppModule.java \
    || { echo "error: marlin new --auth-default didn't put @Authenticated on AppModule" >&2; exit 1; }
  "$marlin" g co orders >/dev/null
  controller=$(find src/main/java -name OrdersController.java)
  if grep -q "^@Authenticated$" "$controller"; then
    echo "error: marlin g co wrote @Authenticated although the app's default already requires it" >&2; exit 1
  fi
  ./gradlew --quiet build
  grep -q "GET /orders answers 401 without credentials" build/test-results/test/*AccessTest*.xml \
    || { echo "error: the generated AccessTest didn't check the route on the app default" >&2; exit 1; }
  "$marlin" routes | has -E "^GET +/orders +signed in \(app default\)" \
    || { echo "error: marlin routes didn't mark GET /orders as on the app default" >&2; exit 1; }
  # Lock it with a rule of its own, then take the rule away: the route falls back to the default.
  perl -pi -e 's/^\@Controller\("\/orders"\)$/\@Authenticated\n\@Controller("\/orders")/; s/^import dev\.blackmarlin\.annotations\.Controller;$/import dev.blackmarlin.annotations.Authenticated;\nimport dev.blackmarlin.annotations.Controller;/' "$controller"
  grep -q "^@Authenticated$" "$controller" || { echo "error: couldn't add @Authenticated to $controller" >&2; exit 1; }
  ./gradlew --quiet classes
  "$marlin" security lock >/dev/null
  git add -A && git commit -q -m "Orders, locked"
  sed -i.bak '/^@Authenticated$/d; /^import dev.blackmarlin.annotations.Authenticated;$/d' "$controller" && rm "$controller.bak"
  ./gradlew --quiet classes
  if "$marlin" security diff --against HEAD | tee diff.txt; then
    echo "error: marlin security diff passed although GET /orders now relies on the app default" >&2; exit 1
  fi
  grep -qE "ON DEFAULT +GET /orders +was signed in, now signed in \(app default\)" diff.txt \
    || { echo "error: marlin security diff didn't report GET /orders as on the app default" >&2; exit 1; }
  rm diff.txt
)

step "marlin remove <kind> <name>: a service still in use is refused, then a controller and a whole resource go and the app still builds"
(
  "$marlin" new trim-api >/dev/null
  cd trim-api
  "$marlin" g res orders >/dev/null
  git add -A && git commit -q -m "Orders"
  "$marlin" g res customers >/dev/null
  git add -A && git commit -q -m "Customers"
  # Outputs go outside the app, so its git tree stays clean for the next removal.
  out="$work/trim-api-remove.txt"
  if "$marlin" remove s OrdersService > "$out"; then
    echo "error: marlin remove s OrdersService passed although OrdersController uses it" >&2; exit 1
  fi
  grep -q "OrdersService is still used, so nothing was removed" "$out" \
    || { cat "$out"; echo "error: marlin remove didn't say why it refused" >&2; exit 1; }
  [ -n "$(find src/main/java -name OrdersService.java)" ] \
    || { echo "error: a refused marlin remove deleted OrdersService" >&2; exit 1; }
  "$marlin" remove c OrdersController > "$out"
  grep -q "The app still compiles." "$out" || { cat "$out"; echo "error: the app didn't compile after removing OrdersController" >&2; exit 1; }
  [ -z "$(find src -name 'OrdersController*.java')" ] \
    || { echo "error: marlin remove c left OrdersController or its test" >&2; exit 1; }
  ! grep -q "OrdersController" "$(find src/main/java -name OrdersModule.java)" \
    || { echo "error: marlin remove c left OrdersController in OrdersModule" >&2; exit 1; }
  git add -A && git commit -q -m "No orders controller"
  "$marlin" remove res customers > "$out"
  grep -q "The app still compiles." "$out" || { cat "$out"; echo "error: the app didn't compile after removing the customers resource" >&2; exit 1; }
  grep -q "__create_customers.sql: the customers table stays" "$out" \
    || { cat "$out"; echo "error: marlin remove res didn't say the migration stays" >&2; exit 1; }
  [ ! -d src/main/java/com/example/trimapi/customers ] && [ ! -d src/test/java/com/example/trimapi/customers ] \
    || { echo "error: marlin remove res left the customers package" >&2; exit 1; }
  ! grep -q "CustomersModule" src/main/java/com/example/trimapi/AppModule.java \
    || { echo "error: marlin remove res left CustomersModule in AppModule's imports" >&2; exit 1; }
  rm "$out"
  ./gradlew --quiet build
)

step "marlin new --workspace: two apps and a library one of them uses, built as one Gradle build; the app serves the library's route"
(
  "$marlin" new acme --workspace --apps orders,billing >/dev/null
  cd acme
  [ -f apps/orders/build.gradle.kts ] && [ ! -e apps/orders/settings.gradle.kts ] && [ ! -e apps/orders/gradlew ] \
    || { echo "error: a workspace app should build with the workspace's settings and wrapper" >&2; exit 1; }
  grep -q "port: 6276" apps/billing/src/main/resources/application.yml \
    || { echo "error: the second app should get the next port" >&2; exit 1; }
  if "$marlin" routes > "$work/acme-root.txt" 2>&1; then
    echo "error: marlin routes at the workspace root should say to pick an app" >&2; exit 1
  fi
  grep -q "is the acme workspace, not an app" "$work/acme-root.txt" || { cat "$work/acme-root.txt"; exit 1; }
  "$marlin" g library auth --into apps/orders >/dev/null
  grep -q 'implementation(project(":libs:auth"))' apps/orders/build.gradle.kts \
    && grep -q "AuthModule.class" apps/orders/src/main/java/com/example/acme/orders/AppModule.java \
    || { echo "error: g library --into didn't make orders use auth" >&2; exit 1; }
  git add -A && git commit -q -m "Auth library"
  # --into all and --project all: one library and one capability for every app.
  "$marlin" g library events --into all >/dev/null
  "$marlin" add cache --project all >/dev/null
  for app in orders billing; do
    grep -q 'implementation(project(":libs:events"))' "apps/$app/build.gradle.kts" \
      && grep -q "marlin-cache" "apps/$app/build.gradle.kts" \
      || { echo "error: --into all and --project all should reach apps/$app" >&2; exit 1; }
  done
  git add -A && git commit -q -m "Events library and the cache in every app"
  (cd libs/auth && "$marlin" g co tokens >/dev/null)
  git add -A && git commit -q -m "Tokens controller"
  # orders injects what auth exports and serves the route auth's module declares.
  cat > apps/orders/src/test/java/com/example/acme/orders/AuthLibraryTest.java <<'JAVA'
package com.example.acme.orders;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.acme.auth.AuthService;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class AuthLibraryTest {

    @Test
    void usesTheLibrary(AuthService auth, TestClient client) {
        assertEquals("auth", auth.describe());
        assertEquals(200, client.get("/tokens").status());
    }
}
JAVA
  "$marlin" build
  [ -x apps/orders/build/install/orders/bin/orders ] && [ -x apps/billing/build/install/billing/bin/billing ] \
    || { echo "error: marlin build at the workspace root didn't install both apps" >&2; exit 1; }
  "$marlin" routes --project apps/orders | has "^GET  *\/tokens  *PUBLIC  *TokensController" \
    || { echo "error: marlin routes for orders didn't list the library's /tokens route" >&2; exit 1; }
  ! "$marlin" routes --project apps/billing | has "/tokens" \
    || { echo "error: billing doesn't use auth, so it shouldn't serve /tokens" >&2; exit 1; }
  grep -q "COPY build/install/orders/ ./" apps/orders/Dockerfile \
    || { echo "error: a workspace app should start with a Dockerfile for its own install folder" >&2; exit 1; }
  "$marlin" add github-actions >/dev/null
  grep -q "app: \[billing, orders\]" .github/workflows/ci.yml \
    || { echo "error: the workspace pipeline should publish an image per app" >&2; exit 1; }
  # One compose.yaml for the workspace; marlin remove docker takes an app out of it and the pipeline.
  "$marlin" add docker >/dev/null
  grep -q "build: apps/orders" compose.yaml && grep -q "build: apps/billing" compose.yaml && [ ! -e apps/orders/compose.yaml ] \
    || { echo "error: marlin add docker at the root should write one compose.yaml for every app" >&2; exit 1; }
  "$marlin" remove docker --project billing >/dev/null
  [ ! -e apps/billing/Dockerfile ] && ! grep -q "build: apps/billing" compose.yaml && grep -q "app: \[orders\]" .github/workflows/ci.yml \
    || { echo "error: marlin remove docker --project billing should take billing out of compose.yaml and the pipeline" >&2; exit 1; }
  # Deployments: each app's own overlays, one k8s/dev for the dev cluster, and a pipeline that
  # deploys every app (ADR 0068). billing gets its Dockerfile back.
  "$marlin" add deployment > deployment.txt
  grep -q "BILLING_SECRETS, ORDERS_SECRETS" deployment.txt \
    || { cat deployment.txt; echo "error: marlin add deployment at the root should name each app's settings secret" >&2; exit 1; }
  grep -q "  - ../../apps/billing/k8s/overlays/dev" k8s/dev/kustomization.yaml \
    && grep -q "  - ../../apps/orders/k8s/overlays/dev" k8s/dev/kustomization.yaml \
    || { echo "error: the workspace's k8s/dev should include every app's dev overlay" >&2; exit 1; }
  [ -f apps/orders/k8s/overlays/staging/kustomization.yaml ] && [ -f k8s/deploy.sh ] && grep -qx "deploy: kubernetes" marlin.yml \
    || { echo "error: marlin add deployment didn't write the staging overlays, k8s/deploy.sh or deploy: in marlin.yml" >&2; exit 1; }
  grep -q "{ app: billing, secret: BILLING }" .github/workflows/ci.yml && grep -q "  deploy-prod:" .github/workflows/ci.yml \
    && grep -q "run: sh k8s/deploy.sh --workspace-dev ghcr.io/\${{ github.repository }} \${{ github.sha }} billing orders" .github/workflows/ci.yml \
    || { echo "error: the workspace pipeline should deploy every app, and dev once with k8s/dev" >&2; exit 1; }
  if command -v kubectl >/dev/null; then
    kubectl kustomize k8s/dev > dev.yaml || { echo "error: the workspace's k8s/dev doesn't render" >&2; exit 1; }
    [ "$(grep -c "^kind: Deployment" dev.yaml)" -ge 2 ] || { echo "error: k8s/dev should run both apps" >&2; exit 1; }
    rm dev.yaml
    # dev in a cluster: one apply of k8s/dev with each app's image by digest. Stand-ins for kubectl
    # (it renders what would be applied) and docker (it "pulls" any tag) never reach a cluster.
    stub="$work/workspace-stub"
    mkdir -p "$stub"
    real_kubectl="$(command -v kubectl)"
    cat > "$stub/kubectl" <<SH
#!/bin/sh
echo "kubectl \$*" >> "$stub/calls"
case "\$1 \$2" in
  "config current-context") echo e2e ;;
  "apply -k") "$real_kubectl" kustomize "\$3" > "$stub/applied.yaml" ;;
esac
SH
    cat > "$stub/docker" <<'SH'
#!/bin/sh
case "$1" in
  pull) ;;
  inspect) echo "${4%:*}@sha256:$(printf '%064d' 1)" ;;
esac
SH
    chmod +x "$stub/kubectl" "$stub/docker"
    PATH="$stub:$PATH" CI=true KUBE_CONFIG=e2e sh k8s/deploy.sh --workspace-dev ghcr.io/acme/biz abc123 billing orders > deploy.out \
      || { cat deploy.out; echo "error: deploy.sh --workspace-dev failed" >&2; exit 1; }
    grep -q "image: ghcr.io/acme/biz/orders@sha256:" "$stub/applied.yaml" && grep -q "image: ghcr.io/acme/biz/billing@sha256:" "$stub/applied.yaml" \
      && grep -q "rollout status deployment/orders" "$stub/calls" && grep -q "Deployed billing orders to dev" deploy.out \
      || { cat deploy.out; echo "error: deploy.sh --workspace-dev should apply k8s/dev with both apps' images by digest" >&2; exit 1; }
    [ ! -e k8s/.deploy-dev ] || { echo "error: deploy.sh --workspace-dev left its overlay behind" >&2; exit 1; }
    rm -rf "$stub" deploy.out
  fi
  if "$marlin" remove kubernetes > refused.txt 2>&1 || ! grep -q "marlin remove deployment" refused.txt; then
    cat refused.txt; echo "error: marlin remove kubernetes should refuse while the pipeline deploys" >&2; exit 1
  fi
  rm refused.txt
  "$marlin" remove deployment >/dev/null
  ! grep -q "deploy-staging" .github/workflows/ci.yml && [ ! -e k8s/deploy.sh ] \
    || { echo "error: marlin remove deployment should take the deploy jobs and k8s/deploy.sh out" >&2; exit 1; }
  rm deployment.txt
  "$marlin" test --project orders,billing >/dev/null \
    || { echo "error: marlin test --project orders,billing should test those two apps" >&2; exit 1; }
  # Published, the library's jar carries its metadata where javac finds it: next to the module class.
  (cd libs/auth && "$marlin" add publish >/dev/null)
  ./gradlew -q :libs:auth:publish
  repo="$PWD/libs/auth/build/repo"
  jar="$repo/com/example/acme/auth/auth/0.1.0/auth-0.1.0.jar"
  unzip -l "$jar" > "$work/auth-jar.txt"
  grep -q "com/example/acme/auth/AuthModule.marlin$" "$work/auth-jar.txt" \
    || { cat "$work/auth-jar.txt"; echo "error: the published jar should carry AuthModule's metadata pointer" >&2; exit 1; }
  grep -q "<artifactId>marlin-style-modules</artifactId>" "${jar%.jar}.pom" \
    || { echo "error: the published POM should list the library's dependencies" >&2; exit 1; }
  rm "$work/acme-root.txt" "$work/auth-jar.txt"
)

step "a library published from a workspace, used by an app in another repository; marlin routes lists its route"
(
  "$marlin" new shop --minimal --no-docker --skip-git >/dev/null
  cd shop
  perl -0pi -e 's|(    mavenCentral\(\)\n\})|    mavenCentral()\n    maven { url = uri("'"$work"'/acme/libs/auth/build/repo") }\n}|' build.gradle.kts
  perl -0pi -e 's|(    // marlin:dependencies-end)|    implementation("com.example.acme.auth:auth:0.1.0")\n$1|' build.gradle.kts
  perl -0pi -e 's|import dev.blackmarlin.annotations.Module;|import com.example.acme.auth.AuthModule;\nimport dev.blackmarlin.annotations.Module;|; s|imports = HelloModule.class|imports = {HelloModule.class, AuthModule.class}|' \
    src/main/java/com/example/shop/AppModule.java
  "$marlin" build > "$work/shop-build.txt" 2>&1 || { cat "$work/shop-build.txt"; exit 1; }
  ! grep -q "built without this version" "$work/shop-build.txt" \
    || { cat "$work/shop-build.txt"; echo "error: the processor should find the library's metadata in its jar" >&2; exit 1; }
  "$marlin" routes | has "^GET  *\/tokens  *PUBLIC  *TokensController" \
    || { echo "error: marlin routes should list the published library's /tokens route" >&2; exit 1; }
  rm "$work/shop-build.txt"
)

step "marlin add access: roles and groups in the database, migrated and tested on Postgres"
(
  cd agent-api
  "$marlin" add access
  ls src/main/resources/db/migration/*__marlin_access.sql >/dev/null \
    || { echo "error: marlin add access didn't write the migration" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/access/AccessModule.java ] && [ -f src/main/java/com/example/agentapi/database/DatabaseModule.java ] \
    || { echo "error: marlin add access didn't write AccessModule and DatabaseModule" >&2; exit 1; }
  grep -q "AccessModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: AccessModule isn't in AppModule's imports" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "Applied 2 migrations" build/test-results/test/*.xml \
    || { echo "error: the marlin-access migration didn't run on the test database" >&2; exit 1; }
)

step "marlin add accounts: tokens and cookie sessions on Postgres, without second factors, then marlin add cors"
(
  cd agent-api
  "$marlin" add accounts
  ls src/main/resources/db/migration/*__marlin_accounts.sql >/dev/null \
    || { echo "error: marlin add accounts didn't write the migration" >&2; exit 1; }
  grep -q "AccountsModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: AccountsModule isn't in AppModule's imports" >&2; exit 1; }
  grep -q "import com.example.agentapi.database.DatabaseModule;" src/main/java/com/example/agentapi/accounts/AccountsModule.java \
    || { echo "error: AccountsModule doesn't reuse the DatabaseModule marlin add access wrote" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/accounts/controller/AccountsController.java ] \
    && [ -f src/test/java/com/example/agentapi/accounts/controller/AccountsControllerTest.java ] \
    || { echo "error: marlin add accounts didn't put its controllers in the layer layout's controller folder" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/accounts/dto/SignInRequest.java ] \
    && grep -q "^import com.example.agentapi.accounts.dto.SignInRequest;" src/main/java/com/example/agentapi/accounts/controller/AccountsController.java \
    && ! grep -q "record " src/main/java/com/example/agentapi/accounts/controller/AccountsController.java \
    || { echo "error: marlin add accounts didn't put its request and response records in accounts/dto" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "Applied 4 migrations" build/test-results/test/*.xml \
    || { echo "error: the marlin-accounts and marlin-sessions migrations didn't run on the test database" >&2; exit 1; }
  grep -q 'testcase name="browsersUseASessionCookieAndTheCsrfToken' build/test-results/test/*AccountsControllerTest*.xml \
    || { echo "error: the generated AccountsControllerTest didn't run" >&2; exit 1; }
  ! ls src/main/resources/db/migration/*__marlin_mfa.sql src/main/java/com/example/agentapi/accounts/controller/MfaController.java 2>/dev/null \
    && ! grep -q '@Post("/sign-in/second-factor")' src/main/java/com/example/agentapi/accounts/controller/AccountsController.java \
    || { echo "error: marlin add accounts wrote second factors; they come with marlin add mfa" >&2; exit 1; }
  grep -q '"logger":"dev.blackmarlin.audit"' build/test-results/test/*AccountsControllerTest*.xml \
    || { echo "error: the generated accounts tests didn't write audit events to the JSON log" >&2; exit 1; }
  grep -rq "RateLimitInterceptor(app::rateLimitStore, 10" build/generated \
    || { echo "error: the sign-in routes aren't rate limited in the generated wiring" >&2; exit 1; }
  "$marlin" routes | has "RateLimit(10/PT1M per IP)" \
    || { echo "error: marlin routes doesn't show the sign-in rate limit" >&2; exit 1; }

  "$marlin" add cors >/dev/null
  [ "$(grep -c '^marlin:' src/main/resources/application.yml)" = 1 ] \
    || { echo "error: marlin add cors wrote a second marlin: section" >&2; exit 1; }
  grep -q 'origins: ${CORS_ORIGINS:}' src/main/resources/application.yml \
    || { echo "error: marlin add cors didn't add marlin.cors.origins" >&2; exit 1; }
  ./gradlew --quiet build
)

step "marlin add oauth2: sign-in with providers, tested against a stub OIDC provider"
(
  cd agent-api
  "$marlin" add oauth2
  ls src/main/resources/db/migration/*__marlin_oauth2.sql >/dev/null \
    || { echo "error: marlin add oauth2 didn't write the migration" >&2; exit 1; }
  grep -q "OAuth2Module.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: OAuth2Module isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/oauth2/OAuth2Module.java ] \
    && [ -f src/main/java/com/example/agentapi/oauth2/controller/OAuth2Controller.java ] \
    || { echo "error: marlin add oauth2 didn't follow the layer layout (oauth2/, oauth2/controller/)" >&2; exit 1; }
  grep -q "GOOGLE_CLIENT_ID=" .env.example \
    || { echo "error: marlin add oauth2 didn't add the provider settings to .env.example" >&2; exit 1; }
  ./gradlew --quiet build
  ls src/main/resources/db/migration/*__marlin_one_time_codes.sql >/dev/null \
    || { echo "error: marlin add oauth2 didn't write the one-time codes its sign-in codes use" >&2; exit 1; }
  grep -q "Applied 6 migrations" build/test-results/test/*.xml \
    || { echo "error: the marlin-oauth2 and one-time codes migrations didn't run on the test database" >&2; exit 1; }
  grep -q 'testcase name="anAppOnAnotherOriginSignsInWithAProvider' build/test-results/test/*OAuth2ControllerTest*.xml \
    || { echo "error: the generated OAuth2ControllerTest didn't run" >&2; exit 1; }
  grep -q 'testcase name="anAccountWithThatEmailIsNotTakenOver' build/test-results/test/*OAuth2ControllerTest*.xml \
    || { echo "error: the generated OAuth2ControllerTest doesn't check that accounts aren't linked by email" >&2; exit 1; }
  "$marlin" routes | has "/auth/oauth2/{provider}/callback" \
    || { echo "error: marlin routes doesn't list the provider callback" >&2; exit 1; }
)

step "marlin add mfa and marlin add otp: second factors for accounts, and one-time codes of the app's own"
(
  cd agent-api
  "$marlin" add mfa
  ls src/main/resources/db/migration/*__marlin_mfa.sql >/dev/null \
    && [ "$(ls src/main/resources/db/migration/*__marlin_one_time_codes.sql | wc -l | tr -d ' ')" = 1 ] \
    || { echo "error: marlin add mfa didn't write its migration, or wrote marlin_one_time_codes a second time" >&2; exit 1; }
  grep -q "MfaModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: MfaModule isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/mfa/MfaModule.java ] \
    && [ -f src/main/java/com/example/agentapi/mfa/controller/MfaController.java ] \
    && [ -f src/test/java/com/example/agentapi/mfa/controller/MfaControllerTest.java ] \
    && [ -f src/main/java/com/example/agentapi/mfa/dto/SecondFactorRequest.java ] \
    || { echo "error: marlin add mfa didn't follow the layer layout (mfa/, mfa/controller/, mfa/dto/)" >&2; exit 1; }
  ! grep -q "secondFactors" src/main/java/com/example/agentapi/accounts/AccountsModule.java \
    || { echo "error: marlin add mfa edited AccountsModule; marlin-accounts connects MfaModule's setup itself" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "Applied 7 migrations" build/test-results/test/*.xml \
    || { echo "error: the second-factor migration didn't run on the test database" >&2; exit 1; }
  grep -q 'testcase name="anAuthenticatorAppBecomesASecondFactor' build/test-results/test/*MfaControllerTest*.xml \
    || { echo "error: the generated MfaControllerTest didn't run" >&2; exit 1; }
  grep -q 'answers 401 without a second factor in the last 10 minutes' build/test-results/test/*AccessTest*.xml \
    || { echo "error: the generated AccessTest doesn't cover MfaController's @SecondFactor routes" >&2; exit 1; }

  "$marlin" add otp
  [ -f src/main/java/com/example/agentapi/otp/OtpModule.java ] \
    && grep -q "OtpModule.class" src/main/java/com/example/agentapi/AppModule.java \
    && grep -q "dev.blackmarlin:marlin-otp" build.gradle.kts \
    && [ "$(ls src/main/resources/db/migration/*__marlin_one_time_codes.sql | wc -l | tr -d ' ')" = 1 ] \
    || { echo "error: marlin add otp didn't write OtpModule, register it and add marlin-otp, or wrote the migration twice" >&2; exit 1; }
  ./gradlew --quiet build
  "$marlin" remove otp >/dev/null
  [ ! -f src/main/java/com/example/agentapi/otp/OtpModule.java ] \
    && ! grep -q "OtpModule" src/main/java/com/example/agentapi/AppModule.java \
    && ls src/main/resources/db/migration/*__marlin_one_time_codes.sql >/dev/null \
    || { echo "error: marlin remove otp didn't take OtpModule out, or deleted the migration MFA uses" >&2; exit 1; }
)

step "marlin add devices: the devices accounts sign in on, listed and renamed through DevicesController"
(
  cd agent-api
  "$marlin" add devices
  ls src/main/resources/db/migration/*__marlin_devices.sql >/dev/null \
    || { echo "error: marlin add devices didn't write the migration" >&2; exit 1; }
  grep -q "DevicesModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: DevicesModule isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/devices/DevicesModule.java ] \
    && [ -f src/main/java/com/example/agentapi/devices/controller/DevicesController.java ] \
    && [ -f src/test/java/com/example/agentapi/devices/controller/DevicesControllerTest.java ] \
    || { echo "error: marlin add devices didn't follow the layer layout (devices/, devices/controller/)" >&2; exit 1; }
  grep -q "new-device: notify" src/main/resources/application.yml \
    || { echo "error: marlin add devices didn't add marlin.devices to application.yml" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "Applied 8 migrations" build/test-results/test/*.xml \
    || { echo "error: the marlin-devices migration didn't run on the test database" >&2; exit 1; }
  grep -B1 "public SignedOut signOutOthers" src/main/java/com/example/agentapi/devices/controller/DevicesController.java | has "@SecondFactor" \
    || { echo "error: with marlin add mfa, signing out the other devices doesn't ask for a second factor" >&2; exit 1; }
  grep -q 'testcase name="signingInRecordsTheDeviceAndItsOwnerSeesIt' build/test-results/test/*DevicesControllerTest*.xml \
    || { echo "error: the generated DevicesControllerTest didn't run" >&2; exit 1; }
  "$marlin" routes | has "/me/devices/sign-out-others" \
    || { echo "error: marlin routes doesn't list the devices routes" >&2; exit 1; }
)

step "marlin add network: sightings per account and address, with the Tor list off in tests"
(
  cd agent-api
  "$marlin" add network
  ls src/main/resources/db/migration/*__marlin_network.sql >/dev/null \
    || { echo "error: marlin add network didn't write the migration" >&2; exit 1; }
  grep -q "NetworkModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: NetworkModule isn't in AppModule's imports" >&2; exit 1; }
  grep -q "NETWORK_ASN_DATABASE=" .env.example \
    || { echo "error: marlin add network didn't add the IP database paths to .env.example" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "Applied 9 migrations" build/test-results/test/*.xml \
    || { echo "error: the marlin-network migration didn't run on the test database" >&2; exit 1; }
)

step "marlin ts-client with accounts: tokens, a session, second factors and step-up, against the app on Postgres"
(
  cd agent-api
  "$marlin" ts-client --out ../agent-web/api >/dev/null
  grep -q "export function tokens" ../agent-web/api/auth.ts && grep -q "export function session" ../agent-web/api/auth.ts \
    || { echo "error: marlin ts-client didn't find the accounts routes for tokens() and session()" >&2; exit 1; }
  grep -q "export type TokenSignIn = Tokens | SecondFactorRequired;" ../agent-web/api/schemas.ts \
    || { echo "error: the sign-in result isn't typed from its sealed interface" >&2; exit 1; }
  grep -q 'new Client(options, .*{ devices: true })' ../agent-web/api/client.ts \
    || { echo "error: marlin ts-client didn't turn the device headers on for an app with devices" >&2; exit 1; }
  cp "$repo/scripts/e2e/ts-client/auth-check.ts" ../agent-web/auth-check.ts
  ../ts-tools/node_modules/.bin/tsc --strict --noUnusedLocals --noUnusedParameters --target es2022 --lib es2022,dom \
    --module commonjs --outDir ../agent-web/dist ../agent-web/auth-check.ts
  ./gradlew --quiet installDist
  # A throwaway Postgres; the label lets the leftover check find it.
  db="marlin-db-sync-tsauth-$$"
  docker run -d --rm --name "$db" --label dev.blackmarlin.db-sync=true -e POSTGRES_PASSWORD=postgres \
    -e POSTGRES_DB=agentapi -p 127.0.0.1::5432 postgres:17-alpine >/dev/null
  trap 'kill "${app_pid:-}" 2>/dev/null || true; docker rm -f "$db" >/dev/null 2>&1 || true' EXIT
  for _ in $(seq 1 60); do
    docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break
    sleep 1
  done
  db_port="$(docker port "$db" 5432/tcp | head -1 | sed 's/.*://')"
  port="$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
  # Random secrets for this run only: the token signing key, and the key for @Encrypt columns (TOTP secrets).
  jwt="$(python3 -c 'import secrets; print(secrets.token_hex(24))')"
  data_key="$(python3 -c 'import secrets, base64; print(base64.b64encode(secrets.token_bytes(32)).decode())')"
  DB_URL="jdbc:postgresql://127.0.0.1:$db_port/agentapi" DB_USER=postgres DB_PASSWORD=postgres JWT_SECRET="$jwt" \
    build/install/agent-api/bin/agent-api --marlin.server.port="$port" --marlin.encryption.keys.k1="$data_key" \
    --marlin.network.tor.enabled=false > app.log 2>&1 &
  app_pid=$!
  for _ in $(seq 1 90); do
    curl -fsS "http://127.0.0.1:$port/health/ready" >/dev/null 2>&1 && break
    sleep 1
  done
  node ../agent-web/dist/auth-check.js "http://127.0.0.1:$port" > ts-auth.txt 2>&1 || true
  cat ts-auth.txt
  kill "$app_pid"; wait "$app_pid" 2>/dev/null || true
  docker rm -f "$db" >/dev/null
  trap - EXIT
  grep -q "^ts-client auth OK" ts-auth.txt || { tail -50 app.log; echo "error: the TypeScript client's sign-in helpers failed" >&2; exit 1; }
)

step "marlin g seed and marlin seed: a seeder, then made-up rows in every table, on Postgres"
(
  cd agent-api
  git add -A >/dev/null && git commit -qm "before seed" >/dev/null || true
  "$marlin" g seed admin-orders >/dev/null
  seeder="src/main/java/com/example/agentapi/seed/AdminOrdersSeeder.java"
  [ -f "$seeder" ] && grep -q "imports = DatabaseModule.class, providers = AdminOrdersSeeder.class" \
    src/main/java/com/example/agentapi/seed/SeedModule.java \
    || { echo "error: marlin g seed didn't write the seeder and its SeedModule" >&2; exit 1; }
  grep -q "SeedModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: marlin g seed didn't import SeedModule in AppModule" >&2; exit 1; }
  python3 - "$seeder" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
s = s.replace('// db.update("insert into roles (name) values (?) on conflict do nothing", "admin");',
              'db.update("insert into orders (id, name) values (gen_random_uuid(), \'From the seeder\')");')
open(p, "w").write(s)
PY
  "$marlin" seed --profile prod >/dev/null 2>seed-prod.txt && { echo "error: marlin seed ran with the prod profile" >&2; exit 1; }
  grep -q "refuses the prod profile" seed-prod.txt || { cat seed-prod.txt; echo "error: marlin seed --profile prod didn't say why" >&2; exit 1; }
  db="marlin-db-sync-seed-$$"
  docker run -d --rm --name "$db" --label dev.blackmarlin.db-sync=true -e POSTGRES_PASSWORD=postgres \
    -e POSTGRES_DB=agentapi -p 127.0.0.1::5432 postgres:17-alpine >/dev/null
  trap 'docker rm -f "$db" >/dev/null 2>&1 || true' EXIT
  for _ in $(seq 1 60); do
    docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1 && break
    sleep 1
  done
  db_port="$(docker port "$db" 5432/tcp | head -1 | sed 's/.*://')"
  data_key="$(python3 -c 'import secrets, base64; print(base64.b64encode(secrets.token_bytes(32)).decode())')"
  jwt="$(python3 -c 'import secrets; print(secrets.token_hex(24))')"
  DB_URL="jdbc:postgresql://127.0.0.1:$db_port/agentapi" DB_USER=postgres DB_PASSWORD=postgres JWT_SECRET="$jwt" \
    "$marlin" seed --count 3 --seed 42 -- --marlin.encryption.keys.k1="$data_key" --marlin.network.tor.enabled=false \
    > seed.txt 2>&1 || { cat seed.txt; echo "error: marlin seed failed" >&2; exit 1; }
  cat seed.txt
  grep -q "^Ran AdminOrdersSeeder" seed.txt && grep -q "^Seed 42 (pass --seed 42" seed.txt \
    && grep -qE "^  orders +3 rows" seed.txt \
    || { echo "error: marlin seed didn't run the seeder and fill orders" >&2; exit 1; }
  orders="$(docker exec "$db" psql -U postgres -d agentapi -tAc "select count(*) from orders")"
  [ "$orders" = "4" ] || { echo "error: expected 4 orders (3 made up, 1 from the seeder), found $orders" >&2; exit 1; }
  accounts="$(docker exec "$db" psql -U postgres -d agentapi -tAc "select count(*) from marlin_accounts" 2>/dev/null || echo 0)"
  [ "$accounts" = "0" ] || { echo "error: marlin seed wrote rows into Marlin's own tables" >&2; exit 1; }
  docker rm -f "$db" >/dev/null
  trap - EXIT
)

step "marlin add scheduler: stacked schedules on one job, claimed once per run in Postgres"
(
  cd agent-api
  "$marlin" add scheduler
  ls src/main/resources/db/migration/*__marlin_scheduler.sql >/dev/null \
    || { echo "error: marlin add scheduler didn't write the migration" >&2; exit 1; }
  grep -q "new DatabaseJobLock(db)" src/main/java/com/example/agentapi/scheduler/SchedulerModule.java \
    || { echo "error: marlin add scheduler didn't provide a DatabaseJobLock on a Postgres app" >&2; exit 1; }
  grep -q "SchedulerModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: SchedulerModule isn't in AppModule's imports" >&2; exit 1; }
  mkdir -p src/main/java/com/example/agentapi/jobs src/test/java/com/example/agentapi/jobs
  cat > src/main/java/com/example/agentapi/jobs/Heartbeat.java <<'JAVA'
package com.example.agentapi.jobs;

import dev.blackmarlin.scheduler.Cron;
import dev.blackmarlin.scheduler.Every;
import dev.blackmarlin.scheduler.JobContext;
import java.util.concurrent.atomic.AtomicInteger;

public class Heartbeat {

    public final AtomicInteger beats = new AtomicInteger();

    @Every("200ms")
    @Cron("0 0 9 * * TUE")
    @Cron("0 0 23 L * *")
    @Every(value = "7d", at = "6:30pm", zone = "Africa/Lagos")
    public void beat(JobContext job) {
        beats.incrementAndGet();
    }
}
JAVA
  cat > src/test/java/com/example/agentapi/jobs/HeartbeatTest.java <<'JAVA'
package com.example.agentapi.jobs;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(value = AppModule.class, properties = "marlin.scheduler.enabled=true")
class HeartbeatTest {

    @Test
    void beatsAndClaimsEachRunInTheDatabase(Heartbeat heartbeat, Db db) throws Exception {
        long until = System.nanoTime() + 10_000_000_000L;
        while (heartbeat.beats.get() < 3 && System.nanoTime() < until) {
            Thread.sleep(50);
        }
        assertTrue(heartbeat.beats.get() >= 3, "beats: " + heartbeat.beats.get());
        long claimed = db.queryOne("select count(*) from marlin_job_runs where job = ?", rs -> rs.getLong(1), "Heartbeat.beat").orElseThrow();
        assertTrue(claimed >= 3, "claimed runs: " + claimed);
    }
}
JAVA
  sed -i.bak 's/@Module(imports = DatabaseModule.class)/@Module(imports = DatabaseModule.class, providers = com.example.agentapi.jobs.Heartbeat.class)/' \
    src/main/java/com/example/agentapi/scheduler/SchedulerModule.java && rm src/main/java/com/example/agentapi/scheduler/SchedulerModule.java.bak
  grep -q "providers = com.example.agentapi.jobs.Heartbeat.class" src/main/java/com/example/agentapi/scheduler/SchedulerModule.java \
    || { echo "error: couldn't list Heartbeat in SchedulerModule" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="beatsAndClaimsEachRunInTheDatabase' build/test-results/test/*HeartbeatTest*.xml \
    || { echo "error: HeartbeatTest didn't run" >&2; exit 1; }
  grep -rq '.every("7d", "6:30pm", "Africa/Lagos")' build/generated \
    || { echo "error: the stacked schedules aren't in the generated wiring" >&2; exit 1; }
)

step "marlin add queue: jobs in Postgres, added with the transaction and retried after a failure"
(
  cd agent-api
  "$marlin" add queue
  ls src/main/resources/db/migration/*__marlin_queue.sql >/dev/null \
    || { echo "error: marlin add queue didn't write the migration" >&2; exit 1; }
  grep -q "new DatabaseQueueStore(db)" src/main/java/com/example/agentapi/queue/QueueModule.java \
    || { echo "error: marlin add queue didn't keep jobs in Postgres on a Postgres app" >&2; exit 1; }
  grep -q "QueueModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: QueueModule isn't in AppModule's imports" >&2; exit 1; }
  mkdir -p src/main/java/com/example/agentapi/receipts src/test/java/com/example/agentapi/receipts
  cat > src/main/java/com/example/agentapi/receipts/Receipts.java <<'JAVA'
package com.example.agentapi.receipts;

import dev.blackmarlin.queue.Queue;
import dev.blackmarlin.queue.QueueJob;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.queue.Worker;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class Receipts {

    public record Receipt(String order, String email) {
    }

    public final List<String> sent = new CopyOnWriteArrayList<>();
    private final Queue<Receipt> receipts;

    public Receipts(Queues queues) {
        this.receipts = queues.of("receipts", Receipt.class);
    }

    public String send(String order, String email) {
        return receipts.job(new Receipt(order, email)).id("receipt:" + order).backoff("fixed 50ms").add();
    }

    @Worker(value = "receipts", concurrency = 2)
    public void deliver(Receipt receipt, QueueJob job) {
        if (receipt.email().startsWith("flaky") && job.attempt() == 1) {
            throw new IllegalStateException("The mail server timed out");
        }
        sent.add(receipt.order() + "#" + job.attempt());
    }
}
JAVA
  cat > src/test/java/com/example/agentapi/receipts/ReceiptsTest.java <<'JAVA'
package com.example.agentapi.receipts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.queue.Queues;
import dev.blackmarlin.testing.MarlinTest;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class ReceiptsTest {

    @Test
    void receiptsAreSentOnceTheOrderCommits(Receipts receipts, Queues queues, Db db) throws Exception {
        assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
            receipts.send("rolled-back", "ada@example.com");
            throw new IllegalStateException("payment declined");
        }));
        db.inTransaction(() -> receipts.send("A-1", "ada@example.com"));
        receipts.send("A-2", "flaky@example.com");
        receipts.send("A-2", "flaky@example.com");

        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (receipts.sent.size() < 2 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertTrue(queues.awaitIdle(Duration.ofSeconds(10)));
        assertEquals(List.of("A-1#1", "A-2#2"), receipts.sent.stream().sorted().toList());
        assertEquals(0L, (long) db.queryOne("select count(*) from marlin_queue_jobs where id = 'receipt:rolled-back'",
            r -> r.getLong(1)).orElseThrow());
    }
}
JAVA
  sed -i.bak 's/@Module(imports = DatabaseModule.class, exports = Queues.class)/@Module(imports = DatabaseModule.class, exports = Queues.class, providers = com.example.agentapi.receipts.Receipts.class)/' \
    src/main/java/com/example/agentapi/queue/QueueModule.java && rm src/main/java/com/example/agentapi/queue/QueueModule.java.bak
  grep -q "providers = com.example.agentapi.receipts.Receipts.class" src/main/java/com/example/agentapi/queue/QueueModule.java \
    || { echo "error: couldn't list Receipts in QueueModule" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="receiptsAreSentOnceTheOrderCommits' build/test-results/test/*ReceiptsTest*.xml \
    || { echo "error: ReceiptsTest didn't run" >&2; exit 1; }
  grep -rq 'Workers.of(c).worker("receipts", com.example.agentapi.receipts.Receipts.Receipt.class' build/generated \
    || { echo "error: the worker isn't in the generated wiring" >&2; exit 1; }
)

step "marlin add events (ADR 0089): a listener in another module runs now, and a mail listener only after the commit"
(
  cd agent-api
  "$marlin" add events >/dev/null
  grep -q 'implementation("dev.blackmarlin:marlin-events") // marlin:events' build.gradle.kts \
    || { echo "error: marlin add events didn't add marlin-events" >&2; exit 1; }
  "$marlin" g module shipping --force >/dev/null
  module=$(find src/main/java -name ShippingModule.java)
  [ -n "$module" ] || { echo "error: marlin g module shipping wrote no ShippingModule" >&2; exit 1; }
  dir=$(dirname "$module")
  package=$(echo "${dir#src/main/java/}" | tr / .)
  test_dir="src/test/java/${dir#src/main/java/}"
  mkdir -p "$test_dir"
  cat > "$module" <<JAVA
package $package;

import dev.blackmarlin.annotations.Module;

@Module(providers = {Shipments.class, Notices.class})
public final class ShippingModule {
}
JAVA
  cat > "$dir/Shipped.java" <<JAVA
package $package;

public record Shipped(String order) {
}
JAVA
  cat > "$dir/Shipments.java" <<JAVA
package $package;

import dev.blackmarlin.events.AppEvents;

public class Shipments {

    private final AppEvents appEvents;

    public Shipments(AppEvents appEvents) {
        this.appEvents = appEvents;
    }

    public void ship(String order) {
        appEvents.emit(new Shipped(order));
    }
}
JAVA
  cat > "$dir/Notices.java" <<JAVA
package $package;

import dev.blackmarlin.events.OnEvent;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class Notices {

    public final List<String> seen = new CopyOnWriteArrayList<>();

    @OnEvent
    public void count(Shipped event) {
        seen.add("counted " + event.order());
    }

    @OnEvent(when = OnEvent.When.AFTER_COMMIT)
    public void mail(Shipped event) {
        seen.add("mailed " + event.order());
    }
}
JAVA
  cat > "$test_dir/ShipmentsTest.java" <<JAVA
package $package;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.agentapi.AppModule;
import dev.blackmarlin.data.Db;
import dev.blackmarlin.events.AppEvents;
import dev.blackmarlin.testing.MarlinTest;
import java.util.List;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class ShipmentsTest {

    @Test
    void theMailWaitsForTheCommit(Shipments shipments, Notices notices, AppEvents appEvents, Db db) {
        try (AppEvents.Recording recorded = appEvents.record()) {
            assertThrows(IllegalStateException.class, () -> db.inTransaction(() -> {
                shipments.ship("rolled-back");
                throw new IllegalStateException("the carrier refused it");
            }));
            db.inTransaction(() -> {
                shipments.ship("A-1");
                return null;
            });
            assertEquals(List.of("counted rolled-back", "counted A-1", "mailed A-1"), notices.seen);
            assertEquals(2, recorded.of(Shipped.class).size());
        }
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="theMailWaitsForTheCommit' build/test-results/test/*ShipmentsTest*.xml \
    || { echo "error: ShipmentsTest didn't run" >&2; exit 1; }
  grep -rq "AppEvents.of(c).on(${package}.Shipped.class" build/generated \
    || { echo "error: the @OnEvent listeners aren't in the generated wiring" >&2; exit 1; }
)

step "marlin add webhooks: endpoints with encrypted secrets on Postgres, and a @VerifyWebhook route that refuses a bad signature"
(
  cd agent-api
  "$marlin" add webhooks
  ls src/main/resources/db/migration/*__marlin_webhooks.sql >/dev/null \
    || { echo "error: marlin add webhooks didn't write the migration" >&2; exit 1; }
  grep -q "WebhooksModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: WebhooksModule isn't in AppModule's imports" >&2; exit 1; }
  grep -q "@Module(imports = {DatabaseModule.class, QueueModule.class}" src/main/java/com/example/agentapi/webhooks/WebhooksModule.java \
    || { echo "error: WebhooksModule doesn't import the database and queue modules" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/webhooks/controller/WebhookEndpointsController.java ] \
    && [ -f src/test/java/com/example/agentapi/webhooks/controller/WebhookEndpointsControllerTest.java ] \
    || { echo "error: marlin add webhooks didn't follow the layer layout (webhooks/controller/)" >&2; exit 1; }
  python3 - <<'PY'
import re
p = "src/main/resources/application.yml"
s = open(p).read()
s = s.replace("  webhooks:\n", "  webhooks:\n    incoming:\n      github:\n        secret: ${GITHUB_WEBHOOK_SECRET:e2e-only-secret}\n", 1)
open(p, "w").write(s)
PY
  grep -q "GITHUB_WEBHOOK_SECRET" src/main/resources/application.yml \
    || { echo "error: couldn't add the incoming webhook's secret to application.yml" >&2; exit 1; }
  mkdir -p src/main/java/com/example/agentapi/hooks src/test/java/com/example/agentapi/hooks
  cat > src/main/java/com/example/agentapi/hooks/GitHubHooks.java <<'JAVA'
package com.example.agentapi.hooks;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.webhooks.VerifyWebhook;

@Public
@Controller("/hooks")
public class GitHubHooks {

    public record Push(String ref) {
    }

    public record Received(String ref) {
    }

    @Post("/github")
    @VerifyWebhook("github")
    public Received github(@Body Push push) {
        return new Received(push.ref());
    }
}
JAVA
  cat > src/test/java/com/example/agentapi/hooks/GitHubHooksTest.java <<'JAVA'
package com.example.agentapi.hooks;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.agentapi.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class GitHubHooksTest {

    static String sign(String secret, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void aSignedPushIsHandledAndAForgedOneIsRefused(TestClient client) throws Exception {
        String body = "{\"ref\":\"refs/heads/main\"}";
        var signed = client.withHeader("X-Hub-Signature-256", sign("e2e-only-secret", body)).withHeader("X-GitHub-Delivery", "d-1")
            .post("/hooks/github", body);
        assertEquals(200, signed.status(), signed.body());
        assertEquals("refs/heads/main", signed.json(GitHubHooks.Received.class).ref());
        assertEquals(401, client.withHeader("X-Hub-Signature-256", sign("guessed", body)).post("/hooks/github", body).status());
    }
}
JAVA
  sed -i.bak 's/@Module(imports = {DatabaseModule.class, QueueModule.class}, controllers = WebhookEndpointsController.class,/@Module(imports = {DatabaseModule.class, QueueModule.class}, controllers = {WebhookEndpointsController.class, com.example.agentapi.hooks.GitHubHooks.class},/' \
    src/main/java/com/example/agentapi/webhooks/WebhooksModule.java && rm src/main/java/com/example/agentapi/webhooks/WebhooksModule.java.bak
  grep -q "com.example.agentapi.hooks.GitHubHooks.class" src/main/java/com/example/agentapi/webhooks/WebhooksModule.java \
    || { echo "error: couldn't list GitHubHooks in WebhooksModule" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="anAdminAddsAnEndpointAndSeesItsSecretOnce' build/test-results/test/*WebhookEndpointsControllerTest*.xml \
    || { echo "error: the generated WebhookEndpointsControllerTest didn't run" >&2; exit 1; }
  grep -q 'testcase name="aSignedPushIsHandledAndAForgedOneIsRefused' build/test-results/test/*GitHubHooksTest*.xml \
    || { echo "error: GitHubHooksTest didn't run" >&2; exit 1; }
  grep -rq 'new dev.blackmarlin.webhooks.VerifyWebhookInterceptor(app, "github")' build/generated \
    || { echo "error: the @VerifyWebhook interceptor isn't in the generated wiring" >&2; exit 1; }
  "$marlin" routes | has "/webhooks/endpoints/{id}/rotate-secret" \
    || { echo "error: marlin routes doesn't list the webhooks routes" >&2; exit 1; }
)

step "marlin add flags: a flag in application.yml turns a @Flag route on for one role; an admin adds a flag at runtime"
(
  cd agent-api
  "$marlin" add flags
  ls src/main/resources/db/migration/*__marlin_flags.sql >/dev/null \
    || { echo "error: marlin add flags didn't write the migration" >&2; exit 1; }
  grep -q "FlagsModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: FlagsModule isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/flags/controller/FlagsController.java ] \
    && [ -f src/test/java/com/example/agentapi/flags/controller/FlagsControllerTest.java ] \
    || { echo "error: marlin add flags didn't follow the layer layout (flags/controller/)" >&2; exit 1; }
  python3 - <<'PY'
p = "src/main/resources/application.yml"
s = open(p).read()
s = s.replace("  flags:\n", "  flags:\n    beta-search:\n      roles: [beta]\n", 1)
open(p, "w").write(s)
PY
  grep -q "beta-search:" src/main/resources/application.yml \
    || { echo "error: couldn't add a flag to application.yml" >&2; exit 1; }
  mkdir -p src/main/java/com/example/agentapi/search src/test/java/com/example/agentapi/search
  cat > src/main/java/com/example/agentapi/search/SearchController.java <<'JAVA'
package com.example.agentapi.search;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.flags.Flag;

@Public
@Controller("/search")
public class SearchController {

    public record Results(String engine) {
    }

    @Get("/v2")
    @Flag("beta-search")
    public Results v2() {
        return new Results("v2");
    }
}
JAVA
  cat > src/test/java/com/example/agentapi/search/SearchControllerTest.java <<'JAVA'
package com.example.agentapi.search;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.agentapi.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class SearchControllerTest {

    @Test
    void theFlaggedRouteIsThereOnlyForTheBetaRole(TestClient client) {
        assertEquals(404, client.get("/search/v2").status());
        var beta = client.as(TestUser.of("ada").roles("beta"));
        assertEquals("v2", beta.get("/search/v2").json(SearchController.Results.class).engine());
        assertEquals(true, beta.get("/flags").json(Map.class).get("beta-search"));
        assertEquals(false, client.get("/flags").json(Map.class).get("beta-search"));
    }
}
JAVA
  sed -i.bak 's/@Module(imports = DatabaseModule.class, controllers = FlagsController.class,/@Module(imports = DatabaseModule.class, controllers = {FlagsController.class, com.example.agentapi.search.SearchController.class},/' \
    src/main/java/com/example/agentapi/flags/FlagsModule.java && rm src/main/java/com/example/agentapi/flags/FlagsModule.java.bak
  grep -q "com.example.agentapi.search.SearchController.class" src/main/java/com/example/agentapi/flags/FlagsModule.java \
    || { echo "error: couldn't list SearchController in FlagsModule" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="anAdminTurnsAFlagOnAndClientsSeeIt' build/test-results/test/*FlagsControllerTest*.xml \
    || { echo "error: the generated FlagsControllerTest didn't run" >&2; exit 1; }
  grep -q 'testcase name="theFlaggedRouteIsThereOnlyForTheBetaRole' build/test-results/test/*SearchControllerTest*.xml \
    || { echo "error: SearchControllerTest didn't run" >&2; exit 1; }
  grep -rq 'new dev.blackmarlin.flags.FlagInterceptor(app, "beta-search")' build/generated \
    || { echo "error: the @Flag interceptor isn't in the generated wiring" >&2; exit 1; }
  "$marlin" routes | has "/flags/rules" \
    || { echo "error: marlin routes doesn't list the flags routes" >&2; exit 1; }
)

step "marlin add locks: once-only work, fencing tokens and a @Leader in Postgres"
(
  cd agent-api
  "$marlin" add locks
  ls src/main/resources/db/migration/*__marlin_locks.sql >/dev/null \
    || { echo "error: marlin add locks didn't write the migration" >&2; exit 1; }
  grep -q "new DatabaseLocks(db)" src/main/java/com/example/agentapi/locks/LocksModule.java \
    || { echo "error: marlin add locks didn't keep locks in Postgres on a Postgres app" >&2; exit 1; }
  grep -q "LocksModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: LocksModule isn't in AppModule's imports" >&2; exit 1; }
  mkdir -p src/test/java/com/example/agentapi/locks
  cat > src/test/java/com/example/agentapi/locks/LocksAppTest.java <<'JAVA'
package com.example.agentapi.locks;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.locks.Lock;
import dev.blackmarlin.locks.LockUnavailable;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.testing.MarlinTest;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class LocksAppTest {

    @Test
    void oneHolderAtATimeWithGrowingTokens(Locks locks) {
        long first;
        try (Lock lock = locks.acquire("rebuild-index", Duration.ofSeconds(5), Duration.ofSeconds(1))) {
            first = lock.token();
            AtomicBoolean ran = new AtomicBoolean();
            assertFalse(locks.tryRun("rebuild-index", Duration.ofSeconds(5), () -> ran.set(true)));
            assertFalse(ran.get());
            assertThrows(LockUnavailable.class, () -> locks.acquire("rebuild-index", Duration.ofSeconds(5), Duration.ofMillis(100)));
        }
        try (Lock lock = locks.acquire("rebuild-index", Duration.ofSeconds(5), Duration.ofSeconds(1))) {
            assertTrue(lock.token() > first, "the token grows with each holder");
        }
    }
}
JAVA
  cat > src/main/java/com/example/agentapi/locks/SupplierFeed.java <<'JAVA'
package com.example.agentapi.locks;

import dev.blackmarlin.locks.Leader;
import java.util.concurrent.atomic.AtomicInteger;

public class SupplierFeed {

    public final AtomicInteger reads = new AtomicInteger();

    @Leader(value = "inventory:supplier-feed", lease = "2s")
    public void read() throws InterruptedException {
        while (!Thread.currentThread().isInterrupted()) {
            reads.incrementAndGet();
            Thread.sleep(20);
        }
    }
}
JAVA
  cat > src/test/java/com/example/agentapi/locks/SupplierFeedTest.java <<'JAVA'
package com.example.agentapi.locks;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.locks.Locks;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(value = AppModule.class, properties = "marlin.leaders.enabled=true")
class SupplierFeedTest {

    @Test
    void theLeaderRunsHoldingItsLockInPostgres(SupplierFeed feed, Locks locks) throws Exception {
        long until = System.nanoTime() + 10_000_000_000L;
        while (feed.reads.get() < 3 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertTrue(feed.reads.get() >= 3, "the leader ran");
        assertTrue(locks.holder("inventory:supplier-feed").orElseThrow().instance().equals(locks.instance()));
    }
}
JAVA
  sed -i.bak 's/@Module(imports = DatabaseModule.class, exports = Locks.class)/@Module(imports = DatabaseModule.class, exports = Locks.class, providers = SupplierFeed.class)/' \
    src/main/java/com/example/agentapi/locks/LocksModule.java && rm src/main/java/com/example/agentapi/locks/LocksModule.java.bak
  grep -q "providers = SupplierFeed.class" src/main/java/com/example/agentapi/locks/LocksModule.java \
    || { echo "error: couldn't list SupplierFeed in LocksModule" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="oneHolderAtATimeWithGrowingTokens' build/test-results/test/*LocksAppTest*.xml \
    || { echo "error: LocksAppTest didn't run" >&2; exit 1; }
  grep -q 'testcase name="theLeaderRunsHoldingItsLockInPostgres' build/test-results/test/*SupplierFeedTest*.xml \
    || { echo "error: SupplierFeedTest didn't run" >&2; exit 1; }
  grep -rq 'dev.blackmarlin.locks.Leaders.of(c).leader("inventory:supplier-feed"' build/generated \
    || { echo "error: the leader isn't in the generated wiring" >&2; exit 1; }
)

step "marlin add storage: an @Form upload stored, served back and shared with a signed link"
(
  cd agent-api
  "$marlin" add storage
  grep -q "StorageModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: StorageModule isn't in AppModule's imports" >&2; exit 1; }
  grep -qx "/storage/" .gitignore || { echo "error: marlin add storage didn't ignore the local storage folder" >&2; exit 1; }
  grep -q "type: memory" src/main/resources/application-test.yml \
    || { echo "error: marlin add storage didn't keep test files in memory" >&2; exit 1; }
  "$marlin" g module avatars --force >/dev/null
  module=$(find src/main/java -name AvatarsModule.java)
  [ -n "$module" ] || { echo "error: marlin g module avatars wrote no AvatarsModule" >&2; exit 1; }
  dir=$(dirname "$module")
  package=$(echo "${dir#src/main/java/}" | tr / .)
  test_dir="src/test/java/${dir#src/main/java/}"
  mkdir -p "$test_dir"
  cat > "$module" <<JAVA
package $package;

import com.example.agentapi.storage.StorageModule;
import dev.blackmarlin.annotations.Module;

@Module(imports = StorageModule.class, controllers = AvatarsController.class)
public final class AvatarsModule {
}
JAVA
  cat > "$dir/AvatarsController.java" <<JAVA
package $package;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Form;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Param;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.core.http.Download;
import dev.blackmarlin.core.http.Upload;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.validation.ContentType;
import dev.blackmarlin.validation.MaxSize;
import java.time.Duration;
import java.util.UUID;

@Public
@Controller("/avatars")
public class AvatarsController {

    public record AvatarForm(String caption, @MaxSize("1MB") @ContentType("image/*") Upload image) {
    }

    public record Stored(String id, String link) {
    }

    private final Storage storage;

    public AvatarsController(Storage storage) {
        this.storage = storage;
    }

    @Post
    public Stored upload(@Form AvatarForm form) {
        String id = UUID.randomUUID() + "." + form.image().extension();
        storage.put("avatars/" + id, form.image());
        return new Stored(id, storage.url("avatars/" + id, Duration.ofMinutes(5)).toString());
    }

    @Get("/{id}")
    public Download avatar(@Param("id") String id) {
        return storage.download("avatars/" + id);
    }
}
JAVA
  cat > "$test_dir/AvatarsControllerTest.java" <<JAVA
package $package;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.storage.Storage;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class AvatarsControllerTest {

    static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 13, 'I', 'H', 'D', 'R'};

    @Test
    void storesAnUploadAndServesItBack(TestClient client, Storage storage) {
        TestResponse created = client.postForm("/avatars",
            Map.of("caption", "Me", "image", TestClient.file("me.png", "image/png", PNG)));
        assertEquals(200, created.status(), created.body());
        Map<?, ?> stored = (Map<?, ?>) created.json();
        String id = (String) stored.get("id");

        assertTrue(id.endsWith(".png"), id);
        assertEquals("image/png", storage.stat("avatars/" + id).orElseThrow().contentType());
        TestResponse served = client.get("/avatars/" + id);
        assertEquals(200, served.status());
        assertEquals("image/png", served.header("Content-Type").orElseThrow());
        assertEquals("16", served.header("Content-Length").orElseThrow());
        assertEquals(200, client.get((String) stored.get("link")).status(), "the signed link works");
        assertEquals(404, client.get("/avatars/missing.png").status());
    }

    @Test
    void refusesFilesThatArentImages(TestClient client) {
        TestResponse refused = client.postForm("/avatars",
            Map.of("caption", "Me", "image", TestClient.file("me.png", "image/png", "<html>".getBytes())));
        assertEquals(400, refused.status(), refused.body());
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="storesAnUploadAndServesItBack' build/test-results/test/*AvatarsControllerTest*.xml \
    || { echo "error: AvatarsControllerTest didn't run" >&2; exit 1; }
)

step "marlin add chat: a direct conversation, a message over the socket once, and the history (needs storage)"
(
  cd agent-api
  "$marlin" add websockets >/dev/null
  "$marlin" add chat | has "api.sockets.chat" \
    || { echo "error: marlin add chat didn't say how clients reach it" >&2; exit 1; }
  ls src/main/resources/db/migration/*__marlin_chat.sql >/dev/null \
    || { echo "error: marlin add chat didn't write the migration" >&2; exit 1; }
  grep -q "ChatModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: ChatModule isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/chat/controller/ChatSocket.java ] \
    && [ -f src/main/java/com/example/agentapi/chat/controller/ChatController.java ] \
    && [ -f src/test/java/com/example/agentapi/chat/controller/ChatControllerTest.java ] \
    || { echo "error: marlin add chat didn't follow the layer layout (chat/controller/)" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="aMessageReachesTheOtherMemberOnceAndIsInTheHistory' build/test-results/test/*ChatControllerTest*.xml \
    || { echo "error: the generated ChatControllerTest didn't run" >&2; exit 1; }
  "$marlin" routes | has "/chat/sync" \
    || { echo "error: marlin routes doesn't list the chat routes" >&2; exit 1; }
  "$marlin" routes | has "message.delivered" \
    || { echo "error: marlin routes doesn't list what the chat socket sends" >&2; exit 1; }
  "$marlin" routes | has "/chat/conversations/{id}/attachments" \
    || { echo "error: marlin routes doesn't list the chat file routes" >&2; exit 1; }
  grep -q "StorageModule.class" src/main/java/com/example/agentapi/chat/ChatModule.java \
    || { echo "error: ChatModule doesn't import StorageModule for files" >&2; exit 1; }
)

step "marlin add firebase: a Firebase ID token signs in beside the app's own tokens, App Check guards a route, push tokens register"
(
  cd agent-api
  "$marlin" add firebase | has "FakeFirebase" \
    || { echo "error: marlin add firebase didn't say how tests sign in" >&2; exit 1; }
  grep -q "FirebaseModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: FirebaseModule isn't in AppModule's imports" >&2; exit 1; }
  grep -q "^FIREBASE_PROJECT_ID=$" .env.example \
    || { echo "error: marlin add firebase didn't name FIREBASE_PROJECT_ID in .env.example" >&2; exit 1; }
  dir=src/main/java/com/example/agentapi/firebase
  sed -i.bak 's/^@Module(exports = /@Module(controllers = WhoController.class, exports = /' "$dir/FirebaseModule.java" \
    && rm -f "$dir/FirebaseModule.java.bak"
  cat > "$dir/WhoController.java" <<'JAVA'
package com.example.agentapi.firebase;

import dev.blackmarlin.annotations.Authenticated;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.UseGuards;
import dev.blackmarlin.core.access.CurrentUser;
import dev.blackmarlin.core.access.Principal;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.firebase.AppCheck;
import dev.blackmarlin.firebase.FirebaseUser;

@Controller("/who")
public class WhoController {

    @Authenticated
    @Get
    public String who(@CurrentUser Principal caller) {
        return FirebaseUser.of(caller).map(FirebaseUser::uid).orElse("not firebase");
    }

    @Public
    @UseGuards(AppCheck.class)
    @Post("/app")
    public String app(Context ctx) {
        return AppCheck.app(ctx).orElseThrow();
    }
}
JAVA
  mkdir -p src/test/java/com/example/agentapi/firebase
  cat > src/test/java/com/example/agentapi/firebase/WhoControllerTest.java <<'JAVA'
package com.example.agentapi.firebase;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.agentapi.AppModule;
import dev.blackmarlin.firebase.AppCheck;
import dev.blackmarlin.firebase.FakeFirebase;
import dev.blackmarlin.firebase.FirebaseAuthenticator;
import dev.blackmarlin.testing.TestApp;
import dev.blackmarlin.testing.TestResponse;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WhoControllerTest {

    private static final FakeFirebase FIREBASE = FakeFirebase.project("demo-test", "1");

    @Test
    void aFirebaseIdTokenSignsInAndAppCheckGuardsTheRoute() {
        try (TestApp app = TestApp.builder(AppModule.class)
            .override(FirebaseAuthenticator.class, FIREBASE.authenticator().build())
            .override(AppCheck.class, FIREBASE.appCheck()).start()) {
            TestResponse who = app.client().withHeader("Authorization", "Bearer " + FIREBASE.idToken("uid-ada")).get("/who");
            assertEquals(200, who.status(), who.body());
            assertEquals("\"uid-ada\"", who.body());
            assertEquals(401, app.client().post("/who/app", Map.of()).status());
            TestResponse genuine = app.client().withHeader(AppCheck.HEADER, FIREBASE.appCheckToken("1:1:android:abc"))
                .post("/who/app", Map.of());
            assertEquals(200, genuine.status(), genuine.body());
        }
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="aFirebaseIdTokenSignsInAndAppCheckGuardsTheRoute' build/test-results/test/*WhoControllerTest*.xml \
    || { echo "error: WhoControllerTest didn't run" >&2; exit 1; }
  # With a database, push tokens too: the generated PushTokensControllerTest registers one.
  grep -q 'testcase name="theCallerRegistersAndRemovesTheirDevicesToken' build/test-results/test/*PushTokensControllerTest*.xml \
    || { echo "error: the generated PushTokensControllerTest didn't run" >&2; exit 1; }
  # Back as marlin add firebase wrote it, so marlin remove firebase takes all of it out.
  rm -f "$dir/WhoController.java" src/test/java/com/example/agentapi/firebase/WhoControllerTest.java
  sed -i.bak 's/^@Module(controllers = WhoController.class, exports = /@Module(exports = /' "$dir/FirebaseModule.java" \
    && rm -f "$dir/FirebaseModule.java.bak"
  "$marlin" remove firebase >/dev/null
  ! grep -q "FirebaseModule" src/main/java/com/example/agentapi/AppModule.java && [ ! -e "$dir" ] \
    || { echo "error: marlin remove firebase left FirebaseModule behind" >&2; exit 1; }
  ! grep -q "FIREBASE" .env.example || { echo "error: marlin remove firebase left .env.example's FIREBASE_ keys" >&2; exit 1; }
)

step "marlin add template: a jte page rendered from compiled templates, and a broken template failing the build"
(
  cd agent-api
  "$marlin" add template
  grep -q "TemplateModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: TemplateModule isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/jte/layout.jte ] && [ -f src/main/jte/welcome.jte ] \
    || { echo "error: marlin add template didn't write the sample templates" >&2; exit 1; }
  second=$("$marlin" add handlebars 2>&1 || true)
  echo "$second" | has "already renders templates with jte" \
    || { echo "error: marlin add handlebars didn't refuse a second engine: $second" >&2; exit 1; }
  "$marlin" g module pages --force >/dev/null
  module=$(find src/main/java -name PagesModule.java)
  dir=$(dirname "$module")
  package=$(echo "${dir#src/main/java/}" | tr / .)
  test_dir="src/test/java/${dir#src/main/java/}"
  mkdir -p "$test_dir"
  cat > "$module" <<JAVA
package $package;

import dev.blackmarlin.annotations.Module;

@Module(controllers = PagesController.class)
public final class PagesModule {
}
JAVA
  cat > "$dir/PagesController.java" <<JAVA
package $package;

import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Get;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.annotations.Query;
import dev.blackmarlin.core.http.View;

@Public
@Controller("/pages")
public class PagesController {

    @Get("/welcome")
    public View welcome(@Query("name") String name) {
        return View.of("welcome").with("name", name == null ? "world" : name);
    }
}
JAVA
  cat > "$test_dir/PagesControllerTest.java" <<JAVA
package $package;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class PagesControllerTest {

    @Test
    void rendersTheWelcomePageEscaped(TestClient client) {
        TestResponse page = client.get("/pages/welcome?name=%3Cb%3EAda%3C/b%3E");
        assertEquals(200, page.status(), page.body());
        assertEquals("text/html; charset=utf-8", page.header("Content-Type").orElseThrow());
        assertTrue(page.body().contains("<title>Welcome</title>"), page.body());
        assertTrue(page.body().contains("<h1>Hello, &lt;b&gt;Ada&lt;/b&gt;!</h1>"), page.body());
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="rendersTheWelcomePageEscaped' build/test-results/test/*PagesControllerTest*.xml \
    || { echo "error: PagesControllerTest didn't run" >&2; exit 1; }
  cp src/main/jte/welcome.jte welcome.jte.orig
  sed -i.bak 's/\${name}!/${name.noSuchMethod()}!/' src/main/jte/welcome.jte && rm src/main/jte/welcome.jte.bak
  if ./gradlew --quiet compileJava > broken.log 2>&1; then
    echo "error: a template calling a missing method compiled" >&2; exit 1
  fi
  grep -q "noSuchMethod" broken.log || { echo "error: the build error doesn't point at the template:" >&2; cat broken.log >&2; exit 1; }
  mv welcome.jte.orig src/main/jte/welcome.jte
  rm broken.log
  ./gradlew --quiet compileJava
)

step "marlin add mail: a templated welcome email queued, rendered and read back in a test"
(
  cd agent-api
  "$marlin" add mail
  mail_module=src/main/java/com/example/agentapi/mail/MailModule.java
  grep -q "imports = {TemplateModule.class, QueueModule.class}" "$mail_module" \
    || { echo "error: MailModule doesn't use the app's templates and queue:" >&2; cat "$mail_module" >&2; exit 1; }
  grep -q "MailModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: MailModule isn't in AppModule's imports" >&2; exit 1; }
  [ -f src/main/jte/emails/welcome.jte ] || { echo "error: marlin add mail didn't write the welcome email" >&2; exit 1; }
  grep -q "transport: memory" src/main/resources/application-test.yml \
    || { echo "error: marlin add mail didn't keep test emails in memory" >&2; exit 1; }
  again=$("$marlin" add mail)
  echo "$again" | has "already added" || { echo "error: a second marlin add mail changed files: $again" >&2; exit 1; }
  "$marlin" g module signups --force >/dev/null
  module=$(find src/main/java -name SignupsModule.java)
  dir=$(dirname "$module")
  package=$(echo "${dir#src/main/java/}" | tr / .)
  test_dir="src/test/java/${dir#src/main/java/}"
  mkdir -p "$test_dir"
  cat > "$module" <<JAVA
package $package;

import com.example.agentapi.mail.MailModule;
import dev.blackmarlin.annotations.Module;

@Module(imports = MailModule.class, controllers = SignupsController.class)
public final class SignupsModule {
}
JAVA
  cat > "$dir/Signup.java" <<JAVA
package $package;

public record Signup(String name, String email) {
}
JAVA
  cat > "$dir/SignupsController.java" <<JAVA
package $package;

import dev.blackmarlin.annotations.Body;
import dev.blackmarlin.annotations.Controller;
import dev.blackmarlin.annotations.Post;
import dev.blackmarlin.annotations.Public;
import dev.blackmarlin.mail.Email;
import dev.blackmarlin.mail.Mailer;
import java.util.Map;

@Public
@Controller("/signups")
public class SignupsController {

    private final Mailer mailer;

    public SignupsController(Mailer mailer) {
        this.mailer = mailer;
    }

    @Post
    public Map<String, String> signUp(@Body Signup signup) {
        String job = mailer.queue(Email.to(signup.email()).subject("Welcome to Agent API")
            .template("emails/welcome", Map.of("name", signup.name(), "verifyUrl", "https://agent.example/verify?u=1")));
        return Map.of("job", job);
    }
}
JAVA
  cat > "$test_dir/SignupsControllerTest.java" <<JAVA
package $package;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.agentapi.AppModule;
import dev.blackmarlin.mail.MailMessage;
import dev.blackmarlin.mail.Mailer;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import java.time.Duration;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class SignupsControllerTest {

    @Test
    void aSignupQueuesAWelcomeEmail(TestClient client, Mailer mailer) {
        TestResponse response = client.post("/signups", new Signup("Ada <b>", "ada@example.com"));
        assertEquals(200, response.status(), response.body());

        MailMessage mail = mailer.memory().await("ada@example.com", Duration.ofSeconds(15));
        assertEquals("Welcome to Agent API", mail.subject());
        assertEquals("test@example.com", mail.from().email());
        assertTrue(mail.html().contains("Welcome, Ada &lt;b&gt;"), mail.html());
        assertTrue(mail.text().contains("Verify your email (https://agent.example/verify?u=1)"), mail.text());
        assertEquals("https://agent.example/verify?u=1", mail.links().getFirst());
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="aSignupQueuesAWelcomeEmail' build/test-results/test/*SignupsControllerTest*.xml \
    || { echo "error: SignupsControllerTest didn't run" >&2; exit 1; }
)

step "marlin add notifications: an announcement in the inbox and read, sent by email on the queue"
(
  cd agent-api
  "$marlin" add notifications | has "notifications.recorded().sent(Announcement.class)" \
    || { echo "error: marlin add notifications didn't say how tests see what was sent" >&2; exit 1; }
  ls src/main/resources/db/migration/*__marlin_notifications.sql >/dev/null \
    || { echo "error: marlin add notifications didn't write the migration" >&2; exit 1; }
  grep -q "NotificationsModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: NotificationsModule isn't in AppModule's imports" >&2; exit 1; }
  module=src/main/java/com/example/agentapi/notifications/NotificationsModule.java
  grep -q ".mailer(mailer)" "$module" && grep -q ".queues(queues)" "$module" \
    || { echo "error: NotificationsModule doesn't send email on the queue:" >&2; cat "$module" >&2; exit 1; }
  grep -q "channels = Channel.EMAIL" src/main/java/com/example/agentapi/notifications/Announcement.java \
    || { echo "error: Announcement doesn't go by email, the channel this app has" >&2; exit 1; }
  [ -f src/main/java/com/example/agentapi/notifications/controller/NotificationsController.java ] \
    && [ -f src/test/java/com/example/agentapi/notifications/controller/NotificationsControllerTest.java ] \
    || { echo "error: marlin add notifications didn't follow the layer layout (notifications/controller/)" >&2; exit 1; }
  grep -q "record-only: true" src/main/resources/application-test.yml \
    || { echo "error: marlin add notifications didn't record notifications in tests" >&2; exit 1; }
  # The app has chat, so members who aren't connected hear about new messages.
  grep -q ".push(new ChatNotices(notifications))" src/main/java/com/example/agentapi/chat/ChatModule.java \
    && [ -f src/main/java/com/example/agentapi/chat/ChatMessageNotice.java ] \
    && [ -f src/main/java/com/example/agentapi/chat/ChatMention.java ] \
    || { echo "error: marlin add notifications didn't pass ChatNotices to chat:" >&2; \
         cat src/main/java/com/example/agentapi/chat/ChatModule.java >&2; exit 1; }
  mkdir -p src/test/java/com/example/agentapi/chat
  cat > src/test/java/com/example/agentapi/chat/ChatNoticesTest.java <<'JAVA'
package com.example.agentapi.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.agentapi.AppModule;
import dev.blackmarlin.chat.Conversation;
import dev.blackmarlin.notifications.Inbox;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class ChatNoticesTest {

    @Test
    void aMemberWhoIsntConnectedFindsTheMessagesInOneNotification(TestClient client) {
        var ada = TestUser.of("ada-" + UUID.randomUUID());
        var bob = TestUser.of("bob-" + UUID.randomUUID());
        var id = client.as(ada).post("/chat/conversations/direct", Map.of("with", bob.subject()))
            .json(Conversation.class).id();
        for (var text : List.of("Lunch?", "At 1?")) {
            var sent = client.as(ada).post("/chat/conversations/" + id + "/messages", Map.of("clientId", text, "text", text));
            assertEquals(201, sent.status(), sent.body());
        }
        var inbox = client.as(bob).get("/notifications").json(Inbox.class);
        assertEquals(1, inbox.unread(), inbox.toString());
        var item = inbox.items().getFirst();
        assertEquals("chat.message", item.type());
        assertEquals("chat:" + id, item.key());
        assertEquals(2, item.count());
        assertEquals("2 new messages", item.body());
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="aNotificationIsInTheInboxUntilRead' build/test-results/test/*NotificationsControllerTest*.xml \
    || { echo "error: the generated NotificationsControllerTest didn't run" >&2; exit 1; }
  grep -q 'testcase name="aMemberWhoIsntConnectedFindsTheMessagesInOneNotification' build/test-results/test/*ChatNoticesTest*.xml \
    || { echo "error: ChatNoticesTest didn't run" >&2; exit 1; }
  "$marlin" routes | has "/notifications/preferences" \
    || { echo "error: marlin routes doesn't list the notifications routes" >&2; exit 1; }
  grep -q '{"type":"announcement"' build/classes/java/main/META-INF/marlin/marlin-metadata.json \
    && grep -q '{"type":"chat.message"' build/classes/java/main/META-INF/marlin/marlin-metadata.json \
    || { echo "error: the metadata doesn't list the announcement and chat.message types" >&2; exit 1; }
)

step "marlin g admin (ADR 0098): an admin screen of orders behind its role, adding marlin-admin"
(
  cd agent-api
  "$marlin" g admin order --force | has "Registered OrderAdmin" \
    || { echo "error: marlin g admin didn't register OrderAdmin" >&2; exit 1; }
  grep -q 'implementation("dev.blackmarlin:marlin-admin") // marlin:admin' build.gradle.kts \
    && grep -q 'enabled: ${ADMIN_ENABLED:false}' src/main/resources/application.yml \
    || { echo "error: marlin g admin didn't add marlin-admin, off by default" >&2; exit 1; }
  admin_class="$(find src/main/java -name OrderAdmin.java)"
  grep -q '@Admin(entity = Order.class' "$admin_class" && grep -q '@Roles("admin")' "$admin_class" \
    || { echo "error: OrderAdmin isn't an @Admin class under @Roles(\"admin\")" >&2; exit 1; }
  grep -rq "OrderAdmin.class" "$(dirname "$admin_class")" \
    || { echo "error: OrderAdmin isn't in its module's controllers" >&2; exit 1; }
  # The app has chat, so adding admin puts chat's reports in it.
  grep -q 'implements AdminSection' src/main/java/com/example/agentapi/chat/ChatReportsAdmin.java \
    && grep -q 'ChatReportsAdmin.class' src/main/java/com/example/agentapi/chat/ChatModule.java \
    || { echo "error: marlin g admin didn't put chat reports in the admin" >&2; exit 1; }
  mkdir -p src/test/java/com/example/agentapi/admin
  cat > src/test/java/com/example/agentapi/admin/OrderAdminTest.java <<'JAVA'
package com.example.agentapi.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.agentapi.AppModule;
import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestUser;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OrderAdminTest {

    @Test
    void staffWithTheAdminRoleSeeOrdersAndOthersDont(TestClient client) {
        var admin = client.as(TestUser.of("grace").roles("admin"));
        var listing = admin.get("/admin/api/orders");
        assertEquals(200, listing.status(), listing.body());
        assertEquals("Orders", listing.json(Map.class).get("label"));
        assertEquals(Set.of(Map.of("name", "orders", "label", "Orders"),
                Map.of("name", "chat-reports", "label", "Chat reports")),
            Set.copyOf((List<?>) admin.get("/admin/api").json(Map.class).get("screens")));
        assertEquals(403, client.as(TestUser.of("ada")).get("/admin/api/orders").status());
        assertEquals(200, client.get("/admin").status());
    }

    @Test
    @SuppressWarnings("unchecked")
    void moderatorsSeeAReportedMessageAndDeleteItForEveryone(TestClient client) {
        var nia = client.as(TestUser.of("nia"));
        var omar = client.as(TestUser.of("omar"));
        var id = nia.post("/chat/conversations/direct", Map.of("with", "omar")).json(Map.class).get("id");
        var message = nia.post("/chat/conversations/" + id + "/messages", Map.of("clientId", "r-1", "text", "buy now"));
        assertEquals(201, message.status(), message.body());
        var messageId = message.json(Map.class).get("id");
        var report = omar.post("/chat/conversations/" + id + "/messages/" + messageId + "/report",
            Map.of("reason", "spam"));
        assertEquals(201, report.status(), report.body());
        var reportId = report.json(Map.class).get("id");

        var admin = client.as(TestUser.of("grace").roles("admin"));
        var open = admin.get("/admin/api/chat-reports");
        assertEquals(200, open.status(), open.body());
        var rows = (List<Map<String, Object>>) open.json(Map.class).get("rows");
        assertEquals(List.of(reportId), rows.stream().map(r -> r.get("id")).toList());
        var detail = admin.get("/admin/api/chat-reports/" + reportId).json(Map.class);
        assertEquals(2, ((List<?>) detail.get("actions")).size(), detail.toString());
        var path = "/admin/api/chat-reports/" + reportId + "/delete-message";
        assertEquals(400, admin.post(path, Map.of()).status());
        var deleted = admin.post(path, Map.of("reason", "Spam"));
        assertEquals(200, deleted.status(), deleted.body());
        assertEquals(List.of(), deleted.json(Map.class).get("actions"));
        assertEquals(403, omar.get("/admin/api/chat-reports").status());
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="staffWithTheAdminRoleSeeOrdersAndOthersDont' build/test-results/test/*OrderAdminTest*.xml \
    || { echo "error: OrderAdminTest didn't run" >&2; exit 1; }
  grep -q 'testcase name="moderatorsSeeAReportedMessageAndDeleteItForEveryone' build/test-results/test/*OrderAdminTest*.xml \
    || { echo "error: the chat reports admin test didn't run" >&2; exit 1; }
  grep -rq 'OrderAdmin_Screen.of(' build/generated \
    || { echo "error: the generated wiring doesn't add OrderAdmin's screen" >&2; exit 1; }
)

step "marlin add redis: shared stores, tested against Redis in Docker"
(
  cd agent-api
  "$marlin" add redis
  grep -q "RedisModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: RedisModule isn't in AppModule's imports" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "Started Redis for tests" build/test-results/test/*.xml \
    || { echo "error: the redis app's tests didn't start Redis" >&2; exit 1; }
)

step "marlin add cache: @Cached results kept in Redis, evicted after a transaction commits"
(
  cd agent-api
  "$marlin" add cache >/dev/null
  grep -q 'implementation("dev.blackmarlin:marlin-cache")' build.gradle.kts \
    || { echo "error: marlin add cache didn't add marlin-cache" >&2; exit 1; }
  sed -i.bak 's/^    store: memory$/    store: redis/' src/main/resources/application.yml && rm src/main/resources/application.yml.bak
  grep -q "^    store: redis$" src/main/resources/application.yml \
    || { echo "error: couldn't set marlin.cache.store to redis" >&2; exit 1; }
  "$marlin" g module prices --force >/dev/null
  [ -f src/main/java/com/example/agentapi/prices/PricesModule.java ] \
    || { echo "error: marlin g module prices didn't write prices/PricesModule.java" >&2; exit 1; }
  mkdir -p src/test/java/com/example/agentapi/prices
  cat > src/main/java/com/example/agentapi/prices/Price.java <<'JAVA'
package com.example.agentapi.prices;

public record Price(String sku, long cents) {
}
JAVA
  cat > src/main/java/com/example/agentapi/prices/Prices.java <<'JAVA'
package com.example.agentapi.prices;

import dev.blackmarlin.annotations.Transactional;
import dev.blackmarlin.cache.CacheEvict;
import dev.blackmarlin.cache.Cached;
import dev.blackmarlin.data.Db;
import java.util.concurrent.atomic.AtomicInteger;

public class Prices {

    public final AtomicInteger loads = new AtomicInteger();
    private final Db db;

    public Prices(Db db) {
        this.db = db;
    }

    @Cached(value = "prices", ttl = "PT5M")
    public Price price(String sku) {
        loads.incrementAndGet();
        return new Price(sku, db.queryOne("select 1250", rs -> rs.getLong(1)).orElseThrow());
    }

    @Transactional
    @CacheEvict(value = "prices", key = "sku")
    public void change(String sku, long cents) {
        db.queryOne("select 1", rs -> rs.getInt(1));
    }
}
JAVA
  cat > src/test/java/com/example/agentapi/prices/PricesTest.java <<'JAVA'
package com.example.agentapi.prices;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.agentapi.AppModule;
import dev.blackmarlin.cache.Caches;
import dev.blackmarlin.testing.MarlinTest;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class PricesTest {

    @Test
    void aPriceIsReadOnceUntilItChanges(Prices prices, Caches caches) {
        caches.clear("prices");
        assertEquals(new Price("tea", 1250), prices.price("tea"));
        assertEquals(new Price("tea", 1250), prices.price("tea"));
        assertEquals(1, prices.loads.get());
        prices.change("tea", 1300);
        prices.price("tea");
        assertEquals(2, prices.loads.get());
        Caches.Stats stats = caches.stats().stream().filter(s -> s.name().equals("prices")).findFirst().orElseThrow();
        assertEquals("redis", stats.store());
    }
}
JAVA
  cat > src/main/java/com/example/agentapi/prices/PricesModule.java <<'JAVA'
package com.example.agentapi.prices;

import com.example.agentapi.database.DatabaseModule;
import dev.blackmarlin.annotations.Module;

@Module(imports = DatabaseModule.class, providers = Prices.class)
public final class PricesModule {
}
JAVA
  grep -q "PricesModule.class" src/main/java/com/example/agentapi/AppModule.java \
    || { echo "error: marlin g module prices didn't add PricesModule to AppModule" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'testcase name="aPriceIsReadOnceUntilItChanges' build/test-results/test/*PricesTest*.xml \
    || { echo "error: PricesTest didn't run" >&2; exit 1; }
  grep -rq "class Prices_Cached extends" build/generated \
    || { echo "error: the processor didn't generate Prices_Cached" >&2; exit 1; }
)

step "marlin add ops: Prometheus metrics behind the ops token, read in a test"
(
  cd agent-api
  "$marlin" add ops
  grep -q 'implementation("dev.blackmarlin:marlin-ops")' build.gradle.kts \
    || { echo "error: marlin add ops didn't add marlin-ops" >&2; exit 1; }
  grep -q 'token: ${MARLIN_OPS_TOKEN:}' src/main/resources/application.yml \
    || { echo "error: marlin add ops didn't read the token from MARLIN_OPS_TOKEN" >&2; exit 1; }
  grep -q "^MARLIN_OPS_TOKEN=" .env.example || { echo "error: marlin add ops didn't list MARLIN_OPS_TOKEN in .env.example" >&2; exit 1; }
  test_dir=src/test/java/com/example/agentapi
  mkdir -p "$test_dir"
  cat > "$test_dir/OpsMetricsTest.java" <<'JAVA'
package com.example.agentapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.blackmarlin.testing.MarlinTest;
import dev.blackmarlin.testing.TestClient;
import dev.blackmarlin.testing.TestResponse;
import org.junit.jupiter.api.Test;

@MarlinTest(AppModule.class)
class OpsMetricsTest {

    @Test
    void prometheusReadsTheMetricsWithTheToken(TestClient client) {
        client.anonymous().get("/health/ready");
        assertEquals(401, client.anonymous().get("/_marlin/ops/metrics").status());
        TestResponse metrics = client.anonymous()
            .withHeader("Authorization", "Bearer test-only-ops-token-0123456789abcdef").get("/_marlin/ops/metrics");
        assertEquals(200, metrics.status(), metrics.body());
        assertTrue(metrics.body().contains("# TYPE jvm_memory_used_bytes gauge"), metrics.body());
    }
}
JAVA
  ./gradlew --quiet build
  grep -q 'testcase name="prometheusReadsTheMetricsWithTheToken' build/test-results/test/*OpsMetricsTest*.xml \
    || { echo "error: OpsMetricsTest didn't run" >&2; exit 1; }
)

step "marlin add consul: off until CONSUL_URL is set, and tests don't register"
(
  cd agent-api
  "$marlin" add consul >/dev/null
  grep -q 'implementation("dev.blackmarlin:marlin-consul")' build.gradle.kts \
    || { echo "error: marlin add consul didn't add marlin-consul" >&2; exit 1; }
  grep -q 'url: ${CONSUL_URL:}' src/main/resources/application.yml \
    || { echo "error: marlin add consul didn't add marlin.consul.url" >&2; exit 1; }
  ./gradlew --quiet build
)

step "marlin add docker, kubernetes and github-actions: deployment files from the app's services"
(
  cd agent-api
  [ -f Dockerfile ] && [ -f .dockerignore ] || { echo "error: marlin new didn't write the Dockerfile" >&2; exit 1; }
  # The image trains Java's AOT cache while it builds (ADR 0046, phase 3): with prod's profile and
  # none of its settings or services, training still writes a cache and exits 0.
  grep -q -- "--marlin.aot.train=true" Dockerfile && grep -q -- "-XX:AOTCache=/app/app.aot" Dockerfile \
    || { echo "error: the Dockerfile doesn't train and use the AOT cache" >&2; exit 1; }
  ./gradlew --quiet installDist
  MARLIN_PROFILE=prod JAVA_OPTS="-XX:AOTCacheOutput=$work/agent-api.aot" build/install/agent-api/bin/agent-api \
    --marlin.aot.train=true > train.txt 2>&1 \
    || { cat train.txt; echo "error: AOT training failed; it should always exit 0" >&2; exit 1; }
  grep -q "AOT training done" train.txt && [ -s "$work/agent-api.aot" ] \
    || { cat train.txt; echo "error: AOT training didn't answer its requests or write the cache" >&2; exit 1; }
  rm -f "$work/agent-api.aot"
  "$marlin" add docker >/dev/null
  grep -q "image: postgres:17-alpine" compose.yaml && grep -q "image: redis:8-alpine" compose.yaml \
    && grep -q "DB_URL: jdbc:postgresql://postgres:5432/agent_api" compose.yaml \
    || { echo "error: compose.yaml doesn't run the app's Postgres and Redis" >&2; exit 1; }
  grep -q "image: hashicorp/consul:1.22" compose.yaml && grep -q "CONSUL_URL: http://consul:8500" compose.yaml \
    || { echo "error: compose.yaml doesn't run Consul for marlin-consul" >&2; exit 1; }
  # An edited file is kept; --force replaces it.
  echo "# mine" >> compose.yaml
  "$marlin" add docker | has "Kept compose.yaml" || { echo "error: marlin add docker replaced an edited compose.yaml" >&2; exit 1; }
  "$marlin" add docker --force >/dev/null
  ! grep -q "# mine" compose.yaml || { echo "error: --force didn't replace compose.yaml" >&2; exit 1; }
  "$marlin" add kubernetes >/dev/null
  [ -f k8s/overlays/dev/postgres.yaml ] && [ -f k8s/overlays/dev/redis.yaml ] \
    || { echo "error: the dev overlay doesn't run Postgres and Redis" >&2; exit 1; }
  grep -qx "k8s/overlays/\*/secrets.env" .gitignore || { echo "error: k8s secrets.env isn't git-ignored" >&2; exit 1; }
  grep -q "prometheus.io/path: /_marlin/ops/metrics" k8s/base/deployment.yaml \
    || { echo "error: the Deployment of an app with marlin-ops has no scrape annotations" >&2; exit 1; }
  if command -v kubectl >/dev/null; then
    kubectl kustomize k8s/overlays/dev | has "kind: StatefulSet" \
      || { echo "error: the dev overlay doesn't render" >&2; exit 1; }
    cp k8s/overlays/prod/secrets.env.example k8s/overlays/prod/secrets.env
    kubectl kustomize k8s/overlays/prod | has "kind: PodDisruptionBudget" \
      || { echo "error: the prod overlay doesn't render" >&2; exit 1; }
    rm k8s/overlays/prod/secrets.env
  fi
  "$marlin" add github-actions >/dev/null
  grep -q "ghcr.io" .github/workflows/ci.yml || { echo "error: the workflow doesn't publish the image" >&2; exit 1; }

  # marlin add deployment: develop to dev, staging to staging, main to prod, through k8s/deploy.sh
  # (ADR 0068); --flow trunk deploys main to staging and v* tags to prod.
  "$marlin" add deployment --flow trunk >/dev/null
  grep -q "if: startsWith(github.ref, 'refs/tags/v')" .github/workflows/ci.yml && grep -qx "deploy-flow: trunk" marlin.yml \
    || { echo "error: marlin add deployment --flow trunk should deploy v* tags to prod" >&2; exit 1; }
  "$marlin" add deployment --flow branches > deployment.txt
  grep -q "Updated how the pipeline deploys" deployment.txt && grep -qx "deploy-branches: develop staging main" marlin.yml \
    || { cat deployment.txt; echo "error: marlin add deployment --flow branches should switch the flow" >&2; exit 1; }
  grep -q "run: sh k8s/deploy.sh . agent-api dev ghcr.io/" .github/workflows/ci.yml \
    && grep -q "github.ref == 'refs/heads/develop'" .github/workflows/ci.yml \
    && grep -q "run: sh k8s/deploy.sh . agent-api prod ghcr.io/" .github/workflows/ci.yml \
    && ! grep -q "refs/tags/v" .github/workflows/ci.yml \
    || { echo "error: marlin add deployment didn't add a deploy job per branch" >&2; exit 1; }
  if git rev-parse --verify --quiet HEAD >/dev/null; then
    git rev-parse --verify --quiet refs/heads/develop >/dev/null && git rev-parse --verify --quiet refs/heads/staging >/dev/null \
      || { cat deployment.txt; echo "error: marlin add deployment should create the develop and staging branches" >&2; exit 1; }
  fi
  rm deployment.txt
  if command -v kubectl >/dev/null; then
    # A stand-in kubectl that never reaches a cluster: it renders what deploy.sh applies.
    stub="$work/kubectl-stub"
    mkdir -p "$stub"
    real_kubectl="$(command -v kubectl)"
    cat > "$stub/kubectl" <<SH
#!/bin/sh
echo "kubectl \$*" >> "$stub/calls"
case "\$1 \$2" in
  "config current-context") echo e2e ;;
  "apply -k") "$real_kubectl" kustomize "\$3" > "$stub/applied.yaml" ;;
  "rollout status") exit "\${STUB_ROLLOUT:-0}" ;;
esac
SH
    chmod +x "$stub/kubectl"
    digest="sha256:$(printf '%064d' 0)"
    settings="$(grep -v '^#' k8s/overlays/staging/secrets.env.example | sed 's/=$/=x/')"
    PATH="$stub:$PATH" CI=true KUBE_CONFIG=e2e APP_SECRETS="DB_URL=x" sh k8s/deploy.sh . agent-api staging "ghcr.io/acme/agent-api@$digest" 2> deploy.err \
      && { echo "error: deploy.sh deployed with settings missing" >&2; exit 1; }
    grep -q "lack:.* DB_USER" deploy.err || { cat deploy.err; echo "error: deploy.sh didn't name the missing settings" >&2; exit 1; }
    PATH="$stub:$PATH" CI=true KUBE_CONFIG=e2e APP_SECRETS="$settings" KUBE_NAMESPACE=shop sh k8s/deploy.sh . agent-api staging "ghcr.io/acme/agent-api@$digest" >/dev/null \
      || { echo "error: deploy.sh failed with every setting there" >&2; exit 1; }
    grep -q "image: ghcr.io/acme/agent-api@$digest" "$stub/applied.yaml" && grep -q "namespace: shop" "$stub/applied.yaml" \
      || { echo "error: deploy.sh didn't apply the image by digest in the namespace" >&2; exit 1; }
    if PATH="$stub:$PATH" STUB_ROLLOUT=1 CI=true KUBE_CONFIG=e2e APP_SECRETS="$settings" sh k8s/deploy.sh . agent-api prod "ghcr.io/acme/agent-api@$digest" 2>/dev/null; then
      echo "error: deploy.sh succeeded although the rollout failed" >&2; exit 1
    fi
    grep -q "rollout undo deployment/agent-api" "$stub/calls" || { echo "error: deploy.sh didn't roll back a failed rollout" >&2; exit 1; }
    [ ! -e k8s/overlays/staging/secrets.env ] && [ ! -e k8s/overlays/.deploy-staging ] \
      || { echo "error: deploy.sh left its settings or overlay behind" >&2; exit 1; }
    # dev without settings in the pipeline: the dev overlay's example values, for its own services.
    mv k8s/overlays/dev/secrets.env "$work/dev-secrets.env"
    PATH="$stub:$PATH" CI=true KUBE_CONFIG=e2e sh k8s/deploy.sh . agent-api dev "ghcr.io/acme/agent-api@$digest" > deploy.out \
      || { cat deploy.out; echo "error: deploy.sh to dev failed without APP_SECRETS" >&2; exit 1; }
    grep -q "secrets.env.example's dev values" deploy.out && grep -q "image: ghcr.io/acme/agent-api@$digest" "$stub/applied.yaml" \
      && [ ! -e k8s/overlays/dev/secrets.env ] \
      || { cat deploy.out; echo "error: deploy.sh to dev should use the example's values and leave no secrets.env" >&2; exit 1; }
    mv "$work/dev-secrets.env" k8s/overlays/dev/secrets.env
    rm -rf "$stub" deploy.err deploy.out
  fi
)

step "marlin db sync: the build checks entities against db/schema.json"
(
  cd agent-api
  "$marlin" db sync
  grep -q '"name": "orders"' db/schema.json \
    || { echo "error: marlin db sync didn't write the orders table to db/schema.json" >&2; exit 1; }
  "$marlin" db sync >/dev/null
  [ "$(grep -c '^// marlin:db-schema: ' build.gradle.kts)" = 1 ] && [ "$(grep -c '^// marlin:db-schema:end$' build.gradle.kts)" = 1 ] \
    || { echo "error: marlin db sync didn't wire the build exactly once" >&2; exit 1; }
  ./gradlew --quiet build

  order=$(find src/main/java -name Order.java)
  cp "$order" "$order.orig"
  sed -i.bak 's/^    String name,$/    @dev.blackmarlin.data.Column("nmae") String name,/' "$order" && rm -f "$order.bak"
  grep -q '"nmae"' "$order" || { echo "error: couldn't rename the column in $order" >&2; exit 1; }
  if ./gradlew --quiet compileJava >build.log 2>&1; then
    echo "error: the build passed although Order.name maps to a column that doesn't exist" >&2; exit 1
  fi
  grep -q "Order.name maps to column nmae, which orders doesn't have. Did you mean name?" build.log \
    || { echo "error: the build didn't report the unknown column:" >&2; cat build.log >&2; exit 1; }
  mv "$order.orig" "$order"

  echo "alter table orders add column note text;" > src/main/resources/db/migration/V900__add_order_note.sql
  if ./gradlew --quiet compileJava >build.log 2>&1; then
    echo "error: the build passed although db/schema.json is older than the migrations" >&2; exit 1
  fi
  grep -q "db/schema.json is out of date: V900__add_order_note.sql is new. Run \`marlin db sync\`" build.log \
    || { echo "error: the build didn't report the stale snapshot:" >&2; cat build.log >&2; exit 1; }
  "$marlin" db sync >/dev/null
  grep -q '"name": "note"' db/schema.json \
    || { echo "error: marlin db sync didn't pick up the new migration" >&2; exit 1; }
  ./gradlew --quiet build

  # @Query SQL is prepared by Postgres during sync with the types the app sends.
  repository=$(find src/main/java -name OrdersRepository.java)
  cp "$repository" "$repository.orig"
  sed -i.bak 's/^public interface OrdersRepository extends CrudRepository<Order, UUID> {$/&\
    @dev.blackmarlin.data.Query("select count(*) from orders where created_at > :since")\
    long createdSince(String since);/' "$repository" && rm -f "$repository.bak"
  grep -q "createdSince" "$repository" || { echo "error: couldn't add a @Query to $repository" >&2; exit 1; }
  "$marlin" db sync | tee sync.txt
  grep -q "These fail in Postgres, and the build will say why: OrdersRepository.createdSince" sync.txt \
    || { echo "error: marlin db sync didn't report the failing @Query" >&2; exit 1; }
  if ./gradlew --quiet compileJava >build.log 2>&1; then
    echo "error: the build passed although Postgres rejects the @Query on createdSince" >&2; exit 1
  fi
  grep -q "The @Query on OrdersRepository.createdSince fails in Postgres: operator does not exist: timestamp with time zone > character varying" build.log \
    || { echo "error: the build didn't report Postgres' error for the @Query:" >&2; cat build.log >&2; exit 1; }
  sed -i.bak 's/long createdSince(String since);/long createdSince(java.time.Instant since);/' "$repository" && rm -f "$repository.bak"
  "$marlin" db sync >/dev/null
  ./gradlew --quiet build
  mv "$repository.orig" "$repository"

  # marlin g migration drafts the table and the foreign key a result shape follows; the shape then
  # finds its relation from that key in the snapshot, without @Via.
  dir=$(dirname "$order")
  package=$(sed -n 's/^package \(.*\);$/\1/p' "$order")
  cat > "$dir/OrderItem.java" <<JAVA
package $package;

import dev.blackmarlin.data.Id;
import dev.blackmarlin.data.Table;
import java.util.UUID;

@Table("order_items")
public record OrderItem(@Id UUID id, UUID orderId, String sku) {
}
JAVA
  cat > "$dir/OrderWithItems.java" <<JAVA
package $package;

import java.util.List;

public record OrderWithItems(Order order, List<OrderItem> items) {
}
JAVA
  cp "$repository" "$repository.orig"
  sed -i.bak "s/^public interface OrdersRepository extends CrudRepository<Order, UUID> {\$/&\\
    java.util.Optional<$package.OrderWithItems> findWithItemsById(UUID id);/" "$repository" && rm -f "$repository.bak"
  grep -q "findWithItemsById" "$repository" || { echo "error: couldn't add a result shape to $repository" >&2; exit 1; }
  "$marlin" g migration order_items --force | tee draft.txt
  drafted=$(find src/main/resources/db/migration -name 'V*__order_items.sql')
  grep -q "Drafted from the difference" draft.txt && grep -q "^create table order_items ($" "$drafted" \
    && grep -q "^alter table order_items add foreign key (order_id) references orders (id);$" "$drafted" \
    || { echo "error: marlin g migration didn't draft order_items and its foreign key:" >&2; cat "$drafted" >&2; exit 1; }
  "$marlin" db sync >/dev/null
  grep -q '"table": "public.orders"' db/schema.json \
    || { echo "error: marlin db sync didn't record the order_items foreign key" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q "// items: order_items.order_id = orders.id" "$(find build/generated -name OrdersRepository_Impl.java)" \
    || { echo "error: OrderWithItems didn't follow the foreign key from the snapshot" >&2; exit 1; }
  mv "$repository.orig" "$repository"
  rm "$dir/OrderItem.java" "$dir/OrderWithItems.java" "$drafted"
  "$marlin" db sync >/dev/null
  "$marlin" g migration nothing_changed --force --dry-run | has "nothing to draft" \
    || { echo "error: marlin g migration drafted something although the entities match the snapshot" >&2; exit 1; }

  # @Index is checked against the snapshot's indexes and drafted by marlin g migration; an index
  # no record declares is listed, not an error.
  cp "$order" "$order.orig"
  sed -i.bak 's/^    String name,$/    @dev.blackmarlin.data.Index String name,/' "$order" && rm -f "$order.bak"
  grep -q "@dev.blackmarlin.data.Index String name," "$order" || { echo "error: couldn't add @Index to $order" >&2; exit 1; }
  if ./gradlew --quiet compileJava >build.log 2>&1; then
    echo "error: the build passed although orders has no index on name" >&2; exit 1
  fi
  grep -q "orders needs the index (name) for @Index on Order.name. Run \`marlin g migration\` to draft it" build.log \
    || { echo "error: the build didn't report the missing index:" >&2; cat build.log >&2; exit 1; }
  "$marlin" g migration orders_name_index --force > draft.txt
  drafted=$(find src/main/resources/db/migration -name 'V*__orders_name_index.sql')
  grep -q "^create index orders_name_idx on orders (name);$" "$drafted" \
    || { echo "error: marlin g migration didn't draft the index:" >&2; cat "$drafted" >&2; exit 1; }
  "$marlin" db sync >/dev/null
  grep -q '"name": "orders_name_idx"' db/schema.json \
    || { echo "error: marlin db sync didn't record the orders_name_idx index" >&2; exit 1; }
  ./gradlew --quiet build
  mv "$order.orig" "$order"
  "$marlin" g migration --list-undeclared --force > undeclared.txt
  grep -q "orders: orders_name_idx (name)" undeclared.txt \
    || { echo "error: marlin g migration --list-undeclared didn't list orders_name_idx:" >&2; cat undeclared.txt >&2; exit 1; }
  rm "$drafted"
  "$marlin" db sync >/dev/null
  rm build.log sync.txt draft.txt undeclared.txt
)

step "marlin add kafka, g event and g consumer: an event published in a transaction goes through the outbox to the consumer; AsyncAPI, marlin topics and compose list it"
cd "$work"
"$marlin" new events-api >/dev/null
(
  cd events-api
  "$marlin" add postgres >/dev/null
  "$marlin" add kafka >/dev/null
  "$marlin" add openapi >/dev/null
  ls src/main/resources/db/migration/V*__marlin_outbox.sql >/dev/null 2>&1 \
    || { echo "error: marlin add kafka on Postgres didn't write the marlin_outbox migration" >&2; exit 1; }
  grep -q "outbox(outbox)" src/main/java/com/example/eventsapi/kafka/KafkaModule.java \
    || { echo "error: marlin add kafka on Postgres didn't give Kafka the outbox" >&2; exit 1; }
  git add -A && git commit --quiet -m "Kafka"
  "$marlin" g event order-placed -p orders
  "$marlin" g consumer billing -p orders --event OrderPlaced --force
  events_dir=src/main/java/com/example/eventsapi/orders
  [ -f "$events_dir/event/OrderPlaced.java" ] && [ -f "$events_dir/consumer/BillingConsumer.java" ] \
    && [ -f src/test/java/com/example/eventsapi/orders/consumer/BillingConsumerTest.java ] \
    || { echo "error: marlin g event/consumer didn't write OrderPlaced, BillingConsumer and its test" >&2; exit 1; }
  grep -q '@Event("order.placed")' "$events_dir/event/OrderPlaced.java" \
    || { echo "error: OrderPlaced doesn't name its topic order.placed" >&2; exit 1; }
  grep -rq "BillingConsumer.class" src/main/java \
    || { echo "error: marlin g consumer didn't register BillingConsumer in a module" >&2; exit 1; }
  cp "$repo/scripts/e2e/kafka/DeliveryTest.java" src/test/java/com/example/eventsapi/orders/consumer/
  ./gradlew --quiet build
  for test in BillingConsumerTest DeliveryTest; do
    grep -q 'tests="[1-9][0-9]*" skipped="0" failures="0" errors="0"' build/test-results/test/*"$test".xml \
      || { echo "error: events-api's $test failed" >&2; exit 1; }
  done
  grep -q '"topic":"order.placed"' build/classes/java/main/META-INF/marlin/marlin-metadata.json \
    || { echo "error: the metadata doesn't list topic order.placed" >&2; exit 1; }
  "$marlin" explain app | has "order.placed (OrderPlaced) -> BillingConsumer.on, the app's group" \
    || { echo "error: marlin explain doesn't show what BillingConsumer consumes" >&2; "$marlin" explain app >&2; exit 1; }
  "$marlin" topics | grep -Eq "^order\.placed +OrderPlaced +id +BillingConsumer\.on" \
    || { echo "error: marlin topics doesn't list order.placed with BillingConsumer" >&2; "$marlin" topics >&2; exit 1; }
  "$marlin" add docker >/dev/null
  grep -q "image: apache/kafka-native" compose.yaml && grep -q "KAFKA_BOOTSTRAP_SERVERS: kafka:29092" compose.yaml \
    || { echo "error: marlin add docker didn't run Kafka in compose.yaml" >&2; exit 1; }
)

step "marlin add grpc, g grpc and g grpc-client: a signed-in test calls the generated service over HTTP/2 on the app's port; marlin routes and the access lock list its rpc; a client for another service passes its StubGrpc test; contract check compares .proto copies; the Kubernetes Service asks for HTTP/2"
cd "$work"
"$marlin" new greet-api >/dev/null
(
  cd greet-api
  "$marlin" add security >/dev/null
  "$marlin" add grpc >/dev/null
  grep -q 'id("com.google.protobuf")' build.gradle.kts && grep -q '"@generated=omit"' build.gradle.kts \
    || { echo "error: marlin add grpc didn't set up the protobuf plugin" >&2; exit 1; }
  git add -A && git commit --quiet -m "gRPC"
  "$marlin" g grpc greeter
  # New apps use the layer layout: the service sits in controller/, the .proto file by its name.
  grpc_dir=src/main/java/com/example/greetapi/greeter/controller
  [ -f src/main/proto/com/example/greetapi/greeter/greeter.proto ] && [ -f "$grpc_dir/GreeterGrpcService.java" ] \
    && [ -f src/test/java/com/example/greetapi/greeter/controller/GreeterGrpcServiceTest.java ] \
    || { echo "error: marlin g grpc didn't write greeter.proto, GreeterGrpcService and its test" >&2; exit 1; }
  grep -q "@Authenticated" "$grpc_dir/GreeterGrpcService.java" \
    || { echo "error: GreeterGrpcService in an app with security isn't @Authenticated" >&2; exit 1; }
  grep -rq "GreeterGrpcService.class" src/main/java \
    || { echo "error: marlin g grpc didn't list GreeterGrpcService in a module's controllers" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'tests="[1-9][0-9]*" skipped="0" failures="0" errors="0"' build/test-results/test/*GreeterGrpcServiceTest.xml \
    || { echo "error: greet-api's GreeterGrpcServiceTest failed" >&2; exit 1; }
  "$marlin" routes | grep -Eq "^GRPC +com\.example\.greetapi\.greeter\.Greeter/Hello +signed in +GreeterGrpcService\.hello" \
    || { echo "error: marlin routes doesn't list the Hello rpc" >&2; "$marlin" routes >&2; exit 1; }
  "$marlin" security lock >/dev/null
  grep -q '"GRPC com.example.greetapi.greeter.Greeter/Hello"' access.lock.json \
    || { echo "error: marlin security lock didn't record the Hello rpc" >&2; exit 1; }
  # Another team's service: g grpc-client copies its .proto file and writes a client tested against StubGrpc.
  cat > ../stock.proto <<'PROTO'
syntax = "proto3";
package acme.stock.v1;
option java_package = "com.acme.stock.v1";
option java_multiple_files = true;
service Stock {
  rpc Reserve (ReserveRequest) returns (ReserveReply);
}
message ReserveRequest { string sku = 1; int32 quantity = 2; }
message ReserveReply { bool reserved = 1; }
PROTO
  "$marlin" g grpc-client stock --proto ../stock.proto --force
  [ -f src/main/proto/acme/stock/v1/stock.proto ] \
    && [ -f src/test/java/com/example/greetapi/stock/client/StockGrpcClientModuleTest.java ] \
    || { echo "error: marlin g grpc-client didn't copy stock.proto and write StockGrpcClientModule's test" >&2; exit 1; }
  grep -q 'url: ${STOCK_GRPC_URL:http://localhost:9090}' src/main/resources/application.yml \
    || { echo "error: marlin g grpc-client didn't add marlin.grpc.clients.stock to application.yml" >&2; exit 1; }
  ./gradlew --quiet build
  grep -q 'tests="[1-9][0-9]*" skipped="0" failures="0" errors="0"' build/test-results/test/*StockGrpcClientModuleTest.xml \
    || { echo "error: greet-api's StockGrpcClientModuleTest failed" >&2; exit 1; }
  grep -q '"name":"stock","service":"acme.stock.v1.Stock"' build/classes/java/main/META-INF/marlin/marlin-metadata.json \
    || { echo "error: the metadata doesn't record the stock gRPC client" >&2; exit 1; }
  # A sibling that serves a service greet-api calls: contract check compares the two .proto copies.
  (
    cd .. && "$marlin" new stock-api >/dev/null && cd stock-api
    "$marlin" add grpc >/dev/null
    git add -A && git commit --quiet -m "gRPC"
    "$marlin" g grpc stock >/dev/null
  )
  served_proto=src/main/proto/com/example/stockapi/stock/stock.proto
  git add -A && git commit --quiet -m "stock client"
  "$marlin" g grpc-client inventory --proto "../stock-api/$served_proto" >/dev/null
  "$marlin" contract check > ../grpc-contract.txt \
    || { echo "error: marlin contract check fails on matching .proto copies" >&2; cat ../grpc-contract.txt >&2; exit 1; }
  grep -q "greet-api calls stock-api over gRPC (com.example.stockapi.stock.Stock): 1 rpc checked" ../grpc-contract.txt \
    || { echo "error: marlin contract check didn't compare greet-api's copy of stock.proto" >&2; cat ../grpc-contract.txt >&2; exit 1; }
  perl -pi -e 's/^(  rpc Hello .*)$/$1\n  rpc Gone (HelloRequest) returns (HelloReply);/' "$served_proto"
  if "$marlin" contract check > ../grpc-contract.txt; then
    echo "error: marlin contract check passed a client copy with an rpc stock-api doesn't serve" >&2; exit 1
  fi
  grep -q "error: rpc Gone: stock-api doesn't serve it" ../grpc-contract.txt \
    || { echo "error: marlin contract check didn't name the rpc stock-api doesn't serve" >&2; cat ../grpc-contract.txt >&2; exit 1; }
  "$marlin" add kubernetes >/dev/null
  grep -q "appProtocol: kubernetes.io/h2c" k8s/base/service.yaml \
    || { echo "error: the Service of an app with marlin-grpc doesn't ask for HTTP/2" >&2; exit 1; }
)

step "OK: generated apps build and pass their tests ($work)"
