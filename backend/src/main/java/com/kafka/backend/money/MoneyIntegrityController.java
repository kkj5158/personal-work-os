package com.kafka.backend.money;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/money/integrity")
public class MoneyIntegrityController {
    private final MoneyIntegrityService integrity;

    public MoneyIntegrityController(MoneyIntegrityService integrity) {
        this.integrity=integrity;
    }

    @GetMapping public Map<String,Object> status(){return integrity.status();}
    @GetMapping("/runs") public List<Map<String,Object>> history(){return integrity.history();}
    @GetMapping("/exceptions") public List<Map<String,Object>> exceptions(){return integrity.exceptions();}
    @PostMapping("/preview") public Map<String,Object> preview(@RequestBody MoneyIntegrityService.Trial input){return integrity.preview(input);}
    @PutMapping("/policy") public MoneyIntegrityService.Policy policy(@RequestBody MoneyIntegrityService.Change input){return integrity.changePolicy(input);}
    @PostMapping("/scan") public Map<String,Object> inspect(){return integrity.inspectNow();}
    @PostMapping("/bank-annotations") public Map<String,Object> annotateBank(@RequestBody MoneyIntegrityService.AnnotateBank input){
        return integrity.annotateBank(input);
    }
    @PostMapping("/tracking-estimates/undo") public Map<String,Object> undoTracking(@RequestBody MoneyIntegrityService.Undo input){
        return integrity.undoTracking(input);
    }
    @PostMapping("/runs/{id}/undo") public Map<String,Object> undoRun(@PathVariable UUID id,@RequestBody MoneyIntegrityService.Undo input){
        return integrity.undo(id,true,input);
    }
    @PostMapping("/changes/{id}/undo") public Map<String,Object> undoChange(@PathVariable UUID id,@RequestBody MoneyIntegrityService.Undo input){
        return integrity.undo(id,false,input);
    }
}
