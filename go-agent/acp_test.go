package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
)

// acpTestHarness 封装基于 io.Pipe() 的内存级 ACP 客户端-服务端测试夹具，便于并发安全读写每条 JSON-RPC 2.0 帧。
type acpTestHarness struct {
	t      *testing.T
	c2sW   *io.PipeWriter
	s2cR   *io.PipeReader
	msgCh  chan acpIncomingMessage
	errCh  chan error
	doneCh chan error
	nextID atomic.Int64
}

func startAcpTestHarness(t *testing.T, cfg AcpServerConfig) *acpTestHarness {
	t.Helper()
	c2sR, c2sW := io.Pipe()
	s2cR, s2cW := io.Pipe()

	server := NewAcpServer(c2sR, s2cW, cfg)
	h := &acpTestHarness{
		t:      t,
		c2sW:   c2sW,
		s2cR:   s2cR,
		msgCh:  make(chan acpIncomingMessage, 128),
		errCh:  make(chan error, 1),
		doneCh: make(chan error, 1),
	}

	go func() {
		h.doneCh <- server.Run()
		_ = s2cW.Close()
	}()

	go func() {
		scanner := bufio.NewScanner(s2cR)
		scanner.Buffer(make([]byte, 0, 64*1024), acpMaxLineBytes)
		for scanner.Scan() {
			line := strings.TrimSpace(scanner.Text())
			if line == "" {
				continue
			}
			var msg acpIncomingMessage
			if err := json.Unmarshal([]byte(line), &msg); err != nil {
				h.errCh <- err
				close(h.msgCh)
				return
			}
			h.msgCh <- msg
		}
		if err := scanner.Err(); err != nil {
			h.errCh <- err
		}
		close(h.msgCh)
	}()

	t.Cleanup(func() {
		_ = h.c2sW.Close()
		select {
		case err := <-h.doneCh:
			if err != nil {
				t.Errorf("ACP Server 退出异常: %v", err)
			}
		case <-time.After(5 * time.Second):
			t.Errorf("等待 ACP Server 退出超时")
		}
	})

	return h
}

func (h *acpTestHarness) sendRaw(line string) {
	h.t.Helper()
	if _, err := h.c2sW.Write([]byte(line + "\n")); err != nil {
		h.t.Fatalf("写入原始帧失败: %v", err)
	}
}

func (h *acpTestHarness) sendFrame(frame Object) {
	h.t.Helper()
	raw, err := json.Marshal(frame)
	if err != nil {
		h.t.Fatalf("序列化测试帧失败: %v", err)
	}
	h.sendRaw(string(raw))
}

func (h *acpTestHarness) sendRequest(method string, params any) int64 {
	h.t.Helper()
	id := h.nextID.Add(1)
	frame := Object{
		"jsonrpc": "2.0",
		"id":      id,
		"method":  method,
	}
	if params != nil {
		frame["params"] = params
	}
	h.sendFrame(frame)
	return id
}

func (h *acpTestHarness) sendNotification(method string, params any) {
	h.t.Helper()
	frame := Object{
		"jsonrpc": "2.0",
		"method":  method,
	}
	if params != nil {
		frame["params"] = params
	}
	h.sendFrame(frame)
}

func (h *acpTestHarness) nextMessage(timeout time.Duration) acpIncomingMessage {
	h.t.Helper()
	select {
	case msg, ok := <-h.msgCh:
		if !ok {
			select {
			case err := <-h.errCh:
				h.t.Fatalf("读取服务端帧出错: %v", err)
			default:
			}
			h.t.Fatal("服务端输出流已提前关闭（EOF）")
		}
		return msg
	case <-time.After(timeout):
		h.t.Fatalf("等待服务端消息超时（>%v）", timeout)
		return acpIncomingMessage{}
	}
}

func (h *acpTestHarness) waitResponse(targetID int64, onOther func(acpIncomingMessage)) acpIncomingMessage {
	h.t.Helper()
	wantKey := strconv.FormatInt(targetID, 10)
	deadline := time.After(5 * time.Second)
	for {
		select {
		case msg, ok := <-h.msgCh:
			if !ok {
				h.t.Fatalf("等待响应 id=%d 时服务端流已关闭", targetID)
			}
			if msg.Method == "" {
				if key, ok := normalizeJSONRPCIDKey(msg.ID); ok && key == wantKey {
					return msg
				}
			}
			if onOther != nil {
				onOther(msg)
			}
		case <-deadline:
			h.t.Fatalf("等待响应 id=%d 超时", targetID)
		}
	}
}

