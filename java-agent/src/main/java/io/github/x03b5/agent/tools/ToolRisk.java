package io.github.x03b5.agent.tools;

/**
 * 工具的风险级别，决定执行前是否需要经过用户权限审批。
 */
public enum ToolRisk {
    /** 只读操作，自动放行。 */
    READ_ONLY,
    /** 文件写入或修改操作，需要审批。 */
    WRITE,
    /** 任意命令执行，需要审批。 */
    EXEC
}
