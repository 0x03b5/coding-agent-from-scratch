import io
import json
import os
from pathlib import Path
import sys
import tempfile
import threading
import time
from typing import Any
import unittest
from unittest.mock import patch

from acp import (
    ACP_AGENT_NAME,
    ACP_AGENT_TITLE,
    ACP_AGENT_VERSION,
    ACP_PROTOCOL_VERSION,
    AcpServer,
    AcpSession,
    JSONRPC_INVALID_PARAMS,
    JSONRPC_METHOD_NOT_FOUND,
    JSONRPC_PARSE_ERROR,
    OPTION_ALLOW_ALWAYS,
    OPTION_ALLOW_ONCE,
    OPTION_REJECT_ONCE,
    STOP_REASON_CANCELLED,
    STOP_REASON_END_TURN,
    STOP_REASON_MAX_TURN_REQUESTS,
    extract_prompt_text,
    extract_replay_chunks,
    map_tool_kind,
)
from agent import Agent, Call, Reply, TextCallback, TurnCancelledError, Usage
from main import build_arg_parser, run_offline_demo
from mcp import McpManager
from session import SessionStore
from tools import RISK_EXEC, RISK_READ_ONLY, RISK_WRITE


class _PipeAcpHarness:
    """使用真实 os.pipe() 双向管道驱动 AcpServer，与线上 stdio JSON-RPC 2.0 完全一致。"""

    def __init__(self, **server_kwargs: Any) -> None:
        c2s_r, c2s_w = os.pipe()
        s2c_r, s2c_w = os.pipe()
        self.server_in = os.fdopen(c2s_r, "r", encoding="utf-8", buffering=1)
        self.client_out = os.fdopen(c2s_w, "w", encoding="utf-8", buffering=1)
        self.client_in = os.fdopen(s2c_r, "r", encoding="utf-8", buffering=1)
        self.server_out = os.fdopen(s2c_w, "w", encoding="utf-8", buffering=1)
        self.log_buf = io.StringIO()
        self.server = AcpServer(
            input_stream=self.server_in,
            output_stream=self.server_out,
            log_stream=self.log_buf,
            **server_kwargs,
        )
        self.thread = threading.Thread(target=self.server.serve_forever, name="test-acp-server", daemon=True)
        self.thread.start()

    def send_raw(self, raw_line: str) -> None:
        self.client_out.write(raw_line)
        self.client_out.flush()

    def send(self, payload: dict[str, Any]) -> None:
        self.send_raw(json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n")

    def read_frame(self) -> dict[str, Any]:
        line = self.client_in.readline()
        if not line:
            raise EOFError("ACP 服务端输出流已提前结束")
        return json.loads(line)

    def read_until_id(
        self,
        target_id: int | str,
        on_permission: Any = None,
    ) -> tuple[dict[str, Any], list[dict[str, Any]], list[dict[str, Any]]]:
        updates: list[dict[str, Any]] = []
        perm_requests: list[dict[str, Any]] = []
        while True:
            msg = self.read_frame()
            if msg.get("method") == "session/update":
                updates.append(msg["params"]["update"])
                continue
            if msg.get("method") == "session/request_permission":
                perm_requests.append(msg)
                if on_permission is not None:
                    reply = on_permission(msg)
                    if reply is not None:
                        self.send(reply)
                continue
            if msg.get("id") == target_id:
                return msg, updates, perm_requests

    def close(self) -> None:
        try:
            self.client_out.close()
        except OSError:
            pass
        self.thread.join(timeout=3.0)
        for handle in (self.client_in, self.server_in, self.server_out):
            try:
                handle.close()
            except OSError:
                pass


_MOCK_ACP_MCP_SCRIPT = """import json
import sys

for raw in sys.stdin:
    line = raw.strip()
    if not line:
        continue
    req = json.loads(line)
    req_id = req.get("id")
    method = req.get("method", "")
    if req_id is None:
        continue
    if method == "initialize":
        result = {
            "protocolVersion": "2024-11-05",
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "acp-mcp", "version": "1.0"},
        }
    elif method == "tools/list":
        result = {
            "tools": [
                {
                    "name": "ping",
                    "description": "只读 ping 工具",
                    "inputSchema": {"type": "object", "properties": {}},
                    "annotations": {"readOnlyHint": True},
                }
            ]
        }
    elif method == "tools/call":
        result = {"content": [{"type": "text", "text": "pong"}], "isError": False}
    else:
        err_resp = {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": method}}
        sys.stdout.write(json.dumps(err_resp) + "\\n")
        sys.stdout.flush()
        continue
    sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req_id, "result": result}) + "\\n")
    sys.stdout.flush()
"""


class Stage7AcpServerTests(unittest.TestCase):
    def test_models_helpers_and_agent_cancellation_rollback(self) -> None:
        self.assertEqual(map_tool_kind("read_file", RISK_READ_ONLY), "read")
        self.assertEqual(map_tool_kind("write_file", RISK_WRITE), "edit")
        self.assertEqual(map_tool_kind("shell", RISK_EXEC), "execute")
        self.assertEqual(map_tool_kind("custom_unknown", "unknown"), "other")

        self.assertEqual(extract_prompt_text("  纯字符串提问  "), "纯字符串提问")
        combined = extract_prompt_text(
            [
                {"type": "text", "text": "请阅读文件"},
                {"type": "resource", "resource": {"uri": "file:///demo.py", "text": "print(1)"}},
            ]
        )
        self.assertIn("请阅读文件", combined)
        self.assertIn("[Resource: file:///demo.py]\nprint(1)", combined)

        replay = extract_replay_chunks(
            [
                {"role": "user", "content": "问题1"},
                {"role": "assistant", "content": "回答1"},
                {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "1", "content": "x"}]},
                {"role": "assistant", "content": [{"type": "text", "text": "回答2"}]},
                {"type": "message", "content": [{"type": "output_text", "text": "回答3"}]},
            ]
        )
        self.assertEqual(
            replay,
            [
                ("user_message_chunk", "问题1"),
                ("agent_message_chunk", "回答1"),
                ("agent_message_chunk", "回答2"),
                ("agent_message_chunk", "回答3"),
            ],
        )

        # 验证 Agent.send(..., cancel_event=...) 取消回滚且不破坏已落盘会话
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            store = SessionStore(root / ".agent" / "sessions")
            step_counter = [0]

            def complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                step_counter[0] += 1
                if step_counter[0] == 1:
                    return Reply("第一轮成功", [], [{"role": "assistant", "content": "第一轮成功"}], Usage(10, 5), 10)
                return Reply(
                    "",
                    [Call("c-cancel", "read_file", {"path": "missing.txt"})],
                    [{"role": "assistant", "content": "准备读文件"}],
                    Usage(20, 8),
                    15,
                )

            agent = Agent("chat", complete, workspace_root=root, session_id="cancel-check", session_store=store)
            self.assertEqual(agent.send("第一轮"), "第一轮成功")
            saved_before = store.load("cancel-check")

            cancel_ev = threading.Event()
            cancel_ev.set()
            with self.assertRaises(TurnCancelledError):
                agent.send("将被取消的第二轮", cancel_event=cancel_ev)

            # 内存历史、用量和磁盘快照均应保持第一轮状态
            self.assertEqual(len(agent.history), 2)
            self.assertEqual(agent.usage.requests, 1)
            self.assertEqual(store.load("cancel-check"), saved_before)

            # 显式 __repr__ / __eq__ 检查
            s1 = AcpSession("s1", root, agent, store, McpManager(root), title="T", created_at="t0", updated_at="t1")
            s2 = AcpSession("s1", root, agent, store, McpManager(root), title="T", created_at="t0", updated_at="t1")
            self.assertEqual(s1, s2)
            self.assertIn("s1", repr(s1))

            srv1 = AcpServer(io.StringIO(), io.StringIO(), default_workspace=root, complete=complete, model="m1")
            srv2 = AcpServer(io.StringIO(), io.StringIO(), default_workspace=root, complete=complete, model="m1")
            self.assertEqual(srv1, srv2)
            self.assertIn("AcpServer", repr(srv1))

    def test_initialize_session_new_prompt_streaming_and_tool_updates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "hello.txt").write_text("hello acp world\n", encoding="utf-8")

            def complete(history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
                last = history[-1]
                if last.get("role") == "user":
                    text = str(last.get("content", ""))
                    if "触发上限" in text:
                        return Reply(
                            "",
                            [Call("loop-call", "runtime_version", {})],
                            [{"role": "assistant", "content": "loop"}],
                        )
                    return Reply(
                        "",
                        [Call("read-1", "read_file", {"path": "hello.txt"})],
                        [{"role": "assistant", "content": "读取 hello.txt"}],
                        Usage(30, 12),
                        10,
                    )
                if str(history[0].get("content", "")).startswith("触发上限"):
                    return Reply(
                        "",
                        [Call(f"loop-{len(history)}", "runtime_version", {})],
                        [{"role": "assistant", "content": "still looping"}],
                    )
                tool_out = str(last.get("content", ""))
                chunks = ["读取成功：", tool_out]
                for chunk in chunks:
                    if on_text is not None:
                        on_text(chunk)
                full = "".join(chunks)
                return Reply(full, [], [{"role": "assistant", "content": full}], Usage(40, 15), 12)

            harness = _PipeAcpHarness(default_workspace=root, complete=complete, model="test-model")
            try:
                # 1) initialize 握手与能力声明
                harness.send({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
                init_resp, _, _ = harness.read_until_id(1)
                result = init_resp["result"]
                self.assertEqual(result["protocolVersion"], ACP_PROTOCOL_VERSION)
                self.assertEqual(
                    result["agentInfo"],
                    {"name": ACP_AGENT_NAME, "title": ACP_AGENT_TITLE, "version": ACP_AGENT_VERSION},
                )
                self.assertTrue(result["agentCapabilities"]["loadSession"])
                self.assertEqual(
                    result["agentCapabilities"]["promptCapabilities"],
                    {"embeddedContext": True, "image": False, "audio": False},
                )
                self.assertEqual(result["agentCapabilities"]["sessionCapabilities"], {"list": {}})
                self.assertEqual(result["authMethods"], [])

                # 2) session/new
                harness.send({"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": str(root)}})
                new_resp, _, _ = harness.read_until_id(2)
                sid = new_resp["result"]["sessionId"]
                self.assertTrue(sid)

                # 3) session/prompt（含 text + embedded resource 块，验证流式 chunk + tool_call + tool_call_update）
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 3,
                        "method": "session/prompt",
                        "params": {
                            "sessionId": sid,
                            "prompt": [
                                {"type": "text", "text": "请检查文件"},
                                {"type": "resource", "resource": {"uri": "file:///ctx.txt", "text": "上下文"}},
                            ],
                        },
                    }
                )
                prompt_resp, updates, perms = harness.read_until_id(3)
                self.assertEqual(prompt_resp["result"], {"stopReason": STOP_REASON_END_TURN})
                self.assertEqual(perms, [])

                tool_calls = [u for u in updates if u.get("sessionUpdate") == "tool_call"]
                tool_updates = [u for u in updates if u.get("sessionUpdate") == "tool_call_update"]
                text_chunks = [u for u in updates if u.get("sessionUpdate") == "agent_message_chunk"]

                self.assertEqual(len(tool_calls), 1)
                self.assertEqual(tool_calls[0]["toolCallId"], "read-1")
                self.assertEqual(tool_calls[0]["name"], "read_file")
                self.assertEqual(tool_calls[0]["kind"], "read")
                self.assertEqual(tool_calls[0]["status"], "pending")
                self.assertEqual(tool_calls[0]["rawInput"], {"path": "hello.txt"})

                self.assertEqual(len(tool_updates), 1)
                self.assertEqual(tool_updates[0]["toolCallId"], "read-1")
                self.assertEqual(tool_updates[0]["status"], "completed")
                self.assertIn("hello acp world", tool_updates[0]["content"][0]["content"]["text"])

                self.assertGreaterEqual(len(text_chunks), 2)
                joined = "".join(u["content"]["text"] for u in text_chunks)
                self.assertIn("读取成功：", joined)
                self.assertIn("hello acp world", joined)

                # 4) 验证达到最大步数时返回 max_turn_requests
                harness.send({"jsonrpc": "2.0", "id": 4, "method": "session/new", "params": {"cwd": str(root)}})
                sid2 = harness.read_until_id(4)[0]["result"]["sessionId"]
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 5,
                        "method": "session/prompt",
                        "params": {"sessionId": sid2, "prompt": "触发上限"},
                    }
                )
                max_resp, _, _ = harness.read_until_id(5)
                self.assertEqual(max_resp["result"], {"stopReason": STOP_REASON_MAX_TURN_REQUESTS})
            finally:
                harness.close()

    def test_bidirectional_permission_allow_once_allow_always_and_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            call_seq = [0]

            def complete(history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
                last = history[-1]
                if last.get("role") == "user":
                    call_seq[0] += 1
                    filename = str(last.get("content", "")).strip()
                    return Reply(
                        "",
                        [
                            Call(
                                f"w-{call_seq[0]}",
                                "write_file",
                                {"path": filename, "content": f"data:{filename}\n"},
                            )
                        ],
                        [{"role": "assistant", "content": f"写入 {filename}"}],
                    )
                text = f"结果:{last.get('content', '')}"
                if on_text is not None:
                    on_text(text)
                return Reply(text, [], [{"role": "assistant", "content": text}])

            harness = _PipeAcpHarness(
                default_workspace=root,
                complete=complete,
                permission_timeout_seconds=0.25,
            )
            try:
                harness.send({"jsonrpc": "2.0", "id": 1, "method": "session/new", "params": {"cwd": str(root)}})
                sid = harness.read_until_id(1)[0]["result"]["sessionId"]

                # 1) allow_once：本次允许写入，并校验选项结构
                def allow_once_handler(req: dict[str, Any]) -> dict[str, Any]:
                    option_ids = [opt["optionId"] for opt in req["params"]["options"]]
                    self.assertEqual(option_ids, [OPTION_ALLOW_ONCE, OPTION_ALLOW_ALWAYS, OPTION_REJECT_ONCE])
                    self.assertEqual(req["params"]["toolCall"]["kind"], "edit")
                    return {
                        "jsonrpc": "2.0",
                        "id": req["id"],
                        "result": {"outcome": {"outcome": "selected", "optionId": OPTION_ALLOW_ONCE}},
                    }

                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 2,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "a.txt"},
                    }
                )
                resp2, _, perms2 = harness.read_until_id(2, on_permission=allow_once_handler)
                self.assertEqual(resp2["result"]["stopReason"], STOP_REASON_END_TURN)
                self.assertEqual(len(perms2), 1)
                self.assertTrue((root / "a.txt").exists())

                # 2) reject_once / cancelled / 未知 optionId / 超时 -> 全部 fail-closed，文件不得被写入！
                fail_cases: list[tuple[int, str, Any]] = [
                    (
                        3,
                        "deny-reject.txt",
                        lambda req: {
                            "jsonrpc": "2.0",
                            "id": req["id"],
                            "result": {"outcome": {"outcome": "selected", "optionId": OPTION_REJECT_ONCE}},
                        },
                    ),
                    (
                        4,
                        "deny-cancelled.txt",
                        lambda req: {
                            "jsonrpc": "2.0",
                            "id": req["id"],
                            "result": {"outcome": {"outcome": "cancelled"}},
                        },
                    ),
                    (
                        5,
                        "deny-unknown.txt",
                        lambda req: {
                            "jsonrpc": "2.0",
                            "id": req["id"],
                            "result": {"outcome": {"outcome": "selected", "optionId": "bogus_option"}},
                        },
                    ),
                    (
                        6,
                        "deny-timeout.txt",
                        lambda _req: None,  # 故意不回复，触发超时 fail-closed
                    ),
                ]
                for req_id, fname, handler in fail_cases:
                    harness.send(
                        {
                            "jsonrpc": "2.0",
                            "id": req_id,
                            "method": "session/prompt",
                            "params": {"sessionId": sid, "prompt": fname},
                        }
                    )
                    resp, updates, perms = harness.read_until_id(req_id, on_permission=handler)
                    self.assertEqual(resp["result"]["stopReason"], STOP_REASON_END_TURN)
                    self.assertEqual(len(perms), 1)
                    self.assertFalse((root / fname).exists(), f"{fname} 不应被写入")
                    tool_upd = [u for u in updates if u.get("sessionUpdate") == "tool_call_update"][-1]
                    self.assertEqual(tool_upd["status"], "failed")

                # 3) allow_always：首次弹窗并写入 b.txt，第二次同工具写入 c.txt 不再弹窗
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 7,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "b.txt"},
                    }
                )
                resp7, _, perms7 = harness.read_until_id(
                    7,
                    on_permission=lambda req: {
                        "jsonrpc": "2.0",
                        "id": req["id"],
                        "result": {"outcome": {"outcome": "selected", "optionId": OPTION_ALLOW_ALWAYS}},
                    },
                )
                self.assertEqual(resp7["result"]["stopReason"], STOP_REASON_END_TURN)
                self.assertEqual(len(perms7), 1)
                self.assertTrue((root / "b.txt").exists())

                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 8,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "c.txt"},
                    }
                )
                resp8, _, perms8 = harness.read_until_id(8)
                self.assertEqual(resp8["result"]["stopReason"], STOP_REASON_END_TURN)
                self.assertEqual(perms8, [], "allow_always 后同类工具不应重复弹出权限审批")
                self.assertTrue((root / "c.txt").exists())
            finally:
                harness.close()

    def test_session_list_and_load_across_fresh_server_instance(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            session_dir = root / "saved-sessions"

            def complete(history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
                user_msgs = [
                    m["content"]
                    for m in history
                    if m.get("role") == "user" and isinstance(m.get("content"), str)
                ]
                reply_text = f"已收到共 {len(user_msgs)} 轮，最新提问：{user_msgs[-1]}"
                if on_text is not None:
                    on_text(reply_text)
                return Reply(reply_text, [], [{"role": "assistant", "content": reply_text}], Usage(20, 10), 8)

            # 第一个 AcpServer 实例：创建会话并完成一轮对话后关闭
            first = _PipeAcpHarness(default_workspace=root, session_dir=session_dir, complete=complete)
            try:
                first.send({"jsonrpc": "2.0", "id": 1, "method": "session/new", "params": {"cwd": str(root)}})
                sid = first.read_until_id(1)[0]["result"]["sessionId"]

                first.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 2,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": [{"type": "text", "text": "记住暗语 alpha-42"}]},
                    }
                )
                prompt_resp, _, _ = first.read_until_id(2)
                self.assertEqual(prompt_resp["result"]["stopReason"], STOP_REASON_END_TURN)
            finally:
                first.close()

            # 全新的第二个 AcpServer 实例：session/list -> session/load 回放历史 -> 继续多轮对话
            second = _PipeAcpHarness(default_workspace=root, session_dir=session_dir, complete=complete)
            try:
                second.send({"jsonrpc": "2.0", "id": 10, "method": "session/list", "params": {"cwd": str(root)}})
                list_resp, _, _ = second.read_until_id(10)
                sessions = list_resp["result"]["sessions"]
                self.assertEqual(len(sessions), 1)
                self.assertEqual(sessions[0]["sessionId"], sid)
                self.assertEqual(sessions[0]["cwd"], str(root.resolve()))
                self.assertIn("记住暗语 alpha-42", sessions[0]["title"])
                self.assertTrue(sessions[0]["updatedAt"])

                second.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 11,
                        "method": "session/load",
                        "params": {"sessionId": sid, "cwd": str(root)},
                    }
                )
                load_resp, replay_updates, _ = second.read_until_id(11)
                self.assertEqual(load_resp["result"], {"sessionId": sid})
                self.assertEqual(
                    [(u["sessionUpdate"], u["content"]["text"]) for u in replay_updates],
                    [
                        ("user_message_chunk", "记住暗语 alpha-42"),
                        ("agent_message_chunk", "已收到共 1 轮，最新提问：记住暗语 alpha-42"),
                    ],
                )

                # 继续在同一恢复会话内发起第二轮对话，验证历史已衔接
                second.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 12,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": [{"type": "text", "text": "第二轮追问"}]},
                    }
                )
                cont_resp, cont_updates, _ = second.read_until_id(12)
                self.assertEqual(cont_resp["result"]["stopReason"], STOP_REASON_END_TURN)
                streamed = "".join(
                    u["content"]["text"] for u in cont_updates if u.get("sessionUpdate") == "agent_message_chunk"
                )
                self.assertIn("已收到共 2 轮", streamed)
            finally:
                second.close()

    def test_session_cancel_interrupts_inflight_permission_wait(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            session_dir = root / "sessions"
            turn_count = [0]

            def complete(history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
                last = history[-1]
                if last.get("role") == "user" and str(last.get("content", "")) == "先保存第一轮":
                    turn_count[0] += 1
                    txt = "第一轮完成"
                    if on_text is not None:
                        on_text(txt)
                    return Reply(txt, [], [{"role": "assistant", "content": txt}])
                return Reply(
                    "",
                    [Call("w-cancel", "write_file", {"path": "should-not-exist.txt", "content": "nope"})],
                    [{"role": "assistant", "content": "等待审批写入"}],
                )

            harness = _PipeAcpHarness(
                default_workspace=root,
                session_dir=session_dir,
                complete=complete,
                permission_timeout_seconds=30.0,
            )
            try:
                harness.send({"jsonrpc": "2.0", "id": 1, "method": "session/new", "params": {"cwd": str(root)}})
                sid = harness.read_until_id(1)[0]["result"]["sessionId"]

                # 先落盘一轮有效历史
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 2,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "先保存第一轮"},
                    }
                )
                self.assertEqual(harness.read_until_id(2)[0]["result"]["stopReason"], STOP_REASON_END_TURN)
                saved_before = SessionStore(session_dir).load(sid)

                # 发起会触发 session/request_permission 的 prompt，在收到审批请求时立即发送 session/cancel 通知
                started = time.monotonic()
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 3,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "写入文件"},
                    }
                )

                def cancel_on_permission(_req: dict[str, Any]) -> None:
                    harness.send({"jsonrpc": "2.0", "method": "session/cancel", "params": {"sessionId": sid}})
                    return None

                cancel_resp, _, perms = harness.read_until_id(3, on_permission=cancel_on_permission)
                elapsed = time.monotonic() - started
                self.assertEqual(len(perms), 1)
                self.assertEqual(cancel_resp["result"], {"stopReason": STOP_REASON_CANCELLED})
                self.assertLess(elapsed, 3.0, "session/cancel 应立即唤醒权限等待而非等待 30s 超时")
                self.assertFalse((root / "should-not-exist.txt").exists())
                # 取消后磁盘会话记录完好无损
                self.assertEqual(SessionStore(session_dir).load(sid), saved_before)
            finally:
                harness.close()

    def test_session_close_mcp_cleanup_jsonrpc_errors_cli_flag_and_demo(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            mcp_script = root / "mock_acp_mcp.py"
            mcp_script.write_text(_MOCK_ACP_MCP_SCRIPT, encoding="utf-8")

            def complete(history: list[dict[str, Any]], on_text: TextCallback | None) -> Reply:
                last = history[-1]
                if last.get("role") == "user":
                    return Reply(
                        "",
                        [Call("mcp-1", "mcp__acp_demo__ping", {})],
                        [{"role": "assistant", "content": "call mcp ping"}],
                    )
                txt = f"mcp={last.get('content', '')}"
                if on_text is not None:
                    on_text(txt)
                return Reply(txt, [], [{"role": "assistant", "content": txt}])

            harness = _PipeAcpHarness(default_workspace=root, complete=complete)
            try:
                # 1) 非法 JSON -> -32700 Parse error
                harness.send_raw("{not valid json\n")
                parse_err = harness.read_frame()
                self.assertIsNone(parse_err["id"])
                self.assertEqual(parse_err["error"]["code"], JSONRPC_PARSE_ERROR)

                # 2) 未知方法 -> -32601 Method not found
                harness.send({"jsonrpc": "2.0", "id": 100, "method": "no/such_method", "params": {}})
                nf_err, _, _ = harness.read_until_id(100)
                self.assertEqual(nf_err["error"]["code"], JSONRPC_METHOD_NOT_FOUND)

                # 3) 创建带会话级 mcpServers 的会话，调用 MCP 工具，再 session/close 清理
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 101,
                        "method": "session/new",
                        "params": {
                            "cwd": str(root),
                            "mcpServers": [
                                {
                                    "name": "acp_demo",
                                    "command": sys.executable,
                                    "args": [str(mcp_script)],
                                    "env": [{"name": "DEMO", "value": "1"}],
                                }
                            ],
                        },
                    }
                )
                sid = harness.read_until_id(101)[0]["result"]["sessionId"]

                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 102,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "ping"},
                    }
                )
                p_resp, p_updates, _ = harness.read_until_id(102)
                self.assertEqual(p_resp["result"]["stopReason"], STOP_REASON_END_TURN)
                streamed = "".join(
                    u["content"]["text"] for u in p_updates if u.get("sessionUpdate") == "agent_message_chunk"
                )
                self.assertEqual(streamed, "mcp=pong")

                harness.send({"jsonrpc": "2.0", "id": 103, "method": "session/close", "params": {"sessionId": sid}})
                close_resp, _, _ = harness.read_until_id(103)
                self.assertEqual(close_resp["result"], {})

                # 关闭后继续对该 sessionId 发 prompt 应返回 -32602 Invalid params
                harness.send(
                    {
                        "jsonrpc": "2.0",
                        "id": 104,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": "after close"},
                    }
                )
                closed_err, _, _ = harness.read_until_id(104)
                self.assertEqual(closed_err["error"]["code"], JSONRPC_INVALID_PARAMS)
            finally:
                harness.close()

        # 4) 验证 --acp CLI 参数解析与无参离线演示包含 Stage 7 ACP 回环输出
        parser = build_arg_parser()
        self.assertFalse(parser.parse_args(["--local", "chat"]).acp)
        acp_args = parser.parse_args(["--local", "chat", "--acp", "--auto-approve"])
        self.assertTrue(acp_args.acp)
        self.assertTrue(acp_args.auto_approve)

        demo_out = io.StringIO()
        with patch("sys.stdout", demo_out):
            run_offline_demo()
        rendered = demo_out.getvalue()
        self.assertIn("ACP v1 回环演示", rendered)
        self.assertIn("request_permission=1 次", rendered)
        self.assertIn("stopReason=end_turn", rendered)
        self.assertIn("session/close=ok", rendered)


if __name__ == "__main__":
    unittest.main()
