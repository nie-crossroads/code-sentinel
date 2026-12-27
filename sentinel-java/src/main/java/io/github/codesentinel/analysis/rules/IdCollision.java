package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ReturnStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 只追踪单个方法内返回值的直接来源。随机碰撞线索需要结合调用方的唯一约束与重试复核。 */
public final class IdCollision {
    private IdCollision() {}

    public static void inspect(SourceUnit file, MethodDeclaration method, String symbol, SnapshotSymbols index,
                               List<CodeEvidence> output) {
        if (symbol == null || method.getBody().isEmpty() || method.getType().isVoidType()
                || method.getTypeAsString().equals("boolean")) return;
        var body = method.getBody().orElseThrow();
        if (body.findFirst(MethodCallExpr.class, call -> randomName(call.getNameAsString())).isEmpty()) return;
        var bindings = new HashMap<String, Expression>();
        var hidden = new HashSet<String>();
        if (method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
            for (var field : owner.getFields()) {
                if (field.isFinal()) for (var v : field.getVariables()) v.getInitializer().ifPresent(
                        value -> bindings.put(v.getNameAsString(), value));
            }
        }
        for (var p : method.getParameters()) hidden.add(p.getNameAsString());
        for (var v : body.findAll(VariableDeclarator.class)) {
            if (bindings.containsKey(v.getNameAsString())) hidden.add(v.getNameAsString());
            v.getInitializer().ifPresent(value -> bindings.put(v.getNameAsString(), value));
        }
        for (var assignment : body.findAll(AssignExpr.class)) {
            if (assignment.getTarget() instanceof NameExpr name) hidden.add(name.getNameAsString());
        }
        hidden.forEach(bindings::remove);
        for (var ret : body.findAll(ReturnStmt.class)) {
            if (ret.getExpression().isEmpty() || !symbol.equals(index.enclosingMethod(ret))) continue;
            var expression = ret.getExpression().get();
            var queue = new ArrayDeque<Expression>();
            var visited = Collections.newSetFromMap(new IdentityHashMap<Expression, Boolean>());
            queue.add(expression);
            boolean seconds = false;
            MethodCallExpr suffix = null;
            for (int count = 0; count < 16 && !queue.isEmpty(); count++) {
                var source = queue.remove();
                if (!visited.add(source) || source.findFirst(ConditionalExpr.class).isPresent()
                        || source.findFirst(LambdaExpr.class).isPresent()) continue;
                for (var name : source.findAll(NameExpr.class)) {
                    var bound = bindings.get(name.getNameAsString());
                    if (bound != null) queue.add(bound);
                }
                for (var call : source.findAll(MethodCallExpr.class)) {
                    String name = call.getNameAsString();
                    if (randomName(name) && !call.getArguments().isEmpty()) {
                        var target = index.resolve(call).map(m -> m.declaringType().getQualifiedName()).orElse("");
                        if (target.startsWith("java.util.") || target.equals("java.security.SecureRandom")) suffix = call;
                    } else if (name.equals("getEpochSecond")) {
                        seconds |= index.resolve(call).map(m -> m.declaringType().getQualifiedName()
                                .equals("java.time.Instant")).orElse(false);
                    } else if (name.equals("currentTimeMillis") && call.getParentNode().orElse(null) instanceof BinaryExpr div
                            && div.getOperator() == BinaryExpr.Operator.DIVIDE && div.getLeft() == call
                            && div.getRight().toString().replace("_", "").matches("1000[lL]?")) {
                        seconds |= index.resolve(call).map(m -> m.declaringType().getQualifiedName()
                                .equals("java.lang.System")).orElse(false);
                    } else if (name.equals("ofPattern") && !call.getArguments().isEmpty()
                            && call.getArgument(0) instanceof StringLiteralExpr pattern
                            && pattern.getValue().contains("ss") && pattern.getValue().matches("[yYuMdHhms: _/-]+")) {
                        seconds |= index.resolve(call).map(m -> m.declaringType().getQualifiedName()
                                .equals("java.time.format.DateTimeFormatter")).orElse(false);
                    }
                }
            }
            if (seconds && suffix != null) {
                output.add(file.evidence(suffix, Kind.ID_COLLISION, symbol, symbol, Reason.NONE,
                        "返回值同时使用秒级时间与有界随机值。核对是否作为唯一标识、同秒取值空间、附加序列、重复时的重试与补偿"));
            }
        }
    }

    private static boolean randomName(String name) {
        return name.equals("nextInt") || name.equals("nextLong");
    }
}
