package dev.blackmarlin.processor;

import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.TreePath;
import com.sun.source.util.Trees;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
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
import javax.lang.model.util.ElementFilter;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * The build checks of {@code createQueryBuilder} chains (ADR 0086, section 3), run by
 * {@link QueryChecks}. Every string a builder method takes must be a constant, and is read with
 * {@link QueryTokens}, the tokenizer marlin-data runs, so a syntax mistake fails the build with the
 * message it would give at runtime. A chain written in one expression from a repository's
 * {@code createQueryBuilder("alias")} is checked as a whole against the generated metamodel:
 * aliases, properties, relations, parameters and their types, what each terminal can return, and
 * the result shape {@code ...AndSelect} loads into. A chain that starts from a variable has its
 * strings checked one call at a time, and the rest when it runs.
 */
final class BuilderChecks {

    static final String QUERY_BUILDER = "dev.blackmarlin.data.QueryBuilder";
    static final String WRITE_BUILDER = "dev.blackmarlin.data.WriteQueryBuilder";
    static final String WHERE_BUILDER = "dev.blackmarlin.data.WhereExpressionBuilder";
    static final String CRUD = "dev.blackmarlin.data.CrudRepository";
    private static final String DELETED_AT = "dev.blackmarlin.data.DeletedAt";

    private static final Set<String> CONDITIONS = Set.of("where", "andWhere", "orWhere", "having", "andHaving", "orHaving");
    private static final Set<String> JOINS = Set.of("innerJoin", "leftJoin", "innerJoinAndSelect", "leftJoinAndSelect");
    private static final Set<String> ROWS = Set.of("getMany", "getOne", "getOneOrFail", "getManyAndCount");
    private static final Set<String> TERMINALS = Set.of("getMany", "getOne", "getOneOrFail", "getManyAndCount", "getCount",
        "getExists", "getRawMany", "getRawOne", "getSql", "getQueryAndParameters");
    private static final Set<String> WRITES = Set.of("update", "delete", "softDelete", "restore");
    /** Components {@code update()} keeps itself, by annotation. */
    private static final Map<String, String> MANAGED = Map.of("dev.blackmarlin.data.Id", "the id",
        "dev.blackmarlin.data.TenantId", "the @TenantId", "dev.blackmarlin.data.Version", "the @Version",
        "dev.blackmarlin.data.UpdatedAt", "the @UpdatedAt", "dev.blackmarlin.data.UpdatedBy", "the @UpdatedBy");

    private final Trees trees;
    private final Types types;
    private final Elements elements;
    private final CompilationUnitTree unit;
    private final BiConsumer<Tree, String> error;
    private final TypeMirror property;
    private final TypeMirror relation;
    private final TypeMirror collection;
    private final TypeMirror object;

    BuilderChecks(Trees trees, Types types, Elements elements, CompilationUnitTree unit, BiConsumer<Tree, String> error) {
        this.trees = trees;
        this.types = types;
        this.elements = elements;
        this.unit = unit;
        this.error = error;
        this.property = types.erasure(elements.getTypeElement(QueryChecks.PROPERTY).asType());
        this.relation = types.erasure(elements.getTypeElement(QueryChecks.RELATION).asType());
        this.collection = types.erasure(elements.getTypeElement("java.util.Collection").asType());
        this.object = elements.getTypeElement("java.lang.Object").asType();
    }

    /** Whether marlin-data on the class path has the query builder. */
    static boolean available(Elements elements) {
        return elements.getTypeElement(QUERY_BUILDER) != null && elements.getTypeElement(WRITE_BUILDER) != null;
    }

    /** Checks one call: its strings, and its chain when it ends one. */
    void visit(MethodInvocationTree call) {
        String owner = owner(call);
        if (owner == null) {
            return;
        }
        String name = name(call);
        if (owner.equals(CRUD) && name.equals("createQueryBuilder") && call.getArguments().size() == 1) {
            name(call.getArguments().getFirst(), "createQueryBuilder", "createQueryBuilder(\"%s\")", "");
            return;
        }
        if (!owner.equals(QUERY_BUILDER) && !owner.equals(WRITE_BUILDER) && !owner.equals(WHERE_BUILDER)) {
            return;
        }
        strings(call, name);
        if ((owner.equals(QUERY_BUILDER) && TERMINALS.contains(name)) || (owner.equals(WRITE_BUILDER)
            && name.equals("execute"))) {
            chain(call);
        }
    }

    // ------------------------------------------------------------------ one call's strings

