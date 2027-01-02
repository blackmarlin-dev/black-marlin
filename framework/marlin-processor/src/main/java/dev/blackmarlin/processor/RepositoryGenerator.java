package dev.blackmarlin.processor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;

/**
 * Generates {@code <Repository>_Impl} for each {@code @Repository} interface: plain JDBC on
 * {@code Db}, with the SQL in constants at the top. The wiring creates it in place of the
 * interface. Every query of a {@code @TenantId} entity filters by the current tenant.
 */
final class RepositoryGenerator {

    static final String D = "dev.blackmarlin.data.";
    static final String REPOSITORY = D + "Repository";
    static final String DB = D + "Db";
    static final String TENANTS = D + "Tenants";
    private static final String CRUD = D + "CrudRepository";
    private static final String SOFT = D + "SoftDeleteRepository";
    private static final String PAGE = D + "Page";
    private static final String PAGE_REQUEST = D + "PageRequest";
    private static final String SORT = D + "Sort";
    private static final Pattern FULL_STATEMENT = Pattern.compile("(?is)^\\s*(select|with|insert|update|delete)\\b.*");

    /** What the wiring needs to create the implementation. */
    record Result(String implName, boolean tenants, Audit audit) {
    }

    /** How one Java type is read from and written to a column. */
    private record Codec(String read, String write, String sqlType, String list) {

        Codec(String read, String write, String sqlType) {
            this(read, write, sqlType, "java.util.List.copyOf(%v)");
        }

        String read(String column) {
            return read.replace("%c", column);
        }

        String write(String value) {
            return write.replace("%v", value);
        }

        /** A collection's values as sent in an array, for {@code = any(?)}. */
        String list(String values) {
            return list.replace("%v", values);
        }
    }

    private record Prop(String name, String column, TypeMirror type, Codec codec, boolean id, boolean version,
                        boolean createdAt, boolean updatedAt, boolean tenant, boolean json, boolean createdBy,
                        boolean updatedBy, boolean deletedAt, Element element, String where, String index,
                        ColumnRules rules) {

        /** Whether the component is @Encrypt: {@code where} is its {@code table.column}. */
        boolean encrypted() {
            return where != null;
        }

        /** Set by Black Marlin rather than taken from the record on update. */
        boolean actor() {
            return createdBy || updatedBy;
        }

        String accessor(String var) {
            return var + "." + name + "()";
        }
    }

    private record Entity(TypeElement type, String simple, String qualified, String table, List<Prop> props, Prop id,
                          Prop version, Prop createdAt, Prop updatedAt, Prop tenant, Prop createdBy, Prop updatedBy,
                          Prop deletedAt) {

        Optional<Prop> prop(String name) {
            return props.stream().filter(p -> p.name().equals(name)).findFirst();
        }

        /** The component mapped to {@code column}, compared as Postgres folds unquoted names. */
        Optional<Prop> byColumn(String column) {
            return props.stream().filter(p -> p.column().equalsIgnoreCase(column)).findFirst();
        }

        String columns() {
            return String.join(", ", props.stream().map(Prop::column).toList());
        }

        boolean uuidId() {
            return id.type().toString().equals("java.util.UUID");
        }

        /** Whether a null id means the database generates it. */
        boolean generatedId() {
            return !uuidId() && !id.type().getKind().isPrimitive();
        }
    }

    private final ProcessingEnvironment env;
    private final Map<String, Optional<Result>> done = new HashMap<>();
    private final Set<String> metamodels = new HashSet<>();
    /** Entities checked so far, by name: each is checked and reported once, however many repositories use it. */
    private final Map<String, Optional<Entity>> entities = new HashMap<>();
    private final SchemaCheck schema;
    private final StoredEnums storedEnums;
    /** Per entity, its declared indexes. */
    private final Map<String, List<Indexes.Declared>> declaredIndexes = new HashMap<>();
    /** Per entity, its unique indexes by their name in the database, with their components: what a 409 names. */
    private final Map<String, Map<String, List<String>>> uniqueIndexes = new HashMap<>();
    private final Map<String, Map<String, String>> conflictMessages = new HashMap<>();
    /** Every @Query as the generated code runs it, for {@code marlin db sync} to describe. */
    private final List<SchemaCheck.Query> queries = new ArrayList<>();
    /** The entities and repositories, for the Dev UI's Data section. */
    private final DataCatalog catalog = new DataCatalog();
    /** Per audited entity, the SQL of its writes and their audit entries (ADR 0061). */
    private final Map<String, AuditSql> audits = new HashMap<>();
    /**
     * Per entity config can audit (ADR 0090): its {@code @Audited} level, or null, and the SQL of
     * each level. Only in apps with marlin-audit whose snapshot, if any, has the audit log.
     */
    private final Map<String, Levels> configurable = new HashMap<>();
    /** The tables of {@code @NotAudited} records in those apps, which config can't audit. */
    private final Set<String> notAudited = new HashSet<>();
    /** marlin-audit's entry point: on the classpath when the app ran {@code marlin add audit}. */
    static final String AUDIT_LOG = "dev.blackmarlin.audit.AuditLog";
    /** Chooses each repository's audit level at startup (ADR 0090). */
    static final String AUDITS = "dev.blackmarlin.data.Audits";

    /** The SQL of a configurable entity's basic and advanced audited writes, and its @Audited level or null. */
    private record Levels(String coded, AuditSql basic, AuditSql advanced) {
    }

    /**
     * What the wiring needs to let config audit a repository (ADR 0090). For a {@code @NotAudited}
     * record only {@code table} and {@code record} are set.
     *
     * @param coded the record's @Audited level (BASIC or ADVANCED), or null
     * @param plain the class that writes no entries; basic and advanced likewise
     */
    record Audit(String table, String record, String coded, String plain, String basic, String advanced) {
    }
    /** Every repository's entity in this compilation, by name: candidates for relation paths. */
    private final Map<String, TypeElement> roundEntities = new LinkedHashMap<>();

    RepositoryGenerator(ProcessingEnvironment env) {
        this.env = env;
        this.schema = SchemaCheck.load(env);
        this.storedEnums = new StoredEnums(env);
    }

    /** Enums with {@code @Stored} values, whose mappings this writes. */
    StoredEnums storedEnums() {
        return storedEnums;
    }

    List<SchemaCheck.Query> queries() {
        return queries;
    }

    /** Writes {@code marlin-data.json} for the Dev UI, when the app has repositories. */
    void writeCatalog() {
        catalog.write(env, schema.summary());
    }

    /** Writes the drafted migration, when {@code marlin g migration} asked for one. */
    void writeDraft() {
        schema.writeDraft();
    }

    static boolean applies(TypeElement type) {
        return has(type, REPOSITORY);
    }

    /**
     * Notes the entities of this round's repositories before any is generated, so each entity's
     * metamodel can have a path to the others it relates to.
     */
    void round(java.util.Collection<? extends Element> repositories) {
        for (Element element : repositories) {
            if (element instanceof TypeElement repo) {
                TypeElement entity = entityOf(repo);
                if (entity != null) {
                    roundEntities.putIfAbsent(entity.getQualifiedName().toString(), entity);
                }
            }
        }
    }

    /** The entity a repository extends CrudRepository or SoftDeleteRepository of, or null. */
    TypeElement entityOf(TypeElement repo) {
        for (TypeMirror parent : repo.getInterfaces()) {
            if (parent instanceof DeclaredType declared && !declared.getTypeArguments().isEmpty()
                && (((TypeElement) declared.asElement()).getQualifiedName().contentEquals(CRUD)
                    || ((TypeElement) declared.asElement()).getQualifiedName().contentEquals(SOFT))
                && env.getTypeUtils().asElement(declared.getTypeArguments().getFirst()) instanceof TypeElement entity) {
                return entity;
            }
        }
        return null;
    }

