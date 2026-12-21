package com.lark.oapi.sample.ws.service;

import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Set;

@Service
class InstanceKnowledgePointers {
    private static final Logger log = LoggerFactory.getLogger(InstanceKnowledgePointers.class);

    @org.springframework.beans.factory.annotation.Autowired
    private BotInstanceRepository botInstanceRepo;

    // ===== 供应商知识库指针注入（②a）：CHAT 模式消息附带"该实例绑定工作的知识底座在哪、怎么读" =====
    // ObjectProvider 延迟取用：指针属于增强信息，取数/组装任何异常都不得影响对话主链路
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<com.lark.oapi.sample.ws.repository.SupplierJobRepository> supplierJobs;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierWikiService> supplierWiki;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<SupplierKbService> supplierKb;
    // 12-08-llm-wiki：绑定知识库指针同样延迟取用+失败静默（读 wikiCodes 用既有 botInstanceRepo）
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<KbCatalogService> kbCatalog;

    /** 指针块数上限（多工作按 updatedAt 新→旧取前 N 块） */
    static final int POINTER_MAX_BLOCKS = 3;
    /** 指针后缀总字符预算（超出截掉尾部块，用户消息永不被挤掉） */
    static final int POINTER_BUDGET_CHARS = 2400;
    /** 系统注入块统一标记（防 agent 把注入内容当作用户话语） */
    static final String SYSTEM_INJECT_MARKER = "（系统注入，非用户消息）";

    // ===== 供应商知识库指针（②a） =====

    /**
     * 取该实例绑定工作（ACTIVE+COMPLETED，updatedAt 新→旧）的知识底座指针文本，每工作一块：
     * WIKI 模式取 {@link SupplierWikiService#feishuPointer}，TEXT 模式取 {@link SupplierKbService#feishuKbPointer}。
     * 无绑定工作/服务不可用/任何异常 → 空列表（绝不注入、绝不影响对话主链路）。
     */
    List<String> buildSupplierPointers(Long instanceId) {
        try {
            var jobs = supplierJobs.getObject()
                    .findByInstanceIdAndStatusInOrderByUpdatedAtDesc(instanceId, List.of("ACTIVE", "COMPLETED"));
            List<String> pointers = new java.util.ArrayList<>();
            Set<String> covered = new java.util.HashSet<>();
            for (var job : jobs) {
                covered.add(supplierKb.getObject().kbCode(job));
                String p = "WIKI".equals(job.getKnowledgeMode())
                        ? supplierWiki.getObject().feishuPointer(job)
                        : supplierKb.getObject().feishuKbPointer(job);
                if (p != null && !p.isBlank()) pointers.add(p);
            }
            // 12-08-llm-wiki：实例手动绑定的知识库（跨 job/临时需求的档案）——同一 kbCode 已被 job 指针
            // 覆盖则跳过防重复；任何异常整段静默降级（增强信息不得影响对话主链路，沿用既有纪律）
            try {
                var inst = botInstanceRepo.findById(instanceId).orElse(null);
                if (inst != null) {
                    for (String code : KbCatalogService.splitCodes(inst.getWikiCodes())) {
                        if (covered.contains(code)) continue;
                        String p = kbCatalog.getObject().bindingPointer(code);
                        if (p != null && !p.isBlank()) { pointers.add(p); covered.add(code); }
                    }
                }
            } catch (Exception e) {
                log.warn("[Chat][{}] 绑定 wiki 指针组装失败（本轮跳过）: {}", instanceId, e.getMessage());
            }
            return pointers;
        } catch (Exception e) {
            log.warn("[Chat][{}] 供应商指针组装失败（本轮不注入）: {}", instanceId, e.getMessage());
            return List.of();
        }
    }

