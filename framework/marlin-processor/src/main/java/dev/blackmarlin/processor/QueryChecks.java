package dev.blackmarlin.processor;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.Plugin;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.PrimitiveType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;

/**
 * Black Marlin's build checks on query builder calls (ADR 0086). The annotation processor sees
 * declarations only; this javac plugin reads method bodies after javac has type-checked them,
 * through the Compiler Tree API, so a mistake in a query fails the build instead of the request.
 * Turned on with {@code -Xplugin:Marlin}, which generated apps pass to {@code compileJava}.
 * Without it, the same checks run when the query does, with the same messages.
 *
 * <p>Checks so far, on a {@code select()} or {@code select(Record.class)} chain written in one
 * expression:
 * <ul>
 *   <li>a relation path's property, such as {@code Book_.author.name}, needs the path's
 *       {@code join} or {@code leftJoin} on the same chain;
 *   <li>{@code where} takes no aggregates, and a select of entities doesn't order by one;
 *   <li>the record of {@code select(Record.class)} is declared in the repository and isn't a
 *       result shape;
 *   <li>without {@code columns(...)}, each component is a component of the entity, by name and
 *       type; with it, one value per component, each of the component's type;
 *   <li>in a grouped select, each column is grouped or an aggregate;
 *   <li>a locked select returns rows, and {@code skipLocked()} or {@code noWait()} follows its
 *       lock;
 *   <li>{@code update()} sets something, has a {@code where} or {@code all()}, sets only the
 *       entity's own columns, and none it keeps itself; {@code setNull} clears only a column that
 *       can be null;
 *   <li>{@code exists(...)} takes a condition on the related table's own columns.
 * </ul>
 * A subquery, such as {@code customers.select(Customer_.id).where(...)} in {@code in(...)}, is
 * checked as a chain of its own.
 * A chain that starts from a variable, or a condition held in one, is left to the runtime check,
 * since the build can't see every call that shapes it.
 */
public final class QueryChecks implements Plugin {

    static final String SELECT = "dev.blackmarlin.data.Select";
    static final String PROJECTION = "dev.blackmarlin.data.Projection";
    static final String RELATION = "dev.blackmarlin.data.Relation";
    static final String EXPRESSION = "dev.blackmarlin.data.Expression";
    static final String AGGREGATE = "dev.blackmarlin.data.Aggregate";
    static final String SUBQUERY = "dev.blackmarlin.data.Subquery";
    static final String UPDATE = "dev.blackmarlin.data.Update";
    static final String PROPERTY = "dev.blackmarlin.data.Property";
    /** The select methods that lock, and the statements that can't. */
    private static final Set<String> LOCKS = Set.of("forUpdate", "forNoKeyUpdate", "forShare");
    private static final Set<String> UNLOCKABLE = Set.of("count", "exists", "delete", "hardDelete", "aggregate");
    /** Components update() keeps itself, by annotation. */
    private static final Map<String, String> MANAGED = Map.of("dev.blackmarlin.data.Id", "the id",
        "dev.blackmarlin.data.TenantId", "the @TenantId", "dev.blackmarlin.data.Version", "the @Version",
        "dev.blackmarlin.data.UpdatedAt", "the @UpdatedAt", "dev.blackmarlin.data.UpdatedBy", "the @UpdatedBy");
    /** The methods that run a select: a chain is read back from one of these. */
    private static final Map<String, Set<String>> TERMINALS = Map.of(
        SELECT, Set.of("list", "first", "count", "exists", "page", "slice", "delete", "hardDelete", "into", "aggregate"),
        PROJECTION, Set.of("list", "first", "count", "page"),
        SUBQUERY, Set.of(),
        UPDATE, Set.of("execute"));
    /** The calls whose arguments may name a relation's properties. */
    private static final Set<String> READS = Set.of("where", "orderBy", "columns", "groupBy", "having", "aggregate");

    @Override
    public String getName() {
        return "Marlin";
    }

