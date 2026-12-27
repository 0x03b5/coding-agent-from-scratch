import io
import json
import os
from pathlib import Path
import platform
import sys
import tempfile
from typing import Any
import unittest

from agent import Agent, Call, MAX_STEPS, Reply, TextCallback
from client import Client, PATHS, anthropic_stream, chat_stream, events, parse
from tools import (
    ApprovalRequest,
    DECISION_ALLOW_ONCE,
    DECISION_ALLOW_SESSION,
    DECISION_DENY,
    execute_tool,
    resolve_workspace_path,
)


class AgentTests(unittest.TestCase):
    def test_models_init_and_equality(self) -> None:
        call_a = Call("1", "runtime_version", {})
        call_b = Call("1", "runtime_version", {})
        self.assertEqual(call_a, call_b)
        self.assertEqual(call_a.id, "1")
        self.assertIn("runtime_version", repr(call_a))

        reply_a = Reply("ok", [call_a], [{"role": "assistant", "content": "ok"}])
        reply_b = Reply("ok", [call_b], [{"role": "assistant", "content": "ok"}])
        self.assertEqual(reply_a, reply_b)

        client = Client("chat", "http://127.0.0.1:18354/v1/chat/completions", "local/qwen4")
        self.assertEqual(client.key, "")
        self.assertFalse(client.require_tool)

        req = ApprovalRequest("write_file", "write", "写入文件 a.txt", {"path": "a.txt"})
        self.assertIn("write_file", repr(req))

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

    def test_fragments_and_disconnect(self) -> None:
        def fragment(index: int, text: str) -> dict[str, Any]:
            return {
                "index": index,
                "id": str(index),
                "function": {"arguments": text, "name": "read_file" if text == "{" else ""},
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

            # 大文件按 16KB 截断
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

            # 1. .. 路径穿越
            with self.assertRaises(ValueError):
                resolve_workspace_path(workspace, "../secret.txt")
            _, err = execute_tool("read_file", {"path": "../secret.txt"}, workspace)
            self.assertTrue(err)

            # 2. 越界绝对路径
            with self.assertRaises(ValueError):
                resolve_workspace_path(workspace, str(outside_file))
            _, err = execute_tool("write_file", {"path": str(outer / "pwn.txt"), "content": "bad"}, workspace)
            self.assertTrue(err)
            self.assertFalse((outer / "pwn.txt").exists())

            # 3. 指向外部文件的符号链接
            file_link = workspace / "link_file.txt"
            os.symlink(outside_file, file_link)
            _, err = execute_tool("read_file", {"path": "link_file.txt"}, workspace)
            self.assertTrue(err)

            # 4. 指向外部目录的符号链接（即使写入尚未创建的子目录新文件也要拦截）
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

            # 只读工具不触发审批
            agent = Agent("chat", make_complete(Call("c0", "list_files", {})), workspace_root=root, approver=approver)
            self.assertEqual(agent.send("列出文件"), "done")
            self.assertEqual(prompts, [])

            # 第 1 次 write_file -> allow_once（触发审批）
            agent.complete = make_complete(Call("c1", "write_file", {"path": "a.txt", "content": "1"}))
            self.assertEqual(agent.send("写 a"), "done")
            self.assertEqual(prompts, ["write_file"])

            # 第 2 次 write_file -> allow_session（触发审批并记入本会话）
            agent.complete = make_complete(Call("c2", "write_file", {"path": "b.txt", "content": "2"}))
            self.assertEqual(agent.send("写 b"), "done")
            self.assertEqual(prompts, ["write_file", "write_file"])

            # 第 3 次 write_file -> 命中会话授权，不再弹窗
            agent.complete = make_complete(Call("c3", "write_file", {"path": "c.txt", "content": "3"}))
            self.assertEqual(agent.send("写 c"), "done")
            self.assertEqual(prompts, ["write_file", "write_file"])
            self.assertTrue((root / "c.txt").exists())

            # reset() 清空会话授权，下一次 write_file 重新审批
            agent.reset()
            agent.complete = make_complete(Call("c4", "write_file", {"path": "d.txt", "content": "4"}))
            self.assertEqual(agent.send("写 d"), "done")
            self.assertEqual(prompts, ["write_file", "write_file", "write_file"])

    def test_approval_deny_and_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            seen_tool_results: list[dict[str, Any]] = []

            def complete_once(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                if len(history) == 1:
                    call = Call("d1", "write_file", {"path": "blocked.txt", "content": "should not exist"})
                    return Reply("", [call], [{"role": "assistant", "content": [{"type": "tool_use"}]}])
                last = history[-1]
                seen_tool_results.extend(last["content"])
                return Reply("收到拒绝，未写入。", [], [{"role": "assistant", "content": "收到拒绝，未写入。"}])

            # 1. 显式返回 deny：不产生副作用，且将 is_error=True 的拒绝结果回传模型
            agent = Agent(
                "anthropic",
                complete_once,
                workspace_root=root,
                approver=lambda _req: DECISION_DENY,
            )
            answer = agent.send("写入文件")
            self.assertEqual(answer, "收到拒绝，未写入。")
            self.assertFalse((root / "blocked.txt").exists())
            self.assertEqual(len(seen_tool_results), 1)
            self.assertTrue(seen_tool_results[0]["is_error"])
            self.assertIn("用户拒绝", seen_tool_results[0]["content"])

            # 2. 未提供 approver（fail-closed）：同样拒绝执行
            seen_tool_results.clear()
            fail_closed_agent = Agent("anthropic", complete_once, workspace_root=root, approver=None)
            fail_closed_agent.send("写入文件")
            self.assertFalse((root / "blocked.txt").exists())
            self.assertTrue(seen_tool_results[0]["is_error"])

    def test_client_request_body_includes_all_six_tools(self) -> None:
        expected_names = {"runtime_version", "list_files", "read_file", "write_file", "edit_file", "shell"}
        history = [{"role": "user", "content": "hi"}]
        for protocol in PATHS:
            client = Client(protocol, "http://127.0.0.1:18354/v1/" + PATHS[protocol], "local/qwen4", require_tool=True)
            body = client.request_body(history, stream=False)
            if protocol == "chat":
                names = {t["function"]["name"] for t in body["tools"]}
                self.assertEqual(body["tool_choice"]["function"]["name"], "runtime_version")
            else:
                names = {t["name"] for t in body["tools"]}
                self.assertEqual(body["tool_choice"]["name"], "runtime_version")
            self.assertEqual(names, expected_names)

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
                print(protocol, version, "OK")
