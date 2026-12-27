package io.github.codesentinel.analysis;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.rules.DataEvidence;
import io.github.codesentinel.analysis.rules.CounterSync;
import io.github.codesentinel.analysis.rules.IdCollision;
import io.github.codesentinel.analysis.rules.MapperStatements;
import io.github.codesentinel.analysis.rules.AddressTruncation;
import io.github.codesentinel.analysis.rules.UpdateBinding;
import io.github.codesentinel.analysis.rules.ArithmeticEvidence;
import io.github.codesentinel.analysis.rules.DecimalConversion;
import io.github.codesentinel.analysis.rules.DecimalContracts;
import io.github.codesentinel.analysis.rules.MonitorEvidence;
import io.github.codesentinel.analysis.rules.SemaphoreEvidence;
import io.github.codesentinel.analysis.rules.AssertionEvidence;
import io.github.codesentinel.analysis.rules.EmptyMatch;
import io.github.codesentinel.analysis.spring.TransactionEvidence;
import io.github.codesentinel.analysis.spring.ValidationGroups;
import io.github.codesentinel.analysis.spring.TransactionDeletion;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeAnalysis.Link;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeAnalysis.Relation;
import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 声明、调用和实现分别记录。接口调用的静态声明不代表运行时选择了某个 Bean。 */
final class EvidenceCollector {
    private final SnapshotSymbols index;
    private final Set<Link> links;
    private final TransactionDeletion deletion = new TransactionDeletion();
    private final MapperStatements statements;

    EvidenceCollector(SnapshotSymbols index, Set<Link> links, MapperStatements statements) {
        this.index = index;
        this.links = links;
        this.statements = statements;
    }

    List<CodeEvidence> scan(SourceUnit file) {
        var result = new ArrayList<CodeEvidence>();
        var tree = file.tree();
        for (Node node : tree.findAll(Node.class)) {
            if (node instanceof TypeDeclaration<?> type) {
                String symbol = index.name(type);
                result.add(file.evidence(type, Kind.TYPE, symbol, null,
                        symbol == null ? Reason.AMBIGUOUS : Reason.NONE, type.getClass().getSimpleName()));
                if (type instanceof ClassOrInterfaceDeclaration cls) {
                    for (var parent : cls.getImplementedTypes()) implementation(file, type, parent, result);
                    for (var parent : cls.getExtendedTypes()) implementation(file, type, parent, result);
                }
                if (type instanceof RecordDeclaration record) {
                    for (var parent : record.getImplementedTypes()) implementation(file, type, parent, result);
                }
            } else if (node instanceof CallableDeclaration<?> method) {
                String name = index.name(method);
                result.add(file.evidence(method, Kind.METHOD, name, null,
                        name == null ? Reason.MISSING_DEPENDENCY : Reason.NONE,
                        name == null ? "参数类型或声明无法唯一解析" : "方法声明"));
                if (method instanceof MethodDeclaration declaration) {
                    statements.inspect(file, declaration, declaration, name, null, result);
                    ValidationGroups.inspect(file, declaration, name, index, links, result);
                    IdCollision.inspect(file, declaration, name, index, result);
                    TransactionEvidence.entry(file, declaration, name, result, index);
                    AssertionEvidence.collect(file, declaration, name, result);
                    if (name != null) {
                        DecimalContracts.inspect(file, declaration, name, result);
                        EmptyMatch.inspect(file, declaration, name, result);
                    }
                }
            } else if (node instanceof VariableDeclarator variable && node.getParentNode().orElse(null) instanceof FieldDeclaration field) {
                String owner = index.name(field.getParentNode().orElse(null));
                if (owner != null) result.add(file.evidence(variable, Kind.FIELD, owner + "." + variable.getNameAsString(),
                        null, Reason.NONE, "字段声明"));
            } else if (node instanceof AnnotationExpr annotation) {
                String owner = annotationOwner(annotation);
                result.add(file.evidence(annotation, Kind.ANNOTATION, owner, null,
                        owner == null ? Reason.UNRESOLVED : Reason.NONE, "源码注解 @" + annotation.getNameAsString()));
            } else if (node instanceof MethodCallExpr call) {
                invocation(file, call, result);
            } else if (node instanceof BinaryExpr expression && expression.getOperator() == BinaryExpr.Operator.MULTIPLY) {
                ArithmeticEvidence.product(file, expression, index.enclosingMethod(expression), result);
            } else if (node instanceof ObjectCreationExpr creation) {
                DataEvidence.amount(file, creation, index.enclosingMethod(creation), result);
            } else if (node instanceof ClassOrInterfaceType declared && (declared.getParentNode().orElse(null)
                    instanceof Parameter || declared.getParentNode().orElse(null) instanceof VariableDeclarator)) {
                try {
                    declared.resolve();
                } catch (RuntimeException | StackOverflowError missing) {
                    result.add(file.evidence(declared, Kind.TYPE, null, index.enclosingMethod(declared),
                            Reason.MISSING_DEPENDENCY, "无法解析类型 " + declared.getNameAsString()));
                }
            }
        }
        CounterSync.collect(file, index, result);
        MonitorEvidence.collect(file, index, result);
        SemaphoreEvidence.collect(file, index, result);
        result.addAll(file.edits(result));
        return result;
    }