    @Override
    public void init(JavacTask task, String... args) {
        Trees trees = Trees.instance(task);
        task.addTaskListener(new TaskListener() {
            @Override
            public void finished(TaskEvent event) {
                if (event.getKind() != TaskEvent.Kind.ANALYZE || event.getTypeElement() == null) {
                    return;
                }
                Elements elements = task.getElements();
                if (elements.getTypeElement(SELECT) == null || elements.getTypeElement(UPDATE) == null) {
                    return;
                }
                TreePath path = trees.getPath(event.getTypeElement());
                if (path != null) {
                    new Scanner(trees, task.getTypes(), elements, event.getCompilationUnit()).scan(path, null);
                }
            }
        });
    }

    /** Finds the select chains in one class and checks each. */
    private static final class Scanner extends TreePathScanner<Void, Void> {

        private final Trees trees;
        private final Types types;
        private final CompilationUnitTree unit;
        private final TypeElement select;
        private final TypeElement projection;
        private final TypeElement subquery;
        private final TypeElement update;
        private final TypeElement property;
        private final TypeMirror relation;
        private final TypeMirror aggregate;
        private final TypeElement expression;
        /** The createQueryBuilder checks, when marlin-data has the builder. */
        private final BuilderChecks builders;

        Scanner(Trees trees, Types types, Elements elements, CompilationUnitTree unit) {
            this.trees = trees;
            this.types = types;
            this.unit = unit;
            this.select = elements.getTypeElement(SELECT);
            this.projection = elements.getTypeElement(PROJECTION);
            this.subquery = elements.getTypeElement(SUBQUERY);
            this.update = elements.getTypeElement(UPDATE);
            this.property = elements.getTypeElement(PROPERTY);
            this.relation = types.erasure(elements.getTypeElement(RELATION).asType());
            this.aggregate = types.erasure(elements.getTypeElement(AGGREGATE).asType());
            this.expression = elements.getTypeElement(EXPRESSION);
            this.builders = BuilderChecks.available(elements) ? new BuilderChecks(trees, types, elements, unit, this::error)
                : null;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            ExecutableElement method = chainMethod(node);
            if (method != null && TERMINALS.get(((TypeElement) method.getEnclosingElement()).getQualifiedName().toString())
                .contains(method.getSimpleName().toString())) {
                check(node);
            }
            ExpressionTree sub = subqueryArgument(node);
            if (sub != null) {
                check(sub);
            }
            if (builders != null) {
                builders.visit(node);
            }
            return super.visitMethodInvocation(node, unused);
        }

        /** The {@code Select}, {@code Projection}, {@code Subquery} or {@code Update} method a call runs, or null. */
        private ExecutableElement chainMethod(MethodInvocationTree call) {
            Element element = element(call);
            return element instanceof ExecutableElement m && (m.getEnclosingElement().equals(select)
                || m.getEnclosingElement().equals(projection) || m.getEnclosingElement().equals(subquery)
                || m.getEnclosingElement().equals(update)) ? m : null;
        }

        /** The subquery of {@code property.in(subquery)} or {@code notIn}, or null. */
        private ExpressionTree subqueryArgument(MethodInvocationTree call) {
            return element(call) instanceof ExecutableElement m && m.getEnclosingElement().equals(property)
                && (m.getSimpleName().contentEquals("in") || m.getSimpleName().contentEquals("notIn"))
                && call.getArguments().size() == 1
                && types.asElement(trees.getTypeMirror(TreePath.getPath(unit, call.getArguments().getFirst())))
                    instanceof TypeElement t && t.equals(subquery) ? call.getArguments().getFirst() : null;
        }

        /** Whether {@code call} runs a method of {@code Relation}, such as {@code exists}. */
        private boolean relationMethod(MethodInvocationTree call, String... names) {
            return element(call) instanceof ExecutableElement m && m.getEnclosingElement() instanceof TypeElement t
                && types.isSameType(types.erasure(t.asType()), relation) && Set.of(names).contains(m.getSimpleName().toString());
        }

        private Element element(Tree tree) {
            return trees.getElement(TreePath.getPath(unit, tree));
        }

        private String name(MethodInvocationTree call) {
            return chainMethod(call).getSimpleName().toString();
        }

