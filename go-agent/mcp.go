package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"sort"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	mcpProtocolVersion    = "2024-11-05"
	mcpClientName         = "go-agent"
	mcpClientVersion      = "0.6.0"
	defaultMcpTimeoutSec  = 15
	maxMcpTimeoutSec      = 120
	mcpCloseGraceDuration = 500 * time.Millisecond
)

// McpServerConfig 描述单个通过 stdio 启动的 MCP Server 配置（对应 .agent/mcp.json 中的每个服务项）。
type McpServerConfig struct {
	Command        string            `json:"command"`
	Args           []string          `json:"args,omitempty"`
	Env            map[string]string `json:"env,omitempty"`
	TimeoutSeconds int               `json:"timeout_seconds,omitempty"`
}

// McpConfig 对应 .agent/mcp.json 的顶层结构：{ "mcpServers": { ... } }。
type McpConfig struct {
	McpServers map[string]McpServerConfig `json:"mcpServers"`
}

// McpToolInfo 保存从 MCP Server 的 tools/list 发现的单个远端工具元数据。
type McpToolInfo struct {
	ServerName   string
	Name         string
	FullName     string
	Description  string
	InputSchema  Object
	ReadOnlyHint bool
}

// McpServerStatus 用于 /mcp 命令展示已连接 MCP Server 的运行摘要。
type McpServerStatus struct {
	Name      string
	Command   string
	Args      []string
	ToolCount int
	Connected bool
}

// DefaultMcpConfigPath 返回工作目录下默认的 MCP 配置文件路径：<workspaceRoot>/.agent/mcp.json。
func DefaultMcpConfigPath(workspaceRoot string) string {
	return filepath.Join(workspaceRoot, ".agent", "mcp.json")
}

// LoadMcpConfig 从指定 JSON 文件读取并解析 MCP Server 配置。
func LoadMcpConfig(path string) (McpConfig, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return McpConfig{}, fmt.Errorf("读取 MCP 配置文件失败: %w", err)
	}
	var cfg McpConfig
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return McpConfig{}, fmt.Errorf("解析 MCP 配置文件失败: %w", err)
	}
	if cfg.McpServers == nil {
		cfg.McpServers = map[string]McpServerConfig{}
	}
	return cfg, nil
}

// LoadMcpConfigAutoOrExplicit 按显式路径或默认探测加载 MCP 配置：
// 1. explicitPath 非空时必须存在且合法，否则返回错误；
// 2. explicitPath 为空时自动探测 <workspaceRoot>/.agent/mcp.json，不存在则静默跳过。
func LoadMcpConfigAutoOrExplicit(workspaceRoot, explicitPath string) (string, McpConfig, bool, error) {
	targetPath := strings.TrimSpace(explicitPath)
	if targetPath == "" {
		targetPath = DefaultMcpConfigPath(workspaceRoot)
		if _, err := os.Stat(targetPath); errors.Is(err, os.ErrNotExist) {
			return "", McpConfig{}, false, nil
		}
	}
	cfg, err := LoadMcpConfig(targetPath)
	if err != nil {
		return "", McpConfig{}, false, err
	}
	return targetPath, cfg, true, nil
}

// -------------------- JSON-RPC 2.0 帧定义 --------------------

type jsonRPCRequest struct {
	JSONRPC string `json:"jsonrpc"`
	ID      int64  `json:"id"`
	Method  string `json:"method"`
	Params  any    `json:"params,omitempty"`
}

type jsonRPCNotification struct {
	JSONRPC string `json:"jsonrpc"`
	Method  string `json:"method"`
	Params  any    `json:"params,omitempty"`
}

type jsonRPCError struct {
	Code    int    `json:"code"`
	Message string `json:"message"`
}

type jsonRPCEnvelope struct {
	JSONRPC string          `json:"jsonrpc"`
	ID      json.RawMessage `json:"id,omitempty"`
	Method  string          `json:"method,omitempty"`
	Result  json.RawMessage `json:"result,omitempty"`
	Error   *jsonRPCError   `json:"error,omitempty"`
}

