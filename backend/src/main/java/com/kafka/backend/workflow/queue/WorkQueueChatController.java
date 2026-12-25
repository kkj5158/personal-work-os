
package com.kafka.backend.workflow.queue;

import com.kafka.backend.workflow.attention.AttentionException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/orbit/work-queue/v1/phase1")
class WorkQueueChatController {
    private final WorkQueueChat chat;

    WorkQueueChatController(WorkQueueChat chat) { this.chat=chat; }

    @PostMapping("/observe")
    ResponseEntity<Map<String,Object>> observe(@RequestBody Map<String,Object> input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(chat.observe(input));
    }

    @GetMapping("/receipt")
    ResponseEntity<Map<String,Object>> receipt(@RequestParam UUID requestId) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(chat.receipt(requestId));
    }

    @ExceptionHandler(AttentionException.class)
    ResponseEntity<Map<String,String>> reject(AttentionException error) {
        return ResponseEntity.status(error.status()).cacheControl(CacheControl.noStore()).body(Map.of("code",error.code()));
    }
}
