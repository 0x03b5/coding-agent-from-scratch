import Anthropic from '@anthropic-ai/sdk';
import type { Message, MessageParam, Tool as AnthropicTool } from '@anthropic-ai/sdk/resources/messages';
import OpenAI from 'openai';
import type {
  ChatCompletion,
  ChatCompletionFunctionTool,
  ChatCompletionMessageParam,
} from 'openai/resources/chat/completions';
import type {
  FunctionTool as ResponsesFunctionTool,
  Response as OpenAIResponse,
  ResponseInput,
} from 'openai/resources/responses/responses';
import { system } from './agent.ts';
import type { Call, Complete, Emit, Item, Protocol, Reply, Usage } from './agent.ts';
import { toolDefinitions, type ToolDefinition } from './tools.ts';

export const DEFAULT_TIMEOUT_MS = 120_000;
export const DEFAULT_MAX_RETRIES = 3;
export const DEFAULT_LOCAL_BASE_URL = 'http://127.0.0.1:18354/v1';
export const DEFAULT_LOCAL_MODEL = 'local/qwen4';
export const DEFAULT_LOCAL_API_KEY = 'local';

export const protocols: readonly Protocol[] = ['chat', 'responses', 'anthropic'];

export type ClientConfig = {
  local?: boolean;
  requireTool?: boolean;
  timeoutMs?: number;
  maxRetries?: number;
  baseURL?: string;
  apiKey?: string;
  model?: string;
  systemPrompt?: string;
  extraTools?: readonly ToolDefinition[];
  getTools?: () => readonly ToolDefinition[];
};

export type ResolvedClientConfig = {
  protocol: Protocol;
  local: boolean;
  baseURL?: string;
  apiKey: string;
  model: string;
  timeoutMs: number;
  maxRetries: number;
  requireTool: boolean;
};

function parseJsonObject(raw: string): Item {
  const parsed: unknown = JSON.parse(raw);
  if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error('工具参数必须是 JSON 对象');
  }
  return parsed as Item;
}

function validateCalls(calls: readonly Call[]): void {
  for (const call of calls) {
    const validArgs = call.args !== null && typeof call.args === 'object' && !Array.isArray(call.args);
    if (!call.id || !call.name || !validArgs) {
      throw new Error('工具调用不完整');
    }
  }
}

function makeUsage(inputTokens: number, outputTokens: number, totalTokens?: number): Usage {
  return {
    inputTokens,
    outputTokens,
    totalTokens: totalTokens ?? (inputTokens + outputTokens),
  };
}

// 统一格式化官方 SDK 抛出的 APIError，保留底层 cause 方便调试。
function rethrowApiError(error: unknown): never {
  if (error instanceof OpenAI.APIError) {
    const status = error.status !== undefined ? String(error.status) : 'network';
    const detail = error.type ?? error.code;
    const tag = detail ? `${status}/${detail}` : status;
    throw new Error(`OpenAI API 错误 [${tag}]: ${error.message}`, { cause: error });
  }
  if (error instanceof Anthropic.APIError) {
    const status = error.status !== undefined ? String(error.status) : 'network';
    const tag = error.type ? `${status}/${error.type}` : status;
    const message = error.apiMessage ?? error.message;
    throw new Error(`Anthropic API 错误 [${tag}]: ${message}`, { cause: error });
  }
  if (error instanceof Error) {
    throw error;
  }
  throw new Error(String(error));
}

function shouldForceTool(requireTool: boolean, history: readonly Item[]): boolean {
  const last = history.at(-1);
  // 只约束用户提问后的第一次请求，工具回填之后仍可正常结束。
  return requireTool && last?.role === 'user' && typeof last.content === 'string';
}

export function buildChatTools(
  definitions: readonly ToolDefinition[] = toolDefinitions,
): ChatCompletionFunctionTool[] {
  return definitions.map((tool) => ({
    type: 'function',
    function: {
      name: tool.name,
      description: tool.description,
      parameters: tool.parameters,
    },
  }));
}

