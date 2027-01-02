//! Source templates, compiled into the binary. Placeholders look like `{{Name}}`.

/// The framework version new apps use. The CLI and the framework are released together, so it's the
/// CLI's own version; a test checks it against the framework's gradle.properties.
pub const MARLIN_VERSION: &str = env!("CARGO_PKG_VERSION");

macro_rules! templates {
    ($($name:ident => $path:literal),* $(,)?) => {
        $(pub const $name: &str = include_str!(concat!("../templates/", $path));)*
    };
}

templates! {
    MODULE => "java/module.java",
    CONTROLLER => "java/controller.java",
    CONTROLLER_TEST => "java/controller-test.java",
    SERVICE => "java/service.java",
    SEEDER => "java/seeder.java",
    SERVICE_TEST => "java/service-test.java",
    REPOSITORY => "java/repository.java",
    DATA_ENTITY => "java/data-entity.java",
    DATA_REPOSITORY => "java/data-repository.java",
    GUARD => "java/guard.java",
    INTERCEPTOR => "java/interceptor.java",
    MIDDLEWARE => "java/middleware.java",
    ENTITY => "java/entity.java",
    DTO => "java/dto.java",
    EXCEPTION => "java/exception.java",
    VALIDATOR => "java/validator.java",
    ENUM => "java/enum.java",
    MIGRATION => "java/migration.sql",
    MIGRATION_DRAFT => "java/migration-draft.sql",
    MONGO_MIGRATION => "java/mongo-migration.java",
    MONGO_MIGRATION_ENCRYPT => "java/mongo-migration-encrypt.java",
    CLIENT => "java/client.java",
    CLIENT_TEST => "java/client-test.java",
    EVENT => "java/event.java",
    CONSUMER => "java/consumer.java",
    CONSUMER_TEST => "java/consumer-test.java",
    GRPC_PROTO => "java/grpc.proto",
    GRPC_SERVICE => "java/grpc.java",
    GRPC_TEST => "java/grpc-test.java",
    GRPC_CLIENT => "java/grpc-client.java",
    GRPC_CLIENT_TEST => "java/grpc-client-test.java",

    RES_MODULE => "resource/Module.java",
    RES_ENTITY => "resource/Entity.java",
    RES_CREATE => "resource/CreateRequest.java",
    RES_UPDATE => "resource/UpdateRequest.java",
    RES_NOT_FOUND => "resource/NotFoundException.java",
    RES_REPOSITORY => "resource/Repository.java",
    RES_SERVICE => "resource/Service.java",
    RES_CONTROLLER => "resource/Controller.java",
    RES_CONTROLLER_TEST => "resource/ControllerTest.java",
    RES_MIGRATION => "resource/migration.sql",
    RES_DATA_MODULE => "resource/DataModule.java",
    RES_DATA_ENTITY => "resource/DataEntity.java",
    RES_DATA_REPOSITORY => "resource/DataRepository.java",
    RES_DATA_SERVICE => "resource/DataService.java",
    RES_DATA_MIGRATION => "resource/data-migration.sql",
    RES_HEX_PORT => "resource/HexPort.java",
    RES_HEX_ADAPTER => "resource/HexAdapter.java",
    RES_HEX_SERVICE => "resource/HexService.java",
    RES_HEX_CONTROLLER => "resource/HexController.java",

    SECURITY_AUTH_MODULE => "security/AuthModule.java",
    MONGO_MODULE => "mongo/MongoModule.java",
    ACCESS_MODULE => "access/AccessModule.java",
    ACCESS_DATABASE_MODULE => "access/DatabaseModule.java",
    ACCOUNTS_MODULE => "accounts/AccountsModule.java",
    ACCOUNTS_CONTROLLER => "accounts/AccountsController.java",
    ACCOUNTS_TEST => "accounts/AccountsControllerTest.java",
    MFA_MODULE => "mfa/MfaModule.java",
    MFA_CONTROLLER => "mfa/MfaController.java",
    MFA_TEST => "mfa/MfaControllerTest.java",
    OTP_MODULE => "otp/OtpModule.java",
    OAUTH2_MODULE => "oauth2/OAuth2Module.java",
    OAUTH2_CONTROLLER => "oauth2/OAuth2Controller.java",
    OAUTH2_TEST => "oauth2/OAuth2ControllerTest.java",
    DEVICES_MODULE => "devices/DevicesModule.java",
    DEVICES_CONTROLLER => "devices/DevicesController.java",
    DEVICES_TEST => "devices/DevicesControllerTest.java",
    NETWORK_MODULE => "network/NetworkModule.java",
    WEBHOOKS_MODULE => "webhooks/WebhooksModule.java",
    WEBHOOKS_CONTROLLER => "webhooks/WebhookEndpointsController.java",
    WEBHOOKS_TEST => "webhooks/WebhookEndpointsControllerTest.java",
    CHAT_MODULE => "chat/ChatModule.java",
    CHAT_SOCKET => "chat/ChatSocket.java",
    CHAT_CONTROLLER => "chat/ChatController.java",
    CHAT_TEST => "chat/ChatControllerTest.java",
    CHAT_NOTICES => "chat/ChatNotices.java",
    CHAT_REPORTS_ADMIN => "chat/ChatReportsAdmin.java",
    CHAT_MESSAGE_NOTICE => "chat/ChatMessageNotice.java",
    CHAT_MENTION => "chat/ChatMention.java",
    NOTIFICATIONS_MODULE => "notifications/NotificationsModule.java",
    NOTIFICATIONS_CONTROLLER => "notifications/NotificationsController.java",
    NOTIFICATIONS_TEST => "notifications/NotificationsControllerTest.java",
    NOTIFICATIONS_ANNOUNCEMENT => "notifications/Announcement.java",
    FLAGS_MODULE => "flags/FlagsModule.java",
    ADMIN_CLASS => "admin/Admin.java",
    AUDIT_MODULE => "audit/AuditModule.java",
    FIREBASE_MODULE => "firebase/FirebaseModule.java",
    PUSH_MODULE => "firebase/PushModule.java",
    PUSH_TOKENS_CONTROLLER => "firebase/PushTokensController.java",
    PUSH_TOKENS_TEST => "firebase/PushTokensControllerTest.java",
    FLAGS_CONTROLLER => "flags/FlagsController.java",
    FLAGS_TEST => "flags/FlagsControllerTest.java",
    REDIS_MODULE => "redis/RedisModule.java",
    KAFKA_MODULE => "kafka/KafkaModule.java",
    KAFKA_DATABASE_MODULE => "kafka/DatabaseKafkaModule.java",
    KAFKA_MONGO_MODULE => "kafka/MongoKafkaModule.java",
    SCHEDULER_REDIS_MODULE => "scheduler/RedisSchedulerModule.java",
    SCHEDULER_DATABASE_MODULE => "scheduler/DatabaseSchedulerModule.java",
    LOCKS_DATABASE_MODULE => "locks/DatabaseLocksModule.java",
    LOCKS_MONGO_MODULE => "locks/MongoLocksModule.java",
    LOCKS_REDIS_MODULE => "locks/RedisLocksModule.java",
    LOCKS_MEMORY_MODULE => "locks/MemoryLocksModule.java",
    QUEUE_REDIS_MODULE => "queue/RedisQueueModule.java",
    QUEUE_DATABASE_MODULE => "queue/DatabaseQueueModule.java",
    QUEUE_MEMORY_MODULE => "queue/MemoryQueueModule.java",
    STORAGE_MODULE => "storage/StorageModule.java",
    AI_MODULE => "ai/AiModule.java",
    TEMPLATE_MODULE => "template/TemplateModule.java",
    JTE_LAYOUT => "template/layout.jte",
    JTE_WELCOME => "template/welcome.jte",
    HBS_LAYOUT => "template/layout.hbs",
    HBS_WELCOME => "template/welcome.hbs",
    MAIL_MODULE => "mail/MailModule.java",
    MAIL_WELCOME_JTE => "mail/welcome.jte",
    MAIL_WELCOME_HBS => "mail/welcome.hbs",

    P_SETTINGS => "project/settings.gradle.kts",
    P_BUILD => "project/build.gradle.kts",
    P_MARLIN => "project/marlin.yml",
    P_GITIGNORE => "project/gitignore",
    P_ENV => "project/env.example",
    P_MAIN => "project/Main.java",
    P_APP_MODULE => "project/AppModule.java",
    P_HELLO_MODULE => "project/HelloModule.java",
    P_HELLO_CONTROLLER => "project/HelloController.java",
    P_HELLO_TEST => "project/HelloControllerTest.java",
    P_ACCESS_TEST => "project/AccessTest.java",
    P_APPLICATION => "project/application.yml",
    P_APPLICATION_DEV => "project/application-dev.yml",
    P_APPLICATION_PROD => "project/application-prod.yml",
    P_APPLICATION_TEST => "project/application-test.yml",
    P_README => "project/README.md",
    P_AGENTS => "project/AGENTS.md",
    P_GRADLEW => "project/gradlew",
    P_GRADLEW_BAT => "project/gradlew.bat",

    W_SETTINGS => "workspace/settings.gradle.kts",
    W_MARLIN => "workspace/marlin.yml",
    W_VERSIONS => "workspace/gradle/libs.versions.toml",
    W_LOGIC_SETTINGS => "workspace/build-logic/settings.gradle.kts",
    W_LOGIC_BUILD => "workspace/build-logic/build.gradle.kts",
    W_LOGIC_JAVA => "workspace/build-logic/src/main/kotlin/marlin.java.gradle.kts",
    W_LOGIC_APP => "workspace/build-logic/src/main/kotlin/marlin.app.gradle.kts",
    W_LOGIC_LIBRARY => "workspace/build-logic/src/main/kotlin/marlin.library.gradle.kts",
    W_GITIGNORE => "workspace/gitignore",
    W_README => "workspace/README.md",
    W_AGENTS => "workspace/AGENTS.md",
    W_APP_BUILD => "workspace/app-build.gradle.kts",
    W_LIB_BUILD => "workspace/library-build.gradle.kts",
    W_LIB_MARLIN => "workspace/library-marlin.yml",
    W_LIB_MODULE => "workspace/LibraryModule.java",
    W_LIB_SERVICE => "workspace/LibraryService.java",
    W_LIB_TEST => "workspace/LibraryServiceTest.java",
    W_LIB_APPLICATION_TEST => "workspace/library-application-test.yml",
}