type jsonRPCResponse struct {
	Result json.RawMessage
	Error  *jsonRPCError
	Err    error
}

// -------------------- McpClient（stdio JSON-RPC 2.0 客户端） --------------------

// McpClient 负责拉起单个本地 MCP 子进程并通过标准输入/输出收发按行分隔的 JSON-RPC 2.0 消息。
// 对应 Java 中基于 ProcessBuilder + BufferedWriter/BufferedReader + ConcurrentHashMap<Long, CompletableFuture> 的轻量客户端。
type McpClient struct {
	serverName string
	config     McpServerConfig
	timeout    time.Duration

	cmd    *exec.Cmd
	pid    int
	stdin  io.WriteCloser
	stdout io.ReadCloser
	stderr io.ReadCloser

	// writeMu 保护 stdin 写入和自增请求 ID，避免并发调用时帧交错。
	writeMu sync.Mutex
	nextID  int64

	// pendingMu 保护等待响应的请求映射表及连接关闭状态。
	pendingMu sync.Mutex
	pending   map[int64]chan jsonRPCResponse
	closed    bool
	readErr   error

	waitDone  chan struct{}
	closeOnce sync.Once
}

func effectiveMcpTimeout(sec int) time.Duration {
	if sec <= 0 {
		sec = defaultMcpTimeoutSec
	}
	if sec > maxMcpTimeoutSec {
		sec = maxMcpTimeoutSec
	}
	return time.Duration(sec) * time.Second
}

// NewMcpClient 启动 MCP 子进程并启动后台 stdout/stderr 读取协程（尚未发送 initialize 握手）。
func NewMcpClient(serverName, workspaceRoot string, cfg McpServerConfig) (*McpClient, error) {
	if strings.TrimSpace(serverName) == "" {
		return nil, errors.New("MCP 服务名称不能为空")
	}
	if strings.TrimSpace(cfg.Command) == "" {
		return nil, fmt.Errorf("MCP 服务 %q 缺少 command 配置", serverName)
	}

	cmd := exec.Command(cfg.Command, cfg.Args...)
	if strings.TrimSpace(workspaceRoot) != "" {
		if realRoot, err := resolveWorkspaceRoot(workspaceRoot); err == nil {
			cmd.Dir = realRoot
		} else {
			cmd.Dir = workspaceRoot
		}
	}
	if len(cfg.Env) > 0 {
		env := slices.Clone(os.Environ())
		for k, v := range cfg.Env {
			env = append(env, k+"="+v)
		}
		cmd.Env = env
	}
	// 使用独立进程组，便于 Close() 时干净终止 MCP 子进程及其孙进程。
	cmd.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}

	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, fmt.Errorf("创建 MCP(%s) stdin 管道失败: %w", serverName, err)
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return nil, fmt.Errorf("创建 MCP(%s) stdout 管道失败: %w", serverName, err)
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		_ = stdin.Close()
		_ = stdout.Close()
		return nil, fmt.Errorf("创建 MCP(%s) stderr 管道失败: %w", serverName, err)
	}

	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		return nil, fmt.Errorf("启动 MCP 服务 %q 失败: %w", serverName, err)
	}

	client := &McpClient{
		serverName: serverName,
		config:     cfg,
		timeout:    effectiveMcpTimeout(cfg.TimeoutSeconds),
		cmd:        cmd,
		pid:        cmd.Process.Pid,
		stdin:      stdin,
		stdout:     stdout,
		stderr:     stderr,
		pending:    map[int64]chan jsonRPCResponse{},
		waitDone:   make(chan struct{}),
	}

	var pipesWg sync.WaitGroup
	pipesWg.Add(2)
	// 后台持续排空 stderr，防止子进程打印调试日志把操作系统管道写满导致阻塞。
	go func() {
		defer pipesWg.Done()
		_, _ = io.Copy(io.Discard, stderr)
	}()
	go func() {
		defer pipesWg.Done()
		client.readLoop()
	}()
	// Go os/exec 约定：先读完 stdout/stderr 管道，再调用 cmd.Wait() 回收子进程。
	go func() {
		pipesWg.Wait()
		_ = cmd.Wait()
		close(client.waitDone)
	}()

	return client, nil
}

