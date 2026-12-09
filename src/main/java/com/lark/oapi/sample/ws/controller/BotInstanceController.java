package com.lark.oapi.sample.ws.controller;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lark.oapi.Client;
import com.lark.oapi.sample.ws.model.dto.BotInstanceDTO;
import com.lark.oapi.sample.ws.model.dto.InstanceStatusDTO;
import com.lark.oapi.sample.ws.model.dto.TestResultDTO;
import com.lark.oapi.sample.ws.model.entity.BotInstance;
import com.lark.oapi.sample.ws.model.entity.ChatMessage;
import com.lark.oapi.sample.ws.repository.BotInstanceRepository;
import com.lark.oapi.sample.ws.repository.ChatMessageRepository;
import com.lark.oapi.sample.ws.service.FeishuBotService;
import com.lark.oapi.sample.ws.service.InstanceStatusService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/instances")
public class BotInstanceController {

    private static final Logger log = LoggerFactory.getLogger(BotInstanceController.class);

    private final BotInstanceRepository instanceRepo;
    private final ChatMessageRepository chatMessageRepo;
    private final FeishuBotService feishuBotService;
    private final InstanceStatusService instanceStatusService;
    private final com.lark.oapi.sample.ws.service.ClaudeCodeService claudeCodeService;
    private final com.lark.oapi.sample.ws.service.KbCatalogService kbCatalog;

    public BotInstanceController(BotInstanceRepository instanceRepo,
                                 ChatMessageRepository chatMessageRepo,
                                 FeishuBotService feishuBotService,
                                 InstanceStatusService instanceStatusService,
                                 com.lark.oapi.sample.ws.service.ClaudeCodeService claudeCodeService,
                                 com.lark.oapi.sample.ws.service.KbCatalogService kbCatalog) {
        this.instanceRepo = instanceRepo;
        this.chatMessageRepo = chatMessageRepo;
        this.feishuBotService = feishuBotService;
        this.instanceStatusService = instanceStatusService;
        this.claudeCodeService = claudeCodeService;
        this.kbCatalog = kbCatalog;
    }

