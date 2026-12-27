package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.type.Type;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 为受检异常声明生成条件证据，异常继承链和规则优先级也用于直接抛出的运行时异常。 */
final class CheckedRollback {
    enum Rule {
        DEFAULT(Kind.CHECKED_ROLLBACK, "Spring 默认规则不自动回滚，先前写入可能提交"),
        NO_ROLLBACK(Kind.CHECKED_ROLLBACK, "noRollbackFor 明确不回滚"),
        ROLLBACK(Kind.TRANSACTION, "rollbackFor 明确回滚"),
        UNKNOWN(Kind.TRANSACTION, "回滚规则不明确，需核对配置"),
        NO_TRANSACTION(Kind.TRANSACTION, "该方法未启用事务");

        final Kind kind;
        final String description;

        Rule(Kind kind, String description) {
            this.kind = kind;
            this.description = description;
        }
    }

    private CheckedRollback() {}

    static boolean possibleEscape(MethodDeclaration method) {
        // 有局部捕获时只采纳可解析且不受 try 包围的调用，避免把多余的 throws 当成传播。
        var body = method.getBody().orElse(null);
        if (body == null || body.findFirst(TryStmt.class, block -> !block.getCatchClauses().isEmpty()).isPresent())
            return false;
        return body.stream().anyMatch(node -> (node instanceof MethodCallExpr || node instanceof ThrowStmt)
                && directCall(node, method));
    }

    static boolean directCall(Node source, MethodDeclaration outer) {
        for (Node node = source; node != outer; node = node.getParentNode().orElseThrow()) {
            if (node instanceof TryStmt || node instanceof MethodDeclaration || node instanceof TypeDeclaration<?>
                    || node instanceof LambdaExpr || node instanceof ObjectCreationExpr creation
                    && creation.getAnonymousClassBody().isPresent()) return false;
        }
        return true;
    }

    static void inspect(SourceUnit file, AnnotationExpr tx, MethodDeclaration declaration, Node location,
                        String symbol, String caller, List<CodeEvidence> output) {
        var exceptions = declaration.getThrownExceptions();
        // 同一声明可被多次调用，限制单个调用为异常列表复制的证据数量。
        if (exceptions.size() > 16) {
            output.add(file.evidence(location, Kind.TRANSACTION, symbol, caller, Reason.LIMIT,
                    "声明异常过多，需人工核对事务规则"));
            return;
        }
        for (var exception : exceptions) {
            try {
                var hierarchy = hierarchy(exception);
                if (hierarchy.contains("java.lang.RuntimeException") || hierarchy.contains("java.lang.Error")) continue;
                Rule rule = rule(tx, hierarchy);
                if (rule == Rule.NO_TRANSACTION) continue;
                String source = declaration == location ? "事务入口声明" : "被调方法声明";
                String detail = source + "受检异常 " + hierarchy.getFirst() + "。若该类型经代理入口向外传播，"
                        + rule.description + "。核对异常前写入、实际异常子类、捕获转换及全局配置。";
                var evidence = file.evidence(location, rule.kind, symbol, caller, Reason.DYNAMIC, detail);
                if (declaration == location && !evidence.changed() && tx.getParentNode().orElse(null) != declaration) {
                    var typeRule = file.evidence(tx, rule.kind, symbol, caller, Reason.DYNAMIC, detail);
                    if (typeRule.changed()) evidence = typeRule;
                }
                output.add(evidence);
            } catch (RuntimeException | StackOverflowError unresolved) {
                output.add(file.evidence(location, Kind.TRANSACTION, symbol, caller, Reason.MISSING_DEPENDENCY,
                        "异常类型或回滚规则无法解析，不能断言事务结果"));
            }
        }
    }

    // 只遍历父类链，避免将接口误当作回滚规则。遇到异常继承环或过深的层次时停止。
    static List<String> hierarchy(Type exception) {
        var current = exception.resolve().asReferenceType();
        var names = new ArrayList<String>();
        while (names.size() < 32) {
            String name = current.getQualifiedName();
            if (names.contains(name)) break;
            names.add(name);
            if (name.equals("java.lang.Throwable")) return names;
            current = current.getTypeDeclaration().orElseThrow().asClass().getSuperClass().orElseThrow();
        }
        throw new IllegalArgumentException("异常层级无法可靠解析");
    }

    static Rule rule(AnnotationExpr tx, List<String> hierarchy) {
        Rule result = Rule.DEFAULT;
        if (!(tx instanceof NormalAnnotationExpr normal)) return result;
        int best = Integer.MAX_VALUE;
        for (var pair : normal.getPairs()) {
            String key = pair.getNameAsString();
            Expression value = pair.getValue();
            if (key.equals("propagation")) {
                String mode = value instanceof FieldAccessExpr field ? field.getNameAsString() : value.toString();
                if (Set.of("NEVER", "NOT_SUPPORTED").contains(mode)) return Rule.NO_TRANSACTION;
            }
            Rule match = switch (key) {
                case "rollbackFor", "rollbackForClassName" -> Rule.ROLLBACK;
                case "noRollbackFor", "noRollbackForClassName" -> Rule.NO_ROLLBACK;
                default -> null;
            };
            if (match == null) continue;
            List<Expression> entries = value instanceof ArrayInitializerExpr array ? array.getValues() : List.of(value);
            for (Expression entry : entries) {
                int depth = depth(key, entry, hierarchy);
                if (depth < 0 || depth > best) continue;
                result = depth == best && result != match ? Rule.UNKNOWN : match;
                best = depth;
            }
        }
        return result;
    }

    private static int depth(String key, Expression entry, List<String> hierarchy) {
        if (!key.endsWith("ClassName") && entry instanceof ClassExpr type) {
            return hierarchy.indexOf(type.getType().resolve().asReferenceType().getQualifiedName());
        }
        if (key.endsWith("ClassName") && entry instanceof StringLiteralExpr pattern && !pattern.asString().isBlank()) {
            for (int i = 0; i < hierarchy.size(); i++) {
                if (hierarchy.get(i).contains(pattern.asString())) return i;
            }
            return -1;
        }
        throw new IllegalArgumentException("动态回滚规则");
    }
}
