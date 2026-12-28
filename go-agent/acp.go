package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	acpProtocolVersion          = 1
	acpAgentName                = "go-agent"
	acpAgentTitle               = "Go Coding Agent"
	acpAgentVersion             = "0.7.0"
	acpMaxLineBytes             = 16 * 1024 * 1024
	defaultAcpPermissionTimeout = 5 * time.Minute

	rpcCodeParseError     = -32700
	rpcCodeInvalidRequest = -32600
	rpcCodeMethodNotFound = -32601
	rpcCodeInvalidParams  = -32602
	rpcCodeInternalError  = -32603
)

// AcpServerConfig 保存 ACP Server 创建每个会话时复用的运行配置（与 CLI 参数一一对应）。
type AcpServerConfig struct {
	DefaultWorkspace string
	SessionDir       string
	Protocol         string
	Model            string
	BaseClient       *Client
	// CompleteFactory 为可选模型工厂（离线演示与单元测试注入模拟模型；为 nil 时基于 BaseClient 创建真实 SDK 客户端）。
	CompleteFactory            func(sessionID, cwd string, pm *PluginManager) Complete
	CompleteWithContextFactory func(sessionID, cwd string, pm *PluginManager) func(context.Context, []Object, Emit) (Reply, error)
	AutoApprove                bool
	TraceEvents                bool
	NoDefaultPlugins           bool
	HooksPath                  string
	McpConfigPath              string
	MaxConcurrency             int
	MaxContextTokens           int
	MaxSteps                   int
	AuditLogger                AuditLogger
	PermissionTimeout          time.Duration
}

// acpRPCError 表示标准 JSON-RPC 2.0 错误对象。
type acpRPCError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

