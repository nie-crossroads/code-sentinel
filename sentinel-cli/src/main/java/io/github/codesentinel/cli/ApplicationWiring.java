package io.github.codesentinel.cli;

import io.github.codesentinel.agent.OpenAiChatModel;
import io.github.codesentinel.agent.SpringAiGroupReviewer;
import io.github.codesentinel.core.port.GroupReviewer;

import java.net.URI;
import java.time.Duration;

final class ApplicationWiring {
    private ApplicationWiring() {}

    static GroupReviewer cloud(URI base, String model, String key, Duration timeout) {
        return new SpringAiGroupReviewer(new OpenAiChatModel(base, model, key, timeout));
    }
}
