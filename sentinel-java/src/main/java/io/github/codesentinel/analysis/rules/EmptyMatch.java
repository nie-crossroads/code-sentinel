package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 仅核对当前断言是否能排除空结果。业务是否要求返回元素仍由审查者核实。 */
public final class EmptyMatch {
    private static final String JUNIT = "org.junit.jupiter.api.Assertions";
    private static final String MATCH = "java.util.stream.Stream.allMatch(java.util.function.Predicate)";
    private static final Set<String> COLLECTIONS = Set.of("java.util.Collection", "java.util.List", "java.util.Set",
            "java.util.ArrayList", "java.util.LinkedList", "java.util.HashSet", "java.util.LinkedHashSet",
            "java.util.SortedSet", "java.util.NavigableSet", "java.util.TreeSet");

    private EmptyMatch() {}

    private record Check(MethodCallExpr assertion, String variable, String symbol) {
        boolean match() { return MATCH.equals(symbol); }
    }

    public static void inspect(SourceUnit file, MethodDeclaration method, String caller, List<CodeEvidence> output) {
        if (caller == null || method.getBody().isEmpty() || method.getAnnotations().isEmpty()) return;
        var tree = file.tree();
        if (method.getAnnotations().stream().noneMatch(a -> imported(tree, a.getNameAsString(), "org.junit.jupiter.api.Test")
                || imported(tree, a.getNameAsString(), "org.junit.jupiter.params.ParameterizedTest"))) return;
        var statements = method.getBody().get().getStatements();
        var checks = new TreeMap<Integer, Check>();
        for (int i = 0; i < statements.size(); i++) {
            if (!(statements.get(i) instanceof ExpressionStmt statement)
                    || !(statement.getExpression() instanceof MethodCallExpr call)) continue;
            try {
                var check = parse(tree, method, call);
                if (check != null) checks.put(i, check);
            } catch (RuntimeException | StackOverflowError unresolved) {
                // 依赖或作用域不完整时，此语句也不能作为另一断言的保护。
            }
        }
        checks.forEach((i, check) -> {
            // 不跨越可能修改集合、改变控制流或重赋值的语句。
            Check guard = check.match() ? guard(checks, i, check.variable()) : check;
            String detail;
            if (guard == null) {
                detail = check.variable() + " 为空且谓词非空时，JDK Stream.allMatch 不执行谓词并返回 true，此断言通过。"
                        + "核对同一对象的其他断言和业务约定。仅当必须保留元素且无其他保护时才有测试缺口，允许空结果时不据此报错。";
            } else {
                detail = "第 " + guard.assertion().getBegin().orElseThrow().line + " 行对 " + check.variable()
                        + " 的直接断言已排除空集合。仅验证此处非空，不代表其他内容或契约已覆盖。";
            }
            output.add(file.evidence(check.assertion(), guard == null ? Kind.EMPTY_MATCH : Kind.NONEMPTY_ASSERTION,
                    check.symbol(), caller, Reason.NONE, detail));
        });
    }

    private static Check guard(Map<Integer, Check> checks, int position, String name) {
        for (int i : new int[]{position - 1, position + 1}) {
            Check other = checks.get(i);
            if (other != null && !other.match() && other.variable().equals(name)) return other;
        }
        return null;
    }

    private static Check parse(CompilationUnit tree, MethodDeclaration method, MethodCallExpr call) {
        String name = call.getNameAsString();
        if (!Set.of("assertTrue", "assertFalse", "assertEquals").contains(name)
                || call.getArguments().size() != (name.equals("assertEquals") ? 2 : 1)
                || !junit(tree, method, call)) return null;
        Expression first = call.getArgument(0);
        String symbol = JUNIT + "." + name;
        NameExpr actual;
        if (name.equals("assertEquals")) {
            Expression second = call.getArgument(1);
            if (second instanceof NameExpr ref && first instanceof MethodCallExpr factory
                    && nonemptyFactory(factory)) actual = ref;
            else if (positive(first)) actual = receiver(second, "size");
            else return null;
        } else if (name.equals("assertFalse")) {
            actual = receiver(first, "isEmpty");
        } else if (first instanceof UnaryExpr unary && unary.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            actual = receiver(unary.getExpression(), "isEmpty");
        } else if (first instanceof BinaryExpr test && excludesZero(test)) {
            actual = receiver(test.getLeft(), "size");
        } else if (first instanceof MethodCallExpr match && match.getNameAsString().equals("allMatch")
                && match.getArguments().size() == 1 && match.getScope().isPresent()
                && simplePredicate(match.getArgument(0))) {
            actual = receiver(match.getScope().get(), "stream");
            symbol = MATCH;
        } else return null;
        if (actual == null) return null;
        var ref = actual.resolve();
        if (!ref.isVariable() && !ref.isParameter()) return null;
        var type = actual.calculateResolvedType().asReferenceType();
        if (!COLLECTIONS.contains(type.getQualifiedName()) || type.getTypeDeclaration().orElseThrow().toAst().isPresent())
            return null;
        String variable = actual.getNameAsString();
        if (method.findFirst(AssignExpr.class, a -> a.getTarget().findFirst(NameExpr.class,
                n -> n.getNameAsString().equals(variable)).isPresent()).isPresent()) return null;
        return new Check(call, variable, symbol);
    }

