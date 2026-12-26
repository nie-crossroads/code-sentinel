package io.github.codesentinel.core.port;

import io.github.codesentinel.core.model.CodeEvidence;
import io.github.codesentinel.core.model.ReviewSnapshot.Side;

import java.util.List;
import java.util.Optional;

/** 查询使用完整签名和变更侧，绝不以短方法名推断目标。 */
public interface SymbolIndex {
    Optional<CodeEvidence> findDefinition(String signature, Side side);
    List<CodeEvidence> findReferences(String signature, Side side);
    List<CodeEvidence> findImplementations(String signature, Side side);
}
