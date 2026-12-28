package dev.blackmarlin.processor;

import java.io.IOException;
import java.io.Writer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.tools.JavaFileObject;
import org.bson.Document;

/** Generates record codecs and MongoDB repository implementations. */
final class MongoRepositoryGenerator {
    static final String PACKAGE = "dev.blackmarlin.mongo.";
    static final String DOCUMENT = PACKAGE + "Document";
    static final String REPOSITORY = PACKAGE + "Repository";
    static final String MONGO = PACKAGE + "Mongo";
    static final String CRUD = PACKAGE + "CrudRepository";
    static final String SOFT_DELETE = PACKAGE + "SoftDeleteRepository";
    static final String TENANTS = PACKAGE + "MongoTenants";
    static final String REF = PACKAGE + "Ref";
    static final String QUERY = PACKAGE + "Query";
    static final String AGGREGATE = PACKAGE + "Aggregate";
    static final String CREATED_AT = PACKAGE + "CreatedAt";
    static final String UPDATED_AT = PACKAGE + "UpdatedAt";
    static final String CREATED_BY = PACKAGE + "CreatedBy";
    static final String UPDATED_BY = PACKAGE + "UpdatedBy";
    static final String DELETED_AT = PACKAGE + "DeletedAt";
    static final String TENANT_ID = PACKAGE + "TenantId";
    static final String VERSION = PACKAGE + "Version";
    static final String ENCRYPT = PACKAGE + "Encrypt";

    record Result(String implName, boolean tenants, boolean softDelete) {}

    private record Field(RecordComponentElement component, String name, TypeMirror type, boolean id) {
        String javaName() { return component.getSimpleName().toString(); }
    }

    private record Entity(TypeElement type, String simple, String qualified, String collection,
                          List<Field> fields, Field id) {
        Optional<Field> field(String name) {
            return fields.stream().filter(f -> f.javaName().equals(name)).findFirst();
        }
    }

    private final ProcessingEnvironment env;
    private final Validation validation;
    private final Map<String, Entity> entities = new HashMap<>();
    private final Set<String> codecs = new HashSet<>();
    private final Map<String, Optional<Result>> repositories = new HashMap<>();
    private final Map<String, String> collections = new HashMap<>();
    private final MongoCatalog catalog = new MongoCatalog();

    MongoRepositoryGenerator(ProcessingEnvironment env, Validation validation) {
        this.env = env;
        this.validation = validation;
    }

    /** The generated codec of a {@code @Document} record, such as {@code shop.Order_Codec}. */
    String codecName(TypeElement document) {
        return generatedName(document, "_Codec");
    }

    /** The collection a {@code @Document} record names, or null when it isn't one. */
    String collectionOf(TypeElement document) {
        AnnotationMirror mirror = annotation(document, DOCUMENT);
        return mirror == null || document.getKind() != ElementKind.RECORD ? null : string(mirror, "value");
    }

    /** Writes {@code marlin-mongo.json} for the Dev UI, when the app has documents. */
    void writeCatalog() {
        catalog.write(env);
    }

    static boolean applies(TypeElement type) {
        return has(type, REPOSITORY);
    }

    boolean ensureDocument(TypeElement type, BiConsumer<Element, String> fail) {
        Entity entity = entity(type, fail);
        return entity != null && ensureCodec(entity, fail);
    }

    Optional<Result> ensureRepository(TypeElement repo, BiConsumer<Element, String> fail) {
        String name = repo.getQualifiedName().toString();
        if (!repositories.containsKey(name)) repositories.put(name, generate(repo, fail));
        return repositories.get(name);
    }

    private Optional<Result> generate(TypeElement repo, BiConsumer<Element, String> fail) {
        String simple = repo.getSimpleName().toString();
        if (repo.getKind() != ElementKind.INTERFACE || !repo.getTypeParameters().isEmpty()) {
            fail.accept(repo, "@Repository goes on a non-generic interface. Make " + simple + " an interface.");
            return Optional.empty();
        }
        DeclaredType base = null;
        boolean softDelete = false;
        for (TypeMirror parent : repo.getInterfaces()) {
            if (parent instanceof DeclaredType declared) {
                String parentName = ((TypeElement) declared.asElement()).getQualifiedName().toString();
                if (parentName.equals(CRUD) || parentName.equals(SOFT_DELETE)) {
                    base = declared;
                    softDelete = parentName.equals(SOFT_DELETE);
                    break;
                }
            }
        }
        if (base == null || base.getTypeArguments().size() != 2
                || !(env.getTypeUtils().asElement(base.getTypeArguments().getFirst()) instanceof TypeElement type)) {
            fail.accept(repo, simple + " has @Repository but doesn't extend dev.blackmarlin.mongo.CrudRepository<Document, Id>"
                + " or SoftDeleteRepository<Document, Id>. Add that interface with the document record and its @Id type.");
            return Optional.empty();
        }
        Entity entity = entity(type, fail);
        if (entity == null || !ensureCodec(entity, fail)) return Optional.empty();
        if (softDelete && entity.fields().stream().noneMatch(f -> annotation(f.component(), DELETED_AT) != null)) {
            fail.accept(repo, simple + " extends SoftDeleteRepository, but " + entity.simple() + " has no @DeletedAt component."
                + " Add a nullable Instant or Date @DeletedAt, or extend CrudRepository instead.");
            return Optional.empty();
        }
        if (!env.getTypeUtils().isSameType(boxed(entity.id().type()), base.getTypeArguments().get(1))) {
            fail.accept(repo, simple + " uses " + MarlinProcessor.simple(base.getTypeArguments().get(1).toString()) + " as its id, but "
                + entity.simple() + " declares " + MarlinProcessor.simple(boxed(entity.id().type()).toString())
                + ". Use the document's @Id type in CrudRepository.");
            return Optional.empty();
        }
        if (!derivedMethods(repo, entity, fail)) return Optional.empty();
        String generated = generatedName(repo, "_Impl");
        writeRepository(repo, entity, generated, softDelete, fail);
        return Optional.of(new Result(generated, needsTenants(entity, new HashSet<>()), softDelete));
    }

    private Entity entity(TypeElement type, BiConsumer<Element, String> fail) {
        String qualified = type.getQualifiedName().toString();
        if (entities.containsKey(qualified)) return entities.get(qualified);
        AnnotationMirror document = annotation(type, DOCUMENT);
        if (type.getKind() != ElementKind.RECORD || document == null) {
            fail.accept(type, type.getSimpleName() + " is a Mongo repository's document, but it isn't a record annotated"
                + " with @dev.blackmarlin.mongo.Document(\"collection\"). Add that annotation.");
            entities.put(qualified, null);
            return null;
        }
        MoneyTypes.warnFloats(env, type);
        String collection = string(document, "value");
        if (collection.isBlank() || collection.contains("\u0000") || collection.contains("/")
                || collection.contains("\\") || collection.contains("$") || collection.startsWith("system.")) {
            fail.accept(type, "@Document on " + type.getSimpleName() + " needs a nonempty collection name other than system.*"
                + " and without /, \\ or $. Change the collection name.");
            entities.put(qualified, null);
            return null;
        }
        String previous = collections.putIfAbsent(collection, qualified);
        if (previous != null && !previous.equals(qualified)) {
            fail.accept(type, type.getSimpleName() + " and " + MarlinProcessor.simple(previous)
                + " both use MongoDB collection " + collection + ". Give each record its own collection.");
            entities.put(qualified, null);
            return null;
        }
        List<Field> fields = new ArrayList<>();
        List<Field> ids = new ArrayList<>();
        boolean ok = true;
        Set<String> storedNames = new HashSet<>();
        Map<String, String> hashes = new HashMap<>();
        for (RecordComponentElement component : type.getRecordComponents()) {
            TypeMirror value = component.asType();
            boolean id = annotation(component, PACKAGE + "Id") != null;
            AnnotationMirror reference = annotation(component, REF);
            if (reference != null) {
                TypeElement referenced = referencedType(reference);
                if (referenced == null || !env.getTypeUtils().isSameType(value, referenced.asType())) {
                    fail.accept(component, "@Ref on " + type.getSimpleName() + "." + component.getSimpleName()
                        + " must name the same @Document record used by the component. Use @Ref(Customer.class) Customer customer.");
                    ok = false;
                } else if (annotation(referenced, DOCUMENT) == null) {
                    fail.accept(component, "@Ref on " + type.getSimpleName() + "." + component.getSimpleName()
                        + " names a type without @Document. Add @Document to the referenced record.");
                    ok = false;
                }
            } else if (!supported(value, new HashSet<>())) {
                fail.accept(component, "MongoDB component " + type.getSimpleName() + "." + component.getSimpleName()
                    + " has unsupported type " + value + ". Use a scalar, enum, non-recursive record, or List of those types."
                    + " For recursive records, store references by id.");
                ok = false;
            }
            AnnotationMirror named = annotation(component, PACKAGE + "Field");
            if (annotation(component, RepositoryGenerator.D + "Column") != null) {
                fail.accept(component, "@Column on " + type.getSimpleName() + "." + component.getSimpleName() + " is for table"
                    + " columns, and MongoDB documents have fields. Name the field with @Field(\"...\") from"
                    + " dev.blackmarlin.mongo, and set sizes in the document's validator.");
                ok = false;
            }
            if (id && named != null) {
                fail.accept(component, "@Id on " + type.getSimpleName() + "." + component.getSimpleName()
                    + " is always stored as MongoDB's _id. Remove @Field from the id component.");
                ok = false;
            }
            String fieldName = id ? "_id" : named == null ? component.getSimpleName().toString() : string(named, "value");
            if (fieldName.isBlank() || fieldName.contains("\u0000") || fieldName.startsWith("$") || fieldName.contains(".")) {
                fail.accept(component, "@Field on " + type.getSimpleName() + "." + component.getSimpleName()
                    + " must be a nonempty MongoDB field name without dots or a leading $. Change the field name.");
                ok = false;
            }
            if (!storedNames.add(fieldName)) {
                fail.accept(component, hashes.containsKey(fieldName)
                    ? type.getSimpleName() + "." + hashes.get(fieldName) + " is searchable, so its hash is stored as " + fieldName
                        + ", but another component uses that name. Rename one with @Field."
                    : type.getSimpleName() + " stores two components as " + fieldName + ". Give them different @Field names.");
                ok = false;
            }
            AnnotationMirror encrypt = annotation(component, ENCRYPT);
            if (encrypt != null) {
                ok &= checkEncrypted(type, component, value, id, reference != null, fail);
                if (bool(encrypt, "searchable")) hashes.put(fieldName + "_idx", component.getSimpleName().toString());
                if (bool(encrypt, "searchable") && !storedNames.add(fieldName + "_idx")) {
                    fail.accept(component, type.getSimpleName() + "." + component.getSimpleName() + " is searchable, so its hash is"
                        + " stored as " + fieldName + "_idx, but another component uses that name. Rename one with @Field.");
                    ok = false;
                }
            }
            Field field = new Field(component, fieldName, value, id);
            validateSystemField(field, fail);
            fields.add(field);
            if (id) {
                ids.add(field);
                if (!isIdType(value)) {
                    fail.accept(component, "@Id on " + type.getSimpleName() + "." + component.getSimpleName()
                        + " must be ObjectId, UUID or String. Change its type.");
                    ok = false;
                }
            }
        }
        for (String marker : List.of(CREATED_AT, UPDATED_AT, CREATED_BY, UPDATED_BY, DELETED_AT, TENANT_ID, VERSION)) {
            List<? extends RecordComponentElement> marked = type.getRecordComponents().stream()
                .filter(component -> annotation(component, marker) != null).toList();
            if (marked.size() > 1) {
                fail.accept(type, type.getSimpleName() + " has more than one @" + MarlinProcessor.simple(marker)
                    + " component. Keep at most one " + MarlinProcessor.simple(marker) + " field per document.");
                ok = false;
            }
        }
        if (ids.size() != 1) {
            fail.accept(type, type.getSimpleName() + " needs exactly one @dev.blackmarlin.mongo.Id component. Mark the id, or add it.");
            ok = false;
        }
        Entity result = ok ? new Entity(type, type.getSimpleName().toString(), qualified, collection, List.copyOf(fields), ids.getFirst()) : null;
        entities.put(qualified, result);
        return result;
    }

