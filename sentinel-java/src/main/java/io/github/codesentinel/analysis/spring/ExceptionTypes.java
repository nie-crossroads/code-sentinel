package io.github.codesentinel.analysis.spring;

import com.github.javaparser.JavaToken;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.TypeParameter;
import io.github.codesentinel.analysis.parser.SourceUnit;
import io.github.codesentinel.analysis.symbol.SnapshotSymbols;
import io.github.codesentinel.core.model.CodeEvidence;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.github.codesentinel.core.model.CodeEvidence.*;

/** 解析的是异常类的继承关系。注释、throws 和方法中的 throw 均不能证明调用时一定抛出。 */
final class ExceptionTypes {
    private static final int MAX_TYPES = 4;
    private static final Pattern WORD = Pattern.compile("(?<![.\\p{javaJavaIdentifierPart}])"
            + "[\\p{javaJavaIdentifierPart}]++(?:\\.[\\p{javaJavaIdentifierPart}]++)*+");
    // 不按输入加载类，也不按 Exception 后缀猜测异常种类。
    private static final Map<String, Class<? extends Throwable>> KNOWN = List.<Class<? extends Throwable>>of(
            IllegalStateException.class, IllegalArgumentException.class, RuntimeException.class, Exception.class,
            NullPointerException.class, ArithmeticException.class, NumberFormatException.class, SecurityException.class,
            IndexOutOfBoundsException.class, UnsupportedOperationException.class, ClassCastException.class,
            NoSuchElementException.class, ConcurrentModificationException.class, InterruptedException.class,
            ExecutionException.class, TimeoutException.class, CompletionException.class, CancellationException.class,
            IOException.class, UncheckedIOException.class, FileNotFoundException.class, EOFException.class,
            java.sql.SQLException.class, Error.class, AssertionError.class
    ).stream().collect(Collectors.toUnmodifiableMap(Class::getSimpleName, c -> c));

    private ExceptionTypes() {}

    private record Fact(String origin, List<String> hierarchy, boolean comment) {}

    static void inspect(SourceUnit file, MethodCallExpr call, MethodDeclaration callee, AnnotationExpr entry,
                        String caller, List<CodeEvidence> output, SnapshotSymbols index) {
        var unit = callee.findCompilationUnit().orElse(null);
        if (unit == null || unit.getImports().size() > 128 || callee.getThrownExceptions().size() > 16) return;
        var facts = new LinkedHashMap<String, Fact>();
        callee.getBody().ifPresent(body -> body.stream().limit(512).filter(ThrowStmt.class::isInstance)
                .map(ThrowStmt.class::cast).filter(t -> CheckedRollback.directCall(t, callee)).limit(8)
                .forEach(t -> {
                    if (t.getExpression() instanceof ObjectCreationExpr creation && creation.getAnonymousClassBody().isEmpty())
                        addSource(creation.getType(), "被调方法的 throw new", facts);
                }));
        for (var type : callee.getThrownExceptions()) {
            if (type instanceof ClassOrInterfaceType declared) addSource(declared, "被调方法的 throws", facts);
        }
        addComments(callee, facts);
        for (var fact : facts.values()) {
            var hierarchy = fact.hierarchy();
            String type = hierarchy.getFirst();
            if (!valid(hierarchy, index) || type.startsWith("java.") && shadowed(unit, type, index, fact.comment())) continue;
            boolean runtime = hierarchy.contains("java.lang.RuntimeException");
            boolean error = hierarchy.contains("java.lang.Error");
            String relation = runtime ? "属于 RuntimeException 体系，是运行时异常，非受检异常"
                    : error ? "属于 Error 体系，非受检异常" : "是受检异常，不属于 RuntimeException 或 Error";
            String detail = fact.origin() + "提及 " + type + "，" + relation
                    + "。只核实类型，未证实实际抛出。若该精确类型原样越过 Spring 代理事务入口且无全局定制，"
                    + effect(entry, hierarchy, runtime || error) + "。";
            output.add(file.evidence(call, runtime || error ? Kind.UNCHECKED_TYPE : Kind.CHECKED_TYPE,
                    type, caller, Reason.NONE, detail));
        }
    }

