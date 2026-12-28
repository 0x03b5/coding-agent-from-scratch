package main

import (
	"encoding/json"
	"fmt"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	defaultSubAgentMaxSteps = 6
	maxSubAgentMaxSteps     = 8
	defaultMaxConcurrency   = 3
	maxAllowedConcurrency   = 5
	defaultTaskHistoryLimit = 50
)

// SubAgentTask 描述一条委派给子智能体执行的任务配置。
type SubAgentTask struct {
	ID         string `json:"id"`
	Role       string `json:"role"`
	Task       string `json:"task"`
	AllowWrite bool   `json:"allow_write"`
	MaxSteps   int    `json:"max_steps"`
}

// SubAgentResult 描述单个子智能体执行完成后的结构化结果。
type SubAgentResult struct {
	ID         string       `json:"id"`
	Role       string       `json:"role"`
	Success    bool         `json:"success"`
	Output     string       `json:"output"`
	Error      string       `json:"error,omitempty"`
	Usage      SessionUsage `json:"usage"`
	DurationMs int64        `json:"duration_ms"`
}

// TaskRecord 保存单次 SubAgent / 并行任务的执行历史（供 /tasks 命令查看）。
type TaskRecord struct {
	ID         string       `json:"id"`
	Role       string       `json:"role"`
	Task       string       `json:"task"`
	AllowWrite bool         `json:"allow_write"`
	Success    bool         `json:"success"`
	Output     string       `json:"output"`
	Error      string       `json:"error,omitempty"`
	Usage      SessionUsage `json:"usage"`
	DurationMs int64        `json:"duration_ms"`
	StartedAt  string       `json:"started_at"`
	FinishedAt string       `json:"finished_at"`
}

// SubAgentChildSpec 描述子智能体创建时的隔离上下文（便于测试和自定义 CompleteFactory 检查）。
type SubAgentChildSpec struct {
	Task         SubAgentTask
	SystemPrompt string
	AllowedTools []ToolDef
}

// SubAgentRunner 负责创建并运行隔离的子 Agent：
// - 独立的新对话历史（不污染父 Agent history，也不覆盖父会话磁盘文件）；
// - 按角色生成专用系统提示词，步数默认 6、上限 8；
// - 默认只开放只读工具（runtime_version / list_files / read_file），allow_write=true 时才开放 6 个工作区工具并复用父 Approver；
// - 递归深度防护：子 Agent 绝不注入 delegate_task 与 run_parallel_tasks；
// - 共享父 EventBus 与 HookRegistry，并线程安全地将子 Agent Token 用量汇总到父 Agent。
type SubAgentRunner struct {
	Parent          *Agent
	BaseClient      *Client
	CompleteFactory func(SubAgentChildSpec) Complete
	historyLimit    int

	nextID     atomic.Int64
	recordsMu  sync.Mutex
	records    []TaskRecord
	approverMu sync.Mutex
	auditMu    sync.Mutex
}

// NewSubAgentRunner 创建一个绑定到父 Agent 与基础 SDK 客户端的子智能体运行器。
func NewSubAgentRunner(parent *Agent, baseClient *Client) *SubAgentRunner {
	var copiedClient *Client
	if baseClient != nil {
		c := *baseClient
		copiedClient = &c
	}
	return &SubAgentRunner{
		Parent:       parent,
		BaseClient:   copiedClient,
		historyLimit: defaultTaskHistoryLimit,
	}
}

func normalizeSubAgentRole(role string) string {
	r := strings.ToLower(strings.TrimSpace(role))
	if r == "" {
		return "research"
	}
	return r
}

func normalizeSubAgentMaxSteps(steps int) int {
	if steps <= 0 {
		return defaultSubAgentMaxSteps
	}
	if steps > maxSubAgentMaxSteps {
		return maxSubAgentMaxSteps
	}
	return steps
}

func buildSubAgentSystemPrompt(role string, allowWrite bool) string {
	var roleDesc string
	switch role {
	case "reviewer":
		roleDesc = "你是代码审查子智能体（reviewer），专注于检查代码质量、边界缺陷、并发安全与潜在风险，给出简洁明确的审查结论。"
	case "implementer":
		roleDesc = "你是工程实现子智能体（implementer），专注于按任务要求完成最小、清晰、可验证的代码改动或分析，并汇报关键变更。"
	default:
		roleDesc = "你是代码调研子智能体（research），专注于快速检索工作目录与读取相关文件，提炼准确事实与证据。"
	}
	toolNote := "你当前仅可使用只读工具（runtime_version、list_files、read_file），不可修改文件或执行命令。"
	if allowWrite {
		toolNote = "你当前可使用工作目录内的 6 个标准工具（含写文件与命令执行，高风险操作需经过审批）。"
	}
	return roleDesc + toolNote + "禁止再次委派子任务；完成后请直接返回结构化、简洁的中文结论。"
}

