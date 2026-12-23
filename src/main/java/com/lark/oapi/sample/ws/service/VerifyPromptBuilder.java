package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.model.entity.VerifyTask;

/**
 * verify 工作池固定 SOP 提示词拼装（纯函数，便于单测）。
 * <p>
 * 生成池子（GEN）：调用本机 antcli（只读查询 prod）完成任务；
 * 测试池子（TEST）：固定四步端到端测试 SOP（启动 SupplierV2 → 构造请求 → 调用本地服务 → 汇报并清理）。
 * 提示词附在用户需求原文前，经 {@code ClaudeCodeService.chatInLane} 的独立 lane 发送。
 */
public final class VerifyPromptBuilder {

    public static final String ANTCLI_PATH = "D:/dida/AiAssets/projects/ant-cli/bin/antcli.exe";

    static final String GEN_HEADER = "【verify · 生成池子任务】";
    static final String TEST_HEADER = "【verify · 测试池子任务】";

    static final String GEN_SOP =
            "使用本机 antcli 工具（路径 " + ANTCLI_PATH + "，已登录 prod，只读查询生产接口）完成下面的需求；"
                    + "需要机器可读输出时加 --json；"
                    + "若 antcli 提示未登录/授权过期，立即中断并告知用户执行登录；"
                    + "最后汇报执行的命令、关键参数、结果和结论。";

    static final String TEST_SOP =
            "请按以下流程做端到端测试：①在本地启动 SupplierV2 服务；②构造请求参数；③调用本地启动的服务；"
                    + "④汇报启动的服务/地址、请求参数、响应结果和结论；测试结束后清理你启动的本地服务进程。用户需求如下：";

    private VerifyPromptBuilder() {}

    /** 标题为空时从需求派生：取首个非空行，截取前 40 字；仍为空则「未命名任务」 */
    public static String deriveTitle(String requirement) {
        String req = requirement == null ? "" : requirement.strip();
        if (req.isEmpty()) return "未命名任务";
        String firstLine = "";
        for (String line : req.split("\\R")) {
            if (!line.isBlank()) {
                firstLine = line.strip();
                break;
            }
        }
        if (firstLine.isEmpty()) return "未命名任务";
        if (firstLine.length() > 40) firstLine = firstLine.substring(0, 40);
        return firstLine;
    }

    /**
     * 拼装完整提示词。
     *
     * @param kind        GEN | TEST
     * @param title       标题（空则从需求派生）
     * @param requirement 用户需求原文
     */
    public static String build(String kind, String title, String requirement) {
        String k = kind == null ? "" : kind.trim();
        if (!VerifyTask.KIND_GEN.equals(k) && !VerifyTask.KIND_TEST.equals(k)) {
            throw new IllegalArgumentException("任务类型必须是 GEN 或 TEST");
        }
        String req = requirement == null ? "" : requirement.strip();
        String t = title == null || title.isBlank() ? deriveTitle(req) : title.strip();
        if (req.isEmpty()) throw new IllegalArgumentException("需求内容不能为空");
        if (VerifyTask.KIND_GEN.equals(k)) {
            return GEN_HEADER + t + "\n" + GEN_SOP + "\n\n== 用户需求 ==\n" + req;
        }
        return TEST_HEADER + t + "\n" + TEST_SOP + "\n" + req;
    }
}
