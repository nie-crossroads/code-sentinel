package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;
import java.util.regex.Pattern;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 只比较同一类型内的确切调用，不按方法名合并不同 Mapper 或重载。 */
public final class CounterSync {
    private static final Pattern ADJUST = Pattern.compile(
            "(?:increment|decrement|increase|decrease|inc|dec)[A-Z][a-zA-Z0-9_]*");
    private record Site(MethodDeclaration method, MethodCallExpr call, String adjustment, boolean inferred) {}

    private CounterSync() {}

    public static void collect(SourceUnit file, SnapshotSymbols index, List<CodeEvidence> output) {
        if (file.tree().findFirst(MethodCallExpr.class, CounterSync::adjustment).isEmpty()) return;
        for (var type : file.tree().findAll(ClassOrInterfaceDeclaration.class)) {
            if (type.isInterface() || index.name(type) == null) continue;
            var updates = new LinkedHashMap<String, List<Site>>();
            for (var method : type.getMethods()) {
                if (method.getBody().isEmpty()) continue;
                var calls = method.getBody().orElseThrow().findAll(MethodCallExpr.class).stream()
                        .filter(call -> call.findAncestor(MethodDeclaration.class).orElse(null) == method
                                && call.findAncestor(LambdaExpr.class).isEmpty()).toList();
                String count = calls.stream().filter(CounterSync::adjustment)
                        .filter(call -> call.getParentNode().orElse(null) instanceof ExpressionStmt)
                        .filter(call -> mapperAdjustment(call, index))
                        .map(MethodCallExpr::getNameAsString).findFirst().orElse(null);
                for (var call : calls) {
                    if (!call.getNameAsString().startsWith("update")) continue;
                    var target = index.resolve(call).map(m -> m.getQualifiedSignature()).orElse(null);
                    boolean inferred = target == null || index.name(method) == null;
                    // 存在未生成的访问器时，仅允许对照端使用确定的接收类型与唯一候选。
                    // 主入口仍需精确解析，不将推测性匹配写回符号索引。
                    if (inferred && count == null) continue;
                    if (target == null) target = uniqueMapperMethod(call, index);
                    if (target == null) continue;
                    var decl = index.definition(target);
                    if (decl == null || !(decl.node() instanceof MethodDeclaration mapped)
                            || mapped.getBody().isPresent()
                            || !(mapped.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                            || !mapper(owner)) continue;
                    updates.computeIfAbsent(target, ignored -> new ArrayList<>()).add(new Site(method, call, count, inferred));
                }
            }
            updates.forEach((symbol, sites) -> {
                var reference = sites.stream().filter(site -> site.adjustment() != null).findFirst().orElse(null);
                if (reference == null) return;
                for (var site : sites) {
                    if (site.method() == reference.method() || !onlyUpdate(site)) continue;
                    String detail = "同类 " + reference.method().getNameAsString() + "（第 "
                            + reference.call().getBegin().orElseThrow().line + " 行）调用同一更新，还调用 "
                            + reference.adjustment() + "。此入口仅更新，核对状态切换后计数口径及 SQL、上游、事件补偿";
                    if (reference.inferred()) detail = "对照入口参数未完全解析，以下仅为待核查线索。" + detail;
                    if (detail.length() <= 160) output.add(file.evidence(site.call(), Kind.COUNTER_SYNC, symbol,
                            index.name(site.method()), reference.inferred() ? Reason.UNRESOLVED : Reason.NONE, detail));
                }
            });
        }
    }

    private static boolean onlyUpdate(Site site) {
        if (site.method().isPrivate() || site.adjustment() != null) return false;
        var statements = site.method().getBody().orElseThrow().getStatements();
        return statements.size() == 1 && switch (statements.get(0)) {
            case ExpressionStmt stmt -> stmt.getExpression() == site.call();
            case ReturnStmt stmt -> stmt.getExpression().orElse(null) == site.call();
            default -> false;
        };
    }

    private static boolean adjustment(MethodCallExpr call) {
        return ADJUST.matcher(call.getNameAsString()).matches();
    }

    private static boolean mapper(ClassOrInterfaceDeclaration owner) {
        return owner.isInterface() && (owner.getNameAsString().endsWith("Mapper")
                || owner.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals("Mapper")));
    }

    // 计数调用的实参可含未生成的访问器。仅在接收类型确定且声明唯一时提示该调用存在。
    private static boolean mapperAdjustment(MethodCallExpr call, SnapshotSymbols index) {
        return uniqueMapperMethod(call, index) != null;
    }

    private static String uniqueMapperMethod(MethodCallExpr call, SnapshotSymbols index) {
        if (call.getScope().isEmpty()) return null;
        try {
            var type = call.getScope().orElseThrow().calculateResolvedType();
            if (!type.isReferenceType()) return null;
            var target = index.definition(type.asReferenceType().getQualifiedName());
            if (target == null || !(target.node() instanceof ClassOrInterfaceDeclaration owner) || !mapper(owner)
                    || !owner.getExtendedTypes().isEmpty()) return null;
            var methods = owner.getMethodsByName(call.getNameAsString());
            return methods.size() == 1 && methods.getFirst().getParameters().size() == call.getArguments().size()
                    && methods.getFirst().getBody().isEmpty() ? index.name(methods.getFirst()) : null;
        } catch (RuntimeException | StackOverflowError unavailable) {
            return null;
        }
    }
}
