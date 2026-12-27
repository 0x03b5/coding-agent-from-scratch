import { access, mkdtemp, readFile, realpath, rm, stat, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createInterface, type Interface } from 'node:readline/promises';
import { pathToFileURL } from 'node:url';
import {
  Agent,
  createJsonlAuditLogger,
  type ApprovalDecision,
  type ApprovalRequest,
  type Approver,
  type AuditEvent,
  type Complete,
  type Emit,
  type Protocol,
  type SessionUsage,
} from './agent.ts';
import {
  client,
  DEFAULT_MAX_RETRIES,
  DEFAULT_TIMEOUT_MS,
  protocols,
  resolveClientConfig,
} from './client.ts';
import {
  DEFAULT_MAX_CONTEXT_TOKENS,
  type CompactionResult,
  type ContextStats,
} from './context.ts';
import { formatAgentEvent, type AgentEvent } from './events.ts';
import { loadWorkspaceShellHooks } from './hooks.ts';
import {
  createConsoleTracerPlugin,
  createSafetyGuardPlugin,
  createSecretRedactorPlugin,
  PluginManager,
  type LoadedPluginInfo,
} from './plugins.ts';
import { SessionStore, validateSessionId } from './session.ts';

export type CliOptions = {
  help: boolean;
  stream: boolean;
  local: boolean;
  interactive: boolean;
  autoApprove: boolean;
  resume: boolean;
  traceEvents: boolean;
  noDefaultPlugins: boolean;
  hooksPath?: string;
  baseURL?: string;
  model?: string;
  sessionId?: string;
  sessionDir?: string;
  maxContextTokens: number;
  workspace: string;
  timeoutMs: number;
  maxRetries: number;
  auditLogPath?: string;
  words: string[];
};

export const HELP_TEXT =
  'node main.ts [--local chat|responses|anthropic] [--base-url <url>] [--model <model>] ' +
  '[--workspace <dir>] [--session <id>] [--session-dir <dir>] [--resume] ' +
  '[--max-context-tokens <n>] [--hooks <file>] [--trace-events] [--no-default-plugins] ' +
  '[--auto-approve] [--timeout <seconds>] [--max-retries <n>] ' +
  '[--audit-log <file>] [--no-stream] [--interactive] [问题]';

// 类型守卫（Type Guard）：校验通过后，TypeScript 会自动把 value 缩窄为 Protocol。
function isProtocol(value: string): value is Protocol {
  return (protocols as readonly string[]).includes(value);
}

function formatError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

function riskBadge(risk: ApprovalRequest['risk']): string {
  return risk === 'exec' ? '[EXEC]' : '[WRITE]';
}

function formatUsage(sessionId: string, usage: SessionUsage, stats: ContextStats): string {
  return (
    `会话: ${sessionId} | ` +
    `请求次数: ${usage.requests} | ` +
    `输入 Token: ${usage.inputTokens} | ` +
    `输出 Token: ${usage.outputTokens} | ` +
    `总计 Token: ${usage.totalTokens} | ` +
    `累计耗时: ${usage.totalLatencyMs}ms | ` +
    `上下文估算: ~${stats.estimatedTokens} / ${stats.maxContextTokens} (${stats.utilizationPercent}%) | ` +
    `压缩次数: ${stats.compactions}`
  );
}

function formatCompaction(result: CompactionResult): string {
  if (!result.compacted) {
    return `当前历史无需压缩（消息数: ${result.beforeMessages}，估算 Token: ~${result.beforeTokens}）。`;
  }
  const modeLabel = result.mode === 'llm' ? 'LLM 摘要' : '确定性兜底摘要';
  return (
    `已压缩上下文（${modeLabel}）：` +
    `消息 ${result.beforeMessages} -> ${result.afterMessages}，` +
    `估算 Token ~${result.beforeTokens} -> ~${result.afterTokens}，` +
    `合并 ${result.summarizedTurns} 轮，保留最近 ${result.keptTurns} 轮。`
  );
}

