import { appendFile, mkdir } from 'node:fs/promises';
import path from 'node:path';
import {
  compactHistory,
  DEFAULT_COMPACT_RATIO,
  DEFAULT_KEEP_RECENT_TURNS,
  DEFAULT_MAX_CONTEXT_TOKENS,
  estimateTokens,
  type CompactionResult,
  type ContextStats,
} from './context.ts';
import { EventBus } from './events.ts';
import { HookRegistry } from './hooks.ts';
import { PluginManager } from './plugins.ts';
import {
  generateSessionId,
  SESSION_SCHEMA_VERSION,
  validateSessionId,
  type SessionRecord,
  type SessionStore,
} from './session.ts';
import { executeTool, getToolDefinition, summarizeToolCall, type ToolRisk } from './tools.ts';

export type Protocol = 'chat' | 'responses' | 'anthropic';
// 相当于 Java 的 Map<String, Object>，用来保存各协议原始消息对象。
export type Item = Record<string, unknown>;
export type Call = { id: string; name: string; args: Item };

export type Usage = {
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
};

export type SessionUsage = {
  requests: number;
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
  totalLatencyMs: number;
};

export type Reply = {
  text: string;
  calls: Call[];
  items: Item[];
  usage?: Usage;
  durationMs?: number;
};

// Emit 相当于 Java 的 Consumer<String>；Complete 异步返回 Promise<Reply>。
export type Emit = (text: string) => void;
export type Complete = (history: readonly Item[], emit?: Emit) => Promise<Reply>;

// 审批请求与决策：用于拦截 write / exec 等高风险工具调用。
export type ApprovalRequest = {
  toolName: string;
  risk: ToolRisk;
  summary: string;
  args: Item;
  callId?: string;
  signal?: AbortSignal;
};
export type ApprovalDecision = 'allow_once' | 'allow_session' | 'deny';
// 相当于 Java 的 Function<ApprovalRequest, ApprovalDecision>（支持同步或异步返回）。
export type Approver = (request: ApprovalRequest) => ApprovalDecision | Promise<ApprovalDecision>;

/**
 * 取消错误：当调用方通过 AbortSignal 主动中断当前回合（如 ACP session/cancel）时抛出。
 * 相当于 Java 中的 CancellationException / InterruptedException，触发本轮未提交状态完整回滚。
 */
export class TurnCancelledError extends Error {
  constructor(message = '本轮对话已取消') {
    super(message);
    this.name = 'TurnCancelledError';
  }
}

/**
 * 达到单轮最大模型调用步数上限时抛出（ACP 中映射为 stopReason: 'max_turn_requests'）。
 */
export class MaxStepsError extends Error {
  constructor(maxSteps: number) {
    super(`已达到 ${maxSteps} 次模型调用上限`);
    this.name = 'MaxStepsError';
  }
}

// 结构化工具审计事件：每次工具调用（无论自动放行、Hook 拦截、审批通过或拒绝）都会记录。
export type AuditDecision = ApprovalDecision | 'auto' | 'blocked_by_hook';

export type AuditEvent = {
  timestamp: string;
  toolName: string;
  risk: ToolRisk;
  decision: AuditDecision;
  durationMs: number;
  error: boolean;
  summary: string;
};
export type AuditLogger = (event: AuditEvent) => void | Promise<void>;

export type AgentOptions = {
  workspaceRoot?: string;
  approver?: Approver;
  auditLogger?: AuditLogger;
  sessionStore?: SessionStore;
  sessionId?: string;
  modelName?: string;
  maxSteps?: number;
  allowedTools?: readonly string[];
  maxContextTokens?: number;
  compactRatio?: number;
  keepRecentTurns?: number;
  eventBus?: EventBus;
  hookRegistry?: HookRegistry;
  pluginManager?: PluginManager;
};

export const MAX_STEPS = 12;

export const system =
  '你是编程助手，工作在受控工作区目录内。可以使用提供的工具查看目录、读写或编辑文件、查询运行时版本或执行命令。' +
  '查询本机信息或文件时必须调用对应工具，不要猜测。查询运行时版本时调用 runtime_version，按工具返回的完整版本回答。' +
  '如果用户拒绝了某个需要审批的工具调用，请尊重用户决定并说明情况，不要强行重试。';

// 未显式配置审批器时默认 fail-closed（拒绝所有非只读工具）。
const defaultApprover: Approver = () => 'deny';