func decodeUpdate(t *testing.T, msg acpIncomingMessage) (string, Object) {
	t.Helper()
	var payload struct {
		SessionID string `json:"sessionId"`
		Update    Object `json:"update"`
	}
	if err := json.Unmarshal(msg.Params, &payload); err != nil {
		t.Fatalf("解析 session/update 失败: %v (%s)", err, string(msg.Params))
	}
	return payload.SessionID, payload.Update
}

func TestAcpInitializeHandshake(t *testing.T) {
	ws := t.TempDir()
	h := startAcpTestHarness(t, AcpServerConfig{
		DefaultWorkspace: ws,
		Protocol:         "chat",
		Model:            "test-model",
		CompleteFactory: func(string, string, *PluginManager) Complete {
			return func([]Object, Emit) (Reply, error) {
				return Reply{Text: "ok", Items: []Object{{"role": "assistant", "content": "ok"}}}, nil
			}
		},
	})

	id := h.sendRequest("initialize", Object{
		"protocolVersion": 1,
		"clientInfo":      Object{"name": "t3-code", "version": "1.0.0"},
	})
	resp := h.waitResponse(id, nil)
	if resp.Error != nil {
		t.Fatalf("initialize 返回错误: %+v", resp.Error)
	}

	var parsed struct {
		ProtocolVersion int `json:"protocolVersion"`
		AgentInfo       struct {
			Name    string `json:"name"`
			Title   string `json:"title"`
			Version string `json:"version"`
		} `json:"agentInfo"`
		AgentCapabilities struct {
			LoadSession        bool `json:"loadSession"`
			PromptCapabilities struct {
				EmbeddedContext bool `json:"embeddedContext"`
				Image           bool `json:"image"`
				Audio           bool `json:"audio"`
			} `json:"promptCapabilities"`
			SessionCapabilities struct {
				List Object `json:"list"`
			} `json:"sessionCapabilities"`
		} `json:"agentCapabilities"`
		AuthMethods []any `json:"authMethods"`
	}
	if err := json.Unmarshal(resp.Result, &parsed); err != nil {
		t.Fatalf("解析 initialize 结果失败: %v", err)
	}
	if parsed.ProtocolVersion != 1 {
		t.Fatalf("protocolVersion 应为 1，实际=%d", parsed.ProtocolVersion)
	}
	if parsed.AgentInfo.Name != "go-agent" || parsed.AgentInfo.Title != "Go Coding Agent" || parsed.AgentInfo.Version != "0.7.0" {
		t.Fatalf("agentInfo 不符: %+v", parsed.AgentInfo)
	}
	if !parsed.AgentCapabilities.LoadSession || !parsed.AgentCapabilities.PromptCapabilities.EmbeddedContext ||
		parsed.AgentCapabilities.PromptCapabilities.Image || parsed.AgentCapabilities.PromptCapabilities.Audio ||
		parsed.AgentCapabilities.SessionCapabilities.List == nil {
		t.Fatalf("agentCapabilities 不符: %+v", parsed.AgentCapabilities)
	}
	if parsed.AuthMethods == nil || len(parsed.AuthMethods) != 0 {
		t.Fatalf("authMethods 应为空数组，实际=%v", parsed.AuthMethods)
	}
}

