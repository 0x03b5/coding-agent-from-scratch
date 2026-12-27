package main

import (
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestValidateSessionIDAndPathTraversalRejection(t *testing.T) {
	validIDs := []string{
		"demo",
		"20261227-172000-a1b2",
		"session_01.backup-v2",
		NewSessionID(),
		strings.Repeat("a", 64),
	}
	for _, id := range validIDs {
		if err := ValidateSessionID(id); err != nil {
			t.Errorf("合法 sessionId %q 被拒绝: %v", id, err)
		}
	}

	invalidIDs := []string{
		"",
		".",
		"..",
		"../evil",
		"..\\evil",
		"a/b",
		"a\\b",
		"foo..bar",
		"bad space",
		"会话1",
		strings.Repeat("a", 65),
	}
	store := NewSessionStore(t.TempDir())
	for _, id := range invalidIDs {
		if err := ValidateSessionID(id); err == nil {
			t.Errorf("非法 sessionId %q 应该被拒绝", id)
		}
		if _, err := store.Save(SessionRecord{SessionID: id}); err == nil {
			t.Errorf("Save 应拒绝非法 sessionId %q", id)
		}
		if _, err := store.Load(id); err == nil {
			t.Errorf("Load 应拒绝非法 sessionId %q", id)
		}
	}
}

func TestSessionStoreSaveLoadListFindLatestAndAtomicWrite(t *testing.T) {
	sessionDir := filepath.Join(t.TempDir(), ".agent", "sessions")
	store := NewSessionStore(sessionDir)

	// 目录尚不存在时 List / FindLatest 应优雅返回空，不报错
	emptyList, err := store.List()
	if err != nil || len(emptyList) != 0 {
		t.Fatalf("空目录 List 异常: list=%v err=%v", emptyList, err)
	}
	if _, found, err := store.FindLatest(); err != nil || found {
		t.Fatalf("空目录 FindLatest 异常: found=%v err=%v", found, err)
	}

	records := []SessionRecord{
		{
			Version:     1,
			SessionID:   "sess-old",
			Protocol:    "chat",
			Model:       "local/qwen4",
			CreatedAt:   "2026-12-27T08:00:00Z",
			UpdatedAt:   "2026-12-27T08:10:00Z",
			History:     []Object{{"role": "user", "content": "q1"}, {"role": "assistant", "content": "a1"}},
			Usage:       SessionUsage{Requests: 1, InputTokens: 20, OutputTokens: 10, TotalTokens: 30, TotalLatencyMs: 50},
			Compactions: 0,
		},
		{
			Version:     1,
			SessionID:   "sess-newest",
			Protocol:    "anthropic",
			Model:       "claude-test",
			CreatedAt:   "2026-12-27T09:00:00Z",
			UpdatedAt:   "2026-12-27T09:30:00Z",
			History:     []Object{{"role": "user", "content": "q2"}, {"role": "assistant", "content": "a2"}, {"role": "user", "content": "q3"}, {"role": "assistant", "content": "a3"}},
			Usage:       SessionUsage{Requests: 3, InputTokens: 200, OutputTokens: 80, TotalTokens: 280, TotalLatencyMs: 120},
			Compactions: 2,
		},
		{
			Version:     1,
			SessionID:   "sess-mid",
			Protocol:    "responses",
			Model:       "gpt-test",
			CreatedAt:   "2026-12-27T08:30:00Z",
			UpdatedAt:   "2026-12-27T08:45:00Z",
			History:     []Object{{"role": "user", "content": "q"}, {"role": "assistant", "content": "a"}},
			Usage:       SessionUsage{Requests: 2, TotalTokens: 100},
			Compactions: 1,
		},
	}

	for _, rec := range records {
		path, err := store.Save(rec)
		if err != nil {
			t.Fatalf("Save(%s) 失败: %v", rec.SessionID, err)
		}
		raw, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		var doc map[string]any
		if err := json.Unmarshal(raw, &doc); err != nil {
			t.Fatalf("保存的 JSON 非法: %v", err)
		}
		for _, field := range []string{"version", "session_id", "protocol", "model", "created_at", "updated_at", "history", "usage", "compactions"} {
			if _, ok := doc[field]; !ok {
				t.Errorf("JSON 缺少字段 %q: %s", field, string(raw))
			}
		}
	}

	// 验证原子写没有残留 .session-*.tmp 临时文件
	entries, err := os.ReadDir(sessionDir)
	if err != nil {
		t.Fatal(err)
	}
	for _, entry := range entries {
		if strings.HasSuffix(entry.Name(), ".tmp") {
			t.Fatalf("发现未清理的临时文件: %s", entry.Name())
		}
	}

	// 验证 List 按更新时间倒序排列
	summaries, err := store.List()
	if err != nil {
		t.Fatal(err)
	}
	if len(summaries) != 3 || summaries[0].SessionID != "sess-newest" || summaries[1].SessionID != "sess-mid" || summaries[2].SessionID != "sess-old" {
		t.Fatalf("List 排序异常: %+v", summaries)
	}
	if summaries[0].MessageCount != 4 || summaries[0].TotalTokens != 280 || summaries[0].Compactions != 2 {
		t.Fatalf("List 摘要字段异常: %+v", summaries[0])
	}

	// 验证 FindLatest 返回最新会话
	latest, found, err := store.FindLatest()
	if err != nil || !found || latest.SessionID != "sess-newest" || latest.Compactions != 2 || latest.Usage.TotalTokens != 280 {
		t.Fatalf("FindLatest 异常: found=%v err=%v rec=%+v", found, err, latest)
	}
}

func TestCrossInstanceResumeAndApprovalReset(t *testing.T) {
	ws := t.TempDir()
	store := NewSessionStore(DefaultSessionDir(ws))

	prompts := 0
	approver := func(req ApprovalRequest) ApprovalDecision {
		prompts++
		return AllowSession
	}

	turn := 0
	mockComplete := func(history []Object, _ Emit) (Reply, error) {
		lastUser := str(history[len(history)-1]["content"])
		if len(history) == 1 && strings.Contains(lastUser, "压缩为简洁的中文摘要") {
			return Reply{
				Text:  "摘要：已写入 a.txt 并完成前期任务。",
				Items: []Object{{"role": "assistant", "content": "摘要：已写入 a.txt 并完成前期任务。"}},
				Usage: Usage{InputTokens: 50, OutputTokens: 15, TotalTokens: 65},
			}, nil
		}
		if history[len(history)-1]["role"] == "tool" {
			return Reply{
				Text:  "文件已写好",
				Items: []Object{{"role": "assistant", "content": "文件已写好"}},
				Usage: Usage{InputTokens: 40, OutputTokens: 10, TotalTokens: 50},
			}, nil
		}
		turn++
		if turn == 1 {
			return Reply{
				Calls: []Call{{ID: "c1", Name: "write_file", Args: Object{"path": "a.txt", "content": "hello"}}},
				Items: []Object{{"role": "assistant", "content": "", "tool_calls": []Object{{"id": "c1", "type": "function", "function": Object{"name": "write_file", "arguments": `{"path":"a.txt","content":"hello"}`}}}}},
				Usage: Usage{InputTokens: 30, OutputTokens: 12, TotalTokens: 42},
			}, nil
		}
		return Reply{
			Text:  "收到第" + string(rune('0'+turn)) + "轮",
			Items: []Object{{"role": "assistant", "content": "收到第" + string(rune('0'+turn)) + "轮"}},
			Usage: Usage{InputTokens: 35, OutputTokens: 10, TotalTokens: 45},
		}, nil
	}

	// Agent 1：执行 3 轮并手动压缩一次（自动落盘）
	agent1 := Agent{
		Protocol:        "chat",
		Model:           "test-model",
		Complete:        mockComplete,
		WorkspaceRoot:   ws,
		Approver:        approver,
		SessionID:       "resume-demo",
		SessionStore:    store,
		KeepRecentTurns: 1,
	}
	if _, err := agent1.Send("写 a.txt", nil); err != nil {
		t.Fatal(err)
	}
	if _, err := agent1.Send("第二轮问题", nil); err != nil {
		t.Fatal(err)
	}
	compRes, err := agent1.Compact()
	if err != nil || !compRes.Compacted {
		t.Fatalf("agent1 Compact 失败: res=%+v err=%v", compRes, err)
	}
	wantUsage := agent1.Usage()
	wantHistLen := agent1.HistoryLen()

	// Agent 2：全新实例从磁盘恢复，验证历史、用量、压缩次数完整恢复
	var seenHistLen int
	agent2 := Agent{
		Protocol:      "chat",
		Model:         "test-model",
		WorkspaceRoot: ws,
		Approver:      approver,
		SessionStore:  store,
		Complete: func(history []Object, _ Emit) (Reply, error) {
			seenHistLen = len(history)
			return Reply{Text: "ok-resumed", Items: []Object{{"role": "assistant", "content": "ok-resumed"}}}, nil
		},
	}
	// 先模拟 agent2 之前有过审批授权，验证 LoadSession 会清空 sessionApproved
	agent2.sessionApproved = map[string]bool{"write_file": true}

	if _, err := agent2.LoadSession("resume-demo"); err != nil {
		t.Fatal(err)
	}
	if agent2.SessionID != "resume-demo" || agent2.HistoryLen() != wantHistLen || agent2.Usage() != wantUsage || agent2.ContextStats().Compactions != 1 {
		t.Fatalf("跨实例恢复状态不一致: id=%s hist=%d(want %d) usage=%+v(want %+v) compactions=%d",
			agent2.SessionID, agent2.HistoryLen(), wantHistLen, agent2.Usage(), wantUsage, agent2.ContextStats().Compactions)
	}
	if len(agent2.sessionApproved) != 0 {
		t.Fatalf("LoadSession 必须清空 sessionApproved 授权缓存，实际=%v", agent2.sessionApproved)
	}

	// 验证恢复后继续对话时模型收到了完整恢复的历史 + 新问题
	if ans, err := agent2.Send("恢复后的问题", nil); err != nil || ans != "ok-resumed" {
		t.Fatalf("恢复后 Send 失败: ans=%q err=%v", ans, err)
	}
	if seenHistLen != wantHistLen+1 {
		t.Fatalf("恢复后传给模型的历史长度应为 %d，实际=%d", wantHistLen+1, seenHistLen)
	}

	// 验证 write_file 在 LoadSession 清空授权后会再次触发审批
	promptsBefore := prompts
	_, failed := agent2.executeWithApproval(Call{ID: "c-check", Name: "write_file", Args: Object{"path": "b.txt", "content": "x"}})
	if failed || prompts != promptsBefore+1 {
		t.Fatalf("LoadSession 后 write_file 应重新请求审批: failed=%v prompts=%d(before %d)", failed, prompts, promptsBefore)
	}
}

func TestFailedTurnRollbackDoesNotCorruptSavedSession(t *testing.T) {
	ws := t.TempDir()
	store := NewSessionStore(DefaultSessionDir(ws))

	failNext := false
	agent := Agent{
		Protocol:      "chat",
		Model:         "test-model",
		WorkspaceRoot: ws,
		SessionID:     "rollback-safe",
		SessionStore:  store,
		Complete: func(history []Object, _ Emit) (Reply, error) {
			if failNext {
				return Reply{}, errors.New("模拟网络中断")
			}
			return Reply{
				Text:  "第一轮成功",
				Items: []Object{{"role": "assistant", "content": "第一轮成功"}},
				Usage: Usage{InputTokens: 15, OutputTokens: 8, TotalTokens: 23},
			}, nil
		},
	}

	if _, err := agent.Send("第一轮", nil); err != nil {
		t.Fatal(err)
	}
	path, err := store.Path("rollback-safe")
	if err != nil {
		t.Fatal(err)
	}
	beforeBytes, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	beforeLen := agent.HistoryLen()

	// 第二轮失败：内存历史必须回滚，磁盘文件必须保持原样
	failNext = true
	if _, err := agent.Send("第二轮会失败", nil); err == nil {
		t.Fatal("预期第二轮返回错误")
	}
	if agent.HistoryLen() != beforeLen {
		t.Fatalf("失败轮次未回滚内存历史: got=%d want=%d", agent.HistoryLen(), beforeLen)
	}
	afterBytes, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if string(afterBytes) != string(beforeBytes) {
		t.Fatalf("失败轮次不应覆盖已保存的会话文件!\nbefore:\n%s\nafter:\n%s", string(beforeBytes), string(afterBytes))
	}
}

func TestEstimateTokensAndContextStats(t *testing.T) {
	if got := EstimateTokens(nil); got != 0 {
		t.Fatalf("空历史估算应为 0，实际=%d", got)
	}
	shortHist := []Object{{"role": "user", "content": "hello"}}
	longHist := []Object{
		{"role": "user", "content": "hello"},
		{"role": "assistant", "content": strings.Repeat("中文上下文测试内容", 40)},
	}
	t1 := EstimateTokens(shortHist)
	t1Again := EstimateTokens(shortHist)
	t2 := EstimateTokens(longHist)
	if t1 != t1Again || t1 <= 0 || t2 <= t1 {
		t.Fatalf("Token 估算应确定且单调递增: t1=%d t1Again=%d t2=%d", t1, t1Again, t2)
	}

	agent := Agent{
		Protocol:         "chat",
		MaxContextTokens: 1000,
		history:          longHist,
		compactions:      2,
	}
	stats := agent.ContextStats()
	if stats.EstimatedTokens != t2 || stats.MaxContextTokens != 1000 || stats.Compactions != 2 || stats.MessageCount != 2 || stats.TurnCount != 1 {
		t.Fatalf("ContextStats 结果异常: %+v", stats)
	}
	if stats.UtilizationPercent <= 0 || stats.UtilizationPercent >= 100 {
		t.Fatalf("UtilizationPercent 异常: %.2f", stats.UtilizationPercent)
	}
}

func TestTurnBoundaryCompactionAcrossAllThreeProtocols(t *testing.T) {
	t.Run("chat_never_splits_tool_call_and_tool_result", func(t *testing.T) {
		hist := []Object{
			// Turn 1 (with tool)
			{"role": "user", "content": "第一轮查版本"},
			{"role": "assistant", "content": "", "tool_calls": []Object{{"id": "call_1", "type": "function", "function": Object{"name": "runtime_version", "arguments": "{}"}}}},
			{"role": "tool", "tool_call_id": "call_1", "content": "go1.26.0"},
			{"role": "assistant", "content": "版本是 go1.26.0"},
			// Turn 2 (with tool)
			{"role": "user", "content": "第二轮列文件"},
			{"role": "assistant", "content": "", "tool_calls": []Object{{"id": "call_2", "type": "function", "function": Object{"name": "list_files", "arguments": "{}"}}}},
			{"role": "tool", "tool_call_id": "call_2", "content": "main.go"},
			{"role": "assistant", "content": "有 main.go"},
			// Turn 3 (recent - kept intact with tool!)
			{"role": "user", "content": "第三轮读文件"},
			{"role": "assistant", "content": "", "tool_calls": []Object{{"id": "call_3", "type": "function", "function": Object{"name": "read_file", "arguments": `{"path":"main.go"}`}}}},
			{"role": "tool", "tool_call_id": "call_3", "content": "1: package main"},
			{"role": "assistant", "content": "已读取 main.go"},
			// Turn 4 (recent - kept intact)
			{"role": "user", "content": "第四轮总结"},
			{"role": "assistant", "content": "一切正常"},
		}
		agent := Agent{Protocol: "chat", KeepRecentTurns: 2, history: hist}
		res, err := agent.Compact()
		if err != nil || !res.Compacted || !res.UsedFallback || res.SummarizedTurns != 2 {
			t.Fatalf("Chat 压缩异常: res=%+v err=%v", res, err)
		}
		// 摘要对 (2条) + Turn 3 (4条) + Turn 4 (2条) = 8条
		if len(agent.history) != 8 {
			t.Fatalf("Chat 压缩后应保留 8 条消息，实际=%d: %+v", len(agent.history), agent.history)
		}
		if !strings.HasPrefix(str(agent.history[0]["content"]), summaryHeader) || str(agent.history[1]["role"]) != "assistant" {
			t.Fatalf("前两条应为摘要问答对: %+v", agent.history[:2])
		}
		if str(agent.history[2]["content"]) != "第三轮读文件" || str(agent.history[4]["role"]) != "tool" || str(agent.history[4]["tool_call_id"]) != "call_3" {
			t.Fatalf("Turn 3 的 tool_call/tool_result 遭到破坏: %+v", agent.history[2:6])
		}
	})

	t.Run("responses_never_splits_function_call_and_output", func(t *testing.T) {
		hist := []Object{
			{"role": "user", "content": "R1"},
			{"type": "function_call", "call_id": "fc_1", "name": "runtime_version", "arguments": "{}"},
			{"type": "function_call_output", "call_id": "fc_1", "output": "go1.26.0"},
			{"type": "message", "role": "assistant", "content": []Object{{"type": "output_text", "text": "R1答"}}},
			{"role": "user", "content": "R2"},
			{"type": "function_call", "call_id": "fc_2", "name": "list_files", "arguments": "{}"},
			{"type": "function_call_output", "call_id": "fc_2", "output": "README.md"},
			{"type": "message", "role": "assistant", "content": []Object{{"type": "output_text", "text": "R2答"}}},
			{"role": "user", "content": "R3"},
			{"type": "message", "role": "assistant", "content": []Object{{"type": "output_text", "text": "R3答"}}},
		}
		agent := Agent{Protocol: "responses", KeepRecentTurns: 2, history: hist}
		res, err := agent.Compact()
		if err != nil || !res.Compacted || res.SummarizedTurns != 1 {
			t.Fatalf("Responses 压缩异常: res=%+v err=%v", res, err)
		}
		// 摘要对 (2) + R2 (4) + R3 (2) = 8
		if len(agent.history) != 8 {
			t.Fatalf("Responses 压缩后应为 8 条，实际=%d", len(agent.history))
		}
		if str(agent.history[2]["content"]) != "R2" || str(agent.history[3]["type"]) != "function_call" || str(agent.history[4]["type"]) != "function_call_output" {
			t.Fatalf("Responses function_call 与 output 被错误拆分: %+v", agent.history[2:6])
		}
	})

	t.Run("anthropic_tool_result_user_message_is_not_a_turn_boundary", func(t *testing.T) {
		// 模拟经过 JSON 反序列化后的历史（content 块为 []any 而非 []Object）
		rawHist := []Object{
			{"role": "user", "content": "A1查版本"},
			{"role": "assistant", "content": []Object{{"type": "tool_use", "id": "tu_1", "name": "runtime_version", "input": Object{}}}},
			{"role": "user", "content": []Object{{"type": "tool_result", "tool_use_id": "tu_1", "content": "go1.26.0", "is_error": false}}},
			{"role": "assistant", "content": []Object{{"type": "text", "text": "A1答"}}},
			{"role": "user", "content": "A2查文件"},
			{"role": "assistant", "content": []Object{{"type": "tool_use", "id": "tu_2", "name": "list_files", "input": Object{}}}},
			{"role": "user", "content": []Object{{"type": "tool_result", "tool_use_id": "tu_2", "content": "agent.go", "is_error": false}}},
			{"role": "assistant", "content": []Object{{"type": "text", "text": "A2答"}}},
			{"role": "user", "content": "A3结束"},
			{"role": "assistant", "content": []Object{{"type": "text", "text": "A3答"}}},
		}
		// 经过 JSON round-trip 验证 []any 也能正确识别轮次边界
		encoded, err := json.Marshal(rawHist)
		if err != nil {
			t.Fatal(err)
		}
		var reloaded []Object
		if err := json.Unmarshal(encoded, &reloaded); err != nil {
			t.Fatal(err)
		}

		turns := groupHistoryIntoTurns(reloaded)
		if len(turns) != 3 || len(turns[0]) != 4 || len(turns[1]) != 4 || len(turns[2]) != 2 {
			t.Fatalf("Anthropic 轮次分组错误（绝不能把 tool_result 当新轮次）: got %d turns", len(turns))
		}

		agent := Agent{Protocol: "anthropic", KeepRecentTurns: 2, history: reloaded}
		res, err := agent.Compact()
		if err != nil || !res.Compacted || res.SummarizedTurns != 1 {
			t.Fatalf("Anthropic 压缩异常: res=%+v err=%v", res, err)
		}
		// 摘要对 (2) + A2 (4) + A3 (2) = 8
		if len(agent.history) != 8 {
			t.Fatalf("Anthropic 压缩后应为 8 条，实际=%d", len(agent.history))
		}
		if str(agent.history[2]["content"]) != "A2查文件" {
			t.Fatalf("A2 轮次起始异常: %+v", agent.history[2])
		}
		if _, isStr := agent.history[4]["content"].(string); isStr {
			t.Fatalf("A2 的 tool_result 块结构丢失: %+v", agent.history[4])
		}
	})
}

func TestCompactionPrimaryLLMFallbackAndAutoTrigger(t *testing.T) {
	makeThreeTurns := func() []Object {
		return []Object{
			{"role": "user", "content": "目标：重构配置文件 " + strings.Repeat("细节说明", 30)},
			{"role": "assistant", "content": "已规划重构方案 " + strings.Repeat("步骤描述", 30)},
			{"role": "user", "content": "第二轮补充要求"},
			{"role": "assistant", "content": "已记录第二轮要求"},
			{"role": "user", "content": "第三轮当前问题"},
			{"role": "assistant", "content": "第三轮回答"},
		}
	}

	t.Run("primary_llm_summary", func(t *testing.T) {
		agent := Agent{
			Protocol:        "chat",
			KeepRecentTurns: 2,
			history:         makeThreeTurns(),
			Complete: func(history []Object, _ Emit) (Reply, error) {
				return Reply{
					Text:  "LLM 摘要：核心目标为重构配置文件。",
					Usage: Usage{InputTokens: 80, OutputTokens: 20, TotalTokens: 100},
				}, nil
			},
		}
		res, err := agent.Compact()
		if err != nil || !res.Compacted || res.UsedFallback {
			t.Fatalf("应使用第一级 LLM 摘要: res=%+v err=%v", res, err)
		}
		if !strings.Contains(str(agent.history[0]["content"]), "LLM 摘要：核心目标为重构配置文件。") {
			t.Fatalf("摘要内容不符: %q", str(agent.history[0]["content"]))
		}
		if agent.Usage().TotalTokens != 100 || agent.ContextStats().Compactions != 1 {
			t.Fatalf("LLM 摘要用量或压缩计数异常: usage=%+v stats=%+v", agent.Usage(), agent.ContextStats())
		}
	})

	t.Run("fallback_on_error_empty_or_tool_calls", func(t *testing.T) {
		cases := []struct {
			name     string
			complete Complete
		}{
			{
				name: "error",
				complete: func([]Object, Emit) (Reply, error) {
					return Reply{}, errors.New("摘要服务超时")
				},
			},
			{
				name: "empty_text",
				complete: func([]Object, Emit) (Reply, error) {
					return Reply{Text: "   "}, nil
				},
			},
			{
				name: "unexpected_tool_call",
				complete: func([]Object, Emit) (Reply, error) {
					return Reply{Calls: []Call{{ID: "x", Name: "list_files", Args: Object{}}}}, nil
				},
			},
		}
		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				agent := Agent{
					Protocol:        "chat",
					KeepRecentTurns: 2,
					history:         makeThreeTurns(),
					Complete:        tc.complete,
				}
				res, err := agent.Compact()
				if err != nil || !res.Compacted || !res.UsedFallback {
					t.Fatalf("%s 应退回确定性兜底摘要且不崩溃: res=%+v err=%v", tc.name, res, err)
				}
				summary := str(agent.history[0]["content"])
				if !strings.Contains(summary, "目标：重构配置文件") || !strings.Contains(summary, "已规划重构方案") {
					t.Fatalf("兜底摘要未保留旧轮次关键信息: %q", summary)
				}
			})
		}
	})

	t.Run("auto_compaction_triggers_before_model_loop_and_saves", func(t *testing.T) {
		store := NewSessionStore(t.TempDir())
		var observedPromptHasSummary bool
		agent := Agent{
			Protocol:         "chat",
			Model:            "local/qwen4",
			SessionID:        "auto-compact",
			SessionStore:     store,
			MaxContextTokens: 120, // 阈值 = 90 tokens，3 轮长历史必超预算
			KeepRecentTurns:  2,
			history:          makeThreeTurns(),
			Complete: func(history []Object, _ Emit) (Reply, error) {
				last := str(history[len(history)-1]["content"])
				if len(history) == 1 && strings.Contains(last, "压缩为简洁的中文摘要") {
					return Reply{Text: "自动压缩摘要：已完成配置重构前期讨论。"}, nil
				}
				observedPromptHasSummary = len(history) > 0 && strings.HasPrefix(str(history[0]["content"]), summaryHeader)
				return Reply{
					Text:  "第四轮正常回复",
					Items: []Object{{"role": "assistant", "content": "第四轮正常回复"}},
					Usage: Usage{InputTokens: 60, OutputTokens: 15, TotalTokens: 75},
				}, nil
			},
		}

		ans, err := agent.Send("第四轮继续推进", nil)
		if err != nil || ans != "第四轮正常回复" {
			t.Fatalf("自动压缩后 Send 失败: ans=%q err=%v", ans, err)
		}
		if !observedPromptHasSummary {
			t.Fatal("模型调用前未触发自动上下文压缩")
		}
		if agent.ContextStats().Compactions != 1 {
			t.Fatalf("自动压缩计数应为 1，实际=%d", agent.ContextStats().Compactions)
		}
		saved, err := store.Load("auto-compact")
		if err != nil || saved.Compactions != 1 || !strings.HasPrefix(str(saved.History[0]["content"]), summaryHeader) {
			t.Fatalf("自动压缩结果未持久化到磁盘: err=%v saved=%+v", err, saved)
		}
	})

	t.Run("manual_compact_noop_when_turns_not_enough", func(t *testing.T) {
		agent := Agent{
			Protocol:        "chat",
			KeepRecentTurns: 2,
			history: []Object{
				{"role": "user", "content": "u1"},
				{"role": "assistant", "content": "a1"},
				{"role": "user", "content": "u2"},
				{"role": "assistant", "content": "a2"},
			},
		}
		res, err := agent.Compact()
		if err != nil || res.Compacted || res.BeforeMessages != 4 || res.AfterMessages != 4 {
			t.Fatalf("轮次不足时 Compact 应优雅跳过: res=%+v err=%v", res, err)
		}
	})
}