export function buildResponsesTools(
  definitions: readonly ToolDefinition[] = toolDefinitions,
): ResponsesFunctionTool[] {
  return definitions.map((tool) => ({
    type: 'function',
    name: tool.name,
    description: tool.description,
    parameters: tool.parameters,
    strict: false,
  }));
}

export function buildAnthropicTools(
  definitions: readonly ToolDefinition[] = toolDefinitions,
): AnthropicTool[] {
  return definitions.map((tool) => ({
    name: tool.name,
    description: tool.description,
    input_schema: tool.parameters as AnthropicTool['input_schema'],
  }));
}

function parseChatCompletion(completion: ChatCompletion, durationMs: number): Reply {
  const choice = completion.choices[0];
  if (!choice) {
    throw new Error('Chat 回复缺少 choices');
  }
  const message = choice.message;
  const text = message.content ?? '';
  const calls: Call[] = [];
  for (const toolCall of message.tool_calls ?? []) {
    if (toolCall.type !== 'function') {
      continue;
    }
    calls.push({
      id: toolCall.id,
      name: toolCall.function.name,
      args: parseJsonObject(toolCall.function.arguments),
    });
  }
  const expectedReason = calls.length > 0 ? 'tool_calls' : 'stop';
  if (choice.finish_reason !== expectedReason) {
    throw new Error('Chat 回复不完整');
  }
  validateCalls(calls);

  const usage = completion.usage
    ? makeUsage(
      completion.usage.prompt_tokens,
      completion.usage.completion_tokens,
      completion.usage.total_tokens,
    )
    : undefined;
  return {
    text,
    calls,
    items: [message as unknown as Item],
    usage,
    durationMs,
  };
}

function parseResponsesResult(response: OpenAIResponse, durationMs: number): Reply {
  if (response.status !== 'completed') {
    throw new Error('Responses 回复不完整');
  }
  let text = '';
  const calls: Call[] = [];
  for (const item of response.output) {
    if (item.type === 'message') {
      for (const part of item.content) {
        if (part.type === 'output_text') {
          text += part.text;
        } else if (part.type === 'refusal') {
          text += part.refusal;
        }
      }
    } else if (item.type === 'function_call') {
      calls.push({
        id: item.call_id,
        name: item.name,
        args: parseJsonObject(item.arguments),
      });
    }
  }
  validateCalls(calls);

  const usage = response.usage
    ? makeUsage(
      response.usage.input_tokens,
      response.usage.output_tokens,
      response.usage.total_tokens,
    )
    : undefined;
  return {
    text,
    calls,
    items: response.output as unknown as Item[],
    usage,
    durationMs,
  };
}

function parseAnthropicMessage(message: Message, durationMs: number): Reply {
  let text = '';
  const calls: Call[] = [];
  for (const block of message.content) {
    if (block.type === 'text') {
      text += block.text;
    } else if (block.type === 'tool_use') {
      calls.push({
        id: block.id,
        name: block.name,
        args: block.input as Item,
      });
    }
  }
  const expectedReason = calls.length > 0 ? 'tool_use' : 'end_turn';
  if (message.stop_reason !== expectedReason) {
    throw new Error('Anthropic 回复不完整');
  }
  validateCalls(calls);

  const usage = makeUsage(message.usage.input_tokens, message.usage.output_tokens);
  return {
    text,
    calls,
    items: [{ role: 'assistant', content: message.content }],
    usage,
    durationMs,
  };
}

