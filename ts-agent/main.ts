import { Agent, type Complete, type Item } from './agent.ts';
import { createAnthropicClient } from './client.ts';

// 离线演示用的模拟模型：第 1 次请求调用 command(runtime_version)，收到 tool_result 后给出最终回答。
const demoModel: Complete = async (messages) => {
  const last = messages.at(-1);
  if (last?.role === 'user' && Array.isArray(last.content)) {
    const firstResult = last.content[0] as Item | undefined;
    if (firstResult?.type === 'tool_result') {
      const text = 'Node.js 版本为 ' + String(firstResult.content);
      return {
        text,
        calls: [],
        items: [{ role: 'assistant', content: [{ type: 'text', text }] }],
      };
    }
  }

  const call = { id: 'demo-1', name: 'command', args: { command: 'runtime_version' } };
  return {
    text: '',
    calls: [call],
    items: [
      {
        role: 'assistant',
        content: [{ type: 'tool_use', id: call.id, name: call.name, input: call.args }],
      },
    ],
  };
};

function formatError(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

async function main(args: string[]): Promise<void> {
  if (args.length === 0) {
    const answer = await new Agent(demoModel).send('查询当前 Node.js 版本');
    console.log('离线演示 ·', answer);
    return;
  }

  if (args.includes('--help') || args.includes('-h')) {
    console.log('node main.ts [--local] <问题>');
    return;
  }

  const local = args.includes('--local');
  const words = args.filter((arg) => arg !== '--local');
  if (words.length === 0) {
    throw new Error('请提供要提问的内容，例如：node main.ts --local "查询当前 Node.js 版本"');
  }

  const agent = new Agent(createAnthropicClient(local));
  const answer = await agent.send(words.join(' '));
  console.log(answer);
}

main(process.argv.slice(2)).catch((error: unknown) => {
  console.error(formatError(error));
  process.exitCode = 1;
});
