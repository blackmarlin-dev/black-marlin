//! `marlin add` / `marlin remove`: dependencies, plugins, config keys and .env entries for a
//! capability. Every change is tagged with a `marlin:<capability>` marker so `remove` can undo it.

use anyhow::{bail, Context, Result};
use serde_json::json;

use crate::arch::Role;
use crate::output::Output;
use crate::project::Project;

struct Capability {
    name: &'static str,
    plugins: &'static [&'static str],
    dependencies: &'static [&'static str],
    build_block: &'static str,
    config: &'static str,
    /// Values for application-test.yml, so generated tests start without secrets in the environment.
    test_config: &'static str,
    env: &'static str,
    note: &'static str,
}

const CAPABILITIES: &[Capability] = &[
    Capability {
        name: "mongo",
        plugins: &[],
        dependencies: &[
            "implementation(\"dev.blackmarlin:marlin-mongo\")",
            "testImplementation(\"dev.blackmarlin:marlin-testcontainers\")",
        ],
        build_block: "",
        config: "mongo:\n  url: ${MONGO_URL:mongodb://localhost:27017/?directConnection=true}\n  database: ${MONGO_DATABASE:{{name}}}\n",
        test_config: "",
        env: "MONGO_URL=mongodb://localhost:27017/?directConnection=true\nMONGO_DATABASE={{name}}\n",
        note: "mongo/MongoModule provides Mongo. @Document records and @Repository interfaces get readable generated codecs and repository implementations. MongoDB validators and indexes are applied at startup. Numbered @Migration classes run before the app listens. Tests start MongoDB in Docker.",
    },
    Capability {
        name: "postgres",
        plugins: &[],
        dependencies: &[
            "implementation(\"dev.blackmarlin:marlin-data\")",
            "implementation(\"dev.blackmarlin:marlin-flyway\")",
            "runtimeOnly(\"org.postgresql:postgresql:42.7.7\")",
            "runtimeOnly(\"org.flywaydb:flyway-database-postgresql:13.15.0\")",
            "testImplementation(\"dev.blackmarlin:marlin-testcontainers\")",
        ],
        build_block: "",
        config: "db:\n  url: ${DB_URL:jdbc:postgresql://localhost:5432/{{name}}}\n  user: ${DB_USER:postgres}\n  password: ${DB_PASSWORD:postgres}\n  pool-size: 10\n",
        test_config: "",
        env: "DB_URL=jdbc:postgresql://localhost:5432/{{name}}\nDB_USER=postgres\nDB_PASSWORD=postgres\n",
        note: "Provide a Db in a module: @Provides static Db db(Config config) { return Db.builder().fromConfig(config, \"db\").build(); }. \
               Migrations in src/main/resources/db/migration run at startup, and /health/ready checks the database. \
               Tests get their own Postgres in Docker (Testcontainers).",
    },
    Capability {
        name: "security",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-security\")"],
        build_block: "",
        config: "auth:\n  # HS256 tokens this app signs: at least 32 random characters.\n  jwt-secret: ${JWT_SECRET:}\n  # Or tokens from an OIDC identity provider: its issuer and this API's audience (leave jwt-secret empty).\n  issuer-uri: ${AUTH_ISSUER_URI:}\n  audience: ${AUTH_AUDIENCE:}\n  # The claims with roles and permissions; a dotted name reads a nested claim.\n  # Keycloak: realm_access.roles, resource_access.<client>.roles. Service tokens: scope.\n  roles-claim: roles\n  permissions-claim: permissions\n",
        test_config: "auth:\n  jwt-secret: test-only-secret-not-for-production-0123456789\n  issuer-uri: \"\"\n  audience: \"\"\n",
        env: "# HS256 tokens this app signs: at least 32 random characters.\nJWT_SECRET=\n# Or an OIDC identity provider (leave JWT_SECRET empty):\nAUTH_ISSUER_URI=\nAUTH_AUDIENCE=\n",
        note: "auth/AuthModule provides a JwtAuthenticator: set JWT_SECRET in .env, or AUTH_ISSUER_URI and AUTH_AUDIENCE for an identity provider. Mark routes @Authenticated, @Roles(...) or @Permission(...), and @Public for open ones.",
    },
    Capability {
        name: "access",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-access\")"],
        build_block: "",
        config: "marlin:\n  access:\n    # How long a caller's roles and permissions are reused before the database is read again.\n    cache-ttl: PT30S\n",
        test_config: "",
        env: "",
        note: "access/AccessModule provides DatabaseAccessSource: roles, permissions and stored groups come from the database, \
               on top of the token's. The migration creates the marlin_* tables. Grant access with AccessAdmin \
               (grantRole, grantPermission, inherit, addToRoleGroup).",
    },
    Capability {
        name: "accounts",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-accounts\")"],
        build_block: "",
        config: "marlin:\n  accounts:\n    # Access tokens can't be revoked, so keep them short; clients refresh.\n    access-token-ttl: PT15M\n    refresh-token-ttl: P30D\n    # Wrong passwords in a row before sign-in is locked, and for how long.\n    lockout-after: 5\n    lockout-for: PT15M\n    min-password-length: 8\n  sessions:\n    # Browser sessions end after this long without requests, or this long after sign-in.\n    idle-timeout: PT30M\n    absolute-timeout: PT12H\n    # none only when the frontend is on another site than the API (also set marlin.cors.credentials).\n    same-site: lax\n",
        test_config: "",
        env: "",
        note: "AccountsController (in accounts/, in the layout's controller folder) serves POST /auth/register, token sign-in (/auth/sign-in, /auth/refresh, /auth/sign-out), \
               cookie sessions for browsers (POST, GET and DELETE /auth/session) and GET /auth/me; delete the routes you don't use. \
               Access tokens are signed with JWT_SECRET, so set it in .env. Give accounts roles with Accounts.setRoles, \
               and issue API keys for services with IssuedApiKeys.issue. Sign-in and register are rate limited per client \
               address; behind a proxy, set marlin.server.trusted-proxies. For second factors, run `marlin add mfa`; \
               for one-time codes of your own, `marlin add otp`.",
    },
    Capability {
        name: "mfa",
        plugins: &[],
        // In marlin-accounts, which `marlin add accounts` added.
        dependencies: &[],
        build_block: "",
        config: "marlin:\n  accounts:\n    # The name authenticator apps show next to the account (default: app.name).\n    # second-factor.issuer: Acme\n",
        test_config: "",
        env: "",
        note: "mfa/MfaModule and MfaController (in the layout's controller folder) add second factors to accounts: authenticator \
               apps and recovery codes under /auth/me/mfa, and email and SMS codes once MfaModule has a CodeSender. Accounts \
               with one get a challenge at sign-in, finished at /auth/sign-in/second-factor (or /auth/session/second-factor), \
               and @SecondFactor(within = \"PT10M\") asks for a recent one on sensitive routes (POST /auth/step-up). TOTP \
               secrets are encrypted: run `marlin secrets set marlin.encryption.keys.k1 --generate --profile dev` (and for \
               each deployed profile).",
    },
    Capability {
        name: "otp",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-otp\")"],
        build_block: "",
        config: "marlin:\n  # One-time codes: how long they work, wrong tries allowed, and how soon a new one can be sent.\n  one-time-codes:\n    ttl: PT10M\n    max-attempts: 5\n    resend-after: PT30S\n",
        test_config: "",
        env: "",
        note: "otp/OtpModule provides OneTimeCodes: issue a code for a purpose and a subject (codes.issue(\"verify-email\", userId)), \
               send it yourself (with marlin-mail, or your SMS provider's client), and check what the user types with \
               codes.verify(...), which passes once. Codes are kept as salted hashes in marlin_one_time_codes; five wrong \
               tries end a code.",
    },
    Capability {
        name: "oauth2",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-oauth2\")"],
        build_block: "",
        config: "marlin:\n  oauth2:\n    # This API's public address. Register <base-url>/auth/oauth2/<provider>/callback as the\n    # redirect URI at each provider.\n    base-url: ${OAUTH2_BASE_URL:http://localhost:{{port}}}\n    # Where browsers land after signing in: a path on this site or a full address.\n    redirect-to: ${OAUTH2_REDIRECT_TO:/}\n    # Other addresses a sign-in may ask to land on (return_to), comma-separated, such as\n    # https://app.example.com/ or com.example.app:/oauth for a mobile app.\n    allowed-redirects: ${OAUTH2_ALLOWED_REDIRECTS:}\n    providers:\n      # A provider is on when its client-id is set. Also: microsoft (tenant: common), gitlab,\n      # and any OIDC provider by issuer-uri.\n      google:\n        client-id: ${GOOGLE_CLIENT_ID:}\n        client-secret: ${GOOGLE_CLIENT_SECRET:}\n      github:\n        client-id: ${GITHUB_CLIENT_ID:}\n        client-secret: ${GITHUB_CLIENT_SECRET:}\n",
        test_config: "",
        env: "# This API's public address; providers send users back to <it>/auth/oauth2/<provider>/callback.\nOAUTH2_BASE_URL=http://localhost:{{port}}\n# Where browsers land after signing in, and other allowed return addresses.\nOAUTH2_REDIRECT_TO=/\nOAUTH2_ALLOWED_REDIRECTS=\n# From each provider's developer console; a provider is on when its client id is set.\nGOOGLE_CLIENT_ID=\nGOOGLE_CLIENT_SECRET=\nGITHUB_CLIENT_ID=\nGITHUB_CLIENT_SECRET=\n",
        note: "oauth2/OAuth2Module and OAuth2Controller (in the layout's controller folder) serve GET /auth/oauth2/{provider} (link a sign-in button to it), the provider's callback, \
               POST /auth/oauth2/token for apps that ask for ?mode=code, and /auth/me/identities to link and unlink providers. \
               Set GOOGLE_CLIENT_ID and GOOGLE_CLIENT_SECRET (or GitHub's) in .env, and register \
               http://localhost:{{port}}/auth/oauth2/google/callback as the redirect URI. The first sign-in creates an account \
               without a password; an existing account with that email is never linked by email alone: the user signs in \
               with the password and links the provider. OAuth2ControllerTest signs in through StubOidcProvider.",
    },
    Capability {
        name: "devices",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-devices\")"],
        build_block: "",
        config: "marlin:\n  devices:\n    # Signing in on a device the account hasn't used: allow, notify (email the owner when\n    # marlin-mail is added), step-up (also ask for a second factor or an\n    # emailed code; needs `marlin add mfa`) or block.\n    # An account's first device is never new.\n    new-device: notify\n    # How long \"Remember this device\" skips the second factor.\n    trust-for: P30D\n    # How long after its first sign-in DeviceContext says a device is new.\n    new-for: P1D\n    # Devices unseen this long are deleted.\n    retention: P90D\n",
        test_config: "",
        env: "",
        note: "devices/DevicesModule and DevicesController (in the layout's controller folder) serve GET /me/devices (the account's devices, \
               the caller's marked current), PATCH and DELETE /me/devices/{id} to rename and sign out, POST /me/devices/sign-out-others \
               and POST /me/devices/current/trust (\"Remember this device\", after a second factor; with `marlin add mfa`, signing out the \
               other devices asks for one too). Sign-in records the device and \
               applies marlin.devices.new-device. Inject DeviceContext to use the caller's device in business logic. The TypeScript \
               client sends the device's key once you regenerate it (`marlin client`); other clients send a random X-Device-Id per device.",
    },
    Capability {
        name: "network",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-network\")"],
        build_block: "",
        config: "marlin:\n  network:\n    # IP database files in MaxMind's format (.mmdb), such as the free GeoLite2 ASN and City files,\n    # for the ISP and country; empty for none. Keep them out of git.\n    asn-database: ${NETWORK_ASN_DATABASE:}\n    city-database: ${NETWORK_CITY_DATABASE:}\n    tor:\n      # Downloads the Tor Project's public exit list once a day.\n      enabled: true\n    # How long after the first request from an address isNewForAccount() stays true.\n    new-for: P1D\n    # Sightings unseen this long are deleted.\n    retention: P90D\n",
        test_config: "marlin:\n  network:\n    tor:\n      enabled: false\n",
        env: "# Paths to IP database files (.mmdb), such as GeoLite2-ASN.mmdb and GeoLite2-City.mmdb; empty for none.\nNETWORK_ASN_DATABASE=\nNETWORK_CITY_DATABASE=\n",
        note: "network/NetworkModule provides Networks: inject NetworkContext to use the caller's address, ISP, country, Tor exit and \
               isNewForAccount() in business logic. For the ISP and country, download MaxMind's free GeoLite2 ASN and City files \
               (.mmdb) and set NETWORK_ASN_DATABASE and NETWORK_CITY_DATABASE in .env. Signed-in requests are recorded once per \
               account, device and address in marlin_network_sightings. Behind a proxy, set marlin.server.trusted-proxies, or every \
               caller has the proxy's address.",
    },
    Capability {
        name: "webhooks",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-webhooks\")"],
        build_block: "",
        config: "marlin:\n  webhooks:\n    # How many times a delivery is sent before it fails, and the wait between attempts.\n    attempts: 8\n    backoff: exponential 30s\n    # How long an endpoint has to answer.\n    timeout: PT10S\n    # Deliveries in a row that fail every attempt before an endpoint is turned off.\n    disable-after: 5\n    # After a secret is rotated, the old one also signs for this long.\n    rotation-overlap: P1D\n    # Deliveries older than this are deleted.\n    retention: P30D\n",
        test_config: "",
        env: "",
        note: "webhooks/WebhooksModule provides Webhooks: call webhooks.send(\"order.paid\", data) and every endpoint that receives \
               the event gets a POST signed with the Standard Webhooks headers, through the webhooks queue, retried with backoff. \
               WebhookEndpointsController (admin role) serves /webhooks/endpoints to add endpoints, rotate secrets, list deliveries \
               and redeliver. Secrets are encrypted: run `marlin secrets set marlin.encryption.keys.k1 --generate --profile dev` \
               (and for each deployed profile). Outside dev and test, endpoints need https and a public address.",
    },
    Capability {
        name: "flags",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-flags\")"],
        build_block: "",
        config: "marlin:\n  flags:\n    # Feature flags fixed for this deployment. Flags that change at runtime are in the\n    # marlin_flags table: PUT /flags/{name} as an admin, or the Dev UI in dev.\n    # new-checkout:\n    #   roles: [beta]      # on for callers with the beta role,\n    #   percentage: 10     # and for 10% of accounts, the same ones every time\n    # dark-mode: true      # on for everyone\n",
        test_config: "",
        env: "",
        note: "flags/FlagsModule provides Flags: ask flags.on(\"new-checkout\") in business logic, or put @Flag(\"new-checkout\") on a route \
               or controller so it answers 404 while the flag is off for the caller. A flag is decided once per request. Flags under \
               marlin.flags are fixed for the deployment; FlagsController serves GET /flags (the caller's flags, api.flags.current() in \
               the TypeScript client) and, for admins, the rules and PUT and DELETE /flags/{name} for flags in marlin_flags.",
    },
    Capability {
        name: "chat",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-chat\")"],
        build_block: "",
        config: "marlin:\n  chat:\n    # The most characters a message's text may have.\n    max-length: 4000\n    # The most members a group may have.\n    max-members: 1000\n    # The most messages one GET /chat/sync answer holds; clients sync again for the rest.\n    sync-page: 500\n    # How long after sending a sender can edit a message, or delete it for everyone.\n    edit-window: 15m\n    attachments:\n      # The largest file a message can carry. Files go to the app's storage, under chat/.\n      max-size: 25MB\n      # The types of file messages can carry.\n      types: image/*, video/*, audio/*, application/pdf, text/plain\n    # The most messages an account may send a minute; 0 for no limit.\n    rate: 60\n    # How long messages are kept, such as 365d. Without it, they're kept.\n    # retention: 365d\n    # How often old messages and unsent files are deleted.\n    purge-every: 1h\n    # Keep message text encrypted with marlin.encryption's keys. Search is off then.\n    encrypt: false\n    # The caller's claim naming its tenant; each tenant then sees only its own conversations.\n    # tenant-claim: tenant\n    # With notifications: how long a message waits before it's pushed to a member who isn't\n    # connected, so reading it on another device first withdraws it. 0s to 10m.\n    push-delay: 3s\n",
        test_config: "",
        env: "",
        note: "chat/ChatModule provides Chat. ChatSocket at /chat takes send, delivered, read, typing and join messages and \
               sends message.sent, message.new, the ticks (message.delivered and message.read) and chat.typing, with presence \
               in each conversation's room. ChatController under /chat serves conversations, members, history, receipts and \
               GET /chat/sync, which catches up a client that was offline. Groups have one owner, any number of admins and \
               members. Messages can reply, mention, carry files, be edited and deleted, and get reactions. Decide in \
               ChatController who may talk to whom. `marlin ts-client` types both: api.chat and \
               api.sockets.chat. With `marlin add notifications`, chat/ChatNotices tells members who aren't connected \
               about new messages and mentions. With `marlin add admin`, chat/ChatReportsAdmin puts reported messages in \
               the admin at /admin, where moderators dismiss them or delete the message for everyone.",
    },
    Capability {
        name: "admin",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-admin\")"],
        build_block: "",
        config: "marlin:\n  admin:\n    # The admin at /admin is off until this is true: every /admin route answers 404 until then.\n    enabled: ${ADMIN_ENABLED:false}\n    # Where the admin's sign-in form posts email and password, for a session cookie. With\n    # marlin add accounts, that's /auth/session.\n    sign-in: /auth/session\n",
        test_config: "marlin:\n  admin:\n    enabled: true\n",
        env: "# true to serve the admin at /admin.\nADMIN_ENABLED=true\n",
        note: "Run `marlin g admin Order` for a screen of a @Table record: it writes OrderAdmin beside the module that provides \
               Order's repository and lists it in that module's controllers. Staff with the role on it (@Roles(\"admin\")) \
               see the list, search, filters and each row at /admin, read through the repository, so tenants and soft \
               deletes apply. @Encrypt values show as ******, @Mask values masked unless the caller has the permission. \
               Staff sign in with a session cookie from marlin.admin.sign-in (`marlin add accounts` serves /auth/session). \
               The JSON API is /admin/api/<table>. In an app with chat, chat/ChatReportsAdmin adds \"Chat reports\": \
               reported messages, dismissed or deleted for everyone with a reason.",
    },
    Capability {
        name: "notifications",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-notifications\")"],
        build_block: "",
        config: "marlin:\n  notifications:\n    # The language notifications are written in, for Notifiable.content(locale).\n    locale: en\n    # The queue each channel and digest is sent on, with retries, when the app has marlin-queue.\n    queue: notifications\n    # The most of one type an account gets on one channel in an hour, so a bug can't send a thousand pushes. 0: no limit.\n    rate:\n      per-hour: 100\n",
        test_config: "marlin:\n  notifications:\n    # Kept in the inbox and recorded per channel (notifications.recorded()), not sent.\n    record-only: true\n",
        env: "",
        note: "notifications/NotificationsModule provides Notifications: call notifications.notify(accountId, record) with a \
               @Notification record, such as notifications/Announcement. It's kept in the account's inbox and sent on the \
               type's channels after the transaction commits: push with `marlin add firebase`, email with `marlin add mail`, \
               retried with `marlin add queue` (if you add one later, also add .push(push), .mailer(mailer) or \
               .queues(queues) to the builder in NotificationsModule). Accounts turn channels off per type, and set \
               quiet hours, a snooze and mutes by key. NotificationsController under /notifications serves the inbox, \
               GET /notifications/live (server-sent events with the unread count) and the settings. Tests record what each \
               channel would send: notifications.recorded().sent(Announcement.class). In an app with chat, \
               chat/ChatNotices sends chat.message and chat.mention to members who aren't connected.",
    },
    Capability {
        name: "firebase",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-firebase\")"],
        build_block: "",
        config: "marlin:\n  firebase:\n    # The Firebase project, from the Firebase console's project settings.\n    project-id: ${FIREBASE_PROJECT_ID:}\n    # The project number, for App Check.\n    project-number: ${FIREBASE_PROJECT_NUMBER:}\n    # A service account key's JSON, or the path to its file, for what calls Google, such as\n    # limited-use App Check tokens, push, custom tokens and users. Empty on Google Cloud,\n    # which has its own.\n    credentials: ${FIREBASE_CREDENTIALS:}\n    # Set by `firebase emulators:start`: the Auth emulator's unsigned tokens are accepted, in\n    # the dev and test profiles only.\n    auth-emulator-host: ${FIREBASE_AUTH_EMULATOR_HOST:}\n    auth:\n      # Also sign in with this session cookie, for server-rendered pages. Firebase Hosting\n      # passes only __session to the backend.\n      # session-cookie: __session\n      # The custom claims with roles and permissions; a dotted name reads a nested claim.\n      roles-claim: roles\n      permissions-claim: permissions\n      # Also ask Firebase whether the user was disabled or their tokens revoked (remembered\n      # for a minute). Needs the credentials.\n      check-revoked: false\n    push:\n      # How many devices one push.sendToAccount(...) sends to at once.\n      concurrency: 16\n",
        test_config: "marlin:\n  firebase:\n    project-id: demo-test\n    project-number: \"1\"\n",
        env: "# From the Firebase console's project settings.\nFIREBASE_PROJECT_ID=\nFIREBASE_PROJECT_NUMBER=\n# A service account key's JSON or file path (Service accounts, Generate new private key). Keep it out of git.\nFIREBASE_CREDENTIALS=\n",
        note: "firebase/FirebaseModule provides FirebaseAuthenticator: callers sign in with the ID token from the Firebase \
               client SDK's getIdToken(), sent as Authorization: Bearer, checked against Google's keys with no credentials. \
               FirebaseUser.of(principal) reads the uid, email and sign-in provider, and custom claims give roles. Put \
               @UseGuards(AppCheck.class) on routes only the genuine app may call (the X-Firebase-AppCheck header), and \
               @UseGuards(LimitedUseAppCheck.class) where a token works once. Set FIREBASE_PROJECT_ID and \
               FIREBASE_PROJECT_NUMBER in .env. Tests sign in with FakeFirebase, which never calls Google. With a database, \
               firebase/PushModule provides Push: clients register their FCM token at POST /me/push-tokens, and \
               push.sendToAccount(accountId, message) reaches each of the account's devices (queueToAccount with \
               `marlin add queue`, retried when FCM is busy). Sending needs FIREBASE_CREDENTIALS, or Google Cloud's own. \
               Inject FirebaseAuth for custom tokens, session cookies and users: disable, revoke sessions, set claims; \
               RoleClaims.mirror(firebaseAuth.users()) on DatabaseAccessSource copies granted roles into claims.",
    },
    Capability {
        name: "money",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-money\")"],
        build_block: "",
        config: "marlin:\n  money:\n    # decimal-string sends {\"amount\": \"1250.00\", \"currency\": \"NGN\"}; minor-units sends\n    # {\"amount\": 125000, \"currency\": \"NGN\"}, as payment providers do. One setting for the whole app.\n    json: decimal-string\n    # Currencies ISO 4217 doesn't have, such as points or a stablecoin:\n    # currencies:\n    #   USDT: { scale: 6, name: Tether USD }\n",
        test_config: "",
        env: "",
        note: "Use dev.blackmarlin.money.Money for amounts: Money.of(\"1250.00\", Currency.of(\"NGN\")), Money.ofMinor(125_000, ngn) \
               for a payment provider's kobo or cents. Amounts of two currencies don't mix, and anything that makes more decimals \
               than the currency has takes a RoundingMode; split(3) and allocate(70, 30) never lose a minor unit. In JSON the amount \
               is a string. In request bodies, @Positive, @MinMoney(\"0.01\"), @Currencies({\"NGN\", \"USD\"}) and \
               @InCurrency(\"NGN\") check it. In a @Table record, @InCurrency(\"NGN\") Money is one numeric column and a Currency \
               its code; field lists take total:money(NGN) and currency.",
    },
    Capability {
        name: "audit",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-audit\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Put @Audited on a @Table record, or on a package-info.java for every table under it, and each insert, update \
               and delete writes an entry to marlin_audit_log in the same statement: who, when, the tenant, the request id, \
               the row and the action. @Audited(level = Audited.Level.ADVANCED) adds each column's value before and after; \
               @Encrypt and @NotAudited columns are recorded as \"changed\". Or audit tables per environment in config: \
               marlin.audit.tables: [orders] (or all), with marlin.audit.level. audit/AuditModule provides AuditLog: \
               auditLog.ofRow(\"payments\", id, PageRequest.of(0, 20)) reads a row's history, and \
               auditLog.record(\"order.refunded\", \"orders\", id, Map.of(...)) writes an entry of your own. \
               AuditContext.because(\"support ticket 4411\") gives the request's entries a reason.",
    },
    Capability {
        name: "gateway",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-gateway\")"],
        build_block: "",
        config: "marlin:\n  gateway:\n    # Each route: which requests it takes, who may send them, and where they go. A route without\n    # access stops the app at startup.\n    # routes:\n    #   orders:\n    #     path: /api/orders/**        # ** takes the rest of the path\n    #     to: orders                  # a service name (marlin.discovery.services) or a URL\n    #     strip-prefix: 1             # /api/orders/7 goes to the service as /orders/7\n    #     access: authenticated       # public | authenticated | { roles: [...] } | { permissions: [...] }\n    #     timeout: 30s\n    # Largest request body a route passes on, separate from the app's own routes' limit.\n    max-body-size: 100MB\n",
        test_config: "",
        env: "",
        note: "This app is now a gateway: list routes under marlin.gateway.routes in application.yml, each with a path, a `to` \
               (a service name or a URL) and an access rule, and requests to them go to that service with bodies streamed both \
               ways. Callers are checked with the app's authenticators: for routes that aren't public, run `marlin add security`. \
               For logic of your own, a provider that implements GatewayFilter runs before the request goes on.",
    },
    Capability {
        name: "redis",
        plugins: &[],
        dependencies: &[
            "implementation(\"dev.blackmarlin:marlin-redis\")",
            "testImplementation(\"dev.blackmarlin:marlin-testcontainers\")",
        ],
        build_block: "",
        config: "marlin:\n  redis:\n    url: ${REDIS_URL:redis://localhost:6379}\n    # Set here rather than in the URL, so a reload can rotate it without a restart.\n    password: ${REDIS_PASSWORD:}\n    # Starts every key and channel, so apps can share a Redis.\n    prefix: \"{{name}}:\"\n",
        test_config: "",
        env: "# redis://host:6379[/db], or rediss:// for TLS.\nREDIS_URL=redis://localhost:6379\n# Empty for a Redis without a password.\nREDIS_PASSWORD=\n",
        note: "redis/RedisModule provides Redis: @Idempotent responses, @RateLimit counts and cache invalidations are now shared by every instance, \
               and /health/ready checks Redis. Inject Redis for your own keys. To keep browser sessions in Redis, \
               build Sessions with new RedisSessionStore(redis) in AccountsModule. Tests start Redis in Docker.",
    },
    Capability {
        name: "cache",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-cache\")"],
        build_block: "",
        config: "marlin:\n  cache:\n    # memory keeps entries in each instance; redis shares them (run `marlin add redis`).\n    store: memory\n    # How long an entry lives when @Cached doesn't say.\n    ttl: PT10M\n    # Per cache, in each instance's memory; the least recently read go first.\n    max-entries: 10000\n",
        test_config: "",
        env: "",
        note: "Put @Cached(\"products\") on a public method of a provider to keep its result, and @CacheEvict(value = \"products\", key = \"id\") \
               on the methods that change it; evictions wait for the transaction to commit and reach every instance. Keys are the \
               method's parameters and the current tenant. Tune one cache under marlin.caches.<name> (ttl, store, enabled).",
    },
    Capability {
        name: "http-client",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-client\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Run `marlin g client <name>` for an @HttpClient interface with its settings under marlin.clients.<name> and a test, \
               or build one by hand with Http.builder(). Calls that are safe to repeat are retried; failures throw HttpCallException \
               and answer 502 when uncaught. Test with StubServer from marlin-testing.",
    },
    Capability {
        name: "consul",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-consul\")"],
        build_block: "",
        config: "marlin:\n  consul:\n    # The Consul agent. When set, the app registers in it as app.name, and clients with\n    # marlin.clients.<name>.service find that service's healthy instances there. Empty: off.\n    url: ${CONSUL_URL:}\n    token: ${CONSUL_TOKEN:}\n    # The address other services reach this app at, such as the pod IP. Empty: this machine's.\n    address: ${CONSUL_SERVICE_ADDRESS:}\n",
        test_config: "",
        env: "# The Consul agent, such as http://localhost:8500 after `docker compose up -d consul`. Empty: off.\nCONSUL_URL=\n# Empty for a Consul without ACLs.\nCONSUL_TOKEN=\n# The address other services reach this app at. Empty: this machine's.\nCONSUL_SERVICE_ADDRESS=\n",
        note: "With CONSUL_URL set, the app registers in Consul once it listens (Consul checks /health/ready) and leaves \
               as shutdown starts. Clients find services there: set marlin.clients.<name>.service: <name> instead of a url. \
               Tests don't register. `marlin add docker` adds a Consul container to compose.yaml.",
    },
    Capability {
        name: "scheduler",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-scheduler\")"],
        build_block: "",
        config: "marlin:\n  scheduler:\n    # The time zone of @Cron and calendar @Every jobs that don't name one.\n    zone: UTC\n",
        test_config: "",
        env: "",
        note: "Put @Cron(\"0 0 3 * * *\") or @Every(\"5m\") on a public method of a provider; stack several on one method \
               to run it at each of them, use @Every(value = \"1d\", at = \"09:00\") for a time of day, and \
               @Every(value = \"3mo\", on = \"last\", at = \"18:00\") for days of the week, month or year. Jobs are off \
               in the test profile, and the Dev UI lists them with their next runs and a Run now button.",
    },
    Capability {
        name: "events",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-events\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Inject AppEvents and emit records, such as appEvents.emit(new OrderPlaced(order.id())); put @OnEvent on a public \
               method of a provider that takes the event (or a sealed interface over several) to run it. Listeners run during \
               emit, in its transaction; @OnEvent(when = OnEvent.When.AFTER_COMMIT) waits for the commit and skips rollbacks, and \
               async = true runs on a virtual thread. Events stay in this app and aren't stored: work that must happen goes \
               into a queue job or Kafka's outbox.",
    },
    Capability {
        name: "locks",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-locks\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Inject Locks where work must run on one instance at a time: locks.tryRun(\"rebuild-index\", Duration.ofMinutes(5), \
               () -> ...) runs it here unless another instance is, and try (Lock lock = locks.acquire(\"order:\" + id, \
               Duration.ofSeconds(30), Duration.ofSeconds(10))) waits for it (409 when it doesn't come). A held lock is \
               renewed until closed; pass lock.token() to what you write so a late write from an old holder can be refused. \
               @Leader(\"feature:name\") on a provider method runs it on one instance at a time.",
    },
    Capability {
        name: "queue",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-queue\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Add jobs with queues.of(\"emails\", Email.class).add(new Email(...)), and run them with @Worker(\"emails\") on a public \
               method of a provider that takes the Email. Failed jobs retry with backoff; set marlin.queues.<name>.attempts, \
               backoff and concurrency per queue. The Dev UI lists queues and failed jobs.",
    },
    Capability {
        name: "kafka",
        plugins: &[],
        dependencies: &[
            "implementation(\"dev.blackmarlin:marlin-kafka\")",
            "testImplementation(\"dev.blackmarlin:marlin-testcontainers\")",
        ],
        build_block: "",
        config: "marlin:\n  kafka:\n    # The brokers, host:port separated by commas.\n    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:localhost:9092}\n    # Settings for the Kafka clients, passed as they are, such as SASL and TLS:\n    # properties:\n    #   security.protocol: SASL_SSL\n",
        test_config: "",
        env: "# The Kafka brokers, host:port separated by commas.\nKAFKA_BOOTSTRAP_SERVERS=localhost:9092\n",
        note: "kafka/KafkaModule provides Events. Write an event with `marlin g event order-placed` (an @Event record that names its \
               topic) and publish it with events.publish(new OrderPlaced(...)); consume it with `marlin g consumer billing --event \
               OrderPlaced`, a @Consumer method the build checks. Failing events retry, then go to <topic>.dlt. The dev and test \
               profiles create missing topics; elsewhere, create them first. Tests start Kafka in Docker, or use TestEvents.",
    },
    Capability {
        name: "grpc",
        plugins: &["id(\"com.google.protobuf\") version \"0.10.1\""],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-grpc\")"],
        build_block: "// gRPC: protoc turns the .proto files in src/main/proto into Java at build time: the messages and a\n\
                      // <Service>Grpc class that @GrpcService names, so the build checks your services against the .proto.\n\
                      protobuf {\n    protoc {\n        artifact = \"com.google.protobuf:protoc:4.36.0\"\n    }\n    plugins {\n        \
                      create(\"grpc\") {\n            artifact = \"io.grpc:protoc-gen-grpc-java:1.73.0\"\n        }\n    }\n    \
                      generateProtoTasks {\n        all().configureEach {\n            plugins {\n                \
                      // Java 25 has no javax.annotation.Generated, so leave it off the generated classes.\n                \
                      create(\"grpc\") {\n                    option(\"@generated=omit\")\n                }\n            }\n        }\n    }\n}\n",
        config: "",
        test_config: "",
        env: "",
        note: "Write a service with `marlin g grpc greeter`: a .proto file in src/main/proto, and a @GrpcService class with a plain \
               method per rpc that the build checks against it. List the class in a module's controllers, like a controller; \
               rpcs are denied until marked @Public, @Authenticated, @Roles or @Permission. gRPC is served on the app's port next \
               to HTTP; set marlin.grpc.port for a port of its own. Tests call rpcs with app.grpc(GreeterGrpc::newBlockingStub).",
    },
    Capability {
        name: "websockets",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-sockets\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Write a @Socket(\"/chat\") class with an access rule and list it in a module's controllers: @OnOpen, \
               @OnMessage(\"say\") for {\"type\": \"say\", \"data\": {...}} messages, and @OnClose. Inject Sockets to send \
               to rooms, such as sockets.to(\"room:lobby\").send(\"said\", data). Browsers that sign in with a token connect \
               with ?ticket= from POST /_marlin/socket-ticket. Tests connect with client.socket(\"/chat\").",
    },
    Capability {
        name: "storage",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-storage\")"],
        build_block: "",
        config: "marlin:\n  storage:\n    files:\n      # local (a folder on disk), s3 (AWS S3 or an S3-compatible service) or memory.\n      type: ${STORAGE_TYPE:local}\n      # For local: the folder, relative to where the app runs.\n      root: ${STORAGE_ROOT:storage/files}\n      # Signs the download and upload links of local files: at least 32 random characters.\n      signing-key: ${STORAGE_SIGNING_KEY:}\n      # For s3. Set endpoint only for services other than AWS, such as https://<account>.r2.cloudflarestorage.com.\n      bucket: ${STORAGE_BUCKET:}\n      region: ${STORAGE_REGION:}\n      endpoint: ${STORAGE_ENDPOINT:}\n      # Empty uses AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY.\n      access-key: ${STORAGE_ACCESS_KEY:}\n      secret-key: ${STORAGE_SECRET_KEY:}\n",
        test_config: "marlin:\n  storage:\n    files:\n      # Tests keep files in memory. For type s3, marlin-testcontainers starts an S3 server in Docker.\n      type: memory\n      signing-key: test-only-signing-key-not-for-production-0123\n",
        env: "# Where files go: local (storage/files), s3 or memory.\nSTORAGE_TYPE=local\n# Signs links to local files: at least 32 random characters.\nSTORAGE_SIGNING_KEY=\n# For STORAGE_TYPE=s3 (region and keys default to AWS_REGION, AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY):\nSTORAGE_BUCKET=\nSTORAGE_REGION=\nSTORAGE_ENDPOINT=\nSTORAGE_ACCESS_KEY=\nSTORAGE_SECRET_KEY=\n",
        note: "storage/StorageModule provides Storage. Files go in storage/files (git-ignored) until you set STORAGE_TYPE=s3 and \
               STORAGE_BUCKET. Store an upload with storage.put(Keys.unique(\"avatars\", upload.extension()), upload), and serve \
               a file by returning storage.download(key) from a route. Set STORAGE_SIGNING_KEY for storage.url(key, ttl) links. \
               With several instances or in containers, use s3. Tests keep files in memory.",
    },
    Capability {
        name: "template",
        plugins: &["id(\"gg.jte.gradle\") version \"3.2.5\""],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-template\")", "implementation(\"gg.jte:jte:3.2.5\")"],
        build_block: "// jte: templates in src/main/jte become Java at build time, so a mistake in one fails the build.\njte {\n    generate()\n    contentType = gg.jte.ContentType.Html\n}\n",
        config: "marlin:\n  template:\n    # jte: typed .jte templates in src/main/jte, compiled with the app. The dev profile reads them\n    # from the folder on each render.\n    engine: jte\n",
        test_config: "",
        env: "",
        note: "template/TemplateModule provides Templates. Return View.of(\"welcome\").with(\"name\", name) from a route to answer \
               with src/main/jte/welcome.jte in layout.jte; in `marlin dev` a refresh shows template edits. Each template's \
               @param lines declare what it takes, and a mistake fails the build. Output is HTML-escaped; with cookie sessions, \
               forms add <input type=\"hidden\" name=\"_csrf\" value=\"${csrfToken}\"> (declare @param String csrfToken).",
    },
    Capability {
        name: "handlebars",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-template\")", "implementation(\"com.github.jknack:handlebars:4.6.1\")"],
        build_block: "",
        config: "marlin:\n  template:\n    # Handlebars: .hbs templates in src/main/resources/templates. The dev profile reads them from\n    # the folder on each render.\n    engine: handlebars\n",
        test_config: "",
        env: "",
        note: "template/TemplateModule provides Templates. Return View.of(\"welcome\").with(\"name\", name) from a route to answer \
               with src/main/resources/templates/welcome.hbs in layout.hbs; in `marlin dev` a refresh shows template edits. \
               {{name}} is HTML-escaped and {{{name}}} isn't. With cookie sessions, forms add \
               <input type=\"hidden\" name=\"_csrf\" value=\"{{csrfToken}}\">.",
    },
    Capability {
        name: "mail",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-mail\")"],
        build_block: "",
        config: "marlin:\n  mail:\n    # The sender of emails that don't set one, such as \"Acme <hello@acme.com>\".\n    from: ${MAIL_FROM:hello@example.com}\n    smtp:\n      # Your provider's SMTP server. Left empty, the dev and test profiles keep emails in memory\n      # (see them in the Dev UI) and other profiles fail to start.\n      host: ${SMTP_HOST:}\n      port: ${SMTP_PORT:587}\n      username: ${SMTP_USERNAME:}\n      password: ${SMTP_PASSWORD:}\n      # starttls (port 587), tls (port 465) or none (a server on your machine, such as Mailpit).\n      security: ${SMTP_SECURITY:starttls}\n",
        test_config: "marlin:\n  mail:\n    # Tests keep emails in memory and read them with mailer.memory().\n    transport: memory\n    from: test@example.com\n",
        env: "# The default sender, such as Acme <hello@acme.com>.\nMAIL_FROM=hello@example.com\n# Your provider's SMTP server; empty keeps emails in memory in dev (see the Dev UI).\nSMTP_HOST=\nSMTP_PORT=587\nSMTP_USERNAME=\nSMTP_PASSWORD=\n# starttls (587), tls (465) or none (local servers only)\nSMTP_SECURITY=starttls\n",
        note: "mail/MailModule provides Mailer. Send with mailer.send(Email.to(user.email()).subject(\"...\").text(\"...\")), \
               or mailer.queue(...) to send after the transaction commits, with retries. In dev, without SMTP_HOST, emails \
               are kept and shown in the Dev UI (/_marlin#mail); tests read them with mailer.memory(). Set MAIL_FROM and \
               SMTP_HOST, SMTP_USERNAME and SMTP_PASSWORD from your provider (SES, SendGrid, Postmark, Resend, Mailgun...) \
               in production.",
    },
    Capability {
        name: "secrets",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-secrets\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Keep secrets in git, encrypted: `marlin secrets init --profile prod` makes the prod key (saved in \
               .marlin/keys/prod.key, which git ignores) and src/main/resources/secrets-prod.yml, then \
               `marlin secrets set payments.api-key --profile prod` encrypts a value into it. Give the deployment the \
               private key as MARLIN_SECRETS_KEY. Read secrets as Secret components of @Config records.",
    },
    Capability {
        name: "cors",
        plugins: &[],
        dependencies: &[],
        build_block: "",
        config: "marlin:\n  cors:\n    # Origins whose pages may call the API from a browser, comma-separated, such as\n    # https://app.example.com or https://*.preview.example.com. Empty turns CORS off.\n    origins: ${CORS_ORIGINS:}\n    # true to let those pages send cookies (session sign-in from another origin).\n    credentials: ${CORS_CREDENTIALS:false}\n",
        test_config: "",
        env: "# Origins whose pages may call the API from a browser, comma-separated.\nCORS_ORIGINS=http://localhost:5173,http://localhost:3000\nCORS_CREDENTIALS=false\n",
        note: "Set CORS_ORIGINS in .env and in production; preflight requests are answered before access checks. \
               Origins are written as browsers send them: https://app.example.com, no path or trailing slash.",
    },
    Capability {
        name: "openapi",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-openapi\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "The dev profile serves /openapi.json and Swagger UI at /docs. Enable elsewhere with marlin.openapi.ui: true.",
    },
    Capability {
        name: "ai",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-ai\")"],
        build_block: "",
        config: "ai:\n  anthropic:\n    api-key: ${ANTHROPIC_API_KEY:}\n    model: ${ANTHROPIC_MODEL:}\n",
        // Tests replace ChatModel with FakeChatModel; these only let AiModule start.
        test_config: "ai:\n  anthropic:\n    api-key: test-only-not-a-key\n    model: test-only-model\n",
        env: "ANTHROPIC_API_KEY=\n# A current model name from Anthropic's docs.\nANTHROPIC_MODEL=\n",
        note: "ai/AiModule provides ChatModel: set ANTHROPIC_API_KEY and ANTHROPIC_MODEL in .env before the app starts. \
               Build agents with Agent.builder(); serve tools to other agents with McpServer, which needs a signed-in \
               caller like any route. In tests, override ChatModel with FakeChatModel.",
    },
    Capability {
        name: "dev-ui",
        plugins: &[],
        dependencies: &["runtimeOnly(\"dev.blackmarlin:marlin-dev\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "The Dev UI is at /_marlin in the dev profile.",
    },
    Capability {
        name: "ops",
        plugins: &[],
        dependencies: &["implementation(\"dev.blackmarlin:marlin-ops\")"],
        build_block: "",
        config: "marlin:\n  ops:\n    # The ops view at /_marlin/ops, Prometheus metrics at /_marlin/ops/metrics, profiles and thread dumps.\n    enabled: true\n    # For Prometheus and scripts: Authorization: Bearer <token>, at least 24 characters. Signed-in\n    # users need the ops:view permission instead (ops:act to record profiles and take thread dumps).\n    token: ${MARLIN_OPS_TOKEN:}\n    otlp:\n      # An OpenTelemetry Collector's OTLP/HTTP address, such as http://otel-collector:4318, to push\n      # metrics to every minute. Empty: no push. A hosted backend's API key goes in headers.<name>.\n      endpoint: ${OTLP_ENDPOINT:}\n",
        test_config: "marlin:\n  ops:\n    token: test-only-ops-token-0123456789abcdef\n",
        env: "# Bearer token for /_marlin/ops and its metrics, at least 24 random characters.\nMARLIN_OPS_TOKEN=\n# An OpenTelemetry Collector to push metrics to, such as http://localhost:4318.\nOTLP_ENDPOINT=\n",
        note: "The ops view is at /_marlin/ops: requests, latency, JVM, pools, queues and caches for this instance, \
               profiles and thread dumps. Open it with the token (MARLIN_OPS_TOKEN, or marlin.ops.token in the profile's \
               encrypted secrets: `marlin secrets set marlin.ops.token --generate --profile prod`), or sign in as a user \
               with the ops:view permission (ops:act for profiles and thread dumps). Point Prometheus at /_marlin/ops/metrics \
               with the token; `marlin ops profile --url <app>` records a profile from the terminal.",
    },
    Capability {
        name: "native",
        plugins: &["id(\"org.graalvm.buildtools.native\") version \"1.1.21\""],
        // Only on the native-image classpath: what Helidon and the rest need at image build time.
        dependencies: &["nativeImageCompileOnly(\"dev.blackmarlin:marlin-native\")"],
        build_block: "",
        config: "",
        test_config: "",
        env: "",
        note: "Build with `marlin build --native` on a GraalVM JDK 25 (GRAALVM_HOME, or JAVA_HOME pointing at it); \
               the app is build/native/nativeCompile/<name>. The processor registers your records, enums and sealed \
               types for JSON. A library that reads classes by reflection may need its own metadata: see the native \
               guide.",
    },
    Capability {
        name: "format",
        plugins: &["id(\"com.diffplug.spotless\") version \"8.12.0\""],
        dependencies: &[],
        // Pinned: the formatter calls javac internals, and older versions break on new JDKs.
        build_block: "spotless {\n    java {\n        palantirJavaFormat(\"2.103.0\")\n        removeUnusedImports()\n    }\n}\n",
        config: "",
        test_config: "",
        env: "",
        note: "Run `marlin format` now to format the existing files, then review the diff: from here on `marlin build` and `marlin lint` fail on unformatted code.",
    },
];