async function completeChat(
  openai: OpenAI,
  model: string,
  history: readonly Item[],
  forceTool: boolean,
  definitions: readonly ToolDefinition[],
  systemPrompt: string,
  emit?: Emit,
): Promise<Reply> {
  const startedAt = Date.now();
  const messages = [
    { role: 'system', content: systemPrompt },
    ...history,
  ] as unknown as ChatCompletionMessageParam[];
  const tools = buildChatTools(definitions);
  const toolChoice = forceTool
    ? ({ type: 'function', function: { name: 'runtime_version' } } as const)
    : undefined;

  if (!emit) {
    const completion = await openai.chat.completions.create({
      model,
      messages,
      tools,
      tool_choice: toolChoice,
    });
    return parseChatCompletion(completion, Date.now() - startedAt);
  }

  // 官方 OpenAI SDK 负责 HTTP/SSE 分帧解析，此处只聚合文本、分片工具调用与 usage。
  const stream = await openai.chat.completions.create({
    model,
    messages,
    tools,
    tool_choice: toolChoice,
    stream: true,
    stream_options: { include_usage: true },
  });

  let content = '';
  let reasoningContent = '';
  let finishReason: string | null = null;
  let usage: Usage | undefined;
  const pendingCalls = new Map<number, { id: string; name: string; arguments: string }>();

  for await (const chunk of stream) {
    if (chunk.usage) {
      usage = makeUsage(
        chunk.usage.prompt_tokens,
        chunk.usage.completion_tokens,
        chunk.usage.total_tokens,
      );
    }
    const choice = chunk.choices[0];
    if (!choice) {
      continue;
    }
    if (choice.finish_reason) {
      finishReason = choice.finish_reason;
    }
    const delta = choice.delta as Record<string, unknown>;
    if (typeof delta.content === 'string' && delta.content.length > 0) {
      content += delta.content;
      emit(delta.content);
    }
    if (typeof delta.reasoning_content === 'string' && delta.reasoning_content.length > 0) {
      reasoningContent += delta.reasoning_content;
    }
    for (const fragment of choice.delta.tool_calls ?? []) {
      const index = fragment.index;
      const existing = pendingCalls.get(index) ?? { id: '', name: '', arguments: '' };
      if (fragment.id) {
        existing.id = fragment.id;
      }
      if (fragment.function?.name) {
        existing.name += fragment.function.name;
      }
      if (fragment.function?.arguments) {
        existing.arguments += fragment.function.arguments;
      }
      pendingCalls.set(index, existing);
    }
  }

  const sortedEntries = [...pendingCalls.entries()].sort((a, b) => a[0] - b[0]);
  const calls: Call[] = sortedEntries.map(([, entry]) => ({
    id: entry.id,
    name: entry.name,
    args: parseJsonObject(entry.arguments),
  }));
  const expectedReason = calls.length > 0 ? 'tool_calls' : 'stop';
  if (finishReason !== expectedReason) {
    throw new Error('Chat 回复不完整');
  }
  validateCalls(calls);

  const assistantMessage: Item = { role: 'assistant', content };
  if (reasoningContent.length > 0) {
    assistantMessage.reasoning_content = reasoningContent;
  }
  if (sortedEntries.length > 0) {
    assistantMessage.tool_calls = sortedEntries.map(([, entry]) => ({
      id: entry.id,
      type: 'function',
      function: { name: entry.name, arguments: entry.arguments },
    }));
  }

  return {
    text: content,
    calls,
    items: [assistantMessage],
    usage,
    durationMs: Date.now() - startedAt,
  };
}

async function completeResponses(
  openai: OpenAI,
  model: string,
  history: readonly Item[],
  forceTool: boolean,
  definitions: readonly ToolDefinition[],
  systemPrompt: string,
  emit?: Emit,
): Promise<Reply> {
  const startedAt = Date.now();
  const input = history as unknown as ResponseInput;
  const tools = buildResponsesTools(definitions);
  const toolChoice = forceTool
    ? ({ type: 'function', name: 'runtime_version' } as const)
    : undefined;

  if (!emit) {
    const response = await openai.responses.create({
      model,
      input,
      instructions: systemPrompt,
      store: false,
      include: ['reasoning.encrypted_content'],
      tools,
      tool_choice: toolChoice,
    });
    return parseResponsesResult(response, Date.now() - startedAt);
  }

  const stream = await openai.responses.create({
    model,
    input,
    instructions: systemPrompt,
    store: false,
    include: ['reasoning.encrypted_content'],
    tools,
    tool_choice: toolChoice,
    stream: true,
  });

  let emitted = false;
  for await (const event of stream) {
    switch (event.type) {
      case 'response.output_text.delta':
      case 'response.refusal.delta':
        emit(event.delta);
        emitted = true;
        break;
      case 'response.completed': {
        const reply = parseResponsesResult(event.response, Date.now() - startedAt);
        if (!emitted && reply.text) {
          emit(reply.text);
        }
        return reply;
      }
      case 'response.failed':
      case 'response.incomplete':
        throw new Error(event.type);
      case 'error':
        throw new Error(event.message || 'Responses 流返回错误');
    }
  }
  throw new Error('缺少 response.completed');
}

