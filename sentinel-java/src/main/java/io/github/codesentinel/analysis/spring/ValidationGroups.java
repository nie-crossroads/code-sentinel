package io.github.codesentinel.analysis.spring;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.*;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeAnalysis;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 跟踪形参上的 Spring 校验组设置到唯一的 DTO 声明。声明本身不能证明运行时启用了校验。 */
public final class ValidationGroups {
    private static final String PACKAGE = "org.springframework.validation.annotation";

    private ValidationGroups() {}

    public static void inspect(SourceUnit file, MethodDeclaration method, String caller, SnapshotSymbols index,
                               Set<CodeAnalysis.Link> links, List<CodeEvidence> output) {
        for (var parameter : method.getParameters()) {
            for (var annotation : parameter.getAnnotations()) {
                if (!springValidated(annotation)) continue;
                var groups = annotation.findAll(ClassExpr.class).stream().map(c -> c.getType().asString()).toList();
                if (groups.isEmpty() && !annotation.isMarkerAnnotationExpr()) continue;
                String owner = method.getParentNode().orElse(null) instanceof TypeDeclaration<?> parent
                        ? parent.getNameAsString() + "." : "";
                String detail = "入口 " + owner + method.getNameAsString() + " 形参声明 @Validated 校验组 "
                        + (groups.isEmpty() ? "Default" : String.join(",", groups)) + "，核对该入口的字段约束及校验是否生效";
                if (detail.length() > 160) continue;
                try {
                    var type = parameter.getType().resolve();
                    if (!type.isReferenceType()) continue;
                    String symbol = type.asReferenceType().getQualifiedName();
                    var target = index.definition(symbol);
                    if (target == null || !(target.node() instanceof TypeDeclaration<?> dto)) continue;
                    output.add(file.evidence(annotation, Kind.VALIDATION_GROUPS, symbol, caller, Reason.NONE, detail));
                    output.add(target.file().evidence(dto.getName(), Kind.VALIDATION_GROUPS, symbol, caller,
                            Reason.NONE, detail));
                    if (!target.file().path().equals(file.path())) {
                        links.add(new CodeAnalysis.Link(file.path(), target.file().path(), CodeAnalysis.Relation.CALL));
                    }
                } catch (RuntimeException | StackOverflowError unresolved) {
                    // 参数无法解析时不按不带包名的 DTO 去推断关联。
                }
            }
        }
    }

    private static boolean springValidated(AnnotationExpr annotation) {
        String name = annotation.getNameAsString();
        if (name.equals(PACKAGE + ".Validated")) return true;
        if (!name.equals("Validated")) return false;
        var unit = annotation.findCompilationUnit().orElseThrow();
        if (unit.findFirst(TypeDeclaration.class, t -> t.getNameAsString().equals(name)).isPresent()) return false;
        var imports = unit.getImports();
        var explicit = imports.stream().filter(i -> !i.isAsterisk() && i.getName().getIdentifier().equals(name)).findFirst();
        if (explicit.isPresent()) return explicit.get().getNameAsString().equals(PACKAGE + ".Validated");
        return imports.stream().anyMatch(i -> !i.isStatic() && i.isAsterisk() && i.getNameAsString().equals(PACKAGE));
    }
}