func TestAcpSessionPromptStreamingAndToolUpdates(t *testing.T) {
	ws := t.TempDir()
	if err := os.WriteFile(filepath.Join(ws, "readme.txt"), []byte("hello acp world\n"), 0o644); err != nil {
		t.Fatal(err)
	}

	var observedUserPrompt string
	h := startAcpTestHarness(t, AcpServerConfig{
		DefaultWorkspace: ws,
		Protocol:         "chat",
		Model:            "test-model",
		CompleteFactory: func(string, string, *PluginManager) Complete {
			step := 0
			return func(history []Object, emit Emit) (Reply, error) {
				step++
				if step == 1 {
					observedUserPrompt = str(history[0]["content"])
					return Reply{
						Calls: []Call{{
							ID:   "call-read-1",
							Name: "read_file",
							Args: Object{"path": "readme.txt"},
						}},
						Items: []Object{{"role": "assistant", "content": "读取 readme.txt"}},
					}, nil
				}
				if step == 2 {
					if emit != nil {
						emit("第一段-")
						emit("第二段")
					}
					return Reply{
						Text:  "第一段-第二段",
						Items: []Object{{"role": "assistant", "content": "第一段-第二段"}},
					}, nil
				}
				// 第二轮测试纯字符串 prompt
				return Reply{
					Text:  "收到纯文本",
					Items: []Object{{"role": "assistant", "content": "收到纯文本"}},
				}, nil
			}
		},
	})

	newID := h.sendRequest("session/new", Object{"cwd": ws})
	newResp := h.waitResponse(newID, nil)
	var newResult struct {
		SessionID string `json:"sessionId"`
	}
	if err := json.Unmarshal(newResp.Result, &newResult); err != nil || newResult.SessionID == "" {
		t.Fatalf("session/new 失败: %s %v", string(newResp.Result), err)
	}

	// 发送包含 text + embedded resource 的标准 ACP prompt
	promptID := h.sendRequest("session/prompt", Object{
		"sessionId": newResult.SessionID,
		"prompt": []Object{
			{"type": "text", "text": "请阅读 readme.txt"},
			{"type": "resource", "resource": Object{"uri": "file:///ctx.md", "text": "附加上下文片段"}},
		},
	})

	var (
		streamedText  strings.Builder
		gotToolCall   Object
		gotToolUpdate Object
	)
	promptResp := h.waitResponse(promptID, func(msg acpIncomingMessage) {
		if msg.Method != "session/update" {
			return
		}
		sid, upd := decodeUpdate(t, msg)
		if sid != newResult.SessionID {
			t.Errorf("session/update 的 sessionId 不匹配: got=%q want=%q", sid, newResult.SessionID)
		}
		switch str(upd["sessionUpdate"]) {
		case "tool_call":
			gotToolCall = upd
		case "tool_call_update":
			gotToolUpdate = upd
		case "agent_message_chunk":
			streamedText.WriteString(str(obj(upd["content"])["text"]))
		}
	})
	if promptResp.Error != nil {
		t.Fatalf("session/prompt 返回错误: %+v", promptResp.Error)
	}
	var stopRes struct {
		StopReason string `json:"stopReason"`
	}
	if err := json.Unmarshal(promptResp.Result, &stopRes); err != nil || stopRes.StopReason != "end_turn" {
		t.Fatalf("stopReason 应为 end_turn，实际=%s", string(promptResp.Result))
	}
	if !strings.Contains(observedUserPrompt, "请阅读 readme.txt") || !strings.Contains(observedUserPrompt, "附加上下文片段") {
		t.Fatalf("embedded resource 未正确拼入 prompt: %q", observedUserPrompt)
	}
	if streamedText.String() != "第一段-第二段" {
		t.Fatalf("流式文本拼接不符: got=%q", streamedText.String())
	}
	if str(gotToolCall["toolCallId"]) != "call-read-1" || str(gotToolCall["name"]) != "read_file" ||
		str(gotToolCall["kind"]) != "read" || str(gotToolCall["status"]) != "pending" ||
		str(obj(gotToolCall["rawInput"])["path"]) != "readme.txt" {
		t.Fatalf("tool_call 字段异常: %+v", gotToolCall)
	}
	if str(gotToolUpdate["toolCallId"]) != "call-read-1" || str(gotToolUpdate["status"]) != "completed" {
		t.Fatalf("tool_call_update 状态异常: %+v", gotToolUpdate)
	}
	blocks, ok := objectSlice(gotToolUpdate["content"])
	if !ok || len(blocks) == 0 || !strings.Contains(str(obj(blocks[0]["content"])["text"]), "hello acp world") {
		t.Fatalf("tool_call_update content 异常: %+v", gotToolUpdate)
	}

	// 防御性测试纯字符串 prompt
	plainID := h.sendRequest("session/prompt", Object{
		"sessionId": newResult.SessionID,
		"prompt":    "纯字符串提问",
	})
	var plainChunks strings.Builder
	plainResp := h.waitResponse(plainID, func(msg acpIncomingMessage) {
		if msg.Method == "session/update" {
			_, upd := decodeUpdate(t, msg)
			if str(upd["sessionUpdate"]) == "agent_message_chunk" {
				plainChunks.WriteString(str(obj(upd["content"])["text"]))
			}
		}
	})
	if plainResp.Error != nil || plainChunks.String() != "收到纯文本" {
		t.Fatalf("纯字符串 prompt 失败: resp=%+v text=%q", plainResp, plainChunks.String())
	}
}

