package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 以 throw 实际构造的精确类型匹配入口规则。只证明这一异常路径，不推断所有写入都受保护。 */
final class ExplicitRollback {
    private static final String TX = "org.springframework.transaction.annotation.Transactional";

    private ExplicitRollback() {}

    static void inspect(SourceUnit file, MethodDeclaration method, AnnotationExpr tx, String caller,
                        List<CodeEvidence> output, SnapshotSymbols index) {
        if (!(tx instanceof NormalAnnotationExpr annotation) || !TransactionEffects.concrete(method)
                || annotation.getPairs().stream().noneMatch(p -> p.getNameAsString().equals("rollbackFor"))
                || TransactionEffects.propagation(tx) == null
                || !TransactionListener.references(file.tree(), tx.getNameAsString(), TX, false, index)) return;
        var throwsList = method.getBody().orElseThrow().stream().filter(ThrowStmt.class::isInstance)
                .map(ThrowStmt.class::cast).limit(2).toList();
        if (throwsList.size() != 1) return;
        var escape = throwsList.getFirst();
        if (!escapes(escape, method)) return;
        var creation = creation(escape);
        if (creation == null || creation.getAnonymousClassBody().isPresent()) return;
        try {
            var hierarchy = CheckedRollback.hierarchy(creation.getType());
            String name = hierarchy.getFirst();
            if (!ExceptionTypes.valid(hierarchy, index)
                    || name.startsWith("java.") && ExceptionTypes.shadowed(file.tree(), name, index, false)
                    || CheckedRollback.rule(tx, hierarchy) != CheckedRollback.Rule.ROLLBACK) return;
            if (!hierarchy.contains("java.lang.RuntimeException") && !hierarchy.contains("java.lang.Error")
                    && method.getThrownExceptions().stream()
                    .noneMatch(t -> hierarchy.contains(t.resolve().asReferenceType().getQualifiedName()))) return;
            String detail = "此处直接抛出的类型为 " + name + "，最具体的显式 rollbackFor 规则覆盖该类型。"
                    + "以逃逸的外层异常匹配，不按其 cause 或默认规则改判。若该路径经 Spring 代理调用且异常原样越过入口，"
                    + "同一事务的先前写入会回滚。独立提交、其他异常及外部副作用需分别核对。";
            var fact = file.evidence(escape, Kind.TX_EXPLICIT_ROLLBACK, name, caller, Reason.NONE, detail);
            for (Node site : List.of(creation, tx)) {
                if (fact.changed()) break;
                var alternative = file.evidence(site, fact.kind(), name, caller, Reason.NONE, detail);
                if (alternative.changed()) fact = alternative;
            }
            output.add(fact);
        } catch (RuntimeException | StackOverflowError unresolved) {
            // 未解析类型、动态规则或不确定的优先级不能作为撤回依据。
        }
    }

    private static boolean escapes(ThrowStmt site, MethodDeclaration method) {
        if (CheckedRollback.directCall(site, method)) return true;
        // 同一 try 的其他 catch 不会再捕获本 catch 中抛出的异常。排除外层捕获以及 finally 改写。
        return site.getParentNode().orElse(null) instanceof BlockStmt block
                && block.getParentNode().orElse(null) instanceof CatchClause clause
                && clause.getParentNode().orElse(null) instanceof TryStmt enclosing
                && enclosing.getFinallyBlock().isEmpty() && enclosing.getResources().isEmpty()
                && CheckedRollback.directCall(enclosing.getParentNode().orElseThrow(), method);
    }

    private static ObjectCreationExpr creation(ThrowStmt site) {
        if (site.getExpression() instanceof ObjectCreationExpr direct) return direct;
        if (!(site.getExpression() instanceof NameExpr name)
                || !(site.getParentNode().orElse(null) instanceof BlockStmt block)) return null;
        // 仅允许同一基本块中的相邻声明和一次可选的 initCause，不追踪别名或任意赋值。
        int i = block.getStatements().size() - 1;
        if (i < 1 || block.getStatement(i) != site) return null;
        if (block.getStatement(i - 1) instanceof ExpressionStmt step && step.getExpression() instanceof MethodCallExpr call
                && call.getNameAsString().equals("initCause") && call.getScope().orElse(null) instanceof NameExpr receiver
                && receiver.getName().equals(name.getName()) && call.getArguments().size() == 1
                && call.getArgument(0) instanceof NameExpr) --i;
        if (i < 1 || !(block.getStatement(i - 1) instanceof ExpressionStmt declaration)
                || !(declaration.getExpression() instanceof VariableDeclarationExpr local)
                || local.getVariables().size() != 1 || !local.getVariable(0).getName().equals(name.getName())
                || !(local.getVariable(0).getInitializer().orElse(null) instanceof ObjectCreationExpr value)) return null;
        return value;
    }
}