    /**
     * 纯组装函数（可单测）：把指针块拼到用户文本之后。
     * <ul>
     *   <li>无有效指针块 → 原文一字不动（绝不为空注入添加任何噪声）</li>
     *   <li>最多 {@link #POINTER_MAX_BLOCKS} 块，块序 = 入参序（调用方已按 updatedAt 新→旧排好）</li>
     *   <li>指针总长 ≤ {@link #POINTER_BUDGET_CHARS} 字符，超出的尾部块整块丢弃（不截半块）</li>
     *   <li>整段以「（系统注入，非用户消息）」标记开头，防 agent 把指针当作用户话语</li>
     * </ul>
     */
    static String composePointers(List<String> pointers, String userText) {
        String base = userText == null ? "" : userText;
        if (pointers == null || pointers.isEmpty()) return base;
        StringBuilder suffix = new StringBuilder();
        int blocks = 0;
        for (String p : pointers) {
            if (p == null || p.isBlank()) continue;
            if (blocks >= POINTER_MAX_BLOCKS) break;
            String block = (suffix.length() == 0 ? "" : "\n\n") + p.strip();
            if (suffix.length() + block.length() > POINTER_BUDGET_CHARS) break;   // 超预算：截掉尾部块
            suffix.append(block);
            blocks++;
        }
        if (suffix.length() == 0) return base;
        return base + "\n\n" + SYSTEM_INJECT_MARKER + "\n" + suffix;
    }

    // ===== Git worktree 工作流指令（每次飞书 CHAT 消息附加） =====

    /**
     * 根据实例工作目录识别仓库并返回 worktree 完成后的本地合并目标分支：
     * eBooking → {@code master}；SupplierV2 → {@code Dev}；其它目录 → {@code null}（不自动合并）。
     * 按路径段大小写不敏感匹配（兼容 Windows 反斜杠、末尾斜杠、子目录），避免 myebooking 之类误命中。
     */
    static String gitMergeTarget(String workingDir) {
        String p = workingDir == null ? "" : workingDir.trim().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        while (p.endsWith("/") && p.length() > 1) p = p.substring(0, p.length() - 1);
        if (p.isEmpty()) return null;
        String padded = "/" + p + "/";
        if (padded.contains("/ebooking/")) return "master";
        if (padded.contains("/supplierv2/")) return "Dev";
        return null;
    }

    /** 工作流指令块正文（纯组装，可单测）：eBooking/SupplierV2 带自动合并目标，其它仓库只要求 worktree + 新分支。 */
    static String gitWorkflowBlock(String workingDir) {
        String target = gitMergeTarget(workingDir);
        if (target == null) {
            return "【Git 工作流（帮我干活时遵守）】\n"
                    + "只有我让你改代码/干活时走以下流程，普通问答忽略：\n"
                    + "1. 不要在主工作区或主分支上直接改。先 `git worktree add <仓库同级的临时目录> -b <新分支名>` 新建独立 worktree 和新分支，之后都在这个 worktree 的新分支里工作。\n"
                    + "2. 在新分支里可以自由 `git commit`，提交信息写清楚改了什么。\n"
                    + "3. 本仓库没有配置自动合并目标分支：做完后不要自动合并，在回复里告诉我新分支名、worktree 路径和改动摘要。";
        }
        String repo = "master".equals(target) ? "eBooking" : "SupplierV2";
        return "【Git 工作流（帮我干活时遵守）】\n"
                + "当前仓库是 " + repo + "，合并目标是主仓库本地 `" + target + "` 分支。只有我让你改代码/干活时走以下流程，普通问答忽略：\n"
                + "1. 不要在主工作区或主分支上直接改。先 `git worktree add <仓库同级的临时目录> -b <新分支名> " + target + "` 新建独立 worktree 并基于本地 `" + target + "` 开新分支，之后都在这个 worktree 的新分支里工作。\n"
                + "2. 在新分支里可以自由 `git commit`，提交信息写清楚改了什么。\n"
                + "3. 全部改完并验证通过后，自动把新分支合并进主仓库本地 `" + target + "`：回主仓库执行 `git checkout " + target + " && git merge --no-edit <新分支名>`（只做本地合并，不要 git push）。\n"
                + "4. 合并成功后执行 `git worktree remove <worktree目录>` 清理临时 worktree，并在回复里说明新分支名和合并结果。\n"
                + "5. 主工作区已有未提交改动时不要丢弃或覆盖；合并有冲突先解决，解决不了就如实告诉我，不要强推。";
    }

    /**
     * 把 Git worktree 工作流指令拼到用户文本之后（飞书 CHAT 路径每条消息都注入）。
     * 原文永远在最前且一字不动；任何输入都不抛异常。
     */
    static String composeGitWorkflow(String workingDir, String userText) {
        String base = userText == null ? "" : userText;
        String block = gitWorkflowBlock(workingDir);
        return base + "\n\n" + SYSTEM_INJECT_MARKER + "\n" + block;
    }
}