    /** The checks on an {@code @Encrypt} component of a {@code @Document} record. */
    private boolean checkEncrypted(TypeElement type, RecordComponentElement component, TypeMirror value, boolean id,
                                   boolean reference, BiConsumer<Element, String> fail) {
        String name = type.getSimpleName() + "." + component.getSimpleName();
        if (id || reference || List.of(CREATED_AT, UPDATED_AT, CREATED_BY, UPDATED_BY, DELETED_AT, TENANT_ID, VERSION).stream()
                .anyMatch(marker -> annotation(component, marker) != null)) {
            fail.accept(component, "@Encrypt on " + name + " can't go on an @Id, @Ref or system field, because Marlin reads"
                + " those to find and scope documents. Encrypt another component, or remove @Encrypt.");
            return false;
        }
        if (!List.of("java.lang.String", "byte[]").contains(raw(value))) {
            fail.accept(component, "@Encrypt on " + name + " needs a String or byte[] component, not "
                + MarlinProcessor.simple(value.toString()) + ". Store the value as a String (such as its JSON), or remove @Encrypt.");
            return false;
        }
        return true;
    }

    private Entity embedded(TypeElement type, BiConsumer<Element, String> fail) {
        String qualified = type.getQualifiedName().toString();
        if (entities.containsKey(qualified)) return entities.get(qualified);
        if (type.getKind() != ElementKind.RECORD) {
            fail.accept(type, "Embedded MongoDB values must be records. Change " + type.getSimpleName() + " to a record.");
            entities.put(qualified, null);
            return null;
        }
        List<Field> fields = new ArrayList<>();
        Set<String> storedNames = new HashSet<>();
        for (RecordComponentElement component : type.getRecordComponents()) {
            AnnotationMirror named = annotation(component, PACKAGE + "Field");
            String name = named == null ? component.getSimpleName().toString() : string(named, "value");
            if (annotation(component, PACKAGE + "Id") != null) {
                fail.accept(component, "Embedded MongoDB records cannot declare @Id. Put @Id on the @Document record instead.");
                entities.put(qualified, null);
                return null;
            }
            if (annotation(component, ENCRYPT) != null) {
                fail.accept(component, "@Encrypt on " + type.getSimpleName() + "." + component.getSimpleName() + " is on an embedded"
                    + " record. Put @Encrypt on a String or byte[] component of the @Document record itself.");
                entities.put(qualified, null);
                return null;
            }
            if (!repeated(component, PACKAGE + "Index").isEmpty() || !repeated(component, PACKAGE + "Unique").isEmpty()) {
                fail.accept(component, "Indexes belong to the @Document record, not an embedded component. Declare the index on the document.");
                entities.put(qualified, null);
                return null;
            }
            if (name.isBlank() || name.indexOf(0) >= 0 || name.startsWith("$") || name.contains(".")) {
                fail.accept(component, "@Field on embedded component " + type.getSimpleName() + "." + component.getSimpleName()
                    + " must be a nonempty MongoDB field name without dots or a leading $. Change the field name.");
                entities.put(qualified, null);
                return null;
            }
            if (!storedNames.add(name)) {
                fail.accept(component, "Embedded record " + type.getSimpleName() + " stores two components as " + name
                    + ". Give them different @Field names.");
                entities.put(qualified, null);
                return null;
            }
            if (!supported(component.asType(), new HashSet<>())) {
                fail.accept(component, "Embedded component " + type.getSimpleName() + "." + component.getSimpleName()
                    + " has unsupported MongoDB type " + component.asType() + ". Use a scalar, enum, non-recursive record or list."
                    + " For recursive records, store references by id.");
                entities.put(qualified, null);
                return null;
            }
            fields.add(new Field(component, name, component.asType(), false));
        }
        Entity result = new Entity(type, type.getSimpleName().toString(), qualified, "", List.copyOf(fields), null);
        entities.put(qualified, result);
        return result;
    }

    private void validateSystemField(Field field, BiConsumer<Element, String> fail) {
        RecordComponentElement component = field.component();
        List<String> marked = List.of(CREATED_AT, UPDATED_AT, CREATED_BY, UPDATED_BY, DELETED_AT, TENANT_ID, VERSION)
            .stream().filter(name -> annotation(component, name) != null).toList();
        if (annotation(component, REF) != null && (field.id() || !marked.isEmpty())) {
            fail.accept(component, "@Ref can't be combined with @Id or a MongoDB system-field annotation. Keep the reference component separate.");
        }
        if (marked.size() > 1 || field.id() && !marked.isEmpty()) {
            fail.accept(component, "" + field.component().getSimpleName() + " has overlapping MongoDB system-field annotations. Keep one marker per component.");
        }
        String type = field.type().toString();
        if ((annotation(component, CREATED_AT) != null || annotation(component, UPDATED_AT) != null
                || annotation(component, DELETED_AT) != null)
                && !List.of("java.time.Instant", "java.util.Date").contains(type)) {
            fail.accept(component, "@CreatedAt, @UpdatedAt and @DeletedAt need Instant or Date components. Change "
                + component.getSimpleName() + " to one of those types.");
        }
        if (annotation(component, DELETED_AT) != null
                && (field.type().getKind().isPrimitive() || Validation.requires(validation.constraints(component)))) {
            fail.accept(component, "@DeletedAt must be nullable. Remove @NotNull and use Instant or Date.");
        }
        if ((annotation(component, CREATED_BY) != null || annotation(component, UPDATED_BY) != null || annotation(component, TENANT_ID) != null)
                && !List.of("java.lang.String", "java.util.UUID", "java.lang.Long", "long").contains(type)) {
            fail.accept(component, "@CreatedBy, @UpdatedBy and @TenantId need String, UUID or Long components. Change "
                + component.getSimpleName() + " to one of those types.");
        }
        if (annotation(component, VERSION) != null && !List.of("int", "java.lang.Integer", "long", "java.lang.Long").contains(type)) {
            fail.accept(component, "@Version needs an int or long component. Change " + component.getSimpleName() + " to one of those types.");
        }
    }

    private TypeElement referencedType(AnnotationMirror reference) {
        Object value = values(reference).get("value");
        return value instanceof TypeMirror mirror && env.getTypeUtils().asElement(mirror) instanceof TypeElement type ? type : null;
    }

    private boolean ensureCodec(Entity entity, BiConsumer<Element, String> fail) {
        String name = generatedName(entity.type(), "_Codec");
        if (codecs.contains(name) || env.getElementUtils().getTypeElement(name) != null) return true;
        codecs.add(name);
        boolean ok = true;
        for (Field field : entity.fields()) {
            TypeElement nested = recordType(field.type());
            if (nested != null) {
                Entity held = annotation(field.component(), REF) != null || annotation(nested, DOCUMENT) != null
                    ? entity(nested, fail) : embedded(nested, fail);
                ok &= held != null && ensureCodec(held, fail);
                if (nested.equals(entity.type()) && annotation(field.component(), REF) == null) {
                    fail.accept(field.component(), "MongoDB record " + entity.simple() + " embeds itself. Store references by id.");
                    ok = false;
                }
            }
        }
        if (validation.needsValidator(entity.type())) {
            ok &= validation.ensureValidator(entity.type(), entity.type(), fail::accept);
        }
        if (!ok) {
            codecs.remove(name);
            return false;
        }
        writeCodec(entity, name, fail);
        writeMetamodel(entity, fail);
        return true;
    }

