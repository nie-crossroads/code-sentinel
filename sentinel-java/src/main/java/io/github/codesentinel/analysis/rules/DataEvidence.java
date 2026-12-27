package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols.Decl;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.*;

public final class DataEvidence {
    private static final String DECIMAL = "java.math.BigDecimal";
    private static final Set<String> SQL = Set.of("Select", "Insert", "Update", "Delete", "Query");
    private static final String MYBATIS = "org.apache.ibatis.annotations";

    private DataEvidence() {}

    public static void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol,
                               Decl target, List<CodeEvidence> output) {
        if ("java.math.BigDecimal.valueOf(double)".equals(symbol)) {
            conversion(file, call, caller, symbol, false, output);
        }
        if (call.getParentNode().orElse(null) instanceof ExpressionStmt
                && symbol != null && returnsUpdateCount(call, symbol, target)) {
            output.add(file.evidence(call, Kind.IGNORED_UPDATE, symbol, caller, Reason.NONE,
                    "更新调用的返回值未使用。核对影响行数为 0 时是否仍报告成功、继续写关联数据，以及幂等约定"));
        }
        boolean loop = insideLoop(call);
        boolean sql = symbol != null && (symbol.startsWith("java.sql.") && call.getNameAsString().startsWith("execute")
                || target != null && target.node() instanceof MethodDeclaration method && sqlAnnotation(method));
        String detail;
        Reason reason = Reason.NONE;
        if (sql) {
            detail = loop ? "循环内 SQL 调用，每次执行到此处调用一次，实际查询次数受缓存及分支影响"
                    : "循环外 SQL 调用，核对是否为批量加载";
        } else if (loop && symbol != null && symbol.startsWith("java.util.") &&
                Set.of("get", "getOrDefault", "containsKey").contains(call.getNameAsString())) {
            detail = "循环内集合读取，属于内存访问接口，未见直接 SQL";
        } else if (loop && (symbol == null || target != null && target.node() instanceof MethodDeclaration method
                && method.getBody().isEmpty())) {
            detail = "循环内调用，无法确认数据库访问，缺少实现或映射";
            reason = symbol == null ? Reason.MISSING_DEPENDENCY : Reason.DYNAMIC;
        } else return;
        output.add(file.evidence(call, Kind.DATABASE, symbol, caller, reason, detail));
    }

    private static boolean returnsUpdateCount(MethodCallExpr call, String symbol, Decl target) {
        if (symbol.startsWith("java.sql.") && call.getNameAsString().equals("executeUpdate")) return true;
        if (target == null || !(target.node() instanceof MethodDeclaration method)
                || method.getBody().isPresent() || !method.getType().isPrimitiveType()
                || !Set.of("int", "long").contains(method.getTypeAsString())) return false;
        if (method.getAnnotations().stream().anyMatch(a -> matches(a, MYBATIS, "Update"))) return true;
        // 无 SQL 正文时仅采集明确的 Mapper 更新接口，保留对零行语义的核对。
        return call.getNameAsString().startsWith("update")
                && method.getParentNode().orElse(null) instanceof TypeDeclaration<?> owner
                && owner.getAnnotations().stream().anyMatch(a -> matches(a, MYBATIS, "Mapper"))
                && !sqlAnnotation(method);
    }

    private static boolean matches(AnnotationExpr annotation, String prefix, String simple) {
        String qualified = prefix + "." + simple;
        if (qualified.equals(annotation.getNameAsString())) return true;
        if (!simple.equals(annotation.getNameAsString())) return false;
        var unit = annotation.findCompilationUnit().orElseThrow();
        if (unit.findFirst(TypeDeclaration.class, t -> t.getNameAsString().equals(simple)).isPresent()) return false;
        var imported = unit.getImports().stream().filter(i -> !i.isAsterisk()
                && i.getName().getIdentifier().equals(simple)).findFirst();
        if (imported.isPresent()) return imported.get().getNameAsString().equals(qualified);
        return unit.getImports().stream().anyMatch(i -> !i.isStatic() && i.isAsterisk()
                && i.getNameAsString().equals(prefix));
    }

    private static boolean sqlAnnotation(MethodDeclaration method) {
        return method.getAnnotations().stream().anyMatch(annotation -> {
            String simple = annotation.getName().getIdentifier();
            if (!SQL.contains(simple)) return false;
            String prefix = simple.equals("Query") ? "org.springframework.data.jpa.repository" : MYBATIS;
            return matches(annotation, prefix, simple);
        });
    }

    private static boolean insideLoop(MethodCallExpr call) {
        Node child = call;
        while (child.getParentNode().isPresent()) {
            Node parent = child.getParentNode().get();
            if (parent instanceof ForEachStmt loop && child == loop.getBody()) return true;
            if (parent instanceof ForStmt loop && loop.getInitialization().contains(child)) {
                child = parent;
                continue;
            }
            if (parent instanceof ForStmt || parent instanceof WhileStmt || parent instanceof DoStmt) return true;
            if (parent instanceof MethodDeclaration || parent instanceof LambdaExpr) return false;
            child = parent;
        }
        return false;
    }

    public static void amount(SourceUnit file, ObjectCreationExpr creation, String caller, List<CodeEvidence> output) {
        if (!creation.getType().getNameAsString().equals("BigDecimal") || creation.getArguments().size() != 1) return;
        try {
            if (!creation.getType().resolve().describe().equals(DECIMAL)) return;
            String type = creation.getArgument(0).calculateResolvedType().describe();
            if (Set.of("double", "float", "java.lang.Double", "java.lang.Float").contains(type)) {
                conversion(file, creation, caller, DECIMAL + ".BigDecimal(double)", true, output);
            }
        } catch (RuntimeException | StackOverflowError missing) {
            output.add(file.evidence(creation, Kind.AMOUNT, null, caller, Reason.MISSING_DEPENDENCY,
                    "金额来源类型未知，无法判断转换精度"));
        }
    }

    private static void conversion(SourceUnit file, Expression node, String caller, String symbol, boolean direct,
                                   List<CodeEvidence> output) {
        String detail = direct ? "浮点构造保留二进制近似值" : "valueOf 使用浮点数的十进制表示";
        Node location = node;
        if (node.getParentNode().orElse(null) instanceof MethodCallExpr scale
                && scale.getNameAsString().equals("setScale") && scale.getScope().orElse(null) == node
                && scale.getArguments().size() == 2) {
            location = scale;
            var mode = scale.getArgument(1).toString();
            detail += "，舍入 " + mode;
            if (scale.getArgument(0).toString().equals("2") && (mode.equals("RoundingMode.CEILING")
                    || mode.equals("java.math.RoundingMode.CEILING"))
                    && simpleFeeMethod(scale, direct ? node.asObjectCreationExpr().getArgument(0)
                                                    : node.asMethodCallExpr().getArgument(0))) {
                var example = DecimalRounding.CEILING;
                detail += "，示例输入 double " + example.input() + " 得到 " + (direct ? example.direct() : example.decimal());
                if (direct && caller != null) {
                    var proof = file.evidence(scale, Kind.ROUNDING, symbol, caller, Reason.NONE,
                            "double 形参直接参与向上舍入。Java 验算输入 " + example.input() + "，构造器得到 "
                                    + example.direct() + "，valueOf 得到 " + example.decimal());
                    // 超出引文长度上限时仅保留金额线索，避免拿截断表达式生成候选。
                    if (proof.snippet().length() < 320) output.add(proof);
                }
            }
        }
        output.add(file.evidence(location, Kind.AMOUNT, symbol, caller, Reason.NONE, detail));
    }

    // 只对直接返回表达式的单语句方法构造规则候选。其他场景交给组内复核。
    private static boolean simpleFeeMethod(MethodCallExpr scale, Expression input) {
        if (!(input instanceof NameExpr name)
                || !(scale.getParentNode().orElse(null) instanceof ReturnStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)
                || block.getStatements().size() != 1
                || !(block.getParentNode().orElse(null) instanceof MethodDeclaration method)) return false;
        return method.getParameters().stream().anyMatch(p -> p.getType().asString().equals("double")
                && p.getNameAsString().equals(name.getNameAsString()))
                && scale.getArgument(1).calculateResolvedType().describe().equals("java.math.RoundingMode");
    }
}
