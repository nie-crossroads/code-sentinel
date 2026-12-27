package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.HashSet;
import java.util.List;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 仅核对由活动事务发布、由 Spring 分发的同步事件阶段，不推断方法被直接调用时的行为。 */
final class TransactionListener {
    private static final String EVENT = "org.springframework.transaction.event.";
    private static final String LISTENER = EVENT + "TransactionalEventListener";
    private static final String PHASE = EVENT + "TransactionPhase";

    private TransactionListener() {}

    static void inspect(SourceUnit file, MethodDeclaration method, String caller,
                        List<CodeEvidence> output, SnapshotSymbols index) {
        var annotations = method.getAnnotations().stream()
                .filter(a -> a.getName().getIdentifier().equals("TransactionalEventListener")).toList();
        if (annotations.size() != 1 || method.getBody().isEmpty() || method.isAnnotationPresent("Async")
                || !(method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner)
                || owner.isAnnotationPresent("Async")) return;
        var annotation = annotations.getFirst();
        if (!references(file.tree(), annotation.getNameAsString(), LISTENER, false, index)) return;
        String phase = "AFTER_COMMIT";
        if (annotation instanceof NormalAnnotationExpr options) {
            var seen = new HashSet<String>();
            for (var pair : options.getPairs()) {
                if (!seen.add(pair.getNameAsString())) return;
                switch (pair.getNameAsString()) {
                    case "phase" -> phase = phase(file.tree(), pair.getValue(), index);
                    case "fallbackExecution" -> {
                        if (!(pair.getValue() instanceof BooleanLiteralExpr b) || b.getValue()) return;
                    }
                    case "value", "classes", "condition", "id" -> { /* 不解释事件匹配条件。 */ }
                    default -> { return; }
                }
            }
        }
        if (!"AFTER_COMMIT".equals(phase) && !"BEFORE_COMMIT".equals(phase)) return;
        boolean after = phase.equals("AFTER_COMMIT");
        String effect = after ? "AFTER_COMMIT 仅在事务成功提交后回调。物理提交失败或回滚时不触发该监听器，"
                + "不能因提交时的延迟检查失败断言已发出通知。"
                : "BEFORE_COMMIT 在提交前回调。若其后提交失败并回滚，已发生的外部副作用可能无法撤销。";
        var fact = file.evidence(annotation, after ? Kind.TX_AFTER_COMMIT : Kind.TX_BEFORE_COMMIT,
                LISTENER, caller, Reason.NONE, "若在活动事务内发布、匹配事件且由 Spring 同步分发，" + effect
                        + "另查直接调用、其他发送路径及回调自身的失败。");
        if (!fact.changed()) {
            var body = file.evidence(method, fact.kind(), LISTENER, caller, Reason.NONE, fact.detail());
            if (body.changed()) fact = body;
        }
        output.add(fact);
    }

    private static String phase(CompilationUnit unit, Expression value, SnapshotSymbols index) {
        if (value instanceof FieldAccessExpr field
                && references(unit, field.getScope().toString(), PHASE, false, index)) return field.getNameAsString();
        if (value instanceof NameExpr name && index.definition(PHASE) == null && !index.ambiguous(PHASE)
                && references(unit, name.getNameAsString(), PHASE + "." + name.getNameAsString(), true, index))
            return name.getNameAsString();
        return null;
    }

    // 快照解析器不加载 Spring。只接受限定名、唯一的显式导入或无歧义的星号导入。
    static boolean references(CompilationUnit unit, String actual, String expected, boolean constant, SnapshotSymbols index) {
        if (index.definition(expected) != null || index.ambiguous(expected)) return false;
        if (actual.equals(expected)) return true;
        int dot = expected.lastIndexOf('.');
        if (!expected.substring(dot + 1).equals(actual) || unit.getImports().size() > 128) return false;
        String local = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("") + actual;
        if (index.definition(local) != null || index.ambiguous(local)
                || unit.findFirst(TypeDeclaration.class, d -> d.getNameAsString().equals(actual)).isPresent()
                || unit.findFirst(VariableDeclarator.class, v -> v.getNameAsString().equals(actual)).isPresent()) return false;
        boolean explicit = false, wildcard = false, otherWildcard = false;
        for (var item : unit.getImports()) {
            if (item.isAsterisk()) {
                if (item.isStatic() == constant && item.getNameAsString().equals(expected.substring(0, dot))) wildcard = true;
                else if (!constant || item.isStatic()) otherWildcard = true;
            } else if (item.getName().getIdentifier().equals(actual)) {
                if (constant != item.isStatic() || !item.getNameAsString().equals(expected)) return false;
                explicit = true;
            }
        }
        return explicit || wildcard && !otherWildcard;
    }
}