    private boolean derivedMethods(TypeElement repo, Entity entity, BiConsumer<Element, String> fail) {
        boolean ok = true;
        for (Element member : env.getElementUtils().getAllMembers(repo)) {
            if (!(member instanceof ExecutableElement method) || !method.getModifiers().contains(Modifier.ABSTRACT)
                    || Set.of(CRUD, SOFT_DELETE).contains(((TypeElement) method.getEnclosingElement()).getQualifiedName().toString())) continue;
            String name = method.getSimpleName().toString();
            boolean query = annotation(method, QUERY) != null;
            boolean aggregate = annotation(method, AGGREGATE) != null;
            if (query && aggregate) {
                fail.accept(method, name + " has both @Query and @Aggregate. Keep one query annotation.");
                ok = false;
                continue;
            }
            if (query) {
                ok &= checkQuery(method, entity, fail);
                continue;
            }
            if (aggregate) {
                ok &= checkAggregate(method, entity, fail);
                continue;
            }
            if (!name.startsWith("findBy")) {
                fail.accept(method, "Mongo repository method " + name + " must be a derived findBy query. Use findByComponent"
                    + " and supported And conditions, or remove the method.");
                ok = false;
                continue;
            }
            TypeMirror returned = method.getReturnType();
            String returnName = returned instanceof DeclaredType d && d.asElement() instanceof TypeElement t
                ? t.getQualifiedName().toString() : "";
            boolean page = returnName.equals(PACKAGE + "Page");
            boolean optional = returnName.equals("java.util.Optional");
            boolean list = returnName.equals("java.util.List");
            TypeMirror held = page || optional || list
                ? returned instanceof DeclaredType d && !d.getTypeArguments().isEmpty() ? d.getTypeArguments().getFirst() : returned
                : returned;
            if (!env.getTypeUtils().isSameType(held, entity.type().asType())) {
                fail.accept(method, name + " must return Optional<" + entity.simple() + ">, List<" + entity.simple()
                    + "> or Page<" + entity.simple() + ">.");
                ok = false;
            }
            if (!(page || optional || list)) {
                fail.accept(method, name + " must return Optional<" + entity.simple() + ">, List<" + entity.simple()
                    + "> or Page<" + entity.simple() + ">. Wrap the result in one of those types.");
                ok = false;
            }
            List<String> parts = parseFinder(name.substring("findBy".length()), entity);
            if (parts == null) {
                String unknown = unknownPart(name.substring("findBy".length()), entity);
                List<String> components = entity.fields().stream().map(Field::javaName).toList();
                fail.accept(method, name + " refers to '" + unknown + "', which isn't a component of " + entity.simple()
                    + RepositoryGenerator.closest(unknown, components) + ". Components: " + String.join(", ", components)
                    + ". Join conditions with And, each a component with an optional After, Before, GreaterThan, LessThan,"
                    + " GreaterThanEqual, LessThanEqual or In.");
                ok = false;
                continue;
            }
            int expected = parts.size() + (page ? 1 : 0);
            if (method.getParameters().size() != expected) {
                fail.accept(method, name + " needs " + parts.size() + " condition parameter"
                    + (parts.size() == 1 ? "" : "s") + (page ? " followed by PageRequest." : "."));
                ok = false;
                continue;
            }
            if (page && !method.getParameters().getLast().asType().toString().equals(PACKAGE + "PageRequest")) {
                fail.accept(method, name + " returns a Page, so its last parameter must be dev.blackmarlin.mongo.PageRequest.");
                ok = false;
            }
            for (int i = 0; i < parts.size(); i++) {
                Field field = entity.field(fieldPart(parts.get(i))).orElseThrow();
                if (MoneyTypes.isMoney(field.type()) && MoneyTypes.inCurrency(field.component()) == null
                    && !List.of("", "In").contains(operator(parts.get(i)))) {
                    fail.accept(method, name + " compares " + entity.simple() + "." + field.javaName() + ", which holds amounts"
                        + " in several currencies, so greater and less than would mix them. Add @InCurrency(\"NGN\") (with"
                        + " your currency) to the component, or compare a BigDecimal amount component.");
                    ok = false;
                    continue;
                }
                if (encrypted(field) && (!searchable(field) || !List.of("", "In").contains(operator(parts.get(i))))) {
                    fail.accept(method, name + " compares " + entity.simple() + "." + field.javaName() + ", which is encrypted."
                        + (searchable(field) ? " Only exact matches work on it: use findBy" + cap(field.javaName()) + " or findBy"
                            + cap(field.javaName()) + "In." : " Add @Encrypt(searchable = true) to find by exact value, or remove the method."));
                    ok = false;
                    continue;
                }
                TypeMirror expectedType = operator(parts.get(i)).equals("In")
                    ? env.getElementUtils().getTypeElement("java.util.List").asType() : field.type();
                // Erased, so List<String> matches the List an In finder takes.
                if (!env.getTypeUtils().isAssignable(env.getTypeUtils().erasure(boxed(method.getParameters().get(i).asType())),
                        env.getTypeUtils().erasure(boxed(expectedType)))) {
                    fail.accept(method.getParameters().get(i), name + " parameter " + method.getParameters().get(i).getSimpleName()
                        + " must have type " + MarlinProcessor.simple(expectedType.toString()) + " for " + field.javaName() + ".");
                    ok = false;
                }
            }
        }
        return ok;
    }

    private boolean checkQuery(ExecutableElement method, Entity entity, BiConsumer<Element, String> fail) {
        String name = method.getSimpleName().toString();
        AnnotationMirror query = annotation(method, QUERY);
        String template = string(query, "value");
        String returnName = raw(method.getReturnType());
        boolean list = returnName.equals("java.util.List");
        boolean optional = returnName.equals("java.util.Optional");
        boolean page = returnName.equals(PACKAGE + "Page");
        TypeMirror held = list || optional || page
            ? method.getReturnType() instanceof DeclaredType declared && !declared.getTypeArguments().isEmpty()
                ? declared.getTypeArguments().getFirst() : method.getReturnType()
            : method.getReturnType();
        boolean ok = true;
        if (!(list || optional || page) || !env.getTypeUtils().isSameType(held, entity.type().asType())) {
            fail.accept(method, "@Query on " + name + " must return List<" + entity.simple() + ">, Optional<" + entity.simple()
                + "> or Page<" + entity.simple() + ">. Change its result type.");
            ok = false;
        }
        int parameterCount = method.getParameters().size() - (page ? 1 : 0);
        if (page && !method.getParameters().getLast().asType().toString().equals(PACKAGE + "PageRequest")) {
            fail.accept(method, "@Query on " + name + " returns Page, so its last parameter must be dev.blackmarlin.mongo.PageRequest.");
            ok = false;
        }
        Document parsed = parseTemplate(template, method, parameterCount, fail);
        if (parsed == null) return false;
        ok &= checkQueryFields(parsed, entity, method, fail);
        return ok;
    }

    private boolean checkAggregate(ExecutableElement method, Entity entity, BiConsumer<Element, String> fail) {
        String name = method.getSimpleName().toString();
        List<String> stages = texts(annotation(method, AGGREGATE), "value");
        TypeMirror returned = method.getReturnType();
        TypeMirror held = returned instanceof DeclaredType declared && !declared.getTypeArguments().isEmpty()
            ? declared.getTypeArguments().getFirst() : returned;
        boolean entityResults = env.getTypeUtils().isSameType(held, entity.type().asType());
        boolean documentResults = held.toString().equals("org.bson.Document");
        boolean ok = true;
        if (!raw(returned).equals("java.util.List") || !(entityResults || documentResults)) {
            fail.accept(method, "@Aggregate on " + name + " must return List<" + entity.simple() + "> or List<org.bson.Document>."
                + " Change its result type.");
            ok = false;
        }
        if (stages.isEmpty()) {
            fail.accept(method, "@Aggregate on " + name + " needs at least one pipeline stage. Add a JSON stage.");
            return false;
        }
        Set<Integer> used = new HashSet<>();
        for (String stageText : stages) {
            Document stage = parseTemplate(stageText, method, method.getParameters().size(), fail, used);
            if (stage == null) { ok = false; continue; }
            if (stage.size() != 1 || !stage.keySet().iterator().next().startsWith("$")) {
                fail.accept(method, "@Aggregate stage " + stageText + " must be one MongoDB stage such as {$match: {...}}.");
                ok = false;
                continue;
            }
            String operator = stage.keySet().iterator().next();
            Object body = stage.get(operator);
            if (operator.equals("$match") && body instanceof Document filter) {
                ok &= checkQueryFields(filter, entity, method, fail);
            } else {
                ok &= checkAggregateFields(operator, body, entity, method, fail);
            }
        }
        ok &= checkParameters(method, used, method.getParameters().size(), fail);
        return ok;
    }

    private Document parseTemplate(String template, Element owner, int parameters, BiConsumer<Element, String> fail) {
        Set<Integer> used = new HashSet<>();
        Document document = parseTemplate(template, owner, parameters, fail, used);
        if (document != null) checkParameters(owner, used, parameters, fail);
        return document;
    }

    private Document parseTemplate(String template, Element owner, int parameters, BiConsumer<Element, String> fail,
                                   Set<Integer> used) {
        StringBuilder safe = new StringBuilder();
        boolean quoted = false;
        boolean escaped = false;
        for (int i = 0; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (quoted) {
                safe.append(ch);
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') quoted = false;
            } else if (ch == '"') {
                quoted = true;
                safe.append(ch);
            } else if (ch == '?' && i + 1 < template.length() && Character.isDigit(template.charAt(i + 1))) {
                int start = ++i;
                while (i + 1 < template.length() && Character.isDigit(template.charAt(i + 1))) i++;
                int index;
                try { index = Integer.parseInt(template.substring(start, i + 1)); }
                catch (NumberFormatException error) { index = Integer.MAX_VALUE; }
                used.add(index);
                safe.append("null");
            } else {
                safe.append(ch);
            }
        }
        try {
            return Document.parse(safe.toString());
        } catch (RuntimeException error) {
            fail.accept(owner, "MongoDB query " + template + " isn't valid Extended JSON. Fix its braces, quotes and values.");
            return null;
        }
    }

    private boolean checkParameters(Element owner, Set<Integer> used, int count, BiConsumer<Element, String> fail) {
        boolean ok = true;
        String name = owner instanceof ExecutableElement method ? method.getSimpleName().toString() : owner.getSimpleName().toString();
        for (int index : used) {
            if (index >= count) {
                fail.accept(owner, "MongoDB query placeholder ?" + index + " has no method argument. Add it or remove the placeholder.");
                ok = false;
            }
        }
        for (int index = 0; index < count; index++) {
            if (!used.contains(index)) {
                fail.accept(owner, "MongoDB query on " + name + " doesn't use method argument " + index + ". Add ?" + index
                    + " to the query or remove that argument.");
                ok = false;
            }
        }
        return ok;
    }

    private boolean checkQueryFields(Document query, Entity entity, Element owner, BiConsumer<Element, String> fail) {
        return checkFilterDocument(query, entity, owner, fail);
    }