async function completeAnthropic(
  anthropic: Anthropic,
  model: string,
  history: readonly Item[],
  forceTool: boolean,
  definitions: readonly ToolDefinition[],
  systemPrompt: string,
  emit?: Emit,
): Promise<Reply> {
  const startedAt = Date.now();
  const messages = history as unknown as MessageParam[];
  const tools = buildAnthropicTools(definitions);
  const toolChoice = forceTool ? ({ type: 'tool', name: 'runtime_version' } as const) : undefined;

  if (!emit) {
    const message = await anthropic.messages.create({
      model,
      system: systemPrompt,
      max_tokens: 2048,
      messages,
      tools,
      tool_choice: toolChoice,
    });
    return parseAnthropicMessage(message, Date.now() - startedAt);
  }

  // Anthropic SDK 的 messages.stream 会自动组装内容块，finalMessage() 返回完整 Message。
  const stream = anthropic.messages.stream({
    model,
    system: systemPrompt,
    max_tokens: 2048,
    messages,
    tools,
    tool_choice: toolChoice,
  });
  stream.on('text', (delta) => {
    emit(delta);
  });
  const message = await stream.finalMessage();
  return parseAnthropicMessage(message, Date.now() - startedAt);
}

function nonEmpty(value: string | undefined): string | undefined {
  const trimmed = value?.trim();
  return trimmed ? trimmed : undefined;
}

// Anthropic SDK 会自动拼接 /v1/messages，因此需要去掉末尾的 /v1/messages 或 /v1。
function normalizeAnthropicBaseURL(raw: string): string {
  return raw
    .trim()
    .replace(/\/+$/, '')
    .replace(/\/v1(?:\/messages)?$/, '');
}

// OpenAI SDK 会直接拼接 /chat/completions 或 /responses：
// 去掉多余的末尾路径，若只传了裸主机地址（如 http://127.0.0.1:11434）则自动补齐 /v1。
function normalizeOpenAIBaseURL(raw: string): string {
  const trimmed = raw
    .trim()
    .replace(/\/+$/, '')
    .replace(/\/(?:chat\/completions|responses)$/, '');
  try {
    const url = new URL(trimmed);
    if (url.pathname === '' || url.pathname === '/') {
      return `${trimmed}/v1`;
    }
  } catch {
    // 非标准 URL 保持原样，交给 SDK 在请求阶段统一报错。
  }
  return trimmed;
}

function normalizeBaseURL(protocol: Protocol, raw: string): string {
  return protocol === 'anthropic'
    ? normalizeAnthropicBaseURL(raw)
    : normalizeOpenAIBaseURL(raw);
}

/**
 * 纯配置解析函数：优先级为 CLI/显式参数 > 环境变量 > 默认值。
 * `--local` 模式与云端密钥（OPENAI_API_KEY / ANTHROPIC_API_KEY）严格隔离。
 */
