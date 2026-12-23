package com.kafka.backend.log;

import java.util.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping({"/api/log", "/api/diet/log"})
public class LogController {
  private final LogService blog;

  public LogController(LogService s) {
    this.blog = s;
  }

  private LogService service() {
    var attrs = (ServletRequestAttributes) RequestContextHolder.currentRequestAttributes();
    var pattern = attrs.getRequest().getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
    return String.valueOf(pattern).startsWith("/api/diet/log/") ? blog.dietScope() : blog;
  }

  @GetMapping("/state")
  public Map<String, Object> state() {
    return service().state();
  }

  @PatchMapping("/entry-profiles")
  public LogService.EntryProfiles updateEntryProfiles(@RequestBody Map<String, Object> body) {
    return blog.updateEntryProfiles(body);
  }

  @PostMapping("/profiles")
  public Map<String, Object> create(@RequestBody Map<String, Object> b) {
    return service().createProfile(b);
  }

  @PutMapping("/profiles/order")
  public Map<String, Object> reorder(@RequestBody Map<String, Object> body) {
    return service().reorderProfiles(body);
  }

  @PutMapping("/profiles/{p}")
  public Map<String, Object> update(@PathVariable UUID p, @RequestBody Map<String, Object> b) {
    return service().updateProfile(p, b);
  }

  @PutMapping("/profiles/{p}/active")
  public Map<String, Object> active(@PathVariable UUID p) {
    return service().activate(p);
  }

  @PostMapping("/profiles/{p}/delete")
  public Map<String, Object> delete(@PathVariable UUID p, @RequestBody Map<String, Object> b) {
    return service().deleteProfile(p, b);
  }

  @GetMapping("/profiles/{p}/posts")
  public Map<String, Object> feed(
      @PathVariable UUID p,
      @RequestParam(defaultValue = "threads") String filter,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "30") int limit,
      @RequestParam(defaultValue = "false") boolean chronological,
      @RequestParam(defaultValue = "false") boolean grouped) {
    var log = service();
    if (grouped && "threads".equals(filter) && q.isEmpty() && !chronological)
      return log.groupedFeed(p, offset, limit);
    return log.feed(p, filter, q, offset, limit, chronological);
  }

  @GetMapping("/profiles/{p}/posts/{id}")
  public Map<String, Object> post(@PathVariable UUID p, @PathVariable UUID id) {
    return service().getPost(p, id);
  }

  @GetMapping("/profiles/{p}/posts/{id}/group")
  public Map<String, Object> group(@PathVariable UUID p, @PathVariable UUID id,
                                   @RequestParam(defaultValue = "0") int offset,
                                   @RequestParam(defaultValue = "false") boolean around) {
    return service().group(p, id, offset, around);
  }

  @GetMapping("/profiles/{p}/posts/{id}/thread")
  public Map<String, Object> thread(@PathVariable UUID p, @PathVariable UUID id,
                                    @RequestParam(required = false) Integer offset) {
    return service().thread(p, id, offset);
  }

  @PostMapping("/profiles/{p}/posts/{id}/thread")
  public ResponseEntity<Void> appendThread(
      @PathVariable UUID p, @PathVariable UUID id, @RequestBody Map<String, Object> body) {
    service().appendThread(p, id, body);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/profiles/{p}/posts")
  public Map<String, Object> post(@PathVariable UUID p, @RequestBody Map<String, Object> b) {
    return service().createPost(p, b);
  }

  @PutMapping("/profiles/{p}/posts/{id}")
  public Map<String, Object> edit(
      @PathVariable UUID p, @PathVariable UUID id, @RequestBody Map<String, Object> b) {
    return service().updatePost(p, id, b);
  }

  @PatchMapping("/profiles/{p}/posts/{id}")
  public Map<String, Object> action(
      @PathVariable UUID p, @PathVariable UUID id, @RequestBody Map<String, Object> b) {
    return service().action(p, id, b);
  }

  @PostMapping("/profiles/{p}/posts/{id}/delete")
  public ResponseEntity<Void> deletePost(
      @PathVariable UUID p, @PathVariable UUID id, @RequestBody Map<String, Object> b) {
    service().deletePost(p, id, b);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/profiles/{p}/posts/{id}/replies")
  public Map<String, Object> replies(
      @PathVariable UUID p, @PathVariable UUID id, @RequestParam(defaultValue = "0") int offset) {
    return service().replies(p, id, offset);
  }

  @PostMapping("/profiles/{p}/posts/{id}/replies")
  public Map<String, Object> reply(
      @PathVariable UUID p, @PathVariable UUID id, @RequestBody Map<String, Object> b) {
    return service().createReply(p, id, b);
  }

  @PutMapping("/profiles/{p}/posts/{id}/replies/{r}")
  public Map<String, Object> reply(
      @PathVariable UUID p,
      @PathVariable UUID id,
      @PathVariable UUID r,
      @RequestBody Map<String, Object> b) {
    return service().updateReply(p, id, r, b, false);
  }

  @PostMapping("/profiles/{p}/posts/{id}/replies/{r}/delete")
  public Map<String, Object> deleteReply(
      @PathVariable UUID p,
      @PathVariable UUID id,
      @PathVariable UUID r,
      @RequestBody Map<String, Object> b) {
    return service().updateReply(p, id, r, b, true);
  }

  @GetMapping("/profiles/{p}/draft")
  public Map<String, Object> draft(@PathVariable UUID p) {
    return service().draft(p);
  }

  @GetMapping("/profiles/{p}/reply-feed")
  public Map<String, Object> replyFeed(
      @PathVariable UUID p,
      @RequestParam(defaultValue = "0") int offset,
      @RequestParam(defaultValue = "30") int limit) {
    return service().replyFeed(p, offset, limit);
  }

  @PutMapping("/profiles/{p}/draft")
  public Map<String, Object> draft(@PathVariable UUID p, @RequestBody Map<String, Object> b) {
    return service().saveDraft(p, b);
  }

  @PostMapping("/profiles/{p}/images")
  public Map<String, Object> ticket(@PathVariable UUID p, @RequestBody Map<String, Object> b) {
    return service().ticket(p, b);
  }

  @PostMapping("/profiles/{p}/images/{id}/complete")
  public Map<String, Object> complete(@PathVariable UUID p, @PathVariable UUID id) {
    return service().complete(p, id);
  }

  @PutMapping(value = "/profiles/{p}/images/{id}/bytes", consumes = "application/octet-stream")
  public ResponseEntity<Void> upload(
      @PathVariable UUID p, @PathVariable UUID id, @RequestBody byte[] bytes) {
    if (bytes.length > 18 * 1024 * 1024) throw LogService.error(413, "사진은 18MB 이하만 첨부할 수 있습니다.");
    service().upload(p, id, bytes);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/profiles/{p}/images/{id}")
  public ResponseEntity<byte[]> image(@PathVariable UUID p, @PathVariable UUID id) {
    var image = service().download(p, id);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .header("X-Content-Type-Options", "nosniff")
        .header("Content-Security-Policy", "default-src 'none'; sandbox")
        .contentType(MediaType.parseMediaType(image.mime()))
        .body(image.bytes());
  }
}