    /** Each string argument is a constant, and reads as the runtime reads it. */
    private void strings(MethodInvocationTree call, String name) {
        List<? extends ExpressionTree> args = call.getArguments();
        if (args.isEmpty() || !isString(args.getFirst()) && !(name.equals("select") || name.equals("addSelect"))) {
            return;
        }
        ExpressionTree first = args.getFirst();
        if (CONDITIONS.contains(name)) {
            String text = constant(first, name, " Put values in parameters: ." + name + "(\"user.name = :name\","
                + " Map.of(\"name\", name)).");
            if (text != null) {
                tokens(first, text, name + "(\"" + text + "\")");
            }
        } else if (name.equals("select") || name.equals("addSelect")) {
            for (ExpressionTree item : listItems(first)) {
                String text = constant(item, name, "");
                if (text == null) {
                    continue;
                }
                String alias = args.size() > 1 ? constant(args.get(1), name, "") : null;
                String selectCall = alias == null ? "addSelect(\"" + text + "\")"
                    : "addSelect(\"" + text + "\", \"" + alias + "\")";
                tokens(item, text, selectCall);
                if (alias != null) {
                    check(args.get(1), () -> QueryTokens.name(alias, selectCall));
                }
            }
        } else if (name.equals("groupBy") || name.equals("addGroupBy")) {
            String text = constant(first, name, "");
            if (text != null) {
                tokens(first, text, "groupBy(\"" + text + "\")");
            }
        } else if (name.equals("orderBy") || name.equals("addOrderBy")) {
            String text = constant(first, name, " To sort by a request's field, use the typed select().orderBy(Sort).");
            String order = args.size() > 1 ? constant(args.get(1), name, "") : "ASC";
            if (text != null && order != null) {
                String orderCall = "orderBy(\"" + text + "\", \"" + order + "\")";
                tokens(first, text, orderCall);
                check(args.size() > 1 ? args.get(1) : first, () -> QueryTokens.descending(order, orderCall));
            }
        } else if (JOINS.contains(name) && args.size() == 2) {
            String path = constant(first, name, "");
            String alias = constant(args.get(1), name, "");
            if (path != null && alias != null) {
                check(args.get(1), () -> QueryTokens.name(alias, name + "(\"" + path + "\", \"" + alias + "\")"));
            }
        } else if (name.equals("setLock")) {
            String mode = constant(first, name, "");
            if (mode != null) {
                check(first, () -> QueryTokens.lockClause(mode, "setLock(\"" + mode + "\")"));
            }
        } else if (name.equals("setOnLocked")) {
            String behaviour = constant(first, name, "");
            if (behaviour != null) {
                check(first, () -> QueryTokens.onLocked(behaviour, "setOnLocked(\"" + behaviour + "\")"));
            }
        } else if (name.equals("setParameter")) {
            name(first, name, "setParameter(\"%s\", ...)", "");
        }
    }

    /** A constant name argument, checked as {@link QueryTokens#name} checks it. */
    private void name(ExpressionTree tree, String method, String call, String hint) {
        String value = constant(tree, method, hint);
        if (value != null) {
            check(tree, () -> QueryTokens.name(value, call.formatted(value)));
        }
    }

    private void tokens(Tree at, String text, String call) {
        check(at, () -> QueryTokens.tokens(text, call));
    }

    /** Runs a check from {@link QueryTokens}, reporting what it throws at {@code at}. */
    private void check(Tree at, Runnable check) {
        try {
            check.run();
        } catch (IllegalArgumentException | IllegalStateException e) {
            error.accept(at, e.getMessage());
        }
    }

    /** The items of {@code List.of(...)}, or the argument itself. */
    private List<? extends ExpressionTree> listItems(ExpressionTree tree) {
        if (tree instanceof MethodInvocationTree call && element(call) instanceof ExecutableElement m
            && m.getSimpleName().contentEquals("of") && m.getEnclosingElement() instanceof TypeElement t
            && t.getQualifiedName().contentEquals("java.util.List")) {
            return call.getArguments();
        }
        return List.of(tree);
    }

    /** The string's value; when it isn't a constant, reports so and returns null. */
    private String constant(ExpressionTree tree, String method, String hint) {
        String value = value(tree);
        if (value == null) {
            error.accept(tree, method + "() takes a constant string, so the build can check it and no value can change the"
                + " SQL." + hint);
        }
        return value;
    }

    /** A literal, a constant, or a sum of them; null otherwise. */
    private String value(ExpressionTree tree) {
        if (tree instanceof LiteralTree literal && literal.getValue() instanceof String s) {
            return s;
        }
        if (tree instanceof ParenthesizedTree p) {
            return value(p.getExpression());
        }
        if (tree instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
            String left = value(b.getLeftOperand());
            String right = value(b.getRightOperand());
            return left == null || right == null ? null : left + right;
        }
        if ((tree instanceof IdentifierTree || tree instanceof MemberSelectTree) && element(tree) instanceof VariableElement v
            && v.getConstantValue() instanceof String s) {
            return s;
        }
        return null;
    }

    private boolean isString(ExpressionTree tree) {
        TypeMirror type = type(tree);
        return type != null && type.toString().equals("java.lang.String");
    }

    // ------------------------------------------------------------------ chains

    /** What the metamodel says of the entity: its properties, relations and their properties, by name. */
    private record Model(TypeElement entity, Map<String, TypeMirror> properties,
                         Map<String, Map<String, TypeMirror>> relations, boolean soft) {
    }

    private record Join(String alias, String relation, boolean left, boolean selected, String method, Tree at) {
    }

    /** A string of the chain: its text, the call messages name, where it is, and how its names read. */
    private record Text(String text, String call, Tree at, Kind kind) {
    }

