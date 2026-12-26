package io.github.codesentinel.analysis.symbol;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.MemoryTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import io.github.codesentinel.analysis.parser.SourceUnit;

import java.util.*;

/** 每一侧单独建表。仅使用快照 AST 和 JDK 类型，不加载工作区文件、依赖或注解处理器。 */
public final class SnapshotSymbols {
    public record Decl(SourceUnit file, Node node) {}
    private final Map<String, Decl> declarations = new HashMap<>();
    private final Set<String> ambiguous = new HashSet<>();
    private final Map<Node, String> names = new IdentityHashMap<>();

    public SnapshotSymbols(Collection<SourceUnit> files) {
        var memory = new MemoryTypeSolver();
        var resolver = new JavaSymbolSolver(new CombinedTypeSolver(new ReflectionTypeSolver(true), memory));
        for (var file : files) {
            resolver.inject(file.tree());
            for (TypeDeclaration<?> type : file.tree().findAll(TypeDeclaration.class)) {
                String name = type.getFullyQualifiedName().orElse(null);
                if (name != null) register(name, file, type);
            }
        }
        for (var item : declarations.entrySet()) {
            if (!ambiguous.contains(item.getKey())) {
                try {
                    memory.addDeclaration(item.getKey(), resolver.toTypeDeclaration(item.getValue().node()));
                } catch (RuntimeException | StackOverflowError unavailable) {
                    ambiguous.add(item.getKey());
                }
            }
        }
        for (var file : files) {
            for (var callable : file.tree().findAll(CallableDeclaration.class)) {
                if (name(callable.getParentNode().orElse(null)) == null) continue;
                try {
                    String signature = switch (callable) {
                        case MethodDeclaration method -> method.resolve().getQualifiedSignature();
                        case ConstructorDeclaration constructor -> constructor.resolve().getQualifiedSignature();
                        default -> null;
                    };
                    if (signature != null) register(signature, file, callable);
                } catch (RuntimeException | StackOverflowError unresolved) {
                    // 保留 AST 声明与行范围，不用简单名称伪造参数类型。
                }
            }
        }
    }

    private void register(String name, SourceUnit file, Node node) {
        if (declarations.putIfAbsent(name, new Decl(file, node)) != null) ambiguous.add(name);
        names.put(node, name);
    }

    public boolean ambiguous(String symbol) { return ambiguous.contains(symbol); }
    public String name(Node node) {
        String name = names.get(node);
        return ambiguous(name) ? null : name;
    }

    public Decl definition(String symbol) {
        return ambiguous(symbol) ? null : declarations.get(symbol);
    }

    public String enclosingMethod(Node node) {
        for (Node owner = node.getParentNode().orElse(null); owner != null; owner = owner.getParentNode().orElse(null)) {
            if (owner instanceof CallableDeclaration<?>) return name(owner);
            if (owner instanceof TypeDeclaration<?>) return null;
        }
        return null;
    }

    public Optional<ResolvedMethodDeclaration> resolve(MethodCallExpr call) {
        try {
            var result = call.resolve();
            if (ambiguous(result.getQualifiedSignature()) || ambiguous(result.declaringType().getQualifiedName())) {
                return Optional.empty();
            }
            // 缺少实参类型或 null 面对多个重载时，拒绝采用求解器的猜测。
            for (var arg : call.getArguments()) {
                if (arg.isNullLiteralExpr()) {
                    if (result.declaringType().getAllMethods().stream()
                            .filter(m -> m.getName().equals(result.getName())).limit(2).count() > 1) return Optional.empty();
                } else {
                    arg.calculateResolvedType();
                }
            }
            return Optional.of(result);
        } catch (RuntimeException | StackOverflowError unresolved) {
            return Optional.empty();
        }
    }
}
