package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.RoundEnvironment;
import javax.annotation.processing.SupportedAnnotationTypes;
import javax.annotation.processing.SupportedOptions;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.type.WildcardType;
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;
import javax.tools.FileObject;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;

/**
 * Turns {@code @Module} classes into readable wiring at compile time.
 *
 * <p>For each module it checks the graph (missing providers, unexported dependencies, cycles,
 * route parameters) and writes {@code <Module>_Wiring.java}. At the end it writes
 * {@code META-INF/marlin/marlin-metadata.json}, which the CLI, the Dev UI and OpenAPI read, and
 * registers each wiring with {@link java.util.ServiceLoader}.
 */
@SupportedAnnotationTypes({"dev.blackmarlin.annotations.Module", "dev.blackmarlin.annotations.Controller",
    "dev.blackmarlin.annotations.ContractStub",
    "dev.blackmarlin.annotations.Config", "dev.blackmarlin.annotations.Builder", "dev.blackmarlin.annotations.With",
    "dev.blackmarlin.annotations.Mapper",
    "dev.blackmarlin.annotations.Idempotent", "dev.blackmarlin.annotations.RateLimit", "dev.blackmarlin.annotations.NoCompression", "dev.blackmarlin.annotations.Transactional",
    "dev.blackmarlin.annotations.Reads", "dev.blackmarlin.annotations.Changes",
    "dev.blackmarlin.annotations.QueryBudget",
    "dev.blackmarlin.annotations.RoleCatalog", "dev.blackmarlin.annotations.PermissionCatalog",
    "dev.blackmarlin.annotations.RoleGroup.Members", "dev.blackmarlin.annotations.RoleGroup.Stored",
    "dev.blackmarlin.annotations.PermissionGroup.Members", "dev.blackmarlin.annotations.PermissionGroup.Stored",
    "dev.blackmarlin.data.Repository", "dev.blackmarlin.data.Stored", "dev.blackmarlin.data.StoredLowercase", "dev.blackmarlin.client.HttpClient",
    "dev.blackmarlin.scheduler.Cron", "dev.blackmarlin.scheduler.Every",
    "dev.blackmarlin.scheduler.Cron.List", "dev.blackmarlin.scheduler.Every.List", "dev.blackmarlin.queue.Worker", "dev.blackmarlin.locks.Leader",
    "dev.blackmarlin.events.OnEvent",
    "dev.blackmarlin.webhooks.VerifyWebhook", "dev.blackmarlin.flags.Flag",
    "dev.blackmarlin.cache.Cached", "dev.blackmarlin.cache.CacheEvict", "dev.blackmarlin.cache.CacheEvict.List",
    "dev.blackmarlin.kafka.Event", "dev.blackmarlin.kafka.Consumer", "dev.blackmarlin.notifications.Notification",
    "dev.blackmarlin.mongo.Document",
    "dev.blackmarlin.mongo.Repository", "dev.blackmarlin.mongo.Migration", "dev.blackmarlin.mongo.OnChange",
    "dev.blackmarlin.grpc.GrpcService",
    "dev.blackmarlin.grpc.GrpcClient", "dev.blackmarlin.sockets.Socket", "dev.blackmarlin.sockets.OnOpen",
    "dev.blackmarlin.sockets.OnMessage", "dev.blackmarlin.sockets.OnClose", "dev.blackmarlin.sockets.OnText",
    "dev.blackmarlin.sockets.OnBinary", "dev.blackmarlin.sockets.Presence", "dev.blackmarlin.sockets.Sends",
    "dev.blackmarlin.sockets.Sends.List", "dev.blackmarlin.annotations.ErrorStatus",
    "dev.blackmarlin.annotations.NotRetryable"})
@SupportedOptions({SchemaCheck.SCHEMA_OPTION, SchemaCheck.MIGRATIONS_OPTION, SchemaCheck.SYNC_OPTION,
    SchemaCheck.DRAFT_OPTION})
public final class MarlinProcessor extends AbstractProcessor {

    static final String VERSION = "0.1.0";
    private static final String A = "dev.blackmarlin.annotations.";
    private static final String CONTEXT = "dev.blackmarlin.core.http.Context";
    private static final String GUARD = "dev.blackmarlin.core.http.Guard";
    private static final String VERIFY_WEBHOOK = "dev.blackmarlin.webhooks.VerifyWebhook";
    private static final String FLAG = "dev.blackmarlin.flags.Flag";
    private static final String CURRENT_USER = "dev.blackmarlin.core.access.CurrentUser";
    private static final String ACCESS_RULE = "dev.blackmarlin.core.access.AccessRule";
    private static final String ACCESS_CHECK = "dev.blackmarlin.core.access.AccessCheck";
    private static final String PRINCIPAL = "dev.blackmarlin.core.access.Principal";
    private static final String RULE = "dev.blackmarlin.core.access.Rule";
    private static final String ACCESS_GROUP = "dev.blackmarlin.core.access.AccessGroup";

    /** A role or permission group, defined on a String constant with @RoleGroup.Members or .Stored. */
    record Group(String name, boolean role, List<String> members, boolean stored) {

        String expression() {
            return stored ? ACCESS_GROUP + ".stored(" + q(name) + ")"
                : ACCESS_GROUP + ".of(" + q(name) + ", " + Access.strings(members) + ")";
        }

        /** As AccessRule.Requirement describes it: "ENGINEERING (BACKEND or FRONTEND)". */
        String describe() {
            return stored ? name + " (members in database)" : name + " (" + String.join(role ? " or " : " and ", members) + ")";
        }

        String json() {
            return "{\"name\":" + q(name) + ",\"kind\":" + q(role ? "role" : "permission") + ",\"members\":" + qList(members)
                + ",\"stored\":" + stored + "}";
        }
    }

    /**
     * A route's access rule, as the processor reads it from @Public, @Authenticated, @Roles and
     * @Permission. {@code allPermissions} is @Permission's match, which covers its names and rules.
     */
    record Access(boolean isPublic, List<String> roles, boolean allRoles, List<String> permissions, boolean allPermissions,
                  List<TypeElement> rules, String param, List<Group> roleGroups, boolean allRoleGroups,
                  List<Group> permissionGroups, boolean allPermissionGroups, String secondFactor, boolean fromDefault) {

        static Access open() {
            return new Access(true, List.of(), false, List.of(), false, List.of(), "", List.of(), false, List.of(), false, null, false);
        }

        /** Any signed-in caller, because the root module's @Authenticated is the app's default (ADR 0034). */
        static Access appDefault() {
            return new Access(false, List.of(), false, List.of(), false, List.of(), "", List.of(), false, List.of(), false, null, true);
        }

        /** With @SecondFactor: "" for any time, or an ISO duration such as PT10M. */
        Access withSecondFactor(String within) {
            return new Access(isPublic, roles, allRoles, permissions, allPermissions, rules, param, roleGroups, allRoleGroups,
                permissionGroups, allPermissionGroups, within, fromDefault);
        }

        /**
         * The AccessRule the generated wiring builds. Permission names that a rule could stand in
         * for (match ANY) are checked with the rules, inside the handler, instead.
         */
        String ruleExpression() {
            StringBuilder rule = new StringBuilder(ACCESS_RULE + ".authenticated()");
            if (!roles.isEmpty()) {
                rule.append(allRoles ? ".allRoles(" : ".anyRole(").append(strings(roles)).append(")");
            }
            if (!permissions.isEmpty() && (rules.isEmpty() || allPermissions)) {
                rule.append(allPermissions ? ".allPermissions(" : ".anyPermission(").append(strings(permissions)).append(")");
            }
            if (!roleGroups.isEmpty()) {
                rule.append(allRoleGroups ? ".allRoleGroups(" : ".anyRoleGroup(").append(groups(roleGroups)).append(")");
            }
            if (!permissionGroups.isEmpty()) {
                rule.append(allPermissionGroups ? ".allPermissionGroups(" : ".anyPermissionGroup(")
                    .append(groups(permissionGroups)).append(")");
            }
            if (secondFactor != null) {
                rule.append(secondFactor.isEmpty() ? ".withSecondFactor()"
                    : ".withSecondFactor(java.time.Duration.parse(" + q(secondFactor) + "))");
            }
            return rule.toString();
        }

        /** The same words AccessRule.describe() uses at runtime, for comments, the CLI and OpenAPI. */
        String summary() {
            if (isPublic) {
                return "public";
            }
            List<String> parts = new ArrayList<>();
            if (!roles.isEmpty()) {
                parts.add(describe("role", roles, allRoles));
            }
            if (!permissions.isEmpty() || !rules.isEmpty()) {
                parts.add(permissionPart());
            }
            if (!roleGroups.isEmpty()) {
                parts.add(describe("role group", roleGroups.stream().map(Group::describe).toList(), allRoleGroups));
            }
            if (!permissionGroups.isEmpty()) {
                parts.add(describe("permission group", permissionGroups.stream().map(Group::describe).toList(),
                    allPermissionGroups));
            }
            String names = parts.isEmpty() ? "signed in" : String.join(", and ", parts);
            return secondFactor == null ? names : names + ", and " + secondFactorWords();
        }

        /** As AccessRule.SecondFactor.describe() says it. */
        private String secondFactorWords() {
            if (secondFactor.isEmpty()) {
                return "a second factor";
            }
            long seconds = java.time.Duration.parse(secondFactor).toSeconds();
            long[] sizes = {86400, 3600, 60, 1};
            String[] units = {"day", "hour", "minute", "second"};
            for (int i = 0; i < sizes.length; i++) {
                if (seconds % sizes[i] == 0) {
                    long n = seconds / sizes[i];
                    return "a second factor in the last " + n + " " + units[i] + (n == 1 ? "" : "s");
                }
            }
            throw new AssertionError();
        }

        /** "permission orders:read or rule OwnsOrder". */
        private String permissionPart() {
            List<String> items = new ArrayList<>();
            if (!permissions.isEmpty()) {
                items.add(describe("permission", permissions, allPermissions));
            }
            if (!rules.isEmpty()) {
                items.add(describe("rule", ruleNames(), allPermissions));
            }
            return String.join(allPermissions ? " and " : " or ", items);
        }

        /** What the in-handler check says is missing when it answers 403. */
        String handlerDenial() {
            return allPermissions ? describe("rule", ruleNames(), true) : permissionPart();
        }

        private List<String> ruleNames() {
            return rules.stream().map(r -> r.getSimpleName().toString()).toList();
        }

        String json() {
            return "{\"public\":" + isPublic
                + ",\"roles\":" + qList(roles) + ",\"rolesMatch\":" + q(allRoles ? "ALL" : "ANY")
                + ",\"permissions\":" + qList(permissions) + ",\"permissionsMatch\":" + q(allPermissions ? "ALL" : "ANY")
                + ",\"rules\":" + qList(rules.stream().map(r -> r.getQualifiedName().toString()).toList())
                + ",\"roleGroups\":[" + String.join(",", roleGroups.stream().map(Group::json).toList()) + "]"
                + ",\"roleGroupsMatch\":" + q(allRoleGroups ? "ALL" : "ANY")
                + ",\"permissionGroups\":[" + String.join(",", permissionGroups.stream().map(Group::json).toList()) + "]"
                + ",\"permissionGroupsMatch\":" + q(allPermissionGroups ? "ALL" : "ANY")
                + (secondFactor == null ? "" : ",\"secondFactor\":" + q(secondFactor.isEmpty() ? "any" : secondFactor))
                + (fromDefault ? ",\"from\":\"app default\"" : "")
                + ",\"summary\":" + q(summary()) + "}";
        }

        private static String groups(List<Group> groups) {
            return String.join(", ", groups.stream().map(Group::expression).toList());
        }

        private static String describe(String word, List<String> names, boolean all) {
            return (names.size() == 1 ? word : word + "s") + " " + String.join(all ? " and " : " or ", names);
        }

        static String strings(List<String> names) {
            return names.stream().map(MarlinProcessor::q).collect(java.util.stream.Collectors.joining(", "));
        }
    }

    /** Marks an element whose access annotations were reported as wrong. */
    private static final Access INVALID = new Access(false, List.of(), false, List.of(), false, List.of(), "", List.of(), false,
        List.of(), false, null, false);
    private static final String INTERCEPTOR = "dev.blackmarlin.core.http.Interceptor";
    private static final String IDEMPOTENCY = "dev.blackmarlin.core.http.IdempotencyInterceptor";
    private static final String RATE_LIMIT = "dev.blackmarlin.core.http.RateLimitInterceptor";
    private static final String PARAM_RESOLVER = "dev.blackmarlin.core.http.ParamResolver";
    private static final String PROMISE = "dev.blackmarlin.core.async.Promise";
    private static final String RESPONSE = "dev.blackmarlin.core.http.Response";
    private static final String CHECK = "dev.blackmarlin.core.validation.Check";
    private static final String VIOLATIONS = "dev.blackmarlin.core.validation.Violations";
    private static final String EVENT_STREAM = "dev.blackmarlin.core.http.EventStream";
    private static final Set<String> CORE_TYPES = Set.of(
        "dev.blackmarlin.core.config.Config",
        "dev.blackmarlin.core.config.ConfigReloader",
        "dev.blackmarlin.core.MarlinApp",
        "dev.blackmarlin.core.inject.Container",
        // Apps inject it to record their own counters, gauges and timers.
        "dev.blackmarlin.core.metrics.Metrics",
        // Where routes' event streams subscribe and the app publishes to them (ADR 0064).
        "dev.blackmarlin.core.http.EventChannels",
        // Tells clients' caches what changed, such as from a job (ADR 0043).
        "dev.blackmarlin.core.http.LiveChanges",
        // The caller's device and network (ADR 0059), empty until marlin-devices and marlin-network fill them in.
        "dev.blackmarlin.core.client.DeviceContext",
        "dev.blackmarlin.core.client.NetworkContext",
        "dev.blackmarlin.core.client.ClientContext",
        // Created on first use from the container, like the app's jobs; generated subclasses of @Cached classes take it.
        TransactionalSubclass.CACHES,
        // Created on first use from the container too; providers inject it to emit events (ADR 0089).
        AppEventListeners.APP_EVENTS,
        // Created on first use as well; sockets and providers inject it to send to rooms (ADR 0069).
        SocketClasses.SOCKETS);
    private static final Map<String, String> HTTP_ANNOTATIONS = new LinkedHashMap<>();

    static {
        HTTP_ANNOTATIONS.put(A + "Get", "GET");
        HTTP_ANNOTATIONS.put(A + "Post", "POST");
        HTTP_ANNOTATIONS.put(A + "Put", "PUT");
        HTTP_ANNOTATIONS.put(A + "Patch", "PATCH");
        HTTP_ANNOTATIONS.put(A + "Delete", "DELETE");
    }