        /** One chain, read back from its end to the {@code select} or {@code update} that started it. */
        private void check(ExpressionTree end) {
            List<MethodInvocationTree> calls = new ArrayList<>();
            ExpressionTree receiver = end;
            while (receiver instanceof MethodInvocationTree call && chainMethod(call) != null) {
                calls.add(0, call);
                receiver = call.getMethodSelect() instanceof MemberSelectTree member ? member.getExpression() : null;
            }
            // Only a chain that starts at a repository's select shows every call that shapes it.
            if (!(receiver instanceof MethodInvocationTree start) || !(start.getMethodSelect() instanceof MemberSelectTree name)
                || !(name.getIdentifier().contentEquals("select") || name.getIdentifier().contentEquals("update"))) {
                return;
            }
            Element kind = types.asElement(trees.getTypeMirror(TreePath.getPath(unit, start)));
            boolean projected = projection.equals(kind);
            joins(calls);
            for (MethodInvocationTree call : calls) {
                String method = name(call);
                if (method.equals("where")) {
                    for (ExpressionTree argument : call.getArguments()) {
                        ExpressionTree found = firstAggregate(argument);
                        if (found != null) {
                            error(found, "where(...) can't compare " + describe(found) + ": where filters rows before"
                                + " they're grouped. Compare it in having(...), on a select(Record.class) with groupBy(...).");
                        }
                    }
                } else if (method.equals("orderBy") && !projected) {
                    for (ExpressionTree argument : call.getArguments()) {
                        ExpressionTree found = firstAggregate(argument);
                        if (found != null) {
                            error(found, "Can't order by " + describe(found) + " here: an aggregate orders groups. Use"
                                + " select(Record.class) with groupBy(...), or order by a property.");
                        }
                    }
                }
            }
            if (projected) {
                projection(start, name, calls);
            } else if (select.equals(kind)) {
                locks(calls);
            } else if (update.equals(kind)) {
                update(start, calls);
            }
        }

        /** A lock on a statement that returns no rows, a second lock, or a wait without one. */
        private void locks(List<MethodInvocationTree> calls) {
            String lock = null;
            for (MethodInvocationTree call : calls) {
                String method = name(call);
                if (LOCKS.contains(method)) {
                    if (lock != null) {
                        error(call, method + "() after " + lock + ": a select takes one lock. Keep one.");
                        return;
                    }
                    lock = method + "()";
                } else if ((method.equals("skipLocked") || method.equals("noWait")) && lock == null) {
                    error(call, method + "() goes after forUpdate(), forNoKeyUpdate() or forShare().");
                    return;
                } else if (UNLOCKABLE.contains(method) && lock != null) {
                    String statement = method.equals("aggregate") ? "aggregate(" + describe(call.getArguments().getFirst()) + ")"
                        : method + "()";
                    error(call, statement + " can't lock rows: Postgres locks the rows a select returns. Remove " + lock
                        + ", or lock the rows with list() first.");
                    return;
                }
            }
        }