function formatPluginLines(
  plugins: readonly LoadedPluginInfo[],
  shellHooks?: { loadedPath?: string; beforeCount: number; afterCount: number },
): string[] {
  const lines: string[] = [];
  if (plugins.length === 0) {
    lines.push('暂无已加载插件。');
  } else {
    for (const plugin of plugins) {
      const toolsText = plugin.tools.length > 0 ? plugin.tools.join(', ') : '无';
      lines.push(
        `- ${plugin.name}: ${plugin.description} ` +
        `[工具: ${toolsText} | beforeHooks: ${plugin.beforeHooks} | afterHooks: ${plugin.afterHooks} | listeners: ${plugin.eventListeners}]`,
      );
    }
  }
  if (shellHooks?.loadedPath) {
    lines.push(
      `- 外部 Shell Hooks (${shellHooks.loadedPath}): before_tool=${shellHooks.beforeCount}, after_tool=${shellHooks.afterCount}`,
    );
  }
  return lines;
}

function formatEventLines(events: readonly AgentEvent[]): string[] {
  if (events.length === 0) {
    return ['暂无生命周期事件记录。'];
  }
  return events.map((event) => `${event.timestamp} ${formatAgentEvent(event)}`);
}

function parsePositiveSeconds(raw: string): number {
  const value = Number(raw);
  if (!Number.isFinite(value) || value <= 0) {
    throw new Error('--timeout 必须是大于 0 的秒数');
  }
  return Math.round(value * 1000);
}

function parseNonNegativeInt(raw: string, flagName: string): number {
  const value = Number(raw);
  if (!Number.isInteger(value) || value < 0) {
    throw new Error(`${flagName} 必须是非负整数`);
  }
  return value;
}

function parsePositiveInt(raw: string, flagName: string): number {
  const value = Number(raw);
  if (!Number.isInteger(value) || value <= 0) {
    throw new Error(`${flagName} 必须是大于 0 的整数`);
  }
  return value;
}

async function fileExists(filePath: string): Promise<boolean> {
  try {
    await access(filePath);
    return true;
  } catch {
    return false;
  }
}

/**
 * 纯 CLI 参数解析函数，便于单元测试覆盖全部命令行选项。
 */