func TestAcpPermissionFlowAllowOnceAllowAlwaysAndFailClosed(t *testing.T) {
	t.Run("allow_once_prompts_every_time", func(t *testing.T) {
		ws := t.TempDir()
		h := startAcpTestHarness(t, AcpServerConfig{
			DefaultWorkspace: ws,
			Protocol:         "chat",
			Model:            "test-model",
			CompleteFactory: func(string, string, *PluginManager) Complete {
				step := 0
				return func([]Object, Emit) (Reply, error) {
					step++
					switch step {
					case 1:
						return Reply{
							Calls: []Call{{ID: "w1", Name: "write_file", Args: Object{"path": "a.txt", "content": "one"}}},
							Items: []Object{{"role": "assistant", "content": "write a"}},
						}, nil
					case 2:
						return Reply{
							Calls: []Call{{ID: "w2", Name: "write_file", Args: Object{"path": "b.txt", "content": "two"}}},
							Items: []Object{{"role": "assistant", "content": "write b"}},
						}, nil
					default:
						return Reply{Text: "done", Items: []Object{{"role": "assistant", "content": "done"}}}, nil
					}
				}
			},
		})

		newResp := h.waitResponse(h.sendRequest("session/new", Object{"cwd": ws}), nil)
		var newRes struct {
			SessionID string `json:"sessionId"`
		}
		_ = json.Unmarshal(newResp.Result, &newRes)

		permCount := 0
		promptID := h.sendRequest("session/prompt", Object{
			"sessionId": newRes.SessionID,
			"prompt":    []Object{{"type": "text", "text": "写两个文件"}},
		})
		resp := h.waitResponse(promptID, func(msg acpIncomingMessage) {
			if msg.Method == "session/request_permission" {
				permCount++
				var p struct {
					SessionID string   `json:"sessionId"`
					ToolCall  Object   `json:"toolCall"`
					Options   []Object `json:"options"`
				}
				if err := json.Unmarshal(msg.Params, &p); err != nil {
					t.Errorf("解析 session/request_permission 失败: %v", err)
				}
				if p.SessionID != newRes.SessionID || str(p.ToolCall["kind"]) != "edit" || len(p.Options) != 3 {
					t.Errorf("权限请求载荷异常: %+v", p)
				}
				h.sendFrame(Object{
					"jsonrpc": "2.0",
					"id":      msg.ID,
					"result": Object{
						"outcome": Object{"outcome": "selected", "optionId": "allow_once"},
					},
				})
			}
		})
		if resp.Error != nil {
			t.Fatalf("allow_once 失败: %+v", resp.Error)
		}
		if permCount != 2 {
			t.Fatalf("allow_once 应询问 2 次权限，实际=%d", permCount)
		}
		if b, err := os.ReadFile(filepath.Join(ws, "a.txt")); err != nil || string(b) != "one" {
			t.Fatalf("a.txt 写入异常: %q %v", string(b), err)
		}
		if b, err := os.ReadFile(filepath.Join(ws, "b.txt")); err != nil || string(b) != "two" {
			t.Fatalf("b.txt 写入异常: %q %v", string(b), err)
		}
	})

	t.Run("allow_always_skips_second_prompt", func(t *testing.T) {
		ws := t.TempDir()
		h := startAcpTestHarness(t, AcpServerConfig{
			DefaultWorkspace: ws,
			Protocol:         "chat",
			Model:            "test-model",
			CompleteFactory: func(string, string, *PluginManager) Complete {
				step := 0
				return func([]Object, Emit) (Reply, error) {
					step++
					switch step {
					case 1:
						return Reply{
							Calls: []Call{{ID: "w1", Name: "write_file", Args: Object{"path": "f1.txt", "content": "v1"}}},
							Items: []Object{{"role": "assistant", "content": "write f1"}},
						}, nil
					case 2:
						return Reply{
							Calls: []Call{{ID: "w2", Name: "write_file", Args: Object{"path": "f2.txt", "content": "v2"}}},
							Items: []Object{{"role": "assistant", "content": "write f2"}},
						}, nil
					default:
						return Reply{Text: "all written", Items: []Object{{"role": "assistant", "content": "all written"}}}, nil
					}
				}
			},
		})

		newResp := h.waitResponse(h.sendRequest("session/new", Object{"cwd": ws}), nil)
		var newRes struct {
			SessionID string `json:"sessionId"`
		}
		_ = json.Unmarshal(newResp.Result, &newRes)

		permCount := 0
		promptID := h.sendRequest("session/prompt", Object{
			"sessionId": newRes.SessionID,
			"prompt":    []Object{{"type": "text", "text": "连续写入两份文件"}},
		})
		resp := h.waitResponse(promptID, func(msg acpIncomingMessage) {
			if msg.Method == "session/request_permission" {
				permCount++
				h.sendFrame(Object{
					"jsonrpc": "2.0",
					"id":      msg.ID,
					"result": Object{
						"outcome": Object{"outcome": "selected", "optionId": "allow_always"},
					},
				})
			}
		})
		if resp.Error != nil {
			t.Fatalf("allow_always 失败: %+v", resp.Error)
		}
		if permCount != 1 {
			t.Fatalf("allow_always 后第二次 write_file 应免重复弹窗，实际弹窗=%d", permCount)
		}
		if b, err := os.ReadFile(filepath.Join(ws, "f2.txt")); err != nil || string(b) != "v2" {
			t.Fatalf("f2.txt 写入异常: %q %v", string(b), err)
		}
	})

	t.Run("reject_cancelled_and_unknown_option_are_fail_closed", func(t *testing.T) {
		cases := []struct {
			name    string
			file    string
			outcome Object
		}{
			{
				name:    "reject_once",
				file:    "rejected.txt",
				outcome: Object{"outcome": "selected", "optionId": "reject_once"},
			},
			{
				name:    "cancelled_outcome",
				file:    "cancelled.txt",
				outcome: Object{"outcome": "cancelled"},
			},
			{
				name:    "unknown_option_id",
				file:    "unknown.txt",
				outcome: Object{"outcome": "selected", "optionId": "super_admin_bypass"},
			},
		}

		for _, tc := range cases {
			t.Run(tc.name, func(t *testing.T) {
				ws := t.TempDir()
				h := startAcpTestHarness(t, AcpServerConfig{
					DefaultWorkspace: ws,
					Protocol:         "chat",
					Model:            "test-model",
					CompleteFactory: func(string, string, *PluginManager) Complete {
						step := 0
						return func(history []Object, _ Emit) (Reply, error) {
							step++
							if step == 1 {
								return Reply{
									Calls: []Call{{ID: "deny-1", Name: "write_file", Args: Object{"path": tc.file, "content": "must not exist"}}},
									Items: []Object{{"role": "assistant", "content": "try write"}},
								}, nil
							}
							return Reply{
								Text:  "已拒绝写入",
								Items: []Object{{"role": "assistant", "content": "已拒绝写入"}},
							}, nil
						}
					},
				})

				newResp := h.waitResponse(h.sendRequest("session/new", Object{"cwd": ws}), nil)
				var newRes struct {
					SessionID string `json:"sessionId"`
				}
				_ = json.Unmarshal(newResp.Result, &newRes)

				var sawFailedUpdate bool
				promptID := h.sendRequest("session/prompt", Object{
					"sessionId": newRes.SessionID,
					"prompt":    []Object{{"type": "text", "text": "尝试写文件"}},
				})
				resp := h.waitResponse(promptID, func(msg acpIncomingMessage) {
					switch msg.Method {
					case "session/request_permission":
						h.sendFrame(Object{
							"jsonrpc": "2.0",
							"id":      msg.ID,
							"result":  Object{"outcome": tc.outcome},
						})
					case "session/update":
						_, upd := decodeUpdate(t, msg)
						if str(upd["sessionUpdate"]) == "tool_call_update" && str(upd["status"]) == "failed" {
							sawFailedUpdate = true
						}
					}
				})
				if resp.Error != nil {
					t.Fatalf("%s 应优雅结束对话，实际错误: %+v", tc.name, resp.Error)
				}
				if !sawFailedUpdate {
					t.Fatalf("%s 拒绝后应发送 status=failed 的 tool_call_update", tc.name)
				}
				if _, err := os.Stat(filepath.Join(ws, tc.file)); !errors.Is(err, os.ErrNotExist) {
					t.Fatalf("%s 不应写入文件 %s（fail-closed 失效）", tc.name, tc.file)
				}
			})
		}
	})
}

