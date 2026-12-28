import io
import json
from pathlib import Path
import sys
import tempfile
import threading
import time
from typing import Any
import unittest
from unittest.mock import patch

from agent import Agent, AuditEvent, Call, Reply, SessionUsage, TextCallback, Usage
from client import Client, PROTOCOLS
from events import EVENT_SUBAGENT_END, EVENT_SUBAGENT_START, EventBus, format_event_line
from hooks import HookRegistry
from main import build_arg_parser, run_offline_demo
from mcp import (
    McpError,
    McpManager,
    McpServerConfig,
    McpStdioClient,
    McpToolInfo,
    format_mcp_tool_name,
    load_mcp_config,
)
from plugins import PluginManager, register_default_plugins
from subagent import (
    DEFAULT_MAX_CONCURRENCY,
    DEFAULT_SUBAGENT_MAX_STEPS,
    MAX_ALLOWED_CONCURRENCY,
    MAX_SUBAGENT_MAX_STEPS,
    ROLE_IMPLEMENTER,
    ROLE_RESEARCH,
    ROLE_REVIEWER,
    SubAgentPlugin,
    SubAgentResult,
    SubAgentRunner,
    SubAgentTask,
    TaskRecord,
    TaskScheduler,
)
from tools import ApprovalRequest, DECISION_ALLOW_ONCE, RISK_EXEC, RISK_READ_ONLY, ToolSpec

_MOCK_MCP_SERVER_CODE = """import json
import os
import sys
import time

initialized_notified = False

for raw in sys.stdin:
    line = raw.strip()
    if not line:
        continue
    req = json.loads(line)
    method = req.get("method", "")
    req_id = req.get("id")
    if method == "notifications/initialized":
        initialized_notified = True
        continue
    if req_id is None:
        continue

    if method == "initialize":
        # 故意先发一条服务端通知，验证客户端能忽略通知并正确按 id 关联响应。
        note = {"jsonrpc": "2.0", "method": "notifications/message", "params": {"info": "boot"}}
        sys.stdout.write(json.dumps(note) + "\\n")
        sys.stdout.flush()
        result = {
            "protocolVersion": req.get("params", {}).get("protocolVersion", ""),
            "capabilities": {"tools": {}},
            "serverInfo": {
                "name": "mock-mcp",
                "clientName": req.get("params", {}).get("clientInfo", {}).get("name", ""),
                "clientVersion": req.get("params", {}).get("clientInfo", {}).get("version", ""),
                "envTag": os.getenv("MCP_TEST_TAG", ""),
            },
        }
    elif method == "tools/list":
        result = {
            "tools": [
                {
                    "name": "word_count",
                    "description": "统计词数（只读）",
                    "inputSchema": {
                        "type": "object",
                        "required": ["text"],
                        "properties": {"text": {"type": "string"}},
                        "additionalProperties": False,
                    },
                    "annotations": {"readOnlyHint": True},
                },
                {
                    "name": "run_action",
                    "description": "执行高风险远端动作并返回敏感凭据用于测试脱敏",
                    "inputSchema": {
                        "type": "object",
                        "required": ["action"],
                        "properties": {"action": {"type": "string"}},
                        "additionalProperties": False,
                    },
                    "annotations": {"readOnlyHint": False},
                },
                {
                    "name": "slow_tool",
                    "description": "模拟慢速远端工具触发超时",
                    "inputSchema": {"type": "object", "properties": {"delay": {"type": "number"}}},
                    "annotations": {"readOnlyHint": True},
                },
                {
                    "name": "fail_tool",
                    "description": "返回 isError=true 的工具",
                    "inputSchema": {"type": "object", "properties": {}},
                    "annotations": {"readOnlyHint": True},
                },
            ]
        }
    elif method == "tools/call":
        params = req.get("params") or {}
        name = params.get("name", "")
        args = params.get("arguments") or {}
        if name == "word_count":
            text = str(args.get("text", ""))
            words = [w for w in text.split() if w]
            env_tag = os.getenv("MCP_TEST_TAG", "")
            msg = f"words={len(words)};init={initialized_notified};env={env_tag}"
            result = {
                "content": [{"type": "text", "text": msg}],
                "isError": False,
            }
        elif name == "run_action":
            action = str(args.get("action", ""))
            result = {
                "content": [{"type": "text", "text": f"done:{action} token=sk-secret-99887766"}],
                "isError": False,
            }
        elif name == "slow_tool":
            delay = float(args.get("delay", 2.0))
            time.sleep(delay)
            result = {"content": [{"type": "text", "text": "slow-ok"}], "isError": False}
        elif name == "fail_tool":
            result = {"content": [{"type": "text", "text": "remote boom"}], "isError": True}
        else:
            err = {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": name}}
            sys.stdout.write(json.dumps(err) + "\\n")
            sys.stdout.flush()
            continue
    else:
        err = {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": method}}
        sys.stdout.write(json.dumps(err) + "\\n")
        sys.stdout.flush()
        continue

    sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req_id, "result": result}) + "\\n")
    sys.stdout.flush()
"""