func TestParseCLIArgsStage4Flags(t *testing.T) {
	opts, err := parseCLIArgs([]string{
		"--local", "chat",
		"--session", "work-01",
		"--session-dir", "/tmp/my-sessions",
		"--resume",
		"--max-context-tokens", "16000",
	})
	if err != nil {
		t.Fatal(err)
	}
	if opts.sessionID != "work-01" || opts.sessionDir != "/tmp/my-sessions" || !opts.resume || opts.maxContextTokens != 16000 {
		t.Fatalf("空格形式 Stage 4 参数解析异常: %+v", opts)
	}

	optsEq, err := parseCLIArgs([]string{
		"--session=work-02",
		"--session-dir=/tmp/other",
		"--max-context-tokens=8192",
	})
	if err != nil {
		t.Fatal(err)
	}
	if optsEq.sessionID != "work-02" || optsEq.sessionDir != "/tmp/other" || optsEq.maxContextTokens != 8192 {
		t.Fatalf("等号形式 Stage 4 参数解析异常: %+v", optsEq)
	}

	for _, bad := range [][]string{
		{"--session"},
		{"--session-dir"},
		{"--max-context-tokens"},
		{"--max-context-tokens", "0"},
		{"--max-context-tokens=-5"},
	} {
		if _, err := parseCLIArgs(bad); err == nil {
			t.Errorf("非法 CLI 参数 %v 应返回错误", bad)
		}
	}
}