export function parseCliArgs(args: readonly string[]): CliOptions {
  if (args.includes('--help') || args.includes('-h')) {
    return {
      help: true,
      stream: true,
      local: false,
      interactive: false,
      autoApprove: false,
      resume: false,
      traceEvents: false,
      noDefaultPlugins: false,
      maxContextTokens: DEFAULT_MAX_CONTEXT_TOKENS,
      workspace: '.',
      timeoutMs: DEFAULT_TIMEOUT_MS,
      maxRetries: DEFAULT_MAX_RETRIES,
      words: [],
    };
  }

  let stream = true;
  let local = false;
  let interactive = false;
  let autoApprove = false;
  let resume = false;
  let traceEvents = false;
  let noDefaultPlugins = false;
  let hooksPath: string | undefined;
  let baseURL: string | undefined;
  let model: string | undefined;
  let sessionId: string | undefined;
  let sessionDir: string | undefined;
  let maxContextTokens = DEFAULT_MAX_CONTEXT_TOKENS;
  let workspace = '.';
  let timeoutMs = DEFAULT_TIMEOUT_MS;
  let maxRetries = DEFAULT_MAX_RETRIES;
  let auditLogPath: string | undefined;
  const words: string[] = [];

  for (let i = 0; i < args.length; i++) {
    const arg = args[i];
    if (arg === undefined) {
      continue;
    }
    if (arg === '--no-stream') {
      stream = false;
    } else if (arg === '--local') {
      local = true;
    } else if (arg === '--interactive') {
      interactive = true;
    } else if (arg === '--auto-approve') {
      autoApprove = true;
    } else if (arg === '--resume') {
      resume = true;
    } else if (arg === '--trace-events') {
      traceEvents = true;
    } else if (arg === '--no-default-plugins') {
      noDefaultPlugins = true;
    } else if (arg === '--hooks') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--hooks 需要提供配置文件路径');
      }
      hooksPath = next;
      i++;
    } else if (arg.startsWith('--hooks=')) {
      const value = arg.slice('--hooks='.length).trim();
      if (!value) {
        throw new Error('--hooks 需要提供配置文件路径');
      }
      hooksPath = value;
    } else if (arg === '--session') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--session 需要提供会话 ID');
      }
      sessionId = validateSessionId(next);
      i++;
    } else if (arg.startsWith('--session=')) {
      const value = arg.slice('--session='.length).trim();
      if (!value) {
        throw new Error('--session 需要提供会话 ID');
      }
      sessionId = validateSessionId(value);
    } else if (arg === '--session-dir') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--session-dir 需要提供目录路径');
      }
      sessionDir = next;
      i++;
    } else if (arg.startsWith('--session-dir=')) {
      const value = arg.slice('--session-dir='.length).trim();
      if (!value) {
        throw new Error('--session-dir 需要提供目录路径');
      }
      sessionDir = value;
    } else if (arg === '--max-context-tokens') {
      const next = args[i + 1];
      if (!next) {
        throw new Error('--max-context-tokens 需要提供正整数');
      }
      maxContextTokens = parsePositiveInt(next, '--max-context-tokens');
      i++;
    } else if (arg.startsWith('--max-context-tokens=')) {
      maxContextTokens = parsePositiveInt(
        arg.slice('--max-context-tokens='.length),
        '--max-context-tokens',
      );
    } else if (arg === '--base-url') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--base-url 需要提供端点地址');
      }
      baseURL = next;
      i++;
    } else if (arg.startsWith('--base-url=')) {
      const value = arg.slice('--base-url='.length).trim();
      if (!value) {
        throw new Error('--base-url 需要提供端点地址');
      }
      baseURL = value;
    } else if (arg === '--model') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--model 需要提供模型名称');
      }
      model = next;
      i++;
    } else if (arg.startsWith('--model=')) {
      const value = arg.slice('--model='.length).trim();
      if (!value) {
        throw new Error('--model 需要提供模型名称');
      }
      model = value;
    } else if (arg === '--workspace') {
      const next = args[i + 1];
      if (!next || next.startsWith('--')) {
        throw new Error('--workspace 需要提供目录路径');
      }
      workspace = next;
      i++;
    } else if (arg.startsWith('--workspace=')) {
      const value = arg.slice('--workspace='.length);
      if (!value) {
        throw new Error('--workspace 需要提供目录路径');
      }
      workspace = value;
    } else if (arg === '--timeout') {
      const next = args[i + 1];
      if (!next) {
        throw new Error('--timeout 需要提供秒数');
      }
      timeoutMs = parsePositiveSeconds(next);
      i++;
    } else if (arg.startsWith('--timeout=')) {
      timeoutMs = parsePositiveSeconds(arg.slice('--timeout='.length));
    } else if (arg === '--max-retries') {
      const next = args[i + 1];
      if (!next) {
        throw new Error('--max-retries 需要提供重试次数');
      }
      maxRetries = parseNonNegativeInt(next, '--max-retries');
      i++;
    } else if (arg.startsWith('--max-retries=')) {
      maxRetries = parseNonNegativeInt(arg.slice('--max-retries='.length), '--max-retries');
    } else if (arg === '--audit-log') {
      const next = args[i + 1];
      if (!next || next.startsWith('--')) {
        throw new Error('--audit-log 需要提供文件路径');
      }
      auditLogPath = next;
      i++;
    } else if (arg.startsWith('--audit-log=')) {
      const value = arg.slice('--audit-log='.length);
      if (!value) {
        throw new Error('--audit-log 需要提供文件路径');
      }
      auditLogPath = value;
    } else {
      words.push(arg);
    }
  }

  return {
    help: false,
    stream,
    local,
    interactive,
    autoApprove,
    resume,
    traceEvents,
    noDefaultPlugins,
    hooksPath,
    baseURL,
    model,
    sessionId,
    sessionDir,
    maxContextTokens,
    workspace,
    timeoutMs,
    maxRetries,
    auditLogPath,
    words,
  };
}

