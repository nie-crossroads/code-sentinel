package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 只比较同一稳定字段的一次获取与 finally 释放，不推断其他线程的所有权。 */
public final class SemaphoreEvidence {
    private static final String JDK = "java.util.concurrent.Semaphore";
    private static final Set<String> OPERATIONS = Set.of("acquire", "acquireUninterruptibly",
            "tryAcquire", "release", "drainPermits", "reducePermits");

    private SemaphoreEvidence() {}

    public static void collect(SourceUnit file, SnapshotSymbols symbols, List<CodeEvidence> out) {
        if (file.tree().findFirst(TryStmt.class, t -> t.getFinallyBlock().isPresent()).isEmpty()) return;
        for (var type : file.tree().getTypes()) {
            if (!(type instanceof ClassOrInterfaceDeclaration cls) || symbols.name(cls) == null) continue;
            for (var method : cls.getMethods()) {
                if (method.getBody().isEmpty() || symbols.name(method) == null) continue;
                try {
                    inspect(file, symbols, cls, method, out);
                } catch (RuntimeException | StackOverflowError unresolved) {
                    // 缺失类型或解析失败时，不以字段名或调用名推测许可关系。
                }
            }
        }
    }

    private enum Guard { ALWAYS, SUCCESS, FAILURE }
    private record Attempt(String flag, boolean inside, boolean failedEnters, Node gate) {}

    private static void inspect(SourceUnit file, SnapshotSymbols symbols, ClassOrInterfaceDeclaration cls,
                                MethodDeclaration method, List<CodeEvidence> out) {
        var body = method.getBody().orElseThrow();
        var scopes = body.findAll(TryStmt.class);
        if (scopes.size() != 1) return;
        var scope = scopes.getFirst();
        if (scope.getFinallyBlock().isEmpty() || !scope.getResources().isEmpty()
                || !scope.getCatchClauses().stream().allMatch(SemaphoreEvidence::simpleCatch)) return;
        var calls = body.findAll(MethodCallExpr.class, c -> OPERATIONS.contains(c.getNameAsString()));
        if (calls.size() != 2) return;
        var take = calls.getFirst();
        var give = calls.getLast();
        if (!give.getNameAsString().equals("release") || !Set.of("acquire", "acquireUninterruptibly",
                "tryAcquire").contains(take.getNameAsString())) return;
        String field = receiver(take, cls, symbols);
        if (field == null || !field.equals(receiver(give, cls, symbols))) return;
        // 排除同名局部对象、别名、重复引用以及间接交接。只为直接字段操作提供局部证据。
        if (body.findAll(NameExpr.class, n -> n.getNameAsString().equals(field)).size()
                + body.findAll(FieldAccessExpr.class, n -> n.getNameAsString().equals(field)).size() != 2) return;
        int acquired = count(take), released = count(give);
        if (acquired <= 0 || released <= 0) return;
        var attempt = attempt(body, scope, take);
        if (attempt == null) return;
        Statement cleanup = single(scope.getFinallyBlock().orElseThrow());
        Guard guard = Guard.ALWAYS;
        if (cleanup instanceof IfStmt branch && branch.getElseStmt().isEmpty()) {
            guard = guard(branch.getCondition(), attempt.flag);
            cleanup = single(branch.getThenStmt());
        }
        if (guard == null || expression(cleanup) != give) return;

        boolean canFail = take.getNameAsString().equals("tryAcquire");
        boolean interrupted = attempt.inside && (take.getNameAsString().equals("acquire")
                || canFail && take.getArguments().size() >= 2);
        int onSuccess = guard == Guard.FAILURE ? 0 : released;
        int onFailure = guard == Guard.SUCCESS ? 0 : released;
        boolean excess = onSuccess > acquired || (interrupted || attempt.failedEnters) && onFailure > 0;
        Kind kind = excess ? Kind.PERMIT_EXCESS : onSuccess < acquired ? Kind.PERMIT_SHORTFALL : Kind.PERMIT_BALANCED;
        String detail = "第 " + line(take) + " 行获取，第 " + line(give) + " 行释放同一 Semaphore。成功时获取 "
                + acquired + "，finally 释放 " + onSuccess + "。";
        if (canFail) detail += attempt.failedEnters
                ? "返回 false 未取得许可，仍执行 finally 并释放 " + onFailure + "。"
                : "返回 false 在 try 外被拦截，不进入 finally。";
        if (interrupted) detail += "获取抛出 InterruptedException 时未取得许可，仍执行 finally 并释放 " + onFailure + "。";
        detail += "仅核对此处配对，另查路径可达性、并发用途及交接约定。";
        var fact = file.evidence(give, kind, symbols.name(cls) + "." + field, symbols.name(method), Reason.NONE, detail);
        var sites = new java.util.ArrayList<Node>();
        sites.add(scope.getFinallyBlock().orElseThrow().getStatement(0));
        sites.add(attempt.gate);
        sites.add(take);
        if (!attempt.inside && !scope.getTryBlock().isEmpty() && scope.getTryBlock().getStatement(0) instanceof IfStmt branch
                && earlyExit(branch) && guard(branch.getCondition(), attempt.flag) == Guard.FAILURE) sites.add(branch);
        if (file.changed(line(scope))) sites.add(scope);
        for (Node site : sites) {
            if (fact.changed()) break;
            var other = file.evidence(site, kind, fact.symbol(), fact.caller(), Reason.NONE, detail);
            if (other.changed()) fact = other;
        }
        out.add(fact);
    }

