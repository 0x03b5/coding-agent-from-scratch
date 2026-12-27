import { opendir } from 'node:fs/promises';

// 相当于 Java 的 Map<String, Object>，用来保存 Anthropic 协议中的消息对象。
export type Item = Record<string, unknown>;
export type Call = { id: string; name: string; args: Item };
export type Reply = { text: string; calls: Call[]; items: Item[] };
// 相当于 Java 的 Function<List<Map<String, Object>>, CompletableFuture<Reply>>。
export type Complete = (messages: readonly Item[]) => Promise<Reply>;

export const MAX_STEPS = 8;

export const system =
  '你是编程助手。查询本机信息时必须调用 command 工具。' +
  '查询运行时版本时传入 command=runtime_version，按工具返回的完整版本回答，不要猜测。';

export const toolDescription =
  'list_files 列出当前目录最多 50 个非隐藏条目；runtime_version 查询 Node.js 版本。';

export const toolSchema = {
  type: 'object',
  required: ['command'],
  additionalProperties: false,
  properties: {
    command: {
      type: 'string',
      enum: ['list_files', 'runtime_version'],
    },
  },
};

// 工具参数来自模型，始终按白名单检查，绝不执行任意 shell 命令。
export async function execute(call: Call): Promise<string> {
  if (call.name !== 'command' || Object.keys(call.args).length !== 1) {
    throw new Error('未知工具或参数无效');
  }
  if (call.args.command === 'runtime_version') {
    return process.versions.node;
  }
  if (call.args.command !== 'list_files') {
    throw new Error('不支持的 command');
  }

  const names: string[] = [];
  const dir = await opendir('.');
  for await (const entry of dir) {
    if (!entry.name.startsWith('.')) {
      names.push(entry.name);
    }
    if (names.length === 50) {
      break;
    }
  }
  if (names.length === 0) {
    return '（空目录）';
  }
  return names.sort().join(', ');
}

// 执行模型请求的全部工具调用，并打包成 Anthropic 协议要求的 tool_result 用户消息。
async function toolResultMessage(calls: readonly Call[]): Promise<Item> {
  const results: Item[] = [];
  for (const call of calls) {
    let text: string;
    let failed = false;
    try {
      text = await execute(call);
    } catch {
      text = '工具执行失败，请检查工具名和参数';
      failed = true;
    }
    results.push({
      type: 'tool_result',
      tool_use_id: call.id,
      content: text,
      is_error: failed,
    });
  }
  return { role: 'user', content: results };
}

/**
 * 第一阶段最小单轮 Agent：每次 send() 都是独立的单轮对话，不保留跨轮历史。
 */
export class Agent {
  // private readonly 相当于 Java 的 private final。
  private readonly complete: Complete;

  constructor(complete: Complete) {
    this.complete = complete;
  }

  async send(question: string): Promise<string> {
    if (!question.trim()) {
      throw new Error('问题不能为空');
    }

    const messages: Item[] = [{ role: 'user', content: question }];
    for (let step = 0; step < MAX_STEPS; step++) {
      // 1. 把当前消息列表发给模型，等待一次完整响应。
      const reply = await this.complete(messages);
      messages.push(...reply.items);

      // 2. 如果模型不再要求调用工具，说明已经得到最终回答，结束循环。
      if (reply.calls.length === 0) {
        if (!reply.text.trim()) {
          throw new Error('模型回复为空');
        }
        return reply.text;
      }

      if (step === MAX_STEPS - 1) {
        break;
      }

      // 3. 本地执行工具，把结果按 tool_use_id 回填到消息列表，继续下一轮循环。
      const resultMessage = await toolResultMessage(reply.calls);
      messages.push(resultMessage);
    }
    throw new Error(`已达到 ${MAX_STEPS} 次模型调用上限`);
  }
}