const PLANNED: &[&str] = &["rabbitmq", "graphql", "multitenancy"];

thread_local! {
    /// Set while `marlin remove` asks what `add` would write for an app that has none of its files.
    static FRESH: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}

/// Whether `path` is there, as `add` sees it: never in fresh mode.
fn on_disk(path: &std::path::Path) -> bool {
    !FRESH.with(|f| f.get()) && path.exists()
}

/// [`find_class`], except in fresh mode, where nothing is there yet.
fn existing_class(project: &Project, class: &str) -> Option<std::path::PathBuf> {
    if FRESH.with(|f| f.get()) { None } else { find_class(project, class) }
}

fn existing_test(project: &Project, class: &str) -> Option<std::path::PathBuf> {
    if FRESH.with(|f| f.get()) { None } else { find_test(project, class) }
}

/// What `add` would write for `name` if none of its files were there yet.
fn fresh_files(project: &Project, name: &str, build: &str) -> Writes {
    FRESH.with(|f| f.set(true));
    let files = capability_files(project, name, build).map(|(w, _, _)| w).unwrap_or_default();
    FRESH.with(|f| f.set(false));
    files
}

/// Fails with the list of capabilities when `name` isn't one, before anything is changed.
pub fn check_name(name: &str) -> Result<()> {
    find(name).map(|_| ())
}

fn find(name: &str) -> Result<&'static Capability> {
    if let Some(c) = CAPABILITIES.iter().find(|c| c.name == name) {
        return Ok(c);
    }
    if PLANNED.contains(&name) {
        bail!("'{name}' is planned but not built yet. It arrives once it ships in the framework.");
    }
    let known: Vec<&str> = CAPABILITIES.iter().map(|c| c.name).collect();
    let guess = closest(name, &known).map(|c| format!(" Did you mean {c}?")).unwrap_or_default();
    bail!("unknown capability '{name}'.{guess} Available: {}; deployment files: {}.", known.join(", "),
        crate::deploy::TARGETS[..6].join(", "))
}

/// The capability a mistyped or longer name most likely meant: `mongodb` is `mongo`, `queu` is
/// `queue`, `redsi` is `redis`.
fn closest<'a>(name: &str, known: &[&'a str]) -> Option<&'a str> {
    let name = name.to_lowercase();
    let aliases = [("postgresql", "postgres"), ("pg", "postgres"), ("oauth", "oauth2"), ("auth", "security")];
    if let Some((_, to)) = aliases.iter().find(|(from, _)| *from == name) {
        return known.iter().copied().find(|k| k == to);
    }
    known
        .iter()
        .copied()
        .filter(|k| k.len() >= 3 && name.len() >= 3 && (name.starts_with(k) || k.starts_with(&name)))
        .max_by_key(|k| k.len())
        .or_else(|| {
            known
                .iter()
                .copied()
                .map(|k| (crate::config_cmd::distance(&name, k), k))
                .filter(|(d, k)| *d <= 2 && *d < k.len())
                .min_by_key(|(d, _)| *d)
                .map(|(_, k)| k)
        })
}

/// Capabilities that connect an app to a service, which `marlin add` refuses in a library.
const LIBRARY_REFUSES: [&str; 6] = ["postgres", "mongo", "redis", "kafka", "consul", "gateway"];

