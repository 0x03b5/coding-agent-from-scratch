import { createInterface } from 'node:readline';
import { Readable } from 'node:stream';
import type { ReadableStream as WebReadableStream } from 'node:stream/web';
import { system } from './agent.ts';
import type { Call, Complete, Emit, Item, Protocol, Reply } from './agent.ts';
import { toolDefinitions } from './tools.ts';

// 只在供应商 JSON 边界处理动态字段，离开适配器后统一为 Reply。
type Wire = Record<string, any>;

export const paths: Record<Protocol, string> = {
  chat: 'chat/completions',
  responses: 'responses',
  anthropic: 'messages',
};

export function body(protocol: Protocol, history: readonly Item[], model: string, stream: boolean): Item {
  const base = { model, stream };
  switch (protocol) {
    case 'chat':
      return {
        ...base,
        messages: [{ role: 'system', content: system }, ...history],
        tools: toolDefinitions.map((tool) => ({
          type: 'function',
          function: {
            name: tool.name,
            description: tool.description,
            parameters: tool.parameters,
          },
        })),
      };
    case 'responses':
      return {
        ...base,
        input: history,
        instructions: system,
        store: false,
        include: ['reasoning.encrypted_content'],
        tools: toolDefinitions.map((tool) => ({
          type: 'function',
          name: tool.name,
          description: tool.description,
          parameters: tool.parameters,
        })),
      };
    case 'anthropic':
      return {
        ...base,
        system,
        messages: history,
        max_tokens: 2048,
        tools: toolDefinitions.map((tool) => ({
          name: tool.name,
          description: tool.description,
          input_schema: tool.parameters,
        })),
      };
  }
}

function toolChoice(protocol: Protocol): Item {
  switch (protocol) {
    case 'chat':
      return { type: 'function', function: { name: 'runtime_version' } };
    case 'responses':
      return { type: 'function', name: 'runtime_version' };
    case 'anthropic':
      return { type: 'tool', name: 'runtime_version' };
  }
}

export function parse(protocol: Protocol, data: Wire): Reply {
  let text = '';
  let items: Item[];
  const calls: Call[] = [];

  switch (protocol) {
    case 'chat': {
      const choice = data.choices[0];
      const message = choice.message;
      items = [message];
      text = message.content ?? '';
      for (const call of message.tool_calls ?? []) {
        calls.push({
          id: call.id,
          name: call.function.name,
          args: JSON.parse(call.function.arguments),
        });
      }
      const expectedReason = calls.length > 0 ? 'tool_calls' : 'stop';
      if (choice.finish_reason !== expectedReason) {
        throw new Error('Chat 回复不完整');
      }
      break;
    }
    case 'responses': {
      if (data.status !== 'completed') {
        throw new Error('Responses 回复不完整');
      }
      items = data.output;
      for (const item of data.output) {
        if (item.type === 'message') {
          for (const part of item.content) {
            text += part.text ?? part.refusal ?? '';
          }
        } else if (item.type === 'function_call') {
          calls.push({
            id: item.call_id,
            name: item.name,
            args: JSON.parse(item.arguments),
          });
        }
      }
      break;
    }
    case 'anthropic': {
      items = [{ role: 'assistant', content: data.content }];
      for (const part of data.content) {
        if (part.type === 'text') {
          text += part.text;
        }
        if (part.type === 'tool_use') {
          calls.push({ id: part.id, name: part.name, args: part.input });
        }
      }
      const expectedReason = calls.length > 0 ? 'tool_use' : 'end_turn';
      if (data.stop_reason !== expectedReason) {
        throw new Error('Anthropic 回复不完整');
      }
      break;
    }
  }

  for (const call of calls) {
    const validArgs = call.args !== null && typeof call.args === 'object' && !Array.isArray(call.args);
    if (!call.id || !call.name || !validArgs) {
      throw new Error('工具调用不完整');
    }
  }
  return { text, calls, items };
}

// 逐行解码 UTF-8。SSE 的空行才表示一条事件结束，不能以 TCP 分包为准。
async function* events(source: Readable): AsyncGenerator<Wire> {
  const lines = createInterface({ input: source, crlfDelay: Infinity });
  let data: string[] = [];
  try {
    for await (const line of lines) {
      if (line.startsWith('data:')) {
        data.push(line.slice(5).trimStart());
        continue;
      }
      // 还没读到空行，或者当前事件没有 data 字段，继续读取下一行。
      if (line !== '' || data.length === 0) {
        continue;
      }
      const payload = data.join('\n');
      data = [];
      if (payload === '[DONE]') {
        return;
      }
      const event = JSON.parse(payload);
      if (event.error || event.type === 'error') {
        throw new Error('模型流返回错误');
      }
      yield event;
    }
    throw new Error('流在完成事件前断开');
  } finally {
    lines.close();
    source.destroy();
  }
}