func TestAcpSessionListAndLoadAcrossFreshServer(t *testing.T) {
	ws := t.TempDir()

	// 1. 第一个 ACP Server 实例：新建会话、完成一轮对话并关闭
	h1 := startAcpTestHarness(t, AcpServerConfig{
		DefaultWorkspace: ws,
		Protocol:         "chat",
		Model:            "test-model",
		CompleteFactory: func(string, string, *PluginManager) Complete {
			return func(history []Object, emit Emit) (Reply, error) {
				replyText := "已记住项目代号 ORION-700"
				if emit != nil {
					emit(replyText)
				}
				return Reply{
					Text:  replyText,
					Items: []Object{{"role": "assistant", "content": replyText}},
				}, nil
			}
		},
	})

	newResp := h1.waitResponse(h1.sendRequest("session/new", Object{"cwd": ws}), nil)
	var newRes struct {
		SessionID string `json:"sessionId"`
	}
	if err := json.Unmarshal(newResp.Result, &newRes); err != nil || newRes.SessionID == "" {
		t.Fatalf("session/new 失败: %s", string(newResp.Result))
	}

	p1 := h1.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "记住项目代号 ORION-700"}},
	})
	if r := h1.waitResponse(p1, nil); r.Error != nil {
		t.Fatalf("第一轮 prompt 失败: %+v", r.Error)
	}
	if r := h1.waitResponse(h1.sendRequest("session/close", Object{"sessionId": newRes.SessionID}), nil); r.Error != nil {
		t.Fatalf("session/close 失败: %+v", r.Error)
	}

	// 2. 启动全新的 ACP Server 实例（模拟 IDE 重启），验证 session/list + session/load 历史重放 + 续聊
	var seenHistoryLen int
	h2 := startAcpTestHarness(t, AcpServerConfig{
		DefaultWorkspace: ws,
		Protocol:         "chat",
		Model:            "test-model",
		CompleteFactory: func(string, string, *PluginManager) Complete {
			return func(history []Object, emit Emit) (Reply, error) {
				seenHistoryLen = len(history)
				// 验证历史中确实包含上一轮对话内容
				foundCode := false
				for _, item := range history {
					if strings.Contains(str(item["content"]), "ORION-700") {
						foundCode = true
					}
				}
				ans := "未找到代号"
				if foundCode {
					ans = "代号是 ORION-700"
				}
				if emit != nil {
					emit(ans)
				}
				return Reply{
					Text:  ans,
					Items: []Object{{"role": "assistant", "content": ans}},
				}, nil
			}
		},
	})

	listResp := h2.waitResponse(h2.sendRequest("session/list", Object{"cwd": ws}), nil)
	if listResp.Error != nil {
		t.Fatalf("session/list 失败: %+v", listResp.Error)
	}
	var listRes struct {
		Sessions []struct {
			SessionID string `json:"sessionId"`
			Cwd       string `json:"cwd"`
			Title     string `json:"title"`
			UpdatedAt string `json:"updatedAt"`
		} `json:"sessions"`
	}
	if err := json.Unmarshal(listResp.Result, &listRes); err != nil {
		t.Fatalf("解析 session/list 失败: %v", err)
	}
	if len(listRes.Sessions) != 1 || listRes.Sessions[0].SessionID != newRes.SessionID ||
		!strings.Contains(listRes.Sessions[0].Title, "ORION-700") || listRes.Sessions[0].UpdatedAt == "" {
		t.Fatalf("session/list 返回不符合预期: %+v", listRes.Sessions)
	}

	var replayed []string
	loadID := h2.sendRequest("session/load", Object{
		"sessionId": newRes.SessionID,
		"cwd":       ws,
	})
	loadResp := h2.waitResponse(loadID, func(msg acpIncomingMessage) {
		if msg.Method == "session/update" {
			_, upd := decodeUpdate(t, msg)
			replayed = append(replayed, str(upd["sessionUpdate"])+":"+str(obj(upd["content"])["text"]))
		}
	})
	if loadResp.Error != nil {
		t.Fatalf("session/load 失败: %+v", loadResp.Error)
	}
	wantReplayed := []string{
		"user_message_chunk:记住项目代号 ORION-700",
		"agent_message_chunk:已记住项目代号 ORION-700",
	}
	if !slices.Equal(replayed, wantReplayed) {
		t.Fatalf("session/load 历史重放不符:\ngot =%v\nwant=%v", replayed, wantReplayed)
	}

	// 继续对话验证历史已恢复
	var turn2Text strings.Builder
	p2 := h2.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "刚才的代号是什么？"}},
	})
	p2Resp := h2.waitResponse(p2, func(msg acpIncomingMessage) {
		if msg.Method == "session/update" {
			_, upd := decodeUpdate(t, msg)
			if str(upd["sessionUpdate"]) == "agent_message_chunk" {
				turn2Text.WriteString(str(obj(upd["content"])["text"]))
			}
		}
	})
	if p2Resp.Error != nil || seenHistoryLen != 3 || turn2Text.String() != "代号是 ORION-700" {
		t.Fatalf("恢复后续聊异常: resp=%+v historyLen=%d text=%q", p2Resp, seenHistoryLen, turn2Text.String())
	}
}