/// Adds a capability. Safe to run again: lines and blocks already present (tagged or added by hand)
/// are left alone, and anything a newer CLI adds to the capability is filled in.
pub fn add(project: &Project, name: &str, dry_run: bool) -> Result<Output> {
    let cap = find(name)?;
    // A connection belongs to each app: its own database, consumer group, settings and secrets.
    if project.library && LIBRARY_REFUSES.contains(&name) {
        bail!(
            "{name} is a connection each app keeps for itself (its own database or broker settings, health checks and \
             secrets), so a library can't hold it. Add it to the apps instead: `marlin add {name} --project all` at the \
             workspace's root, or `--project orders,payment` for some. Keep shared code here: records, clients and services."
        );
    }
    let build_file = project.root.join("build.gradle.kts");
    let build = std::fs::read_to_string(&build_file).context("cannot read build.gradle.kts")?;
    gateway_keeps_no_state(name, &build)?;
    if name == "access" && !build.contains("// marlin:postgres") {
        bail!("access keeps roles and permissions in the database. Run `marlin add postgres` first, then `marlin add access`.");
    }
    if name == "accounts" && !build.contains("// marlin:postgres") {
        bail!("accounts are kept in the database. Run `marlin add postgres` first, then `marlin add accounts`.");
    }
    for (this, other) in [("template", "handlebars"), ("handlebars", "template")] {
        if name == this && build.contains(&format!("// marlin:{other}")) {
            bail!("This app already renders templates with {} (`marlin add {other}`). Run `marlin remove {other}` first; an app uses one engine.",
                if other == "template" { "jte" } else { "Handlebars" });
        }
    }
    if name == "oauth2" && !build.contains("// marlin:accounts") {
        bail!("oauth2 signs users in to marlin-accounts accounts. Run `marlin add accounts` first, then `marlin add oauth2`.");
    }
    if name == "network" && !build.contains("// marlin:postgres") {
        bail!("network keeps its sightings in the database. Run `marlin add postgres` first, then `marlin add network`.");
    }
    if name == "audit" && !build.contains("// marlin:postgres") {
        bail!("audit logs are kept in the database, beside the tables they record. Run `marlin add postgres` first, then `marlin add audit`.");
    }
    if name == "flags" && !build.contains("// marlin:postgres") {
        bail!("flags that change at runtime are kept in the database. Run `marlin add postgres` first, then `marlin add flags`.");
    }
    if name == "webhooks" && !build.contains("// marlin:postgres") {
        bail!("webhooks keep endpoints and deliveries in the database. Run `marlin add postgres` first, then `marlin add webhooks`.");
    }
    if name == "webhooks" && !build.contains("// marlin:queue") {
        bail!("webhooks are delivered through the queue, with retries. Run `marlin add queue` first, then `marlin add webhooks`.");
    }
    if (name == "webhooks" || name == "flags") && !build.contains("// marlin:security") {
        bail!("{name} writes admin routes (@Roles(\"admin\")) that need a signed-in caller. Run `marlin add security` first, then `marlin add {name}`.");
    }
    if name == "chat" && !build.contains("// marlin:postgres") {
        bail!("chat keeps conversations and messages in the database. Run `marlin add postgres` first, then `marlin add chat`.");
    }
    if name == "chat" && !build.contains("// marlin:security") {
        bail!("chat needs signed-in callers: every message has a sender. Run `marlin add security` first, then `marlin add chat`.");
    }
    if name == "chat" && !build.contains("// marlin:websockets") {
        bail!("chat sends messages live over a WebSocket. Run `marlin add websockets` first, then `marlin add chat`.");
    }
    if name == "chat" && !build.contains("// marlin:storage") {
        bail!("chat keeps the files sent in messages in storage. Run `marlin add storage` first, then `marlin add chat`.");
    }
    if name == "admin" && !build.contains("// marlin:postgres") {
        bail!("the admin shows @Table records from the database. Run `marlin add postgres` first, then `marlin add admin`.");
    }
    if name == "admin" && !build.contains("// marlin:security") {
        bail!("the admin is for signed-in staff, with roles. Run `marlin add security` first, then `marlin add admin`.");
    }
    if name == "notifications" && !build.contains("// marlin:postgres") {
        bail!("notifications are kept in the database, as each account's inbox. Run `marlin add postgres` first, then `marlin add notifications`.");
    }
    if name == "notifications" && !build.contains("// marlin:security") {
        bail!("notifications go to signed-in accounts, which read their own inbox. Run `marlin add security` first, then `marlin add notifications`.");
    }
    if name == "mfa" && !build.contains("// marlin:accounts") {
        bail!("second factors protect marlin-accounts sign-in. Run `marlin add accounts` first, then `marlin add mfa`.");
    }
    if name == "otp" && !build.contains("// marlin:postgres") {
        bail!("one-time codes are kept in the database, so every instance can check them. Run `marlin add postgres` first, then `marlin add otp`.");
    }
    if name == "devices" && !build.contains("// marlin:accounts") {
        bail!("devices are the ones marlin-accounts accounts sign in on. Run `marlin add accounts` first, then `marlin add devices`.");
    }
    if name == "accounts" && !build.contains("// marlin:security") {
        bail!("accounts sign callers in with tokens that marlin-security checks. Run `marlin add security` first, then `marlin add accounts`.");
    }
    let tag = format!(" // marlin:{name}");
    let mut updated = build.clone();
    let mut kept = Vec::new();
    for (lines, marker) in [(cap.plugins, "plugins-end"), (cap.dependencies, "dependencies-end")] {
        for line in lines {
            if has_line(&updated, line) {
                kept.push(*line);
                continue;
            }
            updated = insert_before(&updated, &format!("// marlin:{marker}"), &format!("{line}{tag}")).with_context(|| {
                format!("build.gradle.kts has no `// marlin:{marker}` marker; add it as the last line of that block")
            })?;
        }
    }
    if !cap.build_block.is_empty() && !updated.contains(&format!("// marlin:{name}:start")) {
        updated = format!("{}\n// marlin:{name}:start\n{}// marlin:{name}:end\n", updated.trim_end(), cap.build_block);
    }
    let mut writes: Vec<(std::path::PathBuf, String)> = Vec::new();
    if updated != build {
        writes.push((build_file, updated));
    }

    let port = crate::run::app_port(project, Some("dev"));
    let fill = |s: &str| s.replace("{{name}}", &crate::names::snake(&project.name)).replace("{{port}}", &port);
    for (path, block) in [
        (project.resources().join("application.yml"), cap.config),
        (project.resources().join("application-dev.yml"), dev_config(name)),
        (project.resources().join("application-test.yml"), cap.test_config),
        (project.root.join(".env.example"), cap.env),
    ] {
        let text = std::fs::read_to_string(&path).unwrap_or_default();
        if block.is_empty() || text.contains(&format!("# marlin:{name}:start")) {
            continue;
        }
        let merged = if path.extension().is_some_and(|e| e == "yml") {
            merge_yaml(&text, &fill(block), name)
        } else {
            format!("{}\n\n# marlin:{name}:start\n{}# marlin:{name}:end\n", text.trim_end(), fill(block))
        };
        writes.push((path, merged));
    }

    let (files, lock_note, other_note) = capability_files(project, name, &build)?;
    writes.extend(files);
    // Templates fill imports in from several places; a new Java file gets them in order.
    for (path, text) in &mut writes {
        if path.extension().is_some_and(|e| e == "java") && !path.exists() {
            *text = crate::generate::sort_imports(text);
        }
    }
    // The app won't start with ops on and nobody able to reach it: give dev a token when it can be
    // kept encrypted, or say how.
    let ops_token = (name == "ops").then(|| ops_dev_token(project, &build));
    if let Some(OpsDevToken::Generate) = ops_token {
        writes.push((project.resources().join("secrets-dev.yml"), String::new()));
    }
    let changed: Vec<String> = writes.iter().map(|(p, _)| project.relative(p)).collect();
    // Said before writing, so the report can tell a new file from an edited one.
    let new_files: Vec<bool> = writes.iter().map(|(p, _)| !p.exists()).collect();
    if changed.is_empty() {
        return Ok(Output::new(json!({ "capability": name, "changed": [] }), format!("{name} is already added and up to date.")));
    }
    if !dry_run {
        // The files this creates are recorded, so `marlin remove` can delete them while unedited.
        let mut record = crate::added::load(project);
        for (path, text) in &writes {
            // secrets-dev.yml is written by `marlin secrets set`, below, not replaced.
            if path.file_name().is_some_and(|f| f == "secrets-dev.yml") {
                continue;
            }
            let created = !path.exists();
            let before = if created { String::new() } else { std::fs::read_to_string(path).unwrap_or_default() };
            if let Some(dir) = path.parent() {
                std::fs::create_dir_all(dir)?;
            }
            std::fs::write(path, text)?;
            if created && crate::added::recorded_kind(path) {
                record.put(project, name, path, text);
            } else if !created {
                record.follow(project, path, &before, text);
            }
        }
        record.save(project)?;
        // The AI agent guide lists the app's modules; a capability may have added one.
        crate::generate::update_agents_md(project)?;
        if let Some(OpsDevToken::Generate) = ops_token {
            crate::secrets::set(project, "marlin.ops.token", "dev", None, true)?;
        }
    }
    let mut text: String = changed
        .iter()
        .zip(&new_files)
        .map(|(c, new)| {
            let verb = match (dry_run, new) {
                (true, true) => "Would create",
                (true, false) => "Would update",
                (false, true) => "Created",
                (false, false) => "Updated",
            };
            format!("{verb} {c}\n")
        })
        .collect();
    for line in &kept {
        text.push_str(&format!("Kept {line} (already in build.gradle.kts)\n"));
    }
    text.push_str(&format!("Next: {}\n", fill(cap.note)));
    if let Some(note) = &lock_note {
        text.push_str(&format!("{note}\n"));
    }
    if let Some(note) = &other_note {
        text.push_str(&format!("{note}\n"));
    }
    if let Some(note) = ops_token.as_ref().and_then(OpsDevToken::note) {
        text.push_str(&format!("{note}\n"));
    }
    // The build checks @Table records against db/schema.json, which doesn't know the new tables yet.
    if changed.iter().any(|c| c.contains("db/migration/")) && project.root.join("db/schema.json").exists() {
        text.push_str("db/schema.json doesn't have the new migrations yet: run `marlin db sync` and commit it, or the build stops and asks you to.\n");
    }
    if name == "websockets" && build.contains("marlin-server-jdk") {
        text.push_str("marlin-sockets brings the Helidon engine, which serves WebSockets and now serves the app's HTTP routes too. \
                       Remove marlin-server-jdk from build.gradle.kts, and marlin.server.engine: jdk from the configuration if it's set.\n");
    }
    if name == "grpc" && build.contains("marlin-server-jdk") {
        text.push_str("marlin-grpc brings the Helidon engine, which serves gRPC and now serves the app's HTTP routes too. Remove \
                       marlin-server-jdk from build.gradle.kts, and marlin.server.engine: jdk from the configuration if it's set.\n");
    }
    if let Some(hint) = crate::deploy::hint_after_capability(project, name) {
        text.push_str(&format!("{hint}\n"));
    }
    if changed.iter().any(|c| c == "build.gradle.kts") {
        text.push_str("New dependencies: if your editor marks their imports red, reload its Java project (VS Code: \"Java: Reload Projects\"; IntelliJ: \"Sync Gradle Changes\").\n");
    }
    let created: Vec<&String> = changed.iter().zip(&new_files).filter(|(_, new)| **new).map(|(c, _)| c).collect();
    Ok(Output::new(json!({ "capability": name, "dryRun": dry_run, "changed": changed, "created": created, "kept": kept, "next": fill(cap.note) }), text))
}

/// The files `add` writes for `name` besides the build and config files, with its notes about the
/// lock or queue it chose, and about mail or chat's notifications.
fn capability_files(project: &Project, name: &str, build: &str) -> Result<(Writes, Option<String>, Option<String>)> {
    let mut writes: Writes = Vec::new();
    let mut lock_note = None;
    let mut other_note = None;
    // Security also needs an authenticator in the app, or protected routes would answer 401 to everyone.
    if name == "security" {
        writes.extend(auth_module(project)?);
    }
    if name == "access" {
        writes.extend(access_files(project)?);
    }
    if name == "mongo" {
        writes.extend(module_file(project, "mongo/MongoModule.java", crate::templates::MONGO_MODULE, "MongoModule", "mongo")?);
    }
    if name == "accounts" {
        writes.extend(accounts_files(project)?);
    }
    if name == "oauth2" {
        writes.extend(oauth2_files(project)?);
    }
    if name == "mfa" {
        writes.extend(mfa_files(project)?);
    }
    if name == "otp" {
        writes.extend(otp_files(project)?);
    }
    if name == "devices" {
        writes.extend(devices_files(project)?);
    }
    if name == "network" {
        writes.extend(network_files(project)?);
    }
    if name == "webhooks" {
        writes.extend(webhooks_files(project)?);
    }
    if name == "flags" {
        writes.extend(flags_files(project)?);
    }
    if name == "chat" {
        writes.extend(chat_files(project)?);
    }
    if name == "notifications" {
        let files = notifications_files(project, &build, &writes)?;
        writes.extend(files);
    }
    if name == "chat" || name == "notifications" {
        let (files, note) = chat_notices_files(project, &writes)?;
        // The ChatModule that passes ChatNotices replaces the one chat_files wrote.
        writes.retain(|(p, _)| !files.iter().any(|(f, _)| f == p));
        writes.extend(files);
        other_note = note;
    }
    if name == "chat" || name == "admin" {
        let admin = name == "admin" || build.contains("dev.blackmarlin:marlin-admin");
        let (files, note) = chat_reports_files(project, &writes, admin)?;
        // The ChatModule that lists ChatReportsAdmin replaces the one written above.
        writes.retain(|(p, _)| !files.iter().any(|(f, _)| f == p));
        writes.extend(files);
        if note.is_some() {
            other_note = note;
        }
    }
    if name == "audit" {
        writes.extend(audit_files(project)?);
    }
    if name == "firebase" {
        writes.extend(module_file(project, "firebase/FirebaseModule.java", crate::templates::FIREBASE_MODULE, "FirebaseModule",
            "firebase")?);
        if build.contains("// marlin:postgres") {
            let push = push_files(project, &build, &writes)?;
            // PushModule's AppModule replaces the one that registered FirebaseModule: it builds on it.
            let app_module = project.root_module_file();
            if push.iter().any(|(p, _)| *p == app_module) {
                writes.retain(|(p, _)| *p != app_module);
            }
            writes.extend(push);
        }
    }
    if name == "scheduler" || name == "queue" || name == "locks" {
        let backing = match name {
            "queue" => &QUEUE_BACKING,
            "locks" => &LOCKS_BACKING,
            _ => &SCHEDULER_BACKING,
        };
        let (files, note) = backed_module(project, build, backing)?;
        writes.extend(files);
        lock_note = note;
    }
    if name == "redis" {
        writes.extend(module_file(project, "redis/RedisModule.java", crate::templates::REDIS_MODULE, "RedisModule", "redis")?);
    }
    if name == "kafka" {
        let (files, note) = kafka_files(project, build)?;
        writes.extend(files);
        lock_note = note;
    }
    if name == "template" || name == "handlebars" {
        writes.extend(module_file(project, "template/TemplateModule.java", crate::templates::TEMPLATE_MODULE, "TemplateModule", "template")?);
        let (dir, files) = if name == "template" {
            (project.root.join("src/main/jte"), [("layout.jte", crate::templates::JTE_LAYOUT), ("welcome.jte", crate::templates::JTE_WELCOME)])
        } else {
            (project.resources().join("templates"), [("layout.hbs", crate::templates::HBS_LAYOUT), ("welcome.hbs", crate::templates::HBS_WELCOME)])
        };
        for (file, text) in files {
            if !on_disk(&dir.join(file)) {
                writes.push((dir.join(file), text.to_string()));
            }
        }
    }
    if name == "mail" {
        let (files, note) = mail_files(project, build)?;
        writes.extend(files);
        other_note = note;
    }
    if name == "ai" {
        writes.extend(module_file(project, "ai/AiModule.java", crate::templates::AI_MODULE, "AiModule", "ai")?);
    }
    if name == "storage" {
        writes.extend(module_file(project, "storage/StorageModule.java", crate::templates::STORAGE_MODULE, "StorageModule", "storage")?);
        // Anchored, so the app's own storage package isn't ignored too.
        let gitignore = project.root.join(".gitignore");
        let text = std::fs::read_to_string(&gitignore).unwrap_or_default();
        if !text.lines().any(|l| matches!(l.trim(), "/storage/" | "/storage" | "storage/")) {
            writes.push((gitignore, format!("{}\n\n# Files kept by local storage (marlin add storage)\n/storage/\n", text.trim_end())));
        }
    }
    Ok((writes, lock_note, other_note))
}

/// What `marlin add ops` does about a token for `marlin dev`.
enum OpsDevToken {
    /// secrets-dev.yml is ready and has none: generate one into it.
    Generate,
    /// There's a token already, or users sign in (marlin-security), so dev starts as it is.
    Fine,
    /// Neither: the note says how to add one.
    Missing,
}

impl OpsDevToken {
    fn note(&self) -> Option<&'static str> {
        match self {
            OpsDevToken::Generate => Some("Generated a dev ops token into src/main/resources/secrets-dev.yml (encrypted; \
                `marlin ops profile` reads it from there)."),
            OpsDevToken::Fine => None,
            OpsDevToken::Missing => Some("The app needs a way into the ops routes before it starts: set MARLIN_OPS_TOKEN in .env \
                (at least 24 random characters), or run `marlin secrets init --profile dev` and \
                `marlin secrets set marlin.ops.token --generate --profile dev`. Or add sign-in with `marlin add security`."),
        }
    }
}

fn ops_dev_token(project: &Project, build: &str) -> OpsDevToken {
    if crate::secrets::keys(project, "dev").iter().any(|k| k == "marlin.ops.token") {
        return OpsDevToken::Fine;
    }
    if crate::secrets::ready(project, "dev") {
        return OpsDevToken::Generate;
    }
    let env = std::fs::read_to_string(project.root.join(".env")).unwrap_or_default();
    let has_env_token = env.lines().any(|l| {
        let l = l.trim().trim_start_matches("export ");
        l.strip_prefix("MARLIN_OPS_TOKEN=").is_some_and(|v| !v.trim().trim_matches(['"', '\'']).is_empty())
    });
    if has_env_token || build.contains("// marlin:security") {
        OpsDevToken::Fine
    } else {
        OpsDevToken::Missing
    }
}

/// Puts a capability's YAML block inside the sections the file already has, so `db:` under an
/// existing `db:` (or `marlin:` under `marlin:`) never becomes a duplicate key. Only the keys the
/// file lacks are written, between `# marlin:<name>:start/end` markers at the right indent.
/// Keys a capability writes to application-dev.yml: the switches that are on by default in the dev
/// profile, written out so they can be found and turned off.
fn dev_config(name: &str) -> &'static str {
    match name {
        "dev-ui" => "marlin:\n  dev:\n    # The Dev UI at /_marlin. On in this profile; off in others unless set to true.\n    enabled: true\n    data:\n      # Its Data section: the @Table records and repositories, read from the build. No database access.\n      enabled: true\n    console:\n      # The SQL section: every table and an SQL editor, for this machine only. It never runs outside dev.\n      enabled: true\n      # true: insert, update, delete and DDL run too, and wait for you to commit or roll them back.\n      writes: false\n",
        "openapi" => "marlin:\n  openapi:\n    # /openapi.json, and Swagger UI at /docs. On in this profile; off in others unless set to true.\n    enabled: true\n    ui: true\n",
        _ => "",
    }
}

/// What a gateway refuses: every call passes through it, so it keeps no data of its own and any
/// instance can take any call (ADR 0066).
const GATEWAY_REFUSES: [&str; 3] = ["postgres", "mongo", "accounts"];

/// The same rule for capabilities asked for together, checked before any of them is added: a new
/// app's `--features` and `--db`, or `marlin add gateway postgres`.
pub fn gateway_keeps_no_state_together(names: &[String]) -> Result<()> {
    if !names.iter().any(|n| n.trim() == "gateway") {
        return Ok(());
    }
    let Some(found) = names.iter().map(|n| n.trim()).find(|n| GATEWAY_REFUSES.contains(n)) else { return Ok(()) };
    let owner = if found == "accounts" {
        "marlin g app identity --features postgres,security,accounts".to_string()
    } else {
        format!("marlin g app orders --features {found}")
    };
    bail!(
        "A gateway should keep no data of its own, so {found} can't go with it: every call passes through the gateway, \
         and any instance should be able to take any call. Make them two apps in a workspace: `{owner}` for the data, \
         and `marlin g app edge --features gateway,security --routes-to all` for the gateway."
    );
}

fn gateway_keeps_no_state(name: &str, build: &str) -> Result<()> {
    if GATEWAY_REFUSES.contains(&name) && build.contains("// marlin:gateway") {
        if name == "accounts" {
            bail!(
                "This app is a gateway, and accounts keeps users, passwords and sign-ins in a database. A gateway every call \
                 passes through should keep no data of its own, so any instance can take any call. Put accounts in an app of \
                 its own, at the workspace's root: `marlin g app identity --features postgres,security,accounts`, then \
                 `marlin add gateway --routes-to all` here writes its routes."
            );
        }
        bail!(
            "This app is a gateway, which should keep no data of its own: every call passes through it, and any instance \
             should be able to take any call. Put the data in the app that owns it, and send its paths there with \
             `marlin add gateway --routes-to <app>`."
        );
    }
    if name == "gateway" {
        if let Some(found) = GATEWAY_REFUSES.iter().find(|n| build.contains(&format!("// marlin:{n}"))) {
            bail!(
                "This app has {found}, so it keeps data of its own, and a gateway every call passes through shouldn't. Make \
                 the gateway an app of its own, at the workspace's root: `marlin g app edge --features gateway,security \
                 --routes-to all`."
            );
        }
    }
    Ok(())
}

pub(crate) fn merge_yaml(text: &str, block: &str, name: &str) -> String {
    let mut lines: Vec<String> = text.trim_end().lines().map(str::to_string).collect();
    let mut block: Vec<String> = block.lines().map(str::to_string).collect();
    let (mut from, mut to, mut indent) = (0, lines.len(), 0);
    // Descend while the block's single root key already exists in the current section.
    loop {
        let roots: Vec<&String> = block.iter().filter(|l| !l.starts_with(' ') && !l.trim().is_empty()).collect();
        let [root] = roots[..] else { break };
        let Some(key) = root.strip_suffix(':') else { break };
        let pad = " ".repeat(indent);
        let Some(at) = (from..to).find(|&i| lines[i] == format!("{pad}{key}:") || lines[i].starts_with(&format!("{pad}{key}: #"))) else {
            break;
        };
        from = at + 1;
        to = (from..to).find(|&i| is_key_at_or_above(&lines[i], indent)).unwrap_or(to);
        indent += 2;
        block = block.iter().skip(1).map(|l| l.strip_prefix("  ").unwrap_or(l).to_string()).collect();
    }
    // Blank lines, and comments indented less than this section's keys, belong to what follows,
    // such as a top-level `# marlin:postgres:start` right before `db:`.
    while to > from {
        let line = &lines[to - 1];
        let trimmed = line.trim_start();
        if trimmed.is_empty() || (trimmed.starts_with('#') && line.len() - trimmed.len() < indent) {
            to -= 1;
        } else {
            break;
        }
    }
    let pad = " ".repeat(indent);
    let mut insert = Vec::new();
    if indent == 0 && !lines.is_empty() {
        insert.push(String::new());
    }
    insert.push(format!("{pad}# marlin:{name}:start"));
    insert.extend(block.iter().map(|l| if l.is_empty() { String::new() } else { format!("{pad}{l}") }));
    insert.push(format!("{pad}# marlin:{name}:end"));
    lines.splice(to..to, insert);
    let mut out = lines.join("\n");
    out.push('\n');
    out
}

/// A non-blank, non-comment line indented `indent` spaces or less ends the section above it.
fn is_key_at_or_above(line: &str, indent: usize) -> bool {
    let trimmed = line.trim_start();
    !trimmed.is_empty() && !trimmed.starts_with('#') && line.len() - trimmed.len() <= indent
}

