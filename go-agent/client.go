package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"strings"
	"time"

	anthropic "github.com/anthropics/anthropic-sdk-go"
	anthropicopt "github.com/anthropics/anthropic-sdk-go/option"
	anthropicparam "github.com/anthropics/anthropic-sdk-go/packages/param"
	openai "github.com/openai/openai-go/v3"
	openaiopt "github.com/openai/openai-go/v3/option"
	openaiparam "github.com/openai/openai-go/v3/packages/param"
	"github.com/openai/openai-go/v3/responses"
	"github.com/openai/openai-go/v3/shared"
)

const (
	defaultTimeoutSeconds = 120
	defaultMaxRetries     = 3
	defaultLocalBaseURL   = "http://127.0.0.1:18354/v1"
	defaultLocalModel     = "local/qwen4"
	defaultLocalAPIKey    = "local"
)

// Client 封装官方 OpenAI Go SDK 与 Anthropic Go SDK，统一对外暴露 Complete 方法。
type Client struct {
	Protocol     string
	BaseURL      string
	Model        string
	Key          string
	Timeout      time.Duration
	MaxRetries   int
	RequireTool  bool
	ExtraTools   []ToolDef
	Tools        []ToolDef
	SystemPrompt string
}

// effectiveTools 返回下发给模型的工具列表：
// 若显式设置了 Tools（例如 SubAgent 隔离工具集），则严格仅使用 Tools；
// 否则返回内置工具与插件/MCP 动态注册工具的合并列表。
func (c Client) effectiveTools() []ToolDef {
	if c.Tools != nil {
		return c.Tools
	}
	if len(c.ExtraTools) == 0 {
		return allTools
	}
	merged := make([]ToolDef, 0, len(allTools)+len(c.ExtraTools))
	merged = append(merged, allTools...)
	merged = append(merged, c.ExtraTools...)
	return merged
}

func (c Client) effectiveSystemPrompt() string {
	if strings.TrimSpace(c.SystemPrompt) != "" {
		return c.SystemPrompt
	}
	return systemPrompt
}

// configure 按协议与运行模式（本机预设/自定义本地模型或云端环境变量）初始化官方 SDK 客户端配置。
// 优先级：CLI 参数（baseURLOverride / modelOverride） > 环境变量 > 默认值。
// 在 local=true 模式下严格隔离云端密钥，不读取 OPENAI_API_KEY / ANTHROPIC_API_KEY。
func configure(protocol string, local bool, timeout time.Duration, maxRetries int, baseURLOverride, modelOverride string) (Client, error) {
	switch protocol {
	case "chat", "responses", "anthropic":
	default:
		return Client{}, errors.New("协议应为 chat、responses 或 anthropic")
	}
	if timeout <= 0 {
		timeout = time.Duration(defaultTimeoutSeconds) * time.Second
	}
	if maxRetries < 0 {
		maxRetries = defaultMaxRetries
	}

	c := Client{
		Protocol:   protocol,
		Timeout:    timeout,
		MaxRetries: maxRetries,
	}
	if local {
		rawBase := firstNonEmpty(baseURLOverride, os.Getenv("LOCAL_BASE_URL"), defaultLocalBaseURL)
		if protocol == "anthropic" {
			// anthropic-sdk-go 会自动在 BaseURL 后拼接 /v1/messages。
			c.BaseURL = normalizeAnthropicBaseURL(rawBase)
		} else {
			// openai-go 会在 BaseURL 后拼接 /chat/completions 或 /responses。
			c.BaseURL = normalizeOpenAIBaseURL(rawBase)
		}
		c.Model = firstNonEmpty(modelOverride, os.Getenv("LOCAL_MODEL"), defaultLocalModel)
		// 严格隔离云端密钥：仅读取 LOCAL_API_KEY，未设置时使用占位密钥 "local"。
		c.Key = firstNonEmpty(os.Getenv("LOCAL_API_KEY"), defaultLocalAPIKey)
		return c, nil
	}

	prefix := "OPENAI"
	if protocol == "anthropic" {
		prefix = "ANTHROPIC"
		rawBase := firstNonEmpty(
			baseURLOverride,
			os.Getenv("ANTHROPIC_BASE_URL"),
			// 兼容上一阶段使用的 ANTHROPIC_MESSAGES_URL 环境变量。
			os.Getenv("ANTHROPIC_MESSAGES_URL"),
			"https://api.anthropic.com",
		)
		c.BaseURL = normalizeAnthropicBaseURL(rawBase)
	} else {
		rawBase := firstNonEmpty(
			baseURLOverride,
			os.Getenv("OPENAI_BASE_URL"),
			"https://api.openai.com/v1",
		)
		c.BaseURL = normalizeOpenAIBaseURL(rawBase)
	}
	c.Key = strings.TrimSpace(os.Getenv(prefix + "_API_KEY"))
	c.Model = firstNonEmpty(modelOverride, os.Getenv(prefix+"_MODEL"))
	if c.Model == "" || c.Key == "" {
		return Client{}, fmt.Errorf("请设置 %s_MODEL（或 --model）和 %s_API_KEY", prefix, prefix)
	}
	return c, nil
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if trimmed := strings.TrimSpace(v); trimmed != "" {
			return trimmed
		}
	}
	return ""
}

