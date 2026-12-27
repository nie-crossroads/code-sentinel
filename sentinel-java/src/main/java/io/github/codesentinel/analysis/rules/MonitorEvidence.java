package io.github.codesentinel.analysis.rules;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.util.*;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 同一接收者内的一层私有调用。锁的身份来自实例字段声明，不能按形参名比较。 */
public final class MonitorEvidence {
    private static final String UNKNOWN = "?";
    private static final Set<String> WRITES = Set.of("add", "addAll", "set", "put", "putAll", "remove", "clear", "offer", "poll");
    private static final Set<String> READS = Set.of("get", "size", "contains", "isEmpty", "peek", "toArray");
    private enum Access { READ, WRITE, UNKNOWN }
    private record Path(Node entry, Node site, Access access, List<String> order) {
        boolean resolved() { return access != Access.UNKNOWN && !order.contains(UNKNOWN); }
    }

    private final SnapshotSymbols symbols;
    private final String owner;
    private final Set<String> fields = new HashSet<>();
    private final Set<String> stable = new HashSet<>();
    private final Set<String> primitives = new HashSet<>();
    private final Map<String, List<Path>> paths = new TreeMap<>();

    private MonitorEvidence(SnapshotSymbols symbols, String owner) {
        this.symbols = symbols;
        this.owner = owner;
    }

    public static void collect(SourceUnit file, SnapshotSymbols symbols, List<CodeEvidence> out) {
        if (file.tree().findFirst(SynchronizedStmt.class).isEmpty()) return;
        for (var type : file.tree().getTypes()) {
            if (!(type instanceof ClassOrInterfaceDeclaration cls) || cls.isInterface() || symbols.name(type) == null) continue;
            new MonitorEvidence(symbols, symbols.name(type)).scan(file, cls, out);
        }
    }

    private void scan(SourceUnit file, ClassOrInterfaceDeclaration type, List<CodeEvidence> out) {
        for (var field : type.getFields()) {
            if (field.isStatic()) continue;
            for (var variable : field.getVariables()) {
                String name = variable.getNameAsString();
                if (field.isPrivate()) fields.add(name);
                if (variable.getType().isPrimitiveType()) primitives.add(name);
                else if (field.isFinal()) stable.add(name);
            }
        }
        if (fields.isEmpty()) return;
        var calls = type.findAll(MethodCallExpr.class);
        if (calls.size() > 128 || type.getMethods().size() > 64) return;
        int count = 0;
        for (var method : type.getMethods()) {
            if (method.isStatic()) continue;
            for (var expr : method.findAll(Expression.class)) {
                String field = field(expr);
                if (field == null || !fields.contains(field)) continue;
                if (++count > 128) return;
                Node site = expr.getParentNode().orElseThrow();
                Access access = access(expr, site, field);
                var group = paths.computeIfAbsent(field, ignored -> new ArrayList<>());
                if (access == Access.UNKNOWN || symbols.name(method) == null) {
                    group.add(new Path(site, site, access, List.of(UNKNOWN)));
                    continue;
                }
                if (method.isPrivate()) {
                    expand(method, site, access, calls, group);
                    if (type.findFirst(MethodReferenceExpr.class, r -> r.getIdentifier().equals(method.getNameAsString()))
                            .isPresent()) group.add(new Path(site, site, access, List.of(UNKNOWN)));
                } else group.add(new Path(site, site, access, locks(site, method, Map.of())));
                if (group.size() > 32) return; // 不能以截断路径证明共同持锁。
            }
        }
        paths.forEach((field, group) -> emit(file, field, group, out));
    }

    private Access access(Expression expr, Node site, String field) {
        if (site instanceof AssignExpr a && a.getTarget() == expr) return Access.WRITE;
        if (primitives.contains(field)) {
            if (site instanceof UnaryExpr u && (u.getOperator().asString().equals("++")
                    || u.getOperator().asString().equals("--"))) return Access.WRITE;
            if (site instanceof ReturnStmt) return Access.READ;
        }
        if (site instanceof MethodCallExpr call) {
            var target = symbols.resolve(call);
            if (target.isEmpty() || !target.get().declaringType().getQualifiedName().startsWith("java.util."))
                return Access.UNKNOWN;
            String name = call.getNameAsString();
            if (call.getScope().orElse(null) == expr) {
                if (WRITES.contains(name)) return Access.WRITE;
                if (READS.contains(name)) return Access.READ;
            } else if (name.equals("copyOf") && call.getArguments().size() == 1) return Access.READ;
        }
        return Access.UNKNOWN;
    }