        /** An update that sets nothing, changes every row, or sets a column it shouldn't. */
        private void update(MethodInvocationTree start, List<MethodInvocationTree> calls) {
            if (!(trees.getTypeMirror(TreePath.getPath(unit, start)) instanceof DeclaredType type)
                || type.getTypeArguments().size() != 1
                || !(types.asElement(type.getTypeArguments().getFirst()) instanceof TypeElement entity)) {
                return;
            }
            String en = entity.getSimpleName().toString();
            boolean sets = false;
            boolean filtered = false;
            Set<String> seen = new HashSet<>();
            for (MethodInvocationTree call : calls) {
                String method = name(call);
                if (method.equals("where") || method.equals("all")) {
                    filtered = true;
                }
                if (!method.equals("set") && !method.equals("setNull")) {
                    continue;
                }
                sets = true;
                ExpressionTree target = call.getArguments().getFirst();
                if (target instanceof MemberSelectTree member && path(member) != null) {
                    VariableElement via = path(member);
                    error(target, "set(" + via.getEnclosingElement().getSimpleName() + "." + via.getSimpleName() + "."
                        + member.getIdentifier() + ", ...) changes another table. Update " + via.getSimpleName()
                        + " through its own repository.");
                    return;
                }
                if (!(element(target) instanceof VariableElement field) || field.getKind() != ElementKind.FIELD) {
                    continue;   // a property held in a variable: the runtime check decides
                }
                String name = field.getSimpleName().toString();
                RecordComponentElement component = entity.getRecordComponents().stream()
                    .filter(c -> c.getSimpleName().contentEquals(name)).findFirst().orElse(null);
                if (component == null) {
                    continue;
                }
                String managed = component.getAnnotationMirrors().stream()
                    .map(a -> MANAGED.get(a.getAnnotationType().toString())).filter(java.util.Objects::nonNull)
                    .findFirst().orElse(null);
                if (managed != null) {
                    error(target, name + " is " + managed + " of " + en + ", which update() doesn't set. Leave it out"
                        + (managed.equals("the id") || managed.equals("the @TenantId") ? "." : ": update() keeps it current."));
                    return;
                }
                if (!seen.add(name)) {
                    error(target, name + " is set twice on this update. Set it once.");
                    return;
                }
                if (method.equals("setNull") && component.asType().getKind().isPrimitive()) {
                    error(target, en + "." + name + " is " + component.asType() + ", which can't be null. Give it a value"
                        + " with set(...).");
                    return;
                }
            }
            MethodInvocationTree last = calls.isEmpty() ? start : calls.getLast();
            if (!sets) {
                error(last, "update() sets nothing. Add set(...) or setNull(...).");
            } else if (!filtered) {
                error(last, "update() without where(...) would change every " + en + ". Add a condition, or call all() to"
                    + " change every row.");
            }
        }

        /** Reports each relation property the chain reads whose relation it doesn't join. */
        private void joins(List<MethodInvocationTree> calls) {
            Set<Element> joined = new HashSet<>();
            for (MethodInvocationTree call : calls) {
                String method = name(call);
                if (method.equals("join") || method.equals("leftJoin")) {
                    Element target = element(call.getArguments().getFirst());
                    if (!(target instanceof VariableElement field) || field.getKind() != ElementKind.FIELD) {
                        return;     // a relation held in a variable: the runtime check decides
                    }
                    joined.add(field);
                }
            }
            for (MethodInvocationTree call : calls) {
                if (READS.contains(name(call))) {
                    for (ExpressionTree argument : call.getArguments()) {
                        paths(argument, joined);
                    }
                }
            }
        }

        /** Reports each relation property in {@code argument} whose relation isn't joined. */
        private void paths(ExpressionTree argument, Set<Element> joined) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                    if (subqueryArgument(node) != null) {
                        return scan(new TreePath(getCurrentPath(), node.getMethodSelect()), null);   // checked on its own
                    }
                    if (relationMethod(node, "exists", "notExists") && node.getMethodSelect() instanceof MemberSelectTree on
                        && element(on.getExpression()) instanceof VariableElement owner) {
                        String relationName = owner.getEnclosingElement().getSimpleName() + "." + owner.getSimpleName();
                        for (ExpressionTree inner : node.getArguments()) {
                            existsPaths(inner, relationName);
                        }
                        return null;
                    }
                    return super.visitMethodInvocation(node, unused);
                }