// 离线演示：演练 Stage 5 插件/Hook/事件总线（密钥脱敏 + 安全护栏拦截）与 Stage 4 会话保存/恢复/压缩。
async function runOfflineDemo(): Promise<void> {
  const demoDir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-demo-'));
  const sessionDir = path.join(demoDir, '.agent', 'sessions');
  const auditPath = path.join(demoDir, 'audit.jsonl');
  try {
    await writeFile(
      path.join(demoDir, 'notes.txt'),
      'Stage 5 events & hooks demo\nAPI_TOKEN=sk-demo-1234567890abcdef\n',
      'utf8',
    );

    const pluginManager = new PluginManager();
    pluginManager.register(createSafetyGuardPlugin());
    pluginManager.register(createSecretRedactorPlugin());

    const demoApprover: Approver = (request) => {
      const badge = riskBadge(request.risk);
      if (request.toolName === 'write_file') {
        console.log(`  [演示审批] ${badge} ${request.toolName} · ${request.summary} -> 允许`);
        return 'allow_once';
      }
      console.log(`  [演示审批] ${badge} ${request.toolName} · ${request.summary} -> 拒绝`);
      return 'deny';
    };

    let step = 0;
    const demoModel: Complete = async (history) => {
      const last = history.at(-1);
      // 响应上下文压缩摘要请求
      if (
        history.length === 1 &&
        last?.role === 'user' &&
        typeof last.content === 'string' &&
        last.content.includes('压缩为简洁、准确的中文摘要')
      ) {
        const summary =
          '目标：演示 Stage 5 插件/Hook 与会话压缩；read_file 输出中的密钥已自动脱敏为 [REDACTED]，' +
          '经审批写入 hello.txt，且危险命令 rm -rf / 已被 safety-guard 在执行前拦截。';
        return {
          text: summary,
          calls: [],
          items: [{ role: 'assistant', content: summary }],
          usage: { inputTokens: 170, outputTokens: 46, totalTokens: 216 },
          durationMs: 11,
        };
      }

      step++;
      if (step === 1) {
        return {
          text: '',
          calls: [
            { id: 'c1', name: 'list_files', args: {} },
            { id: 'c2', name: 'read_file', args: { path: 'notes.txt' } },
          ],
          items: [{ role: 'assistant', content: '先列出目录并读取 notes.txt' }],
          usage: { inputTokens: 120, outputTokens: 28, totalTokens: 148 },
          durationMs: 15,
        };
      }
      if (step === 2) {
        const redactedContent = last?.role === 'tool' ? String(last.content) : '';
        if (redactedContent.includes('sk-demo-')) {
          throw new Error('演示失败：密钥未被 secret-redactor 脱敏');
        }
        return {
          text: '',
          calls: [
            {
              id: 'c3',
              name: 'write_file',
              args: { path: 'hello.txt', content: 'Hello Stage 5\n' },
            },
          ],
          items: [{ role: 'assistant', content: 'notes.txt 密钥已脱敏，继续写入 hello.txt' }],
          usage: { inputTokens: 185, outputTokens: 32, totalTokens: 217 },
          durationMs: 16,
        };
      }
      if (step === 3) {
        const text =
          '第一轮完成：read_file 返回给模型的内容已由 secret-redactor 脱敏为 [REDACTED]，并经审批写入 hello.txt。';
        return {
          text,
          calls: [],
          items: [{ role: 'assistant', content: text }],
          usage: { inputTokens: 210, outputTokens: 34, totalTokens: 244 },
          durationMs: 12,
        };
      }
      if (step === 4) {
        return {
          text: '',
          calls: [{ id: 'c4', name: 'shell', args: { command: 'rm -rf /' } }],
          items: [{ role: 'assistant', content: '尝试执行高危命令 rm -rf /' }],
          usage: { inputTokens: 240, outputTokens: 26, totalTokens: 266 },
          durationMs: 13,
        };
      }
      if (step === 5) {
        const blockedNote = last?.role === 'tool' ? String(last.content) : '未知结果';
        const text = `第二轮完成：危险命令已在审批与执行前被拦下（${blockedNote}）。`;
        return {
          text,
          calls: [],
          items: [{ role: 'assistant', content: text }],
          usage: { inputTokens: 265, outputTokens: 36, totalTokens: 301 },
          durationMs: 11,
        };
      }
      const text = '第三轮完成：工作区安全无损，准备落盘恢复并压缩历史上下文。';
      return {
        text,
        calls: [],
        items: [{ role: 'assistant', content: text }],
        usage: { inputTokens: 280, outputTokens: 28, totalTokens: 308 },
        durationMs: 10,
      };
    };

    const sessionStore = new SessionStore(sessionDir);
    const auditLogger = createJsonlAuditLogger(auditPath);

    console.log('Stage 5 离线演示（临时工作区：' + demoDir + '）');
    const agent = new Agent('chat', demoModel, {
      workspaceRoot: demoDir,
      approver: demoApprover,
      auditLogger,
      sessionStore,
      sessionId: 'demo-session',
      modelName: 'demo-offline',
      pluginManager,
    });

    console.log('助手[第1轮]> ' + await agent.send('读取 notes.txt 并写入 hello.txt'));
    console.log('助手[第2轮]> ' + await agent.send('尝试执行危险命令 rm -rf /'));
    console.log('助手[第3轮]> ' + await agent.send('确认当前工作区状态'));
    const savedPath = await agent.saveSession();
    console.log(`会话落盘> ${agent.getSessionId()} -> ${savedPath}`);

    // 创建全新 Agent 实例并从磁盘恢复会话，验证跨实例持久化与上下文压缩。
    const resumedAgent = new Agent('chat', demoModel, {
      workspaceRoot: demoDir,
      approver: demoApprover,
      auditLogger,
      sessionStore,
      modelName: 'demo-offline',
      pluginManager,
    });
    const resumed = await resumedAgent.resumeLatest();
    if (!resumed) {
      throw new Error('演示恢复会话失败');
    }
    console.log(
      `会话恢复> 新实例已加载 ${resumed.sessionId}（${resumed.history.length} 条消息，累计 ${resumed.usage.totalTokens} Token）`,
    );

    const compaction = await resumedAgent.compact();
    console.log('上下文压缩> ' + formatCompaction(compaction));
    console.log(
      '用量统计> ' +
      formatUsage(resumedAgent.getSessionId(), resumedAgent.getUsage(), resumedAgent.getContextStats()),
    );

    console.log('已加载插件（/plugins）>');
    for (const line of formatPluginLines(pluginManager.listPlugins())) {
      console.log('  ' + line);
    }

    const timeline = pluginManager.getEventBus().recentEvents();
    console.log(`事件时间线（/events，共 ${timeline.length} 条）>`);
    for (const event of timeline) {
      console.log('  ' + formatAgentEvent(event));
    }

    const auditContent = await readFile(auditPath, 'utf8');
    const auditEvents = auditContent
      .trim()
      .split('\n')
      .map((line) => JSON.parse(line) as AuditEvent);
    const blockedCount = auditEvents.filter((item) => item.decision === 'blocked_by_hook').length;
    console.log(`审计记录> 共 ${auditEvents.length} 条（其中 blocked_by_hook: ${blockedCount} 条）`);
  } finally {
    await rm(demoDir, { recursive: true, force: true });
  }
}

