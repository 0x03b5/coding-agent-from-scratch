package main

import (
	"encoding/json"
	"fmt"
	"strings"
)

const (
	defaultMaxContextTokens = 32000
	defaultCompactRatio     = 0.75
	defaultKeepRecentTurns  = 2
	perItemTokenOverhead    = 4
	summaryHeader           = "[历史对话压缩摘要]"
	summaryAck              = "已了解上述历史摘要，请继续。"
)

// CompactionResult 描述一次上下文压缩操作前后的消息数与 Token 估算变化。
type CompactionResult struct {
	Compacted       bool
	UsedFallback    bool
	BeforeMessages  int
	AfterMessages   int
	BeforeTokens    int
	AfterTokens     int
	SummarizedTurns int
}

// ContextStats 描述当前会话上下文窗口的 Token 估算、预算占比与压缩次数。
type ContextStats struct {
	EstimatedTokens    int
	MaxContextTokens   int
	UtilizationPercent float64
	Compactions        int
	MessageCount       int
	TurnCount          int
}

// EstimateTextTokens 使用零依赖确定性启发式估算文本的 Token 数量：
// ASCII 字符按约 4 字节/token 计算，非 ASCII 字符（如中文）按约 1.5 token/字符计算。
func EstimateTextTokens(text string) int {
	if text == "" {
		return 0
	}
	asciiChars := 0
	nonASCIIRunes := 0
	for _, r := range text {
		if r < 128 {
			asciiChars++
		} else {
			nonASCIIRunes++
		}
	}
	tokens := (asciiChars + 3) / 4
	tokens += (nonASCIIRunes*3 + 1) / 2
	if tokens == 0 {
		return 1
	}
	return tokens
}

// EstimateTokens 估算整段历史消息列表占用的上下文 Token 数（含每条消息固定开销）。
// Go 的 json.Marshal 会按字母顺序排序 map 键，因此结果完全确定、与内存遍历顺序无关。
func EstimateTokens(history []Object) int {
	total := 0
	for _, item := range history {
		total += perItemTokenOverhead
		raw, err := json.Marshal(item)
		if err != nil {
			total += EstimateTextTokens(fmt.Sprint(item))
			continue
		}
		total += EstimateTextTokens(string(raw))
	}
	return total
}

// isRealUserTurnStart 判断某条历史项是否是新一轮真实用户输入：
// 必须满足 role=="user" 且 content 为字符串，借此排除 Anthropic 的 tool_result 块列表与
// Responses 的 function_call_output，确保绝不会把工具调用与工具结果拆散。
func isRealUserTurnStart(item Object) bool {
	if str(item["role"]) != "user" {
		return false
	}
	_, isString := item["content"].(string)
	return isString
}

// groupHistoryIntoTurns 按“真实用户提问”为边界把历史切分为不可拆分的原子轮次（Turn）。
// 每一轮包含：用户提问 + 模型发出的所有 tool_call/tool_use + 对应 tool_result/function_call_output + 最终回复。
func groupHistoryIntoTurns(history []Object) [][]Object {
	var turns [][]Object
	for _, item := range history {
		if isRealUserTurnStart(item) || len(turns) == 0 {
			turns = append(turns, []Object{item})
		} else {
			last := len(turns) - 1
			turns[last] = append(turns[last], item)
		}
	}
	return turns
}

// isSummaryTurn 判断一个轮次是否已经是上一次压缩生成的摘要问答对。
func isSummaryTurn(turn []Object) bool {
	if len(turn) != 2 {
		return false
	}
	if str(turn[0]["role"]) != "user" || str(turn[1]["role"]) != "assistant" {
		return false
	}
	return strings.HasPrefix(str(turn[0]["content"]), summaryHeader)
}

// makeSummaryPair 生成兼容 OpenAI Chat、OpenAI Responses 与 Anthropic Messages 三种协议的摘要交替对。
func makeSummaryPair(summaryBody string) []Object {
	body := strings.TrimSpace(summaryBody)
	body = strings.TrimPrefix(body, summaryHeader)
	body = strings.TrimSpace(body)
	return []Object{
		{"role": "user", "content": summaryHeader + "\n" + body},
		{"role": "assistant", "content": summaryAck},
	}
}

// objectSlice 同时兼容内存中的 []Object 与 JSON 反序列化后的 []any（元素为 map[string]any）。
func objectSlice(v any) ([]Object, bool) {
	switch s := v.(type) {
	case []Object:
		return s, true
	case []any:
		out := make([]Object, 0, len(s))
		for _, elem := range s {
			if m, ok := elem.(map[string]any); ok {
				out = append(out, m)
			}
		}
		return out, true
	default:
		return nil, false
	}
}

type turnDigest struct {
	userText      string
	toolCalls     []string
	toolResults   []string
	assistantText string
	prevSummary   string
}

