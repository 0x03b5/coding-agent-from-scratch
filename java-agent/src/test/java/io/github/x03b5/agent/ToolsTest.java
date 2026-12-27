package io.github.x03b5.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.x03b5.agent.tools.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 覆盖第三阶段 6 个内置工具的功能、边界条件与工作目录沙箱隔离。 */
class ToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void defaultToolsCreatesAllSixToolsWithExpectedRiskLevels(@TempDir Path tempDir) throws Exception {
        List<AgentTool> tools = DefaultTools.create(tempDir);
        assertEquals(
                List.of("runtime_version", "list_files", "read_file", "write_file", "edit_file", "shell"),
                tools.stream().map(AgentTool::name).toList());
        assertEquals(ToolRisk.READ_ONLY, tools.get(0).risk());
        assertEquals(ToolRisk.READ_ONLY, tools.get(1).risk());
        assertEquals(ToolRisk.READ_ONLY, tools.get(2).risk());
        assertEquals(ToolRisk.WRITE, tools.get(3).risk());
        assertEquals(ToolRisk.WRITE, tools.get(4).risk());
        assertEquals(ToolRisk.EXEC, tools.get(5).risk());
    }

    @Test
    void runtimeVersionReturnsCurrentJvmAndRejectsExtraArgs() {
        var tool = new RuntimeVersionTool();
        assertEquals(Runtime.version().toString(), tool.execute(JSON.createObjectNode()));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(JSON.createObjectNode().put("extra", 1)));
    }

    @Test
    void listFilesSortsAppendsSlashForDirsHidesDotfilesAndCapsAt50(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("b.txt"), "b");
        Files.writeString(tempDir.resolve("a.txt"), "a");
        Files.writeString(tempDir.resolve(".hidden"), "secret");
        Files.createDirectories(tempDir.resolve("sub"));
        Files.createDirectories(tempDir.resolve(".git"));

        var listTool = new ListFilesTool(new Workspace(tempDir));
        String listing = listTool.execute(JSON.createObjectNode());
        assertEquals("a.txt\nb.txt\nsub/", listing);

        // 子目录列表
        Files.writeString(tempDir.resolve("sub/inner.txt"), "x");
        assertEquals("inner.txt", listTool.execute(JSON.createObjectNode().put("path", "sub")));

        // 超过 50 项时截断并按字典序取前 50 项
        Path manyDir = Files.createDirectories(tempDir.resolve("many"));
        for (int i = 1; i <= 55; i++) {
            Files.writeString(manyDir.resolve(String.format("file-%02d.txt", i)), "x");
        }
        String capped = listTool.execute(JSON.createObjectNode().put("path", "many"));
        assertTrue(capped.contains("file-01.txt"));
        assertTrue(capped.contains("file-50.txt"));
        assertFalse(capped.contains("file-51.txt"));
        assertTrue(capped.contains("55"));
    }

    @Test
    void readFileSupportsLineNumbersOffsetLimitAnd16KbTruncation(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("sample.txt"), "alpha\nbeta\ngamma\ndelta\n", StandardCharsets.UTF_8);
        var readTool = new ReadFileTool(new Workspace(tempDir));

        assertEquals("1: alpha\n2: beta\n3: gamma\n4: delta",
                readTool.execute(JSON.createObjectNode().put("path", "sample.txt")));

        String slice = readTool.execute(JSON.createObjectNode()
                .put("path", "sample.txt").put("offset", 2).put("limit", 2));
        assertTrue(slice.startsWith("2: beta\n3: gamma\n"));
        assertTrue(slice.contains("截断"));

        // 16KB 截断测试（包含中文多字节字符，确保不会出现乱码切分）
        String line = "中文内容-".repeat(20); // ~260 bytes per line
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 120; i++) {
            big.append(line).append('\n');
        }
        Files.writeString(tempDir.resolve("big.txt"), big.toString(), StandardCharsets.UTF_8);
        String bigOut = readTool.execute(JSON.createObjectNode().put("path", "big.txt"));
        assertTrue(bigOut.contains("截断"));
        assertTrue(bigOut.getBytes(StandardCharsets.UTF_8).length < 18 * 1024);
        assertFalse(bigOut.contains("\uFFFD"));

        assertThrows(IllegalArgumentException.class,
                () -> readTool.execute(JSON.createObjectNode().put("path", "sample.txt").put("offset", 0)));
        assertThrows(IllegalArgumentException.class,
                () -> readTool.execute(JSON.createObjectNode().put("path", "missing.txt")));
    }

    @Test
    void writeFileCreatesParentDirsAndReturnsSummary(@TempDir Path tempDir) throws Exception {
        var workspace = new Workspace(tempDir);
        var writeTool = new WriteFileTool(workspace);

        String summary = writeTool.execute(JSON.createObjectNode()
                .put("path", "nested/dir/hello.txt")
                .put("content", "第一行\n第二行"));
        assertTrue(summary.contains("nested/dir/hello.txt"));
        assertTrue(summary.contains("字节"));
        assertTrue(summary.contains("2 行"));
        assertEquals("第一行\n第二行", Files.readString(tempDir.resolve("nested/dir/hello.txt"), StandardCharsets.UTF_8));
    }

    @Test
    void editFileReplacesUniqueMatchAndRejectsZeroOrMultipleMatches(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("code.txt");
        Files.writeString(file, "foo = 1\nbar = 2\nfoo = 3\n", StandardCharsets.UTF_8);
        var editTool = new EditFileTool(new Workspace(tempDir));

        // 0 匹配报错
        assertThrows(IllegalArgumentException.class, () -> editTool.execute(JSON.createObjectNode()
                .put("path", "code.txt").put("old_text", "not-found").put("new_text", "x")));

        // 多重匹配报错
        IllegalArgumentException multi = assertThrows(IllegalArgumentException.class,
                () -> editTool.execute(JSON.createObjectNode()
                        .put("path", "code.txt").put("old_text", "foo").put("new_text", "baz")));
        assertTrue(multi.getMessage().contains("2"));

        // 空 old_text 报错
        assertThrows(IllegalArgumentException.class, () -> editTool.execute(JSON.createObjectNode()
                .put("path", "code.txt").put("old_text", "").put("new_text", "x")));

        // 唯一匹配成功
        String result = editTool.execute(JSON.createObjectNode()
                .put("path", "code.txt").put("old_text", "bar = 2").put("new_text", "bar = 42"));
        assertTrue(result.contains("code.txt"));
        assertEquals("foo = 1\nbar = 42\nfoo = 3\n", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void shellCapturesCombinedOutputExitCodeTruncationAndTimeout(@TempDir Path tempDir) throws Exception {
        var workspace = new Workspace(tempDir);
        var shellTool = new ShellTool(workspace);

        // 正常执行 + 工作目录验证 + stdout/stderr 合并捕获
        String ok = shellTool.execute(JSON.createObjectNode()
                .put("command", "pwd && echo out-line && echo err-line >&2"));
        assertTrue(ok.startsWith("exit_code: 0\n"), ok);
        assertTrue(ok.contains(workspace.root().toString()), ok);
        assertTrue(ok.contains("out-line"), ok);
        assertTrue(ok.contains("err-line"), ok);

        // 非零退出码
        String nonZero = shellTool.execute(JSON.createObjectNode().put("command", "echo boom && exit 7"));
        assertTrue(nonZero.startsWith("exit_code: 7\n"), nonZero);
        assertTrue(nonZero.contains("boom"), nonZero);

        // 输出超过 8KB 截断
        String big = shellTool.execute(JSON.createObjectNode()
                .put("command", "head -c 20000 /dev/zero | tr '\\0' 'A'"));
        assertTrue(big.startsWith("exit_code: 0\n"), big);
        assertTrue(big.contains("8KB"), big);
        assertTrue(big.getBytes(StandardCharsets.UTF_8).length < 9 * 1024);

        // 超时强杀
        long start = System.nanoTime();
        String timedOut = shellTool.execute(JSON.createObjectNode()
                .put("command", "echo before-sleep && sleep 10")
                .put("timeout_seconds", 1));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(timedOut.contains("超时"), timedOut);
        assertTrue(elapsedMs < 6000, "超时命令应被快速强杀，实际耗时 " + elapsedMs + "ms");
    }

    @Test
    void workspaceBlocksTraversalAbsolutePathsAndSymlinkEscapes(@TempDir Path sandboxParent) throws Exception {
        Path wsDir = Files.createDirectories(sandboxParent.resolve("workspace"));
        Path outsideDir = Files.createDirectories(sandboxParent.resolve("outside"));
        Path outsideFile = outsideDir.resolve("secret.txt");
        Files.writeString(outsideFile, "TOP_SECRET", StandardCharsets.UTF_8);

        Files.writeString(wsDir.resolve("inside.txt"), "safe", StandardCharsets.UTF_8);
        Files.createSymbolicLink(wsDir.resolve("link-inside.txt"), wsDir.resolve("inside.txt"));
        Files.createSymbolicLink(wsDir.resolve("link-outside-file.txt"), outsideFile);
        Files.createSymbolicLink(wsDir.resolve("link-outside-dir"), outsideDir);
        Files.createSymbolicLink(wsDir.resolve("dangling-outside.txt"), outsideDir.resolve("new-escaped.txt"));

        var workspace = new Workspace(wsDir);
        var readTool = new ReadFileTool(workspace);
        var writeTool = new WriteFileTool(workspace);
        var editTool = new EditFileTool(workspace);
        var listTool = new ListFilesTool(workspace);

        // 工作目录内的符号链接允许访问
        assertEquals("1: safe", readTool.execute(JSON.createObjectNode().put("path", "link-inside.txt")));

        // .. 路径穿越被拒绝
        assertThrows(IllegalArgumentException.class,
                () -> readTool.execute(JSON.createObjectNode().put("path", "../outside/secret.txt")));
        assertThrows(IllegalArgumentException.class,
                () -> writeTool.execute(JSON.createObjectNode().put("path", "../outside/pwn.txt").put("content", "x")));
        assertThrows(IllegalArgumentException.class,
                () -> listTool.execute(JSON.createObjectNode().put("path", "../outside")));

        // 绝对路径逃逸被拒绝
        assertThrows(IllegalArgumentException.class,
                () -> readTool.execute(JSON.createObjectNode().put("path", outsideFile.toString())));

        // 指向目录外文件的符号链接被拒绝
        assertThrows(IllegalArgumentException.class,
                () -> readTool.execute(JSON.createObjectNode().put("path", "link-outside-file.txt")));
        assertThrows(IllegalArgumentException.class,
                () -> editTool.execute(JSON.createObjectNode()
                        .put("path", "link-outside-file.txt").put("old_text", "TOP").put("new_text", "LOW")));

        // 指向目录外目录的符号链接（包括在其中新建嵌套文件）被拒绝
        assertThrows(IllegalArgumentException.class,
                () -> listTool.execute(JSON.createObjectNode().put("path", "link-outside-dir")));
        assertThrows(IllegalArgumentException.class,
                () -> writeTool.execute(JSON.createObjectNode()
                        .put("path", "link-outside-dir/sub/pwn.txt").put("content", "x")));

        // 悬空符号链接指向目录外也被拒绝
        assertThrows(IllegalArgumentException.class,
                () -> writeTool.execute(JSON.createObjectNode()
                        .put("path", "dangling-outside.txt").put("content", "x")));

        // 确认外部目录没有任何文件被篡改或新建
        assertEquals("TOP_SECRET", Files.readString(outsideFile, StandardCharsets.UTF_8));
        assertFalse(Files.exists(outsideDir.resolve("pwn.txt")));
        assertFalse(Files.exists(outsideDir.resolve("sub/pwn.txt")));
        assertFalse(Files.exists(outsideDir.resolve("new-escaped.txt")));
    }
}