/// `auth/AuthModule.java` with a JwtAuthenticator, registered in AppModule's imports. Nothing when
/// it already exists, so rerunning `marlin add security` keeps the developer's edits.
fn auth_module(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let file = base.join("auth/AuthModule.java");
    if on_disk(&file) {
        return Ok(vec![]);
    }
    let source = crate::templates::fill(crate::templates::SECURITY_AUTH_MODULE, &[
        ("basePkg", project.base_package.as_str()),
        ("name", project.name.as_str()),
    ]);
    let mut writes = vec![(file, source)];
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        let fqn = format!("{}.auth.AuthModule", project.base_package);
        if let Some(updated) = crate::generate::register(&text, "imports", "AuthModule", &fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The migration with the marlin_* tables, `access/AccessModule`, and `database/DatabaseModule`
/// when no module provides a Db yet. AccessModule is registered in AppModule's imports.
fn access_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_access.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_access.sql")), crate::templates::ACCESS_MIGRATION.to_string()));
    }

    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let file = base.join("access/AccessModule.java");
    if on_disk(&file) {
        return Ok(writes);
    }
    let (db_module, db_import) = database_module(project, &mut writes);
    let source = crate::templates::fill(crate::templates::ACCESS_MODULE, &[("basePkg", project.base_package.as_str())])
        .replace("{{dbModuleImport}}\n", &db_import)
        .replace("{{dbModule}}", &db_module);
    writes.push((file, source));
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        let fqn = format!("{}.access.AccessModule", project.base_package);
        if let Some(updated) = crate::generate::register(&text, "imports", "AccessModule", &fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The migration with the marlin-accounts tables, `accounts/AccountsModule`, its controllers and
/// test, and `database/DatabaseModule` when no module provides a Db yet. AccountsModule is
/// registered in AppModule's imports. Files that exist are kept, so reruns keep edits.
fn accounts_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_accounts.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_accounts.sql")), crate::templates::ACCOUNTS_MIGRATION.to_string()));
    }
    let has_sessions = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_sessions.sql")))
        .unwrap_or(false);
    if !has_sessions {
        // After the accounts migration when both are new, so the versions stay in order.
        let version = crate::generate::next_migration_version(&migrations) + u32::from(!has_migration);
        writes.push((migrations.join(format!("V{version}__marlin_sessions.sql")), crate::templates::SESSIONS_MIGRATION.to_string()));
    }

    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "AccountsModule") {
        Some(existing) => class_fqn(&existing, "AccountsModule"),
        None => {
            // The controllers go where the layout puts controllers: accounts/controller in layer,
            // accounts/adapter/web in hexagonal, accounts/internal in modular, accounts in feature.
            let (dir, pkg) = placed(project, "accounts", Role::Controller);
            let (db_module, db_import) = database_module(project, &mut writes);
            let mut source = crate::templates::fill(crate::templates::ACCOUNTS_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            let module_pkg = format!("{}.accounts", project.base_package);
            let mut controllers = Vec::new();
            for (class, template) in [("AccountsController", crate::templates::ACCOUNTS_CONTROLLER)] {
                if pkg != module_pkg {
                    source = crate::generate::add_import(&source, &format!("{pkg}.{class}"));
                }
                if existing_class(project, class).is_none() {
                    controllers.push((dir.join(format!("{class}.java")), crate::templates::fill(template, &values).replace("{{pkg}}", &pkg)));
                }
            }
            with_dtos(project, "accounts", &pkg, crate::templates::ACCOUNTS_DTOS, controllers, &mut writes);
            if existing_test(project, "AccountsControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("AccountsControllerTest.java"),
                    crate::templates::fill(crate::templates::ACCOUNTS_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("accounts/AccountsModule.java"), source));
            format!("{module_pkg}.AccountsModule")
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "AccountsModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The migration with the marlin-devices tables, `devices/DevicesModule`, DevicesController and its
/// test. DevicesModule is registered in AppModule's imports; marlin-devices connects itself to
/// Accounts and Sessions. Files that exist are kept, so reruns keep edits.
fn devices_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_devices.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_devices.sql")), crate::templates::DEVICES_MIGRATION.to_string()));
    }
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "DevicesModule") {
        Some(existing) => class_fqn(&existing, "DevicesModule"),
        None => {
            let (dir, pkg) = placed(project, "devices", Role::Controller);
            let module_pkg = format!("{}.devices", project.base_package);
            let (db_module, db_import) = database_module(project, &mut writes);
            let mut source = crate::templates::fill(crate::templates::DEVICES_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            if pkg != module_pkg {
                source = crate::generate::add_import(&source, &format!("{pkg}.DevicesController"));
            }
            if existing_class(project, "DevicesController").is_none() {
                let mut controller = crate::templates::fill(crate::templates::DEVICES_CONTROLLER, &values).replace("{{pkg}}", &pkg);
                // Without `marlin add mfa` no one could pass @SecondFactor, so signing out the other
                // devices needs only a signed-in account; `marlin add mfa` puts it back.
                if existing_class(project, "MfaModule").is_none() {
                    controller = controller.replace(SIGN_OUT_OTHERS_WITH_SECOND_FACTOR, SIGN_OUT_OTHERS);
                }
                writes.push((dir.join("DevicesController.java"), controller));
            }
            if existing_test(project, "DevicesControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("DevicesControllerTest.java"),
                    crate::templates::fill(crate::templates::DEVICES_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("devices/DevicesModule.java"), source));
            format!("{module_pkg}.DevicesModule")
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "DevicesModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}


/// DevicesController's sign-out-others route, with and without its second-factor check.
const SIGN_OUT_OTHERS_WITH_SECOND_FACTOR: &str = "    @Post(\"/sign-out-others\")\n    @SecondFactor(within = \"PT10M\")\n";
const SIGN_OUT_OTHERS: &str = "    @Post(\"/sign-out-others\")\n";

/// Whether `migrations` has a `V<n>__<suffix>.sql`.
fn has_migration(migrations: &std::path::Path, suffix: &str) -> bool {
    std::fs::read_dir(migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with(&format!("__{suffix}.sql"))))
        .unwrap_or(false)
}

/// Writes `V<n>__<suffix>.sql` with `content` unless a migration with that suffix is there, numbered
/// after the migrations already planned in `writes` so the versions stay in order.
fn migration_once(project: &Project, suffix: &str, content: &str, writes: &mut Vec<(std::path::PathBuf, String)>) {
    let migrations = project.resources().join("db/migration");
    let exists = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with(&format!("__{suffix}.sql"))))
        .unwrap_or(false);
    let planned = writes.iter().filter(|(p, _)| p.parent() == Some(migrations.as_path())).count() as u32;
    if !exists && !writes.iter().any(|(p, _)| p.to_string_lossy().ends_with(&format!("__{suffix}.sql"))) {
        let version = crate::generate::next_migration_version(&migrations) + planned;
        writes.push((migrations.join(format!("V{version}__{suffix}.sql")), content.to_string()));
    }
}

/// `marlin add mfa` (ADR 0072): the second-factor tables (and marlin_one_time_codes when it's
/// missing), `mfa/MfaModule`, MfaController with its records, and its test. MfaModule is
/// registered in AppModule's imports; marlin-accounts connects its setup to Accounts as the app
/// starts, so AccountsModule isn't touched. Files that exist are kept, so reruns keep edits.
fn mfa_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    migration_once(project, "marlin_mfa", crate::templates::MFA_MIGRATION, &mut writes);
    migration_once(project, "marlin_one_time_codes", crate::templates::ONE_TIME_CODES_MIGRATION, &mut writes);
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "MfaModule") {
        Some(existing) => class_fqn(&existing, "MfaModule"),
        None => {
            let (dir, pkg) = placed(project, "mfa", Role::Controller);
            let module_pkg = format!("{}.mfa", project.base_package);
            let (db_module, db_import) = database_module(project, &mut writes);
            let accounts = find_class(project, "AccountsModule")
                .map(|p| class_fqn(&p, "AccountsModule"))
                .unwrap_or_else(|| format!("{}.accounts.AccountsModule", project.base_package));
            let mut source = crate::templates::fill(crate::templates::MFA_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            source = crate::generate::add_import(&source, &accounts);
            if pkg != module_pkg {
                source = crate::generate::add_import(&source, &format!("{pkg}.MfaController"));
            }
            // An app from before ADR 0072 has MfaController in accounts/ already, registered there.
            if existing_class(project, "MfaController").is_none() {
                let controller = crate::templates::fill(crate::templates::MFA_CONTROLLER, &values).replace("{{pkg}}", &pkg);
                with_dtos(project, "mfa", &pkg, crate::templates::MFA_DTOS, vec![(dir.join("MfaController.java"), controller)], &mut writes);
            } else {
                source = source.replace(", controllers = MfaController.class", "");
            }
            if existing_test(project, "MfaControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("MfaControllerTest.java"),
                    crate::templates::fill(crate::templates::MFA_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("mfa/MfaModule.java"), source));
            format!("{module_pkg}.MfaModule")
        }
    };
    // Devices added before MFA sign the other devices out without a second factor; now there is one.
    if let Some(devices) = existing_class(project, "DevicesController") {
        if let Ok(text) = std::fs::read_to_string(&devices) {
            if text.contains(SIGN_OUT_OTHERS) && !text.contains(SIGN_OUT_OTHERS_WITH_SECOND_FACTOR) && text.contains("import dev.blackmarlin.annotations.SecondFactor;") {
                writes.push((devices, text.replacen(SIGN_OUT_OTHERS, SIGN_OUT_OTHERS_WITH_SECOND_FACTOR, 1)));
            }
        }
    }
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "MfaModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// `marlin add otp` (ADR 0072): marlin_one_time_codes when it's missing and `otp/OtpModule`, which
/// provides OneTimeCodes, registered in AppModule's imports. Files that exist are kept.
fn otp_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    migration_once(project, "marlin_one_time_codes", crate::templates::ONE_TIME_CODES_MIGRATION, &mut writes);
    let module_fqn = match existing_class(project, "OtpModule") {
        Some(existing) => class_fqn(&existing, "OtpModule"),
        None => {
            let (db_module, db_import) = database_module(project, &mut writes);
            let source = crate::templates::fill(crate::templates::OTP_MODULE, &[("basePkg", project.base_package.as_str())])
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            let base = project.java_main().join(project.base_package.replace('.', "/"));
            writes.push((base.join("otp/OtpModule.java"), source));
            format!("{}.otp.OtpModule", project.base_package)
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "OtpModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The migration with the marlin_network_sightings table and `network/NetworkModule`, registered
/// in AppModule's imports. Files that exist are kept, so reruns keep edits.
fn network_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_network.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_network.sql")), crate::templates::NETWORK_MIGRATION.to_string()));
    }
    let module_fqn = match existing_class(project, "NetworkModule") {
        Some(existing) => class_fqn(&existing, "NetworkModule"),
        None => {
            let (db_module, db_import) = database_module(project, &mut writes);
            let source = crate::templates::fill(crate::templates::NETWORK_MODULE, &[("basePkg", project.base_package.as_str())])
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            let base = project.java_main().join(project.base_package.replace('.', "/"));
            writes.push((base.join("network/NetworkModule.java"), source));
            format!("{}.network.NetworkModule", project.base_package)
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "NetworkModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}


/// The migration with the marlin-webhooks tables, `webhooks/WebhooksModule`, WebhookEndpointsController
/// and its test. WebhooksModule imports the modules that provide Db and Queues, and is registered in
/// AppModule's imports.
fn webhooks_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_webhooks.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_webhooks.sql")), crate::templates::WEBHOOKS_MIGRATION.to_string()));
    }
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "WebhooksModule") {
        Some(existing) => class_fqn(&existing, "WebhooksModule"),
        None => {
            let (dir, pkg) = placed(project, "webhooks", Role::Controller);
            let module_pkg = format!("{}.webhooks", project.base_package);
            let (db_module, db_import) = database_module(project, &mut writes);
            let (queue_pkg, queue_module) = module_providing(project, "Queues.builder(")
                .unwrap_or_else(|| (format!("{}.queue", project.base_package), "QueueModule".to_string()));
            let mut imports = db_import;
            imports.push_str(&format!("import {queue_pkg}.{queue_module};\n"));
            let mut source = crate::templates::fill(crate::templates::WEBHOOKS_MODULE, &values)
                .replace("{{moduleImports}}\n", &imports)
                .replace("{{dbModule}}", &db_module)
                .replace("{{queueModule}}", &queue_module);
            if pkg != module_pkg {
                source = crate::generate::add_import(&source, &format!("{pkg}.WebhookEndpointsController"));
            }
            if existing_class(project, "WebhookEndpointsController").is_none() {
                writes.push((dir.join("WebhookEndpointsController.java"),
                    crate::templates::fill(crate::templates::WEBHOOKS_CONTROLLER, &values).replace("{{pkg}}", &pkg)));
            }
            if existing_test(project, "WebhookEndpointsControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("WebhookEndpointsControllerTest.java"),
                    crate::templates::fill(crate::templates::WEBHOOKS_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("webhooks/WebhooksModule.java"), source));
            format!("{module_pkg}.WebhooksModule")
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "WebhooksModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}


/// The migration with the marlin_flags table, `flags/FlagsModule`, FlagsController and its test.
/// FlagsModule is registered in AppModule's imports.
fn flags_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_flags.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_flags.sql")), crate::templates::FLAGS_MIGRATION.to_string()));
    }
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "FlagsModule") {
        Some(existing) => class_fqn(&existing, "FlagsModule"),
        None => {
            let (dir, pkg) = placed(project, "flags", Role::Controller);
            let module_pkg = format!("{}.flags", project.base_package);
            let (db_module, db_import) = database_module(project, &mut writes);
            let mut source = crate::templates::fill(crate::templates::FLAGS_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            if pkg != module_pkg {
                source = crate::generate::add_import(&source, &format!("{pkg}.FlagsController"));
            }
            if existing_class(project, "FlagsController").is_none() {
                writes.push((dir.join("FlagsController.java"),
                    crate::templates::fill(crate::templates::FLAGS_CONTROLLER, &values).replace("{{pkg}}", &pkg)));
            }
            if existing_test(project, "FlagsControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("FlagsControllerTest.java"),
                    crate::templates::fill(crate::templates::FLAGS_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("flags/FlagsModule.java"), source));
            format!("{module_pkg}.FlagsModule")
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "FlagsModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// Push through FCM, for an app with a database: the push tokens migration, `firebase/PushModule`
/// (with the app's Queues when it has them), PushTokensController and its test.
fn push_files(project: &Project, build: &str, pending: &Writes) -> Result<Writes> {
    let mut writes = Vec::new();
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    if on_disk(&base.join("firebase/PushModule.java")) {
        return Ok(writes);
    }
    migration_once(project, "marlin_push_tokens", crate::templates::PUSH_TOKENS_MIGRATION, &mut writes);
    let values = [("basePkg", project.base_package.as_str())];
    let (db_module, db_import) = database_module(project, &mut writes);
    let mut imports = db_import;
    let mut modules = vec![format!("{db_module}.class")];
    let mut params = vec!["Config config".to_string(), "Db db".to_string()];
    let mut calls = String::new();
    if let Some((pkg, class)) = module_providing(project, "Queues.builder(").filter(|_| build.contains("// marlin:queue")) {
        imports.push_str(&format!("import {pkg}.{class};\nimport dev.blackmarlin.queue.Queues;\n"));
        modules.push(format!("{class}.class"));
        params.push("Queues queues".into());
        calls.push_str("\n            .queues(queues)");
    }
    let module_imports = match modules.len() {
        1 => format!("imports = {}, ", modules[0]),
        _ => format!("imports = {{{}}}, ", modules.join(", ")),
    };
    let (dir, pkg) = placed(project, "firebase", Role::Controller);
    let mut source = crate::templates::fill(crate::templates::PUSH_MODULE, &values)
        .replace("{{imports}}\n", &imports)
        .replace("{{moduleImports}}", &module_imports)
        .replace("{{params}}", &params.join(", "))
        .replace("{{calls}}", &calls);
    if pkg != format!("{}.firebase", project.base_package) {
        source = crate::generate::add_import(&source, &format!("{pkg}.PushTokensController"));
    }
    source = crate::generate::sort_imports(&source);
    if existing_class(project, "PushTokensController").is_none() {
        writes.push((dir.join("PushTokensController.java"),
            crate::templates::fill(crate::templates::PUSH_TOKENS_CONTROLLER, &values).replace("{{pkg}}", &pkg)));
    }
    if existing_test(project, "PushTokensControllerTest").is_none() {
        writes.push((project.test_dir_for(&dir).join("PushTokensControllerTest.java"),
            crate::templates::fill(crate::templates::PUSH_TOKENS_TEST, &values).replace("{{pkg}}", &pkg)));
    }
    let module = base.join("firebase/PushModule.java");
    writes.push((module, source));
    let app_module = project.root_module_file();
    let current = pending.iter().rev().find(|(p, _)| *p == app_module).map(|(_, t)| t.clone())
        .or_else(|| std::fs::read_to_string(&app_module).ok());
    if let Some(text) = current {
        let fqn = format!("{}.firebase.PushModule", project.base_package);
        if let Some(updated) = crate::generate::register(&text, "imports", "PushModule", &fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The notifications tables, `notifications/NotificationsModule`, an example type, the controller
/// and its test. The module sends push, email and the queue when the app has them, and takes
/// email addresses from marlin-accounts when it's there.
fn notifications_files(project: &Project, build: &str, pending: &Writes) -> Result<Writes> {
    let mut writes = Vec::new();
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    if on_disk(&base.join("notifications/NotificationsModule.java")) {
        return Ok(writes);
    }
    migration_once(project, "marlin_notifications", crate::templates::NOTIFICATIONS_MIGRATION, &mut writes);
    let values = [("basePkg", project.base_package.as_str())];
    let (db_module, db_import) = database_module(project, &mut writes);
    let mut imports = db_import;
    let mut modules = vec![format!("{db_module}.class")];
    let mut params = vec!["Db db".to_string(), "EventChannels live".to_string(), "Config config".to_string()];
    let mut calls = String::new();
    let mut channels = Vec::new();
    if let Some((pkg, class)) = module_providing(project, "Push.builder(") {
        imports.push_str(&format!("import {pkg}.{class};\nimport dev.blackmarlin.firebase.Push;\n"));
        modules.push(format!("{class}.class"));
        params.push("Push push".into());
        calls.push_str("\n            .push(push)");
        channels.push("Channel.PUSH");
    }
    if let Some((pkg, class)) = module_providing(project, "Mailer.builder(") {
        imports.push_str(&format!("import {pkg}.{class};\nimport dev.blackmarlin.mail.Mailer;\n"));
        modules.push(format!("{class}.class"));
        params.push("Mailer mailer".into());
        calls.push_str("\n            .mailer(mailer)");
        if build.contains("// marlin:accounts") {
            imports.push_str("import dev.blackmarlin.accounts.Account;\nimport dev.blackmarlin.accounts.DatabaseAccountStore;\n");
            calls.push_str("\n            // Each account's email is the address it signs in with.\n            \
                .emails(account -> new DatabaseAccountStore(db).findById(account).map(Account::email))");
        } else {
            imports.push_str("import java.util.Optional;\n");
            calls.push_str("\n            // Where each account's email goes, such as the address saved from its token; empty skips it.\n            \
                .emails(account -> Optional.empty())");
        }
        channels.push("Channel.EMAIL");
    }
    if let Some((pkg, class)) = module_providing(project, "Queues.builder(").filter(|_| build.contains("// marlin:queue")) {
        imports.push_str(&format!("import {pkg}.{class};\nimport dev.blackmarlin.queue.Queues;\n"));
        modules.push(format!("{class}.class"));
        params.push("Queues queues".into());
        calls.push_str("\n            .queues(queues)");
    }
    let module_imports = match modules.len() {
        1 => format!("imports = {}, ", modules[0]),
        _ => format!("imports = {{{}}}, ", modules.join(", ")),
    };
    let (dir, pkg) = placed(project, "notifications", Role::Controller);
    let mut source = crate::templates::fill(crate::templates::NOTIFICATIONS_MODULE, &values)
        .replace("{{imports}}\n", &imports)
        .replace("{{moduleImports}}", &module_imports)
        .replace("{{params}}", &params.join(", "))
        .replace("{{calls}}", &calls);
    if pkg != format!("{}.notifications", project.base_package) {
        source = crate::generate::add_import(&source, &format!("{pkg}.NotificationsController"));
    }
    source = crate::generate::sort_imports(&source);
    if existing_class(project, "NotificationsController").is_none() {
        writes.push((dir.join("NotificationsController.java"),
            crate::templates::fill(crate::templates::NOTIFICATIONS_CONTROLLER, &values).replace("{{pkg}}", &pkg)));
    }
    if existing_test(project, "NotificationsControllerTest").is_none() {
        writes.push((project.test_dir_for(&dir).join("NotificationsControllerTest.java"),
            crate::templates::fill(crate::templates::NOTIFICATIONS_TEST, &values).replace("{{pkg}}", &pkg)));
    }
    if existing_class(project, "Announcement").is_none() {
        let listed = match channels.len() {
            1 => channels[0].to_string(),
            _ => format!("{{{}}}", channels.join(", ")),
        };
        writes.push((base.join("notifications/Announcement.java"),
            crate::templates::fill(crate::templates::NOTIFICATIONS_ANNOUNCEMENT, &values).replace("{{channels}}", &listed)));
    }
    writes.push((base.join("notifications/NotificationsModule.java"), source));
    let app_module = project.root_module_file();
    let current = pending.iter().rev().find(|(p, _)| *p == app_module).map(|(_, t)| t.clone())
        .or_else(|| std::fs::read_to_string(&app_module).ok());
    if let Some(text) = current {
        let fqn = format!("{}.notifications.NotificationsModule", project.base_package);
        if let Some(updated) = crate::generate::register(&text, "imports", "NotificationsModule", &fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The migration with the chat tables, `chat/ChatModule`, ChatSocket, ChatController and its test.
/// ChatModule imports the module that provides Db, and is registered in AppModule's imports.
fn chat_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    migration_once(project, "marlin_chat", crate::templates::CHAT_MIGRATION, &mut writes);
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "ChatModule") {
        Some(existing) => class_fqn(&existing, "ChatModule"),
        None => {
            let (dir, pkg) = placed(project, "chat", Role::Controller);
            let module_pkg = format!("{}.chat", project.base_package);
            let (db_module, db_import) = database_module(project, &mut writes);
            let storage_fqn = existing_class(project, "StorageModule")
                .map(|existing| class_fqn(&existing, "StorageModule"))
                .unwrap_or_else(|| format!("{}.storage.StorageModule", project.base_package));
            let mut source = crate::templates::fill(crate::templates::CHAT_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            source = crate::generate::add_import(&source, &storage_fqn);
            if pkg != module_pkg {
                source = crate::generate::add_import(&source, &format!("{pkg}.ChatController"));
                source = crate::generate::add_import(&source, &format!("{pkg}.ChatSocket"));
            }
            for (class, template) in [("ChatSocket", crate::templates::CHAT_SOCKET), ("ChatController", crate::templates::CHAT_CONTROLLER)] {
                if existing_class(project, class).is_none() {
                    writes.push((dir.join(format!("{class}.java")), crate::templates::fill(template, &values).replace("{{pkg}}", &pkg)));
                }
            }
            if existing_test(project, "ChatControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("ChatControllerTest.java"),
                    crate::templates::fill(crate::templates::CHAT_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("chat/ChatModule.java"), source));
            format!("{module_pkg}.ChatModule")
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "ChatModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

const CHAT_PROVIDER: &str = "static Chat chat(Db db, Sockets sockets, Storage storage, AppEvents events, Config config) {";
const CHAT_PROVIDER_NOTIFYING: &str =
    "static Chat chat(Db db, Sockets sockets, Storage storage, AppEvents events, Config config,\n                     Notifications notifications) {";
const CHAT_BUILT: &str = ".fromConfig(config).build();";
const CHAT_BUILT_NOTIFYING: &str = ".fromConfig(config)\n            .push(new ChatNotices(notifications)).build();";

/// When the app has chat and notifications, whichever came first: `ChatNotices` with the
/// `chat.message` and `chat.mention` types next to ChatModule, and ChatModule passing it to
/// `Chat.builder(...).push(...)` with NotificationsModule in its imports. A ChatModule the app
/// has changed is left alone, with a note saying what to add.
fn chat_notices_files(project: &Project, pending: &Writes) -> Result<(Writes, Option<String>)> {
    let mut writes = Vec::new();
    let named = |file: &str| pending.iter().rev().find(|(p, _)| p.file_name().is_some_and(|f| f == file)).cloned();
    let Some((module_path, text)) = named("ChatModule.java")
        .or_else(|| existing_class(project, "ChatModule").and_then(|p| std::fs::read_to_string(&p).ok().map(|t| (p, t))))
    else {
        return Ok((writes, None));
    };
    let Some(notifications_fqn) = named("NotificationsModule.java")
        .and_then(|(_, t)| package_of(&t))
        .map(|pkg| format!("{pkg}.NotificationsModule"))
        .or_else(|| existing_class(project, "NotificationsModule").map(|p| class_fqn(&p, "NotificationsModule")))
    else {
        return Ok((writes, None));
    };
    if text.contains("ChatNotices") {
        return Ok((writes, None));
    }
    let Some(pkg) = package_of(&text) else { return Ok((writes, None)) };
    let Some(wired) = wire_chat_notices(&text) else {
        return Ok((writes, Some(format!(
            "{} has changed, so it doesn't send notifications yet: add a Notifications parameter to its Chat provider and \
             .push(new ChatNotices(notifications)) to the builder, and NotificationsModule to its imports.",
            project.relative(&module_path)))));
    };
    let wired = crate::generate::register(&wired, "imports", "NotificationsModule", &notifications_fqn, &pkg)?.unwrap_or(wired);
    let dir = module_path.parent().map(|d| d.to_path_buf()).unwrap_or_default();
    let channels = if module_providing(project, "Push.builder(").is_some() { "Channel.PUSH" } else { "{}" };
    let values = [("basePkg", project.base_package.as_str())];
    for (class, template) in [
        ("ChatNotices", crate::templates::CHAT_NOTICES),
        ("ChatMessageNotice", crate::templates::CHAT_MESSAGE_NOTICE),
        ("ChatMention", crate::templates::CHAT_MENTION),
    ] {
        if existing_class(project, class).is_none() {
            let source = crate::templates::fill(template, &values).replace("{{pkg}}", &pkg).replace("{{channels}}", channels);
            writes.push((dir.join(format!("{class}.java")), source));
        }
    }
    writes.push((module_path, crate::generate::sort_imports(&wired)));
    Ok((writes, None))
}

/// When the app has chat and admin, whichever came first: `ChatReportsAdmin` next to ChatModule,
/// listed in its controllers, so moderators see reported messages at /admin. A ChatModule
/// without an @Module this CLI can edit is left alone, with a note saying what to add.
fn chat_reports_files(project: &Project, pending: &Writes, admin: bool) -> Result<(Writes, Option<String>)> {
    let mut writes = Vec::new();
    if !admin || existing_class(project, "ChatReportsAdmin").is_some() {
        return Ok((writes, None));
    }
    let named = |file: &str| pending.iter().rev().find(|(p, _)| p.file_name().is_some_and(|f| f == file)).cloned();
    let Some((module_path, text)) = named("ChatModule.java")
        .or_else(|| existing_class(project, "ChatModule").and_then(|p| std::fs::read_to_string(&p).ok().map(|t| (p, t))))
    else {
        return Ok((writes, None));
    };
    let Some(pkg) = package_of(&text) else { return Ok((writes, None)) };
    // None when ChatModule lists it already.
    let Ok(listed) = crate::generate::register(&text, "controllers", "ChatReportsAdmin", &format!("{pkg}.ChatReportsAdmin"), &pkg)
    else {
        return Ok((writes, Some(format!(
            "{} has no @Module this CLI can edit, so chat reports aren't in the admin yet: list ChatReportsAdmin in \
             its controllers.",
            project.relative(&module_path)))));
    };
    let dir = module_path.parent().map(|d| d.to_path_buf()).unwrap_or_default();
    let values = [("basePkg", project.base_package.as_str())];
    let source = crate::templates::fill(crate::templates::CHAT_REPORTS_ADMIN, &values).replace("{{pkg}}", &pkg);
    writes.push((dir.join("ChatReportsAdmin.java"), source));
    if let Some(listed) = listed {
        writes.push((module_path, listed));
    }
    Ok((writes, None))
}

/// ChatModule as `marlin add chat` writes it, with ChatNotices passed to the builder.
fn wire_chat_notices(text: &str) -> Option<String> {
    if text.matches(CHAT_PROVIDER).count() != 1 || text.matches(CHAT_BUILT).count() != 1 {
        return None;
    }
    let wired = text.replacen(CHAT_PROVIDER, CHAT_PROVIDER_NOTIFYING, 1).replacen(CHAT_BUILT, CHAT_BUILT_NOTIFYING, 1);
    Some(crate::generate::add_import(&wired, "dev.blackmarlin.notifications.Notifications"))
}

/// ChatModule without ChatNotices, for `marlin remove notifications`; None when it doesn't pass it
/// as `marlin add` wrote it.
fn unwire_chat_notices(text: &str, notifications_fqn: &str) -> Option<String> {
    if !text.contains(CHAT_PROVIDER_NOTIFYING) || !text.contains(CHAT_BUILT_NOTIFYING) {
        return None;
    }
    let plain = text.replacen(CHAT_PROVIDER_NOTIFYING, CHAT_PROVIDER, 1).replacen(CHAT_BUILT_NOTIFYING, CHAT_BUILT, 1)
        .replace("import dev.blackmarlin.notifications.Notifications;\n", "");
    Some(crate::generate::unregister(&plain, "imports", "NotificationsModule", notifications_fqn).unwrap_or(plain))
}

/// The package a Java source declares.
fn package_of(text: &str) -> Option<String> {
    text.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string()))
}

fn audit_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    migration_once(project, "marlin_audit_log", crate::templates::AUDIT_MIGRATION, &mut writes);
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    let module_fqn = match existing_class(project, "AuditModule") {
        Some(existing) => class_fqn(&existing, "AuditModule"),
        None => {
            let (db_module, db_import) = database_module(project, &mut writes);
            let source = crate::templates::fill(crate::templates::AUDIT_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            writes.push((base.join("audit/AuditModule.java"), source));
            format!("{}.audit.AuditModule", project.base_package)
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "AuditModule", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

fn oauth2_files(project: &Project) -> Result<Vec<(std::path::PathBuf, String)>> {
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_oauth2.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_oauth2.sql")), crate::templates::OAUTH2_MIGRATION.to_string()));
    }
    // Sign-in exchange codes and link tickets are one-time codes.
    migration_once(project, "marlin_one_time_codes", crate::templates::ONE_TIME_CODES_MIGRATION, &mut writes);
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let values = [("basePkg", project.base_package.as_str())];
    // Apps from before layouts applied to `marlin add` have it in accounts/; leave it there.
    let module_fqn = match existing_class(project, "OAuth2Module") {
        Some(existing) => class_fqn(&existing, "OAuth2Module"),
        None => {
            let (dir, pkg) = placed(project, "oauth2", Role::Controller);
            let module_pkg = format!("{}.oauth2", project.base_package);
            let (db_module, db_import) = database_module(project, &mut writes);
            let accounts = find_class(project, "AccountsModule")
                .map(|p| class_fqn(&p, "AccountsModule"))
                .unwrap_or_else(|| format!("{}.accounts.AccountsModule", project.base_package));
            let mut source = crate::templates::fill(crate::templates::OAUTH2_MODULE, &values)
                .replace("{{dbModuleImport}}\n", &db_import)
                .replace("{{dbModule}}", &db_module);
            source = crate::generate::add_import(&source, &accounts);
            if pkg != module_pkg {
                source = crate::generate::add_import(&source, &format!("{pkg}.OAuth2Controller"));
            }
            if existing_class(project, "OAuth2Controller").is_none() {
                let controller = crate::templates::fill(crate::templates::OAUTH2_CONTROLLER, &values).replace("{{pkg}}", &pkg);
                with_dtos(project, "oauth2", &pkg, crate::templates::OAUTH2_DTOS, vec![(dir.join("OAuth2Controller.java"), controller)], &mut writes);
            }
            if existing_test(project, "OAuth2ControllerTest").is_none() {
                writes.push((project.test_dir_for(&dir).join("OAuth2ControllerTest.java"),
                    crate::templates::fill(crate::templates::OAUTH2_TEST, &values).replace("{{pkg}}", &pkg)));
            }
            writes.push((base.join("oauth2/OAuth2Module.java"), source));
            format!("{module_pkg}.OAuth2Module")
        }
    };
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        if let Some(updated) = crate::generate::register(&text, "imports", "OAuth2Module", &module_fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// Writes `controllers` with the request and response records they use, each in its own file in
/// the layout's dto folder (`accounts/dto` in layer, beside the controllers in feature), imported
/// when that's another package. A record whose file is there already is kept.
fn with_dtos(project: &Project, feature: &str, controller_pkg: &str, dtos: &[(&str, &str)],
             controllers: Vec<(std::path::PathBuf, String)>, writes: &mut Writes) {
    let (dto_dir, dto_pkg) = placed(project, feature, Role::Dto);
    let mut used = std::collections::BTreeSet::new();
    for (path, mut source) in controllers {
        for (name, _) in dtos {
            if mentions(&source, name) {
                used.insert(*name);
                if dto_pkg != controller_pkg {
                    source = crate::generate::add_import(&source, &format!("{dto_pkg}.{name}"));
                }
            }
        }
        writes.push((path, source));
    }
    for (name, template) in dtos.iter().filter(|(n, _)| used.contains(n)) {
        let path = dto_dir.join(format!("{name}.java"));
        if !on_disk(&path) {
            writes.push((path, template.replace("{{pkg}}", &dto_pkg)));
        }
    }
}

/// Whether `source` names the class `name`, not just a longer name containing it.
pub(crate) fn mentions(source: &str, name: &str) -> bool {
    source.match_indices(name).any(|(i, _)| {
        let before = source[..i].chars().next_back();
        let after = source[i + name.len()..].chars().next();
        !before.is_some_and(|c| c.is_alphanumeric() || c == '_') && !after.is_some_and(|c| c.is_alphanumeric() || c == '_')
    })
}

/// Where a class with `role` goes in a capability's `feature` folder, by the project's layout:
/// the folder, and its package.
fn placed(project: &Project, feature: &str, role: Role) -> (std::path::PathBuf, String) {
    let dir = project.architecture.place(&project.java_main().join(project.base_package.replace('.', "/")).join(feature), role);
    let rel = dir.strip_prefix(project.java_main()).map(|r| r.to_string_lossy().replace(['/', '\\'], ".")).unwrap_or_default();
    (dir, rel)
}

/// A class's file anywhere under src/main/java, so a rerun, or an app laid out before, isn't
/// given a second copy.
fn find_class(project: &Project, class: &str) -> Option<std::path::PathBuf> {
    find_file(project.java_main(), &format!("{class}.java"))
}

fn find_test(project: &Project, class: &str) -> Option<std::path::PathBuf> {
    find_file(project.java_test(), &format!("{class}.java"))
}

fn find_file(root: std::path::PathBuf, name: &str) -> Option<std::path::PathBuf> {
    let mut stack = vec![root];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.file_name().is_some_and(|f| f == name) {
                return Some(path);
            }
        }
    }
    None
}

/// `com.acme.shop.accounts.AccountsModule` from the file's package line.
fn class_fqn(path: &std::path::Path, class: &str) -> String {
    let text = std::fs::read_to_string(path).unwrap_or_default();
    match text.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string())) {
        Some(pkg) => format!("{pkg}.{class}"),
        None => class.to_string(),
    }
}

type Writes = Vec<(std::path::PathBuf, String)>;

/// A module whose provider is backed by Redis or Postgres, whichever the app has, such as the
/// scheduler's lock or the queue's store.
struct Backing {
    /// Package under the base package, and the module class: `scheduler`, `SchedulerModule`.
    package: &'static str,
    class: &'static str,
    redis_template: &'static str,
    db_template: &'static str,
    /// Written when the app has neither; without it, nothing is written.
    memory_template: Option<&'static str>,
    /// The MongoDB variant, for an app on MongoDB without Postgres; it imports MongoModule.
    mongo: Option<(&'static str, &'static str)>,
    /// Prefer the database (Postgres, then MongoDB) over Redis, as locks do.
    database_first: bool,
    /// The migration's name suffix and SQL, for the Postgres variant.
    migration: (&'static str, &'static str),
    /// Migrations added since, written after `migration` for a new table and on their own when an
    /// app with an older table runs `marlin add` again.
    upgrades: &'static [(&'static str, &'static str)],
    redis_note: &'static str,
    db_note: &'static str,
    none_note: &'static str,
}

const SCHEDULER_BACKING: Backing = Backing {
    package: "scheduler",
    class: "SchedulerModule",
    redis_template: crate::templates::SCHEDULER_REDIS_MODULE,
    db_template: crate::templates::SCHEDULER_DATABASE_MODULE,
    memory_template: None,
    mongo: None,
    database_first: false,
    migration: ("marlin_scheduler", crate::templates::SCHEDULER_MIGRATION),
    upgrades: &[],
    redis_note: "scheduler/SchedulerModule provides a RedisJobLock, so each run happens on one instance.",
    db_note: "scheduler/SchedulerModule provides a DatabaseJobLock (table marlin_job_runs), so each run happens on one instance.",
    none_note: "No lock: with several instances, each one runs every job. Run `marlin add redis` or `marlin add postgres`, \
        then `marlin add scheduler` again to add one.",
};

const QUEUE_BACKING: Backing = Backing {
    package: "queue",
    class: "QueueModule",
    redis_template: crate::templates::QUEUE_REDIS_MODULE,
    db_template: crate::templates::QUEUE_DATABASE_MODULE,
    memory_template: Some(crate::templates::QUEUE_MEMORY_MODULE),
    mongo: None,
    database_first: false,
    migration: ("marlin_queue", crate::templates::QUEUE_MIGRATION),
    upgrades: &[("marlin_queue_trace", crate::templates::QUEUE_TRACE_MIGRATION)],
    redis_note: "queue/QueueModule provides Queues with jobs in Redis. Import QueueModule in the modules that add jobs.",
    db_note: "queue/QueueModule provides Queues with jobs in Postgres (table marlin_queue_jobs): a job added in a transaction \
        is queued only if it commits. Import QueueModule in the modules that add jobs.",
    none_note: "queue/QueueModule keeps jobs in memory: they're lost when the app stops. Run `marlin add redis` or \
        `marlin add postgres`, delete queue/QueueModule.java, then `marlin add queue` again to keep them there. \
        Import QueueModule in the modules that add jobs.",
};

const LOCKS_BACKING: Backing = Backing {
    package: "locks",
    class: "LocksModule",
    redis_template: crate::templates::LOCKS_REDIS_MODULE,
    db_template: crate::templates::LOCKS_DATABASE_MODULE,
    memory_template: Some(crate::templates::LOCKS_MEMORY_MODULE),
    mongo: Some((crate::templates::LOCKS_MONGO_MODULE, "locks/LocksModule provides Locks in MongoDB (collection marlin_locks). \
        Import LocksModule where services need them.")),
    database_first: true,
    migration: ("marlin_locks", crate::templates::LOCKS_MIGRATION),
    upgrades: &[],
    redis_note: "locks/LocksModule provides Locks in Redis. Import LocksModule where services need them.",
    db_note: "locks/LocksModule provides Locks in Postgres (table marlin_locks). Import LocksModule where services need them.",
    none_note: "locks/LocksModule keeps locks in this instance's memory, so they don't stop other instances. Run \
        `marlin add postgres`, `marlin add mongo` or `marlin add redis`, delete locks/LocksModule.java, then \
        `marlin add locks` again for locks across instances. Import LocksModule where services need them.",
};

/// The module for `backing` with Redis when the build has it, else Postgres and its migration
/// (Postgres, then MongoDB, then Redis when `database_first`), else the in-memory variant if
/// there is one; registered in AppModule's imports. Nothing when
/// the module exists, so reruns keep edits.
fn backed_module(project: &Project, build: &str, backing: &Backing) -> Result<(Writes, Option<String>)> {
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let file = base.join(format!("{}/{}.java", backing.package, backing.class));
    if on_disk(&file) {
        // An older table gains what was added since; the module and its edits stay.
        let mut writes = Vec::new();
        let migrations = project.resources().join("db/migration");
        if has_migration(&migrations, backing.migration.0) {
            for (suffix, sql) in backing.upgrades {
                migration_once(project, suffix, sql, &mut writes);
            }
        }
        return Ok((writes, None));
    }
    let mut writes = Vec::new();
    let values = [("basePkg", project.base_package.as_str())];
    let redis = build.contains("// marlin:redis");
    let postgres = build.contains("// marlin:postgres");
    let mongo = build.contains("// marlin:mongo");
    // Locks prefer the database: Postgres, then MongoDB, then Redis. The others prefer Redis.
    let on_mongo = backing.database_first && mongo && !postgres;
    let note = if let (Some((template, note)), true) = (backing.mongo, on_mongo) {
        // The module imports MongoModule, so a missing one only needs writing, not registering.
        let mongo_module = base.join("mongo/MongoModule.java");
        if !on_disk(&mongo_module) {
            writes.push((mongo_module, crate::templates::fill(crate::templates::MONGO_MODULE, &values)));
        }
        writes.push((file, crate::templates::fill(template, &values)));
        note
    } else if redis && !(backing.database_first && postgres) {
        let (module, import) = match module_providing(project, "Redis.builder(") {
            Some((pkg, class)) => (class.clone(), format!("import {pkg}.{class};\n")),
            None => {
                writes.extend(module_file(project, "redis/RedisModule.java", crate::templates::REDIS_MODULE, "RedisModule", "redis")?);
                ("RedisModule".to_string(), format!("import {}.redis.RedisModule;\n", project.base_package))
            }
        };
        writes.push((file, crate::templates::fill(backing.redis_template, &values)
            .replace("{{redisModuleImport}}\n", &import)
            .replace("{{redisModule}}", &module)));
        backing.redis_note
    } else if postgres {
        let (suffix, sql) = backing.migration;
        migration_once(project, suffix, sql, &mut writes);
        for (suffix, sql) in backing.upgrades {
            migration_once(project, suffix, sql, &mut writes);
        }
        let (db_module, db_import) = database_module(project, &mut writes);
        writes.push((file, crate::templates::fill(backing.db_template, &values)
            .replace("{{dbModuleImport}}\n", &db_import)
            .replace("{{dbModule}}", &db_module)));
        backing.db_note
    } else if let Some(template) = backing.memory_template {
        writes.push((file, crate::templates::fill(template, &values)));
        backing.none_note
    } else {
        return Ok((writes, Some(backing.none_note.to_string())));
    };
    // Register on top of AppModule as this run leaves it: writing RedisModule above may have changed it.
    let app_module = project.root_module_file();
    let current = writes.iter().find(|(p, _)| *p == app_module).map(|(_, t)| t.clone())
        .or_else(|| std::fs::read_to_string(&app_module).ok());
    if let Some(text) = current {
        let fqn = format!("{}.{}.{}", project.base_package, backing.package, backing.class);
        if let Some(updated) = crate::generate::register(&text, "imports", backing.class, &fqn, &project.base_package)? {
            writes.retain(|(p, _)| *p != app_module);
            writes.push((app_module, updated));
        }
    }
    Ok((writes, Some(note.to_string())))
}

/// `kafka/KafkaModule`: on Postgres, with a DatabaseOutbox and the marlin_outbox migration, so
/// events published inside transactions are sent after the commit; on MongoDB alone, with a
/// MongoOutbox; otherwise Kafka alone. Nothing when the module exists, so reruns keep edits.
fn kafka_files(project: &Project, build: &str) -> Result<(Writes, Option<String>)> {
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    if on_disk(&base.join("kafka/KafkaModule.java")) {
        return Ok((vec![], None));
    }
    if !build.contains("// marlin:postgres") && build.contains("// marlin:mongo") {
        let mut writes = Vec::new();
        // KafkaModule imports MongoModule, so a missing one only needs writing, not registering.
        let mongo_module = base.join("mongo/MongoModule.java");
        if !on_disk(&mongo_module) {
            writes.push((mongo_module, crate::templates::fill(crate::templates::MONGO_MODULE, &[("basePkg", project.base_package.as_str())])));
        }
        writes.extend(module_file(project, "kafka/KafkaModule.java", crate::templates::KAFKA_MONGO_MODULE, "KafkaModule", "kafka")?);
        return Ok((writes, Some("Events published inside a @Transactional method go to the outbox (collection marlin_outbox) \
            and are sent once it commits; MongoDB transactions need the replica set `marlin add docker` sets up. Events Kafka \
            won't take, such as ones too large, are parked: inject MongoOutbox to see them, retry or remove them.".to_string())));
    }
    if !build.contains("// marlin:postgres") {
        let writes = module_file(project, "kafka/KafkaModule.java", crate::templates::KAFKA_MODULE, "KafkaModule", "kafka")?;
        return Ok((writes, Some("No outbox: events.publish inside a transaction fails, since the event would go out even if \
            the transaction rolled back. Run `marlin add postgres` or `marlin add mongo`, delete kafka/KafkaModule.java, then \
            `marlin add kafka` again to publish inside transactions.".to_string())));
    }
    let mut writes = Vec::new();
    let migrations = project.resources().join("db/migration");
    let has_migration = std::fs::read_dir(&migrations)
        .map(|entries| entries.flatten().any(|e| e.file_name().to_string_lossy().ends_with("__marlin_outbox.sql")))
        .unwrap_or(false);
    if !has_migration {
        let version = crate::generate::next_migration_version(&migrations);
        writes.push((migrations.join(format!("V{version}__marlin_outbox.sql")), crate::templates::KAFKA_MIGRATION.to_string()));
    }
    let (db_module, db_import) = database_module(project, &mut writes);
    let template = crate::templates::KAFKA_DATABASE_MODULE
        .replace("{{dbModuleImport}}\n", &db_import)
        .replace("{{dbModule}}", &db_module);
    writes.extend(module_file(project, "kafka/KafkaModule.java", &template, "KafkaModule", "kafka")?);
    Ok((writes, Some("Events published inside a transaction go to the outbox (table marlin_outbox) and are sent once it \
        commits. Events Kafka won't take, such as ones too large, are parked: inject DatabaseOutbox to see them, retry or \
        remove them.".to_string())))
}

/// `mail/MailModule`, built with the app's Templates and Queues when it has them, and a welcome
/// email template for its engine. Nothing when the module exists, so reruns keep edits.
fn mail_files(project: &Project, build: &str) -> Result<(Writes, Option<String>)> {
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    if on_disk(&base.join("mail/MailModule.java")) {
        return Ok((vec![], None));
    }
    let mut imports = String::new();
    let mut modules = Vec::new();
    let mut params = vec!["Config config".to_string()];
    let mut calls = String::new();
    let mut missing = Vec::new();
    let mut writes = Vec::new();
    let jte = build.contains("// marlin:template");
    let hbs = build.contains("// marlin:handlebars");
    match module_providing(project, "Templates.fromConfig(") {
        Some((pkg, class)) if jte || hbs => {
            imports.push_str(&format!("import {pkg}.{class};\nimport dev.blackmarlin.template.Templates;\n"));
            modules.push(format!("{class}.class"));
            params.push("Templates templates".into());
            calls.push_str(".templates(templates)");
            let (path, text) = if jte {
                (project.root.join("src/main/jte/emails/welcome.jte"), crate::templates::MAIL_WELCOME_JTE)
            } else {
                (project.resources().join("templates/emails/welcome.hbs"), crate::templates::MAIL_WELCOME_HBS)
            };
            if !on_disk(&path) {
                writes.push((path, text.to_string()));
            }
        }
        _ => missing.push("`marlin add template` for HTML emails from templates"),
    }
    match module_providing(project, "Queues.builder(") {
        Some((pkg, class)) if build.contains("// marlin:queue") => {
            imports.push_str(&format!("import {pkg}.{class};\nimport dev.blackmarlin.queue.Queues;\n"));
            modules.push(format!("{class}.class"));
            params.push("Queues queues".into());
            calls.push_str(".queues(queues)");
        }
        _ => missing.push("`marlin add queue` for mailer.queue(...), which sends after the transaction commits and retries"),
    }
    let module_imports = match modules.len() {
        0 => String::new(),
        1 => format!("imports = {}, ", modules[0]),
        _ => format!("imports = {{{}}}, ", modules.join(", ")),
    };
    let template = crate::templates::MAIL_MODULE
        .replace("{{imports}}\n", &imports)
        .replace("{{moduleImports}}", &module_imports)
        .replace("{{params}}", &params.join(", "))
        .replace("{{calls}}", &calls);
    writes.extend(module_file(project, "mail/MailModule.java", &template, "MailModule", "mail")?);
    let note = if missing.is_empty() {
        format!("Emails can use templates ({}) and the queue. Try: mailer.queue(Email.to(user.email()).subject(\"Welcome\")\
                 .template(\"emails/welcome\", Map.of(\"name\", user.name(), \"verifyUrl\", link))).",
            if jte { "src/main/jte/emails/welcome.jte" } else { "src/main/resources/templates/emails/welcome.hbs" })
    } else {
        format!("Also run {}; then delete mail/MailModule.java and run `marlin add mail` again to wire them in.", missing.join(", and "))
    };
    Ok((writes, Some(note)))
}

/// A module from a template at `path` under the base package, registered in AppModule's imports.
/// Nothing when the file exists, so reruns keep the developer's edits.
fn module_file(project: &Project, path: &str, template: &str, class: &str, package: &str) -> Result<Vec<(std::path::PathBuf, String)>> {
    let base = project.java_main().join(project.base_package.replace('.', "/"));
    let file = base.join(path);
    if on_disk(&file) {
        return Ok(vec![]);
    }
    let mut writes = vec![(file, crate::templates::fill(template, &[("basePkg", project.base_package.as_str())]))];
    let app_module = project.root_module_file();
    if let Ok(text) = std::fs::read_to_string(&app_module) {
        let fqn = format!("{}.{package}.{class}", project.base_package);
        if let Some(updated) = crate::generate::register(&text, "imports", class, &fqn, &project.base_package)? {
            writes.push((app_module, updated));
        }
    }
    Ok(writes)
}

/// The module to import for Db: one that already builds a Db, or a new `database/DatabaseModule`
/// (added to `writes`, unless an earlier write in this run already creates it).
pub(crate) fn database_module(project: &Project, writes: &mut Vec<(std::path::PathBuf, String)>) -> (String, String) {
    if let Some((pkg, class)) = db_module(project) {
        return (class.clone(), format!("import {pkg}.{class};\n"));
    }
    let file = project.java_main().join(project.base_package.replace('.', "/")).join("database/DatabaseModule.java");
    if !writes.iter().any(|(p, _)| *p == file) {
        let source = crate::templates::fill(crate::templates::ACCESS_DATABASE_MODULE, &[("basePkg", project.base_package.as_str())]);
        writes.push((file, source));
    }
    ("DatabaseModule".to_string(), format!("import {}.database.DatabaseModule;\n", project.base_package))
}

/// The module that provides Mongo, and its import line: the app's own, or mongo/MongoModule,
/// written into `writes` when the app has none.
pub(crate) fn mongo_module(project: &Project, writes: &mut Vec<(std::path::PathBuf, String)>) -> (String, String) {
    if let Some((pkg, class)) = module_providing(project, "Mongo.builder(") {
        return (class.clone(), format!("import {pkg}.{class};\n"));
    }
    let file = project.java_main().join(project.base_package.replace('.', "/")).join("mongo/MongoModule.java");
    if !writes.iter().any(|(p, _)| *p == file) {
        let source = crate::templates::fill(crate::templates::MONGO_MODULE, &[("basePkg", project.base_package.as_str())]);
        writes.push((file, source));
    }
    ("MongoModule".to_string(), format!("import {}.mongo.MongoModule;\n", project.base_package))
}

/// The package and class of a @Module that already provides a Db with `Db.builder()`, if any.
fn db_module(project: &Project) -> Option<(String, String)> {
    module_providing(project, "Db.builder(")
}

/// The package and class of a @Module whose source contains `marker`, if any.
fn module_providing(project: &Project, marker: &str) -> Option<(String, String)> {
    let mut stack = vec![project.java_main()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.extension().is_some_and(|x| x == "java") {
                let text = std::fs::read_to_string(&path).unwrap_or_default();
                if text.contains(marker) && text.contains("@Module") {
                    let class = path.file_stem()?.to_string_lossy().to_string();
                    let pkg = text.lines().find_map(|l| l.trim().strip_prefix("package ").map(|p| p.trim_end_matches(';').trim().to_string()))?;
                    return Some((pkg, class));
                }
            }
        }
    }
    None
}

/// True when the build file already declares `line`, with or without a trailing comment.
fn has_line(build: &str, line: &str) -> bool {
    build.lines().any(|l| {
        let code = l.split("//").next().unwrap_or("").trim();
        code == line.trim()
    })
}

/// Removes a capability: its lines and blocks in the build and config files, the files its `add`
/// created that are still as written and that nothing else uses, its modules from AppModule's
/// imports, and the services it brought from the deployment files you haven't edited. Edited files,
/// migrations and data are kept, and code that still uses it is listed by file and line.
pub fn remove(project: &Project, name: &str, dry_run: bool) -> Result<Output> {
    find(name)?;
    let build_path = project.root.join("build.gradle.kts");
    let build_before = std::fs::read_to_string(&build_path).unwrap_or_default();
    let mut updates: Writes = Vec::new();
    for path in [
        build_path.clone(),
        project.resources().join("application.yml"),
        project.resources().join("application-dev.yml"),
        project.resources().join("application-test.yml"),
        project.root.join(".env.example"),
    ] {
        let Ok(text) = std::fs::read_to_string(&path) else { continue };
        let stripped = strip_markers(&text, name);
        if stripped != text {
            updates.push((path, stripped));
        }
    }
    let build_after = updates.iter().find(|(p, _)| *p == build_path).map(|(_, t)| t.clone()).unwrap_or_else(|| build_before.clone());
    // ChatModule stops passing ChatNotices, so ChatNotices and its types can go too.
    if name == "notifications" {
        let chat = find_class(project, "ChatModule").zip(find_class(project, "NotificationsModule"));
        if let Some((chat_module, notifications_module)) = chat {
            let text = std::fs::read_to_string(&chat_module).unwrap_or_default();
            if let Some(plain) = unwire_chat_notices(&text, &class_fqn(&notifications_module, "NotificationsModule")) {
                updates.push((chat_module, plain));
            }
        }
    }
    // ChatModule stops listing ChatReportsAdmin, so it can go with admin.
    if name == "admin" {
        if let Some(chat_module) = find_class(project, "ChatModule") {
            let text = updates.iter().find(|(p, _)| *p == chat_module).map(|(_, t)| t.clone())
                .unwrap_or_else(|| std::fs::read_to_string(&chat_module).unwrap_or_default());
            let fqn = format!("{}.ChatReportsAdmin", package_of(&text).unwrap_or_default());
            if let Some(plain) = crate::generate::unregister(&text, "controllers", "ChatReportsAdmin", &fqn) {
                updates.retain(|(p, _)| *p != chat_module);
                updates.push((chat_module, plain));
            }
        }
    }
    let mut record = crate::added::load(project);
    let plan = removal_plan(project, name, &build_before, &mut record, &updates);
    if updates.is_empty() && plan.delete.is_empty() && plan.edited.is_empty() && plan.used.is_empty() {
        return Ok(Output::new(json!({ "capability": name, "changed": [] }), format!("{name} isn't added; nothing to remove.")));
    }

    // AppModule without the modules being deleted.
    let app_module = project.root_module_file();
    let mut unregistered = Vec::new();
    if let Ok(mut text) = std::fs::read_to_string(&app_module) {
        let before = text.clone();
        for path in plan.delete.iter().filter(|p| p.extension().is_some_and(|e| e == "java")) {
            let class = path.file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
            if let Some(updated) = crate::generate::unregister(&text, "imports", &class, &class_fqn(path, &class)) {
                text = updated;
                unregistered.push(class);
            }
        }
        if text != before {
            updates.push((app_module.clone(), text));
        }
    }
    let still_uses = usages(project, name, &build_before, &build_after, &plan, &updates);
    let migrations = kept_migrations(project, name);

    if !dry_run {
        for (path, text) in &updates {
            let before = std::fs::read_to_string(path).unwrap_or_default();
            std::fs::write(path, text)?;
            record.follow(project, path, &before, text);
        }
        for path in &plan.delete {
            std::fs::remove_file(path).with_context(|| format!("cannot delete {}", project.relative(path)))?;
            record.forget(project, path);
            remove_empty_parents(project, path);
        }
        record.save(project)?;
        crate::generate::update_agents_md(project)?;
    }
    let deploy = if dry_run { None } else { Some(crate::deploy::refresh(project)?) };

    let (updated, deleted, keep) = if dry_run { ("Would update", "Would delete", "Would keep") } else { ("Updated", "Deleted", "Kept") };
    let mut text = String::new();
    for (path, _) in &updates {
        let why = if *path == app_module && !unregistered.is_empty() {
            format!(" (took {} out of its imports)", unregistered.join(", "))
        } else {
            String::new()
        };
        text.push_str(&format!("{updated} {}{why}\n", project.relative(path)));
    }
    for path in &plan.delete {
        text.push_str(&format!("{deleted} {}\n", project.relative(path)));
    }
    for path in &plan.edited {
        text.push_str(&format!("{keep} {}: you've edited it. Delete it if you don't need it.\n", project.relative(path)));
    }
    for (path, user) in &plan.used {
        text.push_str(&format!("{keep} {}: {} uses it.\n", project.relative(path), project.relative(user)));
    }
    if let Some(deploy) = &deploy {
        text.push_str(deploy);
    } else if project.root.join("compose.yaml").exists() || project.root.join("k8s").is_dir() {
        text.push_str("Then compose.yaml and k8s/ are refreshed, except files you've edited.\n");
    }
    if !migrations.is_empty() {
        text.push_str(&format!(
            "{keep} {}: the tables stay. Drop them in a new migration if you want them gone.\n",
            migrations.join(", ")
        ));
    }
    if let Some(note) = data_note(name) {
        text.push_str(&format!("{note}\n"));
    }
    if !still_uses.is_empty() {
        text.push_str(&format!("Code that still uses {name}, which won't compile until you change it:\n"));
        for (file, line, code) in still_uses.iter().take(15) {
            text.push_str(&format!("  {file}:{line}  {code}\n"));
        }
        if still_uses.len() > 15 {
            text.push_str(&format!("  and {} more lines\n", still_uses.len() - 15));
        }
    }
    let rel = |paths: &[std::path::PathBuf]| paths.iter().map(|p| project.relative(p)).collect::<Vec<_>>();
    Ok(Output::new(
        json!({
            "capability": name,
            "dryRun": dry_run,
            "changed": updates.iter().map(|(p, _)| project.relative(p)).collect::<Vec<_>>(),
            "deleted": rel(&plan.delete),
            "kept": plan.edited.iter().map(|p| json!({ "file": project.relative(p), "reason": "edited" }))
                .chain(plan.used.iter().map(|(p, u)| json!({ "file": project.relative(p), "reason": "used", "by": project.relative(u) })))
                .collect::<Vec<_>>(),
            "unregistered": unregistered,
            "migrationsKept": migrations,
            "stillUses": still_uses.iter().map(|(f, l, c)| json!({ "file": f, "line": l, "code": c })).collect::<Vec<_>>(),
        }),
        text,
    ))
}

/// The files a capability's `add` created, sorted by what `remove` does with them.
#[derive(Default)]
struct Removal {
    /// Still as `add` wrote them, and used only by each other and AppModule.
    delete: Vec<std::path::PathBuf>,
    /// Changed since.
    edited: Vec<std::path::PathBuf>,
    /// As written, but a file that stays uses them.
    used: Vec<(std::path::PathBuf, std::path::PathBuf)>,
}

/// `updates` are files remove changes, as they'll be: a class only they used can go.
fn removal_plan(project: &Project, name: &str, build: &str, record: &mut crate::added::Record, updates: &Writes) -> Removal {
    let app_module = project.root_module_file();
    let mut plan = Removal::default();
    let mut seen = std::collections::HashSet::new();
    // Recorded by `add`: compared with the fingerprint of what it wrote.
    for (path, fingerprint) in record.files_of(project, name) {
        seen.insert(path.clone());
        let Ok(current) = std::fs::read_to_string(&path) else {
            record.forget(project, &path);
            continue;
        };
        if crate::added::fingerprint(project, &current) == fingerprint { plan.delete.push(path) } else { plan.edited.push(path) }
    }
    // ChatReportsAdmin is admin's, but it needs chat too, so it goes with either.
    if name == "chat" {
        for (path, fingerprint) in record.files_of(project, "admin") {
            if path.file_name().is_none_or(|f| f != "ChatReportsAdmin.java") || !seen.insert(path.clone()) {
                continue;
            }
            let Ok(current) = std::fs::read_to_string(&path) else { continue };
            if crate::added::fingerprint(project, &current) == fingerprint { plan.delete.push(path) } else { plan.edited.push(path) }
        }
    }
    // Apps from before the record: compared with what this CLI's `add` would write.
    let mut expected = fresh_files(project, name, build);
    if name == "postgres" {
        expected.push((project.base_dir().join("database/DatabaseModule.java"),
            crate::templates::fill(crate::templates::ACCESS_DATABASE_MODULE, &[("basePkg", project.base_package.as_str())])));
    }
    for (path, content) in expected {
        if path == app_module || !crate::added::recorded_kind(&path) || crate::added::owner(name, &path) != name || !seen.insert(path.clone()) {
            continue;
        }
        let Ok(current) = std::fs::read_to_string(&path) else { continue };
        if current == content { plan.delete.push(path) } else { plan.edited.push(path) }
    }
    // A class that a file staying uses stays too, and so on until nothing changes.
    let others: Vec<(std::path::PathBuf, String)> = java_files(project)
        .into_iter()
        .filter(|p| *p != app_module)
        .filter_map(|p| match updates.iter().find(|(u, _)| *u == p) {
            Some((_, text)) => Some((p, text.clone())),
            None => std::fs::read_to_string(&p).ok().map(|t| (p, t)),
        })
        .collect();
    loop {
        let staying = |p: &std::path::PathBuf| !plan.delete.contains(p);
        let found = plan.delete.iter().filter(|p| p.extension().is_some_and(|e| e == "java")).find_map(|candidate| {
            let class = candidate.file_stem()?.to_string_lossy().to_string();
            others.iter().find(|(p, t)| p != candidate && staying(p) && mentions(t, &class)).map(|(p, _)| (candidate.clone(), p.clone()))
        });
        let Some((kept, user)) = found else { break };
        plan.delete.retain(|p| *p != kept);
        plan.used.push((kept, user));
    }
    plan
}

/// Every .java file under src/main/java and src/test/java.
pub(crate) fn java_files(project: &Project) -> Vec<std::path::PathBuf> {
    let mut files = Vec::new();
    let mut stack = vec![project.java_main(), project.java_test()];
    while let Some(dir) = stack.pop() {
        let Ok(entries) = std::fs::read_dir(&dir) else { continue };
        for e in entries.flatten() {
            let path = e.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.extension().is_some_and(|x| x == "java") {
                files.push(path);
            }
        }
    }
    files.sort();
    files
}

/// The lines of code that stays which use a Black Marlin module this removal takes out of the
/// build: `file`, line number, the line.
fn usages(project: &Project, name: &str, before: &str, after: &str, plan: &Removal, updates: &Writes) -> Vec<(String, usize, String)> {
    let tag = format!("// marlin:{name}");
    let packages: Vec<String> = before
        .lines()
        .filter(|l| l.trim_end().ends_with(&tag))
        .filter_map(|l| {
            let artifact = l.split("dev.blackmarlin:").nth(1)?.split(['"', ':']).next()?.to_string();
            (!after.contains(&format!("dev.blackmarlin:{artifact}"))).then_some(artifact)
        })
        .filter_map(|artifact| {
            let module = artifact.strip_prefix("marlin-")?;
            let module = module.strip_prefix("style-").unwrap_or(module);
            Some(format!("dev.blackmarlin.{}.", module.replace('-', ".")))
        })
        .collect();
    if packages.is_empty() {
        return Vec::new();
    }
    let mut lines = Vec::new();
    for path in java_files(project) {
        if plan.delete.contains(&path) {
            continue;
        }
        let updated = updates.iter().find(|(p, _)| *p == path).map(|(_, t)| t.clone());
        let Some(text) = updated.or_else(|| std::fs::read_to_string(&path).ok()) else { continue };
        for (i, line) in text.lines().enumerate() {
            if packages.iter().any(|p| line.contains(p.as_str())) {
                lines.push((project.relative(&path), i + 1, line.trim().to_string()));
            }
        }
    }
    lines
}

/// The migrations a capability's `add` wrote: never deleted, since their tables may hold data.
fn kept_migrations(project: &Project, name: &str) -> Vec<String> {
    let suffixes: &[&str] = match name {
        "access" => &["marlin_access"],
        "accounts" => &["marlin_accounts", "marlin_sessions"],
        "oauth2" => &["marlin_oauth2", "marlin_one_time_codes"],
        "mfa" => &["marlin_mfa", "marlin_one_time_codes"],
        "otp" => &["marlin_one_time_codes"],
        "devices" => &["marlin_devices"],
        "network" => &["marlin_network"],
        "webhooks" => &["marlin_webhooks"],
        "flags" => &["marlin_flags"],
        "chat" => &["marlin_chat"],
        "notifications" => &["marlin_notifications"],
        "audit" => &["marlin_audit_log"],
        "firebase" => &["marlin_push_tokens"],
        "queue" => &["marlin_queue", "marlin_queue_trace"],
        "scheduler" => &["marlin_scheduler"],
        "locks" => &["marlin_locks"],
        "kafka" => &["marlin_outbox"],
        _ => &[],
    };
    let mut found: Vec<String> = std::fs::read_dir(project.resources().join("db/migration"))
        .map(|entries| {
            entries
                .flatten()
                .map(|e| e.file_name().to_string_lossy().to_string())
                .filter(|f| suffixes.iter().any(|s| f.ends_with(&format!("__{s}.sql"))))
                .collect()
        })
        .unwrap_or_default();
    found.sort();
    found
}

/// What stays outside the project when a capability goes.
fn data_note(name: &str) -> Option<&'static str> {
    Some(match name {
        "queue" => "Jobs still in the queue's store stay there.",
        "mail" => "Emails still waiting in the mail queue stay there.",
        "storage" => "Stored files stay where they are.",
        "webhooks" => "Deliveries still waiting in the webhooks queue stay there, and fail once their worker is gone.",
        "oauth2" => "Accounts created through a provider have no password until they set one.",
        _ => return None,
    })
}

/// Deletes the folders a deleted file leaves empty, up to the base package or the resources folder.
pub(crate) fn remove_empty_parents(project: &Project, file: &std::path::Path) {
    let stops = [project.base_dir(), project.test_dir_for(&project.base_dir()), project.resources(), project.root.clone()];
    let mut dir = file.parent();
    while let Some(d) = dir {
        if stops.iter().any(|s| s == d) || std::fs::remove_dir(d).is_err() {
            break;
        }
        dir = d.parent();
    }
}

pub(crate) fn insert_before(text: &str, marker: &str, line: &str) -> Option<String> {
    let at = text.find(marker)?;
    let line_start = text[..at].rfind('\n').map(|i| i + 1).unwrap_or(0);
    let indent = &text[line_start..at];
    Some(format!("{}{indent}{line}\n{}", &text[..line_start], &text[line_start..]))
}

/// Removes lines tagged `marlin:<name>` and blocks between `marlin:<name>:start` and `:end`.
pub(crate) fn strip_markers(text: &str, name: &str) -> String {
    let tag = format!("marlin:{name}");
    let (start, end) = (format!("marlin:{name}:start"), format!("marlin:{name}:end"));
    let mut out = Vec::new();
    let mut skipping = false;
    for line in text.lines() {
        if line.contains(&start) {
            skipping = true;
            continue;
        }
        if skipping {
            if line.contains(&end) {
                skipping = false;
            }
            continue;
        }
        if line.trim_end().ends_with(&tag) {
            continue;
        }
        out.push(line);
    }
    let mut result = out.join("\n").trim_end().to_string();
    result.push('\n');
    result
}

#[cfg(test)]
mod tests {
    fn app(tag: &str) -> crate::project::Project {
        app_in(tag, None, "")
    }

    fn app_in(tag: &str, arch: Option<&str>, deps: &str) -> crate::project::Project {
        let root = std::env::temp_dir().join(format!("marlin-cap-{tag}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        std::fs::create_dir_all(root.join("src/main/resources")).unwrap();
        let arch = arch.map(|a| format!("architecture: {a}\n")).unwrap_or_default();
        std::fs::write(root.join("marlin.yml"), format!("name: shop\nbase-package: com.acme.shop\n{arch}")).unwrap();
        std::fs::write(root.join("build.gradle.kts"), format!("dependencies {{\n{deps}    // marlin:dependencies-end\n}}\n")).unwrap();
        let main = root.join("src/main/java/com/acme/shop");
        std::fs::create_dir_all(&main).unwrap();
        std::fs::write(main.join("AppModule.java"), "package com.acme.shop;\n\nimport dev.blackmarlin.annotations.Module;\n\n@Module(imports = {})\npublic final class AppModule {\n}\n").unwrap();
        std::fs::write(root.join("src/main/resources/application.yml"), "marlin:\n  server:\n    port: 8080\n").unwrap();
        std::fs::write(root.join("src/main/resources/application-test.yml"), "marlin:\n  server:\n    port: 0\n").unwrap();
        crate::project::Project::load(&root).unwrap()
    }

    const ACCOUNTS_DEPS: &str = "    implementation(\"x\") // marlin:postgres\n    implementation(\"y\") // marlin:security\n";

    fn read(project: &crate::project::Project, rel: &str) -> String {
        std::fs::read_to_string(project.root.join(rel)).unwrap_or_else(|_| panic!("{rel} wasn't written"))
    }

    #[test]
    fn admin_needs_a_database_and_security_and_starts_off() {
        let project = app("admin-early");
        let Err(error) = super::add(&project, "admin", false) else { panic!("admin needs a database") };
        assert!(error.to_string().contains("Run `marlin add postgres` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();
        let project = app_in("admin", None, ACCOUNTS_DEPS);
        super::add(&project, "admin", false).unwrap();
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-admin\") // marlin:admin"));
        assert!(read(&project, "src/main/resources/application.yml").contains("enabled: ${ADMIN_ENABLED:false}"));
        assert!(read(&project, "src/main/resources/application-test.yml").contains("admin:\n    enabled: true"));
        super::remove(&project, "admin", false).unwrap();
        assert!(!read(&project, "build.gradle.kts").contains("marlin-admin"));
        assert!(!read(&project, "src/main/resources/application.yml").contains("admin"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn ai_writes_a_module_that_provides_the_chat_model() {
        let project = app("ai");
        super::add(&project, "ai", false).unwrap();
        let module = read(&project, "src/main/java/com/acme/shop/ai/AiModule.java");
        assert!(module.starts_with("package com.acme.shop.ai;\n"), "{module}");
        assert!(module.contains("@Module(exports = ChatModel.class)"), "{module}");
        assert!(module.contains(".apiKey(config.require(\"ai.anthropic.api-key\"))"), "{module}");
        assert!(read(&project, "src/main/java/com/acme/shop/AppModule.java").contains("AiModule.class"));
        assert!(read(&project, "src/main/resources/application.yml").contains("model: ${ANTHROPIC_MODEL:}"));
        assert!(read(&project, "src/main/resources/application-test.yml").contains("api-key: test-only-not-a-key"));

        // A module the developer changed stays as it is.
        let path = project.root.join("src/main/java/com/acme/shop/ai/AiModule.java");
        std::fs::write(&path, "package com.acme.shop.ai;\n// mine\n").unwrap();
        super::add(&project, "ai", false).unwrap();
        assert_eq!(std::fs::read_to_string(&path).unwrap(), "package com.acme.shop.ai;\n// mine\n");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn accounts_and_oauth2_follow_the_layout() {
        for (arch, folder) in [("layer", "/controller"), ("hexagonal", "/adapter/web"), ("modular", "/internal"), ("feature", "")] {
            let project = app_in(&format!("accounts-{arch}"), Some(arch), ACCOUNTS_DEPS);
            super::add(&project, "accounts", false).unwrap();
            super::add(&project, "oauth2", false).unwrap();
            super::add(&project, "mfa", false).unwrap();

            let main = "src/main/java/com/acme/shop";
            let pkg = |feature: &str| format!("com.acme.shop.{feature}{}", folder.replace('/', "."));
            for (feature, class) in [("accounts", "AccountsController"), ("mfa", "MfaController"), ("oauth2", "OAuth2Controller")] {
                let source = read(&project, &format!("{main}/{feature}{folder}/{class}.java"));
                assert!(source.starts_with(&format!("package {};", pkg(feature))), "{arch}: {source}");
            }
            assert!(!project.root.join(format!("{main}/accounts{folder}/MfaController.java")).exists(), "{arch}: MFA isn't part of accounts");
            for (feature, class) in [("accounts", "AccountsControllerTest"), ("mfa", "MfaControllerTest"), ("oauth2", "OAuth2ControllerTest")] {
                let source = read(&project, &format!("src/test/java/com/acme/shop/{feature}{folder}/{class}.java"));
                assert!(source.starts_with(&format!("package {};", pkg(feature))), "{arch}: {source}");
            }
            let accounts = read(&project, &format!("{main}/accounts/AccountsModule.java"));
            let oauth2 = read(&project, &format!("{main}/oauth2/OAuth2Module.java"));
            assert!(oauth2.contains("import com.acme.shop.accounts.AccountsModule;"), "{oauth2}");
            if folder.is_empty() {
                assert!(!accounts.contains("import com.acme.shop.accounts."), "{accounts}");
            } else {
                assert!(accounts.contains(&format!("import {}.AccountsController;", pkg("accounts"))), "{accounts}");
                assert!(oauth2.contains(&format!("import {}.OAuth2Controller;", pkg("oauth2"))), "{oauth2}");
            }
            let mfa = read(&project, &format!("{main}/mfa/MfaModule.java"));
            assert!(mfa.contains("import com.acme.shop.accounts.AccountsModule;") && mfa.contains("import com.acme.shop.database.DatabaseModule;"), "{mfa}");
            assert_eq!(mfa.contains(&format!("import {}.MfaController;", pkg("mfa"))), !folder.is_empty(), "{mfa}");
            assert!(!accounts.contains("secondFactors") && !accounts.contains("MfaController"), "{accounts}");
            let app = read(&project, &format!("{main}/AppModule.java"));
            assert!(app.contains("import com.acme.shop.oauth2.OAuth2Module;") && app.contains("AccountsModule.class"), "{app}");
            assert!(app.contains("import com.acme.shop.mfa.MfaModule;"), "{app}");
            let migrations = migrations(&project);
            assert_eq!(migrations.iter().filter(|m| m.ends_with("__marlin_one_time_codes.sql")).count(), 1, "oauth2 and mfa share one: {migrations:?}");
            assert!(migrations.iter().any(|m| m.ends_with("__marlin_mfa.sql")), "{migrations:?}");
            std::fs::remove_dir_all(&project.root).unwrap();
        }
    }

    fn migrations(project: &crate::project::Project) -> Vec<String> {
        let mut names: Vec<String> = std::fs::read_dir(project.resources().join("db/migration")).unwrap()
            .flatten().map(|e| e.file_name().to_string_lossy().to_string()).collect();
        names.sort();
        names
    }

    #[test]
    fn mfa_needs_accounts_then_writes_its_tables_module_and_controller() {
        let project = app_in("mfa-early", Some("layer"), ACCOUNTS_DEPS);
        let Err(error) = super::add(&project, "mfa", false) else { panic!("mfa needs accounts") };
        assert!(error.to_string().contains("marlin add accounts"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        let project = app_in("mfa", Some("feature"), ACCOUNTS_DEPS);
        super::add(&project, "accounts", false).unwrap();
        let before = migrations(&project);
        assert!(!before.iter().any(|m| m.contains("one_time_codes") || m.contains("marlin_mfa")), "accounts alone has neither: {before:?}");
        super::add(&project, "mfa", false).unwrap();
        let after = migrations(&project);
        let n = before.len();
        assert!(after.contains(&format!("V{}__marlin_mfa.sql", n + 1)) && after.contains(&format!("V{}__marlin_one_time_codes.sql", n + 2)), "{after:?}");
        let controller = read(&project, "src/main/java/com/acme/shop/mfa/MfaController.java");
        assert!(controller.contains("accounts.mfa()"), "{controller}");
        for dto in ["SecondFactorRequest", "RecoveryCodes", "StepUpRequest"] {
            assert!(project.root.join(format!("src/main/java/com/acme/shop/mfa/{dto}.java")).exists(), "{dto}");
        }
        let config = read(&project, "src/main/resources/application.yml");
        assert!(config.contains("second-factor.issuer"), "{config}");

        // A second add keeps what's there and adds nothing twice.
        super::add(&project, "mfa", false).unwrap();
        assert_eq!(migrations(&project), after);
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn remove_mfa_leaves_accounts_and_the_tables() {
        let project = app_in("rm-mfa", Some("layer"), ACCOUNTS_DEPS);
        super::add(&project, "accounts", false).unwrap();
        super::add(&project, "mfa", false).unwrap();
        let out = super::remove(&project, "mfa", false).unwrap();
        let main = project.root.join("src/main/java/com/acme/shop");
        assert!(!main.join("mfa/MfaModule.java").exists() && !main.join("mfa/controller/MfaController.java").exists(), "{}", out.text);
        assert!(!main.join("mfa/dto/SecondFactorRequest.java").exists(), "{}", out.text);
        assert!(main.join("accounts/AccountsModule.java").exists() && main.join("accounts/controller/AccountsController.java").exists());
        let app = read(&project, "src/main/java/com/acme/shop/AppModule.java");
        assert!(!app.contains("MfaModule") && app.contains("AccountsModule"), "{app}");
        let migrations = migrations(&project);
        assert!(migrations.iter().any(|m| m.ends_with("__marlin_mfa.sql")), "the tables stay: {migrations:?}");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn otp_needs_a_database_then_writes_its_module_and_table() {
        let project = app_in("otp-early", None, "");
        let Err(error) = super::add(&project, "otp", false) else { panic!("otp needs postgres") };
        assert!(error.to_string().contains("marlin add postgres"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        let project = app_in("otp", None, "    implementation(\"x\") // marlin:postgres\n");
        super::add(&project, "otp", false).unwrap();
        let module = read(&project, "src/main/java/com/acme/shop/otp/OtpModule.java");
        assert!(module.contains("new DatabaseOneTimeCodeStore(db)") && module.contains("import com.acme.shop.database.DatabaseModule;"), "{module}");
        let app = read(&project, "src/main/java/com/acme/shop/AppModule.java");
        assert!(app.contains("import com.acme.shop.otp.OtpModule;"), "{app}");
        assert_eq!(migrations(&project), vec!["V1__marlin_one_time_codes.sql".to_string()]);
        assert!(read(&project, "build.gradle.kts").contains("dev.blackmarlin:marlin-otp"));
        assert!(read(&project, "src/main/resources/application.yml").contains("one-time-codes"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn devices_need_accounts_then_follow_the_layout() {
        let project = app_in("devices-early", Some("layer"), ACCOUNTS_DEPS);
        let Err(error) = super::add(&project, "devices", false) else { panic!("devices need accounts") };
        let error = error.to_string();
        assert!(error.contains("Run `marlin add accounts` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        for (arch, folder) in [("layer", "/controller"), ("feature", "")] {
            let project = app_in(&format!("devices-{arch}"), Some(arch), ACCOUNTS_DEPS);
            super::add(&project, "accounts", false).unwrap();
            super::add(&project, "devices", false).unwrap();
            let main = "src/main/java/com/acme/shop";
            let pkg = format!("com.acme.shop.devices{}", folder.replace('/', "."));
            let controller = read(&project, &format!("{main}/devices{folder}/DevicesController.java"));
            assert!(controller.starts_with(&format!("package {pkg};")), "{arch}: {controller}");
            let test = read(&project, &format!("src/test/java/com/acme/shop/devices{folder}/DevicesControllerTest.java"));
            assert!(test.contains("import com.acme.shop.AppModule;"), "{test}");
            let module = read(&project, &format!("{main}/devices/DevicesModule.java"));
            assert!(module.contains("import com.acme.shop.database.DatabaseModule;"), "{module}");
            assert_eq!(module.contains(&format!("import {pkg}.DevicesController;")), !folder.is_empty(), "{module}");
            let app = read(&project, &format!("{main}/AppModule.java"));
            assert!(app.contains("import com.acme.shop.devices.DevicesModule;"), "{app}");
            let migrations: Vec<String> = std::fs::read_dir(project.resources().join("db/migration")).unwrap()
                .flatten().map(|e| e.file_name().to_string_lossy().to_string()).collect();
            assert!(migrations.iter().any(|m| m == "V3__marlin_devices.sql"), "{migrations:?}");
            assert!(read(&project, "build.gradle.kts").contains("dev.blackmarlin:marlin-devices"));
            let sign_out_others = "@Post(\"/sign-out-others\")\n    @SecondFactor";
            assert!(!controller.contains(sign_out_others), "nothing could pass a second factor without mfa: {controller}");
            assert!(controller.contains("@Post(\"/current/trust\")\n    @SecondFactor"), "{controller}");
            super::add(&project, "mfa", false).unwrap();
            let controller = read(&project, &format!("{main}/devices{folder}/DevicesController.java"));
            assert!(controller.contains(sign_out_others), "marlin add mfa puts the check back: {controller}");
            std::fs::remove_dir_all(&project.root).unwrap();
        }
    }

    #[test]
    fn new_migrations_ask_for_a_db_sync_when_the_build_checks_the_schema() {
        let project = app_in("network-sync", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        let quiet = super::add(&project, "network", false).unwrap();
        assert!(!quiet.text.contains("marlin db sync"), "no db/schema.json, nothing to sync: {}", quiet.text);
        std::fs::remove_dir_all(&project.root).unwrap();

        let project = app_in("network-sync-2", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        std::fs::create_dir_all(project.root.join("db")).unwrap();
        std::fs::write(project.root.join("db/schema.json"), "{}").unwrap();
        let out = super::add(&project, "network", false).unwrap();
        assert!(out.text.contains("run `marlin db sync`"), "{}", out.text);
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn network_needs_a_database_then_writes_its_module_and_migration() {
        let project = app_in("network-early", Some("layer"), "");
        let Err(error) = super::add(&project, "network", false) else { panic!("network needs postgres") };
        assert!(error.to_string().contains("Run `marlin add postgres` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        let project = app_in("network", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        let preview = super::add(&project, "network", true).unwrap();
        assert!(preview.text.contains("Would create src/main/java/com/acme/shop/network/NetworkModule.java\n"), "{}", preview.text);
        assert!(preview.text.contains("Would update src/main/java/com/acme/shop/AppModule.java\n"), "{}", preview.text);
        let out = super::add(&project, "network", false).unwrap();
        // New files are created; the build, the config and the root module are updated.
        assert!(out.text.contains("Created src/main/java/com/acme/shop/network/NetworkModule.java\n"), "{}", out.text);
        assert!(out.text.contains("Created src/main/resources/db/migration/V1__marlin_network.sql\n"), "{}", out.text);
        assert!(out.text.contains("Updated src/main/java/com/acme/shop/AppModule.java\n"), "{}", out.text);
        assert!(out.json["created"].as_array().unwrap().iter().any(|c| c.as_str().unwrap().ends_with("NetworkModule.java")), "{}", out.json);
        let module = read(&project, "src/main/java/com/acme/shop/network/NetworkModule.java");
        assert!(module.contains("import com.acme.shop.database.DatabaseModule;") && module.contains("new DatabaseSightingStore(db)"), "{module}");
        let app = read(&project, "src/main/java/com/acme/shop/AppModule.java");
        assert!(app.contains("import com.acme.shop.network.NetworkModule;"), "{app}");
        assert!(project.resources().join("db/migration/V1__marlin_network.sql").exists());
        let test_config = read(&project, "src/main/resources/application-test.yml");
        assert!(test_config.contains("enabled: false"), "the Tor list isn't downloaded in tests: {test_config}");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn webhooks_need_a_database_and_the_queue_then_follow_the_layout() {
        let project = app_in("webhooks-early", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        let Err(error) = super::add(&project, "webhooks", false) else { panic!("webhooks need the queue") };
        assert!(error.to_string().contains("Run `marlin add queue` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();
        let project = app_in("webhooks-open", Some("layer"), "    implementation(\"x\") // marlin:postgres\n    implementation(\"y\") // marlin:queue\n");
        let Err(error) = super::add(&project, "webhooks", false) else { panic!("webhooks need security for their admin routes") };
        assert!(error.to_string().contains("Run `marlin add security` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        for (arch, folder) in [("layer", "/controller"), ("feature", "")] {
            let project = app_in(&format!("webhooks-{arch}"), Some(arch), "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
            super::add(&project, "queue", false).unwrap();
            super::add(&project, "webhooks", false).unwrap();
            let main = "src/main/java/com/acme/shop";
            let pkg = format!("com.acme.shop.webhooks{}", folder.replace('/', "."));
            let controller = read(&project, &format!("{main}/webhooks{folder}/WebhookEndpointsController.java"));
            assert!(controller.starts_with(&format!("package {pkg};")) && controller.contains("@Roles(\"admin\")"), "{arch}: {controller}");
            assert!(project.root.join(format!("src/test/java/com/acme/shop/webhooks{folder}/WebhookEndpointsControllerTest.java")).exists());
            let module = read(&project, &format!("{main}/webhooks/WebhooksModule.java"));
            assert!(module.contains("import com.acme.shop.database.DatabaseModule;") && module.contains("import com.acme.shop.queue.QueueModule;")
                && module.contains("@Module(imports = {DatabaseModule.class, QueueModule.class}"), "{module}");
            assert_eq!(module.contains(&format!("import {pkg}.WebhookEndpointsController;")), !folder.is_empty(), "{module}");
            let app = read(&project, &format!("{main}/AppModule.java"));
            assert!(app.contains("import com.acme.shop.webhooks.WebhooksModule;"), "{app}");
            let migrations: Vec<String> = std::fs::read_dir(project.resources().join("db/migration")).unwrap()
                .flatten().map(|e| e.file_name().to_string_lossy().to_string()).collect();
            assert!(migrations.iter().any(|m| m.ends_with("__marlin_webhooks.sql")), "{migrations:?}");
            assert!(read(&project, "src/main/resources/application.yml").contains("rotation-overlap: P1D"));

            let out = super::remove(&project, "webhooks", false).unwrap();
            assert!(!project.root.join(format!("{main}/webhooks/WebhooksModule.java")).exists(), "{}", out.text);
            assert!(!read(&project, "build.gradle.kts").contains("marlin-webhooks"));
            std::fs::remove_dir_all(&project.root).unwrap();
        }
    }

    #[test]
    fn chat_needs_a_database_security_websockets_and_storage_then_follows_the_layout() {
        let project = app_in("chat-early", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        let Err(error) = super::add(&project, "chat", false) else { panic!("chat needs security") };
        assert!(error.to_string().contains("Run `marlin add security` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();
        let project = app_in("chat-no-sockets", Some("layer"),
            "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
        let Err(error) = super::add(&project, "chat", false) else { panic!("chat needs websockets") };
        assert!(error.to_string().contains("Run `marlin add websockets` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();
        let project = app_in("chat-no-storage", Some("layer"),
            "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
        super::add(&project, "websockets", false).unwrap();
        let Err(error) = super::add(&project, "chat", false) else { panic!("chat needs storage") };
        assert!(error.to_string().contains("Run `marlin add storage` first, then `marlin add chat`."), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        for (arch, folder) in [("layer", "/controller"), ("feature", "")] {
            let project = app_in(&format!("chat-{arch}"), Some(arch),
                "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
            super::add(&project, "websockets", false).unwrap();
            super::add(&project, "storage", false).unwrap();
            let out = super::add(&project, "chat", false).unwrap();
            let main = "src/main/java/com/acme/shop";
            let pkg = format!("com.acme.shop.chat{}", folder.replace('/', "."));
            let socket = read(&project, &format!("{main}/chat{folder}/ChatSocket.java"));
            assert!(socket.starts_with(&format!("package {pkg};")) && socket.contains("@Presence("), "{arch}: {socket}");
            let controller = read(&project, &format!("{main}/chat{folder}/ChatController.java"));
            assert!(controller.contains("@Controller(\"/chat\")"), "{controller}");
            assert!(project.root.join(format!("src/test/java/com/acme/shop/chat{folder}/ChatControllerTest.java")).exists());
            let module = read(&project, &format!("{main}/chat/ChatModule.java"));
            assert!(module.contains("import com.acme.shop.database.DatabaseModule;")
                && module.contains("import com.acme.shop.storage.StorageModule;")
                && module.contains("@Module(imports = {DatabaseModule.class, StorageModule.class}, controllers = {ChatSocket.class, ChatController.class}"),
                "{module}");
            assert_eq!(module.contains(&format!("import {pkg}.ChatSocket;")), !folder.is_empty(), "{module}");
            assert!(read(&project, &format!("{main}/AppModule.java")).contains("import com.acme.shop.chat.ChatModule;"));
            let migrations: Vec<String> = std::fs::read_dir(project.resources().join("db/migration")).unwrap()
                .flatten().map(|e| e.file_name().to_string_lossy().to_string()).collect();
            assert!(migrations.iter().any(|m| m.ends_with("__marlin_chat.sql")), "{migrations:?}");
            assert!(read(&project, "src/main/resources/application.yml").contains("max-length: 4000"));
            assert!(read(&project, "src/main/resources/application.yml").contains("purge-every: 1h"));
            assert!(out.text.contains("api.sockets.chat"), "{}", out.text);

            let out = super::remove(&project, "chat", false).unwrap();
            assert!(!project.root.join(format!("{main}/chat/ChatModule.java")).exists(), "{}", out.text);
            assert!(!read(&project, "build.gradle.kts").contains("marlin-chat"));
            assert!(migrations.iter().all(|m| !m.ends_with("__marlin_chat.sql")
                || project.resources().join("db/migration").join(m).exists()), "the migration stays");
            std::fs::remove_dir_all(&project.root).unwrap();
        }
    }

    #[test]
    fn notifications_need_a_database_and_security_then_send_on_what_the_app_has() {
        let project = app_in("notifications-early", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        let Err(error) = super::add(&project, "notifications", false) else { panic!("notifications need security") };
        assert!(error.to_string().contains("Run `marlin add security` first, then `marlin add notifications`."), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        // Inbox only: no push, mail or queue yet.
        let project = app_in("notifications-inbox", Some("feature"),
            "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
        let out = super::add(&project, "notifications", false).unwrap();
        let main = "src/main/java/com/acme/shop";
        let module = read(&project, &format!("{main}/notifications/NotificationsModule.java"));
        assert!(module.contains("@Module(imports = DatabaseModule.class, controllers = NotificationsController.class")
            && module.contains("static Notifications notifications(Db db, EventChannels live, Config config) {")
            && module.contains("return Notifications.builder(db).live(live).fromConfig(config)\n            .build();"), "{module}");
        assert!(read(&project, &format!("{main}/notifications/Announcement.java")).contains("channels = {})"));
        assert!(read(&project, &format!("{main}/notifications/NotificationsController.java")).contains("@Controller(\"/notifications\")"));
        assert!(project.root.join("src/test/java/com/acme/shop/notifications/NotificationsControllerTest.java").exists());
        assert!(read(&project, &format!("{main}/AppModule.java")).contains("import com.acme.shop.notifications.NotificationsModule;"));
        assert!(out.text.contains("notifications.recorded().sent(Announcement.class)"), "{}", out.text);
        let out = super::remove(&project, "notifications", false).unwrap();
        assert!(!project.root.join(format!("{main}/notifications/NotificationsModule.java")).exists(), "{}", out.text);
        assert!(!read(&project, "build.gradle.kts").contains("marlin-notifications"));
        std::fs::remove_dir_all(&project.root).unwrap();

        // Push, email and the queue, with emails from marlin-accounts.
        let project = app_in("notifications-all", Some("layer"),
            "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
        for name in ["queue", "mail", "firebase", "accounts", "notifications"] {
            super::add(&project, name, false).unwrap();
        }
        let module = read(&project, &format!("{main}/notifications/NotificationsModule.java"));
        assert!(module.contains("Db db, EventChannels live, Config config, Push push, Mailer mailer, Queues queues)"), "{module}");
        assert!(module.contains(".push(push)\n            .mailer(mailer)\n            // Each account's email is the address it signs in with.\n            \
            .emails(account -> new DatabaseAccountStore(db).findById(account).map(Account::email))\n            .queues(queues)\n"), "{module}");
        assert!(module.contains("import com.acme.shop.firebase.PushModule;"), "{module}");
        assert!(read(&project, &format!("{main}/notifications/Announcement.java")).contains("channels = {Channel.PUSH, Channel.EMAIL})"));
        let controller = read(&project, &format!("{main}/notifications/controller/NotificationsController.java"));
        assert!(controller.starts_with("package com.acme.shop.notifications.controller;"), "{controller}");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn chat_and_notifications_in_either_order_tell_members_who_arent_connected() {
        let main = "src/main/java/com/acme/shop";
        for order in [["chat", "notifications"], ["notifications", "chat"]] {
            let project = app_in(&format!("chat-notices-{}", order[0]), Some("layer"),
                "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
            for name in ["websockets", "storage", order[0], order[1]] {
                super::add(&project, name, false).unwrap();
            }
            let module = read(&project, &format!("{main}/chat/ChatModule.java"));
            assert!(module.contains("AppEvents events, Config config,\n                     Notifications notifications) {")
                && module.contains(".fromConfig(config)\n            .push(new ChatNotices(notifications)).build();")
                && module.contains("import dev.blackmarlin.notifications.Notifications;")
                && module.contains("import com.acme.shop.notifications.NotificationsModule;")
                && module.contains("imports = {DatabaseModule.class, StorageModule.class, NotificationsModule.class}"),
                "{order:?}: {module}");
            let notices = read(&project, &format!("{main}/chat/ChatNotices.java"));
            assert!(notices.starts_with("package com.acme.shop.chat;") && notices.contains("implements ChatPush"), "{notices}");
            let message = read(&project, &format!("{main}/chat/ChatMessageNotice.java"));
            assert!(message.contains("@Notification(type = \"chat.message\"") && message.contains("channels = {})"), "{message}");
            assert!(read(&project, &format!("{main}/chat/ChatMention.java")).contains("type = \"chat.mention\""));

            // Adding either again changes nothing.
            let again = super::add(&project, order[1], false).unwrap();
            assert!(!again.text.contains("ChatModule.java"), "{}", again.text);

            let out = super::remove(&project, "notifications", false).unwrap();
            let module = read(&project, &format!("{main}/chat/ChatModule.java"));
            assert!(module.contains("AppEvents events, Config config) {") && module.contains(".fromConfig(config).build();")
                && !module.contains("otifications"), "{}\n{module}", out.text);
            for class in ["ChatNotices", "ChatMessageNotice", "ChatMention"] {
                assert!(!project.root.join(format!("{main}/chat/{class}.java")).exists(), "{class}: {}", out.text);
            }
            assert!(!out.text.contains("still uses"), "{}", out.text);
            std::fs::remove_dir_all(&project.root).unwrap();
        }

        // A ChatModule the app has changed is left alone, with a note.
        let project = app_in("chat-notices-edited", Some("layer"),
            "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
        for name in ["websockets", "storage", "chat"] {
            super::add(&project, name, false).unwrap();
        }
        let path = project.root.join(format!("{main}/chat/ChatModule.java"));
        let edited = read(&project, &format!("{main}/chat/ChatModule.java")).replace(".fromConfig(config).build();",
            ".fromConfig(config).filter(Filters::check).build();");
        std::fs::write(&path, &edited).unwrap();
        let out = super::add(&project, "notifications", false).unwrap();
        assert_eq!(read(&project, &format!("{main}/chat/ChatModule.java")), edited);
        assert!(out.text.contains("has changed, so it doesn't send notifications yet: add a Notifications parameter"), "{}", out.text);
        assert!(!project.root.join(format!("{main}/chat/ChatNotices.java")).exists());
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn chat_and_admin_in_either_order_put_chat_reports_in_the_admin() {
        let main = "src/main/java/com/acme/shop";
        for order in [["chat", "admin"], ["admin", "chat"]] {
            let project = app_in(&format!("chat-reports-{}", order[0]), Some("layer"),
                "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
            for name in ["websockets", "storage", order[0], order[1]] {
                super::add(&project, name, false).unwrap();
            }
            let module = read(&project, &format!("{main}/chat/ChatModule.java"));
            assert!(module.contains("controllers = {ChatSocket.class, ChatController.class, ChatReportsAdmin.class}"),
                "{order:?}: {module}");
            let admin = read(&project, &format!("{main}/chat/ChatReportsAdmin.java"));
            assert!(admin.starts_with("package com.acme.shop.chat;") && admin.contains("@Admin(label = \"Chat reports\")")
                && admin.contains("implements AdminSection"), "{admin}");

            // Adding either again changes nothing.
            let again = super::add(&project, order[1], false).unwrap();
            assert!(!again.text.contains("ChatModule.java"), "{}", again.text);

            let out = super::remove(&project, "admin", false).unwrap();
            let module = read(&project, &format!("{main}/chat/ChatModule.java"));
            assert!(module.contains("controllers = {ChatSocket.class, ChatController.class}"), "{}\n{module}", out.text);
            assert!(!project.root.join(format!("{main}/chat/ChatReportsAdmin.java")).exists(), "{}", out.text);
            assert!(!out.text.contains("still uses"), "{}", out.text);

            super::add(&project, "admin", false).unwrap();
            assert!(project.root.join(format!("{main}/chat/ChatReportsAdmin.java")).exists());
            let out = super::remove(&project, "chat", false).unwrap();
            assert!(!project.root.join(format!("{main}/chat/ChatReportsAdmin.java")).exists(), "{}", out.text);
            assert!(!project.root.join(format!("{main}/chat/ChatModule.java")).exists(), "{}", out.text);
            std::fs::remove_dir_all(&project.root).unwrap();
        }
    }

    #[test]
    fn firebase_writes_its_module_config_and_env_and_remove_takes_them_out() {
        let project = app_in("firebase-app", Some("layer"), "");
        super::add(&project, "firebase", false).unwrap();
        let main = "src/main/java/com/acme/shop";
        let module = read(&project, &format!("{main}/firebase/FirebaseModule.java"));
        assert!(module.contains("FirebaseAuthenticator.builder().fromConfig(config).users(auth.users()).build()"), "{module}");
        assert!(module.contains("FirebaseAuth.builder().fromConfig(config).build()"), "{module}");
        assert_eq!(module, crate::generate::sort_imports(&module), "a new file's imports are in order");
        assert!(read(&project, &format!("{main}/AppModule.java")).contains("import com.acme.shop.firebase.FirebaseModule;"));
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-firebase\") // marlin:firebase"));
        let yml = read(&project, "src/main/resources/application.yml");
        assert!(yml.contains("project-id: ${FIREBASE_PROJECT_ID:}") && yml.contains("auth-emulator-host: ${FIREBASE_AUTH_EMULATOR_HOST:}"), "{yml}");
        assert!(yml.contains("check-revoked: false"), "{yml}");
        assert!(read(&project, "src/main/resources/application-test.yml").contains("project-id: demo-test"));
        let env = read(&project, ".env.example");
        assert!(env.contains("FIREBASE_CREDENTIALS=\n"), "{env}");
        super::remove(&project, "firebase", false).unwrap();
        assert!(!project.root.join(format!("{main}/firebase/FirebaseModule.java")).exists());
        assert!(!read(&project, &format!("{main}/AppModule.java")).contains("FirebaseModule"));
        assert!(!read(&project, ".env.example").contains("FIREBASE"));
        assert!(!read(&project, "src/main/resources/application.yml").contains("firebase"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn firebase_with_a_database_and_a_queue_writes_push_tokens_and_push_module() {
        let project = app_in("firebase-push", Some("layer"), "    implementation(\"x\") // marlin:postgres\n    implementation(\"y\") // marlin:queue\n");
        let main = "src/main/java/com/acme/shop";
        std::fs::create_dir_all(project.root.join(format!("{main}/queue"))).unwrap();
        std::fs::write(project.root.join(format!("{main}/queue/QueueModule.java")),
            "package com.acme.shop.queue;\n@Module\nclass QueueModule { Queues q() { return Queues.builder().build(); } }\n").unwrap();
        super::add(&project, "firebase", false).unwrap();
        let module = read(&project, &format!("{main}/firebase/PushModule.java"));
        assert!(module.contains("@Module(imports = {DatabaseModule.class, QueueModule.class}, controllers = PushTokensController.class"), "{module}");
        assert!(module.contains("static Push push(Config config, Db db, Queues queues)") && module.contains(".queues(queues)"), "{module}");
        assert!(module.contains("import com.acme.shop.firebase.controller.PushTokensController;"), "{module}");
        assert_eq!(module, crate::generate::sort_imports(&module), "a new file's imports are in order");
        assert!(project.root.join(format!("{main}/firebase/controller/PushTokensController.java")).exists());
        assert!(project.root.join("src/test/java/com/acme/shop/firebase/controller/PushTokensControllerTest.java").exists());
        let app = read(&project, &format!("{main}/AppModule.java"));
        assert!(app.contains("import com.acme.shop.firebase.PushModule;") && app.contains("import com.acme.shop.firebase.FirebaseModule;"), "{app}");
        let migration = read(&project, "src/main/resources/db/migration/V1__marlin_push_tokens.sql");
        assert!(migration.contains("create table marlin_push_tokens"), "{migration}");
        super::remove(&project, "firebase", false).unwrap();
        assert!(!project.root.join(format!("{main}/firebase/PushModule.java")).exists());
        assert!(!read(&project, &format!("{main}/AppModule.java")).contains("PushModule"));
        assert!(project.resources().join("db/migration/V1__marlin_push_tokens.sql").exists(), "a table that may hold data stays");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn audit_needs_a_database_and_writes_its_table_and_module() {
        let project = app_in("audit-early", Some("layer"), "");
        let Err(error) = super::add(&project, "audit", false) else { panic!("audit needs postgres") };
        assert!(error.to_string().contains("Run `marlin add postgres` first, then `marlin add audit`."), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        let project = app_in("audit-layer", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        super::add(&project, "audit", false).unwrap();
        let main = "src/main/java/com/acme/shop";
        let module = read(&project, &format!("{main}/audit/AuditModule.java"));
        assert!(module.contains("import com.acme.shop.database.DatabaseModule;") && module.contains("return new AuditLog(db);"), "{module}");
        assert_eq!(module, crate::generate::sort_imports(&module), "a new file's imports are in order");
        assert!(read(&project, &format!("{main}/AppModule.java")).contains("import com.acme.shop.audit.AuditModule;"));
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-audit\") // marlin:audit"));
        let migration = read(&project, "src/main/resources/db/migration/V1__marlin_audit_log.sql");
        assert!(migration.contains("create table marlin_audit_log"), "{migration}");
        super::remove(&project, "audit", false).unwrap();
        assert!(!project.root.join(format!("{main}/audit/AuditModule.java")).exists());
        assert!(project.resources().join("db/migration/V1__marlin_audit_log.sql").exists(), "a table that may hold data stays");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn a_gateway_keeps_no_data_of_its_own() {
        let project = app_in("gateway-nodata", Some("layer"), "");
        super::add(&project, "gateway", false).unwrap();
        for name in ["postgres", "mongo", "accounts"] {
            let error = super::add(&project, name, false).err().expect("refused").to_string();
            assert!(error.contains("This app is a gateway"), "{name}: {error}");
        }
        let error = super::add(&project, "accounts", false).err().expect("refused").to_string();
        assert!(error.contains("marlin g app identity --features postgres,security,accounts"), "{error}");
        let with_db = app_in("gateway-db", Some("layer"), "");
        super::add(&with_db, "postgres", false).unwrap();
        let error = super::add(&with_db, "gateway", false).err().expect("refused").to_string();
        assert!(error.contains("This app has postgres") && error.contains("marlin g app edge --features gateway,security"), "{error}");
        let asked = |names: &[&str]| super::gateway_keeps_no_state_together(&names.iter().map(|n| n.to_string()).collect::<Vec<_>>());
        assert!(asked(&["gateway", "security", "consul"]).is_ok() && asked(&["postgres", "accounts"]).is_ok());
        let error = asked(&["gateway", "accounts"]).err().expect("refused").to_string();
        assert!(error.contains("so accounts can't go with it") && error.contains("marlin g app identity --features"), "{error}");
        let error = asked(&["mongo", " gateway"]).err().expect("refused").to_string();
        assert!(error.contains("`marlin g app orders --features mongo`"), "{error}");
    }

    #[test]
    fn websockets_add_the_module_and_say_how_to_write_a_socket() {
        let project = app_in("websockets", Some("layer"), "");
        let output = super::add(&project, "websockets", false).unwrap();
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-sockets\") // marlin:websockets"));
        assert!(output.text.contains("@Socket"), "{}", output.text);
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn events_add_the_module_and_say_how_to_emit_and_listen() {
        let project = app_in("events", Some("layer"), "");
        let output = super::add(&project, "events", false).unwrap();
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-events\") // marlin:events"));
        assert!(output.text.contains("appEvents.emit(new OrderPlaced(order.id()))") && output.text.contains("AFTER_COMMIT"), "{}", output.text);
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn gateway_adds_the_module_and_a_commented_route() {
        let project = app_in("gateway", Some("layer"), "");
        super::add(&project, "gateway", false).unwrap();
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-gateway\") // marlin:gateway"));
        let config = read(&project, "src/main/resources/application.yml");
        assert!(config.contains("  gateway:\n") && config.contains("    #     access: authenticated"), "{config}");
        assert!(config.contains("    max-body-size: 100MB\n"), "{config}");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn flags_need_a_database_then_follow_the_layout() {
        let project = app_in("flags-early", Some("layer"), "");
        let Err(error) = super::add(&project, "flags", false) else { panic!("flags need postgres") };
        assert!(error.to_string().contains("Run `marlin add postgres` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();
        let project = app_in("flags-open", Some("layer"), "    implementation(\"x\") // marlin:postgres\n");
        let Err(error) = super::add(&project, "flags", false) else { panic!("flags need security for their admin routes") };
        assert!(error.to_string().contains("Run `marlin add security` first"), "{error}");
        std::fs::remove_dir_all(&project.root).unwrap();

        for (arch, folder) in [("layer", "/controller"), ("feature", "")] {
            let project = app_in(&format!("flags-{arch}"), Some(arch), "    implementation(\"x\") // marlin:postgres\n    implementation(\"z\") // marlin:security\n");
            super::add(&project, "flags", false).unwrap();
            let main = "src/main/java/com/acme/shop";
            let pkg = format!("com.acme.shop.flags{}", folder.replace('/', "."));
            let controller = read(&project, &format!("{main}/flags{folder}/FlagsController.java"));
            assert!(controller.starts_with(&format!("package {pkg};")) && controller.contains("public Map<String, Boolean> current()"), "{arch}: {controller}");
            let module = read(&project, &format!("{main}/flags/FlagsModule.java"));
            assert!(module.contains("import com.acme.shop.database.DatabaseModule;") && module.contains("new DatabaseFlagStore(db)"), "{module}");
            assert_eq!(module.contains(&format!("import {pkg}.FlagsController;")), !folder.is_empty(), "{module}");
            assert_eq!(module, crate::generate::sort_imports(&module), "a new file's imports are in order");
            assert!(read(&project, &format!("{main}/AppModule.java")).contains("import com.acme.shop.flags.FlagsModule;"));
            assert!(project.resources().join("db/migration/V1__marlin_flags.sql").exists());
            assert!(read(&project, "src/main/resources/application.yml").contains("# dark-mode: true"));
            super::remove(&project, "flags", false).unwrap();
            assert!(!project.root.join(format!("{main}/flags/FlagsModule.java")).exists());
            std::fs::remove_dir_all(&project.root).unwrap();
        }
    }

    #[test]
    fn an_app_with_the_old_flat_files_gets_no_second_copy() {
        let project = app_in("accounts-old", Some("layer"), ACCOUNTS_DEPS);
        let old = project.root.join("src/main/java/com/acme/shop/accounts");
        std::fs::create_dir_all(&old).unwrap();
        std::fs::write(old.join("AccountsModule.java"), "package com.acme.shop.accounts;\n@Module\npublic final class AccountsModule {}\n").unwrap();
        std::fs::write(old.join("OAuth2Module.java"), "package com.acme.shop.accounts;\n@Module\npublic final class OAuth2Module {}\n").unwrap();
        super::add(&project, "accounts", false).unwrap();
        super::add(&project, "oauth2", false).unwrap();
        assert!(!project.root.join("src/main/java/com/acme/shop/accounts/controller").exists());
        assert!(!project.root.join("src/main/java/com/acme/shop/oauth2").exists());
        let app = read(&project, "src/main/java/com/acme/shop/AppModule.java");
        assert!(app.contains("import com.acme.shop.accounts.OAuth2Module;"), "{app}");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn mongo_adds_its_module_dependencies_config_and_local_defaults() {
        let project = app_in("mongo", Some("layer"), "");
        super::add(&project, "mongo", false).unwrap();
        let build = read(&project, "build.gradle.kts");
        assert!(build.contains("dev.blackmarlin:marlin-mongo"), "{build}");
        assert!(build.contains("testImplementation(\"dev.blackmarlin:marlin-testcontainers\")"), "{build}");
        let config = read(&project, "src/main/resources/application.yml");
        assert!(config.contains("MONGO_URL:mongodb://localhost:27017/?directConnection=true"), "{config}");
        assert!(config.contains("MONGO_DATABASE:shop"), "{config}");
        assert!(read(&project, "src/main/java/com/acme/shop/mongo/MongoModule.java").contains("@Module(exports = Mongo.class)"));
        assert!(read(&project, "src/main/java/com/acme/shop/AppModule.java").contains("MongoModule.class"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn money_adds_the_module_and_its_settings_and_remove_takes_them_back() {
        let project = app_in("money", Some("layer"), "");
        super::add(&project, "money", false).unwrap();
        assert!(read(&project, "build.gradle.kts").contains("implementation(\"dev.blackmarlin:marlin-money\")"));
        let config = read(&project, "src/main/resources/application.yml");
        assert!(config.contains("  money:\n"), "{config}");
        assert!(config.contains("    json: decimal-string"), "{config}");
        super::remove(&project, "money", false).unwrap();
        assert!(!read(&project, "build.gradle.kts").contains("marlin-money"));
        assert!(!read(&project, "src/main/resources/application.yml").contains("money:"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn add_and_remove_keep_the_agents_guide_module_list_current() {
        let project = app_in("agents-md", Some("layer"), "");
        std::fs::write(project.root.join("AGENTS.md"),
            "# Agents\n<!-- marlin:modules:start -->\n<!-- marlin:modules:end -->\n").unwrap();
        super::add(&project, "mongo", false).unwrap();
        let agents = read(&project, "AGENTS.md");
        assert!(agents.contains("- `MongoModule` (`com.acme.shop.mongo`)"), "{agents}");
        super::remove(&project, "mongo", false).unwrap();
        let agents = read(&project, "AGENTS.md");
        assert!(!agents.contains("MongoModule"), "{agents}");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn ops_without_a_token_or_sign_in_says_how_to_add_one() {
        let project = app("ops-note");
        let out = super::add(&project, "ops", false).unwrap();
        assert!(out.text.contains("needs a way into the ops routes"), "{}", out.text);
        let yml = std::fs::read_to_string(project.resources().join("application.yml")).unwrap();
        assert!(yml.contains("    token: ${MARLIN_OPS_TOKEN:}\n"), "{yml}");
        let test = std::fs::read_to_string(project.resources().join("application-test.yml")).unwrap();
        assert!(test.contains("    token: test-only-ops-token-0123456789abcdef\n"), "{test}");
        assert!(std::fs::read_to_string(project.root.join(".env.example")).unwrap().contains("MARLIN_OPS_TOKEN=\n"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn ops_generates_an_encrypted_dev_token_when_dev_has_secrets() {
        let project = app("ops-secret");
        crate::secrets::init(&project, "dev").unwrap();
        let out = super::add(&project, "ops", false).unwrap();
        assert!(out.text.contains("Generated a dev ops token"), "{}", out.text);
        let token = crate::secrets::value(&project, "marlin.ops.token", "dev").unwrap().unwrap();
        assert!(token.len() >= 24);
        assert!(!std::fs::read_to_string(project.resources().join("secrets-dev.yml")).unwrap().contains(&token));
        let again = super::add(&project, "ops", false).unwrap();
        assert!(!again.text.contains("Generated"), "{}", again.text);
        assert_eq!(crate::secrets::value(&project, "marlin.ops.token", "dev").unwrap().unwrap(), token, "kept on a rerun");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn markers_round_trip() {
        let original = "plugins {\n    application\n    // marlin:plugins-end\n}\n";
        let added = super::insert_before(original, "// marlin:plugins-end", "id(\"x\") // marlin:native").unwrap();
        assert!(added.contains("    id(\"x\") // marlin:native\n    // marlin:plugins-end"));
        assert_eq!(super::strip_markers(&added, "native"), original);
    }

    #[test]
    fn yaml_blocks_merge_into_existing_sections() {
        let yml = "# Used by TestApp.\nmarlin:\n  log:\n    format: json\n  server:\n    port: 0\n\ndb:\n  pool-size: 5\n";
        let merged = super::merge_yaml(yml, "marlin:\n  flyway:\n    enabled: false\n", "x");
        assert_eq!(
            merged,
            "# Used by TestApp.\nmarlin:\n  log:\n    format: json\n  server:\n    port: 0\n  # marlin:x:start\n  flyway:\n    enabled: false\n  # marlin:x:end\n\ndb:\n  pool-size: 5\n"
        );
        assert_eq!(super::strip_markers(&merged, "x"), yml);

        let fresh = super::merge_yaml(yml, "auth:\n  jwt-secret: s\n", "auth");
        assert!(fresh.ends_with("db:\n  pool-size: 5\n\n# marlin:auth:start\nauth:\n  jwt-secret: s\n# marlin:auth:end\n"));
        assert_eq!(super::strip_markers(&fresh, "auth"), yml);
    }

    #[test]
    fn yaml_blocks_go_before_the_next_sections_markers() {
        let yml = "marlin:\n  log:\n    format: text\n\n# marlin:postgres:start\ndb:\n  url: x\n# marlin:postgres:end\n";
        let merged = super::merge_yaml(yml, "marlin:\n  cache:\n    store: memory\n", "cache");
        assert_eq!(
            merged,
            "marlin:\n  log:\n    format: text\n  # marlin:cache:start\n  cache:\n    store: memory\n  # marlin:cache:end\n\n# marlin:postgres:start\ndb:\n  url: x\n# marlin:postgres:end\n"
        );
    }

    #[test]
    fn the_dev_ui_writes_its_switches_into_the_dev_profile_and_takes_them_back() {
        let dev = crate::templates::P_APPLICATION_DEV;
        let merged = super::merge_yaml(dev, super::dev_config("dev-ui"), "dev-ui");
        let merged = super::merge_yaml(&merged, super::dev_config("openapi"), "openapi");
        let values = crate::yaml::flatten(&merged);
        assert_eq!(values.get("marlin.server.host").map(String::as_str), Some("127.0.0.1"), "{merged}");
        assert_eq!(values.get("marlin.dev.enabled").map(String::as_str), Some("true"), "{merged}");
        assert_eq!(values.get("marlin.dev.data.enabled").map(String::as_str), Some("true"), "{merged}");
        assert_eq!(values.get("marlin.dev.console.enabled").map(String::as_str), Some("true"), "{merged}");
        assert_eq!(values.get("marlin.dev.console.writes").map(String::as_str), Some("false"), "{merged}");
        assert_eq!(values.get("marlin.openapi.ui").map(String::as_str), Some("true"), "{merged}");
        let removed = super::strip_markers(&super::strip_markers(&merged, "openapi"), "dev-ui");
        assert_eq!(removed.trim_end(), dev.trim_end());
    }

    #[test]
    fn every_yaml_block_has_one_root_key() {
        for cap in super::CAPABILITIES {
            for block in [cap.config, cap.test_config, super::dev_config(cap.name)] {
                let roots = block.lines().filter(|l| !l.starts_with(' ') && !l.starts_with('#') && !l.is_empty()).count();
                assert!(block.is_empty() || roots == 1, "{}: YAML blocks need exactly one root key", cap.name);
            }
        }
    }

    #[test]
    fn yaml_values_that_yaml_would_misread_are_quoted() {
        // A plain value ending in ':' or containing ': ' is read as a mapping, so the app wouldn't start.
        for cap in super::CAPABILITIES {
            for block in [cap.config, cap.test_config, super::dev_config(cap.name)] {
                for line in block.lines() {
                    let line = line.split(" #").next().unwrap_or("").trim();
                    let Some((_, value)) = line.split_once(": ") else { continue };
                    let value = value.trim();
                    let quoted = value.starts_with('"') || value.starts_with('\'');
                    assert!(quoted || !(value.ends_with(':') || value.contains(": ")),
                        "{}: quote the value in `{line}`", cap.name);
                }
            }
        }
    }

    #[test]
    fn kafka_gets_an_outbox_on_postgres() {
        let root = std::env::temp_dir().join(format!("marlin-kafka-cli-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let project = crate::project::Project {
            root: root.clone(),
            name: "shop".into(),
            base_package: "com.acme.shop".into(),
            architecture: crate::arch::Arch::Feature,
            architecture_set: true,
            workspace: None,
            library: false,
        };
        std::fs::create_dir_all(project.java_main().join("com/acme/shop")).unwrap();
        std::fs::create_dir_all(project.resources().join("db/migration")).unwrap();
        std::fs::write(project.resources().join("db/migration/V1__users.sql"), "create table users (id uuid);\n").unwrap();

        let (writes, note) = super::kafka_files(&project, "x // marlin:postgres\n").unwrap();
        let module = &writes.iter().find(|(p, _)| p.ends_with("kafka/KafkaModule.java")).unwrap().1;
        assert!(module.contains("@Module(imports = DatabaseModule.class, exports = {Events.class, DatabaseOutbox.class})"), "{module}");
        assert!(module.contains("Kafka.builder().fromConfig(config).outbox(outbox).build()"), "{module}");
        assert!(module.contains("import com.acme.shop.database.DatabaseModule;\n"), "{module}");
        assert!(!module.contains("{{"), "{module}");
        let (_, sql) = writes.iter().find(|(p, _)| p.ends_with("V2__marlin_outbox.sql")).expect("the migration");
        assert!(sql.contains("create table marlin_outbox"));
        assert!(writes.iter().any(|(p, _)| p.ends_with("database/DatabaseModule.java")));
        assert!(note.unwrap().contains("outbox"));

        let (bare, note) = super::kafka_files(&project, "").unwrap();
        let module = &bare.iter().find(|(p, _)| p.ends_with("kafka/KafkaModule.java")).unwrap().1;
        assert!(module.contains("Kafka.builder().fromConfig(config).build()"), "{module}");
        assert!(!bare.iter().any(|(p, _)| p.to_string_lossy().contains("marlin_outbox")));
        assert!(note.unwrap().contains("No outbox"));

        let (mongo, note) = super::kafka_files(&project, "x // marlin:mongo\n").unwrap();
        let module = &mongo.iter().find(|(p, _)| p.ends_with("kafka/KafkaModule.java")).unwrap().1;
        assert!(module.contains("@Module(imports = MongoModule.class, exports = {Events.class, MongoOutbox.class})"), "{module}");
        assert!(module.contains("import com.acme.shop.mongo.MongoModule;\n"), "{module}");
        assert!(module.contains("return new MongoOutbox(mongo);"), "{module}");
        assert!(!module.contains("{{"), "{module}");
        assert!(mongo.iter().any(|(p, _)| p.ends_with("mongo/MongoModule.java")), "a missing MongoModule is written");
        assert!(!mongo.iter().any(|(p, _)| p.to_string_lossy().contains("marlin_outbox")), "no SQL migration on MongoDB");
        assert!(note.unwrap().contains("inject MongoOutbox"));

        let (both, _) = super::kafka_files(&project, "x // marlin:postgres\ny // marlin:mongo\n").unwrap();
        let module = &both.iter().find(|(p, _)| p.ends_with("kafka/KafkaModule.java")).unwrap().1;
        assert!(module.contains("DatabaseOutbox"), "with both, the outbox stays in Postgres: {module}");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn locks_prefer_postgres_then_mongodb_then_redis_then_memory() {
        let root = std::env::temp_dir().join(format!("marlin-locks-cli-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let project = crate::project::Project {
            root: root.clone(),
            name: "shop".into(),
            base_package: "com.acme.shop".into(),
            architecture: crate::arch::Arch::Feature,
            architecture_set: true,
            workspace: None,
            library: false,
        };
        std::fs::create_dir_all(project.java_main().join("com/acme/shop")).unwrap();
        std::fs::create_dir_all(project.resources().join("db/migration")).unwrap();
        std::fs::write(project.resources().join("db/migration/V1__users.sql"), "create table users (id uuid);\n").unwrap();
        let module = |writes: &super::Writes| writes.iter().find(|(p, _)| p.ends_with("locks/LocksModule.java")).unwrap().1.clone();

        let (pg, note) = super::backed_module(&project, "x // marlin:postgres\ny // marlin:redis\nz // marlin:mongo\n",
            &super::LOCKS_BACKING).unwrap();
        let text = module(&pg);
        assert!(text.contains("new DatabaseLocks(db)") && text.contains("import com.acme.shop.database.DatabaseModule;\n"), "{text}");
        assert!(!text.contains("{{"), "{text}");
        let (_, sql) = pg.iter().find(|(p, _)| p.ends_with("V2__marlin_locks.sql")).expect("the migration");
        assert!(sql.contains("create table marlin_locks"));
        assert!(note.unwrap().contains("Postgres"));

        let (mongo, note) = super::backed_module(&project, "y // marlin:redis\nz // marlin:mongo\n", &super::LOCKS_BACKING).unwrap();
        let text = module(&mongo);
        assert!(text.contains("new MongoLocks(mongo)") && text.contains("import com.acme.shop.mongo.MongoModule;\n"), "{text}");
        assert!(mongo.iter().any(|(p, _)| p.ends_with("mongo/MongoModule.java")), "a missing MongoModule is written");
        assert!(!mongo.iter().any(|(p, _)| p.to_string_lossy().contains("marlin_locks.sql")), "no SQL migration on MongoDB");
        assert!(note.unwrap().contains("MongoDB"));

        let (redis, _) = super::backed_module(&project, "y // marlin:redis\n", &super::LOCKS_BACKING).unwrap();
        let text = module(&redis);
        assert!(text.contains("new RedisLocks(redis") && !text.contains("{{"), "{text}");

        let (memory, note) = super::backed_module(&project, "", &super::LOCKS_BACKING).unwrap();
        assert!(module(&memory).contains("new MemoryLocks()"));
        assert!(note.unwrap().contains("don't stop other instances"));

        let (queue, _) = super::backed_module(&project, "x // marlin:postgres\ny // marlin:redis\n", &super::QUEUE_BACKING).unwrap();
        assert!(queue.iter().any(|(p, t)| p.ends_with("queue/QueueModule.java") && t.contains("Redis")),
            "the queue still prefers Redis");

        let (queue, _) = super::backed_module(&project, "x // marlin:postgres\n", &super::QUEUE_BACKING).unwrap();
        let names: Vec<String> = queue.iter().filter(|(p, _)| p.extension().is_some_and(|e| e == "sql"))
            .map(|(p, _)| p.file_name().unwrap().to_string_lossy().to_string()).collect();
        assert_eq!(names, ["V2__marlin_queue.sql", "V3__marlin_queue_trace.sql"], "a new table gets its upgrades in order");

        // An app with the table from before the trace column gets only the upgrade.
        let queue_module = project.java_main().join("com/acme/shop/queue/QueueModule.java");
        std::fs::create_dir_all(queue_module.parent().unwrap()).unwrap();
        std::fs::write(&queue_module, "// edited\n").unwrap();
        std::fs::write(project.resources().join("db/migration/V2__marlin_queue.sql"), "create table marlin_queue_jobs ();\n").unwrap();
        let (upgrade, _) = super::backed_module(&project, "x // marlin:postgres\n", &super::QUEUE_BACKING).unwrap();
        assert_eq!(upgrade.len(), 1, "{upgrade:?}");
        assert!(upgrade[0].0.ends_with("V3__marlin_queue_trace.sql") && upgrade[0].1.contains("add column if not exists trace"));
        std::fs::write(project.resources().join("db/migration/V3__marlin_queue_trace.sql"), "-- applied\n").unwrap();
        let (again, _) = super::backed_module(&project, "x // marlin:postgres\n", &super::QUEUE_BACKING).unwrap();
        assert!(again.is_empty(), "nothing twice: {again:?}");
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn mail_module_uses_the_apps_templates_and_queue_when_it_has_them() {
        let root = std::env::temp_dir().join(format!("marlin-mail-cli-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&root);
        let project = crate::project::Project {
            root: root.clone(),
            name: "shop".into(),
            base_package: "com.acme.shop".into(),
            architecture: crate::arch::Arch::Feature,
            architecture_set: true,
            workspace: None,
            library: false,
        };
        let base = project.java_main().join("com/acme/shop");
        std::fs::create_dir_all(base.join("template")).unwrap();
        std::fs::create_dir_all(base.join("queue")).unwrap();
        std::fs::write(base.join("template/TemplateModule.java"),
            "package com.acme.shop.template;\n@Module\nclass TemplateModule { Templates t() { return Templates.fromConfig(c); } }\n").unwrap();
        std::fs::write(base.join("queue/QueueModule.java"),
            "package com.acme.shop.queue;\n@Module\nclass QueueModule { Queues q() { return Queues.builder().build(); } }\n").unwrap();

        let (writes, note) = super::mail_files(&project, "x // marlin:template\ny // marlin:queue\n").unwrap();
        let module = &writes.iter().find(|(p, _)| p.ends_with("mail/MailModule.java")).unwrap().1;
        assert!(module.contains("@Module(imports = {TemplateModule.class, QueueModule.class}, exports = Mailer.class)"), "{module}");
        assert!(module.contains("static Mailer mailer(Config config, Templates templates, Queues queues)"), "{module}");
        assert!(module.contains("Mailer.builder().fromConfig(config).templates(templates).queues(queues).build()"), "{module}");
        assert!(module.contains("import com.acme.shop.template.TemplateModule;\nimport dev.blackmarlin.template.Templates;\n"), "{module}");
        assert!(writes.iter().any(|(p, _)| p.ends_with("src/main/jte/emails/welcome.jte")));
        assert!(note.unwrap().contains("emails/welcome"));

        let (bare, note) = super::mail_files(&project, "").unwrap();
        let module = &bare.iter().find(|(p, _)| p.ends_with("mail/MailModule.java")).unwrap().1;
        assert!(module.contains("@Module(exports = Mailer.class)"), "{module}");
        assert!(module.contains("Mailer.builder().fromConfig(config).build()"), "{module}");
        assert!(!module.contains("{{"), "{module}");
        assert!(note.unwrap().contains("marlin add queue"));
        std::fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn has_line_ignores_tags_and_hand_added_comments() {
        let build = "    implementation(\"a:b\") // marlin:postgres\n    runtimeOnly(\"c:d\") // mine\n    implementation(\"a:bc\")\n";
        assert!(super::has_line(build, "implementation(\"a:b\")"));
        assert!(super::has_line(build, "runtimeOnly(\"c:d\")"));
        assert!(!super::has_line(build, "implementation(\"c:d\")"));
        assert!(!super::has_line(build, "implementation(\"a:bcd\")"));
    }

    #[test]
    fn remove_deletes_what_add_wrote_and_takes_it_out_of_app_module() {
        let project = app("rm-recorded");
        super::add(&project, "redis", false).unwrap();
        assert!(read(&project, ".marlin/generated.json").contains("src/main/java/{{basePkg}}/redis/RedisModule.java"));
        let dry = super::remove(&project, "redis", true).unwrap();
        assert!(dry.text.contains("Would delete src/main/java/com/acme/shop/redis/RedisModule.java"), "{}", dry.text);
        assert!(project.base_dir().join("redis/RedisModule.java").exists(), "a dry run changes nothing");

        let out = super::remove(&project, "redis", false).unwrap();
        assert!(out.text.contains("(took RedisModule out of its imports)"), "{}", out.text);
        assert!(!project.base_dir().join("redis").exists(), "the file and its empty folder go");
        let app_module = read(&project, "src/main/java/com/acme/shop/AppModule.java");
        assert!(app_module.contains("@Module(imports = {})") && !app_module.contains("RedisModule"), "{app_module}");
        assert!(!read(&project, ".marlin/generated.json").contains("RedisModule"));
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn remove_keeps_edited_files_and_files_still_used() {
        let project = app("rm-kept");
        super::add(&project, "redis", false).unwrap();
        super::add(&project, "queue", false).unwrap();
        let out = super::remove(&project, "redis", false).unwrap();
        assert!(out.text.contains("Kept src/main/java/com/acme/shop/redis/RedisModule.java: src/main/java/com/acme/shop/queue/QueueModule.java uses it."), "{}", out.text);
        assert!(out.text.contains("Code that still uses redis") && out.text.contains("queue/QueueModule.java:"), "{}", out.text);
        assert!(read(&project, "src/main/java/com/acme/shop/AppModule.java").contains("RedisModule.class"));

        let queue = project.base_dir().join("queue/QueueModule.java");
        std::fs::write(&queue, format!("{}// mine\n", std::fs::read_to_string(&queue).unwrap())).unwrap();
        let out = super::remove(&project, "queue", false).unwrap();
        assert!(out.text.contains("Kept src/main/java/com/acme/shop/queue/QueueModule.java: you've edited it."), "{}", out.text);
        assert!(queue.exists());
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn remove_without_a_record_compares_with_what_add_writes() {
        let project = app("rm-legacy");
        super::add(&project, "handlebars", false).unwrap();
        std::fs::remove_file(project.root.join(".marlin/generated.json")).unwrap();
        let out = super::remove(&project, "handlebars", false).unwrap();
        assert!(out.text.contains("Deleted src/main/java/com/acme/shop/template/TemplateModule.java"), "{}", out.text);
        assert!(out.text.contains("Deleted src/main/resources/templates/layout.hbs"), "{}", out.text);
        assert!(!project.resources().join("templates").exists());
        let again = super::remove(&project, "handlebars", false).unwrap();
        assert_eq!(again.text, "handlebars isn't added; nothing to remove.");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn remove_lists_code_that_still_uses_it() {
        let project = app_in("rm-usages", None, "    implementation(\"dev.blackmarlin:marlin-cache\") // marlin:cache\n");
        let service = project.base_dir().join("products/ProductService.java");
        std::fs::create_dir_all(service.parent().unwrap()).unwrap();
        std::fs::write(&service, "package com.acme.shop.products;\n\nimport dev.blackmarlin.cache.Cached;\n\nclass ProductService {}\n").unwrap();
        let out = super::remove(&project, "cache", false).unwrap();
        assert!(out.text.contains("  src/main/java/com/acme/shop/products/ProductService.java:3  import dev.blackmarlin.cache.Cached;"), "{}", out.text);
        assert!(service.exists(), "your code is never deleted");
        std::fs::remove_dir_all(&project.root).unwrap();
    }

    #[test]
    fn remove_keeps_migrations() {
        let project = app_in("rm-migrations", None, "    implementation(\"x\") // marlin:postgres\n    implementation(\"dev.blackmarlin:marlin-queue\") // marlin:queue\n");
        let migrations = project.resources().join("db/migration");
        std::fs::create_dir_all(&migrations).unwrap();
        std::fs::write(migrations.join("V1__marlin_queue.sql"), "create table marlin_queue_jobs (id bigint);\n").unwrap();
        let out = super::remove(&project, "queue", false).unwrap();
        assert!(out.text.contains("Kept V1__marlin_queue.sql: the tables stay."), "{}", out.text);
        assert!(migrations.join("V1__marlin_queue.sql").exists());
        std::fs::remove_dir_all(&project.root).unwrap();
    }
}