    static boolean valid(List<String> hierarchy, SnapshotSymbols index) {
        // 工作区伪造的 java.* 类型、重名父类及不在快照中的第三方类型均不参与推断。
        for (String name : hierarchy) {
            if (name.length() > 200 || index.ambiguous(name)) return false;
            boolean inSnapshot = index.definition(name) != null;
            if (name.startsWith("java.") ? inSnapshot : !inSnapshot && !name.startsWith("javax.")) return false;
        }
        return true;
    }

    private static String effect(AnnotationExpr entry, List<String> hierarchy, boolean unchecked) {
        try {
            var rule = CheckedRollback.rule(entry, hierarchy);
            if (rule == CheckedRollback.Rule.DEFAULT && unchecked) return "默认回滚，先前同事务写入会撤销";
            return rule.description;
        } catch (RuntimeException | StackOverflowError unresolved) {
            return CheckedRollback.Rule.UNKNOWN.description;
        }
    }

    private static void addSource(ClassOrInterfaceType source, String origin, Map<String, Fact> facts) {
        if (facts.size() >= MAX_TYPES) return;
        try {
            var hierarchy = CheckedRollback.hierarchy(source);
            facts.putIfAbsent(hierarchy.getFirst(), new Fact(origin, hierarchy, false));
        } catch (RuntimeException | StackOverflowError unresolved) {
            // 无法解析的源码类型不能仅凭简名定性。
        }
    }

    // JavaParser 关闭了注释归属。仅读取紧贴声明的独立注释，空行和上个成员的行尾注释均截断。
    private static void addComments(MethodDeclaration method, Map<String, Fact> facts) {
        if (method.getTokenRange().isEmpty()) return;
        JavaToken token = previous(method.getTokenRange().get().getBegin());
        int lines = 0, chars = 0;
        while (token != null && lines < 8 && facts.size() < MAX_TYPES) {
            if (token.getCategory().isEndOfLine()) token = previous(token);
            if (token == null || !token.getCategory().isComment()) break;
            String comment = token.getText();
            chars += comment.length();
            if (chars > 1024) break;
            lines += (int) comment.lines().count();
            token = previous(token);
            if (lines > 8 || token != null && !token.getCategory().isEndOfLine()) break;
            var words = WORD.matcher(comment);
            while (words.find() && facts.size() < MAX_TYPES) {
                String name = words.group();
                var type = KNOWN.get(name.substring(name.lastIndexOf('.') + 1));
                if (type == null || !name.equals(type.getName()) && !name.equals(type.getSimpleName())) continue;
                var chain = new ArrayList<String>();
                for (Class<?> c = type; c != Object.class; c = c.getSuperclass()) chain.add(c.getName());
                facts.putIfAbsent(type.getName(), new Fact("被调声明前的不可信注释", chain, true));
            }
        }
    }

    private static JavaToken previous(JavaToken token) {
        for (int i = 0; i <= 128; i++) {
            token = token.getPreviousToken().orElse(null);
            if (token == null || !token.getCategory().isWhitespaceButNotEndOfLine()) return token;
        }
        return null;
    }

    static boolean shadowed(CompilationUnit unit, String type, SnapshotSymbols index, boolean comment) {
        String name = type.substring(type.lastIndexOf('.') + 1);
        String local = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("") + name;
        if (index.ambiguous(local) || index.definition(local) != null
                || unit.findFirst(TypeDeclaration.class, t -> t.getNameAsString().equals(name)).isPresent()
                || unit.findFirst(TypeParameter.class, p -> p.getNameAsString().equals(name)).isPresent()) return true;
        boolean explicit = false, wildcard = false;
        for (var item : unit.getImports()) {
            String imported = item.getNameAsString();
            if (item.isAsterisk()) {
                String other = imported + "." + name;
                if (index.definition(other) != null || index.ambiguous(other)) return true;
                if (item.isStatic() || !imported.startsWith("java.")) wildcard = true;
            } else if (item.getName().getIdentifier().equals(name)) {
                if (!type.equals(imported)) return true;
                explicit = true;
            }
        }
        return comment && wildcard && !explicit;
    }
}
