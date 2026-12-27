package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 先还原 JDBC 实际绑定，再比较值来源与列名。名称只能提示审查，不能代替业务合同。 */
public final class UpdateBinding {
    private UpdateBinding() {}

    private record Source(String label, String name) {}

    public static void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol,
                               SnapshotSymbols.Decl target, SnapshotSymbols index, List<CodeEvidence> output) {
        if (caller == null || call.getArguments().size() < 3 || call.getArguments().size() > 17
                || target == null && !call.getNameAsString().equals("update")) return;
        try {
            Expression sql = initializer(call);
            if (sql == null) return;
            StringBuilder text = new StringBuilder();
            if (!literal(sql, text, 0)) return;
            var slots = UpdateSlots.parse(text.toString());
            if (slots.size() != call.getArguments().size() - 1) return;
            var args = JdbcArguments.values(call, target).orElse(List.of());
            if (args.size() != slots.size()) return;
            String api = target == null ? JdbcArguments.jdbcSymbol(call) : symbol;
            if (api == null) return;
            var sources = new ArrayList<Source>();
            for (var arg : args) {
                Source value = source(arg, index);
                if (value == null || value.label().length() > 80) return;
                sources.add(value);
            }
            // 同一行可能包含多次执行，其中一处的顺序不能用来拒绝另一处的候选。
            var kind = sameLineCalls(call) ? Kind.SQL_BINDING : order(slots, sources);
            var detail = new StringJoiner("；");
            for (int i = 0; i < slots.size(); i++) {
                var slot = slots.get(i);
                detail.add("#" + (i + 1) + " " + slot.clause() + " " + slot.column() + " ← " + sources.get(i).label());
            }
            String hint = switch (kind) {
                case SQL_BINDING_ALIGNED -> "各位置的列与值来源名称逐一对应。仅凭实参次序不能认定传反。";
                case SQL_BINDING_PERMUTED -> "各列均有对应来源，但实际绑定存在交叉。核对不同取值时更新的行和写入的值。";
                default -> "当前行或名称对应关系存在歧义，不能据此判断顺序对错。";
            };
            String facts = (target == null ? "按所声明的 Spring JDBC API" : "若执行所解析的转发方法，按其实际传参排列")
                    + "，JDBC 从左到右绑定 " + detail + "。" + hint + "列名仅为线索，以业务约定为准。";
            var proof = file.evidence(call, kind, api, caller, Reason.NONE, facts);
            // 只改了同方法中的 SQL 声明时，把证据定位到实际变更的字符串。
            if (!proof.changed() && caller.equals(index.enclosingMethod(sql)) && singleUse(call))
                proof = file.evidence(sql, kind, api, caller, Reason.NONE, facts);
            if (proof.changed() && proof.snippet().length() < 320) output.add(proof);
        } catch (RuntimeException | StackOverflowError unresolved) {
            // 解析不全不能推断绑定，保留原有调用与 SQL 证据。
        }
    }

    private static boolean sameLineCalls(MethodCallExpr call) {
        var method = call.findAncestor(MethodDeclaration.class, m -> true).orElseThrow();
        int line = call.getBegin().orElseThrow().line;
        return method.findFirst(MethodCallExpr.class, m -> m != call && m.getArguments().size() >= 3
                && m.getBegin().orElseThrow().line == line).isPresent();
    }

    private static boolean singleUse(MethodCallExpr call) {
        if (!(call.getArgument(0) instanceof NameExpr name)) return false;
        var method = call.findAncestor(MethodDeclaration.class, m -> true).orElseThrow();
        return method.findFirst(NameExpr.class, n -> n != name && n.getName().equals(name.getName())).isEmpty();
    }

    private static Expression initializer(MethodCallExpr call) {
        var first = call.getArgument(0);
        if (!(first instanceof NameExpr ref)) return first;
        var resolved = ref.resolve();
        String key = ref.getNameAsString();
        var method = call.findAncestor(MethodDeclaration.class, m -> true).orElse(null);
        if (method == null) return null;
        if (resolved.isField() && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner) {
            var field = owner.getFieldByName(key).orElse(null);
            if (field == null || !field.isFinal() || field.getVariables().size() != 1) return null;
            return field.getVariable(0).getInitializer().orElse(null);
        }
        if (!resolved.isVariable() || assigned(method, key)) return null;
        var vars = method.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(key));
        if (vars.size() != 1) return null;
        var variable = vars.getFirst();
        if (!(variable.getParentNode().orElse(null) instanceof VariableDeclarationExpr decl)
                || !(decl.getParentNode().orElse(null) instanceof ExpressionStmt init)
                || !(init.getParentNode().orElse(null) instanceof BlockStmt block)
                || !block.isAncestorOf(call) || !init.getEnd().orElseThrow().isBefore(call.getBegin().orElseThrow())) return null;
        return variable.getInitializer().orElse(null);
    }

    private static boolean literal(Expression value, StringBuilder sql, int depth) {
        if (depth > 12 || sql.length() > 4096) return false;
        return switch (value) {
            case StringLiteralExpr str -> sql.append(str.asString()).length() <= 4096;
            case TextBlockLiteralExpr block -> sql.append(block.asString()).length() <= 4096;
            case EnclosedExpr parens -> literal(parens.getInner(), sql, depth + 1);
            case BinaryExpr sum when sum.getOperator() == BinaryExpr.Operator.PLUS ->
                    literal(sum.getLeft(), sql, depth + 1) && literal(sum.getRight(), sql, depth + 1);
            default -> false;
        };
    }

    private static boolean assigned(MethodDeclaration method, String name) {
        return method.findFirst(AssignExpr.class, a -> a.getTarget().findFirst(NameExpr.class,
                n -> n.getNameAsString().equals(name)).isPresent()).isPresent()
                || method.findFirst(UnaryExpr.class, u -> (u.getOperator().asString().equals("++")
                || u.getOperator().asString().equals("--")) && u.getExpression().findFirst(NameExpr.class,
                n -> n.getNameAsString().equals(name)).isPresent()).isPresent();
    }

    private static Source source(Expression arg, SnapshotSymbols index) {
        var method = arg.findAncestor(MethodDeclaration.class, m -> true).orElse(null);
        if (method == null) return null;
        if (arg instanceof NameExpr name && name.resolve().isParameter() && !assigned(method, name.getNameAsString()))
            return new Source(name.getNameAsString(), name.getNameAsString());
        // 在快照中核实 getter 实际返回哪个字段，不能根据 getter 的拼写猜测。
        if (!(arg instanceof MethodCallExpr read) || !read.getArguments().isEmpty()
                || !(read.getScope().orElse(null) instanceof NameExpr object) || !object.resolve().isParameter()
                || assigned(method, object.getNameAsString())) return null;
        var target = index.resolve(read).map(m -> index.definition(m.getQualifiedSignature())).orElse(null);
        if (target == null || !(target.node() instanceof MethodDeclaration getter) || getter.isStatic()
                || !(getter.getParentNode().orElse(null) instanceof ClassOrInterfaceDeclaration owner)
                || !(owner.isFinal() || getter.isFinal() || getter.isPrivate())
                || getter.getBody().isEmpty() || getter.getBody().get().getStatements().size() != 1
                || !(getter.getBody().get().getStatement(0) instanceof ReturnStmt ret)) return null;
        var expr = ret.getExpression().orElse(null);
        String field = switch (expr) {
            case NameExpr n when n.resolve().isField() -> n.getNameAsString();
            case FieldAccessExpr f when f.getScope().isThisExpr()
                    && f.getScope().asThisExpr().getTypeName().isEmpty() -> f.getNameAsString();
            case null, default -> null;
        };
        if (field == null) return null;
        var decl = owner.getFieldByName(field).orElse(null);
        if (decl == null || decl.isStatic() || !decl.isFinal()) return null;
        String label = object.getNameAsString() + "." + read.getNameAsString() + "()";
        return new Source(label + "（字段 " + field + "）", field);
    }

    private static Kind order(List<UpdateSlots.Slot> slots, List<Source> values) {
        // 只接受一一对应。优先完整名称，列尾独立的编号标记可省略，id 等其他词不省略。
        var names = new HashMap<String, Integer>();
        for (int i = 0; i < values.size(); i++)
            if (names.put(normalize(values.get(i).name()), i) != null) return Kind.SQL_BINDING;
        var seen = new HashSet<Integer>();
        boolean different = false;
        for (int i = 0; i < slots.size(); i++) {
            String column = slots.get(i).column().toLowerCase(Locale.ROOT);
            Integer position = names.get(normalize(column));
            if (position == null && column.endsWith("_no"))
                position = names.get(normalize(column.substring(0, column.length() - 3)));
            if (position == null || !seen.add(position)) return Kind.SQL_BINDING;
            if (position != i) different = true;
        }
        return different ? Kind.SQL_BINDING_PERMUTED : Kind.SQL_BINDING_ALIGNED;
    }

    private static String normalize(String name) {
        return name.replace("_", "").toLowerCase(Locale.ROOT);
    }
}
