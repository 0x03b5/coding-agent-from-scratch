import { system, toolDescription, toolSchema } from './agent.ts';
import type { Call, Complete, Item, Reply } from './agent.ts';

// 只在 HTTP JSON 响应边界使用动态字段，解析完成后统一转为强类型 Reply。
type Wire = Record<string, any>;

export type AnthropicOverrides = {
  url?: string;
  apiKey?: string;
  model?: string;
};

function parseAnthropicResponse(data: Wire): Reply {
  const blocks = Array.isArray(data.content) ? data.content : [];
  let text = '';
  const calls: Call[] = [];

  for (const block of blocks) {
    if (block.type === 'text' && typeof block.text === 'string') {
      text += block.text;
    } else if (block.type === 'tool_use') {
      calls.push({
        id: block.id,
        name: block.name,
        args: block.input,
      });
    }
  }

  const expectedStopReason = calls.length > 0 ? 'tool_use' : 'end_turn';
  if (data.stop_reason !== expectedStopReason) {
    throw new Error(`Anthropic 回复不完整（stop_reason=${String(data.stop_reason)}）`);
  }

  for (const call of calls) {
    const validArgs = call.args !== null && typeof call.args === 'object' && !Array.isArray(call.args);
    if (!call.id || !call.name || !validArgs) {
      throw new Error('工具调用不完整');
    }
  }

  return {
    text,
    calls,
    items: [{ role: 'assistant', content: blocks }],
  };
}

/**
 * 创建非流式 Anthropic Messages API 客户端（直接使用 Node.js 内置 fetch）。
 * - local=true：连接本机 Splash（http://127.0.0.1:18354/v1/messages，模型 local/qwen4），无需 API Key。
 * - local=false：从环境变量读取 ANTHROPIC_MODEL、ANTHROPIC_API_KEY 与可选的 ANTHROPIC_MESSAGES_URL。
 */
export function createAnthropicClient(
  local: boolean,
  overrides: AnthropicOverrides = {},
): Complete {
  const model = overrides.model ?? (local ? 'local/qwen4' : process.env.ANTHROPIC_MODEL);
  const apiKey = overrides.apiKey ?? (local ? undefined : process.env.ANTHROPIC_API_KEY);
  if (!model || (!local && !apiKey)) {
    throw new Error('请设置 ANTHROPIC_MODEL 和 ANTHROPIC_API_KEY');
  }

  const url = overrides.url
    ?? (local
      ? 'http://127.0.0.1:18354/v1/messages'
      : (process.env.ANTHROPIC_MESSAGES_URL ?? 'https://api.anthropic.com/v1/messages'));

  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    Accept: 'application/json',
    'anthropic-version': '2023-06-01',
  };
  if (apiKey) {
    headers['x-api-key'] = apiKey;
  }

  return async (messages: readonly Item[]): Promise<Reply> => {
    const payload = {
      model,
      system,
      max_tokens: 2048,
      messages,
      tools: [
        {
          name: 'command',
          description: toolDescription,
          input_schema: toolSchema,
        },
      ],
    };

    const response = await fetch(url, {
      method: 'POST',
      redirect: 'error',
      signal: AbortSignal.timeout(120_000),
      headers,
      body: JSON.stringify(payload),
    });

    if (!response.ok) {
      const errorText = await response.text().catch(() => '');
      throw new Error(`HTTP ${response.status}${errorText ? ': ' + errorText.slice(0, 200) : ''}`);
    }

    const data = (await response.json()) as Wire;
    return parseAnthropicResponse(data);
  };
}
