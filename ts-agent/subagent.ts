import {
  Agent,
  type Approver,
  type AuditLogger,
  type Complete,
  type Item,
  type Protocol,
  type SessionUsage,
} from './agent.ts';
import type { EventBus } from './events.ts';
import type { HookRegistry } from './hooks.ts';
import type { AgentPlugin } from './plugins.ts';
import { toolDefinitions, type ToolDefinition } from './tools.ts';

// SubAgent 委派与并发任务调度器（相当于 Java 中的 ExecutorService / 固定线程池 + 隔离任务执行器）。
// 核心设计原则：
// 1. 子 Agent 拥有独立上下文与有界步数（默认 6，上限 8），共享父级的 EventBus 与 HookRegistry；
// 2. 强制递归深度防护：子 Agent 永远不持有 delegate_task 与 run_parallel_tasks；
// 3. 默认只读（runtime_version / list_files / read_file），仅在 allowWrite=true 时开放写工具并沿用父级审批器；
// 4. 所有子 Agent Token 用量自动汇总到父 Agent 的 SessionUsage。

export type SubAgentRole = 'research' | 'reviewer' | 'implementer';

export type SubAgentTask = {
  id?: string;
  role?: SubAgentRole;
  task: string;
  allowWrite?: boolean;
  maxSteps?: number;
};

export type SubAgentResult = {
  taskId: string;
  role: SubAgentRole;
  task: string;
  allowWrite: boolean;
  success: boolean;
  output: string;
  error?: string;
  durationMs: number;
  usage: SessionUsage;
};

export type TaskRecord = {
  taskId: string;
  role: SubAgentRole;
  task: string;
  allowWrite: boolean;
  status: 'running' | 'completed' | 'failed';
  startedAt: string;
  finishedAt?: string;
  durationMs: number;
  totalTokens: number;
  outputPreview?: string;
  error?: string;
};

export type SubAgentCompleteContext = {
  taskId: string;
  role: SubAgentRole;
  systemPrompt: string;
  tools: readonly ToolDefinition[];
  allowWrite: boolean;
};

export type SubAgentCompleteFactory = (ctx: SubAgentCompleteContext) => Complete;

export type SubAgentRunnerOptions = {
  protocol: Protocol;
  completeFactory: SubAgentCompleteFactory;
  workspaceRoot: string;
  eventBus: EventBus;
  hookRegistry: HookRegistry;
  approver?: Approver;
  auditLogger?: AuditLogger;
  modelName?: string;
  parentAgent?: Agent;
  parentSessionId?: string;
  onUsage?: (usage: SessionUsage, durationMs: number) => void;
  maxRecords?: number;
};

export const DEFAULT_SUBAGENT_MAX_STEPS = 6;
export const MAX_SUBAGENT_MAX_STEPS = 8;
export const DEFAULT_MAX_CONCURRENCY = 3;
export const MAX_CONCURRENCY_LIMIT = 5;
export const DEFAULT_MAX_TASK_RECORDS = 50;

export const READ_ONLY_TOOL_NAMES: readonly string[] = [
  'runtime_version',
  'list_files',
  'read_file',
];

const VALID_ROLES: readonly SubAgentRole[] = ['research', 'reviewer', 'implementer'];

