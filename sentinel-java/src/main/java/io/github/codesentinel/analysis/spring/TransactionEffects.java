package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ThrowStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;
import java.util.Optional;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 解析确定的声明和规则，运行时事务效果只在证据所列条件下成立。 */
final class TransactionEffects {
    private TransactionEffects() {}

    static void inspect(SourceUnit file, MethodCallExpr call, MethodDeclaration outer, AnnotationExpr entry,
                        MethodDeclaration callee, Optional<AnnotationExpr> tx, String caller, String symbol,
                        List<CodeEvidence> output) {
        try {
            if (!concrete(outer) || !concrete(callee) || propagation(entry) == null
                    || !exactTarget(call, outer, callee)) return;
            if (tx.isPresent()) {
                var mode = propagation(tx.get());
                if (mode == null) return;
                String effect = mode == Kind.TX_JOINS
                        ? "REQUIRED 加入入口事务。若外层回滚，此调用参与该事务的写入也撤销，不能独立提交。"
                        : "REQUIRES_NEW 挂起入口事务并另开事务。若独立写入已提交，后续外层回滚无法撤销它。";
                output.add(file.evidence(call, mode, symbol, caller, Reason.NONE,
                        "实参精确匹配 " + symbol + "。若入口与该目标均经 Spring 代理且使用同一事务管理器，" + effect));
                return;
            }
            runtimeException(file, call, callee, entry, caller, symbol, output);
        } catch (RuntimeException | StackOverflowError unresolved) {
            output.add(file.evidence(call, Kind.TRANSACTION, symbol, caller, Reason.MISSING_DEPENDENCY,
                    "实参、异常类型或回滚规则未能完整解析，无法推断事务效果"));
        }
    }

    static boolean concrete(MethodDeclaration method) {
        return method.isPublic() && !method.isStatic() && !method.isFinal() && method.getBody().isPresent()
                && method.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner
                && !owner.isInterface() && !owner.isFinal() && !owner.isAbstract()
                && !owner.isAnnotationPresent("Async") && !method.isAnnotationPresent("Async");
    }

    // SnapshotSymbols 已按限定签名选择目标。再验证接收者和形参，拒绝隐式转换、可变参数及动态分派猜测。
    private static boolean exactTarget(MethodCallExpr call, MethodDeclaration outer, MethodDeclaration callee) {
        var owner = (ClassOrInterfaceDeclaration) outer.getParentNode().orElseThrow();
        var target = (ClassOrInterfaceDeclaration) callee.getParentNode().orElseThrow();
        if (owner == target || callee.getParameters().size() != call.getArguments().size()
                || !callee.getTypeParameters().isEmpty()) return false;
        var scope = call.getScope().orElseThrow();
        String field;
        if (scope instanceof NameExpr name && name.resolve().isField()) field = name.getNameAsString();
        else if (scope instanceof FieldAccessExpr access && access.getScope().isThisExpr()) field = access.getNameAsString();
        else return false;
        if (!scope.calculateResolvedType().asReferenceType().getQualifiedName()
                .equals(target.getFullyQualifiedName().orElseThrow())) return false;
        for (int i = 0; i < call.getArguments().size(); i++) {
            var parameter = callee.getParameter(i);
            if (parameter.isVarArgs() || !parameter.getType().resolve().describe()
                    .equals(call.getArgument(i).calculateResolvedType().describe())) return false;
        }
        var receiver = owner.getFieldByName(field).orElse(null);
        if (receiver == null || receiver.isStatic() || receiver.getVariables().stream()
                .anyMatch(v -> v.getInitializer().isPresent())) return false;
        // 字段直接 new、从工厂或别名赋值时，不能假定接收者是该代理。允许外部注入的参数。
        return owner.findFirst(AssignExpr.class, a -> {
            var left = a.getTarget();
            if (!(left instanceof NameExpr name && name.getNameAsString().equals(field))
                    && !(left instanceof FieldAccessExpr access && access.getScope().isThisExpr()
                    && access.getNameAsString().equals(field))) return false;
            return !(a.getValue() instanceof NameExpr value && value.resolve().isParameter());
        }).isEmpty();
    }

    // 未知配置及显式指定事务管理器时，不推断共享事务。方法级注解由上层优先选择。
    static Kind propagation(AnnotationExpr tx) {
        if (tx instanceof MarkerAnnotationExpr) return Kind.TX_JOINS;
        if (!(tx instanceof NormalAnnotationExpr config)) return null;
        Kind mode = Kind.TX_JOINS;
        for (var pair : config.getPairs()) {
            switch (pair.getNameAsString()) {
                case "value", "transactionManager" -> { return null; }
                case "propagation" -> {
                    if (!(pair.getValue() instanceof FieldAccessExpr field)) return null;
                    if (!TransactionEvidence.springType(tx, field.getScope().toString(), "Propagation")) return null;
                    mode = switch (field.getNameAsString()) {
                        case "REQUIRED" -> Kind.TX_JOINS;
                        case "REQUIRES_NEW" -> Kind.TX_INDEPENDENT;
                        default -> null;
                    };
                }
            }
        }
        return mode;
    }

    private static void runtimeException(SourceUnit file, MethodCallExpr call, MethodDeclaration callee,
                                         AnnotationExpr entry, String caller, String symbol, List<CodeEvidence> output) {
        // 只接受唯一的直接 throw new 路径，不从 throws 声明、注释或方法名推测真实异常。
        var direct = callee.getBody().orElseThrow().stream().filter(ThrowStmt.class::isInstance)
                .map(ThrowStmt.class::cast).filter(t -> CheckedRollback.directCall(t, callee)).limit(2).toList();
        if (direct.size() != 1 || !(direct.getFirst().getExpression() instanceof ObjectCreationExpr creation)
                || creation.getAnonymousClassBody().isPresent()) return;
        var hierarchy = CheckedRollback.hierarchy(creation.getType());
        if (!hierarchy.contains("java.lang.RuntimeException")) return;
        var rule = CheckedRollback.rule(entry, hierarchy);
        String effect = switch (rule) {
            case DEFAULT -> "按 Spring 默认规则回滚";
            case ROLLBACK -> "按最具体的 rollbackFor 规则回滚";
            case NO_ROLLBACK -> "最具体的 noRollbackFor 规则排除该异常，先前同事务写入可能提交";
            default -> null;
        };
        if (effect == null) return;
        boolean excluded = rule == CheckedRollback.Rule.NO_ROLLBACK;
        if (!excluded) effect += "，先前参与该事务的写入会撤销，写入前的状态得以保留";
        output.add(file.evidence(call, excluded ? Kind.TX_EXCLUDED : Kind.TX_ROLLBACK, symbol, caller, Reason.NONE,
                symbol + " 直接抛出运行时异常 " + hierarchy.getFirst()
                        + "。若该路径触发，异常原样越过 Spring 代理入口且无全局定制，" + effect + "。"));
    }
}