export function resolveClientConfig(
  protocol: Protocol,
  config: ClientConfig = {},
  env: NodeJS.ProcessEnv = process.env,
): ResolvedClientConfig {
  const local = config.local ?? false;
  const requireTool = config.requireTool ?? false;
  const timeoutMs = config.timeoutMs ?? DEFAULT_TIMEOUT_MS;
  const maxRetries = config.maxRetries ?? DEFAULT_MAX_RETRIES;

  if (local) {
    const rawBaseURL =
      nonEmpty(config.baseURL) ??
      nonEmpty(env.LOCAL_BASE_URL) ??
      DEFAULT_LOCAL_BASE_URL;
    const model =
      nonEmpty(config.model) ??
      nonEmpty(env.LOCAL_MODEL) ??
      DEFAULT_LOCAL_MODEL;
    const apiKey =
      nonEmpty(config.apiKey) ??
      nonEmpty(env.LOCAL_API_KEY) ??
      DEFAULT_LOCAL_API_KEY;
    return {
      protocol,
      local,
      baseURL: normalizeBaseURL(protocol, rawBaseURL),
      apiKey,
      model,
      timeoutMs,
      maxRetries,
      requireTool,
    };
  }

  if (protocol === 'anthropic') {
    const model = nonEmpty(config.model) ?? nonEmpty(env.ANTHROPIC_MODEL);
    const apiKey = nonEmpty(config.apiKey) ?? nonEmpty(env.ANTHROPIC_API_KEY);
    if (!model || !apiKey) {
      throw new Error('请设置 ANTHROPIC_MODEL 和 ANTHROPIC_API_KEY');
    }
    const rawBaseURL =
      nonEmpty(config.baseURL) ??
      nonEmpty(env.ANTHROPIC_BASE_URL) ??
      nonEmpty(env.ANTHROPIC_MESSAGES_URL);
    return {
      protocol,
      local,
      baseURL: rawBaseURL ? normalizeAnthropicBaseURL(rawBaseURL) : undefined,
      apiKey,
      model,
      timeoutMs,
      maxRetries,
      requireTool,
    };
  }

  const model = nonEmpty(config.model) ?? nonEmpty(env.OPENAI_MODEL);
  const apiKey = nonEmpty(config.apiKey) ?? nonEmpty(env.OPENAI_API_KEY);
  if (!model || !apiKey) {
    throw new Error('请设置 OPENAI_MODEL 和 OPENAI_API_KEY');
  }
  const rawBaseURL = nonEmpty(config.baseURL) ?? nonEmpty(env.OPENAI_BASE_URL);
  return {
    protocol,
    local,
    baseURL: rawBaseURL ? normalizeOpenAIBaseURL(rawBaseURL) : undefined,
    apiKey,
    model,
    timeoutMs,
    maxRetries,
    requireTool,
  };
}

export function client(protocol: Protocol, config: ClientConfig = {}): Complete {
  const resolved = resolveClientConfig(protocol, config);
  const systemPrompt = config.systemPrompt ?? system;
  // 支持通过插件动态追加自定义工具，并透传至全部三种协议。
  const resolveTools = (): readonly ToolDefinition[] => {
    if (config.getTools) {
      return config.getTools();
    }
    if (config.extraTools && config.extraTools.length > 0) {
      return [...toolDefinitions, ...config.extraTools];
    }
    return toolDefinitions;
  };

  if (resolved.protocol === 'anthropic') {
    const anthropic = new Anthropic({
      apiKey: resolved.apiKey,
      baseURL: resolved.baseURL,
      timeout: resolved.timeoutMs,
      maxRetries: resolved.maxRetries,
    });
    return async (history, emit) => {
      try {
        return await completeAnthropic(
          anthropic,
          resolved.model,
          history,
          shouldForceTool(resolved.requireTool, history),
          resolveTools(),
          systemPrompt,
          emit,
        );
      } catch (error) {
        rethrowApiError(error);
      }
    };
  }

  const openai = new OpenAI({
    apiKey: resolved.apiKey,
    baseURL: resolved.baseURL,
    timeout: resolved.timeoutMs,
    maxRetries: resolved.maxRetries,
  });

  return async (history, emit) => {
    const forceTool = shouldForceTool(resolved.requireTool, history);
    const definitions = resolveTools();
    try {
      if (resolved.protocol === 'chat') {
        return await completeChat(
          openai,
          resolved.model,
          history,
          forceTool,
          definitions,
          systemPrompt,
          emit,
        );
      }
      return await completeResponses(
        openai,
        resolved.model,
        history,
        forceTool,
        definitions,
        systemPrompt,
        emit,
      );
    } catch (error) {
      rethrowApiError(error);
    }
  };
}