function emptyUsage(): SessionUsage {
  return {
    requests: 0,
    inputTokens: 0,
    outputTokens: 0,
    totalTokens: 0,
    totalLatencyMs: 0,
  };
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function isSubAgentRole(value: string): value is SubAgentRole {
  return (VALID_ROLES as readonly string[]).includes(value);
}

function clipPreview(text: string, maxLen = 100): string {
  const normalized = text.replace(/\s+/g, ' ').trim();
  if (normalized.length <= maxLen) {
    return normalized;
  }
  return normalized.slice(0, maxLen) + '…';
}

function normalizeMaxSteps(raw: number | undefined): number {
  if (raw === undefined) {
    return DEFAULT_SUBAGENT_MAX_STEPS;
  }
  if (!Number.isInteger(raw) || raw < 1) {
    throw new Error('max_steps 必须是大于等于 1 的整数');
  }
  return Math.min(raw, MAX_SUBAGENT_MAX_STEPS);
}

export function clampConcurrency(raw: number | undefined, fallback = DEFAULT_MAX_CONCURRENCY): number {
  const value = raw ?? fallback;
  if (!Number.isInteger(value) || value < 1) {
    throw new Error('max_concurrency 必须是大于等于 1 的整数');
  }
  return Math.min(value, MAX_CONCURRENCY_LIMIT);
}

/**
 * 为不同子 Agent 角色生成针对性系统提示词，确保输出聚焦、可直接被父 Agent 综合。
 */
export function getSubAgentSystemPrompt(role: SubAgentRole, allowWrite: boolean): string {
  const modeHint = allowWrite
    ? '当前已开启写入模式，所有写入与命令执行仍受父会话权限审批与安全 Hook 约束。'
    : '当前为只读模式，仅可使用 runtime_version、list_files、read_file 工具，禁止修改文件或执行命令。';

  switch (role) {
    case 'research':
      return (
        '你是负责只读调研的子 Agent（research），运行在隔离会话中。' +
        modeHint +
        '请使用提供的工具核实事实，直接向父 Agent 返回简洁、结构化、附带文件路径或关键依据的结论。'
      );
    case 'reviewer':
      return (
        '你是负责代码审查与风险分析的子 Agent（reviewer），运行在隔离会话中。' +
        modeHint +
        '请检查正确性、边界条件、安全隐患与可维护性，给出按优先级排序的问题清单与简洁建议。'
      );
    case 'implementer':
      return (
        '你是负责方案实现与变更的子 Agent（implementer），运行在隔离会话中。' +
        modeHint +
        '请围绕委派任务完成具体分析或变更，并简洁汇报已完成动作、涉及文件与验证结论。'
      );
  }
}

/**
 * 返回子 Agent 允许使用的工具定义清单（绝不包含 delegate_task / run_parallel_tasks）。
 */
export function getSubAgentToolDefinitions(allowWrite: boolean): readonly ToolDefinition[] {
  if (!allowWrite) {
    return toolDefinitions.filter((tool) => READ_ONLY_TOOL_NAMES.includes(tool.name));
  }
  return [...toolDefinitions];
}

/**
 * 执行单个隔离的子 Agent 任务：管理生命周期事件、历史记录与 Token 汇总。
 */
export class SubAgentRunner {
  private readonly protocol: Protocol;
  private readonly completeFactory: SubAgentCompleteFactory;
  private readonly workspaceRoot: string;
  private readonly eventBus: EventBus;
  private readonly hookRegistry: HookRegistry;
  private readonly approver?: Approver;
  private readonly auditLogger?: AuditLogger;
  private readonly modelName: string;
  private readonly parentSessionId?: string;
  private readonly onUsage?: (usage: SessionUsage, durationMs: number) => void;
  private readonly maxRecords: number;
  private parentAgent?: Agent;
  private sequence = 0;
  private readonly records: TaskRecord[] = [];

  constructor(options: SubAgentRunnerOptions) {
    this.protocol = options.protocol;
    this.completeFactory = options.completeFactory;
    this.workspaceRoot = options.workspaceRoot;
    this.eventBus = options.eventBus;
    this.hookRegistry = options.hookRegistry;
    this.approver = options.approver;
    this.auditLogger = options.auditLogger;
    this.modelName = options.modelName ?? 'unknown';
    this.parentAgent = options.parentAgent;
    this.parentSessionId = options.parentSessionId;
    this.onUsage = options.onUsage;
    this.maxRecords = options.maxRecords ?? DEFAULT_MAX_TASK_RECORDS;
  }

  /**
   * 绑定父 Agent，使子 Agent 自动复用父 sessionId 并将 Token 用量汇总到父会话。
   */
  attachParent(agent: Agent): void {
    this.parentAgent = agent;
  }

  private pushRecord(record: TaskRecord): void {
    this.records.push(record);
    if (this.records.length > this.maxRecords) {
      this.records.shift();
    }
  }

  recentTasks(limit?: number): TaskRecord[] {
    if (limit === undefined) {
      return this.records.map((item) => ({ ...item }));
    }
    if (!Number.isInteger(limit) || limit <= 0) {
      return [];
    }
    const slice =
      limit >= this.records.length
        ? this.records
        : this.records.slice(this.records.length - limit);
    return slice.map((item) => ({ ...item }));
  }

  async run(taskInput: SubAgentTask): Promise<SubAgentResult> {
    const task = taskInput.task.trim();
    if (!task) {
      throw new Error('子任务 task 不能为空');
    }
    const role: SubAgentRole = taskInput.role ?? 'research';
    if (!isSubAgentRole(role)) {
      throw new Error(`不支持的子 Agent 角色：${String(role)}`);
    }
    const allowWrite = taskInput.allowWrite === true;
    const maxSteps = normalizeMaxSteps(taskInput.maxSteps);
    const taskId = taskInput.id?.trim() || `sub-${++this.sequence}`;
    const parentSessionId = this.parentAgent?.getSessionId() ?? this.parentSessionId ?? 'main';

    // 递归深度硬防护：只授予工作区基础工具（不含 delegate_task / run_parallel_tasks），
    // 既通过 tools 列表告知模型，也通过 childAgent.allowedTools 在执行层双重拦截。
    const allowedDefs = getSubAgentToolDefinitions(allowWrite);
    const allowedNames = allowedDefs.map((tool) => tool.name);
    const systemPrompt = getSubAgentSystemPrompt(role, allowWrite);

    const record: TaskRecord = {
      taskId,
      role,
      task,
      allowWrite,
      status: 'running',
      startedAt: new Date().toISOString(),
      durationMs: 0,
      totalTokens: 0,
    };
    this.pushRecord(record);

    this.eventBus.publish('subagent_start', parentSessionId, 0, {
      taskId,
      role,
      allowWrite,
      maxSteps,
      task,
    });

    const startedAt = Date.now();
    try {
      const childComplete = this.completeFactory({
        taskId,
        role,
        systemPrompt,
        tools: allowedDefs,
        allowWrite,
      });

      const safeChildSessionId = `${parentSessionId.slice(0, 40)}-${taskId.replace(/[^a-zA-Z0-9._-]/g, '_')}`.slice(
        0,
        64,
      );

      // 不传 pluginManager，确保子 Agent 绝无法调用 delegate_task / run_parallel_tasks；
      // 但共享 eventBus 与 hookRegistry，保证安全护栏、脱敏与事件追踪一致生效。
      const childAgent = new Agent(this.protocol, childComplete, {
        workspaceRoot: this.workspaceRoot,
        approver: allowWrite ? this.approver : undefined,
        auditLogger: this.auditLogger,
        modelName: this.modelName,
        sessionId: safeChildSessionId,
        maxSteps,
        allowedTools: allowedNames,
        eventBus: this.eventBus,
        hookRegistry: this.hookRegistry,
      });

      const output = await childAgent.send(task);
      const durationMs = Date.now() - startedAt;
      const usage = childAgent.getUsage();

      this.parentAgent?.recordExternalUsage(usage, durationMs);
      this.onUsage?.(usage, durationMs);

      record.status = 'completed';
      record.finishedAt = new Date().toISOString();
      record.durationMs = durationMs;
      record.totalTokens = usage.totalTokens;
      record.outputPreview = clipPreview(output);

      this.eventBus.publish('subagent_end', parentSessionId, 0, {
        taskId,
        role,
        allowWrite,
        success: true,
        durationMs,
        totalTokens: usage.totalTokens,
      });

      return {
        taskId,
        role,
        task,
        allowWrite,
        success: true,
        output,
        durationMs,
        usage,
      };
    } catch (error) {
      const durationMs = Date.now() - startedAt;
      const detail = error instanceof Error ? error.message : String(error);
      const usage = emptyUsage();

      record.status = 'failed';
      record.finishedAt = new Date().toISOString();
      record.durationMs = durationMs;
      record.error = detail;

      this.eventBus.publish('subagent_end', parentSessionId, 0, {
        taskId,
        role,
        allowWrite,
        success: false,
        durationMs,
        totalTokens: 0,
        error: detail,
      });

      return {
        taskId,
        role,
        task,
        allowWrite,
        success: false,
        output: '',
        error: detail,
        durationMs,
        usage,
      };
    }
  }
}

/**
 * 有界并发异步任务调度器（类似固定大小的 Worker Pool）。
 * 保持输入任务顺序返回结果，单个子任务失败不会中断同批其他子任务。
 */
export class TaskScheduler {
  private readonly runner: SubAgentRunner;
  private readonly defaultMaxConcurrency: number;

  constructor(runner: SubAgentRunner, defaultMaxConcurrency = DEFAULT_MAX_CONCURRENCY) {
    this.runner = runner;
    this.defaultMaxConcurrency = clampConcurrency(defaultMaxConcurrency);
  }

  getMaxConcurrency(): number {
    return this.defaultMaxConcurrency;
  }

  recentTasks(limit?: number): TaskRecord[] {
    return this.runner.recentTasks(limit);
  }

  async runParallel(
    tasks: readonly SubAgentTask[],
    maxConcurrency?: number,
  ): Promise<SubAgentResult[]> {
    if (tasks.length === 0) {
      return [];
    }
    const effectiveLimit = clampConcurrency(maxConcurrency, this.defaultMaxConcurrency);
    const workerCount = Math.min(tasks.length, effectiveLimit);
    const results: SubAgentResult[] = new Array<SubAgentResult>(tasks.length);
    let nextIndex = 0;

    const worker = async (): Promise<void> => {
      while (true) {
        const index = nextIndex;
        if (index >= tasks.length) {
          return;
        }
        nextIndex += 1;
        const currentTask = tasks[index];
        if (!currentTask) {
          continue;
        }
        try {
          results[index] = await this.runner.run(currentTask);
        } catch (error) {
          const detail = error instanceof Error ? error.message : String(error);
          results[index] = {
            taskId: currentTask.id?.trim() || `task-${index + 1}`,
            role: currentTask.role ?? 'research',
            task: currentTask.task,
            allowWrite: currentTask.allowWrite === true,
            success: false,
            output: '',
            error: detail,
            durationMs: 0,
            usage: emptyUsage(),
          };
        }
      }
    };

    const workers: Promise<void>[] = [];
    for (let i = 0; i < workerCount; i++) {
      workers.push(worker());
    }
    await Promise.all(workers);
    return results;
  }
}

function parseRoleArg(raw: unknown): SubAgentRole {
  if (raw === undefined) {
    return 'research';
  }
  if (typeof raw !== 'string' || !isSubAgentRole(raw)) {
    throw new Error(`参数 role 必须是 research、reviewer 或 implementer，实际为：${String(raw)}`);
  }
  return raw;
}

function parseBoolArg(raw: unknown, name: string): boolean {
  if (raw === undefined) {
    return false;
  }
  if (typeof raw !== 'boolean') {
    throw new Error(`参数 ${name} 必须是布尔值`);
  }
  return raw;
}

function parseOptionalIntArg(raw: unknown, name: string): number | undefined {
  if (raw === undefined) {
    return undefined;
  }
  if (typeof raw !== 'number' || !Number.isInteger(raw)) {
    throw new Error(`参数 ${name} 必须是整数`);
  }
  return raw;
}

function parseTaskObject(raw: Item): SubAgentTask {
  if (typeof raw.task !== 'string' || !raw.task.trim()) {
    throw new Error('参数 task 必须是非空字符串');
  }
  const id = raw.id !== undefined ? String(raw.id) : undefined;
  const role = parseRoleArg(raw.role);
  const rawAllowWrite = raw.allow_write !== undefined ? raw.allow_write : raw.allowWrite;
  const allowWrite = parseBoolArg(rawAllowWrite, 'allow_write');
  const rawMaxSteps = raw.max_steps !== undefined ? raw.max_steps : raw.maxSteps;
  const maxSteps = parseOptionalIntArg(rawMaxSteps, 'max_steps');
  return { id, role, task: raw.task.trim(), allowWrite, maxSteps };
}

function formatSingleResult(result: SubAgentResult): string {
  const status = result.success ? '成功' : '失败';
  const header =
    `[${result.taskId}] 角色=${result.role} 状态=${status} ` +
    `耗时=${result.durationMs}ms Token=${result.usage.totalTokens}`;
  if (result.success) {
    return `${header}\n${result.output}`;
  }
  return `${header}\n错误: ${result.error ?? '未知错误'}`;
}

/**
 * 创建 SubAgent 编排插件（subagent-orchestrator），注册 delegate_task 与 run_parallel_tasks 两个工具。
 */
export function createSubAgentPlugin(
  scheduler: TaskScheduler,
  runner: SubAgentRunner,
): AgentPlugin {
  return {
    name: 'subagent-orchestrator',
    description: '提供 delegate_task（单子任务委派）与 run_parallel_tasks（有界并发多子任务调度）工具',
    register(ctx) {
      ctx.registerTool({
        definition: {
          name: 'delegate_task',
          description:
            '委派一个隔离的子 Agent 执行独立调研、代码审查或实现任务。子 Agent 默认只读，不具备继续委派能力。',
          risk: 'read_only',
          parameters: {
            type: 'object',
            required: ['task'],
            additionalProperties: false,
            properties: {
              task: {
                type: 'string',
                description: '委派给子 Agent 的具体任务说明',
              },
              role: {
                type: 'string',
                enum: ['research', 'reviewer', 'implementer'],
                description: '子 Agent 角色（默认 research）',
              },
              allow_write: {
                type: 'boolean',
                description: '是否允许子 Agent 使用写文件/Shell 工具（默认 false，仅只读）',
              },
              max_steps: {
                type: 'integer',
                minimum: 1,
                maximum: MAX_SUBAGENT_MAX_STEPS,
                description: `子 Agent 最大推理步数（默认 ${DEFAULT_SUBAGENT_MAX_STEPS}，上限 ${MAX_SUBAGENT_MAX_STEPS}）`,
              },
            },
          },
        },
        async execute(args) {
          const parsed = parseTaskObject(args);
          const result = await runner.run(parsed);
          return formatSingleResult(result);
        },
      });

      ctx.registerTool({
        definition: {
          name: 'run_parallel_tasks',
          description:
            '通过有界并发 Worker Pool 并行运行多个隔离的子 Agent 任务，保持输入顺序返回结果并隔离单任务失败。',
          risk: 'read_only',
          parameters: {
            type: 'object',
            required: ['tasks'],
            additionalProperties: false,
            properties: {
              tasks: {
                type: 'array',
                minItems: 1,
                description: '待并发执行的子任务数组',
                items: {
                  type: 'object',
                  required: ['task'],
                  additionalProperties: false,
                  properties: {
                    id: {
                      type: 'string',
                      description: '可选子任务 ID',
                    },
                    task: {
                      type: 'string',
                      description: '子任务说明',
                    },
                    role: {
                      type: 'string',
                      enum: ['research', 'reviewer', 'implementer'],
                      description: '子 Agent 角色（默认 research）',
                    },
                    allow_write: {
                      type: 'boolean',
                      description: '是否允许子 Agent 写入/执行工具（默认 false）',
                    },
                    max_steps: {
                      type: 'integer',
                      minimum: 1,
                      maximum: MAX_SUBAGENT_MAX_STEPS,
                      description: `子 Agent 最大步数（默认 ${DEFAULT_SUBAGENT_MAX_STEPS}，上限 ${MAX_SUBAGENT_MAX_STEPS}）`,
                    },
                  },
                },
              },
              max_concurrency: {
                type: 'integer',
                minimum: 1,
                maximum: MAX_CONCURRENCY_LIMIT,
                description: `最大并发数（默认 ${DEFAULT_MAX_CONCURRENCY}，上限 ${MAX_CONCURRENCY_LIMIT}）`,
              },
            },
          },
        },
        async execute(args) {
          if (!Array.isArray(args.tasks) || args.tasks.length === 0) {
            throw new Error('参数 tasks 必须是非空数组');
          }
          const parsedTasks: SubAgentTask[] = [];
          for (let i = 0; i < args.tasks.length; i++) {
            const rawItem = args.tasks[i];
            if (!isPlainObject(rawItem)) {
              throw new Error(`tasks[${i}] 必须是对象`);
            }
            parsedTasks.push(parseTaskObject(rawItem));
          }
          const rawConcurrency =
            args.max_concurrency !== undefined ? args.max_concurrency : args.maxConcurrency;
          const maxConcurrency = parseOptionalIntArg(rawConcurrency, 'max_concurrency');
          const results = await scheduler.runParallel(parsedTasks, maxConcurrency);
          const succeeded = results.filter((item) => item.success).length;
          const failed = results.length - succeeded;
          const summary = `并发子任务完成：共 ${results.length} 项（成功 ${succeeded}，失败 ${failed}）`;
          return [summary, ...results.map((item) => formatSingleResult(item))].join('\n\n');
        },
      });
    },
  };
}