export function createJsonlAuditLogger(filePath: string): AuditLogger {
  const resolvedPath = path.resolve(filePath);
  return async (event) => {
    await mkdir(path.dirname(resolvedPath), { recursive: true });
    await appendFile(resolvedPath, JSON.stringify(event) + '\n', 'utf8');
  };
}

function emptyUsage(): SessionUsage {
  return {
    requests: 0,
    inputTokens: 0,
    outputTokens: 0,
    totalTokens: 0,
    totalLatencyMs: 0,
  };
}

function throwIfAborted(signal?: AbortSignal): void {
  if (signal?.aborted) {
    throw new TurnCancelledError();
  }
}

/**
 * 将异步操作与 AbortSignal 竞态组合，保证取消信号到达时立即唤醒等待并清理监听器。
 */
function raceWithAbort<T>(promise: Promise<T>, signal?: AbortSignal): Promise<T> {
  if (!signal) {
    return promise;
  }
  if (signal.aborted) {
    promise.catch(() => {});
    return Promise.reject(new TurnCancelledError());
  }
  return new Promise<T>((resolve, reject) => {
    const onAbort = (): void => {
      reject(new TurnCancelledError());
    };
    signal.addEventListener('abort', onAbort, { once: true });
    promise.then(
      (value) => {
        signal.removeEventListener('abort', onAbort);
        resolve(value);
      },
      (error: unknown) => {
        signal.removeEventListener('abort', onAbort);
        reject(error);
      },
    );
  });
}

function clipToolOutput(text: string, maxChars = 1500): string {
  if (text.length <= maxChars) {
    return text;
  }
  return text.slice(0, maxChars) + '…（已截断）';
}

function formatToolResult(protocol: Protocol, callId: string, text: string, failed: boolean): Item {
  switch (protocol) {
    case 'chat':
      return { role: 'tool', tool_call_id: callId, content: text };
    case 'responses':
      return { type: 'function_call_output', call_id: callId, output: text };
    case 'anthropic':
      return { type: 'tool_result', tool_use_id: callId, content: text, is_error: failed };
  }
}

/** 一个实例对应一段串行会话。每轮成功后才提交历史并自动落盘，失败时完整回滚。 */
export class Agent {
  // private readonly 相当于 Java 的 private final。
  private readonly protocol: Protocol;
  private readonly complete: Complete;
  private readonly workspaceRoot: string;
  private readonly hasExplicitWorkspace: boolean;
  private readonly approver: Approver;
  private readonly auditLogger?: AuditLogger;
  private readonly sessionStore?: SessionStore;
  private readonly modelName: string;
  private readonly maxSteps: number;
  private readonly allowedTools?: ReadonlySet<string>;
  private readonly maxContextTokens: number;
  private readonly compactRatio: number;
  private readonly keepRecentTurns: number;
  private readonly eventBus: EventBus;
  private readonly hookRegistry: HookRegistry;
  private readonly pluginManager?: PluginManager;
  private readonly sessionApproved = new Set<string>();
  private sessionId: string;
  private createdAt: string;
  private history: Item[] = [];
  private sessionUsage: SessionUsage = emptyUsage();
  // 在 send() 进行期间指向本轮的 pendingUsage，确保子 Agent 汇总的外部用量不会被提交覆盖。
  private activePendingUsage?: SessionUsage;
  private compactions = 0;