                @Override
                public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                    VariableElement path = path(node);
                    if (path != null && !joined.contains(path)) {
                        String owner = path.getEnclosingElement().getSimpleName() + "." + path.getSimpleName();
                        error(node, owner + "." + node.getIdentifier() + " needs .join(" + owner + ") or .leftJoin(" + owner
                            + ") on this select.");
                        return null;
                    }
                    return super.visitMemberSelect(node, unused);
                }
            }.scan(TreePath.getPath(unit, argument), null);
        }

        /** Reports a relation's property in the condition of {@code relationName.exists(...)}. */
        private void existsPaths(ExpressionTree inner, String relationName) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                    VariableElement path = path(node);
                    if (path != null) {
                        error(node, relationName + ".exists(...) takes a condition on the related table's own columns, not "
                            + path.getEnclosingElement().getSimpleName() + "." + path.getSimpleName() + "."
                            + node.getIdentifier() + ". Write that query with @Query.");
                        return null;
                    }
                    return super.visitMemberSelect(node, unused);
                }
            }.scan(TreePath.getPath(unit, inner), null);
        }

        /** The relation field of a path property such as {@code Book_.author.name}, or null. */
        private VariableElement path(MemberSelectTree node) {
            return element(node.getExpression()) instanceof VariableElement field && field.getKind() == ElementKind.FIELD
                && types.isSubtype(types.erasure(field.asType()), relation)
                && element(node) instanceof VariableElement property && property.getKind() == ElementKind.FIELD ? field : null;
        }

        // ------------------------------------------------------------------ select(Record.class)

        private void projection(MethodInvocationTree start, MemberSelectTree name, List<MethodInvocationTree> calls) {
            if (!(trees.getTypeMirror(TreePath.getPath(unit, start)) instanceof DeclaredType type)
                || type.getTypeArguments().size() != 2
                || !(types.asElement(type.getTypeArguments().get(0)) instanceof TypeElement entity)
                || !(types.asElement(type.getTypeArguments().get(1)) instanceof TypeElement record)
                || record.getKind() != ElementKind.RECORD
                || !(types.asElement(trees.getTypeMirror(TreePath.getPath(unit, name.getExpression()))) instanceof TypeElement repo)
                || repo.getQualifiedName().toString().startsWith("dev.blackmarlin.data.")) {
                return;
            }
            String r = record.getSimpleName().toString();
            String repository = repo.getSimpleName().toString();
            ExpressionTree literal = start.getArguments().getFirst();
            if (!record.getEnclosingElement().equals(repo)) {
                error(literal, Projections.undeclared(r, repository));
                return;
            }
            if (!record.getRecordComponents().isEmpty()
                && types.isSameType(record.getRecordComponents().getFirst().asType(), entity.asType())) {
                error(literal, Projections.shape(r, repository));
                return;
            }
            List<? extends RecordComponentElement> components = record.getRecordComponents();
            MethodInvocationTree columns = null;
            List<MethodInvocationTree> groups = new ArrayList<>();
            for (MethodInvocationTree call : calls) {
                switch (name(call)) {
                    case "columns" -> columns = call;
                    case "groupBy" -> groups.add(call);
                    default -> {
                    }
                }
            }
            if (columns == null) {
                String unmatched = Projections.unmatched(record, entity, types);
                if (unmatched != null) {
                    error(literal, unmatched);
                } else if (!groups.isEmpty()) {
                    grouping(record, groups, null);
                }
                return;
            }
            List<? extends ExpressionTree> values = columns.getArguments();
            if (values.size() != components.size()) {
                error(columns, "columns(...) gives " + values.size() + " value" + (values.size() == 1 ? "" : "s") + ", but " + r
                    + " has " + components.size() + " component" + (components.size() == 1 ? "" : "s") + " ("
                    + String.join(", ", components.stream().map(c -> c.getSimpleName().toString()).toList())
                    + "). Give one per component, in order.");
                return;
            }
            for (int i = 0; i < values.size(); i++) {
                TypeMirror value = valueType(values.get(i));
                TypeMirror component = components.get(i).asType();
                if (value != null && !types.isSameType(boxed(component), value)) {
                    String fix = component.getKind().isPrimitive() && unboxed(value) != null ? unboxed(value).toString()
                        : Projections.display(value);
                    error(values.get(i), r + "." + components.get(i).getSimpleName() + " is " + Projections.display(component)
                        + ", but columns(...) gives it " + values.get(i) + ", which is " + Projections.display(value)
                        + ". Make the component " + fix + ".");
                    return;
                }
            }
            boolean aggregated = values.stream().anyMatch(v -> isAggregate(v));
            if (!groups.isEmpty() || aggregated) {
                grouping(record, groups, values);
            }
        }

        /**
         * Reports a column that's neither grouped nor aggregated: {@code values} from
         * {@code columns(...)}, or null when the components read the entity's columns by name.
         */
        private void grouping(TypeElement record, List<MethodInvocationTree> groups, List<? extends ExpressionTree> values) {
            Set<String> grouped = new HashSet<>();
            Set<String> fields = new HashSet<>();
            for (MethodInvocationTree call : groups) {
                for (ExpressionTree argument : call.getArguments()) {
                    grouped.add(argument.toString());
                    Element element = element(argument);
                    if (!(element instanceof VariableElement field) || field.getKind() != ElementKind.FIELD) {
                        return;     // a property held in a variable: the runtime check decides
                    }
                    if (!types.isSubtype(types.erasure(field.getEnclosingElement().asType()), relation)) {
                        fields.add(field.getSimpleName().toString());
                    }
                }
            }
            List<? extends RecordComponentElement> components = record.getRecordComponents();
            for (int i = 0; i < components.size(); i++) {
                String component = components.get(i).getSimpleName().toString();
                boolean ok = values == null ? fields.contains(component)
                    : isAggregate(values.get(i)) || grouped.contains(values.get(i).toString());
                if (!ok) {
                    error(values == null ? groups.getFirst() : values.get(i), record.getSimpleName() + "." + component
                        + " isn't grouped or aggregated. Add its column to groupBy(...), or aggregate it, such as with max().");
                    return;
                }
            }
        }

        // ------------------------------------------------------------------ types

        private boolean isAggregate(ExpressionTree tree) {
            TypeMirror type = trees.getTypeMirror(TreePath.getPath(unit, tree));
            return type != null && type.getKind() == TypeKind.DECLARED && types.isSameType(types.erasure(type), aggregate);
        }

        /** The first aggregate in {@code tree}, such as {@code Order_.total.sum()}, or null. */
        private ExpressionTree firstAggregate(ExpressionTree tree) {
            ExpressionTree[] found = new ExpressionTree[1];
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
                    if (found[0] == null && isAggregate(node)) {
                        found[0] = node;
                        return null;
                    }
                    return super.visitMethodInvocation(node, unused);
                }
            }.scan(TreePath.getPath(unit, tree), null);
            return found[0];
        }

        /**
         * An aggregate as the runtime names it: {@code total.sum()}, or
         * {@code Order_.customer.id.countDistinct()} on a relation's column.
         */
        private String describe(ExpressionTree aggregateCall) {
            MethodInvocationTree call = (MethodInvocationTree) aggregateCall;
            if (!(call.getMethodSelect() instanceof MemberSelectTree method)) {
                return aggregateCall.toString();
            }
            ExpressionTree property = method.getExpression();
            String of = property instanceof MemberSelectTree member && path(member) != null
                ? path(member).getEnclosingElement().getSimpleName() + "." + path(member).getSimpleName() + "."
                    + member.getIdentifier()
                : element(property) != null ? element(property).getSimpleName().toString() : property.toString();
            return of + "." + method.getIdentifier() + "()";
        }

        /** The {@code T} of an {@code Expression<E, T>}, or null when it can't be read. */
        private TypeMirror valueType(ExpressionTree tree) {
            TypeMirror type = trees.getTypeMirror(TreePath.getPath(unit, tree));
            return type == null ? null : expressionArgument(type);
        }

        private TypeMirror expressionArgument(TypeMirror type) {
            if (type instanceof DeclaredType d && d.asElement().equals(expression)) {
                return d.getTypeArguments().size() == 2 ? d.getTypeArguments().get(1) : null;
            }
            for (TypeMirror parent : types.directSupertypes(type)) {
                TypeMirror found = expressionArgument(parent);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }

        private TypeMirror boxed(TypeMirror type) {
            return type instanceof PrimitiveType p ? types.boxedClass(p).asType() : type;
        }

        private PrimitiveType unboxed(TypeMirror type) {
            try {
                return types.unboxedType(type);
            } catch (IllegalArgumentException notABox) {
                return null;
            }
        }

        private void error(Tree at, String message) {
            trees.printMessage(Diagnostic.Kind.ERROR, message, at, unit);
        }
    }
}
