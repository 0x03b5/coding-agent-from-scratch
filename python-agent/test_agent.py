from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import platform
import threading
from typing import Any
import unittest

from agent import Agent, Call, MAX_STEPS, Reply
from client import AnthropicClient


class Stage1AgentTests(unittest.TestCase):
    def test_models_init_and_equality(self) -> None:
        call_a = Call("c1", "command", {"command": "runtime_version"})
        call_b = Call("c1", "command", {"command": "runtime_version"})
        self.assertEqual(call_a, call_b)
        self.assertEqual(call_a.id, "c1")
        self.assertIn("runtime_version", repr(call_a))

        reply_a = Reply("你好", [call_a], [{"role": "assistant", "content": []}])
        reply_b = Reply("你好", [call_b], [{"role": "assistant", "content": []}])
        self.assertEqual(reply_a, reply_b)

        client_a = AnthropicClient("http://127.0.0.1:18354/v1/messages", "local/qwen4")
        client_b = AnthropicClient("http://127.0.0.1:18354/v1/messages", "local/qwen4", "")
        self.assertEqual(client_a, client_b)
        self.assertIn("local/qwen4", repr(client_a))

    def test_direct_answer(self) -> None:
        def direct(_messages: list[dict[str, Any]]) -> Reply:
            return Reply("直接回答", [], [{"role": "assistant", "content": [{"type": "text", "text": "直接回答"}]}])

        agent = Agent(direct)
        self.assertEqual(agent.send("你好"), "直接回答")

    def test_tool_call_and_multi_tool_id_matching(self) -> None:
        seen_tool_blocks: list[dict[str, Any]] = []

        def fake_model(messages: list[dict[str, Any]]) -> Reply:
            if len(messages) == 1:
                calls = [
                    Call("toolu_ver", "command", {"command": "runtime_version"}),
                    Call("toolu_ls", "command", {"command": "list_files"}),
                ]
                blocks = [
                    {"type": "tool_use", "id": c.id, "name": c.name, "input": c.args}
                    for c in calls
                ]
                return Reply("", calls, [{"role": "assistant", "content": blocks}])

            tool_msg = messages[-1]
            self.assertEqual(tool_msg["role"], "user")
            seen_tool_blocks.extend(tool_msg["content"])
            ver = tool_msg["content"][0]["content"]
            return Reply(f"版本={ver}", [], [{"role": "assistant", "content": [{"type": "text", "text": f"版本={ver}"}]}])

        agent = Agent(fake_model)
        answer = agent.send("查询版本并列出文件")
        self.assertEqual(answer, f"版本={platform.python_version()}")
        self.assertEqual(len(seen_tool_blocks), 2)
        self.assertEqual(seen_tool_blocks[0]["tool_use_id"], "toolu_ver")
        self.assertEqual(seen_tool_blocks[0]["content"], platform.python_version())
        self.assertFalse(seen_tool_blocks[0]["is_error"])
        self.assertEqual(seen_tool_blocks[1]["tool_use_id"], "toolu_ls")
        self.assertFalse(seen_tool_blocks[1]["is_error"])
        self.assertIn("agent.py", seen_tool_blocks[1]["content"])

    def test_unknown_tool_and_invalid_arg_fed_back(self) -> None:
        captured: list[dict[str, Any]] = []

        def fake_model(messages: list[dict[str, Any]]) -> Reply:
            if len(messages) == 1:
                calls = [
                    Call("bad_1", "shell", {"command": "rm -rf /"}),
                    Call("bad_2", "command", {"command": "unsupported"}),
                ]
                return Reply("", calls, [{"role": "assistant", "content": []}])
            captured.extend(messages[-1]["content"])
            return Reply("已收到工具报错。", [], [{"role": "assistant", "content": []}])

        answer = Agent(fake_model).send("尝试非法调用")
        self.assertEqual(answer, "已收到工具报错。")
        self.assertEqual(len(captured), 2)
        self.assertTrue(captured[0]["is_error"])
        self.assertTrue(captured[1]["is_error"])

    def test_max_steps_overflow(self) -> None:
        loop_call = Call("loop_1", "command", {"command": "runtime_version"})
        agent = Agent(lambda _messages: Reply("", [loop_call], []))
        with self.assertRaisesRegex(RuntimeError, str(MAX_STEPS)):
            agent.send("无限循环")

    def test_anthropic_http_client_and_max_tokens_rejection(self) -> None:
        recorded_requests: list[tuple[dict[str, str], dict[str, Any]]] = []
        mode = {"value": "normal"}

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, _format: str, *_args: Any) -> None:
                return

            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length", "0"))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                headers = {
                    "anthropic-version": self.headers.get("anthropic-version", ""),
                    "x-api-key": self.headers.get("x-api-key", ""),
                }
                recorded_requests.append((headers, body))

                if mode["value"] == "max_tokens":
                    resp: dict[str, Any] = {
                        "content": [{"type": "text", "text": "截断的回复"}],
                        "stop_reason": "max_tokens",
                    }
                elif len(body["messages"]) == 1:
                    resp = {
                        "content": [
                            {
                                "type": "tool_use",
                                "id": "toolu_http_1",
                                "name": "command",
                                "input": {"command": "runtime_version"},
                            }
                        ],
                        "stop_reason": "tool_use",
                    }
                else:
                    ver = body["messages"][-1]["content"][0]["content"]
                    resp = {
                        "content": [{"type": "text", "text": f"HTTP={ver}"}],
                        "stop_reason": "end_turn",
                    }

                raw = json.dumps(resp).encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        port = server.server_address[1]
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            url = f"http://127.0.0.1:{port}/v1/messages"
            client = AnthropicClient(url, "test-model", key="secret-key")
            agent = Agent(client.complete)
            answer = agent.send("查询 Python 版本")
            self.assertEqual(answer, f"HTTP={platform.python_version()}")
            self.assertEqual(len(recorded_requests), 2)
            req_headers, req_body = recorded_requests[0]
            self.assertEqual(req_headers["anthropic-version"], "2023-06-01")
            self.assertEqual(req_headers["x-api-key"], "secret-key")
            self.assertEqual(req_body["model"], "test-model")
            self.assertEqual(req_body["tools"][0]["name"], "command")

            # 验证 stop_reason="max_tokens" 会被拒绝
            mode["value"] = "max_tokens"
            with self.assertRaisesRegex(ValueError, "max_tokens"):
                agent.send("触发截断")
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=2)
