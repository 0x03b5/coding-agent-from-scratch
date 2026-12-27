import type { Complete, Item, Usage } from './agent.ts';

export const DEFAULT_MAX_CONTEXT_TOKENS = 32_000;
export const DEFAULT_COMPACT_RATIO = 0.75;
export const DEFAULT_KEEP_RECENT_TURNS = 2;

export const COMPACTION_SUMMARY_PREFIX = '[历史对话压缩摘要]\n';
export const COMPACTION_ACK_TEXT = '已了解上述历史摘要，请继续。';

const ITEM_OVERHEAD_TOKENS = 4;
const BYTES_PER_TOKEN = 4;
const MAX_TRANSCRIPT_SNIPPET_CHARS = 600;
const MAX_FALLBACK_SNIPPET_CHARS = 180;
const MAX_FALLBACK_LINES = 24;

export type CompactionMode = 'llm' | 'fallback' | 'skipped';

export type CompactionResult = {
  compacted: boolean;
  mode: CompactionMode;
  beforeMessages: number;
  afterMessages: number;
  beforeTokens: number;
  afterTokens: number;
  summarizedTurns: number;
  keptTurns: number;
};

export type ContextStats = {
  estimatedTokens: number;
  maxContextTokens: number;
  utilizationPercent: number;
  compactions: number;
  messageCount: number;
};

export type CompactHistoryOutput = {
  history: Item[];
  result: CompactionResult;
  usage?: Usage;
  durationMs?: number;
};

/**
 * 确定性、零依赖的上下文 Token 估算器：
 * 每条消息按固定结构开销 + UTF-8 字节数启发式估算，兼容中英文及三种协议原始消息。
 */
export function estimateTokens(history: readonly Item[]): number {
  let total = 0;
  for (const item of history) {
    const bytes = Buffer.byteLength(JSON.stringify(item), 'utf8');
    total += ITEM_OVERHEAD_TOKENS + Math.ceil(bytes / BYTES_PER_TOKEN);
  }
  return total;
}

/**
 * 只有真正的用户文本消息（role === 'user' 且 content 为字符串）才标志新回合开始。
 * Anthropic 的 tool_result 消息虽然 role === 'user'，但其 content 是数组，不会被误切分。
 */
export function isTurnStart(item: Item): boolean {
  return item.role === 'user' && typeof item.content === 'string';
}

/**
 * 按回合边界分组，确保任何协议下的 tool_call / function_call / tool_use
 * 都与对应的工具结果及助手最终回复留在同一个原子回合内，绝不被拆开。
 */
export function groupTurns(history: readonly Item[]): Item[][] {
  const turns: Item[][] = [];
  let current: Item[] = [];

  for (const item of history) {
    if (isTurnStart(item)) {
      if (current.length > 0) {
        turns.push(current);
      }
      current = [item];
    } else {
      current.push(item);
    }
  }
  if (current.length > 0) {
    turns.push(current);
  }
  return turns;
}

function isSummaryTurn(turn: readonly Item[]): boolean {
  const first = turn[0];
  return (
    turn.length === 2 &&
    first?.role === 'user' &&
    typeof first.content === 'string' &&
    first.content.startsWith(COMPACTION_SUMMARY_PREFIX) &&
    turn[1]?.role === 'assistant'
  );
}

function clipText(raw: string, maxChars: number): string {
  const normalized = raw.replace(/\s+/g, ' ').trim();
  if (normalized.length <= maxChars) {
    return normalized;
  }
  return normalized.slice(0, maxChars) + '…';
}