    private enum Kind { CONDITION, WRITE_CONDITION, SELECT, GROUP, ORDER }

    private record Selection(String text, String alias, String call, Tree at) {
    }

    /** A value for a parameter: where it's given and its type, or null when unknown. */
    private record Value(String call, Tree at, TypeMirror type) {
    }

    /** A column a string names: {@code order.status}, and the type its property holds. */
    private record Column(String path, TypeMirror type) {
    }

    private record Use(String name, boolean list, Column compared, String call, Tree at) {
    }

    /** One chain, from its {@code createQueryBuilder} to {@code end}. */
    private void chain(MethodInvocationTree end) {
        List<MethodInvocationTree> calls = new ArrayList<>();
        ExpressionTree receiver = end;
        while (receiver instanceof MethodInvocationTree call && (QUERY_BUILDER.equals(owner(call))
            || WRITE_BUILDER.equals(owner(call)))) {
            calls.add(0, call);
            receiver = call.getMethodSelect() instanceof MemberSelectTree member ? member.getExpression() : null;
        }
        if (!(receiver instanceof MethodInvocationTree start) || !CRUD.equals(owner(start))
            || !name(start).equals("createQueryBuilder") || start.getArguments().size() != 1) {
            return;
        }
        String root = value(start.getArguments().getFirst());
        if (root == null || !root.matches("[A-Za-z_][A-Za-z0-9_]*")
            || !(type(start) instanceof DeclaredType builder) || builder.getTypeArguments().size() != 1
            || !(types.asElement(builder.getTypeArguments().getFirst()) instanceof TypeElement entity)) {
            return;
        }
        Model model = model(entity);
        TypeElement repository = start.getMethodSelect() instanceof MemberSelectTree m
            && types.asElement(type(m.getExpression())) instanceof TypeElement r ? r : null;
        if (model != null) {
            new Chain(root, model, repository, calls, end).run();
        }
    }

    /** The entity's metamodel, as {@code Order_} declares it; null when there's none. */
    private Model model(TypeElement entity) {
        String pkg = elements.getPackageOf(entity).getQualifiedName().toString();
        String binary = entity.getQualifiedName().toString().substring(pkg.isEmpty() ? 0 : pkg.length() + 1);
        TypeElement meta = elements.getTypeElement((pkg.isEmpty() ? "" : pkg + ".") + binary.replace('.', '_') + "_");
        if (meta == null) {
            return null;
        }
        Map<String, TypeMirror> properties = new LinkedHashMap<>();
        Map<String, Map<String, TypeMirror>> relations = new LinkedHashMap<>();
        for (VariableElement field : ElementFilter.fieldsIn(meta.getEnclosedElements())) {
            if (!field.getModifiers().contains(Modifier.STATIC)) {
                continue;
            }
            TypeMirror held = valueOf(field.asType());
            if (held != null) {
                properties.put(field.getSimpleName().toString(), held);
            } else if (types.isAssignable(types.erasure(field.asType()), relation)
                && types.asElement(field.asType()) instanceof TypeElement path) {
                Map<String, TypeMirror> own = new LinkedHashMap<>();
                for (VariableElement p : ElementFilter.fieldsIn(path.getEnclosedElements())) {
                    TypeMirror t = p.getModifiers().contains(Modifier.STATIC) ? null : valueOf(p.asType());
                    if (t != null) {
                        own.put(p.getSimpleName().toString(), t);
                    }
                }
                relations.put(field.getSimpleName().toString(), own);
            }
        }
        boolean soft = entity.getRecordComponents().stream().anyMatch(c -> annotated(c, DELETED_AT));
        return new Model(entity, properties, relations, soft);
    }

