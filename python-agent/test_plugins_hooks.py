import io
import json
from pathlib import Path
import sys
import tempfile
from typing import Any
import unittest
from unittest.mock import patch

from agent import Agent, AuditEvent, Call, Reply, TextCallback, Usage
from client import Client, PROTOCOLS
from events import (
    AgentEvent,
    DEFAULT_EVENT_BUFFER_SIZE,
    EVENT_COMPACTION,
    EVENT_LLM_REQUEST,
    EVENT_LLM_RESPONSE,
    EVENT_TOOL_AFTER,
    EVENT_TOOL_BEFORE,
    EVENT_TURN_END,
    EVENT_TURN_START,
    EventBus,
    format_event_line,
)
from hooks import (
    HookDecision,
    HookRegistry,
    ShellHookRule,
    ToolAfterContext,
    ToolHookContext,
    load_and_register_shell_hooks,
)
from main import build_arg_parser, run_offline_demo
from plugins import (
    AgentPlugin,
    ConsoleTracerPlugin,
    PluginContext,
    PluginManager,
    PluginRecord,
    SafetyGuardPlugin,
    SecretRedactorPlugin,
    register_default_plugins,
)
from tools import ApprovalRequest, DECISION_ALLOW_ONCE, RISK_READ_ONLY, ToolSpec


def _py_cmd(code: str) -> str:
    """构造跨平台安全执行内联 Python 片段的 Shell Hook 命令。"""
    escaped = code.replace('"', '\\"')
    return f'"{sys.executable}" -c "{escaped}"'


class _WordCountPlugin(AgentPlugin):
    """测试用自定义插件：注册新工具 word_count + 前置参数改写 Hook + 后置修饰 Hook + 事件监听。"""

    def __init__(self) -> None:
        super().__init__(name="word-count-demo", description="统计文本词数并记录事件")
        self.observed_events: list[str] = []

    def register(self, ctx: PluginContext) -> None:
        spec = ToolSpec(
            name="word_count",
            description="统计传入文本的单词数。",
            schema={
                "type": "object",
                "required": ["text"],
                "properties": {"text": {"type": "string"}},
                "additionalProperties": False,
            },
            risk=RISK_READ_ONLY,
        )

        def handle(args: dict[str, Any], _workspace_root: Path) -> tuple[str, bool]:
            text = str(args.get("text", ""))
            words = [part for part in text.split() if part]
            return f"words={len(words)}", False

        def before_hook(hook_ctx: ToolHookContext) -> HookDecision:
            if hook_ctx.tool_name == "word_count":
                updated = dict(hook_ctx.args)
                updated["text"] = str(updated.get("text", "")).strip() + " extra"
                return HookDecision.allow(args=updated)
            return HookDecision.allow()

        def after_hook(after_ctx: ToolAfterContext) -> str | None:
            if after_ctx.tool_name == "word_count":
                return f"[plugin] {after_ctx.output}"
            return None

        ctx.register_tool(spec, handle)
        ctx.add_before_tool_hook(before_hook)
        ctx.add_after_tool_hook(after_hook)
        ctx.on_event(lambda ev: self.observed_events.append(ev.event_type))