// normalizeOpenAIBaseURL 规范化 OpenAI 兼容端点地址：
// 去掉末尾斜杠及误传的 /chat/completions、/responses 后缀；若仅传入 host（无路径），自动补齐 /v1。
func normalizeOpenAIBaseURL(raw string) string {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	switch {
	case strings.HasSuffix(trimmed, "/chat/completions"):
		trimmed = strings.TrimSuffix(trimmed, "/chat/completions")
	case strings.HasSuffix(trimmed, "/responses"):
		trimmed = strings.TrimSuffix(trimmed, "/responses")
	}
	trimmed = strings.TrimRight(trimmed, "/")
	if u, err := url.Parse(trimmed); err == nil && u.Scheme != "" && u.Host != "" && u.Path == "" {
		return trimmed + "/v1"
	}
	return trimmed
}

// normalizeAnthropicBaseURL 兼容传入 https://host、https://host/v1 或 https://host/v1/messages 等形式，
// 去掉末尾的 /v1/messages 或 /v1，确保 anthropic-sdk-go 始终请求到 /v1/messages。
func normalizeAnthropicBaseURL(raw string) string {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	switch {
	case strings.HasSuffix(trimmed, "/v1/messages"):
		trimmed = strings.TrimSuffix(trimmed, "/v1/messages")
	case strings.HasSuffix(trimmed, "/v1"):
		trimmed = strings.TrimSuffix(trimmed, "/v1")
	}
	return strings.TrimRight(trimmed, "/")
}

func (c Client) effectiveTimeout() time.Duration {
	if c.Timeout <= 0 {
		return time.Duration(defaultTimeoutSeconds) * time.Second
	}
	return c.Timeout
}

func (c Client) effectiveRetries() int {
	if c.MaxRetries < 0 {
		return 0
	}
	return c.MaxRetries
}

// requestContext 为单次 Complete 调用创建总超时上下文（覆盖所有重试尝试）。
func (c Client) requestContext() (context.Context, context.CancelFunc) {
	return c.requestContextWithParent(context.Background())
}

// requestContextWithParent 基于父级 context 创建带总超时的请求上下文，便于 ACP session/cancel 立即中断在途模型流。
func (c Client) requestContextWithParent(parent context.Context) (context.Context, context.CancelFunc) {
	if parent == nil {
		parent = context.Background()
	}
	attemptTimeout := c.effectiveTimeout()
	totalTimeout := attemptTimeout * time.Duration(c.effectiveRetries()+1)
	return context.WithTimeout(parent, totalTimeout)
}

func (c Client) newOpenAIClient() openai.Client {
	apiKey := c.Key
	if apiKey == "" {
		apiKey = defaultLocalAPIKey
	}
	opts := []openaiopt.RequestOption{
		openaiopt.WithAPIKey(apiKey),
		openaiopt.WithRequestTimeout(c.effectiveTimeout()),
		openaiopt.WithMaxRetries(c.effectiveRetries()),
	}
	if c.BaseURL != "" {
		opts = append(opts, openaiopt.WithBaseURL(normalizeOpenAIBaseURL(c.BaseURL)+"/"))
	}
	return openai.NewClient(opts...)
}

