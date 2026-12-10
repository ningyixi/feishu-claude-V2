package com.lark.oapi.sample.ws.repository;

import com.lark.oapi.sample.ws.model.entity.RouterQaLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

/** Router 问答流水仓储（12-10）：只读列表 + 全量清空（deleteAll 由 JpaRepository 事务保障，无需自建派生 delete）。 */
public interface RouterQaLogRepository extends JpaRepository<RouterQaLog, Long> {
    List<RouterQaLog> findTop200ByOrderByIdDesc();
}
