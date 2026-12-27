package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"slices"
	"strings"
)

// 以 SSE 的空行分隔事件；提前断流时不执行未完成的工具调用。
func nextEvent(s *bufio.Scanner) (Object, error) {
	var lines []string
	for s.Scan() {
		line := s.Text()
		if value, ok := strings.CutPrefix(line, "data:"); ok {
			lines = append(lines, strings.TrimSpace(value))
		}
		if line != "" || len(lines) == 0 {
			continue
		}
		raw := strings.Join(lines, "\n")
		if raw == "[DONE]" {
			return nil, nil
		}
		var e Object
		if err := json.Unmarshal([]byte(raw), &e); err != nil {
			return nil, err
		}
		if e == nil || e["error"] != nil || e["type"] == "error" {
			return nil, errors.New("模型流返回错误")
		}
		return e, nil
	}
	if err := s.Err(); err != nil {
		return nil, err
	}
	return nil, io.ErrUnexpectedEOF
}

func readStream(protocol string, source io.Reader, emit Emit) (Reply, error) {
	s := bufio.NewScanner(source)
	s.Buffer(nil, 16<<20) // 单行 SSE 事件最大 16MB
	switch protocol {
	case "chat":
		return chatStream(s, emit)
	case "responses":
		return responsesStream(s, emit)
	case "anthropic":
		return anthropicStream(s, emit)
	default:
		return Reply{}, fmt.Errorf("不支持的协议: %s", protocol)
	}
}

func chatStream(s *bufio.Scanner, emit Emit) (Reply, error) {
	var text, reasoning strings.Builder
	reason := ""
	pending := map[int]Object{}
	for {
		event, err := nextEvent(s)
		if err != nil {
			return Reply{}, err
		}
		if event == nil {
			break
		}
		first := choice(event)
		delta := obj(first["delta"])
		if first["finish_reason"] != nil {
			reason = str(first["finish_reason"])
		}
		if part := str(delta["content"]); part != "" {
			text.WriteString(part)
			emit(part)
		}
		reasoning.WriteString(str(delta["reasoning_content"]))
		for _, entry := range list(delta["tool_calls"]) {
			fragment := obj(entry)
			// Go 把 JSON 数字默认解码为 float64。
			index, _ := fragment["index"].(float64)
			call := pending[int(index)]
			if call == nil {
				call = Object{"type": "function", "function": Object{}}
				pending[int(index)] = call
			}
			if fragment["id"] != nil {
				call["id"] = fragment["id"]
			}
			fn, part := obj(call["function"]), obj(fragment["function"])
			for _, key := range []string{"name", "arguments"} {
				fn[key] = str(fn[key]) + str(part[key])
			}
		}
	}
	msg := Object{"role": "assistant", "content": text.String()}
	if reasoning.Len() > 0 {
		msg["reasoning_content"] = reasoning.String()
	}
	if len(pending) > 0 {
		// Go 的 map 遍历顺序不固定，按 index 排序还原多个工具调用的原始顺序。
		var indices []int
		for i := range pending {
			indices = append(indices, i)
		}
		slices.Sort(indices)
		var calls []any
		for _, i := range indices {
			calls = append(calls, pending[i])
		}
		msg["tool_calls"] = calls
	}
	return parse("chat", Object{"choices": []any{Object{"message": msg, "finish_reason": reason}}})
}

func responsesStream(s *bufio.Scanner, emit Emit) (Reply, error) {
	emitted := false
	for {
		e, err := nextEvent(s)
		if err != nil {
			return Reply{}, err
		}
		if e == nil {
			return Reply{}, io.ErrUnexpectedEOF
		}
		switch e["type"] {
		case "response.output_text.delta", "response.refusal.delta":
			if part := str(e["delta"]); part != "" {
				emit(part)
				emitted = true
			}
		case "response.completed":
			// 完成事件的 output 已经包含完整的工具调用。
			reply, err := parse("responses", obj(e["response"]))
			if err == nil && !emitted && reply.Text != "" {
				emit(reply.Text)
			}
			return reply, err
		case "response.failed", "response.cancelled", "response.incomplete":
			return Reply{}, errors.New("Responses 回复不完整")
		}
	}
}

func anthropicStream(s *bufio.Scanner, emit Emit) (Reply, error) {
	var blocks []any
	var block Object
	var reason string
	for {
		e, err := nextEvent(s)
		if err != nil {
			return Reply{}, err
		}
		if e == nil {
			return Reply{}, io.ErrUnexpectedEOF
		}
		if strings.HasPrefix(str(e["type"]), "content_block_") && e["index"] != float64(len(blocks)) {
			return Reply{}, errors.New("内容块顺序错误")
		}
		switch e["type"] {
		case "content_block_start":
			if block != nil {
				return Reply{}, errors.New("上一内容块未结束")
			}
			block = obj(e["content_block"])
			if block == nil {
				return Reply{}, errors.New("缺少内容块")
			}
			if t := str(block["text"]); t != "" {
				emit(t)
			}
		case "content_block_delta":
			if block == nil {
				return Reply{}, errors.New("缺少内容块")
			}
			delta := obj(e["delta"])
			for _, key := range []string{"text", "partial_json", "thinking", "signature"} {
				if delta[key] != nil {
					block[key] = str(block[key]) + str(delta[key])
				}
			}
			if t := str(delta["text"]); t != "" {
				emit(t)
			}
		case "content_block_stop":
			if block == nil {
				return Reply{}, errors.New("缺少内容块")
			}
			if raw := str(block["partial_json"]); raw != "" {
				var args Object
				if err := json.Unmarshal([]byte(raw), &args); err != nil {
					return Reply{}, err
				}
				block["input"] = args
			}
			delete(block, "partial_json")
			blocks = append(blocks, block)
			block = nil
		case "message_delta":
			reason = str(obj(e["delta"])["stop_reason"])
		case "message_stop":
			if block != nil {
				return Reply{}, io.ErrUnexpectedEOF
			}
			return parse("anthropic", Object{"content": blocks, "stop_reason": reason})
		}
	}
}
