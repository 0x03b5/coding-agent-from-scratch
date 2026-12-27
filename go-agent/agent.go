package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

const (
	systemPrompt = "你是编程助手，可使用工作目录内的工具协助完成任务：runtime_version（查询 Go 版本）、list_files（列目录）、read_file（读文件）、write_file（写文件）、edit_file（精确编辑文件）、shell（执行命令）。查询本机或文件信息时必须调用对应工具，不要猜测；若用户拒绝了某次高风险工具调用，请尊重拒绝并给出清晰说明或替代建议。"
	maxSteps     = 12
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
	Requests       int
	InputTokens    int64
	OutputTokens   int64
	TotalTokens    int64
	TotalLatencyMs int64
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
	AllowOnce    ApprovalDecision = "allow_once"
	AllowSession ApprovalDecision = "allow_session"
	Deny         ApprovalDecision = "deny"
	AutoReadOnly ApprovalDecision = "auto_read_only"
)

// ApprovalRequest 封装一次需要审批的工具调用上下文，交给 Approver 决策。
type ApprovalRequest struct {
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
	Protocol        string
	Complete        Complete
	WorkspaceRoot   string
	Approver        Approver
	AuditLogger     AuditLogger
	history         []Object
	sessionApproved map[string]bool
	usage           SessionUsage
}

// Usage 返回当前会话累计的请求次数、Token 用量与总耗时。
func (a *Agent) Usage() SessionUsage {
	return a.usage
}

// Reset 清空多轮对话历史、本会话审批授权以及累计用量统计。
func (a *Agent) Reset() {
	a.history = nil
	a.sessionApproved = nil
	a.usage = SessionUsage{}
}

func (a *Agent) recordUsage(reply Reply) {
	total := reply.Usage.TotalTokens
	if total == 0 && (reply.Usage.InputTokens > 0 || reply.Usage.OutputTokens > 0) {
		total = reply.Usage.InputTokens + reply.Usage.OutputTokens
	}
	a.usage.Requests++
	a.usage.InputTokens += reply.Usage.InputTokens
	a.usage.OutputTokens += reply.Usage.OutputTokens
	a.usage.TotalTokens += total
	a.usage.TotalLatencyMs += reply.DurationMs
}

func (a *Agent) Send(question string, emit Emit) (string, error) {
	if strings.TrimSpace(question) == "" {
		return "", errors.New("问题不能为空")
	}
	// 复制已提交的历史，确保本轮失败时不会污染 a.history。
	pending := slices.Clone(a.history)
	pending = append(pending, Object{"role": "user", "content": question})
	// Go 1.22 起支持 range 整数，等价于 Java 的 for (int step = 0; step < maxSteps; step++)。
	for step := range maxSteps {
		// Go 用第二个返回值报告错误，对应 Java 中需要处理的异常。
		reply, err := a.Complete(pending, emit)
		if err != nil {
			return "", err
		}
		a.recordUsage(reply)
		// 切片后的 ... 表示把元素逐个展开传给 append，类似 Java 的 addAll。
		pending = append(pending, reply.Items...)
		if len(reply.Calls) == 0 {
			if strings.TrimSpace(reply.Text) == "" {
				return "", errors.New("模型回复为空")
			}
			a.history = pending // 仅在本轮正常完成后提交
			return reply.Text, nil
		}
		if step == maxSteps-1 {
			// 已到最后一步，不再执行无后续模型可消费的工具调用。
			break
		}
		pending = append(pending, a.toolResults(reply.Calls)...)
	}
	return "", fmt.Errorf("已达到 %d 次模型调用上限", maxSteps)
}

func (a *Agent) emitAudit(event AuditEvent) {
	if a.AuditLogger != nil {
		a.AuditLogger(event)
	}
}

// executeWithApproval 先做风险与审批检查，再在工作目录沙箱内执行工具，并记录结构化审计事件。
func (a *Agent) executeWithApproval(call Call) (string, bool) {
	summary := summarizeCall(call)
	timestamp := time.Now().UTC().Format(time.RFC3339Nano)

	def, ok := findTool(call.Name)
	if !ok {
		a.emitAudit(AuditEvent{
			Timestamp:  timestamp,
			ToolName:   call.Name,
			Decision:   Deny,
			DurationMs: 0,
			Error:      true,
			Summary:    summary,
		})
		return "未知工具: " + call.Name, true
	}

	decision := AutoReadOnly
	if def.Risk != RiskReadOnly {
		if a.sessionApproved[call.Name] {
			decision = AllowSession
		} else {
			// fail-closed：未提供 Approver 时一律拒绝非只读工具。
			decision = Deny
			if a.Approver != nil {
				decision = a.Approver(ApprovalRequest{
					ToolName: call.Name,
					Risk:     def.Risk,
					Summary:  summary,
					Args:     call.Args,
				})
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
				return "用户拒绝了本次工具调用（" + call.Name + "）", true
			}
		}
	}

	start := time.Now()
	text, failed := executeTool(a.WorkspaceRoot, call)
	a.emitAudit(AuditEvent{
		Timestamp:  timestamp,
		ToolName:   call.Name,
		Risk:       def.Risk,
		Decision:   decision,
		DurationMs: time.Since(start).Milliseconds(),
		Error:      failed,
		Summary:    summary,
	})
	return text, failed
}

func (a *Agent) toolResults(calls []Call) []Object {
	var items []Object
	for _, call := range calls {
		text, failed := a.executeWithApproval(call)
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
		return []Object{{"role": "user", "content": items}}
	}
	return items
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
	logger := func(event AuditEvent) {
		line, err := json.Marshal(event)
		if err != nil {
			_, _ = fmt.Fprintln(os.Stderr, "序列化审计事件失败：", err)
			return
		}
		if _, err := file.Write(append(line, '\n')); err != nil {
			_, _ = fmt.Fprintln(os.Stderr, "写入审计日志失败：", err)
		}
	}
	return logger, file.Close, nil
}
