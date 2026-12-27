package com.kafka.backend.study;

import com.kafka.backend.shareddesk.storage.StorageFailure;
import java.util.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@Order(-20)
@RestControllerAdvice(
    assignableTypes = {
      StudyController.class,
      LearningController.class,
      StudyIndexConsentController.class,
      LearningActivityController.class,
      StudyEngineController.class,
      com.kafka.backend.study.map.StudyMapController.class,
      StudyWorkerController.class
    })
class StudyErrors {
  @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
  ResponseEntity<?> routeStatus(org.springframework.web.server.ResponseStatusException e) {
    return ResponseEntity.status(e.getStatusCode())
        .header("Cache-Control", "private, no-store")
        .body(Map.of("message", Objects.requireNonNullElse(e.getReason(), "스터디맵에 접근할 수 없습니다.")));
  }

  @ExceptionHandler({
    IllegalArgumentException.class,
    org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class
  })
  ResponseEntity<?> invalid() {
    return study(StudyException.invalid());
  }

  @ExceptionHandler({
    org.springframework.dao.DataIntegrityViolationException.class,
    org.springframework.dao.OptimisticLockingFailureException.class
  })
  ResponseEntity<?> conflict() {
    return ResponseEntity.status(409)
        .header("Cache-Control", "private, no-store")
        .body(Map.of("code", "REVISION_CONFLICT", "message", "학습 데이터가 변경되었습니다. 새로고침 후 다시 시도하세요."));
  }

  @ExceptionHandler(StudyException.class)
  ResponseEntity<?> study(StudyException e) {
    return ResponseEntity.status(e.status)
        .header("Cache-Control", "private, no-store")
        .body(Map.of("code", e.code, "message", e.getMessage()));
  }

  @ExceptionHandler(StorageFailure.class)
  ResponseEntity<?> storage(StorageFailure e) {
    return ResponseEntity.status(422)
        .header("Cache-Control", "private, no-store")
        .body(Map.of("code", "STORAGE_FAILURE", "message", "파일 저장·검증을 완료하지 못했습니다."));
  }
}