    /** The implementation's name: {@code Outer.Inner} becomes {@code Outer_Inner_Impl}. */
    String name(TypeElement type) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String binary = type.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_Impl";
    }

    /**
     * Checks the repository and writes its implementation once.
     *
     * @return the implementation, or empty after reporting errors through {@code fail}
     */
    Optional<Result> ensure(TypeElement repo, BiConsumer<Element, String> fail) {
        String key = repo.getQualifiedName().toString();
        if (!done.containsKey(key)) {
            done.put(key, generate(repo, fail));
        }
        return done.get(key);
    }

    /**
     * One component as an admin screen shows it (ADR 0098).
     *
     * @param hidden   the tenant or deleted-at column, which staff don't see
     * @param sortable a column the list can sort by: compared in SQL, and never null, for keyset paging
     */
    record AdminColumn(String name, TypeMirror type, Element element, boolean id, boolean createdAt, boolean hidden,
                       boolean json, boolean encrypted, boolean queryable, boolean sortable) {
    }

    /** An entity as an admin screen shows it: its table, metamodel class and components. */
    record AdminEntity(String table, String meta, List<AdminColumn> columns) {
    }

    /** The entity of a repository {@link #ensure} has checked, for an admin screen; empty when it failed. */
    Optional<AdminEntity> adminEntity(TypeElement type) {
        Optional<Entity> found = entities.getOrDefault(type.getQualifiedName().toString(), Optional.empty());
        return found.map(e -> {
            SchemaCheck.TableView table = schema.describe(e.table());
            List<AdminColumn> columns = new ArrayList<>();
            for (Prop p : e.props()) {
                SchemaCheck.ColumnView c = table == null ? null : table.columns().stream()
                    .filter(x -> x.name().equalsIgnoreCase(p.column())).findFirst().orElse(null);
                boolean notNull = p.id() || p.createdAt() || p.type().getKind().isPrimitive() || c != null && !c.nullable();
                // The metamodel has a property for these; lists, JSON, bytes and encrypted values have none.
                boolean queryable = p.codec().sqlType() != null && !p.encrypted();
                boolean json = !p.encrypted() && (p.json() || p.codec().sqlType() == null && !p.type().toString().equals("byte[]"));
                columns.add(new AdminColumn(p.name(), p.type(), p.element(), p.id(), p.createdAt(), p.tenant() || p.deletedAt(),
                    json, p.encrypted(), queryable, queryable && !json && notNull));
            }
            return new AdminEntity(e.table(), metaName(e.type()), List.copyOf(columns));
        });
    }

    // ------------------------------------------------------------------ checking the repository

    private Optional<Result> generate(TypeElement repo, BiConsumer<Element, String> fail) {
        String simple = repo.getSimpleName().toString();
        if (repo.getKind() != ElementKind.INTERFACE) {
            fail.accept(repo, "@Repository goes on an interface that extends CrudRepository; Black Marlin writes the class."
                + " Make " + simple + " an interface.");
            return Optional.empty();
        }
        if (!repo.getTypeParameters().isEmpty()) {
            fail.accept(repo, "Repository " + simple + " can't have type parameters. Name the entity and id:"
                + " extends CrudRepository<Order, UUID>.");
            return Optional.empty();
        }
        DeclaredType crud = null;
        boolean softRepo = false;
        for (TypeMirror parent : repo.getInterfaces()) {
            if (parent instanceof DeclaredType declared) {
                String parentName = ((TypeElement) declared.asElement()).getQualifiedName().toString();
                if (parentName.equals(CRUD) || parentName.equals(SOFT)) {
                    crud = declared;
                    softRepo |= parentName.equals(SOFT);
                }
            }
        }
        if (crud == null || crud.getTypeArguments().size() != 2) {
            fail.accept(repo, simple + " has @Repository but doesn't extend CrudRepository<Entity, Id>. Add"
                + " `extends CrudRepository<Order, UUID>` with your entity and its id type.");
            return Optional.empty();
        }
        if (!(env.getTypeUtils().asElement(crud.getTypeArguments().get(0)) instanceof TypeElement entityType)) {
            fail.accept(repo, simple + " must name an entity record in CrudRepository<Entity, Id>.");
            return Optional.empty();
        }
        Entity entity = checkedEntity(entityType, repo, fail);
        if (entity == null) {
            return Optional.empty();
        }
        TypeMirror idArg = crud.getTypeArguments().get(1);
        if (!env.getTypeUtils().isSameType(boxed(entity.id().type()), idArg)) {
            fail.accept(repo, simple + " extends CrudRepository<" + entity.simple() + ", " + MarlinProcessor.simple(idArg.toString())
                + ">, but " + entity.simple() + "'s @Id " + entity.id().name() + " is " + MarlinProcessor.simple(boxed(
                entity.id().type()).toString()) + ". Use CrudRepository<" + entity.simple() + ", "
                + MarlinProcessor.simple(boxed(entity.id().type()).toString()) + ">.");
            return Optional.empty();
        }

        if (softRepo && entity.deletedAt() == null) {
            fail.accept(repo, simple + " extends SoftDeleteRepository, but " + entity.simple() + " has no @DeletedAt component."
                + " Add `@DeletedAt Instant deletedAt` to " + entity.simple() + " (a nullable column), or extend CrudRepository.");
            return Optional.empty();
        }

        String impl = name(repo);
        Writer w = new Writer(entity, impl, repo, softRepo, audits.get(entity.qualified()), null);
        if (!fill(w, repo, fail)) {
            return Optional.empty();
        }
        List<Writer.Path> paths = w.paths(repo, fail);
        w.select(paths);
        catalog.repository(w.describe(simple, softRepo));
        if (env.getElementUtils().getTypeElement(impl) == null) {
            write(repo, entityType, impl, w.render(repo));
        }
        String meta = metaName(entityType);
        if (metamodels.add(meta) && env.getElementUtils().getTypeElement(meta) == null) {
            write(entityType, entityType, meta, metamodel(entity, meta, paths));
        }
        Audit audit = null;
        Levels levels = configurable.get(entity.qualified());
        if (levels != null) {
            // The same repository at the other levels, for Audits to choose from at startup (ADR 0090).
            String base = impl.substring(0, impl.length() - "_Impl".length());
            Map<String, String> classes = new LinkedHashMap<>();
            for (String level : java.util.Arrays.asList(null, "BASIC", "ADVANCED")) {
                String name = java.util.Objects.equals(level, levels.coded()) ? impl
                    : base + (level == null ? "_Unaudited" : level.equals("BASIC") ? "_BasicAudit" : "_AdvancedAudit") + "_Impl";
                classes.put(String.valueOf(level), name);
                if (name.equals(impl)) {
                    continue;
                }
                AuditSql sql = level == null ? null : level.equals("BASIC") ? levels.basic() : levels.advanced();
                String note = level == null ? "It writes no audit entries" : "It writes " + level.toLowerCase(Locale.ROOT)
                    + " audit entries";
                Writer variant = new Writer(entity, name, repo, softRepo, sql, note + ", for when marlin.audit says so (ADR 0090).");
                if (!fill(variant, repo, fail)) {
                    return Optional.empty();
                }
                variant.select(variant.paths(repo, fail));
                if (env.getElementUtils().getTypeElement(name) == null) {
                    write(repo, entityType, name, variant.render(repo));
                }
            }
            audit = new Audit(entity.table(), entity.simple(), levels.coded(), classes.get("null"), classes.get("BASIC"),
                classes.get("ADVANCED"));
        } else if (notAudited.contains(entity.qualified())) {
            audit = new Audit(entity.table(), entity.simple(), null, null, null, null);
        }
        return Optional.of(new Result(impl, w.usesTenants(), audit));
    }

    /** Writes the repository's methods into {@code w}; false after reporting a mistake. */
    private boolean fill(Writer w, TypeElement repo, BiConsumer<Element, String> fail) {
        boolean ok = true;
        for (Element member : env.getElementUtils().getAllMembers(repo)) {
            if (member.getKind() != ElementKind.METHOD) {
                continue;
            }
            ExecutableElement method = (ExecutableElement) member;
            TypeElement owner = (TypeElement) method.getEnclosingElement();
            String ownerName = owner.getQualifiedName().toString();
            if (ownerName.equals("java.lang.Object") || ownerName.equals(CRUD) || ownerName.equals(SOFT)) {
                continue;
            }
            boolean hasQuery = has(method, D + "Query");
            if (!method.getModifiers().contains(Modifier.ABSTRACT)) {
                if (hasQuery) {
                    fail.accept(method, "@Query on " + method.getSimpleName() + " does nothing: it has a body. Remove the body"
                        + " to let Black Marlin generate it, or remove @Query.");
                    ok = false;
                }
                continue;
            }
            w.begin(method.getSimpleName().toString());
            String kind = "query";
            if (hasQuery) {
                ok &= w.query(method, fail);
            } else {
                Boolean loads = w.loads(method, fail);
                kind = loads != null ? "loads" : "derived";
                ok &= loads != null ? loads : w.derived(method, fail);
            }
            w.end(method, kind);
        }
        return ok & w.intoShapes(fail);
    }

    /** The entity, checked against the schema once; null after reporting why it can't be used. */
    private Entity checkedEntity(TypeElement type, TypeElement repo, BiConsumer<Element, String> fail) {
        String key = type.getQualifiedName().toString();
        if (!entities.containsKey(key)) {
            Entity entity = entity(type, repo, fail);
            if (entity != null && !audit(entity, fail)) {
                entity = null;
            }
            List<Indexes.Declared> declared = entity == null ? null : indexes(entity, fail);
            boolean ok = declared != null && schema.check(type, entity.table(), entity.props().stream()
                .<SchemaCheck.Mapped>mapMulti((p, out) -> {
                    // Encrypted values and their blind index are bytea, whatever the component's type.
                    out.accept(new SchemaCheck.Mapped(p.name(), p.column(), p.encrypted() ? bytes() : p.type(),
                        p.json() && !p.encrypted(), p.id(), p.version(), p.element(), p.encrypted()));
                    if (p.index() != null) {
                        out.accept(new SchemaCheck.Mapped(p.name() + " (blind index)", p.index(), bytes(), false, false, false,
                            p.element(), true));
                    }
                })
                .toList(), entity.generatedId(), fail);
            Map<String, String> names = ok ? schema.checkIndexes(type, entity.table(), declared, fail) : null;
            ok &= names != null;
            if (ok) {
                declaredIndexes.put(key, declared);
                uniqueIndexes.put(key, Indexes.uniques(declared, names));
                conflictMessages.put(key, Indexes.conflicts(declared, names));
                catalog.entity(describe(entity, declared));
            }
            entities.put(key, ok ? Optional.of(entity) : Optional.empty());
        }
        return entities.get(key).orElse(null);
    }

    /**
     * Records the entity's audit settings when it's {@code @Audited}, itself or through a
     * package-info above it (ADR 0061). False after reporting a mistake.
     */
    private boolean audit(Entity entity, BiConsumer<Element, String> fail) {
        TypeElement type = entity.type();
        String simple = entity.simple();
        AnnotationMirror audited = annotation(type, D + "Audited");
        boolean excluded = has(type, D + "NotAudited");
        if (audited != null && excluded) {
            fail.accept(type, simple + " is both @Audited and @NotAudited. Keep one.");
            return false;
        }
        if (audited == null && !excluded) {
            audited = packageAudited(type);
        }
        // Config can audit any table in an app with marlin-audit, so an @NotAudited column means something there.
        boolean byConfig = env.getElementUtils().getTypeElement(AUDIT_LOG) != null
            && !Boolean.FALSE.equals(schema.hasTable(AuditSql.LOG));
        if (audited == null || excluded) {
            for (Prop p : entity.props()) {
                if (has(p.element(), D + "NotAudited") && (excluded || !byConfig)) {
                    fail.accept(p.element(), simple + "." + p.name() + " is @NotAudited, but " + simple + " isn't audited,"
                        + " so it does nothing. Put @Audited on " + simple + ", or remove @NotAudited.");
                    return false;
                }
            }
            if (byConfig && excluded) {
                notAudited.add(entity.qualified());
            } else if (byConfig) {
                configurable.put(entity.qualified(), new Levels(null, auditSql(entity, false), auditSql(entity, true)));
            }
            return true;
        }
        Boolean logged = schema.hasTable(AuditSql.LOG);
        if (Boolean.FALSE.equals(logged)) {
            fail.accept(type, simple + " is @Audited, but db/schema.json has no table " + AuditSql.LOG + ". Run"
                + " `marlin add audit`, which writes its migration, then `marlin db sync`.");
            return false;
        }
        Object level = value(audited, "level");
        boolean advanced = level != null && level.toString().endsWith("ADVANCED");
        audits.put(entity.qualified(), auditSql(entity, advanced));
        if (byConfig) {
            configurable.put(entity.qualified(), new Levels(advanced ? "ADVANCED" : "BASIC", auditSql(entity, false),
                auditSql(entity, true)));
        }
        return true;
    }

    /** The SQL of the entity's audited writes at one level. */
    private AuditSql auditSql(Entity entity, boolean advanced) {
        List<AuditSql.Column> columns = entity.props().stream()
            .filter(p -> !p.id() && !p.version() && !p.updatedAt() && !p.updatedBy() && !p.tenant() && !p.deletedAt())
            .map(p -> new AuditSql.Column(p.name(), p.column(), p.encrypted() || has(p.element(), D + "NotAudited"),
                p.encrypted() ? p.index() : p.column()))
            .toList();
        return new AuditSql(entity.table(), entity.id().column(), entity.tenant() == null ? null : entity.tenant().column(),
            advanced, columns);
    }

    /** The {@code @Audited} on the package-info of the type's package or the nearest one above it, or null. */
    private AnnotationMirror packageAudited(TypeElement type) {
        String name = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        while (!name.isEmpty()) {
            javax.lang.model.element.PackageElement pkg = env.getElementUtils().getPackageElement(name);
            AnnotationMirror found = pkg == null ? null : annotation(pkg, D + "Audited");
            if (found != null) {
                return found;
            }
            int dot = name.lastIndexOf('.');
            name = dot < 0 ? "" : name.substring(0, dot);
        }
        return null;
    }

    /** The entity as the Dev UI shows it: components with their columns and markers, and its indexes. */
    private DataCatalog.Entity describe(Entity entity, List<Indexes.Declared> declared) {
        SchemaCheck.TableView table = schema.describe(entity.table());
        List<DataCatalog.Column> columns = new ArrayList<>();
        for (Prop p : entity.props()) {
            SchemaCheck.ColumnView c = table == null ? null : table.columns().stream()
                .filter(x -> x.name().equalsIgnoreCase(p.column())).findFirst().orElse(null);
            List<String> markers = new ArrayList<>();
            if (p.id()) {
                markers.add("@Id");
            }
            for (String[] m : new String[][] {{"Version", "@Version"}, {"CreatedAt", "@CreatedAt"}, {"UpdatedAt", "@UpdatedAt"},
                {"CreatedBy", "@CreatedBy"}, {"UpdatedBy", "@UpdatedBy"}, {"DeletedAt", "@DeletedAt"}, {"TenantId", "@TenantId"},
                {"Json", "@Json"}}) {
                if (has(p.element(), D + m[0])) {
                    markers.add(m[1]);
                }
            }
            if (p.encrypted()) {
                markers.add(p.index() == null ? "@Encrypt" : "@Encrypt(searchable, index " + p.index() + ")");
            }
            if (has(p.element(), "dev.blackmarlin.core.json.Mask")) {
                markers.add("@Mask");
            }
            if (StoredEnums.info(env, p.type()).isPresent()) {
                markers.add("@Stored");
            }
            columns.add(new DataCatalog.Column(p.name(), shortType(p.type().toString()), p.column(),
                c == null ? null : c.type(), c == null ? null : c.nullable(), c == null ? null : c.defaultValue(), markers,
                enumValues(p.type())));
        }
        List<DataCatalog.Declared> indexes = declared.stream()
            .map(d -> new DataCatalog.Declared(d.name(), d.definition(), d.unique())).toList();
        return new DataCatalog.Entity(entity.simple(), entity.qualified(), entity.table(), columns, indexes, table);
    }

    /** What an enum column holds: its @Stored values, or its constants' names; null for other types. */
    private List<String> enumValues(TypeMirror type) {
        if (!(env.getTypeUtils().asElement(type) instanceof TypeElement element) || element.getKind() != ElementKind.ENUM) {
            return null;
        }
        return StoredEnums.info(env, element).map(StoredEnums.Info::codes).orElseGet(() -> element.getEnclosedElements().stream()
            .filter(e -> e.getKind() == ElementKind.ENUM_CONSTANT).map(e -> e.getSimpleName().toString()).toList());
    }

    /** {@code java.util.List<com.acme.Order>} as {@code List<Order>}. */
    static String shortType(String type) {
        return type.replaceAll("\\b(?:[a-z_][\\w]*\\.)+([A-Z][\\w]*)", "$1");
    }

    /** The entity's @Index and @Unique declarations; null after reporting what's wrong. */
    private List<Indexes.Declared> indexes(Entity entity, BiConsumer<Element, String> fail) {
        Map<String, String> columns = new LinkedHashMap<>();
        entity.props().forEach(p -> columns.put(p.name(), p.column()));
        List<Indexes.Declared> declared = Indexes.read(env, entity.type(), entity.table(), columns,
            entity.deletedAt() == null ? null : entity.deletedAt().column(), fail);
        if (declared == null) {
            return null;
        }
        for (Indexes.Declared d : declared) {
            for (String c : d.components()) {
                Prop p = entity.prop(c).orElseThrow();
                if (p.encrypted()) {
                    fail.accept(d.element(), d.label() + " covers " + entity.simple() + "." + c + ", which is @Encrypt, so its"
                        + " column holds ciphertext that an index can't search or keep unique. Remove it from the "
                        + d.label().substring(0, d.label().indexOf(' ')) + ", and use @Encrypt(searchable = true) to find rows by it.");
                    return null;
                }
            }
        }
        return declared;
    }

    /** Whether {@code column} alone is unique in the target's table: declared with @Unique, or so in the snapshot. */
    private Boolean unique(Entity target, String column) {
        boolean declared = declaredIndexes.getOrDefault(target.qualified(), List.of()).stream()
            .anyMatch(d -> d.unique() && d.where().isEmpty() && d.columns().equals(List.of(column.toLowerCase(Locale.ROOT))));
        return declared ? Boolean.TRUE : schema.unique(target.table(), column);
    }

    /**
     * The record, when {@code type} is a result shape: a record (not itself a table) whose first
     * component is a {@code @Table} record, the entity the shape is built around.
     */
    private TypeElement shapeOf(TypeMirror type) {
        if (!(env.getTypeUtils().asElement(type) instanceof TypeElement record) || record.getKind() != ElementKind.RECORD
            || has(record, D + "Table") || record.getRecordComponents().isEmpty()) {
            return null;
        }
        return tableRecord(record.getRecordComponents().getFirst().asType()) != null ? record : null;
    }

    /** The {@code @Table} record {@code type} names, or null. */
    private TypeElement tableRecord(TypeMirror type) {
        return env.getTypeUtils().asElement(type) instanceof TypeElement t && t.getKind() == ElementKind.RECORD
            && has(t, D + "Table") ? t : null;
    }

    /** The item type of a {@code java.util.List}, or null when {@code type} isn't one. */
    private static TypeMirror listItem(TypeMirror type) {
        return type instanceof DeclaredType d && d.getTypeArguments().size() == 1
            && ((TypeElement) d.asElement()).getQualifiedName().contentEquals("java.util.List")
            ? d.getTypeArguments().getFirst() : null;
    }

    /** {@code byte[]}, the type of a {@code bytea} column. */
    private TypeMirror bytes() {
        return env.getTypeUtils().getArrayType(env.getTypeUtils().getPrimitiveType(TypeKind.BYTE));
    }

    private Entity entity(TypeElement type, TypeElement repo, BiConsumer<Element, String> fail) {
        String simple = type.getSimpleName().toString();
        AnnotationMirror table = annotation(type, D + "Table");
        if (type.getKind() != ElementKind.RECORD || table == null) {
            fail.accept(repo, repo.getSimpleName() + " stores " + simple + ", which must be a record with @Table(\"table_name\")."
                + (type.getKind() == ElementKind.RECORD ? " Add @Table to " + simple + "." : " Make " + simple + " a record."));
            return null;
        }
        String tableName = stringValue(table, "value");
        if (!tableName.matches("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?")) {
            fail.accept(type, "@Table(\"" + tableName + "\") isn't a table name. Use letters, digits and underscores, such as"
                + " orders or sales.orders.");
            return null;
        }
        MoneyTypes.warnFloats(env, type);
        List<Prop> props = new ArrayList<>();
        boolean ok = true;
        Set<String> columns = new HashSet<>();
        for (RecordComponentElement component : type.getRecordComponents()) {
            String name = component.getSimpleName().toString();
            if (!ColumnRules.check(env, component, simple + "." + name, component.asType(), fail)) {
                ok = false;
                continue;
            }
            ColumnRules rules = ColumnRules.of(env, component);
            String columnName = rules.column(name);
            if (!columns.add(columnName)) {
                fail.accept(component, simple + " maps two components to column " + columnName + ". Give one a different"
                    + " @Column name.");
                ok = false;
            }
            AnnotationMirror encrypt = annotation(component, D + "Encrypt");
            String where = encrypt == null ? null : tableName + "." + columnName;
            String index = null;
            if (encrypt != null && Boolean.TRUE.equals(value(encrypt, "searchable"))) {
                String named = stringValue(encrypt, "index");
                index = named == null || named.isEmpty() ? columnName + "_index" : named;
                if (!columns.add(index)) {
                    fail.accept(component, simple + "." + name + "'s index column " + index + " is also another component's"
                        + " column. Name it with @Encrypt(index = \"...\").");
                    ok = false;
                }
            }
            Codec codec = encrypt == null
                ? codec(component.asType(), has(component, D + "Json"), simple + "." + name, component, fail)
                : encryptedCodec(component.asType(), has(component, D + "Json"), where, simple + "." + name, component, fail);
            if (codec == null) {
                ok = false;
                continue;
            }
            props.add(new Prop(name, columnName, component.asType(), codec, has(component, D + "Id"), has(component, D + "Version"),
                has(component, D + "CreatedAt"), has(component, D + "UpdatedAt"), has(component, D + "TenantId"),
                has(component, D + "Json"), has(component, D + "CreatedBy"), has(component, D + "UpdatedBy"),
                has(component, D + "DeletedAt"), component, where, index, rules));
        }
        if (!ok) {
            return null;
        }
        Prop id = single(props, Prop::id, "@Id", type, simple, fail, true);
        Prop version = single(props, Prop::version, "@Version", type, simple, fail, false);
        Prop created = single(props, Prop::createdAt, "@CreatedAt", type, simple, fail, false);
        Prop updated = single(props, Prop::updatedAt, "@UpdatedAt", type, simple, fail, false);
        Prop tenant = single(props, Prop::tenant, "@TenantId", type, simple, fail, false);
        Prop createdBy = single(props, Prop::createdBy, "@CreatedBy", type, simple, fail, false);
        Prop updatedBy = single(props, Prop::updatedBy, "@UpdatedBy", type, simple, fail, false);
        Prop deletedAt = single(props, Prop::deletedAt, "@DeletedAt", type, simple, fail, false);
        if (id == null && props.stream().noneMatch(Prop::id)) {
            return null;
        }
        if (version != null && !List.of("int", "long").contains(version.type().toString())) {
            fail.accept(type, simple + "." + version.name() + " is @Version, so it must be an int or long.");
            return null;
        }
        for (Prop p : props) {
            if (p.encrypted() && (p.id() || p.version() || p.createdAt() || p.updatedAt() || p.tenant() || p.actor()
                || p.deletedAt())) {
                fail.accept(p.element(), simple + "." + p.name() + " can't be @Encrypt: Black Marlin reads and compares it as"
                    + " the " + (p.id() ? "@Id" : p.tenant() ? "@TenantId" : "row's bookkeeping") + ". Encrypt another component.");
                return null;
            }
        }
        for (Prop p : props) {
            int roles = (p.id() ? 1 : 0) + (p.version() ? 1 : 0) + (p.createdAt() ? 1 : 0) + (p.updatedAt() ? 1 : 0)
                + (p.tenant() ? 1 : 0) + (p.createdBy() ? 1 : 0) + (p.updatedBy() ? 1 : 0) + (p.deletedAt() ? 1 : 0);
            if (roles > 1) {
                fail.accept(p.element(), simple + "." + p.name() + " has " + roles + " of @Id, @Version, @CreatedAt, @UpdatedAt,"
                    + " @TenantId, @CreatedBy, @UpdatedBy and @DeletedAt, but each column has one job. Keep one.");
                return null;
            }
        }
        if (deletedAt != null && !List.of("java.time.Instant", "java.time.OffsetDateTime").contains(deletedAt.type().toString())) {
            fail.accept(type, simple + "." + deletedAt.name() + " is @DeletedAt, so it must be an Instant or OffsetDateTime:"
                + " the database clock sets it, and live rows hold null.");
            return null;
        }
        for (Prop actor : java.util.Arrays.asList(createdBy, updatedBy)) {
            if (actor != null && !List.of("java.lang.String", "java.util.UUID", "java.lang.Long").contains(actor.type().toString())) {
                fail.accept(type, simple + "." + actor.name() + " is @" + (actor.createdBy() ? "CreatedBy" : "UpdatedBy")
                    + ", so it must be a String, UUID or Long, the type of your principals' subjects.");
                return null;
            }
        }
        for (Prop time : java.util.Arrays.asList(created, updated)) {
            if (time != null && !List.of("java.time.Instant", "java.time.OffsetDateTime").contains(time.type().toString())) {
                fail.accept(type, simple + "." + time.name() + " is set by the database clock, so it must be an Instant or"
                    + " OffsetDateTime.");
                return null;
            }
        }
        if (tenant != null && !List.of("java.lang.String", "java.util.UUID", "java.lang.Long").contains(tenant.type().toString())) {
            fail.accept(type, simple + "." + tenant.name() + " is @TenantId, so it must be a String, UUID or Long.");
            return null;
        }
        if (id == null) {
            return null;
        }
        if (id.codec().sqlType() == null) {
            fail.accept(type, simple + "." + id.name() + " is the @Id, so it must be a UUID, a number or a String.");
            return null;
        }
        return new Entity(type, simple, type.getQualifiedName().toString(), tableName, props, id, version, created, updated, tenant,
            createdBy, updatedBy, deletedAt);
    }

    private static Prop single(List<Prop> props, java.util.function.Predicate<Prop> test, String what, TypeElement type,
                               String simple, BiConsumer<Element, String> fail, boolean required) {
        List<Prop> found = props.stream().filter(test).toList();
        if (found.size() > 1) {
            fail.accept(type, simple + " has " + found.size() + " " + what + " components (" + String.join(", ",
                found.stream().map(Prop::name).toList()) + "). Keep one.");
            return null;
        }
        if (found.isEmpty() && required) {
            fail.accept(type, simple + " has no " + what + ". Mark its primary key, such as `@Id UUID id`.");
            return null;
        }
        return found.isEmpty() ? null : found.getFirst();
    }

    /** How an @Encrypt component is read and written: bytea, through the Db's keys. */
    private Codec encryptedCodec(TypeMirror type, boolean json, String where, String what, Element element,
                                 BiConsumer<Element, String> fail) {
        String at = q(where);
        if (json) {
            if (type instanceof DeclaredType) {
                return new Codec("dev.blackmarlin.data.Columns.decryptJson(row, %c, " + at + ", " + jsonType(type) + ")",
                    "dev.blackmarlin.data.Sql.encrypt(dev.blackmarlin.data.Sql.json(%v), " + at + ")", null);
            }
            fail.accept(element, what + " is @Json, so its type must be a class, record, list or map, not " + type
                + ". Wrap it in a record.");
            return null;
        }
        if (type.toString().equals("java.lang.String")) {
            return new Codec("dev.blackmarlin.data.Columns.decryptString(row, %c, " + at + ")",
                "dev.blackmarlin.data.Sql.encrypt(%v, " + at + ")", null);
        }
        if (type.getKind() == TypeKind.ARRAY && ((ArrayType) type).getComponentType().getKind() == TypeKind.BYTE) {
            return new Codec("dev.blackmarlin.data.Columns.decrypt(row, %c, " + at + ")",
                "dev.blackmarlin.data.Sql.encrypt(%v, " + at + ")", null);
        }
        fail.accept(element, what + " is @Encrypt, which takes a String, byte[] or @Json component, not " + type
            + ". Store it as a String, or mark it @Json.");
        return null;
    }

    /**
     * The argument that tells Jackson what a @Json component reads as: {@code Address.class} for a
     * plain type, or a type reference for a generic one such as {@code Map<String, Object>}.
     */
    private static String jsonType(TypeMirror type) {
        if (((DeclaredType) type).getTypeArguments().isEmpty()) {
            return type + ".class";
        }
        return "new tools.jackson.core.type.TypeReference<" + type + ">() {}";
    }

    /** How a type is read and written, or null after reporting that it isn't supported. */
    private Codec codec(TypeMirror type, boolean json, String where, Element element, BiConsumer<Element, String> fail) {
        return codec(type, json, where, element, element, fail);
    }

    /** Like the other, with {@code annotated} the component that may carry {@code @InCurrency}. */
    private Codec codec(TypeMirror type, boolean json, String where, Element element, Element annotated,
                        BiConsumer<Element, String> fail) {
        if (!json && MoneyTypes.isMoney(type)) {
            String code = MoneyTypes.inCurrency(annotated);
            if (code == null) {
                fail.accept(element, MoneyTypes.needsCurrency(where, annotated.getSimpleName().toString()));
                return null;
            }
            if (!MoneyTypes.validCode(code)) {
                fail.accept(element, "@InCurrency(" + q(code) + ") on " + where + " isn't a currency code. Write it in"
                    + " capitals, such as \"NGN\".");
                return null;
            }
            return moneyCodec(code);
        }
        if (json) {
            if (type instanceof DeclaredType) {
                return new Codec("dev.blackmarlin.data.Columns.json(row, %c, " + jsonType(type) + ")",
                    "dev.blackmarlin.data.Sql.json(%v)", null);
            }
            fail.accept(element, where + " is @Json, so its type must be a class, record, list or map, not " + type
                + ". Wrap it in a record.");
            return null;
        }
        Optional<StoredEnums.Info> stored = StoredEnums.info(env, type);
        if (stored.isPresent() && !storedEnums.ensure(stored.get(), element, fail)) {
            return null;
        }
        Codec codec = plainCodec(type);
        if (codec == null) {
            fail.accept(element, where + " is a " + type + ", which marlin-data can't map to a column. Use a String, UUID,"
                + " number, boolean, BigDecimal, java.time type, byte[], enum, or a List of String, UUID, Integer or Long;"
                + " or mark it @Json to store it as jsonb.");
        }
        return codec;
    }

    /** An {@code @InCurrency} Money component: its amount in one numeric column. */
    private static Codec moneyCodec(String code) {
        String c = q(code);
        return new Codec(MoneyTypes.COLUMNS + ".money(row.getBigDecimal(%c), " + c + ")",
            MoneyTypes.COLUMNS + ".amount(%v, " + c + ")", "numeric", MoneyTypes.COLUMNS + ".amounts(%v, " + c + ")");
    }

    private Codec plainCodec(TypeMirror type) {
        switch (type.getKind()) {
            case INT -> {
                return new Codec("row.getInt(%c)", "%v", "integer");
            }
            case LONG -> {
                return new Codec("row.getLong(%c)", "%v", "bigint");
            }
            case SHORT -> {
                return new Codec("row.getShort(%c)", "%v", "smallint");
            }
            case DOUBLE -> {
                return new Codec("row.getDouble(%c)", "%v", "double precision");
            }
            case FLOAT -> {
                return new Codec("row.getFloat(%c)", "%v", "real");
            }
            case BOOLEAN -> {
                return new Codec("row.getBoolean(%c)", "%v", "boolean");
            }
            case ARRAY -> {
                return ((ArrayType) type).getComponentType().getKind() == TypeKind.BYTE
                    ? new Codec("row.getBytes(%c)", "%v", null) : null;
            }
            case DECLARED -> {
                // handled below
            }
            default -> {
                return null;
            }
        }
        DeclaredType declared = (DeclaredType) type;
        TypeElement element = (TypeElement) declared.asElement();
        String name = element.getQualifiedName().toString();
        if (element.getKind() == ElementKind.ENUM) {
            Optional<StoredEnums.Info> stored = StoredEnums.info(env, element);
            if (stored.isPresent()) {
                String mapping = stored.get().mapping();
                return new Codec(mapping + ".read(row, %c)", mapping + ".code(%v)", stored.get().sqlType(), mapping + ".codes(%v)");
            }
            return new Codec("dev.blackmarlin.data.Columns.enumValue(row, %c, " + name + "::valueOf)", "%v", "text");
        }
        if (name.equals("java.util.List") && declared.getTypeArguments().size() == 1) {
            String item = declared.getTypeArguments().getFirst().toString();
            String sqlType = switch (item) {
                case "java.lang.String" -> "text";
                case "java.util.UUID" -> "uuid";
                case "java.lang.Integer" -> "integer";
                case "java.lang.Long" -> "bigint";
                default -> null;
            };
            return sqlType == null ? null : new Codec("dev.blackmarlin.data.Columns.list(row, %c, " + item + ".class)",
                "dev.blackmarlin.data.Sql.array(\"" + sqlType + "\", %v)", null);
        }
        return switch (name) {
            case MoneyTypes.CURRENCY -> new Codec(MoneyTypes.COLUMNS + ".currency(row.getString(%c))",
                MoneyTypes.COLUMNS + ".code(%v)", "text", MoneyTypes.COLUMNS + ".codes(%v)");
            case "java.lang.String" -> new Codec("row.getString(%c)", "%v", "text");
            case "java.util.UUID" -> new Codec("row.getObject(%c, java.util.UUID.class)", "%v", "uuid");
            case "java.lang.Integer" -> new Codec("dev.blackmarlin.data.Columns.integer(row, %c)", "%v", "integer");
            case "java.lang.Long" -> new Codec("dev.blackmarlin.data.Columns.longValue(row, %c)", "%v", "bigint");
            case "java.lang.Short" -> new Codec("row.getObject(%c, java.lang.Short.class)", "%v", "smallint");
            case "java.lang.Double" -> new Codec("row.getObject(%c, java.lang.Double.class)", "%v", "double precision");
            case "java.lang.Boolean" -> new Codec("row.getObject(%c, java.lang.Boolean.class)", "%v", "boolean");
            case "java.math.BigDecimal" -> new Codec("row.getBigDecimal(%c)", "%v", "numeric");
            case "java.time.Instant" -> new Codec("dev.blackmarlin.data.Columns.instant(row, %c)", "%v", "timestamptz");
            case "java.time.OffsetDateTime" -> new Codec("row.getObject(%c, java.time.OffsetDateTime.class)", "%v", "timestamptz");
            case "java.time.LocalDate" -> new Codec("row.getObject(%c, java.time.LocalDate.class)", "%v", "date");
            case "java.time.LocalDateTime" -> new Codec("row.getObject(%c, java.time.LocalDateTime.class)", "%v", "timestamp");
            case "java.time.LocalTime" -> new Codec("row.getObject(%c, java.time.LocalTime.class)", "%v", "time");
            default -> null;
        };
    }

    // ------------------------------------------------------------------ the generated class

    /** Collects the constants, methods and mappers of one implementation. */
    private final class Writer {

        private final Entity e;
        private final String implSimple;
        private final String repoName;
        private final TypeElement repo;
        /** Result shapes by record name, and the method that loads each (null for one that failed). */
        private final Map<String, String> loaders = new LinkedHashMap<>();
        /** Shapes being resolved, to catch one that holds itself. */
        private final Set<String> resolving = new HashSet<>();
        /** Whether the repository extends SoftDeleteRepository, so it has restoreById and purgeById. */
        private final boolean softRepo;
        /** The SQL of audited writes, when the entity is @Audited (ADR 0061) or this class audits for config; otherwise null. */
        private final AuditSql audit;
        /**
         * For a class written at another audit level than the record's (ADR 0090), what it does;
         * null for the repository's own class. A variant's queries were checked and recorded already.
         */
        private final String variant;
        /** Whether a related entity is tenant-scoped, so the class needs Tenants even if its own entity isn't. */
        private boolean relatedTenants;
        private final Map<String, String> constants = new LinkedHashMap<>();
        private final List<String> methods = new ArrayList<>();
        private final Map<String, String> mappers = new LinkedHashMap<>();
        /**
         * Who the next statements belong to, for the Dev UI: CrudRepository's methods, then each
         * method of the repository, and the result-shape loaders being written for it.
         */
        private final java.util.Deque<String> owners = new java.util.ArrayDeque<>(List.of(BUILT_IN));
        /** The statements each owner runs, by constant name. */
        private final Map<String, Set<String>> uses = new LinkedHashMap<>();
        private final List<DataCatalog.Method> described = new ArrayList<>();
        private static final String BUILT_IN = "#crud";
        /** The loaders of shapes built around this entity, by shape: what select().into(...) can load. */
        private final Map<String, String> shapeLoaders = new LinkedHashMap<>();
        /** The relations those shapes follow, for the metamodel's paths. */
        private final List<Relation> shapeRelations = new ArrayList<>();

        Writer(Entity e, String impl, TypeElement repo, boolean softRepo, AuditSql audit, String variant) {
            this.e = e;
            this.audit = audit;
            this.variant = variant;
            this.softRepo = softRepo;
            this.repo = repo;
            this.repoName = repo.getQualifiedName().toString();
            this.implSimple = MarlinProcessor.simple(impl);
            mappers.put(e.qualified(), mapper("map", e.qualified(), e.props().stream()
                .map(p -> new Column(p.column(), p.codec())).toList()));
            crud();
            owners.clear();
        }

        /**
         * Loaders for the records in the repository built around its entity that no method
         * returns, so select().into(...) can load them too. False after reporting a shape that
         * doesn't work.
         */
        boolean intoShapes(BiConsumer<Element, String> fail) {
            boolean ok = true;
            for (Element member : repo.getEnclosedElements()) {
                if (member.getKind() == ElementKind.RECORD && member instanceof TypeElement shape
                    && !shape.getRecordComponents().isEmpty()
                    && shape.getRecordComponents().getFirst().asType().toString().equals(e.qualified())
                    && !shapeLoaders.containsKey(shape.getQualifiedName().toString())) {
                    owners.clear();
                    owners.push("#into");
                    ok &= loader(shape, e, fail) != null;
                }
            }
            owners.clear();
            return ok;
        }

        /**
         * The entity's relations, for paths in its metamodel: those its result shapes follow, then
         * the snapshot's foreign keys, or without a snapshot a component such as customerId when
         * the compilation has a Customer entity. A name two relations want, or a component has,
         * gets no path.
         */
        List<Path> paths(TypeElement repo, BiConsumer<Element, String> fail) {
            Map<String, Path> out = new LinkedHashMap<>();
            Set<String> blocked = new java.util.HashSet<>();
            for (Prop p : e.props()) {
                blocked.add(p.name());
            }
            List<Path> found = new ArrayList<>();
            for (Relation r : shapeRelations) {
                if (r.joinTable() == null) {
                    boolean single = !r.many() && r.targetKey().column().equals(r.target().id().column());
                    found.add(new Path(r.name(), r.target(), r.rootKey(), r.targetKey(), single));
                }
            }
            add(out, blocked, found);
            List<Entity> others = new ArrayList<>();
            for (TypeElement type : roundEntities.values()) {
                Entity other = type.getQualifiedName().contentEquals(e.qualified()) ? e : checkedEntity(type, repo, fail);
                if (other != null) {
                    others.add(other);
                }
            }
            found = new ArrayList<>();
            boolean snapshot = schema.links(e.table(), e.table()) != null;
            for (Entity other : others) {
                if (snapshot) {
                    for (SchemaCheck.Link l : schema.links(e.table(), other.table())) {
                        Optional<Prop> key = e.byColumn(l.column());
                        if (key.isPresent() && l.references().equalsIgnoreCase(other.id().column())
                            && l.column().toLowerCase(Locale.ROOT).endsWith("_id")) {
                            String column = l.column().toLowerCase(Locale.ROOT);
                            found.add(new Path(lowerCamel(column.substring(0, column.length() - 3)), other, key.get(),
                                other.id(), true));
                        }
                    }
                    List<SchemaCheck.Link> back = schema.links(other.table(), e.table()).stream()
                        .filter(l -> l.references().equalsIgnoreCase(e.id().column())).toList();
                    if (back.size() == 1 && other.byColumn(back.getFirst().column()).isPresent() && other != e) {
                        found.add(new Path(lowerCamel(bare(other.table())), other, e.id(),
                            other.byColumn(back.getFirst().column()).get(), false));
                    }
                } else {
                    for (Prop p : e.props()) {
                        if (!p.id() && p.name().endsWith("Id") && p.name().length() > 2
                            && other.simple().equals(Character.toUpperCase(p.name().charAt(0))
                                + p.name().substring(1, p.name().length() - 2))
                            && env.getTypeUtils().isSameType(boxed(p.type()), boxed(other.id().type()))) {
                            found.add(new Path(p.name().substring(0, p.name().length() - 2), other, p, other.id(), true));
                        }
                    }
                    if (other != e) {
                        Optional<Prop> back = other.prop(decapitalize(e.simple()) + "Id");
                        if (back.isPresent() && env.getTypeUtils().isSameType(boxed(back.get().type()), boxed(e.id().type()))) {
                            found.add(new Path(lowerCamel(bare(other.table())), other, e.id(), back.get(), false));
                        }
                    }
                }
            }
            add(out, blocked, found);
            List<Path> paths = List.copyOf(out.values());
            if (paths.stream().anyMatch(path -> path.target().tenant() != null)) {
                relatedTenants = true;
            }
            return paths;
        }

        /** Adds what one source found; a name it finds twice for different relations gets no path. */
        private static void add(Map<String, Path> out, Set<String> blocked, List<Path> found) {
            Map<String, Path> mine = new LinkedHashMap<>();
            Set<String> twice = new java.util.HashSet<>();
            for (Path path : found) {
                Path prior = mine.putIfAbsent(path.name(), path);
                if (prior != null && !prior.same(path)) {
                    twice.add(path.name());
                }
            }
            for (Path path : mine.values()) {
                if (!twice.contains(path.name()) && !blocked.contains(path.name()) && !out.containsKey(path.name())) {
                    out.put(path.name(), path);
                }
            }
            blocked.addAll(twice);
        }

        /** select(), with the tenant for joined tables and the shapes into(...) loads. */
        void select(List<Path> paths) {
            String t = entityType();
            String tenant = tenant()
                ? "() -> {\n"
                    + "            String tenant = tenants.scope();\n"
                    + "            return tenant == null ? null : tenant(tenant);\n"
                    + "        }"
                : "null";
            String scope = usesTenants() ? "tenants::scope" : "null";
            String shapes = shapeLoaders.isEmpty() ? "null" : "this::shape";
            String args = scope.equals("null") && shapes.equals("null") ? tenant : tenant + ", " + scope + ", " + shapes;
            methods.add(method("dev.blackmarlin.data.Select<" + t + "> select()",
                "        return new dev.blackmarlin.data.Select<>(db, TABLE, " + args + ");\n"));
            if (!shapeLoaders.isEmpty()) {
                StringBuilder body = new StringBuilder();
                List<String> names = new ArrayList<>();
                shapeLoaders.forEach((shape, loader) -> {
                    body.append("        if (shape == ").append(shape).append(".class) {\n")
                        .append("            return ").append(loader).append("(rows);\n")
                        .append("        }\n");
                    names.add(MarlinProcessor.simple(shape));
                });
                body.append("        throw new IllegalArgumentException(shape.getSimpleName() + \" isn't a result shape of ")
                    .append(MarlinProcessor.simple(repoName)).append(". Load one of: ").append(String.join(", ", names))
                    .append(", or declare the record in ").append(MarlinProcessor.simple(repoName)).append(".\");\n");
                methods.add("    /** The rows as the result shape select().into(...) names. */\n"
                    + "    private java.util.List<?> shape(Class<?> shape, java.util.List<" + t + "> rows) {\n" + body + "    }\n");
            }
            projections();
            updates();
        }

        /** update(): an Update through select(), with the columns it keeps current as update(entity) does. */
        private void updates() {
            String actor = e.updatedBy() == null ? "null" : "() -> dev.blackmarlin.data.Sql.typed(" + actor(e.updatedBy(), "null")
                + ", " + q(e.updatedBy().codec().sqlType()) + ")";
            methods.add(method("dev.blackmarlin.data.Update<" + entityType() + "> update()",
                "        return new dev.blackmarlin.data.Update<>(select(), new dev.blackmarlin.data.Update.Audit("
                    + (e.version() == null ? "null" : q(e.version().column())) + ", "
                    + (e.updatedAt() == null ? "null" : q(e.updatedAt().column())) + ",\n            "
                    + (e.updatedBy() == null ? "null" : q(e.updatedBy().column())) + ", " + actor + "));\n"));
        }

        /**
         * select(Class): a Projection into a record declared in the repository that isn't a result
         * shape, read by a row mapper written here. Components named as the entity's read its
         * columns; any other record needs columns(...).
         */
        private void projections() {
            String t = entityType();
            String repoSimple = MarlinProcessor.simple(repoName);
            StringBuilder body = new StringBuilder();
            for (Element member : repo.getEnclosedElements()) {
                if (member.getKind() != ElementKind.RECORD || !(member instanceof TypeElement record) || has(record, D + "Table")
                    || record.getRecordComponents().isEmpty()) {
                    continue;
                }
                String type = record.getQualifiedName().toString();
                String simple = record.getSimpleName().toString();
                body.append("        if (type == ").append(type).append(".class) {\n");
                if (shapeOf(record.asType()) != null) {
                    body.append("            throw new IllegalArgumentException(").append(q(Projections.shape(simple, repoSimple)))
                        .append(");\n        }\n");
                    continue;
                }
                List<Column> columns = new ArrayList<>();
                String[] why = new String[1];
                for (RecordComponentElement c : record.getRecordComponents()) {
                    String label = ColumnRules.of(env, c).column(c.getSimpleName().toString());
                    if (has(c, D + "Encrypt")) {
                        why[0] = simple + "." + c.getSimpleName() + " is @Encrypt, but only entities decrypt their columns."
                            + " Leave it out of " + simple + ".";
                        break;
                    }
                    Codec codec = codec(c.asType(), has(c, D + "Json"), simple + "." + c.getSimpleName(), c,
                        (element, message) -> why[0] = message);
                    if (codec == null) {
                        break;
                    }
                    columns.add(new Column(label, codec));
                }
                if (why[0] != null) {
                    body.append("            throw new IllegalArgumentException(").append(q(why[0])).append(");\n        }\n");
                    continue;
                }
                mappers.putIfAbsent(type, mapper("map" + simple, type, columns));
                String unmatched = Projections.unmatched(record, e.type(), env.getTypeUtils());
                List<String> names = record.getRecordComponents().stream().map(c -> c.getSimpleName().toString()).toList();
                String own = unmatched != null ? "null" : "java.util.List.of(" + String.join(", ",
                    names.stream().map(n -> q(e.prop(n).orElseThrow().column())).toList()) + ")";
                body.append("            return new dev.blackmarlin.data.Projection.Shape<>(").append(q(simple))
                    .append(", java.util.List.of(").append(String.join(", ", names.stream().map(RepositoryGenerator::q).toList()))
                    .append("),\n                java.util.List.of(")
                    .append(String.join(", ", columns.stream().map(c -> q(c.label())).toList())).append("), ").append(own)
                    .append(",\n                ").append(unmatched == null ? "null" : q(unmatched))
                    .append(", row -> type.cast(map").append(simple).append("(row)));\n        }\n");
            }
            body.append("        throw new IllegalArgumentException(type.getSimpleName() + ")
                .append(q(Projections.undeclared("", repoSimple))).append(");\n");
            methods.add(method("<P extends java.lang.Record> dev.blackmarlin.data.Projection<" + t + ", P> select(Class<P> type)",
                "        return new dev.blackmarlin.data.Projection<>(select(), projection(type));\n"));
            methods.add("    /** The record select(Class) reads into, as " + repoSimple + " declares it. */\n"
                + "    private <P> dev.blackmarlin.data.Projection.Shape<P> projection(Class<P> type) {\n" + body + "    }\n");
        }

        /** The statements written from here on belong to {@code method}. */
        void begin(String method) {
            owners.clear();
            owners.push(method);
        }

        void end(ExecutableElement m, String kind) {
            String name = m.getSimpleName().toString();
            String params = String.join(", ", m.getParameters().stream()
                .map(p -> shortType(p.asType().toString()) + " " + p.getSimpleName()).toList());
            // In the order they run: the method's own statement, then the result shape's loaders.
            Set<String> loaded = new java.util.HashSet<>();
            uses.forEach((owner, keys) -> {
                if (owner.startsWith("#shape ")) {
                    loaded.addAll(keys);
                }
            });
            List<String> statements = new ArrayList<>(uses.getOrDefault(name, Set.of()));
            statements.sort(java.util.Comparator.comparing(loaded::contains));
            described.add(new DataCatalog.Method(name, shortType(m.getReturnType().toString()) + " " + name + "(" + params + ")",
                kind, statements));
            owners.clear();
        }

        DataCatalog.Repository describe(String simple, boolean soft) {
            List<DataCatalog.Statement> statements = new ArrayList<>();
            constants.forEach((k, v) -> {
                if (!k.equals("SORTABLE_MARKER")) {
                    statements.add(new DataCatalog.Statement(k, v));
                }
            });
            return new DataCatalog.Repository(simple, repoName, e.qualified(), soft, statements,
                List.copyOf(uses.getOrDefault(BUILT_IN, Set.of())), described);
        }

        private record Column(String label, Codec codec) {
        }

        private String mapper(String name, String type, List<Column> columns) {
            StringBuilder s = new StringBuilder();
            s.append("    /** Reads one row into a ").append(MarlinProcessor.simple(type)).append(". */\n");
            s.append("    static ").append(type).append(' ').append(name)
                .append("(java.sql.ResultSet row) throws java.sql.SQLException {\n");
            s.append("        return new ").append(type).append("(\n");
            List<String> reads = columns.stream().map(c -> "            " + c.codec().read(q(c.label()))).toList();
            s.append(String.join(",\n", reads)).append(");\n");
            s.append("    }\n");
            return s.toString();
        }

        private String constant(String name, String sql) {
            String key = name;
            for (int i = 2; constants.containsKey(key) && !constants.get(key).equals(sql); i++) {
                key = name + "_" + i;
            }
            constants.put(key, sql);
            for (String owner : owners) {
                uses.computeIfAbsent(owner, o -> new java.util.LinkedHashSet<>()).add(key);
            }
            return key;
        }

        private List<String> names() {
            return e.props().stream().map(Prop::name).toList();
        }

        private boolean tenant() {
            return e.tenant() != null;
        }

        boolean usesTenants() {
            return tenant() || relatedTenants;
        }

        private String tenantColumn() {
            return e.tenant().column();
        }

        private boolean soft() {
            return e.deletedAt() != null;
        }

        /**
         * The where clause: the condition, the tenant when filtered, and for soft-deleted entities
         * only live rows.
         */
        private String where(String condition, boolean filtered) {
            return where(condition, filtered, soft() ? " is null" : null);
        }

        /** As {@link #where(String, boolean)}, with {@code deleted} the test on the @DeletedAt column, or null for none. */
        private String where(String condition, boolean filtered, String deleted) {
            List<String> parts = new ArrayList<>();
            if (!condition.isBlank()) {
                parts.add(condition.toLowerCase(Locale.ROOT).contains(" or ") ? "(" + condition + ")" : condition);
            }
            if (filtered) {
                parts.add(tenantColumn() + " = ?");
            }
            if (deleted != null) {
                parts.add(e.deletedAt().column() + deleted);
            }
            return parts.isEmpty() ? "" : " where " + String.join(" and ", parts);
        }

        /** Deletes the rows matching {@code condition}: for soft-deleted entities, marks them deleted. */
        private String delete(String condition, boolean filtered) {
            return soft()
                ? "update " + e.table() + " set " + e.deletedAt().column() + " = now()" + where(condition, filtered)
                : "delete from " + e.table() + where(condition, filtered);
        }

        /** For tenant-scoped entities, the line that reads the current tenant (null across tenants). */
        private String prelude() {
            return tenant() ? "        String tenant = tenants.scope();\n" : "";
        }

        /**
         * The SQL constant for a statement: for tenant-scoped entities, the filtered one, or the
         * {@code _ACROSS_TENANTS} one inside {@code tenants.acrossTenants}.
         */
        private String sql(String name, java.util.function.Function<Boolean, String> sql) {
            if (!tenant()) {
                return constant(name, sql.apply(false));
            }
            String filtered = constant(name, sql.apply(true));
            String across = constant(filtered + "_ACROSS_TENANTS", sql.apply(false));
            return "(tenant == null ? " + across + " : " + filtered + ")";
        }

        /** The parameters as trailing arguments, with the tenant last when filtered. */
        private String args(List<String> params) {
            if (tenant()) {
                return ", " + array(params);
            }
            return params.isEmpty() ? "" : ", " + String.join(", ", params);
        }

        /** For an audited write, the parameters with who and which request after them; otherwise as {@link #args}. */
        private String writeArgs(List<String> params) {
            return audit == null ? args(params) : ", dev.blackmarlin.data.Repositories.audited(" + array(params) + ")";
        }

        /** An array of parameters, with who and which request after them for an audited write. */
        private String writeArray(String values) {
            return audit == null ? values : "dev.blackmarlin.data.Repositories.audited(" + values + ")";
        }

        /**
         * The call that runs a delete, soft delete or restore and gives how many rows it changed:
         * for an audited entity, the statement that also writes an entry per row.
         */
        private String changeRows(String name, java.util.function.Function<Boolean, String> sql, String action, List<String> params) {
            if (audit == null) {
                return "db.update(" + sql(name, sql) + args(params) + ")";
            }
            return "db.queryOne(" + sql(name, f -> audit.rows(sql.apply(f), action)) + ", row -> row.getLong(1)" + writeArgs(params)
                + ").orElseThrow()";
        }

        /** The parameters as one array, with the tenant last when filtered. */
        private String array(List<String> params) {
            StringBuilder s = new StringBuilder(tenant() ? "params(tenant" : "new Object[] {");
            for (int i = 0; i < params.size(); i++) {
                s.append(tenant() || i > 0 ? ", " : "").append(params.get(i));
            }
            return s.append(tenant() ? ")" : "}").toString();
        }

        private String select(String columns) {
            return "select " + columns + " from " + e.table();
        }

        private String entityType() {
            return e.qualified();
        }

        private String idType() {
            return boxed(e.id().type()).toString();
        }

        private String mapRef() {
            return implSimple + "::map";
        }

        // -------------------------------------------------------------- CrudRepository

        private void crud() {
            String cols = e.columns();
            String id = e.id().column();
            String t = entityType();
            String entityName = q(e.simple());

            List<String> byId = List.of("id");
            methods.add(method("java.util.Optional<" + t + "> findById(" + idType() + " id)", prelude()
                + "        return db.queryOne(" + sql("FIND_BY_ID", f -> select(cols) + where(id + " = ?", f)) + ", " + mapRef()
                + args(byId) + ");\n"));
            methods.add(method(t + " getById(" + idType() + " id)",
                "        return findById(id).orElseThrow(() -> dev.blackmarlin.data.Repositories.notFound(" + entityName + ", id));\n"));
            methods.add(method("java.util.List<" + t + "> findAllById(java.util.List<" + idType() + "> ids)", prelude()
                + "        return db.query(" + sql("FIND_ALL_BY_ID", f -> select(cols) + where(id + " = any(?)", f) + " order by " + id)
                + ", " + mapRef() + args(List.of("dev.blackmarlin.data.Sql.array(" + q(e.id().codec().sqlType()) + ", ids)")) + ");\n"));
            methods.add(method("java.util.List<" + t + "> findAll()", prelude()
                + "        return db.query(" + sql("FIND_ALL", f -> select(cols) + where("", f) + " order by " + id) + ", "
                + mapRef() + args(List.of()) + ");\n"));
            String sortable = sortable();
            String all = sql("FIND_ALL_UNORDERED", f -> select(cols) + where("", f));
            methods.add(method("java.util.List<" + t + "> findAll(dev.blackmarlin.data.Sort sort)", prelude()
                + "        return db.query(" + all + " + " + orderBy("sort") + ", " + mapRef() + args(List.of()) + ");\n"));
            methods.add(method("dev.blackmarlin.data.Page<" + t + "> findAll(dev.blackmarlin.data.PageRequest page)", prelude()
                + "        java.util.List<" + t + "> items = db.query(" + all + " + " + orderBy("page.sort()")
                + " + \" limit ? offset ?\",\n            " + mapRef() + ", dev.blackmarlin.data.Repositories.withPage("
                + array(List.of()) + ", page));\n"
                + "        return new dev.blackmarlin.data.Page<>(items, page.page(), page.size(), count());\n"));
            methods.add(method("long count()", prelude()
                + "        return db.queryOne(" + sql("COUNT", f -> "select count(*) from " + e.table() + where("", f))
                + ", row -> row.getLong(1)" + args(List.of()) + ").orElseThrow();\n"));
            methods.add(method("boolean existsById(" + idType() + " id)", prelude()
                + "        return db.queryOne(" + sql("EXISTS_BY_ID", f -> "select exists(select 1 from " + e.table()
                + where(id + " = ?", f) + ")") + ", row -> row.getBoolean(1)" + args(byId) + ").orElseThrow();\n"));
            methods.add(method("boolean deleteById(" + idType() + " id)", prelude()
                + "        return " + changeRows("DELETE_BY_ID", f -> delete(id + " = ?", f), "delete", byId) + " > 0;\n"));
            if (softRepo) {
                methods.add(method("boolean restoreById(" + idType() + " id)", prelude()
                    + "        return " + changeRows("RESTORE_BY_ID", f -> "update " + e.table() + " set " + e.deletedAt().column()
                    + " = null" + where(id + " = ?", f, " is not null"), "restore", byId) + " > 0;\n"));
                methods.add(method("boolean purgeById(" + idType() + " id)", prelude()
                    + "        return " + changeRows("PURGE_BY_ID", f -> "delete from " + e.table() + where(id + " = ?", f, null),
                    "delete", byId) + " > 0;\n"));
            }
            insert();
            update();
            upsert();
            constants.put("SORTABLE_MARKER", sortable);
        }

        private String orderBy(String sortExpr) {
            return "dev.blackmarlin.data.Repositories.orderBy(" + sortExpr + ", SORTABLE, " + q(e.id().column()) + ", "
                + q(e.simple()) + ")";
        }

        private String sortable() {
            List<String> entries = new ArrayList<>();
            for (Prop p : e.props()) {
                if (p.codec().sqlType() != null) {
                    entries.add("java.util.Map.entry(" + q(p.name()) + ", " + q(p.column()) + ")");
                }
            }
            return String.join(",\n        ", entries);
        }

        /** The columns written on insert, in order, and their value placeholders. */
        private List<Prop> insertProps(boolean withId) {
            // @Column(insertable = false): a default or a trigger fills it.
            return e.props().stream().filter(p -> !p.updatedAt() && (withId || !p.id()) && p.rules().insertable()).toList();
        }

        /** Searchable @Encrypt components, whose blind index columns are written after the others. */
        private List<Prop> indexed() {
            return e.props().stream().filter(p -> p.index() != null).toList();
        }

        private String insertSql(boolean withId) {
            List<Prop> props = insertProps(withId);
            List<String> columns = new ArrayList<>(props.stream().map(Prop::column).toList());
            if (e.updatedAt() != null) {
                columns.add(e.updatedAt().column());
            }
            indexed().forEach(p -> columns.add(p.index()));
            return "insert into " + e.table() + " (" + String.join(", ", columns) + ")";
        }

        /** The @CreatedAt component, if the entity has one. */
        private Prop createdAt() {
            return e.props().stream().filter(Prop::createdAt).findFirst().orElse(null);
        }

        /**
         * One row's values. A @CreatedAt column is {@code now()} unless {@code created} (the row
         * brings its own time): binding a null there for {@code coalesce(?, now())} made every
         * insert slower than hand-written SQL in benchmarks/data (ADR 0046 phase 4).
         */
        private String valuesRow(boolean withId, boolean created) {
            List<String> values = new ArrayList<>();
            for (Prop p : insertProps(withId)) {
                values.add(p.createdAt() && !created ? "now()" : "?");
            }
            if (e.updatedAt() != null) {
                values.add("now()");
            }
            indexed().forEach(p -> values.add("?"));
            return "(" + String.join(", ", values) + ")";
        }

        /** The blind index parameter of a searchable @Encrypt component's value. */
        private static String indexOf(Prop p, String value) {
            return p.codec().write(value).replace("dev.blackmarlin.data.Sql.encrypt(", "dev.blackmarlin.data.Sql.index(");
        }

        private String valueOf(Prop p, String var) {
            if (p.id() && e.uuidId()) {
                return "(" + p.accessor(var) + " == null ? dev.blackmarlin.data.Ids.uuidV7() : " + p.accessor(var) + ")";
            }
            if (p.tenant()) {
                return "tenantFor(" + p.accessor(var) + ")";
            }
            if (p.actor()) {
                return typed(p, p.codec().write(actor(p, p.accessor(var))));
            }
            return typed(p, p.codec().write(p.accessor(var)));
        }

        /**
         * {@code written} with its Postgres type for when it's null: a null without one makes the
         * driver describe the statement, and every later run of it then costs an extra round trip.
         * Primitives are never null; JSON, arrays and encrypted values are Sql values Db types itself.
         */
        private String typed(Prop p, String written) {
            // @CreatedAt is only sent when the row has one (insertValues).
            if (p.type().getKind().isPrimitive() || p.createdAt() || written.startsWith("dev.blackmarlin.data.Sql.")) {
                return written;
            }
            String type = p.type().getKind() == TypeKind.ARRAY ? "bytea" : p.codec().sqlType();
            return type == null ? written : "dev.blackmarlin.data.Sql.typed(" + written + ", " + q(type) + ")";
        }

        /** Who made the change, for a @CreatedBy or @UpdatedBy column: the principal, else {@code given}. */
        private String actor(Prop p, String given) {
            String parse = switch (p.type().toString()) {
                case "java.util.UUID" -> "java.util.UUID::fromString";
                case "java.lang.Long" -> "Long::valueOf";
                default -> "subject -> subject";
            };
            return "dev.blackmarlin.data.Repositories.actor(" + given + ", " + parse + ", " + q(e.simple() + "." + p.name()) + ")";
        }

        /** An insert with RETURNING, with its audit entries when the entity is audited. */
        private String logged(String insert) {
            return audit == null ? insert : audit.insert(insert, e.columns());
        }

        /** An upsert with RETURNING, with its audit entry when the entity is audited. */
        private String upserted(String upsert) {
            return audit == null ? upsert : audit.upsert(upsert, e.columns());
        }

        private void insert() {
            String t = entityType();
            String returning = " returning " + e.columns();
            Prop created = createdAt();
            String withId = constant("INSERT", logged(insertSql(true) + " values " + valuesRow(true, false) + returning));
            if (created != null) {
                // The row's own creation time, such as when importing: bound instead of now().
                withId = "(created ? " + constant("INSERT_CREATED_AT", logged(insertSql(true) + " values " + valuesRow(true, true)
                    + returning)) + " : " + withId + ")";
            }
            String createdLine = created == null ? "" : "        boolean created = " + created.accessor("entity") + " != null;\n";
            StringBuilder values = new StringBuilder();
            values.append("    /** The insert parameters of one row. */\n");
            values.append("    private Object[] insertValues(").append(t).append(" row, boolean withId) {\n");
            int columns = insertProps(true).size() + indexed().size();
            boolean optional = insertProps(true).stream().anyMatch(p -> (p.id() && e.generatedId()) || p.createdAt());
            values.append("        Object[] values = new Object[").append(columns).append("];\n");
            values.append("        int at = 0;\n");
            for (Prop p : insertProps(true)) {
                if (p.id() && e.generatedId()) {
                    values.append("        if (withId) {\n            values[at++] = ").append(valueOf(p, "row")).append(";\n        }\n");
                } else if (p.createdAt()) {
                    values.append("        if (").append(p.accessor("row")).append(" != null) {\n            values[at++] = ")
                        .append(valueOf(p, "row")).append(";\n        }\n");
                } else {
                    values.append("        values[at++] = ").append(valueOf(p, "row")).append(";\n");
                }
            }
            for (Prop p : indexed()) {
                values.append("        values[at++] = ").append(indexOf(p, "row." + p.name() + "()")).append(";\n");
            }
            // A generated id or a missing creation time leaves the last places unused.
            values.append(optional ? "        return at == values.length ? values : java.util.Arrays.copyOf(values, at);\n    }\n"
                : "        return values;\n    }\n");
            methods.add(values.toString());

            String body;
            if (e.generatedId()) {
                String generated = constant("INSERT_GENERATED_ID", logged(insertSql(false) + " values " + valuesRow(false, false)
                    + returning));
                if (created != null) {
                    generated = "(created ? " + constant("INSERT_GENERATED_ID_CREATED_AT", logged(insertSql(false) + " values "
                        + valuesRow(false, true) + returning)) + " : " + generated + ")";
                }
                body = createdLine + "        boolean withId = " + e.id().accessor("entity") + " != null;\n"
                    + "        try {\n"
                    + "            return db.queryOne(withId ? " + withId + " : " + generated + ", " + mapRef()
                    + ", " + writeArray("insertValues(entity, withId)") + ").orElseThrow();\n";
            } else {
                body = createdLine + "        try {\n"
                    + "            return db.queryOne(" + withId + ", " + mapRef() + ", " + writeArray("insertValues(entity, true)")
                    + ").orElseThrow();\n";
            }
            body += "        } catch (dev.blackmarlin.data.DataException e) {\n"
                + "            throw dev.blackmarlin.data.Repositories.translate(e, " + q(e.simple()) + uniqueArg() + ");\n"
                + "        }\n";
            methods.add(method(t + " insert(" + t + " entity)", body));

            String columnsPerRow = Integer.toString(insertProps(true).size() + indexed().size());
            StringBuilder all = new StringBuilder();
            all.append("        if (entities.isEmpty()) {\n            return java.util.List.of();\n        }\n");
            if (e.generatedId()) {
                all.append("        long given = entities.stream().filter(r -> ").append(e.id().accessor("r")).append(" != null).count();\n");
                all.append("        if (given != 0 && given != entities.size()) {\n");
                all.append("            throw new IllegalArgumentException(\"insertAll needs every ").append(e.simple())
                    .append(" with an id, or none: the database generates missing ones.\");\n");
                all.append("        }\n");
                all.append("        boolean withId = given > 0;\n");
            } else {
                all.append("        boolean withId = true;\n");
            }
            all.append("        int perStatement = dev.blackmarlin.data.Repositories.rowsPerInsert(").append(columnsPerRow).append(");\n");
            all.append("        java.util.List<").append(t).append("> out = new java.util.ArrayList<>(entities.size());\n");
            all.append("        for (int from = 0; from < entities.size(); from += perStatement) {\n");
            all.append("            java.util.List<").append(t).append("> chunk = entities.subList(from, Math.min(entities.size(), from + perStatement));\n");
            all.append("            java.util.List<Object[]> rows = chunk.stream().map(r -> insertValues(r, withId)).toList();\n");
            if (created == null) {
                all.append("            String sql = dev.blackmarlin.data.Repositories.multiRowInsert(withId ? ").append(q(insertSql(true)))
                    .append(" : ").append(q(insertSql(false))).append(",\n                withId ? ").append(q(valuesRow(true, false)))
                    .append(" : ").append(q(valuesRow(false, false))).append(", chunk.size(), ").append(q(returning.strip())).append(");\n");
            } else {
                // Rows that bring their own creation time bind it; the others get now().
                all.append("            java.util.List<String> rowSql = chunk.stream().map(r -> ").append(created.accessor("r"))
                    .append(" != null\n                ? (withId ? ").append(q(valuesRow(true, true))).append(" : ").append(q(valuesRow(false, true)))
                    .append(")\n                : (withId ? ").append(q(valuesRow(true, false))).append(" : ").append(q(valuesRow(false, false)))
                    .append(")).toList();\n");
                all.append("            String sql = dev.blackmarlin.data.Repositories.multiRowInsert(withId ? ").append(q(insertSql(true)))
                    .append(" : ").append(q(insertSql(false))).append(", rowSql, ").append(q(returning.strip())).append(");\n");
            }
            if (audit != null) {
                all.append("            sql = \"with marlin_changed as (\" + sql + \")\" + ")
                    .append(constant("AUDIT_INSERTED", audit.insertLog(e.columns()))).append(";\n");
            }
            all.append("            try {\n");
            all.append("                out.addAll(db.query(sql, ").append(mapRef())
                .append(", ").append(writeArray("dev.blackmarlin.data.Repositories.flatten(rows)")).append("));\n");
            all.append("            } catch (dev.blackmarlin.data.DataException e) {\n");
            all.append("                throw dev.blackmarlin.data.Repositories.translate(e, ").append(q(e.simple())).append(uniqueArg()).append(");\n");
            all.append("            }\n");
            all.append("        }\n");
            all.append("        return out;\n");
            String allBody = all.toString();
            if (!e.generatedId()) {
                allBody = allBody.replace("withId ? " + q(insertSql(true)) + " : " + q(insertSql(false)), q(insertSql(true)))
                    .replace("(withId ? " + q(valuesRow(true, true)) + " : " + q(valuesRow(false, true)) + ")", q(valuesRow(true, true)))
                    .replace("(withId ? " + q(valuesRow(true, false)) + " : " + q(valuesRow(false, false)) + ")", q(valuesRow(true, false)))
                    .replace("withId ? " + q(valuesRow(true, false)) + " : " + q(valuesRow(false, false)), q(valuesRow(true, false)));
            }
            methods.add(method("java.util.List<" + t + "> insertAll(java.util.List<" + t + "> entities)", allBody));
        }

        /**
         * The columns {@code update} sets from the record: not the id, tenant, version, audit
         * columns or deletion time.
         */
        private List<Prop> updatedProps() {
            return e.props().stream().filter(p -> !p.id() && !p.tenant() && !p.createdAt() && !p.version() && !p.updatedAt()
                && !p.actor() && !p.deletedAt() && p.rules().updatable()).toList();
        }

        /**
         * The SET clauses of {@code update} ({@code prefix} null, with parameters) or of
         * {@code upsert} (values from {@code prefix}, {@code excluded.}). An upsert also writes
         * the deletion time, so upserting a deleted row's id makes it live again.
         */
        private List<String> setClauses(String prefix) {
            List<String> sets = new ArrayList<>();
            for (Prop p : updatedProps()) {
                sets.add(p.column() + " = " + (prefix == null ? "?" : prefix + p.column()));
            }
            for (Prop p : indexed()) {
                sets.add(p.index() + " = " + (prefix == null ? "?" : prefix + p.index()));
            }
            if (e.updatedBy() != null) {
                sets.add(e.updatedBy().column() + " = " + (prefix == null ? "?" : prefix + e.updatedBy().column()));
            }
            if (prefix != null && e.deletedAt() != null) {
                sets.add(e.deletedAt().column() + " = " + prefix + e.deletedAt().column());
            }
            if (e.updatedAt() != null) {
                sets.add(e.updatedAt().column() + " = now()");
            }
            if (e.version() != null) {
                sets.add(e.version().column() + " = " + (prefix == null ? "" : "existing.") + e.version().column() + " + 1");
            }
            return sets;
        }

        private void update() {
            String t = entityType();
            List<String> params = new ArrayList<>();
            for (Prop p : updatedProps()) {
                params.add(typed(p, p.codec().write(p.accessor("entity"))));
            }
            for (Prop p : indexed()) {
                params.add(indexOf(p, p.accessor("entity")));
            }
            if (e.updatedBy() != null) {
                params.add(valueOf(e.updatedBy(), "entity"));
            }
            params.add(e.id().accessor("entity"));
            String condition = e.id().column() + " = ?";
            if (e.version() != null) {
                condition += " and " + e.version().column() + " = ?";
                params.add(e.version().accessor("entity"));
            }
            String finalCondition = condition;
            String sets = String.join(", ", setClauses(null));
            String statement = sql("UPDATE", f -> audit != null ? audit.update(sets, where(finalCondition, f), e.columns())
                : "update " + e.table() + " set " + sets + where(finalCondition, f) + " returning " + e.columns());
            methods.add(method(t + " update(" + t + " entity)", prelude() + "        try {\n"
                + "            return updated(db.queryOne(" + statement + ", " + mapRef() + writeArgs(params) + "), entity);\n"
                + "        } catch (dev.blackmarlin.data.DataException e) {\n"
                + "            throw dev.blackmarlin.data.Repositories.translate(e, " + q(e.simple()) + uniqueArg() + ");\n"
                + "        }\n"));
            StringBuilder updated = new StringBuilder();
            updated.append("    /** The updated row, or why there was none. */\n");
            updated.append("    private ").append(t).append(" updated(java.util.Optional<").append(t).append("> row, ").append(t)
                .append(" entity) {\n");
            updated.append("        if (row.isPresent()) {\n            return row.get();\n        }\n");
            if (e.version() != null) {
                updated.append("        if (existsById(").append(e.id().accessor("entity")).append(")) {\n");
                updated.append("            throw dev.blackmarlin.data.Repositories.stale(").append(q(e.simple())).append(", ")
                    .append(e.id().accessor("entity")).append(", ").append(e.version().accessor("entity")).append(");\n");
                updated.append("        }\n");
            }
            updated.append("        throw dev.blackmarlin.data.Repositories.notFound(").append(q(e.simple())).append(", ")
                .append(e.id().accessor("entity")).append(");\n");
            updated.append("    }\n");
            methods.add(updated.toString());
        }

        private void upsert() {
            String t = entityType();
            String guard = tenant() ? " where existing." + tenantColumn() + " = excluded." + tenantColumn() : "";
            String head = insertSql(true).replaceFirst("^insert into " + Pattern.quote(e.table()) + " ",
                Matcher.quoteReplacement("insert into " + e.table() + " as existing "));
            String tail = " on conflict (" + e.id().column() + ") do update set " + String.join(", ", setClauses("excluded."))
                + guard + " returning " + e.columns();
            String sql = constant("UPSERT", upserted(head + " values " + valuesRow(true, false) + tail));
            Prop created = createdAt();
            if (created != null) {
                sql = "(" + created.accessor("entity") + " != null ? " + constant("UPSERT_CREATED_AT", upserted(head + " values "
                    + valuesRow(true, true) + tail)) + " : " + sql + ")";
            }
            boolean locked = audit != null && audit.advanced();
            // An advanced entry reads the row before the upsert, so the row is locked first.
            String values = locked ? writeArray("dev.blackmarlin.data.Repositories.prepend(" + e.id().accessor("entity")
                + ", insertValues(entity, true))") : writeArray("insertValues(entity, true)");
            StringBuilder body = new StringBuilder();
            if (e.generatedId()) {
                body.append("        if (").append(e.id().accessor("entity")).append(" == null) {\n");
                body.append("            return insert(entity);\n        }\n");
            }
            body.append("        try {\n");
            String indent = "            ";
            if (locked) {
                body.append("            // The audit entry holds the row's values before the upsert, so the row is locked first.\n");
                body.append("            return db.inTransaction(tx -> {\n");
                body.append("                db.queryOne(").append(constant("LOCK_BY_ID", audit.lock())).append(", row -> 1, ")
                    .append(e.id().accessor("entity")).append(");\n");
                indent = "                ";
            }
            body.append(indent).append("return db.queryOne(").append(sql).append(", ").append(mapRef())
                .append(", ").append(values).append(").orElseThrow(() -> dev.blackmarlin.core.http.HttpStatusException.conflict(\n");
            body.append(indent).append("    \"Another ").append(Indexes.words(e.simple())).append(" already has this ID.\"));\n");
            if (locked) {
                body.append("            });\n");
            }
            body.append("        } catch (dev.blackmarlin.data.DataException e) {\n");
            body.append("            throw dev.blackmarlin.data.Repositories.translate(e, ").append(q(e.simple())).append(uniqueArg()).append(");\n");
            body.append("        }\n");
            methods.add(method(t + " upsert(" + t + " entity)", body.toString()));
        }

        private String method(String signature, String body) {
            return "    @Override\n    public " + signature + " {\n" + body + "    }\n";
        }

        private String method(ExecutableElement m, String body) {
            List<String> params = new ArrayList<>();
            for (VariableElement p : m.getParameters()) {
                params.add(p.asType() + " " + p.getSimpleName());
            }
            return "    @Override\n    public " + m.getReturnType() + " " + m.getSimpleName() + "(" + String.join(", ", params)
                + ") {\n" + body + "    }\n";
        }

        // -------------------------------------------------------------- results

        /**
         * How a method's result is shaped. {@code load}, when set, is the method that turns the
         * entity's rows into a result shape.
         */
        private record Shape(Kind kind, String element, String mapper, List<Prop> columns, String load) {

            /** {@code rows}, an expression for a list of entities, as the method returns it. */
            String list(String rows) {
                return load == null ? rows : load + "(" + rows + ")";
            }

            /** {@code row}, an expression for an optional entity, as the method returns it. */
            String optional(String row) {
                return load == null ? row : row + ".map(row -> " + load + "(java.util.List.of(row)).getFirst())";
            }
        }

        private enum Kind { LIST, OPTIONAL, PAGE, SCALAR }

        /**
         * The entity, or a record of some of its properties, as a method returns it; null after
         * reporting a return type that doesn't fit.
         */
        private Shape entityShape(ExecutableElement m, BiConsumer<Element, String> fail) {
            TypeMirror returned = m.getReturnType();
            String name = m.getSimpleName().toString();
            String wrapper = returned instanceof DeclaredType d ? ((TypeElement) d.asElement()).getQualifiedName().toString() : "";
            Kind kind = switch (wrapper) {
                case "java.util.List" -> Kind.LIST;
                case "java.util.Optional" -> Kind.OPTIONAL;
                case PAGE -> Kind.PAGE;
                default -> null;
            };
            if (kind == null || ((DeclaredType) returned).getTypeArguments().size() != 1) {
                fail.accept(m, name + " returns " + returned + ". Return List<" + e.simple() + ">, Optional<" + e.simple()
                    + "> or Page<" + e.simple() + ">, or the same with a record of some of " + e.simple() + "'s components.");
                return null;
            }
            TypeMirror item = ((DeclaredType) returned).getTypeArguments().getFirst();
            String itemName = item.toString();
            if (itemName.equals(e.qualified())) {
                return new Shape(kind, itemName, implSimple + "::map", e.props(), null);
            }
            TypeElement shape = shapeOf(item);
            if (shape != null) {
                String load = rootLoader(shape, m, fail);
                return load == null ? null : new Shape(kind, itemName, implSimple + "::map", e.props(), load);
            }
            if (!(env.getTypeUtils().asElement(item) instanceof TypeElement record) || record.getKind() != ElementKind.RECORD) {
                fail.accept(m, name + " returns " + returned + ", but " + MarlinProcessor.simple(itemName) + " isn't "
                    + e.simple() + " or a record of its components.");
                return null;
            }
            List<Prop> columns = new ArrayList<>();
            for (RecordComponentElement c : record.getRecordComponents()) {
                Optional<Prop> prop = e.prop(c.getSimpleName().toString());
                if (prop.isEmpty() || !env.getTypeUtils().isSameType(prop.get().type(), c.asType())) {
                    fail.accept(m, name + " returns " + record.getSimpleName() + ", whose component " + c.getSimpleName()
                        + (prop.isEmpty() ? " isn't a component of " + e.simple() : " has a different type than in " + e.simple())
                        + ". Projections take " + e.simple() + "'s components by name and type; use @Query for other shapes.");
                    return null;
                }
                columns.add(prop.get());
            }
            String mapperName = "map" + record.getSimpleName();
            mappers.putIfAbsent(itemName, mapper(mapperName, itemName,
                columns.stream().map(p -> new Column(p.column(), p.codec())).toList()));
            return new Shape(kind, itemName, implSimple + "::" + mapperName, columns, null);
        }

        private String columnsOf(Shape shape) {
            return String.join(", ", shape.columns().stream().map(Prop::column).toList());
        }

        // -------------------------------------------------------------- result shapes

        /**
         * A relation path in the metamodel: rows of {@code target} whose {@code targetKey} equals
         * the root's {@code rootKey}. {@code single} when it follows a foreign key to the target's id.
         */
        private record Path(String name, Entity target, Prop rootKey, Prop targetKey, boolean single) {

            boolean same(Path other) {
                return target.table().equals(other.target.table()) && rootKey.column().equals(other.rootKey.column())
                    && targetKey.column().equals(other.targetKey.column());
            }
        }

        /**
         * One relation of a result shape: the rows of {@code target} whose {@code targetKey} is a root's
         * {@code rootKey}, or, through {@code joinTable}, the rows whose id its {@code joinTo} holds where
         * its {@code joinFrom} holds the root's id.
         */
        private record Relation(String name, Entity target, Prop rootKey, Prop targetKey, boolean many, String path,
                                String duplicate, String nested, String nestedRoot, String joinTable, String joinFrom,
                                String joinTo) {

            Relation(String name, Entity target, Prop rootKey, Prop targetKey, boolean many, String path, String duplicate,
                     String nested, String nestedRoot) {
                this(name, target, rootKey, targetKey, many, path, duplicate, nested, nestedRoot, null, null, null);
            }
        }

        /** The answer when a relation can't be resolved and nothing should be said: see SchemaCheck.quiet. */
        private static final Relation UNRESOLVED = new Relation(null, null, null, null, false, null, null, null, null);

        /**
         * A method that loads a result shape for rows read elsewhere, such as from {@code select()}:
         * {@code List<OrderDetails> details(List<Order> orders)} or {@code OrderDetails details(Order order)}.
         *
         * @return null when {@code m} doesn't take the entity, else whether it was written
         */
        Boolean loads(ExecutableElement m, BiConsumer<Element, String> fail) {
            if (m.getParameters().size() != 1) {
                return null;
            }
            VariableElement param = m.getParameters().getFirst();
            TypeMirror item = listItem(param.asType());
            boolean many = item != null && item.toString().equals(e.qualified());
            if (!many && !param.asType().toString().equals(e.qualified())) {
                return null;
            }
            String name = m.getSimpleName().toString();
            TypeMirror out = many ? listItem(m.getReturnType()) : m.getReturnType();
            TypeElement shape = out == null ? null : shapeOf(out);
            String example = e.simple() + "Details(" + e.simple() + " " + decapitalize(e.simple()) + ", ...)";
            if (shape == null) {
                fail.accept(m, name + " takes " + (many ? "a List of " + e.simple() + " rows" : "one " + e.simple())
                    + ", so it loads a result shape for them. Return " + (many ? "List<" + example + ">" : example)
                    + ": a record that starts with the " + e.simple() + ", followed by its related rows.");
                return false;
            }
            String load = rootLoader(shape, m, fail);
            if (load == null) {
                return false;
            }
            String p = param.getSimpleName().toString();
            methods.add(method(m, many ? "        return " + load + "(" + p + ");\n"
                : "        return " + load + "(java.util.List.of(" + p + ")).getFirst();\n"));
            return true;
        }

        /** The loader of a shape a method of this repository returns; it must be built around this entity. */
        private String rootLoader(TypeElement shape, ExecutableElement m, BiConsumer<Element, String> fail) {
            TypeMirror first = shape.getRecordComponents().getFirst().asType();
            if (!first.toString().equals(e.qualified())) {
                String other = MarlinProcessor.simple(first.toString());
                fail.accept(m, m.getSimpleName() + " returns " + shape.getSimpleName() + ", which is built around " + other
                    + " (its first component), but " + MarlinProcessor.simple(repoName) + " stores " + e.simple() + ". Start "
                    + shape.getSimpleName() + " with the " + e.simple() + ", or load it from the repository of " + other + ".");
                return null;
            }
            return loader(shape, e, fail);
        }

        /**
         * Writes the method that loads {@code shape} for a list of {@code root} rows, once: one query
         * per relation, however many rows. Null after reporting why the shape doesn't work.
         */
        private String loader(TypeElement shape, Entity root, BiConsumer<Element, String> fail) {
            String key = shape.getQualifiedName().toString();
            if (loaders.containsKey(key)) {
                // Its statements were written for an earlier method; they run for this one too.
                Set<String> loads = uses.getOrDefault("#shape " + key, Set.of());
                for (String owner : owners) {
                    uses.computeIfAbsent(owner, o -> new java.util.LinkedHashSet<>()).addAll(loads);
                }
                return loaders.get(key);
            }
            if (!resolving.add(key)) {
                fail.accept(shape, shape.getSimpleName() + " holds itself (through " + String.join(", ", resolving.stream()
                    .map(MarlinProcessor::simple).sorted().toList()) + "), so loading it would never end. Give each level its"
                    + " own record, such as EmployeeView(Employee employee, List<Employee> reports).");
                return null;
            }
            owners.push("#shape " + key);
            try {
                List<Relation> relations = new ArrayList<>();
                boolean ok = true;
                boolean unresolved = false;
                List<? extends RecordComponentElement> components = shape.getRecordComponents();
                for (RecordComponentElement c : components.subList(1, components.size())) {
                    Relation r = relation(shape, c, root, fail);
                    if (r == null) {
                        ok = false;
                    } else if (r == UNRESOLVED) {
                        unresolved = true;
                    } else {
                        relations.add(r);
                    }
                }
                if (!ok) {
                    loaders.put(key, null);
                    return null;
                }
                String name = "load" + shape.getSimpleName();
                for (int i = 2; loaders.containsValue(name); i++) {
                    name = "load" + shape.getSimpleName() + i;
                }
                loaders.put(key, name);
                methods.add(unresolved ? unresolvedLoader(name, shape, root) : writeLoader(name, shape, root, relations));
                if (root == e) {
                    shapeLoaders.put(key, name);
                    shapeRelations.addAll(relations);
                }
                return name;
            } finally {
                resolving.remove(key);
                owners.pop();
            }
        }

        /** How one component after the entity relates to it; null after reporting, or UNRESOLVED. */
        private Relation relation(TypeElement shape, RecordComponentElement c, Entity root, BiConsumer<Element, String> fail) {
            String where = shape.getSimpleName() + "." + c.getSimpleName();
            TypeMirror item = listItem(c.asType());
            boolean many = item != null;
            TypeMirror related = many ? item : c.asType();
            TypeElement nested = shapeOf(related);
            TypeElement table = nested != null ? tableRecord(nested.getRecordComponents().getFirst().asType()) : tableRecord(related);
            if (table == null) {
                fail.accept(c, where + " is " + (many ? "a List of " : "a ") + MarlinProcessor.simple(related.toString())
                    + ". After its entity, a result shape holds related @Table records: one (Customer customer), a List of"
                    + " them (List<OrderItem> items), or a record built around one of them (List<ItemLine> items). Read"
                    + " other values with a @Query.");
                return null;
            }
            Entity target = checkedEntity(table, repo, fail);
            if (target == null) {
                return null;
            }
            AnnotationMirror via = annotation(c, D + "Via");
            Relation r;
            if (via != null && !stringValue(via, "table").isEmpty()) {
                r = through(where, c, via, root, target, many, fail);
            } else if (via != null && (!stringValue(via, "from").isEmpty() || !stringValue(via, "to").isEmpty())) {
                fail.accept(c, where + " has @Via from or to, which name a join table's columns, but no table. Add table ="
                    + " \"...\" naming the join table, or name the column with @Via(\"...\").");
                return null;
            } else if (via != null && stringValue(via, "value").isEmpty()) {
                fail.accept(c, where + " has @Via without a column or a table. Name the column that links the tables,"
                    + " @Via(\"" + snake(root.simple()) + "_" + root.id().column() + "\"), or a join table for many-to-many,"
                    + " @Via(table = \"...\").");
                return null;
            } else if (via != null) {
                r = via(where, c, stringValue(via, "value"), root, target, many, fail);
            } else if (schema.drafting()) {
                // The migration being drafted may add the key, so what the snapshot lacks isn't an error yet.
                r = fromSchema(where, c, root, target, many, (e, m) -> { });
                if (r == null) {
                    draftForeignKey(where, c, root, target, many);
                    r = UNRESOLVED;
                }
            } else {
                r = fromSchema(where, c, root, target, many, fail);
            }
            if (r == null || r == UNRESOLVED) {
                return r;
            }
            if (target.tenant() != null) {
                relatedTenants = true;
            }
            if (nested == null) {
                return r;
            }
            String nestedLoad = loader(nested, target, fail);
            return nestedLoad == null ? null : new Relation(r.name(), target, r.rootKey(), r.targetKey(), many, r.path(),
                r.duplicate(), nestedLoad, nested.getRecordComponents().getFirst().getSimpleName().toString(), r.joinTable(),
                r.joinFrom(), r.joinTo());
        }

        /**
         * In a draft build, the foreign key for a relation the snapshot has none for, when the column
         * it would use is mapped: {@code customer_id} on the entity, or {@code order_id} on a list's rows.
         */
        private void draftForeignKey(String where, RecordComponentElement c, Entity root, Entity target, boolean many) {
            List<SchemaCheck.Link> forward = many ? List.of() : schema.links(root.table(), target.table());
            List<SchemaCheck.Link> reverse = schema.links(target.table(), root.table());
            if (forward == null || reverse == null || !forward.isEmpty() || !reverse.isEmpty()) {
                return;   // a key exists, so what's wrong is for the build to report
            }
            if (!many) {
                String column = snake(c.getSimpleName().toString()) + "_" + target.id().column();
                if (root.byColumn(column).isPresent()) {
                    schema.draftForeignKey(where, root.table(), column, target.table(), target.id().column(), false);
                }
                return;
            }
            String column = snake(root.simple()) + "_" + root.id().column();
            if (target.byColumn(column).isPresent()) {
                schema.draftForeignKey(where, target.table(), column, root.table(), root.id().column(), true);
            }
        }

        /**
         * Many-to-many through the join table {@code @Via(table = ...)} names: its column holding the
         * root's id and its column holding the target's, from {@code from} and {@code to} or the
         * snapshot's foreign keys.
         */
        private Relation through(String where, RecordComponentElement c, AnnotationMirror via, Entity root, Entity target,
                                 boolean many, BiConsumer<Element, String> fail) {
            String table = stringValue(via, "table");
            String from = stringValue(via, "from");
            String to = stringValue(via, "to");
            String targetName = target.simple();
            if (!stringValue(via, "value").isEmpty()) {
                fail.accept(c, where + " has @Via with both a column and a table. Name the column for a direct relation,"
                    + " or the join table for many-to-many: remove one.");
                return null;
            }
            if (!many) {
                fail.accept(c, where + " goes through the join table " + table + ", which links many " + targetName + " rows to"
                    + " each " + root.simple() + ". Make it List<" + targetName + ">.");
                return null;
            }
            String identifier = "[A-Za-z_][A-Za-z0-9_]*";
            if (!table.matches(identifier + "(\\." + identifier + ")?") || !from.isEmpty() && !from.matches(identifier)
                || !to.isEmpty() && !to.matches(identifier)) {
                fail.accept(c, where + " has @Via(table = \"" + table + "\"" + (from.isEmpty() ? "" : ", from = \"" + from + "\"")
                    + (to.isEmpty() ? "" : ", to = \"" + to + "\"") + "), but those aren't table and column names. Use"
                    + " letters, digits and underscores, such as @Via(table = \"order_tags\").");
                return null;
            }
            String example = "@Via(table = \"" + table + "\", from = \"" + snake(root.simple()) + "_" + root.id().column()
                + "\", to = \"" + snake(targetName) + "_" + target.id().column() + "\")";
            if (from.isEmpty() != to.isEmpty()) {
                fail.accept(c, where + " names only " + (from.isEmpty() ? "to" : "from") + " of the join table's columns. Name"
                    + " both, " + example + ", or neither to find them from the foreign keys in db/schema.json.");
                return null;
            }
            if (from.isEmpty()) {
                List<SchemaCheck.Link> toRoot = schema.links(table, root.table());
                List<SchemaCheck.Link> toTarget = schema.links(table, target.table());
                if (toRoot == null || toTarget == null) {
                    if (schema.quiet()) {
                        return UNRESOLVED;
                    }
                    fail.accept(c, where + " needs the join table's columns: this build has no db/schema.json to find its"
                        + " foreign keys in. Name them, " + example + ", or run `marlin db sync`.");
                    return null;
                }
                toRoot = toRoot.stream().filter(l -> l.references().equalsIgnoreCase(root.id().column())).toList();
                toTarget = toTarget.stream().filter(l -> l.references().equalsIgnoreCase(target.id().column())).toList();
                if (schema.drafting() && (toRoot.isEmpty() || toTarget.isEmpty())) {
                    return UNRESOLVED;
                }
                if (root.table().equalsIgnoreCase(target.table()) || toRoot.size() != 1 || toTarget.size() != 1) {
                    fail.accept(c, where + " can't tell which of " + table + "'s columns hold the " + root.simple() + " and the "
                        + targetName + ": " + (toRoot.isEmpty() || toTarget.isEmpty()
                            ? "db/schema.json has no foreign key from " + table + " to " + (toRoot.isEmpty() ? root.table()
                                : target.table()) + "."
                            : "it has " + (toRoot.size() + toTarget.size()) + " foreign keys to them.")
                        + " Name them: " + example + ".");
                    return null;
                }
                from = toRoot.getFirst().column();
                to = toTarget.getFirst().column();
            }
            String path = table + "." + from + " = " + root.table() + "." + root.id().column() + ", " + table + "." + to + " = "
                + target.table() + "." + target.id().column();
            return new Relation(c.getSimpleName().toString(), target, root.id(), target.id(), true, path, "null", null, null,
                table, from, to);
        }

        /** A relation through the column {@code @Via} names. */
        private Relation via(String where, RecordComponentElement c, String column, Entity root, Entity target, boolean many,
                             BiConsumer<Element, String> fail) {
            Optional<Prop> onRoot = many ? Optional.empty() : root.byColumn(column);
            if (onRoot.isPresent()) {
                return link(where, c, root, target, onRoot.get(), target.id(), false, false, fail);
            }
            Optional<Prop> onTarget = target.byColumn(column);
            if (onTarget.isPresent()) {
                Boolean unique = many ? Boolean.TRUE : unique(target, column);
                if (Boolean.FALSE.equals(unique)) {
                    fail.accept(c, notUnique(where, root, target, column));
                    return null;
                }
                return link(where, c, root, target, root.id(), onTarget.get(), many, unique == null, fail);
            }
            fail.accept(c, where + " is @Via(\"" + column + "\"), but " + (many
                ? target.simple() + " has no component for column " + column + ". A List follows a column of " + target.table()
                    + " that holds the " + root.simple() + "'s id."
                : "neither " + root.simple() + " nor " + target.simple() + " has a component for column " + column + ".")
                + " Name a mapped column, or add a component for it.");
            return null;
        }

        /** A relation through the one foreign key between the tables in db/schema.json. */
        private Relation fromSchema(String where, RecordComponentElement c, Entity root, Entity target, boolean many,
                                    BiConsumer<Element, String> fail) {
            List<SchemaCheck.Link> forward = many ? List.of() : schema.links(root.table(), target.table());
            List<SchemaCheck.Link> reverse = schema.links(target.table(), root.table());
            String suggested = many ? snake(root.simple()) + "_" + root.id().column() : snake(c.getSimpleName().toString()) + "_"
                + target.id().column();
            if (forward == null || reverse == null) {
                if (schema.quiet()) {
                    return UNRESOLVED;
                }
                fail.accept(c, where + " needs @Via(\"" + suggested + "\") naming the column that links " + root.table()
                    + " and " + target.table() + ": this build has no db/schema.json to find the foreign key in. Run"
                    + " `marlin db sync` and the build finds it, or add @Via.");
                return null;
            }
            record Candidate(String text, boolean reverse, String column) {
            }
            List<Candidate> found = new ArrayList<>();
            String notUnique = null;
            for (SchemaCheck.Link l : forward) {
                if (l.references().equalsIgnoreCase(target.id().column())) {
                    found.add(new Candidate(root.table() + "." + l.column(), false, l.column()));
                }
            }
            for (SchemaCheck.Link l : reverse) {
                if (!l.references().equalsIgnoreCase(root.id().column())) {
                    continue;
                }
                if (many || Boolean.TRUE.equals(unique(target, l.column()))) {
                    found.add(new Candidate(target.table() + "." + l.column(), true, l.column()));
                } else if (found.stream().noneMatch(f -> f.column().equals(l.column()))) {
                    notUnique = l.column();
                }
            }
            if (found.isEmpty()) {
                fail.accept(c, notUnique != null ? notUnique(where, root, target, notUnique)
                    : where + " needs a foreign key " + (many ? "from " + target.table() + " to " + root.table()
                        : "between " + root.table() + " and " + target.table()) + " on their ids, and db/schema.json has none."
                        + " Add one in a new migration and run `marlin db sync`, or name the column with @Via(\"" + suggested
                        + "\").");
                return null;
            }
            if (found.size() > 1) {
                fail.accept(c, where + " could follow " + String.join(" or ", found.stream().map(Candidate::text).distinct()
                    .toList()) + ". Say which with @Via(\"" + found.getFirst().column() + "\").");
                return null;
            }
            Candidate chosen = found.getFirst();
            if (!chosen.reverse()) {
                Optional<Prop> key = root.byColumn(chosen.column());
                if (key.isEmpty()) {
                    fail.accept(c, unmapped(where, root, chosen.column(), target.id()));
                    return null;
                }
                return link(where, c, root, target, key.get(), target.id(), false, false, fail);
            }
            Optional<Prop> key = target.byColumn(chosen.column());
            if (key.isEmpty()) {
                fail.accept(c, unmapped(where, target, chosen.column(), root.id()));
                return null;
            }
            return link(where, c, root, target, root.id(), key.get(), many, false, fail);
        }

        private String notUnique(String where, Entity root, Entity target, String column) {
            return where + " holds one " + target.simple() + ", but " + target.table() + "." + column + " isn't unique, so a "
                + root.simple() + " can have several. Make it a List<" + target.simple() + ">, or add a unique index on "
                + target.table() + " (" + column + ") in a new migration.";
        }

        private String unmapped(String where, Entity owner, String column, Prop references) {
            return where + " follows " + owner.table() + "." + column + ", which " + owner.simple() + " has no component for."
                + " Add `" + MarlinProcessor.simple(boxed(references.type()).toString()) + " " + lowerCamel(column) + "` to "
                + owner.simple() + ".";
        }

        /** Checks that the two keys can be matched, and describes the relation. */
        private Relation link(String where, RecordComponentElement c, Entity root, Entity target, Prop rootKey, Prop targetKey,
                              boolean many, boolean guard, BiConsumer<Element, String> fail) {
            if (!env.getTypeUtils().isSameType(boxed(rootKey.type()), boxed(targetKey.type()))) {
                fail.accept(c, where + " matches " + root.simple() + "." + rootKey.name() + " (" + MarlinProcessor.simple(
                    rootKey.type().toString()) + ") with " + target.simple() + "." + targetKey.name() + " ("
                    + MarlinProcessor.simple(targetKey.type().toString()) + "). Give them the same type.");
                return null;
            }
            if (targetKey.codec().sqlType() == null) {
                fail.accept(c, where + " matches on " + target.simple() + "." + targetKey.name() + ", which can't be sent as an"
                    + " array. Link the tables with a UUID, number or text column.");
                return null;
            }
            String path = (rootKey == root.id() ? target.table() + "." + targetKey.column() + " = " + root.table() + "."
                + rootKey.column() : root.table() + "." + rootKey.column() + " = " + target.table() + "." + targetKey.column());
            String duplicate = guard ? "k -> \"Two " + target.table() + " rows have " + targetKey.column() + " \" + k + \", but "
                + where + " holds one. Make it a List, or add a unique index on " + target.table() + " (" + targetKey.column()
                + ").\"" : "null";
            return new Relation(c.getSimpleName().toString(), target, rootKey, targetKey, many, path, duplicate, null, null);
        }

        /** The loader's source: the relation queries, then one shape per root row. */
        private String writeLoader(String name, TypeElement shape, Entity root, List<Relation> relations) {
            String shapeType = shape.getQualifiedName().toString();
            StringBuilder s = new StringBuilder();
            s.append("    /** ").append(shape.getSimpleName()).append(" for each ").append(root.simple()).append(": ")
                .append(relations.size() == 1 ? "one more query" : relations.size() + " more queries")
                .append(", however many rows. */\n");
            s.append("    private java.util.List<").append(shapeType).append("> ").append(name).append("(java.util.List<")
                .append(root.qualified()).append("> roots) {\n");
            s.append("        if (roots.isEmpty()) {\n            return java.util.List.of();\n        }\n");
            if (relations.stream().anyMatch(r -> r.target().tenant() != null)) {
                s.append("        String tenant = tenants.scope();\n");
            }
            List<String> args = new ArrayList<>();
            args.add("root");
            for (Relation r : relations) {
                Entity t = r.target();
                String k = boxed(r.rootKey().type()).toString();
                String row = r.nested() != null ? shape(r) : t.qualified();
                String n = r.name();
                String constName = constantName(shape.getSimpleName() + "_" + n);
                boolean join = r.joinTable() != null;
                // Through a join table, each row carries the root's id it was found for, as marlin_via_key.
                String alias = join ? "t." : "";
                String select = join
                    ? "select " + String.join(", ", t.props().stream().map(p -> "t." + p.column()).toList()) + ", j." + r.joinFrom()
                        + " as marlin_via_key from " + t.table() + " t join " + r.joinTable() + " j on j." + r.joinTo() + " = t."
                        + t.id().column() + " where j." + r.joinFrom() + " = any(?)"
                    : "select " + t.columns() + " from " + t.table() + " where " + r.targetKey().column() + " = any(?)";
                select += t.deletedAt() != null ? " and " + alias + t.deletedAt().column() + " is null" : "";
                String order = " order by " + alias + t.id().column();
                String sqlRef;
                String params = "dev.blackmarlin.data.Sql.array(" + q((join ? r.rootKey() : r.targetKey()).codec().sqlType())
                    + ", " + n + "Keys)";
                if (t.tenant() != null) {
                    String filtered = constant(constName, select + " and " + alias + t.tenant().column() + " = ?" + order);
                    String across = constant(filtered + "_ACROSS_TENANTS", select + order);
                    sqlRef = "tenant == null ? " + across + " : " + filtered;
                    String value = tenantValue(t, "tenant");
                    params = "dev.blackmarlin.data.Repositories.withTenant(" + params + ", "
                        + (value.equals("tenant") ? value : "tenant == null ? null : " + value) + ")";
                } else {
                    sqlRef = constant(constName, select + order);
                }
                String query = "db.query(" + sqlRef + ", " + mapperOf(t) + ", " + params + ")";
                if (join) {
                    s.append("        // ").append(n).append(": ").append(r.path()).append('\n');
                    s.append("        java.util.List<").append(k).append("> ").append(n)
                        .append("Keys = dev.blackmarlin.data.Repositories.keys(roots, ").append(root.qualified()).append("::")
                        .append(r.rootKey().name()).append(");\n");
                    s.append("        java.util.List<java.util.Map.Entry<").append(k).append(", ").append(t.qualified()).append(">> ")
                        .append(n).append("Pairs = ").append(n).append("Keys.isEmpty() ? java.util.List.of()\n            : db.query(")
                        .append(sqlRef).append(", row -> java.util.Map.entry(").append(r.rootKey().codec().read(q("marlin_via_key")))
                        .append(", ").append(mapperOf(t).replace("::", ".")).append("(row)), ").append(params).append(");\n");
                    String values = "dev.blackmarlin.data.Repositories.values(" + n + "Pairs)";
                    s.append("        java.util.Map<").append(k).append(", java.util.List<").append(row).append(">> ").append(n)
                        .append("By = dev.blackmarlin.data.Repositories.groupedBy(").append(n).append("Pairs, ")
                        .append(r.nested() != null ? r.nested() + "(" + values + ")" : values).append(");\n");
                    args.add(n + "By.getOrDefault(root." + r.rootKey().name() + "(), java.util.List.of())");
                    continue;
                }
                if (r.nested() != null) {
                    query = r.nested() + "(" + query + ")";
                }
                String keyOf = r.nested() != null ? "x -> x." + r.nestedRoot() + "()." + r.targetKey().name() + "()"
                    : t.qualified() + "::" + r.targetKey().name();
                s.append("        // ").append(n).append(": ").append(r.path()).append('\n');
                s.append("        java.util.List<").append(k).append("> ").append(n).append("Keys = dev.blackmarlin.data.Repositories.keys(roots, ")
                    .append(root.qualified()).append("::").append(r.rootKey().name()).append(");\n");
                s.append("        java.util.List<").append(row).append("> ").append(n).append("Rows = ").append(n)
                    .append("Keys.isEmpty() ? java.util.List.of()\n            : ").append(query).append(";\n");
                if (r.many()) {
                    s.append("        java.util.Map<").append(k).append(", java.util.List<").append(row).append(">> ").append(n)
                        .append("By = dev.blackmarlin.data.Repositories.grouped(").append(n).append("Rows,\n            ")
                        .append(keyOf).append(");\n");
                    args.add(n + "By.getOrDefault(root." + r.rootKey().name() + "(), java.util.List.of())");
                } else {
                    s.append("        java.util.Map<").append(k).append(", ").append(row).append("> ").append(n)
                        .append("By = dev.blackmarlin.data.Repositories.byKey(").append(n).append("Rows,\n            ")
                        .append(keyOf).append(", ").append(r.duplicate()).append(");\n");
                    args.add(n + "By.get(root." + r.rootKey().name() + "())");
                }
            }
            s.append("        java.util.List<").append(shapeType).append("> out = new java.util.ArrayList<>(roots.size());\n");
            s.append("        for (").append(root.qualified()).append(" root : roots) {\n");
            s.append("            out.add(new ").append(shapeType).append("(").append(String.join(",\n                ", args))
                .append("));\n");
            s.append("        }\n        return out;\n    }\n");
            return s.toString();
        }

        /** The record a nested relation's rows are loaded into. */
        private String shape(Relation r) {
            return loaders.entrySet().stream().filter(x -> r.nested().equals(x.getValue())).findFirst().orElseThrow().getKey();
        }

        /** Written while {@code marlin db sync} or {@code g migration} compiles; those builds aren't run. */
        private String unresolvedLoader(String name, TypeElement shape, Entity root) {
            return "    private java.util.List<" + shape.getQualifiedName() + "> " + name + "(java.util.List<" + root.qualified()
                + "> roots) {\n        throw new UnsupportedOperationException(" + q("Compiled by marlin to read the queries"
                + " or draft a migration. Build again to load " + shape.getSimpleName() + ".") + ");\n    }\n";
        }

        /** The mapper of a related entity's rows, written once. */
        private String mapperOf(Entity t) {
            if (t.qualified().equals(e.qualified())) {
                return implSimple + "::map";
            }
            String name = "map" + t.simple();
            mappers.putIfAbsent(t.qualified(), mapper(name, t.qualified(), t.props().stream()
                .map(p -> new Column(p.column(), p.codec())).toList()));
            return implSimple + "::" + name;
        }

        /** The current tenant id, held in {@code var}, as {@code t}'s tenant column holds it. */
        private String tenantValue(Entity t, String var) {
            return switch (t.tenant().type().toString()) {
                case "java.util.UUID" -> "java.util.UUID.fromString(" + var + ")";
                case "java.lang.Long" -> "Long.valueOf(" + var + ")";
                default -> var;
            };
        }

        // -------------------------------------------------------------- derived queries

        private static final List<Op> OPS = new ArrayList<>();

        private record Op(String words, String sql, int params, boolean pattern, boolean before, boolean after, boolean in) {
        }

        static {
            op("IsNotNull|NotNull", "%c is not null", 0);
            op("IsNull|Null", "%c is null", 0);
            op("IsTrue|True", "%c = true", 0);
            op("IsFalse|False", "%c = false", 0);
            OPS.add(new Op("NotIn|IsNotIn", "not (%c = any(?))", 1, false, false, false, true));
            OPS.add(new Op("In|IsIn", "%c = any(?)", 1, false, false, false, true));
            op("IsNot|Not", "%c <> ?", 1);
            op("LessThanEqual|IsLessThanEqual", "%c <= ?", 1);
            op("LessThan|IsLessThan|Before|IsBefore", "%c < ?", 1);
            op("GreaterThanEqual|IsGreaterThanEqual", "%c >= ?", 1);
            op("GreaterThan|IsGreaterThan|After|IsAfter", "%c > ?", 1);
            op("Between|IsBetween", "%c between ? and ?", 2);
            op("NotLike|IsNotLike", "%c not like ?", 1);
            op("Like|IsLike", "%c like ?", 1);
            OPS.add(new Op("StartingWith|StartsWith|IsStartingWith", "%c like ?", 1, true, false, true, false));
            OPS.add(new Op("EndingWith|EndsWith|IsEndingWith", "%c like ?", 1, true, true, false, false));
            OPS.add(new Op("Containing|Contains|IsContaining", "%c like ?", 1, true, true, true, false));
            op("Is|Equals|IsEquals", "%c = ?", 1);
            OPS.sort(Comparator.comparingInt((Op o) -> -wordCount(o.words())));
        }

        private static void op(String words, String sql, int params) {
            OPS.add(new Op(words, sql, params, false, false, false, false));
        }

        private static int wordCount(String alternatives) {
            int most = 0;
            for (String w : alternatives.split("\\|")) {
                most = Math.max(most, camel(w).size());
            }
            return most;
        }

        /** The verb, First/Top and its number, a word that only names what's loaded (findDetailsById), and the rest. */
        private static final Pattern NAME = Pattern.compile("(find|count|exists|delete)(First|Top)?(\\d*)([A-Z][A-Za-z0-9]*?)??By(.+)");

        boolean derived(ExecutableElement m, BiConsumer<Element, String> fail) {
            String name = m.getSimpleName().toString();
            Matcher matcher = NAME.matcher(name);
            if (!matcher.matches()) {
                fail.accept(m, name + " isn't a query " + e.simple() + "'s repository can generate. Name it like findByStatus,"
                    + " countByCustomerId or existsByEmail, add @Query with SQL, or give it a body as a default method.");
                return false;
            }
            String verb = matcher.group(1);
            Integer limit = matcher.group(2) == null ? null : matcher.group(3).isEmpty() ? 1 : Integer.parseInt(matcher.group(3));
            String rest = matcher.group(5);
            String order = null;
            int orderAt = rest.lastIndexOf("OrderBy");
            if (orderAt >= 0) {
                order = rest.substring(orderAt + "OrderBy".length());
                rest = rest.substring(0, orderAt);
            }
            List<VariableElement> params = new ArrayList<>(m.getParameters());
            VariableElement sort = trailing(params, SORT);
            VariableElement page = trailing(params, PAGE_REQUEST);

            List<String> conditions = new ArrayList<>();
            List<String> bound = new ArrayList<>();
            int next = 0;
            List<String> words = camel(rest);
            int i = 0;
            String joiner = null;
            StringBuilder where = new StringBuilder();
            while (i < words.size()) {
                int matchedWords = 0;
                Prop prop = null;
                for (int k = words.size() - i; k >= 1; k--) {
                    String candidate = String.join("", words.subList(i, i + k));
                    Optional<Prop> found = e.props().stream().filter(p -> p.name().equalsIgnoreCase(candidate)).findFirst();
                    if (found.isPresent()) {
                        prop = found.get();
                        matchedWords = k;
                        break;
                    }
                }
                if (prop == null) {
                    String attempt = String.join("", words.subList(i, words.size())).split("(?=And[A-Z])|(?=Or[A-Z])")[0];
                    fail.accept(m, name + " refers to '" + decapitalize(attempt) + "', which isn't a component of " + e.simple()
                        + closest(attempt, names()) + ". Components: " + String.join(", ", e.props().stream().map(Prop::name).toList()) + ".");
                    return false;
                }
                i += matchedWords;
                Op op = null;
                int opWords = 0;
                for (Op candidate : OPS) {
                    for (String alt : candidate.words().split("\\|")) {
                        List<String> altWords = camel(alt);
                        if (i + altWords.size() <= words.size() && words.subList(i, i + altWords.size()).equals(altWords)
                            && altWords.size() > opWords) {
                            op = candidate;
                            opWords = altWords.size();
                        }
                    }
                }
                if (op == null) {
                    op = new Op("", "%c = ?", 1, false, false, false, false);
                }
                i += opWords;
                boolean ignoreCase = false;
                if (i + 1 < words.size() && words.get(i).equals("Ignore") && words.get(i + 1).equals("Case")) {
                    ignoreCase = true;
                    i += 2;
                } else if (i < words.size() && words.get(i).equals("IgnoringCase")) {
                    ignoreCase = true;
                    i += 1;
                }
                if (ignoreCase && !prop.type().toString().equals("java.lang.String")) {
                    fail.accept(m, name + " ignores case on " + prop.name() + ", which isn't a String. Remove IgnoreCase.");
                    return false;
                }
                boolean exact = op.sql().equals("%c = ?") && !op.pattern() && !op.in();
                if (prop.encrypted() && !(op.params() == 0 && op.sql().contains(" null"))) {
                    if (!exact || ignoreCase) {
                        fail.accept(m, name + " compares " + prop.name() + ", which is @Encrypt. Encrypted values can only be"
                            + " matched exactly (with @Encrypt(searchable = true)) or checked for null. Keep a separate plain"
                            + " column for other searches.");
                        return false;
                    }
                    if (prop.index() == null) {
                        fail.accept(m, name + " searches " + prop.name() + ", which is @Encrypt without searchable = true. Add"
                            + " searchable = true, which keeps a blind index in " + prop.column() + "_index, to find rows by it.");
                        return false;
                    }
                }
                String column = prop.encrypted() && exact ? prop.index()
                    : ignoreCase ? "lower(" + prop.column() + ")" : prop.column();
                String fragment = op.sql().replace("%c", column);
                if (ignoreCase) {
                    fragment = fragment.replace("?", "lower(?)");
                }
                for (int n = 0; n < op.params(); n++) {
                    if (next >= params.size()) {
                        fail.accept(m, name + " needs a parameter for " + prop.name() + " but has only " + params.size()
                            + ". Add it, in the order the name uses them.");
                        return false;
                    }
                    VariableElement param = params.get(next++);
                    String value = param.getSimpleName().toString();
                    if (op.in()) {
                        TypeMirror itemType = collectionItem(param.asType());
                        if (itemType == null || !assignable(itemType, prop.type())) {
                            fail.accept(param, name + " needs a List of " + MarlinProcessor.simple(boxed(prop.type()).toString())
                                + " for " + prop.name() + (op.sql().startsWith("not") ? "NotIn" : "In") + ", not " + param.asType() + ".");
                            return false;
                        }
                        if (prop.codec().sqlType() == null) {
                            fail.accept(param, name + " can't use In on " + prop.name() + ": its type can't be sent as an array.");
                            return false;
                        }
                        bound.add("dev.blackmarlin.data.Sql.array(" + q(prop.codec().sqlType()) + ", " + prop.codec().list(value) + ")");
                    } else {
                        if (!assignable(param.asType(), prop.type())) {
                            fail.accept(param, name + " compares " + prop.name() + " (" + MarlinProcessor.simple(prop.type().toString())
                                + ") with parameter " + value + " (" + MarlinProcessor.simple(param.asType().toString())
                                + "). Give the parameter the component's type.");
                            return false;
                        }
                        bound.add(op.pattern() ? "dev.blackmarlin.data.Repositories.like(" + value + ", " + op.before() + ", "
                            + op.after() + ")" : prop.encrypted() ? indexOf(prop, value) : prop.codec().write(value));
                    }
                }
                if (joiner != null) {
                    where.append(' ').append(joiner).append(' ');
                }
                where.append(fragment);
                conditions.add(fragment);
                joiner = null;
                if (i < words.size()) {
                    if (words.get(i).equals("And")) {
                        joiner = "and";
                    } else if (words.get(i).equals("Or")) {
                        joiner = "or";
                    } else {
                        fail.accept(m, name + " has '" + String.join("", words.subList(i, words.size())) + "' where And, Or,"
                            + " OrderBy or the end was expected.");
                        return false;
                    }
                    i++;
                    if (i == words.size()) {
                        fail.accept(m, name + " ends with " + (joiner.equals("and") ? "And" : "Or") + ". Add a condition after it.");
                        return false;
                    }
                }
            }
            if (next != params.size()) {
                fail.accept(params.get(next), name + " has " + params.size() + " parameters, but its name uses " + next
                    + ". Remove " + params.get(next).getSimpleName() + ", or use it in the name.");
                return false;
            }
            String orderSql = "";
            if (order != null) {
                List<String> orderWords = camel(order);
                List<String> parts = new ArrayList<>();
                int j = 0;
                while (j < orderWords.size()) {
                    Prop prop = null;
                    int matched = 0;
                    for (int k = orderWords.size() - j; k >= 1; k--) {
                        String candidate = String.join("", orderWords.subList(j, j + k));
                        Optional<Prop> found = e.props().stream().filter(p -> p.name().equalsIgnoreCase(candidate)).findFirst();
                        if (found.isPresent()) {
                            prop = found.get();
                            matched = k;
                            break;
                        }
                    }
                    if (prop == null) {
                        fail.accept(m, name + " orders by '" + decapitalize(String.join("", orderWords.subList(j, orderWords.size())))
                            + "', which isn't a component of " + e.simple() + closest(String.join("", orderWords.subList(j,
                            orderWords.size())), names()) + ".");
                        return false;
                    }
                    if (prop.encrypted()) {
                        fail.accept(m, name + " orders by " + prop.name() + ", which is @Encrypt, so the database can't sort"
                            + " it. Order by another component.");
                        return false;
                    }
                    j += matched;
                    boolean desc = false;
                    if (j < orderWords.size() && (orderWords.get(j).equals("Asc") || orderWords.get(j).equals("Desc"))) {
                        desc = orderWords.get(j).equals("Desc");
                        j++;
                    }
                    parts.add(prop.column() + (desc ? " desc" : ""));
                }
                orderSql = " order by " + String.join(", ", parts);
            }
            if (sort != null && order != null) {
                fail.accept(sort, name + " has both OrderBy in its name and a Sort parameter. Keep one.");
                return false;
            }
            if (page != null && limit != null) {
                fail.accept(page, name + " has both " + (limit == 1 ? "First" : "Top" + limit) + " and a PageRequest. Keep one.");
                return false;
            }
            String condition = where.toString();
            String limitSql = limit == null ? "" : " limit " + limit;
            String constName = constantName(name);

            switch (verb) {
                case "count" -> {
                    String type = m.getReturnType().toString();
                    if (!List.of("long", "int", "java.lang.Long", "java.lang.Integer").contains(type)) {
                        fail.accept(m, name + " counts rows, so it returns long, not " + type + ".");
                        return false;
                    }
                    boolean small = type.contains("nt");
                    methods.add(method(m, prelude() + "        return " + (small ? "Math.toIntExact(" : "") + "db.queryOne("
                        + sql(constName, f -> "select count(*) from " + e.table() + where(condition, f)) + ", row -> row.getLong(1)"
                        + args(bound) + ").orElseThrow()" + (small ? ")" : "") + ";\n"));
                    return noExtras(m, sort, page, order, limit, fail);
                }
                case "exists" -> {
                    if (!List.of("boolean", "java.lang.Boolean").contains(m.getReturnType().toString())) {
                        fail.accept(m, name + " checks whether rows exist, so it returns boolean.");
                        return false;
                    }
                    methods.add(method(m, prelude() + "        return db.queryOne(" + sql(constName,
                        f -> "select exists(select 1 from " + e.table() + where(condition, f) + ")") + ", row -> row.getBoolean(1)"
                        + args(bound) + ").orElseThrow();\n"));
                    return noExtras(m, sort, page, order, limit, fail);
                }
                case "delete" -> {
                    String type = m.getReturnType().toString();
                    if (!List.of("long", "int", "void").contains(type)) {
                        fail.accept(m, name + " deletes rows, so it returns long (how many), int or void.");
                        return false;
                    }
                    String cast = audit == null ? (type.equals("long") ? "(long) " : "") : (type.equals("int") ? "(int) (long) " : "");
                    String prefix = type.equals("void") ? "" : "return " + cast;
                    methods.add(method(m, prelude() + "        " + prefix + changeRows(constName, f -> delete(condition, f), "delete",
                        bound) + ";\n"));
                    return noExtras(m, sort, page, order, limit, fail);
                }
                default -> {
                    Shape shape = entityShape(m, fail);
                    if (shape == null) {
                        return false;
                    }
                    if (shape.kind() == Kind.PAGE && page == null) {
                        fail.accept(m, name + " returns a Page, so it needs a PageRequest parameter last.");
                        return false;
                    }
                    if (shape.kind() == Kind.OPTIONAL && limit != null && limit > 1) {
                        fail.accept(m, name + " returns one row, so use First, not Top" + limit + ".");
                        return false;
                    }
                    if (shape.kind() == Kind.OPTIONAL && page != null) {
                        fail.accept(page, name + " returns one row, so it can't take a PageRequest.");
                        return false;
                    }
                    String columns = columnsOf(shape);
                    String finalOrder = orderSql;
                    methods.add(method(m, find(constName, f -> select(columns) + where(condition, f), finalOrder, limitSql, bound,
                        shape, sort == null ? null : sort.getSimpleName().toString(), page == null ? null
                            : page.getSimpleName().toString(), f -> "select count(*) from " + e.table() + where(condition, f))));
                    return true;
                }
            }
        }

        private boolean noExtras(ExecutableElement m, VariableElement sort, VariableElement page, String order, Integer limit,
                                 BiConsumer<Element, String> fail) {
            if (sort != null || page != null || order != null || limit != null) {
                fail.accept(m, m.getSimpleName() + " returns a single value, so ordering, First/Top, Sort and PageRequest do"
                    + " nothing. Remove them.");
                return false;
            }
            return true;
        }

        /** The body of a method that loads rows, as a list, an optional or a page. */
        private String find(String constName, java.util.function.Function<Boolean, String> sql, String order, String limit,
                            List<String> args, Shape shape, String sortParam, String pageParam,
                            java.util.function.Function<Boolean, String> countSql) {
            String mapper = shape.mapper();
            String paged = pageParam == null ? "" : (order.isEmpty() ? " + " + orderBy(pageParam + ".sort()") : "")
                + " + \" limit ? offset ?\"";
            return switch (shape.kind()) {
                case OPTIONAL -> prelude() + "        return " + shape.optional("db.queryOne(" + sql(constName,
                    f -> sql.apply(f) + order + limit) + ", " + mapper + args(args) + ")") + ";\n";
                case LIST -> {
                    if (pageParam != null) {
                        yield prelude() + "        return " + shape.list("db.query(" + sql(constName, f -> sql.apply(f) + order)
                            + paged + ",\n            " + mapper + ", dev.blackmarlin.data.Repositories.withPage(" + array(args)
                            + ", " + pageParam + "))") + ";\n";
                    }
                    if (sortParam != null) {
                        yield prelude() + "        return " + shape.list("db.query(" + sql(constName, sql) + " + "
                            + orderBy(sortParam) + (limit.isEmpty() ? "" : " + " + q(limit)) + ", " + mapper + args(args) + ")")
                            + ";\n";
                    }
                    yield prelude() + "        return " + shape.list("db.query(" + sql(constName, f -> sql.apply(f) + order + limit)
                        + ", " + mapper + args(args) + ")") + ";\n";
                }
                case PAGE -> prelude()
                    + "        java.util.List<" + shape.element() + "> items = " + shape.list("db.query(" + sql(constName,
                    f -> sql.apply(f) + order) + paged + ",\n            " + mapper + ", dev.blackmarlin.data.Repositories.withPage("
                    + array(args) + ", " + pageParam + "))") + ";\n"
                    + "        long total = db.queryOne(" + sql(constName + "_COUNT", countSql) + ", row -> row.getLong(1)"
                    + args(args) + ").orElseThrow();\n"
                    + "        return new dev.blackmarlin.data.Page<>(items, " + pageParam + ".page(), " + pageParam
                    + ".size(), total);\n";
                case SCALAR -> throw new IllegalStateException("not a row shape");
            };
        }

        // -------------------------------------------------------------- @Query

        boolean query(ExecutableElement m, BiConsumer<Element, String> fail) {
            String name = m.getSimpleName().toString();
            AnnotationMirror annotation = annotation(m, D + "Query");
            String text = stringValue(annotation, "value").strip();
            boolean across = Boolean.TRUE.equals(value(annotation, "acrossTenants"));
            if (text.isEmpty()) {
                fail.accept(m, "@Query on " + name + " is empty. Write the SQL, or a condition such as \"status = :status\".");
                return false;
            }
            boolean full = FULL_STATEMENT.matcher(text).matches();
            List<VariableElement> params = new ArrayList<>(m.getParameters());
            VariableElement sort = trailing(params, SORT);
            VariableElement page = trailing(params, PAGE_REQUEST);
            Parsed parsed = named(text);
            Map<String, VariableElement> byName = new LinkedHashMap<>();
            params.forEach(p -> byName.put(p.getSimpleName().toString(), p));
            List<String> args = new ArrayList<>();
            List<SchemaCheck.Param> described = new ArrayList<>();
            boolean usesTenant = false;
            for (String n : parsed.names()) {
                if (n.equals("tenant") && tenant() && !byName.containsKey("tenant")) {
                    usesTenant = true;
                    args.add("tenant(tenants.current())");
                    described.add(new SchemaCheck.Param("tenant", sentType(e.tenant().type()), false));
                    continue;
                }
                VariableElement p = byName.get(n);
                if (p == null) {
                    fail.accept(m, "@Query on " + name + " uses :" + n + ", but " + name + " has no parameter " + n + "."
                        + " Parameters: " + (byName.isEmpty() ? "none" : String.join(", ", byName.keySet())) + ".");
                    return false;
                }
                TypeMirror storedType = collectionItem(p.asType()) != null ? collectionItem(p.asType()) : p.asType();
                Optional<StoredEnums.Info> stored = StoredEnums.info(env, storedType);
                if (stored.isPresent() && !storedEnums.ensure(stored.get(), p, fail)) {
                    return false;
                }
                if ((MoneyTypes.isMoney(p.asType()) || MoneyTypes.isMoney(storedType)) && MoneyTypes.inCurrency(p) == null) {
                    fail.accept(p, "@Query on " + name + " binds Money " + n + ", but a column holds an amount in one"
                        + " currency. Add @InCurrency(\"NGN\") (with your currency) to the parameter, or pass "
                        + n + ".amount() as a BigDecimal.");
                    return false;
                }
                args.add(bindParam(p));
                described.add(new SchemaCheck.Param(n, sentType(p.asType()), !p.asType().getKind().isPrimitive()));
            }
            for (String p : byName.keySet()) {
                if (!parsed.names().contains(p)) {
                    fail.accept(byName.get(p), "Parameter " + p + " of " + name + " isn't used in its @Query. Add :" + p
                        + " to the SQL, or remove the parameter.");
                    return false;
                }
            }
            String constName = constantName(name);
            if (!full) {
                return shorthand(m, parsed.sql(), args, described, sort, page, constName, fail);
            }
            if (sort != null || page != null) {
                fail.accept(sort != null ? sort : page, name + " takes a " + (sort != null ? "Sort" : "PageRequest")
                    + ", which only works with the short @Query form (a condition on " + e.table() + "). Write ORDER BY and"
                    + " LIMIT in the SQL instead.");
                return false;
            }
            if (tenant() && !usesTenant && !across) {
                fail.accept(m, "@Query on " + name + " doesn't filter by tenant, but " + e.simple() + " is tenant-scoped. Add "
                    + tenantColumn() + " = :tenant to the SQL, or set acrossTenants = true if it's meant to read every tenant"
                    + " (calls then need tenants.acrossTenants).");
                return false;
            }
            boolean reads = text.toLowerCase(Locale.ROOT).matches("(?s)^\\s*(select|with)\\b.*");
            if (soft() && reads && !Pattern.compile("\\b" + Pattern.quote(e.deletedAt().column()) + "\\b",
                Pattern.CASE_INSENSITIVE).matcher(text).find()) {
                fail.accept(m, "@Query on " + name + " reads " + e.table() + " without " + e.deletedAt().column() + ", but "
                    + e.simple() + " has @DeletedAt, so it would return deleted rows. Add " + e.deletedAt().column()
                    + " is null to the SQL, or " + e.deletedAt().column() + " is not null to read only deleted ones.");
                return false;
            }
            String guard = tenant() && across && !usesTenant
                ? "        if (tenants.scope() != null) {\n            throw new dev.blackmarlin.data.DataException(" + q(
                repo.getSimpleName() + "." + name + " works on every tenant: call it inside"
                    + " tenants.acrossTenants(reason, () -> ...).") + ", null);\n        }\n"
                : "";
            String sqlConst = constant(constName, parsed.sql());
            String joined = args.isEmpty() ? "" : ", " + String.join(", ", args);
            boolean modifying = !text.toLowerCase(Locale.ROOT).matches("(?s)^\\s*(select|with)\\b.*")
                && !text.toLowerCase(Locale.ROOT).matches("(?s).*\\breturning\\b.*");
            String type = m.getReturnType().toString();
            if (modifying) {
                if (!List.of("int", "long", "void").contains(type)) {
                    fail.accept(m, name + " changes rows, so it returns int or long (how many) or void, not " + type
                        + ". Add RETURNING to the SQL to get rows back.");
                    return false;
                }
                String action = audit == null ? null : audit.action(parsed.sql());
                if (action != null) {
                    // A write to the audited table itself: an entry per row it changes (ADR 0061).
                    String audited = constant(constName + "_AUDITED", audit.rows(parsed.sql(), action));
                    String prefix = type.equals("void") ? "" : "return " + (type.equals("int") ? "(int) (long) " : "");
                    methods.add(method(m, guard + "        " + prefix + "db.queryOne(" + audited + ", row -> row.getLong(1), "
                        + "dev.blackmarlin.data.Repositories.audited(new Object[] {" + String.join(", ", args) + "})).orElseThrow();\n"));
                    return describe(m, parsed.sql(), described, List.of(), fail);
                }
                String prefix = type.equals("void") ? "" : "return " + (type.equals("long") ? "(long) " : "");
                methods.add(method(m, guard + "        " + prefix + "db.update(" + sqlConst + joined + ");\n"));
                return describe(m, parsed.sql(), described, List.of(), fail);
            }
            Returned result = resultShape(m, fail);
            if (result == null || !describe(m, parsed.sql(), described, expected(m), fail)) {
                return false;
            }
            Shape loaded = new Shape(result.kind(), null, null, List.of(), result.load());
            String call = switch (result.kind()) {
                case LIST -> "return " + loaded.list("db.query(" + sqlConst + ", " + result.mapper() + joined + ")") + ";";
                case OPTIONAL -> "return " + loaded.optional("db.queryOne(" + sqlConst + ", " + result.mapper() + joined + ")") + ";";
                case SCALAR -> "return " + loaded.optional("db.queryOne(" + sqlConst + ", " + result.mapper() + joined + ")")
                    + ".orElseThrow(() ->\n"
                    + "            new dev.blackmarlin.data.DataException(" + q(name + " returned no row.") + ", null));";
                case PAGE -> throw new IllegalStateException();
            };
            methods.add(method(m, guard + "        " + call + "\n"));
            return true;
        }

        private boolean shorthand(ExecutableElement m, String sql, List<String> args, List<SchemaCheck.Param> described,
                                  VariableElement sort, VariableElement page, String constName,
                                  BiConsumer<Element, String> fail) {
            String lower = sql.toLowerCase(Locale.ROOT);
            int at = lower.lastIndexOf("order by");
            String condition = at < 0 ? sql : sql.substring(0, at).strip();
            String order = at < 0 ? "" : " " + sql.substring(at).strip();
            if (lower.startsWith("where ")) {
                fail.accept(m, "@Query on " + m.getSimpleName() + " starts with WHERE. Write only the condition, such as"
                    + " \"status = :status\", or a full SELECT.");
                return false;
            }
            Shape shape = entityShape(m, fail);
            if (shape == null) {
                return false;
            }
            if (sort != null && !order.isEmpty()) {
                fail.accept(sort, m.getSimpleName() + " has ORDER BY in its @Query and a Sort parameter. Keep one.");
                return false;
            }
            if (shape.kind() == Kind.PAGE && page == null) {
                fail.accept(m, m.getSimpleName() + " returns a Page, so it needs a PageRequest parameter last.");
                return false;
            }
            String columns = columnsOf(shape);
            // Written by hand, so parenthesized when the tenant filter is added: an OR can't escape it.
            java.util.function.Function<Boolean, String> cond = f -> f && !condition.toLowerCase(Locale.ROOT).contains(" or ")
                ? "(" + condition + ")" : condition;
            methods.add(method(m, find(constName, f -> select(columns) + where(cond.apply(f), f), order, "", args, shape,
                sort == null ? null : sort.getSimpleName().toString(), page == null ? null : page.getSimpleName().toString(),
                f -> "select count(*) from " + e.table() + where(cond.apply(f), f))));
            // Described as the filtered select; its columns are the table's, which the entity check covers.
            List<SchemaCheck.Param> all = new ArrayList<>(described);
            if (tenant()) {
                all.add(new SchemaCheck.Param("tenant", sentType(e.tenant().type()), false));
            }
            return describe(m, select(columns) + where(condition, tenant()) + order, all, List.of(), fail);
        }

        /** Records the query for {@code marlin db sync} and checks it against the snapshot's description. */
        private boolean describe(ExecutableElement m, String sql, List<SchemaCheck.Param> params,
                                 List<SchemaCheck.Expected> expected, BiConsumer<Element, String> fail) {
            List<String> types = m.getParameters().stream().map(p -> MarlinProcessor.simple(p.asType().toString())).toList();
            String method = MarlinProcessor.simple(repoName) + "." + m.getSimpleName();
            SchemaCheck.Query query = new SchemaCheck.Query(repoName + "#" + m.getSimpleName() + "(" + String.join(",", types)
                + ")", method, dollars(sql), params, expected);
            if (variant != null) {
                return true;
            }
            queries.add(query);
            return schema.checkQuery(m, query, fail);
        }

        /** The columns a full SELECT must return: the entity's, a record's components, or one value. */
        private List<SchemaCheck.Expected> expected(ExecutableElement m) {
            TypeMirror returned = m.getReturnType();
            String wrapper = returned instanceof DeclaredType d ? ((TypeElement) d.asElement()).getQualifiedName().toString() : "";
            boolean wrapped = wrapper.equals("java.util.List") || wrapper.equals("java.util.Optional");
            TypeMirror item = wrapped ? ((DeclaredType) returned).getTypeArguments().getFirst() : returned;
            List<SchemaCheck.Expected> out = new ArrayList<>();
            if (item.toString().equals(e.qualified()) || shapeOf(item) != null) {
                for (Prop p : e.props()) {
                    out.add(new SchemaCheck.Expected(e.simple() + "." + p.name(), p.column(), p.encrypted() ? bytes() : p.type(),
                        p.json() && !p.encrypted()));
                }
            } else if (env.getTypeUtils().asElement(item) instanceof TypeElement record && record.getKind() == ElementKind.RECORD) {
                for (RecordComponentElement c : record.getRecordComponents()) {
                    out.add(new SchemaCheck.Expected(record.getSimpleName() + "." + c.getSimpleName(),
                        ColumnRules.of(env, c).column(c.getSimpleName().toString()), c.asType(),
                        has(c, D + "Json")));
                }
            } else {
                out.add(new SchemaCheck.Expected(m.getSimpleName() + "'s result", null, item, false));
            }
            return out;
        }

        private record Returned(Kind kind, String mapper, String load) {
        }

        /** What a full SELECT returns: rows of a record, or one value per row. */
        private Returned resultShape(ExecutableElement m, BiConsumer<Element, String> fail) {
            TypeMirror returned = m.getReturnType();
            String wrapper = returned instanceof DeclaredType d ? ((TypeElement) d.asElement()).getQualifiedName().toString() : "";
            Kind kind = wrapper.equals("java.util.List") ? Kind.LIST : wrapper.equals("java.util.Optional") ? Kind.OPTIONAL : Kind.SCALAR;
            TypeMirror item = kind == Kind.SCALAR ? returned : ((DeclaredType) returned).getTypeArguments().getFirst();
            if (item.toString().equals(e.qualified())) {
                return new Returned(kind, implSimple + "::map", null);
            }
            TypeElement shape = shapeOf(item);
            if (shape != null) {
                String load = rootLoader(shape, m, fail);
                return load == null ? null : new Returned(kind, implSimple + "::map", load);
            }
            if (env.getTypeUtils().asElement(item) instanceof TypeElement record && record.getKind() == ElementKind.RECORD) {
                List<Column> columns = new ArrayList<>();
                for (RecordComponentElement c : record.getRecordComponents()) {
                    if (has(c, D + "Encrypt")) {
                        fail.accept(c, record.getSimpleName() + "." + c.getSimpleName() + " is @Encrypt, but only entities decrypt"
                            + " their columns. Return " + e.simple() + " from the query, or a result shape that starts with it.");
                        return null;
                    }
                    Codec codec = codec(c.asType(), has(c, D + "Json"), record.getSimpleName() + "." + c.getSimpleName(), m, c,
                        fail);
                    if (codec == null) {
                        return null;
                    }
                    columns.add(new Column(ColumnRules.of(env, c).column(c.getSimpleName().toString()), codec));
                }
                String mapperName = "map" + record.getSimpleName();
                mappers.putIfAbsent(item.toString(), mapper(mapperName, item.toString(), columns));
                return new Returned(kind, implSimple + "::" + mapperName, null);
            }
            Codec codec = plainCodec(item);
            if (codec == null || item.toString().startsWith("java.util.List")) {
                fail.accept(m, m.getSimpleName() + " returns " + returned + ". A @Query returns List, Optional or one value of a"
                    + " record (columns map to its components by name), " + e.simple() + ", or a single column's type.");
                return null;
            }
            return new Returned(kind, "row -> " + codec.read("1"), null);
        }

        /** The type Postgres sees for a bound value of this Java type (see Db.bind), or unknown. */
        private String sentType(TypeMirror type) {
            TypeMirror item = collectionItem(type);
            if (item != null) {
                Codec codec = plainCodec(item);
                return codec != null && codec.sqlType() != null ? codec.sqlType() + "[]" : "unknown";
            }
            switch (type.getKind()) {
                case INT -> {
                    return "integer";
                }
                case LONG -> {
                    return "bigint";
                }
                case SHORT -> {
                    return "smallint";
                }
                case DOUBLE -> {
                    return "double precision";
                }
                case FLOAT -> {
                    return "real";
                }
                case BOOLEAN -> {
                    return "boolean";
                }
                case ARRAY -> {
                    return ((ArrayType) type).getComponentType().getKind() == TypeKind.BYTE ? "bytea" : "unknown";
                }
                case DECLARED -> {
                    // below
                }
                default -> {
                    return "unknown";
                }
            }
            TypeElement element = (TypeElement) ((DeclaredType) type).asElement();
            if (element.getKind() == ElementKind.ENUM) {
                return StoredEnums.info(env, element).filter(StoredEnums.Info::numeric).isPresent() ? "integer" : "character varying";
            }
            return switch (element.getQualifiedName().toString()) {
                case "java.lang.String" -> "character varying";
                case "java.lang.Integer" -> "integer";
                case "java.lang.Long" -> "bigint";
                case "java.lang.Short" -> "smallint";
                case "java.lang.Double" -> "double precision";
                case "java.lang.Float" -> "real";
                case "java.lang.Boolean" -> "boolean";
                case "java.math.BigDecimal", MoneyTypes.MONEY -> "numeric";
                case MoneyTypes.CURRENCY -> "character varying";
                case "java.util.UUID" -> "uuid";
                case "java.time.Instant", "java.time.OffsetDateTime" -> "timestamp with time zone";
                case "java.time.LocalDate" -> "date";
                case "java.time.LocalDateTime" -> "timestamp without time zone";
                case "java.time.LocalTime" -> "time without time zone";
                default -> "unknown";
            };
        }

        private String bindParam(VariableElement p) {
            TypeMirror type = p.asType();
            TypeMirror item = collectionItem(type);
            String money = MoneyTypes.inCurrency(p);
            if (money != null && MoneyTypes.isMoney(item == null ? type : item)) {
                Codec codec = moneyCodec(money);
                return item == null ? codec.write(p.getSimpleName().toString())
                    : "dev.blackmarlin.data.Sql.array(\"numeric\", " + codec.list(p.getSimpleName().toString()) + ")";
            }
            if (item != null) {
                Codec codec = plainCodec(item);
                if (codec != null && codec.sqlType() != null) {
                    return "dev.blackmarlin.data.Sql.array(" + q(codec.sqlType()) + ", " + codec.list(p.getSimpleName().toString()) + ")";
                }
            }
            Optional<StoredEnums.Info> stored = StoredEnums.info(env, type);
            if (stored.isPresent()) {
                return stored.get().mapping() + ".code(" + p.getSimpleName() + ")";
            }
            if (MoneyTypes.isCurrency(type)) {
                return MoneyTypes.COLUMNS + ".code(" + p.getSimpleName() + ")";
            }
            return p.getSimpleName().toString();
        }

        // -------------------------------------------------------------- rendering

        /** {@code , UNIQUE} when the entity declares unique indexes, so a duplicate names its fields. */
        private String uniqueArg() {
            return uniqueIndexes.getOrDefault(e.qualified(), Map.of()).isEmpty() ? ""
                : conflictMessages.getOrDefault(e.qualified(), Map.of()).isEmpty() ? ", UNIQUE" : ", UNIQUE, CONFLICTS";
        }

        String render(TypeElement repo) {
            String pkg = env.getElementUtils().getPackageOf(repo).getQualifiedName().toString();
            StringBuilder s = new StringBuilder();
            if (!pkg.isEmpty()) {
                s.append("package ").append(pkg).append(";\n\n");
            }
            s.append("import javax.annotation.processing.Generated;\n\n");
            s.append("/**\n");
            s.append(" * {@link ").append(repo.getQualifiedName()).append("} on table ").append(e.table())
                .append(", generated by Black Marlin.\n");
            if (tenant()) {
                s.append(" * Every query filters by ").append(tenantColumn())
                    .append(" from Tenants; the _ACROSS_TENANTS statements run only inside tenants.acrossTenants.\n");
            }
            if (soft()) {
                s.append(" * Reads skip rows whose ").append(e.deletedAt().column())
                    .append(" is set, and deletes set it instead of removing the row.\n");
            }
            if (variant != null) {
                s.append(" * ").append(variant).append("\n");
            }
            s.append(" * Don't edit this file: change ").append(repo.getSimpleName()).append(" or ").append(e.simple())
                .append(" and rebuild.\n");
            s.append(" */\n");
            s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
            s.append("public final class ").append(implSimple).append(" implements ").append(repo.getQualifiedName()).append(" {\n\n");
            String sortable = constants.remove("SORTABLE_MARKER");
            constants.forEach((k, v) -> s.append("    private static final String ").append(k).append(" =\n        ")
                .append(q(v)).append(";\n"));
            Map<String, List<String>> uniques = uniqueIndexes.getOrDefault(e.qualified(), Map.of());
            if (!uniques.isEmpty()) {
                s.append("    /** The unique indexes ").append(e.simple()).append(" declares, by name, with their components. */\n");
                s.append("    private static final java.util.Map<String, java.util.List<String>> UNIQUE = java.util.Map.ofEntries(\n        ")
                    .append(String.join(",\n        ", uniques.entrySet().stream().map(u -> "java.util.Map.entry(" + q(u.getKey())
                        + ", java.util.List.of(" + String.join(", ", u.getValue().stream().map(RepositoryGenerator::q).toList())
                        + "))").toList()))
                    .append(");\n");
            }
            Map<String, String> conflicts = conflictMessages.getOrDefault(e.qualified(), Map.of());
            if (!uniques.isEmpty() && !conflicts.isEmpty()) {
                s.append("    /** What a duplicate answers, from @Unique(message), by index name. */\n");
                s.append("    private static final java.util.Map<String, String> CONFLICTS = java.util.Map.ofEntries(\n        ")
                    .append(String.join(",\n        ", conflicts.entrySet().stream().map(c -> "java.util.Map.entry(" + q(c.getKey())
                        + ", " + q(c.getValue()) + ")").toList()))
                    .append(");\n");
            }
            s.append("    /** Properties a Sort may name, and their columns. */\n");
            s.append("    private static final java.util.Map<String, String> SORTABLE = java.util.Map.ofEntries(\n        ")
                .append(sortable).append(");\n");
            String meta = metaName(e.type());
            s.append("    /** The table, for select(). */\n");
            s.append("    private static final dev.blackmarlin.data.TableModel<").append(e.qualified()).append("> TABLE =\n")
                .append("        new dev.blackmarlin.data.TableModel<>(").append(q(e.simple())).append(", ").append(q(e.table()))
                .append(", ").append(q(e.columns())).append(",\n            ").append(implSimple).append("::map, ")
                .append(meta).append('.').append(e.id().name()).append(", ").append(tenant() ? q(tenantColumn()) : "null")
                .append(", ").append(soft() ? q(e.deletedAt().column()) : "null")
                .append(", ").append(meta).append(".PROPERTIES, ").append(meta).append(".RELATIONS")
                .append(audit == null ? "" : ",\n            " + q(audit.rowsLog())).append(");\n\n");
            s.append("    private final ").append(DB).append(" db;\n");
            if (usesTenants()) {
                s.append("    private final ").append(TENANTS).append(" tenants;\n");
            }
            s.append("\n    public ").append(implSimple).append("(").append(DB).append(" db")
                .append(usesTenants() ? ", " + TENANTS + " tenants" : "").append(") {\n");
            s.append("        this.db = db;\n");
            if (e.props().stream().anyMatch(Prop::encrypted)) {
                s.append("        // ").append(e.simple()).append(" has @Encrypt components: without keys, stop at startup.\n");
                s.append("        db.requireEncryption(").append(q(e.simple())).append(");\n");
            }
            if (usesTenants()) {
                s.append("        this.tenants = tenants;\n");
            }
            s.append("    }\n");
            for (String method : methods) {
                s.append('\n').append(method);
            }
            if (tenant()) {
                String type = e.tenant().type().toString();
                String convert = switch (type) {
                    case "java.util.UUID" -> "java.util.UUID.fromString(id)";
                    case "java.lang.Long" -> "Long.valueOf(id)";
                    default -> "id";
                };
                s.append("\n    /** The values, then the tenant when there is one. */\n");
                s.append("    private static Object[] params(String tenant, Object... values) {\n");
                s.append("        if (tenant == null) {\n            return values;\n        }\n");
                s.append("        Object[] out = java.util.Arrays.copyOf(values, values.length + 1);\n");
                s.append("        out[values.length] = tenant(tenant);\n");
                s.append("        return out;\n    }\n");
                s.append("\n    /** The tenant id as the ").append(e.tenant().column()).append(" column holds it. */\n");
                s.append("    private static ").append(type).append(" tenant(String id) {\n");
                s.append("        return ").append(convert).append(";\n    }\n");
                s.append("\n    /** The tenant a new row gets: the current one, which a row set for another tenant can't override. */\n");
                s.append("    private ").append(type).append(" tenantFor(").append(type).append(" given) {\n");
                s.append("        String scope = tenants.scope();\n");
                s.append("        if (scope == null) {\n");
                s.append("            if (given == null) {\n");
                s.append("                throw new dev.blackmarlin.data.DataException(").append(q("Set " + e.simple() + "."
                    + e.tenant().name() + " when writing inside tenants.acrossTenants: there's no current tenant to use.")).append(", null);\n");
                s.append("            }\n            return given;\n        }\n");
                s.append("        ").append(type).append(" current = tenant(scope);\n");
                s.append("        if (given != null && !given.equals(current)) {\n");
                s.append("            throw new dev.blackmarlin.core.http.HttpStatusException(403, \"Can't write a ").append(e.simple())
                    .append(" of tenant \" + given\n                + \" while working for tenant \" + current + \". Leave ").append(e.tenant().name())
                    .append(" empty to use the current tenant.\");\n");
                s.append("        }\n        return current;\n    }\n");
            }
            for (String mapper : mappers.values()) {
                s.append('\n').append(mapper);
            }
            s.append("}\n");
            return s.toString();
        }
    }

    // ------------------------------------------------------------------ the entity's properties

    /** {@code Order_} beside {@code Order}; {@code Outer.Order} gives {@code Outer_Order_}. */
    String metaName(TypeElement entity) {
        String pkg = env.getElementUtils().getPackageOf(entity).getQualifiedName().toString();
        String binary = entity.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_";
    }

    /** The properties that can be compared and sorted: every column but lists, JSON and bytes. */
    private static List<Prop> queryable(Entity e) {
        return e.props().stream().filter(p -> p.codec().sqlType() != null).toList();
    }

    private String metamodel(Entity e, String meta, List<Writer.Path> paths) {
        String pkg = env.getElementUtils().getPackageOf(e.type()).getQualifiedName().toString();
        String simple = MarlinProcessor.simple(meta);
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) {
            s.append("package ").append(pkg).append(";\n\n");
        }
        s.append("import javax.annotation.processing.Generated;\n\n");
        s.append("/**\n * The columns of {@link ").append(e.qualified()).append("} for typed queries, such as\n * {@code ")
            .append(simple).append('.').append(queryable(e).getFirst().name()).append(".eq(value)}. Generated by Black Marlin.\n */\n");
        s.append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n");
        s.append("public final class ").append(simple).append(" {\n\n");
        List<String> names = new ArrayList<>();
        for (Prop p : queryable(e)) {
            String type = boxed(p.type()).toString();
            String getter = e.qualified() + "::" + p.name();
            if (type.equals("java.lang.String")) {
                s.append("    public static final dev.blackmarlin.data.TextProperty<").append(e.qualified()).append("> ")
                    .append(p.name()).append(" =\n        new dev.blackmarlin.data.TextProperty<>(").append(q(p.name()))
                    .append(", ").append(q(p.column())).append(", ").append(q(p.codec().sqlType())).append(", ")
                    .append(getter).append(");\n");
            } else {
                String[] sums = sums(type);
                String kind = sums == null ? "Property" : "NumberProperty";
                s.append("    public static final dev.blackmarlin.data.").append(kind).append('<').append(e.qualified()).append(", ")
                    .append(type).append(sums == null ? "" : ", " + sums[0] + ", " + sums[1]).append("> ").append(p.name())
                    .append(" =\n        new dev.blackmarlin.data.").append(kind).append("<>(").append(q(p.name()))
                    .append(", ").append(q(p.column())).append(", ").append(q(p.codec().sqlType())).append(", ")
                    .append(getter).append(", ").append(parser(p)).append(binder(p));
                s.append(",\n            ").append(reader(p)).append(");\n");
            }
            names.add(p.name());
        }
        for (Prop p : e.props().stream().filter(Prop::encrypted).toList()) {
            s.append("    /** Encrypted: matched exactly").append(p.index() == null ? " only with searchable = true" : "")
                .append(", or checked for null. */\n");
            s.append("    public static final dev.blackmarlin.data.EncryptedProperty<").append(e.qualified()).append(", ")
                .append(boxed(p.type())).append("> ").append(p.name()).append(" =\n        new dev.blackmarlin.data.EncryptedProperty<>(")
                .append(q(p.name())).append(", ").append(q(p.column())).append(", ").append(p.index() == null ? "null" : q(p.index()))
                .append(", ").append(q(p.where())).append(", ").append(p.json()).append(");\n");
        }
        if (e.props().stream().anyMatch(Prop::encrypted)) {
            s.append("\n    /** The encrypted columns, for Encryption.reencrypt and reindex. */\n");
            s.append("    public static final dev.blackmarlin.data.Encryption.Encrypted ENCRYPTED =\n")
                .append("        new dev.blackmarlin.data.Encryption.Encrypted(").append(q(e.table())).append(", ")
                .append(q(e.id().column())).append(", java.util.List.of(")
                .append(String.join(", ", e.props().stream().filter(Prop::encrypted).map(p -> "\n            new"
                    + " dev.blackmarlin.data.Encryption.Field(" + q(p.column()) + ", " + (p.index() == null ? "null" : q(p.index()))
                    + ")").toList())).append("));\n");
        }
        for (Writer.Path path : paths) {
            s.append(relationPath(e, simple, path));
        }
        s.append("\n    /** Every property above, for sorting by name. */\n");
        s.append("    public static final java.util.List<dev.blackmarlin.data.Property<").append(e.qualified())
            .append(", ?>> PROPERTIES = java.util.List.of(").append(String.join(", ", names)).append(");\n");
        s.append("\n    /** Every relation path above, for createQueryBuilder's joins. */\n");
        s.append("    public static final java.util.List<dev.blackmarlin.data.Relation<").append(e.qualified())
            .append(", ?>> RELATIONS = java.util.List.of(").append(String.join(", ", paths.stream().map(Writer.Path::name).toList()))
            .append(");\n\n");
        s.append("    private ").append(simple).append("() {\n    }\n}\n");
        return s.toString();
    }

    /** A relation's path: a field, and a class holding the related table's properties. */
    private String relationPath(Entity e, String meta, Writer.Path path) {
        Entity t = path.target();
        String type = Character.toUpperCase(path.name().charAt(0)) + path.name().substring(1) + "Path";
        String on = (path.single() ? e.table() + "." + path.rootKey().column() + " references " + t.table() + "."
            + path.targetKey().column() : t.table() + "." + path.targetKey().column() + " references " + e.table() + "."
            + path.rootKey().column());
        StringBuilder s = new StringBuilder();
        s.append("\n    /**\n     * ").append(path.single() ? "The " : "Each of the ").append(t.simple()).append(path.single() ? "" : " rows")
            .append(" through ").append(on).append(". Join it with\n     * {@code .join(").append(meta).append('.')
            .append(path.name()).append(")}").append(path.single() ? "" : "; a join through it returns each "
                + e.simple() + " once").append(".\n     */\n");
        s.append("    public static final ").append(type).append(' ').append(path.name()).append(" = new ").append(type)
            .append("();\n\n");
        s.append("    /** The columns of {@link ").append(t.qualified()).append("} through ").append(meta).append('.')
            .append(path.name()).append(". */\n");
        s.append("    public static final class ").append(type).append(" extends dev.blackmarlin.data.Relation<")
            .append(e.qualified()).append(", ").append(t.qualified()).append("> {\n\n");
        for (Prop p : queryable(t)) {
            String value = boxed(p.type()).toString();
            if (value.equals("java.lang.String")) {
                s.append("        public final dev.blackmarlin.data.TextProperty<").append(e.qualified()).append("> ")
                    .append(p.name()).append(" =\n            text(").append(q(p.name())).append(", ").append(q(p.column()))
                    .append(", ").append(q(p.codec().sqlType())).append(");\n");
            } else {
                String[] sums = sums(value);
                s.append("        public final dev.blackmarlin.data.").append(sums == null ? "Property<" : "NumberProperty<")
                    .append(e.qualified()).append(", ").append(value).append(sums == null ? "" : ", " + sums[0] + ", " + sums[1])
                    .append("> ").append(p.name()).append(" =\n            ").append(sums == null ? "property(" : "number(")
                    .append(q(p.name())).append(", ").append(q(p.column())).append(", ").append(q(p.codec().sqlType()))
                    .append(", ").append(parser(p)).append(binder(p));
                s.append(",\n                ").append(reader(p)).append(");\n");
            }
        }
        String tenant = t.tenant() == null ? "null" : "s -> " + switch (t.tenant().type().toString()) {
            case "java.util.UUID" -> "java.util.UUID.fromString(s)";
            case "java.lang.Long" -> "Long.valueOf(s)";
            default -> "s";
        };
        s.append("\n        private ").append(type).append("() {\n            super(").append(q(meta)).append(", ")
            .append(q(path.name())).append(", ").append(q(t.table())).append(", ").append(q(path.rootKey().column()))
            .append(", ").append(q(path.targetKey().column())).append(", ").append(path.single()).append(",\n                ")
            .append(t.tenant() == null ? "null" : q(t.tenant().column())).append(", ").append(tenant).append(", ")
            .append(t.deletedAt() == null ? "null" : q(t.deletedAt().column())).append(");\n        }\n    }\n");
        return s.toString();
    }

    /** The types of {@code sum()} and {@code avg()} for a number column, as Postgres returns them; null for others. */
    private static String[] sums(String boxed) {
        return switch (boxed) {
            case "java.lang.Integer", "java.lang.Short" -> new String[] {"java.lang.Long", "java.math.BigDecimal"};
            case "java.lang.Long", "java.math.BigDecimal" -> new String[] {"java.math.BigDecimal", "java.math.BigDecimal"};
            case "java.lang.Double" -> new String[] {"java.lang.Double", "java.lang.Double"};
            case "java.lang.Float" -> new String[] {"java.lang.Float", "java.lang.Double"};
            default -> null;
        };
    }

    /** Reads a property's value back from {@code Property.text}, for keyset cursors. */
    private String parser(Prop p) {
        return MoneyTypes.isMoney(p.type())
            ? "s -> " + MoneyTypes.COLUMNS + ".parse(s, " + q(MoneyTypes.inCurrency(p.element())) + ")" : parser(p.type());
    }

    /** {@code , binder} when a property sends something other than its value: a code, or an amount. */
    private String binder(Prop p) {
        if (MoneyTypes.isMoney(p.type())) {
            return ", v -> " + MoneyTypes.COLUMNS + ".amount(v, " + q(MoneyTypes.inCurrency(p.element())) + ")";
        }
        if (MoneyTypes.isCurrency(p.type())) {
            return ", " + MoneyTypes.COLUMNS + "::code";
        }
        return StoredEnums.info(env, p.type()).map(info -> ", " + info.mapping() + "::code").orElse("");
    }

    private String reader(Prop p) {
        return MoneyTypes.isMoney(p.type()) ? "(row, c) -> " + p.codec().read("c") : reader(p.type());
    }

    /** A {@code Property.Reader} for a column, reading SQL null as null: {@code (row, c) -> ...}. */
    private String reader(TypeMirror type) {
        TypeMirror boxed = boxed(type);
        Codec codec = boxed.toString().equals("java.lang.Float")
            ? new Codec("row.getObject(%c, java.lang.Float.class)", "%v", "real") : plainCodec(boxed);
        return "(row, c) -> " + codec.read("c");
    }

    /** {@code sales.order_items} as {@code order_items}. */
    private static String bare(String table) {
        int dot = table.lastIndexOf('.');
        return (dot < 0 ? table : table.substring(dot + 1)).toLowerCase(Locale.ROOT);
    }

    /** Reads a value back from {@code Property.text}, for keyset cursors. */
    private String parser(TypeMirror type) {
        if (env.getTypeUtils().asElement(type) instanceof TypeElement element && element.getKind() == ElementKind.ENUM) {
            return element.getQualifiedName() + "::valueOf";
        }
        return switch (boxed(type).toString()) {
            case "java.util.UUID" -> "java.util.UUID::fromString";
            case MoneyTypes.CURRENCY -> "dev.blackmarlin.money.Currency::of";
            case "java.lang.Integer" -> "Integer::valueOf";
            case "java.lang.Long" -> "Long::valueOf";
            case "java.lang.Short" -> "Short::valueOf";
            case "java.lang.Double" -> "Double::valueOf";
            case "java.lang.Float" -> "Float::valueOf";
            case "java.lang.Boolean" -> "Boolean::valueOf";
            case "java.math.BigDecimal" -> "java.math.BigDecimal::new";
            case "java.time.Instant" -> "java.time.Instant::parse";
            case "java.time.OffsetDateTime" -> "java.time.OffsetDateTime::parse";
            case "java.time.LocalDate" -> "java.time.LocalDate::parse";
            case "java.time.LocalDateTime" -> "java.time.LocalDateTime::parse";
            case "java.time.LocalTime" -> "java.time.LocalTime::parse";
            default -> throw new IllegalStateException("no parser for " + type);
        };
    }

    // ------------------------------------------------------------------ SQL text

    /** JDBC SQL with {@code ?} placeholders as Postgres writes it: {@code $1}, {@code $2}, outside quotes and comments. */
    static String dollars(String sql) {
        StringBuilder out = new StringBuilder();
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\'' || c == '"') {
                int end = sql.indexOf(c, i + 1);
                end = end < 0 ? sql.length() - 1 : end;
                out.append(sql, i, end + 1);
                i = end;
            } else if (c == '-' && sql.startsWith("--", i)) {
                int end = sql.indexOf('\n', i);
                end = end < 0 ? sql.length() - 1 : end;
                out.append(sql, i, end + 1);
                i = end;
            } else if (c == '/' && sql.startsWith("/*", i)) {
                int end = sql.indexOf("*/", i + 2);
                end = end < 0 ? sql.length() - 1 : end + 1;
                out.append(sql, i, end + 1);
                i = end;
            } else if (c == '?' && sql.startsWith("??", i)) {
                out.append('?');
                i++;
            } else if (c == '?') {
                out.append('$').append(++n);
            } else {
                out.append(c);
            }
        }
        String text = out.toString().strip();
        return text.endsWith(";") ? text.substring(0, text.length() - 1).strip() : text;
    }

    /** SQL with {@code :name} turned into {@code ?}, and the names in order. */
    private record Parsed(String sql, List<String> names) {
    }

    /** Replaces {@code :name} outside quotes, leaving {@code ::type} casts alone. */
    static Parsed named(String sql) {
        StringBuilder out = new StringBuilder();
        List<String> names = new ArrayList<>();
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                out.append(c);
                if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                out.append(c);
                continue;
            }
            if (c == ':' && i + 1 < sql.length() && sql.charAt(i + 1) == ':') {
                out.append("::");
                i++;
                continue;
            }
            if (c == ':' && i + 1 < sql.length() && Character.isJavaIdentifierStart(sql.charAt(i + 1))) {
                int end = i + 1;
                while (end < sql.length() && Character.isJavaIdentifierPart(sql.charAt(end))) {
                    end++;
                }
                names.add(sql.substring(i + 1, end));
                out.append('?');
                i = end - 1;
                continue;
            }
            out.append(c);
        }
        return new Parsed(out.toString().replaceAll("\\s+", " ").strip(), names);
    }

    // ------------------------------------------------------------------ helpers

    private VariableElement trailing(List<VariableElement> params, String type) {
        for (int i = params.size() - 1; i >= 0 && i >= params.size() - 2; i--) {
            if (params.get(i).asType().toString().equals(type)) {
                return params.remove(i);
            }
        }
        return null;
    }

    private TypeMirror collectionItem(TypeMirror type) {
        if (!(type instanceof DeclaredType declared) || declared.getTypeArguments().size() != 1) {
            return null;
        }
        TypeElement collection = env.getElementUtils().getTypeElement("java.util.Collection");
        if (!env.getTypeUtils().isAssignable(env.getTypeUtils().erasure(type), env.getTypeUtils().erasure(collection.asType()))) {
            return null;
        }
        return declared.getTypeArguments().getFirst();
    }

    private boolean assignable(TypeMirror from, TypeMirror to) {
        return env.getTypeUtils().isAssignable(boxed(from), boxed(to));
    }

    private TypeMirror boxed(TypeMirror type) {
        return type.getKind().isPrimitive()
            ? env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).asType() : type;
    }

    private void write(TypeElement repo, TypeElement entity, String impl, String source) {
        try {
            var file = env.getFiler().createSourceFile(impl, repo, entity);
            try (java.io.Writer writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException e) {
            env.getMessager().printMessage(javax.tools.Diagnostic.Kind.ERROR, "Cannot write " + impl + ": " + e.getMessage(), repo);
        }
    }

    /** {@code " (did you mean x?)"} when a component name is close to what was written. */
    static String closest(String attempt, List<String> names) {
        String best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (String name : names) {
            int d = distance(attempt.toLowerCase(Locale.ROOT), name.toLowerCase(Locale.ROOT));
            if (d < bestDistance) {
                best = name;
                bestDistance = d;
            }
        }
        return best != null && bestDistance <= Math.max(2, attempt.length() / 3) ? " (did you mean " + best + "?)" : "";
    }

    private static int distance(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return prev[b.length()];
    }

    static List<String> camel(String text) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("[A-Z][a-z0-9]*|[a-z0-9]+").matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
        return out;
    }

    static String snake(String name) {
        return name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").replaceAll("([A-Z])([A-Z][a-z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    /** {@code customer_id} as {@code customerId}. */
    private static String lowerCamel(String column) {
        StringBuilder out = new StringBuilder();
        boolean up = false;
        for (char ch : column.toCharArray()) {
            if (ch == '_') {
                up = true;
            } else {
                out.append(up ? Character.toUpperCase(ch) : ch);
                up = false;
            }
        }
        return out.toString();
    }

    private static String decapitalize(String s) {
        return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
    }

    private static String constantName(String method) {
        return snake(method).toUpperCase(Locale.ROOT);
    }

    static String q(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private static boolean has(Element element, String annotation) {
        return annotation(element, annotation) != null;
    }

    private static AnnotationMirror annotation(Element element, String type) {
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            if (((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().contentEquals(type)) {
                return mirror;
            }
        }
        return null;
    }

    private Object value(AnnotationMirror mirror, String key) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> entry
            : env.getElementUtils().getElementValuesWithDefaults(mirror).entrySet()) {
            if (entry.getKey().getSimpleName().contentEquals(key)) {
                return entry.getValue().getValue();
            }
        }
        return null;
    }

    private String stringValue(AnnotationMirror mirror, String key) {
        Object v = value(mirror, key);
        return v == null ? "" : v.toString();
    }
}
