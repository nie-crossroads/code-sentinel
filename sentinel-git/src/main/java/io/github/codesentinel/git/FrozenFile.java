package io.github.codesentinel.git;

import io.github.codesentinel.core.model.ReviewSnapshot.Selection;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 未纳入的条目仅保留版本和原因，不保留正文。 */
record FrozenFile(String version, String text, Selection selection, String reason) {
    static FrozenFile skip(String version, String reason) {
        return new FrozenFile(version, null, Selection.SKIPPED, reason);
    }

    static FrozenFile fail(String reason) {
        return new FrozenFile("failed", null, Selection.FAILED, reason);
    }

    static FrozenFile decode(byte[] bytes) {
        String version = HexFormat.of().formatHex(digest().digest(bytes));
        for (byte value : bytes) {
            if (value == 0) return skip(version, "二进制内容");
        }
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            return new FrozenFile(version, text, Selection.INCLUDED, null);
        } catch (CharacterCodingException e) {
            return fail("源文件不是有效的 UTF-8");
        }
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    FrozenFile withMode(String mode) {
        return new FrozenFile(mode + ":" + version, text, selection, reason);
    }

    FrozenFile withGitIdentity(String mode, String oid) {
        if (selection == Selection.FAILED) {
            return new FrozenFile(mode + ":" + oid, null, selection, reason);
        }
        return withMode(mode);
    }

    String mode() {
        return version.substring(0, version.indexOf(':'));
    }

    static final class Budget {
        private long remaining;

        Budget() { this(32L * 1024 * 1024); }
        Budget(long remaining) { this.remaining = remaining; }

        FrozenFile reserve(long size) {
            if (size < 0 || size > 1024 * 1024) return fail("源文件超过 1 MiB 上限");
            if (size > remaining) return fail("快照超过 32 MiB 上限");
            remaining -= size;
            return null;
        }
    }
}
