package com.lark.oapi.sample.ws.controller;

import com.lark.oapi.sample.ws.service.KbCatalogService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** 知识库列表（12-08-kb-catalog）：只读派生目录，无写路径——Wiki 生命周期归工作台/临时需求管线。 */
@RestController
@RequestMapping("/api/kb-catalogs")
public class KbCatalogController {

    private final KbCatalogService catalog;

    public KbCatalogController(KbCatalogService catalog) {
        this.catalog = catalog;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return catalog.list();
    }

    @GetMapping("/{kbCode}")
    public ResponseEntity<?> get(@PathVariable String kbCode) {
        Map<String, Object> d = catalog.detail(kbCode);
        if (d == null) return ResponseEntity.status(404).body(Map.of("error", "知识库档案不存在: " + kbCode));
        return ResponseEntity.ok(d);
    }

    /** 手动重扫：列表本就每次现派生，此端点给用户"刷新"按钮一个明确语义（也便于排查缓存错觉） */
    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        return Map.of("ok", true, "count", catalog.list().size());
    }
}
