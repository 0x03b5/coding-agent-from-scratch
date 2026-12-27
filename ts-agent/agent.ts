import { opendir } from 'node:fs/promises';

export type Protocol = 'chat' | 'responses' | 'anthropic';
// 相当于 Java 的 Map<String, Object>，用来保存各协议原始消息对象。
export type Item = Record<string, unknown>;
export type Call = { id: string; name: string; args: Item };
export type Reply = { text: string; calls: Call[]; items: Item[] };
// Emit 相当于 Java 的 Consumer<String>；Complete 异步返回 Promise<Reply>。
export type Emit = (text: string) => void;
export type Complete = (history: readonly Item[], emit?: Emit) => Promise<Reply>;

const MAX_STEPS = 8;

export const system = '你是编程助手。查询本机信息时必须调用 command 工具。查询运行时版本时传入 command=runtime_version，按工具返回的完整版本回答，不要猜测。';
export const description = 'list_files 列出当前目录最多 50 个非隐藏条目；runtime_version 查询 Node.js 版本。';
export const schema = {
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

// 工具参数来自模型，始终按白名单检查，不执行 shell 字符串。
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

async function toolResults(protocol: Protocol, calls: Call[]): Promise<Item[]> {
  const items: Item[] = [];
  for (const call of calls) {
    let text: string;
    let failed = false;
    try {
      text = await execute(call);
    } catch {
      text = '工具执行失败，请检查工具名和参数';
      failed = true;
    }

    switch (protocol) {
      case 'chat':
        items.push({ role: 'tool', tool_call_id: call.id, content: text });
        break;
      case 'responses':
        items.push({ type: 'function_call_output', call_id: call.id, output: text });
        break;
      case 'anthropic':
        items.push({ type: 'tool_result', tool_use_id: call.id, content: text, is_error: failed });
        break;
    }
  }
  if (protocol === 'anthropic') {
    return [{ role: 'user', content: items }];
  }
  return items;
}

/** 一个实例对应一段串行会话。每轮成功后才提交历史。 */
export class Agent {
  // private readonly 相当于 Java 的 private final。
  private readonly protocol: Protocol;
  private readonly complete: Complete;
  private history: Item[] = [];

  constructor(protocol: Protocol, complete: Complete) {
    this.protocol = protocol;
    this.complete = complete;
  }

  reset(): void {
    this.history = [];
  }

  async send(question: string, emit?: Emit): Promise<string> {
    if (!question.trim()) {
      throw new Error('问题不能为空');
    }
    // ... 将已有消息复制到新数组中，避免失败时污染已提交历史。
    const pending: Item[] = [...this.history, { role: 'user', content: question }];
    for (let step = 0; step < MAX_STEPS; step++) {
      // await 等待本次模型调用完成；等待期间通过 emit 实时接收流式文字。
      const reply = await this.complete(pending, emit);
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

      const results = await toolResults(this.protocol, reply.calls);
      pending.push(...results);
    }
    throw new Error('已达到 8 次模型调用上限');
  }
}