// digestTurn 从任意协议（chat / responses / anthropic）的单个轮次中提取关键文本与工具动作。
func digestTurn(turn []Object) turnDigest {
	if isSummaryTurn(turn) {
		body := strings.TrimSpace(strings.TrimPrefix(str(turn[0]["content"]), summaryHeader))
		return turnDigest{prevSummary: body}
	}

	var d turnDigest
	var assistantParts []string
	for _, item := range turn {
		role := str(item["role"])
		itemType := str(item["type"])

		switch {
		case role == "user":
			if text, ok := item["content"].(string); ok {
				if d.userText == "" {
					d.userText = strings.TrimSpace(text)
				}
				continue
			}
			// Anthropic tool_result 块列表
			if blocks, ok := objectSlice(item["content"]); ok {
				for _, b := range blocks {
					if str(b["type"]) == "tool_result" {
						if txt := extractAnthropicToolResultText(b["content"]); txt != "" {
							d.toolResults = append(d.toolResults, truncateRunes(txt, 120))
						}
					}
				}
			}

		case role == "tool":
			// OpenAI Chat 工具结果
			if txt := strings.TrimSpace(str(item["content"])); txt != "" {
				d.toolResults = append(d.toolResults, truncateRunes(txt, 120))
			}

		case itemType == "function_call":
			// OpenAI Responses 工具调用
			name := str(item["name"])
			args := truncateRunes(strings.TrimSpace(str(item["arguments"])), 80)
			if name != "" {
				d.toolCalls = append(d.toolCalls, fmt.Sprintf("%s(%s)", name, args))
			}

		case itemType == "function_call_output":
			// OpenAI Responses 工具结果
			if txt := strings.TrimSpace(str(item["output"])); txt != "" {
				d.toolResults = append(d.toolResults, truncateRunes(txt, 120))
			}

		case role == "assistant" || itemType == "message":
			if text, ok := item["content"].(string); ok {
				if trimmed := strings.TrimSpace(text); trimmed != "" {
					assistantParts = append(assistantParts, trimmed)
				}
			}
			// OpenAI Chat assistant.tool_calls
			if tcs, ok := objectSlice(item["tool_calls"]); ok {
				for _, tc := range tcs {
					if fn, ok := tc["function"].(map[string]any); ok {
						name := str(fn["name"])
						args := truncateRunes(strings.TrimSpace(str(fn["arguments"])), 80)
						if name != "" {
							d.toolCalls = append(d.toolCalls, fmt.Sprintf("%s(%s)", name, args))
						}
					}
				}
			}
			// Anthropic assistant content blocks 或 Responses message content parts
			if blocks, ok := objectSlice(item["content"]); ok {
				for _, b := range blocks {
					switch str(b["type"]) {
					case "text", "output_text":
						if txt := strings.TrimSpace(str(b["text"])); txt != "" {
							assistantParts = append(assistantParts, txt)
						}
					case "refusal":
						if txt := strings.TrimSpace(str(b["refusal"])); txt != "" {
							assistantParts = append(assistantParts, txt)
						}
					case "tool_use":
						name := str(b["name"])
						argsRaw, _ := json.Marshal(b["input"])
						if name != "" {
							d.toolCalls = append(d.toolCalls, fmt.Sprintf("%s(%s)", name, truncateRunes(string(argsRaw), 80)))
						}
					}
				}
			}
		}
	}
	d.assistantText = strings.Join(assistantParts, "\n")
	return d
}

func extractAnthropicToolResultText(v any) string {
	if s, ok := v.(string); ok {
		return strings.TrimSpace(s)
	}
	if blocks, ok := objectSlice(v); ok {
		var parts []string
		for _, b := range blocks {
			if txt := strings.TrimSpace(str(b["text"])); txt != "" {
				parts = append(parts, txt)
			}
		}
		return strings.Join(parts, " ")
	}
	return ""
}

// renderTurnsTranscript 将旧轮次渲染为可读文本，供第一级 LLM 摘要调用使用。
func renderTurnsTranscript(turns [][]Object) string {
	var sb strings.Builder
	for i, turn := range turns {
		d := digestTurn(turn)
		if d.prevSummary != "" {
			fmt.Fprintf(&sb, "【先前摘要】\n%s\n\n", truncateRunes(d.prevSummary, 1000))
			continue
		}
		fmt.Fprintf(&sb, "【第 %d 轮】\n", i+1)
		if d.userText != "" {
			fmt.Fprintf(&sb, "用户: %s\n", truncateRunes(d.userText, 400))
		}
		for _, tc := range d.toolCalls {
			fmt.Fprintf(&sb, "工具调用: %s\n", tc)
		}
		for _, tr := range d.toolResults {
			fmt.Fprintf(&sb, "工具结果: %s\n", tr)
		}
		if d.assistantText != "" {
			fmt.Fprintf(&sb, "助手: %s\n", truncateRunes(d.assistantText, 400))
		}
		sb.WriteString("\n")
	}
	return strings.TrimSpace(sb.String())
}

// buildExtractiveSummary 是第二级确定性兜底摘要：不依赖网络或模型，永远不会失败。
func buildExtractiveSummary(turns [][]Object) string {
	var lines []string
	lines = append(lines, "（确定性兜底摘要，保留旧轮次关键上下文）")
	for i, turn := range turns {
		d := digestTurn(turn)
		if d.prevSummary != "" {
			lines = append(lines, "- 先前摘要："+truncateRunes(collapseWhitespace(d.prevSummary), 400))
			continue
		}
		var segs []string
		if d.userText != "" {
			segs = append(segs, "用户问："+truncateRunes(collapseWhitespace(d.userText), 140))
		}
		if len(d.toolCalls) > 0 {
			segs = append(segs, "工具："+strings.Join(d.toolCalls, ", "))
		}
		if d.assistantText != "" {
			segs = append(segs, "助手答："+truncateRunes(collapseWhitespace(d.assistantText), 180))
		}
		if len(segs) > 0 {
			lines = append(lines, fmt.Sprintf("- 第 %d 轮：%s", i+1, strings.Join(segs, " | ")))
		}
	}
	return truncateRunes(strings.Join(lines, "\n"), 2000)
}

func collapseWhitespace(s string) string {
	return strings.Join(strings.Fields(s), " ")
}

func truncateRunes(s string, maxRunes int) string {
	if maxRunes <= 0 {
		return ""
	}
	runes := []rune(s)
	if len(runes) <= maxRunes {
		return s
	}
	return string(runes[:maxRunes]) + "..."
}