    private static final Pattern PATH_PARAM = Pattern.compile("\\{([A-Za-z0-9_]+)}");
    private static final Pattern CACHE_TAG = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]*");

    private final List<String> wirings = new ArrayList<>();
    private final List<String> moduleJson = new ArrayList<>();
    private final List<String> routeJson = new ArrayList<>();
    /** Cache tags (ADR 0043): those GET routes read, and the first route that changes each. */
    private final Set<String> readTags = new HashSet<>();
    /** Request body records already checked for double money, so a record in several routes warns once. */
    private final Set<String> floatWarned = new HashSet<>();
    private final Map<String, Element> changedTags = new LinkedHashMap<>();
    private final Map<String, String> schemaJson = new TreeMap<>();
    // Enum constants by enum, and public methods by provider class: for `marlin g test` and OpenAPI.
    private final Map<String, String> enumJson = new TreeMap<>();
    /** Sealed interfaces by name, each with the types it permits, which are sent as themselves. */
    private final Map<String, String> unionJson = new TreeMap<>();
    private final Map<String, String> serviceJson = new TreeMap<>();
    private final Set<String> listedControllers = new HashSet<>();
    private final Map<String, Element> seenControllers = new LinkedHashMap<>();
    /** gRPC services (ADR 0037): checked once each, and their metadata. */
    private GrpcServices grpc;
    private final Map<String, GrpcServices.Service> grpcChecked = new HashMap<>();
    private final Set<String> grpcFailed = new HashSet<>();
    private final Map<String, String> grpcJson = new LinkedHashMap<>();
    /** Each {@code @Socket} class for marlin-metadata.json's {@code sockets}, by path (ADR 0069). */
    private final Map<String, String> socketJson = new LinkedHashMap<>();
    /** {@code @GrpcClient} providers for the metadata, by module and method. */
    private final Map<String, String> grpcClientsJson = new LinkedHashMap<>();
    private final Set<String> transactionalProviders = new HashSet<>();
    private final Map<String, Element> seenTransactional = new LinkedHashMap<>();
    // Names from @RoleCatalog and @PermissionCatalog classes; checked only once a catalog exists.
    private final Set<String> roleCatalog = new TreeSet<>();
    private final Set<String> permissionCatalog = new TreeSet<>();
    private final List<String> roleCatalogClasses = new ArrayList<>();
    private final List<String> permissionCatalogClasses = new ArrayList<>();
    // Groups by name, from @RoleGroup.Members/.Stored and @PermissionGroup.Members/.Stored constants.
    private final Map<String, Group> roleGroups = new TreeMap<>();
    private final Map<String, Group> permissionGroups = new TreeMap<>();
    private boolean finished;
    private Validation validation;
    private ConfigRecordGenerator configRecords;
    private RecordBuilders recordBuilders;
    /** {@code @Config} record → the modules whose {@code config} lists it, by name; more than one is an error. */
    private final Map<String, List<String>> configOwners = new HashMap<>();
    private TransactionalSubclass transactional;
    private CacheChecks cacheChecks;
    private ErrorRules errorRules;
    /** Each mapped exception's ErrorMapper, so two for one exception fail the build. */
    private final Map<String, String> errorMappers = new HashMap<>();
    /**
     * The exceptions each route declares in {@code throws} (ADR 0051), by the placeholder in its
     * route entry. Mappers can be listed by any module, so the entries are finished when the
     * metadata is written.
     */
    private final List<List<DeclaredError>> routeErrors = new ArrayList<>();

    /**
     * An exception a route declares: its class and superclasses, nearest first, and the nearest
     * {@code @ErrorStatus} among them (its index in {@code lineage}, or -1).
     */
    private record DeclaredError(String exception, List<String> lineage, int statusAt, int status, String title, String type) {
    }

    private static final String ERRORS_MARK = "\u0000errors:";

    private RepositoryGenerator repositories;
    private AdminClasses admins;
    private MongoRepositoryGenerator mongoRepositories;
    private MongoMigrationProcessor mongoMigrations;
    private final Set<String> listedRepositories = new HashSet<>();
    private final Map<String, Element> seenRepositories = new LinkedHashMap<>();
    private final Set<String> listedMongoRepositories = new HashSet<>();
    private final Map<String, Element> seenMongoRepositories = new LinkedHashMap<>();
    private boolean sawModule;

    private ScheduledJobs scheduled;
    /** Checked job methods; null for one with errors, so each is reported once. */
    private final Map<Element, ScheduledJobs.Method> jobMethods = new HashMap<>();
    private final Map<String, Element> seenJobOwners = new LinkedHashMap<>();
    private final Set<String> wiredJobOwners = new HashSet<>();
    private final Map<String, String> jobNames = new HashMap<>();
    private QueueWorkers queueWorkers;
    private final Map<Element, QueueWorkers.Method> workerMethods = new HashMap<>();
    private final Map<String, Element> seenWorkerOwners = new LinkedHashMap<>();
    private final Set<String> wiredWorkerOwners = new HashSet<>();
    private AppEventListeners appEventListeners;
    private MapperGenerator mappers;
    private final Map<Element, AppEventListeners.Method> listenerMethods = new HashMap<>();
    private final Map<String, Element> seenListenerOwners = new LinkedHashMap<>();
    private final Set<String> wiredListenerOwners = new HashSet<>();
    /** The wired {@code @OnEvent} listeners for {@code appEvents} in the metadata, by event type, then by source. */
    private final Map<String, Map<String, String>> appEventJson = new java.util.TreeMap<>();
    private final Map<String, String> workerQueues = new HashMap<>();
    /** Modules whose routes fall back to their root module's @Authenticated (ADR 0034): the root and what it imports. */
    private final Set<String> defaultModules = new HashSet<>();
    /** The modules this compilation wires, and the modules they import (ADR 0056). */
    private final Set<String> ownModules = new TreeSet<>();
    /** Every @Module in this compilation, wired or not: a module that failed a check isn't a library's. */
    private final Set<String> sourceModules = new HashSet<>();
    /** The @Module classes compiled in this round, so a missing dependency can name the module that exports it. */
    private List<TypeElement> roundModules = List.of();
    /** Errors already printed, by element and message. */
    private final Set<Reported> reported = new HashSet<>();
    private final Set<String> importedModules = new LinkedHashSet<>();
    /** The @Global modules this compilation's modules reach through imports (ADR 0057), with what each exports. */
    private final Map<String, List<String>> globalExports = new LinkedHashMap<>();
    /** For each global module, every module it imports, directly or not: those start before it. */
    private final Map<String, Set<String>> globalImports = new HashMap<>();
    /** @Global modules compiled now that no module imports, with what each exports, for the "needs" message. */
    private final Map<String, List<String>> unimportedGlobals = new LinkedHashMap<>();
    private LeaderMethods leaderMethods;
    /** Checked @Leader methods; null for one with errors, so each is reported once. */
    private final Map<Element, LeaderMethods.Method> leaderChecks = new HashMap<>();
    private final Map<String, Element> seenLeaderOwners = new LinkedHashMap<>();
    private final Set<String> wiredLeaderOwners = new HashSet<>();
    private final Map<String, String> leaderNames = new HashMap<>();
    private MongoChangeListeners changeListeners;
    /** Checked @OnChange methods; null for one with errors, so each is reported once. */
    private final Map<Element, MongoChangeListeners.Method> changeMethods = new HashMap<>();
    private final Map<String, Element> seenChangeOwners = new LinkedHashMap<>();
    private final Set<String> wiredChangeOwners = new HashSet<>();
    private final Map<String, String> changeNames = new HashMap<>();
    private KafkaEvents kafka;
    private NotificationTypes notifications;
    private final Map<Element, KafkaEvents.Method> consumerMethods = new HashMap<>();
    private final Map<String, Element> seenConsumerOwners = new LinkedHashMap<>();
    private final Set<String> wiredConsumerOwners = new HashSet<>();
    private final Map<String, String> consumerGroups = new HashMap<>();

    /** Why {@code @UseGuards} can't go on a consumer (ADR 0050), and what to do instead. */
    static String guardsOnConsumers(String where) {
        return "@UseGuards on " + where + " can't work: an event has no caller to allow or deny, and the publisher was checked"
            + " when it published. Remove it; if the rule is about the event's content, use an interceptor that returns without"
            + " calling proceed() to skip the event.";
    }

    private ErrorRules errorRules() {
        if (errorRules == null) {
            errorRules = new ErrorRules(processingEnv);
        }
        return errorRules;
    }

    /** A public instance method of a {@code @GrpcService} class, which is an rpc (the class check reports any that isn't). */
    private static boolean rpcMethod(Element element) {
        return element instanceof ExecutableElement method && method.getModifiers().contains(Modifier.PUBLIC)
            && !method.getModifiers().contains(Modifier.STATIC) && GrpcServices.isService(method.getEnclosingElement());
    }

    /** A {@code @GrpcService} class, checked once; null after reporting what's wrong. */
    private GrpcServices.Service grpcService(TypeElement type) {
        String name = type.getQualifiedName().toString();
        if (grpcFailed.contains(name)) {
            return null;
        }
        GrpcServices.Service service = grpcChecked.get(name);
        if (service == null) {
            if (grpc == null) {
                grpc = new GrpcServices(processingEnv);
            }
            service = grpc.check(type, this::error);
            if (service == null) {
                grpcFailed.add(name);
            } else {
                grpcChecked.put(name, service);
            }
        }
        return service;
    }

    private KafkaEvents kafka() {
        if (kafka == null) {
            kafka = new KafkaEvents(processingEnv, validation());
        }
        return kafka;
    }

    /** The checked @Consumer methods of {@code type}, reporting each method's errors once. */
    private List<KafkaEvents.Method> consumersOf(TypeElement type) {
        List<KafkaEvents.Method> out = new ArrayList<>();
        for (Element member : processingEnv.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && KafkaEvents.isConsumer(member)) {
                if (!consumerMethods.containsKey(member)) {
                    consumerMethods.put(member, kafka().check((ExecutableElement) member, type, this::error));
                }
                KafkaEvents.Method m = consumerMethods.get(member);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** The checked @OnChange methods of {@code type}, reporting each method's errors once. */
    private List<MongoChangeListeners.Method> changeListenersOf(TypeElement type) {
        if (changeListeners == null) {
            changeListeners = new MongoChangeListeners(processingEnv);
        }
        List<MongoChangeListeners.Method> out = new ArrayList<>();
        for (Element member : processingEnv.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && MongoChangeListeners.annotated(member)) {
                if (!changeMethods.containsKey(member)) {
                    changeMethods.put(member, changeListeners.check((ExecutableElement) member, type, mongoRepositories(), this::error));
                }
                MongoChangeListeners.Method m = changeMethods.get(member);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /**
     * The app-wide access default (ADR 0034): {@code @Authenticated} on a root module, one no other
     * module imports, makes routes without a rule of their own need a signed-in caller, in the
     * root's wiring and in the wiring of every module it imports. Any other access annotation on a
     * module, or {@code @Authenticated} on a module something imports, fails the build.
     */
    private void findAppDefault(Set<? extends Element> annotated) {
        List<TypeElement> modules = annotated.stream().filter(e -> e.getKind() == ElementKind.CLASS)
            .map(TypeElement.class::cast).toList();
        Map<String, List<TypeElement>> importers = new HashMap<>();
        for (TypeElement module : modules) {
            for (TypeElement imported : classes(annotation(module, A + "Module"), "imports")) {
                importers.computeIfAbsent(imported.getQualifiedName().toString(), k -> new ArrayList<>()).add(module);
            }
        }
        for (TypeElement module : modules) {
            String name = module.getSimpleName().toString();
            for (String other : List.of("Public", "Roles", "Permission", "RoleGroup", "PermissionGroup")) {
                if (annotation(module, A + other) != null) {
                    error(module, "@" + other + " on " + name + " would be the app's default access rule, but only @Authenticated"
                        + " can be: " + (other.equals("Public") ? "a public default would open every route that forgot its rule."
                        : "a default role or permission hides which routes really need it.")
                        + " Put @" + other + " on the controllers or routes that need it, and @Authenticated on the root module if"
                        + " signed-in callers should be the default.");
                }
            }
            if (annotation(module, A + "Authenticated") == null) {
                continue;
            }
            List<TypeElement> by = importers.get(module.getQualifiedName().toString());
            if (by != null) {
                error(module, "@Authenticated on " + name + " sets the app's default access rule, so it goes on the root module,"
                    + " which nothing imports; " + by.getFirst().getSimpleName() + " imports " + name + ". Move @Authenticated to"
                    + " the root module, such as AppModule.");
                continue;
            }
            // The root and everything it imports, so a feature module's own wiring (as in slice tests) follows the app.
            List<TypeElement> queue = new ArrayList<>(List.of(module));
            while (!queue.isEmpty()) {
                TypeElement at = queue.removeLast();
                if (defaultModules.add(at.getQualifiedName().toString())) {
                    AnnotationMirror mirror = annotation(at, A + "Module");
                    if (mirror != null) {
                        queue.addAll(classes(mirror, "imports"));
                    }
                }
            }
        }
    }

    private boolean isGlobal(TypeElement module) {
        return annotation(module, A + "Global") != null;
    }

    /**
     * The @Global modules (ADR 0057): checks that only the root module (or another global one)
     * imports them, and records the globals this compilation reaches, so every module sees their
     * exports.
     */
    private void findGlobals(RoundEnvironment round, Set<? extends Element> annotated) {
        TypeElement globalAnnotation = processingEnv.getElementUtils().getTypeElement(A + "Global");
        if (globalAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(globalAnnotation)) {
                if (annotation(element, A + "Module") == null) {
                    error(element, "@Global goes on a @Module class: it makes the module's exports injectable in every module. Add"
                        + " @Module(...) to " + element.getSimpleName() + ", or remove @Global.");
                }
            }
        }
        List<TypeElement> modules = annotated.stream().filter(e -> e.getKind() == ElementKind.CLASS)
            .map(TypeElement.class::cast).toList();
        Set<String> imported = new HashSet<>();
        for (TypeElement module : modules) {
            classes(annotation(module, A + "Module"), "imports").forEach(t -> imported.add(t.getQualifiedName().toString()));
        }
        String root = modules.stream().filter(m -> !imported.contains(m.getQualifiedName().toString()) && !isGlobal(m))
            .map(m -> m.getSimpleName().toString()).findFirst().orElse("the root module");
        for (TypeElement module : modules) {
            if (!imported.contains(module.getQualifiedName().toString()) || isGlobal(module)) {
                continue;
            }
            for (TypeElement global : classes(annotation(module, A + "Module"), "imports")) {
                if (isGlobal(global)) {
                    error(module, module.getSimpleName() + " imports " + global.getSimpleName() + ", which is @Global: its exports can"
                        + " be injected in every module once the root module imports it. Remove " + global.getSimpleName() + " from "
                        + module.getSimpleName() + "'s imports, and import it in " + root + ".");
                }
            }
        }
        java.util.ArrayDeque<TypeElement> queue = new java.util.ArrayDeque<>(modules);
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            TypeElement at = queue.poll();
            AnnotationMirror mirror = annotation(at, A + "Module");
            if (mirror == null || !seen.add(at.getQualifiedName().toString())) {
                continue;
            }
            List<String> exports = classes(mirror, "exports").stream().map(t -> t.getQualifiedName().toString()).toList();
            if (isGlobal(at) && modules.contains(at) && !imported.contains(at.getQualifiedName().toString())) {
                unimportedGlobals.put(at.getQualifiedName().toString(), exports);
            } else if (isGlobal(at)) {
                globalExports.put(at.getQualifiedName().toString(), exports);
                globalImports.put(at.getQualifiedName().toString(), importClosure(at));
            }
            queue.addAll(classes(mirror, "imports"));
        }
    }

    /** Every module {@code module} imports, directly or through other modules. */
    private Set<String> importClosure(TypeElement module) {
        Set<String> out = new LinkedHashSet<>();
        java.util.ArrayDeque<TypeElement> queue = new java.util.ArrayDeque<>(classes(annotation(module, A + "Module"), "imports"));
        while (!queue.isEmpty()) {
            TypeElement at = queue.poll();
            AnnotationMirror mirror = annotation(at, A + "Module");
            if (mirror != null && out.add(at.getQualifiedName().toString())) {
                queue.addAll(classes(mirror, "imports"));
            }
        }
        return out;
    }

    /** The checked @Leader methods of {@code type}, reporting each method's errors once. */
    private List<LeaderMethods.Method> leadersOf(TypeElement type) {
        if (leaderMethods == null) {
            leaderMethods = new LeaderMethods(processingEnv);
        }
        List<LeaderMethods.Method> out = new ArrayList<>();
        for (Element member : processingEnv.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && LeaderMethods.annotated(member)) {
                if (!leaderChecks.containsKey(member)) {
                    leaderChecks.put(member, leaderMethods.check((ExecutableElement) member, type, this::error));
                }
                LeaderMethods.Method m = leaderChecks.get(member);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** The checked @OnEvent methods of {@code type}, reporting each method's errors once. */
    private List<AppEventListeners.Method> listenersOf(TypeElement type) {
        if (appEventListeners == null) {
            appEventListeners = new AppEventListeners(processingEnv);
        }
        List<AppEventListeners.Method> out = new ArrayList<>();
        for (Element member : processingEnv.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && AppEventListeners.annotated(member)) {
                if (!listenerMethods.containsKey(member)) {
                    listenerMethods.put(member, appEventListeners.check((ExecutableElement) member, type, this::error));
                }
                AppEventListeners.Method m = listenerMethods.get(member);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    /** The checked @Worker methods of {@code type}, reporting each method's errors once. */
    private List<QueueWorkers.Method> workersOf(TypeElement type) {
        if (queueWorkers == null) {
            queueWorkers = new QueueWorkers(processingEnv);
        }
        List<QueueWorkers.Method> out = new ArrayList<>();
        for (Element member : processingEnv.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && QueueWorkers.annotated(member)) {
                if (!workerMethods.containsKey(member)) {
                    workerMethods.put(member, queueWorkers.check((ExecutableElement) member, type, this::error));
                }
                QueueWorkers.Method m = workerMethods.get(member);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    private ScheduledJobs scheduled() {
        if (scheduled == null) {
            scheduled = new ScheduledJobs(processingEnv);
        }
        return scheduled;
    }

    /** The checked job methods of {@code type}, reporting each method's errors once. */
    private List<ScheduledJobs.Method> jobsOf(TypeElement type) {
        List<ScheduledJobs.Method> out = new ArrayList<>();
        for (Element member : processingEnv.getElementUtils().getAllMembers(type)) {
            if (member.getKind() == ElementKind.METHOD && ScheduledJobs.annotated(member)) {
                if (!jobMethods.containsKey(member)) {
                    jobMethods.put(member, scheduled().check((ExecutableElement) member, type, this::error));
                }
                ScheduledJobs.Method m = jobMethods.get(member);
                if (m != null) {
                    out.add(m);
                }
            }
        }
        return out;
    }

    private HttpClientGenerator clients;
    private final Set<String> listedClients = new HashSet<>();
    private final Map<String, Element> seenClients = new LinkedHashMap<>();

    private MapperGenerator mappers() {
        if (mappers == null) {
            mappers = new MapperGenerator(processingEnv);
        }
        return mappers;
    }

    private HttpClientGenerator clients() {
        if (clients == null) {
            clients = new HttpClientGenerator(processingEnv);
        }
        return clients;
    }

    private AdminClasses admins() {
        if (admins == null) {
            admins = new AdminClasses(processingEnv);
        }
        return admins;
    }

    private RepositoryGenerator repositories() {
        if (repositories == null) {
            repositories = new RepositoryGenerator(processingEnv);
        }
        return repositories;
    }

    private MongoRepositoryGenerator mongoRepositories() {
        if (mongoRepositories == null) {
            mongoRepositories = new MongoRepositoryGenerator(processingEnv, validation());
        }
        return mongoRepositories;
    }

    private TransactionalSubclass transactional() {
        if (transactional == null) {
            transactional = new TransactionalSubclass(processingEnv);
        }
        return transactional;
    }

    private Forms forms;

    private Forms forms() {
        if (forms == null) {
            forms = new Forms(processingEnv);
        }
        return forms;
    }

    private ConfigRecordGenerator configRecords() {
        if (configRecords == null) {
            configRecords = new ConfigRecordGenerator(processingEnv, validation());
        }
        return configRecords;
    }

    /** Whether {@code type} names a {@code @Config} record, which wiring reads instead of a module providing it. */
    private boolean isConfigRecord(String type) {
        TypeElement element = processingEnv.getElementUtils().getTypeElement(type);
        return element != null && ConfigRecordGenerator.applies(element);
    }

    private Validation validation() {
        if (validation == null) {
            validation = new Validation(processingEnv);
        }
        return validation;
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latestSupported();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        if (recordBuilders == null) {
            recordBuilders = new RecordBuilders(processingEnv);
        }
        // Builders and withers stand alone: no module or wiring needs them (ADR 0067).
        recordBuilders.process(round, this::error);
        if (mongoMigrations == null) {
            mongoMigrations = new MongoMigrationProcessor(processingEnv);
        }
        mongoMigrations.collect(round, this::error);
        // Catalogs first, so the routes of this round are checked against them.
        catalog(round, "RoleCatalog", roleCatalog, roleCatalogClasses);
        catalog(round, "PermissionCatalog", permissionCatalog, permissionCatalogClasses);
        groups(round, true);
        groups(round, false);
        // Enums the app stores by lowercase name (ADR 0102), before anything asks how an enum is stored.
        TypeElement lowercaseAnnotation = processingEnv.getElementUtils().getTypeElement(StoredEnums.LOWERCASE);
        if (lowercaseAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(lowercaseAnnotation)) {
                StoredEnums.storeLowercase(processingEnv, element).forEach(problem -> error(element, problem));
                for (TypeElement type : StoredEnums.lowercaseEnums(processingEnv, element)) {
                    StoredEnums.info(processingEnv, type)
                        .ifPresent(info -> repositories().storedEnums().ensure(info, element, this::error));
                }
            }
        }
        // Enums with @Stored values get their mapping even before an entity uses them, for Db queries.
        TypeElement storedAnnotation = processingEnv.getElementUtils().getTypeElement(StoredEnums.STORED);
        if (storedAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(storedAnnotation)) {
                if (element.getEnclosingElement() instanceof TypeElement type) {
                    StoredEnums.info(processingEnv, type)
                        .ifPresent(info -> repositories().storedEnums().ensure(info, null, this::error));
                }
            }
        }
        // Repositories first: each gets its implementation whether or not a module lists it, so apps
        // without modules can create one with new Orders_Impl(db).
        TypeElement repositoryAnnotation = processingEnv.getElementUtils().getTypeElement(RepositoryGenerator.REPOSITORY);
        if (repositoryAnnotation != null) {
            repositories().round(round.getElementsAnnotatedWith(repositoryAnnotation));
            for (Element element : round.getElementsAnnotatedWith(repositoryAnnotation)) {
                seenRepositories.putIfAbsent(qualified(element), element);
                if (element instanceof TypeElement type) {
                    repositories().ensure(type, this::error);
                }
            }
        }
        TypeElement mongoDocument = processingEnv.getElementUtils().getTypeElement(MongoRepositoryGenerator.DOCUMENT);
        if (mongoDocument != null) {
            for (Element element : round.getElementsAnnotatedWith(mongoDocument)) {
                if (element instanceof TypeElement type) {
                    mongoRepositories().ensureDocument(type, this::error);
                }
            }
        }
        TypeElement mongoRepository = processingEnv.getElementUtils().getTypeElement(MongoRepositoryGenerator.REPOSITORY);
        if (mongoRepository != null) {
            for (Element element : round.getElementsAnnotatedWith(mongoRepository)) {
                seenMongoRepositories.putIfAbsent(qualified(element), element);
                if (element instanceof TypeElement type) {
                    mongoRepositories().ensureRepository(type, this::error);
                }
            }
        }
        // Mappers too: new OrderMapper_Impl() works without a module (ADR 0091).
        TypeElement mapperAnnotation = processingEnv.getElementUtils().getTypeElement(MapperGenerator.MAPPER);
        if (mapperAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(mapperAnnotation)) {
                if (element instanceof TypeElement type) {
                    mappers().ensure(type, this::error);
                }
            }
        }
        // HTTP clients likewise: new GitHub_Client(http) works without a module.
        TypeElement clientAnnotation = processingEnv.getElementUtils().getTypeElement(HttpClientGenerator.HTTP_CLIENT);
        if (clientAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(clientAnnotation)) {
                seenClients.putIfAbsent(qualified(element), element);
                if (element instanceof TypeElement type) {
                    clients().ensure(type, this::error);
                }
            }
        }
        // The module each scoped @Config record belongs to, before readers are written, since they name it.
        TypeElement scopingModule = processingEnv.getElementUtils().getTypeElement(A + "Module");
        if (scopingModule != null) {
            for (Element element : round.getElementsAnnotatedWith(scopingModule)) {
                AnnotationMirror mirror = annotation(element, A + "Module");
                if (element instanceof TypeElement type && mirror != null) {
                    for (TypeElement record : classes(mirror, "config")) {
                        List<String> owners = configOwners.computeIfAbsent(record.getQualifiedName().toString(), k -> new ArrayList<>());
                        if (!owners.contains(type.getQualifiedName().toString())) {
                            owners.add(type.getQualifiedName().toString());
                            owners.sort(null);
                        }
                    }
                }
            }
            configRecords().owners(configOwners);
        }
        // Config records get their reader whether or not anything injects them yet.
        TypeElement configAnnotation = processingEnv.getElementUtils().getTypeElement(ConfigRecordGenerator.CONFIG);
        if (configAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(configAnnotation)) {
                if (element instanceof TypeElement type) {
                    configRecords().ensure(type, this::error);
                }
            }
        }
        // Kafka events get their _Event class whether or not this app consumes them, for Events.publish.
        TypeElement eventAnnotation = processingEnv.getElementUtils().getTypeElement(KafkaEvents.EVENT);
        if (eventAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(eventAnnotation)) {
                if (element instanceof TypeElement type) {
                    kafka().ensure(type, this::error);
                }
            }
        }
        // Notification types get their _Notification class, for marlin-notifications' settings screen.
        TypeElement notificationAnnotation = processingEnv.getElementUtils().getTypeElement(NotificationTypes.NOTIFICATION);
        if (notificationAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(notificationAnnotation)) {
                if (element instanceof TypeElement type) {
                    if (notifications == null) {
                        notifications = new NotificationTypes(processingEnv);
                    }
                    notifications.ensure(type, this::error);
                }
            }
        }
        TypeElement consumerAnnotation = processingEnv.getElementUtils().getTypeElement(KafkaEvents.CONSUMER);
        if (consumerAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(consumerAnnotation)) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    seenConsumerOwners.putIfAbsent(qualified(owner), element);
                    consumersOf(owner);
                }
            }
        }
        // Workers too.
        TypeElement workerAnnotation = processingEnv.getElementUtils().getTypeElement(QueueWorkers.WORKER);
        if (workerAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(workerAnnotation)) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    seenWorkerOwners.putIfAbsent(qualified(owner), element);
                    workersOf(owner);
                }
            }
        }
        // @OnEvent listeners.
        TypeElement onEventAnnotation = processingEnv.getElementUtils().getTypeElement(AppEventListeners.ON_EVENT);
        if (onEventAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(onEventAnnotation)) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    seenListenerOwners.putIfAbsent(qualified(owner), element);
                    listenersOf(owner);
                }
            }
        }
        // And @Leader methods.
        TypeElement leaderAnnotation = processingEnv.getElementUtils().getTypeElement(LeaderMethods.LEADER);
        if (leaderAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(leaderAnnotation)) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    seenLeaderOwners.putIfAbsent(qualified(owner), element);
                    leadersOf(owner);
                }
            }
        }
        // And @OnChange listeners.
        TypeElement onChangeAnnotation = processingEnv.getElementUtils().getTypeElement(MongoChangeListeners.ON_CHANGE);
        if (onChangeAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(onChangeAnnotation)) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    seenChangeOwners.putIfAbsent(qualified(owner), element);
                    changeListenersOf(owner);
                }
            }
        }
        // Scheduled jobs are checked where they're declared; the wiring of their provider registers them.
        for (String jobAnnotation : List.of(ScheduledJobs.CRON, ScheduledJobs.EVERY, ScheduledJobs.CRON_LIST, ScheduledJobs.EVERY_LIST)) {
            TypeElement annotationType = processingEnv.getElementUtils().getTypeElement(jobAnnotation);
            if (annotationType == null) {
                continue;
            }
            for (Element element : round.getElementsAnnotatedWith(annotationType)) {
                if (element.getEnclosingElement() instanceof TypeElement owner) {
                    seenJobOwners.putIfAbsent(qualified(owner), element);
                    jobsOf(owner);
                }
            }
        }
        TypeElement moduleAnnotation = processingEnv.getElementUtils().getTypeElement(A + "Module");
        if (moduleAnnotation != null) {
            findAppDefault(round.getElementsAnnotatedWith(moduleAnnotation));
            findGlobals(round, round.getElementsAnnotatedWith(moduleAnnotation));
            roundModules = round.getElementsAnnotatedWith(moduleAnnotation).stream()
                .filter(e -> e.getKind() == ElementKind.CLASS).map(TypeElement.class::cast).toList();
            for (Element element : round.getElementsAnnotatedWith(moduleAnnotation)) {
                sawModule = true;
                if (element.getKind() != ElementKind.CLASS || !(element instanceof TypeElement type)) {
                    error(element, "@Module goes on a class. Move it to a final class, for example `public final class UsersModule {}`.");
                    continue;
                }
                sourceModules.add(type.getQualifiedName().toString());
                new ModuleGenerator(type).generate();
            }
        }
        TypeElement controllerAnnotation = processingEnv.getElementUtils().getTypeElement(A + "Controller");
        if (controllerAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(controllerAnnotation)) {
                seenControllers.put(qualified(element), element);
            }
        }
        TypeElement grpcAnnotation = processingEnv.getElementUtils().getTypeElement(GrpcServices.SERVICE);
        if (grpcAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(grpcAnnotation)) {
                seenControllers.put(qualified(element), element);
                if (element instanceof TypeElement type) {
                    grpcService(type);
                }
            }
        }
        TypeElement adminAnnotation = processingEnv.getElementUtils().getTypeElement(AdminClasses.ADMIN);
        if (adminAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(adminAnnotation)) {
                seenControllers.put(qualified(element), element);
            }
        }
        TypeElement socketAnnotation = processingEnv.getElementUtils().getTypeElement(SocketClasses.SOCKET);
        if (socketAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(socketAnnotation)) {
                seenControllers.put(qualified(element), element);
            }
        }
        for (String onClass : List.of(SocketClasses.PRESENCE, SocketClasses.SENDS, SocketClasses.SENDS_LIST)) {
            TypeElement classAnnotation = processingEnv.getElementUtils().getTypeElement(onClass);
            if (classAnnotation == null) {
                continue;
            }
            for (Element element : round.getElementsAnnotatedWith(classAnnotation)) {
                if (!SocketClasses.isSocket(element)) {
                    String shown = onClass.equals(SocketClasses.PRESENCE) ? "Presence" : "Sends";
                    error(element, "@" + shown + " on " + element.getSimpleName() + " only works on a @Socket class. Add"
                        + " @Socket(\"/path\") to " + element.getSimpleName() + ", or remove @" + shown + ".");
                }
            }
        }
        for (String handler : SocketClasses.HANDLERS) {
            TypeElement handlerAnnotation = processingEnv.getElementUtils().getTypeElement(handler);
            if (handlerAnnotation == null) {
                continue;
            }
            for (Element element : round.getElementsAnnotatedWith(handlerAnnotation)) {
                if (!SocketClasses.isSocket(element.getEnclosingElement())) {
                    error(element, "@" + simple(handler) + " on " + element.getEnclosingElement().getSimpleName() + "."
                        + element.getSimpleName() + " only works in a @Socket class. Add @Socket(\"/path\") to "
                        + element.getEnclosingElement().getSimpleName() + ", or remove @" + simple(handler) + ".");
                }
            }
        }
        TypeElement grpcClientAnnotation = processingEnv.getElementUtils().getTypeElement(GrpcServices.CLIENT);
        if (grpcClientAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(grpcClientAnnotation)) {
                if (annotation(element, A + "Provides") == null) {
                    error(element, "@GrpcClient goes on a @Provides method in a module, which the wiring passes the channel to."
                        + " Add @Provides to " + element.getSimpleName() + ", and make it a static method of a @Module class.");
                }
            }
        }
        TypeElement idempotentAnnotation = processingEnv.getElementUtils().getTypeElement(A + "Idempotent");
        if (idempotentAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(idempotentAnnotation)) {
                boolean route = HTTP_ANNOTATIONS.keySet().stream().anyMatch(a -> annotation(element, a) != null);
                if (!route) {
                    error(element, "@Idempotent goes on a route method. Add @Post, @Put, @Patch or @Delete to "
                        + element.getSimpleName() + ", or remove @Idempotent.");
                }
            }
        }
        TypeElement verifyWebhook = processingEnv.getElementUtils().getTypeElement(VERIFY_WEBHOOK);
        if (verifyWebhook != null) {
            for (Element element : round.getElementsAnnotatedWith(verifyWebhook)) {
                if (element instanceof TypeElement) {
                    if (annotation(element, A + "Controller") == null) {
                        error(element, "@VerifyWebhook on a class goes on a @Controller, where it checks each route. Add @Controller to "
                            + element.getSimpleName() + ", or put @VerifyWebhook on its route methods.");
                    }
                } else if (HTTP_ANNOTATIONS.keySet().stream().noneMatch(a -> annotation(element, a) != null)) {
                    error(element, "@VerifyWebhook goes on a route method or a @Controller. Add @Post to " + element.getSimpleName()
                        + ", or remove @VerifyWebhook.");
                }
            }
        }
        TypeElement flagAnnotation = processingEnv.getElementUtils().getTypeElement(FLAG);
        if (flagAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(flagAnnotation)) {
                if (element instanceof TypeElement) {
                    if (annotation(element, A + "Controller") == null) {
                        error(element, "@Flag on a class goes on a @Controller, where it covers each route. Add @Controller to "
                            + element.getSimpleName() + ", or ask flags.on(...) in its methods.");
                    }
                } else if (HTTP_ANNOTATIONS.keySet().stream().noneMatch(a -> annotation(element, a) != null)) {
                    error(element, "@Flag goes on a route method or a @Controller. In other methods, inject Flags and ask"
                        + " flags.on(\"" + string(annotation(element, FLAG), "value") + "\").");
                }
            }
        }
        TypeElement rateLimitAnnotation = processingEnv.getElementUtils().getTypeElement(A + "RateLimit");
        if (rateLimitAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(rateLimitAnnotation)) {
                if (element instanceof TypeElement) {
                    if (annotation(element, A + "Controller") == null && !GrpcServices.isService(element)) {
                        error(element, "@RateLimit on a class goes on a @Controller or a @GrpcService, where it limits each route"
                            + " or rpc. Add @Controller to " + element.getSimpleName() + ", or put @RateLimit on its route methods.");
                    }
                } else if (HTTP_ANNOTATIONS.keySet().stream().noneMatch(a -> annotation(element, a) != null)
                    && !rpcMethod(element)) {
                    error(element, "@RateLimit goes on a route method, an rpc method or a @Controller. Add @Get, @Post, @Put, @Patch"
                        + " or @Delete to " + element.getSimpleName() + ", or remove @RateLimit.");
                }
            }
        }
        TypeElement noCompression = processingEnv.getElementUtils().getTypeElement(A + "NoCompression");
        if (noCompression != null) {
            for (Element element : round.getElementsAnnotatedWith(noCompression)) {
                if (element instanceof TypeElement) {
                    if (annotation(element, A + "Controller") == null) {
                        error(element, "@NoCompression on a class goes on a @Controller, where it covers each route. Add @Controller to "
                            + element.getSimpleName() + ", or put @NoCompression on its route methods.");
                    }
                } else if (HTTP_ANNOTATIONS.keySet().stream().noneMatch(a -> annotation(element, a) != null)) {
                    error(element, "@NoCompression goes on a route method or a @Controller. Add @Get, @Post, @Put, @Patch or @Delete to "
                        + element.getSimpleName() + ", or remove @NoCompression.");
                }
            }
        }
        for (String kind : List.of("Reads", "Changes")) {
            TypeElement tagAnnotation = processingEnv.getElementUtils().getTypeElement(A + kind);
            if (tagAnnotation == null) {
                continue;
            }
            for (Element element : round.getElementsAnnotatedWith(tagAnnotation)) {
                if (element instanceof TypeElement) {
                    if (annotation(element, A + "Controller") == null) {
                        error(element, "@" + kind + " on a class goes on a @Controller, where it covers each route. Add @Controller to "
                            + element.getSimpleName() + ", or put @" + kind + " on its route methods.");
                    }
                } else if (HTTP_ANNOTATIONS.keySet().stream().noneMatch(a -> annotation(element, a) != null)) {
                    error(element, "@" + kind + " goes on a route method or a @Controller. Add @Get, @Post, @Put, @Patch or @Delete to "
                        + element.getSimpleName() + ", or remove @" + kind + ".");
                }
            }
        }
        TypeElement budgetAnnotation = processingEnv.getElementUtils().getTypeElement(A + "QueryBudget");
        if (budgetAnnotation != null) {
            for (Element element : round.getElementsAnnotatedWith(budgetAnnotation)) {
                if (element instanceof TypeElement) {
                    if (annotation(element, A + "Controller") == null && !GrpcServices.isService(element)) {
                        error(element, "@QueryBudget on a class goes on a @Controller or a @GrpcService, where it limits each route"
                            + " or rpc. Add @Controller to " + element.getSimpleName() + ", or put @QueryBudget on its route methods.");
                    }
                } else if (HTTP_ANNOTATIONS.keySet().stream().noneMatch(a -> annotation(element, a) != null)
                    && !rpcMethod(element)) {
                    error(element, "@QueryBudget goes on a route method, an rpc method or a @Controller. Add @Get, @Post, @Put, @Patch"
                        + " or @Delete to " + element.getSimpleName() + ", or remove @QueryBudget.");
                }
            }
        }
        for (String wrapping : List.of(TransactionalSubclass.ANNOTATION, TransactionalSubclass.CACHED, TransactionalSubclass.EVICT,
                TransactionalSubclass.EVICT_LIST)) {
            TypeElement annotationType = processingEnv.getElementUtils().getTypeElement(wrapping);
            if (annotationType != null) {
                for (Element element : round.getElementsAnnotatedWith(annotationType)) {
                    Element owner = element instanceof TypeElement ? element : element.getEnclosingElement();
                    seenTransactional.putIfAbsent(qualified(owner), owner);
                }
            }
        }
        if (cacheChecks == null) {
            cacheChecks = new CacheChecks(processingEnv);
        }
        cacheChecks.collect(round, this::error);
        errorRules().collect(round, this::error);
        if (round.processingOver()) {
            changedTags.forEach((tag, element) -> {
                if (!readTags.contains(tag)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, "@Changes(\"" + tag + "\") on "
                        + element.getSimpleName() + " refreshes nothing: no GET route here has @Reads(\"" + tag + "\"). Add it to the"
                        + " routes that show that data, or fix the tag's spelling. (A library's routes may read it; then ignore this.)",
                        RoundElements.current(processingEnv, element));
                }
            });
            // Checked last so every module has been seen. Apps without modules create repositories themselves.
            seenRepositories.forEach((name, element) -> {
                if (sawModule && !listedRepositories.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getSimpleName() + " is a @Repository but no @Module lists it in providers, so nothing can"
                            + " inject it. Add it to the providers of the module that owns its table.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenMongoRepositories.forEach((name, element) -> {
                if (sawModule && !listedMongoRepositories.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getSimpleName() + " is a MongoDB @Repository but no @Module lists it in providers, so nothing can"
                            + " inject it. Add it to the providers of the module that owns its collection.",
                        RoundElements.current(processingEnv, element));
                }
            });
            // A provider whose @Scheduled, @OnChange, @Leader, @Worker or @Consumer method failed a check isn't
            // wired, though a module lists it: say only the error, not that it's unlisted.
            seenJobOwners.forEach((name, element) -> {
                if (sawModule && reported.isEmpty() && !wiredJobOwners.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getEnclosingElement().getSimpleName() + " has scheduled jobs but no @Module lists it in providers,"
                            + " so they never run. Add it to a module's providers.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenChangeOwners.forEach((name, element) -> {
                if (sawModule && reported.isEmpty() && !wiredChangeOwners.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getEnclosingElement().getSimpleName() + " has @OnChange methods but no @Module lists it in providers,"
                            + " so they never run. Add it to a module's providers.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenLeaderOwners.forEach((name, element) -> {
                if (sawModule && reported.isEmpty() && !wiredLeaderOwners.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getEnclosingElement().getSimpleName() + " has @Leader methods but no @Module lists it in providers,"
                            + " so they never run. Add it to a module's providers.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenWorkerOwners.forEach((name, element) -> {
                if (sawModule && reported.isEmpty() && !wiredWorkerOwners.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getEnclosingElement().getSimpleName() + " has @Worker methods but no @Module lists it in providers,"
                            + " so their jobs never run. Add it to a module's providers.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenListenerOwners.forEach((name, element) -> {
                if (sawModule && reported.isEmpty() && !wiredListenerOwners.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getEnclosingElement().getSimpleName() + " has @OnEvent methods but no @Module lists it in providers,"
                            + " so they never run. Add it to a module's providers.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenConsumerOwners.forEach((name, element) -> {
                if (sawModule && reported.isEmpty() && !wiredConsumerOwners.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getEnclosingElement().getSimpleName() + " has @Consumer methods but no @Module lists it in providers,"
                            + " so they never consume. Add it to a module's providers.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenClients.forEach((name, element) -> {
                if (sawModule && !listedClients.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getSimpleName() + " is an @HttpClient but no @Module lists it in providers, so nothing can"
                            + " inject it. Add it to the providers of the module that calls the service.",
                        RoundElements.current(processingEnv, element));
                }
            });
            seenTransactional.forEach((name, element) -> {
                if (!transactionalProviders.contains(name)) {
                    boolean caching = element instanceof TypeElement t && t.getEnclosedElements().stream().anyMatch(TransactionalSubclass::caches);
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getSimpleName() + " uses " + (caching ? "@Cached or @CacheEvict" : "@Transactional")
                            + " but no @Module lists it in providers or controllers, so "
                            + (caching ? "nothing is cached or evicted." : "its methods run without a transaction."),
                        RoundElements.current(processingEnv, element));
                }
            });
            cacheChecks.finish(this::error);
            seenControllers.forEach((name, element) -> {
                if (!listedControllers.contains(name)) {
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING,
                        element.getSimpleName() + (GrpcServices.isService(element)
                            ? " is a @GrpcService but no @Module lists it in controllers, so its rpcs won't be served."
                            : SocketClasses.isSocket(element)
                            ? " is a @Socket but no @Module lists it in controllers, so clients can't connect to it."
                            : AdminClasses.isAdmin(element)
                            ? " is @Admin but no @Module lists it in controllers, so staff won't see its screen."
                            : " is a @Controller but no @Module lists it in controllers, so its routes won't be served."),
                        RoundElements.current(processingEnv, element));
                }
            });
        }
        if (round.processingOver() && !finished) {
            finished = true;
            writeResources();
            errorRules().writeServices();
            SchemaCheck.writeQueries(processingEnv, repositories == null ? List.of() : repositories.queries());
            if (mongoRepositories != null) {
                mongoRepositories.writeCatalog();
            }
            if (repositories != null) {
                repositories.writeCatalog();
                repositories.writeDraft();
            } else if (processingEnv.getOptions().get(SchemaCheck.DRAFT_OPTION) != null) {
                SchemaCheck.load(processingEnv).writeDraft();
            }
        }
        return false;
    }

    /** Reads the {@code public static final String} constants of each {@code @<annotation>} class. */
    private void catalog(RoundEnvironment round, String annotation, Set<String> names, List<String> classes) {
        TypeElement type = processingEnv.getElementUtils().getTypeElement(A + annotation);
        if (type == null) {
            return;
        }
        for (Element element : round.getElementsAnnotatedWith(type)) {
            if (!(element instanceof TypeElement owner) || element.getKind() != ElementKind.CLASS) {
                error(element, "@" + annotation + " goes on a class of String constants, for example"
                    + " `public final class AppRoles { public static final String ADMIN = \"ADMIN\"; }`.");
                continue;
            }
            List<String> found = new ArrayList<>();
            for (Element member : owner.getEnclosedElements()) {
                if (member instanceof VariableElement field && member.getModifiers().containsAll(
                        Set.of(Modifier.PUBLIC, Modifier.STATIC, Modifier.FINAL))
                    && field.getConstantValue() instanceof String constant) {
                    found.add(constant);
                }
            }
            if (found.isEmpty()) {
                error(element, "@" + annotation + " class " + owner.getSimpleName() + " has no names. Add constants such as"
                    + " `public static final String " + (annotation.startsWith("Role") ? "ADMIN = \"ADMIN\"" : "ORDERS_READ = \"orders:read\"")
                    + ";`.");
                continue;
            }
            names.addAll(found);
            classes.add(owner.getSimpleName().toString());
        }
    }

    /** Reads the group constants marked with {@code @RoleGroup.Members/.Stored} or the permission equivalents. */
    private void groups(RoundEnvironment round, boolean role) {
        String annotation = role ? "RoleGroup" : "PermissionGroup";
        TypeElement members = processingEnv.getElementUtils().getTypeElement(A + annotation + ".Members");
        TypeElement stored = processingEnv.getElementUtils().getTypeElement(A + annotation + ".Stored");
        if (members == null || stored == null) {
            return;
        }
        Set<Element> fields = new LinkedHashSet<>(round.getElementsAnnotatedWith(members));
        fields.addAll(round.getElementsAnnotatedWith(stored));
        Map<String, Group> groups = role ? roleGroups : permissionGroups;
        String example = role ? "@RoleGroup.Members({\"BACKEND\", \"FRONTEND\"}) public static final String ENGINEERING ="
            + " \"ENGINEERING\";" : "@PermissionGroup.Members({\"posts:write\", \"posts:publish\"}) public static final"
            + " String EDITOR = \"EDITOR\";";
        for (Element element : fields) {
            AnnotationMirror listed = annotation(element, A + annotation + ".Members");
            boolean isStored = annotation(element, A + annotation + ".Stored") != null;
            String where = element.getEnclosingElement().getSimpleName() + "." + element.getSimpleName();
            if (!(element instanceof VariableElement field) || !field.getModifiers().containsAll(Set.of(Modifier.STATIC, Modifier.FINAL))
                || !(field.getConstantValue() instanceof String name)) {
                error(element, "@" + annotation + "." + (listed != null ? "Members" : "Stored") + " goes on a static final String"
                    + " constant whose value is the group's name, for example `" + example + "`. " + where + " isn't one.");
                continue;
            }
            if (listed != null && isStored) {
                error(element, where + " has both @" + annotation + ".Members and @" + annotation + ".Stored. Keep Members to"
                    + " list the " + (role ? "roles" : "permissions") + " in code, or Stored to keep them in the database.");
                continue;
            }
            if (name.isBlank() || !name.equals(name.strip())) {
                error(element, "The group " + where + " is named " + q(name) + ". Group names can't be blank or start or end"
                    + " with spaces.");
                continue;
            }
            List<String> names = new ArrayList<>();
            if (listed != null) {
                Object raw = value(listed, "value").getValue();
                for (Object item : raw instanceof List<?> list ? list : List.of(raw)) {
                    names.add(String.valueOf(item instanceof AnnotationValue av ? av.getValue() : item));
                }
                if (names.isEmpty()) {
                    error(element, "The group " + name + " has no members, so nobody is in it. List at least one, or use @"
                        + annotation + ".Stored to keep the members in the database.");
                    continue;
                }
                Set<String> catalog = role ? roleCatalog : permissionCatalog;
                List<String> catalogClasses = role ? roleCatalogClasses : permissionCatalogClasses;
                boolean ok = true;
                for (String member : names) {
                    if (member.isBlank() || !member.equals(member.strip())) {
                        error(element, "The group " + name + " has the member " + q(member) + ". Names can't be blank or start"
                            + " or end with spaces.");
                        ok = false;
                    } else if (!catalogClasses.isEmpty() && !catalog.contains(member)) {
                        String near = closest(member, catalog);
                        error(element, "The group " + name + " lists " + q(member) + ", which isn't in "
                            + String.join(" or ", catalogClasses) + "." + (near == null ? "" : " Did you mean " + q(near) + "?"));
                        ok = false;
                    }
                }
                if (!ok) {
                    continue;
                }
            }
            Group previous = groups.get(name);
            if (previous != null) {
                error(element, "Two " + (role ? "role" : "permission") + " groups are named " + q(name) + ". Rename one: group"
                    + " names must be unique.");
                continue;
            }
            groups.put(name, new Group(name, role, names.stream().distinct().toList(), isStored));
        }
    }

    /** The catalog name closest to {@code name}, or null when none is close. */
    private static String closest(String name, Set<String> catalog) {
        String best = null;
        int bestDistance = Math.max(2, name.length() / 3) + 1;
        for (String candidate : catalog) {
            int distance = distance(name.toLowerCase(java.util.Locale.ROOT), candidate.toLowerCase(java.util.Locale.ROOT));
            if (distance < bestDistance) {
                best = candidate;
                bestDistance = distance;
            }
        }
        return best;
    }

    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1), previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }

    // ------------------------------------------------------------------ one module

    private record Node(String type, String var, Element origin, List<String> deps, String factory) {
    }

    private final class ModuleGenerator {
        private final TypeElement module;
        private final String pkg;
        private final String wiringName;
        private boolean ok = true;
        /** Providers that failed their own checks; what depends on them isn't reported again. */
        private final Set<String> broken = new HashSet<>();
        /** {@code provider -> dependency} pairs already reported as ambiguous, so they aren't reported as missing too. */
        private final Set<String> ambiguous = new HashSet<>();
        // Generated code names types by their qualified names, and a local variable shadows a
        // package of the same name (a variable `app` hides package `app`). Locals are therefore
        // chosen to avoid the first segment of every package this module refers to.
        private final Set<String> packageRoots = new HashSet<>();
        private String containerVar = "c";
        private String appVar = "app";
        private String ctxVar = "ctx";
        private String resultVar = "result";
        private final Set<String> usedVars = new HashSet<>();
        // Static fields of the wiring class: compiled @Pattern expressions and parameter resolvers.
        private final Set<String> fieldNames = new HashSet<>();
        private final List<String> wiringFields = new ArrayList<>();
        private final Map<String, String> resolverFields = new HashMap<>();

        /** Whether routes without a rule fall back to the root module's @Authenticated (ADR 0034). */
        private final boolean appDefault;

        ModuleGenerator(TypeElement module) {
            this.module = module;
            this.appDefault = defaultModules.contains(module.getQualifiedName().toString());
            this.pkg = processingEnv.getElementUtils().getPackageOf(module).getQualifiedName().toString();
            this.wiringName = module.getSimpleName() + "_Wiring";
        }

        /**
         * The module whose config lists {@code record}: one compiled now, or an imported module from a
         * library. Null when none does, so any module can ask for it.
         */
        private String configOwner(String record, List<TypeElement> imports) {
            List<String> owners = configOwners.get(record);
            if (owners != null && !owners.isEmpty()) {
                return owners.getFirst();
            }
            for (TypeElement imported : imports) {
                AnnotationMirror mirror = annotation(imported, A + "Module");
                if (mirror != null && classes(mirror, "config").stream().anyMatch(t -> t.getQualifiedName().contentEquals(record))) {
                    return imported.getQualifiedName().toString();
                }
            }
            return null;
        }

        /**
         * The fix for a dependency nothing in reach provides: export it from the imported module that
         * provides it, import the module that exports it, or provide it here.
         */
        private String missingFix(String dep, List<TypeElement> imports) {
            String name = simple(dep);
            for (TypeElement imported : imports) {
                if (provides(imported, dep) && !exportsOf(imported.getQualifiedName().toString()).contains(dep)) {
                    return imported.getSimpleName() + " provides " + name + " but keeps it private: add " + name + " to "
                        + imported.getSimpleName() + "'s exports.";
                }
            }
            List<String> exporters = roundModules.stream()
                .filter(m -> !m.equals(module) && exportsOf(m.getQualifiedName().toString()).contains(dep))
                .map(m -> m.getSimpleName().toString()).sorted().toList();
            if (exporters.size() == 1) {
                return "Import " + exporters.getFirst() + ", which exports it, into " + module.getSimpleName() + ".";
            }
            if (!exporters.isEmpty()) {
                return "Import one of the modules that export it (" + String.join(", ", exporters) + ") into "
                    + module.getSimpleName() + ".";
            }
            return "Add " + name + " to providers, or import a module that exports it.";
        }

        /** Whether {@code candidate} lists {@code type} in providers or has a @Provides method that returns it. */
        private boolean provides(TypeElement candidate, String type) {
            AnnotationMirror mirror = annotation(candidate, A + "Module");
            if (mirror == null) {
                return false;
            }
            if (classes(mirror, "providers").stream().anyMatch(t -> t.getQualifiedName().contentEquals(type))) {
                return true;
            }
            return candidate.getEnclosedElements().stream().anyMatch(member -> member instanceof ExecutableElement method
                && annotation(method, A + "Provides") != null && method.getReturnType().getKind() == TypeKind.DECLARED
                && erasure(method.getReturnType()).equals(type));
        }

        /** The types {@code module} (a qualified name) exports, or none when it isn't a module. */
        private List<String> exportsOf(String module) {
            TypeElement element = processingEnv.getElementUtils().getTypeElement(module);
            AnnotationMirror mirror = element == null ? null : annotation(element, A + "Module");
            return mirror == null ? List.of() : classes(mirror, "exports").stream().map(t -> t.getQualifiedName().toString()).toList();
        }

        /** The import path from {@code at} back to {@code start}, ending with {@code start}, or null when there's none. */
        private List<String> importCycle(TypeElement start, TypeElement at, List<String> path, Set<String> seen) {
            AnnotationMirror annotation = annotation(at, A + "Module");
            if (annotation == null) {
                return null;
            }
            for (TypeElement next : classes(annotation, "imports")) {
                String name = next.getQualifiedName().toString();
                if (next.equals(start)) {
                    List<String> cycle = new ArrayList<>(path);
                    cycle.add(name);
                    return cycle;
                }
                if (seen.add(name)) {
                    path.add(name);
                    List<String> found = importCycle(start, next, path, seen);
                    if (found != null) {
                        return found;
                    }
                    path.removeLast();
                }
            }
            return null;
        }

        void generate() {
            if (module.getEnclosingElement().getKind() != ElementKind.PACKAGE) {
                error(module, "@Module classes must be top-level classes. Move " + module.getSimpleName() + " into its own file.");
                return;
            }
            AnnotationMirror annotation = annotation(module, A + "Module");
            List<TypeElement> imports = classes(annotation, "imports");
            List<TypeElement> providers = classes(annotation, "providers");
            List<TypeElement> controllers = classes(annotation, "controllers");
            List<TypeElement> exports = classes(annotation, "exports");
            List<TypeElement> configs = classes(annotation, "config");
            controllers.forEach(c -> listedControllers.add(c.getQualifiedName().toString()));
            chooseLocalNames(List.of(imports, providers, controllers, exports));

            List<String> importCycle = importCycle(module, module, new ArrayList<>(List.of(module.getQualifiedName().toString())),
                new HashSet<>());
            // Reported once, on the cycle's first module by name, not on each module in it.
            if (importCycle != null && importCycle.subList(0, importCycle.size() - 1).stream().min(String::compareTo)
                    .orElseThrow().equals(module.getQualifiedName().toString())) {
                fail(module, "Module import cycle: " + String.join(" -> ", importCycle.stream().map(MarlinProcessor::simple).toList())
                    + ". Each module is wired after the ones it imports, so one of them would start before what it needs. Move the"
                    + " providers they share into a module both import, and drop one of the imports.");
                return;
            }

            Set<String> external = new LinkedHashSet<>();
            for (TypeElement imported : imports) {
                AnnotationMirror importedModule = annotation(imported, A + "Module");
                if (importedModule == null) {
                    fail(module, imported.getSimpleName() + " is listed in imports but isn't a @Module. Annotate it with @Module, or import"
                        + " the module that provides it instead.");
                    continue;
                }
                classes(importedModule, "exports").forEach(t -> external.add(t.getQualifiedName().toString()));
            }

            String self = module.getQualifiedName().toString();
            // Global modules' exports (ADR 0057), except to the modules a global imports: those start before it.
            Map<String, String> fromGlobal = new LinkedHashMap<>();
            Map<String, String> beforeGlobal = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> global : globalExports.entrySet()) {
                if (global.getKey().equals(self)) {
                    continue;
                }
                boolean before = globalImports.getOrDefault(global.getKey(), Set.of()).contains(self);
                for (String type : global.getValue()) {
                    if (!external.contains(type)) {
                        (before ? beforeGlobal : fromGlobal).putIfAbsent(type, global.getKey());
                    }
                }
            }
            external.addAll(fromGlobal.keySet());
            for (TypeElement record : configs) {
                if (!ConfigRecordGenerator.applies(record)) {
                    fail(module, record.getSimpleName() + " is listed in " + module.getSimpleName() + "'s config, but only @Config records"
                        + " go there. Annotate it with @Config(\"prefix\"), or move it to providers.");
                    continue;
                }
                List<String> owners = configOwners.getOrDefault(record.getQualifiedName().toString(), List.of());
                if (owners.size() > 1 && !owners.getFirst().equals(self)) {
                    fail(module, record.getSimpleName() + " is in the config of both " + simple(owners.getFirst()) + " and "
                        + module.getSimpleName() + ". A record has one owner: keep it in " + simple(owners.getFirst())
                        + "'s config and exports, and import " + simple(owners.getFirst()) + " into " + module.getSimpleName() + ".");
                }
            }

            Map<String, Node> provided = new LinkedHashMap<>();
            usedVars.addAll(packageRoots);
            usedVars.addAll(List.of(containerVar, appVar, ctxVar, resultVar, "jobContext", "queuePayload", "queueJob"));
            for (TypeElement provider : providers) {
                addNode(provided, classNode(provider, usedVars, "providers"));
            }
            for (Element member : module.getEnclosedElements()) {
                if (member instanceof ExecutableElement method && annotation(method, A + "Provides") != null) {
                    addNode(provided, providesNode(method, usedVars));
                }
            }
            Map<String, Node> controllerNodes = new LinkedHashMap<>();
            for (TypeElement controller : controllers) {
                if (AdminClasses.isAdmin(controller)) {
                    if (annotation(controller, A + "Controller") != null || GrpcServices.isService(controller)
                        || SocketClasses.isSocket(controller)) {
                        fail(controller, controller.getSimpleName() + " is @Admin and also serves requests of its own."
                            + " Describe the admin screen in a class of its own, listed in controllers.");
                    }
                    // An entity's screen is a description the processor reads, with nothing to construct;
                    // a section gives its rows itself, so it's built like a controller.
                    if (admins().namesNoEntity(controller) && admins().implementsSection(controller)) {
                        Node node = classNode(controller, usedVars, "controllers");
                        if (node != null) {
                            controllerNodes.put(node.type(), node);
                        }
                    }
                    continue;
                }
                boolean isGrpc = GrpcServices.isService(controller);
                boolean isSocket = SocketClasses.isSocket(controller);
                if (isSocket && (isGrpc || annotation(controller, A + "Controller") != null)) {
                    fail(controller, controller.getSimpleName() + " is both a @Socket and a " + (isGrpc ? "@GrpcService" : "@Controller")
                        + ". Serve sockets and " + (isGrpc ? "rpcs" : "HTTP routes") + " from separate classes that share a service.");
                }
                if (annotation(controller, A + "Controller") == null && !isGrpc && !isSocket) {
                    fail(module, controller.getSimpleName() + " is listed in controllers but has no @Controller annotation. Add"
                        + " @Controller(\"/path\") to it, or move it to providers.");
                }
                if (annotation(controller, A + "Controller") != null && isGrpc) {
                    fail(controller, controller.getSimpleName() + " is both a @Controller and a @GrpcService. Serve HTTP routes"
                        + " and rpcs from separate classes that share a service.");
                }
                Node node = classNode(controller, usedVars, "controllers");
                if (node != null) {
                    controllerNodes.put(node.type(), node);
                }
            }

            resolveSupertypes(provided, external);
            resolveSupertypes(controllerNodes, provided, external);
            List<Node> all = new ArrayList<>(provided.values());
            all.addAll(controllerNodes.values());
            for (Node node : all) {
                for (String dep : node.deps()) {
                    if (isConfigRecord(dep) && !provided.containsKey(dep)) {
                        String owner = configOwner(dep, imports);
                        if (owner != null && !owner.equals(self) && !external.contains(dep)) {
                            boolean exported = exportsOf(owner).contains(dep);
                            boolean importsOwner = imports.stream().anyMatch(t -> t.getQualifiedName().contentEquals(owner));
                            String export = "add " + simple(dep) + " to " + simple(owner) + "'s exports";
                            String importIt = "import " + simple(owner) + " into " + module.getSimpleName();
                            fail(node.origin(), simple(node.type()) + " asks for " + simple(dep) + ", which is scoped to "
                                + simple(owner) + ". Ask for it from a provider in " + simple(owner) + ", or "
                                + (importsOwner ? export : exported ? importIt : export + " and " + importIt) + ".");
                        }
                        continue;
                    }
                    if (provided.containsKey(dep) || external.contains(dep) || CORE_TYPES.contains(dep) || broken.contains(dep)
                        || ambiguous.contains(node.type() + "->" + dep)) {
                        continue;
                    }
                    if (dep.equals(RepositoryGenerator.TENANTS)) {
                        fail(node.origin(), simple(node.type()) + " reads a @TenantId entity, so it needs Tenants to know the"
                            + " current tenant, but " + module.getSimpleName() + " doesn't provide one. Add"
                            + " `@Provides static Tenants tenants() { return Tenants.fromClaim(\"tenant\"); }` to a module,"
                            + " naming the token claim that holds the tenant id.");
                    } else if (dep.equals(MongoRepositoryGenerator.TENANTS)) {
                        fail(node.origin(), simple(node.type()) + " reads a MongoDB @TenantId document, so it needs MongoTenants. Add"
                            + " `@Provides static MongoTenants mongoTenants() { return MongoTenants.fromClaim(\"tenant\"); }`"
                            + " to a module, naming the verified principal claim that holds the tenant id.");
                    } else if (dep.equals(RepositoryGenerator.DB)) {
                        boolean repository = node.origin() != null && node.origin().getAnnotationMirrors().stream()
                            .anyMatch(a -> a.getAnnotationType().toString().equals(RepositoryGenerator.REPOSITORY));
                        fail(node.origin(), simple(node.type()) + (repository ? " is a @Repository, so it needs a Db" : " needs a Db")
                            + ", but " + module.getSimpleName()
                            + " doesn't provide one and none of its imports export one. Import the module that provides your"
                            + " Db (marlin add postgres creates DatabaseModule).");
                    } else if (dep.equals(TransactionalSubclass.TRANSACTIONS)) {
                        fail(node.origin(), simple(node.type()) + " uses @Transactional, so it needs a Transactions provider"
                            + " such as Db or Mongo, but " + module.getSimpleName() + " doesn't provide one and none of its imports"
                            + " export one. Import the module that provides it (marlin add postgres or marlin add mongo writes one).");
                    } else if (beforeGlobal.containsKey(dep)) {
                        String global = simple(beforeGlobal.get(dep));
                        fail(node.origin(), simple(node.type()) + " needs " + simple(dep) + ", which " + global + " exports as a"
                            + " @Global module, but " + global + " imports " + module.getSimpleName() + ", directly or through other"
                            + " modules, so " + module.getSimpleName() + " starts first. Move " + simple(dep) + " into a module both"
                            + " import, or remove the import that leads from " + global + " to " + module.getSimpleName() + ".");
                    } else if (unimportedGlobals.entrySet().stream().anyMatch(g -> g.getValue().contains(dep))) {
                        String global = simple(unimportedGlobals.entrySet().stream().filter(g -> g.getValue().contains(dep))
                            .findFirst().orElseThrow().getKey());
                        fail(node.origin(), simple(node.type()) + " needs " + simple(dep) + ", which " + global + " exports. "
                            + global + " is @Global, but no module imports it: import it once, in the root module.");
                    } else {
                        fail(node.origin(), simple(node.type()) + " needs " + simple(dep) + ", but " + module.getSimpleName()
                            + " doesn't provide it and none of its imports export it. " + missingFix(dep, imports));
                    }
                }
            }
            for (TypeElement export : exports) {
                String type = export.getQualifiedName().toString();
                if (ConfigRecordGenerator.applies(export)) {
                    if (!configs.contains(export) && !external.contains(type)) {
                        fail(module, module.getSimpleName() + " exports " + export.getSimpleName() + ", which isn't in its config."
                            + " Add " + export.getSimpleName() + " to config to scope it to " + module.getSimpleName()
                            + ", or remove it from exports: a record no module lists can be asked for anywhere.");
                    }
                    continue;
                }
                if (!provided.containsKey(type) && !external.contains(type) && !broken.contains(type)) {
                    fail(module, module.getSimpleName() + " exports " + export.getSimpleName()
                        + ", but neither provides it nor imports a module that exports it. Add " + export.getSimpleName()
                        + " to providers, or remove it from exports.");
                }
            }
            checkInternalPackages(providers, controllers, exports);

            List<Node> ordered = order(provided, controllerNodes);
            List<String> routeCode = new ArrayList<>();
            for (TypeElement controller : controllers) {
                Node node = controllerNodes.get(controller.getQualifiedName().toString());
                if (node != null) {
                    routes(controller, node, provided, external, routeCode);
                }
            }
            for (TypeElement controller : controllers) {
                if (AdminClasses.isAdmin(controller)) {
                    adminCode(controller, controllerNodes.get(controller.getQualifiedName().toString()), provided, external,
                        routeCode);
                }
            }
            List<String> jobCode = new ArrayList<>();
            for (TypeElement controller : controllers) {
                Node node = controllerNodes.get(controller.getQualifiedName().toString());
                if (node != null && GrpcServices.isService(controller)) {
                    String code = grpcCode(controller, node, provided, external);
                    if (code != null) {
                        jobCode.add(code);
                    }
                } else if (node != null && SocketClasses.isSocket(controller)) {
                    String code = socketCode(controller, node, provided, external);
                    if (code != null) {
                        jobCode.add(code);
                    }
                }
            }
            for (Node node : ordered) {
                TypeElement type = processingEnv.getElementUtils().getTypeElement(node.type());
                if (type == null) {
                    continue;
                }
                boolean controller = controllerNodes.containsKey(node.type()) && !provided.containsKey(node.type());
                if (!controller) {
                    String mapperCode = errorMapper(node);
                    if (mapperCode != null) {
                        jobCode.add(mapperCode);
                    }
                }
                for (ScheduledJobs.Method job : jobsOf(type)) {
                    if (controller) {
                        fail(job.method(), "@Cron and @Every go on a provider, not a controller. Move "
                            + job.method().getSimpleName() + " from " + type.getSimpleName() + " to a service in providers.");
                        continue;
                    }
                    String source = type.getQualifiedName() + "#" + job.method().getSimpleName();
                    String other = jobNames.putIfAbsent(job.name(), source);
                    if (other != null && !other.equals(source)) {
                        fail(job.method(), "Two jobs are named " + job.name() + ": " + shown(other) + " and " + shown(source)
                            + ". Give one another name with name = \"...\".");
                        continue;
                    }
                    wiredJobOwners.add(qualified(job.method().getEnclosingElement()));
                    jobCode.add(ScheduledJobs.line(containerVar, node.var(), type, job));
                }
                for (QueueWorkers.Method worker : workersOf(type)) {
                    if (controller) {
                        fail(worker.method(), "@Worker goes on a provider, not a controller. Move "
                            + worker.method().getSimpleName() + " from " + type.getSimpleName() + " to a service in providers.");
                        continue;
                    }
                    String source = type.getQualifiedName() + "#" + worker.method().getSimpleName();
                    String other = workerQueues.putIfAbsent(worker.queue(), source);
                    if (other != null && !other.equals(source)) {
                        fail(worker.method(), "Queue " + worker.queue() + " has two workers: " + shown(other) + " and " + shown(source)
                            + ". A queue has one worker method; give the other its own queue.");
                        continue;
                    }
                    wiredWorkerOwners.add(qualified(worker.method().getEnclosingElement()));
                    jobCode.add(QueueWorkers.line(containerVar, node.var(), type, worker));
                }
                for (AppEventListeners.Method listener : listenersOf(type)) {
                    if (controller) {
                        fail(listener.method(), "@OnEvent goes on a provider, not a controller. Move "
                            + listener.method().getSimpleName() + " from " + type.getSimpleName() + " to a service in providers.");
                        continue;
                    }
                    wiredListenerOwners.add(qualified(listener.method().getEnclosingElement()));
                    jobCode.add(AppEventListeners.line(containerVar, node.var(), type, listener));
                    String source = type.getQualifiedName() + "#" + listener.method().getSimpleName();
                    appEventJson.computeIfAbsent(listener.type(), t -> new java.util.TreeMap<>()).put(source,
                        AppEventListeners.json(source, listener));
                }
                for (LeaderMethods.Method leader : leadersOf(type)) {
                    if (controller) {
                        fail(leader.method(), "@Leader goes on a provider, not a controller. Move "
                            + leader.method().getSimpleName() + " from " + type.getSimpleName() + " to a service in providers.");
                        continue;
                    }
                    String source = type.getQualifiedName() + "#" + leader.method().getSimpleName();
                    String other = leaderNames.putIfAbsent(leader.name(), source);
                    if (other != null && !other.equals(source)) {
                        fail(leader.method(), "Two @Leader methods use lock " + leader.name() + ": " + shown(other) + " and " + shown(source)
                            + ". Give one another name, so each has its own lock.");
                        continue;
                    }
                    wiredLeaderOwners.add(qualified(leader.method().getEnclosingElement()));
                    jobCode.add(LeaderMethods.line(containerVar, node.var(), type, leader));
                }
                for (MongoChangeListeners.Method listener : changeListenersOf(type)) {
                    if (controller) {
                        fail(listener.method(), "@OnChange goes on a provider, not a controller. Move "
                            + listener.method().getSimpleName() + " from " + type.getSimpleName() + " to a service in providers.");
                        continue;
                    }
                    String source = type.getQualifiedName() + "#" + listener.method().getSimpleName();
                    String other = changeNames.putIfAbsent(listener.name(), source);
                    if (other != null && !other.equals(source)) {
                        fail(listener.method(), "Two @OnChange listeners are named " + listener.name() + ": " + shown(other) + " and " + shown(source)
                            + ". Give one another name with @OnChange(name = \"...\"): its position is saved under the name.");
                        continue;
                    }
                    wiredChangeOwners.add(qualified(listener.method().getEnclosingElement()));
                    jobCode.add(MongoChangeListeners.line(containerVar, node.var(), listener));
                }
                List<KafkaEvents.Method> consumers = consumersOf(type);
                List<String> classConsumerInterceptors = List.of();
                if (!consumers.isEmpty() && !controller) {
                    if (annotation(type, A + "UseGuards") != null) {
                        fail(type, guardsOnConsumers(type.getSimpleName().toString()));
                    }
                    classConsumerInterceptors = interceptors(type, provided, external);
                }
                for (KafkaEvents.Method consumer : consumers) {
                    if (controller) {
                        fail(consumer.method(), "@Consumer goes on a provider, not a controller. Move "
                            + consumer.method().getSimpleName() + " from " + type.getSimpleName() + " to a service in providers.");
                        continue;
                    }
                    String source = type.getQualifiedName() + "#" + consumer.method().getSimpleName();
                    String key = consumer.event().topic() + " in " + (consumer.group().isEmpty() ? "the app's group" : "group " + consumer.group());
                    String other = consumerGroups.putIfAbsent(key, source);
                    if (other != null && !other.equals(source)) {
                        fail(consumer.method(), shown(other) + " and " + shown(source) + " both consume " + key + ", so each would get only some"
                            + " of the events. Give one its own group: @Consumer(group = \"" + groupFor(type) + "\").");
                        continue;
                    }
                    if (annotation(consumer.method(), A + "UseGuards") != null) {
                        fail(consumer.method(), guardsOnConsumers(type.getSimpleName() + "." + consumer.method().getSimpleName()));
                        continue;
                    }
                    List<String> consumerInterceptors = new ArrayList<>(classConsumerInterceptors);
                    consumerInterceptors.addAll(interceptors(consumer.method(), provided, external));
                    wiredConsumerOwners.add(qualified(consumer.method().getEnclosingElement()));
                    jobCode.add(kafka().line(containerVar, node.var(), type, consumer, consumerInterceptors));
                }
            }
            if (!ok) {
                return;
            }

            // Re-exported global types count as used, so importers find them wired.
            Map<String, String> globalsByType = new LinkedHashMap<>(fromGlobal);
            Set<String> reexported = new HashSet<>();
            exports.forEach(t -> reexported.add(t.getQualifiedName().toString()));
            writeWiring(imports, ordered, provided, routeCode, jobCode, globalsByType, reexported);
            wirings.add(pkg.isEmpty() ? wiringName : pkg + "." + wiringName);
            for (TypeElement provider : providers) {
                collectService(provider);
            }
            ownModules.add(module.getQualifiedName().toString());
            imports.forEach(t -> importedModules.add(t.getQualifiedName().toString()));
            moduleJson.add("{\"name\":" + q(module.getSimpleName().toString())
                + ",\"type\":" + q(module.getQualifiedName().toString())
                + ",\"wiring\":" + q((pkg.isEmpty() ? "" : pkg + ".") + wiringName)
                + ",\"imports\":" + qList(imports.stream().map(t -> t.getQualifiedName().toString()).toList())
                + ",\"providers\":" + qList(List.copyOf(provided.keySet()))
                + ",\"controllers\":" + qList(List.copyOf(controllerNodes.keySet()))
                + ",\"exports\":" + qList(exports.stream().map(t -> t.getQualifiedName().toString()).toList())
                + ",\"config\":" + qList(configs.stream().map(t -> t.getQualifiedName().toString()).toList())
                + (isGlobal(module) ? ",\"global\":true" : "")
                + "}");
        }

        private void resolveSupertypes(Map<String, Node> provided, Set<String> external) {
            resolveSupertypes(provided, provided, external);
        }

        /**
         * Modular-monolith boundaries: a class in {@code <module package>.internal} (or below it)
         * belongs to that module. Its module may not export it, and other modules may not list it.
         */
        private void checkInternalPackages(List<TypeElement> providers, List<TypeElement> controllers,
                                           List<TypeElement> exports) {
            for (TypeElement export : exports) {
                TypeElement owner = internalOwner(export);
                if (owner != null && owner.equals(module)) {
                    fail(module, module.getSimpleName() + " exports " + export.getSimpleName() + " from its internal package."
                        + " Move " + export.getSimpleName() + " to the module's api package, or remove it from exports.");
                }
            }
            for (List<TypeElement> listed : List.of(providers, controllers)) {
                for (TypeElement type : listed) {
                    TypeElement owner = internalOwner(type);
                    String ownerPkg = owner == null ? null
                        : processingEnv.getElementUtils().getPackageOf(owner).getQualifiedName().toString();
                    if (owner != null && !pkg.equals(ownerPkg) && !pkg.startsWith(ownerPkg + ".")) {
                        fail(module, module.getSimpleName() + " lists " + type.getSimpleName() + ", which is internal to "
                            + owner.getSimpleName() + ". Import " + owner.getSimpleName() + " and use what it exports, or"
                            + " move " + type.getSimpleName() + " out of the internal package.");
                    }
                }
            }
        }

        /** The module that owns {@code type} when it's in an {@code internal} package, else null. */
        private TypeElement internalOwner(TypeElement type) {
            String typePkg = processingEnv.getElementUtils().getPackageOf(type).getQualifiedName().toString();
            int at = (typePkg + ".").indexOf(".internal.");
            if (at <= 0) {
                return null;
            }
            var ownerPkg = processingEnv.getElementUtils().getPackageElement(typePkg.substring(0, at));
            if (ownerPkg == null) {
                return null;
            }
            for (Element e : ownerPkg.getEnclosedElements()) {
                if (e instanceof TypeElement t && annotation(t, A + "Module") != null) {
                    return t;
                }
            }
            return null;
        }

        /**
         * Lets a provider ask for an interface or superclass, such as {@code Transactions}, when
         * exactly one available provider is one: {@code Db} for {@code Transactions}. An exact
         * match always wins; two or more candidates are an error.
         */
        private void resolveSupertypes(Map<String, Node> nodes, Map<String, Node> provided, Set<String> external) {
            var types = processingEnv.getTypeUtils();
            var elements = processingEnv.getElementUtils();
            for (Map.Entry<String, Node> entry : nodes.entrySet()) {
                Node node = entry.getValue();
                List<String> deps = new ArrayList<>();
                String factory = node.factory();
                for (String dep : node.deps()) {
                    String resolved = dep;
                    TypeElement wanted = elements.getTypeElement(dep);
                    if (!provided.containsKey(dep) && !external.contains(dep) && !CORE_TYPES.contains(dep) && wanted != null
                        && !ConfigRecordGenerator.applies(wanted)) {
                        List<String> candidates = new ArrayList<>();
                        Set<String> available = new LinkedHashSet<>(provided.keySet());
                        available.addAll(external);
                        for (String candidate : available) {
                            TypeElement element = elements.getTypeElement(candidate);
                            if (!candidate.equals(node.type()) && element != null
                                && types.isAssignable(types.erasure(element.asType()), types.erasure(wanted.asType()))) {
                                candidates.add(candidate);
                            }
                        }
                        if (candidates.size() == 1) {
                            resolved = candidates.getFirst();
                        } else if (candidates.size() > 1 && dep.equals(TransactionalSubclass.TRANSACTIONS)) {
                            ambiguous.add(node.type() + "->" + dep);
                            fail(node.origin(), simple(node.type()) + " uses @Transactional and can see "
                                + String.join(" and ", candidates.stream().map(MarlinProcessor::simple).toList())
                                + ". Name the one its transactions run on: " + String.join(" or ", candidates.stream()
                                    .map(c -> "@Transactional(" + simple(c) + ".class)").toList()) + ".");
                        } else if (candidates.size() > 1) {
                            ambiguous.add(node.type() + "->" + dep);
                            fail(node.origin(), simple(node.type()) + " needs " + simple(dep) + ", and "
                                + String.join(" and ", candidates.stream().map(MarlinProcessor::simple).toList())
                                + " are all " + simple(dep) + ". Inject the one you want by its class, or keep one of"
                                + " them in providers.");
                        }
                    }
                    deps.add(resolved);
                    // %Resolved@Wanted% expands to c.resolve(Wanted.class, resolved), so tests can override Wanted.
                    factory = factory.replace("%" + dep + "%", "%" + (resolved.equals(dep) ? dep : resolved + "@" + dep) + "%");
                }
                entry.setValue(new Node(node.type(), node.var(), node.origin(), deps, factory));
            }
        }

        private void addNode(Map<String, Node> provided, Node node) {
            if (node == null) {
                return;
            }
            if (provided.containsKey(node.type())) {
                fail(node.origin(), simple(node.type()) + " is provided twice in " + module.getSimpleName() + ". Keep one: list it in"
                    + " providers or return it from a @Provides method, not both.");
                return;
            }
            provided.put(node.type(), node);
        }

        private Node classNode(TypeElement type, Set<String> usedVars, String list) {
            String name = type.getQualifiedName().toString();
            if (AdminClasses.isAdmin(type) && !list.equals("controllers")) {
                fail(module, type.getSimpleName() + " is @Admin, so it goes in controllers, not " + list + ".");
                broken.add(name);
                return null;
            }
            if (ConfigRecordGenerator.applies(type)) {
                fail(module, type.getSimpleName() + " is a @Config record: it's read from config wherever a constructor asks for it,"
                    + " so it isn't a provider. Remove it from " + list + ", or move it to config to scope it to "
                    + module.getSimpleName() + ".");
                broken.add(name);
                return null;
            }
            if (MongoRepositoryGenerator.applies(type)) {
                listedMongoRepositories.add(name);
                if (!list.equals("providers")) {
                    fail(module, type.getSimpleName() + " is a MongoDB @Repository, so it goes in providers, not " + list + ".");
                    return null;
                }
                var repository = mongoRepositories().ensureRepository(type, this::fail);
                if (repository.isEmpty()) {
                    ok = false;
                    broken.add(name);
                    return null;
                }
                List<String> deps = new ArrayList<>(List.of(MongoRepositoryGenerator.MONGO));
                if (repository.get().tenants()) deps.add(MongoRepositoryGenerator.TENANTS);
                return new Node(name, uniqueVar(type.getSimpleName().toString(), usedVars, packageRoots), type, deps,
                    "new " + repository.get().implName() + "(" + String.join(", ", deps.stream().map(d -> "%" + d + "%").toList()) + ")");
            }
            if (RepositoryGenerator.applies(type)) {
                listedRepositories.add(name);
                if (!list.equals("providers")) {
                    fail(module, type.getSimpleName() + " is a @Repository, so it goes in providers, not " + list + ".");
                    return null;
                }
                var repository = repositories().ensure(type, this::fail);
                if (repository.isEmpty()) {
                    ok = false;   // the repository's own errors are already reported
                    broken.add(name);
                    return null;
                }
                List<String> deps = new ArrayList<>(List.of(RepositoryGenerator.DB));
                if (repository.get().tenants()) {
                    deps.add(RepositoryGenerator.TENANTS);
                }
                String args = "(" + String.join(", ", deps.stream().map(d -> "%" + d + "%").toList()) + ")";
                RepositoryGenerator.Audit audit = repository.get().audit();
                String factory = "new " + repository.get().implName() + args;
                if (audit != null && audit.plain() == null) {
                    factory = "%" + RepositoryGenerator.AUDITS + "%.notAudited(\"" + audit.table() + "\", \"" + audit.record()
                        + "\", " + factory + ")";
                } else if (audit != null) {
                    // Built at the level @Audited and marlin.audit choose together at startup (ADR 0090).
                    String indent = "\n                ";
                    factory = "%" + RepositoryGenerator.AUDITS + "%.<" + name + ">repository(\"" + audit.table() + "\", "
                        + (audit.coded() == null ? "null" : "dev.blackmarlin.data.Audited.Level." + audit.coded()) + ","
                        + indent + "() -> new " + audit.plain() + args + ","
                        + indent + "() -> new " + audit.basic() + args + ","
                        + indent + "() -> new " + audit.advanced() + args + ")";
                }
                return new Node(name, uniqueVar(type.getSimpleName().toString(), usedVars, packageRoots), type, deps, factory);
            }
            if (HttpClientGenerator.applies(type)) {
                listedClients.add(name);
                if (!list.equals("providers")) {
                    fail(module, type.getSimpleName() + " is an @HttpClient, so it goes in providers, not " + list + ".");
                    return null;
                }
                var client = clients().ensure(type, this::fail);
                if (client.isEmpty()) {
                    ok = false;   // the client's own errors are already reported
                    broken.add(name);
                    return null;
                }
                return new Node(name, uniqueVar(type.getSimpleName().toString(), usedVars, packageRoots), type,
                    List.of(HttpClientGenerator.CONFIG), "new " + client.get().implName() + "(%" + HttpClientGenerator.CONFIG + "%)");
            }
            if (MapperGenerator.applies(type)) {
                if (!list.equals("providers")) {
                    fail(module, type.getSimpleName() + " is a @Mapper, so it goes in providers, not " + list + ".");
                    return null;
                }
                var mapper = mappers().ensure(type, this::fail);
                if (mapper.isEmpty()) {
                    ok = false;   // the mapper's own errors are already reported
                    broken.add(name);
                    return null;
                }
                return new Node(name, uniqueVar(type.getSimpleName().toString(), usedVars, packageRoots), type, List.of(),
                    "new " + mapper.get().implName() + "()");
            }
            if (type.getKind() != ElementKind.CLASS || type.getModifiers().contains(Modifier.ABSTRACT)) {
                fail(module, type.getSimpleName() + " in " + list + " is an interface or abstract class. Provide it"
                    + " with a @Provides method in " + module.getSimpleName() + ".");
                broken.add(name);
                return null;
            }
            List<ExecutableElement> constructors = new ArrayList<>();
            for (Element member : type.getEnclosedElements()) {
                if (member.getKind() == ElementKind.CONSTRUCTOR && member.getModifiers().contains(Modifier.PUBLIC)) {
                    constructors.add((ExecutableElement) member);
                }
            }
            if (constructors.size() != 1) {
                fail(type, type.getSimpleName() + " has " + constructors.size() + " public constructors. Keep exactly one:"
                    + " Black Marlin injects through it.");
                broken.add(name);   // so what injects or exports it doesn't fail too
                return null;
            }
            List<String> deps = new ArrayList<>();
            List<String> placeholders = new ArrayList<>();
            for (VariableElement parameter : constructors.getFirst().getParameters()) {
                String dep = dependencyType(parameter);
                if (dep == null) {
                    continue;
                }
                deps.add(dep);
                placeholders.add("%" + dep + "%");
            }
            String created = name;
            if (TransactionalSubclass.applies(type)) {
                transactionalProviders.add(name);
                // Empty after an error (reported through fail) or when there's no method to wrap.
                var subclass = transactional().ensure(type, constructors.getFirst(), this::fail);
                if (subclass.isPresent()) {
                    created = subclass.get().name();
                    if (subclass.get().transactions()) {
                        deps.add(subclass.get().store());
                        placeholders.add("%" + subclass.get().store() + "%");
                    }
                    if (subclass.get().caches()) {
                        deps.add(TransactionalSubclass.CACHES);
                        placeholders.add("%" + TransactionalSubclass.CACHES + "%");
                    }
                }
            }
            return new Node(name, uniqueVar(type.getSimpleName().toString(), usedVars, packageRoots), type, deps,
                "new " + created + "(" + String.join(", ", placeholders) + ")");
        }

        private Node providesNode(ExecutableElement method, Set<String> usedVars) {
            if (!method.getModifiers().contains(Modifier.STATIC)) {
                fail(method, "@Provides method " + method.getSimpleName() + " must be static. Add the static modifier.");
                return null;
            }
            if (method.getReturnType().getKind() != TypeKind.DECLARED) {
                fail(method, "@Provides method " + method.getSimpleName() + " must return a class or interface type. Wrap the value"
                    + " in a small provider class.");
                return null;
            }
            String type = erasure(method.getReturnType());
            listedClients.add(type);   // an @HttpClient built here, such as with its own interceptor, is provided
            if (processingEnv.getTypeUtils().asElement(method.getReturnType()) instanceof TypeElement returned
                && returned.getKind() == ElementKind.CLASS && TransactionalSubclass.applies(returned)) {
                transactionalProviders.add(type);
                boolean caching = returned.getEnclosedElements().stream().anyMatch(TransactionalSubclass::caches);
                fail(method, returned.getSimpleName() + " uses " + (caching ? "@Cached" : "@Transactional") + ", but @Provides method "
                    + method.getSimpleName() + " creates it, so Black Marlin can't add " + (caching ? "caching" : "transactions")
                    + " to it. List " + returned.getSimpleName() + " in providers instead.");
                return null;
            }
            List<String> deps = new ArrayList<>();
            List<String> placeholders = new ArrayList<>();
            AnnotationMirror grpcClient = annotation(method, GrpcServices.CLIENT);
            String grpcName = grpcClient == null ? null : string(grpcClient, "value").strip();
            if (grpcName != null && !grpcName.matches("[A-Za-z0-9][A-Za-z0-9_-]*")) {
                fail(method, "@GrpcClient(\"" + grpcName + "\") on " + method.getSimpleName() + " isn't a client name: its settings go"
                    + " under marlin.grpc.clients.<name>. Use letters, digits, '-' and '_', such as @GrpcClient(\"billing\").");
                return null;
            }
            boolean channelTaken = false;
            for (VariableElement parameter : method.getParameters()) {
                String dep = dependencyType(parameter);
                if (dep == null) {
                    continue;
                }
                if (dep.equals(GrpcServices.CHANNEL)) {
                    if (grpcName == null) {
                        fail(parameter, "@Provides method " + method.getSimpleName() + " takes a GrpcChannel, but nothing says which"
                            + " service it calls. Add @GrpcClient(\"billing\") to the method, naming the client whose settings are"
                            + " under marlin.grpc.clients.billing.");
                        return null;
                    }
                    if (channelTaken) {
                        fail(parameter, "@GrpcClient method " + method.getSimpleName() + " takes two GrpcChannels. It gets one, for"
                            + " the " + grpcName + " client; make a provider per client to call several services.");
                        return null;
                    }
                    channelTaken = true;
                    placeholders.add(GrpcServices.CHANNEL + ".fromConfig(" + appVar + ", " + q(grpcName) + ")");
                    continue;
                }
                deps.add(dep);
                placeholders.add("%" + dep + "%");
            }
            if (grpcName != null) {
                if (!channelTaken) {
                    fail(method, "@GrpcClient method " + method.getSimpleName() + " doesn't take a GrpcChannel, so it has nothing to"
                        + " call " + grpcName + " with. Add a GrpcChannel parameter and make the stub from it, such as"
                        + " `BillingGrpc.newBlockingStub(channel)`.");
                    return null;
                }
                String service = GrpcServices.serviceOfStub(method.getReturnType());
                String provider = module.getQualifiedName() + "#" + method.getSimpleName();
                grpcClientsJson.put(provider, "{\"name\":" + q(grpcName) + ",\"service\":" + (service == null ? "null" : q(service))
                    + ",\"stub\":" + q(type) + ",\"provider\":" + q(provider) + ",\"module\":" + q(module.getQualifiedName().toString())
                    + "}");
            }
            return new Node(type, uniqueVar(method.getSimpleName().toString(), usedVars, packageRoots), method, deps,
                module.getQualifiedName() + "." + method.getSimpleName() + "(" + String.join(", ", placeholders) + ")");
        }

        private String dependencyType(VariableElement parameter) {
            TypeMirror type = parameter.asType();
            if (type.getKind() != TypeKind.DECLARED) {
                fail(parameter, "Can't inject " + type + " " + parameter.getSimpleName() + ": inject a provider type instead.");
                return null;
            }
            if (!((DeclaredType) type).getTypeArguments().isEmpty()) {
                fail(parameter, "Can't inject the generic type " + type + " yet. Wrap it in a provider class.");
                return null;
            }
            return erasure(type);
        }

        /** Orders providers so each comes after its dependencies; reports cycles. */
        private List<Node> order(Map<String, Node> provided, Map<String, Node> controllers) {
            List<Node> ordered = new ArrayList<>();
            Set<String> done = new HashSet<>();
            List<String> path = new ArrayList<>();
            for (Node node : provided.values()) {
                visit(node, provided, done, path, ordered);
            }
            for (Node node : controllers.values()) {
                visit(node, provided, done, path, ordered);
            }
            return ordered;
        }

        private void visit(Node node, Map<String, Node> provided, Set<String> done, List<String> path, List<Node> ordered) {
            if (done.contains(node.type())) {
                return;
            }
            if (path.contains(node.type())) {
                List<String> cycle = new ArrayList<>(path.subList(path.indexOf(node.type()), path.size()));
                cycle.add(node.type());
                fail(node.origin(), "Dependency cycle: " + String.join(" -> ", cycle.stream().map(MarlinProcessor::simple).toList())
                    + ". Break it by moving shared logic into a third provider.");
                return;
            }
            path.add(node.type());
            for (String dep : node.deps()) {
                Node next = provided.get(dep);
                if (next != null) {
                    visit(next, provided, done, path, ordered);
                }
            }
            path.removeLast();
            if (done.add(node.type())) {
                ordered.add(node);
            }
        }

        private void routes(TypeElement controller, Node node, Map<String, Node> provided, Set<String> external,
                            List<String> code) {
            AnnotationMirror controllerAnnotation = annotation(controller, A + "Controller");
            String basePath = controllerAnnotation == null ? "" : string(controllerAnnotation, "value");
            List<String> classGuards = guards(controller, provided, external);
            List<String> classInterceptors = interceptors(controller, provided, external);

            for (Element member : controller.getEnclosedElements()) {
                if (!(member instanceof ExecutableElement method)) {
                    continue;
                }
                String httpMethod = null;
                AnnotationMirror mapping = null;
                for (Map.Entry<String, String> e : HTTP_ANNOTATIONS.entrySet()) {
                    AnnotationMirror m = annotation(method, e.getKey());
                    if (m != null) {
                        if (httpMethod != null) {
                            fail(method, method.getSimpleName() + " has more than one HTTP method annotation. Keep one, and add a second"
                                + " method for the other HTTP method.");
                        }
                        httpMethod = e.getValue();
                        mapping = m;
                    }
                }
                if (httpMethod == null) {
                    continue;
                }
                if (!method.getModifiers().contains(Modifier.PUBLIC) || method.getModifiers().contains(Modifier.STATIC)) {
                    fail(method, "Route method " + method.getSimpleName() + " must be public and not static. Make it a public"
                        + " instance method.");
                    continue;
                }
                String path = joinPath(basePath, string(mapping, "value"));
                Access access = access(controller, method, httpMethod + " " + path);
                if (access == null) {
                    continue;
                }
                if (access.isPublic()) {
                    for (VariableElement parameter : method.getParameters()) {
                        if (annotation(parameter, CURRENT_USER) != null) {
                            fail(parameter, "@CurrentUser on " + controller.getSimpleName() + "." + method.getSimpleName()
                                + " is always 401: the route is @Public, so nobody is signed in. Mark the route @Authenticated,"
                                + " @Roles or @Permission, or remove the parameter.");
                        }
                    }
                }
                Set<String> pathParams = new LinkedHashSet<>();
                Matcher matcher = PATH_PARAM.matcher(path);
                while (matcher.find()) {
                    pathParams.add(matcher.group(1));
                }

                Validation v = validation();
                List<String> args = new ArrayList<>();
                List<String> locals = new ArrayList<>();
                List<String> prelude = new ArrayList<>();
                List<String> paramJson = new ArrayList<>();
                Set<String> taken = new HashSet<>(usedVars);
                taken.addAll(packageRoots);
                taken.addAll(fieldNames);
                String violations = freeLocal("violations", taken);
                boolean paramChecks = false;
                String bodyType = null;
                String bodyMedia = "application/json";
                String streamLocal = null;
                for (VariableElement parameter : method.getParameters()) {
                    TypeMirror type = parameter.asType();
                    String literal = classLiteral(type);
                    AnnotationMirror param = annotation(parameter, A + "Param");
                    AnnotationMirror query = annotation(parameter, A + "Query");
                    AnnotationMirror header = annotation(parameter, A + "Header");
                    AnnotationMirror body = annotation(parameter, A + "Body");
                    AnnotationMirror form = annotation(parameter, A + "Form");
                    String formRead = null;
                    if ((body != null || form != null) && bodyType != null) {
                        fail(parameter, method.getSimpleName() + " takes a request body twice. A route has one @Body or"
                            + " @Form parameter; put the other fields in the same record.");
                    }
                    AnnotationMirror source = paramSource(parameter);
                    List<Validation.Constraint> constraints = v.constraints(parameter);
                    String local = freeLocal(parameter.getSimpleName().toString(), taken);
                    String expr;
                    String bound = null;
                    String in = null;
                    List<String> checks = new ArrayList<>();
                    if (param != null || query != null || header != null) {
                        AnnotationMirror binding = param != null ? param : query != null ? query : header;
                        in = param != null ? "path" : query != null ? "query" : "header";
                        bound = nameOr(string(binding, "value"), parameter);
                        if (param != null && !pathParams.contains(bound)) {
                            fail(parameter, "@Param(\"" + bound + "\") doesn't match the path " + path + ". Path parameters: "
                                + pathParams + ". Rename the parameter or the placeholder so they match.");
                        }
                        String getter = param != null ? "pathParam" : in;
                        expr = ctxVar + "." + getter + "(" + q(bound) + ", " + literal + ")";
                        String schema = v.schemaJson(type, constraints);
                        boolean required = param != null || type.getKind().isPrimitive() || Validation.requires(constraints);
                        collectSchema(type);
                        paramJson.add("{\"name\":" + q(bound) + ",\"in\":" + q(in) + ",\"type\":" + q(erasureOrPrimitive(type))
                            + ",\"required\":" + required + (schema == null ? "" : ",\"constraints\":" + schema) + "}");
                        if (!constraints.isEmpty() && v.check(parameter, in + " parameter '" + bound + "'", type, constraints, this::fail)) {
                            String hint = bound;
                            checks.addAll(v.calls(CHECK, violations, q(bound), local, type, constraints,
                                (h, regexp) -> wiringField("java.util.regex.Pattern", Validation.constantName(hint, fieldNames),
                                    "java.util.regex.Pattern.compile(" + q(regexp) + ")"), hint));
                            paramChecks = true;
                        }
                    } else if (body != null) {
                        boolean generic = type instanceof DeclaredType declared && !declared.getTypeArguments().isEmpty();
                        // A generic body such as List<Line> is read through a type reference, so Jackson sees the
                        // item type; the metadata keeps the full type, as it does for return types.
                        String fullType = type.toString().replaceAll("@[\\w.]+(\\([^)]*\\))?\\s*", "");
                        expr = generic
                            ? ctxVar + ".body(new tools.jackson.core.type.TypeReference<" + fullType + ">() {})"
                            : ctxVar + ".body(" + literal + ")";
                        bodyType = generic ? fullType : erasureOrPrimitive(type);
                        if (processingEnv.getTypeUtils().asElement(type) instanceof TypeElement record
                            && record.getKind() == ElementKind.RECORD && floatWarned.add(record.getQualifiedName().toString())) {
                            MoneyTypes.warnFloats(processingEnv, record);
                        }
                        collectSchema(type);
                        if (!constraints.isEmpty()) {
                            fail(parameter, "Put constraints on the fields of " + simple(bodyType) + ", not on the @Body parameter."
                                + " The body is always required.");
                        }
                        TypeElement validated = generic ? validatedArgument((DeclaredType) type, v) : null;
                        if (validated != null) {
                            String shown = fullType.replaceAll("\\b[a-z]\\w*\\.", "");   // List<Line>, without packages
                            fail(parameter, "@Body " + shown + " holds " + validated.getSimpleName() + ", which has constraints,"
                                + " and the items of a generic body aren't validated yet. Wrap them in a record, for example"
                                + " `record " + capitalize(parameter.getSimpleName().toString()) + "(" + shown + " items)`.");
                        }
                        TypeElement record = type.getKind() == TypeKind.DECLARED
                            && ((DeclaredType) type).asElement().getKind() == ElementKind.RECORD
                            ? (TypeElement) ((DeclaredType) type).asElement() : null;
                        if (!generic && record == null && v.heldRecord(type) != null && v.needsValidator(v.heldRecord(type))) {
                            fail(parameter, "Validating a @Body array isn't supported yet. Wrap the items in a record, for example"
                                + " `record " + capitalize(parameter.getSimpleName().toString()) + "(List<"
                                + v.heldRecord(type).getSimpleName() + "> items)`.");
                        }
                        RecordComponentElement upload = record == null ? null : forms().uploadIn(record);
                        if (upload != null) {
                            fail(parameter, "@Body " + simple(bodyType) + " has an Upload component, '" + upload.getSimpleName()
                                + "', but a JSON body can't carry files. Use @Form instead of @Body; the client then sends"
                                + " multipart/form-data.");
                        }
                        if (record != null && v.needsValidator(record) && v.ensureValidator(record, parameter, this::fail)) {
                            String validator = v.validatorName(record);
                            checks.add(validator + ".validate(" + local + ", \"\", " + violations + ");");
                            expr = validator + ".checked(" + expr + ")";
                        }
                    } else if (form != null) {
                        bodyType = erasureOrPrimitive(type);
                        TypeElement record = type.getKind() == TypeKind.DECLARED
                            && ((DeclaredType) type).asElement().getKind() == ElementKind.RECORD
                            ? (TypeElement) ((DeclaredType) type).asElement() : null;
                        expr = "null";
                        if (!constraints.isEmpty()) {
                            fail(parameter, "Put constraints on the fields of " + simple(bodyType) + ", not on the @Form parameter.");
                        }
                        if (record == null) {
                            fail(parameter, "@Form goes on a record whose components are the form's fields, for example `record "
                                + capitalize(parameter.getSimpleName().toString()) + "(String title, Upload file)`, not on "
                                + type + ".");
                        } else {
                            String reader = forms().ensureReader(record, parameter, this::fail);
                            if (reader != null) {
                                bodyMedia = forms().hasFiles(record) ? "multipart/form-data" : "application/x-www-form-urlencoded";
                                collectSchema(type);
                                formRead = reader + ".read(" + ctxVar + ")";
                                expr = formRead;
                                if (v.needsValidator(record) && v.ensureValidator(record, parameter, this::fail)) {
                                    String validator = v.validatorName(record);
                                    checks.add(validator + ".validate(" + local + ", \"\", " + violations + ");");
                                    expr = validator + ".checked(" + formRead + ")";
                                }
                            }
                        }
                    } else if (source != null) {
                        expr = resolverCall(parameter, source, provided, external);
                    } else if (type.getKind() == TypeKind.DECLARED && erasure(type).equals(CONTEXT)) {
                        expr = ctxVar;
                    } else if (type.getKind() == TypeKind.DECLARED && erasure(type).equals(EVENT_STREAM)) {
                        // An event stream (ADR 0064): the method runs once the stream is open, with the
                        // other arguments bound and checked first, so a bad request still gets a 400.
                        if (streamLocal != null) {
                            fail(parameter, controller.getSimpleName() + "." + method.getSimpleName() + " takes two EventStream parameters. A route opens one"
                                + " stream; remove the second.");
                        }
                        streamLocal = local;
                        expr = local;
                    } else {
                        fail(parameter, "Parameter " + parameter.getSimpleName() + " of " + method.getSimpleName()
                            + " needs @Param, @Query, @Header, @Body or @Form, a parameter annotation such as @CurrentUser, or must"
                            + " be a Context.");
                        expr = "null";
                    }
                    if (bound == null && body == null && form == null && !constraints.isEmpty()) {
                        fail(parameter, "Constraints on " + parameter.getSimpleName() + " are never checked: only @Param, @Query,"
                            + " @Header and @Body fields are validated. Remove them.");
                    }
                    args.add(expr);
                    locals.add(local);
                    if (local.equals(streamLocal)) {
                        continue;
                    }
                    // With parameter checks, every argument is bound first so one response lists every problem.
                    String plain = body != null && expr.endsWith(".checked(" + ctxVar + ".body(" + literal + "))")
                        ? ctxVar + ".body(" + literal + ")" : formRead != null ? formRead : expr;
                    prelude.add("            var " + local + " = " + plain + ";\n");
                    for (String check : checks) {
                        prelude.add("            " + check + "\n");
                    }
                }

                List<String> guardExprs = new ArrayList<>();
                if (!access.isPublic()) {
                    guardExprs.add(appVar + ".access(" + access.ruleExpression() + ")");
                }
                guardExprs.addAll(classGuards);
                guardExprs.addAll(guards(method, provided, external));
                List<String> interceptorExprs = new ArrayList<>();
                // Outermost, so it counts the statements of every interceptor inside it too.
                AnnotationMirror budget = annotation(method, A + "QueryBudget");
                if (budget == null) {
                    budget = annotation(controller, A + "QueryBudget");
                }
                Integer budgetValue = budget == null ? null : (Integer) value(budget, "value").getValue();
                if (budgetValue != null && budgetValue < 1) {
                    fail(method, "@QueryBudget(" + budgetValue + ")" + (annotation(method, A + "QueryBudget") != null ? ""
                        : " (from " + controller.getSimpleName() + ")") + " allows no SQL at all. Use 1 or more, or remove"
                        + " @QueryBudget from a route that needs no database.");
                    budgetValue = null;
                }
                if (budgetValue != null) {
                    interceptorExprs.add("new dev.blackmarlin.core.http.QueryBudgetInterceptor(" + budgetValue + ", "
                        + q(httpMethod + " " + path) + ")");
                }
                String webhookExpr = verifyWebhook(controller, method, access.isPublic());
                if (webhookExpr != null) {
                    interceptorExprs.add(webhookExpr);
                }
                interceptorExprs.addAll(flagged(controller, method));
                AnnotationMirror rateLimit = annotation(method, A + "RateLimit");
                if (rateLimit == null) {
                    rateLimit = annotation(controller, A + "RateLimit");
                }
                String rateLimitExpr = rateLimit == null ? null : rateLimit(method, rateLimit);
                if (rateLimitExpr != null) {
                    interceptorExprs.add(rateLimitExpr);
                }
                AnnotationMirror idempotent = annotation(method, A + "Idempotent");
                String idempotencyExpr = idempotent == null ? null : idempotency(method, httpMethod, idempotent);
                if (idempotencyExpr != null) {
                    interceptorExprs.add(idempotencyExpr);
                }
                interceptorExprs.addAll(classInterceptors);
                interceptorExprs.addAll(interceptors(method, provided, external));
                AnnotationMirror status = annotation(method, A + "Status");
                List<Integer> statuses = status == null ? List.of() : statusCodes(controller, method, status);
                int statusCode = statuses.isEmpty() ? 0 : statuses.getFirst();

                String ruleCheck = access.rules().isEmpty() ? null
                    : ruleCheck(controller, method, access, locals, provided, external, taken);
                StringBuilder lambda = new StringBuilder();
                if (annotation(method, A + "NoCompression") != null || annotation(controller, A + "NoCompression") != null) {
                    lambda.append("            ").append(ctxVar).append(".noCompression();\n");
                }
                String call;
                if (streamLocal != null) {
                    if (!httpMethod.equals("GET")) {
                        fail(method, httpMethod + " " + path + " opens an event stream, but browsers' EventSource only sends GET."
                            + " Make it a @Get route; send what the stream needs as @Param or @Query.");
                    }
                    if (method.getReturnType().getKind() != TypeKind.VOID) {
                        fail(method, controller.getSimpleName() + "." + method.getSimpleName() + " opens an event stream, so its answer is the events it sends."
                            + " Make it return void and send values with stream.send(...).");
                    }
                    if (status != null) {
                        fail(method, "@Status on " + controller.getSimpleName() + "." + method.getSimpleName() + " has no effect: an event stream always answers 200."
                            + " Remove @Status.");
                    }
                    if (bodyType != null) {
                        fail(method, controller.getSimpleName() + "." + method.getSimpleName() + " opens an event stream, so it can't read a request body. Send"
                            + " what the stream needs as @Param or @Query.");
                    }
                }
                if (streamLocal != null) {
                    if (paramChecks) {
                        lambda.append("            var ").append(violations).append(" = new ").append(VIOLATIONS).append("();\n");
                    }
                    prelude.forEach(lambda::append);
                    if (paramChecks) {
                        lambda.append("            ").append(violations).append(".throwIfAny();\n");
                    }
                    if (ruleCheck != null) {
                        lambda.append(ruleCheck);
                    }
                    lambda.append("            ").append(ctxVar).append(".events(").append(streamLocal).append(" -> ")
                        .append(node.var()).append(".").append(method.getSimpleName()).append("(")
                        .append(String.join(", ", locals)).append("));\n");
                    call = null;
                } else if (paramChecks || ruleCheck != null) {
                    if (paramChecks) {
                        lambda.append("            var ").append(violations).append(" = new ").append(VIOLATIONS).append("();\n");
                    }
                    prelude.forEach(lambda::append);
                    if (paramChecks) {
                        lambda.append("            ").append(violations).append(".throwIfAny();\n");
                    }
                    if (ruleCheck != null) {
                        lambda.append(ruleCheck);
                    }
                    call = node.var() + "." + method.getSimpleName() + "(" + String.join(", ", locals) + ")";
                } else {
                    call = node.var() + "." + method.getSimpleName() + "(" + String.join(", ", args) + ")";
                }
                String source = controller.getQualifiedName() + "#" + method.getSimpleName();
                TypeMirror valueType = method.getReturnType();
                TypeMirror awaited = asyncValue(valueType);
                if (awaited != null && call != null) {
                    call = "dev.blackmarlin.core.async.Async.await(" + call + ")";
                    valueType = awaited;
                }
                boolean returnsValue = call != null && valueType.getKind() != TypeKind.VOID
                    && !erasure(valueType).equals("java.lang.Void");
                boolean download = returnsValue && erasure(valueType).equals("dev.blackmarlin.core.http.Download");
                boolean view = returnsValue && erasure(valueType).equals("dev.blackmarlin.core.http.View");
                boolean response = returnsValue && erasure(valueType).equals(RESPONSE);
                // A Response<T>'s body: T, or null for Response<Void> (ADR 0075).
                TypeMirror responseBody = response ? responseBody(controller, method, valueType) : null;
                if (response) {
                    if (statusCode == 0) {
                        statusCode = responseBody == null ? 204 : 200;
                        statuses = List.of(statusCode);
                    }
                    List<Integer> errors = statuses.stream().filter(listed -> listed >= 400).toList();
                    if (!errors.isEmpty()) {
                        processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, "@Status on "
                            + controller.getSimpleName() + "." + method.getSimpleName() + " lists " + errors.getFirst()
                            + ", an error. Throw it instead, as new HttpStatusException(" + errors.getFirst()
                            + ", \"...\") or an exception with @ErrorStatus, so the client gets the app's problem+json;"
                            + " list only the statuses of a success.", method);
                    }
                } else if (statuses.size() > 1 && call != null) {
                    String body = returnsValue ? MarlinProcessor.shown(valueType.toString()) : "Void";
                    processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, "@Status on "
                        + controller.getSimpleName() + "." + method.getSimpleName() + " lists " + statuses.size()
                        + " statuses, but the method returns " + (returnsValue ? body : "nothing") + ", so it always answers "
                        + statusCode + ". Return Response<" + body + "> to choose the status as it runs, or list one"
                        + " status.", method);
                }
                if (call == null) {
                    // An event stream: ctx.events(...) above sends the response.
                } else if (response) {
                    // A Response<T>: its status, headers and body, as the method chose them.
                    lambda.append("            var ").append(resultVar).append(" = ").append(call).append(";\n");
                    lambda.append("            ").append(ctxVar).append(".respond(").append(resultVar).append(", ")
                        .append(q(controller.getSimpleName() + "." + method.getSimpleName())).append(", ")
                        .append(statuses.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(", "))).append(");\n");
                    if (responseBody != null) {
                        collectSchema(responseBody);
                    }
                } else if (view) {
                    // A page: rendered by the app's template engine and sent as HTML.
                    lambda.append("            var ").append(resultVar).append(" = ").append(call).append(";\n");
                    lambda.append("            ").append(ctxVar).append(statusCode > 0 ? ".status(" + statusCode + ")" : "")
                        .append(".render(").append(resultVar).append(");\n");
                } else if (download) {
                    // A file or stream: sent as it's read, answering Range and conditional requests.
                    lambda.append("            var ").append(resultVar).append(" = ").append(call).append(";\n");
                    lambda.append("            ").append(ctxVar).append(statusCode > 0 ? ".status(" + statusCode + ")" : "")
                        .append(".download(").append(resultVar).append(");\n");
                } else if (returnsValue) {
                    lambda.append("            var ").append(resultVar).append(" = ").append(call).append(";\n");
                    lambda.append("            ").append(ctxVar).append(statusCode > 0 ? ".status(" + statusCode + ")" : "")
                        .append(".json(").append(resultVar).append(");\n");
                    collectSchema(valueType);
                } else {
                    lambda.append("            ").append(call).append(";\n");
                    if (statusCode > 0) {
                        lambda.append("            ").append(ctxVar).append(".status(").append(statusCode).append(");\n");
                    }
                }
                code.add("        // " + httpMethod + " " + path + " -> " + controller.getSimpleName() + "." + method.getSimpleName()
                    + " (" + access.summary() + (access.fromDefault() ? ", the app default" : "") + ")\n"
                    + "        " + appVar + ".route(HttpMethod." + httpMethod + ", " + q(path) + ", " + guardList(guardExprs)
                    + (interceptorExprs.isEmpty() ? "" : ", " + guardList(interceptorExprs)) + ", " + ctxVar + " -> {\n"
                    + lambda
                    + "        }, " + q(source) + ");\n");

                List<String> reads = cacheTags("Reads", controller, method, httpMethod.equals("GET"));
                List<String> changes = cacheTags("Changes", controller, method, !httpMethod.equals("GET"));
                readTags.addAll(reads);
                changes.forEach(tag -> changedTags.putIfAbsent(tag, method));
                routeJson.add("{\"method\":" + q(httpMethod) + ",\"path\":" + q(path)
                    + ",\"handler\":" + q(source)
                    + ",\"module\":" + q(module.getQualifiedName().toString())
                    + ",\"access\":" + access.json()
                    + ",\"guards\":" + qList(usedTypes("UseGuards", controller, method))
                    + ",\"interceptors\":" + qList(usedTypes("UseInterceptors", controller, method))
                    + ",\"idempotent\":" + (idempotent == null ? "null" : "{\"required\":" + value(idempotent, "required").getValue()
                        + ",\"ttl\":" + q(string(idempotent, "ttl")) + "}")
                    + ",\"rateLimit\":" + (rateLimitExpr == null ? "null" : "{\"requests\":" + value(rateLimit, "requests").getValue()
                        + ",\"per\":" + q(string(rateLimit, "per")) + ",\"by\":" + q(rateLimitBy(rateLimit)) + "}")
                    + ",\"queryBudget\":" + (budgetValue == null ? "null" : budgetValue)
                    + ",\"params\":[" + String.join(",", paramJson) + "]"
                    + ",\"body\":" + (bodyType == null ? "null" : q(bodyType))
                    + ",\"bodyMedia\":" + (bodyType == null ? "null" : q(bodyMedia))
                    + ",\"returns\":" + (response ? (responseBody == null ? "null" : q(responseBody.toString()))
                        : returnsValue ? q(valueType.toString()) : "null")
                    + ",\"status\":" + (statusCode > 0 ? statusCode : returnsValue || streamLocal != null ? 200 : 204)
                    + (response ? ",\"statuses\":" + statuses + ",\"response\":true" : "")
                    + (streamLocal != null ? ",\"events\":true" : "")
                    + ",\"stub\":" + (annotation(method, A + "ContractStub") != null)
                    + ",\"reads\":" + qList(reads) + ",\"changes\":" + qList(changes)
                    + ",\"errors\":" + ERRORS_MARK + declaredErrors(method) + "\u0000"
                    + "}");
            }
        }

        /**
         * The wiring that registers an {@code ErrorMapper} provider for the exception it maps
         * (ADR 0051), or null when it isn't one or after reporting what's wrong.
         */
        private String errorMapper(Node node) {
            TypeMirror type;
            if (node.origin() instanceof TypeElement provider) {
                type = provider.asType();
            } else if (node.origin() instanceof ExecutableElement provides) {
                type = provides.getReturnType();
            } else {
                return null;
            }
            String exception = errorRules().mapped(type, node.origin(), MarlinProcessor.this::error);
            if (exception == null) {
                return null;
            }
            String source = node.origin() instanceof TypeElement t ? t.getQualifiedName().toString()
                : qualified(node.origin().getEnclosingElement()) + "#" + node.origin().getSimpleName();
            String other = errorMappers.putIfAbsent(exception, source);
            if (other != null && !other.equals(source)) {
                fail(node.origin(), other + " and " + source + " both map " + exception + ". Keep one of them, or make one map"
                    + " a subclass of it.");
                return null;
            }
            return "        " + appVar + ".errors().mapper(" + exception + ".class, " + node.var() + ");";
        }

        /**
         * The wiring that registers a {@code @GrpcService} class's rpcs with marlin-grpc (ADR 0037),
         * with each rpc's access rule; null after reporting what's wrong.
         */
        private String grpcCode(TypeElement controller, Node node, Map<String, Node> provided, Set<String> external) {
            GrpcServices.Service service = grpcService(controller);
            if (service == null) {
                return null;
            }
            if (annotation(controller, A + "Idempotent") != null) {
                fail(controller, "@Idempotent on " + controller.getSimpleName() + " is for HTTP routes; gRPC services don't run"
                    + " it. Remove it, and take an idempotency key in the request message instead.");
                return null;
            }
            for (GrpcServices.Rpc rpc : service.rpcs()) {
                if (annotation(rpc.method(), A + "Idempotent") != null) {
                    fail(rpc.method(), "@Idempotent on " + controller.getSimpleName() + "." + rpc.method().getSimpleName()
                        + " is for HTTP routes; gRPC services don't run it. Remove it, and take an idempotency key in the request"
                        + " message instead.");
                    return null;
                }
            }
            // Guards and interceptors as for routes (ADR 0050): the class's, then each method's.
            List<String> classGuards = uses(controller, "UseGuards", GUARD, "Guard", provided, external);
            List<String> classInterceptors = interceptors(controller, provided, external);
            String grpcClass = service.grpcClass().getQualifiedName().toString();
            String source = controller.getQualifiedName().toString();
            List<String> calls = new ArrayList<>();
            List<String> rpcJson = new ArrayList<>();
            boolean fine = true;
            for (GrpcServices.Rpc rpc : service.rpcs()) {
                ExecutableElement method = rpc.method();
                Access access = access(controller, method, "rpc " + rpc.fullName());
                if (access == null) {
                    fine = false;
                    continue;
                }
                Set<String> taken = new HashSet<>(usedVars);
                taken.addAll(packageRoots);
                taken.addAll(fieldNames);
                String request = freeLocal(rpc.kind().streamsIn() ? "requests" : "request", taken);
                String replies = freeLocal("replies", taken);
                String grpcVar = freeLocal("grpc", taken);
                List<String> locals = new ArrayList<>();
                List<String> args = new ArrayList<>();
                locals.add(request);
                args.add(request);
                if (rpc.kind().streamsOut()) {
                    locals.add(replies);
                    args.add(replies);
                }
                if (rpc.takesContext()) {
                    locals.add(grpcVar);
                    args.add(grpcVar);
                }
                String ruleCheck = null;
                if (!access.rules().isEmpty()) {
                    if (rpc.kind().streamsIn()) {
                        fail(method, "@Permission(rule = ...) on " + controller.getSimpleName() + "." + method.getSimpleName()
                            + " needs a request to read, but rpc " + rpc.name() + " streams its requests. Check the caller inside"
                            + " the method instead, or use roles or permissions.");
                        fine = false;
                        continue;
                    }
                    ruleCheck = ruleCheck(controller, method, access, locals, provided, external, taken);
                    if (ruleCheck == null) {
                        fine = false;
                        continue;
                    }
                }
                String params = "(" + ctxVar + ", " + request + (rpc.kind().streamsOut() ? ", " + replies : "") + ", " + grpcVar + ")";
                String invoke = node.var() + "." + method.getSimpleName() + "(" + String.join(", ", args) + ")";
                boolean returns = !rpc.kind().streamsOut();
                String body;
                if (ruleCheck == null) {
                    body = params + " -> " + (returns ? invoke : "{\n                    " + invoke + ";\n                }");
                } else {
                    body = params + " -> {\n" + ruleCheck.replace("\n            ", "\n                    ")
                        .replaceFirst("^            ", "                    ")
                        + "                    " + (returns ? "return " : "") + invoke + ";\n                }";
                }
                String handler = source + "#" + method.getSimpleName();
                List<String> guardExprs = new ArrayList<>(classGuards);
                guardExprs.addAll(uses(method, "UseGuards", GUARD, "Guard", provided, external));
                List<String> interceptorExprs = new ArrayList<>();
                // The rate limit outermost, so refused calls do no work; then the budget, so it counts the
                // statements of every interceptor inside it.
                AnnotationMirror rateLimit = annotation(method, A + "RateLimit");
                if (rateLimit == null) {
                    rateLimit = annotation(controller, A + "RateLimit");
                }
                String rateLimitExpr = rateLimit == null ? null : rateLimit(method, rateLimit);
                if (rateLimitExpr != null) {
                    interceptorExprs.add(rateLimitExpr);
                }
                AnnotationMirror budget = annotation(method, A + "QueryBudget");
                if (budget == null) {
                    budget = annotation(controller, A + "QueryBudget");
                }
                Integer budgetValue = budget == null ? null : (Integer) value(budget, "value").getValue();
                if (budgetValue != null && budgetValue < 1) {
                    fail(method, "@QueryBudget(" + budgetValue + ")" + (annotation(method, A + "QueryBudget") != null ? ""
                        : " (from " + controller.getSimpleName() + ")") + " allows no SQL at all. Use 1 or more, or remove"
                        + " @QueryBudget from an rpc that needs no database.");
                } else if (budgetValue != null) {
                    interceptorExprs.add("new dev.blackmarlin.core.http.QueryBudgetInterceptor(" + budgetValue + ", "
                        + q(rpc.fullName()) + ")");
                }
                interceptorExprs.addAll(classInterceptors);
                interceptorExprs.addAll(interceptors(method, provided, external));
                String chain = (guardExprs.isEmpty() ? "" : "\n                .withGuards(List.of(" + String.join(", ", guardExprs) + "))")
                    + (interceptorExprs.isEmpty() ? "" : "\n                .withInterceptors(List.of("
                        + String.join(", ", interceptorExprs) + "))");
                calls.add("            dev.blackmarlin.grpc.GrpcCalls." + rpc.kind().factory + "(" + grpcClass + "." + rpc.accessor() + "(), "
                    + (access.isPublic() ? "null" : appVar + ".access(" + access.ruleExpression() + ")") + ",\n                "
                    + body + ", " + q(handler) + ")" + chain);
                rpcJson.add("{\"name\":" + q(rpc.name()) + ",\"method\":" + q(rpc.fullName())
                    + ",\"kind\":" + q(rpc.kind().name())
                    + ",\"request\":" + q(rpc.request().toString()) + ",\"response\":" + q(rpc.response().toString())
                    + ",\"handler\":" + q(handler) + ",\"access\":" + access.json() + "}");
            }
            if (!fine) {
                return null;
            }
            grpcJson.put(service.serviceName(), "{\"service\":" + q(service.serviceName()) + ",\"class\":" + q(source)
                + ",\"grpc\":" + q(grpcClass) + ",\"module\":" + q(module.getQualifiedName().toString())
                + ",\"rpcs\":[" + String.join(",", rpcJson) + "]}");
            return "        dev.blackmarlin.grpc.GrpcServices.of(" + containerVar + ").service(" + grpcClass + ".getServiceDescriptor(), " + q(source)
                + (calls.isEmpty() ? "" : ",\n" + String.join(",\n", calls)) + ");";
        }

        /**
         * The wiring of an {@code @Admin} class (ADR 0098): its screen, built from the entity's
         * repository, and the screen's list and detail routes behind the class's access rule.
         */
        private void adminCode(TypeElement admin, Node node, Map<String, Node> provided, Set<String> external,
                               List<String> code) {
            String name = admin.getSimpleName().toString();
            boolean section = admins().namesNoEntity(admin);
            TypeElement entity = section ? null : admins().entity(admin);
            if (!section && entity == null) {
                fail(admin, "@Admin(entity = ...) on " + name + " isn't a record. Name the record a repository reads, such as"
                    + " @Admin(entity = Order.class).");
                return;
            }
            if (!section && admins().implementsSection(admin)) {
                fail(admin, name + " implements AdminSection, which gives its own rows, and also names entity = "
                    + entity.getSimpleName() + ". Remove entity to keep the section, or stop implementing AdminSection to"
                    + " show " + entity.getSimpleName() + "'s table.");
                return;
            }
            // Modules carry no access rule (ADR 0034), so each admin class says who may open it.
            Access access = accessOn(admin);
            if (access == INVALID) {
                return;
            }
            if (access == null) {
                fail(admin, name + " doesn't say which staff may open it, and admin screens are denied by default. Add"
                    + " @Roles(\"admin\") or @Permission(...) to " + name + ".");
                return;
            }
            if (access.isPublic()) {
                fail(admin, name + " is @Public, but it shows stored rows, so staff must sign in. Replace @Public with"
                    + " @Roles(\"admin\") or @Permission(...).");
                return;
            }
            if (!access.rules().isEmpty()) {
                fail(admin, "@Permission(rule = ...) on " + name + " needs a route's parameters, and an admin screen has"
                    + " none to give it. Name roles or permissions instead, such as @Permission(\"orders.read\").");
                return;
            }
            AnnotationMirror secondFactor = annotation(admin, A + "SecondFactor");
            if (secondFactor != null) {
                String within = string(secondFactor, "within").strip();
                java.time.Duration parsed = null;
                try {
                    parsed = within.isEmpty() ? java.time.Duration.ofSeconds(1) : java.time.Duration.parse(within);
                } catch (java.time.format.DateTimeParseException e) {
                    // reported below
                }
                if (parsed == null || parsed.isNegative() || parsed.isZero() || parsed.toNanos() % 1_000_000_000L != 0) {
                    fail(admin, "@SecondFactor(within = " + q(within) + ") on " + name + " isn't a positive ISO-8601"
                        + " duration in whole seconds. Use one such as \"PT10M\" (10 minutes), or leave it out for any time.");
                    return;
                }
                access = access.withSecondFactor(within);
            }

            if (section) {
                AdminClasses.Section described = admins().section(admin, this::fail);
                if (described == null || node == null) {
                    return;
                }
                String local = uniqueVar(Character.toLowerCase(name.charAt(0)) + name.substring(1) + "Screen", usedVars,
                    packageRoots);
                String path = "/admin/api/" + described.name();
                String source = admin.getQualifiedName().toString();
                code.add("        // GET " + path + ", " + path + "/{id} and POST " + path + "/{id}/{action} -> " + name + " ("
                    + access.summary() + ")\n"
                    + "        var " + local + " = " + AdminClasses.SCREENS + ".of(" + appVar + ").add(new "
                    + AdminClasses.SECTION_SCREEN + "(" + q(described.name()) + ", " + q(described.label()) + ", " + node.var()
                    + "),\n            " + appVar + ".access(" + access.ruleExpression() + "));\n"
                    + "        " + appVar + ".route(HttpMethod.GET, " + q(path) + ", java.util.List.of(" + local + ".access()), "
                    + local + "::list, " + q(source + "#list") + ");\n"
                    + "        " + appVar + ".route(HttpMethod.GET, " + q(path + "/{id}") + ", java.util.List.of(" + local
                    + ".access()), " + local + "::detail, " + q(source + "#detail") + ");\n"
                    + "        " + appVar + ".route(HttpMethod.POST, " + q(path + "/{id}/{action}") + ", java.util.List.of(" + local
                    + ".access()), " + local + "::act, " + q(source + "#act") + ");\n");
                return;
            }

            String entityName = entity.getQualifiedName().toString();
            String repository = null;
            TypeElement repositoryType = null;
            List<String> reachable = new ArrayList<>(provided.keySet());
            external.stream().sorted().forEach(reachable::add);
            for (String type : reachable) {
                TypeElement candidate = processingEnv.getElementUtils().getTypeElement(type);
                if (candidate != null && RepositoryGenerator.applies(candidate)) {
                    TypeElement of = repositories().entityOf(candidate);
                    if (of != null && of.getQualifiedName().contentEquals(entityName)) {
                        repositoryType = candidate;
                        repository = provided.containsKey(type) ? provided.get(type).var()
                            : containerVar + ".get(" + type + ".class)";
                        break;
                    }
                }
            }
            if (repositoryType == null) {
                fail(admin, name + " shows " + entity.getSimpleName() + ", but " + module.getSimpleName() + " has no"
                    + " repository of " + entity.getSimpleName() + " to read it through. Add its @Repository to "
                    + module.getSimpleName() + "'s providers, or import the module that exports it.");
                return;
            }
            if (broken.contains(repositoryType.getQualifiedName().toString())
                || repositories().ensure(repositoryType, this::fail).isEmpty()) {
                return;   // the repository's own errors are already reported
            }
            var view = repositories().adminEntity(entity);
            if (view.isEmpty()) {
                return;
            }
            AdminClasses.Screen screen = admins().screen(admin, entity, view.get(), this::fail);
            if (screen == null) {
                return;
            }
            String local = uniqueVar(Character.toLowerCase(name.charAt(0)) + name.substring(1) + "Screen", usedVars,
                packageRoots);
            String path = "/admin/api/" + screen.name();
            String source = admin.getQualifiedName().toString();
            code.add("        // GET " + path + " and " + path + "/{id} -> " + name + " (" + access.summary() + ")\n"
                + "        var " + local + " = " + AdminClasses.SCREENS + ".of(" + appVar + ").add(" + screen.factory() + ".of("
                + repository + "),\n            " + appVar + ".access(" + access.ruleExpression() + "));\n"
                + "        " + appVar + ".route(HttpMethod.GET, " + q(path) + ", java.util.List.of(" + local + ".access()), "
                + local + "::list, " + q(source + "#list") + ");\n"
                + "        " + appVar + ".route(HttpMethod.GET, " + q(path + "/{id}") + ", java.util.List.of(" + local
                + ".access()), " + local + "::detail, " + q(source + "#detail") + ");\n");
        }

        /**
         * The wiring that registers a {@code @Socket} class with marlin-sockets (ADR 0069): its path,
         * the access check and guards run when a client connects, and its message methods; null
         * after reporting what's wrong.
         */
        private String socketCode(TypeElement controller, Node node, Map<String, Node> provided, Set<String> external) {
            String simpleName = controller.getSimpleName().toString();
            String path = string(annotation(controller, SocketClasses.SOCKET), "value");
            boolean fine = true;
            if (!path.startsWith("/") || path.contains("?") || path.contains("#")) {
                fail(controller, "@Socket(" + q(path) + ") on " + simpleName + " isn't a path. Use one starting with /, such as"
                    + " @Socket(\"/chat\"), and read values from the query with @Query on @OnOpen.");
                return null;
            }
            if (path.contains("{")) {
                fail(controller, "@Socket(" + q(path) + ") on " + simpleName + " has a path parameter, which sockets don't take."
                    + " Use a fixed path and a query value instead, such as @Socket(\"/chat\") with @Query(\"room\") on @OnOpen.");
                return null;
            }
            for (String unsupported : List.of("UseInterceptors", "SecondFactor")) {
                if (annotation(controller, A + unsupported) != null) {
                    fail(controller, "@" + unsupported + " on " + simpleName + " is for HTTP routes; sockets don't run it. "
                        + SocketClasses.instead(unsupported));
                    fine = false;
                }
            }
            Access access = accessOn(controller);
            if (access == INVALID) {
                return null;
            }
            if (access == null && appDefault) {
                access = Access.appDefault();
            }
            if (access == null) {
                fail(controller, simpleName + " doesn't say who may connect, and sockets are denied by default. Add @Public,"
                    + " @Authenticated, @Roles(...) or @Permission(...) to " + simpleName + ", or @Authenticated to the root"
                    + " module to make signed-in callers the app's default.");
                return null;
            }
            if (!access.rules().isEmpty()) {
                fail(controller, "@Permission(rule = ...) on " + simpleName + " needs a request to read, which a socket doesn't"
                    + " have. Use roles or permissions, or check the caller in a guard.");
                return null;
            }
            List<String> statuses = null;
            AnnotationMirror presence = annotation(controller, SocketClasses.PRESENCE);
            if (presence != null) {
                statuses = new ArrayList<>();
                Object raw = value(presence, "statuses").getValue();
                for (Object item : raw instanceof List<?> list ? list : List.of()) {
                    String status = String.valueOf(item instanceof AnnotationValue av ? av.getValue() : item);
                    if (status.isBlank() || status.length() > 32 || statuses.contains(status)) {
                        fail(controller, "@Presence(statuses) on " + simpleName + " has " + (statuses.contains(status)
                            ? q(status) + " twice" : "the status " + q(status)) + ". Use distinct statuses of 1 to 32"
                            + " characters, such as {\"online\", \"away\", \"busy\"}.");
                        return null;
                    }
                    statuses.add(status);
                }
            }
            List<String> sendsJson = new ArrayList<>();
            List<String> sendsTypes = new ArrayList<>();
            List<AnnotationMirror> sends = new ArrayList<>();
            if (annotation(controller, SocketClasses.SENDS) != null) {
                sends.add(annotation(controller, SocketClasses.SENDS));
            }
            AnnotationMirror sendsList = annotation(controller, SocketClasses.SENDS_LIST);
            if (sendsList != null && value(sendsList, "value").getValue() instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof AnnotationValue av && av.getValue() instanceof AnnotationMirror m) {
                        sends.add(m);
                    }
                }
            }
            for (AnnotationMirror one : sends) {
                String type = string(one, "type");
                if (type.isBlank() || type.equals("error") || type.startsWith("presence.") || sendsTypes.contains(type)) {
                    fail(controller, "@Sends(type = " + q(type) + ") on " + simpleName + (type.isBlank() ? " has no type"
                        : sendsTypes.contains(type) ? " is listed twice" : " is a type Marlin sends itself")
                        + ". Name each message type the socket sends once, such as @Sends(type = \"said\", data = Said.class).");
                    return null;
                }
                sendsTypes.add(type);
                Object raw = value(one, "data").getValue();
                String dataName = null;
                if (raw instanceof DeclaredType declared && !((TypeElement) declared.asElement()).getQualifiedName()
                    .contentEquals("java.lang.Void")) {
                    TypeElement dataClass = (TypeElement) declared.asElement();
                    if (dataClass.getKind() != ElementKind.RECORD && !dataClass.getQualifiedName().contentEquals("java.lang.String")
                        || !dataClass.getTypeParameters().isEmpty()) {
                        fail(controller, "@Sends(type = " + q(type) + ", data = " + dataClass.getSimpleName() + ".class) on "
                            + simpleName + " names a class that isn't a record. Send a record, so clients get its fields.");
                        return null;
                    }
                    dataName = dataClass.getQualifiedName().toString();
                    collectSchema(declared);
                }
                sendsJson.add("{\"type\":" + q(type) + ",\"data\":" + (dataName == null ? "null" : q(dataName)) + "}");
            }
            List<String> messageJson = new ArrayList<>();
            List<String> queryJson = new ArrayList<>();
            List<String> headerJson = new ArrayList<>();
            Set<String> taken = new HashSet<>(usedVars);
            taken.addAll(packageRoots);
            taken.addAll(fieldNames);
            String session = freeLocal("session", taken);
            String data = freeLocal("data", taken);
            String reason = freeLocal("reason", taken);
            String text = freeLocal("text", taken);
            String bytes = freeLocal("bytes", taken);
            Validation v = validation();
            String source = controller.getQualifiedName().toString();
            StringBuilder code = new StringBuilder("        // WebSocket " + path + " -> " + simpleName + " (" + access.summary()
                + (access.fromDefault() ? ", the app default" : "") + ")\n"
                + "        dev.blackmarlin.sockets.SocketEndpoints.of(" + containerVar
                + ").add(dev.blackmarlin.sockets.SocketEndpoint.at(" + q(path) + ", " + q(source) + ")");
            if (!access.isPublic()) {
                code.append("\n            .access(").append(appVar).append(".access(").append(access.ruleExpression()).append("))")
                    .append("\n            .accessSummary(").append(q(access.summary())).append(")");
            }
            List<String> guardExprs = uses(controller, "UseGuards", GUARD, "Guard", provided, external);
            if (!guardExprs.isEmpty()) {
                code.append("\n            .guards(List.of(").append(String.join(", ", guardExprs)).append("))");
            }
            Map<String, ExecutableElement> once = new LinkedHashMap<>();
            Map<String, ExecutableElement> types = new LinkedHashMap<>();
            List<String> handlers = new ArrayList<>();
            List<String> required = new ArrayList<>();
            for (Element member : controller.getEnclosedElements()) {
                if (!(member instanceof ExecutableElement method) || member.getKind() != ElementKind.METHOD) {
                    continue;
                }
                List<String> kinds = SocketClasses.HANDLERS.stream().filter(k -> annotation(method, k) != null).toList();
                String where = simpleName + "." + method.getSimpleName();
                for (String used : List.of("UseGuards", "UseInterceptors", "Idempotent", "RateLimit", "QueryBudget",
                    "SecondFactor")) {
                    if (annotation(method, A + used) != null) {
                        fail(method, "@" + used + " on " + where + " doesn't apply to socket methods. "
                            + SocketClasses.instead(used));
                        fine = false;
                    }
                }
                if (kinds.isEmpty()) {
                    continue;
                }
                if (kinds.size() > 1) {
                    fail(method, where + " has " + kinds.stream().map(k -> "@" + simple(k)).collect(java.util.stream.Collectors.joining(" and "))
                        + ". Keep one per method.");
                    fine = false;
                    continue;
                }
                String kind = kinds.getFirst();
                String shown = "@" + simple(kind);
                if (method.getModifiers().contains(Modifier.PRIVATE) || method.getModifiers().contains(Modifier.STATIC)) {
                    fail(method, where + " is " + (method.getModifiers().contains(Modifier.STATIC) ? "static" : "private")
                        + ", but " + shown + " methods are called on the socket. Make it an instance method that isn't private.");
                    fine = false;
                    continue;
                }
                String modulePackage = processingEnv.getElementUtils().getPackageOf(module).getQualifiedName().toString();
                if (!method.getModifiers().contains(Modifier.PUBLIC)
                    && !processingEnv.getElementUtils().getPackageOf(controller).getQualifiedName().toString().equals(modulePackage)) {
                    fail(method, where + " isn't public, and " + module.getSimpleName() + "'s generated wiring calls it from"
                        + " another package (" + modulePackage + "). Make it public.");
                    fine = false;
                    continue;
                }
                if (method.getReturnType().getKind() != TypeKind.VOID) {
                    fail(method, where + " returns " + method.getReturnType() + ", but " + shown + " methods return nothing."
                        + " Make it void, and answer with session.send(type, data).");
                    fine = false;
                    continue;
                }
                Access own = accessOn(method);
                if (own == INVALID) {
                    fine = false;
                    continue;
                }
                if (own != null && !kind.equals(SocketClasses.ON_MESSAGE)) {
                    fail(method, where + " has an access rule, but only @OnMessage methods take one: " + shown + " runs for"
                        + " every connection. Put the rule on " + simpleName + ", which is checked when a client connects.");
                    fine = false;
                    continue;
                }
                if (own != null && (own.isPublic() || !own.rules().isEmpty())) {
                    fail(method, own.isPublic()
                        ? where + " is @Public, but its callers have already passed " + simpleName + "'s rule to connect."
                            + " Remove @Public, or make the socket @Public and give the other messages their own rules."
                        : "@Permission(rule = ...) on " + where + " isn't supported on sockets. Use roles or permissions, or"
                            + " check the caller inside the method.");
                    fine = false;
                    continue;
                }
                String type = null;
                if (kind.equals(SocketClasses.ON_MESSAGE)) {
                    type = string(annotation(method, kind), "value");
                    if (type.isBlank() || type.equals("error")) {
                        fail(method, "@OnMessage(" + q(type) + ") on " + where + (type.isBlank() ? " has no type" : " uses"
                            + " the type Marlin sends failures as") + ". Name the message type, such as @OnMessage(\"say\").");
                        fine = false;
                        continue;
                    }
                    if (type.startsWith("presence.")) {
                        fail(method, "@OnMessage(" + q(type) + ") on " + where + " uses a presence.* type, which Marlin keeps"
                            + " for presence (ADR 0096). Name the message type differently, such as @OnMessage(\""
                            + type.substring("presence.".length()).replace('.', '-') + "\").");
                        fine = false;
                        continue;
                    }
                    ExecutableElement other = types.putIfAbsent(type, method);
                    if (other != null) {
                        fail(method, simpleName + " takes " + q(type) + " messages in both " + other.getSimpleName() + " and "
                            + method.getSimpleName() + ". Keep one @OnMessage(" + q(type) + ").");
                        fine = false;
                        continue;
                    }
                } else {
                    ExecutableElement other = once.putIfAbsent(kind, method);
                    if (other != null) {
                        fail(method, simpleName + " has two " + shown + " methods, " + other.getSimpleName() + " and "
                            + method.getSimpleName() + ". Keep one.");
                        fine = false;
                        continue;
                    }
                }
                List<String> args = new ArrayList<>();
                String dataType = null;
                String dataArg = null;
                boolean paramsFine = true;
                for (VariableElement parameter : method.getParameters()) {
                    TypeMirror t = parameter.asType();
                    String erased = erasureOrPrimitive(t);
                    String name = parameter.getSimpleName().toString();
                    AnnotationMirror query = annotation(parameter, A + "Query");
                    AnnotationMirror header = annotation(parameter, A + "Header");
                    if (erased.equals(SocketClasses.SESSION) && query == null && header == null) {
                        args.add(session);
                    } else if ((query != null || header != null) && kind.equals(SocketClasses.ON_OPEN)) {
                        String bound = string(query != null ? query : header, "value");
                        bound = bound.isEmpty() ? name : bound;
                        boolean optional = erased.equals("java.util.Optional") && t instanceof DeclaredType declared
                            && declared.getTypeArguments().size() == 1
                            && declared.getTypeArguments().getFirst().toString().equals("java.lang.String");
                        if (!optional && !erased.equals("java.lang.String")) {
                            fail(parameter, where + " takes " + (query != null ? "@Query" : "@Header") + " " + simple(erased)
                                + " " + name + ", but socket values are String (required) or Optional<String>. Take a String"
                                + " and convert it in the method.");
                            paramsFine = false;
                            continue;
                        }
                        String read = session + "." + (query != null ? "query" : "header") + "(" + q(bound) + ")";
                        args.add(optional ? read : read + ".orElseThrow()");
                        (query != null ? queryJson : headerJson).add("{\"name\":" + q(bound) + ",\"required\":" + !optional
                            + "}");
                        if (!optional) {
                            required.add((query != null ? "Query" : "Header") + ":" + bound);
                        }
                    } else if (query != null || header != null) {
                        fail(parameter, where + " takes " + (query != null ? "@Query" : "@Header") + " " + name + ", but only"
                            + " @OnOpen reads the request that opened the connection. Read it there, and keep it with"
                            + " session.attribute(name, value).");
                        paramsFine = false;
                    } else if (kind.equals(SocketClasses.ON_MESSAGE) && dataType == null) {
                        if (t.getKind().isPrimitive() || (t instanceof DeclaredType declared && !declared.getTypeArguments().isEmpty())
                            || t.getKind() == TypeKind.ARRAY) {
                            fail(parameter, where + " takes " + t + " " + name + " as the message's data, which isn't supported."
                                + " Use a record, for example `record " + capitalize(name) + "(...)`.");
                            paramsFine = false;
                            continue;
                        }
                        dataType = erased;
                        String read = data;
                        if (processingEnv.getTypeUtils().asElement(t) instanceof TypeElement record
                            && record.getKind() == ElementKind.RECORD && v.needsValidator(record)
                            && v.ensureValidator(record, parameter, this::fail)) {
                            read = v.validatorName(record) + ".checked(" + data + ")";
                        }
                        dataArg = read;
                        args.add(read);
                    } else if (kind.equals(SocketClasses.ON_CLOSE) && erased.equals(SocketClasses.CLOSE_REASON)) {
                        args.add(reason);
                    } else if (kind.equals(SocketClasses.ON_TEXT) && erased.equals("java.lang.String")) {
                        args.add(text);
                    } else if (kind.equals(SocketClasses.ON_BINARY) && t.toString().equals("byte[]")) {
                        args.add(bytes);
                    } else {
                        fail(parameter, where + " can't take " + simple(t.toString()) + " " + name + ". " + shown + " methods"
                            + " take " + SocketClasses.takes(kind) + ".");
                        paramsFine = false;
                    }
                }
                if (!paramsFine) {
                    fine = false;
                    continue;
                }
                String invoke = node.var() + "." + method.getSimpleName() + "(" + String.join(", ", args) + ")";
                String handler = source + "#" + method.getSimpleName();
                if (type != null) {
                    if (dataType != null) {
                        collectSchema(processingEnv.getElementUtils().getTypeElement(dataType).asType());
                    }
                    messageJson.add("{\"type\":" + q(type) + ",\"data\":" + (dataType == null ? "null" : q(dataType))
                        + ",\"access\":" + (own == null ? "null" : own.json()) + ",\"handler\":" + q(handler) + "}");
                }
                handlers.add(switch (simple(kind)) {
                    case "OnOpen" -> "\n            .onOpen(" + session + " -> " + invoke + ")";
                    case "OnMessage" -> "\n            .onMessage(" + q(type) + ", " + (dataType == null ? "null" : dataType + ".class")
                        + ", " + (own == null ? "null" : appVar + ".access(" + own.ruleExpression() + ")") + ",\n                ("
                        + session + ", " + data + ") -> " + invoke + ", " + q(handler) + ")";
                    case "OnClose" -> "\n            .onClose((" + session + ", " + reason + ") -> " + invoke + ")";
                    case "OnText" -> "\n            .onText((" + session + ", " + text + ") -> " + invoke + ")";
                    default -> "\n            .onBinary((" + session + ", " + bytes + ") -> " + invoke + ")";
                });
            }
            if (once.containsKey(SocketClasses.ON_TEXT) && !types.isEmpty()) {
                fail(once.get(SocketClasses.ON_TEXT), simpleName + " has both @OnText and @OnMessage methods, but a text message"
                    + " goes to one of them. Use @OnMessage for {\"type\": ..., \"data\": ...} envelopes, or @OnText for a"
                    + " protocol of your own.");
                fine = false;
            }
            if (statuses != null && once.containsKey(SocketClasses.ON_TEXT)) {
                fail(once.get(SocketClasses.ON_TEXT), simpleName + " has @Presence and @OnText, but presence needs JSON"
                    + " envelopes, since clients send {\"type\": \"presence.status\", ...}. Use @OnMessage methods, or"
                    + " remove @Presence.");
                fine = false;
            }
            if (!fine) {
                return null;
            }
            socketJson.put(path, "{\"path\":" + q(path) + ",\"class\":" + q(source)
                + ",\"module\":" + q(module.getQualifiedName().toString()) + ",\"access\":" + access.json()
                + ",\"query\":[" + String.join(",", queryJson) + "],\"headers\":[" + String.join(",", headerJson) + "]"
                + ",\"messages\":[" + String.join(",", messageJson) + "],\"sends\":[" + String.join(",", sendsJson) + "]"
                + ",\"text\":" + once.containsKey(SocketClasses.ON_TEXT) + ",\"binary\":" + once.containsKey(SocketClasses.ON_BINARY)
                + ",\"presence\":" + (statuses == null ? "null" : "{\"statuses\":" + qList(statuses) + "}") + "}");
            if (statuses != null) {
                code.append("\n            .presence(").append(String.join(", ", statuses.stream().map(MarlinProcessor::q).toList()))
                    .append(")");
            }
            if (!sendsTypes.isEmpty()) {
                code.append("\n            .sends(").append(String.join(", ", sendsTypes.stream().map(MarlinProcessor::q).toList()))
                    .append(")");
            }
            List<String> queries = required.stream().filter(r -> r.startsWith("Query:")).map(r -> q(r.substring(6))).toList();
            List<String> headers = required.stream().filter(r -> r.startsWith("Header:")).map(r -> q(r.substring(7))).toList();
            if (!queries.isEmpty()) {
                code.append("\n            .requireQuery(").append(String.join(", ", queries)).append(")");
            }
            if (!headers.isEmpty()) {
                code.append("\n            .requireHeader(").append(String.join(", ", headers)).append(")");
            }
            handlers.forEach(code::append);
            return code.append(");").toString();
        }

        /**
         * The route's access rule: the method's own annotations, or else the controller's. Null,
         * after reporting it, when neither says who may call the route or the annotations clash.
         */
        private Access access(TypeElement controller, ExecutableElement method, String route) {
            Access found = accessWithoutSecondFactor(controller, method, route);
            if (found == null) {
                return null;
            }
            Element on = method;
            AnnotationMirror secondFactor = annotation(method, A + "SecondFactor");
            if (secondFactor == null) {
                on = controller;
                secondFactor = annotation(controller, A + "SecondFactor");
            }
            if (secondFactor == null) {
                return found;
            }
            String where = controller.getSimpleName() + "." + method.getSimpleName();
            if (found.isPublic()) {
                fail(on, route + " (" + where + ") is @Public, so nobody signs in and there's no second factor to ask for."
                    + " Replace @Public with @Authenticated (or a role or permission), or remove @SecondFactor.");
                return null;
            }
            String within = string(secondFactor, "within").strip();
            if (!within.isEmpty()) {
                java.time.Duration parsed;
                try {
                    parsed = java.time.Duration.parse(within);
                } catch (java.time.format.DateTimeParseException e) {
                    parsed = null;
                }
                if (parsed == null || parsed.isNegative() || parsed.isZero() || parsed.toNanos() % 1_000_000_000L != 0) {
                    fail(on, "@SecondFactor(within = " + q(within) + ") on " + where + " isn't a positive ISO-8601 duration in"
                        + " whole seconds. Use one such as \"PT10M\" (10 minutes) or \"PT1H\", or leave it out for any time.");
                    return null;
                }
            }
            return found.withSecondFactor(within);
        }

        private Access accessWithoutSecondFactor(TypeElement controller, ExecutableElement method, String route) {
            Access own = accessOn(method);
            if (own == INVALID) {
                return null;
            }
            if (own != null) {
                return own;
            }
            Access inherited = accessOn(controller);
            if (inherited == INVALID) {
                return null;
            }
            if (inherited == null && appDefault) {
                return Access.appDefault();
            }
            if (inherited == null && (annotation(method, VERIFY_WEBHOOK) != null || annotation(controller, VERIFY_WEBHOOK) != null)) {
                fail(method, route + " (" + controller.getSimpleName() + "." + method.getSimpleName() + ") receives webhooks,"
                    + " and their senders don't sign in. Add @Public to the route or to " + controller.getSimpleName()
                    + "; @VerifyWebhook checks the signature, which proves the sender.");
                return null;
            }
            if (inherited == null) {
                fail(method, route + " (" + controller.getSimpleName() + "." + method.getSimpleName() + ") doesn't say who may"
                    + " call it, and routes are denied by default. Add @Public, @Authenticated, @Roles(...) or @Permission(...)"
                    + " to the method or to " + controller.getSimpleName() + ", or @Authenticated to the root module to make"
                    + " signed-in callers the app's default.");
                return null;
            }
            return inherited;
        }

        /** The access annotations on one element, null when it has none, or INVALID after an error. */
        private Access accessOn(Element element) {
            boolean isPublic = annotation(element, A + "Public") != null;
            boolean authenticated = annotation(element, A + "Authenticated") != null;
            AnnotationMirror roles = annotation(element, A + "Roles");
            AnnotationMirror permission = annotation(element, A + "Permission");
            AnnotationMirror roleGroup = annotation(element, A + "RoleGroup");
            AnnotationMirror permissionGroup = annotation(element, A + "PermissionGroup");
            if (!isPublic && !authenticated && roles == null && permission == null && roleGroup == null && permissionGroup == null) {
                return null;
            }
            String where = element instanceof TypeElement t ? t.getSimpleName().toString()
                : element.getEnclosingElement().getSimpleName() + "." + element.getSimpleName();
            if (isPublic && (authenticated || roles != null || permission != null || roleGroup != null || permissionGroup != null)) {
                fail(element, where + " is @Public and also requires a signed-in caller. Keep @Public to let anyone call it,"
                    + " or remove it to require " + (roles != null ? "@Roles" : permission != null ? "@Permission"
                    : roleGroup != null ? "@RoleGroup" : permissionGroup != null ? "@PermissionGroup" : "@Authenticated") + ".");
                return INVALID;
            }
            if (isPublic) {
                return Access.open();
            }
            List<TypeElement> rules = permission == null ? List.of() : classes(permission, "rule");
            String param = permission == null ? "" : string(permission, "param");
            List<String> roleNames = names(roles, "@Roles", where, element, false);
            List<String> permissionNames = names(permission, "@Permission", where, element, !rules.isEmpty());
            if (roleNames == null || permissionNames == null) {
                return INVALID;
            }
            if (!permissionNames.isEmpty() && !rules.isEmpty() && permission.getElementValues().keySet().stream()
                    .noneMatch(key -> key.getSimpleName().contentEquals("match"))) {
                fail(element, "@Permission on " + where + " mixes permissions and rules without saying how they combine."
                    + " Add match = ALL (the caller needs both) or match = ANY (either is enough).");
                return INVALID;
            }
            if (!param.isEmpty() && rules.isEmpty()) {
                fail(element, "@Permission(param = " + q(param) + ") on " + where + " has no rule to give it to. Add"
                    + " rule = YourRule.class, or remove param.");
                return INVALID;
            }
            List<Group> inRoleGroups = groupsNamed(roleGroup, true, where, element);
            List<Group> inPermissionGroups = groupsNamed(permissionGroup, false, where, element);
            if (inRoleGroups == null || inPermissionGroups == null) {
                return INVALID;
            }
            return new Access(false, roleNames, all(roles), permissionNames, all(permission), rules, param,
                inRoleGroups, all(roleGroup), inPermissionGroups, all(permissionGroup), null, false);
        }

        /** The groups a @RoleGroup or @PermissionGroup names, or null after reporting an unknown one. */
        private List<Group> groupsNamed(AnnotationMirror mirror, boolean role, String where, Element element) {
            String annotation = role ? "@RoleGroup" : "@PermissionGroup";
            List<String> names = names(mirror, annotation, where, element, false);
            if (names == null) {
                return null;
            }
            Map<String, Group> known = role ? roleGroups : permissionGroups;
            Map<String, Group> other = role ? permissionGroups : roleGroups;
            List<Group> found = new ArrayList<>();
            for (String name : names) {
                Group group = known.get(name);
                if (group != null) {
                    found.add(group);
                    continue;
                }
                if (other.containsKey(name)) {
                    fail(element, annotation + " on " + where + " names " + q(name) + ", which is a " + (role ? "permission" : "role")
                        + " group. Use " + (role ? "@PermissionGroup" : "@RoleGroup") + "(" + q(name) + ").");
                    return null;
                }
                String near = closest(name, known.keySet());
                String kind = role ? "RoleGroup" : "PermissionGroup";
                fail(element, annotation + " on " + where + " names " + q(name) + ", but no " + (role ? "role" : "permission")
                    + " group has that name." + (near == null ? "" : " Did you mean " + q(near) + "?") + " Define it on a"
                    + " constant: `@" + kind + ".Members({...}) public static final String " + name + " = " + q(name) + ";`.");
                return null;
            }
            return found;
        }

        /**
         * A route's cache tags of one kind (ADR 0043): its controller's, when they apply to this
         * method, then its own. @Reads belongs on GET routes, @Changes on the others.
         */
        private List<String> cacheTags(String kind, TypeElement controller, ExecutableElement method, boolean applies) {
            AnnotationMirror own = annotation(method, A + kind);
            if (own != null && !applies) {
                fail(method, kind.equals("Reads")
                    ? "@Reads on " + method.getSimpleName() + " has no effect: only GET answers are cached. Put @Changes on a route"
                        + " that changes data, or remove @Reads."
                    : "@Changes on " + method.getSimpleName() + " has no effect: a GET route doesn't change data, and the client"
                        + " caches its answer. Make it a @Post, @Put, @Patch or @Delete route, or use @Reads.");
                return List.of();
            }
            List<String> tags = new ArrayList<>();
            for (AnnotationMirror mirror : applies ? new AnnotationMirror[] {annotation(controller, A + kind), own}
                : new AnnotationMirror[0]) {
                if (mirror == null) {
                    continue;
                }
                Object raw = value(mirror, "value").getValue();
                for (Object item : raw instanceof List<?> list ? list : List.of(raw)) {
                    String tag = String.valueOf(item instanceof AnnotationValue av ? av.getValue() : item);
                    if (!CACHE_TAG.matcher(tag).matches()) {
                        fail(mirror == own ? method : controller, "@" + kind + " has the tag " + q(tag) + ". Tags are letters, digits"
                            + " and . _ : -, starting with a letter or digit, such as @" + kind + "(\"orders\").");
                    } else if (!tags.contains(tag)) {
                        tags.add(tag);
                    }
                }
            }
            return tags;
        }

        private List<String> names(AnnotationMirror mirror, String annotation, String where, Element element, boolean hasRules) {
            if (mirror == null) {
                return List.of();
            }
            List<String> names = new ArrayList<>();
            Object raw = value(mirror, "value").getValue();
            for (Object item : raw instanceof List<?> list ? list : List.of(raw)) {
                Object v = item instanceof AnnotationValue av ? av.getValue() : item;
                names.add(String.valueOf(v));
            }
            if (names.isEmpty() && hasRules) {
                return names;
            }
            if (names.isEmpty()) {
                fail(element, annotation + "({}) on " + where + " names nothing, so no caller"
                    + " could pass. List at least one, such as " + annotation + "(\"ADMIN\"), or use @Authenticated.");
                return null;
            }
            for (String name : names) {
                if (name.isBlank() || !name.equals(name.strip())) {
                    fail(element, annotation + " on " + where + " has the name " + q(name) + ". Names can't be blank"
                        + " or start or end with spaces; use the exact name, such as " + annotation + "(\"ADMIN\").");
                    return null;
                }
            }
            boolean role = annotation.equals("@Roles");
            List<String> catalogClasses = role ? roleCatalogClasses : permissionCatalogClasses;
            Set<String> catalog = role ? roleCatalog : permissionCatalog;
            boolean groupNames = annotation.endsWith("Group");
            if (!groupNames && !catalogClasses.isEmpty()) {
                for (String name : names) {
                    if (!catalog.contains(name)) {
                        String near = closest(name, catalog);
                        fail(element, annotation + " on " + where + " names " + q(name) + ", which isn't in "
                            + String.join(" or ", catalogClasses) + "." + (near == null ? "" : " Did you mean " + q(near) + "?")
                            + " Fix the name, or add it to " + catalogClasses.getFirst() + ".");
                        return null;
                    }
                }
            }
            return names;
        }

        private boolean all(AnnotationMirror mirror) {
            return mirror != null && value(mirror, "match").getValue().toString().equals("ALL");
        }

        private List<String> guards(Element element, Map<String, Node> provided, Set<String> external) {
            return uses(element, "UseGuards", GUARD, "Guard", provided, external).stream()
                .map(instance -> instance + ".asMiddleware()").toList();
        }

        private List<String> interceptors(Element element, Map<String, Node> provided, Set<String> external) {
            return uses(element, "UseInterceptors", INTERCEPTOR, "Interceptor", provided, external);
        }

        /** Instances of the providers named in {@code @UseGuards} or {@code @UseInterceptors}. */
        private List<String> uses(Element element, String annotationName, String requiredType, String role,
                                  Map<String, Node> provided, Set<String> external) {
            List<String> expressions = new ArrayList<>();
            AnnotationMirror use = annotation(element, A + annotationName);
            if (use == null) {
                return expressions;
            }
            TypeElement required = processingEnv.getElementUtils().getTypeElement(requiredType);
            for (TypeElement used : classes(use, "value")) {
                String type = used.getQualifiedName().toString();
                if (required != null && !processingEnv.getTypeUtils().isAssignable(
                    processingEnv.getTypeUtils().erasure(used.asType()), required.asType())) {
                    fail(element, used.getSimpleName() + " is used in @" + annotationName + " but doesn't implement " + role
                        + ". Add `implements " + role + "` to it.");
                    continue;
                }
                if (provided.containsKey(type)) {
                    expressions.add(provided.get(type).var());
                } else if (external.contains(type)) {
                    expressions.add(containerVar + ".get(" + type + ".class)");
                } else {
                    fail(element, role + " " + used.getSimpleName() + " isn't available in " + module.getSimpleName()
                        + ". Add it to providers, or import a module that exports it.");
                }
            }
            return expressions;
        }

        /** The classes named by {@code @<annotation>} on the controller, then on the method. */
        private List<String> usedTypes(String annotationName, TypeElement controller, ExecutableElement method) {
            List<String> types = new ArrayList<>();
            for (Element e : List.of(controller, method)) {
                AnnotationMirror use = annotation(e, A + annotationName);
                if (use != null) {
                    classes(use, "value").forEach(t -> types.add(t.getQualifiedName().toString()));
                }
            }
            return types;
        }

        /** The interceptor {@code @RateLimit} adds, or null after reporting a misuse. */
        private String rateLimit(ExecutableElement method, AnnotationMirror rateLimit) {
            int requests = (Integer) value(rateLimit, "requests").getValue();
            String per = string(rateLimit, "per");
            String where = annotation(method, A + "RateLimit") != null ? "" : " (from " + method.getEnclosingElement().getSimpleName() + ")";
            if (requests < 1) {
                fail(method, "@RateLimit(requests = " + requests + ")" + where + " allows nothing. Use 1 or more, or remove"
                    + " @RateLimit.");
                return null;
            }
            java.time.Duration window;
            try {
                window = java.time.Duration.parse(per);
            } catch (java.time.format.DateTimeParseException e) {
                fail(method, "@RateLimit(per = " + q(per) + ")" + where + " isn't an ISO-8601 duration. Use a value such as"
                    + " PT1M, PT15M or PT1H.");
                return null;
            }
            if (window.compareTo(java.time.Duration.ofSeconds(1)) < 0) {
                fail(method, "@RateLimit(per = " + q(per) + ")" + where + " is shorter than a second. Use PT1S or longer,"
                    + " such as PT1M.");
                return null;
            }
            return "new " + RATE_LIMIT + "(" + appVar + "::rateLimitStore, " + requests + ", java.time.Duration.ofMillis("
                + window.toMillis() + "L), " + RATE_LIMIT + ".By." + rateLimitBy(rateLimit) + ")";
        }

        private String rateLimitBy(AnnotationMirror rateLimit) {
            Object by = value(rateLimit, "by").getValue();
            return by instanceof javax.lang.model.element.VariableElement v ? v.getSimpleName().toString() : by.toString();
        }

        /**
         * The interceptor {@code @VerifyWebhook} adds (ADR 0060), from the method or else the
         * controller, or null when neither has one or after reporting a misuse.
         */
        private String verifyWebhook(TypeElement controller, ExecutableElement method, boolean isPublic) {
            AnnotationMirror verify = annotation(method, VERIFY_WEBHOOK);
            String where = "";
            if (verify == null) {
                verify = annotation(controller, VERIFY_WEBHOOK);
                where = " (from " + controller.getSimpleName() + ")";
            }
            if (verify == null) {
                return null;
            }
            String name = string(verify, "value");
            if (!name.matches("[a-z0-9][a-z0-9_-]*")) {
                fail(method, "@VerifyWebhook(" + q(name) + ")" + where + " names its settings under marlin.webhooks.incoming: use"
                    + " lower-case letters, digits, '-' and '_', such as @VerifyWebhook(\"stripe\").");
                return null;
            }
            if (!isPublic) {
                fail(method, "@VerifyWebhook(" + q(name) + ")" + where + " is on " + controller.getSimpleName() + "."
                    + method.getSimpleName() + ", which callers must sign in to, but webhook senders don't sign in: it would"
                    + " answer 401 before the signature is checked. Add @Public to the route; the signature proves the sender.");
                return null;
            }
            return "new dev.blackmarlin.webhooks.VerifyWebhookInterceptor(" + appVar + ", " + q(name) + ")";
        }

        /** The interceptors {@code @Flag} adds (ADR 0060): the controller's, then the method's. */
        private List<String> flagged(TypeElement controller, ExecutableElement method) {
            List<String> out = new ArrayList<>();
            for (Element on : List.of(controller, method)) {
                AnnotationMirror flag = annotation(on, FLAG);
                if (flag == null) {
                    continue;
                }
                String name = string(flag, "value");
                if (!name.matches("[a-z0-9][a-z0-9_-]{0,199}")) {
                    fail(method, "@Flag(" + q(name) + ")" + (on == method ? "" : " (from " + controller.getSimpleName() + ")")
                        + " isn't a flag name. Use lower-case letters, digits, '-' and '_', such as @Flag(\"new-checkout\").");
                    continue;
                }
                out.add("new dev.blackmarlin.flags.FlagInterceptor(" + appVar + ", " + q(name) + ")");
            }
            return out;
        }

        /** The interceptor {@code @Idempotent} adds, or null after reporting a misuse. */
        private String idempotency(ExecutableElement method, String httpMethod, AnnotationMirror idempotent) {
            if (httpMethod.equals("GET")) {
                fail(method, "@Idempotent on a GET route does nothing: GET is already safe to repeat. Remove it, or use it"
                    + " on a @Post, @Put, @Patch or @Delete route.");
                return null;
            }
            String ttl = string(idempotent, "ttl");
            try {
                java.time.Duration parsed = java.time.Duration.parse(ttl);
                if (parsed.isNegative() || parsed.isZero()) {
                    throw new java.time.format.DateTimeParseException("not positive", ttl, 0);
                }
            } catch (java.time.format.DateTimeParseException e) {
                fail(method, "@Idempotent(ttl = " + q(ttl) + ") isn't a positive ISO-8601 duration. Use a value such as"
                    + " PT24H or PT15M.");
                return null;
            }
            boolean required = (Boolean) value(idempotent, "required").getValue();
            return "new " + IDEMPOTENCY + "(" + appVar + "::idempotencyStore, " + required
                + ", java.time.Duration.parse(" + q(ttl) + "))";
        }

        private void writeWiring(List<TypeElement> imports, List<Node> ordered, Map<String, Node> provided, List<String> routeCode,
                                 List<String> jobCode, Map<String, String> globalsByType, Set<String> reexported) {
            StringBuilder body = new StringBuilder();
            for (Node node : ordered) {
                body.append("        var ").append(node.var()).append(" = ").append(containerVar).append(".provide(")
                    .append(node.type()).append(".class, () -> ").append(expand(node.factory(), provided)).append(");\n");
            }
            if (!jobCode.isEmpty()) {
                body.append("\n");
                jobCode.forEach(line -> body.append(line).append("\n"));
            }
            if (!routeCode.isEmpty()) {
                body.append("\n");
                body.append(String.join("\n", routeCode));
            }
            // The @Global modules whose exports this module's code asks the container for (ADR 0057).
            Set<String> globals = new LinkedHashSet<>();
            globalsByType.forEach((type, global) -> {
                if (reexported.contains(type) || body.indexOf(type + ".class") >= 0) {
                    globals.add(global);
                }
            });
            StringBuilder s = new StringBuilder();
            if (!pkg.isEmpty()) {
                s.append("package ").append(pkg).append(";\n\n");
            }
            s.append("import dev.blackmarlin.core.MarlinApp;\n");
            if (!routeCode.isEmpty()) {
                s.append("import dev.blackmarlin.core.http.HttpMethod;\n");
            }
            s.append("import dev.blackmarlin.core.inject.Container;\n");
            s.append("import dev.blackmarlin.modules.ModuleWiring;\n");
            s.append("import java.util.List;\n");
            s.append("import javax.annotation.processing.Generated;\n\n");
            s.append("/**\n");
            s.append(" * Wiring for {@link ").append(module.getSimpleName()).append("}, generated by Black Marlin.\n");
            s.append(" * Don't edit this file: change the module and rebuild.\n");
            s.append(" */\n");
            s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
            s.append("public final class ").append(wiringName).append(" implements ModuleWiring {\n\n");
            for (String field : wiringFields) {
                s.append("    ").append(field).append("\n");
            }
            if (!wiringFields.isEmpty()) {
                s.append("\n");
            }
            s.append("    @Override\n    public Class<?> moduleType() {\n        return ")
                .append(module.getQualifiedName()).append(".class;\n    }\n\n");
            s.append("    @Override\n    public List<ModuleWiring> imports() {\n        return List.of(");
            List<String> importWirings = new ArrayList<>();
            for (TypeElement imported : imports) {
                String importedPkg = processingEnv.getElementUtils().getPackageOf(imported).getQualifiedName().toString();
                importWirings.add("new " + (importedPkg.isEmpty() ? "" : importedPkg + ".") + imported.getSimpleName() + "_Wiring()");
            }
            s.append(String.join(", ", importWirings)).append(");\n    }\n\n");
            if (!globals.isEmpty()) {
                s.append("    /** @Global modules whose exports this module uses; they're wired first. */\n");
                s.append("    @Override\n    public List<ModuleWiring> globals() {\n        return List.of(");
                s.append(String.join(", ", globals.stream().map(g -> "new " + g + "_Wiring()").toList()));
                s.append(");\n    }\n\n");
            }
            s.append("    @Override\n    public void wire(Container ").append(containerVar).append(", MarlinApp ").append(appVar).append(") {\n");
            s.append(body);
            s.append("    }\n}\n");

            try {
                var file = processingEnv.getFiler().createSourceFile((pkg.isEmpty() ? "" : pkg + ".") + wiringName, module);
                try (Writer writer = file.openWriter()) {
                    writer.write(s.toString());
                }
            } catch (IOException e) {
                error(module, "Cannot write " + wiringName + ": " + e.getMessage());
            }
        }

        private String expand(String factory, Map<String, Node> provided) {
            Matcher m = Pattern.compile("%([^%]+)%").matcher(factory);
            StringBuilder out = new StringBuilder();
            while (m.find()) {
                String[] parts = m.group(1).split("@");
                String dep = parts[0];
                Node local = provided.get(dep);
                String value = local != null ? local.var()
                    : dep.equals(TransactionalSubclass.CACHES) || dep.equals(AppEventListeners.APP_EVENTS)
                        || dep.equals(RepositoryGenerator.AUDITS) || dep.equals(SocketClasses.SOCKETS)
                    ? dep + ".of(" + containerVar + ")" : containerVar + ".get(" + dep + ".class)";
                TypeElement depType = local == null ? processingEnv.getElementUtils().getTypeElement(dep) : null;
                if (depType != null && ConfigRecordGenerator.applies(depType)) {
                    value = "dev.blackmarlin.core.config.ConfigRecords.bind(" + containerVar + ", " + dep + ".class, "
                        + configRecords().readerName(depType) + ".READER)";
                }
                if (parts.length > 1) {
                    value = containerVar + ".resolve(" + parts[1] + ".class, " + value + ")";
                }
                m.appendReplacement(out, Matcher.quoteReplacement(value));
            }
            m.appendTail(out);
            return out.toString();
        }

        /** Registers {@code private static final type name = init;} on the wiring class. */
        private String wiringField(String type, String name, String init) {
            fieldNames.add(name);
            wiringFields.add("private static final " + type + " " + name + " = " + init + ";");
            return name;
        }

        private String freeLocal(String preferred, Set<String> taken) {
            String base = SourceVersion.isKeyword(preferred) || taken.contains(preferred) ? preferred + "Arg" : preferred;
            String candidate = base;
            int i = 2;
            while (taken.contains(candidate)) {
                candidate = base + i++;
            }
            taken.add(candidate);
            return candidate;
        }

        /** The value a parameter annotation such as {@code @CurrentUser} provides, via its {@code @ParamSource} resolver. */
        private String resolverCall(VariableElement parameter, AnnotationMirror used, Map<String, Node> provided, Set<String> external) {
            TypeElement annotationType = (TypeElement) used.getAnnotationType().asElement();
            String shown = "@" + annotationType.getSimpleName();
            List<TypeElement> resolvers = classes(annotation(annotationType, A + "ParamSource"), "value");
            if (resolvers.isEmpty()) {
                fail(parameter, shown + " has @ParamSource without a resolver class. Name a ParamResolver implementation.");
                return "null";
            }
            TypeElement resolver = resolvers.getFirst();
            TypeMirror gives = resolvedType(resolver.asType());
            if (gives == null) {
                fail(parameter, resolver.getSimpleName() + " (the @ParamSource of " + shown + ") doesn't implement ParamResolver."
                    + " Add `implements ParamResolver<T>` with the type it provides.");
                return "null";
            }
            var types = processingEnv.getTypeUtils();
            if (!types.isAssignable(gives, parameter.asType())) {
                fail(parameter, shown + " provides " + gives + ", but " + parameter.getSimpleName() + " is " + parameter.asType()
                    + ". Change the parameter type to " + gives + ".");
                return "null";
            }
            String instance = instance(resolver, parameter, provided, external);
            return instance == null ? "null" : instance + ".resolve(" + ctxVar + ")";
        }

        /**
         * An instance of a resolver or rule: the provider when the module has one, else a shared
         * field built with the public no-argument constructor. Null after reporting neither exists.
         */
        private String instance(TypeElement type, Element where, Map<String, Node> provided, Set<String> external) {
            String name = type.getQualifiedName().toString();
            if (provided.containsKey(name)) {
                return provided.get(name).var();
            }
            if (external.contains(name)) {
                return containerVar + ".get(" + name + ".class)";
            }
            if (hasPublicNoArgConstructor(type)) {
                return resolverFields.computeIfAbsent(name, t -> wiringField(t,
                    Validation.constantName(type.getSimpleName().toString(), "", fieldNames), "new " + t + "()"));
            }
            fail(where, type.getSimpleName() + " needs a public no-argument constructor, or add it to providers"
                + " so it can be injected.");
            return null;
        }

        /**
         * The in-handler check for {@code @Permission(rule = ...)}, run after the parameters are
         * bound, or null after reporting why a rule can't be used.
         */
        private String ruleCheck(TypeElement controller, ExecutableElement method, Access access, List<String> locals,
                                 Map<String, Node> provided, Set<String> external, Set<String> taken) {
            String where = controller.getSimpleName() + "." + method.getSimpleName();
            String caller = freeLocal("caller", taken);
            List<String> tests = new ArrayList<>();
            if (!access.allPermissions()) {
                access.permissions().forEach(p -> tests.add(caller + ".hasPermission(" + q(p) + ")"));
            }
            boolean ok = true;
            for (TypeElement rule : access.rules()) {
                String input = ruleInput(rule, method, where, access.param(), locals);
                String instance = instance(rule, method, provided, external);
                if (input == null || instance == null) {
                    ok = false;
                    continue;
                }
                tests.add(instance + ".allows(" + caller + ", " + input + ")");
            }
            if (!ok) {
                return null;
            }
            String test = String.join("\n                " + (access.allPermissions() ? "&& " : "|| "), tests);
            return "            var " + caller + " = " + PRINCIPAL + ".current(" + ctxVar + ").orElseThrow();\n"
                + "            if (!(" + test + ")) {\n"
                + "                throw " + ACCESS_CHECK + ".denied(" + q(access.handlerDenial()) + ");\n"
                + "            }\n";
        }

        /** The local holding the parameter {@code rule} reads: the one named by param, or the only one of its type. */
        private String ruleInput(TypeElement rule, ExecutableElement method, String where, String param, List<String> locals) {
            var types = processingEnv.getTypeUtils();
            TypeMirror wants = typeArgument(rule.asType(), RULE);
            String name = rule.getSimpleName().toString();
            if (wants == null) {
                fail(method, name + " is a rule in @Permission on " + where + " but doesn't implement Rule<T>. Add"
                    + " `implements Rule<T>` with the type of parameter it reads, such as Rule<UUID>.");
                return null;
            }
            if (wants.getKind() != TypeKind.DECLARED && wants.getKind() != TypeKind.ARRAY) {
                fail(method, name + " implements Rule<" + wants + ">, so the build can't tell which parameter of " + where
                    + " it reads. Name the type, such as `implements Rule<UUID>`.");
                return null;
            }
            List<? extends VariableElement> parameters = method.getParameters();
            if (!param.isEmpty()) {
                for (int i = 0; i < parameters.size(); i++) {
                    VariableElement candidate = parameters.get(i);
                    if (candidate.getSimpleName().contentEquals(param)) {
                        if (!types.isAssignable(boxed(candidate.asType()), wants)) {
                            fail(method, "@Permission(param = " + q(param) + ") on " + where + " is a " + candidate.asType()
                                + ", but " + name + " reads a " + wants + ". Point param at a " + wants
                                + " parameter, or change the rule's type.");
                            return null;
                        }
                        return locals.get(i);
                    }
                }
                fail(method, "@Permission(param = " + q(param) + ") on " + where + " names no parameter. Parameters: "
                    + parameters.stream().map(p -> p.getSimpleName().toString()).toList() + ".");
                return null;
            }
            if (erasure(wants).equals(CONTEXT)) {
                return ctxVar;
            }
            List<Integer> matches = new ArrayList<>();
            for (int i = 0; i < parameters.size(); i++) {
                TypeMirror type = parameters.get(i).asType();
                if (!erasureOrPrimitive(type).equals(CONTEXT) && types.isAssignable(boxed(type), wants)) {
                    matches.add(i);
                }
            }
            if (matches.isEmpty()) {
                fail(method, name + " reads a " + wants + ", but " + where + " has no parameter of that type. Add one,"
                    + " such as `@Param " + simple(erasure(wants)) + " id`, or change the rule's type.");
                return null;
            }
            if (matches.size() > 1) {
                List<String> names = matches.stream().map(i -> parameters.get(i).getSimpleName().toString()).toList();
                fail(method, name + " reads a " + wants + ", and " + where + " has several: " + String.join(", ", names)
                    + ". Say which with @Permission(param = " + q(names.getFirst()) + ", ...).");
                return null;
            }
            return locals.get(matches.getFirst());
        }

        private TypeMirror boxed(TypeMirror type) {
            return type.getKind().isPrimitive()
                ? processingEnv.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).asType() : type;
        }

        private void chooseLocalNames(List<List<TypeElement>> lists) {
            packageRoots.addAll(List.of("java", "javax", "dev"));
            addRoot(pkg);
            for (List<TypeElement> list : lists) {
                for (TypeElement type : list) {
                    addRoots(type.asType());
                    for (Element member : type.getEnclosedElements()) {
                        if (member instanceof ExecutableElement executable) {
                            addRoots(executable.getReturnType());
                            executable.getParameters().forEach(p -> addRoots(p.asType()));
                            for (VariableElement p : executable.getParameters()) {
                                AnnotationMirror source = paramSource(p);
                                if (source != null) {
                                    classes(annotation(source.getAnnotationType().asElement(), A + "ParamSource"), "value")
                                        .forEach(t -> addRoots(t.asType()));
                                }
                            }
                        }
                    }
                    addGuardRoots(type);
                    type.getEnclosedElements().forEach(this::addGuardRoots);
                }
            }
            for (Element member : module.getEnclosedElements()) {
                if (member instanceof ExecutableElement method) {
                    addRoots(method.getReturnType());
                    method.getParameters().forEach(p -> addRoots(p.asType()));
                }
            }
            containerVar = freeName("c", "container");
            appVar = freeName("app", "marlinApp");
            ctxVar = freeName("ctx", "context");
            resultVar = freeName("result", "response");
        }

        private void addGuardRoots(Element element) {
            for (String used : List.of("UseGuards", "UseInterceptors")) {
                AnnotationMirror use = annotation(element, A + used);
                if (use != null) {
                    classes(use, "value").forEach(g -> addRoots(g.asType()));
                }
            }
        }

        private void addRoots(TypeMirror type) {
            if (type instanceof DeclaredType declared) {
                if (declared.asElement() instanceof TypeElement element) {
                    addRoot(processingEnv.getElementUtils().getPackageOf(element).getQualifiedName().toString());
                }
                declared.getTypeArguments().forEach(this::addRoots);
            } else if (type instanceof javax.lang.model.type.ArrayType array) {
                addRoots(array.getComponentType());
            }
        }

        private void addRoot(String packageName) {
            if (!packageName.isEmpty()) {
                int dot = packageName.indexOf('.');
                packageRoots.add(dot < 0 ? packageName : packageName.substring(0, dot));
            }
        }

        private String freeName(String preferred, String fallback) {
            if (!packageRoots.contains(preferred)) {
                return preferred;
            }
            String candidate = fallback;
            int i = 2;
            while (packageRoots.contains(candidate)) {
                candidate = fallback + i++;
            }
            return candidate;
        }

        private void fail(Element element, String message) {
            ok = false;
            error(fromSource(element) ? element : module, message);
        }

        /**
         * Whether {@code element} is compiled from source now. In an incremental build, a provider that
         * didn't change comes from its class file and has no line to point at; the module, which did
         * change, does.
         */
        private boolean fromSource(Element element) {
            if (element == null) {
                return false;
            }
            JavaFileObject file = processingEnv.getElementUtils().getFileObjectOf(element);
            return file == null || file.getKind() == JavaFileObject.Kind.SOURCE;
        }
    }

    // ------------------------------------------------------------------ schemas for OpenAPI

    private void collectSchema(TypeMirror type) {
        if (type.getKind() != TypeKind.DECLARED) {
            return;
        }
        DeclaredType declared = (DeclaredType) type;
        for (TypeMirror argument : declared.getTypeArguments()) {
            collectSchema(argument);
        }
        Element element = declared.asElement();
        if (element instanceof TypeElement t && t.getQualifiedName().contentEquals("dev.blackmarlin.kafka.EventContext")) {
            return;   // a consumer's context, not part of any API
        }
        if (element instanceof TypeElement t && (t.getQualifiedName().contentEquals(Validation.MONEY)
            || t.getQualifiedName().contentEquals(Validation.MONEY_PACKAGE + "Currency"))) {
            return;   // Money and Currency have their own JSON (ADR 0083); OpenAPI and clients know them by name
        }
        if (element.getKind() == ElementKind.ENUM) {
            List<String> constants = element.getEnclosedElements().stream()
                .filter(e -> e.getKind() == ElementKind.ENUM_CONSTANT).map(e -> e.getSimpleName().toString()).toList();
            enumJson.putIfAbsent(((TypeElement) element).getQualifiedName().toString(), qList(constants));
            return;
        }
        if (element.getKind() == ElementKind.INTERFACE && element.getModifiers().contains(Modifier.SEALED)) {
            String name = ((TypeElement) element).getQualifiedName().toString();
            if (unionJson.containsKey(name)) {
                return;
            }
            List<? extends TypeMirror> permitted = ((TypeElement) element).getPermittedSubclasses();
            unionJson.put(name, qList(permitted.stream()
                .map(p -> ((TypeElement) ((DeclaredType) p).asElement()).getQualifiedName().toString()).toList()));
            permitted.forEach(this::collectSchema);
            return;
        }
        if (element.getKind() != ElementKind.RECORD) {
            return;
        }
        String name = ((TypeElement) element).getQualifiedName().toString();
        if (schemaJson.containsKey(name)) {
            return;
        }
        schemaJson.put(name, "");
        List<String> fields = new ArrayList<>();
        for (RecordComponentElement component : ((TypeElement) element).getRecordComponents()) {
            List<Validation.Constraint> constraints = validation().constraints(component);
            String keywords = validation().schemaJson(component.asType(), constraints);
            String checks = validation().checksJson(constraints);
            boolean required = component.asType().getKind().isPrimitive() || Validation.requires(constraints);
            fields.add("{\"name\":" + q(component.getSimpleName().toString()) + ",\"type\":" + q(component.asType().toString())
                + ",\"required\":" + required + (keywords == null ? "" : ",\"constraints\":" + keywords)
                + (checks == null ? "" : ",\"checks\":" + checks) + "}");
            collectSchema(component.asType());
        }
        schemaJson.put(name, "[" + String.join(",", fields) + "]");
    }

    /** Whether {@code method} declares an exception the compiler makes callers catch or declare. */
    private boolean throwsChecked(ExecutableElement method) {
        Types types = processingEnv.getTypeUtils();
        TypeMirror runtime = processingEnv.getElementUtils().getTypeElement("java.lang.RuntimeException").asType();
        TypeMirror error = processingEnv.getElementUtils().getTypeElement("java.lang.Error").asType();
        return method.getThrownTypes().stream()
            .anyMatch(thrown -> !types.isAssignable(thrown, runtime) && !types.isAssignable(thrown, error));
    }

    /**
     * A provider class's public instance methods, with the schemas of their parameters, so
     * {@code marlin g test s} can call them. Interfaces (repositories, clients) and annotation-only
     * providers are left out.
     */
    private void collectService(TypeElement provider) {
        String name = provider.getQualifiedName().toString();
        if (provider.getKind() != ElementKind.CLASS || serviceJson.containsKey(name)
            || annotation(provider, A + "Controller") != null) {
            return;
        }
        List<String> methods = new ArrayList<>();
        for (ExecutableElement method : ElementFilter.methodsIn(provider.getEnclosedElements())) {
            Set<Modifier> modifiers = method.getModifiers();
            if (!modifiers.contains(Modifier.PUBLIC) || modifiers.contains(Modifier.STATIC)) {
                continue;
            }
            List<String> params = new ArrayList<>();
            for (VariableElement parameter : method.getParameters()) {
                params.add("{\"name\":" + q(parameter.getSimpleName().toString()) + ",\"type\":" + q(parameter.asType().toString()) + "}");
                collectSchema(parameter.asType());
            }
            // A test that calls a method declaring a checked exception must declare it too.
            methods.add("{\"name\":" + q(method.getSimpleName().toString()) + ",\"params\":[" + String.join(",", params)
                + "],\"returns\":" + q(method.getReturnType().toString()) + (throwsChecked(method) ? ",\"throws\":true" : "") + "}");
        }
        serviceJson.put(name, "[" + String.join(",", methods) + "]");
    }

    private static String jsonObject(Map<String, String> entries) {
        List<String> parts = new ArrayList<>();
        entries.forEach((k, v) -> parts.add(q(k) + ":" + v));
        return "{" + String.join(",", parts) + "}";
    }

    /** Records the exceptions {@code method} declares in {@code throws}; returns their placeholder's number. */
    private int declaredErrors(ExecutableElement method) {
        List<DeclaredError> declared = new ArrayList<>();
        for (TypeMirror thrown : method.getThrownTypes()) {
            if (!(thrown instanceof DeclaredType dt) || !(dt.asElement() instanceof TypeElement type)) {
                continue;
            }
            List<String> lineage = new ArrayList<>();
            int statusAt = -1;
            int status = 0;
            String title = "";
            String errorType = "";
            for (TypeElement at = type; at != null; ) {
                String name = at.getQualifiedName().toString();
                if (name.equals("java.lang.Object")) {
                    break;
                }
                AnnotationMirror errorStatus = annotation(at, A + "ErrorStatus");
                if (errorStatus != null && statusAt < 0) {
                    statusAt = lineage.size();
                    status = ((Number) value(errorStatus, "value").getValue()).intValue();
                    title = string(errorStatus, "title");
                    errorType = string(errorStatus, "type");
                }
                lineage.add(name);
                at = at.getSuperclass() instanceof DeclaredType parent && parent.asElement() instanceof TypeElement p ? p : null;
            }
            declared.add(new DeclaredError(type.getQualifiedName().toString(), lineage, statusAt, status, title, errorType));
        }
        routeErrors.add(declared);
        return routeErrors.size() - 1;
    }

    /**
     * Replaces each route's errors placeholder with what its exceptions answer: the nearest
     * mapper or {@code @ErrorStatus} up the hierarchy, the mapper winning on one class, as at
     * runtime. Exceptions with neither answer 500 and aren't listed.
     */
    private String withErrors(String route) {
        int start = route.indexOf(ERRORS_MARK);
        if (start < 0) {
            return route;
        }
        int end = route.indexOf('\u0000', start + ERRORS_MARK.length());
        List<DeclaredError> declared = routeErrors.get(Integer.parseInt(route.substring(start + ERRORS_MARK.length(), end)));
        List<String> json = new ArrayList<>();
        for (DeclaredError e : declared) {
            int mapperAt = -1;
            for (int i = 0; i < e.lineage().size() && mapperAt < 0; i++) {
                if (errorMappers.containsKey(e.lineage().get(i))) {
                    mapperAt = i;
                }
            }
            if (mapperAt >= 0 && (e.statusAt() < 0 || mapperAt <= e.statusAt())) {
                json.add("{\"exception\":" + q(e.exception()) + ",\"status\":null,\"title\":null,\"type\":null,\"mapper\":"
                    + q(errorMappers.get(e.lineage().get(mapperAt))) + "}");
            } else if (e.statusAt() >= 0) {
                json.add("{\"exception\":" + q(e.exception()) + ",\"status\":" + e.status()
                    + ",\"title\":" + (e.title().isEmpty() ? "null" : q(e.title()))
                    + ",\"type\":" + (e.type().isEmpty() ? "null" : q(e.type())) + ",\"mapper\":null}");
            }
        }
        return route.substring(0, start) + "[" + String.join(",", json) + "]" + route.substring(end + 1);
    }

    /**
     * What the TypeScript client is made from, hashed: the routes (sorted, so compile order doesn't
     * matter), records, enums and unions. The client carries it and the app sends it in the
     * {@code Marlin-Api} header, so a client generated for another version of the API can tell.
     */
    private String fingerprint(String schemas) {
        List<String> routes = new ArrayList<>(routeJson);
        routes.sort(null);
        String contract = String.join("\n", routes) + "\n" + schemas + "\n" + jsonObject(enumJson) + "\n" + jsonObject(unionJson);
        try {
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(contract.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is missing from this JDK", e);
        }
    }

    // ------------------------------------------------------------------ resources

    private void writeResources() {
        if (mongoMigrations != null) {
            mongoMigrations.writeService(this::error);
        }
        writeEventTypes();
        writeNotificationTypes();
        if (wirings.isEmpty()) {
            return;
        }
        try {
            FileObject services = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                "META-INF/services/dev.blackmarlin.modules.ModuleWiring");
            try (Writer w = services.openWriter()) {
                for (String wiring : wirings) {
                    w.write(wiring + "\n");
                }
            }
            routeJson.replaceAll(this::withErrors);
            if (clients != null) {
                clients.schemaTypes().forEach(this::collectSchema);
            }
            if (kafka != null) {
                kafka.infos().forEach(info -> collectSchema(info.type().asType()));
            }
            if (notifications != null) {
                notifications.infos().forEach(info -> collectSchema(info.record().asType()));
            }
            StringBuilder schemas = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, String> e : schemaJson.entrySet()) {
                if (!first) {
                    schemas.append(',');
                }
                first = false;
                schemas.append(q(e.getKey())).append(':').append(e.getValue());
            }
            schemas.append('}');
            String body = "{\n  \"version\": 1,\n  \"generator\": " + q("marlin-processor " + VERSION) + ",\n"
                    + "  \"fingerprint\": " + q(fingerprint(schemas.toString())) + ",\n"
                    + "  \"modules\": [\n    " + String.join(",\n    ", moduleJson) + "\n  ],\n"
                    + "  \"routes\": [\n    " + String.join(",\n    ", routeJson) + "\n  ],\n"
                    + "  \"catalog\": {\"roles\": " + (roleCatalogClasses.isEmpty() ? "null" : qList(List.copyOf(roleCatalog)))
                    + ", \"permissions\": " + (permissionCatalogClasses.isEmpty() ? "null" : qList(List.copyOf(permissionCatalog))) + "},\n"
                    + "  \"groups\": [" + String.join(",", java.util.stream.Stream.concat(roleGroups.values().stream(),
                        permissionGroups.values().stream()).map(Group::json).toList()) + "],\n"
                    + "  \"config\": [" + String.join(",", configRecords == null ? List.of() : configRecords.metadata()) + "],\n"
                    + "  \"schemas\": " + schemas + ",\n"
                    + "  \"enums\": " + jsonObject(enumJson) + ",\n"
                    + "  \"unions\": " + jsonObject(unionJson) + ",\n"
                    + "  \"services\": " + jsonObject(serviceJson) + ",\n"
                    + "  \"clients\": [" + String.join(",", clients == null ? List.of() : clients.metadata()) + "],\n"
                    + "  \"events\": [" + String.join(",", kafka == null ? List.of() : kafka.metadata()) + "],\n"
                    + "  \"notifications\": [" + String.join(",", notifications == null ? List.of() : notifications.metadata()) + "],\n"
                    + "  \"appEvents\": [" + String.join(",", appEventJson.entrySet().stream().map(e -> "{\"type\":" + q(e.getKey())
                        + ",\"listeners\":[" + String.join(",", e.getValue().values()) + "]}").toList()) + "],\n"
                    + "  \"grpc\": {\"services\": [" + String.join(",", grpcJson.values()) + "], \"clients\": ["
                    + String.join(",", grpcClientsJson.values()) + "]},\n"
                    + "  \"sockets\": [" + String.join(",", socketJson.values()) + "]";
            writeResource("META-INF/marlin/marlin-metadata.json",
                body + ",\n  \"libraries\": [" + String.join(",\n", libraryMetadata()) + "]\n}\n");
            // A copy without the libraries, for apps compiled against this one as a library: they find it
            // from any of its modules, since a module's name is all an app's imports know. Both go next
            // to the module's class, because javac finds a jar's resources only in package folders, so
            // a published library's META-INF is out of its reach.
            String copy = besideModule(ownModules.iterator().next(), ".marlin.json");
            writeResource(copy, body + "\n}\n");
            for (String module : ownModules) {
                writeResource(besideModule(module, MODULE_POINTER), copy + "\n");
            }
            writeNativeMetadata(ownModules.iterator().next());
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "Cannot write Black Marlin metadata: " + e.getMessage());
        }
    }

    /**
     * The reflection a native image needs for JSON (ADR 0046, phase 3): Jackson reads records'
     * components, enums' constants and sealed types' annotations by reflection, and native-image
     * keeps only what's registered. The types are the ones the processor already knows reach JSON:
     * every record, enum and sealed interface in the API schemas (routes, services, clients, Kafka
     * events) and the queue workers' payloads. Written to
     * META-INF/native-image/marlin/<package>/reachability-metadata.json, where native-image finds
     * it on the classpath; a JVM run never reads it.
     */
    private void writeNativeMetadata(String module) throws IOException {
        Set<String> types = new TreeSet<>();
        Set<String> seen = new HashSet<>();
        var elements = processingEnv.getElementUtils();
        for (String name : List.copyOf(java.util.stream.Stream.of(schemaJson.keySet(), enumJson.keySet(), unionJson.keySet())
                .flatMap(Set::stream).toList())) {
            TypeElement type = elements.getTypeElement(name);
            if (type != null) {
                nativeType(type.asType(), types, seen);
            }
        }
        for (QueueWorkers.Method worker : workerMethods.values()) {
            if (worker != null && !worker.method().getParameters().isEmpty()) {
                nativeType(worker.method().getParameters().getFirst().asType(), types, seen);
            }
        }
        if (types.isEmpty()) {
            return;
        }
        StringBuilder json = new StringBuilder("{\n  \"reflection\": [\n");
        boolean first = true;
        for (String type : types) {
            json.append(first ? "" : ",\n").append("    {\"type\": ").append(q(type))
                .append(", \"allDeclaredFields\": true, \"allDeclaredMethods\": true, \"allDeclaredConstructors\": true}");
            first = false;
        }
        json.append("\n  ]\n}\n");
        TypeElement type = elements.getTypeElement(module);
        String pkg = type == null ? "app" : elements.getPackageOf(type).getQualifiedName().toString();
        writeResource("META-INF/native-image/marlin/" + (pkg.isEmpty() ? "app" : pkg) + "/reachability-metadata.json", json.toString());
    }

    /** Adds {@code type}'s records, enums and sealed interfaces, with what they contain, by binary name. */
    private void nativeType(TypeMirror type, Set<String> out, Set<String> seen) {
        if (type.getKind() == TypeKind.ARRAY) {
            nativeType(((javax.lang.model.type.ArrayType) type).getComponentType(), out, seen);
            return;
        }
        if (type.getKind() != TypeKind.DECLARED) {
            return;
        }
        DeclaredType declared = (DeclaredType) type;
        for (TypeMirror argument : declared.getTypeArguments()) {
            nativeType(argument, out, seen);
        }
        TypeElement element = (TypeElement) declared.asElement();
        String name = processingEnv.getElementUtils().getBinaryName(element).toString();
        if (!seen.add(name) || name.startsWith("java.") || name.startsWith("javax.")) {
            return;
        }
        switch (element.getKind()) {
            case RECORD -> {
                out.add(name);
                element.getRecordComponents().forEach(c -> nativeType(c.asType(), out, seen));
            }
            case ENUM -> out.add(name);
            case INTERFACE -> {
                if (element.getModifiers().contains(Modifier.SEALED)) {
                    out.add(name);
                    element.getPermittedSubclasses().forEach(p -> nativeType(p, out, seen));
                }
            }
            case CLASS -> {
                if (element.getModifiers().contains(Modifier.SEALED)) {
                    out.add(name);
                    element.getPermittedSubclasses().forEach(p -> nativeType(p, out, seen));
                }
            }
            default -> {
            }
        }
    }

    /** Next to each module's class, such as lib/auth/AuthModule.marlin: where its library's copy is. */
    private static final String MODULE_POINTER = ".marlin";

    /** The resource path next to {@code module}'s class with {@code suffix}, such as lib/auth/AuthModule.marlin. */
    private String besideModule(String module, String suffix) {
        TypeElement type = processingEnv.getElementUtils().getTypeElement(module);
        String pkg = type == null ? "" : processingEnv.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String simple = pkg.isEmpty() ? module : module.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + simple + suffix;
    }

    private void writeResource(String name, String text) throws IOException {
        FileObject file = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "", name);
        try (Writer w = file.openWriter()) {
            w.write(text);
        }
    }

    /**
     * The metadata of each library the app's modules import, directly or through other library
     * modules: the copy a library's compilation wrote, found from the imported module's name. So
     * the CLI lists a library's routes, config and modules with the app's (ADR 0056).
     */
    private List<String> libraryMetadata() {
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        Set<String> seen = new HashSet<>(ownModules);
        seen.addAll(sourceModules);
        for (String module : importedModules) {
            if (seen.add(module)) {
                queue.add(module);
            }
        }
        Set<String> copies = new LinkedHashSet<>();
        while (!queue.isEmpty()) {
            String module = queue.poll();
            TypeElement type = processingEnv.getElementUtils().getTypeElement(module);
            if (type == null) {
                continue;
            }
            for (TypeElement next : classes(annotation(type, A + "Module"), "imports")) {
                if (seen.add(next.getQualifiedName().toString())) {
                    queue.add(next.getQualifiedName().toString());
                }
            }
            String copy = readResource(besideModule(module, MODULE_POINTER));
            if (copy == null) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.WARNING, module + " comes from a library built"
                    + " without this version of the Black Marlin processor, so marlin routes and the API tools won't list"
                    + " its routes. Rebuild the library with marlin-processor " + VERSION + ".");
                continue;
            }
            copies.add(copy.strip());
        }
        List<String> out = new ArrayList<>();
        for (String copy : copies) {
            String json = readResource(copy);
            if (json != null) {
                out.add(json.strip());
            }
        }
        return out;
    }

    /**
     * A resource from the compile classpath, such as a library jar's, or null when there's none. The
     * path is split into package and name: in a jar, javac looks up resources by package folder.
     */
    private String readResource(String path) {
        int slash = path.lastIndexOf('/');
        String pkg = slash < 0 ? "" : path.substring(0, slash).replace('/', '.');
        String name = path.substring(slash + 1);
        try {
            return processingEnv.getFiler().getResource(StandardLocation.CLASS_PATH, pkg, name).getCharContent(true).toString();
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /** Registers the generated {@code _Notification} classes, so marlin-notifications finds them with ServiceLoader. */
    private void writeNotificationTypes() {
        if (notifications == null || notifications.generated().isEmpty()) {
            return;
        }
        try {
            FileObject services = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                "META-INF/services/dev.blackmarlin.notifications.GeneratedNotification");
            try (Writer w = services.openWriter()) {
                for (String type : notifications.generated()) {
                    w.write(type + "\n");
                }
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "Cannot register the notification types: " + e.getMessage());
        }
    }

    /** Registers the generated {@code _Event} classes, so Events.publish finds them with ServiceLoader. */
    private void writeEventTypes() {
        if (kafka == null || kafka.generated().isEmpty()) {
            return;
        }
        try {
            FileObject services = processingEnv.getFiler().createResource(StandardLocation.CLASS_OUTPUT, "",
                "META-INF/services/dev.blackmarlin.kafka.EventType");
            try (Writer w = services.openWriter()) {
                for (String type : kafka.generated()) {
                    w.write(type + "\n");
                }
            }
        } catch (IOException e) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "Cannot register the Kafka event types: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ helpers

    private void error(Element element, String message) {
        // A controller's mistake is found once per route; say it once.
        if (reported.add(new Reported(element, message))) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, message, element);
        }
    }

    private record Reported(Element element, String message) {
    }

    private static String name(AnnotationMirror mirror) {
        return ((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().toString();
    }

    /** The parameter's annotation whose type carries {@code @ParamSource}, such as {@code @CurrentUser}. */
    private static AnnotationMirror paramSource(VariableElement parameter) {
        for (AnnotationMirror mirror : parameter.getAnnotationMirrors()) {
            if (annotation(mirror.getAnnotationType().asElement(), A + "ParamSource") != null) {
                return mirror;
            }
        }
        return null;
    }

    /** The {@code T} of {@code ParamResolver<T>} that {@code type} implements, or null. */
    private TypeMirror resolvedType(TypeMirror type) {
        return typeArgument(type, PARAM_RESOLVER);
    }

    /** The type argument {@code type} gives the generic interface {@code generic}, or null. */
    private TypeMirror typeArgument(TypeMirror type, String generic) {
        for (TypeMirror supertype : processingEnv.getTypeUtils().directSupertypes(type)) {
            if (supertype instanceof DeclaredType declared
                && ((TypeElement) declared.asElement()).getQualifiedName().contentEquals(generic)) {
                return declared.getTypeArguments().isEmpty() ? null : declared.getTypeArguments().getFirst();
            }
            TypeMirror found = typeArgument(supertype, generic);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /**
     * The codes {@code @Status} lists, default first, after reporting an empty list, a code
     * that isn't an HTTP status or one listed twice.
     */
    private List<Integer> statusCodes(TypeElement controller, ExecutableElement method, AnnotationMirror status) {
        String where = controller.getSimpleName() + "." + method.getSimpleName();
        List<Integer> codes = new ArrayList<>();
        Object raw = value(status, "value").getValue();
        List<?> values = raw instanceof List<?> list ? list : List.of(raw);
        for (Object item : values) {
            int code = ((Number) (item instanceof AnnotationValue av ? av.getValue() : item)).intValue();
            if (code < 100 || code > 599) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@Status on " + where + " lists " + code
                    + ", which isn't an HTTP status. Use codes from 100 to 599, such as 201.", method);
            } else if (codes.contains(code)) {
                processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@Status on " + where + " lists " + code
                    + " twice. List each status once, default first.", method);
            } else {
                codes.add(code);
            }
        }
        if (values.isEmpty()) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, "@Status on " + where + " lists no status."
                + " List the statuses of a success, default first, such as @Status(201), or remove @Status.", method);
        }
        return codes;
    }

    /**
     * The body type of a route's {@code Response<T>}: {@code T}, or null for {@code Response<Void>}
     * or after reporting a missing or wildcard type, or a body that sends itself (ADR 0075).
     */
    private TypeMirror responseBody(TypeElement controller, ExecutableElement method, TypeMirror type) {
        String where = controller.getSimpleName() + "." + method.getSimpleName();
        List<? extends TypeMirror> arguments = ((DeclaredType) type).getTypeArguments();
        if (arguments.isEmpty() || arguments.getFirst().getKind() == TypeKind.WILDCARD) {
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, where + " returns " + shown(type.toString())
                + " without a body type, so OpenAPI and the TypeScript client can't describe it. Write the body's"
                + " type, such as Response<Bookmark>, or Response<Void> when there's no body.", method);
            return null;
        }
        TypeMirror body = arguments.getFirst();
        String erased = erasure(body);
        if (erased.equals("java.lang.Void")) {
            return null;
        }
        if (erased.equals("dev.blackmarlin.core.http.Download") || erased.equals("dev.blackmarlin.core.http.View")) {
            String simple = erased.substring(erased.lastIndexOf('.') + 1);
            processingEnv.getMessager().printMessage(Diagnostic.Kind.ERROR, where + " returns Response<" + simple + ">, but a "
                + simple + " sends itself with its own headers. Return the " + simple + " and set the status with @Status"
                + (simple.equals("View") ? ", or call ctx.status(...).render(view)." : "; headers go on the Download."), method);
            return null;
        }
        return body;
    }

    /** For {@code Promise<T>} or any {@code CompletionStage<T>}, the {@code T}; otherwise null. */
    private TypeMirror asyncValue(TypeMirror type) {
        if (!(type instanceof DeclaredType declared)) {
            return null;
        }
        var elements = processingEnv.getElementUtils();
        var types = processingEnv.getTypeUtils();
        TypeElement stage = elements.getTypeElement("java.util.concurrent.CompletionStage");
        boolean async = erasure(type).equals(PROMISE)
            || stage != null && types.isAssignable(types.erasure(type), types.erasure(stage.asType()));
        if (!async) {
            return null;
        }
        if (!declared.getTypeArguments().isEmpty()) {
            return declared.getTypeArguments().getFirst();
        }
        return elements.getTypeElement("java.lang.Object").asType();
    }

    private static boolean hasPublicNoArgConstructor(TypeElement type) {
        for (Element member : type.getEnclosedElements()) {
            if (member.getKind() == ElementKind.CONSTRUCTOR && member.getModifiers().contains(Modifier.PUBLIC)
                && ((ExecutableElement) member).getParameters().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** A record with constraints among a generic body's type arguments, at any depth, or null. */
    private static TypeElement validatedArgument(DeclaredType type, Validation v) {
        for (TypeMirror argument : type.getTypeArguments()) {
            TypeMirror t = argument instanceof WildcardType wildcard && wildcard.getExtendsBound() != null
                ? wildcard.getExtendsBound() : argument;
            if (!(t instanceof DeclaredType declared)) {
                continue;
            }
            if (declared.asElement().getKind() == ElementKind.RECORD && v.needsValidator((TypeElement) declared.asElement())) {
                return (TypeElement) declared.asElement();
            }
            TypeElement nested = validatedArgument(declared, v);
            if (nested != null) {
                return nested;
            }
        }
        return null;
    }

    private static String capitalize(String name) {
        return name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    private static String qualified(Element element) {
        return element instanceof TypeElement t ? t.getQualifiedName().toString() : element.toString();
    }

    /** The annotation of {@code type} on {@code element}, or null; for the other generators. */
    static AnnotationMirror annotationOn(Element element, String type) {
        return annotation(element, type);
    }

    private static AnnotationMirror annotation(Element element, String type) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (name(mirror).equals(type)) {
                return mirror;
            }
        }
        return null;
    }

    private AnnotationValue value(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e
            : processingEnv.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    private String string(AnnotationMirror mirror, String key) {
        AnnotationValue v = value(mirror, key);
        return v == null ? "" : (String) v.getValue();
    }

    private List<TypeElement> classes(AnnotationMirror mirror, String key) {
        List<TypeElement> out = new ArrayList<>();
        if (mirror == null) {
            return out;
        }
        AnnotationValue v = value(mirror, key);
        if (v == null) {
            return out;
        }
        Object raw = v.getValue();
        List<?> items = raw instanceof List<?> list ? list : List.of(v);
        for (Object item : items) {
            Object value = item instanceof AnnotationValue av ? av.getValue() : item;
            if (value instanceof DeclaredType declared) {
                out.add((TypeElement) declared.asElement());
            }
        }
        return out;
    }

    private String erasure(TypeMirror type) {
        TypeMirror erased = processingEnv.getTypeUtils().erasure(type);
        if (erased instanceof DeclaredType declared) {
            return ((TypeElement) declared.asElement()).getQualifiedName().toString();
        }
        return erased.toString();
    }

    private String erasureOrPrimitive(TypeMirror type) {
        return type.getKind().isPrimitive() ? type.toString() : erasure(type);
    }

    private String classLiteral(TypeMirror type) {
        return erasureOrPrimitive(type) + ".class";
    }

    private static String nameOr(String explicit, VariableElement parameter) {
        return explicit.isEmpty() ? parameter.getSimpleName().toString() : explicit;
    }

    private static String joinPath(String base, String path) {
        StringBuilder out = new StringBuilder();
        for (String part : (base + "/" + path).split("/")) {
            if (!part.isEmpty()) {
                out.append('/').append(part);
            }
        }
        return out.isEmpty() ? "/" : out.toString();
    }

    /** A local name for a provider; {@code used} already holds the wiring's own locals and package roots. */
    private static String uniqueVar(String name, Set<String> used, Set<String> packageRoots) {
        String base = Character.toLowerCase(name.charAt(0)) + name.substring(1);
        if (SourceVersion.isKeyword(base) || used.contains(base) || packageRoots.contains(base)) {
            base = base + "Provider";
        }
        String candidate = base;
        int i = 2;
        while (!used.add(candidate)) {
            candidate = base + i++;
        }
        return candidate;
    }

    private static String guardList(List<String> expressions) {
        return expressions.isEmpty() ? "List.of()" : "List.of(" + String.join(", ", expressions) + ")";
    }

    /** A group name for a second consumer of a topic, from its class: AuditConsumer is "audit". */
    private static String groupFor(TypeElement type) {
        String name = type.getSimpleName().toString().replaceAll("(Consumer|Listener|Handler)$", "");
        return (name.isEmpty() ? type.getSimpleName().toString() : name).replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase();
    }

    /** com.example.shop.Feed#read as Feed.read, for messages. */
    static String shown(String source) {
        return source.replaceAll("\\b[a-z]\\w*\\.", "").replace('#', '.');
    }

    static String simple(String qualified) {
        int dot = qualified.lastIndexOf('.');
        return dot < 0 ? qualified : qualified.substring(dot + 1);
    }

    static String q(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static String qList(List<String> items) {
        List<String> quoted = new ArrayList<>();
        for (String item : items) {
            quoted.add(q(item));
        }
        return "[" + String.join(",", quoted) + "]";
    }
}
