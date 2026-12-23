package com.lark.oapi.sample.ws.service;

/**
 * 全局 CLI 登录卡点规则：任何功能、任何目录下使用任意 CLI 发现需要登录时，
 * Agent 必须立即中断当前任务并向用户说明，不得重试、绕过或继续后续步骤。
 * <p>
 * 统一在 {@link TerminalSession#sendMessage} 组装消息时注入，覆盖所有经终端发起的
 * 功能（飞书对话 / Router / 临时需求 / 供应商工作流 / E2E / 数字员工 / Skill Hook 等），
 * 且不依赖会话 system prompt 快照，旧会话 --resume 续接也能生效。
 */
final class CliLoginGuard {

    private CliLoginGuard() {}

    /** 系统注入标记，与 InstanceKnowledgePointers 保持一致，防 Agent 把注入内容当用户话语 */
    static final String MARKER = "（系统注入，非用户消息）";

    static final String RULE =
            "【CLI 登录卡点规则·全局】在任何功能、任何工作目录下，只要调用的任意 CLI 工具"
                    + "（如 lark-cli、meegle、postman、gh 等）出现未登录、需要登录、授权过期、"
                    + "401/403 认证失败，或命令停在交互式登录提示：必须立即中断当前任务，"
                    + "先终止卡住的命令；不要反复重试、不要绕过或改走其他方案、不要继续后续步骤、"
                    + "不要谎称已完成；然后用中文明确告诉用户是哪个 CLI 需要登录、需要执行哪条登录命令"
                    + "（例如 lark-cli auth login、meegle auth login、gh auth login，"
                    + "或到后端服务器完成授权），并等待用户登录完成后再继续。";

    /**
     * 把 CLI 登录卡点规则以系统注入块追加到用户消息末尾。
     * 幂等：已包含规则时不重复追加；null 归一为空串；不抛异常。
     */
    static String appendTo(String message) {
        String base = message == null ? "" : message;
        if (base.contains(RULE)) return base;
        return base + "\n\n" + MARKER + "\n" + RULE;
    }
}