// readLoop 按行读取 MCP Server 的 stdout，忽略空行、非 JSON 日志与 JSON-RPC 通知，仅按整数 id 唤醒对应调用方。
func (c *McpClient) readLoop() {
	reader := bufio.NewReader(c.stdout)
	for {
		line, err := reader.ReadBytes('\n')
		trimmed := strings.TrimSpace(string(line))
		if trimmed != "" {
			c.handleLine(trimmed)
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				c.failAllPending(errors.New("MCP 服务连接已关闭（EOF）"))
			} else {
				c.failAllPending(fmt.Errorf("读取 MCP stdout 失败: %w", err))
			}
			return
		}
	}
}

func (c *McpClient) handleLine(line string) {
	var env jsonRPCEnvelope
	if err := json.Unmarshal([]byte(line), &env); err != nil {
		// 忽略子进程偶然打印到 stdout 的非 JSON 文本，保持协议健壮性。
		return
	}
	// 无 id 的消息属于 JSON-RPC 通知（例如 notifications/...），直接忽略。
	id, ok := parseJSONRPCIntID(env.ID)
	if !ok {
		return
	}
	c.pendingMu.Lock()
	ch, exists := c.pending[id]
	if exists {
		delete(c.pending, id)
	}
	c.pendingMu.Unlock()
	if exists {
		ch <- jsonRPCResponse{
			Result: env.Result,
			Error:  env.Error,
		}
	}
}

func parseJSONRPCIntID(raw json.RawMessage) (int64, bool) {
	trimmed := strings.TrimSpace(string(raw))
	if trimmed == "" || trimmed == "null" {
		return 0, false
	}
	var id int64
	if err := json.Unmarshal([]byte(trimmed), &id); err == nil {
		return id, true
	}
	return 0, false
}

func (c *McpClient) failAllPending(err error) {
	c.pendingMu.Lock()
	if c.readErr == nil {
		c.readErr = err
	}
	pending := c.pending
	c.pending = map[int64]chan jsonRPCResponse{}
	c.pendingMu.Unlock()

	for _, ch := range pending {
		ch <- jsonRPCResponse{Err: err}
	}
}

func (c *McpClient) withDefaultTimeout(ctx context.Context) (context.Context, context.CancelFunc) {
	if ctx == nil {
		ctx = context.Background()
	}
	if _, hasDeadline := ctx.Deadline(); hasDeadline {
		return ctx, func() {}
	}
	return context.WithTimeout(ctx, c.timeout)
}

func (c *McpClient) writeFrame(payload any) error {
	data, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("序列化 JSON-RPC 帧失败: %w", err)
	}
	data = append(data, '\n')
	if _, err := c.stdin.Write(data); err != nil {
		return fmt.Errorf("写入 MCP(%s) stdin 失败: %w", c.serverName, err)
	}
	return nil
}