function extractItemLines(item: Item, maxChars: number): string[] {
  const lines: string[] = [];

  // 1. 真正的用户文本消息或历史压缩摘要
  if (item.role === 'user' && typeof item.content === 'string') {
    if (item.content.startsWith(COMPACTION_SUMMARY_PREFIX)) {
      const body = item.content.slice(COMPACTION_SUMMARY_PREFIX.length).trim();
      if (body) {
        lines.push('既有摘要: ' + clipText(body, maxChars));
      }
    } else if (item.content.trim()) {
      lines.push('用户: ' + clipText(item.content, maxChars));
    }
    return lines;
  }

  // 2. Anthropic 用户侧 tool_result 数组
  if (item.role === 'user' && Array.isArray(item.content)) {
    for (const block of item.content) {
      if (block && typeof block === 'object') {
        const entry = block as Item;
        if (entry.type === 'tool_result') {
          const text = typeof entry.content === 'string' ? entry.content : JSON.stringify(entry.content ?? '');
          lines.push('工具结果: ' + clipText(text, maxChars));
        }
      }
    }
    return lines;
  }

  // 3. Chat 工具结果
  if (item.role === 'tool') {
    const text = typeof item.content === 'string' ? item.content : JSON.stringify(item.content ?? '');
    lines.push('工具结果: ' + clipText(text, maxChars));
    return lines;
  }

  // 4. Responses 工具调用与工具结果
  if (item.type === 'function_call') {
    const name = typeof item.name === 'string' ? item.name : 'unknown';
    const args = typeof item.arguments === 'string' ? item.arguments : JSON.stringify(item.arguments ?? {});
    lines.push(`工具调用: ${name}(${clipText(args, maxChars)})`);
    return lines;
  }
  if (item.type === 'function_call_output') {
    const output = typeof item.output === 'string' ? item.output : JSON.stringify(item.output ?? '');
    lines.push('工具结果: ' + clipText(output, maxChars));
    return lines;
  }

  // 5. Responses assistant message
  if (item.type === 'message' && Array.isArray(item.content)) {
    const parts: string[] = [];
    for (const part of item.content) {
      if (part && typeof part === 'object') {
        const entry = part as Item;
        if (entry.type === 'output_text' && typeof entry.text === 'string') {
          parts.push(entry.text);
        } else if (entry.type === 'refusal' && typeof entry.refusal === 'string') {
          parts.push(entry.refusal);
        }
      }
    }
    if (parts.length > 0) {
      lines.push('助手: ' + clipText(parts.join(''), maxChars));
    }
    return lines;
  }

  // 6. Chat 与 Anthropic 的 assistant 消息
  if (item.role === 'assistant') {
    if (typeof item.content === 'string' && item.content.trim()) {
      if (item.content.trim() !== COMPACTION_ACK_TEXT) {
        lines.push('助手: ' + clipText(item.content, maxChars));
      }
    } else if (Array.isArray(item.content)) {
      for (const block of item.content) {
        if (block && typeof block === 'object') {
          const entry = block as Item;
          if (entry.type === 'text' && typeof entry.text === 'string' && entry.text.trim()) {
            lines.push('助手: ' + clipText(entry.text, maxChars));
          } else if (entry.type === 'tool_use') {
            const name = typeof entry.name === 'string' ? entry.name : 'unknown';
            const input = JSON.stringify(entry.input ?? {});
            lines.push(`工具调用: ${name}(${clipText(input, maxChars)})`);
          }
        }
      }
    }
    if (Array.isArray(item.tool_calls)) {
      for (const rawCall of item.tool_calls) {
        if (rawCall && typeof rawCall === 'object') {
          const call = rawCall as Item;
          const fn = call.function as Item | undefined;
          const name = typeof fn?.name === 'string' ? fn.name : 'unknown';
          const args = typeof fn?.arguments === 'string' ? fn.arguments : '{}';
          lines.push(`工具调用: ${name}(${clipText(args, maxChars)})`);
        }
      }
    }
    return lines;
  }

  return lines;
}

/**
 * 确定性抽取式兜底摘要：当模型摘要失败、返回空文本或误触发工具调用时自动生效。
 * 保证压缩绝不会导致会话崩溃，并保留历史问题、工具动作与关键回复。
 */
export function buildFallbackSummary(turns: readonly Item[][]): string {
  const collected: string[] = [];
  for (let i = 0; i < turns.length; i++) {
    const turn = turns[i] ?? [];
    for (const item of turn) {
      for (const line of extractItemLines(item, MAX_FALLBACK_SNIPPET_CHARS)) {
        collected.push(`- ${line}`);
      }
    }
  }
  if (collected.length === 0) {
    return `共压缩 ${turns.length} 轮历史对话。`;
  }
  if (collected.length > MAX_FALLBACK_LINES) {
    const kept = collected.slice(0, MAX_FALLBACK_LINES);
    kept.push(`- ...（另有 ${collected.length - MAX_FALLBACK_LINES} 条历史记录已省略）`);
    return kept.join('\n');
  }
  return collected.join('\n');
}