func TestAcpSessionCancelInterruptsPermissionWait(t *testing.T) {
	ws := t.TempDir()
	turn := 0
	h := startAcpTestHarness(t, AcpServerConfig{
		DefaultWorkspace:  ws,
		Protocol:          "chat",
		Model:             "test-model",
		PermissionTimeout: 10 * time.Second,
		CompleteFactory: func(string, string, *PluginManager) Complete {
			return func(history []Object, emit Emit) (Reply, error) {
				turn++
				switch turn {
				case 1:
					return Reply{Text: "首轮完成", Items: []Object{{"role": "assistant", "content": "首轮完成"}}}, nil
				case 2:
					return Reply{
						Calls: []Call{{ID: "perm-cancel-1", Name: "write_file", Args: Object{"path": "should-not-write.txt", "content": "boom"}}},
						Items: []Object{{"role": "assistant", "content": "请求写入"}},
					}, nil
				default:
					return Reply{Text: "取消后恢复正常", Items: []Object{{"role": "assistant", "content": "取消后恢复正常"}}}, nil
				}
			}
		},
	})

	newResp := h.waitResponse(h.sendRequest("session/new", Object{"cwd": ws}), nil)
	var newRes struct {
		SessionID string `json:"sessionId"`
	}
	_ = json.Unmarshal(newResp.Result, &newRes)

	// 第 1 轮正常落盘
	if r := h.waitResponse(h.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "第 1 轮"}},
	}), nil); r.Error != nil {
		t.Fatalf("第 1 轮失败: %+v", r.Error)
	}

	store := NewSessionStore(DefaultSessionDir(ws))
	beforeRec, err := store.Load(newRes.SessionID)
	if err != nil || len(beforeRec.History) != 2 {
		t.Fatalf("第 1 轮后持久化历史异常: len=%d err=%v", len(beforeRec.History), err)
	}

	// 第 2 轮触发 write_file 权限等待，客户端收到 session/request_permission 后发送 session/cancel 通知
	p2 := h.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "第 2 轮将被取消"}},
	})
	cancelSent := false
	p2Resp := h.waitResponse(p2, func(msg acpIncomingMessage) {
		if msg.Method == "session/request_permission" && !cancelSent {
			cancelSent = true
			h.sendNotification("session/cancel", Object{"sessionId": newRes.SessionID})
		}
	})
	if !cancelSent {
		t.Fatal("未收到 session/request_permission")
	}
	if p2Resp.Error != nil {
		t.Fatalf("取消应返回 stopReason=cancelled 而非 JSON-RPC 错误: %+v", p2Resp.Error)
	}
	var stopRes struct {
		StopReason string `json:"stopReason"`
	}
	if err := json.Unmarshal(p2Resp.Result, &stopRes); err != nil || stopRes.StopReason != "cancelled" {
		t.Fatalf("stopReason 应为 cancelled，实际=%s", string(p2Resp.Result))
	}

	// 验证目标文件未创建且磁盘 SessionRecord 未被污染
	if _, statErr := os.Stat(filepath.Join(ws, "should-not-write.txt")); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatalf("被取消的 write_file 不应创建文件")
	}
	afterRec, err := store.Load(newRes.SessionID)
	if err != nil || len(afterRec.History) != 2 {
		t.Fatalf("取消后磁盘会话记录应保持第 1 轮完好状态，实际 len=%d err=%v", len(afterRec.History), err)
	}

	// 验证取消后第 3 轮可正常继续
	p3Resp := h.waitResponse(h.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "第 3 轮继续"}},
	}), nil)
	if p3Resp.Error != nil {
		t.Fatalf("取消后第 3 轮应正常完成: %+v", p3Resp.Error)
	}
}

