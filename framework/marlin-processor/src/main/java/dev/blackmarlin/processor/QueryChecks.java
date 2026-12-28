package dev.blackmarlin.processor;

import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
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
import java.util.Set;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Types;
import javax.tools.Diagnostic;

/**
 * Black Marlin's build checks on query builder calls (ADR 0086). The annotation processor sees
 * declarations only; this javac plugin reads method bodies after javac has type-checked them,
 * through the Compiler Tree API, so a mistake in a query fails the build instead of the request.
 * Turned on with {@code -Xplugin:Marlin}, which generated apps pass to {@code compileJava}.
 * Without it, the same checks run when the query does, with the same messages.
 *
 * <p>Checks so far, on a {@code select()} chain written in one expression:
 * <ul>
 *   <li>a relation path's property, such as {@code Book_.author.name}, needs the path's
 *       {@code join} or {@code leftJoin} on the same chain.
 * </ul>
 * A chain that starts from a variable, or a condition held in one, is left to the runtime check,
 * since the build can't see every call that shapes it.
 */
public final class QueryChecks implements Plugin {

    static final String SELECT = "dev.blackmarlin.data.Select";
    static final String RELATION = "dev.blackmarlin.data.Relation";
    /** The methods that run a select: a chain is read back from one of these. */
    private static final Set<String> TERMINALS = Set.of("list", "first", "count", "exists", "page", "slice", "delete", "into");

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
                TypeElement select = task.getElements().getTypeElement(SELECT);
                TypeElement relation = task.getElements().getTypeElement(RELATION);
                TreePath path = trees.getPath(event.getTypeElement());
                if (select == null || relation == null || path == null) {
                    return;
                }
                new Scanner(trees, task.getTypes(), select, relation, event.getCompilationUnit()).scan(path, null);
            }
        });
    }

    /** Finds the select chains in one class and checks each. */
    private static final class Scanner extends TreePathScanner<Void, Void> {

        private final Trees trees;
        private final Types types;
        private final TypeElement select;
        private final TypeMirror relation;
        private final CompilationUnitTree unit;

        Scanner(Trees trees, Types types, TypeElement select, TypeElement relation, CompilationUnitTree unit) {
            this.trees = trees;
            this.types = types;
            this.select = select;
            this.relation = types.erasure(relation.asType());
            this.unit = unit;
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            ExecutableElement method = selectMethod(node);
            if (method != null && TERMINALS.contains(method.getSimpleName().toString())) {
                check(node);
            }
            return super.visitMethodInvocation(node, unused);
        }

        /** The {@code Select} method a call runs, or null for any other call. */
        private ExecutableElement selectMethod(MethodInvocationTree call) {
            Element element = trees.getElement(TreePath.getPath(unit, call));
            return element instanceof ExecutableElement m && m.getEnclosingElement().equals(select) ? m : null;
        }

        /** One chain, read back from its terminal call to the {@code select()} that started it. */
        private void check(MethodInvocationTree terminal) {
            List<MethodInvocationTree> calls = new ArrayList<>();
            ExpressionTree receiver = terminal;
            while (receiver instanceof MethodInvocationTree call && selectMethod(call) != null) {
                calls.add(call);
                receiver = call.getMethodSelect() instanceof MemberSelectTree member ? member.getExpression() : null;
            }
            // Only a chain that starts at a repository's select() shows every call that shapes it.
            if (!(receiver instanceof MethodInvocationTree start) || !(start.getMethodSelect() instanceof MemberSelectTree name)
                || !name.getIdentifier().contentEquals("select")) {
                return;
            }
            Set<Element> joined = new HashSet<>();
            for (MethodInvocationTree call : calls) {
                String method = selectMethod(call).getSimpleName().toString();
                if (method.equals("join") || method.equals("leftJoin")) {
                    Element target = trees.getElement(TreePath.getPath(unit, call.getArguments().getFirst()));
                    if (!(target instanceof VariableElement field) || field.getKind() != ElementKind.FIELD) {
                        return;     // a relation held in a variable: the runtime check decides
                    }
                    joined.add(field);
                }
            }
            for (MethodInvocationTree call : calls) {
                String method = selectMethod(call).getSimpleName().toString();
                if (method.equals("where") || method.equals("orderBy")) {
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
                public Void visitMemberSelect(MemberSelectTree node, Void unused) {
                    Element owner = trees.getElement(TreePath.getPath(unit, node.getExpression()));
                    if (owner instanceof VariableElement field && field.getKind() == ElementKind.FIELD
                        && types.isSubtype(types.erasure(field.asType()), relation) && !joined.contains(field)
                        && trees.getElement(getCurrentPath()) instanceof VariableElement property
                        && property.getKind() == ElementKind.FIELD) {
                        String path = field.getEnclosingElement().getSimpleName() + "." + field.getSimpleName();
                        trees.printMessage(Diagnostic.Kind.ERROR, path + "." + property.getSimpleName() + " needs .join("
                            + path + ") or .leftJoin(" + path + ") on this select.", node, unit);
                        return null;
                    }
                    return super.visitMemberSelect(node, unused);
                }
            }.scan(TreePath.getPath(unit, argument), null);
        }
    }
}