  constructor(protocol: Protocol, complete: Complete, options: AgentOptions = {}) {
    const maxSteps = options.maxSteps ?? MAX_STEPS;
    const maxContextTokens = options.maxContextTokens ?? DEFAULT_MAX_CONTEXT_TOKENS;
    const compactRatio = options.compactRatio ?? DEFAULT_COMPACT_RATIO;
    const keepRecentTurns = options.keepRecentTurns ?? DEFAULT_KEEP_RECENT_TURNS;
    if (!Number.isInteger(maxSteps) || maxSteps <= 0) {
      throw new Error('maxSteps 必须是大于 0 的整数');
    }
    if (!Number.isInteger(maxContextTokens) || maxContextTokens <= 0) {
      throw new Error('maxContextTokens 必须是大于 0 的整数');
    }
    if (!Number.isFinite(compactRatio) || compactRatio <= 0 || compactRatio > 1) {
      throw new Error('compactRatio 必须在 (0, 1] 范围内');
    }
    if (!Number.isInteger(keepRecentTurns) || keepRecentTurns < 1) {
      throw new Error('keepRecentTurns 必须是大于等于 1 的整数');
    }

    this.protocol = protocol;
    this.complete = complete;
    this.hasExplicitWorkspace = options.workspaceRoot !== undefined;
    this.workspaceRoot = options.workspaceRoot ?? '.';
    this.approver = options.approver ?? defaultApprover;
    this.auditLogger = options.auditLogger;
    this.sessionStore = options.sessionStore;
    this.modelName = options.modelName ?? 'unknown';
    this.maxSteps = maxSteps;
    this.allowedTools = options.allowedTools ? new Set(options.allowedTools) : undefined;
    this.maxContextTokens = maxContextTokens;
    this.compactRatio = compactRatio;
    this.keepRecentTurns = keepRecentTurns;
    this.pluginManager = options.pluginManager;
    this.eventBus = options.eventBus ?? options.pluginManager?.getEventBus() ?? new EventBus();
    this.hookRegistry =
      options.hookRegistry ?? options.pluginManager?.getHookRegistry() ?? new HookRegistry();
    this.sessionId = options.sessionId ? validateSessionId(options.sessionId) : generateSessionId();
    this.createdAt = new Date().toISOString();
  }

  getEventBus(): EventBus {
    return this.eventBus;
  }

  getHookRegistry(): HookRegistry {
    return this.hookRegistry;
  }

  getPluginManager(): PluginManager | undefined {
    return this.pluginManager;
  }

  getSessionId(): string {
    return this.sessionId;
  }

  getWorkspaceRoot(): string {
    return this.workspaceRoot;
  }

  getHistory(): readonly Item[] {
    return [...this.history];
  }

  reset(): void {
    this.history = [];
    this.sessionApproved.clear();
    this.sessionUsage = emptyUsage();
    this.compactions = 0;
    this.createdAt = new Date().toISOString();
  }

  getUsage(): SessionUsage {
    return { ...this.sessionUsage };
  }

  /**
   * 汇总外部（如 SubAgent 子会话）消耗的请求数、Token 与耗时到父会话统计中。
   */
  recordExternalUsage(usage: SessionUsage, durationMs?: number): void {
    const target = this.activePendingUsage ?? this.sessionUsage;
    target.requests += usage.requests;
    target.inputTokens += usage.inputTokens;
    target.outputTokens += usage.outputTokens;
    target.totalTokens += usage.totalTokens;
    const addedLatency =
      durationMs !== undefined && durationMs > 0 ? durationMs : usage.totalLatencyMs;
    target.totalLatencyMs += addedLatency;
  }

  getContextStats(): ContextStats {
    const estimatedTokens = estimateTokens(this.history);
    const utilizationPercent = Math.round((estimatedTokens / this.maxContextTokens) * 1000) / 10;
    return {
      estimatedTokens,
      maxContextTokens: this.maxContextTokens,
      utilizationPercent,
      compactions: this.compactions,
      messageCount: this.history.length,
    };
  }

  private buildRecord(history: readonly Item[], usage: SessionUsage, compactions: number): SessionRecord {
    const record: SessionRecord = {
      version: SESSION_SCHEMA_VERSION,
      sessionId: this.sessionId,
      protocol: this.protocol,
      model: this.modelName,
      createdAt: this.createdAt,
      updatedAt: new Date().toISOString(),
      history: structuredClone(history) as Item[],
      usage: { ...usage },
      compactions,
    };
    if (this.hasExplicitWorkspace) {
      record.cwd = path.resolve(this.workspaceRoot);
    }
    return record;
  }

  toSessionRecord(): SessionRecord {
    return this.buildRecord(this.history, this.sessionUsage, this.compactions);
  }

  async saveSession(store?: SessionStore): Promise<string> {
    const targetStore = store ?? this.sessionStore;
    if (!targetStore) {
      throw new Error('未配置会话存储目录');
    }
    return targetStore.save(this.toSessionRecord());
  }

  loadRecord(record: SessionRecord): void {
    if (record.protocol !== this.protocol) {
      throw new Error(
        `会话协议不匹配：当前为 ${this.protocol}，会话 ${record.sessionId} 为 ${record.protocol}`,
      );
    }
    this.sessionId = validateSessionId(record.sessionId);
    this.createdAt = record.createdAt;
    this.history = structuredClone(record.history);
    this.sessionUsage = { ...record.usage };
    this.compactions = record.compactions;
    // 切换或恢复会话时清空内存中的会话级工具授权，确保安全边界不跨会话泄漏。
    this.sessionApproved.clear();
  }