    private boolean checkFilterDocument(Document query, Entity entity, Element owner, BiConsumer<Element, String> fail) {
        boolean ok = true;
        for (Map.Entry<String, Object> entry : query.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (key.startsWith("$")) {
                if (value instanceof Document nested) ok &= checkFilterDocument(nested, entity, owner, fail);
                else if (value instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Document nested) ok &= checkFilterDocument(nested, entity, owner, fail);
                        else ok &= checkExpressionFields(item, entity, owner, fail);
                    }
                } else ok &= checkExpressionFields(value, entity, owner, fail);
                continue;
            }
            ok &= checkFieldPath(key, entity, owner, fail);
            Optional<Field> field = entity.fields().stream().filter(candidate -> candidate.name().equals(key)
                || candidate.javaName().equals(key)).findFirst();
            TypeElement nestedType = field.map(Field::type).map(this::recordType).orElse(null);
            if (nestedType != null && annotation(field.get().component(), REF) == null && value instanceof Document nested) {
                Entity nestedEntity = annotation(nestedType, DOCUMENT) == null ? embedded(nestedType, fail) : entity(nestedType, fail);
                if (nestedEntity != null) ok &= checkFilterDocument(nested, nestedEntity, owner, fail);
            } else {
                ok &= checkExpressionFields(value, entity, owner, fail);
            }
        }
        return ok;
    }

    private boolean checkAggregateFields(String operator, Object body, Entity entity, Element owner,
                                         BiConsumer<Element, String> fail) {
        boolean ok = true;
        if (operator.equals("$sort") && body instanceof Document sort) {
            for (String key : sort.keySet()) ok &= checkFieldPath(key, entity, owner, fail);
        } else if (operator.equals("$unset")) {
            List<String> names = body instanceof String single ? List.of(single)
                : body instanceof List<?> list ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of();
            for (String name : names) ok &= checkFieldPath(name, entity, owner, fail);
        } else if (operator.equals("$project") && body instanceof Document projection) {
            for (Map.Entry<String, Object> entry : projection.entrySet()) {
                Object value = entry.getValue();
                if (value instanceof Number number && (number.intValue() == 0 || number.intValue() == 1) && !entry.getKey().equals("_id")) {
                    ok &= checkFieldPath(entry.getKey(), entity, owner, fail);
                }
                ok &= checkExpressionFields(value, entity, owner, fail);
            }
        } else if (operator.equals("$lookup") && body instanceof Document lookup && lookup.get("localField") instanceof String local) {
            ok &= checkFieldPath(local, entity, owner, fail);
        } else {
            ok &= checkExpressionFields(body, entity, owner, fail);
        }
        return ok;
    }

    private boolean checkExpressionFields(Object value, Entity entity, Element owner, BiConsumer<Element, String> fail) {
        boolean ok = true;
        if (value instanceof String text && text.startsWith("$") && !text.startsWith("$$")) {
            ok &= checkFieldPath(text.substring(1), entity, owner, fail);
        } else if (value instanceof Document document) {
            for (Object nested : document.values()) ok &= checkExpressionFields(nested, entity, owner, fail);
        } else if (value instanceof List<?> list) {
            for (Object nested : list) ok &= checkExpressionFields(nested, entity, owner, fail);
        }
        return ok;
    }

    private boolean checkFieldPath(String path, Entity entity, Element owner, BiConsumer<Element, String> fail) {
        if (path.isBlank() || path.startsWith("$") || path.startsWith("_") && path.equals("_id")) return true;
        String first = path.split("\\.", 2)[0];
        Optional<Field> field = entity.fields().stream().filter(candidate -> candidate.name().equals(first)
            || candidate.javaName().equals(first) || candidate.id() && first.equals("_id")).findFirst();
        if (field.isEmpty()) {
            fail.accept(owner, "MongoDB query names unknown " + entity.simple() + " field " + first + ". Use one of "
                + entity.fields().stream().map(Field::javaName).toList() + ".");
            return false;
        }
        String[] pathParts = path.split("\\.");
        Field selected = field.get();
        for (int i = 1; i < pathParts.length; i++) {
            TypeElement nested = recordType(selected.type());
            if (nested == null || annotation(selected.component(), REF) != null) break;
            Entity nestedEntity = annotation(nested, DOCUMENT) == null ? embedded(nested, fail) : entity(nested, fail);
            if (nestedEntity == null) break;
            String part = pathParts[i];
            Optional<Field> next = nestedEntity.fields().stream().filter(candidate -> candidate.name().equals(part)
                || candidate.javaName().equals(part)).findFirst();
            if (next.isEmpty()) {
                fail.accept(owner, "MongoDB query names unknown " + nestedEntity.simple() + " field " + part + ". Use one of "
                    + nestedEntity.fields().stream().map(Field::javaName).toList() + ".");
                return false;
            }
            selected = next.get();
        }
        if (encrypted(field.get())) {
            fail.accept(owner, "MongoDB query reads " + entity.simple() + "." + field.get().javaName() + ", which is encrypted, so"
                + " MongoDB only sees its ciphertext. " + (searchable(field.get()) ? "Find it by exact value with findBy"
                    + cap(field.get().javaName()) + " or " + entity.simple() + "_." + field.get().javaName() + ".eq(...)."
                    : "Add @Encrypt(searchable = true) to find it by exact value, or leave it out of the query."));
            return false;
        }
        return true;
    }

    private void writeRepository(TypeElement repo, Entity entity, String generated, boolean softDelete, BiConsumer<Element, String> fail) {
        String pkg = env.getElementUtils().getPackageOf(repo).getQualifiedName().toString();
        String simple = MarlinProcessor.simple(generated);
        String codec = generatedName(entity.type(), "_Codec");
        boolean tenantScoped = needsTenants(entity, new HashSet<>());
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) s.append("package ").append(pkg).append(";\n\n");
        s.append("import com.mongodb.client.model.Filters;\nimport dev.blackmarlin.mongo.DocumentField;\nimport dev.blackmarlin.mongo.DocumentRepository;\n")
            .append("import dev.blackmarlin.mongo.Mongo;\nimport dev.blackmarlin.mongo.MongoTenants;\n")
            .append("import dev.blackmarlin.mongo.MongoQuery;\nimport dev.blackmarlin.mongo.Page;\nimport dev.blackmarlin.mongo.PageRequest;\n")
            .append("import dev.blackmarlin.mongo.Values;\nimport java.util.List;\nimport java.util.Map;\n\n")
            .append("@javax.annotation.processing.Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\n")
            // Public, so a module in another package can create it, as with SQL repositories.
            .append("public final class ").append(simple).append(" extends DocumentRepository<").append(entity.qualified()).append(", ")
            .append(entity.id().type()).append("> implements ").append(repo.getQualifiedName()).append(" {\n")
            .append("    public ").append(simple).append("(Mongo mongo").append(tenantScoped ? ", MongoTenants tenants" : "").append(") {\n")
            .append("        super(mongo, ").append(codec).append(".INSTANCE, ").append(MarlinProcessor.q(entity.collection()))
            .append(", ").append(codec).append(".schema(), ").append(codec).append(".indexes(), Map.of(")
            .append(entity.fields().stream().map(f -> MarlinProcessor.q(f.javaName()) + ", " + MarlinProcessor.q(f.name()))
                .collect(java.util.stream.Collectors.joining(", ")))
            .append("), List.of(")
            .append(entity.fields().stream().filter(f -> specialKind(f) != null).map(f -> "new DocumentField("
                + MarlinProcessor.q(f.javaName()) + ", " + MarlinProcessor.q(f.name()) + ", DocumentField.Kind." + specialKind(f)
                + ", " + f.type() + ".class)").collect(java.util.stream.Collectors.joining(", ")))
            .append("), ").append(tenantScoped ? "tenants" : "null").append(");\n    }\n\n");
        if (softDelete) {
            s.append("    @Override public boolean restoreById(").append(entity.id().type()).append(" id) { return restore(id); }\n")
                .append("    @Override public boolean purgeById(").append(entity.id().type()).append(" id) { return purge(id); }\n\n");
        }
        if (entity.id().type().toString().equals("org.bson.types.ObjectId")) {
            s.append("    @Override protected Object generatedId() { return new org.bson.types.ObjectId(); }\n\n");
        } else if (entity.id().type().toString().equals("java.util.UUID")) {
            s.append("    @Override protected Object generatedId() { return java.util.UUID.randomUUID().toString(); }\n\n");
        }
        List<MongoCatalog.Method> described = new ArrayList<>();
        java.util.LinkedHashSet<String> builtIn = new java.util.LinkedHashSet<>();
        for (Element member : env.getElementUtils().getAllMembers(repo)) {
            if (!(member instanceof ExecutableElement method) || !method.getModifiers().contains(Modifier.ABSTRACT)) continue;
            if (Set.of(CRUD, SOFT_DELETE).contains(((TypeElement) method.getEnclosingElement()).getQualifiedName().toString())) {
                builtIn.add(method.getSimpleName().toString());
                continue;
            }
            AnnotationMirror query = annotation(method, QUERY);
            AnnotationMirror aggregate = annotation(method, AGGREGATE);
            String implementation;
            String kind;
            String filterText = null;
            List<String> pipeline = List.of();
            if (query != null) {
                String template = string(query, "value");
                kind = "query";
                filterText = template;
                boolean page = raw(method.getReturnType()).equals(PACKAGE + "Page");
                List<String> args = method.getParameters().stream().limit(page ? method.getParameters().size() - 1 : method.getParameters().size())
                    .map(p -> p.getSimpleName().toString()).toList();
                String values = args.isEmpty() ? "" : ", " + String.join(", ", args);
                String filter = "MongoQuery.filter(" + MarlinProcessor.q(template) + values + ")";
                if (page) implementation = "page(" + filter + ", " + method.getParameters().getLast().getSimpleName() + ")";
                else if (raw(method.getReturnType()).equals("java.util.Optional")) implementation = "queryOne(" + MarlinProcessor.q(template) + values + ")";
                else implementation = "query(" + MarlinProcessor.q(template) + values + ")";
            } else if (aggregate != null) {
                kind = "aggregate";
                pipeline = texts(aggregate, "value");
                List<String> stages = texts(aggregate, "value").stream().map(MarlinProcessor::q).toList();
                String args = method.getParameters().stream().map(p -> p.getSimpleName().toString())
                    .collect(java.util.stream.Collectors.joining(", "));
                String values = args.isEmpty() ? "" : ", " + args;
                TypeMirror held = ((DeclaredType) method.getReturnType()).getTypeArguments().getFirst();
                implementation = (env.getTypeUtils().isSameType(held, entity.type().asType()) ? "aggregateEntities" : "aggregate")
                    + "(List.of(" + String.join(", ", stages) + ")" + values + ")";
            } else {
                String name = method.getSimpleName().toString();
                List<String> parts = parseFinder(name.substring("findBy".length()), entity);
                if (parts == null) continue;
                String returnName = raw(method.getReturnType());
                boolean page = returnName.equals(PACKAGE + "Page");
                boolean optional = returnName.equals("java.util.Optional");
                boolean list = returnName.equals("java.util.List");
                kind = "derived";
                List<String> filters = new ArrayList<>();
                List<String> shown = new ArrayList<>();
                for (int i = 0; i < parts.size(); i++) {
                    String part = parts.get(i);
                    Field field = entity.field(fieldPart(part)).orElseThrow();
                    String value = method.getParameters().get(i).getSimpleName().toString();
                    String wrapped;
                    if (encrypted(field)) {
                        String where = MarlinProcessor.q(entity.collection() + "." + field.name());
                        String index = MarlinProcessor.q(field.name() + "_idx");
                        filters.add(operator(part).equals("In")
                            ? "dev.blackmarlin.mongo.MongoEncryption.matchesAny(" + index + ", " + value + ", " + where + ")"
                            : "dev.blackmarlin.mongo.MongoEncryption.matches(" + index + ", " + value + ", " + where + ")");
                        shown.add(SchemaCheck.quote(field.name() + "_idx") + ": "
                            + (operator(part).equals("In") ? "{\"$in\": hash(?" + i + ")}" : "hash(?" + i + ")"));
                        continue;
                    }
                    if (operator(part).equals("In")) {
                        wrapped = "Values.map(" + value + ", item -> " + mongoWrite(field, "item") + ")";
                    } else {
                        wrapped = mongoWrite(field, value);
                    }
                    String call = switch (operator(part)) {
                        case "After", "GreaterThan" -> "Filters.gt(" + MarlinProcessor.q(field.name()) + ", " + wrapped + ")";
                        case "Before", "LessThan" -> "Filters.lt(" + MarlinProcessor.q(field.name()) + ", " + wrapped + ")";
                        case "GreaterThanEqual" -> "Filters.gte(" + MarlinProcessor.q(field.name()) + ", " + wrapped + ")";
                        case "LessThanEqual" -> "Filters.lte(" + MarlinProcessor.q(field.name()) + ", " + wrapped + ")";
                        case "In" -> "Filters.in(" + MarlinProcessor.q(field.name()) + ", " + wrapped + ")";
                        default -> "Filters.eq(" + MarlinProcessor.q(field.name()) + ", " + wrapped + ")";
                    };
                    filters.add(call);
                    String placeholder = "?" + i;
                    shown.add(SchemaCheck.quote(field.name()) + ": " + switch (operator(part)) {
                        case "After", "GreaterThan" -> "{\"$gt\": " + placeholder + "}";
                        case "Before", "LessThan" -> "{\"$lt\": " + placeholder + "}";
                        case "GreaterThanEqual" -> "{\"$gte\": " + placeholder + "}";
                        case "LessThanEqual" -> "{\"$lte\": " + placeholder + "}";
                        case "In" -> "{\"$in\": " + placeholder + "}";
                        default -> placeholder;
                    });
                }
                filterText = "{" + String.join(", ", shown) + "}";
                String filter = filters.size() == 1 ? filters.getFirst() : "Filters.and(" + String.join(", ", filters) + ")";
                implementation = list ? "list(" + filter + ", null)" : optional ? "first(" + filter + ")"
                    : page ? "page(" + filter + ", " + method.getParameters().getLast().getSimpleName() + ")"
                    : "first(" + filter + ").orElse(null)";
            }
            s.append("    @Override public ").append(method.getReturnType()).append(" ").append(method.getSimpleName()).append("(")
                .append(method.getParameters().stream().map(p -> p.asType() + " " + p.getSimpleName())
                    .collect(java.util.stream.Collectors.joining(", ")))
                .append(") { return ").append(implementation).append("; }\n\n");
            described.add(new MongoCatalog.Method(method.getSimpleName().toString(),
                MongoCatalog.shortType(method.getReturnType() + " " + method.getSimpleName() + "("
                    + method.getParameters().stream().map(p -> p.asType() + " " + p.getSimpleName())
                        .collect(java.util.stream.Collectors.joining(", ")) + ")"),
                kind, filterText, pipeline));
        }
        s.append("}\n");
        create(generated, repo, s.toString(), fail);
        catalog.repository(new MongoCatalog.Repository(repo.getSimpleName().toString(), repo.getQualifiedName().toString(),
            entity.simple(), softDelete, tenantScoped, List.copyOf(builtIn), described));
    }

    private void writeCodec(Entity entity, String generated, BiConsumer<Element, String> fail) {
        String pkg = env.getElementUtils().getPackageOf(entity.type()).getQualifiedName().toString();
        String simple = MarlinProcessor.simple(generated);
        StringBuilder s = new StringBuilder();
        if (!pkg.isEmpty()) s.append("package ").append(pkg).append(";\n\n");
        s.append("import dev.blackmarlin.mongo.DocumentMapper;\nimport dev.blackmarlin.mongo.IndexSpec;\n")
            .append("import java.util.List;\nimport org.bson.Document;\nimport javax.annotation.processing.Generated;\n\n")
            .append("@Generated(\"dev.blackmarlin.processor.MarlinProcessor\")\npublic final class ").append(simple)
            .append(" implements DocumentMapper<").append(entity.qualified()).append("> {\n")
            .append("    public static final ").append(simple).append(" INSTANCE = new ").append(simple).append("();\n")
            .append("    private ").append(simple).append("() {}\n")
            .append("    @Override public Class<").append(entity.qualified()).append("> getEncoderClass() { return ")
            .append(entity.qualified()).append(".class; }\n")
            .append("    @Override public ").append(entity.qualified()).append(" checked(").append(entity.qualified()).append(" value) {\n")
            .append("        java.util.Objects.requireNonNull(value, \"A document is required.\");\n");
        if (validation.needsValidator(entity.type())) {
            s.append("        return ").append(validation.validatorName(entity.type())).append(".checked(value);\n");
        } else {
            s.append("        return value;\n");
        }
        s.append("    }\n    @Override public Document toDocument(").append(entity.qualified()).append(" value) {\n")
            .append("        checked(value);\n        Document document = new Document();\n");
        for (Field field : entity.fields()) {
            AnnotationMirror reference = annotation(field.component(), REF);
            if (reference != null) {
                TypeElement target = referencedType(reference);
                if (target != null) {
                    s.append("        if (value.").append(field.javaName()).append("() == null) {\n")
                        .append("            document.put(").append(MarlinProcessor.q(field.name())).append(", null);\n")
                        .append("        } else {\n")
                        .append("            Object referenceId = ").append(generatedName(target, "_Codec"))
                        .append(".INSTANCE.toDocument(value.").append(field.javaName()).append("()).get(\"_id\");\n")
                        .append("            if (referenceId == null) throw new IllegalArgumentException(\"Set the ")
                        .append(target.getSimpleName()).append(" @Id before referencing it; @Ref doesn't insert related documents.\");\n")
                        .append("            document.put(").append(MarlinProcessor.q(field.name())).append(", referenceId);\n")
                        .append("        }\n");
                    continue;
                }
            }
            if (encrypted(field)) {
                String where = MarlinProcessor.q(entity.collection() + "." + field.name());
                s.append("        document.put(").append(MarlinProcessor.q(field.name())).append(", dev.blackmarlin.mongo.MongoEncryption.encrypt(value.")
                    .append(field.javaName()).append("(), ").append(where).append("));\n");
                if (searchable(field)) {
                    s.append("        document.put(").append(MarlinProcessor.q(field.name() + "_idx"))
                        .append(", dev.blackmarlin.mongo.MongoEncryption.index(value.").append(field.javaName()).append("(), ")
                        .append(where).append("));\n");
                }
                continue;
            }
            s.append("        document.put(").append(MarlinProcessor.q(field.name())).append(", ")
                .append(encode(field, "value." + field.javaName() + "()"))
                .append(");\n");
        }
        s.append("        return document;\n    }\n    @Override public ").append(entity.qualified())
            .append(" fromDocument(Document document) { return fromDocument(document, java.util.Map.of()); }\n")
            .append("    @Override public ").append(entity.qualified())
            .append(" fromDocument(Document document, java.util.Map<String, Object> references) {\n        return new ")
            .append(entity.qualified()).append("(");
        s.append(entity.fields().stream().map(f -> annotation(f.component(), REF) != null
                ? "(" + f.type() + ") references.get(" + MarlinProcessor.q(f.javaName()) + ")"
                : encrypted(f) ? "dev.blackmarlin.mongo.MongoEncryption." + (raw(f.type()).equals("byte[]") ? "decryptBytes" : "decryptString")
                    + "(document.get(" + MarlinProcessor.q(f.name()) + "), " + MarlinProcessor.q(entity.collection() + "." + f.name()) + ")"
                : decode(f.type(), f, "document.get(" + MarlinProcessor.q(f.name()) + ")"))
            .collect(java.util.stream.Collectors.joining(", ")));
        s.append(");\n    }\n");
        entity.fields().stream().filter(Field::id).findFirst().ifPresent(id -> s
            .append("    @Override public Object id(Object stored) { return stored == null ? null : ")
            .append(decode(id.type(), id, "stored")).append("; }\n"));
        List<String> encryptedFields = entity.fields().stream().filter(this::encrypted).map(f -> "new dev.blackmarlin.mongo.EncryptedField("
            + MarlinProcessor.q(entity.collection()) + ", " + MarlinProcessor.q(f.name()) + ", "
            + (searchable(f) ? MarlinProcessor.q(f.name() + "_idx") : "null") + ", " + raw(f.type()).equals("byte[]") + ")").toList();
        if (!encryptedFields.isEmpty()) {
            s.append("    @Override public List<dev.blackmarlin.mongo.EncryptedField> encrypted() { return List.of(")
                .append(String.join(", ", encryptedFields)).append("); }\n");
        }
        s.append("    @Override public List<dev.blackmarlin.mongo.ReferenceSpec> references() { return List.of(")
            .append(entity.fields().stream().filter(f -> annotation(f.component(), REF) != null).map(f -> {
                TypeElement target = referencedType(annotation(f.component(), REF));
                Entity related = target == null ? null : entities.get(target.getQualifiedName().toString());
                if (related == null) return "";
                String metadata = related.fields().stream().filter(relatedField -> specialKind(relatedField) != null)
                    .map(relatedField -> "new dev.blackmarlin.mongo.DocumentField(" + MarlinProcessor.q(relatedField.javaName()) + ", "
                        + MarlinProcessor.q(relatedField.name()) + ", dev.blackmarlin.mongo.DocumentField.Kind."
                        + specialKind(relatedField) + ", " + relatedField.type() + ".class)")
                    .collect(java.util.stream.Collectors.joining(", "));
                return "new dev.blackmarlin.mongo.ReferenceSpec(" + MarlinProcessor.q(f.javaName()) + ", "
                    + MarlinProcessor.q(f.name()) + ", " + MarlinProcessor.q(related.collection()) + ", "
                    + generatedName(target, "_Codec") + ".INSTANCE, List.of(" + metadata + "))";
            }).filter(text -> !text.isEmpty()).collect(java.util.stream.Collectors.joining(", ")))
            .append("); }\n\n")
            ;
        String schema = schema(entity, new HashSet<>(), fail);
        List<MongoCatalog.Index> described = new ArrayList<>();
        s.append("    public static Document schema() { return Document.parse(")
            .append(MarlinProcessor.q(schema)).append("); }\n")
            .append("    public static List<IndexSpec> indexes() { return List.of(")
            .append(String.join(", ", indexes(entity, described, fail))).append("); }\n}\n");
        create(generated, entity.type(), s.toString(), fail);
        if (!entity.collection().isEmpty()) {
            catalog.document(new MongoCatalog.Document(entity.simple(), entity.qualified(), entity.collection(),
                entity.fields().stream().map(this::describe).toList(), described, schema));
        }
    }

    private MongoCatalog.Field describe(Field field) {
        List<String> markers = new ArrayList<>();
        String kind = specialKind(field);
        if (kind != null) {
            markers.add(switch (kind) {
                case "ID" -> "id";
                case "CREATED_AT" -> "createdAt";
                case "UPDATED_AT" -> "updatedAt";
                case "CREATED_BY" -> "createdBy";
                case "UPDATED_BY" -> "updatedBy";
                case "DELETED_AT" -> "deletedAt";
                case "TENANT_ID" -> "tenant";
                default -> "version";
            });
        }
        if (encrypted(field)) markers.add(searchable(field) ? "searchable" : "encrypted");
        if (!repeated(field.component(), PACKAGE + "Unique").isEmpty()) markers.add("unique");
        if (!repeated(field.component(), PACKAGE + "Index").isEmpty()) markers.add("indexed");
        AnnotationMirror reference = annotation(field.component(), REF);
        String ref = null;
        if (reference != null) {
            markers.add("ref");
            TypeElement target = referencedType(reference);
            ref = target == null ? null : target.getSimpleName().toString();
        }
        return new MongoCatalog.Field(field.javaName(), field.name(), MongoCatalog.shortType(field.type().toString()),
            markers, ref);
    }

    /** A component's value as stored; an {@code @InCurrency} Money component is a bare Decimal128. */
    private String encode(Field field, String value) {
        String code = field.component() == null ? null : MoneyTypes.inCurrency(field.component());
        if (code != null && MoneyTypes.isMoney(field.type())) {
            return "dev.blackmarlin.mongo.Values.write(dev.blackmarlin.money.MoneyColumns.amount(" + value + ", " + MarlinProcessor.q(code) + "))";
        }
        return encode(field.type(), value);
    }

    private String encode(TypeMirror type, String value) {
        if (MoneyTypes.isMoney(type)) {
            // {amount: Decimal128, currency: "NGN"}
            return "(" + value + " == null ? null : new org.bson.Document(\"amount\", dev.blackmarlin.mongo.Values.write(" + value
                + ".amount())).append(\"currency\", " + value + ".currency().code()))";
        }
        if (MoneyTypes.isCurrency(type)) {
            return "dev.blackmarlin.money.MoneyColumns.code(" + value + ")";
        }
        if (type instanceof DeclaredType list && raw(type).equals("java.util.List")) {
            return "dev.blackmarlin.mongo.Values.mapValue(" + value + ", item -> " + encode(list.getTypeArguments().getFirst(), "item") + ")";
        }
        TypeElement record = directRecord(type);
        if (record != null) return "(" + value + " == null ? null : " + generatedName(record, "_Codec")
            + ".INSTANCE.toDocument(" + value + "))";
        return "dev.blackmarlin.mongo.Values.write(" + value + ")";
    }

    private void writeMetamodel(Entity entity, BiConsumer<Element, String> fail) {
        String generated = generatedName(entity.type(), "_");
        String pkg = env.getElementUtils().getPackageOf(entity.type()).getQualifiedName().toString();
        String simple = MarlinProcessor.simple(generated);
        StringBuilder source = new StringBuilder();
        if (!pkg.isEmpty()) source.append("package ").append(pkg).append(";\n\n");
        source.append("/** Typed MongoDB component names for ").append(entity.simple()).append(". */\n")
            .append("public final class ").append(simple).append(" {\n    private ").append(simple).append("() {}\n");
        for (Field field : entity.fields()) {
            if (encrypted(field)) {
                // Encrypted: no comparisons or sorting; a searchable field matches by its hash.
                source.append(searchable(field)
                    ? "    public static final dev.blackmarlin.mongo.SearchableProperty<" + entity.qualified() + ", " + field.type() + "> "
                        + field.javaName() + " = new dev.blackmarlin.mongo.SearchableProperty<>(" + MarlinProcessor.q(field.name()) + ", "
                        + MarlinProcessor.q(entity.collection()) + ");\n"
                    : "    public static final dev.blackmarlin.mongo.EncryptedProperty<" + entity.qualified() + "> " + field.javaName()
                        + " = new dev.blackmarlin.mongo.EncryptedProperty<>(" + MarlinProcessor.q(field.name()) + ");\n");
                continue;
            }
            String writer = MoneyTypes.isMoney(field.type()) || MoneyTypes.isCurrency(field.type())
                ? "value -> " + encode(field, "value") : "dev.blackmarlin.mongo.Values::write";
            AnnotationMirror ref = annotation(field.component(), REF);
            if (ref != null) {
                TypeElement target = referencedType(ref);
                if (target != null) writer = "value -> " + generatedName(target, "_Codec") + ".INSTANCE.toDocument(value).get(\"_id\")";
            }
            source.append("    public static final dev.blackmarlin.mongo.MongoProperty<").append(entity.qualified()).append(", ")
                .append(boxed(field.type())).append("> ").append(field.javaName()).append(" = new dev.blackmarlin.mongo.MongoProperty<>")
                .append("(").append(MarlinProcessor.q(field.name())).append(", ").append(writer).append(");\n");
        }
        source.append("}\n");
        create(generated, entity.type(), source.toString(), fail);
    }

    private String decode(TypeMirror type, Field field, String value) {
        if (MoneyTypes.isMoney(type)) {
            String code = field == null || field.component() == null ? null : MoneyTypes.inCurrency(field.component());
            return code != null
                ? "dev.blackmarlin.money.MoneyColumns.money(dev.blackmarlin.mongo.Values.decimal(" + value + "), " + MarlinProcessor.q(code) + ")"
                : "(" + value + " == null ? null : dev.blackmarlin.money.MoneyColumns.money(dev.blackmarlin.mongo.Values.decimal(((org.bson.Document) "
                    + value + ").get(\"amount\")), ((org.bson.Document) " + value + ").getString(\"currency\")))";
        }
        if (MoneyTypes.isCurrency(type)) {
            return "dev.blackmarlin.money.MoneyColumns.currency((String) " + value + ")";
        }
        if (type instanceof DeclaredType list && raw(type).equals("java.util.List")) {
            return "dev.blackmarlin.mongo.Values.mapValue(" + value + ", item -> " + decode(list.getTypeArguments().getFirst(), null, "item") + ")";
        }
        TypeElement record = directRecord(type);
        if (record != null) {
            return "(" + value + " == null ? null : " + generatedName(record, "_Codec")
                + ".INSTANCE.fromDocument((org.bson.Document) " + value + "))";
        }
        String raw = raw(type);
        TypeElement possible = env.getElementUtils().getTypeElement(raw);
        if (possible != null && possible.getKind() == ElementKind.ENUM) {
            return "dev.blackmarlin.mongo.Values.enumValue(" + value + ", " + raw + "::valueOf)";
        }
        if (raw.equals("java.util.UUID")) return "dev.blackmarlin.mongo.Values.uuid(" + value + ")";
        if (raw.equals("java.time.Instant")) return "dev.blackmarlin.mongo.Values.instant(" + value + ")";
        if (raw.equals("java.time.LocalDate")) return "dev.blackmarlin.mongo.Values.date(" + value + ")";
        if (raw.equals("java.math.BigDecimal")) return "dev.blackmarlin.mongo.Values.decimal(" + value + ")";
        if (raw.equals("byte[]")) return "dev.blackmarlin.mongo.Values.bytes(" + value + ")";
        if (raw.equals("int") || raw.equals("java.lang.Integer")) return field != null && type.getKind().isPrimitive()
            ? "dev.blackmarlin.mongo.Values.intValue(" + value + ")" : "dev.blackmarlin.mongo.Values.integer(" + value + ")";
        if (raw.equals("long") || raw.equals("java.lang.Long")) return "dev.blackmarlin.mongo.Values.longValue(" + value + ")";
        if (raw.equals("double") || raw.equals("java.lang.Double")) return "dev.blackmarlin.mongo.Values.doubleValue(" + value + ")";
        if (raw.equals("float") || raw.equals("java.lang.Float")) return "dev.blackmarlin.mongo.Values.floatValue(" + value + ")";
        if (raw.equals("short") || raw.equals("java.lang.Short")) return "dev.blackmarlin.mongo.Values.shortValue(" + value + ")";
        if (raw.equals("byte") || raw.equals("java.lang.Byte")) return "dev.blackmarlin.mongo.Values.byteValue(" + value + ")";
        if (type.getKind() == TypeKind.BOOLEAN) return "((Boolean) " + value + ").booleanValue()";
        return "(" + type + ") " + value;
    }

    private String schema(Entity entity, Set<String> path, BiConsumer<Element, String> fail) {
        if (!path.add(entity.qualified())) {
            fail.accept(entity.type(), "MongoDB document schemas cannot embed " + entity.simple() + " recursively. Store references by id.");
            return "{\"bsonType\":\"object\"}";
        }
        List<String> properties = new ArrayList<>();
        List<String> required = new ArrayList<>();
        for (Field field : entity.fields()) {
            if (encrypted(field)) {
                // Stored as base64 text; the record's constraints apply to the plain value, before encrypting.
                String text = required(field) ? "{\"bsonType\":\"string\"}" : "{\"bsonType\":[\"string\",\"null\"]}";
                properties.add(MarlinProcessor.q(field.name()) + ":" + text);
                if (searchable(field)) properties.add(MarlinProcessor.q(field.name() + "_idx") + ":" + text);
                if (required(field)) {
                    required.add(MarlinProcessor.q(field.name()));
                    if (searchable(field)) required.add(MarlinProcessor.q(field.name() + "_idx"));
                }
                continue;
            }
            properties.add(MarlinProcessor.q(field.name()) + ":" + schemaType(field.type(), field, path, fail));
            if (required(field)) {
                required.add(MarlinProcessor.q(field.name()));
            }
        }
        path.remove(entity.qualified());
        // MongoDB refuses an empty "required" array, so a record with no required component leaves it out.
        return "{\"bsonType\":\"object\",\"properties\":{" + String.join(",", properties) + "}"
            + (required.isEmpty() ? "" : ",\"required\":[" + String.join(",", required) + "]")
            + ",\"additionalProperties\":false}";
    }

    private String schemaType(TypeMirror type, Field field, Set<String> path, BiConsumer<Element, String> fail) {
        if (field != null && field.component() != null && annotation(field.component(), REF) != null) {
            TypeElement target = referencedType(annotation(field.component(), REF));
            Entity referenced = target == null ? null : entity(target, fail);
            if (referenced == null || referenced.id() == null) return "{\"bsonType\":\"objectId\"}";
            String bson = switch (raw(referenced.id().type())) {
                case "java.util.UUID", "java.lang.String" -> "string";
                case "org.bson.types.ObjectId" -> "objectId";
                default -> "object";
            };
            return required(field) ? "{\"bsonType\":" + MarlinProcessor.q(bson) + "}"
                : "{\"bsonType\":[" + MarlinProcessor.q(bson) + ",\"null\"]}";
        }
        TypeElement record = directRecord(type);
        if (record != null) {
            Entity nested = annotation(record, DOCUMENT) == null ? embedded(record, fail) : entity(record, fail);
            if (nested == null) return "{\"bsonType\":\"object\"}";
            String nestedSchema = schema(nested, path, fail);
            String typed = required(field) ? nestedSchema : nestedSchema.replaceFirst("\\\"bsonType\\\":\\\"object\\\"",
                "\\\"bsonType\\\":[\\\"object\\\",\\\"null\\\"]");
            return withConstraints(typed, type, field);
        }
        if (type instanceof DeclaredType list && raw(type).equals("java.util.List")) {
            Field nested = new Field(null, "", list.getTypeArguments().getFirst(), false);
            // A list component can be null unless it's required, as other components can.
            String arrayType = required(field) ? "\"array\"" : "[\"array\",\"null\"]";
            String array = "{\"bsonType\":" + arrayType + ",\"items\":" + schemaType(nested.type(), nested, path, fail) + "}";
            return withConstraints(array, type, field);
        }
        if (MoneyTypes.isMoney(type)) {
            String code = field == null || field.component() == null ? null : MoneyTypes.inCurrency(field.component());
            String money = code != null ? "{\"bsonType\":\"decimal\"}" : "{\"bsonType\":\"object\",\"properties\":{"
                + "\"amount\":{\"bsonType\":\"decimal\"},\"currency\":{\"bsonType\":\"string\"}},"
                + "\"required\":[\"amount\",\"currency\"],\"additionalProperties\":false}";
            return required(field) ? money : money.replaceFirst("\"bsonType\":\"(decimal|object)\"", "\"bsonType\":[\"$1\",\"null\"]");
        }
        String name = switch (raw(type)) {
            case MoneyTypes.CURRENCY -> "string";
            case "java.lang.String", "java.util.UUID", "java.time.LocalDate" -> "string";
            case "java.time.Instant", "java.util.Date" -> "date";
            case "boolean", "java.lang.Boolean" -> "bool";
            case "int", "java.lang.Integer", "short", "java.lang.Short", "byte", "java.lang.Byte" -> "int";
            case "long", "java.lang.Long" -> "long";
            case "float", "java.lang.Float", "double", "java.lang.Double" -> "double";
            case "byte[]" -> "binData";
            case "java.math.BigDecimal" -> "decimal";
            case "org.bson.types.ObjectId" -> "objectId";
            default -> {
                TypeElement possible = env.getElementUtils().getTypeElement(raw(type));
                yield possible != null && possible.getKind() == ElementKind.ENUM ? "string" : "object";
            }
        };
        String bsonType = MarlinProcessor.q(name);
        boolean required = required(field);
        String typeSchema = required ? "\"bsonType\":" + bsonType
            : "\"bsonType\":[" + bsonType + ",\"null\"]";
        TypeElement possible = env.getElementUtils().getTypeElement(raw(type));
        List<String> enumValues = possible != null && possible.getKind() == ElementKind.ENUM
            ? possible.getEnclosedElements().stream().filter(e -> e.getKind() == ElementKind.ENUM_CONSTANT)
                .map(e -> MarlinProcessor.q(e.getSimpleName().toString())).toList()
            : List.of();
        if (enumValues.isEmpty()) return withConstraints("{" + typeSchema + "}", type, field);
        List<String> allowed = new ArrayList<>(enumValues);
        if (!required) allowed.add("null");
        return withConstraints("{" + typeSchema + ",\"enum\":[" + String.join(",", allowed) + "]}", type, field);
    }

    private String withConstraints(String schema, TypeMirror type, Field field) {
        if (field == null || field.component() == null) return schema;
        List<Validation.Constraint> constraints = validation.constraints(field.component()).stream()
            .filter(c -> !List.of("Email", "MaxSize", "ContentType").contains(c.kind())).toList();
        String additions = validation.schemaJson(type, constraints);
        return additions == null ? schema : schema.substring(0, schema.length() - 1) + ","
            + additions.substring(1);
    }

    private boolean required(Field field) {
        return field != null && (field.component() == null || annotation(field.component(), DELETED_AT) == null)
            && (field.id() || field.type().getKind().isPrimitive()
            || field.component() != null && Validation.requires(validation.constraints(field.component())));
    }

    private List<String> indexes(Entity entity, List<MongoCatalog.Index> described, BiConsumer<Element, String> fail) {
        List<String> result = new ArrayList<>();
        for (Field field : entity.fields()) {
            for (AnnotationMirror mirror : repeated(field.component(), PACKAGE + "Index")) {
                List<String> names = texts(mirror, "value");
                if (names.isEmpty()) names = List.of(field.javaName());
                addIndex(result, described, entity, field.component(), names, bool(mirror, "unique"), string(mirror, "where"),
                    string(mirror, "expireAfter"), string(mirror, "name"), "", fail);
            }
            for (AnnotationMirror mirror : repeated(field.component(), PACKAGE + "Unique")) {
                List<String> names = texts(mirror, "value");
                if (names.isEmpty()) names = List.of(field.javaName());
                addIndex(result, described, entity, field.component(), names, true, string(mirror, "where"), "", string(mirror, "name"),
                    string(mirror, "message"), fail);
            }
        }
        for (AnnotationMirror mirror : repeated(entity.type(), PACKAGE + "Index")) {
            addIndex(result, described, entity, entity.type(), texts(mirror, "value"), bool(mirror, "unique"), string(mirror, "where"),
                string(mirror, "expireAfter"), string(mirror, "name"), "", fail);
        }
        for (AnnotationMirror mirror : repeated(entity.type(), PACKAGE + "Unique")) {
            addIndex(result, described, entity, entity.type(), texts(mirror, "value"), true, string(mirror, "where"), "",
                string(mirror, "name"), string(mirror, "message"), fail);
        }
        return result;
    }

    private void addIndex(List<String> out, List<MongoCatalog.Index> described, Entity entity, Element on,
                          List<String> requested, boolean unique,
                          String partial, String expiry, String name, String message, BiConsumer<Element, String> fail) {
        if (requested.isEmpty()) {
            fail.accept(on, "@Index on " + entity.simple() + " needs component names. Add @Index(\"field\") on a component or name fields.");
            return;
        }
        List<String> keys = new ArrayList<>();
        List<Field> indexedFields = new ArrayList<>();
        for (String component : requested) {
            boolean descending = component.toLowerCase().endsWith(" desc");
            String property = component.replaceFirst("(?i)\\s+(asc|desc)$", "");
            Optional<Field> field = entity.field(property);
            if (field.isEmpty()) {
                fail.accept(on, "@Index on " + entity.simple() + " names unknown component " + property
                    + ". Use one of " + entity.fields().stream().map(Field::javaName).toList() + ".");
                return;
            }
            indexedFields.add(field.get());
            if (encrypted(field.get())) {
                if (!searchable(field.get())) {
                    fail.accept(on, "@Index on " + entity.simple() + " names " + property + ", which is encrypted, so an index on it"
                        + " can't find anything. Add @Encrypt(searchable = true) to index its hash, or remove it from the index.");
                    return;
                }
                // The index goes on the hash, the only part of the value MongoDB can compare.
                keys.add(field.get().name() + "_idx:" + (descending ? "-1" : "1"));
                continue;
            }
            keys.add(field.get().name() + ":" + (descending ? "-1" : "1"));
        }
        String indexName = name.isBlank()
            ? requested.getFirst().replaceAll("(?i)\\s+(asc|desc)", "") + (unique ? "_uniq" : "_idx") : name;
        if (!expiry.isBlank() && keys.size() != 1) {
            fail.accept(on, "@Index(expireAfter) on " + entity.simple() + " needs exactly one component. Use a single field.");
            return;
        }
        if (!expiry.isBlank() && !List.of("java.time.Instant", "java.util.Date").contains(indexedFields.getFirst().type().toString())) {
            fail.accept(on, "@Index(expireAfter) on " + entity.simple() + " needs an Instant or Date component. Use a date field.");
            return;
        }
        String duration = "null";
        String iso = null;
        if (!expiry.isBlank()) {
            try {
                Duration parsed = parseDuration(expiry);
                if (parsed.isNegative() || parsed.isZero() || parsed.toNanos() % 1_000_000_000L != 0) throw new IllegalArgumentException();
                iso = parsed.toString();
                duration = "java.time.Duration.parse(" + MarlinProcessor.q(iso) + ")";
            } catch (RuntimeException e) {
                fail.accept(on, "@Index(expireAfter = " + MarlinProcessor.q(expiry)
                    + ") needs a positive whole-second duration such as \"PT30M\" or \"P30D\".");
                return;
            }
        }
        if (!partial.isBlank()) {
            if (!partial.stripLeading().startsWith("{") || !partial.stripTrailing().endsWith("}")) {
                fail.accept(on, "@Index(where = " + MarlinProcessor.q(partial) + ") must be a MongoDB partial-filter JSON object.");
                return;
            }
        }
        String document = keys.stream().map(key -> {
            int at = key.lastIndexOf(':');
            return "new org.bson.Document(" + MarlinProcessor.q(key.substring(0, at)) + ", Integer.valueOf(" + key.substring(at + 1) + "))";
        }).collect(java.util.stream.Collectors.joining(".append("));
        if (keys.size() > 1) {
            document = "new org.bson.Document(" + MarlinProcessor.q(keys.getFirst().substring(0, keys.getFirst().lastIndexOf(':')))
                + ", Integer.valueOf(" + keys.getFirst().substring(keys.getFirst().lastIndexOf(':') + 1) + "))";
            for (int i = 1; i < keys.size(); i++) {
                String key = keys.get(i);
                int at = key.lastIndexOf(':');
                document += ".append(" + MarlinProcessor.q(key.substring(0, at)) + ", Integer.valueOf(" + key.substring(at + 1) + "))";
            }
        }
        out.add("new IndexSpec(" + document + ", " + MarlinProcessor.q(indexName) + ", " + unique + ", "
            + MarlinProcessor.q(partial) + ", " + duration + (message.isBlank() ? "" : ", " + MarlinProcessor.q(message.strip())) + ")");
        described.add(new MongoCatalog.Index(indexName, "{" + keys.stream().map(key -> {
            int at = key.lastIndexOf(':');
            return SchemaCheck.quote(key.substring(0, at)) + ": " + key.substring(at + 1);
        }).collect(java.util.stream.Collectors.joining(", ")) + "}", unique, partial, iso));
    }

    private List<String> parseFinder(String text, Entity entity) {
        List<String> parts = new ArrayList<>();
        int at = 0;
        while (at < text.length()) {
            int end = text.indexOf("And", at);
            if (end < 0) end = text.length();
            String part = text.substring(at, end);
            String found = entity.fields().stream().map(Field::javaName)
                .filter(name -> part.startsWith(cap(name)))
                .filter(name -> {
                    String suffix = part.substring(cap(name).length());
                    return suffix.isEmpty() || List.of("After", "Before", "GreaterThan", "LessThan",
                        "GreaterThanEqual", "LessThanEqual", "In").contains(suffix);
                })
                .max(java.util.Comparator.comparingInt(String::length)).orElse(null);
            if (found == null) return null;
            parts.add(part);
            at = end + 3;
        }
        return parts.isEmpty() ? null : parts;
    }

    /** The first condition of a finder that names no component, without a known suffix: {@code emial} in findByEmial. */
    private static String unknownPart(String text, Entity entity) {
        List<String> suffixes = List.of("GreaterThanEqual", "LessThanEqual", "GreaterThan", "LessThan", "After", "Before", "In");
        for (String part : text.split("And", -1)) {
            boolean known = entity.fields().stream().map(Field::javaName).anyMatch(name -> part.startsWith(cap(name))
                && (part.length() == name.length() || suffixes.contains(part.substring(name.length()))));
            if (!known) {
                String bare = suffixes.stream().filter(part::endsWith).findFirst()
                    .map(suffix -> part.substring(0, part.length() - suffix.length())).orElse(part);
                return decap(bare.isEmpty() ? part : bare);
            }
        }
        return decap(text);
    }

    private static String cap(String value) {
        return value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }

    private static String decap(String value) {
        return value.isEmpty() ? value : Character.toLowerCase(value.charAt(0)) + value.substring(1);
    }

    private static String fieldPart(String part) {
        for (String suffix : List.of("GreaterThanEqual", "LessThanEqual", "GreaterThan", "LessThan", "After", "Before", "In")) {
            if (part.endsWith(suffix)) return decap(part.substring(0, part.length() - suffix.length()));
        }
        return decap(part);
    }

    private boolean encrypted(Field field) {
        return field.component() != null && annotation(field.component(), ENCRYPT) != null;
    }

    private boolean searchable(Field field) {
        return encrypted(field) && bool(annotation(field.component(), ENCRYPT), "searchable");
    }

    private String specialKind(Field field) {
        if (field.id()) return "ID";
        RecordComponentElement component = field.component();
        if (annotation(component, CREATED_AT) != null) return "CREATED_AT";
        if (annotation(component, UPDATED_AT) != null) return "UPDATED_AT";
        if (annotation(component, CREATED_BY) != null) return "CREATED_BY";
        if (annotation(component, UPDATED_BY) != null) return "UPDATED_BY";
        if (annotation(component, DELETED_AT) != null) return "DELETED_AT";
        if (annotation(component, TENANT_ID) != null) return "TENANT_ID";
        if (annotation(component, VERSION) != null) return "VERSION";
        return null;
    }

    private boolean needsTenants(Entity entity, Set<String> seen) {
        if (!seen.add(entity.qualified())) return false;
        if (entity.fields().stream().anyMatch(field -> annotation(field.component(), TENANT_ID) != null)) return true;
        for (Field field : entity.fields()) {
            AnnotationMirror reference = annotation(field.component(), REF);
            if (reference == null) continue;
            TypeElement target = referencedType(reference);
            Entity related = target == null ? null : entities.get(target.getQualifiedName().toString());
            if (related != null && needsTenants(related, seen)) return true;
        }
        return false;
    }

    private String mongoWrite(Field field, String value) {
        if (MoneyTypes.isMoney(field.type()) || MoneyTypes.isCurrency(field.type())) {
            return encode(field, value);
        }
        AnnotationMirror reference = annotation(field.component(), REF);
        if (reference == null) return "Values.write(" + value + ")";
        TypeElement target = referencedType(reference);
        return target == null ? "Values.write(" + value + ")" : "(" + value + " == null ? null : "
            + generatedName(target, "_Codec") + ".INSTANCE.toDocument(" + value + ").get(\"_id\"))";
    }

    private static String operator(String part) {
        for (String suffix : List.of("GreaterThanEqual", "LessThanEqual", "GreaterThan", "LessThan", "After", "Before", "In")) {
            if (part.endsWith(suffix)) return suffix;
        }
        return "";
    }

    private boolean supported(TypeMirror type, Set<String> seen) {
        if (type.getKind().isPrimitive()) {
            return List.of(TypeKind.BOOLEAN, TypeKind.BYTE, TypeKind.SHORT, TypeKind.INT,
                TypeKind.LONG, TypeKind.FLOAT, TypeKind.DOUBLE).contains(type.getKind());
        }
        if (type instanceof ArrayType array) return array.getComponentType().getKind() == TypeKind.BYTE;
        String raw = raw(type);
        if (List.of("java.lang.String", "java.lang.Boolean", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
                "java.lang.Long", "java.lang.Float", "java.lang.Double", "java.util.UUID", "java.time.Instant",
                "java.time.LocalDate", "java.util.Date", "java.math.BigDecimal", "org.bson.types.ObjectId", MoneyTypes.MONEY,
                MoneyTypes.CURRENCY).contains(raw)) return true;
        if (!(type instanceof DeclaredType declared) || !(declared.asElement() instanceof TypeElement element)) return false;
        if (element.getKind() == ElementKind.ENUM) return true;
        if (raw.equals("java.util.List") && declared.getTypeArguments().size() == 1) {
            return supported(declared.getTypeArguments().getFirst(), seen);
        }
        if (element.getKind() == ElementKind.RECORD) {
            if (!seen.add(element.getQualifiedName().toString())) return false;
            boolean ok = true;
            for (RecordComponentElement component : element.getRecordComponents()) {
                ok &= supported(component.asType(), seen);
            }
            seen.remove(element.getQualifiedName().toString());
            return ok;
        }
        return false;
    }

    private boolean isIdType(TypeMirror type) {
        return List.of("org.bson.types.ObjectId", "java.util.UUID", "java.lang.String").contains(type.toString());
    }

    /** A direct record, including nested records. Lists are handled by the caller. */
    private TypeElement directRecord(TypeMirror type) {
        // Money is marlin-money's record, stored by moneyEncode and moneyDecode, not by a generated codec.
        return type instanceof DeclaredType declared && declared.asElement().getKind() == ElementKind.RECORD
            && !MoneyTypes.isMoney(type) ? (TypeElement) declared.asElement() : null;
    }

    private TypeElement recordType(TypeMirror type) {
        if (type instanceof DeclaredType list && raw(type).equals("java.util.List") && !list.getTypeArguments().isEmpty()) {
            type = list.getTypeArguments().getFirst();
        }
        return directRecord(type);
    }

    private List<AnnotationMirror> repeated(Element element, String qualified) {
        List<AnnotationMirror> out = new ArrayList<>();
        String container = qualified + ".List";
        for (AnnotationMirror mirror : element.getAnnotationMirrors()) {
            String name = ((TypeElement) mirror.getAnnotationType().asElement()).getQualifiedName().toString();
            if (name.equals(qualified)) {
                out.add(mirror);
            } else if (name.equals(container)) {
                Object value = values(mirror).get("value");
                if (value instanceof List<?> items) {
                    for (Object item : items) {
                        if (item instanceof AnnotationValue wrapped && wrapped.getValue() instanceof AnnotationMirror nested) {
                            out.add(nested);
                        }
                    }
                }
            }
        }
        return out;
    }

    private AnnotationMirror annotation(Element element, String qualified) {
        return element.getAnnotationMirrors().stream()
            .filter(m -> ((TypeElement) m.getAnnotationType().asElement()).getQualifiedName().contentEquals(qualified))
            .findFirst().orElse(null);
    }

    private Map<String, Object> values(AnnotationMirror mirror) {
        Map<String, Object> result = new LinkedHashMap<>();
        env.getElementUtils().getElementValuesWithDefaults(mirror)
            .forEach((key, value) -> result.put(key.getSimpleName().toString(), value.getValue()));
        return result;
    }

    private String string(AnnotationMirror mirror, String key) {
        return mirror == null ? "" : String.valueOf(values(mirror).getOrDefault(key, ""));
    }

    private boolean bool(AnnotationMirror mirror, String key) {
        return Boolean.TRUE.equals(values(mirror).get(key));
    }

    private List<String> texts(AnnotationMirror mirror, String key) {
        Object value = values(mirror).get(key);
        if (!(value instanceof List<?> list)) return List.of();
        return list.stream().map(item -> String.valueOf(item instanceof AnnotationValue wrapped ? wrapped.getValue() : item)).toList();
    }

    private String raw(TypeMirror type) {
        if (type instanceof ArrayType array && array.getComponentType().getKind() == TypeKind.BYTE) return "byte[]";
        return type instanceof DeclaredType declared
            ? ((TypeElement) declared.asElement()).getQualifiedName().toString() : type.toString();
    }

    private TypeMirror boxed(TypeMirror type) {
        return type.getKind().isPrimitive()
            ? env.getTypeUtils().boxedClass((javax.lang.model.type.PrimitiveType) type).asType() : type;
    }

    private String generatedName(TypeElement type, String suffix) {
        String pkg = env.getElementUtils().getPackageOf(type).getQualifiedName().toString();
        String qualified = type.getQualifiedName().toString();
        String local = pkg.isEmpty() ? qualified : qualified.substring(pkg.length() + 1);
        return (pkg.isEmpty() ? "" : pkg + ".") + local.replace('.', '_') + suffix;
    }

    private static boolean has(TypeElement type, String name) {
        return type.getAnnotationMirrors().stream().anyMatch(a ->
            ((TypeElement) a.getAnnotationType().asElement()).getQualifiedName().contentEquals(name));
    }

    private static Duration parseDuration(String value) {
        if (value.startsWith("P")) return Duration.parse(value);
        String upper = value.toUpperCase();
        if (upper.endsWith("D")) return Duration.ofDays(Long.parseLong(upper.substring(0, upper.length() - 1)));
        if (upper.endsWith("H")) return Duration.ofHours(Long.parseLong(upper.substring(0, upper.length() - 1)));
        if (upper.endsWith("M")) return Duration.ofMinutes(Long.parseLong(upper.substring(0, upper.length() - 1)));
        if (upper.endsWith("S")) return Duration.ofSeconds(Long.parseLong(upper.substring(0, upper.length() - 1)));
        throw new IllegalArgumentException("Use a duration such as 30d or PT30M.");
    }

    private void create(String name, Element origin, String source, BiConsumer<Element, String> fail) {
        try {
            JavaFileObject file = env.getFiler().createSourceFile(name, origin);
            try (Writer writer = file.openWriter()) {
                writer.write(source);
            }
        } catch (IOException e) {
            fail.accept(origin, "Couldn't write generated MongoDB source " + name + ": " + e.getMessage()
                + ". Remove duplicate generated files from the build output and compile again.");
        }
    }
}
