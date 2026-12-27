package io.github.x03b5.agent;

import io.github.x03b5.agent.tools.DefaultTools;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "splash", matches = "true")
class SplashTest {
    @ParameterizedTest
    @ValueSource(strings = {"chat", "responses", "anthropic"})
    void realSession(String protocol) throws Exception {
        AgentContext.LocalConfig config = AgentContext.resolveLocalConfig(null, null, System.getenv());
        LlmClient client = AgentContext.localClient(
                protocol, config, SdkSupport.DEFAULT_TIMEOUT, SdkSupport.DEFAULT_MAX_RETRIES);
        var agent = new Agent(client, DefaultTools.create(Path.of(".")));
        var chunks = new ArrayList<String>();
        var first = agent.send("记住项目代号 MANGO-725。只回复：已记住项目代号。", chunks::add);
        assertEquals(answer(first), String.join("", chunks));
        assertTrue(chunks.size() > 1, "应收到多个增量");
        IO.println(protocol + " 首轮文本分片数 " + chunks.size());

        chunks.clear();
        var second = agent.send("上轮的项目代号是什么？务必调用 runtime_version 工具查询 Java 版本，回答代号和完整 Java 版本。", chunks::add);
        assertTrue(second.stream().anyMatch(m -> m instanceof Message.ToolResults t && t.results().stream()
                .anyMatch(r -> !r.error() && r.content().equals(Runtime.version().toString()))));
        assertTrue(answer(second).contains("MANGO-725"), answer(second));
        assertTrue(answer(second).contains(Runtime.version().toString()), answer(second));
        assertTrue(String.join("", chunks).endsWith(answer(second)));
        IO.println(protocol + " 多轮 + 工具：" + answer(second));

        var third = agent.send("请再次调用 runtime_version 工具验证 Java 版本，同时重复最初的项目代号。");
        assertTrue(third.subList(second.size(), third.size()).stream().anyMatch(m -> m instanceof Message.ToolResults t
                && t.results().stream().anyMatch(r -> !r.error() && r.content().equals(Runtime.version().toString()))));
        assertTrue(answer(third).contains("MANGO-725"), answer(third));
    }

    private static String answer(List<Message> history) {
        return ((Message.AssistantMessage) history.get(history.size() - 1)).message();
    }
}