    private static boolean simpleCatch(CatchClause clause) {
        // 捕获后单纯恢复中断、返回或抛出，仍会进入 finally。复杂补偿交给人工核对。
        for (var stmt : clause.getBody().getStatements()) {
            if (stmt instanceof ReturnStmt || stmt instanceof ThrowStmt) continue;
            if (!(expression(stmt) instanceof MethodCallExpr call) || !call.getArguments().isEmpty()
                    || !call.getNameAsString().equals("interrupt")
                    || !(call.getScope().orElse(null) instanceof MethodCallExpr current)
                    || !current.resolve().getQualifiedSignature().equals("java.lang.Thread.currentThread()")) return false;
        }
        return true;
    }

    private static String receiver(MethodCallExpr call, ClassOrInterfaceDeclaration cls, SnapshotSymbols symbols) {
        var scope = call.getScope().orElse(null);
        var ref = switch (scope) {
            case NameExpr n -> n.resolve();
            case FieldAccessExpr f when f.getScope() instanceof ThisExpr t && t.getTypeName().isEmpty() -> f.resolve();
            case null, default -> null;
        };
        if (ref == null || !ref.isField() || !ref.asField().declaringType().getQualifiedName().equals(symbols.name(cls))
                || symbols.resolve(call).filter(r -> JDK.equals(r.declaringType().getQualifiedName())).isEmpty()) return null;
        var field = cls.getFieldByName(ref.getName()).orElseThrow();
        if (!field.isFinal() || field.getVariables().size() != 1
                || !(field.getVariable(0).getInitializer().orElse(null) instanceof ObjectCreationExpr init)
                || init.getAnonymousClassBody().isPresent() || !JDK.equals(init.resolve().declaringType().getQualifiedName()))
            return null;
        return ref.getName();
    }

    private static int count(MethodCallExpr call) {
        int size = call.getArguments().size();
        if (size == 0 || size == 2) return 1; // tryAcquire(long, TimeUnit)
        if (call.getArgument(0) instanceof IntegerLiteralExpr value) {
            long n = value.asNumber().longValue();
            if (n > 0 && n <= Integer.MAX_VALUE) return (int)n;
        }
        return -1;
    }

