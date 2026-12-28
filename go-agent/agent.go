package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	systemPrompt = "你是编程助手，可使用工作目录内的工具协助完成任务：runtime_version（查询 Go 版本）、list_files（列目录）、read_file（读文件）、write_file（写文件）、edit_file（精确编辑文件）、shell（执行命令）。查询本机或文件信息时必须调用对应工具，不要猜测；若用户拒绝了某次高风险工具调用，请尊重拒绝并给出清晰说明或替代建议。"
	maxSteps     = 12
)

var (
	// ErrTurnCancelled 表示当前对话轮次在收到取消信号（如 ACP session/cancel）后被中止并回滚。
	ErrTurnCancelled = errors.New("本轮对话已取消")
	// ErrMaxStepsReached 表示单轮模型/工具迭代达到最大步数上限。
	ErrMaxStepsReached = errors.New("已达到模型调用上限")
)

// Object 类似 Java 的 Map<String, Object>，用来保存协议原始消息结构。
type Object = map[string]any

// Call 表示模型发起的一次工具调用请求。
type Call struct {
	ID   string
	Name string
	Args Object
}

// Usage 记录单次模型调用的 Token 消耗。
type Usage struct {
	InputTokens  int64
	OutputTokens int64
	TotalTokens  int64
}

// SessionUsage 累计整个会话周期内的请求次数、Token 用量和模型耗时。
type SessionUsage struct {
	Requests       int   `json:"requests"`
	InputTokens    int64 `json:"input_tokens"`
	OutputTokens   int64 `json:"output_tokens"`
	TotalTokens    int64 `json:"total_tokens"`
	TotalLatencyMs int64 `json:"total_latency_ms"`
}

// Reply 表示单次模型调用解析后的结果（含用量与耗时指标）。
type Reply struct {
	Text       string
	Calls      []Call
	Items      []Object
	Usage      Usage
	DurationMs int64
}

// ApprovalDecision 表示审批结果，类似 Java 的枚举。
type ApprovalDecision string

const (
	AllowOnce     ApprovalDecision = "allow_once"
	AllowSession  ApprovalDecision = "allow_session"
	Deny          ApprovalDecision = "deny"
	AutoReadOnly  ApprovalDecision = "auto_read_only"
	BlockedByHook ApprovalDecision = "blocked_by_hook"
)

// ApprovalRequest 封装一次需要审批的工具调用上下文，交给 Approver 决策。
type ApprovalRequest struct {
	CallID   string
	ToolName string
	Risk     RiskLevel
	Summary  string
	Args     Object
}

// AuditEvent 记录单次工具调用的结构化审计日志（可直接序列化为 JSONL）。
type AuditEvent struct {
	Timestamp  string           `json:"timestamp"`
	ToolName   string           `json:"tool_name"`
	Risk       RiskLevel        `json:"risk"`
	Decision   ApprovalDecision `json:"decision"`
	DurationMs int64            `json:"duration_ms"`
	Error      bool             `json:"error"`
	Summary    string           `json:"summary"`
}

// Emit 对应 Java 的 Consumer<String>，nil 表示一次性返回完整回答。
type Emit func(string)
type Complete func([]Object, Emit) (Reply, error)

// Approver 对应 Java 的 Function<ApprovalRequest, ApprovalDecision>。
// 当为 nil 时，遵循 fail-closed 原则，默认拒绝所有非只读工具调用。
type Approver func(ApprovalRequest) ApprovalDecision

// AuditLogger 对应 Java 的 Consumer<AuditEvent>，每次工具调用（无论允许还是拒绝）都会触发。
type AuditLogger func(AuditEvent)

// 一个 Agent 只处理一个串行会话。Items 保留供应商原生消息结构。
type Agent struct {
	Protocol            string
	Model               string
	Complete            Complete
	CompleteWithContext func(context.Context, []Object, Emit) (Reply, error)
	WorkspaceRoot       string
	Approver            Approver
	AuditLogger         AuditLogger
	SessionID           string
	SessionStore        *SessionStore
	MaxContextTokens    int
	CompactRatio        float64
	KeepRecentTurns     int
	MaxSteps            int
	AllowedTools        map[string]bool
	EventBus            *EventBus
	Hooks               *HookRegistry
	Plugins             *PluginManager
	history             []Object
	sessionApproved     map[string]bool
	usageMu             sync.Mutex
	usage               SessionUsage
	compactions         int
	createdAt           string
}