  async loadSession(sessionId: string, store?: SessionStore): Promise<SessionRecord> {
    const targetStore = store ?? this.sessionStore;
    if (!targetStore) {
      throw new Error('未配置会话存储目录');
    }
    const record = await targetStore.load(sessionId);
    this.loadRecord(record);
    return record;
  }

  async resumeLatest(store?: SessionStore): Promise<SessionRecord | undefined> {
    const targetStore = store ?? this.sessionStore;
    if (!targetStore) {
      throw new Error('未配置会话存储目录');
    }
    const record = await targetStore.findLatest();
    if (!record) {
      return undefined;
    }
    this.loadRecord(record);
    return record;
  }

  async compact(): Promise<CompactionResult> {
    const compacted = await compactHistory(this.history, this.complete, {
      keepRecentTurns: this.keepRecentTurns,
    });
    if (!compacted.result.compacted) {
      return compacted.result;
    }

    const nextUsage = { ...this.sessionUsage };
    if (compacted.result.mode === 'llm') {
      nextUsage.requests += 1;
      nextUsage.totalLatencyMs += compacted.durationMs ?? 0;
      if (compacted.usage) {
        nextUsage.inputTokens += compacted.usage.inputTokens;
        nextUsage.outputTokens += compacted.usage.outputTokens;
        nextUsage.totalTokens += compacted.usage.totalTokens;
      }
    }
    const nextCompactions = this.compactions + 1;

    if (this.sessionStore) {
      await this.sessionStore.save(
        this.buildRecord(compacted.history, nextUsage, nextCompactions),
      );
    }
    this.history = compacted.history;
    this.sessionUsage = nextUsage;
    this.compactions = nextCompactions;
    this.eventBus.publish('compaction', this.sessionId, 0, {
      trigger: 'manual',
      ...compacted.result,
    });
    return compacted.result;
  }

  private async logAudit(event: AuditEvent): Promise<void> {
    if (this.auditLogger) {
      await this.auditLogger(event);
    }
  }

