import io
import json
import os
import platform
from typing import Any
import unittest

from agent import Agent, Call, Reply, TextCallback, execute
from client import Client, PATHS, anthropic_stream, chat_stream, events, parse


class AgentTests(unittest.TestCase):
    def test_models_init_and_equality(self) -> None:
        call_a = Call("1", "command", {"command": "runtime_version"})
        call_b = Call("1", "command", {"command": "runtime_version"})
        self.assertEqual(call_a, call_b)
        self.assertEqual(call_a.id, "1")
        self.assertIn("runtime_version", repr(call_a))

        reply_a = Reply("ok", [call_a], [{"role": "assistant", "content": "ok"}])
        reply_b = Reply("ok", [call_b], [{"role": "assistant", "content": "ok"}])
        self.assertEqual(reply_a, reply_b)

        client = Client("chat", "http://127.0.0.1:18354/v1/chat/completions", "local/qwen4")
        self.assertEqual(client.key, "")
        self.assertFalse(client.require_tool)

    def test_history_and_rollback(self) -> None:
        def fake(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            if history[-1]["content"] == "失败":
                raise ValueError("连接中断")
            return Reply("ok", [], [{"role": "assistant", "content": "ok"}])

        agent = Agent("chat", fake)
        agent.send("第一轮")
        with self.assertRaises(ValueError):
            agent.send("失败")
        agent.send("第二轮")
        self.assertEqual(len(agent.history), 4)
        agent.reset()
        self.assertEqual(agent.history, [])

    def test_limit_and_whitelist(self) -> None:
        call = Call("x", "command", {"command": "denied"})
        self.assertTrue(execute(call)[1])

        def always_call(_history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            return Reply("", [call], [])

        agent = Agent("chat", always_call)
        with self.assertRaisesRegex(RuntimeError, "8"):
            agent.send("循环")
        self.assertFalse(agent.history)

    def test_fragments_and_disconnect(self) -> None:
        def fragment(index: int, text: str) -> dict[str, Any]:
            return {
                "index": index,
                "id": str(index),
                "function": {"arguments": text, "name": "command" if text == "{" else ""},
            }

        data = [
            {"choices": [{"delta": {"tool_calls": [fragment(0, "{"), fragment(1, "{")]}}]},
            {
                "choices": [
                    {
                        "delta": {"tool_calls": [fragment(1, '"n":2}'), fragment(0, '"n":1}')]},
                        "finish_reason": "tool_calls",
                    }
                ]
            },
        ]
        raw = "".join("data: " + json.dumps(d) + "\r\n\r\n" for d in data).encode("utf-8")
        with self.assertRaises(ValueError):
            chat_stream(events(io.BytesIO(raw)), self.fail)
        stream = events(io.BytesIO(raw + b"data: [DONE]\n\n"))
        reply = parse("chat", chat_stream(stream, self.fail))
        self.assertEqual([c.args["n"] for c in reply.calls], [1, 2])

    def test_anthropic_stream_rejects_delta_before_start(self) -> None:
        bad_delta = [{"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "hi"}}]
        with self.assertRaises(ValueError):
            anthropic_stream(bad_delta, self.fail)

        bad_stop = [{"type": "content_block_stop", "index": 0}]
        with self.assertRaises(ValueError):
            anthropic_stream(bad_stop, self.fail)

    @unittest.skipUnless(os.getenv("SPLASH_TEST") == "1", "本机 Splash 集成测试")
    def test_splash(self) -> None:
        for protocol in PATHS:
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
                    '请立即调用名为 command 的工具，参数是 {"command":"runtime_version"}。'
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
                print(protocol, version, "OK")