func (a *Agent) effectiveEventBus() *EventBus {
	if a.EventBus != nil {
		return a.EventBus
	}
	if a.Plugins != nil {
		return a.Plugins.EventBus
	}
	return nil
}

func (a *Agent) emitEvent(evType EventType, step int, data map[string]any) {
	bus := a.effectiveEventBus()
	if bus == nil {
		return
	}
	bus.Publish(AgentEvent{
		Type:      evType,
		Timestamp: time.Now().UTC().Format(time.RFC3339Nano),
		SessionID: a.SessionID,
		Step:      step,
		Data:      data,
	})
}

func (a *Agent) resolveTool(name string) (ToolDef, ToolExecutor, bool) {
	if a.AllowedTools != nil && !a.AllowedTools[name] {
		return ToolDef{}, nil, false
	}
	if def, ok := findTool(name); ok {
		return def, nil, true
	}
	if a.Plugins != nil {
		if custom, ok := a.Plugins.FindCustomTool(name); ok {
			return custom.Def, custom.Execute, true
		}
	}
	return ToolDef{}, nil, false
}

func (a *Agent) effectiveMaxSteps() int {
	if a.MaxSteps > 0 {
		return a.MaxSteps
	}
	return maxSteps
}

func (a *Agent) runBeforeToolHooks(ctx ToolHookContext) (ToolHookContext, HookDecision) {
	current := ctx
	current.Args = cloneObject(ctx.Args)
	if a.Plugins != nil && a.Plugins.Hooks != nil {
		var decision HookDecision
		current, decision = a.Plugins.Hooks.RunBeforeTool(current)
		if decision.Block {
			return current, decision
		}
	}
	if a.Hooks != nil && (a.Plugins == nil || a.Hooks != a.Plugins.Hooks) {
		var decision HookDecision
		current, decision = a.Hooks.RunBeforeTool(current)
		if decision.Block {
			return current, decision
		}
	}
	return current, AllowHook()
}

func (a *Agent) runAfterToolHooks(ctx ToolAfterContext) string {
	current := ctx
	if a.Plugins != nil && a.Plugins.Hooks != nil {
		current.Output = a.Plugins.Hooks.RunAfterTool(current)
	}
	if a.Hooks != nil && (a.Plugins == nil || a.Hooks != a.Plugins.Hooks) {
		current.Output = a.Hooks.RunAfterTool(current)
	}
	return current.Output
}

// Usage 返回当前会话累计的请求次数、Token 用量与总耗时（并发安全）。
func (a *Agent) Usage() SessionUsage {
	a.usageMu.Lock()
	defer a.usageMu.Unlock()
	return a.usage
}

// AddUsage 以并发安全的方式汇总外部用量（例如并发执行的 SubAgent 向上汇总至父 Agent）。
func (a *Agent) AddUsage(delta SessionUsage) {
	a.usageMu.Lock()
	defer a.usageMu.Unlock()
	a.usage.Requests += delta.Requests
	a.usage.InputTokens += delta.InputTokens
	a.usage.OutputTokens += delta.OutputTokens
	a.usage.TotalTokens += delta.TotalTokens
	a.usage.TotalLatencyMs += delta.TotalLatencyMs
}

// HistoryLen 返回当前已提交的历史消息条数。
func (a *Agent) HistoryLen() int {
	return len(a.history)
}

func (a *Agent) effectiveMaxContextTokens() int {
	if a.MaxContextTokens > 0 {
		return a.MaxContextTokens
	}
	return defaultMaxContextTokens
}

func (a *Agent) effectiveCompactRatio() float64 {
	if a.CompactRatio > 0 && a.CompactRatio <= 1 {
		return a.CompactRatio
	}
	return defaultCompactRatio
}