    // 谓词工厂或接收者求值可在 stream() 之后改动集合，此时不把相邻断言当作同一状态的证据。
    private static boolean simplePredicate(Expression predicate) {
        if (predicate instanceof LambdaExpr) return true;
        if (!(predicate instanceof MethodReferenceExpr ref)) return false;
        Expression scope = ref.getScope();
        return scope instanceof StringLiteralExpr || scope instanceof ThisExpr || scope instanceof TypeExpr;
    }

    private static NameExpr receiver(Expression expr, String name) {
        if (!(expr instanceof MethodCallExpr call) || !call.getNameAsString().equals(name)
                || !call.getArguments().isEmpty() || !(call.getScope().orElse(null) instanceof NameExpr ref)) return null;
        var resolved = call.resolve();
        return !resolved.isStatic() && COLLECTIONS.contains(resolved.declaringType().getQualifiedName()) ? ref : null;
    }

    private static boolean nonemptyFactory(MethodCallExpr call) {
        if (!call.getNameAsString().equals("of") || call.getArguments().isEmpty()
                || call.getArguments().stream().anyMatch(a -> !(a instanceof LiteralExpr) || a.isNullLiteralExpr()))
            return false;
        var target = call.resolve();
        return target.isStatic() && Set.of("java.util.Set", "java.util.List").contains(target.declaringType().getQualifiedName())
                && target.declaringType().toAst().isEmpty();
    }

    private static boolean positive(Expression expr) {
        return expr instanceof IntegerLiteralExpr number && number.asNumber().intValue() > 0;
    }

    private static boolean excludesZero(BinaryExpr test) {
        return switch (test.getOperator()) {
            case GREATER, NOT_EQUALS -> test.getRight() instanceof IntegerLiteralExpr n && n.asNumber().intValue() == 0;
            case GREATER_EQUALS, EQUALS -> positive(test.getRight());
            default -> false;
        };
    }

    private static boolean junit(CompilationUnit tree, MethodDeclaration method, MethodCallExpr call) {
        String name = call.getNameAsString();
        if (call.getScope().isPresent()) {
            var scope = call.getScope().get();
            String root = scope.isNameExpr() ? "Assertions" : "org";
            if (tree.findFirst(VariableDeclarator.class, v -> v.getNameAsString().equals(root)).isPresent()
                    || tree.findFirst(Parameter.class, p -> p.getNameAsString().equals(root)).isPresent()) return false;
            return imported(tree, scope.toString(), JUNIT);
        }
        if (!(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !owner.getExtendedTypes().isEmpty() || !owner.getImplementedTypes().isEmpty()
                || tree.findFirst(MethodDeclaration.class, m -> m.getNameAsString().equals(name)).isPresent()) return false;
        var imports = tree.getImports().stream().filter(i -> i.isStatic()
                && (i.isAsterisk() || i.getName().getIdentifier().equals(name))).toList();
        return imports.size() == 1 && imports.getFirst().getNameAsString().equals(
                imports.getFirst().isAsterisk() ? JUNIT : JUNIT + "." + name);
    }

    private static boolean imported(CompilationUnit tree, String name, String type) {
        if (name.equals(type)) return true;
        int dot = type.lastIndexOf('.');
        if (!name.equals(type.substring(dot + 1))
                || tree.findFirst(TypeDeclaration.class, t -> t.getNameAsString().equals(name)).isPresent()) return false;
        var imports = tree.getImports().stream().filter(i -> !i.isAsterisk() && i.getName().getIdentifier().equals(name))
                .toList();
        if (!imports.isEmpty()) return imports.size() == 1 && !imports.getFirst().isStatic()
                && imports.getFirst().getNameAsString().equals(type);
        return tree.getImports().stream().anyMatch(i -> !i.isStatic() && i.isAsterisk()
                && i.getNameAsString().equals(type.substring(0, dot)));
    }
}
