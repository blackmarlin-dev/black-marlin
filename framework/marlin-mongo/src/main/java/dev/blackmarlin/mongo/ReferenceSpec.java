package dev.blackmarlin.mongo;

/** A generated link from one document component to another document's id and its read scope. */
public record ReferenceSpec(String component, String stored, String collection, DocumentMapper<?> mapper,
                            java.util.List<DocumentField> metadata) {
    public ReferenceSpec {
        metadata = java.util.List.copyOf(metadata);
    }

    public ReferenceSpec(String component, String stored, String collection, DocumentMapper<?> mapper) {
        this(component, stored, collection, mapper, java.util.List.of());
    }

    public java.util.Optional<DocumentField> field(DocumentField.Kind kind) {
        return metadata.stream().filter(candidate -> candidate.kind() == kind).findFirst();
    }
}