func (a *Agent) effectiveKeepRecentTurns() int {
	if a.KeepRecentTurns > 0 {
		return a.KeepRecentTurns
	}
	return defaultKeepRecentTurns
}

// ContextStats 返回当前上下文窗口的 Token 估算、预算上限、占用百分比与压缩次数。
func (a *Agent) ContextStats() ContextStats {
	est := EstimateTokens(a.history)
	maxTok := a.effectiveMaxContextTokens()
	pct := float64(est) * 100.0 / float64(maxTok)
	return ContextStats{
		EstimatedTokens:    est,
		MaxContextTokens:   maxTok,
		UtilizationPercent: pct,
		Compactions:        a.compactions,
		MessageCount:       len(a.history),
		TurnCount:          len(groupHistoryIntoTurns(a.history)),
	}
}

// Reset 清空多轮对话历史、本会话审批授权、累计用量统计与压缩计数。
func (a *Agent) Reset() {
	a.history = nil
	a.sessionApproved = nil
	a.usageMu.Lock()
	a.usage = SessionUsage{}
	a.usageMu.Unlock()
	a.compactions = 0
}

// ApplySession 将已加载的 SessionRecord 恢复到当前 Agent 中，并清空本会话审批授权以确保安全。
func (a *Agent) ApplySession(rec SessionRecord) {
	a.SessionID = rec.SessionID
	a.history = slices.Clone(rec.History)
	a.usageMu.Lock()
	a.usage = rec.Usage
	a.usageMu.Unlock()
	a.compactions = rec.Compactions
	a.createdAt = rec.CreatedAt
	// 加载历史会话时务必重置审批缓存，避免旧会话上下文继承高风险工具的自动放行授权。
	a.sessionApproved = nil
}

// SaveSession 将当前会话快照原子保存到 SessionStore。
func (a *Agent) SaveSession() (string, error) {
	if a.SessionStore == nil {
		return "", errors.New("未配置 SessionStore，无法保存会话")
	}
	if a.SessionID == "" {
		a.SessionID = NewSessionID()
	}
	now := time.Now().UTC().Format(time.RFC3339Nano)
	if a.createdAt == "" {
		a.createdAt = now
	}
	rec := SessionRecord{
		Version:     sessionSchemaVersion,
		SessionID:   a.SessionID,
		Protocol:    a.Protocol,
		Model:       a.Model,
		Cwd:         a.WorkspaceRoot,
		Title:       deriveSessionTitle(a.history),
		CreatedAt:   a.createdAt,
		UpdatedAt:   now,
		History:     slices.Clone(a.history),
		Usage:       a.Usage(),
		Compactions: a.compactions,
	}
	return a.SessionStore.Save(rec)
}

// LoadSession 从 SessionStore 加载指定会话并应用到当前 Agent（同时清空审批授权）。
func (a *Agent) LoadSession(sessionID string) (SessionRecord, error) {
	if a.SessionStore == nil {
		return SessionRecord{}, errors.New("未配置 SessionStore，无法加载会话")
	}
	rec, err := a.SessionStore.Load(sessionID)
	if err != nil {
		return SessionRecord{}, err
	}
	a.ApplySession(rec)
	return rec, nil
}

func (a *Agent) shouldAutoCompact(history []Object) bool {
	threshold := int(float64(a.effectiveMaxContextTokens()) * a.effectiveCompactRatio())
	if threshold <= 0 {
		return false
	}
	return EstimateTokens(history) >= threshold
}