func subAgentToolDefs(allowWrite bool) []ToolDef {
	if allowWrite {
		return workspaceToolDefs()
	}
	return readOnlyToolDefs()
}

func (r *SubAgentRunner) nextTaskID() string {
	seq := r.nextID.Add(1)
	return fmt.Sprintf("subagent-%d", seq)
}

func (r *SubAgentRunner) effectiveEventBus() *EventBus {
	if r == nil || r.Parent == nil {
		return nil
	}
	return r.Parent.effectiveEventBus()
}

func (r *SubAgentRunner) emitSubAgentEvent(evType EventType, data Object) {
	bus := r.effectiveEventBus()
	if bus == nil {
		return
	}
	sessionID := ""
	if r.Parent != nil {
		sessionID = r.Parent.SessionID
	}
	bus.Publish(AgentEvent{
		Type:      evType,
		Timestamp: time.Now().UTC().Format(time.RFC3339Nano),
		SessionID: sessionID,
		Step:      0,
		Data:      data,
	})
}

func (r *SubAgentRunner) appendRecord(rec TaskRecord) {
	limit := r.historyLimit
	if limit <= 0 {
		limit = defaultTaskHistoryLimit
	}
	r.recordsMu.Lock()
	r.records = append(r.records, rec)
	if len(r.records) > limit {
		r.records = slices.Clone(r.records[len(r.records)-limit:])
	}
	r.recordsMu.Unlock()
}

// RecentTasks 返回最近最多 limit 条子任务执行记录（按时间从旧到新）；limit <= 0 时返回全部缓存记录。
func (r *SubAgentRunner) RecentTasks(limit int) []TaskRecord {
	if r == nil {
		return nil
	}
	r.recordsMu.Lock()
	defer r.recordsMu.Unlock()
	if len(r.records) == 0 {
		return nil
	}
	if limit <= 0 || limit >= len(r.records) {
		return slices.Clone(r.records)
	}
	return slices.Clone(r.records[len(r.records)-limit:])
}

func (r *SubAgentRunner) buildChildComplete(spec SubAgentChildSpec) (Complete, string, string) {
	protocol := "chat"
	model := ""
	if r.Parent != nil {
		if r.Parent.Protocol != "" {
			protocol = r.Parent.Protocol
		}
		model = r.Parent.Model
	}
	if r.CompleteFactory != nil {
		return r.CompleteFactory(spec), protocol, model
	}
	if r.BaseClient != nil {
		childClient := *r.BaseClient
		childClient.SystemPrompt = spec.SystemPrompt
		childClient.Tools = spec.AllowedTools
		childClient.ExtraTools = nil
		childClient.RequireTool = false
		if childClient.Protocol != "" {
			protocol = childClient.Protocol
		}
		if childClient.Model != "" {
			model = childClient.Model
		}
		return childClient.Complete, protocol, model
	}
	if r.Parent != nil && r.Parent.Complete != nil {
		return r.Parent.Complete, protocol, model
	}
	return nil, protocol, model
}