func (c Client) newAnthropicClient() anthropic.Client {
	apiKey := c.Key
	if apiKey == "" {
		apiKey = defaultLocalAPIKey
	}
	opts := []anthropicopt.RequestOption{
		anthropicopt.WithAPIKey(apiKey),
		anthropicopt.WithRequestTimeout(c.effectiveTimeout()),
		anthropicopt.WithMaxRetries(c.effectiveRetries()),
	}
	if c.BaseURL != "" {
		opts = append(opts, anthropicopt.WithBaseURL(normalizeAnthropicBaseURL(c.BaseURL)))
	}
	return anthropic.NewClient(opts...)
}

// Complete 使用官方 SDK 发起单次模型请求，根据 emit 是否为 nil 自动选择流式或非流式。
func (c Client) Complete(history []Object, emit Emit) (Reply, error) {
	return c.CompleteWithContext(context.Background(), history, emit)
}

// CompleteWithContext 支持传入可取消的 context（供 ACP session/cancel 实时中断模型请求）。
func (c Client) CompleteWithContext(parentCtx context.Context, history []Object, emit Emit) (Reply, error) {
	ctx, cancel := c.requestContextWithParent(parentCtx)
	defer cancel()

	start := time.Now()
	var (
		reply Reply
		err   error
	)
	switch c.Protocol {
	case "chat":
		reply, err = c.completeChat(ctx, history, emit)
	case "responses":
		reply, err = c.completeResponses(ctx, history, emit)
	case "anthropic":
		reply, err = c.completeAnthropic(ctx, history, emit)
	default:
		return Reply{}, fmt.Errorf("不支持的协议: %s", c.Protocol)
	}
	if err != nil {
		return Reply{}, err
	}
	reply.DurationMs = time.Since(start).Milliseconds()
	return reply, nil
}

// shouldForceTool 判断当前是否是用户文本提问（避免在回传工具结果时再次强制调用工具）。
func (c Client) shouldForceTool(history []Object) bool {
	if !c.RequireTool || len(history) == 0 {
		return false
	}
	last := history[len(history)-1]
	return last["role"] == "user" && str(last["content"]) != ""
}

// -------------------- OpenAI Chat Completions --------------------

func (c Client) buildChatParams(history []Object, streaming bool) openai.ChatCompletionNewParams {
	messages := make([]openai.ChatCompletionMessageParamUnion, 0, len(history)+1)
	messages = append(messages, openai.SystemMessage(c.effectiveSystemPrompt()))
	for _, item := range history {
		switch item["role"] {
		case "user":
			messages = append(messages, openai.UserMessage(str(item["content"])))
		case "tool":
			messages = append(messages, openai.ToolMessage(str(item["content"]), str(item["tool_call_id"])))
		default:
			// 使用 param.Override 原样回传 assistant 消息（包含 tool_calls、reasoning_content 等字段）。
			messages = append(messages, openaiparam.Override[openai.ChatCompletionMessageParamUnion](item))
		}
	}

	toolDefs := c.effectiveTools()
	tools := make([]openai.ChatCompletionToolUnionParam, 0, len(toolDefs))
	for _, def := range toolDefs {
		tools = append(tools, openai.ChatCompletionFunctionTool(shared.FunctionDefinitionParam{
			Name:        def.Name,
			Description: openaiparam.NewOpt(def.Description),
			Parameters:  shared.FunctionParameters(def.Schema),
		}))
	}

	params := openai.ChatCompletionNewParams{
		Model:    shared.ChatModel(c.Model),
		Messages: messages,
		Tools:    tools,
	}
	if streaming {
		params.StreamOptions = openai.ChatCompletionStreamOptionsParam{
			IncludeUsage: openaiparam.NewOpt(true),
		}
	}
	if c.shouldForceTool(history) {
		params.ToolChoice = openai.ToolChoiceOptionFunctionToolChoice(
			openai.ChatCompletionNamedToolChoiceFunctionParam{Name: "runtime_version"},
		)
	}
	return params
}