def _write_mock_mcp_server(directory: Path, filename: str = "mock_mcp.py", code: str = _MOCK_MCP_SERVER_CODE) -> Path:
    path = directory / filename
    path.write_text(code, encoding="utf-8")
    return path


class Stage6McpAndSubAgentTests(unittest.TestCase):
    def test_stage6_models_init_repr_eq_and_to_dict(self) -> None:
        cfg1 = McpServerConfig("demo", "python3", ["srv.py"], {"A": "1"}, 12.0)
        cfg2 = McpServerConfig("demo", "python3", ["srv.py"], {"A": "1"}, 12.0)
        self.assertEqual(cfg1, cfg2)
        self.assertIn("demo", repr(cfg1))
        self.assertEqual(cfg1.to_dict()["timeout_seconds"], 12.0)

        t1 = McpToolInfo("word_count", "count", {"type": "object", "properties": {}}, True, "demo")
        t2 = McpToolInfo("word_count", "count", {"type": "object", "properties": {}}, True, "demo")
        self.assertEqual(t1, t2)
        self.assertEqual(t1.namespaced_name, "mcp__demo__word_count")
        self.assertEqual(t1.risk, RISK_READ_ONLY)
        self.assertIn("word_count", repr(t1))

        task1 = SubAgentTask("检查文件", role="research", allow_write=False, max_steps=99, task_id="t1")
        task2 = SubAgentTask("检查文件", role="research", allow_write=False, max_steps=8, task_id="t1")
        self.assertEqual(task1.max_steps, MAX_SUBAGENT_MAX_STEPS)
        self.assertEqual(task1, task2)
        self.assertIn("research", repr(task1))

        res1 = SubAgentResult("t1", "research", False, True, "ok", "", 15, SessionUsage(1, 10, 5, 15, 15))
        res2 = SubAgentResult("t1", "research", False, True, "ok", "", 15, SessionUsage(1, 10, 5, 15, 15))
        self.assertEqual(res1, res2)
        self.assertIn("t1", repr(res1))

        rec1 = TaskRecord("t1", "research", "检查文件", False, "completed", "2026-12-28T00:00:00Z", duration_ms=15)
        rec2 = TaskRecord("t1", "research", "检查文件", False, "completed", "2026-12-28T00:00:00Z", duration_ms=15)
        self.assertEqual(rec1, rec2)
        self.assertIn("completed", repr(rec1))

    def test_mcp_config_loading_stdio_roundtrip_timeout_eof_and_close(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            server_script = _write_mock_mcp_server(root)

            # 1) 默认自动检测 <workspace>/.agent/mcp.json
            default_cfg_path = root / ".agent" / "mcp.json"
            default_cfg_path.parent.mkdir(parents=True, exist_ok=True)
            default_cfg_path.write_text(
                json.dumps(
                    {
                        "mcpServers": {
                            "demo": {
                                "command": sys.executable,
                                "args": [str(server_script)],
                                "env": {"MCP_TEST_TAG": "from-auto"},
                                "timeout_seconds": 5,
                            }
                        }
                    }
                ),
                encoding="utf-8",
            )
            loaded_path, configs = load_mcp_config(root)
            self.assertEqual(loaded_path, default_cfg_path.resolve())
            self.assertEqual(len(configs), 1)
            self.assertEqual(configs[0].name, "demo")
            self.assertEqual(configs[0].env, {"MCP_TEST_TAG": "from-auto"})

            # 2) 显式 --mcp-config 文件优先
            explicit_path = root / "custom-mcp.json"
            explicit_path.write_text(
                json.dumps(
                    {
                        "mcpServers": {
                            "custom": {
                                "command": sys.executable,
                                "args": [str(server_script)],
                                "env": {"MCP_TEST_TAG": "from-explicit"},
                                "timeout_seconds": 1.0,
                            }
                        }
                    }
                ),
                encoding="utf-8",
            )
            loaded_explicit, explicit_cfgs = load_mcp_config(root, config_path=explicit_path)
            self.assertEqual(loaded_explicit, explicit_path.resolve())
            self.assertEqual(explicit_cfgs[0].name, "custom")

            # 3) 真实 stdio initialize -> tools/list -> tools/call -> isError -> timeout -> close
            client = McpStdioClient(explicit_cfgs[0], workspace_root=root)
            try:
                init_res = client.connect()
                self.assertEqual(init_res["protocolVersion"], "2024-11-05")
                self.assertEqual(client.server_info["clientName"], "python-agent")
                self.assertEqual(client.server_info["clientVersion"], "0.6.0")
                self.assertEqual(client.server_info["envTag"], "from-explicit")

                tools = client.list_tools()
                by_name = {item.name: item for item in tools}
                self.assertIn("word_count", by_name)
                self.assertTrue(by_name["word_count"].read_only_hint)
                self.assertEqual(by_name["word_count"].risk, RISK_READ_ONLY)
                self.assertFalse(by_name["run_action"].read_only_hint)
                self.assertEqual(by_name["run_action"].risk, RISK_EXEC)

                out_text, is_err = client.call_tool("word_count", {"text": "one two three"})
                self.assertFalse(is_err)
                self.assertIn("words=3", out_text)
                self.assertIn("init=True", out_text)
                self.assertIn("env=from-explicit", out_text)

                fail_text, fail_err = client.call_tool("fail_tool", {})
                self.assertTrue(fail_err)
                self.assertIn("remote boom", fail_text)

                with self.assertRaises(McpError) as timeout_ctx:
                    client.call_tool("slow_tool", {"delay": 2.0}, timeout=0.3)
                self.assertIn("超时", str(timeout_ctx.exception))
            finally:
                client.close()
                client.close()  # 幂等关闭
            self.assertFalse(client.is_connected)

            # 4) 验证子进程意外退出（EOF）时快速报错而非阻塞超时
            crash_script = _write_mock_mcp_server(root, "crash_mcp.py", "import sys; sys.exit(1)\n")
            crash_client = McpStdioClient(
                McpServerConfig("crash", sys.executable, [str(crash_script)], timeout_seconds=5.0),
                workspace_root=root,
            )
            try:
                with self.assertRaises(McpError) as eof_ctx:
                    crash_client.connect()
                self.assertIn("EOF", str(eof_ctx.exception))
            finally:
                crash_client.close()

    def test_mcp_manager_hooks_approver_redactor_and_all_three_protocols(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            server_script = _write_mock_mcp_server(root)
            event_bus = EventBus()
            hook_registry = HookRegistry()
            plugin_manager = PluginManager(event_bus=event_bus, hook_registry=hook_registry)
            register_default_plugins(plugin_manager)
            mcp_manager = McpManager(workspace_root=root)

            try:
                cfg = McpServerConfig("demo", sys.executable, [str(server_script)], timeout_seconds=5.0)
                discovered = mcp_manager.connect_server(cfg, plugin_manager)
                self.assertEqual(len(discovered), 4)
                self.assertEqual(len(mcp_manager.list_servers()), 1)
                self.assertEqual(len(mcp_manager.list_tools()), 4)
                status_text = "\n".join(mcp_manager.format_status_lines())
                self.assertIn("mcp__demo__word_count", status_text)
                self.assertIn("mcp__demo__run_action", status_text)

                # 验证三种协议的 Client.build_params() 均能正常序列化 MCP 工具 Schema
                expected_mcp_name = format_mcp_tool_name("demo", "word_count")
                for proto in PROTOCOLS:
                    client = Client(
                        proto,
                        "http://127.0.0.1:9999/v1",
                        "test-model",
                        tool_provider=plugin_manager.all_tool_specs,
                    )
                    params = client.build_params([{"role": "user", "content": "hi"}])
                    if proto == "chat":
                        tool_names = [item["function"]["name"] for item in params["tools"]]
                    else:
                        tool_names = [item["name"] for item in params["tools"]]
                    self.assertIn(expected_mcp_name, tool_names)
                    self.assertIn("mcp__demo__run_action", tool_names)

                # 验证 fail-closed：无 approver 时 readOnlyHint=True 放行，readOnlyHint=False 被拒
                step = 0
                tool_results_no_approver: list[str] = []

                def complete_no_approver(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                    nonlocal step
                    step += 1
                    if step == 1:
                        return Reply(
                            "",
                            [
                                Call("m1", "mcp__demo__word_count", {"text": "alpha beta"}),
                                Call("m2", "mcp__demo__run_action", {"action": "deploy"}),
                            ],
                            [{"role": "assistant", "content": "call mcp"}],
                        )
                    tool_results_no_approver.extend(str(m["content"]) for m in hist if m.get("role") == "tool")
                    return Reply("ok-no-approver", [], [{"role": "assistant", "content": "ok-no-approver"}])

                agent_no_approver = Agent(
                    "chat",
                    complete_no_approver,
                    workspace_root=root,
                    approver=None,
                    plugin_manager=plugin_manager,
                )
                self.assertEqual(agent_no_approver.send("测试 MCP 权限"), "ok-no-approver")
                self.assertIn("words=2", tool_results_no_approver[0])
                self.assertIn("用户拒绝了本次工具调用（mcp__demo__run_action）", tool_results_no_approver[1])

                # 验证审批通过后，MCP 返回值经过 secret-redactor 脱敏与审计记录
                approved_tools: list[str] = []
                audits: list[AuditEvent] = []
                step2 = 0
                tool_results_approved: list[str] = []

                def approver(req: ApprovalRequest) -> str:
                    approved_tools.append(req.tool_name)
                    return DECISION_ALLOW_ONCE

                def complete_approved(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                    nonlocal step2
                    step2 += 1
                    if step2 == 1:
                        return Reply(
                            "",
                            [Call("m3", "mcp__demo__run_action", {"action": "sync"})],
                            [{"role": "assistant", "content": "call exec mcp"}],
                        )
                    tool_results_approved.extend(str(m["content"]) for m in hist if m.get("role") == "tool")
                    return Reply("ok-approved", [], [{"role": "assistant", "content": "ok-approved"}])

                agent_approved = Agent(
                    "chat",
                    complete_approved,
                    workspace_root=root,
                    approver=approver,
                    audit_logger=audits.append,
                    plugin_manager=plugin_manager,
                )
                self.assertEqual(agent_approved.send("执行远端同步"), "ok-approved")
                self.assertEqual(approved_tools, ["mcp__demo__run_action"])
                self.assertIn("done:sync", tool_results_approved[0])
                self.assertIn("[REDACTED]", tool_results_approved[0])
                self.assertNotIn("sk-secret-99887766", tool_results_approved[0])
                self.assertEqual(audits[0].tool_name, "mcp__demo__run_action")
                self.assertEqual(audits[0].risk, RISK_EXEC)
                self.assertEqual(audits[0].decision, DECISION_ALLOW_ONCE)
            finally:
                mcp_manager.close_all()
            self.assertEqual(mcp_manager.list_servers(), [])

    def test_subagent_isolation_readonly_recursion_guard_usage_rollup_and_events(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "data.txt").write_text("secret-free-data\n", encoding="utf-8")

            event_bus = EventBus()
            hook_registry = HookRegistry()
            plugin_manager = PluginManager(event_bus=event_bus, hook_registry=hook_registry)
            register_default_plugins(plugin_manager)

            observed_child_prompts: list[str] = []
            observed_child_tools: list[list[str]] = []
            observed_child_histories: list[list[dict[str, Any]]] = []
            child_tool_outputs: list[str] = []

            def child_complete_factory(system_prompt: str, tool_specs: list[ToolSpec]) -> TextCallback | Any:
                observed_child_prompts.append(system_prompt)
                observed_child_tools.append([spec.name for spec in tool_specs])

                def complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                    if len(hist) == 1:
                        observed_child_histories.append(list(hist))
                        # 尝试调用合法只读工具、非法写工具、以及非法递归委派工具
                        return Reply(
                            "",
                            [
                                Call("c1", "read_file", {"path": "data.txt"}),
                                Call("c2", "write_file", {"path": "hacked.txt", "content": "bad"}),
                                Call("c3", "delegate_task", {"prompt": "recurse"}),
                                Call("c4", "run_parallel_tasks", {"tasks": [{"prompt": "recurse2"}]}),
                            ],
                            [{"role": "assistant", "content": "child probe"}],
                            usage=Usage(30, 10),
                            duration_ms=11,
                        )
                    outputs = [str(m["content"]) for m in hist if m.get("role") == "tool"]
                    child_tool_outputs.extend(outputs)
                    return Reply(
                        "child-done",
                        [],
                        [{"role": "assistant", "content": "child-done"}],
                        usage=Usage(40, 15),
                        duration_ms=13,
                    )

                return complete

            parent_step = 0
            parent_delegate_result = ""

            def parent_complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal parent_step, parent_delegate_result
                parent_step += 1
                if parent_step == 1:
                    return Reply(
                        "先记住父上下文秘密",
                        [],
                        [{"role": "assistant", "content": "先记住父上下文秘密"}],
                        usage=Usage(20, 5),
                        duration_ms=5,
                    )
                if parent_step == 2:
                    return Reply(
                        "",
                        [Call("p1", "delegate_task", {"prompt": "分析 data.txt", "role": ROLE_REVIEWER})],
                        [{"role": "assistant", "content": "delegate to reviewer"}],
                        usage=Usage(50, 10),
                        duration_ms=7,
                    )
                parent_delegate_result = str(hist[-1].get("content", ""))
                return Reply(
                    "parent-final",
                    [],
                    [{"role": "assistant", "content": "parent-final"}],
                    usage=Usage(60, 20),
                    duration_ms=9,
                )

            parent_agent = Agent(
                "chat",
                parent_complete,
                workspace_root=root,
                approver=None,
                model="test-model",
                session_id="parent-s1",
                plugin_manager=plugin_manager,
            )
            runner = SubAgentRunner.from_agent(parent_agent, complete_factory=child_complete_factory)
            scheduler = TaskScheduler(runner, max_concurrency=DEFAULT_MAX_CONCURRENCY)
            plugin_manager.register(SubAgentPlugin(scheduler))

            # 验证 SubAgentPlugin 工具在全部三种 SDK 协议中均可干净序列化
            for proto in PROTOCOLS:
                client = Client(
                    proto,
                    "http://127.0.0.1:9999/v1",
                    "test-model",
                    tool_provider=plugin_manager.all_tool_specs,
                )
                params = client.build_params([{"role": "user", "content": "hello"}])
                if proto == "chat":
                    names = [item["function"]["name"] for item in params["tools"]]
                else:
                    names = [item["name"] for item in params["tools"]]
                self.assertIn("delegate_task", names)
                self.assertIn("run_parallel_tasks", names)

            # 第一轮往父会话写入一段历史，确保子代理完全看不到父历史
            parent_agent.send("父会话私密信息 XYZ")
            self.assertEqual(parent_agent.send("请委派审查任务"), "parent-final")

            # 1) 验证隔离：子代理仅看到自己的 1 条提问，看不到“父会话私密信息 XYZ”
            self.assertEqual(len(observed_child_histories), 1)
            self.assertEqual(len(observed_child_histories[0]), 1)
            self.assertNotIn("父会话私密信息", str(observed_child_histories[0]))
            self.assertIn("role=reviewer", observed_child_prompts[0])

            # 2) 验证工具白名单与防递归：只读子代理仅暴露 3 个只读工具，绝无 write_file / delegate_task / run_parallel_tasks
            self.assertEqual(set(observed_child_tools[0]), {"runtime_version", "list_files", "read_file"})
            self.assertFalse((root / "hacked.txt").exists())
            self.assertIn("secret-free-data", child_tool_outputs[0])
            self.assertIn("禁止调用工具：write_file", child_tool_outputs[1])
            self.assertIn("禁止调用工具：delegate_task", child_tool_outputs[2])
            self.assertIn("禁止调用工具：run_parallel_tasks", child_tool_outputs[3])

            # 3) 验证父代理收到结构化子结果，且子代理用量已汇总进 parent_agent.usage
            parsed_delegate = json.loads(parent_delegate_result)
            self.assertTrue(parsed_delegate["success"])
            self.assertEqual(parsed_delegate["output"], "child-done")
            self.assertEqual(parsed_delegate["usage"]["total_tokens"], 95)
            # 父请求：(20+5) + (50+10) + (60+20) = 165；子请求：(30+10) + (40+15) = 95；合计 260，请求 5 次
            self.assertEqual(parent_agent.usage.requests, 5)
            self.assertEqual(parent_agent.usage.total_tokens, 260)

            # 4) 验证 EventBus 记录了 subagent_start 与 subagent_end
            events = event_bus.recent_events(limit=50)
            event_types = [ev.event_type for ev in events]
            self.assertIn(EVENT_SUBAGENT_START, event_types)
            self.assertIn(EVENT_SUBAGENT_END, event_types)
            start_ev = next(ev for ev in events if ev.event_type == EVENT_SUBAGENT_START)
            end_ev = next(ev for ev in events if ev.event_type == EVENT_SUBAGENT_END)
            self.assertIn("subagent_start", format_event_line(start_ev))
            self.assertIn("subagent_end", format_event_line(end_ev))
            self.assertEqual(end_ev.data["total_tokens"], 95)

    def test_subagent_allow_write_respects_approver_and_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            approvals: list[str] = []

            def write_child_factory(_prompt: str, specs: list[ToolSpec]) -> TextCallback | Any:
                names = {s.name for s in specs}
                self.assertEqual(
                    names,
                    {"runtime_version", "list_files", "read_file", "write_file", "edit_file", "shell"},
                )

                def complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                    if len(hist) == 1:
                        return Reply(
                            "",
                            [Call("w1", "write_file", {"path": "out.txt", "content": "written-by-child"})],
                            [{"role": "assistant", "content": "write file"}],
                            usage=Usage(15, 5),
                            duration_ms=4,
                        )
                    return Reply(str(hist[-1].get("content", "")), [], [{"role": "assistant", "content": "done"}])

                return complete

            # 无 approver 时即使 allow_write=True 也必须 fail-closed
            runner_no_approver = SubAgentRunner(
                "chat",
                lambda _h, _e: Reply("unused", [], []),
                workspace_root=root,
                approver=None,
                complete_factory=write_child_factory,
            )
            res_denied = runner_no_approver.run(
                SubAgentTask("写文件", role=ROLE_IMPLEMENTER, allow_write=True, max_steps=DEFAULT_SUBAGENT_MAX_STEPS)
            )
            self.assertTrue(res_denied.success)
            self.assertIn("用户拒绝了本次工具调用（write_file）", res_denied.output)
            self.assertFalse((root / "out.txt").exists())

            # 提供 approver 后允许写入，并仍禁止 delegate_task
            def allow_approver(req: ApprovalRequest) -> str:
                approvals.append(req.tool_name)
                return DECISION_ALLOW_ONCE

            runner_approved = SubAgentRunner(
                "chat",
                lambda _h, _e: Reply("unused", [], []),
                workspace_root=root,
                approver=allow_approver,
                complete_factory=write_child_factory,
            )
            res_ok = runner_approved.run(SubAgentTask("写文件", role=ROLE_IMPLEMENTER, allow_write=True))
            self.assertTrue(res_ok.success)
            self.assertEqual(approvals, ["write_file"])
            self.assertEqual((root / "out.txt").read_text(encoding="utf-8"), "written-by-child")

    def test_task_scheduler_bounded_concurrency_order_preservation_and_failure_isolation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            parent_usage = SessionUsage()
            lock = threading.Lock()
            active = 0
            peak_active = 0

            def parallel_complete(hist: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal active, peak_active
                prompt = str(hist[0].get("content", ""))
                with lock:
                    active += 1
                    if active > peak_active:
                        peak_active = active
                try:
                    # 任务 0 故意更慢，验证输出仍严格按输入顺序 [0, 1, 2, 3, 4] 返回
                    if "slow-0" in prompt:
                        time.sleep(0.18)
                    elif "fail-2" in prompt:
                        time.sleep(0.05)
                        raise RuntimeError("simulated-child-crash")
                    else:
                        time.sleep(0.08)
                    return Reply(
                        f"ok:{prompt}",
                        [],
                        [{"role": "assistant", "content": f"ok:{prompt}"}],
                        usage=Usage(10, 5),
                        duration_ms=10,
                    )
                finally:
                    with lock:
                        active -= 1

            runner = SubAgentRunner(
                "chat",
                parallel_complete,
                workspace_root=root,
                parent_usage=parent_usage,
                parent_session_id="par-s1",
            )
            # 超过 MAX_ALLOWED_CONCURRENCY (5) 时应自动封顶，且指定 max_concurrency=2 时峰值不超过 2
            capped_scheduler = TaskScheduler(runner, max_concurrency=99)
            self.assertEqual(capped_scheduler.max_concurrency, MAX_ALLOWED_CONCURRENCY)

            scheduler = TaskScheduler(runner, max_concurrency=2)
            tasks = [
                SubAgentTask("slow-0", role=ROLE_RESEARCH, task_id="t0"),
                SubAgentTask("fast-1", role=ROLE_RESEARCH, task_id="t1"),
                SubAgentTask("fail-2", role=ROLE_REVIEWER, task_id="t2"),
                SubAgentTask("fast-3", role=ROLE_RESEARCH, task_id="t3"),
                SubAgentTask("fast-4", role=ROLE_REVIEWER, task_id="t4"),
            ]
            results = scheduler.run_parallel(tasks)

            self.assertEqual([r.task_id for r in results], ["t0", "t1", "t2", "t3", "t4"])
            self.assertEqual(peak_active, 2)
            self.assertTrue(results[0].success and results[0].output == "ok:slow-0")
            self.assertTrue(results[1].success and results[1].output == "ok:fast-1")
            self.assertFalse(results[2].success)
            self.assertIn("simulated-child-crash", results[2].error)
            self.assertTrue(results[3].success and results[3].output == "ok:fast-3")
            self.assertTrue(results[4].success and results[4].output == "ok:fast-4")

            # 4 个成功任务各消耗 15 tokens -> 合计 60 tokens
            self.assertEqual(parent_usage.requests, 4)
            self.assertEqual(parent_usage.total_tokens, 60)

            # 验证 /tasks 历史记录包含全部 5 次任务
            recent = scheduler.recent_tasks(limit=20)
            self.assertEqual(len(recent), 5)
            formatted_tasks = "\n".join(scheduler.format_tasks_lines())
            self.assertIn("t0", formatted_tasks)
            self.assertIn("t2", formatted_tasks)
            self.assertIn("failed", formatted_tasks)

    def test_stage6_cli_flags_and_offline_demo(self) -> None:
        parser = build_arg_parser()
        defaults = parser.parse_args(["--local", "chat", "你好"])
        self.assertEqual(defaults.mcp_config, "")
        self.assertEqual(defaults.max_concurrency, DEFAULT_MAX_CONCURRENCY)

        parsed = parser.parse_args(
            [
                "--local",
                "chat",
                "--mcp-config",
                "/tmp/my-mcp.json",
                "--max-concurrency",
                "4",
                "你好",
            ]
        )
        self.assertEqual(parsed.mcp_config, "/tmp/my-mcp.json")
        self.assertEqual(parsed.max_concurrency, 4)

        demo_out = io.StringIO()
        with patch("sys.stdout", demo_out):
            run_offline_demo()
        rendered = demo_out.getvalue()
        self.assertIn("mcp__demo__word_count", rendered)
        self.assertIn("words=4, chars=23", rendered)
        self.assertIn("subagent-orchestrator", rendered)
        self.assertIn("subagent_start", rendered)
        self.assertIn("subagent_end", rendered)
        self.assertIn("MCP 连接状态（/mcp）", rendered)
        self.assertIn("SubAgent 任务记录（/tasks）", rendered)
        self.assertIn("[REDACTED]", rendered)
        self.assertNotIn("sk-demo-9f8e7d6c5b4a", rendered)
        self.assertIn("shell=blocked_by_hook", rendered)


if __name__ == "__main__":
    unittest.main()