// Run 创建并运行单个隔离的子 Agent，自动发布 subagent_start/subagent_end 事件、记录历史并汇总 Token 用量。
func (r *SubAgentRunner) Run(task SubAgentTask) SubAgentResult {
	start := time.Now()
	startedAt := start.UTC().Format(time.RFC3339Nano)

	task.ID = strings.TrimSpace(task.ID)
	if task.ID == "" {
		task.ID = r.nextTaskID()
	}
	task.Role = normalizeSubAgentRole(task.Role)
	task.MaxSteps = normalizeSubAgentMaxSteps(task.MaxSteps)
	task.Task = strings.TrimSpace(task.Task)

	r.emitSubAgentEvent(EventSubAgentStart, Object{
		"task_id":     task.ID,
		"role":        task.Role,
		"task":        truncateRunes(task.Task, 200),
		"allow_write": task.AllowWrite,
		"max_steps":   task.MaxSteps,
	})

	finish := func(res SubAgentResult) SubAgentResult {
		res.DurationMs = time.Since(start).Milliseconds()
		finishedAt := time.Now().UTC().Format(time.RFC3339Nano)
		r.appendRecord(TaskRecord{
			ID:         res.ID,
			Role:       res.Role,
			Task:       task.Task,
			AllowWrite: task.AllowWrite,
			Success:    res.Success,
			Output:     res.Output,
			Error:      res.Error,
			Usage:      res.Usage,
			DurationMs: res.DurationMs,
			StartedAt:  startedAt,
			FinishedAt: finishedAt,
		})
		evData := Object{
			"task_id":       res.ID,
			"role":          res.Role,
			"success":       res.Success,
			"output_length": len(res.Output),
			"requests":      res.Usage.Requests,
			"total_tokens":  res.Usage.TotalTokens,
			"duration_ms":   res.DurationMs,
		}
		if res.Error != "" {
			evData["error"] = res.Error
		}
		r.emitSubAgentEvent(EventSubAgentEnd, evData)
		return res
	}

	if task.Task == "" {
		return finish(SubAgentResult{
			ID:      task.ID,
			Role:    task.Role,
			Success: false,
			Error:   "子任务描述不能为空",
		})
	}

	allowedDefs := subAgentToolDefs(task.AllowWrite)
	allowedSet := make(map[string]bool, len(allowedDefs))
	for _, def := range allowedDefs {
		allowedSet[def.Name] = true
	}

	spec := SubAgentChildSpec{
		Task:         task,
		SystemPrompt: buildSubAgentSystemPrompt(task.Role, task.AllowWrite),
		AllowedTools: allowedDefs,
	}
	childComplete, protocol, model := r.buildChildComplete(spec)
	if childComplete == nil {
		return finish(SubAgentResult{
			ID:      task.ID,
			Role:    task.Role,
			Success: false,
			Error:   "未配置可用的模型 Complete 函数",
		})
	}

	var (
		workspaceRoot string
		parentSessID  string
		childApprover Approver
		childAudit    AuditLogger
		childHooks    *HookRegistry
		childPlugins  *PluginManager
	)
	if r.Parent != nil {
		workspaceRoot = r.Parent.WorkspaceRoot
		parentSessID = r.Parent.SessionID
		childHooks = r.Parent.Hooks
		// 共享 Plugins 的 Hooks 通道，但子 Agent 的 AllowedTools 会严格拦截一切未授权/递归工具。
		childPlugins = r.Parent.Plugins
		if r.Parent.Approver != nil {
			parentApprover := r.Parent.Approver
			childApprover = func(req ApprovalRequest) ApprovalDecision {
				r.approverMu.Lock()
				defer r.approverMu.Unlock()
				return parentApprover(req)
			}
		}
		if r.Parent.AuditLogger != nil {
			parentAudit := r.Parent.AuditLogger
			childAudit = func(ev AuditEvent) {
				r.auditMu.Lock()
				defer r.auditMu.Unlock()
				parentAudit(ev)
			}
		}
	}

	childSessionID := "subagent/" + task.ID
	if parentSessID != "" {
		childSessionID = parentSessID + "/subagent/" + task.ID
	}

	child := Agent{
		Protocol:      protocol,
		Model:         model,
		Complete:      childComplete,
		WorkspaceRoot: workspaceRoot,
		Approver:      childApprover,
		AuditLogger:   childAudit,
		SessionID:     childSessionID,
		SessionStore:  nil, // 子 Agent 不写盘，避免覆盖父会话文件
		MaxSteps:      task.MaxSteps,
		AllowedTools:  allowedSet,
		EventBus:      r.effectiveEventBus(),
		Hooks:         childHooks,
		Plugins:       childPlugins,
	}

	var (
		output string
		runErr error
	)
	func() {
		defer func() {
			if rec := recover(); rec != nil {
				runErr = fmt.Errorf("子智能体发生内部异常: %v", rec)
			}
		}()
		output, runErr = child.Send(task.Task, nil)
	}()

	childUsage := child.Usage()
	if r.Parent != nil {
		r.Parent.AddUsage(childUsage)
	}

	if runErr != nil {
		return finish(SubAgentResult{
			ID:      task.ID,
			Role:    task.Role,
			Success: false,
			Output:  output,
			Error:   runErr.Error(),
			Usage:   childUsage,
		})
	}
	return finish(SubAgentResult{
		ID:      task.ID,
		Role:    task.Role,
		Success: true,
		Output:  output,
		Usage:   childUsage,
	})
}

// -------------------- TaskScheduler（有界并发任务调度器） --------------------

// TaskScheduler 使用 sync.WaitGroup + 有界信号量通道控制 SubAgent 并发度（默认 3，上限 5）。
// 对应 Java 中的 FixedThreadPool / Semaphore + CompletableFuture 批量编排。
type TaskScheduler struct {
	Runner         *SubAgentRunner
	MaxConcurrency int
}