func (c Client) completeChat(ctx context.Context, history []Object, emit Emit) (Reply, error) {
	sdk := c.newOpenAIClient()
	params := c.buildChatParams(history, emit != nil)

	if emit == nil {
		res, err := sdk.Chat.Completions.New(ctx, params)
		if err != nil {
			return Reply{}, classifySDKError("chat", err)
		}
		return parseChatCompletion(res, res.Usage)
	}

	stream := sdk.Chat.Completions.NewStreaming(ctx, params)
	defer func() { _ = stream.Close() }()

	// ChatCompletionAccumulator 是官方 SDK 提供的流式累加器，自动按 index 拼接交错的工具调用参数。
	var acc openai.ChatCompletionAccumulator
	var lastUsage openai.CompletionUsage
	for stream.Next() {
		chunk := stream.Current()
		acc.AddChunk(chunk)
		if len(chunk.Choices) > 0 && chunk.Choices[0].Delta.Content != "" {
			emit(chunk.Choices[0].Delta.Content)
		}
		if chunk.Usage.TotalTokens > 0 || chunk.Usage.PromptTokens > 0 || chunk.Usage.CompletionTokens > 0 {
			lastUsage = chunk.Usage
		}
	}
	if err := stream.Err(); err != nil {
		return Reply{}, classifySDKError("chat", err)
	}
	if acc.Usage.TotalTokens > 0 || acc.Usage.PromptTokens > 0 || acc.Usage.CompletionTokens > 0 {
		lastUsage = acc.Usage
	}
	return parseChatCompletion(&acc.ChatCompletion, lastUsage)
}

func parseChatCompletion(res *openai.ChatCompletion, usage openai.CompletionUsage) (Reply, error) {
	if res == nil || len(res.Choices) == 0 {
		return Reply{}, errors.New("Chat 回复缺少 choices")
	}
	first := res.Choices[0]
	msg := first.Message

	// 直接从结构体字段构造 assistant 历史消息，兼容非流式响应和 ChatCompletionAccumulator（后者不填充 RawJSON）。
	itemObj := Object{
		"role":    "assistant",
		"content": msg.Content,
	}
	if extra, ok := msg.JSON.ExtraFields["reasoning_content"]; ok && extra.Valid() {
		var reasoning string
		if err := json.Unmarshal([]byte(extra.Raw()), &reasoning); err == nil && reasoning != "" {
			itemObj["reasoning_content"] = reasoning
		}
	}

	reply := Reply{
		Text: msg.Content,
		Usage: Usage{
			InputTokens:  usage.PromptTokens,
			OutputTokens: usage.CompletionTokens,
			TotalTokens:  usage.TotalTokens,
		},
	}
	if len(msg.ToolCalls) > 0 {
		rawCalls := make([]Object, 0, len(msg.ToolCalls))
		for _, tc := range msg.ToolCalls {
			args, err := parseJSONArgs(tc.Function.Arguments)
			if err != nil {
				return Reply{}, fmt.Errorf("解析 Chat 工具参数失败: %w", err)
			}
			reply.Calls = append(reply.Calls, Call{
				ID:   tc.ID,
				Name: tc.Function.Name,
				Args: args,
			})
			rawCalls = append(rawCalls, Object{
				"id":   tc.ID,
				"type": "function",
				"function": Object{
					"name":      tc.Function.Name,
					"arguments": tc.Function.Arguments,
				},
			})
		}
		itemObj["tool_calls"] = rawCalls
	}
	reply.Items = []Object{itemObj}

	reason := first.FinishReason
	if (len(reply.Calls) > 0 && reason != "tool_calls") || (len(reply.Calls) == 0 && reason != "stop") {
		return Reply{}, fmt.Errorf("Chat 回复不完整（finish_reason=%q）", reason)
	}
	if err := validateCalls(reply.Calls); err != nil {
		return Reply{}, err
	}
	return reply, nil
}

// -------------------- OpenAI Responses API --------------------

