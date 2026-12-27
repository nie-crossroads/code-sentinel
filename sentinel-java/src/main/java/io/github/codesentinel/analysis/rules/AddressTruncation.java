package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ReturnStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols.Decl;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.List;
import java.util.Set;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 不按 clip 等方法名猜测。核对 String.substring 及一次形参替换，字段名仅用于筛选值得复核的地址。 */
public final class AddressTruncation {
    private static final String SUBSTRING = "java.lang.String.substring(int, int)";
    private static final Set<String> ADDRESS = Set.of("Url", "URL", "Uri", "URI", "Email", "Mail", "Link");

    private AddressTruncation() {}

    public static void inspect(SourceUnit file, MethodCallExpr call, String caller, String symbol,
                               Decl target, List<CodeEvidence> output) {
        if (symbol == null) return;
        boolean address = call.getParentNode().orElse(null) instanceof MethodCallExpr setter
                && setter.getArguments().size() == 1 && setter.getArgument(0) == call
                && setter.getNameAsString().startsWith("set") && addressName(setter.getNameAsString());
        int limit;
        if (symbol.equals(SUBSTRING) && prefix(call)) {
            if (!address && !call.getScope().map(AddressTruncation::addressValue).orElse(false)) return;
            limit = positive(call.getArgument(1));
        } else if (target != null && target.node() instanceof MethodDeclaration method
                && (address || call.getArguments().stream().anyMatch(AddressTruncation::addressValue))) {
            limit = forwardedLimit(method, call, address);
        } else return;
        if (limit > 0) {
            output.add(file.evidence(call, Kind.TRUNCATION, symbol, caller, Reason.NONE,
                    "地址值存在 substring(0, " + limit + ") 路径。核对允许长度、存储后是否用作链接或投递地址，区分仅展示的摘要"));
        }
    }

    private static int forwardedLimit(MethodDeclaration method, MethodCallExpr call, boolean address) {
        var body = method.getBody().orElse(null);
        if (body == null || body.isEmpty() || body.getStatements().size() > 4
                || call.getArguments().size() != method.getParameters().size()
                || !(body.getStatements().getLast().orElse(null) instanceof ReturnStmt last)) return -1;
        var expr = last.getExpression().orElse(null);
        if (expr instanceof ConditionalExpr branch) {
            expr = branch.getThenExpr() instanceof MethodCallExpr then && prefix(then)
                    ? then : branch.getElseExpr();
        }
        if (!(expr instanceof MethodCallExpr cut) || !prefix(cut)
                || !(cut.getScope().orElse(null) instanceof NameExpr value)) return -1;
        int input = parameter(method, value);
        if (input < 0 || !address && !addressValue(call.getArgument(input))) return -1;
        // 只处理简单返回。若方法改写参数或重载无法唯一确定，不能把实参上限带到使用位置。
        if (body.findFirst(AssignExpr.class).isPresent() || body.findFirst(UnaryExpr.class,
                u -> switch (u.getOperator()) {
                    case POSTFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_INCREMENT, PREFIX_DECREMENT -> true;
                    default -> false;
                }).isPresent()) return -1;
        try {
            if (!SUBSTRING.equals(cut.resolve().getQualifiedSignature())) return -1;
        } catch (RuntimeException | StackOverflowError unresolved) {
            return -1;
        }
        Expression end = cut.getArgument(1);
        if (end instanceof NameExpr name) {
            int bound = parameter(method, name);
            if (bound < 0) return -1;
            end = call.getArgument(bound);
        }
        return positive(end);
    }

    private static int parameter(MethodDeclaration method, NameExpr value) {
        for (int i = 0; i < method.getParameters().size(); i++) {
            if (method.getParameter(i).getNameAsString().equals(value.getNameAsString())) return i;
        }
        return -1;
    }

    private static boolean prefix(MethodCallExpr cut) {
        return cut.getNameAsString().equals("substring") && cut.getArguments().size() == 2
                && cut.getArgument(0) instanceof IntegerLiteralExpr start && start.getValue().equals("0");
    }

    private static int positive(Expression value) {
        if (!(value instanceof IntegerLiteralExpr literal)) return -1;
        try {
            return literal.asNumber().intValue();
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private static boolean addressValue(Expression value) {
        return switch (value) {
            case NameExpr name -> addressName(name.getNameAsString());
            case FieldAccessExpr field -> addressName(field.getNameAsString());
            case MethodCallExpr getter -> getter.getArguments().isEmpty() && addressName(getter.getNameAsString());
            default -> false;
        };
    }

    private static boolean addressName(String name) {
        return ADDRESS.stream().anyMatch(s -> name.equalsIgnoreCase(s) || name.endsWith(s));
    }
}