// compactHistory 按轮次边界安全压缩历史消息（不直接修改 a.history，供 Send 事务提交与 Compact 复用）。
func (a *Agent) compactHistory(history []Object) ([]Object, CompactionResult) {
	beforeMsgs := len(history)
	beforeTok := EstimateTokens(history)
	res := CompactionResult{
		BeforeMessages: beforeMsgs,
		AfterMessages:  beforeMsgs,
		BeforeTokens:   beforeTok,
		AfterTokens:    beforeTok,
	}

	turns := groupHistoryIntoTurns(history)
	keepRecent := a.effectiveKeepRecentTurns()
	if len(turns) <= keepRecent {
		return history, res
	}

	splitIdx := len(turns) - keepRecent
	olderTurns := turns[:splitIdx]
	recentTurns := turns[splitIdx:]
	// 若旧轮次仅包含上一次已经生成好的单个摘要对，则无需重复压缩。
	if len(olderTurns) == 1 && isSummaryTurn(olderTurns[0]) {
		return history, res
	}

	summaryText, usedFallback := a.summarizeOlderTurns(olderTurns)
	compacted := make([]Object, 0, 2+beforeMsgs)
	compacted = append(compacted, makeSummaryPair(summaryText)...)
	for _, turn := range recentTurns {
		compacted = append(compacted, turn...)
	}

	res.Compacted = true
	res.UsedFallback = usedFallback
	res.AfterMessages = len(compacted)
	res.AfterTokens = EstimateTokens(compacted)
	res.SummarizedTurns = len(olderTurns)
	return compacted, res
}

// summarizeOlderTurns 采用两级摘要策略：优先调用模型生成中文摘要，失败/空回复/误调工具时退回确定性兜底摘要。
func (a *Agent) summarizeOlderTurns(olderTurns [][]Object) (string, bool) {
	if a.Complete != nil {
		transcript := renderTurnsTranscript(olderTurns)
		prompt := "请将以下历史对话压缩为简洁的中文摘要，保留：1) 用户核心目标与约束；2) 已达成的关键结论与决策；3) 查看或修改过的文件与关键工具结果；4) 尚未完成的待办事项。禁止调用任何工具，直接输出纯文本摘要。\n\n" + transcript
		summaryHistory := []Object{{"role": "user", "content": prompt}}
		reply, err := a.Complete(summaryHistory, nil)
		if err == nil && len(reply.Calls) == 0 && strings.TrimSpace(reply.Text) != "" {
			a.recordUsage(reply)
			return strings.TrimSpace(reply.Text), false
		}
	}
	return buildExtractiveSummary(olderTurns), true
}

// Compact 手动触发上下文压缩（供 REPL /compact 命令或程序直接调用）。
func (a *Agent) Compact() (CompactionResult, error) {
	compacted, res := a.compactHistory(a.history)
	if !res.Compacted {
		return res, nil
	}
	a.history = compacted
	a.compactions++
	a.emitEvent(EventCompaction, 0, Object{
		"before_messages":  res.BeforeMessages,
		"after_messages":   res.AfterMessages,
		"before_tokens":    res.BeforeTokens,
		"after_tokens":     res.AfterTokens,
		"summarized_turns": res.SummarizedTurns,
		"used_fallback":    res.UsedFallback,
		"auto":             false,
	})
	if a.SessionStore != nil {
		if _, err := a.SaveSession(); err != nil {
			return res, err
		}
	}
	return res, nil
}

func (a *Agent) recordUsage(reply Reply) {
	total := reply.Usage.TotalTokens
	if total == 0 && (reply.Usage.InputTokens > 0 || reply.Usage.OutputTokens > 0) {
		total = reply.Usage.InputTokens + reply.Usage.OutputTokens
	}
	a.usageMu.Lock()
	a.usage.Requests++
	a.usage.InputTokens += reply.Usage.InputTokens
	a.usage.OutputTokens += reply.Usage.OutputTokens
	a.usage.TotalTokens += total
	a.usage.TotalLatencyMs += reply.DurationMs
	a.usageMu.Unlock()
}

// Send 使用默认无取消信号上下文执行一轮对话，保持与前序阶段 100% 兼容。
func (a *Agent) Send(question string, emit Emit) (string, error) {
	return a.SendWithContext(context.Background(), question, emit)
}

