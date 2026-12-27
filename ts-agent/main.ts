import { access, mkdtemp, readFile, realpath, rm, stat, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { createInterface, type Interface } from 'node:readline/promises';
import {
  Agent,
  createJsonlAuditLogger,
  type ApprovalDecision,
  type ApprovalRequest,
  type Approver,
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
import { SessionStore, validateSessionId } from './session.ts';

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

// 离线演示：在临时目录中演练多轮工具与审批、会话落盘、跨实例恢复、上下文压缩，以及用量与 JSONL 审计。
async function runOfflineDemo(): Promise<void> {
  const demoDir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-demo-'));
  const sessionDir = path.join(demoDir, '.agent', 'sessions');
  const auditPath = path.join(demoDir, 'audit.jsonl');
  try {
    await writeFile(path.join(demoDir, 'notes.txt'), 'Stage 4 session & context demo\n', 'utf8');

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
        const summary = '目标：演示工作区工具与审批；已读取 notes.txt 并经审批创建 hello.txt，随后按用户决定跳过 edit_file。';
        return {
          text: summary,
          calls: [],
          items: [{ role: 'assistant', content: summary }],
          usage: { inputTokens: 160, outputTokens: 42, totalTokens: 202 },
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
          items: [{ role: 'assistant', content: '先列出并读取工作区文件' }],
          usage: { inputTokens: 120, outputTokens: 28, totalTokens: 148 },
          durationMs: 15,
        };
      }
      if (step === 2) {
        return {
          text: '',
          calls: [
            { id: 'c3', name: 'write_file', args: { path: 'hello.txt', content: 'Hello Stage 4\n' } },
          ],
          items: [{ role: 'assistant', content: '尝试写入 hello.txt' }],
          usage: { inputTokens: 180, outputTokens: 32, totalTokens: 212 },
          durationMs: 18,
        };
      }
      if (step === 3) {
        const text = '第一轮完成：已自动读取 notes.txt，并经审批写入 hello.txt。';
        return {
          text,
          calls: [],
          items: [{ role: 'assistant', content: text }],
          usage: { inputTokens: 210, outputTokens: 30, totalTokens: 240 },
          durationMs: 12,
        };
      }
      if (step === 4) {
        return {
          text: '',
          calls: [
            {
              id: 'c4',
              name: 'edit_file',
              args: { path: 'hello.txt', old_text: 'Stage 4', new_text: 'Modified' },
            },
          ],
          items: [{ role: 'assistant', content: '尝试编辑 hello.txt' }],
          usage: { inputTokens: 240, outputTokens: 30, totalTokens: 270 },
          durationMs: 14,
        };
      }
      if (step === 5) {
        const denialNote = last?.role === 'tool' ? String(last.content) : '未知结果';
        const text = `第二轮完成：编辑已按要求跳过（${denialNote}）。`;
        return {
          text,
          calls: [],
          items: [{ role: 'assistant', content: text }],
          usage: { inputTokens: 260, outputTokens: 35, totalTokens: 295 },
          durationMs: 12,
        };
      }
      const text = '第三轮完成：当前保留 notes.txt 与 hello.txt，上下文准备就绪。';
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

    console.log('离线演示（临时工作区：' + demoDir + '）');
    const agent = new Agent('chat', demoModel, {
      workspaceRoot: demoDir,
      approver: demoApprover,
      auditLogger,
      sessionStore,
      sessionId: 'demo-session',
      modelName: 'demo-offline',
    });

    console.log('助手[第1轮]> ' + await agent.send('列出目录、读取 notes.txt 并写入 hello.txt'));
    console.log('助手[第2轮]> ' + await agent.send('尝试修改 hello.txt 中的标题'));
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

    const auditContent = await readFile(auditPath, 'utf8');
    const auditLines = auditContent.trim().split('\n');
    console.log(`审计记录> 共 ${auditLines.length} 条（JSONL）`);
  } finally {
    await rm(demoDir, { recursive: true, force: true });
  }
}

async function main(args: string[]): Promise<void> {
  if (args.length === 0) {
    await runOfflineDemo();
    return;
  }
  if (args.includes('--help') || args.includes('-h')) {
    console.log(
      'node main.ts [--local chat|responses|anthropic] [--base-url <url>] [--model <model>] ' +
      '[--workspace <dir>] [--session <id>] [--session-dir <dir>] [--resume] ' +
      '[--max-context-tokens <n>] [--auto-approve] [--timeout <seconds>] [--max-retries <n>] ' +
      '[--audit-log <file>] [--no-stream] [--interactive] [问题]',
    );
    return;
  }

  let stream = true;
  let local = false;
  let interactive = false;
  let autoApprove = false;
  let resume = false;
  let baseURL: string | undefined;
  let model: string | undefined;
  let sessionIdArg: string | undefined;
  let sessionDirArg: string | undefined;
  let maxContextTokens = DEFAULT_MAX_CONTEXT_TOKENS;
  let workspaceArg = '.';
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
    } else if (arg === '--session') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--session 需要提供会话 ID');
      }
      sessionIdArg = validateSessionId(next);
      i++;
    } else if (arg.startsWith('--session=')) {
      const value = arg.slice('--session='.length).trim();
      if (!value) {
        throw new Error('--session 需要提供会话 ID');
      }
      sessionIdArg = validateSessionId(value);
    } else if (arg === '--session-dir') {
      const next = args[i + 1]?.trim();
      if (!next || next.startsWith('--')) {
        throw new Error('--session-dir 需要提供目录路径');
      }
      sessionDirArg = next;
      i++;
    } else if (arg.startsWith('--session-dir=')) {
      const value = arg.slice('--session-dir='.length).trim();
      if (!value) {
        throw new Error('--session-dir 需要提供目录路径');
      }
      sessionDirArg = value;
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
      workspaceArg = next;
      i++;
    } else if (arg.startsWith('--workspace=')) {
      const value = arg.slice('--workspace='.length);
      if (!value) {
        throw new Error('--workspace 需要提供目录路径');
      }
      workspaceArg = value;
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

  const workspaceRoot = await realpath(workspaceArg);
  const workspaceInfo = await stat(workspaceRoot);
  if (!workspaceInfo.isDirectory()) {
    throw new Error('工作区路径不是目录：' + workspaceArg);
  }

  const rawProtocol = local
    ? (words.shift() ?? 'chat')
    : (process.env.AGENT_PROTOCOL ?? 'anthropic');
  if (!isProtocol(rawProtocol)) {
    throw new Error('协议应为 chat、responses 或 anthropic');
  }
  const protocol: Protocol = rawProtocol;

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
    if (autoApprove) {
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

  const sessionDir = sessionDirArg
    ? path.resolve(sessionDirArg)
    : path.join(workspaceRoot, '.agent', 'sessions');
  const sessionStore = new SessionStore(sessionDir);
  const resolvedClient = resolveClientConfig(protocol, {
    local,
    timeoutMs,
    maxRetries,
    baseURL,
    model,
  });

  const agent = new Agent(
    protocol,
    client(protocol, { local, timeoutMs, maxRetries, baseURL, model }),
    {
      workspaceRoot,
      approver,
      auditLogger: auditLogPath ? createJsonlAuditLogger(auditLogPath) : undefined,
      sessionStore,
      sessionId: sessionIdArg,
      modelName: resolvedClient.model,
      maxContextTokens,
    },
  );

  if (resume) {
    if (sessionIdArg) {
      const loaded = await agent.loadSession(sessionIdArg);
      console.log(`已恢复会话：${loaded.sessionId}（${loaded.history.length} 条消息）`);
    } else {
      const latest = await agent.resumeLatest();
      if (latest) {
        console.log(`已恢复最新会话：${latest.sessionId}（${latest.history.length} 条消息）`);
      } else {
        console.log(`未找到历史会话，将创建新会话：${agent.getSessionId()}`);
      }
    }
  } else if (sessionIdArg && await fileExists(sessionStore.getFilePath(sessionIdArg))) {
    const loaded = await agent.loadSession(sessionIdArg);
    console.log(`已加载已有会话：${loaded.sessionId}（${loaded.history.length} 条消息）`);
  }

  async function ask(input: string): Promise<void> {
    process.stdout.write('助手> ');
    const onText: Emit | undefined = stream
      ? (part) => { process.stdout.write(part); }
      : undefined;
    try {
      const text = await agent.send(input, onText);
      if (!stream) {
        process.stdout.write(text);
      }
    } finally {
      console.log();
    }
  }

  try {
    if (words.length > 0) {
      await ask(words.join(' '));
      if (!interactive) {
        return;
      }
    }

    console.log(
      `多轮对话（${protocol}，会话：${agent.getSessionId()}，工作区：${workspaceRoot}），` +
      '/usage 查看用量，/compact 压缩上下文，/save 保存，/load <id> 加载，/sessions 列出会话，/reset 清空，/exit 退出。',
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

main(process.argv.slice(2)).catch((error: unknown) => {
  console.error(formatError(error));
  process.exitCode = 1;
});
