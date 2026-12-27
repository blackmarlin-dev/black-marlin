package dev.blackmarlin.mongo;

import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoException;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndReplaceOptions;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Updates;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.http.RequestScope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;

/** Base for generated repositories. The generated subclass supplies the mapper and document metadata. */
public abstract class DocumentRepository<T, ID> implements CrudRepository<T, ID> {
    private final Mongo mongo;
    private final MongoCollection<Document> collection;
    private final String collectionName;
    private final DocumentMapper<T> mapper;
    private final Map<String, String> fields;
    private final Map<String, List<String>> uniqueIndexes;
    /** The 409 detail each unique index's @Unique(message) gives, by index name. */
    private final Map<String, String> conflicts;
    /** The first field of each kind, looked up on every write. */
    private final Map<DocumentField.Kind, DocumentField> byKind = new java.util.EnumMap<>(DocumentField.Kind.class);
    private final MongoTenants tenants;
    private final String entity;
    private final List<EncryptedField> encrypted;

    /** Kept for small hand-written repositories; generated implementations use the full constructor. */
    protected DocumentRepository(Mongo mongo, DocumentMapper<T> mapper, String collectionName,
                                 Document schema, List<IndexSpec> indexes, Map<String, String> fields) {
        this(mongo, mapper, collectionName, schema, indexes, fields, List.of(), null);
    }

    protected DocumentRepository(Mongo mongo, DocumentMapper<T> mapper, String collectionName,
                                 Document schema, List<IndexSpec> indexes, Map<String, String> fields,
                                 List<DocumentField> metadata, MongoTenants tenants) {
        this.mongo = java.util.Objects.requireNonNull(mongo);
        this.mapper = java.util.Objects.requireNonNull(mapper);
        this.fields = Map.copyOf(fields);
        for (DocumentField field : metadata) byKind.putIfAbsent(field.kind(), field);
        this.tenants = tenants;
        this.uniqueIndexes = uniqueIndexes(indexes, fields);
        this.conflicts = indexes.stream().filter(i -> i.unique() && !i.message().isBlank())
            .collect(java.util.stream.Collectors.toUnmodifiableMap(IndexSpec::name, IndexSpec::message, (a, b) -> a));
        this.entity = mapper.getEncoderClass().getSimpleName();
        this.encrypted = mapper.encrypted();
        if (!encrypted.isEmpty() && mongo.encryptor().isEmpty()) {
            throw MongoEncryption.missing(entity);
        }
        mongo.register(mapper);
        mongo.prepare(collectionName, schema, indexes);
        this.collectionName = collectionName;
        this.collection = mongo.database().getCollection(collectionName);
    }

    @Override public Optional<T> findById(ID id) { return first(Filters.eq("_id", Values.write(id))); }

    @Override public T getById(ID id) { return findById(id).orElseThrow(() -> missing(id)); }

    @Override public List<T> findAllById(List<ID> ids) {
        return list(Filters.in("_id", ids.stream().map(Values::write).toList()), null);
    }

    @Override public List<T> findAll() { return list(new Document(), null); }

    @Override public Page<T> findAll(PageRequest page) { return page(new Document(), page); }

    @Override public long count() { return count(new Document()); }

    @Override public boolean existsById(ID id) { return exists(Filters.eq("_id", Values.write(id))); }

    /** Builder whose properties come from the generated {@code <Document>_} class. */
    @Override public final MongoSelect<T, ID> select() { return new MongoSelect<>(this); }

    @Override
    public T insert(T value) {
        Document doc = forInsert(value);
        return write(() -> {
            if (mongo.session() == null) collection().insertOne(doc);
            else collection().insertOne(mongo.session(), doc);
            return hydrate(List.of(doc)).getFirst();
        });
    }

    @Override
    public List<T> insertAll(List<T> values) {
        List<Document> docs = values.stream().map(this::forInsert).toList();
        if (docs.isEmpty()) return List.of();
        return write(() -> {
            if (mongo.session() == null) collection().insertMany(docs);
            else collection().insertMany(mongo.session(), docs);
            return hydrate(docs);
        });
    }

    private Document forInsert(T value) {
        Document doc = mongo.withKeys(() -> mapper.toDocument(mapper.checked(value)));
        if (doc.get("_id") == null) {
            Object id = generatedId();
            if (id == null) throw new IllegalArgumentException("Set " + entity + "'s @Id before inserting it.");
            doc.put("_id", id);
        }
        setInsertFields(doc);
        validateReferences(doc);
        return doc;
    }