// SendWithContext 执行一轮完整对话并支持 context 取消（供 ACP session/cancel 使用）：
// 在每个模型步前、模型返回后、工具审批与执行前后均检查 ctx.Err()；
// 一旦取消立即返回 ErrTurnCancelled，并丢弃未提交的 pending 历史，绝不污染内存或磁盘 SessionStore。
func (a *Agent) SendWithContext(ctx context.Context, question string, emit Emit) (finalText string, finalErr error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if strings.TrimSpace(question) == "" {
		return "", errors.New("问题不能为空")
	}
	if ctx.Err() != nil {
		return "", ErrTurnCancelled
	}
	turnStart := time.Now()
	lastStep := 0
	a.emitEvent(EventTurnStart, 0, Object{
		"question": truncateRunes(question, 200),
	})
	// defer 保证无论本轮成功、失败还是被取消，都会成对发布 turn_end 生命周期事件。
	defer func() {
		data := Object{
			"success":      finalErr == nil,
			"reply_length": len(finalText),
			"duration_ms":  time.Since(turnStart).Milliseconds(),
		}
		if finalErr != nil {
			data["error"] = finalErr.Error()
			if errors.Is(finalErr, ErrTurnCancelled) {
				data["cancelled"] = true
			}
		}
		a.emitEvent(EventTurnEnd, lastStep, data)
	}()

	// 复制已提交的历史，确保本轮失败或取消时不会污染 a.history 与磁盘上的会话文件。
	pending := slices.Clone(a.history)
	pending = append(pending, Object{"role": "user", "content": question})
	pendingCompactions := 0
	if a.shouldAutoCompact(pending) {
		if ctx.Err() != nil {
			return "", ErrTurnCancelled
		}
		compacted, res := a.compactHistory(pending)
		if res.Compacted {
			pending = compacted
			pendingCompactions = 1
			a.emitEvent(EventCompaction, 0, Object{
				"before_messages":  res.BeforeMessages,
				"after_messages":   res.AfterMessages,
				"before_tokens":    res.BeforeTokens,
				"after_tokens":     res.AfterTokens,
				"summarized_turns": res.SummarizedTurns,
				"used_fallback":    res.UsedFallback,
				"auto":             true,
			})
		}
	}
	stepsLimit := a.effectiveMaxSteps()
	// Go 1.22 起支持 range 整数，等价于 Java 的 for (int step = 0; step < stepsLimit; step++)。
	for step := range stepsLimit {
		if ctx.Err() != nil {
			return "", ErrTurnCancelled
		}
		stepNum := step + 1
		lastStep = stepNum
		a.emitEvent(EventLLMRequest, stepNum, Object{
			"protocol":      a.Protocol,
			"model":         a.Model,
			"message_count": len(pending),
			"streaming":     emit != nil,
		})
		// 优先调用支持 context 取消的 CompleteWithContext，未设置时兼容旧 Complete 签名。
		var (
			reply Reply
			err   error
		)
		if a.CompleteWithContext != nil {
			reply, err = a.CompleteWithContext(ctx, pending, emit)
		} else if a.Complete != nil {
			reply, err = a.Complete(pending, emit)
		} else {
			err = errors.New("未配置模型 Complete 函数")
		}
		if ctx.Err() != nil || errors.Is(err, context.Canceled) {
			a.emitEvent(EventLLMResponse, stepNum, Object{
				"error": ErrTurnCancelled.Error(),
			})
			return "", ErrTurnCancelled
		}
		if err != nil {
			a.emitEvent(EventLLMResponse, stepNum, Object{
				"error": err.Error(),
			})
			return "", err
		}
		a.recordUsage(reply)
		totalTok := reply.Usage.TotalTokens
		if totalTok == 0 && (reply.Usage.InputTokens > 0 || reply.Usage.OutputTokens > 0) {
			totalTok = reply.Usage.InputTokens + reply.Usage.OutputTokens
		}
		a.emitEvent(EventLLMResponse, stepNum, Object{
			"text_length":   len(reply.Text),
			"tool_calls":    len(reply.Calls),
			"input_tokens":  reply.Usage.InputTokens,
			"output_tokens": reply.Usage.OutputTokens,
			"total_tokens":  totalTok,
			"duration_ms":   reply.DurationMs,
		})
		// 切片后的 ... 表示把元素逐个展开传给 append，类似 Java 的 addAll。
		pending = append(pending, reply.Items...)
		if len(reply.Calls) == 0 {
			if ctx.Err() != nil {
				return "", ErrTurnCancelled
			}
			if strings.TrimSpace(reply.Text) == "" {
				return "", errors.New("模型回复为空")
			}
			a.history = pending // 仅在本轮正常完成后提交
			a.compactions += pendingCompactions
			if a.SessionStore != nil {
				if _, err := a.SaveSession(); err != nil {
					return reply.Text, fmt.Errorf("自动保存会话失败: %w", err)
				}
			}
			return reply.Text, nil
		}
		if step == stepsLimit-1 {
			// 已到最后一步，不再执行无后续模型可消费的工具调用。
			break
		}
		results, cancelErr := a.toolResultsWithContext(ctx, reply.Calls, stepNum)
		if cancelErr != nil {
			return "", cancelErr
		}
		pending = append(pending, results...)
	}
	return "", fmt.Errorf("已达到 %d 次模型调用上限: %w", stepsLimit, ErrMaxStepsReached)
}