func (c Client) buildResponsesParams(history []Object) responses.ResponseNewParams {
	inputItems := make(responses.ResponseInputParam, 0, len(history))
	for _, item := range history {
		switch {
		case item["role"] == "user":
			inputItems = append(inputItems, responses.ResponseInputItemParamOfMessage(
				str(item["content"]),
				responses.EasyInputMessageRoleUser,
			))
		case item["type"] == "function_call_output":
			inputItems = append(inputItems, responses.ResponseInputItemUnionParam{
				OfFunctionCallOutput: &responses.ResponseInputItemFunctionCallOutputParam{
					CallID: openaiparam.NewOpt(str(item["call_id"])),
					Output: responses.ResponseInputItemFunctionCallOutputOutputUnionParam{
						OfString: openaiparam.NewOpt(str(item["output"])),
					},
				},
			})
		case item["role"] == "assistant" && item["type"] == nil:
			if text, ok := item["content"].(string); ok {
				inputItems = append(inputItems, responses.ResponseInputItemParamOfMessage(
					text,
					responses.EasyInputMessageRoleAssistant,
				))
				continue
			}
			inputItems = append(inputItems, openaiparam.Override[responses.ResponseInputItemUnionParam](item))
		default:
			inputItems = append(inputItems, openaiparam.Override[responses.ResponseInputItemUnionParam](item))
		}
	}

	toolDefs := c.effectiveTools()
	tools := make([]responses.ToolUnionParam, 0, len(toolDefs))
	for _, def := range toolDefs {
		tool := responses.ToolParamOfFunction(def.Name, def.Schema, false)
		tool.OfFunction.Description = openaiparam.NewOpt(def.Description)
		tools = append(tools, tool)
	}

	params := responses.ResponseNewParams{
		Model:        shared.ResponsesModel(c.Model),
		Instructions: openaiparam.NewOpt(c.effectiveSystemPrompt()),
		Input:        responses.ResponseNewParamsInputUnion{OfInputItemList: inputItems},
		Store:        openaiparam.NewOpt(false),
		Include:      []responses.ResponseIncludable{responses.ResponseIncludableReasoningEncryptedContent},
		Tools:        tools,
	}
	if c.shouldForceTool(history) {
		params.ToolChoice = responses.ResponseNewParamsToolChoiceUnion{
			OfFunctionTool: &responses.ToolChoiceFunctionParam{Name: "runtime_version"},
		}
	}
	return params
}

func (c Client) completeResponses(ctx context.Context, history []Object, emit Emit) (Reply, error) {
	sdk := c.newOpenAIClient()
	params := c.buildResponsesParams(history)

	if emit == nil {
		res, err := sdk.Responses.New(ctx, params)
		if err != nil {
			return Reply{}, classifySDKError("responses", err)
		}
		return parseResponsesResult(res)
	}

	stream := sdk.Responses.NewStreaming(ctx, params)
	defer func() { _ = stream.Close() }()

	var finalResp *responses.Response
	emitted := false
	for stream.Next() {
		event := stream.Current()
		switch event.Type {
		case "response.output_text.delta":
			delta := event.AsResponseOutputTextDelta().Delta
			if delta != "" {
				emit(delta)
				emitted = true
			}
		case "response.refusal.delta":
			delta := event.AsResponseRefusalDelta().Delta
			if delta != "" {
				emit(delta)
				emitted = true
			}
		case "response.completed":
			completed := event.AsResponseCompleted().Response
			finalResp = &completed
		case "response.failed", "response.cancelled", "response.incomplete":
			return Reply{}, fmt.Errorf("Responses 回复不完整（%s）", event.Type)
		}
	}
	if err := stream.Err(); err != nil {
		return Reply{}, classifySDKError("responses", err)
	}
	if finalResp == nil {
		return Reply{}, errors.New("Responses 流提前结束，未收到 response.completed 事件")
	}
	reply, err := parseResponsesResult(finalResp)
	if err == nil && !emitted && reply.Text != "" {
		emit(reply.Text)
	}
	return reply, err
}

func parseResponsesResult(res *responses.Response) (Reply, error) {
	if res == nil || res.Status != responses.ResponseStatusCompleted {
		return Reply{}, errors.New("Responses 回复不完整")
	}
	reply := Reply{
		Usage: Usage{
			InputTokens:  res.Usage.InputTokens,
			OutputTokens: res.Usage.OutputTokens,
			TotalTokens:  res.Usage.TotalTokens,
		},
	}
	for _, outItem := range res.Output {
		var rawObj Object
		if raw := outItem.RawJSON(); raw != "" {
			if err := json.Unmarshal([]byte(raw), &rawObj); err != nil {
				return Reply{}, fmt.Errorf("解析 Responses 输出项失败: %w", err)
			}
			reply.Items = append(reply.Items, rawObj)
		}
		switch outItem.Type {
		case "message":
			msg := outItem.AsMessage()
			for _, part := range msg.Content {
				reply.Text += part.Text + part.Refusal
			}
		case "function_call":
			fc := outItem.AsFunctionCall()
			args, err := parseJSONArgs(fc.Arguments)
			if err != nil {
				return Reply{}, fmt.Errorf("解析 Responses 工具参数失败: %w", err)
			}
			reply.Calls = append(reply.Calls, Call{
				ID:   fc.CallID,
				Name: fc.Name,
				Args: args,
			})
		}
	}
	if err := validateCalls(reply.Calls); err != nil {
		return Reply{}, err
	}
	return reply, nil
}

