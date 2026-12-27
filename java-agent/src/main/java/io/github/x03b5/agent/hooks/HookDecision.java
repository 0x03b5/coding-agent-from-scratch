package io.github.x03b5.agent.hooks;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/**
 * {@link BeforeToolHook} 的决策结果：放行、修改参数后放行，或直接拦截。
 */
public sealed interface HookDecision permits HookDecision.Allow, HookDecision.Block {

    record Allow(JsonNode modifiedInput) implements HookDecision {
        public boolean hasModifiedInput() {
            return modifiedInput != null;
        }
    }

    record Block(String reason) implements HookDecision {
        public Block {
            reason = (reason == null || reason.isBlank()) ? "被 Hook 策略拦截" : reason.trim();
        }
    }

    static HookDecision allow() {
        return new Allow(null);
    }

    static HookDecision allowWithInput(JsonNode modifiedInput) {
        Objects.requireNonNull(modifiedInput, "modifiedInput 不能为空");
        return new Allow(modifiedInput);
    }

    static HookDecision block(String reason) {
        return new Block(reason);
    }

    default boolean isBlocked() {
        return this instanceof Block;
    }
}