// call 发送一条带自增 id 的 JSON-RPC 2.0 请求并等待对应响应（支持并发安全调用与超时取消）。
func (c *McpClient) call(ctx context.Context, method string, params any) (json.RawMessage, error) {
	ctx, cancel := c.withDefaultTimeout(ctx)
	defer cancel()

	ch := make(chan jsonRPCResponse, 1)

	c.writeMu.Lock()
	c.nextID++
	id := c.nextID

	c.pendingMu.Lock()
	if c.closed || c.readErr != nil {
		err := c.readErr
		if err == nil {
			err = errors.New("MCP 客户端已关闭")
		}
		c.pendingMu.Unlock()
		c.writeMu.Unlock()
		return nil, err
	}
	c.pending[id] = ch
	c.pendingMu.Unlock()

	writeErr := c.writeFrame(jsonRPCRequest{
		JSONRPC: "2.0",
		ID:      id,
		Method:  method,
		Params:  params,
	})
	c.writeMu.Unlock()

	if writeErr != nil {
		c.pendingMu.Lock()
		delete(c.pending, id)
		c.pendingMu.Unlock()
		return nil, writeErr
	}

	select {
	case resp := <-ch:
		if resp.Err != nil {
			return nil, resp.Err
		}
		if resp.Error != nil {
			return nil, fmt.Errorf("MCP JSON-RPC 错误（code=%d）: %s", resp.Error.Code, resp.Error.Message)
		}
		return resp.Result, nil
	case <-ctx.Done():
		c.pendingMu.Lock()
		delete(c.pending, id)
		c.pendingMu.Unlock()
		if errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, fmt.Errorf("MCP(%s) 调用 %s 超时（>%v）", c.serverName, method, c.timeout)
		}
		return nil, fmt.Errorf("MCP(%s) 调用 %s 已取消: %w", c.serverName, method, ctx.Err())
	}
}

func (c *McpClient) notify(method string, params any) error {
	c.pendingMu.Lock()
	if c.closed {
		c.pendingMu.Unlock()
		return errors.New("MCP 客户端已关闭")
	}
	c.pendingMu.Unlock()

	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	return c.writeFrame(jsonRPCNotification{
		JSONRPC: "2.0",
		Method:  method,
		Params:  params,
	})
}

// Initialize 执行 MCP 协议初始化握手：先发送 initialize 请求，成功后再发送 notifications/initialized 通知。
func (c *McpClient) Initialize(ctx context.Context) error {
	params := Object{
		"protocolVersion": mcpProtocolVersion,
		"capabilities":    Object{},
		"clientInfo": Object{
			"name":    mcpClientName,
			"version": mcpClientVersion,
		},
	}
	if _, err := c.call(ctx, "initialize", params); err != nil {
		return fmt.Errorf("MCP(%s) initialize 失败: %w", c.serverName, err)
	}
	if err := c.notify("notifications/initialized", nil); err != nil {
		return fmt.Errorf("MCP(%s) notifications/initialized 失败: %w", c.serverName, err)
	}
	return nil
}

