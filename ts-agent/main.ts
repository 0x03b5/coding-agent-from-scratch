import { createInterface } from 'node:readline';
import { Agent, type Complete, type Emit, type Protocol } from './agent.ts';
import { client, paths } from './client.ts';

// 离线演示用的模拟模型：第 1 次要求调用工具，收到工具结果后再拼出最终回答。
const demo: Complete = async (history) => {
  const last = history.at(-1);
  if (last?.role === 'tool') {
    const text = 'Node.js 版本为 ' + String(last.content);
    return { text, calls: [], items: [{ role: 'assistant', content: text }] };
  }
  const call = { id: 'demo', name: 'command', args: { command: 'runtime_version' } };
  return { text: '', calls: [call], items: [{ role: 'assistant', content: '查询版本' }] };
};

// 类型守卫（Type Guard）：校验通过后，TypeScript 会自动把 value 缩窄为 Protocol。
function isProtocol(value: string): value is Protocol {
  return Object.hasOwn(paths, value);
}

function formatError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

async function main(args: string[]): Promise<void> {
  if (args.length === 0) {
    const answer = await new Agent('chat', demo).send('查询版本');
    console.log('离线演示 ·', answer);
    return;
  }
  if (args.includes('--help') || args.includes('-h')) {
    console.log('node main.ts [--local chat|responses|anthropic] [--no-stream] [--interactive] [问题]');
    return;
  }

  const stream = !args.includes('--no-stream');
  const local = args.includes('--local');
  const interactive = args.includes('--interactive');
  const flags = new Set(['--no-stream', '--interactive', '--local']);
  const words = args.filter((arg) => !flags.has(arg));

  const rawProtocol = local
    ? (words.shift() ?? 'chat')
    : (process.env.AGENT_PROTOCOL ?? 'anthropic');
  if (!isProtocol(rawProtocol)) {
    throw new Error('协议应为 chat、responses 或 anthropic');
  }
  const protocol: Protocol = rawProtocol;
  const agent = new Agent(protocol, client(protocol, local));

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

  if (words.length > 0) {
    await ask(words.join(' '));
    if (!interactive) {
      return;
    }
  }

  console.log('多轮对话（' + protocol + '），/reset 清空上下文，/exit 退出。');
  const input = createInterface({ input: process.stdin, crlfDelay: Infinity });
  process.stdout.write('你> ');
  for await (const line of input) {
    const question = line.trim();
    if (question === '/exit') {
      break;
    }
    if (question === '/reset') {
      agent.reset();
      console.log('已清空上下文。');
    } else if (question) {
      try {
        await ask(question);
      } catch (error) {
        console.error('本轮未保存：' + formatError(error));
      }
    }
    process.stdout.write('你> ');
  }
}

main(process.argv.slice(2)).catch((error: unknown) => {
  console.error(formatError(error));
  process.exitCode = 1;
});
