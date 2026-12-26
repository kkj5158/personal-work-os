package com.kafka.backend.study.map;

import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping(StudyMapRoutes.BASE)
public class StudyMapController {
    private final StudyMapService service;
    StudyMapController(StudyMapService service) { this.service = service; }

    @GetMapping
    ResponseEntity<JsonNode> map(Authentication auth) {
        browser(auth);
        return privateResponse(service.map());
    }

    @GetMapping("/library")
    ResponseEntity<JsonNode> library(Authentication auth) {
        browser(auth);
        return privateResponse(service.library());
    }

    @GetMapping("/nodes/{id}/history")
    ResponseEntity<JsonNode> nodeHistory(@PathVariable UUID id, Authentication auth) {
        browser(auth);
        return privateResponse(service.nodeHistory(id));
    }

    @GetMapping("/context")
    ResponseEntity<JsonNode> context(@RequestParam(defaultValue = "false") boolean coach, HttpServletRequest request) {
        return privateResponse(service.context(optionalId(request, "mapId"), optionalId(request, "nodeId"),
            optionalId(request, "draftId"), optionalId(request, "sourceSessionId"), coach));
    }

    @GetMapping("/search")
    ResponseEntity<JsonNode> search(@RequestParam String query, @RequestParam(defaultValue = "8") int limit) {
        return privateResponse(service.search(query, limit));
    }

    @PostMapping("/proposals")
    ResponseEntity<JsonNode> propose(@RequestBody JsonNode request, Authentication auth) {
        return privateResponse(service.propose(request, delegated(auth)));
    }

    @PostMapping("/commands/{action:node|position|reference|link|coach|relation}")
    ResponseEntity<JsonNode> write(@PathVariable String action, @RequestBody JsonNode request, Authentication auth) {
        browser(auth);
        return privateResponse(service.write(action, request));
    }

    @GetMapping("/drafts/{id}")
    ResponseEntity<JsonNode> draft(@PathVariable UUID id, Authentication auth) {
        browser(auth);
        return privateResponse(service.draft(id, false));
    }

    @PostMapping("/drafts/{id}/{action:hold|resume|note|restore|apply}")
    ResponseEntity<JsonNode> review(@PathVariable UUID id, @PathVariable String action,
                                    @RequestBody JsonNode request, Authentication auth) {
        browser(auth);
        return privateResponse(service.review(id, action, request));
    }

    @GetMapping("/applications")
    ResponseEntity<JsonNode> applications(Authentication auth) {
        browser(auth);
        return privateResponse(service.applications());
    }

    @GetMapping("/applications/{id}")
    ResponseEntity<JsonNode> application(@PathVariable UUID id, Authentication auth) {
        browser(auth);
        return privateResponse(service.application(id));
    }

    @PostMapping("/applications/{id}/undo")
    ResponseEntity<JsonNode> undo(@PathVariable UUID id, @RequestBody JsonNode request, Authentication auth) {
        browser(auth);
        return privateResponse(service.undo(id, request));
    }

    private static boolean delegated(Authentication auth) {
        return auth instanceof JwtAuthenticationToken jwt && jwt.getTokenAttributes().containsKey("client_id");
    }

    private static UUID optionalId(HttpServletRequest request, String field) {
        String[] values = request.getParameterValues(field);
        if (values == null) return null;
        StudyMapService.check(values.length == 1);
        return StudyMapService.uuid(StudyMapRepository.JSON.createObjectNode().put(field, values[0]), field);
    }

    private static void browser(Authentication auth) {
        if (delegated(auth)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    private static ResponseEntity<JsonNode> privateResponse(JsonNode value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate()).body(value);
    }
}