    /** 12-08-llm-wiki：绑定校验失败等参数问题按 400 返回（本控制器无全局 advice 兜底） */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<String> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(400).body("{\"error\":\"" + e.getMessage().replace("\"", "'") + "\"}");
    }

    /** 全部实例的实时运行状态（前端 4s 轮询，趣味徽章） */
    @GetMapping("/status")
    public List<InstanceStatusDTO> statuses() {
        return instanceStatusService.resolveAll();
    }

    @GetMapping
    public List<BotInstanceDTO> list() {
        return instanceRepo.findAll().stream()
                .filter(e -> !e.isRouterMode())   // 12-09-router：Router 行由 /router 页独管，不出现在实例管理
                .map(e -> BotInstanceDTO.fromEntity(e, true))
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    public ResponseEntity<BotInstanceDTO> get(@PathVariable Long id) {
        return instanceRepo.findById(id)
                .map(e -> ResponseEntity.ok(BotInstanceDTO.fromEntity(e, true)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping
    public BotInstanceDTO create(@RequestBody BotInstanceDTO dto) {
        BotInstance instance = new BotInstance();
        applyDto(instance, dto);
        instanceRepo.save(instance);
        log.info("[Instance] 创建: id={}, name={}", instance.getId(), instance.getName());
        // 创建后自动连接飞书
        if (instance.isEnabled()) {
            feishuBotService.connectInstance(instance);
        }
        return BotInstanceDTO.fromEntity(instance, true);
    }

    @PutMapping("/{id}")
    public ResponseEntity<BotInstanceDTO> update(@PathVariable Long id, @RequestBody BotInstanceDTO dto) {
        return instanceRepo.findById(id).map(instance -> {
            applyDto(instance, dto);
            instanceRepo.save(instance);
            log.info("[Instance] 更新: id={}, name={}", id, instance.getName());
            // 更新后重新连接飞书
            if (instance.isEnabled()) {
                feishuBotService.connectInstance(instance);
            }
            return ResponseEntity.ok(BotInstanceDTO.fromEntity(instance, true));
        }).orElse(ResponseEntity.notFound().build());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id) {
        if (instanceRepo.existsById(id)) {
            instanceRepo.deleteById(id);
            log.info("[Instance] 删除: id={}", id);
            return ResponseEntity.ok().build();
        }
        return ResponseEntity.notFound().build();
    }

    // ===== 测试连接 =====

    @PostMapping("/{id}/test-feishu")
    public ResponseEntity<TestResultDTO> testFeishu(@PathVariable Long id) {
        return instanceRepo.findById(id).map(instance -> {
            if (instance.getFeishuAppId().isBlank()) {
                return ResponseEntity.ok(TestResultDTO.fail("飞书 APP ID 未配置"));
            }
            // 统一走 FeishuBotService.testConnection（含网络/DNS 异常的如实上报，不再吞成"凭证有效"）
            return ResponseEntity.ok(feishuBotService.testConnection(
                    instance.getFeishuAppId(), instance.getFeishuAppSecret()));
        }).orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/{id}/test-claude")
    public ResponseEntity<TestResultDTO> testClaude(@PathVariable Long id) {
        return instanceRepo.findById(id).map(instance -> {
            String workDir = instance.getClaudeWorkingDir();
            if (workDir == null || workDir.isBlank()) {
                workDir = instance.getShellWorkingDir();
            }
            // 验证目录
            if (workDir != null && !workDir.isBlank()) {
                Path dirPath = Path.of(workDir);
                if (!Files.exists(dirPath)) {
                    return ResponseEntity.ok(TestResultDTO.fail("Claude 项目目录不存在", workDir));
                }
                if (!Files.isDirectory(dirPath)) {
                    return ResponseEntity.ok(TestResultDTO.fail("不是有效的目录", workDir));
                }
            }

            try {
                List<String> command = new ArrayList<>();
                String os = System.getProperty("os.name", "").toLowerCase();
                if (os.contains("win")) {
                    command.add("cmd.exe");
                    command.add("/c");
                }
                command.add("claude");
                command.add("-p");
                command.add("hi");
                command.add("--output-format");
                command.add("json");
                command.add("--bare");

                ProcessBuilder pb = new ProcessBuilder(command);
                pb.redirectErrorStream(false);
                if (workDir != null && !workDir.isBlank()) {
                    pb.directory(new File(workDir));
                }
                Process process = pb.start();
                byte[] stdout = process.getInputStream().readAllBytes();
                process.getErrorStream().readAllBytes();

                boolean finished = process.waitFor(60, TimeUnit.SECONDS);
                if (!finished) {
                    process.destroyForcibly();
                    return ResponseEntity.ok(TestResultDTO.fail("Claude Code 超时 (60s)"));
                }

                String output = new String(stdout, StandardCharsets.UTF_8);
                JsonObject json = JsonParser.parseString(output).getAsJsonObject();
                if (json.has("is_error") && json.get("is_error").getAsBoolean()) {
                    return ResponseEntity.ok(TestResultDTO.fail("Claude 返回错误",
                            json.has("result") ? json.get("result").getAsString() : "unknown"));
                }
                String result = json.has("result") ? json.get("result").getAsString() : "(empty)";
                return ResponseEntity.ok(TestResultDTO.ok("Claude Code 连接正常", result));

            } catch (IOException e) {
                return ResponseEntity.ok(TestResultDTO.fail("无法启动 Claude: " + e.getMessage()));
            } catch (Exception e) {
                return ResponseEntity.ok(TestResultDTO.fail("测试异常: " + e.getMessage()));
            }
        }).orElse(ResponseEntity.notFound().build());
    }

    // ===== 对话历史 =====

    @GetMapping("/{id}/messages")
    public ResponseEntity<List<ChatMessage>> messages(@PathVariable Long id) {
        if (!instanceRepo.existsById(id)) return ResponseEntity.notFound().build();
        List<ChatMessage> msgs = chatMessageRepo.findTop100ByInstanceIdOrderByCreatedAtDesc(id);
        // 反转为时间正序
        java.util.Collections.reverse(msgs);
        return ResponseEntity.ok(msgs);
    }

    /** 排队快照（10-30-instance-queue-panel）：等锁中的消息列表，前端轮询驱动右列面板 */
    @GetMapping("/{id}/queue")
    public ResponseEntity<List<java.util.Map<String, Object>>> queue(@PathVariable Long id) {
        if (!instanceRepo.existsById(id)) return ResponseEntity.notFound().build();
        List<java.util.Map<String, Object>> out = new ArrayList<>();
        for (var q : claudeCodeService.queueOf(id)) {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("ticket", q.ticket());
            m.put("preview", q.preview());
            m.put("kind", q.kind());
            m.put("waitedSec", Math.max(0, (System.currentTimeMillis() - q.enqueuedAt()) / 1000));
            out.add(m);
        }
        return ResponseEntity.ok(out);
    }

    // ===== 内部方法 =====

    private void applyDto(BotInstance instance, BotInstanceDTO dto) {
        if (dto.name() != null) instance.setName(dto.name());
        if (dto.feishuAppId() != null) instance.setFeishuAppId(dto.feishuAppId());
        if (dto.feishuAppSecret() != null && !dto.feishuAppSecret().contains("****")) {
            instance.setFeishuAppSecret(dto.feishuAppSecret());
        }
        if (dto.authorizedOpenId() != null) instance.setAuthorizedOpenId(dto.authorizedOpenId());
        if (dto.shellWorkingDir() != null) instance.setShellWorkingDir(dto.shellWorkingDir());
        if (dto.claudeWorkingDir() != null) instance.setClaudeWorkingDir(dto.claudeWorkingDir());
        if (dto.claudeModel() != null) instance.setClaudeModel(dto.claudeModel());
        // 12-08-llm-wiki：绑定 LLM Wiki——清洗去重后校验每个 kbCode 都在知识库目录中（未知=打错或已删，拒绝）
        if (dto.wikiCodes() != null) {
            java.util.List<String> clean = new java.util.ArrayList<>();
            for (String c : dto.wikiCodes()) {
                String v = c == null ? "" : c.trim();
                if (v.isEmpty() || v.length() > 120 || v.contains(",")) continue;
                if (!clean.contains(v)) clean.add(v);
            }
            if (!clean.isEmpty()) {
                java.util.Set<String> known = kbCatalog.knownCodes();
                for (String c : clean)
                    if (!known.contains(c))
                        throw new IllegalArgumentException("知识库不存在，无法绑定: " + c + "（可到「知识库列表」页确认 kbCode；Wiki 目录删除后需先解绑）");
            }
            instance.setWikiCodes(String.join(",", clean));
        }
        // 沙箱档位：仅接受合法值（0/1/2），非法值 fail-closed 保持原值
        if (com.lark.oapi.sample.ws.service.SandboxPolicy.isValidLevel(dto.sandboxLevel())) {
            instance.setSandboxLevel(dto.sandboxLevel());
        }
        instance.setEnabled(dto.enabled());
    }
}
