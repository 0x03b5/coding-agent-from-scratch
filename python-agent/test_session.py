import json
from pathlib import Path
import tempfile
import time
from typing import Any
import unittest

from agent import Agent, Call, MAX_STEPS, Reply, SessionUsage, TextCallback, Usage
from session import (
    CompactionResult,
    ContextStats,
    SESSION_SCHEMA_VERSION,
    SUMMARY_ACK,
    SUMMARY_PREFIX,
    SessionRecord,
    SessionStore,
    SessionSummary,
    compact_history,
    estimate_tokens,
    generate_session_id,
    group_history_turns,
    validate_session_id,
)
from tools import ApprovalRequest, DECISION_ALLOW_ONCE, DECISION_ALLOW_SESSION


class SessionAndCompactionTests(unittest.TestCase):
    def test_session_id_validation_and_generation(self) -> None:
        for valid in ("demo-1", "session_2026.12.27", "a", "A" * 64):
            self.assertEqual(validate_session_id(valid), valid)

        generated = generate_session_id()
        self.assertEqual(validate_session_id(generated), generated)
        self.assertRegex(generated, r"^\d{8}-\d{6}-[0-9a-f]{4}$")

        for invalid in ("", "   ", "../evil", "..", ".", "a/b", "a\\b", "bad id", "a" * 65, "foo..bar"):
            with self.subTest(invalid=invalid):
                with self.assertRaises(ValueError):
                    validate_session_id(invalid)

    def test_models_init_repr_eq_and_dict_roundtrip(self) -> None:
        record = SessionRecord(
            session_id="sess-1",
            protocol="chat",
            model="local/qwen4",
            created_at="2026-12-27T09:00:00Z",
            updated_at="2026-12-27T09:01:00Z",
            history=[{"role": "user", "content": "hi"}],
            usage={"requests": 1, "input_tokens": 10, "output_tokens": 5, "total_tokens": 15, "total_latency_ms": 20},
            compactions=1,
        )
        self.assertEqual(record, SessionRecord.from_dict(record.to_dict()))
        self.assertIn("sess-1", repr(record))

        summary = SessionSummary(
            session_id="sess-1",
            protocol="chat",
            model="local/qwen4",
            created_at="2026-12-27T09:00:00Z",
            updated_at="2026-12-27T09:01:00Z",
            message_count=2,
            estimated_tokens=30,
            compactions=1,
            path="/tmp/sess-1.json",
        )
        self.assertEqual(summary, SessionSummary.from_dict(summary.to_dict()))
        self.assertIn("sess-1", repr(summary))

        comp = CompactionResult(True, 8, 4, 500, 180, 2, 2, used_fallback=False, summary="摘要内容")
        self.assertEqual(comp, CompactionResult.from_dict(comp.to_dict()))
        self.assertIn("8->4", repr(comp))

        stats = ContextStats(4, 2, 180, 1000, 0.18, 1)
        self.assertEqual(stats, ContextStats.from_dict(stats.to_dict()))
        self.assertIn("18.0%", stats.format_summary())
        self.assertIn("estimated_tokens=180", repr(stats))

    def test_store_save_load_list_find_latest_and_atomic_write(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            store = SessionStore(Path(tmp_dir) / "sessions")
            self.assertEqual(store.list_sessions(), [])
            self.assertIsNone(store.find_latest())

            rec_old = SessionRecord(
                session_id="older-session",
                protocol="chat",
                model="local/qwen4",
                created_at="2026-12-27T08:00:00Z",
                updated_at="2026-12-27T08:00:00Z",
                history=[{"role": "user", "content": "old"}],
                usage={"requests": 1, "input_tokens": 5, "output_tokens": 3, "total_tokens": 8, "total_latency_ms": 10},
                compactions=0,
            )
            old_path = store.save(rec_old)
            time.sleep(0.01)

            rec_new = SessionRecord(
                session_id="newer-session",
                protocol="anthropic",
                model="claude-test",
                created_at="2026-12-27T09:00:00Z",
                updated_at="2026-12-27T09:05:00Z",
                history=[{"role": "user", "content": "new"}, {"role": "assistant", "content": "ok"}],
                usage={
                    "requests": 2,
                    "input_tokens": 20,
                    "output_tokens": 12,
                    "total_tokens": 32,
                    "total_latency_ms": 55,
                },
                compactions=1,
            )
            new_path = store.save(rec_new)

            # 无残留临时文件
            leftover_tmp = [p for p in store.session_dir.iterdir() if p.suffix == ".tmp"]
            self.assertEqual(leftover_tmp, [])

            # 验证磁盘 JSON 结构
            disk_data = json.loads(new_path.read_text(encoding="utf-8"))
            self.assertEqual(disk_data["version"], SESSION_SCHEMA_VERSION)
            self.assertEqual(disk_data["session_id"], "newer-session")
            self.assertEqual(disk_data["compactions"], 1)
            self.assertEqual(disk_data["usage"]["total_tokens"], 32)
            self.assertTrue(old_path.exists())

            loaded = store.load("newer-session")
            self.assertEqual(loaded, rec_new)

            listed = store.list_sessions()
            self.assertEqual([item.session_id for item in listed], ["newer-session", "older-session"])
            self.assertEqual(store.find_latest(), rec_new)

            with self.assertRaises(FileNotFoundError):
                store.load("does-not-exist")
            with self.assertRaises(ValueError):
                store.load("../escape")
            with self.assertRaises(ValueError):
                store.session_path("a/b")

    def test_cross_instance_resume_and_approval_reset(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            store = SessionStore(root / ".agent" / "sessions")
            approver_calls: list[str] = []

            def allow_session_approver(request: ApprovalRequest) -> str:
                approver_calls.append(request.tool_name)
                return DECISION_ALLOW_SESSION

            def fake_complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                last = history[-1]
                if len(history) == 1 and "压缩为简洁的中文摘要" in str(last.get("content", "")):
                    return Reply(
                        "已创建 a.txt 并完成前两轮问答。",
                        [],
                        [{"role": "assistant", "content": "已创建 a.txt 并完成前两轮问答。"}],
                        usage=Usage(30, 15),
                        duration_ms=10,
                    )
                if last.get("role") == "user" and "写文件" in str(last.get("content", "")):
                    return Reply(
                        "",
                        [Call("c1", "write_file", {"path": "a.txt", "content": "hello"})],
                        [{"role": "assistant", "content": "写入 a.txt"}],
                        usage=Usage(20, 10),
                        duration_ms=15,
                    )
                if last.get("role") == "tool":
                    return Reply(
                        "写入完成",
                        [],
                        [{"role": "assistant", "content": "写入完成"}],
                        usage=Usage(25, 8),
                        duration_ms=12,
                    )
                text = f"回复：{last.get('content')}"
                return Reply(
                    text,
                    [],
                    [{"role": "assistant", "content": text}],
                    usage=Usage(15, 5),
                    duration_ms=11,
                )

            agent1 = Agent(
                "chat",
                fake_complete,
                workspace_root=root,
                approver=allow_session_approver,
                model="test-model",
                session_id="resume-case",
                session_store=store,
            )
            agent1.send("请帮我写文件 a.txt")
            agent1.send("第二轮问题")
            agent1.send("第三轮问题")
            comp = agent1.compact()
            self.assertTrue(comp.compacted)
            self.assertEqual(agent1.compactions, 1)
            self.assertIn("write_file", agent1.session_approved_tools)

            # 跨实例恢复：历史、用量、压缩次数完整还原，但 session_approved_tools 必须清空
            agent2 = Agent(
                "chat",
                fake_complete,
                workspace_root=root,
                approver=allow_session_approver,
                model="test-model",
                session_store=store,
            )
            agent2.session_approved_tools.add("write_file")
            resumed = agent2.resume_latest()
            self.assertIsNotNone(resumed)
            self.assertEqual(agent2.session_id, "resume-case")
            self.assertEqual(agent2.history, agent1.history)
            self.assertEqual(agent2.usage, agent1.usage)
            self.assertEqual(agent2.compactions, 1)
            self.assertEqual(agent2.session_approved_tools, set())

            # 恢复后再次触发 write_file，必须重新询问审批
            agent2.send("再次写文件")
            self.assertEqual(approver_calls, ["write_file", "write_file"])

            # 协议不匹配时拒绝加载
            wrong_protocol_agent = Agent("anthropic", fake_complete, workspace_root=root, session_store=store)
            with self.assertRaises(ValueError):
                wrong_protocol_agent.load_session("resume-case")

    def test_failed_turn_rollback_preserves_saved_session(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            root = Path(tmp_dir).resolve()
            store = SessionStore(root / "sessions")

            def flaky_complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                last_content = str(history[-1].get("content", ""))
                if last_content == "触发异常":
                    raise RuntimeError("网络中断")
                if any(m.get("role") == "user" and m.get("content") == "死循环" for m in history):
                    return Reply("", [Call("loop", "runtime_version", {})], [], usage=Usage(5, 5), duration_ms=5)
                return Reply("ok", [], [{"role": "assistant", "content": "ok"}], usage=Usage(12, 6), duration_ms=25)

            agent = Agent(
                "chat",
                flaky_complete,
                workspace_root=root,
                model="test-model",
                session_id="rollback-test",
                session_store=store,
            )
            self.assertEqual(agent.send("第一轮"), "ok")
            saved_file = store.session_path("rollback-test")
            disk_before = saved_file.read_text(encoding="utf-8")
            history_before = list(agent.history)
            usage_before = SessionUsage.from_dict(agent.usage.to_dict())

            with self.assertRaises(RuntimeError):
                agent.send("触发异常")
            self.assertEqual(agent.history, history_before)
            self.assertEqual(agent.usage, usage_before)
            self.assertEqual(saved_file.read_text(encoding="utf-8"), disk_before)

            with self.assertRaisesRegex(RuntimeError, str(MAX_STEPS)):
                agent.send("死循环")
            self.assertEqual(agent.history, history_before)
            self.assertEqual(agent.usage, usage_before)
            self.assertEqual(saved_file.read_text(encoding="utf-8"), disk_before)

    def test_token_estimation_and_context_stats(self) -> None:
        self.assertEqual(estimate_tokens([]), 0)
        short = [{"role": "user", "content": "hello"}]
        medium = [{"role": "user", "content": "你好世界，这是一段用于测试中文 UTF-8 Token 估算的长文本。" * 5}]
        self.assertGreater(estimate_tokens(medium), estimate_tokens(short))

        def ok_complete(_h: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            return Reply("收到", [], [{"role": "assistant", "content": "收到"}])

        agent = Agent("chat", ok_complete, max_context_tokens=1000)
        agent.send("第一句")
        agent.send("第二句")
        stats = agent.context_stats()
        self.assertEqual(stats.messages, 4)
        self.assertEqual(stats.turns, 2)
        self.assertGreater(stats.estimated_tokens, 0)
        self.assertEqual(stats.max_context_tokens, 1000)
        self.assertAlmostEqual(stats.usage_ratio, stats.estimated_tokens / 1000.0)
        self.assertEqual(stats.compactions, 0)
        self.assertIn("压缩 0 次", stats.format_summary())

    def test_turn_boundary_compaction_all_three_protocols(self) -> None:
        chat_history: list[dict[str, Any]] = [
            {"role": "user", "content": "第一轮：查版本"},
            {
                "role": "assistant",
                "content": "",
                "tool_calls": [
                    {"id": "c1", "type": "function", "function": {"name": "runtime_version", "arguments": "{}"}}
                ],
            },
            {"role": "tool", "tool_call_id": "c1", "content": "3.12.0"},
            {"role": "assistant", "content": "版本是 3.12.0"},
            {"role": "user", "content": "第二轮：列目录"},
            {"role": "assistant", "content": "目录有 a.py"},
            {"role": "user", "content": "第三轮：读文件"},
            {
                "role": "assistant",
                "content": "",
                "tool_calls": [
                    {"id": "c3", "type": "function", "function": {"name": "read_file", "arguments": '{"path":"a.py"}'}}
                ],
            },
            {"role": "tool", "tool_call_id": "c3", "content": "1: print('hi')"},
            {"role": "assistant", "content": "文件只有一行"},
            {"role": "user", "content": "第四轮：总结"},
            {"role": "assistant", "content": "全部完成"},
        ]

        responses_history: list[dict[str, Any]] = [
            {"role": "user", "content": "第一轮：查版本"},
            {"type": "function_call", "call_id": "r1", "name": "runtime_version", "arguments": "{}"},
            {"type": "function_call_output", "call_id": "r1", "output": "3.12.0"},
            {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "3.12.0"}]},
            {"role": "user", "content": "第二轮：普通对话"},
            {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "好的"}]},
            {"role": "user", "content": "第三轮：带工具"},
            {"type": "function_call", "call_id": "r3", "name": "list_files", "arguments": "{}"},
            {"type": "function_call_output", "call_id": "r3", "output": "a.py"},
            {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "包含 a.py"}]},
            {"role": "user", "content": "第四轮：结束"},
            {"type": "message", "role": "assistant", "content": [{"type": "output_text", "text": "再见"}]},
        ]

        anthropic_history: list[dict[str, Any]] = [
            {"role": "user", "content": "第一轮：查版本"},
            {"role": "assistant", "content": [{"type": "tool_use", "id": "t1", "name": "runtime_version", "input": {}}]},
            {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t1", "content": "3.12.0", "is_error": False}]},
            {"role": "assistant", "content": [{"type": "text", "text": "3.12.0"}]},
            {"role": "user", "content": "第二轮：确认"},
            {"role": "assistant", "content": [{"type": "text", "text": "已确认"}]},
            {"role": "user", "content": "第三轮：带工具"},
            {"role": "assistant", "content": [{"type": "tool_use", "id": "t3", "name": "list_files", "input": {}}]},
            {"role": "user", "content": [{"type": "tool_result", "tool_use_id": "t3", "content": "a.py", "is_error": False}]},
            {"role": "assistant", "content": [{"type": "text", "text": "找到 a.py"}]},
            {"role": "user", "content": "第四轮：收尾"},
            {"role": "assistant", "content": [{"type": "text", "text": "完成"}]},
        ]

        def summary_complete(_h: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            return Reply("前两轮已查版本并确认目录。", [], [{"role": "assistant", "content": "前两轮已查版本并确认目录。"}])

        for protocol, hist in (
            ("chat", chat_history),
            ("responses", responses_history),
            ("anthropic", anthropic_history),
        ):
            with self.subTest(protocol=protocol):
                turns = group_history_turns(hist)
                self.assertEqual(len(turns), 4)
                compacted, result = compact_history(hist, summary_complete, keep_recent_turns=2)
                self.assertTrue(result.compacted)
                self.assertFalse(result.used_fallback)
                self.assertEqual(result.summarized_turns, 2)
                self.assertEqual(result.kept_turns, 2)
                self.assertTrue(compacted[0]["content"].startswith(SUMMARY_PREFIX))
                self.assertEqual(compacted[1], {"role": "assistant", "content": SUMMARY_ACK})
                # 保留的第 3 轮工具调用与结果必须完整成对存在，绝不被拆散
                kept = compacted[2:]
                self.assertEqual(kept, turns[2] + turns[3])

                if protocol == "anthropic":
                    # Anthropic 历史必须严格以 user/assistant 交替出现
                    roles = [item["role"] for item in compacted]
                    expected_roles = ["user" if i % 2 == 0 else "assistant" for i in range(len(roles))]
                    self.assertEqual(roles, expected_roles)

    def test_compaction_llm_primary_and_deterministic_fallback(self) -> None:
        history: list[dict[str, Any]] = [
            {"role": "user", "content": "第一轮目标：初始化项目 " + ("详细说明" * 40)},
            {
                "role": "assistant",
                "content": "",
                "tool_calls": [
                    {"id": "c1", "type": "function", "function": {"name": "write_file", "arguments": '{"path":"x.txt"}'}}
                ],
            },
            {"role": "tool", "tool_call_id": "c1", "content": "已写入 x.txt"},
            {"role": "assistant", "content": "已完成初始化 " + ("详情" * 40)},
            {"role": "user", "content": "第二轮目标：补充测试"},
            {"role": "assistant", "content": "已补充测试"},
            {"role": "user", "content": "第三轮目标：收尾"},
            {"role": "assistant", "content": "已收尾"},
        ]

        # 轮次不足时不压缩
        same_hist, not_compacted = compact_history(history[:4], None, keep_recent_turns=2)
        self.assertFalse(not_compacted.compacted)
        self.assertEqual(same_hist, history[:4])

        # 情况 1：主模型摘要抛出异常 -> 确定性回退且不崩溃
        def failing_complete(_h: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            raise RuntimeError("摘要接口不可用")

        fb1, res1 = compact_history(history, failing_complete, keep_recent_turns=2)
        self.assertTrue(res1.compacted)
        self.assertTrue(res1.used_fallback)
        self.assertIn("第一轮目标", fb1[0]["content"])
        self.assertIn("write_file", fb1[0]["content"])

        # 情况 2：主模型返回空白文本 -> 回退
        def blank_complete(_h: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            return Reply("   ", [], [])

        _, res2 = compact_history(history, blank_complete, keep_recent_turns=2)
        self.assertTrue(res2.compacted)
        self.assertTrue(res2.used_fallback)

        # 情况 3：主模型意外发起工具调用 -> 回退
        def tool_calling_complete(_h: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
            return Reply("忽略", [Call("bad", "list_files", {})], [])

        _, res3 = compact_history(history, tool_calling_complete, keep_recent_turns=2)
        self.assertTrue(res3.compacted)
        self.assertTrue(res3.used_fallback)

    def test_auto_compaction_trigger_manual_compact_and_failure_rollback(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            store = SessionStore(Path(tmp_dir) / "sessions")
            fail_main_call = False
            summary_calls = 0

            def complete(history: list[dict[str, Any]], _emit: TextCallback | None) -> Reply:
                nonlocal summary_calls
                last_text = str(history[-1].get("content", ""))
                if len(history) == 1 and "压缩为简洁的中文摘要" in last_text:
                    summary_calls += 1
                    return Reply(
                        "自动压缩摘要：保留关键目标。",
                        [],
                        [{"role": "assistant", "content": "自动压缩摘要：保留关键目标。"}],
                        usage=Usage(20, 10),
                        duration_ms=5,
                    )
                if fail_main_call:
                    raise RuntimeError("主请求失败")
                reply_text = f"答复({len(history)})"
                return Reply(
                    reply_text,
                    [],
                    [{"role": "assistant", "content": reply_text}],
                    usage=Usage(30, 12),
                    duration_ms=8,
                )

            agent = Agent(
                "chat",
                complete,
                workspace_root=tmp_dir,
                model="test-model",
                session_id="auto-compact",
                session_store=store,
                max_context_tokens=160,
                compact_trigger_ratio=0.75,
                keep_recent_turns=2,
            )
            # 前两轮填充较长上下文，但轮次 <= 2 不触发自动压缩
            agent.send("第一轮很长的背景上下文 " + ("内容" * 35))
            agent.send("第二轮很长的背景上下文 " + ("细节" * 35))
            self.assertEqual(agent.compactions, 0)

            # 第 3 轮 pending 有 3 轮且估算 Token >= 120，自动触发压缩
            agent.send("第三轮提问")
            self.assertEqual(agent.compactions, 1)
            self.assertEqual(summary_calls, 1)
            self.assertTrue(agent.history[0]["content"].startswith(SUMMARY_PREFIX))
            loaded = store.load("auto-compact")
            self.assertEqual(loaded.compactions, 1)
            self.assertEqual(loaded.history, agent.history)

            # 第 4 轮若自动压缩后主请求失败，必须回滚内存与磁盘
            disk_before = store.session_path("auto-compact").read_text(encoding="utf-8")
            history_before = list(agent.history)
            usage_before = SessionUsage.from_dict(agent.usage.to_dict())
            fail_main_call = True
            with self.assertRaises(RuntimeError):
                agent.send("第四轮很长的问题触发压缩但随后失败 " + ("失败" * 40))
            self.assertEqual(agent.compactions, 1)
            self.assertEqual(agent.history, history_before)
            self.assertEqual(agent.usage, usage_before)
            self.assertEqual(store.session_path("auto-compact").read_text(encoding="utf-8"), disk_before)

            # 手动压缩即使低于阈值也会执行并落盘
            fail_main_call = False
            agent.max_context_tokens = 32000
            manual_res = agent.compact()
            self.assertTrue(manual_res.compacted)
            self.assertEqual(agent.compactions, 2)
            self.assertEqual(store.load("auto-compact").compactions, 2)


if __name__ == "__main__":
    unittest.main()