func (a *Agent) emitAudit(event AuditEvent) {
	if a.AuditLogger != nil {
		a.AuditLogger(event)
	}
}

// executeWithApproval 兼容单测直接调用，按完整 Hook -> 审批 -> 执行 -> 后置 Hook 流程执行单个工具。
func (a *Agent) executeWithApproval(call Call) (string, bool) {
	text, failed, _ := a.executeToolCallWithContext(context.Background(), call, 0)
	return text, failed
}

// executeToolCall 兼容旧签名，委托给支持取消检查的 executeToolCallWithContext。
func (a *Agent) executeToolCall(call Call, step int) (string, bool) {
	text, failed, _ := a.executeToolCallWithContext(context.Background(), call, step)
	return text, failed
}

// executeToolCallWithContext 按固定顺序执行单次工具调用（并支持 context 取消）：
// 1. 发布 tool_before 事件（含 args 供 ACP tool_call 使用）；
// 2. 串行执行 beforeTool Hooks（拦截则跳过审批与执行，写入 blocked_by_hook 审计并发布 tool_after）；
// 3. 风险审批与工具执行（审批前后均检查 ctx.Err()，被取消则不执行工具并立即返回 ErrTurnCancelled）；
// 4. 串行执行 afterTool Hooks（脱敏/转换输出）；
// 5. 写入审计日志并发布 tool_after 事件（含 output_preview 供 ACP tool_call_update 使用）。
func (a *Agent) executeToolCallWithContext(ctx context.Context, call Call, step int) (string, bool, error) {
	if ctx == nil {
		ctx = context.Background()
	}
	if ctx.Err() != nil {
		return "", true, ErrTurnCancelled
	}

	summary := summarizeCall(call)
	timestamp := time.Now().UTC().Format(time.RFC3339Nano)

	def, customExec, ok := a.resolveTool(call.Name)
	if !ok {
		a.emitEvent(EventToolBefore, step, Object{
			"tool_name": call.Name,
			"call_id":   call.ID,
			"risk":      "",
			"summary":   summary,
			"args":      cloneObject(call.Args),
		})
		a.emitAudit(AuditEvent{
			Timestamp:  timestamp,
			ToolName:   call.Name,
			Decision:   Deny,
			DurationMs: 0,
			Error:      true,
			Summary:    summary,
		})
		msg := "未知工具: " + call.Name
		if a.AllowedTools != nil && !a.AllowedTools[call.Name] {
			msg = "当前 SubAgent 不允许调用工具: " + call.Name
		}
		a.emitEvent(EventToolAfter, step, Object{
			"tool_name":      call.Name,
			"call_id":        call.ID,
			"decision":       string(Deny),
			"error":          true,
			"duration_ms":    int64(0),
			"output_length":  len(msg),
			"output_preview": truncateRunes(msg, 2000),
		})
		return msg, true, nil
	}

	// 1. 发布 tool_before 生命周期事件
	a.emitEvent(EventToolBefore, step, Object{
		"tool_name": call.Name,
		"call_id":   call.ID,
		"risk":      string(def.Risk),
		"summary":   summary,
		"args":      cloneObject(call.Args),
	})

	// 2. 串行运行 beforeTool Hooks（在审批与执行之前）
	hookCtx := ToolHookContext{
		SessionID: a.SessionID,
		Step:      step,
		ToolName:  call.Name,
		Risk:      def.Risk,
		Args:      call.Args,
	}
	updatedCtx, hookDecision := a.runBeforeToolHooks(hookCtx)
	if hookDecision.Block {
		reason := strings.TrimSpace(hookDecision.Reason)
		if reason == "" {
			reason = "被 Hook 拦截"
		}
		a.emitAudit(AuditEvent{
			Timestamp:  timestamp,
			ToolName:   call.Name,
			Risk:       def.Risk,
			Decision:   BlockedByHook,
			DurationMs: 0,
			Error:      true,
			Summary:    summary,
		})
		msg := "Hook 拦截了本次工具调用（" + call.Name + "）：" + reason
		a.emitEvent(EventToolAfter, step, Object{
			"tool_name":      call.Name,
			"call_id":        call.ID,
			"risk":           string(def.Risk),
			"decision":       string(BlockedByHook),
			"error":          true,
			"duration_ms":    int64(0),
			"output_length":  len(msg),
			"output_preview": truncateRunes(msg, 2000),
			"reason":         reason,
		})
		return msg, true, nil
	}
	if updatedCtx.Args != nil {
		call.Args = updatedCtx.Args
		summary = summarizeCall(call)
	}

	if ctx.Err() != nil {
		msg := ErrTurnCancelled.Error()
		a.emitEvent(EventToolAfter, step, Object{
			"tool_name":      call.Name,
			"call_id":        call.ID,
			"risk":           string(def.Risk),
			"decision":       string(Deny),
			"error":          true,
			"duration_ms":    int64(0),
			"output_length":  len(msg),
			"output_preview": msg,
		})
		return "", true, ErrTurnCancelled
	}

	// 3. 风险审批检查
	decision := AutoReadOnly
	if def.Risk != RiskReadOnly {
		if a.sessionApproved[call.Name] {
			decision = AllowSession
		} else {
			// fail-closed：未提供 Approver 时一律拒绝非只读工具。
			decision = Deny
			if a.Approver != nil {
				decision = a.Approver(ApprovalRequest{
					CallID:   call.ID,
					ToolName: call.Name,
					Risk:     def.Risk,
					Summary:  summary,
					Args:     call.Args,
				})
			}
			// 若等待审批期间收到取消信号，绝不执行工具，立即向上返回 ErrTurnCancelled。
			if ctx.Err() != nil {
				msg := ErrTurnCancelled.Error()
				a.emitAudit(AuditEvent{
					Timestamp:  timestamp,
					ToolName:   call.Name,
					Risk:       def.Risk,
					Decision:   Deny,
					DurationMs: 0,
					Error:      true,
					Summary:    summary,
				})
				a.emitEvent(EventToolAfter, step, Object{
					"tool_name":      call.Name,
					"call_id":        call.ID,
					"risk":           string(def.Risk),
					"decision":       string(Deny),
					"error":          true,
					"duration_ms":    int64(0),
					"output_length":  len(msg),
					"output_preview": msg,
				})
				return "", true, ErrTurnCancelled
			}
			switch decision {
			case AllowOnce:
				// 仅放行当前这一次调用
			case AllowSession:
				if a.sessionApproved == nil {
					a.sessionApproved = map[string]bool{}
				}
				a.sessionApproved[call.Name] = true
			default:
				// 拒绝后绝不执行工具，同时写入审计日志并把原因作为错误结果回传给模型。
				a.emitAudit(AuditEvent{
					Timestamp:  timestamp,
					ToolName:   call.Name,
					Risk:       def.Risk,
					Decision:   Deny,
					DurationMs: 0,
					Error:      true,
					Summary:    summary,
				})
				msg := "用户拒绝了本次工具调用（" + call.Name + "）"
				a.emitEvent(EventToolAfter, step, Object{
					"tool_name":      call.Name,
					"call_id":        call.ID,
					"risk":           string(def.Risk),
					"decision":       string(Deny),
					"error":          true,
					"duration_ms":    int64(0),
					"output_length":  len(msg),
					"output_preview": msg,
				})
				return msg, true, nil
			}
		}
	}

	// 4. 执行工具（支持内置工具与插件自定义工具）
	start := time.Now()
	var (
		text   string
		failed bool
	)
	if customExec != nil {
		text, failed = customExec(a.WorkspaceRoot, call.Args)
	} else {
		text, failed = executeTool(a.WorkspaceRoot, call)
	}
	durationMs := time.Since(start).Milliseconds()

	// 5. 串行运行 afterTool Hooks（例如密钥脱敏、输出清洗）
	text = a.runAfterToolHooks(ToolAfterContext{
		SessionID:  a.SessionID,
		Step:       step,
		ToolName:   call.Name,
		Risk:       def.Risk,
		Args:       call.Args,
		Output:     text,
		Error:      failed,
		DurationMs: durationMs,
	})

	a.emitAudit(AuditEvent{
		Timestamp:  timestamp,
		ToolName:   call.Name,
		Risk:       def.Risk,
		Decision:   decision,
		DurationMs: durationMs,
		Error:      failed,
		Summary:    summary,
	})
	a.emitEvent(EventToolAfter, step, Object{
		"tool_name":      call.Name,
		"call_id":        call.ID,
		"risk":           string(def.Risk),
		"decision":       string(decision),
		"error":          failed,
		"duration_ms":    durationMs,
		"output_length":  len(text),
		"output_preview": truncateRunes(text, 2000),
	})
	if ctx.Err() != nil {
		return "", true, ErrTurnCancelled
	}
	return text, failed, nil
}

