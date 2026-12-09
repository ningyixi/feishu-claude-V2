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
        return base + "\n\n（系统注入，非用户消息）\n" + suffix;
    }
}