func TestCompactedHistoryAcceptedByAnthropicAndResponsesSDK(t *testing.T) {
	t.Run("anthropic_reloaded_and_compacted_history", func(t *testing.T) {
		var receivedMsgs []any
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			var body map[string]any
			_ = json.NewDecoder(r.Body).Decode(&body)
			receivedMsgs, _ = body["messages"].([]any)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"id": "msg_after_compact",
				"type": "message",
				"role": "assistant",
				"model": "claude-test",
				"content": [{"type": "text", "text": "继续回答成功"}],
				"stop_reason": "end_turn",
				"usage": {"input_tokens": 50, "output_tokens": 10}
			}`))
		}))
		defer srv.Close()

		store := NewSessionStore(t.TempDir())
		rec := SessionRecord{
			Version:   1,
			SessionID: "ant-compact",
			Protocol:  "anthropic",
			Model:     "claude-test",
			History: append(
				makeSummaryPair("历史摘要内容"),
				Object{"role": "user", "content": "查版本"},
				Object{"role": "assistant", "content": []Object{{"type": "tool_use", "id": "tu_1", "name": "runtime_version", "input": Object{}}}},
				Object{"role": "user", "content": []Object{{"type": "tool_result", "tool_use_id": "tu_1", "content": "go1.26.0", "is_error": false}}},
				Object{"role": "assistant", "content": []Object{{"type": "text", "text": "go1.26.0"}}},
			),
		}
		if _, err := store.Save(rec); err != nil {
			t.Fatal(err)
		}

		client := Client{Protocol: "anthropic", BaseURL: srv.URL, Model: "claude-test", Key: "local", Timeout: 5 * time.Second}
		agent := Agent{Protocol: "anthropic", Model: "claude-test", Complete: client.Complete, SessionStore: store}
		if _, err := agent.LoadSession("ant-compact"); err != nil {
			t.Fatal(err)
		}

		ans, err := agent.Send("后续问题", nil)
		if err != nil || ans != "继续回答成功" {
			t.Fatalf("Anthropic 恢复压缩历史后请求失败: ans=%q err=%v", ans, err)
		}
		// 摘要(2) + tool轮次(4) + 新问题(1) = 7
		if len(receivedMsgs) != 7 {
			t.Fatalf("Anthropic SDK 发送消息数量应为 7，实际=%d", len(receivedMsgs))
		}
	})

	t.Run("responses_compacted_history", func(t *testing.T) {
		var receivedInput []any
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			var body map[string]any
			_ = json.NewDecoder(r.Body).Decode(&body)
			receivedInput, _ = body["input"].([]any)
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write([]byte(`{
				"id": "resp_after_compact",
				"object": "response",
				"status": "completed",
				"model": "gpt-test",
				"output": [{"id": "m1", "type": "message", "role": "assistant", "status": "completed", "content": [{"type": "output_text", "text": "Responses继续成功", "annotations": []}]}],
				"usage": {"input_tokens": 40, "output_tokens": 8, "total_tokens": 48}
			}`))
		}))
		defer srv.Close()

		client := Client{Protocol: "responses", BaseURL: srv.URL + "/v1", Model: "gpt-test", Key: "local", Timeout: 5 * time.Second}
		agent := Agent{
			Protocol: "responses",
			Model:    "gpt-test",
			Complete: client.Complete,
			history:  makeSummaryPair("历史摘要内容"),
		}
		ans, err := agent.Send("继续", nil)
		if err != nil || ans != "Responses继续成功" {
			t.Fatalf("Responses 压缩历史请求失败: ans=%q err=%v", ans, err)
		}
		if len(receivedInput) != 3 {
			t.Fatalf("Responses SDK 发送 input 条数应为 3，实际=%d", len(receivedInput))
		}
	})
}
