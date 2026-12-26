package io.github.niecrossroads.codesentinel.core.model;

import java.util.Objects;

public record FileOutcome(String path, Status status, String reason, String groupId, String degradation) {
    public enum Status { REVIEWED, SKIPPED, FAILED }

    public FileOutcome {
        Checks.path(path);
        if (Objects.requireNonNull(status) == Status.REVIEWED) {
            Checks.text(groupId, "已审文件的审查组");
        } else {
            Checks.text(reason, "跳过或失败原因");
        }
    }
}
