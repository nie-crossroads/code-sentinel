package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols.Decl;
import io.github.codesentinel.core.model.CodeEvidence;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.*;

public final class DataEvidence {
    private static final String DECIMAL = "java.math.BigDecimal";
    private static final Set<String> SQL = Set.of("Select", "Insert", "Update", "Delete", "Query");

    private DataEvidence() {}

    public static void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol,
                               Decl target, List<CodeEvidence> output) {
        if ("java.math.BigDecimal.valueOf(double)".equals(symbol)) {
            conversion(file, call, caller, symbol, false, output);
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

    private static boolean sqlAnnotation(MethodDeclaration method) {
        return method.getAnnotations().stream().anyMatch(annotation -> {
            String simple = annotation.getName().getIdentifier();
            if (!SQL.contains(simple)) return false;
            String prefix = simple.equals("Query") ? "org.springframework.data.jpa.repository" : "org.apache.ibatis.annotations";
            String qualified = prefix + "." + simple;
            if (annotation.getNameAsString().equals(qualified)) return true;
            return annotation.getNameAsString().equals(simple) && method.findCompilationUnit().orElseThrow()
                    .getImports().stream().anyMatch(i -> i.getNameAsString().equals(qualified)
                            || i.isAsterisk() && i.getNameAsString().equals(prefix));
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
                    || mode.equals("java.math.RoundingMode.CEILING"))) {
                var value = direct ? new BigDecimal(0.1d) : BigDecimal.valueOf(0.1d);
                detail += "，示例输入 double 0.1 得到 " + value.setScale(2, RoundingMode.CEILING).toPlainString();
                if (direct && caller != null && simpleFeeMethod(scale, node.asObjectCreationExpr())) {
                    output.add(file.evidence(scale, Kind.ROUNDING, symbol, caller, Reason.NONE,
                            "double 形参直接参与向上舍入，可用 0.1 复现"));
                }
            }
        }
        output.add(file.evidence(location, Kind.AMOUNT, symbol, caller, Reason.NONE, detail));
    }

    // 只对直接返回表达式的单语句方法构造规则候选。其他场景交给组内复核。
    private static boolean simpleFeeMethod(MethodCallExpr scale, ObjectCreationExpr creation) {
        if (!(creation.getArgument(0) instanceof NameExpr name)
                || !(scale.getParentNode().orElse(null) instanceof ReturnStmt statement)
                || !(statement.getParentNode().orElse(null) instanceof BlockStmt block)
                || block.getStatements().size() != 1
                || !(block.getParentNode().orElse(null) instanceof MethodDeclaration method)) return false;
        return method.getParameters().stream().anyMatch(p -> p.getType().asString().equals("double")
                && p.getNameAsString().equals(name.getNameAsString()))
                && scale.getArgument(1).calculateResolvedType().describe().equals("java.math.RoundingMode");
    }
}
