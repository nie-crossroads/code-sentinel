package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 每个快照侧独立缓存，最多展开一层同步方法。只观察静态调用，不假定外部存储是否支持补偿。 */
public final class TransactionDeletion {
    private static final Set<String> DELETE = Set.of("delete", "deleteIfExists", "deleteAll",
            "deleteObject", "deleteObjects", "deleteBlob", "deleteFile");
    private final Map<MethodDeclaration, Boolean> entries = new IdentityHashMap<>();
    private final Map<MethodDeclaration, Boolean> helpers = new IdentityHashMap<>();

    public void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol, SnapshotSymbols.Decl target,
                        SnapshotSymbols index, List<CodeEvidence> output) {
        if (caller == null || symbol == null) return;
        boolean direct = deletion(symbol);
        if (!direct && (target == null || !(target.node() instanceof MethodDeclaration))) return;
        var outer = call.findAncestor(MethodDeclaration.class, method -> true).orElse(null);
        if (outer == null || !entries.computeIfAbsent(outer, TransactionDeletion::entry)
                || !synchronous(call, outer)) return;
        if (!direct && !helpers.computeIfAbsent((MethodDeclaration) target.node(),
                method -> deletesInBody(method, index))) return;
        output.add(file.evidence(call, Kind.TX_EXTERNAL_EFFECT, symbol, caller, Reason.DYNAMIC,
                "事务入口" + (direct ? "直接" : "经一层方法") + "调用文件或存储删除接口。核对实际删除时机、回滚后旧引用及补偿"));
    }

    private static boolean entry(MethodDeclaration method) {
        return TransactionEffects.concrete(method) && TransactionEvidence.transaction(method)
                .map(TransactionEffects::propagation).isPresent();
    }

    private static boolean deletesInBody(MethodDeclaration method, SnapshotSymbols index) {
        if (method.isAnnotationPresent("Async") || method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && owner.isAnnotationPresent("Async")) return false;
        return method.getBody().flatMap(body -> body.findFirst(MethodCallExpr.class,
                call -> DELETE.contains(call.getNameAsString()) && synchronous(call, method)
                        && index.resolve(call).map(ResolvedMethodDeclaration::getQualifiedSignature)
                        .filter(TransactionDeletion::deletion).isPresent())).isPresent();
    }

    private static boolean deletion(String symbol) {
        int open = symbol.indexOf('(');
        int dot = symbol.lastIndexOf('.', open);
        if (dot < 0 || !DELETE.contains(symbol.substring(dot + 1, open))) return false;
        var owner = symbol.substring(0, dot);
        return owner.equals("java.nio.file.Files") || owner.equals("java.io.File")
                || owner.endsWith("ObjectStorage") || owner.endsWith("ObjectStore")
                || owner.endsWith("BlobStore") || owner.endsWith("FileStorage");
    }

    private static boolean synchronous(MethodCallExpr call, MethodDeclaration method) {
        for (Node node = call; node != method; node = node.getParentNode().orElseThrow()) {
            if (node instanceof LambdaExpr || node instanceof MethodDeclaration || node instanceof TypeDeclaration<?>
                    || node instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isPresent()) return false;
        }
        return true;
    }
}
