import { appendFile, mkdir } from 'node:fs/promises';
import path from 'node:path';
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
};
export type ApprovalDecision = 'allow_once' | 'allow_session' | 'deny';
// 相当于 Java 的 Function<ApprovalRequest, ApprovalDecision>（支持同步或异步返回）。
export type Approver = (request: ApprovalRequest) => ApprovalDecision | Promise<ApprovalDecision>;

// 结构化工具审计事件：每次工具调用（无论自动放行、审批通过或拒绝）都会记录。
export type AuditEvent = {
  timestamp: string;
  toolName: string;
  risk: ToolRisk;
  decision: ApprovalDecision | 'auto';
  durationMs: number;
  error: boolean;
  summary: string;
};
export type AuditLogger = (event: AuditEvent) => void | Promise<void>;

export type AgentOptions = {
  workspaceRoot?: string;
  approver?: Approver;
  auditLogger?: AuditLogger;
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

/** 一个实例对应一段串行会话。每轮成功后才提交历史。 */
export class Agent {
  // private readonly 相当于 Java 的 private final。
  private readonly protocol: Protocol;
  private readonly complete: Complete;
  private readonly workspaceRoot: string;
  private readonly approver: Approver;
  private readonly auditLogger?: AuditLogger;
  private readonly sessionApproved = new Set<string>();
  private history: Item[] = [];
  private sessionUsage: SessionUsage = emptyUsage();

  constructor(protocol: Protocol, complete: Complete, options: AgentOptions = {}) {
    this.protocol = protocol;
    this.complete = complete;
    this.workspaceRoot = options.workspaceRoot ?? '.';
    this.approver = options.approver ?? defaultApprover;
    this.auditLogger = options.auditLogger;
  }

  reset(): void {
    this.history = [];
    this.sessionApproved.clear();
    this.sessionUsage = emptyUsage();
  }

  getUsage(): SessionUsage {
    return { ...this.sessionUsage };
  }

  private async logAudit(event: AuditEvent): Promise<void> {
    if (this.auditLogger) {
      await this.auditLogger(event);
    }
  }

  private async runToolCalls(calls: Call[]): Promise<Item[]> {
    const items: Item[] = [];
    for (const call of calls) {
      const summary = summarizeToolCall(call);
      const definition = getToolDefinition(call.name);
      if (!definition) {
        const message = '未知工具：' + call.name;
        await this.logAudit({
          timestamp: new Date().toISOString(),
          toolName: call.name,
          risk: 'exec',
          decision: 'deny',
          durationMs: 0,
          error: true,
          summary,
        });
        items.push(formatToolResult(this.protocol, call.id, message, true));
        continue;
      }

      let decision: ApprovalDecision | 'auto' = 'auto';
      if (definition.risk !== 'read_only') {
        if (this.sessionApproved.has(call.name)) {
          decision = 'allow_session';
        } else {
          decision = await this.approver({
            toolName: call.name,
            risk: definition.risk,
            summary,
            args: call.args,
          });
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
              summary,
            });
            items.push(formatToolResult(this.protocol, call.id, message, true));
            continue;
          }
        }
      }

      const startedAt = Date.now();
      let text: string;
      let failed = false;
      try {
        text = await executeTool(call, this.workspaceRoot);
      } catch (error) {
        const detail = error instanceof Error ? error.message : String(error);
        text = '工具执行失败：' + detail;
        failed = true;
      }
      await this.logAudit({
        timestamp: new Date().toISOString(),
        toolName: call.name,
        risk: definition.risk,
        decision,
        durationMs: Date.now() - startedAt,
        error: failed,
        summary,
      });
      items.push(formatToolResult(this.protocol, call.id, text, failed));
    }

    if (this.protocol === 'anthropic') {
      return [{ role: 'user', content: items }];
    }
    return items;
  }

  async send(question: string, emit?: Emit): Promise<string> {
    if (!question.trim()) {
      throw new Error('问题不能为空');
    }
    // ... 将已有消息复制到新数组中，避免失败时污染已提交历史。
    const pending: Item[] = [...this.history, { role: 'user', content: question }];
    for (let step = 0; step < MAX_STEPS; step++) {
      const startedAt = Date.now();
      // await 等待本次模型调用完成；等待期间通过 emit 实时接收流式文字。
      const reply = await this.complete(pending, emit);
      const latencyMs = reply.durationMs ?? (Date.now() - startedAt);
      this.sessionUsage.requests += 1;
      this.sessionUsage.totalLatencyMs += latencyMs;
      if (reply.usage) {
        this.sessionUsage.inputTokens += reply.usage.inputTokens;
        this.sessionUsage.outputTokens += reply.usage.outputTokens;
        this.sessionUsage.totalTokens += reply.usage.totalTokens;
      }

      pending.push(...reply.items);

      if (reply.calls.length === 0) {
        if (!reply.text.trim()) {
          throw new Error('模型回复为空');
        }
        this.history = pending;
        return reply.text;
      }
      if (step === MAX_STEPS - 1) {
        break;
      }

      const results = await this.runToolCalls(reply.calls);
      pending.push(...results);
    }
    throw new Error(`已达到 ${MAX_STEPS} 次模型调用上限`);
  }
}