    private void implementation(SourceUnit file, TypeDeclaration<?> type, ClassOrInterfaceType parent,
                                List<CodeEvidence> result) {
        String target;
        try {
            target = parent.resolve().asReferenceType().getQualifiedName();
        } catch (RuntimeException | StackOverflowError missing) {
            result.add(file.evidence(parent, Kind.IMPLEMENTATION, null, index.name(type),
                    Reason.MISSING_DEPENDENCY, "父类型未知"));
            return;
        }
        var base = index.definition(target);
        if (base == null || index.name(type) == null) return;
        links.add(new Link(file.path(), base.file().path(), Relation.IMPLEMENTATION));
        result.add(file.evidence(parent, Kind.IMPLEMENTATION, target, index.name(type), Reason.NONE, "直接父类型"));
        for (var method : type.getMethods()) {
            String name = index.name(method);
            if (name == null || method.isStatic() || method.isPrivate()
                    || !name.startsWith(index.name(type) + ".")) continue;
            String signature = target + name.substring(index.name(type).length());
            var declared = index.definition(signature);
            if (declared != null && declared.node() instanceof MethodDeclaration original
                    && !original.isStatic() && !original.isPrivate()) {
                result.add(file.evidence(method, Kind.IMPLEMENTATION, signature, name, Reason.NONE, "同签名实现"));
            }
        }
    }

    // 字段与形参本身不在类型/方法索引中。关联到实际声明，不能把注解解析成外部依赖。
    private String annotationOwner(AnnotationExpr annotation) {
        var declaration = annotation.getParentNode().orElse(null);
        if (declaration instanceof FieldDeclaration field && field.getVariables().size() == 1) {
            String owner = index.name(field.getParentNode().orElse(null));
            return owner == null ? null : owner + "." + field.getVariable(0).getNameAsString();
        }
        if (declaration instanceof Parameter parameter) {
            String owner = index.name(parameter.getParentNode().orElse(null));
            return owner == null ? null : owner + "#" + parameter.getNameAsString();
        }
        return index.name(declaration);
    }

    private void invocation(SourceUnit file, MethodCallExpr call, List<CodeEvidence> result) {
        String caller = index.enclosingMethod(call);
        var resolved = index.resolve(call);
        String symbol = resolved.map(ResolvedMethodDeclaration::getQualifiedSignature).orElse(null);
        var target = index.definition(symbol);
        Reason reason = Reason.NONE;
        String detail = "静态调用目标";
        if (symbol == null) {
            boolean generated = file.tree().getImports().stream().anyMatch(i -> i.getNameAsString().startsWith("lombok."))
                    && call.getScope().map(Expression::isThisExpr).orElse(true);
            boolean ambiguous = call.getArguments().stream().anyMatch(Expression::isNullLiteralExpr);
            reason = generated ? Reason.DYNAMIC : ambiguous ? Reason.AMBIGUOUS : Reason.MISSING_DEPENDENCY;
            detail = generated ? "可能为 Lombok 生成成员，未运行注解处理器"
                    : ambiguous ? "无法唯一选择重载" : "缺少类型、成员或外部依赖，调用目标未知";
        } else if (target != null && !target.file().path().equals(file.path())) {
            boolean test = file.path().contains("/test/") || file.path().endsWith("Test.java")
                    || file.path().endsWith("IT.java");
            links.add(new Link(file.path(), target.file().path(), test ? Relation.TEST : Relation.CALL));
        }
        result.add(file.evidence(call, Kind.CALL, symbol, caller, reason, detail));
        if (target != null && target.node() instanceof MethodDeclaration method) {
            statements.inspect(file, call, method, symbol, caller, result);
        }
        TransactionEvidence.inspect(file, call, caller, symbol, target, result, index);
        deletion.inspect(file, call, caller, symbol, target, index, result);
        DataEvidence.inspect(file, call, caller, symbol, target, result);
        AddressTruncation.inspect(file, call, caller, symbol, target, result);
        UpdateBinding.inspect(file, call, caller, symbol, target, index, result);
        if ("java.math.BigDecimal.divide(java.math.BigDecimal)".equals(symbol)) {
            ArithmeticEvidence.division(file, call, caller, symbol, result);
        } else if (target == null && symbol != null && symbol.startsWith("java.math.BigDecimal.")) {
            DecimalConversion.inspect(file, call, caller, symbol, result);
        }
    }
}