// -------------------- Anthropic Messages API --------------------

func (c Client) buildAnthropicParams(history []Object) anthropic.MessageNewParams {
	messages := make([]anthropic.MessageParam, 0, len(history))
	for _, item := range history {
		if item["role"] == "user" {
			if text, ok := item["content"].(string); ok {
				messages = append(messages, anthropic.NewUserMessage(anthropic.NewTextBlock(text)))
				continue
			}
			if blocks, ok := objectSlice(item["content"]); ok {
				contentBlocks := make([]anthropic.ContentBlockParamUnion, 0, len(blocks))
				for _, b := range blocks {
					isErr, _ := b["is_error"].(bool)
					contentBlocks = append(contentBlocks, anthropic.NewToolResultBlock(
						str(b["tool_use_id"]),
						str(b["content"]),
						isErr,
					))
				}
				messages = append(messages, anthropic.NewUserMessage(contentBlocks...))
				continue
			}
		}
		if item["role"] == "assistant" {
			if text, ok := item["content"].(string); ok {
				messages = append(messages, anthropic.NewAssistantMessage(anthropic.NewTextBlock(text)))
				continue
			}
		}
		messages = append(messages, anthropicparam.Override[anthropic.MessageParam](item))
	}

	toolDefs := c.effectiveTools()
	tools := make([]anthropic.ToolUnionParam, 0, len(toolDefs))
	for _, def := range toolDefs {
		props := def.Schema["properties"]
		if props == nil {
			props = Object{}
		}
		inputSchema := anthropic.ToolInputSchemaParam{
			Properties: props,
		}
		if req, ok := def.Schema["required"].([]string); ok {
			inputSchema.Required = req
		} else if rawReq, ok := def.Schema["required"].([]any); ok {
			reqs := make([]string, 0, len(rawReq))
			for _, item := range rawReq {
				if s, ok := item.(string); ok {
					reqs = append(reqs, s)
				}
			}
			inputSchema.Required = reqs
		}
		if addProps, exists := def.Schema["additionalProperties"]; exists {
			inputSchema.ExtraFields = map[string]any{"additionalProperties": addProps}
		}
		tools = append(tools, anthropic.ToolUnionParam{
			OfTool: &anthropic.ToolParam{
				Name:        def.Name,
				Description: anthropicparam.NewOpt(def.Description),
				InputSchema: inputSchema,
			},
		})
	}

	params := anthropic.MessageNewParams{
		Model:     anthropic.Model(c.Model),
		MaxTokens: 2048,
		System:    []anthropic.TextBlockParam{{Text: c.effectiveSystemPrompt()}},
		Messages:  messages,
		Tools:     tools,
	}
	if c.shouldForceTool(history) {
		params.ToolChoice = anthropic.ToolChoiceParamOfTool("runtime_version")
	}
	return params
}

func (c Client) completeAnthropic(ctx context.Context, history []Object, emit Emit) (Reply, error) {
	sdk := c.newAnthropicClient()
	params := c.buildAnthropicParams(history)

	if emit == nil {
		msg, err := sdk.Messages.New(ctx, params)
		if err != nil {
			return Reply{}, classifySDKError("anthropic", err)
		}
		return parseAnthropicMessage(msg)
	}

	stream := sdk.Messages.NewStreaming(ctx, params)
	defer func() { _ = stream.Close() }()

	// Message.Accumulate 是 Anthropic 官方 SDK 提供的流式累加器，自动拼接文本、thinking 和 tool_use JSON。
	var message anthropic.Message
	for stream.Next() {
		event := stream.Current()
		if err := message.Accumulate(event); err != nil {
			return Reply{}, fmt.Errorf("Anthropic 流式累计失败: %w", err)
		}
		switch ev := event.AsAny().(type) {
		case anthropic.ContentBlockStartEvent:
			if ev.ContentBlock.Type == "text" && ev.ContentBlock.Text != "" {
				emit(ev.ContentBlock.Text)
			}
		case anthropic.ContentBlockDeltaEvent:
			if ev.Delta.Type == "text_delta" && ev.Delta.Text != "" {
				emit(ev.Delta.Text)
			}
		}
	}
	if err := stream.Err(); err != nil {
		return Reply{}, classifySDKError("anthropic", err)
	}
	return parseAnthropicMessage(&message)
}

