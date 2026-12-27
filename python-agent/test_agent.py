from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import platform
import sys
import tempfile
import threading
from typing import Any
import unittest
from unittest.mock import patch

from agent import Agent, AuditEvent, Call, JsonlAuditLogger, MAX_STEPS, Reply, SessionUsage, TextCallback, Usage
from client import (
    ApiClientError,
    Client,
    DEFAULT_LOCAL_API_KEY,
    DEFAULT_LOCAL_BASE_URL,
    DEFAULT_LOCAL_MODEL,
    PROTOCOLS,
    _is_loopback_url,
    normalize_base_url,
)
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    execute_tool,
    resolve_workspace_path,
)


class _MockApiServer:
    """本地回环 HTTP 模拟服务，用于零密钥端到端测试真实 OpenAI / Anthropic 官方 SDK。"""

    def __init__(self) -> None:
        self.requests: list[tuple[str, dict[str, Any]]] = []
        self.force_401 = False
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, _format: str, *_args: Any) -> None:
                return

            def _send_json(self, status: int, payload: dict[str, Any]) -> None:
                body = json.dumps(payload).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def _send_sse(self, frames: list[str]) -> None:
                body = "".join(frames).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length).decode("utf-8")
                body = json.loads(raw) if raw else {}
                outer.requests.append((self.path, body))

                if outer.force_401:
                    self._send_json(401, {"error": {"message": "Invalid API key", "type": "authentication_error"}})
                    return

                if self.path == "/v1/chat/completions":
                    self._handle_chat(body)
                elif self.path == "/v1/responses":
                    self._handle_responses(body)
                elif self.path == "/v1/messages":
                    self._handle_anthropic(body)
                else:
                    self._send_json(404, {"error": {"message": "not found"}})

            def _handle_chat(self, body: dict[str, Any]) -> None:
                has_tool = any(m.get("role") == "tool" for m in body.get("messages", []))
                stream = bool(body.get("stream"))
                if not stream:
                    if not has_tool:
                        self._send_json(
                            200,
                            {
                                "id": "chatcmpl-1",
                                "object": "chat.completion",
                                "created": 1,
                                "model": body["model"],
                                "choices": [
                                    {
                                        "index": 0,
                                        "finish_reason": "tool_calls",
                                        "message": {
                                            "role": "assistant",
                                            "content": None,
                                            "tool_calls": [
                                                {
                                                    "id": "call_1",
                                                    "type": "function",
                                                    "function": {"name": "runtime_version", "arguments": "{}"},
                                                }
                                            ],
                                        },
                                    }
                                ],
                                "usage": {"prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18},
                            },
                        )
                        return
                    tool_text = body["messages"][-1]["content"]
                    self._send_json(
                        200,
                        {
                            "id": "chatcmpl-2",
                            "object": "chat.completion",
                            "created": 2,
                            "model": body["model"],
                            "choices": [
                                {
                                    "index": 0,
                                    "finish_reason": "stop",
                                    "message": {"role": "assistant", "content": f"Python={tool_text}"},
                                }
                            ],
                            "usage": {"prompt_tokens": 20, "completion_tokens": 5, "total_tokens": 25},
                        },
                    )
                    return

                if not has_tool:
                    chunks = [
                        {
                            "id": "chatcmpl-s1",
                            "object": "chat.completion.chunk",
                            "created": 1,
                            "model": body["model"],
                            "choices": [
                                {
                                    "index": 0,
                                    "delta": {
                                        "role": "assistant",
                                        "tool_calls": [
                                            {
                                                "index": 0,
                                                "id": "call_s1",
                                                "type": "function",
                                                "function": {"name": "runtime_version", "arguments": "{"},
                                            }
                                        ],
                                    },
                                    "finish_reason": None,
                                }
                            ],
                        },
                        {
                            "id": "chatcmpl-s1",
                            "object": "chat.completion.chunk",
                            "created": 1,
                            "model": body["model"],
                            "choices": [
                                {
                                    "index": 0,
                                    "delta": {
                                        "tool_calls": [
                                            {"index": 0, "function": {"arguments": "}"}},
                                        ]
                                    },
                                    "finish_reason": "tool_calls",
                                }
                            ],
                        },
                        {
                            "id": "chatcmpl-s1",
                            "object": "chat.completion.chunk",
                            "created": 1,
                            "model": body["model"],
                            "choices": [],
                            "usage": {"prompt_tokens": 15, "completion_tokens": 6, "total_tokens": 21},
                        },
                    ]
                else:
                    tool_text = body["messages"][-1]["content"]
                    chunks = [
                        {
                            "id": "chatcmpl-s2",
                            "object": "chat.completion.chunk",
                            "created": 2,
                            "model": body["model"],
                            "choices": [{"index": 0, "delta": {"content": "版本:"}, "finish_reason": None}],
                        },
                        {
                            "id": "chatcmpl-s2",
                            "object": "chat.completion.chunk",
                            "created": 2,
                            "model": body["model"],
                            "choices": [{"index": 0, "delta": {"content": tool_text}, "finish_reason": "stop"}],
                        },
                        {
                            "id": "chatcmpl-s2",
                            "object": "chat.completion.chunk",
                            "created": 2,
                            "model": body["model"],
                            "choices": [],
                            "usage": {"prompt_tokens": 22, "completion_tokens": 8, "total_tokens": 30},
                        },
                    ]
                frames = [f"data: {json.dumps(c)}\n\n" for c in chunks] + ["data: [DONE]\n\n"]
                self._send_sse(frames)

            def _handle_responses(self, body: dict[str, Any]) -> None:
                items = body.get("input", [])
                has_tool = any(item.get("type") == "function_call_output" for item in items)
                stream = bool(body.get("stream"))
                if not has_tool:
                    resp_obj: dict[str, Any] = {
                        "id": "resp_1",
                        "object": "response",
                        "created_at": 1,
                        "status": "completed",
                        "model": body["model"],
                        "output": [
                            {
                                "id": "fc_1",
                                "type": "function_call",
                                "call_id": "call_r1",
                                "name": "runtime_version",
                                "arguments": "{}",
                                "status": "completed",
                            }
                        ],
                        "usage": {
                            "input_tokens": 13,
                            "output_tokens": 9,
                            "total_tokens": 22,
                            "input_tokens_details": {"cached_tokens": 0},
                            "output_tokens_details": {"reasoning_tokens": 0},
                        },
                        "parallel_tool_calls": True,
                        "tools": [],
                        "tool_choice": "auto",
                        "temperature": 1.0,
                        "top_p": 1.0,
                        "error": None,
                        "incomplete_details": None,
                        "instructions": None,
                        "metadata": {},
                    }
                    if not stream:
                        self._send_json(200, resp_obj)
                        return
                    ev = {"type": "response.completed", "sequence_number": 0, "response": resp_obj}
                    self._send_sse([f"event: response.completed\ndata: {json.dumps(ev)}\n\n"])
                    return

                tool_text = items[-1]["output"]
                final_text = f"Resp={tool_text}"
                resp_obj = {
                    "id": "resp_2",
                    "object": "response",
                    "created_at": 2,
                    "status": "completed",
                    "model": body["model"],
                    "output": [
                        {
                            "id": "msg_1",
                            "type": "message",
                            "role": "assistant",
                            "status": "completed",
                            "content": [{"type": "output_text", "text": final_text, "annotations": []}],
                        }
                    ],
                    "usage": {
                        "input_tokens": 24,
                        "output_tokens": 10,
                        "total_tokens": 34,
                        "input_tokens_details": {"cached_tokens": 0},
                        "output_tokens_details": {"reasoning_tokens": 0},
                    },
                    "parallel_tool_calls": True,
                    "tools": [],
                    "tool_choice": "auto",
                    "temperature": 1.0,
                    "top_p": 1.0,
                    "error": None,
                    "incomplete_details": None,
                    "instructions": None,
                    "metadata": {},
                }
                if not stream:
                    self._send_json(200, resp_obj)
                    return
                delta_ev = {
                    "type": "response.output_text.delta",
                    "sequence_number": 0,
                    "item_id": "msg_1",
                    "output_index": 0,
                    "content_index": 0,
                    "delta": final_text,
                    "logprobs": [],
                }
                done_ev = {"type": "response.completed", "sequence_number": 1, "response": resp_obj}
                self._send_sse(
                    [
                        f"event: response.output_text.delta\ndata: {json.dumps(delta_ev)}\n\n",
                        f"event: response.completed\ndata: {json.dumps(done_ev)}\n\n",
                    ]
                )

            def _handle_anthropic(self, body: dict[str, Any]) -> None:
                messages = body.get("messages", [])
                last_content = messages[-1]["content"] if messages else ""
                has_tool = isinstance(last_content, list)
                stream = bool(body.get("stream"))
                if not has_tool:
                    msg_obj: dict[str, Any] = {
                        "id": "msg_a1",
                        "type": "message",
                        "role": "assistant",
                        "model": body["model"],
                        "content": [
                            {"type": "tool_use", "id": "toolu_1", "name": "runtime_version", "input": {}}
                        ],
                        "stop_reason": "tool_use",
                        "stop_sequence": None,
                        "usage": {"input_tokens": 17, "output_tokens": 11},
                    }
                    if not stream:
                        self._send_json(200, msg_obj)
                        return
                    frames = [
                        "event: message_start\ndata: "
                        + json.dumps(
                            {
                                "type": "message_start",
                                "message": {
                                    **msg_obj,
                                    "content": [],
                                    "stop_reason": None,
                                    "usage": {"input_tokens": 17, "output_tokens": 1},
                                },
                            }
                        )
                        + "\n\n",
                        "event: content_block_start\ndata: "
                        + json.dumps(
                            {
                                "type": "content_block_start",
                                "index": 0,
                                "content_block": {
                                    "type": "tool_use",
                                    "id": "toolu_1",
                                    "name": "runtime_version",
                                    "input": {},
                                },
                            }
                        )
                        + "\n\n",
                        "event: content_block_delta\ndata: "
                        + json.dumps(
                            {
                                "type": "content_block_delta",
                                "index": 0,
                                "delta": {"type": "input_json_delta", "partial_json": "{}"},
                            }
                        )
                        + "\n\n",
                        'event: content_block_stop\ndata: {"type": "content_block_stop", "index": 0}\n\n',
                        "event: message_delta\ndata: "
                        + json.dumps(
                            {
                                "type": "message_delta",
                                "delta": {"stop_reason": "tool_use", "stop_sequence": None},
                                "usage": {"output_tokens": 11},
                            }
                        )
                        + "\n\n",
                        'event: message_stop\ndata: {"type": "message_stop"}\n\n',
                    ]
                    self._send_sse(frames)
                    return

                tool_text = last_content[0]["content"]
                final_text = f"Claude={tool_text}"
                msg_obj = {
                    "id": "msg_a2",
                    "type": "message",
                    "role": "assistant",
                    "model": body["model"],
                    "content": [{"type": "text", "text": final_text}],
                    "stop_reason": "end_turn",
                    "stop_sequence": None,
                    "usage": {"input_tokens": 25, "output_tokens": 12},
                }
                if not stream:
                    self._send_json(200, msg_obj)
                    return
                frames = [
                    "event: message_start\ndata: "
                    + json.dumps(
                        {
                            "type": "message_start",
                            "message": {
                                **msg_obj,
                                "content": [],
                                "stop_reason": None,
                                "usage": {"input_tokens": 25, "output_tokens": 1},
                            },
                        }
                    )
                    + "\n\n",
                    "event: content_block_start\ndata: "
                    + json.dumps(
                        {
                            "type": "content_block_start",
                            "index": 0,
                            "content_block": {"type": "text", "text": ""},
                        }
                    )
                    + "\n\n",
                    "event: content_block_delta\ndata: "
                    + json.dumps(
                        {
                            "type": "content_block_delta",
                            "index": 0,
                            "delta": {"type": "text_delta", "text": final_text},
                        }
                    )
                    + "\n\n",
                    'event: content_block_stop\ndata: {"type": "content_block_stop", "index": 0}\n\n',
                    "event: message_delta\ndata: "
                    + json.dumps(
                        {
                            "type": "message_delta",
                            "delta": {"stop_reason": "end_turn", "stop_sequence": None},
                            "usage": {"output_tokens": 12},
                        }
                    )
                    + "\n\n",
                    'event: message_stop\ndata: {"type": "message_stop"}\n\n',
                ]
                self._send_sse(frames)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    def __enter__(self) -> "_MockApiServer":
        self.thread.start()
        return self

    def __exit__(self, *_exc: object) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2)