class Stage5EventsPluginsHooksTests(unittest.TestCase):
    def test_stage5_models_init_repr_eq_and_to_dict(self) -> None:
        ev1 = AgentEvent(EVENT_TURN_START, "2026-12-27T10:00:00Z", "s1", step=0, data={"k": 1})
        ev2 = AgentEvent(EVENT_TURN_START, "2026-12-27T10:00:00Z", "s1", step=0, data={"k": 1})
        self.assertEqual(ev1, ev2)
        self.assertEqual(ev1.to_dict()["event_type"], EVENT_TURN_START)
        self.assertIn("turn_start", repr(ev1))

        before1 = ToolHookContext("s1", 1, "shell", "exec", {"command": "pwd"})
        before2 = ToolHookContext("s1", 1, "shell", "exec", {"command": "pwd"})
        self.assertEqual(before1, before2)
        self.assertIn("shell", repr(before1))

        after1 = ToolAfterContext("s1", 1, "shell", "exec", {"command": "pwd"}, "ok", False, 12)
        after2 = ToolAfterContext("s1", 1, "shell", "exec", {"command": "pwd"}, "ok", False, 12)
        self.assertEqual(after1, after2)
        self.assertIn("duration_ms=12", repr(after1))

        allow = HookDecision.allow({"path": "a.txt"})
        block = HookDecision.block("forbidden")
        self.assertFalse(allow.blocked)
        self.assertEqual(allow.args, {"path": "a.txt"})
        self.assertTrue(block.blocked)
        self.assertEqual(block.reason, "forbidden")
        self.assertNotEqual(allow, block)
        self.assertIn("forbidden", repr(block))

        rule = ShellHookRule("before_tool", "shell", "echo ok", timeout_seconds=3)
        self.assertTrue(rule.matches("shell"))
        self.assertFalse(rule.matches("read_file"))
        self.assertEqual(rule, ShellHookRule("before_tool", "shell", "echo ok", timeout_seconds=3))

        plugin = SafetyGuardPlugin()
        rec = PluginRecord(plugin, tool_names=[], before_hooks=1)
        self.assertEqual(rec, PluginRecord(SafetyGuardPlugin(), tool_names=[], before_hooks=1))
        self.assertIn("safety-guard", repr(rec))

    def test_event_bus_ordering_ring_buffer_unsubscribe_and_error_isolation(self) -> None:
        bus = EventBus()
        seen_a: list[str] = []
        seen_b: list[str] = []

        def buggy_listener(_event: AgentEvent) -> None:
            raise RuntimeError("subscriber crashed!")

        unsub_a = bus.subscribe(lambda ev: seen_a.append(ev.event_type))
        bus.subscribe(buggy_listener)
        bus.subscribe(lambda ev: seen_b.append(ev.event_type))

        step = 0

        def complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            nonlocal step
            step += 1
            if step == 1:
                return Reply(
                    "",
                    [Call("c1", "runtime_version", {})],
                    [{"role": "assistant", "content": "call"}],
                    usage=Usage(10, 5),
                    duration_ms=8,
                )
            return Reply(
                f"ok:{history[-1]['content']}",
                [],
                [{"role": "assistant", "content": "ok"}],
                usage=Usage(12, 6),
                duration_ms=9,
            )

        agent = Agent("chat", complete, session_id="ev-test", event_bus=bus)
        answer = agent.send("查询版本")
        self.assertTrue(answer.startswith("ok:"))

        expected_order = [
            EVENT_TURN_START,
            EVENT_LLM_REQUEST,
            EVENT_LLM_RESPONSE,
            EVENT_TOOL_BEFORE,
            EVENT_TOOL_AFTER,
            EVENT_LLM_REQUEST,
            EVENT_LLM_RESPONSE,
            EVENT_TURN_END,
        ]
        self.assertEqual(seen_a, expected_order)
        self.assertEqual(seen_b, expected_order)

        # 验证取消订阅（且重复调用幂等）
        unsub_a()
        unsub_a()
        bus.emit(EVENT_COMPACTION, session_id="ev-test", step=0, data={"trigger": "manual"})
        self.assertEqual(seen_a, expected_order)
        self.assertEqual(seen_b[-1], EVENT_COMPACTION)

        # 验证环形缓冲只保留最近 50 条
        for idx in range(DEFAULT_EVENT_BUFFER_SIZE + 15):
            bus.emit(EVENT_TURN_START, session_id="ev-test", step=idx)
        all_recent = bus.recent_events(limit=100)
        self.assertEqual(len(all_recent), DEFAULT_EVENT_BUFFER_SIZE)
        self.assertEqual(all_recent[0].step, 15)
        self.assertEqual(all_recent[-1].step, DEFAULT_EVENT_BUFFER_SIZE + 14)
        self.assertEqual(len(bus.recent_events()), 20)

    def test_custom_plugin_tool_in_all_protocols_and_agent_execution(self) -> None:
        bus = EventBus()
        hooks = HookRegistry()
        manager = PluginManager(event_bus=bus, hook_registry=hooks)
        plugin = _WordCountPlugin()
        manager.register(plugin)

        # 验证重复注册插件或冲突工具名都会报错
        with self.assertRaises(ValueError):
            manager.register(_WordCountPlugin())

        # 验证三种协议的 Client.build_params 都包含插件动态注册的自定义工具
        history = [{"role": "user", "content": "hi"}]
        for protocol in PROTOCOLS:
            base = "http://127.0.0.1:18354" if protocol == "anthropic" else "http://127.0.0.1:18354/v1"
            client = Client(
                protocol,
                base,
                "local/qwen4",
                key="local",
                tool_provider=manager.all_tool_specs,
            )
            params = client.build_params(history)
            if protocol == "chat":
                names = {t["function"]["name"] for t in params["tools"]}
            else:
                names = {t["name"] for t in params["tools"]}
            self.assertIn("word_count", names)
            self.assertIn("runtime_version", names)

        # 验证 Agent.send 端到端执行自定义工具 + before_tool 参数改写 + after_tool 输出改写 + 事件通知
        seen_tool_output = ""
        step = 0

        def complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            nonlocal step, seen_tool_output
            step += 1
            if step == 1:
                return Reply(
                    "",
                    [Call("wc-1", "word_count", {"text": "hello world"})],
                    [{"role": "assistant", "content": "count words"}],
                )
            seen_tool_output = str(hist[-1]["content"])
            return Reply(f"结果：{seen_tool_output}", [], [{"role": "assistant", "content": "done"}])

        agent = Agent("chat", complete, plugin_manager=manager)
        result = agent.send("统计词数")
        # before_hook 追加了 " extra" -> 3 个词；after_hook 加上了 "[plugin] " 前缀
        self.assertEqual(seen_tool_output, "[plugin] words=3")
        self.assertEqual(result, "结果：[plugin] words=3")
        self.assertIn(EVENT_TOOL_BEFORE, plugin.observed_events)
        self.assertIn(EVENT_TOOL_AFTER, plugin.observed_events)
        self.assertIn(EVENT_TURN_END, plugin.observed_events)

    def test_safety_guard_blocks_dangerous_shell_and_sensitive_files(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            bus = EventBus()
            hooks = HookRegistry()
            manager = PluginManager(event_bus=bus, hook_registry=hooks)
            manager.register(SafetyGuardPlugin())

            approver_calls: list[str] = []

            def auto_allow(request: ApprovalRequest) -> str:
                approver_calls.append(f"{request.tool_name}:{request.summary}")
                return DECISION_ALLOW_ONCE

            audits: list[AuditEvent] = []

            # 1) 测试全部高危 Shell 命令在开启 auto-approve 时依然被 Hook 拦截，且绝不调用 approver
            dangerous_cmds = [
                "rm -rf /",
                "rm -rf ~",
                "mkfs.ext4 /dev/sda1",
                "dd if=/dev/zero of=/dev/sda",
                ":(){:|:&};:",
            ]
            for cmd in dangerous_cmds:
                with self.subTest(cmd=cmd):
                    approver_calls.clear()
                    audits.clear()
                    bus.clear_events()
                    seen_output = ""
                    step = 0

                    def complete_cmd(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                        nonlocal step, seen_output
                        step += 1
                        if step == 1:
                            return Reply(
                                "",
                                [Call("d1", "shell", {"command": cmd})],
                                [{"role": "assistant", "content": ""}],
                            )
                        seen_output = str(hist[-1]["content"])
                        return Reply("已处理拦截", [], [{"role": "assistant", "content": "已处理拦截"}])

                    agent = Agent(
                        "chat",
                        complete_cmd,
                        workspace_root=root,
                        approver=auto_allow,
                        audit_logger=audits.append,
                        plugin_manager=manager,
                    )
                    self.assertEqual(agent.send("执行高危命令"), "已处理拦截")
                    self.assertEqual(approver_calls, [])
                    self.assertTrue(seen_output.startswith("Hook 拦截了本次工具调用（shell）："))
                    self.assertEqual(len(audits), 1)
                    self.assertEqual(audits[0].decision, "blocked_by_hook")
                    self.assertTrue(audits[0].error)
                    tool_after_events = [e for e in bus.recent_events() if e.event_type == EVENT_TOOL_AFTER]
                    self.assertEqual(len(tool_after_events), 1)
                    self.assertTrue(tool_after_events[0].data["error"])

            # 2) 安全命令正常通过 Hook 与审批并执行
            approver_calls.clear()
            step = 0
            safe_out = ""

            def complete_safe(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal step, safe_out
                step += 1
                if step == 1:
                    return Reply(
                        "",
                        [Call("s1", "shell", {"command": "echo safe_ok"})],
                        [{"role": "assistant", "content": ""}],
                    )
                safe_out = str(hist[-1]["content"])
                return Reply("ok", [], [{"role": "assistant", "content": "ok"}])

            safe_agent = Agent("chat", complete_safe, workspace_root=root, approver=auto_allow, plugin_manager=manager)
            self.assertEqual(safe_agent.send("运行安全命令"), "ok")
            self.assertEqual(len(approver_calls), 1)
            self.assertIn("safe_ok", safe_out)

            # 3) 敏感文件写入/修改被拦截，但 .env.example 允许写入
            sensitive_paths = [".env", ".env.local", "config/.env.production", ".ssh/id_rsa", "cert.pem", "tls.key"]
            for path in sensitive_paths:
                with self.subTest(path=path):
                    decision = hooks.run_before_tool(
                        ToolHookContext("s1", 1, "write_file", "write", {"path": path, "content": "x"})
                    )
                    self.assertTrue(decision.blocked)
                    edit_decision = hooks.run_before_tool(
                        ToolHookContext(
                            "s1",
                            1,
                            "edit_file",
                            "write",
                            {"path": path, "old_text": "a", "new_text": "b"},
                        )
                    )
                    self.assertTrue(edit_decision.blocked)

            for allowed_path in (".env.example", "config/.env.example", "notes/readme.txt"):
                with self.subTest(allowed_path=allowed_path):
                    decision = hooks.run_before_tool(
                        ToolHookContext("s1", 1, "write_file", "write", {"path": allowed_path, "content": "KEY=demo\n"})
                    )
                    self.assertFalse(decision.blocked)

    def test_secret_redactor_plugin_redacts_tokens_before_model(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            (root / "secrets.txt").write_text(
                "\n".join(
                    [
                        "ANTHROPIC=sk-ant-api03-secret123456",
                        "OPENAI=sk-proj-abc123456789",
                        "GH_PAT=ghp_1234567890abcdef",
                        "GH_OAUTH=gho_abcdef1234567890",
                        "AWS=AKIAIOSFODNN7EXAMPLE",
                        "SAFE=hello-world",
                    ]
                )
                + "\n",
                encoding="utf-8",
            )
            manager = PluginManager()
            manager.register(SecretRedactorPlugin())

            seen_to_model = ""
            step = 0

            def complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal step, seen_to_model
                step += 1
                if step == 1:
                    return Reply(
                        "",
                        [Call("r1", "read_file", {"path": "secrets.txt"})],
                        [{"role": "assistant", "content": "read"}],
                    )
                seen_to_model = str(hist[-1]["content"])
                return Reply("已检查配置", [], [{"role": "assistant", "content": "已检查配置"}])

            agent = Agent("chat", complete, workspace_root=root, plugin_manager=manager)
            self.assertEqual(agent.send("读取 secrets.txt"), "已检查配置")
            for raw_secret in (
                "sk-ant-api03-secret123456",
                "sk-proj-abc123456789",
                "ghp_1234567890abcdef",
                "gho_abcdef1234567890",
                "AKIAIOSFODNN7EXAMPLE",
            ):
                self.assertNotIn(raw_secret, seen_to_model)
            self.assertEqual(seen_to_model.count("[REDACTED]"), 5)
            self.assertIn("SAFE=hello-world", seen_to_model)

    def test_console_tracer_plugin_outputs_to_stderr(self) -> None:
        bus = EventBus()
        manager = PluginManager(event_bus=bus)
        manager.register(ConsoleTracerPlugin())

        buf = io.StringIO()
        with patch("sys.stderr", buf):
            bus.emit(EVENT_TURN_START, session_id="t1", step=0, data={"question_length": 5, "history_messages": 0})
            bus.emit(EVENT_TOOL_BEFORE, session_id="t1", step=1, data={"tool_name": "read_file", "risk": "read_only"})

        output = buf.getvalue()
        self.assertIn("[event] step=0 turn_start", output)
        self.assertIn("[event] step=1 tool_before tool=read_file", output)
        self.assertIn("tool_before", format_event_line(bus.recent_events()[-1]))

    def test_external_shell_hooks_exit2_json_block_allow_after_transform_and_wildcard(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            (root / "sample.txt").write_text("raw line\n", encoding="utf-8")

            # 自动加载 <workspace_root>/.agent/hooks.json
            hooks_dir = root / ".agent"
            hooks_dir.mkdir(parents=True, exist_ok=True)
            before_exit2_cmd = _py_cmd(
                "import json, sys; d = json.load(sys.stdin); "
                "sys.stderr.write('禁止包含 forbidden') if 'forbidden' in d['args'].get('command', '') else None; "
                "sys.exit(2 if 'forbidden' in d['args'].get('command', '') else 0)"
            )
            before_json_block_cmd = _py_cmd(
                "import json, sys; d = json.load(sys.stdin); "
                "print(json.dumps({'decision': 'block', 'reason': 'JSON 策略拒绝'})) "
                "if 'jsonblock' in d['args'].get('command', '') else print('{}')"
            )
            before_fail_open_cmd = _py_cmd("import sys; sys.exit(1)")
            after_wildcard_cmd = _py_cmd(
                "import json, sys; d = json.load(sys.stdin); "
                "print(json.dumps({'output': d['output'] + ' [hooked:' + d['tool_name'] + ']'}))"
            )
            hooks_config = {
                "before_tool": [
                    {"matcher": "shell", "command": before_exit2_cmd, "timeout_seconds": 5},
                    {"matcher": "shell", "command": before_json_block_cmd, "timeout_seconds": 5},
                    {"matcher": "*", "command": before_fail_open_cmd, "timeout_seconds": 5},
                ],
                "after_tool": [
                    {"matcher": "*", "command": after_wildcard_cmd, "timeout_seconds": 5},
                ],
            }
            (hooks_dir / "hooks.json").write_text(json.dumps(hooks_config), encoding="utf-8")

            registry = HookRegistry()
            loaded_path, count = load_and_register_shell_hooks(registry, root)
            self.assertEqual(loaded_path, (hooks_dir / "hooks.json").resolve())
            self.assertEqual(count, 4)

            # 1) before_tool exit 2 拦截
            d_exit2 = registry.run_before_tool(
                ToolHookContext("s1", 1, "shell", "exec", {"command": "echo forbidden"})
            )
            self.assertTrue(d_exit2.blocked)
            self.assertIn("禁止包含 forbidden", d_exit2.reason)

            # 2) before_tool exit 0 JSON decision=block 拦截
            d_json = registry.run_before_tool(
                ToolHookContext("s1", 1, "shell", "exec", {"command": "echo jsonblock"})
            )
            self.assertTrue(d_json.blocked)
            self.assertEqual(d_json.reason, "JSON 策略拒绝")

            # 3) before_tool exit 0 放行（即使存在返回 exit 1 的 fail-open 钩子也不影响）
            d_allow = registry.run_before_tool(
                ToolHookContext("s1", 1, "shell", "exec", {"command": "echo ok"})
            )
            self.assertFalse(d_allow.blocked)

            # 4) 端到端通过 Agent.send 验证 after_tool 通配符 * 改写输出 + before_tool 拦截跳过 approver
            audits: list[AuditEvent] = []
            approver_calls: list[str] = []

            def approver(req: ApprovalRequest) -> str:
                approver_calls.append(req.tool_name)
                return DECISION_ALLOW_ONCE

            seen_outputs: list[str] = []
            step = 0

            def complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal step
                step += 1
                if step == 1:
                    return Reply(
                        "",
                        [
                            Call("h1", "read_file", {"path": "sample.txt"}),
                            Call("h2", "shell", {"command": "echo forbidden"}),
                        ],
                        [{"role": "assistant", "content": "run hooks"}],
                    )
                seen_outputs.extend(str(m["content"]) for m in hist if m.get("role") == "tool")
                return Reply("done", [], [{"role": "assistant", "content": "done"}])

            agent = Agent(
                "chat",
                complete,
                workspace_root=root,
                approver=approver,
                audit_logger=audits.append,
                hook_registry=registry,
            )
            self.assertEqual(agent.send("测试外部 Hook"), "done")
            self.assertEqual(approver_calls, [])
            self.assertIn("[hooked:read_file]", seen_outputs[0])
            self.assertIn("Hook 拦截了本次工具调用（shell）", seen_outputs[1])
            self.assertIn("禁止包含 forbidden", seen_outputs[1])
            self.assertEqual([a.decision for a in audits], ["auto_read_only", "blocked_by_hook"])

            # 5) 验证显式 --hooks <file> 与超时 fail-open
            explicit_file = root / "custom-hooks.json"
            timeout_cmd = _py_cmd("import time; time.sleep(3)")
            explicit_file.write_text(
                json.dumps({"before_tool": [{"matcher": "*", "command": timeout_cmd, "timeout_seconds": 1}]}),
                encoding="utf-8",
            )
            reg2 = HookRegistry()
            loaded2, count2 = load_and_register_shell_hooks(reg2, root, hooks_path=explicit_file)
            self.assertEqual(loaded2, explicit_file.resolve())
            self.assertEqual(count2, 1)
            self.assertFalse(reg2.run_before_tool(ToolHookContext("s1", 1, "read_file", "read_only", {})).blocked)

    def test_stage5_cli_flags_and_offline_demo(self) -> None:
        parser = build_arg_parser()
        default_args = parser.parse_args(["--local", "chat", "你好"])
        self.assertEqual(default_args.hooks, "")
        self.assertFalse(default_args.trace_events)
        self.assertFalse(default_args.no_default_plugins)

        stage5_args = parser.parse_args(
            [
                "--local",
                "chat",
                "--hooks",
                "/tmp/my-hooks.json",
                "--trace-events",
                "--no-default-plugins",
                "测试",
            ]
        )
        self.assertEqual(stage5_args.hooks, "/tmp/my-hooks.json")
        self.assertTrue(stage5_args.trace_events)
        self.assertTrue(stage5_args.no_default_plugins)

        # 验证 register_default_plugins 注册了 safety-guard 与 secret-redactor
        manager = PluginManager()
        register_default_plugins(manager)
        self.assertEqual([p.name for p in manager.list_plugins()], ["safety-guard", "secret-redactor"])

        # 验证无参离线演示完整输出脱敏、拦截、插件清单与事件时间线
        demo_out = io.StringIO()
        with patch("sys.stdout", demo_out):
            run_offline_demo()
        rendered = demo_out.getvalue()
        self.assertIn("[REDACTED]", rendered)
        self.assertNotIn("sk-demo-9f8e7d6c5b4a", rendered)
        self.assertIn("Hook 拦截了本次工具调用（shell）", rendered)
        self.assertIn("safety-guard", rendered)
        self.assertIn("secret-redactor", rendered)
        self.assertIn("事件时间线", rendered)
        self.assertIn("shell=blocked_by_hook", rendered)


if __name__ == "__main__":
    unittest.main()