// acpIncomingMessage 统一解析从客户端读入的 JSON-RPC 2.0 帧（请求、通知或响应）。
type acpIncomingMessage struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Params  json.RawMessage `json:"params,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *acpRPCError    `json:"error,omitempty"`
}

// acpPendingResponse 封装客户端对 Agent 发起的双向请求（如 session/request_permission）的回复。
type acpPendingResponse struct {
	Result json.RawMessage
	Error  *acpRPCError
	Err    error
}

// acpSession 表示一个由 ACP Server 管理的活跃会话实例（绑定独立 Agent、PluginManager 与 McpManager）。
type acpSession struct {
	sessionID     string
	cwd           string
	store         *SessionStore
	agent         *Agent
	eventBus      *EventBus
	hookRegistry  *HookRegistry
	pluginManager *PluginManager
	mcpManager    *McpManager
	scheduler     *TaskScheduler

	// mu 保护活跃轮次状态（turnCtx/turnCancel）与列表展示元数据（title/updatedAt），避免与 session/list、session/cancel 并发竞争。
	mu         sync.Mutex
	title      string
	updatedAt  string
	turnCtx    context.Context
	turnCancel context.CancelFunc
	closed     bool
}

func (s *acpSession) currentTurnContext() context.Context {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.turnCtx != nil {
		return s.turnCtx
	}
	return context.Background()
}

func (s *acpSession) cancelActiveTurn() {
	s.mu.Lock()
	cancel := s.turnCancel
	s.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func (s *acpSession) close() {
	s.mu.Lock()
	if s.closed {
		s.mu.Unlock()
		return
	}
	s.closed = true
	cancel := s.turnCancel
	s.mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if s.mcpManager != nil {
		_ = s.mcpManager.Close()
	}
}

// AcpServer 实现标准 ACP（Agent Client Protocol）v1 的 stdio JSON-RPC 2.0 服务端。
// 对应 Java 中的单读循环 + 线程池执行 session/prompt + ConcurrentHashMap 关联双向请求响应模型：
// - 主读循环持续读取客户端消息，绝不被 session/prompt 阻塞；
// - session/prompt 在独立 goroutine（由 sync.WaitGroup 追踪）中运行，因此可并发接收 session/request_permission 回复与 session/cancel 通知；
// - 所有写入 out 的 JSON-RPC 2.0 帧由 writeMu 串行化保护，每帧严格占一行 JSON + '\n'；所有诊断日志仅输出到 os.Stderr。
type AcpServer struct {
	in  io.Reader
	out io.Writer
	cfg AcpServerConfig

	writeMu sync.Mutex

	nextReqID        atomic.Int64
	pendingMu        sync.Mutex
	pendingResponses map[string]chan acpPendingResponse
	closed           bool

	sessionsMu sync.RWMutex
	sessions   map[string]*acpSession

	wg sync.WaitGroup
}

// NewAcpServer 创建一个绑定到指定 io.Reader / io.Writer 的 ACP v1 服务端。
// 在实机模式传入 os.Stdin / os.Stdout；在离线演示与单元测试中传入 io.Pipe() 即可复用同一套协议栈。
func NewAcpServer(in io.Reader, out io.Writer, cfg AcpServerConfig) *AcpServer {
	if strings.TrimSpace(cfg.Protocol) == "" {
		cfg.Protocol = "chat"
	}
	if strings.TrimSpace(cfg.Model) == "" && cfg.BaseClient != nil {
		cfg.Model = cfg.BaseClient.Model
	}
	if strings.TrimSpace(cfg.Model) == "" {
		cfg.Model = "offline-demo"
	}
	return &AcpServer{
		in:               in,
		out:              out,
		cfg:              cfg,
		pendingResponses: map[string]chan acpPendingResponse{},
		sessions:         map[string]*acpSession{},
	}
}

// Run 使用默认后台上下文启动 ACP 主读循环，直到输入流 EOF 或出错。
func (s *AcpServer) Run() error {
	return s.Serve(context.Background())
}

// Serve 启动 ACP JSON-RPC 2.0 服务端主读循环，退出时优雅取消在途轮次、唤醒等待中的权限请求并回收全部会话 MCP 子进程。
func (s *AcpServer) Serve(parentCtx context.Context) error {
	if parentCtx == nil {
		parentCtx = context.Background()
	}
	serverCtx, serverCancel := context.WithCancel(parentCtx)
	defer func() {
		serverCancel()
		s.failAllPending(errors.New("ACP 服务端已关闭"))
		s.cancelAllSessions()
		s.wg.Wait()
		s.closeAllSessions()
	}()

	scanner := bufio.NewScanner(s.in)
	// 放宽单行上限至 16MB，以支持携带较大 embeddedContext 资源块的 session/prompt 消息。
	scanner.Buffer(make([]byte, 0, 64*1024), acpMaxLineBytes)

	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "" {
			continue
		}
		s.handleLine(serverCtx, line)
	}
	return scanner.Err()
}

func (s *AcpServer) effectivePermissionTimeout() time.Duration {
	if s.cfg.PermissionTimeout > 0 {
		return s.cfg.PermissionTimeout
	}
	return defaultAcpPermissionTimeout
}

func (s *AcpServer) defaultWorkspace() string {
	ws := strings.TrimSpace(s.cfg.DefaultWorkspace)
	if ws == "" {
		ws = "."
	}
	if realPath, err := resolveWorkspaceRoot(ws); err == nil {
		return realPath
	}
	return ws
}

func (s *AcpServer) sessionStoreFor(cwd string) *SessionStore {
	if strings.TrimSpace(s.cfg.SessionDir) != "" {
		return NewSessionStore(s.cfg.SessionDir)
	}
	return NewSessionStore(DefaultSessionDir(cwd))
}

// -------------------- JSON-RPC 2.0 帧读写与双向请求关联 --------------------

func (s *AcpServer) writeFrame(payload any) error {
	raw, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("序列化 ACP JSON-RPC 帧失败: %w", err)
	}
	raw = append(raw, '\n')
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	if _, err := s.out.Write(raw); err != nil {
		return fmt.Errorf("写入 ACP 输出流失败: %w", err)
	}
	return nil
}

func (s *AcpServer) sendResult(id json.RawMessage, result any) {
	if !hasJSONRPCID(id) {
		return
	}
	if err := s.writeFrame(Object{
		"jsonrpc": "2.0",
		"id":      id,
		"result":  result,
	}); err != nil {
		_, _ = fmt.Fprintf(os.Stderr, "[acp] 发送响应失败: %v\n", err)
	}
}

func (s *AcpServer) sendError(id json.RawMessage, code int, message string) {
	var respID any = nil
	if hasJSONRPCID(id) {
		respID = id
	}
	if err := s.writeFrame(Object{
		"jsonrpc": "2.0",
		"id":      respID,
		"error": acpRPCError{
			Code:    code,
			Message: message,
		},
	}); err != nil {
		_, _ = fmt.Fprintf(os.Stderr, "[acp] 发送错误响应失败: %v\n", err)
	}
}

func (s *AcpServer) sendNotification(method string, params any) {
	if err := s.writeFrame(Object{
		"jsonrpc": "2.0",
		"method":  method,
		"params":  params,
	}); err != nil {
		_, _ = fmt.Fprintf(os.Stderr, "[acp] 发送通知 %s 失败: %v\n", method, err)
	}
}

func (s *AcpServer) sendSessionUpdate(sessionID string, update Object) {
	s.sendNotification("session/update", Object{
		"sessionId": sessionID,
		"update":    update,
	})
}

// sendClientRequest 由 Agent 主动向 Client 发起双向 JSON-RPC 2.0 请求（例如 session/request_permission），
// 并在 select 中同时等待客户端回复、turnCtx 取消信号或权限超时。
func (s *AcpServer) sendClientRequest(ctx context.Context, method string, params any) (acpPendingResponse, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if ctx.Err() != nil {
		return acpPendingResponse{}, ctx.Err()
	}

	reqID := s.nextReqID.Add(1)
	idKey := strconv.FormatInt(reqID, 10)
	ch := make(chan acpPendingResponse, 1)

	s.pendingMu.Lock()
	if s.closed {
		s.pendingMu.Unlock()
		return acpPendingResponse{}, errors.New("ACP 服务端已关闭")
	}
	s.pendingResponses[idKey] = ch
	s.pendingMu.Unlock()

	if err := s.writeFrame(Object{
		"jsonrpc": "2.0",
		"id":      reqID,
		"method":  method,
		"params":  params,
	}); err != nil {
		s.pendingMu.Lock()
		delete(s.pendingResponses, idKey)
		s.pendingMu.Unlock()
		return acpPendingResponse{}, err
	}

	timer := time.NewTimer(s.effectivePermissionTimeout())
	defer timer.Stop()

	select {
	case resp := <-ch:
		if resp.Err != nil {
			return acpPendingResponse{}, resp.Err
		}
		return resp, nil
	case <-ctx.Done():
		s.pendingMu.Lock()
		delete(s.pendingResponses, idKey)
		s.pendingMu.Unlock()
		return acpPendingResponse{}, ctx.Err()
	case <-timer.C:
		s.pendingMu.Lock()
		delete(s.pendingResponses, idKey)
		s.pendingMu.Unlock()
		return acpPendingResponse{}, fmt.Errorf("等待客户端响应 %s 超时", method)
	}
}

func (s *AcpServer) deliverClientResponse(msg acpIncomingMessage) {
	idKey, ok := normalizeJSONRPCIDKey(msg.ID)
	if !ok {
		return
	}
	s.pendingMu.Lock()
	ch, exists := s.pendingResponses[idKey]
	if exists {
		delete(s.pendingResponses, idKey)
	}
	s.pendingMu.Unlock()
	if exists {
		ch <- acpPendingResponse{
			Result: msg.Result,
			Error:  msg.Error,
		}
	}
}

func (s *AcpServer) failAllPending(err error) {
	s.pendingMu.Lock()
	s.closed = true
	pending := s.pendingResponses
	s.pendingResponses = map[string]chan acpPendingResponse{}
	s.pendingMu.Unlock()

	for _, ch := range pending {
		ch <- acpPendingResponse{Err: err}
	}
}

func (s *AcpServer) cancelAllSessions() {
	s.sessionsMu.RLock()
	list := make([]*acpSession, 0, len(s.sessions))
	for _, sess := range s.sessions {
		list = append(list, sess)
	}
	s.sessionsMu.RUnlock()

	for _, sess := range list {
		sess.cancelActiveTurn()
	}
}

func (s *AcpServer) closeAllSessions() {
	s.sessionsMu.Lock()
	list := make([]*acpSession, 0, len(s.sessions))
	for _, sess := range s.sessions {
		list = append(list, sess)
	}
	s.sessions = map[string]*acpSession{}
	s.sessionsMu.Unlock()

	for _, sess := range list {
		sess.close()
	}
}

// -------------------- 请求分发 --------------------

func (s *AcpServer) handleLine(serverCtx context.Context, line string) {
	var msg acpIncomingMessage
	if err := json.Unmarshal([]byte(line), &msg); err != nil {
		s.sendError(nil, rpcCodeParseError, "Parse error: "+err.Error())
		return
	}

	// 1. 收到客户端对 Agent 主动请求的响应（无 method，且包含 id 与 result/error）
	if msg.Method == "" {
		if hasJSONRPCID(msg.ID) && (len(msg.Result) > 0 || msg.Error != nil) {
			s.deliverClientResponse(msg)
			return
		}
		if hasJSONRPCID(msg.ID) {
			s.sendError(msg.ID, rpcCodeInvalidRequest, "Invalid Request: 缺少 method 字段")
		}
		return
	}

	// 2. 分发 Client -> Agent 的 JSON-RPC 2.0 方法
	switch msg.Method {
	case "initialize":
		s.handleInitialize(msg)
	case "session/new":
		s.handleSessionNew(msg)
	case "session/list":
		s.handleSessionList(msg)
	case "session/load":
		s.handleSessionLoad(msg)
	case "session/prompt":
		s.handleSessionPrompt(serverCtx, msg)
	case "session/cancel":
		s.handleSessionCancel(msg)
	case "session/close":
		s.handleSessionClose(msg)
	default:
		if hasJSONRPCID(msg.ID) {
			s.sendError(msg.ID, rpcCodeMethodNotFound, "Method not found: "+msg.Method)
		}
	}
}

func (s *AcpServer) handleInitialize(msg acpIncomingMessage) {
	if len(msg.Params) > 0 && strings.TrimSpace(string(msg.Params)) != "null" {
		var params Object
		if err := json.Unmarshal(msg.Params, &params); err != nil {
			s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
			return
		}
	}
	s.sendResult(msg.ID, Object{
		"protocolVersion": acpProtocolVersion,
		"agentInfo": Object{
			"name":    acpAgentName,
			"title":   acpAgentTitle,
			"version": acpAgentVersion,
		},
		"agentCapabilities": Object{
			"loadSession": true,
			"promptCapabilities": Object{
				"embeddedContext": true,
				"image":           false,
				"audio":           false,
			},
			"sessionCapabilities": Object{
				"list": Object{},
			},
		},
		"authMethods": []Object{},
	})
}

func (s *AcpServer) handleSessionNew(msg acpIncomingMessage) {
	var params struct {
		Cwd        string          `json:"cwd"`
		McpServers json.RawMessage `json:"mcpServers"`
	}
	if len(msg.Params) > 0 && strings.TrimSpace(string(msg.Params)) != "null" {
		if err := json.Unmarshal(msg.Params, &params); err != nil {
			s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
			return
		}
	}

	cwd, err := s.resolveSessionCwd(params.Cwd)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, err.Error())
		return
	}
	extraMcp, err := parseAcpMcpServers(params.McpServers)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, err.Error())
		return
	}

	sessionID := NewSessionID()
	sess, err := s.createSession(sessionID, cwd, extraMcp, nil)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInternalError, err.Error())
		return
	}
	if _, err := sess.agent.SaveSession(); err != nil {
		sess.close()
		s.sendError(msg.ID, rpcCodeInternalError, "保存初始会话失败: "+err.Error())
		return
	}

	s.sessionsMu.Lock()
	s.sessions[sessionID] = sess
	s.sessionsMu.Unlock()

	s.sendResult(msg.ID, Object{
		"sessionId": sessionID,
	})
}

func (s *AcpServer) handleSessionList(msg acpIncomingMessage) {
	var params struct {
		Cwd string `json:"cwd"`
	}
	if len(msg.Params) > 0 && strings.TrimSpace(string(msg.Params)) != "null" {
		if err := json.Unmarshal(msg.Params, &params); err != nil {
			s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
			return
		}
	}

	type listItem struct {
		sessionID string
		cwd       string
		title     string
		updatedAt string
	}
	merged := map[string]listItem{}
	defaultWs := s.defaultWorkspace()

	// 收集需要扫描的 SessionStore 目录（去重）
	scanDirs := []string{}
	addStoreDir := func(ws string) {
		store := s.sessionStoreFor(ws)
		if store != nil && !slices.Contains(scanDirs, store.Dir) {
			scanDirs = append(scanDirs, store.Dir)
		}
	}
	if strings.TrimSpace(params.Cwd) != "" {
		if resolved, err := resolveWorkspaceRoot(params.Cwd); err == nil {
			addStoreDir(resolved)
		}
	}
	addStoreDir(defaultWs)

	// 同时合并当前所有活跃会话所在目录与内存最新元数据
	s.sessionsMu.RLock()
	activeList := make([]*acpSession, 0, len(s.sessions))
	for _, sess := range s.sessions {
		activeList = append(activeList, sess)
		if sess.store != nil && !slices.Contains(scanDirs, sess.store.Dir) {
			scanDirs = append(scanDirs, sess.store.Dir)
		}
	}
	s.sessionsMu.RUnlock()

	for _, dir := range scanDirs {
		summaries, err := NewSessionStore(dir).List()
		if err != nil {
			_, _ = fmt.Fprintf(os.Stderr, "[acp] 扫描会话目录 %s 失败: %v\n", dir, err)
			continue
		}
		for _, sm := range summaries {
			itemCwd := sm.Cwd
			if itemCwd == "" {
				itemCwd = defaultWs
			}
			merged[sm.SessionID] = listItem{
				sessionID: sm.SessionID,
				cwd:       itemCwd,
				title:     sm.Title,
				updatedAt: sm.UpdatedAt,
			}
		}
	}

	for _, sess := range activeList {
		sess.mu.Lock()
		title := sess.title
		updatedAt := sess.updatedAt
		sess.mu.Unlock()
		merged[sess.sessionID] = listItem{
			sessionID: sess.sessionID,
			cwd:       sess.cwd,
			title:     title,
			updatedAt: updatedAt,
		}
	}

	sorted := make([]listItem, 0, len(merged))
	for _, item := range merged {
		sorted = append(sorted, item)
	}
	slices.SortFunc(sorted, func(a, b listItem) int {
		ta, erra := parseSessionTime(a.updatedAt)
		tb, errb := parseSessionTime(b.updatedAt)
		if erra == nil && errb == nil {
			if tb.After(ta) {
				return 1
			}
			if ta.After(tb) {
				return -1
			}
		} else if a.updatedAt != b.updatedAt {
			return strings.Compare(b.updatedAt, a.updatedAt)
		}
		return strings.Compare(b.sessionID, a.sessionID)
	})

	items := make([]Object, 0, len(sorted))
	for _, item := range sorted {
		items = append(items, Object{
			"sessionId": item.sessionID,
			"cwd":       item.cwd,
			"title":     item.title,
			"updatedAt": item.updatedAt,
		})
	}
	s.sendResult(msg.ID, Object{
		"sessions": items,
	})
}

func (s *AcpServer) handleSessionLoad(msg acpIncomingMessage) {
	var params struct {
		SessionID  string          `json:"sessionId"`
		Cwd        string          `json:"cwd"`
		McpServers json.RawMessage `json:"mcpServers"`
	}
	if len(msg.Params) == 0 || strings.TrimSpace(string(msg.Params)) == "null" {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: 缺少 sessionId")
		return
	}
	if err := json.Unmarshal(msg.Params, &params); err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
		return
	}
	sessionID := strings.TrimSpace(params.SessionID)
	if err := ValidateSessionID(sessionID); err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, err.Error())
		return
	}

	cwd, err := s.resolveSessionCwd(params.Cwd)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, err.Error())
		return
	}
	extraMcp, err := parseAcpMcpServers(params.McpServers)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, err.Error())
		return
	}

	rec, err := s.loadSessionRecord(sessionID, cwd)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, fmt.Sprintf("加载会话 %q 失败: %v", sessionID, err))
		return
	}

	// 若调用方未显式传入 cwd，优先恢复记录中保存的有效工作目录。
	effectiveCwd := cwd
	if strings.TrimSpace(params.Cwd) == "" && strings.TrimSpace(rec.Cwd) != "" {
		if resolved, resolveErr := resolveWorkspaceRoot(rec.Cwd); resolveErr == nil {
			effectiveCwd = resolved
		}
	}

	sess, err := s.createSession(rec.SessionID, effectiveCwd, extraMcp, &rec)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInternalError, err.Error())
		return
	}

	s.sessionsMu.Lock()
	old := s.sessions[rec.SessionID]
	s.sessions[rec.SessionID] = sess
	s.sessionsMu.Unlock()
	if old != nil {
		old.close()
	}

	// 按 ACP 规范，在返回 session/load 结果前通过 session/update 重放历史用户与助手文本轮次。
	s.replayHistoryUpdates(rec.SessionID, rec.History)

	s.sendResult(msg.ID, Object{
		"sessionId": rec.SessionID,
	})
}

func (s *AcpServer) replayHistoryUpdates(sessionID string, history []Object) {
	for _, turn := range groupHistoryIntoTurns(history) {
		if isSummaryTurn(turn) {
			continue
		}
		d := digestTurn(turn)
		if d.userText != "" {
			s.sendSessionUpdate(sessionID, Object{
				"sessionUpdate": "user_message_chunk",
				"content": Object{
					"type": "text",
					"text": d.userText,
				},
			})
		}
		if d.assistantText != "" {
			s.sendSessionUpdate(sessionID, Object{
				"sessionUpdate": "agent_message_chunk",
				"content": Object{
					"type": "text",
					"text": d.assistantText,
				},
			})
		}
	}
}

func (s *AcpServer) handleSessionPrompt(serverCtx context.Context, msg acpIncomingMessage) {
	var params struct {
		SessionID string          `json:"sessionId"`
		Prompt    json.RawMessage `json:"prompt"`
	}
	if len(msg.Params) == 0 || strings.TrimSpace(string(msg.Params)) == "null" {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: 缺少 sessionId 与 prompt")
		return
	}
	if err := json.Unmarshal(msg.Params, &params); err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
		return
	}
	sessionID := strings.TrimSpace(params.SessionID)
	if sessionID == "" {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: sessionId 不能为空")
		return
	}

	s.sessionsMu.RLock()
	sess, exists := s.sessions[sessionID]
	s.sessionsMu.RUnlock()
	if !exists || sess == nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, "未找到活跃会话: "+sessionID)
		return
	}

	promptText, err := parseAcpPrompt(params.Prompt)
	if err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, err.Error())
		return
	}

	turnCtx, turnCancel := context.WithCancel(serverCtx)
	sess.mu.Lock()
	if sess.closed {
		sess.mu.Unlock()
		turnCancel()
		s.sendError(msg.ID, rpcCodeInvalidParams, "会话已关闭: "+sessionID)
		return
	}
	if sess.turnCancel != nil {
		sess.mu.Unlock()
		turnCancel()
		s.sendError(msg.ID, rpcCodeInvalidParams, "该会话已有正在执行的对话轮次")
		return
	}
	sess.turnCtx = turnCtx
	sess.turnCancel = turnCancel
	sess.mu.Unlock()

	// 复制请求 ID 切片，避免后续扫描缓冲区复用影响异步 goroutine。
	reqID := slices.Clone(msg.ID)

	// 在独立 goroutine 中执行对话轮次，让主读循环持续响应 session/request_permission 回复与 session/cancel 通知。
	s.wg.Add(1)
	go func() {
		defer s.wg.Done()
		defer func() {
			turnCancel()
			sess.mu.Lock()
			sess.turnCtx = nil
			sess.turnCancel = nil
			sess.mu.Unlock()
		}()

		s.runSessionPromptTurn(turnCtx, sess, reqID, promptText)
	}()
}

func (s *AcpServer) runSessionPromptTurn(turnCtx context.Context, sess *acpSession, reqID json.RawMessage, promptText string) {
	// 订阅本会话事件总线，将 tool_before / tool_after 实时映射为 ACP tool_call / tool_call_update 通知。
	unsub := sess.eventBus.Subscribe(func(ev AgentEvent) {
		switch ev.Type {
		case EventToolBefore:
			toolName := str(ev.Data["tool_name"])
			callID := str(ev.Data["call_id"])
			if callID == "" {
				callID = fmt.Sprintf("tool-%d", s.nextReqID.Add(1))
			}
			title := str(ev.Data["summary"])
			if title == "" {
				title = toolName
			}
			rawInput := obj(ev.Data["args"])
			risk := RiskLevel(str(ev.Data["risk"]))
			s.sendSessionUpdate(sess.sessionID, Object{
				"sessionUpdate": "tool_call",
				"toolCallId":    callID,
				"title":         title,
				"name":          toolName,
				"kind":          acpToolKind(toolName, risk),
				"status":        "pending",
				"rawInput":      rawInput,
			})
		case EventToolAfter:
			callID := str(ev.Data["call_id"])
			isErr, _ := ev.Data["error"].(bool)
			status := "completed"
			if isErr {
				status = "failed"
			}
			preview := str(ev.Data["output_preview"])
			s.sendSessionUpdate(sess.sessionID, Object{
				"sessionUpdate": "tool_call_update",
				"toolCallId":    callID,
				"status":        status,
				"content": []Object{
					{
						"type": "content",
						"content": Object{
							"type": "text",
							"text": preview,
						},
					},
				},
			})
		}
	})
	defer unsub()

	var emittedText atomic.Bool
	emit := func(delta string) {
		if delta == "" {
			return
		}
		emittedText.Store(true)
		s.sendSessionUpdate(sess.sessionID, Object{
			"sessionUpdate": "agent_message_chunk",
			"content": Object{
				"type": "text",
				"text": delta,
			},
		})
	}

	finalText, err := sess.agent.SendWithContext(turnCtx, promptText, emit)
	if err == nil {
		if !emittedText.Load() && finalText != "" {
			emit(finalText)
		}
		now := time.Now().UTC().Format(time.RFC3339Nano)
		sess.mu.Lock()
		if sess.title == "" {
			sess.title = truncateRunes(collapseWhitespace(promptText), 60)
		}
		sess.updatedAt = now
		sess.mu.Unlock()
		s.sendResult(reqID, Object{"stopReason": "end_turn"})
		return
	}

	if errors.Is(err, ErrTurnCancelled) || turnCtx.Err() != nil {
		s.sendResult(reqID, Object{"stopReason": "cancelled"})
		return
	}
	if errors.Is(err, ErrMaxStepsReached) {
		s.sendResult(reqID, Object{"stopReason": "max_turn_requests"})
		return
	}
	s.sendError(reqID, rpcCodeInternalError, err.Error())
}

func (s *AcpServer) handleSessionCancel(msg acpIncomingMessage) {
	var params struct {
		SessionID string `json:"sessionId"`
	}
	if len(msg.Params) > 0 && strings.TrimSpace(string(msg.Params)) != "null" {
		if err := json.Unmarshal(msg.Params, &params); err != nil {
			if hasJSONRPCID(msg.ID) {
				s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
			}
			return
		}
	}
	sessionID := strings.TrimSpace(params.SessionID)
	s.sessionsMu.RLock()
	sess := s.sessions[sessionID]
	s.sessionsMu.RUnlock()
	if sess != nil {
		sess.cancelActiveTurn()
	}
	// ACP 允许 session/cancel 作为通知（无 id）或请求（有 id）发送。
	if hasJSONRPCID(msg.ID) {
		s.sendResult(msg.ID, Object{})
	}
}

func (s *AcpServer) handleSessionClose(msg acpIncomingMessage) {
	var params struct {
		SessionID string `json:"sessionId"`
	}
	if len(msg.Params) == 0 || strings.TrimSpace(string(msg.Params)) == "null" {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: 缺少 sessionId")
		return
	}
	if err := json.Unmarshal(msg.Params, &params); err != nil {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: "+err.Error())
		return
	}
	sessionID := strings.TrimSpace(params.SessionID)
	if sessionID == "" {
		s.sendError(msg.ID, rpcCodeInvalidParams, "Invalid params: sessionId 不能为空")
		return
	}

	s.sessionsMu.Lock()
	sess, exists := s.sessions[sessionID]
	if exists {
		delete(s.sessions, sessionID)
	}
	s.sessionsMu.Unlock()

	if sess != nil {
		sess.close()
	}
	s.sendResult(msg.ID, Object{})
}

// -------------------- 会话装配与双向权限审批桥接 --------------------

func (s *AcpServer) resolveSessionCwd(rawCwd string) (string, error) {
	trimmed := strings.TrimSpace(rawCwd)
	if trimmed == "" {
		return resolveWorkspaceRoot(s.defaultWorkspace())
	}
	return resolveWorkspaceRoot(trimmed)
}

func (s *AcpServer) loadSessionRecord(sessionID, cwd string) (SessionRecord, error) {
	store := s.sessionStoreFor(cwd)
	rec, err := store.Load(sessionID)
	if err == nil {
		return rec, nil
	}
	// 当未显式固定 SessionDir 且指定了不同 cwd 时，尝试回退到默认工作区的会话存储目录。
	if strings.TrimSpace(s.cfg.SessionDir) == "" {
		defaultWs := s.defaultWorkspace()
		if defaultWs != cwd {
			if fallbackRec, fallbackErr := s.sessionStoreFor(defaultWs).Load(sessionID); fallbackErr == nil {
				return fallbackRec, nil
			}
		}
	}
	return SessionRecord{}, err
}

func (s *AcpServer) createSession(sessionID, cwd string, extraMcp map[string]McpServerConfig, loaded *SessionRecord) (*acpSession, error) {
	store := s.sessionStoreFor(cwd)
	eventBus := NewEventBus()
	hookRegistry := NewHookRegistry()
	pluginManager := NewPluginManager(eventBus, hookRegistry)
	if !s.cfg.NoDefaultPlugins {
		pluginManager.Register(SafetyGuardPlugin{})
		pluginManager.Register(SecretRedactorPlugin{})
	}
	if s.cfg.TraceEvents {
		pluginManager.Register(ConsoleTracerPlugin{Writer: os.Stderr})
	}
	if _, _, err := LoadAndRegisterShellHooks(hookRegistry, cwd, s.cfg.HooksPath); err != nil {
		return nil, err
	}

	mcpManager := NewMcpManager(cwd)
	if _, mcpCfg, found, err := LoadMcpConfigAutoOrExplicit(cwd, s.cfg.McpConfigPath); err != nil {
		_ = mcpManager.Close()
		return nil, err
	} else if found {
		if err := mcpManager.ConnectConfig(mcpCfg); err != nil {
			_ = mcpManager.Close()
			return nil, err
		}
	}
	if len(extraMcp) > 0 {
		if err := mcpManager.ConnectConfig(McpConfig{McpServers: extraMcp}); err != nil {
			_ = mcpManager.Close()
			return nil, err
		}
	}
	mcpManager.RegisterTools(pluginManager)

	now := time.Now().UTC().Format(time.RFC3339Nano)
	sess := &acpSession{
		sessionID:     sessionID,
		cwd:           cwd,
		store:         store,
		eventBus:      eventBus,
		hookRegistry:  hookRegistry,
		pluginManager: pluginManager,
		mcpManager:    mcpManager,
		updatedAt:     now,
	}

	var approver Approver
	if s.cfg.AutoApprove {
		approver = func(ApprovalRequest) ApprovalDecision { return AllowOnce }
	} else {
		approver = s.newAcpApprover(sess)
	}

	maxContextTokens := s.cfg.MaxContextTokens
	if maxContextTokens <= 0 {
		maxContextTokens = defaultMaxContextTokens
	}
	maxConc := s.cfg.MaxConcurrency
	if maxConc <= 0 {
		maxConc = defaultMaxConcurrency
	}

	agent := &Agent{
		Protocol:         s.cfg.Protocol,
		Model:            s.cfg.Model,
		WorkspaceRoot:    cwd,
		Approver:         approver,
		AuditLogger:      s.cfg.AuditLogger,
		SessionID:        sessionID,
		SessionStore:     store,
		MaxContextTokens: maxContextTokens,
		MaxSteps:         s.cfg.MaxSteps,
		EventBus:         eventBus,
		Hooks:            hookRegistry,
		Plugins:          pluginManager,
	}

	var sessionClient *Client
	if s.cfg.BaseClient != nil {
		c := *s.cfg.BaseClient
		sessionClient = &c
	}

	runner := NewSubAgentRunner(agent, sessionClient)
	scheduler := NewTaskScheduler(runner, maxConc)
	pluginManager.Register(SubAgentPlugin{Scheduler: scheduler})
	sess.scheduler = scheduler

	// 在全部插件、MCP 与 SubAgent 工具注册完毕后，再把工具清单同步给模型调用入口。
	if s.cfg.CompleteWithContextFactory != nil {
		fn := s.cfg.CompleteWithContextFactory(sessionID, cwd, pluginManager)
		agent.CompleteWithContext = fn
		agent.Complete = func(history []Object, emit Emit) (Reply, error) {
			return fn(context.Background(), history, emit)
		}
	} else if s.cfg.CompleteFactory != nil {
		agent.Complete = s.cfg.CompleteFactory(sessionID, cwd, pluginManager)
	} else if sessionClient != nil {
		sessionClient.ExtraTools = pluginManager.ExtraToolDefs()
		agent.Complete = sessionClient.Complete
		agent.CompleteWithContext = sessionClient.CompleteWithContext
	} else {
		_ = mcpManager.Close()
		return nil, errors.New("ACP Server 未配置可用模型客户端")
	}

	if loaded != nil {
		agent.ApplySession(*loaded)
		title := strings.TrimSpace(loaded.Title)
		if title == "" {
			title = deriveSessionTitle(loaded.History)
		}
		sess.title = title
		if loaded.UpdatedAt != "" {
			sess.updatedAt = loaded.UpdatedAt
		}
	}

	sess.agent = agent
	return sess, nil
}

// newAcpApprover 将 Agent 的 Approver 桥接为 Agent -> Client 的双向 session/request_permission 请求。
// 严格遵守 fail-closed 原则：只有客户端明确返回 outcome="selected" 且 optionId 为 allow_once 或 allow_always 时才放行；
// 其余任何情况（reject_once、cancelled、未知 optionId、网络/协议错误、超时或会话被取消）一律返回 Deny。
func (s *AcpServer) newAcpApprover(sess *acpSession) Approver {
	return func(req ApprovalRequest) ApprovalDecision {
		turnCtx := sess.currentTurnContext()
		if turnCtx.Err() != nil {
			return Deny
		}
		toolCallID := strings.TrimSpace(req.CallID)
		if toolCallID == "" {
			toolCallID = fmt.Sprintf("perm-%d", s.nextReqID.Add(1))
		}
		params := Object{
			"sessionId": sess.sessionID,
			"toolCall": Object{
				"toolCallId": toolCallID,
				"title":      req.Summary,
				"kind":       acpToolKind(req.ToolName, req.Risk),
				"rawInput":   cloneObject(req.Args),
			},
			"options": []Object{
				{
					"optionId": "allow_once",
					"name":     "允许本次 (Allow once)",
					"kind":     "allow_once",
				},
				{
					"optionId": "allow_always",
					"name":     "本会话同类自动允许 (Always allow)",
					"kind":     "allow_always",
				},
				{
					"optionId": "reject_once",
					"name":     "拒绝 (Reject)",
					"kind":     "reject_once",
				},
			},
		}

		resp, err := s.sendClientRequest(turnCtx, "session/request_permission", params)
		if err != nil || resp.Error != nil || len(resp.Result) == 0 {
			return Deny
		}

		var parsed struct {
			Outcome struct {
				Outcome  string `json:"outcome"`
				OptionID string `json:"optionId"`
			} `json:"outcome"`
		}
		if err := json.Unmarshal(resp.Result, &parsed); err != nil {
			return Deny
		}
		if parsed.Outcome.Outcome != "selected" {
			return Deny
		}
		switch parsed.Outcome.OptionID {
		case "allow_once":
			return AllowOnce
		case "allow_always":
			return AllowSession
		default:
			return Deny
		}
	}
}

// -------------------- 参数解析与协议字段映射辅助函数 --------------------

func acpToolKind(toolName string, risk RiskLevel) string {
	switch toolName {
	case "read_file", "list_files", "runtime_version":
		return "read"
	case "write_file", "edit_file":
		return "edit"
	case "shell":
		return "execute"
	default:
		if risk == RiskWrite {
			return "edit"
		}
		return "other"
	}
}

func hasJSONRPCID(raw json.RawMessage) bool {
	trimmed := strings.TrimSpace(string(raw))
	return trimmed != "" && trimmed != "null"
}

func normalizeJSONRPCIDKey(raw json.RawMessage) (string, bool) {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		return "", false
	}
	var num int64
	if err := json.Unmarshal([]byte(trimmed), &num); err == nil {
		return strconv.FormatInt(num, 10), true
	}
	var strID string
	if err := json.Unmarshal([]byte(trimmed), &strID); err == nil && strID != "" {
		return strID, true
	}
	return trimmed, true
}

// parseAcpPrompt 解析 ACP session/prompt 的 prompt 字段：
// 1. 标准 ACP 内容块数组：支持 {type:"text", text}、{type:"resource", resource:{uri, text}} 与 {type:"resource_link", uri, name}；
// 2. 防御性兼容纯字符串 prompt。
func parseAcpPrompt(raw json.RawMessage) (string, error) {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		return "", errors.New("Invalid params: prompt 不能为空")
	}

	// 防御性支持纯字符串形式
	var plain string
	if err := json.Unmarshal([]byte(trimmed), &plain); err == nil {
		if strings.TrimSpace(plain) == "" {
			return "", errors.New("Invalid params: prompt 文本不能为空")
		}
		return plain, nil
	}

	var blocks []struct {
		Type     string `json:"type"`
		Text     string `json:"text"`
		URI      string `json:"uri"`
		Name     string `json:"name"`
		Resource *struct {
			URI  string `json:"uri"`
			Text string `json:"text"`
		} `json:"resource"`
	}
	if err := json.Unmarshal([]byte(trimmed), &blocks); err != nil {
		return "", fmt.Errorf("Invalid params: prompt 必须是内容块数组或字符串: %w", err)
	}

	var parts []string
	for _, b := range blocks {
		switch b.Type {
		case "text":
			if strings.TrimSpace(b.Text) != "" {
				parts = append(parts, b.Text)
			}
		case "resource":
			if b.Resource != nil && strings.TrimSpace(b.Resource.Text) != "" {
				uri := strings.TrimSpace(b.Resource.URI)
				if uri != "" {
					parts = append(parts, fmt.Sprintf("[Resource: %s]\n%s", uri, b.Resource.Text))
				} else {
					parts = append(parts, b.Resource.Text)
				}
			}
		case "resource_link":
			uri := strings.TrimSpace(b.URI)
			if uri != "" {
				if strings.TrimSpace(b.Name) != "" {
					parts = append(parts, fmt.Sprintf("[ResourceLink: %s (%s)]", b.Name, uri))
				} else {
					parts = append(parts, fmt.Sprintf("[ResourceLink: %s]", uri))
				}
			}
		}
	}
	joined := strings.TrimSpace(strings.Join(parts, "\n\n"))
	if joined == "" {
		return "", errors.New("Invalid params: prompt 未包含有效文本或资源内容")
	}
	return joined, nil
}

// parseAcpMcpServers 同时兼容 ACP v1 数组格式 [{name, command, args, env}] 与映射格式 {name: {command, args, env}}。
// 仅连接 stdio 类型（提供非空 command）；HTTP/SSE 类型暂忽略以避免阻塞本地 stdio 流程。
func parseAcpMcpServers(raw json.RawMessage) (map[string]McpServerConfig, error) {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" || trimmed == "[]" || trimmed == "{}" {
		return nil, nil
	}

	// 1. 标准 ACP 数组格式
	if strings.HasPrefix(trimmed, "[") {
		var entries []struct {
			Name           string          `json:"name"`
			Command        string          `json:"command"`
			Args           []string        `json:"args"`
			Env            json.RawMessage `json:"env"`
			TimeoutSeconds int             `json:"timeout_seconds"`
		}
		if err := json.Unmarshal([]byte(trimmed), &entries); err != nil {
			return nil, fmt.Errorf("Invalid params: 解析 mcpServers 数组失败: %w", err)
		}
		result := map[string]McpServerConfig{}
		for idx, item := range entries {
			if strings.TrimSpace(item.Command) == "" {
				continue
			}
			name := strings.TrimSpace(item.Name)
			if name == "" {
				name = fmt.Sprintf("mcp-%d", idx+1)
			}
			envMap, err := parseAcpEnv(item.Env)
			if err != nil {
				return nil, fmt.Errorf("Invalid params: mcpServers[%d].env 非法: %w", idx, err)
			}
			result[name] = McpServerConfig{
				Command:        item.Command,
				Args:           item.Args,
				Env:            envMap,
				TimeoutSeconds: item.TimeoutSeconds,
			}
		}
		return result, nil
	}

	// 2. 兼容 .agent/mcp.json 对象映射格式
	var asMap map[string]McpServerConfig
	if err := json.Unmarshal([]byte(trimmed), &asMap); err != nil {
		return nil, fmt.Errorf("Invalid params: 解析 mcpServers 失败: %w", err)
	}
	result := map[string]McpServerConfig{}
	for name, cfg := range asMap {
		if strings.TrimSpace(cfg.Command) == "" {
			continue
		}
		result[name] = cfg
	}
	return result, nil
}

func parseAcpEnv(raw json.RawMessage) (map[string]string, error) {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		return nil, nil
	}
	if strings.HasPrefix(trimmed, "[") {
		var pairs []struct {
			Name  string `json:"name"`
			Value string `json:"value"`
		}
		if err := json.Unmarshal([]byte(trimmed), &pairs); err != nil {
			return nil, err
		}
		env := make(map[string]string, len(pairs))
		for _, p := range pairs {
			if p.Name != "" {
				env[p.Name] = p.Value
			}
		}
		return env, nil
	}
	var env map[string]string
	if err := json.Unmarshal([]byte(trimmed), &env); err != nil {
		return nil, err
	}
	return env, nil
}

// -------------------- 离线 ACP 回环演示（供 runDemo 调用） --------------------

// runAcpLoopbackDemo 通过一对内存 io.Pipe() 驱动真实的 AcpServer，完整演示第七阶段 ACP v1 闭环：
// initialize -> session/new -> session/prompt（流式 agent_message_chunk + tool_call + 双向 session/request_permission -> tool_call_update）-> session/list -> session/load（历史重放）-> session/close。
func runAcpLoopbackDemo(workspaceDir string) error {
	c2sR, c2sW := io.Pipe()
	s2cR, s2cW := io.Pipe()

	server := NewAcpServer(c2sR, s2cW, AcpServerConfig{
		DefaultWorkspace: workspaceDir,
		Protocol:         "chat",
		Model:            "offline-acp-demo",
		CompleteFactory: func(sessionID, cwd string, _ *PluginManager) Complete {
			step := 0
			return func(history []Object, emit Emit) (Reply, error) {
				step++
				if step == 1 {
					return Reply{
						Calls: []Call{
							{
								ID:   "acp-call-1",
								Name: "write_file",
								Args: Object{"path": "acp-note.txt", "content": "Hello from Stage 7 ACP v1 Server!\n"},
							},
						},
						Items:      []Object{{"role": "assistant", "content": "准备写入 acp-note.txt"}},
						Usage:      Usage{InputTokens: 60, OutputTokens: 20, TotalTokens: 80},
						DurationMs: 10,
					}, nil
				}
				toolOut := str(history[len(history)-1]["content"])
				chunks := []string{"ACP 写入完成：", toolOut}
				for _, ch := range chunks {
					if emit != nil {
						emit(ch)
					}
				}
				full := strings.Join(chunks, "")
				return Reply{
					Text:       full,
					Items:      []Object{{"role": "assistant", "content": full}},
					Usage:      Usage{InputTokens: 80, OutputTokens: 24, TotalTokens: 104},
					DurationMs: 12,
				}, nil
			}
		},
	})

	serverErrCh := make(chan error, 1)
	go func() {
		serverErrCh <- server.Run()
		_ = s2cW.Close()
	}()

	sendFrame := func(frame Object) error {
		raw, err := json.Marshal(frame)
		if err != nil {
			return err
		}
		_, err = c2sW.Write(append(raw, '\n'))
		return err
	}

	scanner := bufio.NewScanner(s2cR)
	scanner.Buffer(make([]byte, 0, 64*1024), acpMaxLineBytes)

	readUntilResponse := func(targetID int64, onMessage func(msg acpIncomingMessage) error) (acpIncomingMessage, error) {
		wantKey := strconv.FormatInt(targetID, 10)
		for scanner.Scan() {
			var msg acpIncomingMessage
			if err := json.Unmarshal([]byte(scanner.Text()), &msg); err != nil {
				return acpIncomingMessage{}, err
			}
			if msg.Method == "" {
				if key, ok := normalizeJSONRPCIDKey(msg.ID); ok && key == wantKey {
					return msg, nil
				}
			}
			if onMessage != nil {
				if err := onMessage(msg); err != nil {
					return acpIncomingMessage{}, err
				}
			}
		}
		if err := scanner.Err(); err != nil {
			return acpIncomingMessage{}, err
		}
		return acpIncomingMessage{}, io.EOF
	}

	fmt.Println("\n--- Stage 7 · ACP v1 stdio 回环演示（基于 io.Pipe()） ---")

	// 1. initialize
	if err := sendFrame(Object{
		"jsonrpc": "2.0",
		"id":      1,
		"method":  "initialize",
		"params":  Object{"protocolVersion": 1, "clientInfo": Object{"name": "demo-client", "version": "1.0.0"}},
	}); err != nil {
		return err
	}
	initResp, err := readUntilResponse(1, nil)
	if err != nil {
		return fmt.Errorf("ACP initialize 失败: %w", err)
	}
	fmt.Printf("[ACP 1/6] initialize -> %s\n", string(initResp.Result))

	// 2. session/new
	if err := sendFrame(Object{
		"jsonrpc": "2.0",
		"id":      2,
		"method":  "session/new",
		"params":  Object{"cwd": workspaceDir},
	}); err != nil {
		return err
	}
	newResp, err := readUntilResponse(2, nil)
	if err != nil {
		return fmt.Errorf("ACP session/new 失败: %w", err)
	}
	var newParsed struct {
		SessionID string `json:"sessionId"`
	}
	if err := json.Unmarshal(newResp.Result, &newParsed); err != nil {
		return err
	}
	fmt.Printf("[ACP 2/6] session/new -> sessionId=%s\n", newParsed.SessionID)

	// 3. session/prompt（含流式更新 + 双向 session/request_permission）
	if err := sendFrame(Object{
		"jsonrpc": "2.0",
		"id":      3,
		"method":  "session/prompt",
		"params": Object{
			"sessionId": newParsed.SessionID,
			"prompt": []Object{
				{"type": "text", "text": "创建 acp-note.txt 并汇报结果"},
			},
		},
	}); err != nil {
		return err
	}
	var streamed strings.Builder
	var updateTypes []string
	permApproved := false
	promptResp, err := readUntilResponse(3, func(msg acpIncomingMessage) error {
		switch msg.Method {
		case "session/update":
			var p struct {
				Update Object `json:"update"`
			}
			if err := json.Unmarshal(msg.Params, &p); err == nil {
				uType := str(p.Update["sessionUpdate"])
				updateTypes = append(updateTypes, uType)
				if uType == "agent_message_chunk" {
					content := obj(p.Update["content"])
					streamed.WriteString(str(content["text"]))
				}
			}
		case "session/request_permission":
			permApproved = true
			return sendFrame(Object{
				"jsonrpc": "2.0",
				"id":      msg.ID,
				"result": Object{
					"outcome": Object{
						"outcome":  "selected",
						"optionId": "allow_once",
					},
				},
			})
		}
		return nil
	})
	if err != nil {
		return fmt.Errorf("ACP session/prompt 失败: %w", err)
	}
	fmt.Printf("[ACP 3/6] session/prompt -> result=%s | permissionApproved=%v | updates=%v | streamed=%q\n",
		string(promptResp.Result), permApproved, updateTypes, streamed.String())

	// 4. session/list
	if err := sendFrame(Object{
		"jsonrpc": "2.0",
		"id":      4,
		"method":  "session/list",
		"params":  Object{"cwd": workspaceDir},
	}); err != nil {
		return err
	}
	listResp, err := readUntilResponse(4, nil)
	if err != nil {
		return fmt.Errorf("ACP session/list 失败: %w", err)
	}
	fmt.Printf("[ACP 4/6] session/list -> %s\n", string(listResp.Result))

	// 5. session/load（验证历史重放）
	if err := sendFrame(Object{
		"jsonrpc": "2.0",
		"id":      5,
		"method":  "session/load",
		"params":  Object{"sessionId": newParsed.SessionID, "cwd": workspaceDir},
	}); err != nil {
		return err
	}
	var replayedTypes []string
	loadResp, err := readUntilResponse(5, func(msg acpIncomingMessage) error {
		if msg.Method == "session/update" {
			var p struct {
				Update Object `json:"update"`
			}
			if err := json.Unmarshal(msg.Params, &p); err == nil {
				replayedTypes = append(replayedTypes, str(p.Update["sessionUpdate"]))
			}
		}
		return nil
	})
	if err != nil {
		return fmt.Errorf("ACP session/load 失败: %w", err)
	}
	fmt.Printf("[ACP 5/6] session/load -> result=%s | replayed=%v\n", string(loadResp.Result), replayedTypes)

	// 6. session/close
	if err := sendFrame(Object{
		"jsonrpc": "2.0",
		"id":      6,
		"method":  "session/close",
		"params":  Object{"sessionId": newParsed.SessionID},
	}); err != nil {
		return err
	}
	closeResp, err := readUntilResponse(6, nil)
	if err != nil {
		return fmt.Errorf("ACP session/close 失败: %w", err)
	}
	fmt.Printf("[ACP 6/6] session/close -> %s\n", string(closeResp.Result))

	_ = c2sW.Close()
	if err := <-serverErrCh; err != nil {
		return fmt.Errorf("ACP 回环服务端退出异常: %w", err)
	}
	return nil
}