async function chatStream(stream: AsyncIterable<Wire>, emit: Emit): Promise<Reply> {
  const pending = new Map<number, Wire>();
  const message: Wire = { role: 'assistant', content: '' };
  let finishReason: string | undefined;

  for await (const event of stream) {
    const choice = event.choices?.[0];
    if (!choice) {
      continue;
    }
    finishReason = choice.finish_reason ?? finishReason;
    const delta = choice.delta ?? {};
    if (delta.content) {
      message.content += delta.content;
      emit(delta.content);
    }
    if (delta.reasoning_content) {
      message.reasoning_content = (message.reasoning_content ?? '') + delta.reasoning_content;
    }
    // 一个工具调用可能拆成多个片段，先按 index 分组拼接，最后统一解析 JSON。
    for (const fragment of delta.tool_calls ?? []) {
      const index = fragment.index ?? 0;
      const call = pending.get(index) ?? { type: 'function', function: { name: '', arguments: '' } };
      if (fragment.id) {
        call.id = fragment.id;
      }
      call.function.name += fragment.function?.name ?? '';
      call.function.arguments += fragment.function?.arguments ?? '';
      pending.set(index, call);
    }
  }

  if (pending.size > 0) {
    const sortedEntries = [...pending.entries()].sort((a, b) => a[0] - b[0]);
    message.tool_calls = sortedEntries.map((entry) => entry[1]);
  }
  return parse('chat', { choices: [{ message, finish_reason: finishReason }] });
}

async function responsesStream(stream: AsyncIterable<Wire>, emit: Emit): Promise<Reply> {
  let emitted = false;
  for await (const event of stream) {
    switch (event.type) {
      case 'response.output_text.delta':
      case 'response.refusal.delta':
        emit(event.delta);
        emitted = true;
        break;
      case 'response.completed': {
        // 完成事件已包含完整工具参数，不需要再拼接增量。
        const reply = parse('responses', event.response);
        if (!emitted && reply.text) {
          emit(reply.text);
        }
        return reply;
      }
      case 'response.failed':
      case 'response.cancelled':
      case 'response.incomplete':
        throw new Error(String(event.type));
    }
  }
  throw new Error('缺少 response.completed');
}

async function anthropicStream(stream: AsyncIterable<Wire>, emit: Emit): Promise<Reply> {
  const content: Item[] = [];
  let block: Wire | undefined;
  let stopReason: string | undefined;

  for await (const event of stream) {
    if (typeof event.type === 'string' && event.type.startsWith('content_block_') && event.index !== content.length) {
      throw new Error('内容块顺序错误');
    }
    switch (event.type) {
      case 'content_block_start':
        if (block) {
          throw new Error('上一内容块未结束');
        }
        block = event.content_block;
        if (block?.text) {
          emit(block.text);
        }
        break;
      case 'content_block_delta': {
        if (!block) {
          throw new Error('缺少内容块');
        }
        const delta = event.delta;
        for (const key of ['text', 'partial_json', 'thinking', 'signature']) {
          if (delta[key]) {
            block[key] = (block[key] ?? '') + delta[key];
          }
        }
        if (delta.text) {
          emit(delta.text);
        }
        break;
      }
      case 'content_block_stop':
        if (!block) {
          throw new Error('缺少内容块');
        }
        if (block.partial_json) {
          block.input = JSON.parse(block.partial_json);
        }
        delete block.partial_json;
        content.push(block);
        block = undefined;
        break;
      case 'message_delta':
        stopReason = event.delta.stop_reason;
        break;
      case 'message_stop':
        if (block) {
          throw new Error('内容块未结束');
        }
        return parse('anthropic', { content, stop_reason: stopReason });
    }
  }
  throw new Error('缺少 message_stop');
}

export function readStream(protocol: Protocol, source: Readable, emit: Emit): Promise<Reply> {
  const stream = events(source);
  switch (protocol) {
    case 'chat':
      return chatStream(stream, emit);
    case 'responses':
      return responsesStream(stream, emit);
    case 'anthropic':
      return anthropicStream(stream, emit);
  }
}

export function client(protocol: Protocol, local: boolean, requireTool = false): Complete {
  const anthropic = protocol === 'anthropic';
  const prefix = anthropic ? 'ANTHROPIC' : 'OPENAI';
  const model = local ? 'local/qwen4' : process.env[prefix + '_MODEL'];
  const key = local ? undefined : process.env[prefix + '_API_KEY'];
  if (!model || (!local && !key)) {
    throw new Error('请设置 ' + prefix + '_MODEL 和 ' + prefix + '_API_KEY');
  }

  const base = (process.env.OPENAI_BASE_URL ?? 'https://api.openai.com/v1').replace(/\/+$/, '');
  let url = base + '/' + paths[protocol];
  if (local) {
    url = 'http://127.0.0.1:18354/v1/' + paths[protocol];
  } else if (anthropic) {
    url = process.env.ANTHROPIC_MESSAGES_URL ?? 'https://api.anthropic.com/v1/messages';
  }

  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  if (anthropic) {
    headers['anthropic-version'] = '2023-06-01';
  }
  if (key) {
    headers[anthropic ? 'x-api-key' : 'Authorization'] = anthropic ? key : 'Bearer ' + key;
  }

  return async (history, emit) => {
    const payload = body(protocol, history, model, emit !== undefined);
    const last = history.at(-1);
    // 只约束用户提问后的第一次请求，工具回填之后仍可正常结束。
    if (requireTool && last?.role === 'user' && typeof last.content === 'string') {
      payload.tool_choice = toolChoice(protocol);
    }

    const response = await fetch(url, {
      method: 'POST',
      redirect: 'error',
      signal: AbortSignal.timeout(300_000),
      headers: { ...headers, Accept: emit ? 'text/event-stream' : 'application/json' },
      body: JSON.stringify(payload),
    });
    if (!response.ok || !response.body) {
      await response.body?.cancel();
      throw new Error('HTTP ' + response.status);
    }
    if (emit) {
      const nodeStream = Readable.fromWeb(response.body as WebReadableStream);
      return readStream(protocol, nodeStream, emit);
    }
    const data = (await response.json()) as Wire;
    return parse(protocol, data);
  };
}