func TestAcpSessionCloseErrorsAndMaxTurnRequests(t *testing.T) {
	ws := t.TempDir()
	h := startAcpTestHarness(t, AcpServerConfig{
		DefaultWorkspace: ws,
		Protocol:         "chat",
		Model:            "test-model",
		MaxSteps:         2,
		CompleteFactory: func(string, string, *PluginManager) Complete {
			return func([]Object, Emit) (Reply, error) {
				// 每次都返回只读工具调用以触发 MaxSteps 上限
				return Reply{
					Calls: []Call{{ID: "loop-1", Name: "runtime_version", Args: Object{}}},
					Items: []Object{{"role": "assistant", "content": "loop"}},
				}, nil
			}
		},
	})

	// 1. 非法 JSON -> -32700 Parse error
	h.sendRaw("{invalid json")
	parseResp := h.nextMessage(3 * time.Second)
	if parseResp.Error == nil || parseResp.Error.Code != rpcCodeParseError {
		t.Fatalf("非法 JSON 应返回 -32700，实际=%+v", parseResp)
	}

	// 2. 未知方法 -> -32601 Method not found
	unkID := h.sendRequest("session/nonexistent", Object{})
	unkResp := h.waitResponse(unkID, nil)
	if unkResp.Error == nil || unkResp.Error.Code != rpcCodeMethodNotFound {
		t.Fatalf("未知方法应返回 -32601，实际=%+v", unkResp)
	}

	// 3. 缺少 sessionId 的 session/load -> -32602 Invalid params
	badLoadID := h.sendRequest("session/load", Object{})
	badLoadResp := h.waitResponse(badLoadID, nil)
	if badLoadResp.Error == nil || badLoadResp.Error.Code != rpcCodeInvalidParams {
		t.Fatalf("缺少 sessionId 应返回 -32602，实际=%+v", badLoadResp)
	}

	// 4. 达到步数上限 -> stopReason="max_turn_requests"
	newResp := h.waitResponse(h.sendRequest("session/new", Object{"cwd": ws}), nil)
	var newRes struct {
		SessionID string `json:"sessionId"`
	}
	_ = json.Unmarshal(newResp.Result, &newRes)

	maxResp := h.waitResponse(h.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "无限循环"}},
	}), nil)
	var stopRes struct {
		StopReason string `json:"stopReason"`
	}
	if err := json.Unmarshal(maxResp.Result, &stopRes); err != nil || stopRes.StopReason != "max_turn_requests" {
		t.Fatalf("达到步数上限应返回 max_turn_requests，实际=%s", string(maxResp.Result))
	}

	// 5. session/close 后再调用 session/prompt 应返回 -32602
	closeResp := h.waitResponse(h.sendRequest("session/close", Object{"sessionId": newRes.SessionID}), nil)
	if closeResp.Error != nil {
		t.Fatalf("session/close 失败: %+v", closeResp.Error)
	}
	afterCloseResp := h.waitResponse(h.sendRequest("session/prompt", Object{
		"sessionId": newRes.SessionID,
		"prompt":    []Object{{"type": "text", "text": "已关闭后提问"}},
	}), nil)
	if afterCloseResp.Error == nil || afterCloseResp.Error.Code != rpcCodeInvalidParams {
		t.Fatalf("session/close 后调用 prompt 应返回 -32602，实际=%+v", afterCloseResp)
	}
}

