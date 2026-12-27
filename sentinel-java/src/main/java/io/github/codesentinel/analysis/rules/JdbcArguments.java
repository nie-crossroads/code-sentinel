package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.type.TypeParameter;
import com.github.javaparser.resolution.UnsolvedSymbolException;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;

import java.util.*;

/** 仅识别 JDBC 值参数及单层透传，结果保留调用方的原始 AST，顺序按 JDBC 端排列。 */
final class JdbcArguments {
    private static final String SPRING = "org.springframework.jdbc.core.";
    private static final Set<String> APIS = Set.of(SPRING + "JdbcTemplate", SPRING + "JdbcOperations");
    private static final Set<String> SCALARS = Set.of("java.lang.Boolean", "java.lang.Byte", "java.lang.Character",
            "java.lang.Short", "java.lang.Integer", "java.lang.Long", "java.lang.Float", "java.lang.Double",
            "java.lang.String", "java.math.BigDecimal", "java.math.BigInteger", "java.util.UUID");

    private JdbcArguments() {}

    static Optional<List<Expression>> values(MethodCallExpr call, SnapshotSymbols.Decl target) {
        try {
            var args = call.getArguments();
            if (args.size() < 2) return Optional.empty();
            if (target == null) {
                if (jdbcSymbol(call) == null || !valueArguments(call)) return Optional.empty();
                return Optional.of(List.copyOf(args.subList(1, args.size())));
            }
            if (!(target.node() instanceof MethodDeclaration method) || method.isStatic()
                    || method.getParameters().size() != args.size() || !method.getTypeParameters().isEmpty()
                    || !method.getNameAsString().equals(call.getNameAsString())
                    || method.findCompilationUnit().orElse(null) != target.file().tree()
                    || method.getBody().isEmpty() || method.getBody().get().getStatements().size() != 1)
                return Optional.empty();
            var expression = switch (method.getBody().get().getStatement(0)) {
                case ReturnStmt ret -> method.getType().isVoidType() ? null : ret.getExpression().orElse(null);
                case ExpressionStmt stmt -> method.getType().isVoidType() ? stmt.getExpression() : null;
                default -> null;
            };
            if (!(expression instanceof MethodCallExpr jdbc) || jdbc.getArguments().size() != args.size()
                    || jdbcSymbol(jdbc) == null || call.resolve().toAst().orElse(null) != method
                    || !valueArguments(call) || !valueArguments(jdbc)) return Optional.empty();

            // 同参数个数的重载可能依赖拆装箱、类型提升或继承关系。仅在形参与实参逐一精确匹配时采信。
            if (!(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || !(owner.isFinal() || method.isFinal() || method.isPrivate())) return Optional.empty();
            boolean overloaded = owner.getMethodsByName(method.getNameAsString()).stream()
                    .anyMatch(m -> m != method && m.getParameters().size() == args.size());
            // SQL 只能是第一个形参，值必须是其余形参的一次排列。改写、常量、重复或遗漏均无法据此验证。
            Map<String, Integer> positions = new HashMap<>();
            for (int i = 0; i < args.size(); i++) {
                var p = method.getParameter(i);
                if (p.isVarArgs() || positions.put(p.getNameAsString(), i) != null) return Optional.empty();
                if (overloaded && !p.getType().resolve().describe().equals(args.get(i).calculateResolvedType().describe()))
                    return Optional.empty();
            }
            var ordered = new ArrayList<Expression>();
            for (int i = 0; i < args.size(); i++) {
                if (!(jdbc.getArgument(i) instanceof NameExpr name) || !name.resolve().isParameter())
                    return Optional.empty();
                Integer position = positions.remove(name.getNameAsString());
                if (position == null || (i == 0) != (position == 0)) return Optional.empty();
                if (i != 0) ordered.add(args.get(position));
            }
            return Optional.of(List.copyOf(ordered));
        } catch (RuntimeException | StackOverflowError unresolved) {
            return Optional.empty();
        }
    }

    private static boolean valueArguments(MethodCallExpr call) {
        if (!"java.lang.String".equals(call.getArgument(0).calculateResolvedType().describe())) return false;
        for (int i = 1; i < call.getArguments().size(); i++) {
            var type = call.getArgument(i).calculateResolvedType();
            if (type.isPrimitive()) continue;
            // 排除 Object[]、参数类型数组和单参数 PreparedStatementSetter 等重载。
            if (!type.isReferenceType() || call.getArguments().size() == 2 && !SCALARS.contains(type.describe()))
                return false;
        }
        return true;
    }

    /** 仅返回直接调用的静态 API 名。未加载 Spring，不能据此宣称已解析完整方法签名。 */
    static String jdbcSymbol(MethodCallExpr call) {
        if (!call.getNameAsString().equals("update") || call.getScope().isEmpty()) return null;
        try {
            var scope = call.getScope().get();
            String name;
            if (scope instanceof NameExpr field) name = field.getNameAsString();
            else if (scope instanceof FieldAccessExpr field && field.getScope() instanceof ThisExpr self
                    && self.getTypeName().isEmpty()) name = field.getNameAsString();
            else return null;

            Node n = call;
            while (!(n instanceof MethodDeclaration)) {
                if (n instanceof TypeDeclaration<?> || n instanceof ObjectCreationExpr expr
                        && expr.getAnonymousClassBody().isPresent()) return null;
                n = n.getParentNode().orElseThrow();
            }
            var method = (MethodDeclaration) n;
            if (method.isStatic() || !(method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                    || owner.isInterface()) return null;
            var fields = owner.getFields().stream().filter(f -> !f.isStatic())
                    .flatMap(f -> f.getVariables().stream()).filter(v -> v.getNameAsString().equals(name)).toList();
            if (fields.size() != 1) return null;
            if (scope instanceof NameExpr ref) {
                var resolved = ref.resolve();
                if (!resolved.isField() || !owner.getFullyQualifiedName().orElseThrow()
                        .equals(resolved.asField().declaringType().getQualifiedName())) return null;
            }
            var type = fields.getFirst().getType();
            String api = type.asString();
            if (!APIS.contains(api)) {
                if (!APIS.contains(SPRING + api)) return null;
                var tree = owner.findCompilationUnit().orElseThrow();
                String simple = api;
                var imports = tree.getImports().stream().filter(i -> !i.isAsterisk()
                        && i.getName().getIdentifier().equals(simple)).toList();
                if (imports.size() != 1 || imports.getFirst().isStatic()
                        || !imports.getFirst().getNameAsString().equals(SPRING + simple)
                        || tree.findFirst(TypeDeclaration.class, t -> t.getNameAsString().equals(simple)).isPresent()
                        || owner.getTypeParameters().stream().map(TypeParameter::getNameAsString).anyMatch(simple::equals))
                    return null;
                api = SPRING + simple;
            }
            try {
                var declaration = type.resolve().asReferenceType().getTypeDeclaration().orElseThrow();
                if (!declaration.getQualifiedName().equals(api) || declaration.toAst().isPresent()) return null;
            } catch (UnsolvedSymbolException missingSpring) {
                // 快照索引默认只有被审源码和 JDK，缺少 Spring 依赖时保留上述精确声明匹配。
            }
            return api + ".update";
        } catch (RuntimeException | StackOverflowError unresolved) {
            return null;
        }
    }
}