class AgentTests(unittest.TestCase):
    def test_models_init_and_equality(self) -> None:
        call_a = Call("1", "runtime_version", {})
        call_b = Call("1", "runtime_version", {})
        self.assertEqual(call_a, call_b)
        self.assertEqual(call_a.id, "1")
        self.assertIn("runtime_version", repr(call_a))

        usage = Usage(10, 5)
        self.assertEqual(usage.total_tokens, 15)
        reply_a = Reply("ok", [call_a], [{"role": "assistant", "content": "ok"}], usage=usage, duration_ms=12)
        reply_b = Reply(
            "ok",
            [call_b],
            [{"role": "assistant", "content": "ok"}],
            usage=Usage(10, 5, 15),
            duration_ms=12,
        )
        self.assertEqual(reply_a, reply_b)

        client = Client("chat", "http://127.0.0.1:18354/v1", "local/qwen4")
        self.assertEqual(client.key, "")
        self.assertFalse(client.require_tool)
        self.assertEqual(client.timeout, 120.0)
        self.assertEqual(client.max_retries, 3)

        req = ApprovalRequest("write_file", "write", "写入文件 a.txt", {"path": "a.txt"})
        self.assertIn("write_file", repr(req))

    def test_history_and_rollback(self) -> None:
        def fake(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            if history[-1]["content"] == "失败":
                raise ValueError("连接中断")
            return Reply("ok", [], [{"role": "assistant", "content": "ok"}], usage=Usage(10, 4), duration_ms=20)

        agent = Agent("chat", fake)
        agent.send("第一轮")
        with self.assertRaises(ValueError):
            agent.send("失败")
        agent.send("第二轮")
        self.assertEqual(len(agent.history), 4)
        self.assertEqual(agent.usage, SessionUsage(2, 20, 8, 28, 40))
        agent.reset()
        self.assertEqual(agent.history, [])
        self.assertEqual(agent.usage, SessionUsage())

    def test_limit_and_unknown_tool(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            text, is_error = execute_tool("unknown_tool", {}, root)
            self.assertTrue(is_error)
            self.assertIn("未知工具", text)

            call = Call("x", "runtime_version", {})

            def always_call(_history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                return Reply("", [call], [])

            agent = Agent("chat", always_call, workspace_root=root)
            with self.assertRaisesRegex(RuntimeError, str(MAX_STEPS)):
                agent.send("循环")
            self.assertFalse(agent.history)

    def test_all_six_tools(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            (root / ".hidden").write_text("secret", encoding="utf-8")
            (root / "b.txt").write_text("line1\nline2\nline3\n", encoding="utf-8")
            (root / "adir").mkdir()

            ver, err = execute_tool("runtime_version", {}, root)
            self.assertFalse(err)
            self.assertEqual(ver, platform.python_version())

            listed, err = execute_tool("list_files", {}, root)
            self.assertFalse(err)
            self.assertEqual(listed, "adir/\nb.txt")

            read_out, err = execute_tool("read_file", {"path": "b.txt", "offset": 2, "limit": 1}, root)
            self.assertFalse(err)
            self.assertIn("2: line2", read_out)
            self.assertIn("截断", read_out)

            (root / "big.txt").write_text(("abcdefghij\n" * 3000), encoding="utf-8")
            big_out, err = execute_tool("read_file", {"path": "big.txt", "offset": 1, "limit": 3000}, root)
            self.assertFalse(err)
            self.assertIn("截断", big_out)
            self.assertLess(len(big_out.encode("utf-8")), 17 * 1024)

            write_out, err = execute_tool("write_file", {"path": "nested/new.txt", "content": "hello world\n"}, root)
            self.assertFalse(err)
            self.assertIn("nested/new.txt", write_out)
            self.assertEqual((root / "nested" / "new.txt").read_text(encoding="utf-8"), "hello world\n")

            edit_out, err = execute_tool(
                "edit_file",
                {"path": "nested/new.txt", "old_text": "world", "new_text": "python"},
                root,
            )
            self.assertFalse(err)
            self.assertIn("替换 1 处", edit_out)
            self.assertEqual((root / "nested" / "new.txt").read_text(encoding="utf-8"), "hello python\n")

            shell_out, err = execute_tool("shell", {"command": "pwd"}, root)
            self.assertFalse(err)
            self.assertIn("退出码: 0", shell_out)
            self.assertIn(str(root), shell_out)

    def test_workspace_sandbox_rejects_traversal_and_symlinks(self) -> None:
        with tempfile.TemporaryDirectory() as outer_dir:
            outer = Path(outer_dir).resolve()
            workspace = outer / "workspace"
            workspace.mkdir()
            outside_file = outer / "secret.txt"
            outside_file.write_text("top-secret", encoding="utf-8")
            outside_sub = outer / "outside_dir"
            outside_sub.mkdir()

            with self.assertRaises(ValueError):
                resolve_workspace_path(workspace, "../secret.txt")
            _, err = execute_tool("read_file", {"path": "../secret.txt"}, workspace)
            self.assertTrue(err)

            with self.assertRaises(ValueError):
                resolve_workspace_path(workspace, str(outside_file))
            _, err = execute_tool("write_file", {"path": str(outer / "pwn.txt"), "content": "bad"}, workspace)
            self.assertTrue(err)
            self.assertFalse((outer / "pwn.txt").exists())

            file_link = workspace / "link_file.txt"
            os.symlink(outside_file, file_link)
            _, err = execute_tool("read_file", {"path": "link_file.txt"}, workspace)
            self.assertTrue(err)

            dir_link = workspace / "link_dir"
            os.symlink(outside_sub, dir_link)
            _, err = execute_tool("write_file", {"path": "link_dir/new_sub/evil.txt", "content": "bad"}, workspace)
            self.assertTrue(err)
            self.assertFalse((outside_sub / "new_sub").exists())

    def test_edit_file_zero_and_multi_match_errors(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            sample = root / "dup.txt"
            sample.write_text("foo bar foo\n", encoding="utf-8")

            msg0, err0 = execute_tool("edit_file", {"path": "dup.txt", "old_text": "baz", "new_text": "x"}, root)
            self.assertTrue(err0)
            self.assertIn("未找到", msg0)

            msg2, err2 = execute_tool("edit_file", {"path": "dup.txt", "old_text": "foo", "new_text": "x"}, root)
            self.assertTrue(err2)
            self.assertIn("2 处", msg2)

            msg_empty, err_empty = execute_tool("edit_file", {"path": "dup.txt", "old_text": "", "new_text": "x"}, root)
            self.assertTrue(err_empty)
            self.assertIn("不能为空", msg_empty)

            self.assertEqual(sample.read_text(encoding="utf-8"), "foo bar foo\n")

    def test_shell_timeout_and_output_truncation(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            py = sys.executable

            timeout_msg, timeout_err = execute_tool(
                "shell",
                {"command": f'"{py}" -c "import time; time.sleep(3)"', "timeout_seconds": 1},
                root,
            )
            self.assertTrue(timeout_err)
            self.assertIn("超时", timeout_msg)

            big_msg, big_err = execute_tool(
                "shell",
                {"command": f'"{py}" -c "print(\'A\' * 20000)"'},
                root,
            )
            self.assertFalse(big_err)
            self.assertIn("已截断", big_msg)
            self.assertLess(len(big_msg.encode("utf-8")), 9 * 1024)

    def test_approval_allow_once_allow_session_and_reset(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            prompts: list[str] = []
            decisions = iter([DECISION_ALLOW_ONCE, DECISION_ALLOW_SESSION, DECISION_ALLOW_ONCE])

            def approver(request: ApprovalRequest) -> str:
                prompts.append(request.tool_name)
                return next(decisions)

            def make_complete(call: Call):
                called = False

                def complete(_history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                    nonlocal called
                    if not called:
                        called = True
                        return Reply("", [call], [{"role": "assistant", "content": "call"}])
                    return Reply("done", [], [{"role": "assistant", "content": "done"}])

                return complete

            agent = Agent("chat", make_complete(Call("c0", "list_files", {})), workspace_root=root, approver=approver)
            self.assertEqual(agent.send("列出文件"), "done")
            self.assertEqual(prompts, [])

            agent.complete = make_complete(Call("c1", "write_file", {"path": "a.txt", "content": "1"}))
            self.assertEqual(agent.send("写 a"), "done")
            self.assertEqual(prompts, ["write_file"])

            agent.complete = make_complete(Call("c2", "write_file", {"path": "b.txt", "content": "2"}))
            self.assertEqual(agent.send("写 b"), "done")
            self.assertEqual(prompts, ["write_file", "write_file"])

            agent.complete = make_complete(Call("c3", "write_file", {"path": "c.txt", "content": "3"}))
            self.assertEqual(agent.send("写 c"), "done")
            self.assertEqual(prompts, ["write_file", "write_file"])
            self.assertTrue((root / "c.txt").exists())

            agent.reset()
            agent.complete = make_complete(Call("c4", "write_file", {"path": "d.txt", "content": "4"}))
            self.assertEqual(agent.send("写 d"), "done")
            self.assertEqual(prompts, ["write_file", "write_file", "write_file"])

    def test_approval_deny_fail_closed_and_jsonl_audit_log(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            audit_file = root / "logs" / "audit.jsonl"
            seen_tool_results: list[dict[str, Any]] = []
            step = 0

            def complete_flow(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal step
                step += 1
                if step == 1:
                    calls = [
                        Call("a1", "write_file", {"path": "ok.txt", "content": "allowed"}),
                        Call("a2", "edit_file", {"path": "ok.txt", "old_text": "allowed", "new_text": "blocked"}),
                    ]
                    return Reply("", calls, [{"role": "assistant", "content": [{"type": "tool_use"}]}])
                seen_tool_results.extend(history[-1]["content"])
                return Reply("已按审批执行。", [], [{"role": "assistant", "content": "已按审批执行。"}])

            def approver(request: ApprovalRequest) -> str:
                return DECISION_ALLOW_ONCE if request.tool_name == "write_file" else DECISION_DENY

            agent = Agent(
                "anthropic",
                complete_flow,
                workspace_root=root,
                approver=approver,
                audit_logger=JsonlAuditLogger(audit_file),
            )
            self.assertEqual(agent.send("测试审批与审计"), "已按审批执行。")
            self.assertEqual((root / "ok.txt").read_text(encoding="utf-8"), "allowed")
            self.assertFalse(seen_tool_results[0]["is_error"])
            self.assertTrue(seen_tool_results[1]["is_error"])
            self.assertIn("用户拒绝", seen_tool_results[1]["content"])

            lines = audit_file.read_text(encoding="utf-8").splitlines()
            self.assertEqual(len(lines), 2)
            first_rec = json.loads(lines[0])
            second_rec = json.loads(lines[1])
            self.assertEqual(first_rec["tool_name"], "write_file")
            self.assertEqual(first_rec["decision"], DECISION_ALLOW_ONCE)
            self.assertFalse(first_rec["error"])
            self.assertEqual(second_rec["tool_name"], "edit_file")
            self.assertEqual(second_rec["decision"], DECISION_DENY)
            self.assertTrue(second_rec["error"])

            # fail-closed：未提供 approver 时拒绝执行
            step = 0
            seen_tool_results.clear()
            fail_closed = Agent("anthropic", complete_flow, workspace_root=root, approver=None)
            fail_closed.send("无审批器")
            self.assertTrue(seen_tool_results[0]["is_error"])
            self.assertTrue(seen_tool_results[1]["is_error"])

    def test_client_build_params_includes_all_six_tools(self) -> None:
        expected_names = {"runtime_version", "list_files", "read_file", "write_file", "edit_file", "shell"}
        history = [{"role": "user", "content": "hi"}]
        for protocol in PROTOCOLS:
            base = "http://127.0.0.1:18354" if protocol == "anthropic" else "http://127.0.0.1:18354/v1"
            client = Client(protocol, base, "local/qwen4", key="local", require_tool=True)
            params = client.build_params(history)
            if protocol == "chat":
                names = {t["function"]["name"] for t in params["tools"]}
                self.assertEqual(params["tool_choice"]["function"]["name"], "runtime_version")
            else:
                names = {t["name"] for t in params["tools"]}
                self.assertEqual(params["tool_choice"]["name"], "runtime_version")
            self.assertEqual(names, expected_names)

    def test_official_sdk_end_to_end_with_local_http_server(self) -> None:
        expected_ver = platform.python_version()
        with _MockApiServer() as server:
            openai_base = f"http://127.0.0.1:{server.port}/v1"
            anthropic_base = f"http://127.0.0.1:{server.port}"

            cases = [
                ("chat", openai_base, False, f"Python={expected_ver}", 31, 12),
                ("chat", openai_base, True, f"版本:{expected_ver}", 37, 14),
                ("responses", openai_base, False, f"Resp={expected_ver}", 37, 19),
                ("responses", openai_base, True, f"Resp={expected_ver}", 37, 19),
                ("anthropic", anthropic_base, False, f"Claude={expected_ver}", 42, 23),
                ("anthropic", anthropic_base, True, f"Claude={expected_ver}", 42, 23),
            ]
            for protocol, base_url, streaming, expected_text, expected_in, expected_out in cases:
                with self.subTest(protocol=protocol, streaming=streaming):
                    client = Client(protocol, base_url, "test-model", key="test-key", max_retries=0)
                    events: list[AuditEvent] = []
                    agent = Agent(protocol, client.complete, audit_logger=events.append)
                    chunks: list[str] = []
                    answer = agent.send("查询版本", chunks.append if streaming else None)
                    self.assertEqual(answer, expected_text)
                    if streaming:
                        self.assertEqual("".join(chunks), expected_text)
                    self.assertEqual(agent.usage.requests, 2)
                    self.assertEqual(agent.usage.input_tokens, expected_in)
                    self.assertEqual(agent.usage.output_tokens, expected_out)
                    self.assertEqual(len(events), 1)
                    self.assertEqual(events[0].tool_name, "runtime_version")
                    self.assertEqual(events[0].decision, "auto_read_only")

            # 验证 SDK 认证异常分类
            server.force_401 = True
            bad_client = Client("chat", openai_base, "test-model", key="bad-key", max_retries=0)
            with self.assertRaises(ApiClientError) as ctx:
                bad_client.complete([{"role": "user", "content": "hi"}], None)
            self.assertEqual(ctx.exception.category, "auth")
            self.assertIn("认证失败", str(ctx.exception))

    def test_configure_local_precedence_and_cloud_key_isolation(self) -> None:
        cloud_env = {
            "OPENAI_BASE_URL": "https://cloud.openai.example/v1",
            "OPENAI_MODEL": "gpt-cloud",
            "OPENAI_API_KEY": "sk-cloud-openai-secret",
            "ANTHROPIC_BASE_URL": "https://cloud.anthropic.example",
            "ANTHROPIC_MODEL": "claude-cloud",
            "ANTHROPIC_API_KEY": "sk-cloud-anthropic-secret",
        }
        # 1) 默认值：保持 Splash 预设，且严格隔离云端环境变量与密钥
        with patch.dict(os.environ, cloud_env, clear=True):
            for protocol in PROTOCOLS:
                client = Client.configure(protocol, True)
                expected_url = "http://127.0.0.1:18354" if protocol == "anthropic" else DEFAULT_LOCAL_BASE_URL
                self.assertEqual(client.base_url, expected_url)
                self.assertEqual(client.model, DEFAULT_LOCAL_MODEL)
                self.assertEqual(client.key, DEFAULT_LOCAL_API_KEY)

        # 2) LOCAL_* 环境变量优先于默认值，且仍隔离云端密钥
        local_env = {
            **cloud_env,
            "LOCAL_BASE_URL": "http://127.0.0.1:11434/v1/",
            "LOCAL_MODEL": "qwen2.5:7b",
            "LOCAL_API_KEY": "ollama-local-key",
        }
        with patch.dict(os.environ, local_env, clear=True):
            chat_client = Client.configure("chat", True)
            self.assertEqual(chat_client.base_url, "http://127.0.0.1:11434/v1")
            self.assertEqual(chat_client.model, "qwen2.5:7b")
            self.assertEqual(chat_client.key, "ollama-local-key")

            anthropic_client = Client.configure("anthropic", True)
            self.assertEqual(anthropic_client.base_url, "http://127.0.0.1:11434")
            self.assertEqual(anthropic_client.model, "qwen2.5:7b")
            self.assertEqual(anthropic_client.key, "ollama-local-key")

            # 3) CLI 参数（--base-url / --model）优先于 LOCAL_* 环境变量
            override_chat = Client.configure(
                "chat",
                True,
                base_url="http://127.0.0.1:1234/v1",
                model="lmstudio-qwen",
            )
            self.assertEqual(override_chat.base_url, "http://127.0.0.1:1234/v1")
            self.assertEqual(override_chat.model, "lmstudio-qwen")
            self.assertEqual(override_chat.key, "ollama-local-key")

            override_anthropic = Client.configure(
                "anthropic",
                True,
                base_url="http://localhost:8000/v1/messages",
                model="vllm-claude-compat",
            )
            self.assertEqual(override_anthropic.base_url, "http://localhost:8000")
            self.assertEqual(override_anthropic.model, "vllm-claude-compat")

    def test_configure_cloud_precedence(self) -> None:
        openai_env = {
            "OPENAI_BASE_URL": "https://env.openai.example/v1/",
            "OPENAI_MODEL": "gpt-env",
            "OPENAI_API_KEY": "sk-openai-test",
        }
        with patch.dict(os.environ, openai_env, clear=True):
            env_client = Client.configure("chat", False)
            self.assertEqual(env_client.base_url, "https://env.openai.example/v1")
            self.assertEqual(env_client.model, "gpt-env")
            self.assertEqual(env_client.key, "sk-openai-test")

            cli_client = Client.configure(
                "responses",
                False,
                base_url="https://cli.openai.example/v1/responses",
                model="gpt-cli",
            )
            self.assertEqual(cli_client.base_url, "https://cli.openai.example/v1")
            self.assertEqual(cli_client.model, "gpt-cli")
            self.assertEqual(cli_client.key, "sk-openai-test")

        anthropic_env = {
            "ANTHROPIC_MESSAGES_URL": "https://env.anthropic.example/v1/messages",
            "ANTHROPIC_API_KEY": "sk-anthropic-test",
        }
        with patch.dict(os.environ, anthropic_env, clear=True):
            with self.assertRaises(ValueError):
                Client.configure("anthropic", False)

            cli_anthropic = Client.configure("anthropic", False, model="claude-cli")
            self.assertEqual(cli_anthropic.base_url, "https://env.anthropic.example")
            self.assertEqual(cli_anthropic.model, "claude-cli")
            self.assertEqual(cli_anthropic.key, "sk-anthropic-test")

            cli_anthropic_url = Client.configure(
                "anthropic",
                False,
                base_url="https://cli.anthropic.example/v1/",
                model="claude-cli",
            )
            self.assertEqual(cli_anthropic_url.base_url, "https://cli.anthropic.example")

    def test_url_normalization_and_loopback_proxy_bypass(self) -> None:
        cases = [
            ("chat", "http://127.0.0.1:18354/v1/", "http://127.0.0.1:18354/v1"),
            ("chat", "http://127.0.0.1:11434/v1", "http://127.0.0.1:11434/v1"),
            ("chat", "http://127.0.0.1:1234/v1/", "http://127.0.0.1:1234/v1"),
            ("chat", "http://127.0.0.1:8000/v1", "http://127.0.0.1:8000/v1"),
            ("chat", "http://localhost:11434/v1/chat/completions", "http://localhost:11434/v1"),
            ("responses", "http://127.0.0.1:18354/v1/responses", "http://127.0.0.1:18354/v1"),
            ("anthropic", "http://127.0.0.1:18354/v1", "http://127.0.0.1:18354"),
            ("anthropic", "http://127.0.0.1:18354/v1/", "http://127.0.0.1:18354"),
            ("anthropic", "http://127.0.0.1:18354/v1/messages", "http://127.0.0.1:18354"),
            ("anthropic", "http://127.0.0.1:18354/v1/messages/", "http://127.0.0.1:18354"),
            ("anthropic", "http://localhost:11434/v1", "http://localhost:11434"),
            ("anthropic", "https://api.anthropic.com/v1/messages", "https://api.anthropic.com"),
        ]
        for protocol, raw_url, expected in cases:
            with self.subTest(protocol=protocol, raw_url=raw_url):
                self.assertEqual(normalize_base_url(protocol, raw_url), expected)

        self.assertTrue(_is_loopback_url("http://127.0.0.1:18354/v1"))
        self.assertTrue(_is_loopback_url("http://localhost:11434/v1"))
        self.assertTrue(_is_loopback_url("http://LOCALHOST:1234/v1"))
        self.assertTrue(_is_loopback_url("http://[::1]:8000/v1"))
        self.assertFalse(_is_loopback_url("https://api.openai.com/v1"))

        # 端到端验证：即使存在失效的系统代理，127.0.0.1 与 localhost 均能绕过代理直连本地服务
        expected_ver = platform.python_version()
        proxy_env = {
            "HTTP_PROXY": "http://127.0.0.1:1",
            "HTTPS_PROXY": "http://127.0.0.1:1",
            "ALL_PROXY": "http://127.0.0.1:1",
        }
        with _MockApiServer() as server, patch.dict(os.environ, proxy_env):
            for host in ("127.0.0.1", "localhost"):
                with self.subTest(host=host, protocol="chat"):
                    chat_client = Client.configure(
                        "chat",
                        True,
                        base_url=f"http://{host}:{server.port}/v1",
                        model="local-test",
                        max_retries=0,
                    )
                    agent = Agent("chat", chat_client.complete)
                    self.assertEqual(agent.send("查询版本"), f"Python={expected_ver}")
                with self.subTest(host=host, protocol="anthropic"):
                    anthropic_client = Client.configure(
                        "anthropic",
                        True,
                        base_url=f"http://{host}:{server.port}/v1",
                        model="local-test",
                        max_retries=0,
                    )
                    agent = Agent("anthropic", anthropic_client.complete)
                    self.assertEqual(agent.send("查询版本"), f"Claude={expected_ver}")

    @unittest.skipUnless(os.getenv("SPLASH_TEST") == "1", "本机 Splash 集成测试")
    def test_splash(self) -> None:
        for protocol in PROTOCOLS:
            with self.subTest(protocol=protocol):
                client = Client.configure(protocol, True)
                agent = Agent(protocol, client.complete)
                chunks: list[str] = []
                first = agent.send("记住项目代号 MANGO-725。只回复已记住项目代号。", chunks.append)
                self.assertGreater(len(chunks), 1)
                self.assertTrue("".join(chunks).endswith(first))
                chunks.clear()
                client.require_tool = True
                prompt = (
                    "请立即调用名为 runtime_version 的工具（无需参数）。"
                    "只回答工具实际返回的版本字符串，禁止推测。"
                )
                agent.send(prompt, chunks.append)
                version = platform.python_version()
                results: list[dict[str, Any]] = []
                for msg in agent.history:
                    if msg.get("role") == "tool" or msg.get("type") == "function_call_output":
                        results.append(msg)
                    if msg.get("role") == "user" and isinstance(msg["content"], list):
                        results.extend(msg["content"])
                self.assertTrue(any(r.get("content", r.get("output")) == version for r in results))
                self.assertIn(version, "".join(chunks))
                client.require_tool = False
                self.assertIn("MANGO-725", agent.send("仅回答最初的项目代号。"))
                self.assertGreaterEqual(agent.usage.requests, 3)
                print(protocol, version, agent.usage.format_summary(), "OK")