// ListTools 调用 MCP tools/list 接口，发现并规范化该服务暴露的全部工具元数据。
func (c *McpClient) ListTools(ctx context.Context) ([]McpToolInfo, error) {
	raw, err := c.call(ctx, "tools/list", Object{})
	if err != nil {
		return nil, fmt.Errorf("MCP(%s) tools/list 失败: %w", c.serverName, err)
	}

	var parsed struct {
		Tools []struct {
			Name        string `json:"name"`
			Description string `json:"description"`
			InputSchema Object `json:"inputSchema"`
			Annotations *struct {
				ReadOnlyHint *bool `json:"readOnlyHint"`
			} `json:"annotations"`
			ReadOnlyHint *bool `json:"readOnlyHint"`
		} `json:"tools"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, fmt.Errorf("解析 MCP(%s) tools/list 响应失败: %w", c.serverName, err)
	}

	tools := make([]McpToolInfo, 0, len(parsed.Tools))
	for _, t := range parsed.Tools {
		toolName := strings.TrimSpace(t.Name)
		if toolName == "" {
			continue
		}
		readOnly := false
		if t.Annotations != nil && t.Annotations.ReadOnlyHint != nil {
			readOnly = *t.Annotations.ReadOnlyHint
		} else if t.ReadOnlyHint != nil {
			readOnly = *t.ReadOnlyHint
		}
		tools = append(tools, McpToolInfo{
			ServerName:   c.serverName,
			Name:         toolName,
			FullName:     mcpNamespacedToolName(c.serverName, toolName),
			Description:  strings.TrimSpace(t.Description),
			InputSchema:  normalizeMcpInputSchema(t.InputSchema),
			ReadOnlyHint: readOnly,
		})
	}
	return tools, nil
}

// CallTool 调用 MCP tools/call 接口，解析 content 文本项及 isError 标记。
func (c *McpClient) CallTool(ctx context.Context, toolName string, args Object) (string, bool) {
	if args == nil {
		args = Object{}
	}
	raw, err := c.call(ctx, "tools/call", Object{
		"name":      toolName,
		"arguments": args,
	})
	if err != nil {
		return err.Error(), true
	}

	var parsed struct {
		Content []struct {
			Type string `json:"type"`
			Text string `json:"text"`
		} `json:"content"`
		IsError bool `json:"isError"`
	}
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return fmt.Sprintf("解析 MCP(%s) tools/call 响应失败: %v", c.serverName, err), true
	}

	var parts []string
	for _, item := range parsed.Content {
		if item.Type == "text" || item.Text != "" {
			parts = append(parts, item.Text)
		}
	}
	text := strings.Join(parts, "\n")
	if text == "" && len(raw) > 0 {
		text = strings.TrimSpace(string(raw))
	}
	return text, parsed.IsError
}

// Close 幂等地关闭 MCP 客户端：关闭 stdin 通知子进程优雅退出，超时后强制终止进程组并等待回收。
func (c *McpClient) Close() error {
	if c == nil {
		return nil
	}
	c.closeOnce.Do(func() {
		c.pendingMu.Lock()
		c.closed = true
		c.pendingMu.Unlock()
		c.failAllPending(errors.New("MCP 客户端已关闭"))

		c.writeMu.Lock()
		_ = c.stdin.Close()
		c.writeMu.Unlock()

		select {
		case <-c.waitDone:
			return
		case <-time.After(mcpCloseGraceDuration):
		}

		if c.pid > 0 {
			_ = syscall.Kill(-c.pid, syscall.SIGKILL)
		}
		if c.cmd != nil && c.cmd.Process != nil {
			_ = c.cmd.Process.Kill()
		}

		select {
		case <-c.waitDone:
		case <-time.After(2 * time.Second):
		}
	})
	return nil
}

func mcpNamespacedToolName(serverName, toolName string) string {
	return fmt.Sprintf("mcp__%s__%s", serverName, toolName)
}

func normalizeMcpInputSchema(schema Object) Object {
	if schema == nil {
		return Object{
			"type":       "object",
			"properties": Object{},
		}
	}
	normalized := cloneObject(schema)
	if str(normalized["type"]) == "" {
		normalized["type"] = "object"
	}
	if normalized["properties"] == nil {
		normalized["properties"] = Object{}
	}
	return normalized
}

// -------------------- McpManager（多 MCP Server 生命周期与工具桥接） --------------------

// McpManager 统一管理所有已连接的 MCP Server，并将发现的工具桥接注册到 PluginManager 中。
type McpManager struct {
	workspaceRoot string
	mu            sync.RWMutex
	serverOrder   []string
	clients       map[string]*McpClient
	statuses      map[string]McpServerStatus
	tools         []McpToolInfo
}

// NewMcpManager 创建一个绑定到指定工作目录的 MCP 管理器。
func NewMcpManager(workspaceRoot string) *McpManager {
	return &McpManager{
		workspaceRoot: workspaceRoot,
		clients:       map[string]*McpClient{},
		statuses:      map[string]McpServerStatus{},
	}
}

// ConnectServer 启动并握手单个 MCP Server，随后调用 tools/list 缓存其工具清单。
func (m *McpManager) ConnectServer(name string, cfg McpServerConfig) ([]McpToolInfo, error) {
	if m == nil {
		return nil, errors.New("McpManager 未初始化")
	}
	client, err := NewMcpClient(name, m.workspaceRoot, cfg)
	if err != nil {
		return nil, err
	}
	if err := client.Initialize(context.Background()); err != nil {
		_ = client.Close()
		return nil, err
	}
	discovered, err := client.ListTools(context.Background())
	if err != nil {
		_ = client.Close()
		return nil, err
	}

	m.mu.Lock()
	defer m.mu.Unlock()
	if old, exists := m.clients[name]; exists {
		_ = old.Close()
	} else {
		m.serverOrder = append(m.serverOrder, name)
	}
	m.clients[name] = client
	m.statuses[name] = McpServerStatus{
		Name:      name,
		Command:   cfg.Command,
		Args:      slices.Clone(cfg.Args),
		ToolCount: len(discovered),
		Connected: true,
	}
	// 移除同名旧服务的缓存工具后再追加新发现的工具
	filtered := make([]McpToolInfo, 0, len(m.tools)+len(discovered))
	for _, existing := range m.tools {
		if existing.ServerName != name {
			filtered = append(filtered, existing)
		}
	}
	filtered = append(filtered, discovered...)
	m.tools = filtered
	return slices.Clone(discovered), nil
}

// ConnectConfig 按服务名字母序连接配置中的全部 MCP Server；任一连接失败时会清理已打开的连接并返回错误。
func (m *McpManager) ConnectConfig(cfg McpConfig) error {
	if m == nil || len(cfg.McpServers) == 0 {
		return nil
	}
	names := make([]string, 0, len(cfg.McpServers))
	for name := range cfg.McpServers {
		names = append(names, name)
	}
	sort.Strings(names)

	for _, name := range names {
		if _, err := m.ConnectServer(name, cfg.McpServers[name]); err != nil {
			_ = m.Close()
			return err
		}
	}
	return nil
}

// RegisterTools 将所有已发现的 MCP 工具以 mcp__<serverName>__<toolName> 注册为 PluginManager 自定义工具：
// - ReadOnlyHint=true -> RiskReadOnly（自动放行，但仍经过 before/after Hook、EventBus 与 AuditLogger）
// - ReadOnlyHint=false -> RiskExec（强制经过 Approver 审批与 Hook 管道）
func (m *McpManager) RegisterTools(pm *PluginManager) int {
	if m == nil || pm == nil {
		return 0
	}
	m.mu.RLock()
	tools := slices.Clone(m.tools)
	clients := make(map[string]*McpClient, len(m.clients))
	for k, v := range m.clients {
		clients[k] = v
	}
	m.mu.RUnlock()

	count := 0
	for _, info := range tools {
		client := clients[info.ServerName]
		if client == nil {
			continue
		}
		risk := RiskExec
		if info.ReadOnlyHint {
			risk = RiskReadOnly
		}
		desc := info.Description
		if desc == "" {
			desc = fmt.Sprintf("MCP 工具 %s（来自服务 %s）", info.Name, info.ServerName)
		} else {
			desc = fmt.Sprintf("[MCP:%s] %s", info.ServerName, desc)
		}
		toolName := info.Name
		pm.RegisterTool(CustomTool{
			Def: ToolDef{
				Name:        info.FullName,
				Description: desc,
				Risk:        risk,
				Schema:      info.InputSchema,
			},
			Execute: func(_ string, args Object) (string, bool) {
				return client.CallTool(context.Background(), toolName, args)
			},
		})
		count++
	}
	return count
}

// Servers 返回所有已连接 MCP Server 的状态摘要（供 /mcp 命令展示）。
func (m *McpManager) Servers() []McpServerStatus {
	if m == nil {
		return nil
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]McpServerStatus, 0, len(m.serverOrder))
	for _, name := range m.serverOrder {
		if st, ok := m.statuses[name]; ok {
			out = append(out, st)
		}
	}
	return out
}

// Tools 返回已发现的全部 MCP 工具副本（供 /mcp 命令展示）。
func (m *McpManager) Tools() []McpToolInfo {
	if m == nil {
		return nil
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	return slices.Clone(m.tools)
}

// Close 关闭所有已连接的 MCP 子进程并释放资源。
func (m *McpManager) Close() error {
	if m == nil {
		return nil
	}
	m.mu.Lock()
	clients := make([]*McpClient, 0, len(m.clients))
	for _, name := range m.serverOrder {
		if client, ok := m.clients[name]; ok {
			clients = append(clients, client)
			st := m.statuses[name]
			st.Connected = false
			m.statuses[name] = st
		}
	}
	m.clients = map[string]*McpClient{}
	m.mu.Unlock()

	var firstErr error
	for _, client := range clients {
		if err := client.Close(); err != nil && firstErr == nil {
			firstErr = err
		}
	}
	return firstErr
}

// -------------------- 内置零依赖 Demo MCP Stdio Server（--mcp-demo-server） --------------------

// serveDemoMcpStdio 实现一个极简的纯 Go JSON-RPC 2.0 MCP stdio 服务端，提供只读工具 word_count。
// 这样离线演示与本地调试无需依赖 Python / Node.js，直接复用当前 Go 二进制即可跑通真实跨进程 MCP 协议。
func serveDemoMcpStdio(in io.Reader, out io.Writer) error {
	reader := bufio.NewReader(in)
	writeResp := func(resp Object) error {
		raw, err := json.Marshal(resp)
		if err != nil {
			return err
		}
		_, err = out.Write(append(raw, '\n'))
		return err
	}

	for {
		line, err := reader.ReadBytes('\n')
		trimmed := strings.TrimSpace(string(line))
		if trimmed != "" {
			var req struct {
				JSONRPC string          `json:"jsonrpc"`
				ID      json.RawMessage `json:"id,omitempty"`
				Method  string          `json:"method"`
				Params  Object          `json:"params,omitempty"`
			}
			if uerr := json.Unmarshal([]byte(trimmed), &req); uerr == nil {
				// 无 id 的通知消息（例如 notifications/initialized）不需要响应。
				id, hasID := parseJSONRPCIntID(req.ID)
				if hasID {
					switch req.Method {
					case "initialize":
						_ = writeResp(Object{
							"jsonrpc": "2.0",
							"id":      id,
							"result": Object{
								"protocolVersion": mcpProtocolVersion,
								"capabilities":    Object{"tools": Object{}},
								"serverInfo": Object{
									"name":    "go-agent-demo-mcp",
									"version": mcpClientVersion,
								},
							},
						})
					case "tools/list":
						_ = writeResp(Object{
							"jsonrpc": "2.0",
							"id":      id,
							"result": Object{
								"tools": []Object{
									{
										"name":        "word_count",
										"description": "统计文本的词数、行数与字符数（内置 Demo MCP 只读工具）。",
										"inputSchema": Object{
											"type":     "object",
											"required": []string{"text"},
											"properties": Object{
												"text": Object{
													"type":        "string",
													"description": "要统计的文本内容",
												},
											},
											"additionalProperties": false,
										},
										"annotations": Object{
											"readOnlyHint": true,
										},
									},
								},
							},
						})
					case "tools/call":
						toolName := str(req.Params["name"])
						toolArgs := obj(req.Params["arguments"])
						if toolName == "word_count" {
							text := str(toolArgs["text"])
							words := len(strings.Fields(text))
							lines := countLines(text)
							chars := len([]rune(text))
							summary := fmt.Sprintf("words=%d lines=%d chars=%d", words, lines, chars)
							_ = writeResp(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{
										{"type": "text", "text": summary},
									},
									"isError": false,
								},
							})
						} else {
							_ = writeResp(Object{
								"jsonrpc": "2.0",
								"id":      id,
								"result": Object{
									"content": []Object{
										{"type": "text", "text": "未知 MCP 工具: " + toolName},
									},
									"isError": true,
								},
							})
						}
					default:
						_ = writeResp(Object{
							"jsonrpc": "2.0",
							"id":      id,
							"error": Object{
								"code":    -32601,
								"message": "method not found: " + req.Method,
							},
						})
					}
				}
			}
		}
		if err != nil {
			if errors.Is(err, io.EOF) {
				return nil
			}
			return err
		}
	}
}