/// The marlin-access tables; the framework's copy, so the migration and DatabaseAccessSource agree.
pub const ACCESS_MIGRATION: &str = include_str!("../templates/migrations/marlin_access.sql");

/// The marlin-accounts tables; the framework's copy, so the migration and the database stores agree.
pub const ACCOUNTS_MIGRATION: &str = include_str!("../templates/migrations/marlin_accounts.sql");

/// The second-factor tables `marlin add mfa` copies; the framework's copy, so the migration and DatabaseSecondFactorStore agree.
pub const MFA_MIGRATION: &str = include_str!("../templates/migrations/marlin_mfa.sql");

/// The marlin_one_time_codes table, for `marlin add otp`, `mfa` and `oauth2`; the framework's copy, so it and DatabaseOneTimeCodeStore agree.
pub const ONE_TIME_CODES_MIGRATION: &str = include_str!("../templates/migrations/marlin_one_time_codes.sql");

/// The marlin_sessions table for DatabaseSessionStore; its own migration so apps that added accounts earlier get it on rerun.
pub const SESSIONS_MIGRATION: &str = include_str!("../templates/migrations/marlin_sessions.sql");

/// The marlin_external_identities table for DatabaseExternalIdentityStore; the framework's copy, so the two agree.
pub const OAUTH2_MIGRATION: &str = include_str!("../templates/migrations/marlin_oauth2.sql");

