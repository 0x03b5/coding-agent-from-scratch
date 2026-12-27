package io.github.x03b5.agent.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * 三种函数工具共用的 JSON Schema 子集。只描述本项目用到的对象和标量参数。
 * Chat 与 Responses 放在 parameters，Anthropic 放在 input_schema。模型仍可能传入非法值，工具应再次校验。
 * @param type 根类型，本项目固定为 object
 * @param properties 参数名到定义的字典，键由工具作者指定
 * @param required 必填参数的名称列表，空列表意味着全部可选
 * @param additionalProperties 是否允许未声明的字段。JSON Schema 使用驼峰拼写
 */
public record ToolSchema(String type, Map<String, Property> properties, List<String> required,
                         boolean additionalProperties) {
    /**
     * 单个参数的约束。
     * @param type JSON 类型，如 string、integer、boolean
     * @param description 可选，供模型理解该值的用途
     * @param allowedValues 可选，对应 enum，本示例支持字符串枚举
     */
    public record Property(String type, String description, @JsonProperty("enum") List<String> allowedValues) {
        public Property(String type, String description) {
            this(type, description, null);
        }
    }
}