// NewTaskScheduler 创建并发任务调度器。
func NewTaskScheduler(runner *SubAgentRunner, maxConcurrency int) *TaskScheduler {
	return &TaskScheduler{
		Runner:         runner,
		MaxConcurrency: clampConcurrency(maxConcurrency),
	}
}

func clampConcurrency(n int) int {
	if n <= 0 {
		return defaultMaxConcurrency
	}
	if n > maxAllowedConcurrency {
		return maxAllowedConcurrency
	}
	return n
}

func (s *TaskScheduler) effectiveMaxConcurrency(override int) int {
	if override > 0 {
		return clampConcurrency(override)
	}
	if s != nil && s.MaxConcurrency > 0 {
		return clampConcurrency(s.MaxConcurrency)
	}
	return defaultMaxConcurrency
}

// RunSingle 同步执行单个 SubAgent 任务。
func (s *TaskScheduler) RunSingle(task SubAgentTask) SubAgentResult {
	if s == nil || s.Runner == nil {
		return SubAgentResult{
			ID:      task.ID,
			Role:    normalizeSubAgentRole(task.Role),
			Success: false,
			Error:   "TaskScheduler 未配置 SubAgentRunner",
		}
	}
	return s.Runner.Run(task)
}

// RunParallel 按有界并发度执行多个子任务：
// 1. 通过缓冲 channel（sem := make(chan struct{}, limit)）严格限制同时运行的子智能体峰值 <= limit；
// 2. 结果切片严格保持输入 tasks 的顺序；
// 3. 单个子任务失败或 panic 不会取消或影响同批其他兄弟任务。
func (s *TaskScheduler) RunParallel(tasks []SubAgentTask, maxConcurrency int) []SubAgentResult {
	if len(tasks) == 0 {
		return nil
	}
	results := make([]SubAgentResult, len(tasks))
	if s == nil || s.Runner == nil {
		for i, t := range tasks {
			results[i] = SubAgentResult{
				ID:      t.ID,
				Role:    normalizeSubAgentRole(t.Role),
				Success: false,
				Error:   "TaskScheduler 未配置 SubAgentRunner",
			}
		}
		return results
	}

	limit := s.effectiveMaxConcurrency(maxConcurrency)
	if limit > len(tasks) {
		limit = len(tasks)
	}

	// 有界信号量：写入占位获取令牌，defer 读出释放令牌（对应 Java 的 Semaphore.acquire/release）。
	sem := make(chan struct{}, limit)
	var wg sync.WaitGroup

	for i, task := range tasks {
		wg.Add(1)
		go func(idx int, t SubAgentTask) {
			sem <- struct{}{}
			defer func() {
				<-sem
				wg.Done()
			}()
			results[idx] = s.Runner.Run(t)
		}(i, task)
	}

	wg.Wait()
	return results
}

// RecentTasks 返回调度器中最近记录的 SubAgent 任务历史（供 /tasks 命令展示）。
func (s *TaskScheduler) RecentTasks(limit int) []TaskRecord {
	if s == nil || s.Runner == nil {
		return nil
	}
	return s.Runner.RecentTasks(limit)
}

// -------------------- SubAgentPlugin（向 PluginManager 注册委派与并发调度工具） --------------------

// SubAgentPlugin 将 delegate_task 与 run_parallel_tasks 两个编排工具注册到主 Agent 的 PluginManager 中。
type SubAgentPlugin struct {
	Scheduler *TaskScheduler
}

func (SubAgentPlugin) Name() string {
	return "subagent-orchestrator"
}

func (SubAgentPlugin) Description() string {
	return "注册 delegate_task 与 run_parallel_tasks 工具，支持隔离的子智能体委派与有界并发任务调度"
}