/// The marlin_devices tables for DatabaseDeviceStore; the framework's copy, so the two agree.
pub const DEVICES_MIGRATION: &str = include_str!("../templates/migrations/marlin_devices.sql");

/// The marlin_network_sightings table for DatabaseSightingStore; the framework's copy, so the two agree.
pub const NETWORK_MIGRATION: &str = include_str!("../templates/migrations/marlin_network.sql");

/// The marlin_webhook_* tables for DatabaseWebhookStore; the framework's copy, so the two agree.
pub const WEBHOOKS_MIGRATION: &str = include_str!("../templates/migrations/marlin_webhooks.sql");

/// The marlin_flags table for DatabaseFlagStore; the framework's copy, so the two agree.
pub const CHAT_MIGRATION: &str = include_str!("../templates/migrations/marlin_chat.sql");
pub const NOTIFICATIONS_MIGRATION: &str = include_str!("../templates/migrations/marlin_notifications.sql");
pub const PUSH_TOKENS_MIGRATION: &str = include_str!("../templates/migrations/marlin_push_tokens.sql");
pub const FLAGS_MIGRATION: &str = include_str!("../templates/migrations/marlin_flags.sql");

/// The marlin_audit_log table that @Audited tables write to; the framework's copy, so the two agree.
pub const AUDIT_MIGRATION: &str = include_str!("../templates/migrations/marlin_audit_log.sql");

