package com.kafka.backend.calendar;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;
@RestController
@RequestMapping("/api/calendar/actual")
public class CalendarActualEditorController {
    private final CalendarActualEditorService service;
    public CalendarActualEditorController(CalendarActualEditorService service){this.service=service;}
    @GetMapping("/{sourceType}/{id}")
    public CalendarActualEditorDto get(@PathVariable ActualSourceType sourceType,@PathVariable UUID id){return service.get(sourceType,id);}
    @PostMapping("/{sourceType}")
    public CalendarActualEditorDto create(@PathVariable ActualSourceType sourceType,@RequestBody CalendarActualEditRequest request,
            @RequestHeader(value="Idempotency-Key",required=false) UUID operationId){return service.create(sourceType,request,operationId);}
    @PutMapping("/{sourceType}/{id}")
    public CalendarActualEditorDto update(@PathVariable ActualSourceType sourceType,@PathVariable UUID id,@RequestBody CalendarActualEditRequest request){return service.save(sourceType,id,request);}
    public record WorkDestination(ActualSourceType targetType, UUID categoryId) {}
    @PostMapping("/LIFE_TIME_ENTRY/{id}/to-work")
    public CalendarActualEditorDto toWork(@PathVariable UUID id, @RequestBody WorkDestination destination,
            @RequestHeader("Idempotency-Key") UUID operationId) {
        return service.toWork(id, destination.targetType(), destination.categoryId(), operationId);
    }
    @DeleteMapping("/{sourceType}/{id}")
    public CalendarActualEditorService.DeleteResult delete(@PathVariable ActualSourceType sourceType,@PathVariable UUID id){return service.delete(sourceType,id);}
    @PostMapping("/undo/{token}")
    public CalendarActualEditorDto restore(@PathVariable UUID token){return service.restore(token);}
}
