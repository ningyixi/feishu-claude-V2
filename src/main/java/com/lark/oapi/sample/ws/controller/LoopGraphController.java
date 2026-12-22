package com.lark.oapi.sample.ws.controller;

import com.lark.oapi.sample.ws.service.LoopGraphService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Loop 可视化白板（12-22-loop-topology）：只读派生「实例 · 知识库 · Skill」关系图。
 * 零写路径；数据全部实时派生自既有表，不落库、不输出密钥 / openId。
 */
@RestController
@RequestMapping("/api/loop")
public class LoopGraphController {

    private final LoopGraphService service;

    public LoopGraphController(LoopGraphService service) {
        this.service = service;
    }

    @GetMapping("/graph")
    public Map<String, Object> graph() {
        return service.graph();
    }
}