func (p SubAgentPlugin) Register(ctx *PluginContext) {
	ctx.RegisterTool(CustomTool{
		Def: ToolDef{
			Name:        "delegate_task",
			Description: "委派单个子任务给隔离的 SubAgent 执行（默认只读模式，支持 research/reviewer/implementer 角色，不允许嵌套委派）。",
			Risk:        RiskReadOnly,
			Schema: Object{
				"type":     "object",
				"required": []string{"task"},
				"properties": Object{
					"id": Object{
						"type":        "string",
						"description": "可选任务 ID（默认自动生成）",
					},
					"role": Object{
						"type":        "string",
						"enum":        []string{"research", "reviewer", "implementer"},
						"description": "子智能体角色（默认 research）",
					},
					"task": Object{
						"type":        "string",
						"description": "委派给子智能体的具体任务说明",
					},
					"allow_write": Object{
						"type":        "boolean",
						"description": "是否允许子智能体使用写文件/Shell 工具（默认 false，仅开放只读工具）",
					},
					"max_steps": Object{
						"type":        "integer",
						"description": "子智能体最大步数（默认 6，上限 8）",
					},
				},
				"additionalProperties": false,
			},
		},
		Execute: func(_ string, args Object) (string, bool) {
			if p.Scheduler == nil {
				return "subagent-orchestrator 未配置 TaskScheduler", true
			}
			task, err := parseSubAgentTaskArg(args)
			if err != nil {
				return err.Error(), true
			}
			res := p.Scheduler.RunSingle(task)
			return marshalSubAgentOutput(res), !res.Success
		},
	})

	ctx.RegisterTool(CustomTool{
		Def: ToolDef{
			Name:        "run_parallel_tasks",
			Description: "并发调度多个隔离的 SubAgent 子任务，按输入顺序返回每个子任务结果（有界并发，单个失败不影响兄弟任务）。",
			Risk:        RiskReadOnly,
			Schema: Object{
				"type":     "object",
				"required": []string{"tasks"},
				"properties": Object{
					"tasks": Object{
						"type":        "array",
						"description": "要并发执行的子任务列表",
						"items": Object{
							"type":     "object",
							"required": []string{"task"},
							"properties": Object{
								"id": Object{
									"type":        "string",
									"description": "可选任务 ID",
								},
								"role": Object{
									"type":        "string",
									"enum":        []string{"research", "reviewer", "implementer"},
									"description": "子智能体角色（默认 research）",
								},
								"task": Object{
									"type":        "string",
									"description": "子任务具体说明",
								},
								"allow_write": Object{
									"type":        "boolean",
									"description": "是否允许写/执行工具（默认 false）",
								},
								"max_steps": Object{
									"type":        "integer",
									"description": "最大推理步数（默认 6，上限 8）",
								},
							},
							"additionalProperties": false,
						},
					},
					"max_concurrency": Object{
						"type":        "integer",
						"description": "最大并发数（默认 3，上限 5）",
					},
				},
				"additionalProperties": false,
			},
		},
		Execute: func(_ string, args Object) (string, bool) {
			if p.Scheduler == nil {
				return "subagent-orchestrator 未配置 TaskScheduler", true
			}
			rawTasks, ok := objectSlice(args["tasks"])
			if !ok || len(rawTasks) == 0 {
				return "参数 tasks 必须是非空任务数组", true
			}
			maxConc, err := intArg(args, "max_concurrency", 0)
			if err != nil {
				return err.Error(), true
			}
			tasks := make([]SubAgentTask, 0, len(rawTasks))
			for idx, item := range rawTasks {
				t, parseErr := parseSubAgentTaskArg(item)
				if parseErr != nil {
					return fmt.Sprintf("tasks[%d] 参数无效: %v", idx, parseErr), true
				}
				tasks = append(tasks, t)
			}
			results := p.Scheduler.RunParallel(tasks, maxConc)
			succeeded := 0
			failedCount := 0
			for _, res := range results {
				if res.Success {
					succeeded++
				} else {
					failedCount++
				}
			}
			payload := Object{
				"total":     len(results),
				"succeeded": succeeded,
				"failed":    failedCount,
				"results":   results,
			}
			return marshalSubAgentOutput(payload), false
		},
	})
}

func parseSubAgentTaskArg(args Object) (SubAgentTask, error) {
	taskText, _, err := stringArg(args, "task", true)
	if err != nil {
		return SubAgentTask{}, err
	}
	id, _, err := stringArg(args, "id", false)
	if err != nil {
		return SubAgentTask{}, err
	}
	role, _, err := stringArg(args, "role", false)
	if err != nil {
		return SubAgentTask{}, err
	}
	allowWrite, err := boolArg(args, "allow_write", false)
	if err != nil {
		return SubAgentTask{}, err
	}
	maxStepsVal, err := intArg(args, "max_steps", 0)
	if err != nil {
		return SubAgentTask{}, err
	}
	return SubAgentTask{
		ID:         id,
		Role:       role,
		Task:       taskText,
		AllowWrite: allowWrite,
		MaxSteps:   maxStepsVal,
	}, nil
}

func boolArg(args Object, key string, defaultVal bool) (bool, error) {
	raw, exists := args[key]
	if !exists || raw == nil {
		return defaultVal, nil
	}
	b, ok := raw.(bool)
	if !ok {
		return false, fmt.Errorf("参数 %s 必须是布尔值", key)
	}
	return b, nil
}

func marshalSubAgentOutput(v any) string {
	raw, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return fmt.Sprintf("%+v", v)
	}
	return string(raw)
}