/// The marlin_job_runs table for DatabaseJobLock; the framework's copy, so the two agree.
pub const SCHEDULER_MIGRATION: &str = include_str!("../templates/migrations/marlin_scheduler.sql");
pub const LOCKS_MIGRATION: &str = include_str!("../templates/migrations/marlin_locks.sql");

/// The marlin_queue_jobs table for DatabaseQueueStore; the framework's copy, so the two agree.
pub const QUEUE_MIGRATION: &str = include_str!("../templates/migrations/marlin_queue.sql");
/// The trace column marlin_queue_jobs gained with ADR 0076, for tables made before it.
pub const QUEUE_TRACE_MIGRATION: &str = include_str!("../templates/migrations/marlin_queue_trace.sql");

/// The marlin_outbox table for DatabaseOutbox; the framework's copy, so the two agree.
pub const KAFKA_MIGRATION: &str = include_str!("../templates/migrations/marlin_outbox.sql");

pub const GRADLE_WRAPPER_JAR: &[u8] = include_bytes!("../templates/gradle-wrapper.jar");

pub const GRADLE_WRAPPER_PROPERTIES: &str = "distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\\://services.gradle.org/distributions/gradle-9.1.0-bin.zip
networkTimeout=10000
validateDistributionUrl=true
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
";

/// Replaces `{{key}}` placeholders.
pub fn fill(template: &str, values: &[(&str, &str)]) -> String {
    let mut out = template.to_string();
    for (key, value) in values {
        out = out.replace(&format!("{{{{{key}}}}}"), value);
    }
    out
}

#[cfg(test)]
mod tests {
    #[test]
    fn the_cli_and_the_framework_share_a_version() {
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../gradle.properties");
        let Ok(properties) = std::fs::read_to_string(path) else {
            return; // Built outside the repository (crates.io): nothing to compare.
        };
        let framework = properties.lines().find_map(|l| l.strip_prefix("version=")).map(str::trim);
        assert_eq!(
            framework,
            Some(super::MARLIN_VERSION),
            "cli/Cargo.toml's version and gradle.properties' version must match: new apps ask for the CLI's version"
        );
    }

    #[test]
    fn new_apps_use_maven_central_only_unless_asked() {
        assert!(!super::P_BUILD.contains("mavenLocal()"));
        assert!(super::P_BUILD.contains("{{mavenLocal}}    mavenCentral()"));
    }
}

/// `marlin add accounts`' request and response records, by class name. Each goes in the layout's dto folder.
pub const ACCOUNTS_DTOS: &[(&str, &str)] = &[
    ("AccountView", include_str!("../templates/accounts/dto/AccountView.java")),
    ("ChangePasswordRequest", include_str!("../templates/accounts/dto/ChangePasswordRequest.java")),
    ("RefreshRequest", include_str!("../templates/accounts/dto/RefreshRequest.java")),
    ("RegisterRequest", include_str!("../templates/accounts/dto/RegisterRequest.java")),
    ("SessionView", include_str!("../templates/accounts/dto/SessionView.java")),
    ("SignInRequest", include_str!("../templates/accounts/dto/SignInRequest.java")),
];

/// `marlin add mfa`'s request and response records, by class name. Each goes in the layout's dto folder.
pub const MFA_DTOS: &[(&str, &str)] = &[
    ("CodeSent", include_str!("../templates/mfa/dto/CodeSent.java")),
    ("ConfirmPhoneRequest", include_str!("../templates/mfa/dto/ConfirmPhoneRequest.java")),
    ("ConfirmRequest", include_str!("../templates/mfa/dto/ConfirmRequest.java")),
    ("PhoneRequest", include_str!("../templates/mfa/dto/PhoneRequest.java")),
    ("RecoveryCodes", include_str!("../templates/mfa/dto/RecoveryCodes.java")),
    ("SecondFactorRequest", include_str!("../templates/mfa/dto/SecondFactorRequest.java")),
    ("SendCodeRequest", include_str!("../templates/mfa/dto/SendCodeRequest.java")),
    ("StepUpCodeRequest", include_str!("../templates/mfa/dto/StepUpCodeRequest.java")),
    ("StepUpRequest", include_str!("../templates/mfa/dto/StepUpRequest.java")),
];