    /** Generated subclasses override this for ObjectId and UUID ids. */
    protected Object generatedId() { return null; }

    @Override
    public T update(T value) {
        Document doc = mongo.withKeys(() -> mapper.toDocument(mapper.checked(value)));
        Object id = doc.get("_id");
        if (id == null) throw new IllegalArgumentException("Set " + entity + "'s @Id before updating it.");
        DocumentField version = field(DocumentField.Kind.VERSION);
        // One round trip: the filter carries the tenant scope and the version the caller read, and
        // the write keeps the stored creation fields. Only a miss reads, to tell 404 from 409.
        Bson visible = scoped(Filters.eq("_id", id), false, true);
        Bson filter = visible;
        if (version != null) {
            Object expected = doc.get(version.stored());
            if (expected == null) throw read(() -> find(visible).first()) == null ? missing(id) : conflictVersion(id);
            filter = Filters.and(visible, Filters.eq(version.stored(), expected));
            doc.put(version.stored(), version.type() == int.class || version.type() == Integer.class
                ? (Object) (((Number) expected).intValue() + 1) : (Object) (((Number) expected).longValue() + 1L));
        }
        setTenant(doc);
        set(doc, DocumentField.Kind.UPDATED_AT, Instant.now());
        setIfSubject(doc, DocumentField.Kind.UPDATED_BY, subject(), true);
        validateReferences(doc);
        List<Bson> keep = keepStored(doc, DocumentField.Kind.CREATED_AT, DocumentField.Kind.CREATED_BY);
        Bson where = filter;
        FindOneAndReplaceOptions replaceAfter = new FindOneAndReplaceOptions().returnDocument(ReturnDocument.AFTER);
        FindOneAndUpdateOptions updateAfter = new FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER);
        Document result = write(() -> keep == null
            ? (mongo.session() == null ? collection().findOneAndReplace(where, doc, replaceAfter)
                : collection().findOneAndReplace(mongo.session(), where, doc, replaceAfter))
            : (mongo.session() == null ? collection().findOneAndUpdate(where, keep, updateAfter)
                : collection().findOneAndUpdate(mongo.session(), where, keep, updateAfter)));
        if (result != null) return hydrate(List.of(result)).getFirst();
        if (version != null && read(() -> find(visible).first()) != null) throw conflictVersion(id);
        throw missing(id);
    }

    /**
     * For a document with {@code @CreatedAt} or {@code @CreatedBy}: an update pipeline that
     * replaces the document with {@code doc} but keeps those fields as stored. {@code $literal}
     * keeps a value such as {@code "$5"} from being read as an expression. {@code null} when there
     * is nothing to keep, so a plain replace does.
     */
    private List<Bson> keepStored(Document doc, DocumentField.Kind... kinds) {
        Document stored = new Document();
        for (DocumentField.Kind kind : kinds) {
            DocumentField field = field(kind);
            if (field != null) {
                doc.remove(field.stored());
                stored.put(field.stored(), "$" + field.stored());
            }
        }
        if (stored.isEmpty()) return null;
        Document merged = new Document("$mergeObjects", List.of(new Document("$literal", doc), stored));
        return List.of(new Document("$replaceWith", merged));
    }

    @Override
    public boolean deleteById(ID id) {
        DocumentField deleted = field(DocumentField.Kind.DELETED_AT);
        Bson filter = scoped(Filters.eq("_id", Values.write(id)), false, true);
        if (deleted == null) return delete(filter) != 0;
        filter = Filters.and(filter, Filters.eq(deleted.stored(), null));
        Document set = new Document(deleted.stored(), storedNow(deleted));
        addUpdateAudit(set);
        Document update = updateDocument(set, true);
        return update(filter, update) != 0;
    }

    /** Soft-deleted records can opt into reading deleted data; normal generated queries stay live-only. */
    public final boolean supportsSoftDelete() { return field(DocumentField.Kind.DELETED_AT) != null; }

    /** Used by the generated SoftDeleteRepository implementation. */
    protected final boolean restore(ID id) {
        DocumentField deleted = field(DocumentField.Kind.DELETED_AT);
        if (deleted == null) throw new IllegalStateException(entity + " has no @DeletedAt component.");
        Bson filter = scoped(Filters.and(Filters.eq("_id", Values.write(id)), Filters.ne(deleted.stored(), null)), true, true);
        Document set = new Document(deleted.stored(), null);
        addUpdateAudit(set);
        return update(filter, updateDocument(set, true)) != 0;
    }

    /** Used by the generated SoftDeleteRepository implementation. */
    protected final boolean purge(ID id) {
        return delete(scoped(Filters.eq("_id", Values.write(id)), true, true)) != 0;
    }

    protected Optional<T> first(Bson filter) { return selectFirst(filter, null, false); }
    protected List<T> list(Bson filter, Bson sort) { return selectList(filter, sort, 0, null, false); }
    protected long count(Bson filter) { return selectCount(filter, false); }
    protected boolean exists(Bson filter) { return selectExists(filter, false); }

    protected Page<T> page(Bson filter, PageRequest page) {
        return selectPage(filter, null, page, false);
    }

    protected List<T> query(String template, Object... parameters) {
        return list(MongoQuery.filter(template, parameters), null);
    }

    protected Optional<T> queryOne(String template, Object... parameters) {
        return first(MongoQuery.filter(template, parameters));
    }

    protected List<Document> aggregate(List<String> pipeline, Object... parameters) {
        List<Document> stages = new ArrayList<>(MongoQuery.pipeline(pipeline, parameters));
        Bson scope = scoped(new Document(), false, false);
        if (!(scope instanceof Document document && document.isEmpty())) stages.addFirst(new Document("$match", scope));
        return read(() -> (mongo.session() == null ? collection().aggregate(stages) : collection().aggregate(mongo.session(), stages))
            .into(new ArrayList<>()));
    }

    protected List<T> aggregateEntities(List<String> pipeline, Object... parameters) {
        return hydrate(aggregate(pipeline, parameters));
    }

    Optional<T> selectFirst(Bson filter, Bson sort, boolean withDeleted) {
        Document doc = read(() -> {
            FindIterable<Document> query = find(scoped(filter, withDeleted, false)).limit(1);
            return (sort == null ? query : query.sort(sort)).first();
        });
        return doc == null ? Optional.empty() : Optional.of(hydrate(List.of(doc)).getFirst());
    }

    List<T> selectList(Bson filter, Bson sort, int skip, Integer limit, boolean withDeleted) {
        List<Document> docs = read(() -> {
            FindIterable<Document> query = find(scoped(filter, withDeleted, false));
            if (sort != null) query = query.sort(sort);
            if (skip > 0) query = query.skip(skip);
            if (limit != null) query = query.limit(limit);
            return query.into(new ArrayList<>());
        });
        return hydrate(docs);
    }

    long selectCount(Bson filter, boolean withDeleted) {
        Bson query = scoped(filter, withDeleted, false);
        return read(() -> mongo.session() == null ? collection().countDocuments(query)
            : collection().countDocuments(mongo.session(), query));
    }

    boolean selectExists(Bson filter, boolean withDeleted) {
        Bson query = scoped(filter, withDeleted, false);
        return read(() -> find(query).limit(1).projection(new Document("_id", 1)).first()) != null;
    }

    Page<T> selectPage(Bson filter, Bson sort, PageRequest page, boolean withDeleted) {
        long offset = (long) page.page() * page.size();
        if (offset > Integer.MAX_VALUE) throw new IllegalArgumentException("The requested page is too far away. Request a smaller page number.");
        Document stable = sort instanceof Document d ? new Document(d) : new Document();
        for (Sort.Order order : page.sort().orders()) stable.put(storedField(order.property()), order.ascending() ? 1 : -1);
        // _id last, in the last key's direction, so an index ending in the same keys and _id serves the page.
        int last = stable.isEmpty() ? 1 : ((Number) stable.values().toArray()[stable.size() - 1]).intValue();
        stable.putIfAbsent("_id", last);
        Bson query = scoped(filter, withDeleted, false);
        List<T> items = selectList(query, stable, (int) offset, page.size(), withDeleted);
        return new Page<>(items, page.page(), page.size(), selectCount(query, withDeleted));
    }

    String storedField(String property) {
        String stored = fields.get(property);
        if (stored == null) throw HttpStatusException.badRequest("Unknown " + entity + " component " + property
            + ". Sort by one of " + fields.keySet() + ".");
        if (encrypted.stream().anyMatch(field -> field.field().equals(stored))) {
            throw HttpStatusException.badRequest(entity + "." + property + " is encrypted, so it can't be sorted. Sort by"
                + " another component.");
        }
        return stored;
    }

    /** The collection, with its validator and indexes applied before the first use. */
    private MongoCollection<Document> collection() {
        mongo.ensureApplied(collectionName);
        return collection;
    }

    private FindIterable<Document> find(Bson query) {
        return mongo.session() == null ? collection().find(query) : collection().find(mongo.session(), query);
    }

    private Bson scoped(Bson filter, boolean withDeleted, boolean forWrite) {
        if (!encrypted.isEmpty() && filter != null && !(filter instanceof Document) && !(filter instanceof BsonDocument)) {
            // Searchable fields' filters hash their values here, with the Mongo's keys.
            Bson typed = filter;
            filter = mongo.withKeys(() -> typed.toBsonDocument(BsonDocument.class, mongo.database().getCodecRegistry()));
        }
        List<Bson> parts = new ArrayList<>();
        if (filter != null && !(filter instanceof Document doc && doc.isEmpty())) parts.add(filter);
        DocumentField tenant = field(DocumentField.Kind.TENANT_ID);
        if (tenant != null) {
            if (tenants == null) throw new IllegalStateException("" + entity + " is tenant-scoped but no MongoTenants provider was supplied.");
            String value = tenants.scope();
            if (value != null) parts.add(Filters.eq(tenant.stored(), Values.write(Values.tenant(value, tenant.type()))));
            else if (forWrite) throw new IllegalStateException("A tenant-scoped MongoDB write needs mongoTenants.runAs(tenant, ...).");
        }
        DocumentField deleted = field(DocumentField.Kind.DELETED_AT);
        if (!withDeleted && deleted != null) parts.add(Filters.eq(deleted.stored(), null));
        return parts.isEmpty() ? new Document() : parts.size() == 1 ? parts.getFirst() : Filters.and(parts);
    }

    private void setInsertFields(Document doc) {
        Instant now = Instant.now();
        setIfNull(doc, DocumentField.Kind.CREATED_AT, now);
        set(doc, DocumentField.Kind.UPDATED_AT, now);
        String subject = subject();
        setIfSubject(doc, DocumentField.Kind.CREATED_BY, subject, false);
        setIfSubject(doc, DocumentField.Kind.UPDATED_BY, subject, false);
        DocumentField tenant = field(DocumentField.Kind.TENANT_ID);
        if (tenant != null) {
            if (tenants == null) throw new IllegalStateException(entity + " is tenant-scoped but no MongoTenants provider was supplied.");
            Object expected = Values.write(Values.tenant(tenants.current(), tenant.type()));
            if (doc.get(tenant.stored()) != null && !doc.get(tenant.stored()).equals(expected)) {
                throw new IllegalArgumentException("The " + entity + " tenant doesn't match the active MongoTenants scope.");
            }
            doc.put(tenant.stored(), expected);
        }
        DocumentField version = field(DocumentField.Kind.VERSION);
        if (version != null) doc.put(version.stored(), zero(version));
    }

    /** The current tenant into an updated document; the write's filter already holds it to that tenant's documents. */
    private void setTenant(Document doc) {
        DocumentField tenant = field(DocumentField.Kind.TENANT_ID);
        if (tenant == null) return;
        if (tenants == null) throw new IllegalStateException(entity + " is tenant-scoped but no MongoTenants provider was supplied.");
        doc.put(tenant.stored(), Values.write(Values.tenant(tenants.current(), tenant.type())));
    }

    private void addUpdateAudit(Document set) {
        DocumentField updatedAt = field(DocumentField.Kind.UPDATED_AT);
        if (updatedAt != null) set.put(updatedAt.stored(), storedNow(updatedAt));
        DocumentField updatedBy = field(DocumentField.Kind.UPDATED_BY);
        String subject = subject();
        if (updatedBy != null && subject != null) set.put(updatedBy.stored(), Values.write(Values.subject(subject, updatedBy.type())));
    }

    private Document updateDocument(Document set, boolean incrementVersion) {
        Document update = new Document("$set", set);
        DocumentField version = incrementVersion ? field(DocumentField.Kind.VERSION) : null;
        if (version != null) update.append("$inc", new Document(version.stored(), 1));
        return update;
    }

    private long update(Bson filter, Bson update) {
        return write(() -> mongo.session() == null ? collection().updateOne(filter, update).getMatchedCount()
            : collection().updateOne(mongo.session(), filter, update).getMatchedCount());
    }

    private long delete(Bson filter) {
        return write(() -> mongo.session() == null ? collection().deleteOne(filter).getDeletedCount()
            : collection().deleteOne(mongo.session(), filter).getDeletedCount());
    }

    private void setIfNull(Document doc, DocumentField.Kind kind, Object value) {
        DocumentField field = field(kind);
        if (field != null && doc.get(field.stored()) == null) doc.put(field.stored(), stored(field, value));
    }

    private void set(Document doc, DocumentField.Kind kind, Object value) {
        DocumentField field = field(kind);
        if (field != null) doc.put(field.stored(), stored(field, value));
    }

    private void setIfSubject(Document doc, DocumentField.Kind kind, String subject, boolean preserveWhenAbsent) {
        DocumentField field = field(kind);
        if (field == null || subject == null && preserveWhenAbsent) return;
        if (subject != null) doc.put(field.stored(), Values.write(Values.subject(subject, field.type())));
    }

    private Object storedNow(DocumentField field) { return stored(field, Instant.now()); }

    private Object stored(DocumentField field, Object value) {
        if (field.type() == java.util.Date.class && value instanceof Instant instant) return java.util.Date.from(instant);
        return Values.write(value);
    }

    private Object zero(DocumentField field) {
        return field.type() == int.class || field.type() == Integer.class ? 0 : 0L;
    }

    private String subject() {
        return RequestScope.find().map(ctx -> ctx.<Object>attribute(Context.SUBJECT)).map(String::valueOf).orElse(null);
    }

    private DocumentField field(DocumentField.Kind kind) {
        return byKind.get(kind);
    }

    /** Documents as records, with the Mongo's keys bound so @Encrypt fields decrypt. */
    private List<T> hydrate(List<Document> documents) {
        if (documents.isEmpty()) return List.of();
        return mongo.withKeys(() -> decode(documents));
    }

    private List<T> decode(List<Document> documents) {
        if (mapper.references().isEmpty()) {
            List<T> values = new ArrayList<>(documents.size());
            for (Document doc : documents) values.add(mapper.fromDocument(doc));
            return List.copyOf(values);
        }
        Map<String, Map<Object, Object>> resolved = new HashMap<>();
        for (ReferenceSpec reference : mapper.references()) {
            List<Object> ids = documents.stream().map(doc -> doc.get(reference.stored())).filter(java.util.Objects::nonNull).distinct().toList();
            Map<Object, Object> byId = new LinkedHashMap<>();
            if (!ids.isEmpty()) {
                MongoCollection<Document> related = mongo.database().getCollection(reference.collection());
                List<Bson> visible = new ArrayList<>(List.of(Filters.in("_id", ids)));
                reference.field(DocumentField.Kind.TENANT_ID).ifPresent(tenant -> {
                    if (tenants == null) throw new IllegalStateException("A reference to tenant-scoped "
                        + reference.mapper().getEncoderClass().getSimpleName() + " needs MongoTenants.");
                    String currentTenant = tenants.scope();
                    if (currentTenant != null) {
                        visible.add(Filters.eq(tenant.stored(), Values.write(Values.tenant(currentTenant, tenant.type()))));
                    }
                });
                reference.field(DocumentField.Kind.DELETED_AT)
                    .ifPresent(deleted -> visible.add(Filters.eq(deleted.stored(), null)));
                Bson filter = visible.size() == 1 ? visible.getFirst() : Filters.and(visible);
                List<Document> rows = read(() -> (mongo.session() == null ? related.find(filter) : related.find(mongo.session(), filter))
                    .into(new ArrayList<>()));
                for (Document doc : rows) byId.put(doc.get("_id"), reference.mapper().fromDocument(doc));
            }
            resolved.put(reference.component(), byId);
        }
        List<T> values = new ArrayList<>(documents.size());
        for (Document doc : documents) {
            Map<String, Object> references = new HashMap<>();
            for (ReferenceSpec reference : mapper.references()) {
                references.put(reference.component(), resolved.get(reference.component()).get(doc.get(reference.stored())));
            }
            values.add(mapper.fromDocument(doc, references));
        }
        return List.copyOf(values);
    }

    private void validateReferences(Document document) {
        for (ReferenceSpec reference : mapper.references()) {
            DocumentField tenant = reference.field(DocumentField.Kind.TENANT_ID).orElse(null);
            DocumentField deleted = reference.field(DocumentField.Kind.DELETED_AT).orElse(null);
            if (tenant == null && deleted == null) continue;
            Object id = document.get(reference.stored());
            if (id == null) continue;
            List<Bson> filters = new ArrayList<>(List.of(Filters.eq("_id", id)));
            if (tenant != null) {
                if (tenants == null) throw new IllegalStateException("A reference to tenant-scoped "
                    + reference.mapper().getEncoderClass().getSimpleName() + " needs MongoTenants.");
                filters.add(Filters.eq(tenant.stored(), Values.write(Values.tenant(tenants.current(), tenant.type()))));
            }
            if (deleted != null) filters.add(Filters.eq(deleted.stored(), null));
            Bson filter = filters.size() == 1 ? filters.getFirst() : Filters.and(filters);
            MongoCollection<Document> related = mongo.database().getCollection(reference.collection());
            Document found = read(() -> mongo.session() == null
                ? related.find(filter).projection(new Document("_id", 1)).first()
                : related.find(mongo.session(), filter).projection(new Document("_id", 1)).first());
            if (found == null) throw HttpStatusException.badRequest("Can't reference "
                + reference.mapper().getEncoderClass().getSimpleName() + " " + id + " from " + entity
                + ". Choose an active reference visible in the current tenant.");
        }
    }

    private HttpStatusException missing(Object id) { return HttpStatusException.notFound("No " + entity + " with id " + id + "."); }
    private HttpStatusException conflictVersion(Object id) {
        return HttpStatusException.conflict("" + entity + " " + id + " changed since it was read. Reload it before updating.");
    }

    private <R> R write(Supplier<R> operation) {
        try { return operation.get(); }
        catch (MongoException e) {
            String duplicate = duplicateKeyMessage(e);
            if (duplicate != null) {
                String message = duplicate;
                String another = "Another " + words(entity) + " already has this ";
                if (message.contains("index: _id_ ")) throw HttpStatusException.conflict(another + "ID.");
                for (Map.Entry<String, List<String>> index : uniqueIndexes.entrySet()) {
                    if (message.contains("index: " + index.getKey() + " ")) throw HttpStatusException.conflict(conflicts.getOrDefault(
                        index.getKey(), another + String.join(" and ", index.getValue().stream().map(DocumentRepository::words)
                            .toList()) + "."));
                }
                throw HttpStatusException.conflict(another + "ID or another unique value.");
            }
            throw MongoDataException.of("writing " + words(entity) + " to " + collectionName, e);
        }
    }

    /** Runs a read, with what the driver throws as a {@link MongoDataException}. */
    private <R> R read(Supplier<R> operation) {
        try { return operation.get(); }
        catch (MongoException e) { throw MongoDataException.of("reading " + collectionName, e); }
    }

    /**
     * The server's message when {@code e} reports a duplicate key (code 11000), else null. A single
     * write reports it as the exception's code; insertMany reports it as one of its write errors.
     */
    private static String duplicateKeyMessage(MongoException e) {
        if (e instanceof MongoBulkWriteException bulk) {
            for (BulkWriteError error : bulk.getWriteErrors()) {
                if (error.getCode() == 11000) return error.getMessage() == null ? "" : error.getMessage();
            }
            return null;
        }
        if (e.getCode() != 11000) return null;
        return e.getMessage() == null ? "" : e.getMessage();
    }

    /** A Java name as words for a message: {@code BookmarkList} is "bookmark list", {@code ownerId} "owner ID". */
    static String words(String name) {
        List<String> words = new java.util.ArrayList<>();
        for (String word : name.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|_")) {
            String lower = word.toLowerCase(java.util.Locale.ROOT);
            if (!lower.isEmpty()) {
                words.add(ACRONYMS.contains(lower) ? lower.toUpperCase(java.util.Locale.ROOT) : lower);
            }
        }
        return String.join(" ", words);
    }

    private static final java.util.Set<String> ACRONYMS = java.util.Set.of("id", "url", "uri", "ip", "sku", "iban", "isbn",
        "api", "dns", "vat", "ean", "upc");

    private static Map<String, List<String>> uniqueIndexes(List<IndexSpec> indexes, Map<String, String> fields) {
        Map<String, String> components = new java.util.HashMap<>();
        fields.forEach((component, stored) -> components.put(stored, component));
        Map<String, List<String>> result = new java.util.HashMap<>();
        for (IndexSpec index : indexes) {
            if (!index.unique() || index.name().isBlank()) continue;
            // A searchable @Encrypt field's index is on its <field>_idx hash; name the component.
            result.put(index.name(), index.keys().keySet().stream().map(key -> components.getOrDefault(key,
                key.endsWith("_idx") ? components.getOrDefault(key.substring(0, key.length() - 4), key) : key)).toList());
        }
        return Map.copyOf(result);
    }
}