  private async runToolCalls(calls: Call[], step: number, signal?: AbortSignal): Promise<Item[]> {
    const items: Item[] = [];
    for (const call of calls) {
      throwIfAborted(signal);
      const summary = summarizeToolCall(call);
      if (this.allowedTools && !this.allowedTools.has(call.name)) {
        const message = '当前 Agent 未授权使用工具：' + call.name;
        this.eventBus.publish('tool_before', this.sessionId, step, {
          callId: call.id,
          toolName: call.name,
          risk: 'exec',
          summary,
          args: call.args,
        });
        await this.logAudit({
          timestamp: new Date().toISOString(),
          toolName: call.name,
          risk: 'exec',
          decision: 'deny',
          durationMs: 0,
          error: true,
          summary,
        });
        this.eventBus.publish('tool_after', this.sessionId, step, {
          callId: call.id,
          toolName: call.name,
          risk: 'exec',
          decision: 'deny',
          durationMs: 0,
          error: true,
          reason: message,
          outputPreview: message,
        });
        items.push(formatToolResult(this.protocol, call.id, message, true));
        continue;
      }

      const builtinDef = getToolDefinition(call.name);
      const customTool = builtinDef ? undefined : this.pluginManager?.getTool(call.name);
      const definition = builtinDef ?? customTool?.definition;

      if (!definition) {
        const message = '未知工具：' + call.name;
        this.eventBus.publish('tool_before', this.sessionId, step, {
          callId: call.id,
          toolName: call.name,
          risk: 'exec',
          summary,
          args: call.args,
        });
        await this.logAudit({
          timestamp: new Date().toISOString(),
          toolName: call.name,
          risk: 'exec',
          decision: 'deny',
          durationMs: 0,
          error: true,
          summary,
        });
        this.eventBus.publish('tool_after', this.sessionId, step, {
          callId: call.id,
          toolName: call.name,
          risk: 'exec',
          decision: 'deny',
          durationMs: 0,
          error: true,
          reason: message,
          outputPreview: message,
        });
        items.push(formatToolResult(this.protocol, call.id, message, true));
        continue;
      }

      // 1. 发布 tool_before 生命周期事件
      this.eventBus.publish('tool_before', this.sessionId, step, {
        callId: call.id,
        toolName: call.name,
        risk: definition.risk,
        summary,
        args: call.args,
      });

      // 2. 串行执行 beforeTool Hook；被拦截时跳过审批与执行，优雅返回错误结果让循环继续
      const hookDecision = await this.hookRegistry.runBeforeTool({
        sessionId: this.sessionId,
        step,
        toolName: call.name,
        risk: definition.risk,
        args: call.args,
      });
      throwIfAborted(signal);
      if (hookDecision.block) {
        const message = `Hook 拦截了本次工具调用（${call.name}）：${hookDecision.reason}`;
        await this.logAudit({
          timestamp: new Date().toISOString(),
          toolName: call.name,
          risk: definition.risk,
          decision: 'blocked_by_hook',
          durationMs: 0,
          error: true,
          summary,
        });
        this.eventBus.publish('tool_after', this.sessionId, step, {
          callId: call.id,
          toolName: call.name,
          risk: definition.risk,
          decision: 'blocked_by_hook',
          durationMs: 0,
          error: true,
          reason: hookDecision.reason,
          outputPreview: message,
        });
        items.push(formatToolResult(this.protocol, call.id, message, true));
        continue;
      }

      const effectiveArgs = hookDecision.args ?? call.args;
      const effectiveCall: Call =
        effectiveArgs === call.args ? call : { ...call, args: effectiveArgs };
      const effectiveSummary =
        effectiveCall === call ? summary : summarizeToolCall(effectiveCall);

      // 3. 权限审批（read_only 自动放行；write / exec 走审批器）
      let decision: ApprovalDecision | 'auto' = 'auto';
      if (definition.risk !== 'read_only') {
        if (this.sessionApproved.has(call.name)) {
          decision = 'allow_session';
        } else {
          throwIfAborted(signal);
          decision = await raceWithAbort(
            Promise.resolve(
              this.approver({
                toolName: call.name,
                risk: definition.risk,
                summary: effectiveSummary,
                args: effectiveCall.args,
                callId: call.id,
                signal,
              }),
            ),
            signal,
          );
          throwIfAborted(signal);
          if (decision === 'allow_session') {
            this.sessionApproved.add(call.name);
          } else if (decision !== 'allow_once') {
            const message = `用户拒绝了本次工具调用（${call.name}）`;
            await this.logAudit({
              timestamp: new Date().toISOString(),
              toolName: call.name,
              risk: definition.risk,
              decision: 'deny',
              durationMs: 0,
              error: true,
              summary: effectiveSummary,
            });
            this.eventBus.publish('tool_after', this.sessionId, step, {
              callId: call.id,
              toolName: call.name,
              risk: definition.risk,
              decision: 'deny',
              durationMs: 0,
              error: true,
              reason: message,
              outputPreview: message,
            });
            items.push(formatToolResult(this.protocol, call.id, message, true));
            continue;
          }
        }
      }

      // 4. 执行内置工具或插件自定义工具（执行前后均检查取消信号）
      throwIfAborted(signal);
      const startedAt = Date.now();
      let text: string;
      let failed = false;
      try {
        text = customTool
          ? await customTool.execute(effectiveCall.args, this.workspaceRoot)
          : await executeTool(effectiveCall, this.workspaceRoot);
      } catch (error) {
        if (error instanceof TurnCancelledError) {
          throw error;
        }
        const detail = error instanceof Error ? error.message : String(error);
        text = '工具执行失败：' + detail;
        failed = true;
      }
      const durationMs = Date.now() - startedAt;
      throwIfAborted(signal);

      // 5. 串行执行 afterTool Hook（检查、脱敏或改写输出）
      text = await this.hookRegistry.runAfterTool({
        sessionId: this.sessionId,
        step,
        toolName: call.name,
        risk: definition.risk,
        args: effectiveCall.args,
        output: text,
        error: failed,
        durationMs,
      });
      throwIfAborted(signal);

      await this.logAudit({
        timestamp: new Date().toISOString(),
        toolName: call.name,
        risk: definition.risk,
        decision,
        durationMs,
        error: failed,
        summary: effectiveSummary,
      });
      this.eventBus.publish('tool_after', this.sessionId, step, {
        callId: call.id,
        toolName: call.name,
        risk: definition.risk,
        decision,
        durationMs,
        error: failed,
        outputLength: text.length,
        outputPreview: clipToolOutput(text),
      });
      items.push(formatToolResult(this.protocol, call.id, text, failed));
    }

    if (this.protocol === 'anthropic') {
      return [{ role: 'user', content: items }];
    }
    return items;
  }