    /** {@code T} of a {@code Property<E, T>} type, or null when {@code type} isn't one. */
    private TypeMirror valueOf(TypeMirror type) {
        if (!(type instanceof DeclaredType declared) || !types.isAssignable(types.erasure(type), property)) {
            return null;
        }
        if (types.isSameType(types.erasure(type), property)) {
            return declared.getTypeArguments().size() == 2 ? declared.getTypeArguments().get(1) : null;
        }
        for (TypeMirror up : types.directSupertypes(type)) {
            TypeMirror found = valueOf(up);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private final class Chain {

        private final String root;
        private final Model model;
        private final TypeElement repository;
        private final List<MethodInvocationTree> calls;
        private final MethodInvocationTree end;
        private final String entity;
        private final List<Join> joins = new ArrayList<>();
        private final List<Text> texts = new ArrayList<>();
        private final List<Selection> selections = new ArrayList<>();
        private final Map<String, Value> values = new LinkedHashMap<>();
        private final List<Use> uses = new ArrayList<>();
        /** Every :name the strings hold, also those in a string with another mistake. */
        private final Set<String> mentioned = new LinkedHashSet<>();
        private final Map<String, Value> sets = new LinkedHashMap<>();
        /** Whether a parameter may come from somewhere the build can't read, such as a map in a variable. */
        private boolean open;
        /** Whether a name or alias isn't a constant, so the chain's names can't be read. */
        private boolean blind;
        private boolean grouped;
        private boolean distinct;
        private String lockCall;
        private String write;
        private boolean writeWhere;
        private boolean readWhere;

        Chain(String root, Model model, TypeElement repository, List<MethodInvocationTree> calls,
              MethodInvocationTree end) {
            this.root = root;
            this.model = model;
            this.repository = repository;
            this.calls = calls;
            this.end = end;
            this.entity = model.entity().getSimpleName().toString();
        }

        void run() {
            for (MethodInvocationTree call : calls) {
                read(call);
                if (blind) {
                    return;
                }
            }
            for (Text t : texts) {
                names(t);
            }
            parameters();
            terminal();
        }

        /** Records what one call adds, and reports what's wrong with it on its own. */
        private void read(MethodInvocationTree call) {
            String method = name(call);
            List<? extends ExpressionTree> args = call.getArguments();
            boolean writing = WRITE_BUILDER.equals(owner(call));
            if (JOINS.contains(method) && args.size() == 2) {
                join(call, method);
            } else if (CONDITIONS.contains(method)) {
                if (method.contains("aving")) {
                    grouped = true;
                } else if (writing) {
                    writeWhere = true;
                } else {
                    readWhere = true;
                }
                condition(args, method, writing ? Kind.WRITE_CONDITION : Kind.CONDITION);
            } else if (method.equals("select") || method.equals("addSelect")) {
                String alias = args.size() > 1 ? value(args.get(1)) : null;
                for (ExpressionTree item : listItems(args.getFirst())) {
                    String text = value(item);
                    if (text == null || args.size() > 1 && alias == null) {
                        blind = true;
                        return;
                    }
                    String selectCall = alias == null ? "addSelect(\"" + text + "\")"
                        : "addSelect(\"" + text + "\", \"" + alias + "\")";
                    selections.add(new Selection(text, alias, selectCall, item));
                    texts.add(new Text(text, selectCall, item, Kind.SELECT));
                }
            } else if (method.equals("groupBy") || method.equals("addGroupBy")) {
                grouped = true;
                text(args.getFirst(), "groupBy(\"%s\")", Kind.GROUP);
            } else if (method.equals("orderBy") || method.equals("addOrderBy")) {
                String order = args.size() > 1 ? value(args.get(1)) : "ASC";
                text(args.getFirst(), "orderBy(\"%s\", \"" + order + "\")", Kind.ORDER);
            } else if (method.equals("distinct")) {
                distinct = args.isEmpty() || !(args.getFirst() instanceof LiteralTree l && Boolean.FALSE.equals(l.getValue()));
            } else if (method.equals("setLock") && !args.isEmpty() && value(args.getFirst()) != null) {
                lockCall = "setLock(\"" + value(args.getFirst()) + "\")";
            } else if (method.equals("setParameter") && args.size() == 2) {
                String key = value(args.getFirst());
                if (key == null) {
                    open = true;
                } else {
                    values.put(key, new Value("setParameter(\"" + key + "\", ...)", args.getFirst(), type(args.get(1))));
                }
            } else if (method.equals("setParameters") || method.equals("set")) {
                Map<String, Value> into = method.equals("set") ? sets : values;
                if (!mapOf(args.getFirst(), method + "(Map.of(...))", into)) {
                    open = open || method.equals("setParameters");
                    if (method.equals("set")) {
                        sets.put("", null);
                    }
                }
            } else if (method.equals("withDeleted") && !model.soft()) {
                error.accept(call, QueryTokens.nothingDeleted(entity));
            } else if (WRITES.contains(method) && !writing) {
                write = method + "()";
                if (!joins.isEmpty()) {
                    error.accept(call, QueryTokens.writeWithJoins(write, entity, joins.getFirst().alias(), root));
                }
                if ((method.equals("softDelete") || method.equals("restore")) && !model.soft()) {
                    error.accept(call, QueryTokens.notSoft(write, entity));
                }
                if (method.equals("update") && args.size() == 1) {
                    otherEntity(args.getFirst(), "update");
                }
            } else if (method.equals("from") && writing && args.size() == 1) {
                otherEntity(args.getFirst(), "from");
            }
        }

        private void join(MethodInvocationTree call, String method) {
            List<? extends ExpressionTree> args = call.getArguments();
            String path = value(args.get(0));
            String alias = value(args.get(1));
            if (path == null || alias == null) {
                blind = true;
                return;
            }
            String joinCall = method + "(\"" + path + "\", \"" + alias + "\")";
            String wrong = QueryTokens.joinPath(joinCall, path, root, joins.stream().map(Join::alias).toList(),
                model.relations().isEmpty() ? "orders" : model.relations().keySet().iterator().next());
            if (wrong != null) {
                error.accept(args.get(0), wrong);
                blind = true;
                return;
            }
            String name = path.substring(path.indexOf('.') + 1);
            if (!model.relations().containsKey(name)) {
                error.accept(args.get(0), QueryTokens.unknownRelation(joinCall, entity, root, name,
                    List.copyOf(model.relations().keySet())));
                blind = true;
                return;
            }
            if (alias.equals(root) || joins.stream().anyMatch(j -> j.alias().equals(alias))) {
                error.accept(args.get(1), QueryTokens.aliasTwice(joinCall, alias));
                blind = true;
                return;
            }
            for (Join j : joins) {
                if (j.relation().equals(name)) {
                    error.accept(args.get(0), QueryTokens.relationTwice(joinCall, path, j.alias()));
                }
            }
            joins.add(new Join(alias, name, method.startsWith("left"), method.endsWith("AndSelect"), method, call));
        }

        /** A condition's text and parameters, or a {@code Brackets} group's. */
        private void condition(List<? extends ExpressionTree> args, String method, Kind kind) {
            ExpressionTree first = args.getFirst();
            if (first instanceof NewClassTree brackets) {
                if (!brackets(brackets, kind)) {
                    open = true;
                }
                return;
            }
            Text text = text(first, method + "(\"%s\")", kind);
            if (text != null && args.size() > 1 && !mapOf(args.get(1), text.call(), values)) {
                open = true;
            }
        }

        /** The conditions of {@code new Brackets(qb -> qb.where(...).orWhere(...))}; false when they can't be read. */
        private boolean brackets(NewClassTree brackets, Kind kind) {
            if (brackets.getArguments().size() != 1
                || !(brackets.getArguments().getFirst() instanceof LambdaExpressionTree lambda)
                || lambda.getParameters().size() != 1 || !(lambda.getBody() instanceof ExpressionTree body)) {
                return false;
            }
            List<MethodInvocationTree> inner = new ArrayList<>();
            ExpressionTree receiver = body;
            while (receiver instanceof MethodInvocationTree call && WHERE_BUILDER.equals(owner(call))) {
                inner.add(0, call);
                receiver = call.getMethodSelect() instanceof MemberSelectTree member ? member.getExpression() : null;
            }
            if (!(receiver instanceof IdentifierTree id) || !id.getName().equals(lambda.getParameters().getFirst().getName())) {
                return false;
            }
            for (MethodInvocationTree call : inner) {
                condition(call.getArguments(), name(call), kind);
            }
            return true;
        }

        private Text text(ExpressionTree tree, String call, Kind kind) {
            String text = value(tree);
            if (text == null) {
                blind = true;
                return null;
            }
            Text t = new Text(text, call.formatted(text), tree, kind);
            texts.add(t);
            return t;
        }

        /** The keys and value types of a {@code Map.of(...)} literal into {@code into}; false when it isn't one. */
        private boolean mapOf(ExpressionTree tree, String call, Map<String, Value> into) {
            if (!(tree instanceof MethodInvocationTree map) || !(element(map) instanceof ExecutableElement m)
                || !m.getSimpleName().contentEquals("of") || !(m.getEnclosingElement() instanceof TypeElement t)
                || !t.getQualifiedName().contentEquals("java.util.Map")) {
                return false;
            }
            List<? extends ExpressionTree> args = map.getArguments();
            for (int i = 0; i + 1 < args.size(); i += 2) {
                String key = value(args.get(i));
                if (key == null) {
                    return false;
                }
                into.put(key, new Value(call, args.get(i), type(args.get(i + 1))));
            }
            return true;
        }

        private void otherEntity(ExpressionTree classLiteral, String method) {
            if (type(classLiteral) instanceof DeclaredType c && c.getTypeArguments().size() == 1
                && types.asElement(c.getTypeArguments().getFirst()) instanceof TypeElement given
                && !given.getSimpleName().contentEquals(entity)) {
                error.accept(classLiteral, QueryTokens.otherEntity(method, given.getSimpleName().toString(), entity));
            }
        }

        // -------------------------------------------------------------- the strings' names

        private List<String> aliases() {
            List<String> out = new ArrayList<>();
            out.add(root);
            for (Join j : joins) {
                out.add(j.alias());
            }
            return out;
        }

        /** The names {@code orderBy} and {@code groupBy} may use: the selected values', as getRawMany() keys them. */
        private Set<String> selectedNames() {
            Set<String> out = new LinkedHashSet<>();
            if (selections.isEmpty() || selections.stream().anyMatch(s -> s.text().equals(root))) {
                for (String p : model.properties().keySet()) {
                    out.add(root + "_" + p);
                }
            }
            for (Join j : joins) {
                if (loads(j)) {
                    for (String p : model.relations().get(j.relation()).keySet()) {
                        out.add(j.alias() + "_" + p);
                    }
                }
            }
            for (Selection s : selections) {
                if (s.alias() != null) {
                    out.add(s.alias());
                } else {
                    String[] path = path(s.text());
                    if (path != null) {
                        out.add(path[0] + "_" + path[1]);
                    }
                }
            }
            return out;
        }

        /** Reads one string's names against the metamodel, recording its parameters. */
        private void names(Text t) {
            List<QueryTokens.Token> tokens;
            try {
                tokens = QueryTokens.tokens(t.text(), t.call());
            } catch (IllegalArgumentException reported) {
                return;   // its call reported it
            }
            for (QueryTokens.Token token : tokens) {
                if (token.kind() == QueryTokens.Kind.PARAM || token.kind() == QueryTokens.Kind.LIST) {
                    mentioned.add(token.text());
                }
            }
            if (t.kind() == Kind.SELECT && (t.text().equals(root) || joins.stream().anyMatch(j -> j.alias().equals(t.text())))) {
                return;
            }
            Set<String> selected = t.kind() == Kind.ORDER || t.kind() == Kind.GROUP ? selectedNames() : Set.of();
            check(t.at(), () -> QueryTokens.walk(tokens, new QueryTokens.Visitor<Column>() {
                @Override
                public void text(String sql) {
                }

                @Override
                public Column column(String alias, String name) {
                    return BuilderChecks.Chain.this.column(alias, name, t.call());
                }

                @Override
                public Column word(String word) {
                    if (t.kind() == Kind.WRITE_CONDITION && model.properties().containsKey(word)) {
                        return new Column(root + "." + word, model.properties().get(word));
                    }
                    if (selected.contains(word)) {
                        return null;
                    }
                    throw new IllegalArgumentException(aliases().contains(word) ? QueryTokens.alone(t.call(), word)
                        : QueryTokens.unqualified(t.call(), word, aliases()));
                }

                @Override
                public void param(String name, boolean list, Column compared) {
                    uses.add(new Use(name, list, compared, t.call(), t.at()));
                }
            }));
        }

        private Column column(String alias, String name, String call) {
            if (alias.equals(root)) {
                return find(model.properties(), alias, name, entity, call);
            }
            for (Join j : joins) {
                if (j.alias().equals(alias)) {
                    return find(model.relations().get(j.relation()), alias, name, root + "." + j.relation(), call);
                }
            }
            throw new IllegalArgumentException(QueryTokens.unknownAlias(call, alias, aliases()));
        }

        private Column find(Map<String, TypeMirror> properties, String alias, String name, String owner, String call) {
            TypeMirror type = properties.get(name);
            if (type == null) {
                throw new IllegalArgumentException(QueryTokens.unknownProperty(call, alias, name, owner,
                    List.copyOf(properties.keySet())));
            }
            return new Column(alias + "." + name, type);
        }

        // -------------------------------------------------------------- parameters

        /** Each {@code :name} has a value of the right kind and type, and each value a {@code :name}. */
        private void parameters() {
            for (Use u : uses) {
                Value v = values.get(u.name());
                if (v == null) {
                    if (!open) {
                        error.accept(u.at(), u.list() ? QueryTokens.needsCollection(u.call(), u.name())
                            : QueryTokens.missing(u.call(), u.name()));
                    }
                    continue;
                }
                if (v.type() == null || v.type().getKind() == TypeKind.NULL || types.isSameType(v.type(), object)) {
                    continue;
                }
                boolean many = types.isAssignable(types.erasure(v.type()), collection);
                if (many && !u.list()) {
                    error.accept(v.at(), QueryTokens.collection(u.call(), u.name()));
                } else if (!many && u.list()) {
                    error.accept(v.at(), QueryTokens.needsCollection(u.call(), u.name()));
                } else if (u.compared() != null) {
                    TypeMirror given = many ? itemType(v.type()) : v.type();
                    if (given != null && !fits(given, u.compared().type())) {
                        error.accept(v.at(), u.call() + " gives :" + u.name() + " " + (many ? "items of type " : "a ")
                            + Projections.display(given) + ", but " + u.compared().path() + " holds "
                            + Projections.display(u.compared().type()) + ". Pass " + (many ? "a collection of " : "a ")
                            + Projections.display(u.compared().type()) + ".");
                    }
                }
            }
            for (Map.Entry<String, Value> e : values.entrySet()) {
                if (!mentioned.contains(e.getKey()) && !e.getValue().call().startsWith("setParameter")) {
                    error.accept(e.getValue().at(), e.getValue().call() + " passes \"" + e.getKey() + "\", but no :"
                        + e.getKey() + " uses it. Remove it, or use it in the condition.");
                }
            }
        }

        /** The item type of a collection type, or null. */
        private TypeMirror itemType(TypeMirror type) {
            if (type instanceof DeclaredType d && types.isSameType(types.erasure(type), collection)) {
                return d.getTypeArguments().size() == 1 ? d.getTypeArguments().getFirst() : null;
            }
            for (TypeMirror up : types.directSupertypes(type)) {
                TypeMirror found = itemType(up);
                if (found != null) {
                    return found;
                }
            }
            return null;
        }

        /** Whether a value of {@code given} can be compared with a property holding {@code held}. */
        private boolean fits(TypeMirror given, TypeMirror held) {
            if (given.getKind() == TypeKind.TYPEVAR || held.getKind() == TypeKind.TYPEVAR
                || given.getKind() == TypeKind.WILDCARD) {
                return true;
            }
            TypeMirror boxed = given.getKind().isPrimitive() ? types.boxedClass((javax.lang.model.type.PrimitiveType) given)
                .asType() : given;
            TypeMirror target = held.getKind().isPrimitive() ? types.boxedClass((javax.lang.model.type.PrimitiveType) held)
                .asType() : held;
            if (types.isAssignable(types.erasure(boxed), types.erasure(target))) {
                return true;
            }
            // Numbers compare across types in SQL, as total > 5 does.
            TypeMirror number = elements.getTypeElement("java.lang.Number").asType();
            return types.isAssignable(boxed, number) && types.isAssignable(target, number);
        }

        // -------------------------------------------------------------- the terminal

        private boolean loads(Join j) {
            return j.selected() || selections.stream().anyMatch(s -> s.text().equals(j.alias()));
        }

        private Selection partial() {
            for (Selection s : selections) {
                if (!s.text().equals(root) && joins.stream().noneMatch(j -> j.alias().equals(s.text()))) {
                    return s;
                }
            }
            return null;
        }

        private void terminal() {
            String method = name(end);
            if (WRITE_BUILDER.equals(owner(end))) {
                writes();
                return;
            }
            Join load = joins.stream().filter(this::loads).findFirst().orElse(null);
            if (ROWS.contains(method) && end.getArguments().isEmpty()) {
                String call = method + "()";
                Selection partial = partial();
                if (grouped) {
                    error.accept(end, QueryTokens.grouped(call));
                } else if (partial != null) {
                    error.accept(partial.at(), QueryTokens.picksValues(call, entity, partial.call()));
                } else if (load != null) {
                    error.accept(load.at(), QueryTokens.nowhereToLoad(load.method(), root + "." + load.relation(), call,
                        entity, load.relation(), load.left()));
                } else {
                    wholeOrders();
                }
            } else if (method.equals("getMany") && end.getArguments().size() == 1) {
                TypeElement record = classOf(end.getArguments().getFirst());
                if (record == null) {
                    return;
                }
                String call = "getMany(" + record.getSimpleName() + ".class)";
                if (load != null) {
                    if (grouped) {
                        error.accept(end, QueryTokens.grouped(call));
                    } else {
                        shape(record);
                        wholeOrders();
                    }
                } else {
                    checkValues();
                    record(record);
                }
            } else if (method.equals("getCount") || method.equals("getExists")) {
                if (lockCall != null) {
                    error.accept(end, QueryTokens.unlocked(method + "()", lockCall));
                } else if (grouped) {
                    error.accept(end, QueryTokens.grouped(method + "()"));
                }
            } else if (method.equals("getRawMany") || method.equals("getRawOne")) {
                checkValues();
            }
        }

        /** Orders of whole rows name {@code alias.property}. */
        private void wholeOrders() {
            for (Text t : texts) {
                if (t.kind() == Kind.ORDER && path(t.text()) == null) {
                    error.accept(t.at(), QueryTokens.orderWhole(t.call()));
                }
            }
        }

        /** Selected values: each expression has a name, and a grouped select groups what it doesn't aggregate. */
        private void checkValues() {
            boolean aggregated = grouped;
            for (Selection s : selections) {
                if (path(s.text()) == null && !isAlias(s.text())) {
                    if (s.alias() == null) {
                        error.accept(s.at(), QueryTokens.needsName(s.call(), s.text()));
                    }
                    aggregated |= aggregates(s.text());
                }
            }
            if (lockCall != null && (aggregated || distinct)) {
                error.accept(end, QueryTokens.lockGrouped(lockCall));
            }
            if (!aggregated) {
                return;
            }
            Set<String> groups = new LinkedHashSet<>();
            for (Text t : texts) {
                if (t.kind() == Kind.GROUP && path(t.text()) != null) {
                    groups.add(String.join(".", path(t.text())));
                }
            }
            for (Selection s : selections) {
                String[] path = path(s.text());
                if (path != null && !groups.contains(String.join(".", path))) {
                    error.accept(s.at(), QueryTokens.ungrouped(s.call(), String.join(".", path)));
                }
            }
        }

        /** A shape {@code ...AndSelect} loads into: one component per loading join, and the other way round. */
        private void shape(TypeElement record) {
            List<String> components = record.getRecordComponents().stream().skip(1)
                .map(c -> c.getSimpleName().toString()).toList();
            String shape = record.getSimpleName().toString();
            for (Join j : joins) {
                if (loads(j) && !components.contains(j.relation())) {
                    error.accept(j.at(), j.method() + "(\"" + root + "." + j.relation() + "\", \"" + j.alias() + "\") loads "
                        + j.relation() + ", but " + shape + " has no " + j.relation() + " component. Add one, or use "
                        + (j.left() ? "leftJoin" : "innerJoin") + " to filter without loading.");
                }
            }
            for (String c : components) {
                if (joins.stream().noneMatch(j -> loads(j) && j.relation().equals(c))) {
                    error.accept(end, shape + "." + c + " is loaded by no join. Add leftJoinAndSelect(\"" + root + "." + c
                        + "\", \"" + c + "\"), or remove the component.");
                }
            }
        }

        /** A record of selected values: declared in the repository, with a value for each component. */
        private void record(TypeElement record) {
            String shape = record.getSimpleName().toString();
            if (repository != null && !record.getEnclosingElement().equals(repository)) {
                error.accept(end, Projections.undeclared(shape, repository.getSimpleName().toString()));
                return;
            }
            List<? extends RecordComponentElement> own = record.getRecordComponents();
            if (!own.isEmpty() && types.isSameType(own.getFirst().asType(), model.entity().asType())) {
                String first = own.size() > 1 ? own.get(1).getSimpleName().toString() : "items";
                error.accept(end, shape + " is a result shape: load its relations with leftJoinAndSelect(...), as in"
                    + " leftJoinAndSelect(\"" + root + "." + first + "\", \"" + first + "\").");
                return;
            }
            List<String> components = own.stream().map(c -> c.getSimpleName().toString()).toList();
            if (partial() == null) {
                for (String c : components) {
                    if (!model.properties().containsKey(c)) {
                        error.accept(end, QueryTokens.notColumns(shape, entity, c));
                        return;
                    }
                }
                return;
            }
            Map<String, Selection> byName = new LinkedHashMap<>();
            for (Selection s : selections) {
                if (s.text().equals(root)) {
                    for (String p : model.properties().keySet()) {
                        byName.putIfAbsent(p, s);
                    }
                } else if (!isAlias(s.text())) {
                    String[] path = path(s.text());
                    byName.put(s.alias() != null ? s.alias() : path != null ? path[1] : s.text(), s);
                }
            }
            for (String c : components) {
                if (byName.remove(c) == null) {
                    error.accept(end, QueryTokens.noValueFor(shape, c, root));
                }
            }
            for (Selection extra : byName.values()) {
                if (!extra.text().equals(root)) {
                    error.accept(extra.at(), QueryTokens.notAComponent(extra.call(), shape, components));
                }
            }
        }

        /** An update or delete: a where, values that are properties of the right type, none update() keeps. */
        private void writes() {
            if (write == null) {
                return;
            }
            if (!readWhere && !writeWhere) {
                error.accept(end, QueryTokens.unconditional(write, entity));
            }
            if (!write.equals("update()")) {
                return;
            }
            if (sets.isEmpty()) {
                error.accept(end, QueryTokens.setsNothing(model.properties().isEmpty() ? "name"
                    : List.copyOf(model.properties().keySet()).getLast()));
                return;
            }
            for (Map.Entry<String, Value> e : sets.entrySet()) {
                if (e.getValue() == null) {
                    continue;   // a map the build can't read
                }
                String key = e.getKey();
                String call = "set(Map.of(\"" + key + "\", ...))";
                if (!model.properties().containsKey(key)) {
                    error.accept(e.getValue().at(), QueryTokens.unknownSet(call, entity, key,
                        List.copyOf(model.properties().keySet())));
                    continue;
                }
                RecordComponentElement component = model.entity().getRecordComponents().stream()
                    .filter(c -> c.getSimpleName().contentEquals(key)).findFirst().orElse(null);
                String managed = component == null ? null : component.getAnnotationMirrors().stream()
                    .map(a -> MANAGED.get(a.getAnnotationType().toString())).filter(java.util.Objects::nonNull)
                    .findFirst().orElse(null);
                if (managed != null) {
                    error.accept(e.getValue().at(), key + " is " + managed + " of " + entity + ", which update() doesn't"
                        + " set. Leave it out" + (managed.equals("the id") || managed.equals("the @TenantId") ? "."
                        : ": update() keeps it current."));
                    continue;
                }
                TypeMirror given = e.getValue().type();
                TypeMirror held = model.properties().get(key);
                if (given != null && given.getKind() != TypeKind.NULL && !types.isSameType(given, object)
                    && !fits(given, held)) {
                    error.accept(e.getValue().at(), call + " gives " + entity + "." + key + " a "
                        + Projections.display(given) + ", but it holds " + Projections.display(held) + ". Pass a "
                        + Projections.display(held) + ".");
                }
            }
        }

        private boolean isAlias(String text) {
            return text.equals(root) || joins.stream().anyMatch(j -> j.alias().equals(text));
        }

        private TypeElement classOf(ExpressionTree classLiteral) {
            return type(classLiteral) instanceof DeclaredType c && c.getTypeArguments().size() == 1
                && types.asElement(c.getTypeArguments().getFirst()) instanceof TypeElement t
                && t.getKind() == ElementKind.RECORD ? t : null;
        }
    }

    // ------------------------------------------------------------------ helpers

    /** {@code alias.name} alone: the two names, or null. */
    private static String[] path(String text) {
        try {
            return QueryTokens.path(QueryTokens.tokens(text, "path"));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean aggregates(String text) {
        try {
            return QueryTokens.aggregates(QueryTokens.tokens(text, "select"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean annotated(Element element, String annotation) {
        return element.getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().toString().equals(annotation));
    }

    /** The qualified name of the type that declares the method {@code call} runs, or null. */
    private String owner(MethodInvocationTree call) {
        return element(call) instanceof ExecutableElement m && m.getEnclosingElement() instanceof TypeElement t
            ? t.getQualifiedName().toString() : null;
    }

    private String name(MethodInvocationTree call) {
        return element(call).getSimpleName().toString();
    }

    private Element element(Tree tree) {
        return trees.getElement(TreePath.getPath(unit, tree));
    }

    private TypeMirror type(Tree tree) {
        TreePath path = TreePath.getPath(unit, tree);
        return path == null ? null : trees.getTypeMirror(path);
    }
}