    /** 支持相邻的获取、失败返回、try，以及 try 首句获取。区分 try 外的失败出口。 */
    private static Attempt attempt(BlockStmt body, TryStmt scope, MethodCallExpr take) {
        var outer = body.getStatements();
        int i = 0;
        while (i < outer.size() && outer.get(i) != scope) i++;
        if (i == outer.size()) return null;
        var first = scope.getTryBlock().getStatements().stream().findFirst().orElse(null);
        boolean inside = first != null && first.isAncestorOf(take);
        Statement gate = inside ? first : i > 0 ? outer.get(i - 1) : null;
        if (gate == null) return null;
        boolean testing = take.getNameAsString().equals("tryAcquire");
        boolean exits = gate instanceof IfStmt;
        if (exits && (!testing || !earlyExit((IfStmt)gate))) return null;
        if (gate instanceof IfStmt branch && unwrap(branch.getCondition()) instanceof UnaryExpr not
                && not.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT && unwrap(not.getExpression()) == take)
            return new Attempt(null, inside, inside, gate);
        Statement start = exits ? i >= 2 && !inside ? outer.get(i - 2) : null : gate;
        String flag = null;
        AssignExpr set = null;
        if (!testing) {
            if (expression(start) != take) return null;
            var inner = scope.getTryBlock().getStatements();
            if (inside && single(scope.getFinallyBlock().orElseThrow()) instanceof IfStmt
                    && inner.size() > 1 && expression(inner.get(1)) instanceof AssignExpr a
                    && a.getValue() instanceof BooleanLiteralExpr b && b.getValue()) set = a;
        } else if (!exits && expression(start) == take) {
            return new Attempt(null, inside, true, gate);
        } else if (variable(start) instanceof VariableDeclarator v && v.getInitializer().orElse(null) == take) {
            if (!inside) flag = v.getNameAsString(); // try 中声明的局部变量在 finally 中不可见。
        } else if (inside && expression(start) instanceof AssignExpr a && a.getValue() == take) {
            set = a;
        } else return null;
        if (set != null) {
            if (!(set.getTarget() instanceof NameExpr n) || set.getOperator() != AssignExpr.Operator.ASSIGN || i == 0
                    || !(variable(outer.get(i - 1)) instanceof VariableDeclarator v) || !v.getName().equals(n.getName())
                    || !(v.getInitializer().orElse(null) instanceof BooleanLiteralExpr b) || b.getValue()) return null;
            flag = n.getNameAsString();
        }
        if (flag != null && !unchanged(body, flag, set)) return null;
        if (gate instanceof IfStmt branch && guard(branch.getCondition(), flag) != Guard.FAILURE) return null;
        return new Attempt(flag, inside, testing && !exits, gate);
    }

    private static boolean unchanged(BlockStmt body, String name, AssignExpr initial) {
        return body.findFirst(AssignExpr.class, a -> a != initial && unwrap(a.getTarget()) instanceof NameExpr n
                && n.getNameAsString().equals(name)).isEmpty();
    }

    private static Guard guard(Expression expr, String flag) {
        if (flag == null) return null;
        boolean positive = true;
        expr = unwrap(expr);
        if (expr instanceof UnaryExpr not && not.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
            expr = unwrap(not.getExpression());
            positive = false;
        } else if (expr instanceof BinaryExpr binary && binary.getRight() instanceof BooleanLiteralExpr b
                && (binary.getOperator() == BinaryExpr.Operator.EQUALS || binary.getOperator() == BinaryExpr.Operator.NOT_EQUALS)) {
            positive = b.getValue() == (binary.getOperator() == BinaryExpr.Operator.EQUALS);
            expr = unwrap(binary.getLeft());
        }
        if (!(expr instanceof NameExpr n) || !n.getNameAsString().equals(flag)) return null;
        return positive ? Guard.SUCCESS : Guard.FAILURE;
    }

    private static boolean earlyExit(IfStmt branch) {
        Statement exit = single(branch.getThenStmt());
        return branch.getElseStmt().isEmpty() && (exit instanceof ReturnStmt || exit instanceof ThrowStmt);
    }

    private static Expression unwrap(Expression expr) {
        while (expr instanceof EnclosedExpr enclosed) expr = enclosed.getInner();
        return expr;
    }

    private static Statement single(Statement stmt) {
        return stmt instanceof BlockStmt b && b.getStatements().size() == 1 ? b.getStatement(0) : stmt;
    }

    private static Expression expression(Statement stmt) {
        return stmt instanceof ExpressionStmt e ? e.getExpression() : null;
    }

    private static Node variable(Statement stmt) {
        return expression(stmt) instanceof VariableDeclarationExpr v && v.getVariables().size() == 1 ? v.getVariable(0) : null;
    }

    private static int line(Node node) {
        return node.getBegin().orElseThrow().line;
    }
}
