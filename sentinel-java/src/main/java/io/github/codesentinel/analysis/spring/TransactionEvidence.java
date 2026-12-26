package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols.Decl;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;
import java.util.Optional;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 记录源码能证明的调用和注解。代理、传播配置及入口处的活动事务仍需运行环境确认。 */
public final class TransactionEvidence {
    private static final String TX = "org.springframework.transaction.annotation.Transactional";

    private TransactionEvidence() {}

    public static void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol,
                               Decl target, List<CodeEvidence> output) {
        var outer = call.findAncestor(MethodDeclaration.class, method -> true).orElse(null);
        if (outer == null) return;
        boolean self = call.getScope().map(Expression::isThisExpr).orElse(true);
        if (target == null) {
            if (symbol == null && !self && bean(outer)) {
                output.add(file.evidence(call, Kind.TRANSACTION, null, caller, Reason.MISSING_DEPENDENCY,
                        "跨对象调用，缺少被调声明，无法确认事务注解及代理条件"));
            }
            return;
        }
        if (!(target.node() instanceof MethodDeclaration callee)) return;
        var tx = transaction(callee);
        if (tx.isEmpty()) return;
        String entry = transaction(outer).map(a -> "存在外围事务注解 " + a + "，需核对入口及传播设置")
                .orElse("未见外围事务注解，调用方仍可能已有事务");
        String route;
        if (self && outer.getParentNode().orElseThrow() == callee.getParentNode().orElseThrow()) {
            route = "同类自调用，Spring 代理模式下绕过被调方法拦截，不能据此认定没有事务";
        } else if (call.getScope().map(Expression::isObjectCreationExpr).orElse(false)) {
            route = "直接构造对象，未见容器代理";
        } else {
            route = "跨对象调用，" + (bean(callee) ? "目标有组件注解" : "目标 Bean 身份未知")
                    + "，需核对注入对象是否为代理及方法能否被拦截";
        }
        output.add(file.evidence(call, Kind.TRANSACTION, symbol, caller, Reason.DYNAMIC,
                route + "。" + entry + "。被调声明 " + tx.get()));
    }

    private static Optional<AnnotationExpr> transaction(MethodDeclaration method) {
        var direct = annotation(method);
        if (direct.isPresent()) return direct;
        return method.findAncestor(TypeDeclaration.class, type -> true).flatMap(TransactionEvidence::annotation);
    }

    private static Optional<AnnotationExpr> annotation(NodeWithAnnotations<?> node) {
        return node.getAnnotations().stream().filter(a -> {
            String name = a.getNameAsString();
            if (TX.equals(name)) return true;
            if (!name.equals("Transactional")) return false;
            return a.findCompilationUnit().orElseThrow().getImports().stream()
                    .anyMatch(i -> i.getNameAsString().equals(TX) || i.isAsterisk()
                            && i.getNameAsString().equals("org.springframework.transaction.annotation"));
        }).findFirst();
    }

    private static boolean bean(MethodDeclaration method) {
        return method.findAncestor(TypeDeclaration.class, t -> true).map(type ->
                type.isAnnotationPresent("Service") || type.isAnnotationPresent("Component")
                        || type.isAnnotationPresent("Repository")).orElse(false);
    }
}
