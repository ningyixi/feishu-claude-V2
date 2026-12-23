package com.lark.oapi.sample.ws.repository;

import com.lark.oapi.sample.ws.model.entity.VerifyTask;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface VerifyTaskRepository extends JpaRepository<VerifyTask, Long> {

    List<VerifyTask> findAllByOrderByIdDesc();

    List<VerifyTask> findByKindOrderByIdDesc(String kind);

    List<VerifyTask> findByStatusIn(Collection<String> statuses);
}