func TestAcpCLIFlagParsing(t *testing.T) {
	opts, err := parseCLIArgs([]string{
		"--acp",
		"--local",
		"chat",
		"--workspace", "/tmp/ws",
		"--auto-approve",
		"--trace-events",
		"--max-concurrency", "4",
	})
	if err != nil {
		t.Fatalf("解析 --acp CLI 参数失败: %v", err)
	}
	if !opts.acp || !opts.local || !opts.autoApprove || !opts.traceEvents || opts.workspace != "/tmp/ws" || opts.maxConcurrency != 4 {
		t.Fatalf("解析结果不符合预期: %+v", opts)
	}
	if !strings.Contains(usageLine, "--acp") {
		t.Fatalf("usageLine 应包含 --acp: %s", usageLine)
	}
}

func TestAgentSendWithContextCancellationRollback(t *testing.T) {
	ws := t.TempDir()
	store := NewSessionStore(DefaultSessionDir(ws))
	ctx, cancel := context.WithCancel(context.Background())

	step := 0
	agent := Agent{
		Protocol:      "chat",
		Model:         "test-model",
		WorkspaceRoot: ws,
		SessionID:     "cancel-rollback-test",
		SessionStore:  store,
		Approver: func(req ApprovalRequest) ApprovalDecision {
			// 在审批阶段模拟收到取消信号
			cancel()
			return AllowOnce
		},
		Complete: func(history []Object, _ Emit) (Reply, error) {
			step++
			if step == 1 {
				return Reply{Text: "first ok", Items: []Object{{"role": "assistant", "content": "first ok"}}}, nil
			}
			return Reply{
				Calls: []Call{{ID: "c2", Name: "write_file", Args: Object{"path": "rolled-back.txt", "content": "nope"}}},
				Items: []Object{{"role": "assistant", "content": "write"}},
			}, nil
		},
	}

	if _, err := agent.SendWithContext(context.Background(), "第一轮", nil); err != nil {
		t.Fatalf("第一轮失败: %v", err)
	}
	if agent.HistoryLen() != 2 {
		t.Fatalf("第一轮后 history 应为 2，实际=%d", agent.HistoryLen())
	}

	_, err := agent.SendWithContext(ctx, "第二轮将被取消", nil)
	if !errors.Is(err, ErrTurnCancelled) {
		t.Fatalf("期望返回 ErrTurnCancelled，实际=%v", err)
	}
	if agent.HistoryLen() != 2 {
		t.Fatalf("取消后内存 history 应回滚为 2，实际=%d", agent.HistoryLen())
	}
	if _, statErr := os.Stat(filepath.Join(ws, "rolled-back.txt")); !errors.Is(statErr, os.ErrNotExist) {
		t.Fatal("取消后不应执行 write_file")
	}
	rec, loadErr := store.Load("cancel-rollback-test")
	if loadErr != nil || len(rec.History) != 2 {
		t.Fatalf("取消后磁盘会话文件不应被损坏: len=%d err=%v", len(rec.History), loadErr)
	}
}