func parseAnthropicMessage(msg *anthropic.Message) (Reply, error) {
	if msg == nil {
		return Reply{}, errors.New("Anthropic 回复为空")
	}
	itemObj, err := structToObject(msg.ToParam())
	if err != nil {
		return Reply{}, fmt.Errorf("转换 Anthropic 消息失败: %w", err)
	}

	reply := Reply{
		Items: []Object{itemObj},
		Usage: Usage{
			InputTokens:  msg.Usage.InputTokens,
			OutputTokens: msg.Usage.OutputTokens,
			TotalTokens:  msg.Usage.InputTokens + msg.Usage.OutputTokens,
		},
	}
	for _, block := range msg.Content {
		switch block.Type {
		case "text":
			reply.Text += block.AsText().Text
		case "tool_use":
			tu := block.AsToolUse()
			args, err := parseJSONArgs(string(tu.Input))
			if err != nil {
				return Reply{}, fmt.Errorf("解析 Anthropic 工具参数失败: %w", err)
			}
			reply.Calls = append(reply.Calls, Call{
				ID:   tu.ID,
				Name: tu.Name,
				Args: args,
			})
		}
	}
	reason := msg.StopReason
	if (len(reply.Calls) > 0 && reason != anthropic.StopReasonToolUse) ||
		(len(reply.Calls) == 0 && reason != anthropic.StopReasonEndTurn && reason != anthropic.StopReasonStopSequence) {
		return Reply{}, fmt.Errorf("Anthropic 回复不完整（stop_reason=%q）", reason)
	}
	if err := validateCalls(reply.Calls); err != nil {
		return Reply{}, err
	}
	return reply, nil
}

// -------------------- 通用辅助与 SDK 错误分类 --------------------

// classifySDKError 将官方 SDK 返回的错误分类为更友好的中文提示（对应 Java 中的异常类型分支）。
func classifySDKError(protocol string, err error) error {
	if errors.Is(err, context.DeadlineExceeded) {
		return fmt.Errorf("%s 请求超时: %w", protocol, err)
	}
	if errors.Is(err, context.Canceled) {
		return fmt.Errorf("%s 请求已取消: %w", protocol, err)
	}
	var oaErr *openai.Error
	if errors.As(err, &oaErr) {
		return fmt.Errorf("%s SDK 错误（%s，HTTP %d，type=%s）: %s",
			protocol, classifyStatus(oaErr.StatusCode), oaErr.StatusCode, oaErr.Type, oaErr.Message)
	}
	var antErr *anthropic.Error
	if errors.As(err, &antErr) {
		return fmt.Errorf("%s SDK 错误（%s，HTTP %d，type=%s，request_id=%s）: %s",
			protocol, classifyStatus(antErr.StatusCode), antErr.StatusCode, antErr.Type(), antErr.RequestID, antErr.Error())
	}
	return fmt.Errorf("%s 请求失败: %w", protocol, err)
}

func classifyStatus(code int) string {
	switch {
	case code == 401 || code == 403:
		return "认证/权限失败"
	case code == 429:
		return "触发限流"
	case code >= 500:
		return "服务端错误"
	case code >= 400:
		return "请求参数错误"
	default:
		return "HTTP 异常"
	}
}

func parseJSONArgs(raw string) (Object, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" || trimmed == "null" {
		return Object{}, nil
	}
	var args Object
	if err := json.Unmarshal([]byte(trimmed), &args); err != nil {
		return nil, err
	}
	if args == nil {
		return Object{}, nil
	}
	return args, nil
}

func validateCalls(calls []Call) error {
	for _, c := range calls {
		if c.Name == "" || c.ID == "" || c.Args == nil {
			return errors.New("工具调用不完整")
		}
	}
	return nil
}

func structToObject(v any) (Object, error) {
	raw, err := json.Marshal(v)
	if err != nil {
		return nil, err
	}
	var obj Object
	if err := json.Unmarshal(raw, &obj); err != nil {
		return nil, err
	}
	return obj, nil
}

// v.(string) 是类型断言。逗号后的 _ 忽略是否成功，缺少可选字段时得到空值。
func str(v any) string {
	s, _ := v.(string)
	return s
}

func obj(v any) Object {
	o, _ := v.(Object)
	return o
}
