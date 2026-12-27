import { mkdtemp, readFile, realpath, rm, stat, writeFile } from 'node:fs/promises';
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
import { client, DEFAULT_MAX_RETRIES, DEFAULT_TIMEOUT_MS, protocols } from './client.ts';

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

function formatUsage(usage: SessionUsage): string {
  return (
    `请求次数: ${usage.requests} | ` +
    `输入 Token: ${usage.inputTokens} | ` +
    `输出 Token: ${usage.outputTokens} | ` +
    `总计 Token: ${usage.totalTokens} | ` +
    `累计耗时: ${usage.totalLatencyMs}ms`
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

// 离线演示：在临时目录中演练只读自动放行、审批写入、审批拒绝，以及用量统计与 JSONL 审计日志。
async function runOfflineDemo(): Promise<void> {
  const demoDir = await mkdtemp(path.join(os.tmpdir(), 'ts-agent-demo-'));
  const auditPath = path.join(demoDir, 'audit.jsonl');
  try {
    await writeFile(path.join(demoDir, 'notes.txt'), 'Prod SDK demo\n', 'utf8');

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
            { id: 'c3', name: 'write_file', args: { path: 'hello.txt', content: 'Hello Prod SDK\n' } },
          ],
          items: [{ role: 'assistant', content: '尝试写入 hello.txt' }],
          usage: { inputTokens: 180, outputTokens: 32, totalTokens: 212 },
          durationMs: 18,
        };
      }
      if (step === 3) {
        return {
          text: '',
          calls: [
            {
              id: 'c4',
              name: 'edit_file',
              args: { path: 'hello.txt', old_text: 'Prod SDK', new_text: 'Modified' },
            },
          ],
          items: [{ role: 'assistant', content: '尝试编辑 hello.txt' }],
          usage: { inputTokens: 220, outputTokens: 30, totalTokens: 250 },
          durationMs: 14,
        };
      }
      const last = history.at(-1);
      const denialNote = last?.role === 'tool' ? String(last.content) : '未知结果';
      const text = `已完成演示：自动读取了 notes.txt，经审批写入了 hello.txt；后续编辑已按要求跳过（${denialNote}）。`;
      return {
        text,
        calls: [],
        items: [{ role: 'assistant', content: text }],
        usage: { inputTokens: 260, outputTokens: 45, totalTokens: 305 },
        durationMs: 12,
      };
    };

    console.log('离线演示（临时工作区：' + demoDir + '）');
    const agent = new Agent('chat', demoModel, {
      workspaceRoot: demoDir,
      approver: demoApprover,
      auditLogger: createJsonlAuditLogger(auditPath),
    });
    const answer = await agent.send('演示工作区工具、权限审批与可观测性');
    console.log('助手> ' + answer);
    console.log('用量统计> ' + formatUsage(agent.getUsage()));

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
      '[--workspace <dir>] [--auto-approve] [--timeout <seconds>] [--max-retries <n>] ' +
      '[--audit-log <file>] [--no-stream] [--interactive] [问题]',
    );
    return;
  }

  let stream = true;
  let local = false;
  let interactive = false;
  let autoApprove = false;
  let baseURL: string | undefined;
  let model: string | undefined;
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

  const agent = new Agent(
    protocol,
    client(protocol, { local, timeoutMs, maxRetries, baseURL, model }),
    {
      workspaceRoot,
      approver,
      auditLogger: auditLogPath ? createJsonlAuditLogger(auditLogPath) : undefined,
    },
  );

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
      `多轮对话（${protocol}，工作区：${workspaceRoot}），/usage 查看用量，/reset 清空上下文，/exit 退出。`,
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
        console.log(formatUsage(agent.getUsage()));
      } else if (question === '/reset') {
        agent.reset();
        console.log('已清空上下文、会话授权与用量统计。');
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
