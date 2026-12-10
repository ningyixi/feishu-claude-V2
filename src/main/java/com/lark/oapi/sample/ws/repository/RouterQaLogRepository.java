package com.lark.oapi.sample.ws.repository;

import com.lark.oapi.sample.ws.model.entity.RouterQaLog;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/** Router 问答流水仓储（12-10）：只读列表 + 全量清空（deleteAll 由 JpaRepository 事务保障，无需自建派生 delete）。 */
public interface RouterQaLogRepository extends JpaRepository<RouterQaLog, Long> {
    List<RouterQaLog> findTop200ByOrderByIdDesc();

    /** 送达失败回写用：定位该问题最近一条账（同一秒重复提问错挂概率可忽略，且只写不读语义安全） */
    Optional<RouterQaLog> findTop1ByRouterIdAndQuestionOrderByIdDesc(Long routerId, String question);
}