/// `marlin add oauth2`'s request and response records, by class name. Each goes in the layout's dto folder.
pub const OAUTH2_DTOS: &[(&str, &str)] = &[
    ("ExchangeRequest", include_str!("../templates/oauth2/dto/ExchangeRequest.java")),
    ("LinkStart", include_str!("../templates/oauth2/dto/LinkStart.java")),
    ("Providers", include_str!("../templates/oauth2/dto/Providers.java")),
];

/// The framework's migrations, copied into the crate because `cargo publish` packages only
/// `cli/`. A test keeps each copy equal to the framework's file.
#[cfg(test)]
mod migration_copies {
    const COPIES: &[(&str, &str)] = &[
        ("marlin_access.sql", "framework/marlin-access/src/main/resources/dev/blackmarlin/access/marlin_access.sql"),
        ("marlin_accounts.sql", "framework/marlin-accounts/src/main/resources/dev/blackmarlin/accounts/marlin_accounts.sql"),
        ("marlin_mfa.sql", "framework/marlin-accounts/src/main/resources/dev/blackmarlin/accounts/marlin_mfa.sql"),
        ("marlin_one_time_codes.sql", "framework/marlin-otp/src/main/resources/dev/blackmarlin/otp/marlin_one_time_codes.sql"),
        ("marlin_sessions.sql", "framework/marlin-accounts/src/main/resources/dev/blackmarlin/accounts/marlin_sessions.sql"),
        ("marlin_oauth2.sql", "framework/marlin-oauth2/src/main/resources/dev/blackmarlin/oauth2/marlin_oauth2.sql"),
        ("marlin_devices.sql", "framework/marlin-devices/src/main/resources/dev/blackmarlin/devices/marlin_devices.sql"),
        ("marlin_network.sql", "framework/marlin-network/src/main/resources/dev/blackmarlin/network/marlin_network.sql"),
        ("marlin_webhooks.sql", "framework/marlin-webhooks/src/main/resources/dev/blackmarlin/webhooks/marlin_webhooks.sql"),
        ("marlin_chat.sql", "framework/marlin-chat/src/main/resources/dev/blackmarlin/chat/marlin_chat.sql"),
        ("marlin_notifications.sql",
            "framework/marlin-notifications/src/main/resources/dev/blackmarlin/notifications/marlin_notifications.sql"),
        ("marlin_push_tokens.sql", "framework/marlin-firebase/src/main/resources/dev/blackmarlin/firebase/marlin_push_tokens.sql"),
        ("marlin_flags.sql", "framework/marlin-flags/src/main/resources/dev/blackmarlin/flags/marlin_flags.sql"),
        ("marlin_audit_log.sql", "framework/marlin-audit/src/main/resources/dev/blackmarlin/audit/marlin_audit_log.sql"),
        ("marlin_scheduler.sql", "framework/marlin-scheduler/src/main/resources/dev/blackmarlin/scheduler/marlin_scheduler.sql"),
        ("marlin_locks.sql", "framework/marlin-locks/src/main/resources/dev/blackmarlin/locks/marlin_locks.sql"),
        ("marlin_queue.sql", "framework/marlin-queue/src/main/resources/dev/blackmarlin/queue/marlin_queue.sql"),
        ("marlin_queue_trace.sql", "framework/marlin-queue/src/main/resources/dev/blackmarlin/queue/marlin_queue_trace.sql"),
        ("marlin_outbox.sql", "framework/marlin-kafka/src/main/resources/dev/blackmarlin/kafka/marlin_outbox.sql"),
    ];

    #[test]
    fn each_copy_matches_the_frameworks_migration() {
        let cli = std::path::Path::new(env!("CARGO_MANIFEST_DIR"));
        let Some(repo) = cli.parent().filter(|r| r.join("framework").is_dir()) else {
            return; // a packaged crate has no framework folder beside it
        };
        for (copy, source) in COPIES {
            let original = std::fs::read_to_string(repo.join(source)).unwrap();
            let kept = std::fs::read_to_string(cli.join("templates/migrations").join(copy)).unwrap();
            assert!(
                kept == original,
                "cli/templates/migrations/{copy} differs from {source}. Copy it again: cp {source} cli/templates/migrations/{copy}"
            );
        }
    }
}