function buildCompactionPrompt(turns: readonly Item[][]): string {
  const sections: string[] = [];
  for (let i = 0; i < turns.length; i++) {
    const turn = turns[i] ?? [];
    const lines = turn.flatMap((item) => extractItemLines(item, MAX_TRANSCRIPT_SNIPPET_CHARS));
    if (lines.length > 0) {
      sections.push(`### 第 ${i + 1} 轮\n` + lines.join('\n'));
    }
  }
  return (
    '请将以下较早的历史对话压缩为简洁、准确的中文摘要，用于后续继续对话。\n' +
    '请保留：1) 核心目标与约束；2) 已确认的结论与决策；3) 读取/修改过的文件与重要工具结果；4) 未完成或待跟进事项。\n' +
    '重要：不要调用任何工具，直接输出纯文本摘要。\n\n' +
    sections.join('\n\n')
  );
}

/**
 * 压缩历史消息：完整保留最近 keepRecentTurns 个原子回合，将更早的回合压缩为
 * 一对兼容所有三种协议的 user/assistant 摘要消息。
 */
export async function compactHistory(
  history: readonly Item[],
  complete: Complete,
  options: { keepRecentTurns?: number } = {},
): Promise<CompactHistoryOutput> {
  const keepRecentTurns = options.keepRecentTurns ?? DEFAULT_KEEP_RECENT_TURNS;
  const beforeMessages = history.length;
  const beforeTokens = estimateTokens(history);
  const turns = groupTurns(history);

  if (turns.length <= keepRecentTurns) {
    return {
      history: [...history],
      result: {
        compacted: false,
        mode: 'skipped',
        beforeMessages,
        afterMessages: beforeMessages,
        beforeTokens,
        afterTokens: beforeTokens,
        summarizedTurns: 0,
        keptTurns: turns.length,
      },
    };
  }

  const splitIndex = turns.length - keepRecentTurns;
  const olderTurns = turns.slice(0, splitIndex);
  const recentTurns = turns.slice(splitIndex);

  // 如果较早部分本身已经只是上一轮生成的单条摘要回合，避免重复无意义压缩。
  if (olderTurns.length === 1 && olderTurns[0] && isSummaryTurn(olderTurns[0])) {
    return {
      history: [...history],
      result: {
        compacted: false,
        mode: 'skipped',
        beforeMessages,
        afterMessages: beforeMessages,
        beforeTokens,
        afterTokens: beforeTokens,
        summarizedTurns: 0,
        keptTurns: recentTurns.length,
      },
    };
  }

  let mode: CompactionMode = 'fallback';
  let summaryText = '';
  let usage: Usage | undefined;
  let durationMs: number | undefined;

  const promptHistory: Item[] = [{ role: 'user', content: buildCompactionPrompt(olderTurns) }];
  const startedAt = Date.now();
  try {
    const reply = await complete(promptHistory, undefined);
    const trimmed = reply.text.trim();
    if (reply.calls.length === 0 && trimmed.length > 0) {
      summaryText = trimmed;
      mode = 'llm';
      usage = reply.usage;
      durationMs = reply.durationMs ?? (Date.now() - startedAt);
    }
  } catch {
    // 静默降级到确定性抽取式摘要，确保压缩永不中断会话。
  }

  if (!summaryText) {
    summaryText = buildFallbackSummary(olderTurns);
    mode = 'fallback';
  }

  const summaryPair: Item[] = [
    { role: 'user', content: COMPACTION_SUMMARY_PREFIX + summaryText },
    { role: 'assistant', content: COMPACTION_ACK_TEXT },
  ];
  const compactedHistory: Item[] = [...summaryPair, ...recentTurns.flat()];
  const afterTokens = estimateTokens(compactedHistory);

  return {
    history: compactedHistory,
    result: {
      compacted: true,
      mode,
      beforeMessages,
      afterMessages: compactedHistory.length,
      beforeTokens,
      afterTokens,
      summarizedTurns: olderTurns.length,
      keptTurns: recentTurns.length,
    },
    usage,
    durationMs,
  };
}