    private void expand(MethodDeclaration method, Node site, Access access, List<MethodCallExpr> calls, List<Path> group) {
        int start = group.size();
        for (var call : calls) {
            if (!call.getName().equals(method.getName())) continue;
            var resolved = symbols.resolve(call);
            if (resolved.isPresent() && !resolved.get().getQualifiedSignature().equals(symbols.name(method))) continue;
            var decl = symbols.definition(symbols.enclosingMethod(call));
            if (resolved.isEmpty() || decl == null || !(decl.node() instanceof MethodDeclaration outer)
                    || outer.isStatic() || outer == method
                    || outer.getParentNode().orElse(null) != method.getParentNode().orElse(null)
                    || call.getScope().filter(e -> !self(e)).isPresent()
                    || method.getParameters().size() != call.getArguments().size()) {
                group.add(new Path(call, site, access, List.of(UNKNOWN)));
                continue;
            }
            var bindings = new HashMap<String, String>();
            for (int i = 0; i < method.getParameters().size(); ++i) {
                var p = method.getParameter(i);
                String name = p.getNameAsString();
                if (!p.isVarArgs() && method.findFirst(AssignExpr.class, a -> a.getTarget().findFirst(NameExpr.class,
                        n -> n.getNameAsString().equals(name)).isPresent()).isEmpty())
                    bindings.put(name, monitor(call.getArgument(i), Map.of()));
            }
            var order = locks(call, outer, Map.of());
            order.addAll(locks(site, method, bindings));
            group.add(new Path(call, site, access, order));
        }
        if (group.size() == start) group.add(new Path(site, site, access, locks(site, method, Map.of())));
    }

    private static boolean self(Expression e) {
        return e instanceof ThisExpr t && t.getTypeName().isEmpty();
    }

    private String field(Expression e) {
        try {
            var resolved = switch (e) {
                case NameExpr n when fields.contains(n.getNameAsString()) || stable.contains(n.getNameAsString()) -> n.resolve();
                case FieldAccessExpr f when self(f.getScope()) -> f.resolve();
                default -> null;
            };
            return resolved != null && resolved.isField() && resolved.asField().declaringType().getQualifiedName().equals(owner)
                    ? resolved.getName() : null;
        } catch (RuntimeException | StackOverflowError unresolved) {
            return null;
        }
    }

    private String monitor(Expression expr, Map<String, String> bindings) {
        if (self(expr)) return "this";
        if (expr instanceof NameExpr n && bindings.containsKey(n.getNameAsString())) {
            try {
                return n.resolve().isParameter() ? bindings.get(n.getNameAsString()) : UNKNOWN;
            } catch (RuntimeException | StackOverflowError unresolved) {
                return UNKNOWN;
            }
        }
        var field = field(expr);
        return stable.contains(field) ? "this." + field : UNKNOWN;
    }

    private List<String> locks(Node site, MethodDeclaration method, Map<String, String> bindings) {
        var order = new ArrayList<String>();
        for (Node node = site; node != method; node = node.getParentNode().orElseThrow()) {
            if (node instanceof LambdaExpr || node instanceof CallableDeclaration<?> || node instanceof TypeDeclaration<?>) {
                order.clear();
                order.add(UNKNOWN);
                return order;
            }
            if (node.getParentNode().orElse(null) instanceof SynchronizedStmt block && block.getBody() == node)
                order.add(monitor(block.getExpression(), bindings));
        }
        if (method.isSynchronized()) order.add("this");
        Collections.reverse(order);
        return order;
    }

    private static boolean reversed(List<Path> group) {
        // 重入同一监视器不会等待自己。只比较每条路径中首次获取的顺序。
        var edges = new HashSet<List<String>>();
        for (var path : group) {
            if (!path.resolved()) continue;
            var held = new LinkedHashSet<String>();
            for (String lock : path.order) {
                if (held.contains(lock)) continue;
                for (String previous : held) {
                    if (edges.contains(List.of(lock, previous))) return true;
                    edges.add(List.of(previous, lock));
                }
                held.add(lock);
            }
        }
        return false;
    }

    private void emit(SourceUnit file, String field, List<Path> group, List<CodeEvidence> out) {
        if (group.size() < 2 || group.stream().noneMatch(p -> p.access == Access.WRITE)
                || group.stream().noneMatch(p -> p.access != Access.UNKNOWN && !p.order.isEmpty())) return;
        var common = new TreeSet<>(group.getFirst().order);
        for (var path : group) common.retainAll(path.order);
        boolean complete = group.stream().allMatch(Path::resolved);
        String summary = !complete ? "存在未知访问或锁，不能推断整体互斥"
                : common.isEmpty() ? "未证实共同锁，另查其他保护"
                : "这些路径的共同锁为 " + common + "，同实例访问持有任一共同锁即互斥，无需持有全部锁";
        String order = reversed(group) ? "有反向获取，须另查对象是否不同且能并发形成死锁" :
                "已解析路径未见反向获取，不能据此排除其他路径";
        for (var path : group) {
            String mode = switch (path.access) {
                case WRITE -> "写";
                case READ -> "读";
                default -> "未知访问";
            };
            String detail = "入口行 " + path.entry.getBegin().orElseThrow().line + "，" + mode + " this." + field
                    + " 于第 " + path.site.getBegin().orElseThrow().line + " 行，持锁顺序（外到内）"
                    + path.order + "。" + summary + "。" + order + "。";
            var reason = path.resolved() ? Reason.NONE : Reason.DYNAMIC;
            var entry = file.evidence(path.entry, Kind.MONITOR_ACCESS, owner + "." + field,
                    symbols.enclosingMethod(path.entry), reason, detail);
            // 仅助手中的访问点变化时，仍以新侧变更行提供证据。
            if (!entry.changed() && path.entry != path.site) {
                var site = file.evidence(path.site, Kind.MONITOR_ACCESS, owner + "." + field,
                        symbols.enclosingMethod(path.site), reason, detail);
                if (site.changed()) entry = site;
            }
            out.add(entry);
        }
    }
}