  async send(question: string, emit?: Emit, signal?: AbortSignal): Promise<string> {
    if (!question.trim()) {
      throw new Error('问题不能为空');
    }
    throwIfAborted(signal);
    this.eventBus.publish('turn_start', this.sessionId, 0, { question });

    const guardedEmit: Emit | undefined = emit
      ? (part) => {
          if (!signal?.aborted) {
            emit(part);
          }
        }
      : undefined;

    let currentStep = 0;
    try {
      // 在副本上推进本轮状态：若任意步骤失败或被取消，内存历史/用量/压缩计数及磁盘会话都不会被污染。
      let pending: Item[] = [...this.history, { role: 'user', content: question }];
      const pendingUsage: SessionUsage = { ...this.sessionUsage };
      this.activePendingUsage = pendingUsage;
      let pendingCompactions = this.compactions;

      const autoCompactThreshold = Math.floor(this.maxContextTokens * this.compactRatio);
      if (estimateTokens(pending) >= autoCompactThreshold) {
        throwIfAborted(signal);
        const compacted = await raceWithAbort(
          compactHistory(pending, this.complete, {
            keepRecentTurns: this.keepRecentTurns,
          }),
          signal,
        );
        throwIfAborted(signal);
        if (compacted.result.compacted) {
          pending = compacted.history;
          pendingCompactions += 1;
          if (compacted.result.mode === 'llm') {
            pendingUsage.requests += 1;
            pendingUsage.totalLatencyMs += compacted.durationMs ?? 0;
            if (compacted.usage) {
              pendingUsage.inputTokens += compacted.usage.inputTokens;
              pendingUsage.outputTokens += compacted.usage.outputTokens;
              pendingUsage.totalTokens += compacted.usage.totalTokens;
            }
          }
          this.eventBus.publish('compaction', this.sessionId, 0, {
            trigger: 'auto',
            ...compacted.result,
          });
        }
      }

      for (let step = 0; step < this.maxSteps; step++) {
        throwIfAborted(signal);
        currentStep = step + 1;
        this.eventBus.publish('llm_request', this.sessionId, currentStep, {
          protocol: this.protocol,
          model: this.modelName,
          messageCount: pending.length,
        });

        const startedAt = Date.now();
        // await 等待本次模型调用完成；等待期间通过 guardedEmit 实时接收流式文字，并支持 AbortSignal 中断。
        const reply = await raceWithAbort(this.complete(pending, guardedEmit), signal);
        throwIfAborted(signal);

        const latencyMs = reply.durationMs ?? (Date.now() - startedAt);
        pendingUsage.requests += 1;
        pendingUsage.totalLatencyMs += latencyMs;
        if (reply.usage) {
          pendingUsage.inputTokens += reply.usage.inputTokens;
          pendingUsage.outputTokens += reply.usage.outputTokens;
          pendingUsage.totalTokens += reply.usage.totalTokens;
        }
        this.eventBus.publish('llm_response', this.sessionId, currentStep, {
          protocol: this.protocol,
          model: this.modelName,
          durationMs: latencyMs,
          toolCalls: reply.calls.length,
          hasText: reply.text.length > 0,
          usage: reply.usage,
        });

        pending.push(...reply.items);

        if (reply.calls.length === 0) {
          if (!reply.text.trim()) {
            throw new Error('模型回复为空');
          }
          throwIfAborted(signal);
          if (this.sessionStore) {
            await this.sessionStore.save(
              this.buildRecord(pending, pendingUsage, pendingCompactions),
            );
          }
          this.history = pending;
          this.sessionUsage = pendingUsage;
          this.compactions = pendingCompactions;
          this.eventBus.publish('turn_end', this.sessionId, currentStep, {
            success: true,
            steps: currentStep,
            replyLength: reply.text.length,
          });
          return reply.text;
        }
        if (step === this.maxSteps - 1) {
          break;
        }

        const results = await this.runToolCalls(reply.calls, currentStep, signal);
        throwIfAborted(signal);
        pending.push(...results);
      }
      throw new MaxStepsError(this.maxSteps);
    } catch (error) {
      const detail = error instanceof Error ? error.message : String(error);
      const cancelled = error instanceof TurnCancelledError;
      this.eventBus.publish('turn_end', this.sessionId, currentStep, {
        success: false,
        cancelled,
        steps: currentStep,
        error: detail,
      });
      throw error;
    } finally {
      this.activePendingUsage = undefined;
    }
  }
}