func (a *Agent) toolResultsWithContext(ctx context.Context, calls []Call, step int) ([]Object, error) {
	var items []Object
	for _, call := range calls {
		if ctx.Err() != nil {
			return nil, ErrTurnCancelled
		}
		text, failed, cancelErr := a.executeToolCallWithContext(ctx, call, step)
		if cancelErr != nil {
			return nil, cancelErr
		}
		switch a.Protocol {
		case "chat":
			items = append(items, Object{"role": "tool", "tool_call_id": call.ID, "content": text})
		case "responses":
			items = append(items, Object{"type": "function_call_output", "call_id": call.ID, "output": text})
		case "anthropic":
			items = append(items, Object{"type": "tool_result", "tool_use_id": call.ID, "content": text, "is_error": failed})
		}
	}
	if a.Protocol == "anthropic" {
		return []Object{{"role": "user", "content": items}}, nil
	}
	return items, nil
}

// newJSONLAuditLogger 创建追加写入 JSONL（每行一条 JSON）的审计日志记录器。
func newJSONLAuditLogger(path string) (AuditLogger, func() error, error) {
	if strings.TrimSpace(path) == "" {
		return nil, nil, errors.New("审计日志路径不能为空")
	}
	if dir := filepath.Dir(path); dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0o755); err != nil {
			return nil, nil, fmt.Errorf("创建审计日志目录失败: %w", err)
		}
	}
	file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		return nil, nil, fmt.Errorf("打开审计日志文件失败: %w", err)
	}
	var writeMu sync.Mutex
	logger := func(event AuditEvent) {
		line, err := json.Marshal(event)
		if err != nil {
			_, _ = fmt.Fprintln(os.Stderr, "序列化审计事件失败：", err)
			return
		}
		writeMu.Lock()
		defer writeMu.Unlock()
		if _, err := file.Write(append(line, '\n')); err != nil {
			_, _ = fmt.Fprintln(os.Stderr, "写入审计日志失败：", err)
		}
	}
	return logger, file.Close, nil
}
