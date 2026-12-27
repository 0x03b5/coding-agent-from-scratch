package io.github.x03b5.agent.dto;

/** 三种接口的 SSE 数据帧共有的错误信号。HTTP 失败由传输层单独处理。 */
public interface StreamEvent {
    /**
     * 获取当前帧的事件类型。
     * @return 事件类别。Chat Completions 的普通数据帧没有 type。
     */
    default String type() { return ""; }

    /**
     * 获取服务端随事件返回的错误信息。
     * @return 可选的供应商错误对象；非空时终止本次请求，不把错误拼入模型文本。
     */
    ApiError error();

    /**
     * 错误详情。不同供应商的字段可缺省，诊断信息可能含请求数据，不直接打印。
     * @param type 错误分类，如 overloaded_error
     * @param code 可选的机器可读错误码
     * @param message 可选的错误说明
     */
    record ApiError(String type, String code, String message) {}
}