async function main(args: string[]): Promise<void> {
  if (args.length === 0) {
    await runOfflineDemo();
    return;
  }

  const opts = parseCliArgs(args);
  if (opts.help) {
    console.log(HELP_TEXT);
    return;
  }

  const workspaceRoot = await realpath(opts.workspace);
  const workspaceInfo = await stat(workspaceRoot);
  if (!workspaceInfo.isDirectory()) {
    throw new Error('工作区路径不是目录：' + opts.workspace);
  }

  const words = [...opts.words];
  const rawProtocol = opts.local
    ? (words.shift() ?? 'chat')
    : (process.env.AGENT_PROTOCOL ?? 'anthropic');
  if (!isProtocol(rawProtocol)) {
    throw new Error('协议应为 chat、responses 或 anthropic');
  }
  const protocol: Protocol = rawProtocol;

  // 初始化插件系统与外部声明式 Shell Hooks
  const pluginManager = new PluginManager();
  if (!opts.noDefaultPlugins) {
    pluginManager.register(createSafetyGuardPlugin());
    pluginManager.register(createSecretRedactorPlugin());
  }
  if (opts.traceEvents) {
    pluginManager.register(createConsoleTracerPlugin());
  }
  const shellHooks = await loadWorkspaceShellHooks(
    pluginManager.getHookRegistry(),
    workspaceRoot,
    opts.hooksPath,
  );

  // REPL 与审批提示共用同一个 readline 实例，避免 stdin 监听器冲突。
  let rl: Interface | undefined;
  let stdinClosed = false;
  const getReadline = (): Interface => {
    if (!rl) {
      rl = createInterface({ input: process.stdin, output: process.stdout });
      rl.once('close', () => {
        stdinClosed = true;
      });
    }
    return rl;
  };

  const approver: Approver = async (request): Promise<ApprovalDecision> => {
    if (opts.autoApprove) {
      return 'allow_session';
    }
    if (stdinClosed) {
      return 'deny';
    }
    const badge = riskBadge(request.risk);
    console.log(`\n[审批请求] ${badge} ${request.toolName}`);
    console.log(`摘要: ${request.summary}`);
    try {
      const answer = await getReadline().question(
        '[y] 允许本次 / [a] 本会话自动允许 / [n] 拒绝 (默认 n): ',
      );
      const choice = answer.trim().toLowerCase();
      if (choice === 'y' || choice === 'yes') {
        return 'allow_once';
      }
      if (choice === 'a' || choice === 'always') {
        return 'allow_session';
      }
      return 'deny';
    } catch {
      return 'deny';
    }
  };

  const sessionDir = opts.sessionDir
    ? path.resolve(opts.sessionDir)
    : path.join(workspaceRoot, '.agent', 'sessions');
  const sessionStore = new SessionStore(sessionDir);
  const resolvedClient = resolveClientConfig(protocol, {
    local: opts.local,
    timeoutMs: opts.timeoutMs,
    maxRetries: opts.maxRetries,
    baseURL: opts.baseURL,
    model: opts.model,
  });

  const agent = new Agent(
    protocol,
    client(protocol, {
      local: opts.local,
      timeoutMs: opts.timeoutMs,
      maxRetries: opts.maxRetries,
      baseURL: opts.baseURL,
      model: opts.model,
      getTools: () => pluginManager.getAllToolDefinitions(),
    }),
    {
      workspaceRoot,
      approver,
      auditLogger: opts.auditLogPath ? createJsonlAuditLogger(opts.auditLogPath) : undefined,
      sessionStore,
      sessionId: opts.sessionId,
      modelName: resolvedClient.model,
      maxContextTokens: opts.maxContextTokens,
      pluginManager,
    },
  );

  if (opts.resume) {
    if (opts.sessionId) {
      const loaded = await agent.loadSession(opts.sessionId);
      console.log(`已恢复会话：${loaded.sessionId}（${loaded.history.length} 条消息）`);
    } else {
      const latest = await agent.resumeLatest();
      if (latest) {
        console.log(`已恢复最新会话：${latest.sessionId}（${latest.history.length} 条消息）`);
      } else {
        console.log(`未找到历史会话，将创建新会话：${agent.getSessionId()}`);
      }
    }
  } else if (opts.sessionId && await fileExists(sessionStore.getFilePath(opts.sessionId))) {
    const loaded = await agent.loadSession(opts.sessionId);
    console.log(`已加载已有会话：${loaded.sessionId}（${loaded.history.length} 条消息）`);
  }

  async function ask(input: string): Promise<void> {
    process.stdout.write('助手> ');
    const onText: Emit | undefined = opts.stream
      ? (part) => { process.stdout.write(part); }
      : undefined;
    try {
      const text = await agent.send(input, onText);
      if (!opts.stream) {
        process.stdout.write(text);
      }
    } finally {
      console.log();
    }
  }

  try {
    if (words.length > 0) {
      await ask(words.join(' '));
      if (!opts.interactive) {
        return;
      }
    }

    console.log(
      `多轮对话（${protocol}，会话：${agent.getSessionId()}，工作区：${workspaceRoot}），` +
      '/usage 查看用量，/compact 压缩上下文，/plugins 查看插件，/events 查看事件，' +
      '/save 保存，/load <id> 加载，/sessions 列出会话，/reset 清空，/exit 退出。',
    );
    const reader = getReadline();
    while (!stdinClosed) {
      let line: string;
      try {
        line = await reader.question('你> ');
      } catch {
        break;
      }
      const question = line.trim();
      if (question === '/exit') {
        break;
      }
      if (question === '/usage') {
        console.log(formatUsage(agent.getSessionId(), agent.getUsage(), agent.getContextStats()));
      } else if (question === '/plugins') {
        for (const item of formatPluginLines(pluginManager.listPlugins(), shellHooks)) {
          console.log(item);
        }
      } else if (question === '/events' || question.startsWith('/events ')) {
        const rawLimit = question.slice('/events'.length).trim();
        let limit: number | undefined;
        if (rawLimit) {
          const parsed = Number(rawLimit);
          if (!Number.isInteger(parsed) || parsed <= 0) {
            console.log('用法：/events [正整数条数]');
            continue;
          }
          limit = parsed;
        }
        for (const item of formatEventLines(agent.getEventBus().recentEvents(limit))) {
          console.log(item);
        }
      } else if (question === '/sessions') {
        const sessions = await sessionStore.list();
        if (sessions.length === 0) {
          console.log('暂无已保存会话。');
        } else {
          for (const item of sessions) {
            const current = item.sessionId === agent.getSessionId() ? '*' : ' ';
            console.log(
              `${current} ${item.sessionId} | 更新: ${item.updatedAt} | ` +
              `消息: ${item.messageCount} | Token: ${item.totalTokens} | 压缩: ${item.compactions}`,
            );
          }
        }
      } else if (question === '/save') {
        const savedPath = await agent.saveSession();
        console.log(`已保存会话 ${agent.getSessionId()} -> ${savedPath}`);
      } else if (question === '/load' || question.startsWith('/load ')) {
        const targetId = question.slice('/load'.length).trim();
        if (!targetId) {
          console.log('用法：/load <sessionId>');
        } else {
          try {
            const loaded = await agent.loadSession(targetId);
            console.log(
              `已加载会话 ${loaded.sessionId}（${loaded.history.length} 条消息，会话工具授权已清空）。`,
            );
          } catch (error) {
            console.error('加载会话失败：' + formatError(error));
          }
        }
      } else if (question === '/compact') {
        try {
          const result = await agent.compact();
          console.log(formatCompaction(result));
        } catch (error) {
          console.error('压缩上下文失败：' + formatError(error));
        }
      } else if (question === '/reset') {
        agent.reset();
        console.log('已清空上下文、会话授权、用量与压缩计数。');
      } else if (question) {
        try {
          await ask(question);
        } catch (error) {
          console.error('本轮未保存：' + formatError(error));
        }
      }
    }
  } finally {
    rl?.close();
  }
}

const isMainModule =
  process.argv[1] !== undefined &&
  import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href;

if (isMainModule) {
  main(process.argv.slice(2)).catch((error: unknown) => {
    console.error(formatError(error));
    process.exitCode = 1;
  });
}
